// 【模块职责】装配本机管理接口并分派管理请求。
// 【上游入口与下游输出】启动流程传入配置和依赖，HTTP 工作线程调用相应管理组件。
// 【线程模型与不变量】管理请求与游戏事件循环分离，完整请求后及时关闭响应资源。
// 【安全修改指南（供人类与轻量 AI 阅读）】改路由后验证授权本机控制台正向请求及正常停服。
package org.jfzr.admin;

import static org.jfzr.admin.AdminSupport.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.SaveGuardianService;
import org.jfzr.session.SessionManager;

/**
 * Local, opt-in, read-only console. No HTTP write APIs against character data. Loopback, Host +
 * Origin constraints, expiring signed HttpOnly cookie, CSRF on logout.
 */
public final class AdminControlPlane implements AutoCloseable {
  private static final int MAX_UNAUTH_PER_IP = 4;
  private static final int MAX_UNAUTH_TOTAL = 12;
  private static final int MAX_STATIC_PER_IP = 4;
  private static final int MAX_STATIC_TOTAL = 8;
  private static final long BODY_READ_TIMEOUT_MS = 2000L;
  private static final String HTTP_MAX_REQ_TIME_PROP = "sun.net.httpserver.maxReqTime";
  private static final String HTTP_MAX_RSP_TIME_PROP = "sun.net.httpserver.maxRspTime";
  private static final String DEFAULT_HTTP_MAX_REQ_TIME = "5";
  private static final String DEFAULT_HTTP_MAX_RSP_TIME = "600";
  private static final org.slf4j.Logger log =
      org.slf4j.LoggerFactory.getLogger(AdminControlPlane.class);
  private static final Map<String, String> CONTENT =
      Map.of(
          "/", "text/html; charset=utf-8",
          "/app.js", "application/javascript",
          "/app-views.js", "application/javascript",
          "/app-dashboard.js", "application/javascript",
          "/app-fixture-fields.js", "application/javascript",
          "/app.css", "text/css",
          "/sw.js", "application/javascript",
          "/manifest.webmanifest", "application/manifest+json",
          "/mark.svg", "image/svg+xml");

  private static final class ReadTimeoutException extends IOException {}

  private enum QuotaBucket {
    NONE,
    UNAUTH,
    STATIC
  }

  // Only the test source set implements this extension, with its own new isolated SQLite store.
  interface Rehearsal {
    Object run(
        SqliteWriteBatchEngine engine,
        AdminAuth.Login user,
        Map<String, String> input,
        boolean post)
        throws Exception;
  }

  private final Rehearsal fixture;
  private final LiveGmOperator gm;
  private final HttpServer server;
  private final SqliteWriteBatchEngine engine;
  private final AdminAuth auth;
  private final ConsoleData data;
  private final Cidr allowed;
  private final Cidr trustedProxy;
  private final String bindHost;
  private final String adminHost;
  private final boolean secureCookie;
  private final PublicOrigin publicOrigin;
  private static final int MAX_USER_STREAMS = 2;
  private final Semaphore inFlight = new Semaphore(48);
  private final Semaphore unauthInFlight = new Semaphore(MAX_UNAUTH_TOTAL);
  private final Semaphore staticInFlight = new Semaphore(MAX_STATIC_TOTAL);
  private final Semaphore streams = new Semaphore(12);
  private final Semaphore generalStreams = new Semaphore(10);
  private final ConcurrentHashMap<String, Integer> unauthByIp = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Integer> staticByIp = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, AtomicInteger> userStreams = new ConcurrentHashMap<>();
  private final Map<String, byte[]> staticAssets;
  private final ExecutorService tasks = newWorkerPool();
  private final ScheduledExecutorService readWatchdog =
      Executors.newSingleThreadScheduledExecutor(r -> daemonThread("admin-read-timeout", r));
  private final GmDataOperations.ViewAuditDeduplicator viewAuditDedup =
      new GmDataOperations.ViewAuditDeduplicator();
  private volatile boolean closed;

  private static Thread daemonThread(String name, Runnable task) {
    var thread = new Thread(task, name);
    thread.setDaemon(true);
    return thread;
  }

  private static ExecutorService newWorkerPool() {
    var pool =
        new ThreadPoolExecutor(
            64,
            64,
            30,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(),
            r -> daemonThread("admin-http", r));
    pool.allowCoreThreadTimeOut(true);
    return pool;
  }

  public static void ensureHttpTimeoutsConfigured() {
    if (System.getProperty(HTTP_MAX_REQ_TIME_PROP) == null) {
      System.setProperty(HTTP_MAX_REQ_TIME_PROP, DEFAULT_HTTP_MAX_REQ_TIME);
    }
    if (System.getProperty(HTTP_MAX_RSP_TIME_PROP) == null) {
      System.setProperty(HTTP_MAX_RSP_TIME_PROP, DEFAULT_HTTP_MAX_RSP_TIME);
    }
  }

  private static void verifyHttpTimeoutProperty(String propertyName) {
    String raw = System.getProperty(propertyName);
    if (raw == null || raw.isBlank()) {
      log.warn(
          "Admin HTTP timeout protection disabled: {}={} (expected positive integer seconds)",
          propertyName,
          raw);
      return;
    }
    try {
      long value = Long.parseLong(raw.strip());
      if (value <= 0L) {
        log.warn(
            "Admin HTTP timeout protection disabled: {}={} (expected positive integer seconds)",
            propertyName,
            raw);
      }
    } catch (NumberFormatException ex) {
      log.warn(
          "Admin HTTP timeout protection disabled: {}={} (invalid integer: {})",
          propertyName,
          raw,
          ex.getMessage());
    }
  }

  public static AdminControlPlane configured(Database db, SessionManager sessions)
      throws Exception {
    return configured(db, sessions, null, null);
  }

  public static AdminControlPlane configured(
      Database db, SessionManager sessions, SqliteWriteBatchEngine observed) throws Exception {
    return configured(db, sessions, observed, null);
  }

  public static AdminControlPlane configured(
      Database db,
      SessionManager sessions,
      SqliteWriteBatchEngine observed,
      SaveGuardianService sharedGuardian)
      throws Exception {
    int port = Integer.getInteger("jfzr.p9.adminPort", 0);
    if (port == 0) {
      return null;
    }

    String bind = System.getProperty("jfzr.p9.adminBind", "127.0.0.1").strip();
    boolean writes = Boolean.getBoolean("jfzr.p9.adminWrite");
    boolean secureCookie = Boolean.getBoolean("jfzr.p9.adminSecureCookie");
    check(port >= 1024 && port <= 65535, "port_range");
    check(isValidIpv4(bind), "bind_host");
    String allowCidr = resolveAllowCidr(bind);
    String adminHost = resolveAdminHost(bind);
    PublicOrigin publicOrigin = resolvePublicOrigin(bind, adminHost, secureCookie);
    Cidr trustedProxy = resolveTrustedProxyCidr();
    var secrets = new HashMap<String, char[]>();
    for (String name : List.of("admin", "operator", "viewer")) {
      var value = System.getenv("P9_" + name.toUpperCase(Locale.ROOT) + "_PASSWORD");
      if (value != null) {
        secrets.put(name, value.toCharArray());
      }
    }
    if (secrets.isEmpty() && System.console() != null) {
      String temporary = AdminAuth.random(24);
      System.console()
          .printf(
              "Local %s console password (expires at stop): %s%n",
              writes ? "read-write GM" : "read-only", temporary);
      secrets.put("admin", temporary.toCharArray());
    }
    return new AdminControlPlane(
        db, sessions, port, secrets, null, observed, writes, bind, allowCidr, adminHost,
        secureCookie, publicOrigin, trustedProxy, sharedGuardian);
  }

  private static Cidr resolveTrustedProxyCidr() {
    String raw = System.getProperty("jfzr.p9.adminTrustedProxyCidr");
    if (raw == null || raw.isBlank()) {
      return null;
    }
    return Cidr.parse(raw.strip());
  }

  private static String resolveAllowCidr(String bind) {
    String rawAllow = System.getProperty("jfzr.p9.adminAllow");
    if ("127.0.0.1".equals(bind)) {
      if (rawAllow == null) {
        return "127.0.0.1/32";
      }
      return rawAllow.strip();
    }
    check(rawAllow != null && !rawAllow.isBlank(), "allow_cidr_required");
    return rawAllow.strip();
  }

  private static String resolveAdminHost(String bind) {
    if (!"0.0.0.0".equals(bind)) {
      return null;
    }
    String rawHost = System.getProperty("jfzr.p9.adminHost");
    check(rawHost != null && !rawHost.isBlank(), "admin_host_required");
    String host = rawHost.strip();
    check(isValidHost(host), "admin_host");
    return host;
  }

  private static PublicOrigin resolvePublicOrigin(
      String bind, String adminHost, boolean secureCookie) {
    String rawOrigin = System.getProperty("jfzr.p9.adminPublicOrigin");
    if (rawOrigin == null || rawOrigin.isBlank()) {
      return null;
    }
    PublicOrigin origin = parsePublicOrigin(rawOrigin.strip(), secureCookie);
    if ("0.0.0.0".equals(bind) && adminHost != null) {
      check(origin.host().equals(adminHost.toLowerCase(Locale.ROOT)), "admin_public_origin");
    }
    return origin;
  }

  public AdminControlPlane(
      Database db, SessionManager sessions, int port, Map<String, char[]> secrets)
      throws Exception {
    this(db, sessions, port, secrets, null);
  }

  public AdminControlPlane(
      Database db, SessionManager sessions, int port, Map<String, char[]> secrets, boolean writes)
      throws Exception {
    this(db, sessions, port, secrets, writes, null);
  }

  public AdminControlPlane(
      Database db,
      SessionManager sessions,
      int port,
      Map<String, char[]> secrets,
      boolean writes,
      SaveGuardianService sharedGuardian)
      throws Exception {
    this(
        db, sessions, port, secrets, null, null, writes, "127.0.0.1", "127.0.0.1/32", null,
        Boolean.getBoolean("jfzr.p9.adminSecureCookie"), null, resolveTrustedProxyCidr(), sharedGuardian);
  }

  AdminControlPlane(
      Database db, SessionManager sessions, int port, Map<String, char[]> secrets, Rehearsal lab)
      throws Exception {
    this(
        db, sessions, port, secrets, lab, null, false, "127.0.0.1", "127.0.0.1/32", null,
        Boolean.getBoolean("jfzr.p9.adminSecureCookie"), null, resolveTrustedProxyCidr(), null);
  }

  private AdminControlPlane(
      Database db,
      SessionManager sessions,
      int port,
      Map<String, char[]> secrets,
      Rehearsal lab,
      SqliteWriteBatchEngine observed,
      boolean writes,
      String bind,
      String allowCidr,
      String adminHost,
      boolean secureCookie,
      PublicOrigin publicOrigin,
      Cidr trustedProxy,
      SaveGuardianService sharedGuardian)
      throws Exception {
    check(lab == null || port == 0, "ephemeral_only");
    check(lab == null || !writes, "lab_or_live_only");
    fixture = lab;
    bindHost = bind;
    this.adminHost = adminHost;
    this.secureCookie = secureCookie;
    this.publicOrigin = publicOrigin;
    this.trustedProxy = trustedProxy;
    allowed = Cidr.parse(allowCidr);
    auth = new AdminAuth(secrets);
    engine = new SqliteWriteBatchEngine(db, 8, 3);
    gm = writes ? new LiveGmOperator(db, sessions, engine, bindHost, adminHost, auth, sharedGuardian) : null;
    data = new ConsoleData(db, sessions, engine, observed, gm);
    try {
      staticAssets = loadStaticAssets();
      ensureHttpTimeoutsConfigured();
      verifyHttpTimeoutProperty(HTTP_MAX_REQ_TIME_PROP);
      verifyHttpTimeoutProperty(HTTP_MAX_RSP_TIME_PROP);
      server = HttpServer.create(new InetSocketAddress(bind, port), 128);
      server.setExecutor(tasks);
      server.createContext("/", this::handle);
      server.start();
    } catch (Exception err) {
      if (gm != null) {
        gm.close();
      }
      engine.close();
      readWatchdog.shutdownNow();
      tasks.shutdownNow();
      throw err;
    }
  }

  public int port() {
    return server.getAddress().getPort();
  }

  private static Map<String, String> parse(String text) {
    var result = new HashMap<String, String>();
    if (text == null || text.isBlank()) {
      return result;
    }

    check(text.length() <= 8192, "length");
    for (String currentText : text.split("&")) {
      String[] pair = currentText.split("=", 2);
      check(pair.length == 2 && pair[0].matches("[a-zA-Z0-9_]{1,40}"), "form");
      check(result.putIfAbsent(pair[0], URLDecoder.decode(pair[1], UTF_8)) == null, "duplicate");
    }
    return result;
  }

  private Map<String, String> body(HttpExchange httpExchange) throws IOException {
    String type = httpExchange.getRequestHeaders().getFirst("Content-Type");
    check(
        type != null
            && "application/x-www-form-urlencoded".equalsIgnoreCase(type.split(";")[0].strip()),
        "type");
    var timedOut = new AtomicBoolean(false);
    Thread worker = Thread.currentThread();
    ScheduledFuture<?> deadline =
        readWatchdog.schedule(
            () -> {
              timedOut.set(true);
              httpExchange.close();
              worker.interrupt();
            },
            BODY_READ_TIMEOUT_MS,
            TimeUnit.MILLISECONDS);
    try {
      var bytes = httpExchange.getRequestBody().readNBytes(8193);
      if (timedOut.get()) {
        throw new ReadTimeoutException();
      }
      check(bytes.length <= 8192, "length");
      return parse(new String(bytes, UTF_8));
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

  private static String cookie(HttpExchange httpExchange) {
    for (String line : httpExchange.getRequestHeaders().getOrDefault("Cookie", List.of())) {
      for (String part : line.split(";")) {
        String piece = part.strip();
        if (piece.startsWith("P9=")) {
          return piece.substring(3);
        }
      }
    }
    return null;
  }

  private static void reply(HttpExchange httpExchange, int status, Object obj) throws IOException {
    if (httpExchange.getResponseCode() != -1) {
      return;
    }

    byte[] bytes = json(obj).getBytes(UTF_8);
    httpExchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
    httpExchange.sendResponseHeaders(status, bytes.length);
    httpExchange.getResponseBody().write(bytes);
  }

  private static void rejectBusy(HttpExchange httpExchange) throws IOException {
    httpExchange.getResponseHeaders().set("Connection", "close");
    reply(httpExchange, 429, Map.of("error", "busy"));
  }

  private static Map<String, byte[]> loadStaticAssets() throws IOException {
    var cache = new HashMap<String, byte[]>(CONTENT.size());
    for (String path : CONTENT.keySet()) {
      String name = path.equals("/") ? "/index.html" : path;
      try (var in = AdminControlPlane.class.getResourceAsStream("/admin-console" + name)) {
        if (in != null) {
          cache.put(path, in.readAllBytes());
        }
      }
    }
    return Map.copyOf(cache);
  }

  private boolean hasValidSession(HttpExchange httpExchange, String addr) throws Exception {
    String token = cookie(httpExchange);
    if (token == null) {
      return false;
    }
    try {
      auth.validate(token, addr, null, false);
      return true;
    } catch (AdminAuth.Denied ex) {
      return false;
    }
  }

  private QuotaBucket classifyQuota(HttpExchange httpExchange, String addr) throws Exception {
    if (hasValidSession(httpExchange, addr)) {
      return QuotaBucket.NONE;
    }
    String path = httpExchange.getRequestURI().getRawPath();
    if ("GET".equals(httpExchange.getRequestMethod()) && CONTENT.containsKey(path)) {
      return QuotaBucket.STATIC;
    }
    return QuotaBucket.UNAUTH;
  }

  private static boolean tryAcquireQuota(
      Semaphore total, ConcurrentHashMap<String, Integer> byIp, int maxPerIp, String addr) {
    if (!total.tryAcquire()) {
      return false;
    }
    var acquired = new boolean[1];
    byIp.compute(
        addr,
        (key, count) -> {
          int current = count == null ? 0 : count;
          if (current >= maxPerIp) {
            return count;
          }
          acquired[0] = true;
          return current + 1;
        });
    if (!acquired[0]) {
      total.release();
    }
    return acquired[0];
  }

  private static void releaseQuota(
      Semaphore total, ConcurrentHashMap<String, Integer> byIp, String addr) {
    byIp.computeIfPresent(addr, (key, count) -> count <= 1 ? null : count - 1);
    total.release();
  }

  private boolean tryAcquireBucket(QuotaBucket bucket, String addr) {
    return switch (bucket) {
      case NONE -> true;
      case UNAUTH -> tryAcquireQuota(unauthInFlight, unauthByIp, MAX_UNAUTH_PER_IP, addr);
      case STATIC -> tryAcquireQuota(staticInFlight, staticByIp, MAX_STATIC_PER_IP, addr);
    };
  }

  private void releaseBucket(QuotaBucket bucket, String addr) {
    switch (bucket) {
      case UNAUTH -> releaseQuota(unauthInFlight, unauthByIp, addr);
      case STATIC -> releaseQuota(staticInFlight, staticByIp, addr);
      case NONE -> {}
    }
  }

  private String resolveClientAddress(HttpExchange httpExchange) {
    String peerAddr = httpExchange.getRemoteAddress().getAddress().getHostAddress();
    return extractForwardedClientIp(
        httpExchange.getRequestHeaders().get("X-Forwarded-For"), trustedProxy, peerAddr);
  }

  private void handle(HttpExchange httpExchange) throws IOException {
    try (httpExchange) {
      var currentHeaders = httpExchange.getResponseHeaders();
      currentHeaders.set("Cache-Control", "private, no-store");
      currentHeaders.set("X-Content-Type-Options", "nosniff");
      currentHeaders.set("X-Frame-Options", "DENY");
      currentHeaders.set("Referrer-Policy", "no-referrer");
      currentHeaders.set(
          "Content-Security-Policy",
          "default-src 'self'; frame-ancestors 'none'; "
              + "base-uri 'none'; object-src 'none'; form-action 'self'");
      String peerAddr = httpExchange.getRemoteAddress().getAddress().getHostAddress();
      if (!allowed.contains(peerAddr)) {
        currentHeaders.set("Connection", "close");
        recordDenial(
            GmDataOperations.DenialTier.UNAUTH,
            peerAddr,
            "anonymous",
            AdminAuth.Role.VIEWER,
            "cidr_denied",
            403);
        reply(httpExchange, 403, Map.of("error", "access_denied"));
        return;
      }
      String addr = resolveClientAddress(httpExchange);
      QuotaBucket bucket;
      try {
        bucket = classifyQuota(httpExchange, addr);
      } catch (Exception ex) {
        reply(httpExchange, 500, Map.of("error", "unavailable"));
        return;
      }
      if (!tryAcquireBucket(bucket, addr)) {
        rejectBusy(httpExchange);
        return;
      }
      if (!inFlight.tryAcquire()) {
        releaseBucket(bucket, addr);
        rejectBusy(httpExchange);
        return;
      }
      try {
        dispatch(httpExchange);
      } catch (ReadTimeoutException ex) {
        httpExchange.close();
      } catch (AdminAuth.Denied ex) {
        reply(httpExchange, ex.status, Map.of("error", "access_denied"));
      } catch (IllegalArgumentException ex) {
        reply(httpExchange, 400, Map.of("error", "invalid_request"));
      } catch (Exception ex) {
        log.warn("[admin-http] internal request failure path={}", httpExchange.getRequestURI().getRawPath(), ex);
        httpExchange.getResponseHeaders().remove("Set-Cookie");
        reply(httpExchange, 500, Map.of("error", "unavailable"));
      } finally {
        inFlight.release();
        releaseBucket(bucket, addr);
      }
    }
  }

  private void serveContent(HttpExchange httpExchange, String path) throws Exception {
    byte[] bytes = staticAssets.get(path);
    if (bytes == null) {
      throw new AdminAuth.Denied(404);
    }
    httpExchange.getResponseHeaders().set("Content-Type", CONTENT.get(path));
    httpExchange.sendResponseHeaders(200, bytes.length);
    httpExchange.getResponseBody().write(bytes);
  }

  private boolean isAllowedDirectHostName(String normalizedHost) {
    if ("127.0.0.1".equals(bindHost)) {
      return "127.0.0.1".equals(normalizedHost) || "localhost".equals(normalizedHost);
    }
    if ("0.0.0.0".equals(bindHost)) {
      return (adminHost != null && normalizedHost.equals(adminHost.toLowerCase(Locale.ROOT)))
          || "127.0.0.1".equals(normalizedHost);
    }
    return normalizedHost.equals(bindHost.toLowerCase(Locale.ROOT));
  }

  private boolean matchesPublicOriginHost(HostPort parsed) {
    if (publicOrigin == null || !parsed.host().equals(publicOrigin.host())) {
      return false;
    }
    if (publicOrigin.isDefaultPort()) {
      return parsed.port() == -1 || parsed.port() == publicOrigin.port();
    }
    return parsed.port() == publicOrigin.port();
  }

  private boolean isAllowedHost(String host) {
    HostPort parsed = parseHostPort(host);
    if (parsed == null) {
      return false;
    }
    if (parsed.port() == port()) {
      if (isAllowedDirectHostName(parsed.host())) {
        return true;
      }
      if (publicOrigin != null && parsed.host().equals(publicOrigin.host())) {
        return true;
      }
    }
    if (matchesPublicOriginHost(parsed)) {
      return true;
    }
    if (publicOrigin == null && secureCookie && isAllowedDirectHostName(parsed.host())) {
      return parsed.port() == -1 || parsed.port() == 443;
    }
    return false;
  }

  private boolean isAllowedOrigin(String origin, String host) {
    if (origin == null) {
      return true;
    }
    PublicOrigin parsedOrigin = parseOriginOrNull(origin);
    if (parsedOrigin == null) {
      return false;
    }
    if (publicOrigin != null) {
      return parsedOrigin.canonicalOrigin().equals(publicOrigin.canonicalOrigin());
    }
    HostPort parsedHost = parseHostPort(host);
    if (parsedHost == null || !parsedOrigin.host().equals(parsedHost.host())) {
      return false;
    }
    if (secureCookie) {
      return "https".equals(parsedOrigin.scheme())
          && (parsedOrigin.port() == 443
              || (parsedHost.port() != -1 && parsedOrigin.port() == parsedHost.port()));
    }
    return "http".equals(parsedOrigin.scheme())
        && parsedHost.port() != -1
        && parsedOrigin.port() == parsedHost.port();
  }

  private String sessionCookie(String value, int maxAge) {
    String base = "P9=" + value + "; Path=/; SameSite=Strict; HttpOnly; Max-Age=" + maxAge;
    if (secureCookie) {
      return base + "; Secure";
    }
    return base;
  }

  private static boolean isAllowedSecFetchSite(String secFetchSite, boolean post) {
    if (secFetchSite == null) {
      return true;
    }
    String normalized = secFetchSite.strip().toLowerCase(Locale.ROOT);
    if (post) {
      return "same-origin".equals(normalized) || "none".equals(normalized);
    }
    return !"cross-site".equals(normalized);
  }

  private static String extractRefererOrigin(String referer) {
    String trimmed = referer.strip();
    if (trimmed.isEmpty()) {
      return null;
    }
    URI uri;
    try {
      uri = URI.create(trimmed);
    } catch (IllegalArgumentException ex) {
      return null;
    }
    String scheme = uri.getScheme();
    String rawAuthority = uri.getRawAuthority();
    if (scheme == null || rawAuthority == null || uri.getRawUserInfo() != null) {
      return null;
    }
    return scheme + "://" + rawAuthority;
  }

  private boolean isAllowedRequestSource(
      String origin,
      String referer,
      String secFetchSite,
      String host,
      boolean post,
      boolean staticGet) {
    if (origin != null && !isAllowedOrigin(origin, host)) {
      return false;
    }
    if (staticGet) {
      return true;
    }
    if (!isAllowedSecFetchSite(secFetchSite, post)) {
      return false;
    }
    if (origin == null && referer != null) {
      String refererOrigin = extractRefererOrigin(referer);
      return refererOrigin != null && isAllowedOrigin(refererOrigin, host);
    }
    return true;
  }

  private void dispatch(HttpExchange httpExchange) throws Exception {
    String addr = resolveClientAddress(httpExchange);
    var headers = httpExchange.getRequestHeaders();
    String host = headers.getFirst("Host");
    String origin = headers.getFirst("Origin");
    String referer = headers.getFirst("Referer");
    String secFetchSite = headers.getFirst("Sec-Fetch-Site");
    String path = httpExchange.getRequestURI().getRawPath();
    String method = httpExchange.getRequestMethod();
    boolean post = "POST".equals(method);
    boolean staticGet = "GET".equals(method) && path != null && CONTENT.containsKey(path);
    boolean hostOk = isAllowedHost(host);
    if (!hostOk || !isAllowedRequestSource(origin, referer, secFetchSite, host, post, staticGet)) {
      recordDenial(
          GmDataOperations.DenialTier.UNAUTH,
          addr,
          "anonymous",
          AdminAuth.Role.VIEWER,
          "origin_or_host",
          403);
      throw new AdminAuth.Denied(403);
    }

    if (!post && !"GET".equals(method)) {
      throw new AdminAuth.Denied(405);
    }

    if (!post && CONTENT.containsKey(path)) {
      serveContent(httpExchange, path);
      return;
    }
    if (post && path.equals("/api/login")) {
      loginFromForm(httpExchange, addr);
      return;
    }
    var token = cookie(httpExchange);
    AdminAuth.Login user;
    try {
      user = auth.validate(token, addr, headers.getFirst("X-P9-CSRF"), post);
    } catch (AdminAuth.Denied ex) {
      recordDenial(
          GmDataOperations.DenialTier.UNAUTH,
          addr,
          "anonymous",
          AdminAuth.Role.VIEWER,
          path,
          ex.status);
      throw ex;
    }
    if (post && path.equals("/api/logout")) {
      auth.logout(token);
      data.record(user.user(), user.role(), "logout");
      httpExchange.getResponseHeaders().set("Set-Cookie", sessionCookie("", 0));
      reply(httpExchange, 200, Map.of("ok", true));
      return;
    }
    if (fixture != null && path.equals("/api/lab")) {
      reply(
          httpExchange, 200, fixture.run(engine, user, post ? body(httpExchange) : Map.of(), post));
      return;
    }
    if (post && gm != null && path.equals("/api/gm")) {
      var res = gm.execute(user, body(httpExchange));
      if ("backup".equals(res.get("action"))) {
        data.invalidateBackupsCache();
      }
      data.record(user.user(), user.role(), "gm:" + res.getOrDefault("action", "op"));
      reply(httpExchange, 200, res);
      return;
    }
    if (post) {
      recordDenial(
          GmDataOperations.DenialTier.AUTH_RBAC, addr, user.user(), user.role(), path, 403);
      throw new AdminAuth.Denied(403);
    }

    renderAuthenticatedView(httpExchange, path, token, addr, user);
  }

  private void recordDenial(
      GmDataOperations.DenialTier tier,
      String addr,
      String actor,
      AdminAuth.Role role,
      String action,
      int status) {
    if (status != 401 && status != 403 && status != 429) {
      return;
    }
    try {
      data.recordSecurityDenial(tier, addr, actor, role, action, status);
    } catch (Exception err) {
      log.warn("Failed to record security denial status={} action={}", status, action, err);
    }
  }

  private void loginFromForm(HttpExchange httpExchange, String addr) throws Exception {
    var input = body(httpExchange);
    String rawUser = text(input, "user", 40);
    AdminAuth.Issued id;
    try {
      id = auth.login(addr, rawUser, input.getOrDefault("password", "").toCharArray());
    } catch (AdminAuth.Denied ex) {
      recordDenial(
          GmDataOperations.DenialTier.UNAUTH,
          addr,
          rawUser,
          AdminAuth.Role.VIEWER,
          "login",
          ex.status);
      throw ex;
    }
    try {
      data.record(id.profile().user(), id.profile().role(), "login");
      if (gm != null && id.profile().role() == AdminAuth.Role.SUPER_ADMIN) {
        gm.recordSuperAdminIp(id.profile().address(), id.profile().user());
      }
    } catch (Exception ex) {
      auth.logout(id.token());
      throw ex;
    }
    httpExchange.getResponseHeaders().set("Set-Cookie", sessionCookie(id.token(), 1800));
    profile(httpExchange, id.profile());
  }

  private void renderAuthenticatedView(
      HttpExchange httpExchange, String path, String token, String addr, AdminAuth.Login user)
      throws Exception {
    switch (path) {
      case "/api/session" -> profile(httpExchange, user);
      case "/api/events" -> stream(httpExchange, token, addr, user);
      case "/api/view" -> {
        var lookup = parse(httpExchange.getRequestURI().getRawQuery());
        var key = lookup.getOrDefault("view", "live");
        List<?> out;
        try {
          out = data.view(key, lookup, user.role());
        } catch (AdminAuth.Denied ex) {
          recordDenial(
              GmDataOperations.DenialTier.AUTH_RBAC,
              addr,
              user.user(),
              user.role(),
              "view:" + key,
              ex.status);
          throw ex;
        }
        boolean shouldAudit =
            !key.equals("live")
                && (!key.equals("audit")
                    || viewAuditDedup.shouldRecord(
                        user.user() + "#" + System.identityHashCode(user), System.nanoTime()));
        if (shouldAudit) {
          String target = GmDataOperations.summarizeViewTarget(key, lookup);
          data.record(user.user(), user.role(), "view:" + key, target);
        }

        reply(httpExchange, 200, Map.of("rows", out, "at", now(), "view", key));
      }
      default -> throw new AdminAuth.Denied(404);
    }
  }

  private void profile(HttpExchange httpExchange, AdminAuth.Login login) throws IOException {
    String mode;
    if (fixture != null) {
      mode = "isolated-fixture";
    } else if (gm != null) {
      mode = "read-write";
    } else {
      mode = "read-only";
    }
    reply(
        httpExchange,
        200,
        Map.of(
            "user", login.user(),
            "role", login.role(),
            "csrf", login.csrf(),
            "expires", login.expires(),
            "mode", mode));
  }

  private boolean tryAcquireUserStream(String username) {
    boolean[] acquired = {false};
    userStreams.compute(
        username,
        (key, count) -> {
          if (count == null) {
            acquired[0] = true;
            return new AtomicInteger(1);
          }
          if (count.get() < MAX_USER_STREAMS) {
            count.incrementAndGet();
            acquired[0] = true;
          }
          return count;
        });
    return acquired[0];
  }

  private void releaseUserStream(String username) {
    userStreams.computeIfPresent(
        username, (key, count) -> count.decrementAndGet() <= 0 ? null : count);
  }

  private boolean acquireStreamSlot(String username, boolean isAdmin) {
    if (!tryAcquireUserStream(username)) {
      return false;
    }
    if (!isAdmin && !generalStreams.tryAcquire()) {
      releaseUserStream(username);
      return false;
    }
    if (streams.tryAcquire()) {
      return true;
    }
    if (!isAdmin) {
      generalStreams.release();
    }
    releaseUserStream(username);
    return false;
  }

  private void stream(
      HttpExchange httpExchange, String token, String addr, AdminAuth.Login initialUser)
      throws Exception {
    String username = initialUser.user();
    boolean isAdmin = initialUser.role() == AdminAuth.Role.SUPER_ADMIN;
    if (!acquireStreamSlot(username, isAdmin)) {
      throw new AdminAuth.Denied(429);
    }

    try {
      httpExchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
      httpExchange.sendResponseHeaders(200, 0);
      for (int i = 0; i < 300 && !closed; i++) {
        var user = auth.validate(token, addr, null, false);
        var event = data.event(user.role());
        var line = "data: " + json(event) + "\n\n";
        httpExchange.getResponseBody().write(line.getBytes(UTF_8));
        httpExchange.getResponseBody().flush();
        Thread.sleep(1500);
      }
    } finally {
      streams.release();
      if (!isAdmin) {
        generalStreams.release();
      }
      releaseUserStream(username);
    }
  }

  @Override
  public void close() throws Exception {
    closed = true;
    server.stop(0);
    readWatchdog.shutdownNow();
    tasks.shutdownNow();
    tasks.awaitTermination(4, TimeUnit.SECONDS);
    if (gm != null) {
      gm.close();
    }
    engine.close();
  }
}
