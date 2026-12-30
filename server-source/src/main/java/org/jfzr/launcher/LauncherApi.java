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
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Objects;
import java.util.StringJoiner;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.function.LongSupplier;
import org.jfzr.game.GameContext;
import org.slf4j.LoggerFactory;

public final class LauncherApi implements AutoCloseable {
  private static final int SLOW_HASH_PERMITS = 2;
  private static volatile LauncherApi active;
  private final HttpServer server;
  private final ExecutorService executor = Executors.newFixedThreadPool(4);
  private final Semaphore slowHashPermits = new Semaphore(SLOW_HASH_PERMITS);
  private final BackoffTracker backoff;
  private final GameContext ctx;
  private final String secret;
  private final ConcurrentMap<String, LauncherApi.Credential> sessions = new ConcurrentHashMap<>();
  private final ConcurrentMap<String, LauncherApi.Credential> tickets = new ConcurrentHashMap<>();
  private final ConcurrentMap<String, String> localLaunches = new ConcurrentHashMap<>();

  public LauncherApi(GameContext inputCtx) throws Exception {
    this(inputCtx, System::currentTimeMillis);
  }

  public LauncherApi(GameContext inputCtx, LongSupplier clockMillis) throws Exception {
    this.ctx = inputCtx;
    this.backoff = new BackoffTracker(Objects.requireNonNull(clockMillis, "clockMillis"));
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

  public BackoffTracker backoffTracker() {
    return this.backoff;
  }

  public static boolean accept(String acceptKey, String inputAcceptKey) {
    LauncherApi launcherApi = active;
    if (launcherApi == null) {
      return !Boolean.getBoolean("jfzr.launcher.enabled");
    } else {
      String key = inputAcceptKey.replace("\u0000", "");
      LauncherApi.Credential credential = launcherApi.tickets.get(key);
      if (credential != null
          && credential.expires() > System.currentTimeMillis()
          && credential.account().equals(acceptKey)
          && launcherApi.tickets.remove(key, credential)) {
        launcherApi.localLaunches.remove(acceptKey, key);

        try {
          return launcherApi.accountsEnabled(acceptKey);
        } catch (Exception failure) {
          return false;
        }
      } else {
        return false;
      }
    }
  }

  public static boolean acceptNativeLogon(
      String acceptNativeLogonKey, String inputAcceptNativeLogonKey, boolean enabled) {
    LauncherApi launcherApi = active;
    if (launcherApi == null) {
      return !Boolean.getBoolean("jfzr.launcher.enabled");
    } else if (!inputAcceptNativeLogonKey.isEmpty()) {
      return accept(acceptNativeLogonKey, inputAcceptNativeLogonKey);
    } else if (!enabled) {
      return false;
    } else {
      String text = launcherApi.localLaunches.remove(acceptNativeLogonKey);
      return text != null && accept(acceptNativeLogonKey, text);
    }
  }

  private String issue(
      ConcurrentMap<String, LauncherApi.Credential> concurrentMap, String issueKey, long issueId) {
    long currentTimeMillis = System.currentTimeMillis();
    concurrentMap
        .entrySet()
        .removeIf(
            entry -> ((LauncherApi.Credential) entry.getValue()).expires() < currentTimeMillis);
    if (concurrentMap.size() > 4096) {
      throw new IllegalArgumentException("登录请求过多，请稍后重试");
    } else {
      byte[] buffer = new byte[32];
      new SecureRandom().nextBytes(buffer);
      String formatHex = HexFormat.of().formatHex(buffer);
      concurrentMap.put(
          formatHex, new LauncherApi.Credential(issueKey, currentTimeMillis + issueId));
      return formatHex;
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
        handleRegister(httpExchange, launcherAccounts, lookup);
        return;
      case "/api/login":
        handleLogin(httpExchange, launcherAccounts, lookup);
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
    LauncherApi.Credential credential = this.sessions.get(lookup.getOrDefault("session", ""));
    if (credential != null
        && credential.expires() >= System.currentTimeMillis()
        && this.accountsEnabled(credential.account())) {
      String currentIssue = this.issue(this.tickets, credential.account(), 300000L);
      this.localLaunches.entrySet().removeIf(entry -> !this.tickets.containsKey(entry.getValue()));
      String currentText = this.localLaunches.put(credential.account(), currentIssue);
      if (currentText != null) {
        this.tickets.remove(currentText);
      }

      reply(httpExchange, 200, "ticket", currentIssue);
      return;
    }

    reply(httpExchange, 401, "error", "登录已过期，请重新登录");
    return;
  }

  private boolean accountsEnabled(String accountsEnabledKey) throws Exception {
    boolean enabled;
    try (Connection connection = this.ctx.database().open();
        PreparedStatement findAccount =
            connection.prepareStatement("SELECT banned FROM account WHERE login=?"); ) {
      findAccount.setString(1, accountsEnabledKey);

      try (ResultSet rows = findAccount.executeQuery()) {
        enabled = rows.next() && rows.getInt(1) == 0;
      }
    }

    return enabled;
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
    this.backoff.clear();
  }

  private void handleRegister(
      HttpExchange httpExchange, LauncherAccounts accounts, HashMap<String, String> lookup)
      throws Exception {
    String account = lookup.getOrDefault("account", "");
    String remoteIp = remoteIp(httpExchange);
    if (!allowSlowHash(httpExchange, remoteIp, account)) {
      return;
    }
    try {
      accounts.register(account, lookup.getOrDefault("password", ""));
      this.backoff.clearLogin(remoteIp, account);
      reply(httpExchange, 200, "message", "注册成功，请登录");
    } catch (IllegalArgumentException failure) {
      this.backoff.recordFailure(remoteIp, account);
      throw failure;
    } finally {
      this.slowHashPermits.release();
    }
  }

  private void handleLogin(
      HttpExchange httpExchange, LauncherAccounts accounts, HashMap<String, String> lookup)
      throws Exception {
    String account = lookup.getOrDefault("account", "");
    String remoteIp = remoteIp(httpExchange);
    if (!allowSlowHash(httpExchange, remoteIp, account)) {
      return;
    }
    try {
      LauncherAccounts.AuthResult result =
          accounts.authenticateDetailed(account, lookup.getOrDefault("password", ""));
      if (result.authenticated()) {
        this.backoff.clearLogin(remoteIp, account);
        String session = this.issue(this.sessions, account, 86400000L);
        reply(httpExchange, 200, "session", session, "account", account);
        return;
      }
      this.backoff.recordFailure(remoteIp, account);
      reply(httpExchange, 401, "error", result.message());
    } finally {
      this.slowHashPermits.release();
    }
  }

  private boolean allowSlowHash(HttpExchange httpExchange, String remoteIp, String account)
      throws Exception {
    long retryAfter = this.backoff.retryAfterSeconds(remoteIp, account);
    if (retryAfter > 0L) {
      httpExchange.getResponseHeaders().set("Retry-After", Long.toString(retryAfter));
      reply(httpExchange, 429, "error", "Too many authentication attempts. Please retry later.");
      return false;
    }
    if (!this.slowHashPermits.tryAcquire()) {
      httpExchange.getResponseHeaders().set("Retry-After", "1");
      reply(httpExchange, 429, "error", "Authentication service busy. Please retry shortly.");
      return false;
    }
    return true;
  }

  private static String remoteIp(HttpExchange httpExchange) {
    InetSocketAddress remote = httpExchange.getRemoteAddress();
    return (remote == null || remote.getAddress() == null)
        ? "unknown"
        : remote.getAddress().getHostAddress();
  }

  public static final class BackoffTracker {
    public static final int MAX_ENTRIES = 4096;
    public static final int LOGIN_FAILURE_THRESHOLD = 5;
    public static final int IP_FAILURE_THRESHOLD = 15;
    public static final long BASE_BACKOFF_MS = 2_000L;
    public static final long MAX_BACKOFF_MS = 60_000L;
    public static final long IDLE_TTL_MS = 900_000L;

    private final LongSupplier clockMillis;
    private final LinkedHashMap<String, Entry> ipEntries = new LinkedHashMap<>();
    private final LinkedHashMap<String, Entry> ipLoginEntries = new LinkedHashMap<>();

    public BackoffTracker(LongSupplier clockMillis) {
      this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
    }

    public synchronized long retryAfterSeconds(String remoteIp, String login) {
      long now = this.clockMillis.getAsLong();
      String ipKey = (remoteIp == null || remoteIp.isBlank()) ? "unknown" : remoteIp;
      long ipWait = remainingLockMs(this.ipEntries, ipKey, now);
      long loginWait = remainingLockMs(this.ipLoginEntries, loginKey(ipKey, login), now);
      long waitMs = Math.max(ipWait, loginWait);
      return waitMs <= 0L ? 0L : (waitMs + 999L) / 1000L;
    }

    public synchronized void recordFailure(String remoteIp, String login) {
      long now = this.clockMillis.getAsLong();
      String ipKey = (remoteIp == null || remoteIp.isBlank()) ? "unknown" : remoteIp;
      recordOnTable(this.ipEntries, ipKey, IP_FAILURE_THRESHOLD, now);
      recordOnTable(this.ipLoginEntries, loginKey(ipKey, login), LOGIN_FAILURE_THRESHOLD, now);
    }

    public synchronized void clearLogin(String remoteIp, String login) {
      String ipKey = (remoteIp == null || remoteIp.isBlank()) ? "unknown" : remoteIp;
      this.ipLoginEntries.remove(loginKey(ipKey, login));
    }

    public synchronized void clear() {
      this.ipEntries.clear();
      this.ipLoginEntries.clear();
    }

    public synchronized int ipTableSize() {
      return this.ipEntries.size();
    }

    public synchronized int loginTableSize() {
      return this.ipLoginEntries.size();
    }

    private static long remainingLockMs(LinkedHashMap<String, Entry> table, String key, long now) {
      Entry entry = table.get(key);
      if (entry == null) {
        return 0L;
      }
      if (entry.expiresAt <= now) {
        table.remove(key);
        return 0L;
      }
      return Math.max(0L, entry.lockedUntil - now);
    }

    private static void recordOnTable(
        LinkedHashMap<String, Entry> table, String key, int threshold, long now) {
      Entry existing = table.remove(key);
      int failures = (existing == null || existing.expiresAt <= now) ? 1 : existing.failures + 1;
      long lockedUntil = 0L;
      if (failures >= threshold) {
        long backoffMs = Math.min(MAX_BACKOFF_MS, BASE_BACKOFF_MS << Math.min(5, failures - threshold));
        lockedUntil = now + backoffMs;
      }
      if (table.size() >= MAX_ENTRIES) {
        table.values().removeIf(entry -> entry.expiresAt <= now);
      }
      if (table.size() >= MAX_ENTRIES) {
        table.remove(table.keySet().iterator().next());
      }
      table.put(key, new Entry(failures, lockedUntil, Math.max(lockedUntil, now + IDLE_TTL_MS)));
    }

    private static String loginKey(String ipKey, String login) {
      return ipKey + "|" + (login == null ? "" : login.trim().toLowerCase(Locale.ROOT));
    }

    private record Entry(int failures, long lockedUntil, long expiresAt) {}
  }

  private static record Credential(String account, long expires) {}
}
