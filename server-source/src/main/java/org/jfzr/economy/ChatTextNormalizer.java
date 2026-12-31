/* 【模块职责】提供聊天边界的不可见字符拦截、保留称谓规范化骨架折叠与 NFKC 敏感词区间遮蔽。
 * 【上游入口与下游输出】仅由 ChatMessagePolicy 内部调用；不修改正常发信名原文或持久化状态。
 * 【线程模型与不变量】纯无状态静态工具类，线程安全；偏移映射保证不拆断代理对且严格不越界。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更规则后运行 ChatSenderSanitizationRegression 与 PhaseCMultiplayerRegression。
 */
package org.jfzr.economy;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.util.TextSanitizer;

final class ChatTextNormalizer {
  private static final Set<String> RESERVED_SENDER_TITLES =
      Set.of("system", "guide", "perf", "room", "gm", "admin", "notice");

  private ChatTextNormalizer() {}

  static boolean isDisallowedChatCodePoint(int cp) {
    if (TextSanitizer.isDisallowedCodePoint(cp)) {
      return true;
    }
    return cp == 0x034F
        || cp == 0x115F
        || cp == 0x1160
        || cp == 0x17B4
        || cp == 0x17B5
        || (cp >= 0x180B && cp <= 0x180D)
        || cp == 0x180F
        || cp == 0x2800
        || cp == 0x3164
        || (cp >= 0xFE00 && cp <= 0xFE0F)
        || cp == 0xFFA0
        || (cp >= 0xE0100 && cp <= 0xE01EF);
  }

  static boolean hasDisallowedChatCodePoint(String value) {
    if (value == null || value.isEmpty()) {
      return false;
    }
    for (int i = 0; i < value.length(); ) {
      int cp = value.codePointAt(i);
      i += Character.charCount(cp);
      if (isDisallowedChatCodePoint(cp)) {
        return true;
      }
    }
    return false;
  }

  static boolean isReservedSenderTitle(String value) {
    String skeleton = buildReservedDetectionSkeleton(value);
    int start = 0;
    while (start < skeleton.length()) {
      int cp = skeleton.codePointAt(start);
      if (Character.isLetterOrDigit(cp)) {
        break;
      }
      start += Character.charCount(cp);
    }
    String core = skeleton.substring(start);
    for (String reserved : RESERVED_SENDER_TITLES) {
      if (!core.startsWith(reserved)) {
        continue;
      }
      int nextIdx = reserved.length();
      if (nextIdx == core.length()) {
        return true;
      }
      char next = core.charAt(nextIdx);
      if (next < 'a' || next > 'z') {
        return true;
      }
    }
    return false;
  }

  private static String buildReservedDetectionSkeleton(String value) {
    String nfkc = Normalizer.normalize(value, Normalizer.Form.NFKC);
    StringBuilder out = new StringBuilder(nfkc.length());
    for (int i = 0; i < nfkc.length(); ) {
      int cp = nfkc.codePointAt(i);
      i += Character.charCount(cp);
      int type = Character.getType(cp);
      if (type == Character.NON_SPACING_MARK || type == Character.ENCLOSING_MARK) {
        continue;
      }
      out.appendCodePoint(foldConfusableLetter(cp));
    }
    return out.toString().toLowerCase(Locale.ROOT);
  }

  private static int foldConfusableLetter(int cp) {
    return switch (cp) {
      case 0x0410, 0x0430, 0x0391, 0x03B1 -> 'a';
      case 0x0412, 0x0392 -> 'b';
      case 0x0421, 0x0441 -> 'c';
      case 0x0415, 0x0435, 0x0395, 0x03B5 -> 'e';
      case 0x041D, 0x0397 -> 'h';
      case 0x0406, 0x0456, 0x0399, 0x03B9 -> 'i';
      case 0x0408, 0x0458 -> 'j';
      case 0x041A, 0x043A, 0x039A, 0x03BA -> 'k';
      case 0x041C, 0x043C, 0x039C -> 'm';
      case 0x039D, 0x03BD -> 'n';
      case 0x041E, 0x043E, 0x039F, 0x03BF -> 'o';
      case 0x0420, 0x0440, 0x03A1, 0x03C1 -> 'p';
      case 0x0405, 0x0455 -> 's';
      case 0x0422, 0x0442, 0x03A4, 0x03C4 -> 't';
      case 0x0425, 0x0445, 0x03A7 -> 'x';
      case 0x0423, 0x0443, 0x03A5, 0x03C5 -> 'y';
      case 0x0396 -> 'z';
      default -> cp;
    };
  }

  static String maskProfanity(String value, List<Pattern> patterns) {
    if (patterns.isEmpty() || value.isEmpty()) {
      return value;
    }
    StringBuilder norm = new StringBuilder(value.length());
    int[] origStart = new int[value.length() + 16];
    int[] origEnd = new int[value.length() + 16];
    int normLen = 0;
    for (int srcStart = 0; srcStart < value.length(); ) {
      int cp = value.codePointAt(srcStart);
      int srcEnd = srcStart + Character.charCount(cp);
      String piece = Normalizer.normalize(value.substring(srcStart, srcEnd), Normalizer.Form.NFKC);
      for (int j = 0; j < piece.length(); j++) {
        if (normLen == origStart.length) {
          origStart = Arrays.copyOf(origStart, origStart.length * 2);
          origEnd = Arrays.copyOf(origEnd, origEnd.length * 2);
        }
        norm.append(piece.charAt(j));
        origStart[normLen] = srcStart;
        origEnd[normLen] = srcEnd;
        normLen++;
      }
      srcStart = srcEnd;
    }
    List<int[]> spans = collectProfanitySpans(norm.toString(), patterns, origStart, origEnd);
    return spans.isEmpty() ? value : applyProfanityMasks(value, spans);
  }

  private static List<int[]> collectProfanitySpans(
      String normalized, List<Pattern> patterns, int[] origStart, int[] origEnd) {
    List<int[]> spans = new ArrayList<>();
    for (Pattern pattern : patterns) {
      Matcher matcher = pattern.matcher(normalized);
      while (matcher.find()) {
        if (matcher.end() > matcher.start()) {
          spans.add(new int[] {origStart[matcher.start()], origEnd[matcher.end() - 1]});
        }
      }
    }
    return spans;
  }

  private static String applyProfanityMasks(String value, List<int[]> spans) {
    spans.sort(Comparator.comparingInt((int[] a) -> a[0]).thenComparingInt(a -> a[1]));
    StringBuilder out = new StringBuilder(value.length());
    int cursor = 0;
    int curStart = spans.get(0)[0];
    int curEnd = spans.get(0)[1];
    for (int i = 1; i < spans.size(); i++) {
      int[] next = spans.get(i);
      if (next[0] < curEnd) {
        curEnd = Math.max(curEnd, next[1]);
        continue;
      }
      out.append(value, cursor, curStart).append("***");
      cursor = curEnd;
      curStart = next[0];
      curEnd = next[1];
    }
    out.append(value, cursor, curStart).append("***").append(value, curEnd, value.length());
    return out.toString();
  }
}
