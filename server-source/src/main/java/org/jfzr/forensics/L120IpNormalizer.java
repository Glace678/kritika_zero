// 【模块职责】提供无 DNS 阻塞的 IPv4/IPv6 字面量识别、规范化及自由文本 IP 替换能力。
// 【上游入口与下游输出】L120PiiRedactor 调用规范化与自由文本扫描；输出规范 IP 字符串或假名替换文本。
// 【线程模型与不变量】纯无状态工具类，线程安全；绝不触发主机名 DNS 解析，IPv4-mapped IPv6 统一归一化为 IPv4。
// 【安全修改指南（供人类与轻量 AI 阅读）】先扫 IPv6 再扫 IPv4 以防 ::ffff:x.x.x.x 拆散；修改后跑 L120EvidenceBundleExporterTest_PR1443。

package org.jfzr.forensics;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.Locale;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Pure literal IPv4/IPv6 validator, normalizer, and free-text scanner for L120 redaction. */
public final class L120IpNormalizer {
  private static final Pattern IPV6_CANDIDATE =
      Pattern.compile("\\[?[0-9a-fA-F:.]+(?:%[A-Za-z0-9_.-]+)?\\]?");

  private static final Pattern IPV4_CANDIDATE =
      Pattern.compile("(?<![0-9.])(\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3})(?![0-9.])");

  private L120IpNormalizer() {}

  public static String normalizeIp(String raw) {
    if (raw == null) {
      return "";
    }
    String text = stripBracketsAndZone(raw.trim());
    if (text.isEmpty()) {
      return "";
    }
    String lower = text.toLowerCase(Locale.ROOT);
    if (lower.startsWith("::ffff:")) {
      String suffix = lower.substring(7);
      if (isIpv4Literal(suffix)) {
        return canonicalizeIpv4(suffix);
      }
    }
    if (isIpv4Literal(lower)) {
      return canonicalizeIpv4(lower);
    }
    if (isIpv6Literal(lower)) {
      return canonicalizeIpv6(lower);
    }
    return lower;
  }

  public static String replaceIpsInText(
      String text, Function<String, String> replacer, boolean[] changed) {
    String afterV6 = replaceIpv6InText(text, replacer, changed);
    return replaceIpv4InText(afterV6, replacer, changed);
  }

  public static boolean isIpv4Literal(String text) {
    if (text == null || text.isEmpty()) {
      return false;
    }
    String[] parts = text.split("\\.", -1);
    if (parts.length != 4) {
      return false;
    }
    for (String part : parts) {
      if (!isValidOctet(part)) {
        return false;
      }
    }
    return true;
  }

  public static boolean isIpv6Literal(String text) {
    if (text == null || text.length() < 2) {
      return false;
    }
    int colonCount = countChar(text, ':');
    if (colonCount < 2) {
      return false;
    }
    boolean hasDoubleColon = text.contains("::");
    if (hasDoubleColon && text.indexOf("::") != text.lastIndexOf("::")) {
      return false;
    }
    if (text.contains(".")) {
      return isIpv4MappedIpv6(text, hasDoubleColon);
    }
    return isPureIpv6Groups(text, hasDoubleColon);
  }

  private static String replaceIpv6InText(
      String text, Function<String, String> replacer, boolean[] changed) {
    if (!text.contains(":")) {
      return text;
    }
    Matcher matcher = IPV6_CANDIDATE.matcher(text);
    StringBuilder out = new StringBuilder();
    while (matcher.find()) {
      String token = matcher.group();
      int bodyEnd = trimTrailingPunctuationIndex(token);
      String body = token.substring(0, bodyEnd);
      String trailing = token.substring(bodyEnd);
      String stripped = stripBracketsAndZone(body);
      if (isIpv6Literal(stripped)) {
        matcher.appendReplacement(
            out, Matcher.quoteReplacement(replacer.apply(body) + trailing));
        changed[0] = true;
      } else {
        matcher.appendReplacement(out, Matcher.quoteReplacement(token));
      }
    }
    matcher.appendTail(out);
    return out.toString();
  }

  private static int trimTrailingPunctuationIndex(String token) {
    int end = token.length();
    while (end > 0) {
      char last = token.charAt(end - 1);
      if (last == '.') {
        end--;
      } else if (last == ':') {
        boolean isDoubleColon = end >= 2 && token.charAt(end - 2) == ':';
        boolean isTripleColon = end >= 3 && token.charAt(end - 3) == ':';
        if (!isDoubleColon || isTripleColon) {
          end--;
        } else {
          break;
        }
      } else {
        break;
      }
    }
    return end;
  }

  private static String replaceIpv4InText(
      String text, Function<String, String> replacer, boolean[] changed) {
    if (!text.contains(".")) {
      return text;
    }
    Matcher matcher = IPV4_CANDIDATE.matcher(text);
    StringBuilder out = new StringBuilder();
    while (matcher.find()) {
      String token = matcher.group(1);
      if (isIpv4Literal(token)) {
        matcher.appendReplacement(out, Matcher.quoteReplacement(replacer.apply(token)));
        changed[0] = true;
      } else {
        matcher.appendReplacement(out, Matcher.quoteReplacement(token));
      }
    }
    matcher.appendTail(out);
    return out.toString();
  }

  private static String stripBracketsAndZone(String text) {
    String result = text;
    if (result.startsWith("[") && result.endsWith("]") && result.length() >= 2) {
      result = result.substring(1, result.length() - 1).trim();
    }
    int zone = result.indexOf('%');
    if (zone >= 0) {
      result = result.substring(0, zone).trim();
    }
    return result;
  }

  private static String canonicalizeIpv4(String ipv4) {
    String[] parts = ipv4.split("\\.", -1);
    return Integer.parseInt(parts[0])
        + "."
        + Integer.parseInt(parts[1])
        + "."
        + Integer.parseInt(parts[2])
        + "."
        + Integer.parseInt(parts[3]);
  }

  private static String canonicalizeIpv6(String ipv6) {
    String normalizedInput = ipv6;
    if (normalizedInput.contains(".")) {
      int lastColon = normalizedInput.lastIndexOf(':');
      if (lastColon >= 0) {
        String ipv4Part = normalizedInput.substring(lastColon + 1);
        if (isIpv4Literal(ipv4Part)) {
          normalizedInput = normalizedInput.substring(0, lastColon + 1) + canonicalizeIpv4(ipv4Part);
        }
      }
    }
    try {
      InetAddress addr = InetAddress.getByName(normalizedInput);
      if (addr instanceof Inet6Address) {
        return addr.getHostAddress().toLowerCase(Locale.ROOT);
      }
      return addr.getHostAddress().toLowerCase(Locale.ROOT);
    } catch (Exception ex) {
      return normalizedInput;
    }
  }

  private static boolean isValidOctet(String part) {
    if (part.isEmpty() || part.length() > 3) {
      return false;
    }
    int value = 0;
    for (int i = 0; i < part.length(); i++) {
      char c = part.charAt(i);
      if (c < '0' || c > '9') {
        return false;
      }
      value = value * 10 + (c - '0');
    }
    return value <= 255;
  }

  private static boolean isIpv4MappedIpv6(String text, boolean hasDoubleColon) {
    if (text.startsWith(":") && !text.startsWith("::")) {
      return false;
    }
    int lastColon = text.lastIndexOf(':');
    if (lastColon < 0) {
      return false;
    }
    String ipv4Part = text.substring(lastColon + 1);
    if (!isIpv4Literal(ipv4Part)) {
      return false;
    }
    String prefix = text.substring(0, lastColon);
    if (prefix.endsWith(":")) {
      prefix = prefix + "0";
    }
    return validateIpv6GroupCount(prefix, hasDoubleColon, 6);
  }

  private static boolean isPureIpv6Groups(String text, boolean hasDoubleColon) {
    if (text.startsWith(":") && !text.startsWith("::")) {
      return false;
    }
    if (text.endsWith(":") && !text.endsWith("::")) {
      return false;
    }
    return validateIpv6GroupCount(text, hasDoubleColon, 8);
  }

  private static boolean validateIpv6GroupCount(
      String text, boolean hasDoubleColon, int expectedMax) {
    String[] parts = text.split(":", -1);
    int nonEmpty = 0;
    for (String part : parts) {
      if (part.isEmpty()) {
        continue;
      }
      if (!isHexGroup(part)) {
        return false;
      }
      nonEmpty++;
    }
    return hasDoubleColon ? nonEmpty < expectedMax : nonEmpty == expectedMax;
  }

  private static boolean isHexGroup(String part) {
    if (part.isEmpty() || part.length() > 4) {
      return false;
    }
    for (int i = 0; i < part.length(); i++) {
      char c = part.charAt(i);
      boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
      if (!hex) {
        return false;
      }
    }
    return true;
  }

  private static int countChar(String text, char target) {
    int count = 0;
    for (int i = 0; i < text.length(); i++) {
      if (text.charAt(i) == target) {
        count++;
      }
    }
    return count;
  }
}
