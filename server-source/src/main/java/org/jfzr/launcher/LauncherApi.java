// 【模块职责】提供自有启动器入口及登录会话交接。
// 【上游入口与下游输出】本机启动器提交受支持请求，接口完成启动阶段的票据交接。
// 【线程模型与不变量】请求和运行会话按约定分离；一次合法交接须绑定原账户。
// 【安全修改指南（供人类与轻量 AI 阅读）】用隔离启动器夹具验证成功启动及会话关闭。
package org.jfzr.launcher;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.StringJoiner;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.game.GameContext;
import org.slf4j.LoggerFactory;

public final class LauncherApi implements AutoCloseable {
  private static final SecureRandom SECURE_RANDOM = new SecureRandom();
  private static final int MAX_GLOBAL_CREDENTIALS = 4096;
  private static final int DEFAULT_MAX_SESSIONS_PER_ACCOUNT = 1;
  private static final int MIN_SESSIONS_PER_ACCOUNT = 1;
  private static final int MAX_SESSIONS_PER_ACCOUNT_LIMIT = 8;
  private static final String MAX_SESSIONS_PROP = "jfzr.launcher.maxSessionsPerAccount";
  private static volatile LauncherApi active;
  private final HttpServer server;
  private final ExecutorService executor = Executors.newFixedThreadPool(4);
  private final GameContext ctx;
  private final String secret;
  private final Object sessionIssueLock = new Object();
  private long lastIssuedAt;
  private final ConcurrentMap<String, LauncherApi.Credential> sessions = new ConcurrentHashMap<>();
  private final ConcurrentMap<String, LauncherApi.Credential> tickets = new ConcurrentHashMap<>();
  private final ConcurrentMap<String, String> localLaunches = new ConcurrentHashMap<>();

  public LauncherApi(GameContext inputCtx) throws Exception {
    this.ctx = inputCtx;
    this.secret =
        Files.readString(Path.of(System.getProperty("jfzr.launcher.key", "data/launcher.key")))
            .trim();
    if (this.secret.length() < 40) {
      throw new IllegalStateException("Invalid launcher control key");
    } else {
      this.server =
          HttpServer.create(
              new InetSocketAddress("127.0.0.1", Integer.getInteger("jfzr.launcher.port", 39039)),
              8);
      this.server.setExecutor(this.executor);
      this.server.createContext("/api/", this::handle);
      active = this;
      this.server.start();
    }
  }

  public static boolean accept(String acceptKey, String inputAcceptKey) {
    LauncherApi launcherApi = active;
    if (launcherApi == null) {
      return !Boolean.getBoolean("jfzr.launcher.enabled");
    }
    String normalized = normalizeAccount(acceptKey);
    if (normalized.isEmpty() || inputAcceptKey == null) {
      return false;
    }
    String key = inputAcceptKey.replace("\u0000", "");
    LauncherApi.Credential credential = launcherApi.tickets.get(key);
    if (credential != null
        && credential.expires() > System.currentTimeMillis()
        && credential.normalizedAccount().equals(normalized)
        && launcherApi.tickets.remove(key, credential)) {
      launcherApi.localLaunches.remove(normalized, key);

      try {
        return launcherApi.accountsEnabled(credential.account());
      } catch (Exception failure) {
        return false;
      }
    }
    return false;
  }

  public static boolean acceptNativeLogon(
      String acceptNativeLogonKey, String inputAcceptNativeLogonKey, boolean enabled) {
    LauncherApi launcherApi = active;
    if (launcherApi == null) {
      return !Boolean.getBoolean("jfzr.launcher.enabled");
    }
    if (inputAcceptNativeLogonKey != null && !inputAcceptNativeLogonKey.isEmpty()) {
      return accept(acceptNativeLogonKey, inputAcceptNativeLogonKey);
    }
    if (!enabled) {
      return false;
    }
    String normalized = normalizeAccount(acceptNativeLogonKey);
    if (normalized.isEmpty()) {
      return false;
    }
    String text = launcherApi.localLaunches.remove(normalized);
    return text != null && accept(acceptNativeLogonKey, text);
  }

  public static void revokeAccount(String account) {
    LauncherApi launcherApi = active;
    if (launcherApi != null) {
      launcherApi.revokeAccountInternal(account);
    }
  }

  public void revokeAccountInternal(String account) {
    String normalized = normalizeAccount(account);
    if (normalized.isEmpty()) {
      return;
    }
    synchronized (this.sessionIssueLock) {
      this.sessions
          .entrySet()
          .removeIf(entry -> entry.getValue().normalizedAccount().equals(normalized));
      this.tickets
          .entrySet()
          .removeIf(entry -> entry.getValue().normalizedAccount().equals(normalized));
      this.localLaunches.remove(normalized);
    }
  }

  private static String normalizeAccount(String account) {
    return account == null ? "" : account.trim().toLowerCase(Locale.ROOT);
  }

  private static int maxSessionsPerAccount() {
    int configured = Integer.getInteger(MAX_SESSIONS_PROP, DEFAULT_MAX_SESSIONS_PER_ACCOUNT);
    return Math.max(
        MIN_SESSIONS_PER_ACCOUNT, Math.min(MAX_SESSIONS_PER_ACCOUNT_LIMIT, configured));
  }

  private String issueSession(String account) {
    String normalized = normalizeAccount(account);
    synchronized (this.sessionIssueLock) {
      return issueLocked(this.sessions, account, normalized, 86400000L, maxSessionsPerAccount());
    }
  }

  private String issueTicket(String account) {
    String normalized = normalizeAccount(account);
    synchronized (this.sessionIssueLock) {
      String token = issueLocked(this.tickets, account, normalized, 300000L, 1);
      this.localLaunches.entrySet().removeIf(entry -> !this.tickets.containsKey(entry.getValue()));
      String previous = this.localLaunches.put(normalized, token);
      if (previous != null && !previous.equals(token)) {
        this.tickets.remove(previous);
      }
      return token;
    }
  }

  private String issueLocked(
      ConcurrentMap<String, LauncherApi.Credential> store,
      String account,
      String normalized,
      long ttlMillis,
      int maxPerAccount) {
    long now = System.currentTimeMillis();
    store.entrySet().removeIf(entry -> entry.getValue().expires() < now);
    evictAccountExcess(store, normalized, maxPerAccount);
    if (store.size() >= MAX_GLOBAL_CREDENTIALS) {
      throw new IllegalArgumentException("登录请求过多，请稍后重试");
    }
    byte[] buffer = new byte[32];
    SECURE_RANDOM.nextBytes(buffer);
    String token = HexFormat.of().formatHex(buffer);
    long issuedAt = Math.max(now, this.lastIssuedAt + 1L);
    this.lastIssuedAt = issuedAt;
    store.put(token, new LauncherApi.Credential(account, normalized, issuedAt, now + ttlMillis));
    return token;
  }

  private static void evictAccountExcess(
      ConcurrentMap<String, LauncherApi.Credential> store, String normalized, int maxPerAccount) {
    while (true) {
      int count = 0;
      String oldestKey = null;
      long oldestIssuedAt = Long.MAX_VALUE;
      for (Map.Entry<String, LauncherApi.Credential> entry : store.entrySet()) {
        LauncherApi.Credential credential = entry.getValue();
        if (!credential.normalizedAccount().equals(normalized)) {
          continue;
        }
        count++;
        if (credential.issuedAt() < oldestIssuedAt) {
          oldestIssuedAt = credential.issuedAt();
          oldestKey = entry.getKey();
        }
      }
      if (count < maxPerAccount || oldestKey == null) {
        return;
      }
      store.remove(oldestKey);
    }
  }

  private void handle(HttpExchange httpExchange) {
    try {
      try {
        route(httpExchange);
      } catch (IllegalArgumentException illegalArgumentException) {
        safeReply(httpExchange, 400, illegalArgumentException.getMessage());
      } catch (Exception failure) {
        LoggerFactory.getLogger(LauncherApi.class).error("Launcher API failed", failure);
        safeReply(httpExchange, 500, "服务端操作失败，请查看日志");
      }
    } finally {
      httpExchange.close();
    }
  }

  private void route(HttpExchange httpExchange) throws Exception {
    String path = httpExchange.getRequestURI().getPath();
    if (httpExchange.getRequestHeaders().containsKey("Origin")) {
      reply(httpExchange, 403, "error", "拒绝浏览器跨站请求");
      return;
    }

    if (!MessageDigest.isEqual(
        this.secret.getBytes(StandardCharsets.UTF_8),
        Objects.toString(httpExchange.getRequestHeaders().getFirst("X-JFZR-Control"), "")
            .getBytes(StandardCharsets.UTF_8))) {
      reply(httpExchange, 403, "error", "启动器凭据无效");
      return;
    }

    if (path.equals("/api/status") && httpExchange.getRequestMethod().equals("GET")) {
      try (Connection connection = this.ctx.database().open()) {
        reply(
            httpExchange,
            200,
            "status",
            "ready",
            "multiplier",
            ExperiencePolicy.get(connection),
            "pid",
            ProcessHandle.current().pid());
        return;
      }
    }

    if (!httpExchange.getRequestMethod().equals("POST")) {
      reply(httpExchange, 405, "error", "需要 POST 请求");
      return;
    }

    byte[] nBytes = httpExchange.getRequestBody().readNBytes(4097);
    if (nBytes.length > 4096) {
      reply(httpExchange, 413, "error", "请求过大");
      return;
    }

    HashMap<String, String> lookup = new HashMap<>();

    for (String text : new String(nBytes, StandardCharsets.UTF_8).split("&")) {
      String[] split = text.split("=", 2);
      if (split.length == 2) {
        lookup.put(
            URLDecoder.decode(split[0], StandardCharsets.UTF_8),
            URLDecoder.decode(split[1], StandardCharsets.UTF_8));
      }
    }

    handlePost(httpExchange, path, lookup);
  }

  private void handlePost(HttpExchange httpExchange, String path, HashMap<String, String> lookup)
      throws Exception {
    LauncherAccounts launcherAccounts = new LauncherAccounts(this.ctx.database());
    switch (path) {
      case "/api/register":
        launcherAccounts.register(
            lookup.getOrDefault("account", ""), lookup.getOrDefault("password", ""));
        reply(httpExchange, 200, "message", "注册成功，请登录");
        return;
      case "/api/login":
        String canonicalAccount =
            launcherAccounts.authenticateCanonical(
                lookup.getOrDefault("account", ""), lookup.getOrDefault("password", ""));
        if (canonicalAccount != null) {
          reply(
              httpExchange,
              200,
              "session",
              this.issueSession(canonicalAccount),
              "account",
              canonicalAccount);
          return;
        }

        reply(httpExchange, 401, "error", "账号或密码错误，或账号已停用");
        return;
      case "/api/ticket":
        replyWithTicket(httpExchange, lookup);
        return;
      case "/api/experience":
        int currentMultiplier = Integer.parseInt(lookup.getOrDefault("multiplier", "0"));

        try (Connection currentConnection = this.ctx.database().open()) {
          ExperiencePolicy.set(currentConnection, currentMultiplier);
        }

        reply(httpExchange, 200, "multiplier", currentMultiplier);
        return;
      case "/api/shutdown":
        reply(httpExchange, 200, "message", "服务端正在关闭");
        Thread.ofPlatform()
            .start(
                () -> {
                  try {
                    Thread.sleep(250L);
                  } catch (InterruptedException interruptedException) {
                  }

                  System.exit(0);
                });
        return;
      default:
        reply(httpExchange, 404, "error", "接口不存在");
    }
  }

  private void replyWithTicket(HttpExchange httpExchange, HashMap<String, String> lookup)
      throws Exception {
    String sessionToken = lookup.getOrDefault("session", "");
    LauncherApi.Credential credential = this.sessions.get(sessionToken);
    if (credential == null) {
      reply(httpExchange, 401, "error", "登录已过期，请重新登录");
      return;
    }
    if (credential.expires() < System.currentTimeMillis()) {
      this.sessions.remove(sessionToken, credential);
      reply(httpExchange, 401, "error", "登录已过期，请重新登录");
      return;
    }
    if (!this.accountsEnabled(credential.account())) {
      this.sessions.remove(sessionToken, credential);
      reply(httpExchange, 401, "error", "登录已过期，请重新登录");
      return;
    }

    reply(httpExchange, 200, "ticket", this.issueTicket(credential.account()));
  }

  private boolean accountsEnabled(String accountsEnabledKey) throws Exception {
    String normalized = normalizeAccount(accountsEnabledKey);
    if (normalized.isEmpty()) {
      return false;
    }
    boolean enabled;
    try (Connection connection = this.ctx.database().open();
        PreparedStatement findAccount =
            connection.prepareStatement("SELECT banned FROM account WHERE LOWER(login)=?")) {
      findAccount.setString(1, normalized);

      try (ResultSet rows = findAccount.executeQuery()) {
        enabled = rows.next() && rows.getInt(1) == 0;
      }
    }

    if (!enabled || FairPlayBanStore.activeBan(this.ctx.database(), normalized, 0L, "") != null) {
      revokeAccountInternal(normalized);
      return false;
    }
    return true;
  }

  private static String quote(String quoteKey) {
    StringBuilder textBuilder = new StringBuilder("\"");

    for (char character : quoteKey.toCharArray()) {
      switch (character) {
        case '\t':
          textBuilder.append("\\t");
          break;
        case '\n':
          textBuilder.append("\\n");
          break;
        case '\r':
          textBuilder.append("\\r");
          break;
        case '"':
          textBuilder.append("\\\"");
          break;
        case '\\':
          textBuilder.append("\\\\");
          break;
        default:
          if (character < ' ') {
            textBuilder.append(String.format("\\u%04x", Integer.valueOf(character)));
          } else {
            textBuilder.append(character);
          }
      }
    }

    return textBuilder.append('"').toString();
  }

  private static void reply(HttpExchange httpExchange, int replyIndex, Object... arguments)
      throws Exception {
    StringJoiner stringJoiner = new StringJoiner(",", "{", "}");

    for (byte flag = 0; flag < arguments.length; flag += 2) {
      stringJoiner.add(
          quote(arguments[flag].toString())
              + ":"
              + (arguments[flag + 1] instanceof Number
                  ? arguments[flag + 1]
                  : quote(arguments[flag + 1].toString())));
    }

    byte[] payload = stringJoiner.toString().getBytes(StandardCharsets.UTF_8);
    httpExchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
    httpExchange.getResponseHeaders().set("Cache-Control", "no-store");
    httpExchange.sendResponseHeaders(replyIndex, (long) payload.length);
    httpExchange.getResponseBody().write(payload);
  }

  private static void safeReply(
      HttpExchange httpExchange, int safeReplyIndex, String safeReplyKey) {
    try {
      reply(httpExchange, safeReplyIndex, "error", Objects.toString(safeReplyKey, "无效请求"));
    } catch (Exception failure) {
    }
  }

  @Override
  public void close() {
    active = null;
    this.server.stop(0);
    this.executor.shutdownNow();
    this.sessions.clear();
    this.tickets.clear();
    this.localLaunches.clear();
  }

  private static record Credential(
      String account, String normalizedAccount, long issuedAt, long expires) {}
}
