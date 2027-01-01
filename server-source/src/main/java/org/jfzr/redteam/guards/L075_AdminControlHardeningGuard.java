// 【职责】提供管理控制面 HTTP 来源校验、查询串敏感键拦截与只读遥测快照读取的独立防线胶囊。
// 【上下游】供 AdminControlPlane 与 ConsoleData 通过单行接线调用；零状态纯静态守卫，不持有会话或 I/O 资源。
// 【线程/不变量】全部公开方法线程安全且无副作用；只读遥测守卫严禁触发 JFR 采样启动或注册 JVM ShutdownHook。
// 【验证入口】JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 与 org.jfzr.redteam.fuzz.L075_AdminControlHardeningGuardTest。
package org.jfzr.redteam.guards;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

public final class L075_AdminControlHardeningGuard {
  private static final Set<String> SENSITIVE_QUERY_KEYS =
      Set.of(
          "password",
          "passwd",
          "pass",
          "pwd",
          "secret",
          "token",
          "cookie",
          "csrf",
          "session",
          "ticket",
          "api_key",
          "apikey",
          "control_key",
          "auth",
          "authorization",
          "key");
  private static final int MAX_DECODE_ROUNDS = 2;

  private L075_AdminControlHardeningGuard() {}

  /**
   * 校验管理控制面 HTTP 请求的 Origin、Referer 与 Sec-Fetch-Site 头（向后兼容 5 参数重载）。
   */
  public static boolean isAllowedOriginOrReferer(
      String origin, String referer, String secFetchSite, String host, boolean secureCookie) {
    return isAllowedOriginOrReferer(origin, referer, secFetchSite, host, secureCookie, null);
  }

  /**
   * 校验管理控制面 HTTP 请求的 Origin、Referer、Sec-Fetch-Site 与可选反向代理 publicOrigin。
   *
   * <p>规则：
   * 1. Origin、Referer、Host、Sec-Fetch-Site 或 canonicalPublicOrigin 含 ISO 控制字符时直接拒绝；
   * 2. Sec-Fetch-Site 为 cross-site 时无条件拒绝；
   * 3. Host 缺失或空白时拒绝；
   * 4. 若已配置 canonicalPublicOrigin，则以其规范化源（去除 80/443 默认端口）作为预期源，否则以预期 scheme://host 规范化；
   * 5. Origin 存在时，规范化后必须精确匹配预期源；
   * 6. Origin 缺失但 Referer 存在时，解析后的 scheme 与 host[:port]（规范化 80/443 默认端口）必须精确匹配预期源；
   * 7. Origin 与 Referer 均缺失（且非 cross-site）时放行，保持本地回环运维 CLI 兼容。
   */
  public static boolean isAllowedOriginOrReferer(
      String origin,
      String referer,
      String secFetchSite,
      String host,
      boolean secureCookie,
      String canonicalPublicOrigin) {
    if (hasAnyControlChar(origin, referer, secFetchSite, host, canonicalPublicOrigin)) {
      return false;
    }
    if (isCrossSiteFetch(secFetchSite) || host == null || host.isBlank()) {
      return false;
    }
    String expectedOrigin = resolveExpectedOrigin(host, secureCookie, canonicalPublicOrigin);
    if (expectedOrigin == null) {
      return false;
    }
    if (origin != null) {
      String actualOrigin = canonicalizeUriOrigin(origin, false);
      return expectedOrigin.equals(actualOrigin);
    }
    if (referer != null) {
      String actualRefererOrigin = canonicalizeUriOrigin(referer, true);
      return expectedOrigin.equals(actualRefererOrigin);
    }
    return true;
  }

  /**
   * 检测原始 URL 查询串中是否包含敏感凭据键名、ISO 控制字符或非法百分号编码（大小写不敏感，支持最多 2 轮解码及分隔词元校验）。
   */
  public static boolean hasSensitiveQueryParam(String rawQuery) {
    if (rawQuery == null || rawQuery.isEmpty()) {
      return false;
    }
    if (containsControlChar(rawQuery) || hasMalformedPercentEncoding(rawQuery)) {
      return true;
    }
    if (rawQuery.isBlank()) {
      return false;
    }
    for (String segment : rawQuery.split("&")) {
      if (segment.isEmpty()) {
        continue;
      }
      int eqIndex = segment.indexOf('=');
      String rawKey = eqIndex >= 0 ? segment.substring(0, eqIndex) : segment;
      if (isSensitiveKey(rawKey)) {
        return true;
      }
    }
    return false;
  }

  /**
   * 只读遥测快照读取契约守卫：仅执行快照读取并返回不可变防御性副本，严禁触发后台采样启动或注册 ShutdownHook。
   */
  public static Map<String, Object> readOnlyTelemetrySnapshot(
      Supplier<Map<String, Object>> snapshotSupplier) {
    Objects.requireNonNull(snapshotSupplier, "snapshotSupplier 不能为空");
    Map<String, Object> snapshot = snapshotSupplier.get();
    if (snapshot == null || snapshot.isEmpty()) {
      return Map.of();
    }
    return Collections.unmodifiableMap(new LinkedHashMap<>(snapshot));
  }

  private static boolean hasAnyControlChar(String... values) {
    for (String value : values) {
      if (containsControlChar(value)) {
        return true;
      }
    }
    return false;
  }

  private static boolean containsControlChar(String text) {
    return text != null && text.codePoints().anyMatch(Character::isISOControl);
  }

  private static boolean isCrossSiteFetch(String secFetchSite) {
    return secFetchSite != null && "cross-site".equalsIgnoreCase(secFetchSite.strip());
  }

  private static String resolveExpectedOrigin(
      String host, boolean secureCookie, String canonicalPublicOrigin) {
    if (canonicalPublicOrigin != null && !canonicalPublicOrigin.isBlank()) {
      return canonicalizeUriOrigin(canonicalPublicOrigin, false);
    }
    String expectedScheme = secureCookie ? "https" : "http";
    return canonicalizeUriOrigin(expectedScheme + "://" + host.strip(), false);
  }

  private static String canonicalizeUriOrigin(String rawUri, boolean allowPathOrQuery) {
    String trimmed = rawUri.strip();
    if (trimmed.isEmpty()) {
      return null;
    }
    URI uri = parseUriOrNull(trimmed);
    if (uri == null || uri.getRawUserInfo() != null) {
      return null;
    }
    if (!allowPathOrQuery && hasPathQueryOrFragment(uri)) {
      return null;
    }
    String scheme = normalizeHttpScheme(uri.getScheme());
    String host = uri.getHost();
    if (scheme == null || host == null || host.isEmpty()) {
      return null;
    }
    return formatCanonicalOrigin(scheme, host, uri.getPort(), uri.getRawAuthority());
  }

  private static URI parseUriOrNull(String value) {
    try {
      return URI.create(value);
    } catch (IllegalArgumentException invalidUri) {
      return null;
    }
  }

  private static boolean hasPathQueryOrFragment(URI uri) {
    String rawPath = uri.getRawPath();
    return (rawPath != null && !rawPath.isEmpty())
        || uri.getRawQuery() != null
        || uri.getRawFragment() != null;
  }

  private static String normalizeHttpScheme(String rawScheme) {
    if (rawScheme == null) {
      return null;
    }
    String lower = rawScheme.toLowerCase(Locale.ROOT);
    if ("http".equals(lower) || "https".equals(lower)) {
      return lower;
    }
    return null;
  }

  private static String formatCanonicalOrigin(
      String scheme, String host, int port, String rawAuthority) {
    if (port == 0 || port > 65535 || rawAuthority == null) {
      return null;
    }
    String expectedRawAuthority = port < 0 ? host : host + ":" + port;
    if (!expectedRawAuthority.equalsIgnoreCase(rawAuthority)) {
      return null;
    }
    int defaultPort = "https".equals(scheme) ? 443 : 80;
    int effectivePort = port < 0 ? defaultPort : port;
    String normalizedHost = host.toLowerCase(Locale.ROOT);
    if (effectivePort == defaultPort) {
      return scheme + "://" + normalizedHost;
    }
    return scheme + "://" + normalizedHost + ":" + effectivePort;
  }

  private static boolean hasMalformedPercentEncoding(String text) {
    int length = text.length();
    for (int i = 0; i < length; i++) {
      if (text.charAt(i) != '%') {
        continue;
      }
      if (i + 2 >= length || !isHexDigit(text.charAt(i + 1)) || !isHexDigit(text.charAt(i + 2))) {
        return true;
      }
    }
    return false;
  }

  private static boolean isHexDigit(char ch) {
    return (ch >= '0' && ch <= '9')
        || (ch >= 'a' && ch <= 'f')
        || (ch >= 'A' && ch <= 'F');
  }

  private static boolean isSensitiveKey(String rawKey) {
    if (matchesSensitiveToken(rawKey)) {
      return true;
    }
    String current = rawKey;
    for (int round = 0; round < MAX_DECODE_ROUNDS; round++) {
      String next;
      try {
        next = URLDecoder.decode(current, StandardCharsets.UTF_8);
      } catch (IllegalArgumentException malformedEncoding) {
        return true;
      }
      if (containsControlChar(next) || matchesSensitiveToken(next)) {
        return true;
      }
      if (next.equals(current)) {
        return false;
      }
      current = next;
    }
    return false;
  }

  private static boolean matchesSensitiveToken(String candidate) {
    String normalized = candidate.strip().toLowerCase(Locale.ROOT);
    if (normalized.isEmpty()) {
      return false;
    }
    if (SENSITIVE_QUERY_KEYS.contains(normalized)) {
      return true;
    }
    for (String part : normalized.split("[_\\-.]")) {
      if (SENSITIVE_QUERY_KEYS.contains(part)) {
        return true;
      }
    }
    return false;
  }
}
