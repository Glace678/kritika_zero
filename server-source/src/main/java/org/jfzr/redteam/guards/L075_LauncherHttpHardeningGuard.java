// 【模块职责】为本地启动器 HTTP 接口提供原始路径白名单、回环 Host 校验、跨站防护、安全响应头与错误脱敏守卫。
// 【上游入口与下游输出】供 LauncherApi.handle()/route()/reply() 接入校验请求并加固响应头，输出纯布尔判定或安全响应。
// 【线程模型与不变量】无状态纯静态工具类，线程安全；所有校验均基于未解码原始路径与不可变白名单集合。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改路由、头策略或脱敏白名单后运行 L075_LauncherHttpHardeningGuardTest 全量回归。
package org.jfzr.redteam.guards;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

public final class L075_LauncherHttpHardeningGuard {
  public static final String DEFAULT_SAFE_ERROR = "参数格式无效";
  public static final String HEADER_X_CONTENT_TYPE_OPTIONS = "X-Content-Type-Options";
  public static final String HEADER_X_FRAME_OPTIONS = "X-Frame-Options";
  public static final String HEADER_CSP = "Content-Security-Policy";
  public static final String HEADER_REFERRER_POLICY = "Referrer-Policy";

  public static final String VALUE_NOSNIFF = "nosniff";
  public static final String VALUE_DENY = "DENY";
  public static final String VALUE_CSP = "default-src 'none'; frame-ancestors 'none'";
  public static final String VALUE_NO_REFERRER = "no-referrer";

  private static final String ALLOWED_POST_CONTENT_TYPE = "application/x-www-form-urlencoded";

  private static final Set<String> ALLOWED_RAW_PATHS =
      Set.of(
          "/api/status",
          "/api/register",
          "/api/login",
          "/api/ticket",
          "/api/experience",
          "/api/shutdown");

  private static final Set<String> ALLOWED_LOOPBACK_HOSTS =
      Set.of("127.0.0.1", "localhost", "[::1]");

  private static final Set<String> ALLOWED_SEC_FETCH_SITES = Set.of("none", "same-origin");

  private static final Set<String> SAFE_BUSINESS_MESSAGES =
      Set.of(
          "登录请求过多，请稍后重试",
          "账号须为 3 至 32 位字母、数字或下划线",
          "密码须为 6 至 128 位",
          "账号已存在，请直接登录",
          "经验倍率必须为 1 至 20 的整数");

  private L075_LauncherHttpHardeningGuard() {}

  public static boolean isStrictAllowedRawPath(String rawPath) {
    if (rawPath == null || !rawPath.startsWith("/api/")) {
      return false;
    }
    if (containsControlChar(rawPath)) {
      return false;
    }
    if (rawPath.indexOf('%') >= 0
        || rawPath.indexOf('\\') >= 0
        || rawPath.contains("..")
        || rawPath.contains("//")) {
      return false;
    }
    return ALLOWED_RAW_PATHS.contains(rawPath);
  }

  public static boolean isAllowedLoopbackHost(String hostHeader, int boundPort) {
    if (hostHeader == null || hostHeader.isEmpty() || boundPort < 1 || boundPort > 65535) {
      return false;
    }
    if (containsControlChar(hostHeader) || containsWhitespace(hostHeader)) {
      return false;
    }
    String normalized = hostHeader.toLowerCase(Locale.ROOT);
    String portSuffix = ":" + boundPort;
    return normalized.equals("127.0.0.1" + portSuffix)
        || normalized.equals("localhost" + portSuffix)
        || normalized.equals("[::1]" + portSuffix);
  }

  public static boolean isAllowedClientRequest(
      String method, String origin, String referer, String secFetchSite, String contentType) {
    if (method == null || method.isBlank() || containsControlChar(method)) {
      return false;
    }
    if (origin != null) {
      return false;
    }
    if (!isAllowedReferer(referer)) {
      return false;
    }
    if (!isAllowedSecFetchSite(secFetchSite)) {
      return false;
    }
    if ("POST".equalsIgnoreCase(method.trim())) {
      return isAllowedPostContentType(contentType);
    }
    return true;
  }

  public static void applySecurityHeaders(Headers responseHeaders) {
    Objects.requireNonNull(responseHeaders, "responseHeaders");
    setSafeHeader(responseHeaders, HEADER_X_CONTENT_TYPE_OPTIONS, VALUE_NOSNIFF);
    setSafeHeader(responseHeaders, HEADER_X_FRAME_OPTIONS, VALUE_DENY);
    setSafeHeader(responseHeaders, HEADER_CSP, VALUE_CSP);
    setSafeHeader(responseHeaders, HEADER_REFERRER_POLICY, VALUE_NO_REFERRER);
  }

  public static String requireSafeHeaderValue(String name, String value) {
    if (!isValidHeaderName(name)) {
      throw new IllegalArgumentException("响应头名称包含非法字符");
    }
    if (value == null || containsIllegalHeaderValueChar(value)) {
      throw new IllegalArgumentException("响应头值包含非法控制字符");
    }
    return value;
  }

  public static String sanitizeClientErrorMessage(Throwable err) {
    if (err == null || err instanceof NumberFormatException) {
      return DEFAULT_SAFE_ERROR;
    }
    String message = err.getMessage();
    if (message == null || message.isBlank() || containsControlChar(message)) {
      return DEFAULT_SAFE_ERROR;
    }
    if (SAFE_BUSINESS_MESSAGES.contains(message)) {
      return message;
    }
    return DEFAULT_SAFE_ERROR;
  }

  public static boolean enforceRequest(HttpExchange exchange) throws IOException {
    Objects.requireNonNull(exchange, "exchange");
    URI requestUri = exchange.getRequestURI();
    String rawPath = requestUri == null ? null : requestUri.getRawPath();
    if (!isStrictAllowedRawPath(rawPath)) {
      writeRejectedJson(exchange, 400, "非法请求路径");
      return false;
    }

    Headers headers = exchange.getRequestHeaders();
    InetSocketAddress localAddress = exchange.getLocalAddress();
    int boundPort = localAddress == null ? -1 : localAddress.getPort();
    if (!isAllowedLoopbackHost(headers.getFirst("Host"), boundPort)) {
      writeRejectedJson(exchange, 403, "拒绝非法主机头");
      return false;
    }

    String method = exchange.getRequestMethod();
    String origin = headers.containsKey("Origin") ? Objects.toString(headers.getFirst("Origin"), "") : null;
    String referer = headers.getFirst("Referer");
    String secFetchSite = headers.getFirst("Sec-Fetch-Site");
    String contentType = headers.getFirst("Content-Type");

    if (!isAllowedClientRequest(method, origin, referer, secFetchSite, contentType)) {
      boolean onlyContentTypeFailed =
          "POST".equalsIgnoreCase(Objects.toString(method, "").trim())
              && origin == null
              && isAllowedReferer(referer)
              && isAllowedSecFetchSite(secFetchSite);
      int status = onlyContentTypeFailed ? 415 : 403;
      String reason = onlyContentTypeFailed ? "不支持的请求内容类型" : "拒绝浏览器跨站请求";
      writeRejectedJson(exchange, status, reason);
      return false;
    }
    return true;
  }

  private static void setSafeHeader(Headers responseHeaders, String name, String value) {
    responseHeaders.set(name, requireSafeHeaderValue(name, value));
  }

  private static void writeRejectedJson(HttpExchange exchange, int status, String errorMessage)
      throws IOException {
    byte[] payload = ("{\"error\":\"" + errorMessage + "\"}").getBytes(StandardCharsets.UTF_8);
    Headers responseHeaders = exchange.getResponseHeaders();
    setSafeHeader(responseHeaders, "Content-Type", "application/json; charset=utf-8");
    setSafeHeader(responseHeaders, "Cache-Control", "no-store");
    applySecurityHeaders(responseHeaders);
    exchange.sendResponseHeaders(status, payload.length);
    exchange.getResponseBody().write(payload);
  }

  private static boolean isAllowedReferer(String referer) {
    if (referer == null || referer.isEmpty()) {
      return true;
    }
    if (containsControlChar(referer)) {
      return false;
    }
    try {
      URI uri = URI.create(referer.trim());
      String scheme = uri.getScheme();
      String host = uri.getHost();
      if (scheme == null || !"http".equalsIgnoreCase(scheme) || host == null) {
        return false;
      }
      if (uri.getRawUserInfo() != null) {
        return false;
      }
      return ALLOWED_LOOPBACK_HOSTS.contains(host.toLowerCase(Locale.ROOT));
    } catch (IllegalArgumentException invalidUri) {
      return false;
    }
  }

  private static boolean isAllowedSecFetchSite(String secFetchSite) {
    if (secFetchSite == null || secFetchSite.isEmpty()) {
      return true;
    }
    if (containsControlChar(secFetchSite)) {
      return false;
    }
    return ALLOWED_SEC_FETCH_SITES.contains(secFetchSite.trim().toLowerCase(Locale.ROOT));
  }

  private static boolean isAllowedPostContentType(String contentType) {
    if (contentType == null || contentType.isBlank()) {
      return true;
    }
    if (containsControlChar(contentType)) {
      return false;
    }
    int semicolon = contentType.indexOf(';');
    String mediaType = semicolon >= 0 ? contentType.substring(0, semicolon) : contentType;
    return ALLOWED_POST_CONTENT_TYPE.equals(mediaType.trim().toLowerCase(Locale.ROOT));
  }

  private static boolean isValidHeaderName(String name) {
    if (name == null || name.isEmpty()) {
      return false;
    }
    for (int i = 0; i < name.length(); i++) {
      char c = name.charAt(i);
      if (c <= 0x20 || c >= 0x7F || c == ':') {
        return false;
      }
    }
    return true;
  }

  private static boolean containsIllegalHeaderValueChar(String value) {
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c == '\r' || c == '\n' || c == '\0' || c == 0x7F) {
        return true;
      }
      if (c < 0x20 && c != '\t') {
        return true;
      }
    }
    return false;
  }

  private static boolean containsControlChar(String text) {
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c < 0x20 || c == 0x7F) {
        return true;
      }
    }
    return false;
  }

  private static boolean containsWhitespace(String text) {
    for (int i = 0; i < text.length(); i++) {
      if (Character.isWhitespace(text.charAt(i))) {
        return true;
      }
    }
    return false;
  }
}
