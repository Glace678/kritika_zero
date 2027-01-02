// 【职责】提供 LauncherApi 单值鉴权头提取与管理令牌最小长度/控制字符强度校验的独立防线胶囊。
// 【上下游】供 LauncherApi.resolveAdminToken/isValidControlSecret/verifyAdminToken 接线调用；无外部依赖。
// 【线程/不变量】无状态纯静态守卫，线程安全；仅放行 size()==1 的单值鉴权头与 >=40 字符无控制字符的外部管理令牌。
// 【验证入口】JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 与 org.jfzr.redteam.fuzz.L075_LauncherAuthHeaderTest。
package org.jfzr.redteam.guards;

import com.sun.net.httpserver.Headers;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;

public final class L075_LauncherAuthHeaderGuard {
  public static final int MIN_ADMIN_TOKEN_LENGTH = 40;
  public static final int AUTO_TOKEN_BYTES = 32;
  public static final String CONTROL_HEADER = "X-JFZR-Control";
  public static final String ADMIN_TOKEN_HEADER = "X-JFZR-Admin-Token";

  private static final SecureRandom RANDOM = new SecureRandom();

  private L075_LauncherAuthHeaderGuard() {}

  /**
   * 严格提取单值鉴权请求头：仅当该头存在且恰好包含 1 个非空、无控制字符的值时返回该值，否则返回 null。
   */
  public static String extractUniqueAuthHeader(Headers headers, String headerName) {
    if (headers == null || headerName == null || headerName.isBlank()) {
      return null;
    }
    List<String> values = headers.get(headerName);
    if (values == null || values.size() != 1) {
      return null;
    }
    String value = values.get(0);
    if (value == null || value.isBlank() || containsControlChar(value)) {
      return null;
    }
    return value;
  }

  /**
   * 校验单值鉴权请求头并与预期密钥执行常量时间比对，拒绝缺失、重复或含控制字符的请求头。
   */
  public static boolean matchesUniqueAuthHeader(
      Headers headers, String headerName, String expectedSecret) {
    if (expectedSecret == null || expectedSecret.isEmpty() || containsControlChar(expectedSecret)) {
      return false;
    }
    String provided = extractUniqueAuthHeader(headers, headerName);
    if (provided == null) {
      return false;
    }
    return constantTimeEquals(expectedSecret, provided);
  }

  /**
   * 校验显式配置的外部管理令牌：强制无控制字符、去首尾空格后长度 >= 40，且不等于控制密钥。
   */
  public static String validateConfiguredAdminToken(String token, String controlSecret) {
    if (token == null) {
      throw new IllegalStateException("Invalid launcher admin token: null");
    }
    if (containsControlChar(token)) {
      throw new IllegalStateException("Invalid launcher admin token: control character");
    }
    String trimmed = token.trim();
    if (trimmed.length() < MIN_ADMIN_TOKEN_LENGTH) {
      throw new IllegalStateException(
          "Invalid launcher admin token: length must be at least " + MIN_ADMIN_TOKEN_LENGTH);
    }
    if (controlSecret != null && constantTimeEquals(controlSecret, trimmed)) {
      throw new IllegalStateException("Invalid launcher admin token: must differ from control key");
    }
    return trimmed;
  }

  /**
   * 解析管理令牌：显式配置时执行强令牌校验，未配置（null 或空串）时保留原 32 字节（64 位十六进制）随机生成行为。
   */
  public static String resolveAdminToken(String configuredToken, String controlSecret) {
    if (configuredToken != null && !configuredToken.isEmpty()) {
      return validateConfiguredAdminToken(configuredToken, controlSecret);
    }
    byte[] buffer = new byte[AUTO_TOKEN_BYTES];
    String generated;
    do {
      RANDOM.nextBytes(buffer);
      generated = HexFormat.of().formatHex(buffer);
    } while (controlSecret != null && constantTimeEquals(controlSecret, generated));
    return generated;
  }

  private static boolean containsControlChar(String text) {
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c < 0x20 || c == 0x7F || Character.isISOControl(c)) {
        return true;
      }
    }
    return false;
  }

  private static boolean constantTimeEquals(String expected, String actual) {
    return MessageDigest.isEqual(
        expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
  }
}
