// 【模块职责】为本机启动流程提供隔离账户登记和登录判断。
// 【上游入口与下游输出】启动器接口传入账户操作，本模块经自有存储返回结果。
// 【线程模型与不变量】账户操作受持久化一致性约束，不与其他库共享身份。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅用新建库和合成账户验证正常注册及登录。
package org.jfzr.launcher;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.handler.GatewayHandler;

public final class LauncherAccounts {
  private static final String GENERIC_REGISTER_CONFLICT_MSG =
      "\u6ce8\u518c\u5931\u8d25\uff0c\u8bf7\u68c0\u67e5\u8f93\u5165\u6216\u7a0d\u540e\u91cd\u8bd5";
  private final Database db;

  public LauncherAccounts(Database inputDb) {
    this.db = inputDb;
  }

  public void register(String registerKey, String inputRegisterKey) throws Exception {
    if (!GatewayHandler.isValidAccountName(registerKey)) {
      throw new IllegalArgumentException(
          "\u8d26\u53f7\u987b\u4e3a 3 \u81f3 32 \u4f4d\u5b57\u6bcd\u3001\u6570\u5b57\u6216\u4e0b\u5212\u7ebf");
    }
    if (inputRegisterKey == null
        || inputRegisterKey.length() < 6
        || inputRegisterKey.length() > 128) {
      throw new IllegalArgumentException("\u5bc6\u7801\u987b\u4e3a 6 \u81f3 128 \u4f4d");
    }
    try (Connection connection = this.db.open()) {
      if (existsByLowerLogin(connection, registerKey)) {
        throw new IllegalArgumentException(GENERIC_REGISTER_CONFLICT_MSG);
      }
      try (PreparedStatement insertAccount =
          connection.prepareStatement(
              "INSERT OR IGNORE INTO account(login,password_hash,publisher) VALUES(?,?,'tencent')")) {
        insertAccount.setString(1, registerKey);
        insertAccount.setString(2, hash(inputRegisterKey));
        if (insertAccount.executeUpdate() != 1) {
          throw new IllegalArgumentException(GENERIC_REGISTER_CONFLICT_MSG);
        }
      }
    }
  }

  public boolean authenticate(String authenticateKey, String inputAuthenticateKey)
      throws Exception {
    if (!GatewayHandler.isValidAccountName(authenticateKey)
        || inputAuthenticateKey == null
        || inputAuthenticateKey.isEmpty()
        || inputAuthenticateKey.length() > 128) {
      return false;
    }
    boolean fairPlayBanned =
        FairPlayBanStore.activeBan(this.db, authenticateKey, 0L, "") != null;
    boolean rowExists = false;
    boolean dbBanned = false;
    String storedHash = null;
    try (Connection connection = this.db.open();
        PreparedStatement findAccount =
            connection.prepareStatement(
                "SELECT password_hash,banned FROM account WHERE LOWER(login)=?")) {
      findAccount.setString(1, authenticateKey.toLowerCase(Locale.ROOT));
      try (ResultSet rows = findAccount.executeQuery()) {
        if (rows.next()) {
          rowExists = true;
          storedHash = rows.getString(1);
          dbBanned = rows.getInt(2) != 0;
        }
      }
    }
    boolean passwordMatched;
    if (fairPlayBanned || !rowExists || dbBanned) {
      GatewayHandler.verifyDummyPassword(inputAuthenticateKey);
      passwordMatched = false;
    } else {
      passwordMatched =
          GatewayHandler.verifyPasswordConstantTime(inputAuthenticateKey, storedHash);
    }
    return !fairPlayBanned && rowExists && !dbBanned && passwordMatched;
  }

  private static boolean existsByLowerLogin(Connection connection, String login)
      throws SQLException {
    try (PreparedStatement select =
        connection.prepareStatement("SELECT 1 FROM account WHERE LOWER(login)=?")) {
      select.setString(1, login.toLowerCase(Locale.ROOT));
      try (ResultSet rows = select.executeQuery()) {
        return rows.next();
      }
    }
  }

  public static String hash(String hashKey) throws Exception {
    return GatewayHandler.hashSaltedPassword(hashKey);
  }

  public static final class AuthRateLimiter {
    public static final String WINDOW_MS_PROP = "jfzr.auth.rateLimitWindowMs";
    public static final String MAX_FAILURES_PROP = "jfzr.auth.maxFailuresPerWindow";
    public static final String MAX_IP_FAILURES_PROP = "jfzr.auth.maxIpFailuresPerWindow";
    public static final String COOLDOWN_MS_PROP = "jfzr.auth.rateLimitCooldownMs";
    static final int MAX_BUCKETS = 4096;
    private static final long DEFAULT_WINDOW_MS = 60_000L;
    private static final int DEFAULT_MAX_ACCOUNT_FAILURES = 5;
    private static final int DEFAULT_MAX_IP_FAILURES = 30;
    private static final int CLEANUP_STRIDE = 256;

    private final ConcurrentHashMap<String, WindowBucket> buckets = new ConcurrentHashMap<>();
    private final AtomicInteger writeCounter = new AtomicInteger();

    public boolean isBlocked(String account, String remoteIp) {
      long now = System.currentTimeMillis();
      long windowMs = windowMs();
      String acctKey = accountKey(account);
      if (acctKey != null && isKeyLimited(acctKey, now, windowMs, maxAccountFailures())) {
        return true;
      }
      String ipKey = ipKey(remoteIp);
      return ipKey != null && isKeyLimited(ipKey, now, windowMs, maxIpFailures());
    }

    public void recordFailure(String account, String remoteIp) {
      long now = System.currentTimeMillis();
      long windowMs = windowMs();
      long cooldownMs = cooldownMs();
      if ((writeCounter.incrementAndGet() & (CLEANUP_STRIDE - 1)) == 0) {
        purgeExpired(now, windowMs);
      }
      String acctKey = accountKey(account);
      if (acctKey != null) {
        touchBucket(acctKey, now, windowMs, maxAccountFailures(), cooldownMs);
      }
      String ipKey = ipKey(remoteIp);
      if (ipKey != null) {
        touchBucket(ipKey, now, windowMs, maxIpFailures(), cooldownMs);
      }
    }

    public void recordSuccess(String account) {
      String acctKey = accountKey(account);
      if (acctKey != null) {
        buckets.remove(acctKey);
      }
    }

    public void reset() {
      buckets.clear();
    }

    public int bucketCount() {
      return buckets.size();
    }

    private boolean isKeyLimited(String key, long now, long windowMs, int maxFailures) {
      WindowBucket bucket = buckets.get(key);
      return bucket != null && bucket.isLimited(now, windowMs, maxFailures);
    }

    private void touchBucket(
        String key, long now, long windowMs, int maxFailures, long cooldownMs) {
      WindowBucket bucket = buckets.get(key);
      if (bucket == null) {
        ensureCapacity(now, windowMs);
        bucket = buckets.computeIfAbsent(key, ignored -> new WindowBucket(now));
      }
      bucket.recordFailure(now, windowMs, maxFailures, cooldownMs);
    }

    private void ensureCapacity(long now, long windowMs) {
      if (buckets.size() < MAX_BUCKETS) {
        return;
      }
      purgeExpired(now, windowMs);
      if (buckets.size() >= MAX_BUCKETS) {
        evictOldest();
      }
    }

    private void purgeExpired(long now, long windowMs) {
      buckets.entrySet().removeIf(entry -> entry.getValue().isExpired(now, windowMs));
    }

    private void evictOldest() {
      String oldestKey = null;
      long oldestTouch = Long.MAX_VALUE;
      for (Map.Entry<String, WindowBucket> entry : buckets.entrySet()) {
        long touched = entry.getValue().lastTouched();
        if (touched < oldestTouch) {
          oldestTouch = touched;
          oldestKey = entry.getKey();
        }
      }
      if (oldestKey != null) {
        buckets.remove(oldestKey);
      }
    }

    private static String accountKey(String account) {
      if (account == null || account.isEmpty()) {
        return null;
      }
      return "a:" + account.toLowerCase(Locale.ROOT);
    }

    private static String ipKey(String remoteIp) {
      if (remoteIp == null || remoteIp.isEmpty()) {
        return null;
      }
      return "i:" + remoteIp;
    }

    private static long windowMs() {
      return Math.max(100L, parseLongProp(WINDOW_MS_PROP, DEFAULT_WINDOW_MS));
    }

    private static int maxAccountFailures() {
      return Math.max(1, (int) parseLongProp(MAX_FAILURES_PROP, DEFAULT_MAX_ACCOUNT_FAILURES));
    }

    private static int maxIpFailures() {
      return Math.max(1, (int) parseLongProp(MAX_IP_FAILURES_PROP, DEFAULT_MAX_IP_FAILURES));
    }

    private static long cooldownMs() {
      return Math.max(0L, parseLongProp(COOLDOWN_MS_PROP, 0L));
    }

    private static long parseLongProp(String name, long defaultValue) {
      String raw = System.getProperty(name);
      if (raw == null || raw.isBlank()) {
        return defaultValue;
      }
      try {
        return Long.parseLong(raw.trim());
      } catch (NumberFormatException ignored) {
        return defaultValue;
      }
    }

    private static final class WindowBucket {
      private final ArrayDeque<Long> timestamps = new ArrayDeque<>();
      private long blockedUntil;
      private long lastTouched;

      WindowBucket(long now) {
        this.lastTouched = now;
      }

      synchronized boolean isLimited(long now, long windowMs, int maxFailures) {
        prune(now, windowMs);
        return now < blockedUntil || timestamps.size() >= maxFailures;
      }

      synchronized void recordFailure(long now, long windowMs, int maxFailures, long cooldownMs) {
        prune(now, windowMs);
        timestamps.addLast(now);
        while (timestamps.size() > maxFailures + 1) {
          timestamps.removeFirst();
        }
        lastTouched = now;
        if (timestamps.size() >= maxFailures && cooldownMs > 0L) {
          blockedUntil = Math.max(blockedUntil, now + cooldownMs);
        }
      }

      synchronized boolean isExpired(long now, long windowMs) {
        prune(now, windowMs);
        return timestamps.isEmpty() && now >= blockedUntil && (now - lastTouched) >= windowMs;
      }

      synchronized long lastTouched() {
        return lastTouched;
      }

      private void prune(long now, long windowMs) {
        while (!timestamps.isEmpty() && (now - timestamps.peekFirst()) >= windowMs) {
          timestamps.removeFirst();
        }
      }
    }
  }
}
