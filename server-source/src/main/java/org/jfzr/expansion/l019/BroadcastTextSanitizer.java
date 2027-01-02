/* 【模块职责】提供统一的公告与世界喇叭文本净化器，防御中文称谓冒充、伪造系统前缀与富文本注入。
 * 【上游入口与下游输出】供 L019S2cFrameCodec 及后续 ChatMessagePolicy/GmCommunityOperations 接线调用，输出已转义安全文本。
 * 【线程模型与不变量】全静态无状态纯函数，线程安全；先校验原始码点上限再转义实体，正文路径对控制字符与伪造前缀 fail-closed。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动后执行 python3 server-source/build.py 并运行 org.jfzr.expansion.L019BroadcastSanitizerTest。
 */
package org.jfzr.expansion.l019;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;

/**
 * Stateless text sanitizer for player megaphone messages, player event notices, and GM/system
 * announcements.
 */
public final class BroadcastTextSanitizer {
  public static final int MAX_SENDER_NAME_CODE_POINTS = 32;
  public static final int MAX_SENDER_NAME_RAW_LENGTH = 256;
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
    String bounded = capRawLength(rawName, MAX_SENDER_NAME_RAW_LENGTH);
    String stripped = normalizeSpaceSeparators(stripDisallowedCodePoints(bounded)).strip();
    if (stripped.isEmpty()) {
      return fallbackPlayerName(characterId);
    }
    stripped = truncateCodePoints(stripped, MAX_SENDER_NAME_CODE_POINTS).strip();
    if (stripped.isEmpty()) {
      return fallbackPlayerName(characterId);
    }
    String escaped = escapeRichText(stripped);
    if (isReservedSenderTitle(stripped)) {
      return "Player:" + escaped;
    }
    return escaped;
  }

  public static String sanitizeSystemLabel(String rawLabel) {
    String bounded = capRawLength(rawLabel, MAX_SENDER_NAME_RAW_LENGTH);
    String stripped = normalizeSpaceSeparators(stripDisallowedCodePoints(bounded)).strip();
    if (stripped.isEmpty()) {
      return "SYSTEM";
    }
    stripped = truncateCodePoints(stripped, MAX_SENDER_NAME_CODE_POINTS).strip();
    if (stripped.isEmpty()) {
      return "SYSTEM";
    }
    return escapeRichText(stripped);
  }

  public static String sanitizePlayerBody(String rawText, int maxCodePoints) {
    String validated = validateBodyInput(rawText, maxCodePoints);
    if (hasForgedSystemPrefix(validated)) {
      throw new IllegalArgumentException("Forged system notice prefix is not allowed");
    }
    return escapeRichText(validated);
  }

  public static String sanitizeSystemNotice(String rawText, int maxCodePoints) {
    String validated = validateBodyInput(rawText, maxCodePoints);
    return escapeRichText(validated);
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
    if (!Character.isValidCodePoint(cp) || Character.isISOControl(cp)) {
      return true;
    }
    int type = Character.getType(cp);
    if (type == Character.FORMAT || type == Character.SURROGATE) {
      return true;
    }
    if (cp == 0x2028 || cp == 0x2029) {
      return true;
    }
    return isInvisibleFillerOrSelector(cp) || isNonCharacter(cp);
  }

  private static boolean isInvisibleFillerOrSelector(int cp) {
    if (cp == 0x034F || (cp >= 0xFE00 && cp <= 0xFE0F) || (cp >= 0xE0100 && cp <= 0xE01EF)) {
      return true;
    }
    return cp == 0x3164
        || cp == 0xFFA0
        || cp == 0x2800
        || cp == 0x115F
        || cp == 0x1160
        || cp == 0x180E;
  }

  private static boolean isNonCharacter(int cp) {
    return (cp >= 0xFDD0 && cp <= 0xFDEF) || ((cp & 0xFFFF) >= 0xFFFE);
  }

  public static boolean hasDisallowedCodePoint(String value) {
    if (value == null || value.isEmpty()) {
      return false;
    }
    return value.codePoints().anyMatch(BroadcastTextSanitizer::isDisallowedCodePoint);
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
    if (matchesCompressedPrefixBeforeDelimiter(leadingStripped)) {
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
    String stripped = normalizeSpaceSeparators(rawText).strip();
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

  private static String fallbackPlayerName(int characterId) {
    return "Player#" + characterId;
  }

  private static String capRawLength(String raw, int maxRawLength) {
    if (raw == null || raw.isEmpty()) {
      return "";
    }
    if (raw.length() <= maxRawLength) {
      return raw;
    }
    int limit = maxRawLength;
    if (Character.isHighSurrogate(raw.charAt(limit - 1))) {
      limit--;
    }
    return raw.substring(0, limit);
  }

  private static String normalizeSpaceSeparators(String value) {
    if (value == null || value.isEmpty()) {
      return "";
    }
    StringBuilder out = new StringBuilder(value.length());
    for (int i = 0; i < value.length(); ) {
      int cp = value.codePointAt(i);
      i += Character.charCount(cp);
      if (Character.getType(cp) == Character.SPACE_SEPARATOR) {
        out.append(' ');
      } else {
        out.appendCodePoint(cp);
      }
    }
    return out.toString();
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
    String cleaned = normalizeSpaceSeparators(stripDisallowedCodePoints(value));
    String normalized = Normalizer.normalize(cleaned, Normalizer.Form.NFKC);
    return normalizeSpaceSeparators(normalized).toLowerCase(Locale.ROOT).strip();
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
    int idx = 0;
    while (idx < folded.length()
        && isDecorativeChar(folded.charAt(idx))
        && OPENING_BRACKET_CHARS.indexOf(folded.charAt(idx)) < 0) {
      idx++;
    }
    return idx < folded.length() && OPENING_BRACKET_CHARS.indexOf(folded.charAt(idx)) >= 0;
  }

  private static boolean matchesCompressedPrefixBeforeDelimiter(String leadingStripped) {
    int delimIdx = findFirstDelimiterIndex(leadingStripped);
    if (delimIdx <= 0) {
      return false;
    }
    String compressed = stripAllDecorative(leadingStripped.substring(0, delimIdx));
    if (compressed.isEmpty()) {
      return false;
    }
    return RESERVED_ZH_TITLES.contains(compressed)
        || RESERVED_EN_TITLES.contains(compressed)
        || UNBRACKETED_FORGED_ZH_PREFIXES.contains(compressed);
  }

  private static int findFirstDelimiterIndex(String text) {
    for (int i = 0; i < text.length(); i++) {
      if (HEADER_DELIMITER_CHARS.indexOf(text.charAt(i)) >= 0) {
        return i;
      }
    }
    return -1;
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
    if (startsWithBracket) {
      return true;
    }
    while (nextIdx < leadingStripped.length()
        && Character.isWhitespace(leadingStripped.charAt(nextIdx))) {
      nextIdx++;
    }
    return nextIdx < leadingStripped.length()
        && HEADER_DELIMITER_CHARS.indexOf(leadingStripped.charAt(nextIdx)) >= 0;
  }
}
