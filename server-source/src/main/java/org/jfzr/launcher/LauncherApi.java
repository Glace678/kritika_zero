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
import java.util.Objects;
import java.util.StringJoiner;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.jfzr.game.GameContext;
import org.slf4j.LoggerFactory;

public final class LauncherApi implements AutoCloseable {
  private static volatile LauncherApi active;
  private final HttpServer server;
  private final ExecutorService executor = Executors.newFixedThreadPool(4);
  private final GameContext ctx;
  private final String secret;
  private final ConcurrentMap<String, LauncherApi.Credential> sessions = new ConcurrentHashMap<>();
  private final ConcurrentMap<String, LauncherApi.Credential> tickets = new ConcurrentHashMap<>();
  private final ConcurrentMap<String, String> localLaunches = new ConcurrentHashMap<>();
  private final LauncherAccounts.AuthRateLimiter authRateLimiter =
      new LauncherAccounts.AuthRateLimiter();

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

  private void handleRegister(
      HttpExchange httpExchange,
      LauncherAccounts launcherAccounts,
      HashMap<String, String> lookup)
      throws Exception {
    String account = lookup.getOrDefault("account", "");
    String password = lookup.getOrDefault("password", "");
    String remoteIp = extractRemoteIp(httpExchange);
    if (this.authRateLimiter.isBlocked(account, remoteIp)) {
      reply(httpExchange, 429, "error", "请求过于频繁，请稍后重试");
      return;
    }
    try {
      launcherAccounts.register(account, password);
      this.authRateLimiter.recordSuccess(account);
      reply(httpExchange, 200, "message", "注册成功，请登录");
    } catch (IllegalArgumentException failure) {
      this.authRateLimiter.recordFailure(account, remoteIp);
      throw failure;
    }
  }

  private void handleLogin(
      HttpExchange httpExchange,
      LauncherAccounts launcherAccounts,
      HashMap<String, String> lookup)
      throws Exception {
    String currentAccount = lookup.getOrDefault("account", "");
    String password = lookup.getOrDefault("password", "");
    String remoteIp = extractRemoteIp(httpExchange);
    if (this.authRateLimiter.isBlocked(currentAccount, remoteIp)) {
      reply(httpExchange, 429, "error", "请求过于频繁，请稍后重试");
      return;
    }
    if (launcherAccounts.authenticate(currentAccount, password)) {
      this.authRateLimiter.recordSuccess(currentAccount);
      reply(
          httpExchange,
          200,
          "session",
          this.issue(this.sessions, currentAccount, 86400000L),
          "account",
          currentAccount);
      return;
    }
    this.authRateLimiter.recordFailure(currentAccount, remoteIp);
    reply(httpExchange, 401, "error", "账号或密码错误，或账号已停用");
  }

  private static String extractRemoteIp(HttpExchange httpExchange) {
    InetSocketAddress remote = httpExchange == null ? null : httpExchange.getRemoteAddress();
    return (remote != null && remote.getAddress() != null)
        ? remote.getAddress().getHostAddress()
        : "";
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
    this.authRateLimiter.reset();
  }

  private static record Credential(String account, long expires) {}
}
