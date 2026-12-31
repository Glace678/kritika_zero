// 【模块职责】提供 L014 工单与玩家举报的严格白名单输入净化与纯文本转义。
// 【上下游】由 L014PetitionGuardService 在写库前统一调用，不访问数据库或网络。
// 【线程模型与不变量】无状态纯函数，线程安全；拒绝 NUL、双向控制符及非法 ISO 控制符，防日志伪造与存储型 XSS。
// 【验证入口】执行 server-source/src/test/java/org/jfzr/expansion/L014PetitionFloodAndInjectionTest.java。

package org.jfzr.expansion.l014;

/** Strict whitelist input sanitizer for L014 petitions and player reports. */
public final class L014InputSanitizer_PR986 {
  public static final int MAX_TITLE_LENGTH = 128;
  public static final int MAX_TARGET_NAME_LENGTH = 64;
  public static final int MAX_CONTENT_LENGTH = 2000;
  public static final int MAX_REASON_LENGTH = 512;
  public static final int MAX_RESOLUTION_LENGTH = 500;
  public static final int MAX_CONSECUTIVE_NEWLINES = 2;

  private L014InputSanitizer_PR986() {}

  /** Rejects NUL bytes, Unicode Bidi controls, and non-newline ISO control characters. */
  public static void rejectNulAndBidi(String value, String fieldName) {
    rejectNulAndBidi(value, fieldName, true);
  }

  /** Rejects NUL bytes, Unicode Bidi controls, and disallowed ISO control characters. */
  public static void rejectNulAndBidi(String value, String fieldName, boolean allowNewline) {
    if (value == null) {
      throw new IllegalArgumentException(fieldName + " must not be null");
    }
    int len = value.length();
    for (int i = 0; i < len; ) {
      int cp = value.codePointAt(i);
      i += Character.charCount(cp);
      validateCodePoint(cp, fieldName, allowNewline);
    }
  }

  private static void validateCodePoint(int cp, String fieldName, boolean allowNewline) {
    if (cp == '\0') {
      throw new IllegalArgumentException(fieldName + " contains NUL byte");
    }
    if (isBidiControl(cp)) {
      throw new IllegalArgumentException(fieldName + " contains Unicode Bidi control");
    }
    if (!allowNewline && isLineBreak(cp)) {
      throw new IllegalArgumentException(fieldName + " must not contain line breaks");
    }
    if (Character.isISOControl(cp) && (!allowNewline || (cp != '\n' && cp != '\r'))) {
      throw new IllegalArgumentException(fieldName + " contains disallowed ISO control char");
    }
  }

  private static boolean isBidiControl(int cp) {
    if (cp >= 0x202A && cp <= 0x202E) {
      return true;
    }
    if (cp >= 0x2066 && cp <= 0x2069) {
      return true;
    }
    return cp == 0x200E || cp == 0x200F || cp == 0x061C;
  }

  private static boolean isLineBreak(int cp) {
    return cp == '\r' || cp == '\n' || cp == 0x0085 || cp == 0x2028 || cp == 0x2029;
  }

  public static String sanitizeTitle(String title) {
    return sanitizeSingleLine(title, "title", MAX_TITLE_LENGTH);
  }

  public static String sanitizeTargetName(String targetName) {
    return sanitizeSingleLine(targetName, "targetName", MAX_TARGET_NAME_LENGTH);
  }

  public static String sanitizeContent(String content) {
    return sanitizeMultiLine(content, "content", MAX_CONTENT_LENGTH);
  }

  public static String sanitizeReason(String reason) {
    return sanitizeMultiLine(reason, "reason", MAX_REASON_LENGTH);
  }

  public static String sanitizeOptionalResolution(String resolution) {
    if (resolution == null || resolution.isBlank()) {
      return "";
    }
    return sanitizeMultiLine(resolution, "resolution", MAX_RESOLUTION_LENGTH);
  }

  private static String sanitizeSingleLine(String raw, String fieldName, int maxLength) {
    rejectNulAndBidi(raw, fieldName, false);
    String trimmed = raw.trim();
    if (trimmed.isEmpty()) {
      throw new IllegalArgumentException(fieldName + " must not be blank");
    }
    if (trimmed.length() > maxLength) {
      throw new IllegalArgumentException(fieldName + " exceeds max length " + maxLength);
    }
    String escaped = escapePlainText(trimmed);
    if (escaped.length() > maxLength) {
      throw new IllegalArgumentException(fieldName + " exceeds escaped max length " + maxLength);
    }
    return escaped;
  }

  private static String sanitizeMultiLine(String raw, String fieldName, int maxLength) {
    rejectNulAndBidi(raw, fieldName, true);
    String normalized = normalizeAndBoundNewlines(raw).trim();
    if (normalized.isEmpty()) {
      throw new IllegalArgumentException(fieldName + " must not be blank");
    }
    if (normalized.length() > maxLength) {
      throw new IllegalArgumentException(fieldName + " exceeds max length " + maxLength);
    }
    String escaped = escapePlainText(normalized);
    if (escaped.length() > maxLength) {
      throw new IllegalArgumentException(fieldName + " exceeds escaped max length " + maxLength);
    }
    return escaped;
  }

  /** Normalizes CRLF/CR to LF and caps consecutive newlines to MAX_CONSECUTIVE_NEWLINES. */
  static String normalizeAndBoundNewlines(String input) {
    StringBuilder out = new StringBuilder(input.length());
    int consecutive = 0;
    int len = input.length();
    for (int i = 0; i < len; i++) {
      char ch = input.charAt(i);
      if (ch == '\r') {
        if (i + 1 < len && input.charAt(i + 1) == '\n') {
          i++;
        }
        consecutive = appendBoundedNewline(out, consecutive);
      } else if (ch == '\n') {
        consecutive = appendBoundedNewline(out, consecutive);
      } else {
        consecutive = 0;
        out.append(ch);
      }
    }
    return out.toString();
  }

  private static int appendBoundedNewline(StringBuilder out, int consecutive) {
    int next = consecutive + 1;
    if (next <= MAX_CONSECUTIVE_NEWLINES) {
      out.append('\n');
    }
    return next;
  }

  /** Escapes HTML markup characters into plain-text entities to prevent stored XSS. */
  public static String escapePlainText(String input) {
    StringBuilder out = new StringBuilder(input.length());
    for (int i = 0; i < input.length(); i++) {
      char ch = input.charAt(i);
      switch (ch) {
        case '&' -> out.append("&amp;");
        case '<' -> out.append("&lt;");
        case '>' -> out.append("&gt;");
        case '"' -> out.append("&quot;");
        case '\'' -> out.append("&#39;");
        default -> out.append(ch);
      }
    }
    return out.toString();
  }
}
