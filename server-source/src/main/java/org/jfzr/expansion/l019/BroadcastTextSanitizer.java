/* 【模块职责】提供统一的公告与世界喇叭文本净化器，防御中文称谓冒充、伪造系统前缀与富文本注入。
 * 【上游入口与下游输出】供 L019S2cFrameCodec 及后续 ChatMessagePolicy/GmCommunityOperations 接线调用，输出已转义安全文本。
 * 【线程模型与不变量】全静态无状态纯函数，线程安全；先校验原始码点上限再转义实体，正文路径对控制字符与伪造前缀 fail-closed。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动后执行 python3 server-source/build.py 并运行 org.jfzr.expansion.L019BroadcastSanitizerTest。
 */
package org.jfzr.expansion.l019;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import org.jfzr.util.TextSanitizer;

/**
 * Stateless text sanitizer for player megaphone messages, player event notices, and GM/system
 * announcements.
 */
public final class BroadcastTextSanitizer {
  public static final int MAX_SENDER_NAME_CODE_POINTS = 32;
  public static final int MAX_UTF8_BYTES_PER_CODE_POINT = 4;
  public static final int MAX_SENDER_NAME_UTF8_BYTES =
      MAX_SENDER_NAME_CODE_POINTS * MAX_UTF8_BYTES_PER_CODE_POINT;
  public static final int DEFAULT_PLAYER_MAX_CODE_POINTS = 120;
  public static final int DEFAULT_SYSTEM_MAX_CODE_POINTS = 240;
  private static final int MIN_RAW_LENGTH_CAP = 480;

  private static final List<String> RESERVED_EN_TITLES =
      List.of("system", "guide", "perf", "room", "gm", "admin", "notice");

  private static final List<String> RESERVED_ZH_TITLES =
      List.of("系统公告", "系统", "公告", "官方", "管理员", "客服", "运营", "版主");

  private static final List<String> UNBRACKETED_FORGED_ZH_PREFIXES =
      List.of("系统公告", "官方公告", "系统通知", "全服公告", "系统提示", "系统消息");

  private static final String DECORATIVE_CHARS =
      " \t\u3000[]【】()（）{}<>《》「」『』〈〉［］:：-_—–·•*|/!！,，.。~～";

  private static final String OPENING_BRACKET_CHARS = "[【［(（<《「『〈{";
  private static final String HEADER_DELIMITER_CHARS = "]】］)）>》」』〉}:：-—–|!！";

  public enum Origin {
    PLAYER_MEGAPHONE,
    PLAYER_EVENT,
    SYSTEM_GM
  }

  private BroadcastTextSanitizer() {}

  public static String sanitizeSenderName(String rawName, int characterId) {
    String stripped = stripDisallowedCodePoints(rawName).strip();
    if (stripped.isEmpty()) {
      return fallbackPlayerName(characterId);
    }
    stripped = truncateCodePoints(stripped, MAX_SENDER_NAME_CODE_POINTS).strip();
    if (stripped.isEmpty()) {
      return fallbackPlayerName(characterId);
    }
    String prefix = isReservedSenderTitle(stripped) ? "Player:" : "";
    String bounded = escapeWithinUtf8Limit(prefix, stripped, MAX_SENDER_NAME_UTF8_BYTES);
    return bounded.isEmpty() ? fallbackPlayerName(characterId) : bounded;
  }

  public static String sanitizeSystemLabel(String rawLabel) {
    String stripped = stripDisallowedCodePoints(rawLabel).strip();
    if (stripped.isEmpty()) {
      return "SYSTEM";
    }
    stripped = truncateCodePoints(stripped, MAX_SENDER_NAME_CODE_POINTS).strip();
    if (stripped.isEmpty()) {
      return "SYSTEM";
    }
    String bounded = escapeWithinUtf8Limit("", stripped, MAX_SENDER_NAME_UTF8_BYTES);
    return bounded.isEmpty() ? "SYSTEM" : bounded;
  }

  public static String sanitizePlayerBody(String rawText, int maxCodePoints) {
    String validated = validateBodyInput(rawText, maxCodePoints);
    if (hasForgedSystemPrefix(validated)) {
      throw new IllegalArgumentException("Forged system notice prefix is not allowed");
    }
    return escapeAndVerifyUtf8Limit(validated, maxCodePoints);
  }

  public static String sanitizeSystemNotice(String rawText, int maxCodePoints) {
    String validated = validateBodyInput(rawText, maxCodePoints);
    return escapeAndVerifyUtf8Limit(validated, maxCodePoints);
  }

  public static int maxUtf8BytesForCodePoints(int maxCodePoints) {
    if (maxCodePoints <= 0) {
      throw new IllegalArgumentException("maxCodePoints must be positive");
    }
    long limit = (long) maxCodePoints * MAX_UTF8_BYTES_PER_CODE_POINT;
    return (int) Math.min(Integer.MAX_VALUE, limit);
  }

  public static String sanitizeByOrigin(Origin origin, String rawText, int maxCodePoints) {
    if (origin == null) {
      throw new IllegalArgumentException("Origin must not be null");
    }
    if (origin == Origin.PLAYER_MEGAPHONE) {
      return sanitizePlayerBody(rawText, maxCodePoints);
    }
    return sanitizeSystemNotice(rawText, maxCodePoints);
  }

  public static String escapeRichText(String value) {
    if (value == null || value.isEmpty()) {
      return "";
    }
    return value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("[", "&#91;")
        .replace("]", "&#93;");
  }

  public static boolean isDisallowedCodePoint(int cp) {
    return TextSanitizer.isDisallowedCodePoint(cp);
  }

  public static boolean hasDisallowedCodePoint(String value) {
    return TextSanitizer.hasDisallowedCodePoint(value);
  }

  public static boolean isReservedSenderTitle(String value) {
    if (value == null || value.isEmpty()) {
      return false;
    }
    String folded = foldForMatching(value);
    String leadingStripped = stripLeadingDecorative(folded);
    if (matchesEnglishTitle(leadingStripped)) {
      return true;
    }
    String compact = stripAllDecorative(folded);
    return matchesChineseTitle(compact) || matchesEnglishTitle(compact);
  }

  public static boolean hasForgedSystemPrefix(String value) {
    if (value == null || value.isEmpty()) {
      return false;
    }
    String folded = foldForMatching(value);
    String compact = stripAllDecorative(folded);
    if (startsWithAny(compact, UNBRACKETED_FORGED_ZH_PREFIXES)) {
      return true;
    }
    boolean startsWithBracket = startsWithOpeningBracket(folded);
    String leadingStripped = stripLeadingDecorative(folded);
    if (matchesBracketedOrDelimitedTitle(leadingStripped, startsWithBracket)) {
      return true;
    }
    if (startsWithBracket) {
      return matchesChineseTitle(compact) || matchesEnglishTitle(compact);
    }
    return false;
  }

  private static String validateBodyInput(String rawText, int maxCodePoints) {
    if (maxCodePoints <= 0) {
      throw new IllegalArgumentException("maxCodePoints must be positive");
    }
    if (rawText == null || rawText.length() > rawLengthCap(maxCodePoints)) {
      throw new IllegalArgumentException("Broadcast text is null or exceeds raw length cap");
    }
    if (hasDisallowedCodePoint(rawText)) {
      throw new IllegalArgumentException("Broadcast text contains disallowed control/format chars");
    }
    String stripped = rawText.strip();
    int codePoints = stripped.codePointCount(0, stripped.length());
    if (codePoints == 0 || codePoints > maxCodePoints) {
      throw new IllegalArgumentException("Broadcast text is empty or exceeds code point limit");
    }
    return stripped;
  }

  private static int rawLengthCap(int maxCodePoints) {
    long scaled = (long) maxCodePoints * 4L;
    long bounded = Math.max(MIN_RAW_LENGTH_CAP, scaled);
    return (int) Math.min(Integer.MAX_VALUE, bounded);
  }

  private static String escapeAndVerifyUtf8Limit(String validated, int maxCodePoints) {
    String escaped = escapeRichText(validated);
    int maxUtf8Bytes = maxUtf8BytesForCodePoints(maxCodePoints);
    if (TextSanitizer.utf8Length(escaped) > maxUtf8Bytes) {
      throw new IllegalArgumentException(
          "Escaped broadcast text exceeds UTF-8 byte limit: " + maxUtf8Bytes);
    }
    return escaped;
  }

  private static String escapeWithinUtf8Limit(String prefix, String value, int maxUtf8Bytes) {
    StringBuilder out = new StringBuilder(Math.min(maxUtf8Bytes, value.length() * 2 + prefix.length()));
    out.append(prefix);
    int utf8Bytes = TextSanitizer.utf8Length(prefix);
    for (int i = 0; i < value.length(); ) {
      int cp = value.codePointAt(i);
      i += Character.charCount(cp);
      String piece = escapeCodePoint(cp);
      int pieceBytes = TextSanitizer.utf8Length(piece);
      if (utf8Bytes + pieceBytes > maxUtf8Bytes) {
        break;
      }
      out.append(piece);
      utf8Bytes += pieceBytes;
    }
    return out.toString().strip();
  }

  private static String escapeCodePoint(int cp) {
    return switch (cp) {
      case '&' -> "&amp;";
      case '<' -> "&lt;";
      case '>' -> "&gt;";
      case '[' -> "&#91;";
      case ']' -> "&#93;";
      default -> new String(Character.toChars(cp));
    };
  }

  private static String fallbackPlayerName(int characterId) {
    return "Player#" + characterId;
  }

  private static String stripDisallowedCodePoints(String raw) {
    if (raw == null || raw.isEmpty()) {
      return "";
    }
    StringBuilder out = new StringBuilder(raw.length());
    for (int i = 0; i < raw.length(); ) {
      int cp = raw.codePointAt(i);
      i += Character.charCount(cp);
      if (!isDisallowedCodePoint(cp)) {
        out.appendCodePoint(cp);
      }
    }
    return out.toString();
  }

  private static String truncateCodePoints(String text, int maxCodePoints) {
    if (text.codePointCount(0, text.length()) <= maxCodePoints) {
      return text;
    }
    int endIndex = text.offsetByCodePoints(0, maxCodePoints);
    return text.substring(0, endIndex);
  }

  private static String foldForMatching(String value) {
    String cleaned = stripDisallowedCodePoints(value);
    String normalized = Normalizer.normalize(cleaned, Normalizer.Form.NFKC);
    return normalized.toLowerCase(Locale.ROOT).strip();
  }

  private static String stripLeadingDecorative(String value) {
    int start = 0;
    while (start < value.length() && isDecorativeChar(value.charAt(start))) {
      start++;
    }
    return value.substring(start);
  }

  private static String stripAllDecorative(String value) {
    StringBuilder out = new StringBuilder(value.length());
    for (int i = 0; i < value.length(); i++) {
      char ch = value.charAt(i);
      if (!isDecorativeChar(ch)) {
        out.append(ch);
      }
    }
    return out.toString();
  }

  private static boolean isDecorativeChar(char ch) {
    return Character.isWhitespace(ch) || DECORATIVE_CHARS.indexOf(ch) >= 0;
  }

  private static boolean startsWithOpeningBracket(String folded) {
    return !folded.isEmpty() && OPENING_BRACKET_CHARS.indexOf(folded.charAt(0)) >= 0;
  }

  private static boolean matchesEnglishTitle(String candidate) {
    for (String reserved : RESERVED_EN_TITLES) {
      if (startsWithEnglishBoundary(candidate, reserved)) {
        return true;
      }
    }
    return false;
  }

  private static boolean startsWithEnglishBoundary(String candidate, String reserved) {
    if (!candidate.startsWith(reserved)) {
      return false;
    }
    int nextIdx = reserved.length();
    if (nextIdx == candidate.length()) {
      return true;
    }
    char next = candidate.charAt(nextIdx);
    return next < 'a' || next > 'z';
  }

  private static boolean matchesChineseTitle(String candidate) {
    return startsWithAny(candidate, RESERVED_ZH_TITLES);
  }

  private static boolean startsWithAny(String candidate, List<String> prefixes) {
    for (String prefix : prefixes) {
      if (candidate.startsWith(prefix)) {
        return true;
      }
    }
    return false;
  }

  private static boolean matchesBracketedOrDelimitedTitle(
      String leadingStripped, boolean startsWithBracket) {
    for (String title : RESERVED_ZH_TITLES) {
      if (matchesHeaderToken(leadingStripped, title, startsWithBracket, false)) {
        return true;
      }
    }
    for (String title : RESERVED_EN_TITLES) {
      if (matchesHeaderToken(leadingStripped, title, startsWithBracket, true)) {
        return true;
      }
    }
    return false;
  }

  private static boolean matchesHeaderToken(
      String leadingStripped, String token, boolean startsWithBracket, boolean englishToken) {
    if (!leadingStripped.startsWith(token)) {
      return false;
    }
    int nextIdx = token.length();
    if (nextIdx == leadingStripped.length()) {
      return startsWithBracket;
    }
    char next = leadingStripped.charAt(nextIdx);
    if (englishToken && next >= 'a' && next <= 'z') {
      return false;
    }
    return startsWithBracket || HEADER_DELIMITER_CHARS.indexOf(next) >= 0;
  }
}
