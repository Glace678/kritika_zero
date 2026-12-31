// 【模块职责】拦截管理控制面 URL 查询串明文传密与跨站 Referer 登录 CSRF。
// 【上游入口与下游输出】供 AdminControlPlane.dispatch 与 LauncherApi.route 在路由分派前调用，返回校验结果或抛出参数异常。
// 【线程模型与不变量】无状态纯函数，线程安全；合法同源 Referer 与无密查询串必须 100% 放行。
// 【修改后的验证入口】运行 org.jfzr.redteam.fuzz.AdminHttpControlFuzzTest 验证正反例与接线严格模式。
package org.jfzr.redteam.guards;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;

/**
 * Defense capsule for L075-F01 (query-string secret transmission) and L075-F08 (cross-site Referer
 * login CSRF without Origin).
 */
public final class L075_AdminRequestOriginGuard {
  private static final Set<String> FORBIDDEN_QUERY_KEYS =
      Set.of(
          "password",
          "passwd",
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
          "authorization");

  private L075_AdminRequestOriginGuard() {}

  /** Rejects any URL query string carrying sensitive credential parameter names. */
  public static void rejectQuerySecrets(String rawQuery) {
    if (rawQuery == null || rawQuery.isEmpty()) {
      return;
    }
    if (containsControlChar(rawQuery)) {
      throw new IllegalArgumentException("query_control_char");
    }
    for (String segment : rawQuery.split("&")) {
      if (segment.isEmpty()) {
        continue;
      }
      int eq = segment.indexOf('=');
      String rawKey = eq >= 0 ? segment.substring(0, eq) : segment;
      String normalizedKey = decodeKeyLower(rawKey);
      if (FORBIDDEN_QUERY_KEYS.contains(normalizedKey)) {
        throw new IllegalArgumentException("query_secret_forbidden");
      }
    }
  }

  /**
   * Validates that an optional Referer header matches the expected scheme and validated Host header
   * to block cross-site login CSRF when browsers omit Origin.
   */
  public static boolean isAllowedReferer(String referer, String host, boolean secureCookie) {
    if (referer == null || referer.isEmpty()) {
      return true;
    }
    if (host == null || host.isEmpty() || containsControlChar(referer)) {
      return false;
    }
    URI parsed = parseUriOrNull(referer.strip());
    if (parsed == null || parsed.getScheme() == null || parsed.getHost() == null) {
      return false;
    }
    String expectedScheme = secureCookie ? "https" : "http";
    if (!expectedScheme.equalsIgnoreCase(parsed.getScheme())) {
      return false;
    }
    String authority = formatHostPort(parsed);
    return authority.equalsIgnoreCase(host.strip());
  }

  private static String decodeKeyLower(String rawKey) {
    try {
      return URLDecoder.decode(rawKey, StandardCharsets.UTF_8).strip().toLowerCase(Locale.ROOT);
    } catch (IllegalArgumentException invalidEscape) {
      throw new IllegalArgumentException("query_invalid_encoding");
    }
  }

  private static URI parseUriOrNull(String value) {
    try {
      return URI.create(value);
    } catch (IllegalArgumentException malformed) {
      return null;
    }
  }

  private static String formatHostPort(URI uri) {
    int port = uri.getPort();
    if (port < 0) {
      return uri.getHost();
    }
    return uri.getHost() + ":" + port;
  }

  private static boolean containsControlChar(String text) {
    return text.codePoints().anyMatch(Character::isISOControl);
  }
}
