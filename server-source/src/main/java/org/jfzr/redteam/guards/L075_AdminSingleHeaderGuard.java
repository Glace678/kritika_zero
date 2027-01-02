// 【职责】提供 AdminControlPlane 安全 HTTP 头单值校验与唯一 Cookie 提取的 fail-closed 防线胶囊。
// 【上下游】供 AdminControlPlane.dispatch/body/cookie 单行接线调用；零状态纯静态守卫，不持有会话或 I/O 资源。
// 【线程/不变量】全部公开方法线程安全且无副作用；不改变 JDK 21 HttpServer 既有重复 Host 头 400 拦截行为。
// 【验证入口】JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 与 org.jfzr.redteam.fuzz.L075_AdminMultiHeaderTest。
package org.jfzr.redteam.guards;

import com.sun.net.httpserver.Headers;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Fail-closed single-value guard for AdminControlPlane security headers and session cookies.
 *
 * <p>Eliminates reverse-proxy / backend header-splitting discrepancies caused by {@code
 * Headers.getFirst(...)} and first-match {@code Cookie} scanning.
 */
public final class L075_AdminSingleHeaderGuard {
  public static final List<String> SINGLE_VALUE_SECURITY_HEADERS =
      List.of("Origin", "Referer", "Sec-Fetch-Site", "Content-Type", "X-P9-CSRF");

  private static final Set<String> NO_INTERNAL_WHITESPACE_HEADERS =
      Set.of("origin", "referer", "sec-fetch-site", "x-p9-csrf");

  private L075_AdminSingleHeaderGuard() {}

  /**
   * Validates that {@code headerName} appears at most once in {@code headers} and carries a single
   * well-formed value without comma-concatenated smuggling, control characters, or blank payloads.
   *
   * @return {@code null} when the header is absent; otherwise the stripped single value.
   * @throws IllegalArgumentException when the header is duplicated, comma-folded, blank, or invalid
   */
  public static String validateSingleHeader(Headers headers, String headerName) {
    if (headers == null || headerName == null || headerName.isBlank()) {
      throw new IllegalArgumentException("invalid_header_lookup");
    }
    String normalizedName = headerName.strip();
    List<String> values = headers.get(normalizedName);
    if (values == null || values.isEmpty()) {
      return null;
    }
    if (values.size() > 1) {
      throw new IllegalArgumentException("duplicate_header:" + normalizedName);
    }
    return validateSingleValue(normalizedName, values.get(0));
  }

  /**
   * Extracts a unique cookie value by exact name across all {@code Cookie} header lines.
   *
   * <p>Rejects duplicate occurrences of {@code cookieName} within the same header or across
   * multiple {@code Cookie} headers, as well as comma-folded or control-character payloads.
   *
   * @return {@code null} when {@code cookieName} is absent; otherwise the unique stripped value.
   * @throws IllegalArgumentException when {@code cookieName} appears more than once or is malformed
   */
  public static String extractUniqueCookie(Headers headers, String cookieName) {
    if (headers == null || cookieName == null || cookieName.isBlank()) {
      throw new IllegalArgumentException("invalid_cookie_lookup");
    }
    String targetName = cookieName.strip();
    List<String> cookieLines = headers.get("Cookie");
    if (cookieLines == null || cookieLines.isEmpty()) {
      return null;
    }
    String matchedValue = null;
    int matchCount = 0;
    for (String line : cookieLines) {
      if (line == null || containsControlChar(line)) {
        throw new IllegalArgumentException("invalid_cookie_header");
      }
      for (String part : line.split(";")) {
        String candidate = extractCookieMatch(part, targetName);
        if (candidate == null) {
          continue;
        }
        matchCount++;
        if (matchCount > 1) {
          throw new IllegalArgumentException("duplicate_cookie:" + targetName);
        }
        matchedValue = candidate;
      }
    }
    return matchedValue;
  }

  /**
   * Validates all five AdminControlPlane single-value security headers and uniqueness of the {@code
   * P9} session cookie in a single call.
   *
   * @throws IllegalArgumentException when any security header or {@code P9} cookie violates
   *     single-value invariants
   */
  public static void validateAdminSecurityHeaders(Headers headers) {
    for (String headerName : SINGLE_VALUE_SECURITY_HEADERS) {
      validateSingleHeader(headers, headerName);
    }
    extractUniqueCookie(headers, "P9");
  }

  private static String validateSingleValue(String headerName, String rawValue) {
    if (rawValue == null || containsControlChar(rawValue)) {
      throw new IllegalArgumentException("invalid_header_value:" + headerName);
    }
    String trimmed = rawValue.strip();
    if (trimmed.isEmpty()) {
      throw new IllegalArgumentException("blank_header:" + headerName);
    }
    if (trimmed.indexOf(',') >= 0) {
      throw new IllegalArgumentException("multi_value_header:" + headerName);
    }
    String lowerName = headerName.toLowerCase(Locale.ROOT);
    if (NO_INTERNAL_WHITESPACE_HEADERS.contains(lowerName) && containsWhitespace(trimmed)) {
      throw new IllegalArgumentException("whitespace_in_header:" + headerName);
    }
    return trimmed;
  }

  private static String extractCookieMatch(String rawPart, String targetName) {
    String piece = rawPart.strip();
    if (piece.isEmpty()) {
      return null;
    }
    int eqIndex = piece.indexOf('=');
    if (eqIndex <= 0) {
      return null;
    }
    String name = piece.substring(0, eqIndex).strip();
    if (!name.equals(targetName)) {
      return null;
    }
    String value = piece.substring(eqIndex + 1).strip();
    if (value.indexOf(',') >= 0 || containsWhitespace(value) || containsControlChar(value)) {
      throw new IllegalArgumentException("invalid_cookie_value:" + targetName);
    }
    return value;
  }

  private static boolean containsControlChar(String text) {
    return text.codePoints().anyMatch(Character::isISOControl);
  }

  private static boolean containsWhitespace(String text) {
    return text.codePoints().anyMatch(Character::isWhitespace);
  }
}
