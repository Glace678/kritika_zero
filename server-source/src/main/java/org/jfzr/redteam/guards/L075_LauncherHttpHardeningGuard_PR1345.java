// 【模块职责】加固 LauncherApi 的 Host/Referer、表单 Content-Type、CRLF 清洗、错误脱敏与安全响应头。
// 【上游入口与下游输出】供 LauncherApi.handle、route、reply 调用，拦截跨站简单请求、DNS 重绑定与异常泄露。
// 【线程模型与不变量】无状态纯函数，线程安全；合法回环启动器表单请求 100% 兼容放行。
// 【修改后的验证入口】运行 org.jfzr.redteam.fuzz.AdminHttpControlFuzzTest 验证启动器五维正反例。
package org.jfzr.redteam.guards;

import com.sun.net.httpserver.Headers;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Defense capsule for L075-F04 (raw exception disclosure), L075-F05 (CRLF/control-char injection),
 * L075-F10 (malicious Host / cross-site Referer), and L075-F11 (text/plain POST & missing security
 * response headers) on LauncherApi.
 */
public final class L075_LauncherHttpHardeningGuard_PR1345 {
  private static final Pattern FORM_KEY_PATTERN = Pattern.compile("^[a-zA-Z0-9_]{1,40}$");
  private static final String GENERIC_BAD_REQUEST = "\u8bf7\u6c42\u53c2\u6570\u65e0\u6548";
  private static final Set<String> SAFE_BUSINESS_MESSAGES =
      Set.of(
          "\u8d26\u53f7\u987b\u4e3a 3 \u81f3 32 \u4f4d\u5b57\u6bcd\u3001\u6570\u5b57\u6216\u4e0b\u5212\u7ebf",
          "\u5bc6\u7801\u987b\u4e3a 6 \u81f3 128 \u4f4d",
          "\u8d26\u53f7\u5df2\u5b58\u5728\uff0c\u8bf7\u76f4\u63a5\u767b\u5f55",
          "\u7ecf\u9a8c\u500d\u7387\u5fc5\u987b\u4e3a 1 \u81f3 20 \u7684\u6574\u6570",
          "\u767b\u5f55\u8bf7\u6c42\u8fc7\u591a\uff0c\u8bf7\u7a0d\u540e\u91cd\u8bd5");

  private L075_LauncherHttpHardeningGuard_PR1345() {}

  /** Applies hardened security response headers matching AdminControlPlane baseline. */
  public static void applySecurityHeaders(Headers responseHeaders) {
    if (responseHeaders == null) {
      return;
    }
    responseHeaders.set("Cache-Control", "no-store");
    responseHeaders.set("X-Content-Type-Options", "nosniff");
    responseHeaders.set("X-Frame-Options", "DENY");
    responseHeaders.set("Referrer-Policy", "no-referrer");
    responseHeaders.set(
        "Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'; base-uri 'none'");
  }

  /** Validates loopback Host header against the listener's bound port to prevent DNS rebinding. */
  public static boolean isAllowedLoopbackHost(String host, int port) {
    if (host == null || host.isEmpty() || containsControlChar(host) || port <= 0) {
      return false;
    }
    String suffix = ":" + port;
    return host.equals("127.0.0.1" + suffix) || host.equals("localhost" + suffix);
  }

  /** Rejects any cross-site Referer header while allowing absent or same-origin loopback Referer. */
  public static boolean isAllowedLoopbackReferer(String referer, String host) {
    return L075_AdminRequestOriginGuard.isAllowedReferer(referer, host, false);
  }

  /** Enforces strict application/x-www-form-urlencoded Content-Type on POST endpoints. */
  public static boolean isFormUrlEncoded(String contentType) {
    if (contentType == null || contentType.isEmpty() || containsControlChar(contentType)) {
      return false;
    }
    String mediaType = contentType.split(";", 2)[0].strip();
    return "application/x-www-form-urlencoded".equalsIgnoreCase(mediaType);
  }

  /**
   * Parses form-urlencoded POST body strictly: rejects oversize payloads, malformed pairs, invalid
   * keys, duplicates, invalid percent escapes, and any ISO control characters (including CRLF).
   */
  public static Map<String, String> parseStrictFormBody(byte[] bodyBytes, int maxBytes) {
    if (bodyBytes == null || bodyBytes.length > maxBytes) {
      throw new IllegalArgumentException("invalid_body_length");
    }
    String raw = new String(bodyBytes, StandardCharsets.UTF_8);
    Map<String, String> result = new HashMap<>();
    if (raw.isEmpty()) {
      return result;
    }
    if (containsControlChar(raw)) {
      throw new IllegalArgumentException("invalid_control_char");
    }
    for (String pair : raw.split("&", -1)) {
      parsePair(pair, result);
    }
    return result;
  }

  /**
   * Collapses raw JDK IllegalArgumentException / NumberFormatException / URLDecoder messages into a
   * safe generic message while preserving allowlisted user-facing validation errors.
   */
  public static String safeClientErrorMessage(IllegalArgumentException ex) {
    if (ex == null || ex instanceof NumberFormatException) {
      return GENERIC_BAD_REQUEST;
    }
    String msg = ex.getMessage();
    if (msg != null && SAFE_BUSINESS_MESSAGES.contains(msg)) {
      return msg;
    }
    return GENERIC_BAD_REQUEST;
  }

  private static void parsePair(String pair, Map<String, String> result) {
    String[] parts = pair.split("=", 2);
    if (parts.length != 2) {
      throw new IllegalArgumentException("invalid_form_pair");
    }
    String key = decodeStrict(parts[0]);
    String value = decodeStrict(parts[1]);
    if (!FORM_KEY_PATTERN.matcher(key).matches()) {
      throw new IllegalArgumentException("invalid_form_key");
    }
    if (containsControlChar(key) || containsControlChar(value)) {
      throw new IllegalArgumentException("invalid_control_char");
    }
    if (result.putIfAbsent(key, value) != null) {
      throw new IllegalArgumentException("duplicate_form_key");
    }
  }

  private static String decodeStrict(String encoded) {
    try {
      return URLDecoder.decode(encoded, StandardCharsets.UTF_8);
    } catch (IllegalArgumentException invalidEscape) {
      throw new IllegalArgumentException("invalid_url_encoding");
    }
  }

  private static boolean containsControlChar(String text) {
    return text.codePoints().anyMatch(Character::isISOControl);
  }
}
