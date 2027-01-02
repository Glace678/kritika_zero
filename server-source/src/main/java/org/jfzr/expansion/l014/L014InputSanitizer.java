// 【模块职责】提供 L014 工单/举报模块的文本净化、备注校验与 CSV/JSON 安全导出转义。
// 【上游入口与下游输出】由 L014GmPetitionService 与 L014PetitionReceiptNotifier 调用，输出无控制字符且防注入的安全文本。
// 【线程模型与不变量】纯无状态静态工具类，线程安全；绝不截断 UTF-16 代理对，CSV 单元格严格逃逸 =/+/-/@ 公式前缀。
// 【修改后的验证入口】运行 org.jfzr.expansion.L014GmPetitionWorkbenchTest 验证注入转义与边界校验。

package org.jfzr.expansion.l014;

import org.jfzr.admin.AdminSupport;
import org.jfzr.util.TextSanitizer;

/** Stateless input sanitizer and CSV/JSON injection guard for L014 GM petition workbench. */
public final class L014InputSanitizer {
  public static final int MAX_RESOLUTION_NOTE_LENGTH = 500;
  public static final int MAX_DISPLAY_TEXT_LENGTH = 2000;
  private static final int MAX_UTF8_BYTES_PER_UNIT = 3;

  private L014InputSanitizer() {}

  /**
   * Strips disallowed code points (controls, FORMAT/BiDi, lone surrogates, noncharacters), trims
   * whitespace, and bounds UTF-16 and UTF-8 lengths without splitting surrogates.
   */
  public static String sanitizeText(String raw, int maxLength) {
    if (raw == null || raw.isEmpty() || maxLength <= 0) {
      return "";
    }
    StringBuilder out = new StringBuilder(Math.min(raw.length(), maxLength));
    for (int i = 0; i < raw.length(); ) {
      int cp = raw.codePointAt(i);
      i += Character.charCount(cp);
      if (TextSanitizer.isDisallowedCodePoint(cp)) {
        continue;
      }
      out.appendCodePoint(cp);
    }
    return boundText(out.toString().strip(), maxLength, maxUtf8Bytes(maxLength));
  }

  /**
   * Strictly validates a GM resolution note: non-blank, no disallowed code points, within UTF-16
   * and UTF-8 limits.
   */
  public static String validateResolutionNote(String raw, int maxLength) {
    if (raw == null || maxLength <= 0) {
      throw new IllegalArgumentException("Resolution note is required");
    }
    if (hasControlChars(raw)) {
      throw new IllegalArgumentException("Resolution note contains disallowed characters");
    }
    String trimmed = raw.strip();
    if (trimmed.isEmpty()) {
      throw new IllegalArgumentException("Resolution note must not be blank");
    }
    if (trimmed.length() > maxLength) {
      throw new IllegalArgumentException("Resolution note exceeds max length: " + maxLength);
    }
    int maxBytes = maxUtf8Bytes(maxLength);
    if (TextSanitizer.utf8Length(trimmed) > maxBytes) {
      throw new IllegalArgumentException("Resolution note exceeds max UTF-8 bytes: " + maxBytes);
    }
    return trimmed;
  }

  public static boolean hasControlChars(String value) {
    return TextSanitizer.hasDisallowedCodePoint(value);
  }

  /** Neutralizes spreadsheet formula prefixes (=, +, -, @, TAB, CR) with leading apostrophe and applies RFC 4180 quoting. */
  public static String escapeCsvCell(String raw) {
    String clean = sanitizeText(raw, MAX_DISPLAY_TEXT_LENGTH);
    String safe = isFormulaPrefix(clean) ? "'" + clean : clean;
    boolean needsQuote =
        safe.indexOf(',') >= 0
            || safe.indexOf('"') >= 0
            || safe.indexOf('\n') >= 0
            || safe.indexOf('\r') >= 0;
    if (!needsQuote) {
      return safe;
    }
    return "\"" + safe.replace("\"", "\"\"") + "\"";
  }

  /** Serializes structured DTO/export data using AdminSupport's XSS-safe JSON encoder. */
  public static String toJson(Object value) {
    return AdminSupport.json(value);
  }

  private static boolean isFormulaPrefix(String text) {
    if (text.isEmpty()) {
      return false;
    }
    char first = text.charAt(0);
    return first == '='
        || first == '+'
        || first == '-'
        || first == '@'
        || first == '\t'
        || first == '\r';
  }

  private static int maxUtf8Bytes(int maxLength) {
    long bytes = (long) maxLength * MAX_UTF8_BYTES_PER_UNIT;
    return (int) Math.min(Integer.MAX_VALUE, bytes);
  }

  private static String boundText(String text, int maxLength, int maxUtf8Bytes) {
    if (text.length() <= maxLength && TextSanitizer.utf8Length(text) <= maxUtf8Bytes) {
      return text;
    }
    StringBuilder bounded = new StringBuilder(Math.min(text.length(), maxLength));
    int utf8Bytes = 0;
    for (int i = 0; i < text.length(); ) {
      int cp = text.codePointAt(i);
      int charCount = Character.charCount(cp);
      int cpBytes = utf8BytesOf(cp);
      if (bounded.length() + charCount > maxLength || utf8Bytes + cpBytes > maxUtf8Bytes) {
        break;
      }
      bounded.appendCodePoint(cp);
      utf8Bytes += cpBytes;
      i += charCount;
    }
    return bounded.toString();
  }

  private static int utf8BytesOf(int cp) {
    if (cp <= 0x7F) {
      return 1;
    }
    if (cp <= 0x7FF) {
      return 2;
    }
    return cp <= 0xFFFF ? 3 : 4;
  }
}
