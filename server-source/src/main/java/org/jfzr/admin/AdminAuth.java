// 【模块职责】为自有管理控制层提供认证上下文。
// 【上游入口与下游输出】管理入口提交已配置身份信息，此模块返回授权结果供控制层使用。
// 【线程模型与不变量】请求期由管理服务调用；共享会话状态的寿命与控制层一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后仅在隔离环境验证正常登录、退出和资源释放。
package org.jfzr.admin;

import static org.jfzr.admin.AdminSupport.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.*;
import javax.crypto.spec.*;

final class AdminAuth {
  enum Role {
    SUPER_ADMIN,
    GM_OPERATOR,
    VIEWER
  }

  record Login(String user, Role role, String csrf, long expires, String address) {}

  record Issued(String token, Login profile) {}

  private record Throttle(int n, long after) {}

  private record ThrottleKey(String address, String user) {}

  static final class Denied extends RuntimeException {
    final int status;

    Denied(int status) {
      super("access_denied");
      this.status = status;
    }
  }

  private static final SecureRandom RANDOM = new SecureRandom();
  static final int MAX_TOTAL_SESSIONS = 512;
  static final int MAX_SESSIONS_PER_USER = 8;
  static final int RESERVED_SUPER_ADMIN_SLOTS = 16;
  private static final String UNKNOWN_USER_BUCKET = "<unknown>";
  private static final int MAX_ATTEMPT_BUCKETS = 1024;
  private static final int MAX_LOGIN_SLOTS = 3;
  private static final int MAX_LOGIN_PER_IP = 2;
  private final byte[] signing = bytes(32);
  private final Map<String, Login> active = new ConcurrentHashMap<>();
  private final Map<String, Long> issuedOrder = new ConcurrentHashMap<>();
  private long nextSessionOrder = 0L;
  private final Map<ThrottleKey, Throttle> attempts = new LinkedHashMap<>();
  private final Map<String, Credential> credentials = new HashMap<>();

  private record Credential(Role role, String salt, String hash) {}

  private final Semaphore loginSlots = new Semaphore(MAX_LOGIN_SLOTS);
  private final ConcurrentHashMap<String, Integer> inFlightByIp = new ConcurrentHashMap<>();
  private final String dummySalt = random(16);
  private final String dummyHash = random(32);

  private static byte[] bytes(int count) {
    byte[] buffer = new byte[count];
    RANDOM.nextBytes(buffer);
    return buffer;
  }

  static String enc(byte[] bytes) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  static String random(int length) {
    return enc(bytes(length));
  }

  static String hash(char[] secret, String salt) throws Exception {
    PBEKeySpec key = new PBEKeySpec(secret, Base64.getUrlDecoder().decode(salt), 600000, 256);
    try {
      return enc(
          SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(key).getEncoded());
    } finally {
      key.clearPassword();
      Arrays.fill(secret, '\0');
    }
  }

  private static boolean hasValidSecretChars(char[] secret) {
    if (Character.isWhitespace(secret[0]) || Character.isWhitespace(secret[secret.length - 1])) {
      return false;
    }
    for (char c : secret) {
      if (Character.isISOControl(c)) {
        return false;
      }
    }
    return true;
  }

  AdminAuth(Map<String, char[]> secrets) throws Exception {
    try {
      for (var entry : secrets.entrySet()) {
        var secret = entry.getValue();
        check(secret != null && secret.length >= 18 && secret.length <= 128, "password_18_to_128");
        check(hasValidSecretChars(secret), "password_invalid_chars");
        var role =
            switch (entry.getKey()) {
              case "admin" -> Role.SUPER_ADMIN;
              case "operator" -> Role.GM_OPERATOR;
              case "viewer" -> Role.VIEWER;
              default -> throw new IllegalArgumentException("unknown_login");
            };
        String salt = random(16);
        credentials.put(entry.getKey(), new Credential(role, salt, hash(secret, salt)));
      }
      check(!credentials.isEmpty(), "no_console_password");
    } finally {
      secrets.values().forEach(charArray -> Arrays.fill(charArray, (char) 0));
    }
  }

  private String mac(String data) throws GeneralSecurityException {
    Mac currentMac = Mac.getInstance("HmacSHA256");
    currentMac.init(new SecretKeySpec(signing, "HmacSHA256"));
    return enc(currentMac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
  }

  private static boolean equal(String equalKey, String inputEqualKey) {
    return inputEqualKey != null
        && MessageDigest.isEqual(
            equalKey.getBytes(StandardCharsets.UTF_8),
            inputEqualKey.getBytes(StandardCharsets.UTF_8));
  }

  private ThrottleKey throttleKey(String address, String user) {
    String bucket = (user != null && credentials.containsKey(user)) ? user : UNKNOWN_USER_BUCKET;
    return new ThrottleKey(address, bucket);
  }

  private void checkThrottle(ThrottleKey key) {
    synchronized (attempts) {
      var limit = attempts.get(key);
      if (limit != null && (limit.after - System.nanoTime()) > 0L) {
        throw new Denied(429);
      }
    }
  }

  private void recordFailure(ThrottleKey key) {
    synchronized (attempts) {
      if (attempts.size() >= MAX_ATTEMPT_BUCKETS && !attempts.containsKey(key)) {
        attempts.remove(attempts.keySet().iterator().next());
      }
      int n = Math.min(7, attempts.getOrDefault(key, new Throttle(0, 0)).n + 1);
      attempts.put(key, new Throttle(n, System.nanoTime() + 250_000_000L * (1L << n)));
    }
  }

  private void clearThrottle(ThrottleKey key) {
    synchronized (attempts) {
      attempts.remove(key);
    }
  }

  private boolean tryAcquireLoginSlot(String address) {
    boolean[] acquiredIp = {false};
    inFlightByIp.compute(
        address,
        (key, count) -> {
          int current = count == null ? 0 : count;
          if (current >= MAX_LOGIN_PER_IP) {
            return count;
          }
          acquiredIp[0] = true;
          return current + 1;
        });
    if (!acquiredIp[0]) {
      return false;
    }
    if (!loginSlots.tryAcquire()) {
      releaseIpSlot(address);
      return false;
    }
    return true;
  }

  private void releaseIpSlot(String address) {
    inFlightByIp.computeIfPresent(address, (key, count) -> count <= 1 ? null : count - 1);
  }

  private void releaseLoginSlot(String address) {
    loginSlots.release();
    releaseIpSlot(address);
  }

  Issued login(String address, String user, char[] password) throws Exception {
    try {
      ThrottleKey key = throttleKey(address, user);
      checkThrottle(key);
      if (!tryAcquireLoginSlot(address)) {
        throw new Denied(429);
      }
      try {
        check(user != null && user.length() <= 40 && password.length <= 128, "credentials");
        var row = credentials.getOrDefault(user, new Credential(Role.VIEWER, dummySalt, dummyHash));
        if (!equal(hash(password, row.salt), row.hash) || !credentials.containsKey(user)) {
          recordFailure(key);
          throw new Denied(401);
        }
        clearThrottle(key);
        return issueSession(user, row.role, address);
      } finally {
        releaseLoginSlot(address);
      }
    } finally {
      if (password != null) {
        Arrays.fill(password, '\0');
      }
    }
  }

  private Issued issueSession(String user, Role role, String address) throws Exception {
    int limit =
        role == Role.SUPER_ADMIN
            ? MAX_TOTAL_SESSIONS
            : MAX_TOTAL_SESSIONS - RESERVED_SUPER_ADMIN_SLOTS;
    String id = random(32);
    String csrf = random(24);
    Login session;
    synchronized (active) {
      long currentTime = now();
      active.values().removeIf(existing -> existing.expires() <= currentTime);
      issuedOrder.keySet().retainAll(active.keySet());
      List<Map.Entry<String, Login>> userSessions = findUserSessions(user);
      int evictCount = Math.max(0, userSessions.size() - MAX_SESSIONS_PER_USER + 1);
      if (active.size() - evictCount >= limit) {
        throw new Denied(429);
      }
      for (int i = 0; i < evictCount; i++) {
        String victimId = userSessions.get(i).getKey();
        active.remove(victimId);
        issuedOrder.remove(victimId);
      }
      session = new Login(user, role, csrf, currentTime + 1800, address);
      active.put(id, session);
      issuedOrder.put(id, ++nextSessionOrder);
    }
    return new Issued(id + "." + mac(id), session);
  }

  private List<Map.Entry<String, Login>> findUserSessions(String user) {
    List<Map.Entry<String, Login>> sessions = new ArrayList<>();
    for (var entry : active.entrySet()) {
      if (user.equals(entry.getValue().user())) {
        sessions.add(entry);
      }
    }
    sessions.sort(
        Comparator.<Map.Entry<String, Login>>comparingLong(entry -> entry.getValue().expires())
            .thenComparingLong(entry -> issuedOrder.getOrDefault(entry.getKey(), 0L)));
    return sessions;
  }

  Login validate(String token, String address, String csrf, boolean write) throws Exception {
    if (token == null || token.length() != 87 || token.charAt(43) != '.') {
      throw new Denied(401);
    }

    String id = token.substring(0, 43);
    if (!equal(mac(id), token.substring(44))) {
      throw new Denied(401);
    }

    Login user = active.get(id);
    if (user == null || user.expires <= now() || !user.address.equals(address)) {
      throw new Denied(401);
    }

    if (write && !equal(user.csrf, csrf)) {
      throw new Denied(403);
    }

    return user;
  }

  void logout(String token) {
    String id = token.substring(0, 43);
    active.remove(id);
    issuedOrder.remove(id);
  }
}
