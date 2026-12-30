// 【模块职责】提供自有启动器入口及登录会话交接。
// 【上游入口与下游输出】本机启动器提交受支持请求，接口完成启动阶段的票据交接。
// 【线程模型与不变量】请求和运行会话按约定分离；一次合法交接须绑定原账户。
// 【安全修改指南（供人类与轻量 AI 阅读）】用隔离启动器夹具验证成功启动及会话关闭。
package org.jfzr.launcher;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.game.GameContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class LauncherApi implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(LauncherApi.class);
  private static final int MAX_BODY_BYTES = 4096;
  private static final int MAX_HEADER_COUNT = 32;
  private static final int MAX_HEADER_BYTES = 8192;
  private static final long BODY_READ_TIMEOUT_MS = 5_000L;
  private static final String CSP_API = "default-src 'none'; frame-ancestors 'none'";
  private static final String GENERIC_BAD_REQUEST = "Invalid request.";
  private static final String GENERIC_INTERNAL_ERROR = "Internal server error.";
  private static final Set<String> FORM_POST_PATHS =
      Set.of("/api/login", "/api/register", "/api/experience", "/api/ticket");
  private static final Set<String> SAFE_BUSINESS_MESSAGES =
      Set.of(
          "登录请求过多，请稍后重试",
          "账号须为 3 至 32 位字母、数字或下划线",
          "密码须为 6 至 128 位",
          "账号已存在，请直接登录",
          "经验倍率必须为 1 至 20 的整数");

  private static volatile LauncherApi active;
  private final HttpServer server;
  private final ExecutorService executor = Executors.newFixedThreadPool(4);
  private final ScheduledExecutorService readWatchdog =
      Executors.newSingleThreadScheduledExecutor(LauncherApi::newWatchdogThread);
  private final GameContext ctx;
  private final String secret;
  private final ConcurrentMap<String, LauncherApi.Credential> sessions = new ConcurrentHashMap<>();
  private final ConcurrentMap<String, LauncherApi.Credential> tickets = new ConcurrentHashMap<>();
  private final ConcurrentMap<String, String> localLaunches = new ConcurrentHashMap<>();

  public LauncherApi(GameContext inputCtx) throws Exception {
    this.ctx = inputCtx;
    try {
      this.secret =
          Files.readString(Path.of(System.getProperty("jfzr.launcher.key", "data/launcher.key")))
              .trim();
      if (this.secret.length() < 40) {
        throw new IllegalStateException("Invalid launcher control key");
      }
      this.server =
          HttpServer.create(
              new InetSocketAddress("127.0.0.1", Integer.getInteger("jfzr.launcher.port", 39039)),
              8);
      this.server.setExecutor(this.executor);
      this.server.createContext("/api/", this::handle);
      active = this;
      this.server.start();
    } catch (Exception failure) {
      this.readWatchdog.shutdownNow();
      this.executor.shutdownNow();
      throw failure;
    }
  }

  public int port() {
    return this.server.getAddress().getPort();
  }

  private static Thread newWatchdogThread(Runnable runnable) {
    Thread thread = new Thread(runnable, "launcher-read-timeout");
    thread.setDaemon(true);
    return thread;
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
      applySecurityHeaders(httpExchange);
      try {
        route(httpExchange);
      } catch (ReadTimeoutException timeout) {
        log.debug("Launcher API request body read timed out");
      } catch (HttpError error) {
        httpExchange.getResponseHeaders().set("Connection", "close");
        safeReply(httpExchange, error.status, error.clientMessage);
      } catch (IllegalArgumentException illegalArgumentException) {
        safeReply(httpExchange, 400, maskBadRequestMessage(illegalArgumentException));
      } catch (Exception failure) {
        log.error("Launcher API failed", failure);
        safeReply(httpExchange, 500, GENERIC_INTERNAL_ERROR);
      }
    } finally {
      httpExchange.close();
    }
  }

  private void route(HttpExchange httpExchange) throws Exception {
    Headers headers = httpExchange.getRequestHeaders();
    validateHeaders(headers);
    int declaredLength = validateFraming(headers);
    validateHost(headers);
    if (headers.containsKey("Origin")) {
      reply(httpExchange, 403, "error", "拒绝浏览器跨站请求");
      return;
    }
    if (!isValidControlSecret(headers)) {
      reply(httpExchange, 403, "error", "启动器凭据无效");
      return;
    }

    String path = httpExchange.getRequestURI().getPath();
    String method = httpExchange.getRequestMethod();
    if (path.equals("/api/status") && method.equals("GET")) {
      replyStatus(httpExchange);
      return;
    }
    if (!method.equals("POST")) {
      reply(httpExchange, 405, "error", "需要 POST 请求");
      return;
    }
    if (path.equals("/api/shutdown")) {
      handleShutdown(httpExchange);
      return;
    }
    if (!FORM_POST_PATHS.contains(path)) {
      reply(httpExchange, 404, "error", "接口不存在");
      return;
    }
    validateFormContentType(headers);
    byte[] body = readBodyWithWatchdog(httpExchange, declaredLength);
    HashMap<String, String> lookup = parseForm(new String(body, StandardCharsets.UTF_8));
    handlePost(httpExchange, path, lookup);
  }

  private boolean isValidControlSecret(Headers headers) {
    String provided = Objects.toString(headers.getFirst("X-JFZR-Control"), "");
    return MessageDigest.isEqual(
        this.secret.getBytes(StandardCharsets.UTF_8),
        provided.getBytes(StandardCharsets.UTF_8));
  }

  private void replyStatus(HttpExchange httpExchange) throws Exception {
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
    }
  }

  private void validateHeaders(Headers headers) throws HttpError {
    int count = 0;
    int totalBytes = 0;
    for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
      String key = entry.getKey();
      if (key == null || hasControlBreak(key)) {
        throw new HttpError(400, GENERIC_BAD_REQUEST);
      }
      for (String value : entry.getValue()) {
        count++;
        totalBytes += value == null ? 0 : key.length() + value.length() + 4;
        if (count > MAX_HEADER_COUNT
            || totalBytes > MAX_HEADER_BYTES
            || value == null
            || hasControlBreak(value)) {
          throw new HttpError(400, GENERIC_BAD_REQUEST);
        }
      }
    }
  }

  private static boolean hasControlBreak(String text) {
    return text.indexOf('\r') >= 0 || text.indexOf('\n') >= 0 || text.indexOf('\0') >= 0;
  }

  private static int validateFraming(Headers headers) throws HttpError {
    if (headers.containsKey("Transfer-Encoding")) {
      throw new HttpError(400, GENERIC_BAD_REQUEST);
    }
    List<String> clValues = headers.get("Content-Length");
    if (clValues == null) {
      return -1;
    }
    if (clValues.size() != 1) {
      throw new HttpError(400, GENERIC_BAD_REQUEST);
    }
    String raw = clValues.get(0);
    String trimmed = raw == null ? "" : raw.strip();
    if (!trimmed.matches("[0-9]+")) {
      throw new HttpError(400, GENERIC_BAD_REQUEST);
    }
    String normalized = trimmed.replaceFirst("^0+(?!$)", "");
    if (normalized.length() > 4 || Integer.parseInt(normalized) > MAX_BODY_BYTES) {
      throw new HttpError(413, "Payload too large.");
    }
    return Integer.parseInt(normalized);
  }

  private void validateHost(Headers headers) throws HttpError {
    List<String> hostValues = headers.get("Host");
    if (hostValues == null || hostValues.size() != 1 || !isAllowedHost(hostValues.get(0))) {
      throw new HttpError(403, "Forbidden.");
    }
  }

  private boolean isAllowedHost(String host) {
    if (host == null) {
      return false;
    }
    String normalized = host.strip().toLowerCase(Locale.ROOT);
    String suffix = ":" + port();
    for (String allowed : List.of("localhost", "127.0.0.1", "[::1]")) {
      if (normalized.equals(allowed) || normalized.equals(allowed + suffix)) {
        return true;
      }
    }
    String configured = configuredBindHost();
    return configured != null
        && (normalized.equals(configured) || normalized.equals(configured + suffix));
  }

  private String configuredBindHost() {
    if (this.ctx == null || this.ctx.config() == null || this.ctx.config().bindAddress() == null) {
      return null;
    }
    String host = this.ctx.config().bindAddress().strip().toLowerCase(Locale.ROOT);
    if (host.isEmpty() || host.equals("0.0.0.0") || host.equals("::") || host.equals("[::]")) {
      return null;
    }
    return host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
  }

  private static void validateFormContentType(Headers headers) throws HttpError {
    List<String> values = headers.get("Content-Type");
    if (values == null || values.size() != 1) {
      throw new HttpError(415, "Unsupported media type.");
    }
    String mediaType = values.get(0).split(";", 2)[0].strip();
    if (!"application/x-www-form-urlencoded".equalsIgnoreCase(mediaType)) {
      throw new HttpError(415, "Unsupported media type.");
    }
  }

  private byte[] readBodyWithWatchdog(HttpExchange httpExchange, int declaredLength)
      throws IOException, HttpError {
    AtomicBoolean timedOut = new AtomicBoolean(false);
    Thread worker = Thread.currentThread();
    ScheduledFuture<?> deadline =
        this.readWatchdog.schedule(
            () -> {
              timedOut.set(true);
              httpExchange.close();
              worker.interrupt();
            },
            BODY_READ_TIMEOUT_MS,
            TimeUnit.MILLISECONDS);
    try {
      byte[] bytes = httpExchange.getRequestBody().readNBytes(MAX_BODY_BYTES + 1);
      if (timedOut.get()) {
        throw new ReadTimeoutException();
      }
      if (bytes.length > MAX_BODY_BYTES) {
        throw new HttpError(413, "Payload too large.");
      }
      if (declaredLength >= 0 && bytes.length != declaredLength) {
        throw new HttpError(400, GENERIC_BAD_REQUEST);
      }
      return bytes;
    } catch (IOException ex) {
      if (timedOut.get()) {
        throw new ReadTimeoutException();
      }
      throw ex;
    } finally {
      deadline.cancel(false);
      Thread.interrupted();
    }
  }

  private static HashMap<String, String> parseForm(String rawBody) throws HttpError {
    HashMap<String, String> lookup = new HashMap<>();
    if (rawBody.isEmpty()) {
      return lookup;
    }
    for (String pair : rawBody.split("&", -1)) {
      String[] split = pair.split("=", 2);
      if (split.length != 2 || split[0].isEmpty()) {
        throw new HttpError(400, GENERIC_BAD_REQUEST);
      }
      String key = decodeFormPart(split[0]);
      String value = decodeFormPart(split[1]);
      if (key.isEmpty() || lookup.putIfAbsent(key, value) != null) {
        throw new HttpError(400, GENERIC_BAD_REQUEST);
      }
    }
    return lookup;
  }

  private static String decodeFormPart(String encoded) throws HttpError {
    try {
      return URLDecoder.decode(encoded, StandardCharsets.UTF_8);
    } catch (IllegalArgumentException ex) {
      throw new HttpError(400, GENERIC_BAD_REQUEST);
    }
  }

  private static String maskBadRequestMessage(IllegalArgumentException ex) {
    String message = ex.getMessage();
    return message != null && SAFE_BUSINESS_MESSAGES.contains(message)
        ? message
        : GENERIC_BAD_REQUEST;
  }

  private static void applySecurityHeaders(HttpExchange httpExchange) {
    Headers responseHeaders = httpExchange.getResponseHeaders();
    responseHeaders.set("X-Content-Type-Options", "nosniff");
    responseHeaders.set("X-Frame-Options", "DENY");
    responseHeaders.set("Referrer-Policy", "no-referrer");
    responseHeaders.set("Cache-Control", "no-store");
    responseHeaders.set("Content-Security-Policy", CSP_API);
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
              this.issue(this.sessions, currentAccount, 86400000L),
              "account",
              currentAccount);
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
      default:
        reply(httpExchange, 404, "error", "接口不存在");
    }
  }

  private void handleShutdown(HttpExchange httpExchange) throws Exception {
    reply(httpExchange, 200, "message", "服务端正在关闭");
    Thread.ofPlatform()
        .start(
            () -> {
              try {
                Thread.sleep(250L);
              } catch (InterruptedException interruptedException) {
                Thread.currentThread().interrupt();
              }
              System.exit(0);
            });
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
    if (httpExchange.getResponseCode() != -1) {
      return;
    }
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
    applySecurityHeaders(httpExchange);
    httpExchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
    httpExchange.sendResponseHeaders(replyIndex, (long) payload.length);
    httpExchange.getResponseBody().write(payload);
  }

  private static void safeReply(
      HttpExchange httpExchange, int safeReplyIndex, String safeReplyKey) {
    try {
      reply(
          httpExchange,
          safeReplyIndex,
          "error",
          Objects.toString(safeReplyKey, GENERIC_BAD_REQUEST));
    } catch (Exception failure) {
      log.debug("Failed to send launcher error response", failure);
    }
  }

  @Override
  public void close() {
    active = null;
    this.server.stop(0);
    this.readWatchdog.shutdownNow();
    this.executor.shutdownNow();
    this.sessions.clear();
    this.tickets.clear();
    this.localLaunches.clear();
  }

  private static final class ReadTimeoutException extends IOException {}

  private static final class HttpError extends Exception {
    private final int status;
    private final String clientMessage;

    private HttpError(int status, String clientMessage) {
      super(clientMessage);
      this.status = status;
      this.clientMessage = clientMessage;
    }
  }

  private static record Credential(String account, long expires) {}
}
