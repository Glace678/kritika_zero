// 【职责】提供管理安全开关与系统属性的严格布尔解析防线胶囊，阻断 Boolean.getBoolean 静默降级为 false。
// 【上下游】供 AdminControlPlane 与 LiveGmOperator 通过单行接线调用；零状态纯静态守卫，不持有会话或 I/O 资源。
// 【线程/不变量】全部公开方法线程安全且无副作用；未设置或空白返回 false，修剪后仅接受 true/false，其余值立即抛 IllegalArgumentException。
// 【验证入口】JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 与 org.jfzr.redteam.fuzz.L075_StrictBooleanPropertyGuardTest。
package org.jfzr.redteam.guards;

import java.util.Locale;

public final class L075_StrictBooleanPropertyGuard {
  private static final int MAX_DIAGNOSTIC_VALUE_LENGTH = 64;

  private L075_StrictBooleanPropertyGuard() {}

  /**
   * 严格解析布尔属性值，防止拼写错误或非标准真值（如 "1"、"yes"、"on"、"ture"）静默降级为 false。
   *
   * <p>语义契约：
   * 1. propName 缺失或为空白时立即抛出 IllegalArgumentException；
   * 2. rawValue 为 null 或空白字符串时返回 false（与未配置开关的默认关闭行为一致）；
   * 3. 对 rawValue 执行首尾空白修剪（strip）并按 Locale.ROOT 转小写：仅 "true" 返回 true、"false" 返回 false；
   * 4. 其余任何值立即抛出 IllegalArgumentException（fail-closed）。
   */
  public static boolean parseStrictBoolean(String propName, String rawValue) {
    String normalizedProp = requirePropertyName(propName);
    if (rawValue == null || rawValue.isBlank()) {
      return false;
    }
    String trimmed = rawValue.strip();
    String normalized = trimmed.toLowerCase(Locale.ROOT);
    if ("true".equals(normalized)) {
      return true;
    }
    if ("false".equals(normalized)) {
      return false;
    }
    throw new IllegalArgumentException(
        "invalid_boolean_property:"
            + normalizedProp
            + " (expected true/false, got '"
            + sanitizeDiagnosticValue(trimmed)
            + "')");
  }

  /**
   * 读取并严格解析 JVM 系统属性，作为 Boolean.getBoolean(propName) 的 1 行安全替换入口。
   */
  public static boolean getStrictBoolean(String propName) {
    String normalizedProp = requirePropertyName(propName);
    return parseStrictBoolean(normalizedProp, System.getProperty(normalizedProp));
  }

  private static String requirePropertyName(String propName) {
    if (propName == null || propName.isBlank()) {
      throw new IllegalArgumentException("invalid_property_name");
    }
    return propName.strip();
  }

  private static String sanitizeDiagnosticValue(String value) {
    int limit = Math.min(value.length(), MAX_DIAGNOSTIC_VALUE_LENGTH);
    StringBuilder builder = new StringBuilder(limit);
    for (int i = 0; i < limit; i++) {
      char ch = value.charAt(i);
      if (Character.isISOControl(ch)) {
        builder.append('?');
      } else {
        builder.append(ch);
      }
    }
    if (value.length() > MAX_DIAGNOSTIC_VALUE_LENGTH) {
      builder.append("...");
    }
    return builder.toString();
  }
}
