// 【模块职责】提供 L014 工单/举报模块的统一权威文本校验净化、备注校验与 CSV/JSON 安全导出转义。
// 【上游入口与下游输出】由 L014PetitionGuardService、L014GmPetitionService 与 L014PetitionReceiptNotifier 统一调用；底层只读委托 org.jfzr.util.TextSanitizer。
// 【线程模型与不变量】纯无状态静态工具类，线程安全；入库前严禁 HTML 实体转义，仅在 CSV/JSON 输出层转义；拦截 NUL、ISO 控制符、Character.FORMAT（含 Bidi/零宽）、孤立代理对与非字符。
// 【修改后的验证入口】运行 L014PetitionFloodGuardTest、L014GmWorkbenchAndReceiptTest 与 L014GmPetitionWorkbenchTest。

package org.jfzr.expansion.l014;

import java.text.Normalizer;
import java.util.Locale;
import org.jfzr.admin.AdminSupport;
import org.jfzr.util.TextSanitizer;

/** Unified stateless input sanitizer and CSV/JSON output guard for L014 petitions and reports. */
public final class L014InputSanitizer {
  public static final int MAX_TITLE_CODE_POINTS = 120;
  public static final int MAX_TITLE_UTF8_BYTES = 360;
  public static final int MAX_TARGET_NAME_CODE_POINTS = 64;
  public static final int MAX_TARGET_NAME_UTF8_BYTES = 192;
  public static final int MAX_CONTENT_CODE_POINTS = 2000;
  public static final int MAX_CONTENT_UTF8_BYTES = 6000;
  public static final int MAX_REASON_CODE_POINTS = 512;
  public static final int MAX_REASON_UTF8_BYTES = 1536;
  public static final int MAX_RESOLUTION_NOTE_LENGTH = 500;
  public static final int MAX_RESOLUTION_UTF8_BYTES = 1500;
  public static final int MAX_DISPLAY_TEXT_LENGTH = 2000;
  public static final int MAX_CONSECUTIVE_NEWLINES = 2;

  private L014InputSanitizer() {}

  /** Rejects NUL, disallowed ISO controls, Bidi/FORMAT, lone surrogates, and noncharacters. */
  public static void rejectNulAndBidi(String value, String fieldName) {
    rejectNulAndBidi(value, fieldName, true);
  }

  /** Rejects NUL, disallowed ISO controls (including TAB), Bidi/FORMAT, lone surrogates, and noncharacters. */
  public static void rejectNulAndBidi(String value, String fieldName, boolean allowNewline) {
    if (value == null) {
      throw new IllegalArgumentException(fieldName + " must not be null");
    }
    int len = value.length();
    for (int i = 0; i < len; ) {
      int cp = value.codePointAt(i);
      i += Character.charCount(cp);
      if (cp == '\0') {
        throw new IllegalArgumentException(fieldName + " contains NUL byte");
      }
      if (!allowNewline && (cp == '\r' || cp == '\n' || cp == 0x0085 || cp == 0x2028 || cp == 0x2029)) {
        throw new IllegalArgumentException(fieldName + " must not contain line breaks");
      }
      if (cp == '\t' || TextSanitizer.isDisallowedCodePoint(cp, allowNewline)) {
        throw new IllegalArgumentException(fieldName + " contains disallowed character");
      }
    }
  }

  /** Validates and trims a single-line petition title (<=120 code points, <=360 UTF-8 bytes) without HTML escaping. */
  public static String sanitizeTitle(String title) {
    return sanitizeSingleLine(title, "title", MAX_TITLE_CODE_POINTS, MAX_TITLE_UTF8_BYTES);
  }

  /** Validates and trims a single-line report target name (<=64 code points, <=192 UTF-8 bytes) without HTML escaping. */
  public static String sanitizeTargetName(String targetName) {
    return sanitizeSingleLine(
        targetName, "targetName", MAX_TARGET_NAME_CODE_POINTS, MAX_TARGET_NAME_UTF8_BYTES);
  }

  /** Normalizes a report target name via NFKC and validates it for storage and case-insensitive dedup. */
  public static String normalizeReportTargetName(String targetName) {
    String clean = sanitizeTargetName(targetName);
    String nfkc = Normalizer.normalize(clean, Normalizer.Form.NFKC).trim();
    return sanitizeTargetName(nfkc);
  }

  /** Computes the canonical NFKC + lowercase dedup key for a report target name. */
  public static String reportTargetDedupKey(String targetName) {
    return normalizeReportTargetName(targetName).toLowerCase(Locale.ROOT);
  }

  /** Validates and normalizes multi-line petition content (<=2000 code points, <=6000 UTF-8 bytes) without HTML escaping. */
  public static String sanitizeContent(String content) {
    return sanitizeMultiLine(content, "content", MAX_CONTENT_CODE_POINTS, MAX_CONTENT_UTF8_BYTES);
  }

  /** Validates and normalizes multi-line report reason (<=512 code points, <=1536 UTF-8 bytes) without HTML escaping. */
  public static String sanitizeReason(String reason) {
    return sanitizeMultiLine(reason, "reason", MAX_REASON_CODE_POINTS, MAX_REASON_UTF8_BYTES);
  }

  /** Validates an optional multi-line petition resolution without HTML escaping. */
  public static String sanitizeOptionalResolution(String resolution) {
    if (resolution == null || resolution.isBlank()) {
      return "";
    }
    return sanitizeMultiLine(
        resolution, "resolution", MAX_RESOLUTION_NOTE_LENGTH, MAX_RESOLUTION_UTF8_BYTES);
  }

  /** Strips all TextSanitizer-disallowed code points, trims whitespace, and bounds length without splitting surrogates. */
  public static String sanitizeText(String raw, int maxLength) {
    if (raw == null || raw.isEmpty() || maxLength <= 0) {
      return "";
    }
    StringBuilder out = new StringBuilder(Math.min(raw.length(), maxLength));
    for (int i = 0; i < raw.length(); ) {
      int cp = raw.codePointAt(i);
      int charCount = Character.charCount(cp);
      i += charCount;
      if (TextSanitizer.isDisallowedCodePoint(cp)) {
        continue;
      }
      out.appendCodePoint(cp);
    }
    return boundUtf16(out.toString().trim(), maxLength);
  }

  /** Strictly validates a GM resolution note: non-blank, no disallowed/Bidi/control chars, within maxLength. */
  public static String validateResolutionNote(String raw, int maxLength) {
    if (raw == null || maxLength <= 0) {
      throw new IllegalArgumentException("Resolution note is required");
    }
    if (hasControlChars(raw)) {
      throw new IllegalArgumentException("Resolution note contains disallowed characters");
    }
    String trimmed = raw.trim();
    if (trimmed.isEmpty()) {
      throw new IllegalArgumentException("Resolution note must not be blank");
    }
    int maxUtf8Bytes = Math.min(Integer.MAX_VALUE / 3, maxLength) * 3;
    validateLimits(trimmed, "Resolution note", maxLength, maxUtf8Bytes, false);
    return trimmed;
  }

  /** Returns true if value contains any NUL, ISO control, Bidi/FORMAT, lone surrogate, or noncharacter. */
  public static boolean hasControlChars(String value) {
    return TextSanitizer.hasDisallowedCodePoint(value, false);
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

  private static String sanitizeSingleLine(
      String raw, String fieldName, int maxCodePoints, int maxUtf8Bytes) {
    rejectNulAndBidi(raw, fieldName, false);
    String trimmed = raw.trim();
    if (trimmed.isEmpty()) {
      throw new IllegalArgumentException(fieldName + " must not be blank");
    }
    validateLimits(trimmed, fieldName, maxCodePoints, maxUtf8Bytes, false);
    return trimmed;
  }

  private static String sanitizeMultiLine(
      String raw, String fieldName, int maxCodePoints, int maxUtf8Bytes) {
    rejectNulAndBidi(raw, fieldName, true);
    String normalized = normalizeAndBoundNewlines(raw).trim();
    if (normalized.isEmpty()) {
      throw new IllegalArgumentException(fieldName + " must not be blank");
    }
    validateLimits(normalized, fieldName, maxCodePoints, maxUtf8Bytes, true);
    return normalized;
  }

  private static void validateLimits(
      String text, String fieldName, int maxCodePoints, int maxUtf8Bytes, boolean allowNewlines) {
    try {
      TextSanitizer.validateText(text, maxCodePoints, maxUtf8Bytes, allowNewlines);
    } catch (IllegalArgumentException ex) {
      String msg = ex.getMessage() == null ? "invalid" : ex.getMessage();
      if (msg.contains("max code points")) {
        throw new IllegalArgumentException(
            fieldName + " exceeds max code points " + maxCodePoints, ex);
      }
      if (msg.contains("max UTF-8 bytes")) {
        throw new IllegalArgumentException(
            fieldName + " exceeds max UTF-8 bytes " + maxUtf8Bytes, ex);
      }
      throw new IllegalArgumentException(fieldName + " " + msg, ex);
    }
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
