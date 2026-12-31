// 【模块职责】清洗内存剖析日志与取证摘要，剥离控制字符与 ANSI 转义序列并强制硬截断。
// 【上游入口与下游输出】L002MemoryProfileGuard 与 L002FairPlayBridge 调用；输出纯可打印 ASCII 摘要。
// 【线程模型与不变量】无状态纯函数，线程安全；输出绝不含 0x00-0x1F、0x7F 或 ANSI ESC，且长度严格有界。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整白名单或截断长度后运行 L002MemoryProfileGuardTest。
package org.jfzr.expansion.l002;

/** Strict ASCII printable whitelist sanitizer and zero-deserialization control-byte scanner. */
public final class L002LogSanitizer {
  public static final int DEFAULT_MAX_LOG_CHARS = 96;
  public static final int DEFAULT_MAX_METADATA_CHARS = 64;
  public static final int DEFAULT_HEX_PREVIEW_BYTES = 16;
  private static final char[] HEX = "0123456789ABCDEF".toCharArray();

  private L002LogSanitizer() {}

  public static String sanitize(String raw) {
    return sanitize(raw, DEFAULT_MAX_LOG_CHARS);
  }

  public static String sanitizeMetadata(String raw) {
    return sanitize(raw, DEFAULT_MAX_METADATA_CHARS);
  }

  public static String sanitize(String raw, int maxChars) {
    if (raw == null || raw.isEmpty() || maxChars <= 0) {
      return "";
    }
    int limit = Math.min(maxChars, DEFAULT_MAX_LOG_CHARS);
    int scanLimit = Math.min(raw.length(), limit * 4);
    StringBuilder out = new StringBuilder(Math.min(raw.length(), limit));
    int index = 0;
    while (index < scanLimit && out.length() < limit) {
      char ch = raw.charAt(index);
      if (ch == 0x1B) {
        index = skipAnsiEscape(raw, index, scanLimit);
        continue;
      }
      appendSafeChar(out, ch);
      index++;
    }
    return out.toString();
  }

  public static String sanitizeBytes(byte[] body, int maxChars) {
    if (body == null || body.length == 0 || maxChars <= 0) {
      return "";
    }
    int limit = Math.min(maxChars, DEFAULT_MAX_LOG_CHARS);
    int scanLimit = Math.min(body.length, limit * 4);
    StringBuilder out = new StringBuilder(Math.min(body.length, limit));
    int index = 0;
    while (index < scanLimit && out.length() < limit) {
      int value = body[index] & 0xFF;
      if (value == 0x1B) {
        index = skipAnsiEscapeBytes(body, index, scanLimit);
        continue;
      }
      appendSafeChar(out, (char) value);
      index++;
    }
    return out.toString();
  }

  /** Scans raw payload bytes in place with zero String/buffer allocation. */
  public static boolean containsControlBytes(byte[] body) {
    if (body == null || body.length == 0) {
      return false;
    }
    for (byte raw : body) {
      int value = raw & 0xFF;
      if (value < 0x20 || value == 0x7F) {
        return true;
      }
    }
    return false;
  }

  public static boolean containsControlChars(String text) {
    if (text == null || text.isEmpty()) {
      return false;
    }
    for (int i = 0; i < text.length(); i++) {
      char ch = text.charAt(i);
      if (ch < 0x20 || ch == 0x7F || (ch >= 0x80 && ch <= 0x9F)) {
        return true;
      }
    }
    return false;
  }

  public static String hexSummary(byte[] body, int maxBytes, int maxChars) {
    if (body == null || body.length == 0 || maxBytes <= 0 || maxChars <= 0) {
      return "";
    }
    int limitChars = Math.min(maxChars, DEFAULT_MAX_METADATA_CHARS);
    int byteCount = Math.min(body.length, Math.min(maxBytes, limitChars / 2));
    StringBuilder out = new StringBuilder(byteCount * 2);
    for (int i = 0; i < byteCount; i++) {
      int value = body[i] & 0xFF;
      out.append(HEX[(value >>> 4) & 0x0F]);
      out.append(HEX[value & 0x0F]);
    }
    return out.toString();
  }

  private static void appendSafeChar(StringBuilder out, char ch) {
    if (ch >= 0x20 && ch <= 0x7E) {
      out.append(ch);
      return;
    }
    if (ch == '\r' || ch == '\n' || ch == '\t' || ch == '\0') {
      out.append('_');
    }
  }

  private static int skipAnsiEscape(String raw, int escIndex, int limit) {
    int next = escIndex + 1;
    if (next >= limit || raw.charAt(next) != '[') {
      return next;
    }
    int cursor = next + 1;
    while (cursor < limit) {
      char ch = raw.charAt(cursor);
      cursor++;
      if (ch >= 0x40 && ch <= 0x7E) {
        return cursor;
      }
    }
    return cursor;
  }

  private static int skipAnsiEscapeBytes(byte[] body, int escIndex, int limit) {
    int next = escIndex + 1;
    if (next >= limit || (body[next] & 0xFF) != '[') {
      return next;
    }
    int cursor = next + 1;
    while (cursor < limit) {
      int value = body[cursor] & 0xFF;
      cursor++;
      if (value >= 0x40 && value <= 0x7E) {
        return cursor;
      }
    }
    return cursor;
  }
}
