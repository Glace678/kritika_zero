// 【模块职责】提供 L014 工单/举报模块的文本净化、备注校验与 CSV/JSON 安全导出转义。
// 【上游入口与下游输出】由 L014GmPetitionService 与 L014PetitionReceiptNotifier 调用，输出无控制字符且防注入的安全文本。
// 【线程模型与不变量】纯无状态静态工具类，线程安全；绝不截断 UTF-16 代理对，CSV 单元格严格逃逸 =/+/-/@ 公式前缀。
// 【修改后的验证入口】运行 org.jfzr.expansion.L014GmPetitionWorkbenchTest 验证注入转义与边界校验。

package org.jfzr.expansion.l014;

import org.jfzr.admin.AdminSupport;

/** Stateless input sanitizer and CSV/JSON injection guard for L014 GM petition workbench. */
public final class L014InputSanitizer {
  public static final int MAX_RESOLUTION_NOTE_LENGTH = 500;
  public static final int MAX_DISPLAY_TEXT_LENGTH = 2000;

  private L014InputSanitizer() {}

  /** Strips ISO control characters, trims whitespace, and bounds length without splitting surrogates. */
  public static String sanitizeText(String raw, int maxLength) {
    if (raw == null || raw.isEmpty() || maxLength <= 0) {
      return "";
    }
    StringBuilder out = new StringBuilder(Math.min(raw.length(), maxLength));
    for (int i = 0; i < raw.length(); ) {
      int cp = raw.codePointAt(i);
      int charCount = Character.charCount(cp);
      i += charCount;
      if (Character.isISOControl(cp)) {
        continue;
      }
      out.appendCodePoint(cp);
    }
    return boundUtf16(out.toString().trim(), maxLength);
  }

  /** Strictly validates a GM resolution note: non-blank, no ISO control chars, within maxLength. */
  public static String validateResolutionNote(String raw, int maxLength) {
    if (raw == null || maxLength <= 0) {
      throw new IllegalArgumentException("Resolution note is required");
    }
    if (hasControlChars(raw)) {
      throw new IllegalArgumentException("Resolution note contains control characters");
    }
    String trimmed = raw.trim();
    if (trimmed.isEmpty()) {
      throw new IllegalArgumentException("Resolution note must not be blank");
    }
    if (trimmed.length() > maxLength) {
      throw new IllegalArgumentException("Resolution note exceeds max length: " + maxLength);
    }
    return trimmed;
  }

  public static boolean hasControlChars(String value) {
    if (value == null) {
      return false;
    }
    return value.codePoints().anyMatch(Character::isISOControl);
  }

  /** Neutralizes spreadsheet formula prefixes (=, +, -, @) with leading apostrophe and applies RFC 4180 quoting. */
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
    return first == '=' || first == '+' || first == '-' || first == '@';
  }

  private static String boundUtf16(String text, int maxLength) {
    if (text.length() <= maxLength) {
      return text;
    }
    int end = maxLength;
    if (end > 0 && Character.isSurrogatePair(text.charAt(end - 1), text.charAt(end))) {
      end--;
    }
    return text.substring(0, end);
  }
}
