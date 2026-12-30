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
import java.util.Objects;
import java.util.StringJoiner;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.game.GameContext;
import org.slf4j.LoggerFactory;

public final class LauncherApi implements AutoCloseable {
  private static final int MAX_CREDENTIALS = 4096;
  private static volatile LauncherApi active;
  private final HttpServer server;
  private final ExecutorService executor = Executors.newFixedThreadPool(4);
  private final GameContext ctx;
  private final String secret;
  private final SecureRandom random = new SecureRandom();
  private final Object credentialLock = new Object();
  private final ConcurrentMap<String, LauncherApi.Credential> sessions = new ConcurrentHashMap<>();
  private final ConcurrentMap<String, String> accountSessions = new ConcurrentHashMap<>();
  private final ConcurrentMap<String, LauncherApi.Credential> tickets = new ConcurrentHashMap<>();
  private final ConcurrentMap<String, String> localLaunches = new ConcurrentHashMap<>();
  private final Consumer<String> banListener = this::revokeAccountCredentials;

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
      FairPlayBanStore.addAccountBanListener(this.banListener);
      active = this;
      this.server.start();
    }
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
    String canonical = normalizeAccount(acceptKey);
    LauncherApi.Credential credential = launcherApi.tickets.get(key);
    if (credential == null
        || credential.expires() <= System.currentTimeMillis()
        || !normalizeAccount(credential.account()).equals(canonical)
        || !launcherApi.tickets.remove(key, credential)) {
      return false;
    }
    launcherApi.localLaunches.remove(canonical, key);
    try {
      return launcherApi.accountsEnabled(acceptKey);
    } catch (Exception failure) {
      LoggerFactory.getLogger(LauncherApi.class)
          .warn("Failed to verify launcher account during ticket accept", failure);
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
    String text = launcherApi.localLaunches.remove(normalizeAccount(acceptNativeLogonKey));
    return text != null && accept(acceptNativeLogonKey, text);
  }

  public void revokeAccountCredentials(String account) {
    String canonical = normalizeAccount(account);
    if (canonical.isEmpty()) {
      return;
    }
    synchronized (this.credentialLock) {
      String oldSession = this.accountSessions.remove(canonical);
      if (oldSession != null) {
        this.sessions.remove(oldSession);
      }
      String oldTicket = this.localLaunches.remove(canonical);
      if (oldTicket != null) {
        this.tickets.remove(oldTicket);
      }
      this.sessions
          .entrySet()
          .removeIf(entry -> normalizeAccount(entry.getValue().account()).equals(canonical));
      this.tickets
          .entrySet()
          .removeIf(entry -> normalizeAccount(entry.getValue().account()).equals(canonical));
    }
  }

  private static String normalizeAccount(String account) {
    return account == null ? "" : account.trim().toLowerCase(Locale.ROOT);
  }

  private String generateToken() {
    byte[] buffer = new byte[32];
    this.random.nextBytes(buffer);
    return HexFormat.of().formatHex(buffer);
  }

  private String issueSession(String account) {
    String canonical = normalizeAccount(account);
    synchronized (this.credentialLock) {
      String previousToken = this.accountSessions.remove(canonical);
      if (previousToken != null) {
        this.sessions.remove(previousToken);
      }
      long now = System.currentTimeMillis();
      this.sessions.entrySet().removeIf(entry -> entry.getValue().expires() < now);
      this.accountSessions.entrySet().removeIf(entry -> !this.sessions.containsKey(entry.getValue()));
      if (this.sessions.size() >= MAX_CREDENTIALS) {
        throw new IllegalArgumentException("登录请求过多，请稍后重试");
      }
      String token = generateToken();
      this.sessions.put(token, new LauncherApi.Credential(account, now + 86400000L));
      this.accountSessions.put(canonical, token);
      return token;
    }
  }

  private String issueTicket(String account) {
    String canonical = normalizeAccount(account);
    synchronized (this.credentialLock) {
      String previousTicket = this.localLaunches.remove(canonical);
      if (previousTicket != null) {
        this.tickets.remove(previousTicket);
      }
      long now = System.currentTimeMillis();
      this.tickets.entrySet().removeIf(entry -> entry.getValue().expires() < now);
      this.localLaunches.entrySet().removeIf(entry -> !this.tickets.containsKey(entry.getValue()));
      if (this.tickets.size() >= MAX_CREDENTIALS) {
        throw new IllegalArgumentException("登录请求过多，请稍后重试");
      }
      String ticket = generateToken();
      this.tickets.put(ticket, new LauncherApi.Credential(account, now + 300000L));
      this.localLaunches.put(canonical, ticket);
      return ticket;
    }
  }

  private void logoutSession(String sessionToken) {
    if (sessionToken == null || sessionToken.isEmpty()) {
      return;
    }
    synchronized (this.credentialLock) {
      LauncherApi.Credential removed = this.sessions.remove(sessionToken);
      if (removed == null) {
        return;
      }
      String canonical = normalizeAccount(removed.account());
      this.accountSessions.remove(canonical, sessionToken);
      String oldTicket = this.localLaunches.remove(canonical);
      if (oldTicket != null) {
        this.tickets.remove(oldTicket);
      }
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
        String currentAccount = lookup.getOrDefault("account", "");
        if (launcherAccounts.authenticate(currentAccount, lookup.getOrDefault("password", ""))) {
          reply(
              httpExchange,
              200,
              "session",
              this.issueSession(currentAccount),
              "account",
              currentAccount);
          return;
        }

        reply(httpExchange, 401, "error", "账号或密码错误，或账号已停用");
        return;
      case "/api/logout":
        this.logoutSession(lookup.getOrDefault("session", ""));
        reply(httpExchange, 200, "message", "已退出登录");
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
      String currentIssue = this.issueTicket(credential.account());
      reply(httpExchange, 200, "ticket", currentIssue);
      return;
    }

    reply(httpExchange, 401, "error", "登录已过期，请重新登录");
    return;
  }

  private boolean accountsEnabled(String accountsEnabledKey) throws Exception {
    String canonicalAccount = normalizeAccount(accountsEnabledKey);
    if (canonicalAccount.isEmpty()) {
      return false;
    }
    boolean enabled;
    try (Connection connection = this.ctx.database().open();
        PreparedStatement findAccount =
            connection.prepareStatement("SELECT banned FROM account WHERE LOWER(login)=?")) {
      findAccount.setString(1, canonicalAccount);

      try (ResultSet rows = findAccount.executeQuery()) {
        enabled = rows.next() && rows.getInt(1) == 0;
      }
    }

    if (!enabled
        || FairPlayBanStore.activeBan(this.ctx.database(), canonicalAccount, 0L, "") != null) {
      this.revokeAccountCredentials(canonicalAccount);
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
    FairPlayBanStore.removeAccountBanListener(this.banListener);
    if (active == this) {
      active = null;
    }
    this.server.stop(0);
    this.executor.shutdownNow();
    synchronized (this.credentialLock) {
      this.sessions.clear();
      this.accountSessions.clear();
      this.tickets.clear();
      this.localLaunches.clear();
    }
  }

  private static record Credential(String account, long expires) {}
}
