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
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.StringJoiner;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.function.LongSupplier;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.game.GameContext;
import org.jfzr.session.SessionManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class LauncherApi implements AutoCloseable {
  public static final String ADMIN_TOKEN_HEADER = "X-JFZR-Admin-Token";
  public static final String ADMIN_TOKEN_PROP = "jfzr.launcher.adminToken";
  public static final String ADMIN_TOKEN_ENV = "JFZR_LAUNCHER_ADMIN_TOKEN";
  public static final int MAX_BACKOFF_ENTRIES = 4096;
  public static final int ACCOUNT_FAILURE_THRESHOLD = 5;
  public static final int IP_FAILURE_THRESHOLD = 15;
  public static final long BASE_BACKOFF_MS = 2_000L;
  public static final long MAX_BACKOFF_MS = 60_000L;
  public static final long BACKOFF_IDLE_TTL_MS = 15 * 60_000L;
  private static final int AUTH_CONCURRENCY_PERMITS = 2;

  private static final Logger log = LoggerFactory.getLogger(LauncherApi.class);
  private static final SecureRandom RANDOM = new SecureRandom();
  private static volatile LauncherApi active;
  private final HttpServer server;
  private final ExecutorService executor = Executors.newFixedThreadPool(4);
  private final Database db;
  private final String secret;
  private final GameContext ctx;
  private final String adminToken;
  private final Runnable shutdownAction;
  private final LongSupplier clockMillis;
  private final Semaphore authSlots = new Semaphore(AUTH_CONCURRENCY_PERMITS);
  private final BackoffTable ipBackoff = new BackoffTable(MAX_BACKOFF_ENTRIES, IP_FAILURE_THRESHOLD);
  private final BackoffTable accountBackoff =
      new BackoffTable(MAX_BACKOFF_ENTRIES, ACCOUNT_FAILURE_THRESHOLD);
  private final ConcurrentMap<String, LauncherApi.Credential> sessions = new ConcurrentHashMap<>();
  private final ConcurrentMap<String, LauncherApi.Credential> tickets = new ConcurrentHashMap<>();
  private final ConcurrentMap<String, String> localLaunches = new ConcurrentHashMap<>();

  public LauncherApi(GameContext inputCtx) throws Exception {
    this(inputCtx, () -> System.exit(0));
  }

  public LauncherApi(GameContext inputCtx, Runnable shutdownAction) throws Exception {
    this(
        Objects.requireNonNull(inputCtx, "ctx"),
        inputCtx.database(),
        System::currentTimeMillis,
        shutdownAction);
  }

  public LauncherApi(Database inputDb, LongSupplier inputClockMillis) throws Exception {
    this(
        null,
        Objects.requireNonNull(inputDb, "db"),
        Objects.requireNonNull(inputClockMillis, "clockMillis"),
        () -> System.exit(0));
  }

  private LauncherApi(
      GameContext inputCtx,
      Database inputDb,
      LongSupplier inputClockMillis,
      Runnable shutdownAction)
      throws Exception {
    this.ctx = inputCtx;
    this.db = inputDb;
    this.clockMillis = inputClockMillis;
    this.shutdownAction = shutdownAction != null ? shutdownAction : () -> System.exit(0);
    this.secret =
        Files.readString(Path.of(System.getProperty("jfzr.launcher.key", "data/launcher.key")))
            .trim();
    if (this.secret.length() < 40) {
      throw new IllegalStateException("Invalid launcher control key");
    }
    this.adminToken = resolveAdminToken(this.secret);
    this.server =
        HttpServer.create(
            new InetSocketAddress("127.0.0.1", Integer.getInteger("jfzr.launcher.port", 39039)),
            8);
    this.server.setExecutor(this.executor);
    this.server.createContext("/api/", this::handle);
    active = this;
    this.server.start();
  }

  public String adminToken() {
    return this.adminToken;
  }

  private static String resolveAdminToken(String controlSecret) {
    String configured = System.getProperty(ADMIN_TOKEN_PROP);
    if (configured == null || configured.isBlank()) {
      configured = System.getenv(ADMIN_TOKEN_ENV);
    }
    if (configured != null) {
      String trimmed = configured.trim();
      if (!trimmed.isEmpty() && !constantTimeEquals(controlSecret, trimmed)) {
        return trimmed;
      }
    }
    byte[] buffer = new byte[32];
    RANDOM.nextBytes(buffer);
    return HexFormat.of().formatHex(buffer);
  }

  private static boolean constantTimeEquals(String expected, String actual) {
    return MessageDigest.isEqual(
        expected.getBytes(StandardCharsets.UTF_8),
        Objects.toString(actual, "").getBytes(StandardCharsets.UTF_8));
  }

  public static boolean accept(String acceptKey, String inputAcceptKey) {
    LauncherApi launcherApi = active;
    if (launcherApi == null) {
      return !Boolean.getBoolean("jfzr.launcher.enabled");
    }
    if (acceptKey == null || inputAcceptKey == null) {
      return false;
    }
    String key = inputAcceptKey.replace("\u0000", "");
    LauncherApi.Credential credential = launcherApi.tickets.get(key);
    if (credential == null
        || credential.expires() <= System.currentTimeMillis()
        || !credential.account().equalsIgnoreCase(acceptKey)
        || !launcherApi.tickets.remove(key, credential)) {
      return false;
    }
    launcherApi.localLaunches.remove(SessionManager.accountKey(credential.account()), key);
    try {
      return launcherApi.accountsEnabled(credential.account());
    } catch (Exception failure) {
      log.error("Launcher ticket account verification failed for {}", credential.account(), failure);
      return false;
    }
  }

  public static boolean acceptNativeLogon(
      String acceptNativeLogonKey, String inputAcceptNativeLogonKey, boolean enabled) {
    LauncherApi launcherApi = active;
    if (launcherApi == null) {
      return !Boolean.getBoolean("jfzr.launcher.enabled");
    }
    if (acceptNativeLogonKey == null || inputAcceptNativeLogonKey == null) {
      return false;
    }
    if (!inputAcceptNativeLogonKey.isEmpty()) {
      return accept(acceptNativeLogonKey, inputAcceptNativeLogonKey);
    }
    if (!enabled) {
      return false;
    }
    String text = launcherApi.localLaunches.remove(SessionManager.accountKey(acceptNativeLogonKey));
    return text != null && accept(acceptNativeLogonKey, text);
  }

  private String issue(
      ConcurrentMap<String, LauncherApi.Credential> concurrentMap, String issueKey, long issueId) {
    long currentTimeMillis = System.currentTimeMillis();
    concurrentMap.entrySet().removeIf(entry -> entry.getValue().expires() < currentTimeMillis);
    if (concurrentMap.size() > 4096) {
      throw new IllegalArgumentException("登录请求过多，请稍后重试");
    }
    byte[] buffer = new byte[32];
    RANDOM.nextBytes(buffer);
    String formatHex = HexFormat.of().formatHex(buffer);
    concurrentMap.put(
        formatHex, new LauncherApi.Credential(issueKey, currentTimeMillis + issueId));
    return formatHex;
  }

  private void handle(HttpExchange httpExchange) {
    try {
      try {
        route(httpExchange);
      } catch (IllegalArgumentException illegalArgumentException) {
        safeReply(httpExchange, 400, illegalArgumentException.getMessage());
      } catch (Exception failure) {
        log.error("Launcher API failed", failure);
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

    if (!constantTimeEquals(
        this.secret, httpExchange.getRequestHeaders().getFirst("X-JFZR-Control"))) {
      reply(httpExchange, 403, "error", "启动器凭据无效");
      return;
    }

    if (path.equals("/api/status") && httpExchange.getRequestMethod().equals("GET")) {
      try (Connection connection = this.db.open()) {
        reply(
            httpExchange, 200, "status", "ready",
            "multiplier", ExperiencePolicy.get(connection),
            "pid", ProcessHandle.current().pid());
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

    HashMap<String, String> lookup = parseForm(nBytes);
    handlePost(httpExchange, path, lookup);
  }

  private static HashMap<String, String> parseForm(byte[] nBytes) {
    HashMap<String, String> lookup = new HashMap<>();
    for (String text : new String(nBytes, StandardCharsets.UTF_8).split("&")) {
      String[] split = text.split("=", 2);
      if (split.length == 2) {
        lookup.put(
            URLDecoder.decode(split[0], StandardCharsets.UTF_8),
            URLDecoder.decode(split[1], StandardCharsets.UTF_8));
      }
    }
    return lookup;
  }

  private void handlePost(HttpExchange httpExchange, String path, HashMap<String, String> lookup)
      throws Exception {
    LauncherAccounts launcherAccounts = new LauncherAccounts(this.db);
    switch (path) {
      case "/api/register" -> handleRegister(httpExchange, lookup, launcherAccounts);
      case "/api/login" -> handleLogin(httpExchange, lookup, launcherAccounts);
      case "/api/ticket" -> replyWithTicket(httpExchange, lookup);
      case "/api/experience" -> handleExperience(httpExchange, lookup);
      case "/api/shutdown" -> handleShutdown(httpExchange);
      default -> reply(httpExchange, 404, "error", "接口不存在");
    }
  }

  private boolean acquireAuthGuard(HttpExchange httpExchange, String remoteIp, String account)
      throws Exception {
    long retryAfter = checkRateLimitSeconds(remoteIp, account);
    if (retryAfter > 0L) {
      replyRateLimited(httpExchange, retryAfter);
      return false;
    }
    if (!this.authSlots.tryAcquire()) {
      replyRateLimited(httpExchange, 1L);
      return false;
    }
    return true;
  }

  private void handleRegister(
      HttpExchange httpExchange, HashMap<String, String> lookup, LauncherAccounts launcherAccounts)
      throws Exception {
    String remoteIp = remoteIp(httpExchange);
    String account = lookup.getOrDefault("account", "");
    if (!acquireAuthGuard(httpExchange, remoteIp, account)) {
      return;
    }
    try {
      launcherAccounts.register(account, lookup.getOrDefault("password", ""));
      clearAccountFailure(remoteIp, account);
      reply(httpExchange, 200, "message", "注册成功，请登录");
    } catch (IllegalArgumentException invalid) {
      recordAuthFailure(remoteIp, account);
      throw invalid;
    } finally {
      this.authSlots.release();
    }
  }

  private void handleLogin(
      HttpExchange httpExchange, HashMap<String, String> lookup, LauncherAccounts launcherAccounts)
      throws Exception {
    String remoteIp = remoteIp(httpExchange);
    String currentAccount = lookup.getOrDefault("account", "");
    if (!acquireAuthGuard(httpExchange, remoteIp, currentAccount)) {
      return;
    }
    try {
      LauncherAccounts.AuthOutcome outcome =
          launcherAccounts.authenticateDetailed(
              currentAccount, lookup.getOrDefault("password", ""));
      if (outcome.authenticated()) {
        String canonicalAccount = resolveCanonicalLogin(currentAccount);
        if (canonicalAccount == null) {
          recordAuthFailure(remoteIp, currentAccount);
          reply(httpExchange, 401, "error", "账号或密码错误，或账号已停用");
          return;
        }
        clearAccountFailure(remoteIp, currentAccount);
        reply(
            httpExchange,
            200,
            "session",
            this.issue(this.sessions, canonicalAccount, 86400000L),
            "account",
            canonicalAccount);
        return;
      }
      recordAuthFailure(remoteIp, currentAccount);
      reply(httpExchange, 401, "error", outcome.message());
    } finally {
      this.authSlots.release();
    }
  }

  public long checkRateLimitSeconds(String remoteIp, String login) {
    long now = this.clockMillis.getAsLong();
    long ipRetry = this.ipBackoff.retryAfterSeconds(normalizeIp(remoteIp), now);
    long accountRetry = this.accountBackoff.retryAfterSeconds(accountKey(remoteIp, login), now);
    return Math.max(ipRetry, accountRetry);
  }

  public void recordAuthFailure(String remoteIp, String login) {
    long now = this.clockMillis.getAsLong();
    this.ipBackoff.recordFailure(normalizeIp(remoteIp), now);
    this.accountBackoff.recordFailure(accountKey(remoteIp, login), now);
  }

  public void clearAccountFailure(String remoteIp, String login) {
    this.accountBackoff.clear(accountKey(remoteIp, login));
  }

  public int ipBackoffSize() {
    return this.ipBackoff.size();
  }

  public int accountBackoffSize() {
    return this.accountBackoff.size();
  }

  private static String normalizeIp(String remoteIp) {
    return remoteIp == null || remoteIp.isBlank() ? "unknown" : remoteIp.trim();
  }

  private static String accountKey(String remoteIp, String login) {
    return normalizeIp(remoteIp) + "|" + Objects.toString(login, "").trim().toLowerCase(Locale.ROOT);
  }

  private static String remoteIp(HttpExchange exchange) {
    InetSocketAddress remote = exchange.getRemoteAddress();
    if (remote == null) {
      return "unknown";
    }
    if (remote.getAddress() != null) {
      return remote.getAddress().getHostAddress();
    }
    return normalizeIp(remote.getHostString());
  }

  private static void replyRateLimited(HttpExchange httpExchange, long retryAfterSeconds)
      throws Exception {
    long headerSeconds = Math.max(1L, retryAfterSeconds);
    httpExchange.getResponseHeaders().set("Retry-After", Long.toString(headerSeconds));
    reply(httpExchange, 429, "error", "Too many authentication attempts. Please retry later.");
  }

  private void handleExperience(HttpExchange httpExchange, HashMap<String, String> lookup)
      throws Exception {
    String sourceIp = remoteIp(httpExchange);
    if (!verifyAdminToken(httpExchange, "/api/experience", sourceIp)) {
      return;
    }
    int currentMultiplier = Integer.parseInt(lookup.getOrDefault("multiplier", "0"));
    int oldMultiplier;
    try (Connection currentConnection = this.db.open()) {
      oldMultiplier =
          ExperiencePolicy.setMultiplier(currentConnection, currentMultiplier, sourceIp);
    }
    log.info(
        "AUDIT launcher_experience_updated sourceIp={} oldMultiplier={} newMultiplier={} timestamp={}",
        sourceIp,
        oldMultiplier,
        currentMultiplier,
        Instant.now());
    reply(httpExchange, 200, "multiplier", currentMultiplier);
  }

  private void handleShutdown(HttpExchange httpExchange) throws Exception {
    String sourceIp = remoteIp(httpExchange);
    if (!verifyAdminToken(httpExchange, "/api/shutdown", sourceIp)) {
      return;
    }
    log.info("AUDIT launcher_shutdown_requested sourceIp={} timestamp={}", sourceIp, Instant.now());
    reply(httpExchange, 200, "message", "服务端正在关闭");
    Thread.ofPlatform()
        .start(
            () -> {
              try {
                Thread.sleep(250L);
              } catch (InterruptedException interruptedException) {
                Thread.currentThread().interrupt();
              }
              this.shutdownAction.run();
            });
  }

  private boolean verifyAdminToken(HttpExchange httpExchange, String path, String sourceIp)
      throws Exception {
    String provided = httpExchange.getRequestHeaders().getFirst(ADMIN_TOKEN_HEADER);
    if (constantTimeEquals(this.adminToken, provided)) {
      return true;
    }
    log.warn(
        "AUDIT launcher_admin_denied path={} sourceIp={} timestamp={}",
        path,
        sourceIp,
        Instant.now());
    reply(httpExchange, 403, "error", "缺少或无效的管理控制令牌");
    return false;
  }

  private void replyWithTicket(HttpExchange httpExchange, HashMap<String, String> lookup)
      throws Exception {
    String sessionToken = lookup.getOrDefault("session", "");
    LauncherApi.Credential credential = this.sessions.get(sessionToken);
    if (credential == null || credential.expires() < System.currentTimeMillis()) {
      if (credential != null) {
        this.sessions.remove(sessionToken, credential);
      }
      reply(httpExchange, 401, "error", "登录已过期，请重新登录");
      return;
    }
    if (!this.accountsEnabled(credential.account())) {
      this.sessions.remove(sessionToken, credential);
      reply(httpExchange, 403, "error", "账号已停用或被封禁");
      return;
    }
    String currentIssue = this.issue(this.tickets, credential.account(), 300000L);
    this.localLaunches.entrySet().removeIf(entry -> !this.tickets.containsKey(entry.getValue()));
    String launchKey = credential.account().toLowerCase(Locale.ROOT);
    String currentText = this.localLaunches.put(launchKey, currentIssue);
    if (currentText != null) {
      this.tickets.remove(currentText);
    }
    reply(httpExchange, 200, "ticket", currentIssue);
  }

  private String resolveCanonicalLogin(String login) throws Exception {
    if (login == null || login.isBlank()) {
      return null;
    }
    try (Connection connection = this.db.open();
        PreparedStatement findAccount =
            connection.prepareStatement(
                "SELECT login FROM account WHERE LOWER(login) = LOWER(?)")) {
      findAccount.setString(1, login);
      try (ResultSet rows = findAccount.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  private boolean accountsEnabled(String accountsEnabledKey) throws Exception {
    if (accountsEnabledKey == null || accountsEnabledKey.isBlank()) {
      return false;
    }
    if (FairPlayBanStore.activeBan(this.db, accountsEnabledKey, 0L, "") != null) {
      return false;
    }
    try (Connection connection = this.db.open();
        PreparedStatement findAccount =
            connection.prepareStatement(
                "SELECT banned FROM account WHERE LOWER(login) = LOWER(?)")) {
      findAccount.setString(1, accountsEnabledKey);
      try (ResultSet rows = findAccount.executeQuery()) {
        return rows.next() && rows.getInt(1) == 0;
      }
    }
  }

  private static String quote(String quoteKey) {
    StringBuilder textBuilder = new StringBuilder("\"");
    for (char character : quoteKey.toCharArray()) {
      switch (character) {
        case '\t' -> textBuilder.append("\\t");
        case '\n' -> textBuilder.append("\\n");
        case '\r' -> textBuilder.append("\\r");
        case '"' -> textBuilder.append("\\\"");
        case '\\' -> textBuilder.append("\\\\");
        default -> textBuilder.append(
            character < ' ' ? String.format("\\u%04x", (int) character) : character);
      }
    }
    return textBuilder.append('"').toString();
  }

  private static void reply(HttpExchange httpExchange, int replyIndex, Object... arguments)
      throws Exception {
    StringJoiner stringJoiner = new StringJoiner(",", "{", "}");
    for (int idx = 0; idx < arguments.length; idx += 2) {
      Object val = arguments[idx + 1];
      String rendered = val instanceof Number ? val.toString() : quote(val.toString());
      stringJoiner.add(quote(arguments[idx].toString()) + ":" + rendered);
    }
    byte[] payload = stringJoiner.toString().getBytes(StandardCharsets.UTF_8);
    httpExchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
    httpExchange.getResponseHeaders().set("Cache-Control", "no-store");
    httpExchange.sendResponseHeaders(replyIndex, payload.length);
    httpExchange.getResponseBody().write(payload);
  }

  private static void safeReply(
      HttpExchange httpExchange, int safeReplyIndex, String safeReplyKey) {
    try {
      reply(httpExchange, safeReplyIndex, "error", Objects.toString(safeReplyKey, "无效请求"));
    } catch (Exception failure) {
      log.debug("Failed to write launcher error reply", failure);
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
    this.ipBackoff.clearAll();
    this.accountBackoff.clearAll();
  }

  private static record Credential(String account, long expires) {}

  private static record BackoffState(int failures, long lockedUntilMs, long lastUpdatedMs) {
    boolean isExpired(long nowMs) {
      return nowMs >= lockedUntilMs && (nowMs - lastUpdatedMs) >= BACKOFF_IDLE_TTL_MS;
    }
  }

  private static final class BackoffTable {
    private final int maxEntries;
    private final int threshold;
    private final LinkedHashMap<String, BackoffState> entries = new LinkedHashMap<>();

    BackoffTable(int maxEntries, int threshold) {
      this.maxEntries = maxEntries;
      this.threshold = threshold;
    }

    synchronized long retryAfterSeconds(String key, long nowMs) {
      BackoffState state = this.entries.get(key);
      if (state == null) {
        return 0L;
      }
      if (state.isExpired(nowMs)) {
        this.entries.remove(key);
        return 0L;
      }
      long remainingMs = state.lockedUntilMs() - nowMs;
      return remainingMs > 0L ? (remainingMs + 999L) / 1000L : 0L;
    }

    synchronized void recordFailure(String key, long nowMs) {
      BackoffState previous = this.entries.remove(key);
      int nextFailures =
          previous == null || previous.isExpired(nowMs) ? 1 : previous.failures() + 1;
      long lockedUntilMs = 0L;
      if (nextFailures >= this.threshold) {
        int shift = Math.min(nextFailures - this.threshold, 10);
        long backoffMs = Math.min(MAX_BACKOFF_MS, BASE_BACKOFF_MS << shift);
        lockedUntilMs = nowMs + backoffMs;
      }
      evictIfNeeded(nowMs);
      this.entries.put(key, new BackoffState(nextFailures, lockedUntilMs, nowMs));
    }

    synchronized void clear(String key) {
      this.entries.remove(key);
    }

    synchronized void clearAll() {
      this.entries.clear();
    }

    synchronized int size() {
      return this.entries.size();
    }

    private void evictIfNeeded(long nowMs) {
      if (this.entries.size() < this.maxEntries) {
        return;
      }
      this.entries.values().removeIf(state -> state.isExpired(nowMs));
      Iterator<Map.Entry<String, BackoffState>> it = this.entries.entrySet().iterator();
      while (this.entries.size() >= this.maxEntries && it.hasNext()) {
        it.next();
        it.remove();
      }
    }
  }
}
