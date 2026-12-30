// 【模块职责】无 DNS 解析地规范化 IPv4 与 IPv6 字面量，统一封禁存储与会话匹配口径。
// 【上游入口与下游输出】FairPlayBanStore 调用本工具规范化地址，输出与 Java/Netty 一致的规范串。
// 【线程模型与不变量】纯函数无共享可变状态；绝不触发阻塞 DNS 查询，非法输入回退为小写原串。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 LiveGmAndBanRegression 与 FairPlaySec01Repro。

package org.jfzr.fairplay;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Locale;

final class FairPlayIpNormalizer {
  private static final int MAX_IPV6_LITERAL_LENGTH = 45;

  private FairPlayIpNormalizer() {}

  static String normalizeIp(String raw) {
    if (raw == null) {
      return "";
    }
    String text = stripBracketsAndZone(raw.trim());
    if (text.isEmpty()) {
      return "";
    }
    String lower = text.toLowerCase(Locale.ROOT);
    if (lower.indexOf(':') < 0) {
      return lower;
    }
    byte[] bytes = parseIpv6Bytes(lower);
    if (bytes == null) {
      return lower;
    }
    return formatCanonicalIpv6(bytes, lower);
  }

  private static String stripBracketsAndZone(String text) {
    String value = text;
    if (value.startsWith("[") && value.endsWith("]") && value.length() >= 2) {
      value = value.substring(1, value.length() - 1).trim();
    }
    int zoneIndex = value.indexOf('%');
    if (zoneIndex >= 0) {
      value = value.substring(0, zoneIndex).trim();
    }
    return value;
  }

  private static String formatCanonicalIpv6(byte[] bytes, String fallback) {
    if (isIpv4MappedBytes(bytes)) {
      return (bytes[12] & 0xFF)
          + "."
          + (bytes[13] & 0xFF)
          + "."
          + (bytes[14] & 0xFF)
          + "."
          + (bytes[15] & 0xFF);
    }
    try {
      return InetAddress.getByAddress(bytes).getHostAddress().toLowerCase(Locale.ROOT);
    } catch (UnknownHostException impossible) {
      return fallback;
    }
  }

  private static boolean isIpv4MappedBytes(byte[] bytes) {
    for (int i = 0; i < 10; i++) {
      if (bytes[i] != 0) {
        return false;
      }
    }
    return bytes[10] == (byte) 0xFF && bytes[11] == (byte) 0xFF;
  }

  private static byte[] parseIpv6Bytes(String text) {
    if (text.length() > MAX_IPV6_LITERAL_LENGTH || !hasOnlyIpv6Chars(text)) {
      return null;
    }
    int doubleColon = text.indexOf("::");
    if (doubleColon >= 0 && text.indexOf("::", doubleColon + 2) >= 0) {
      return null;
    }
    String leftPart = doubleColon >= 0 ? text.substring(0, doubleColon) : text;
    String rightPart = doubleColon >= 0 ? text.substring(doubleColon + 2) : "";
    if (leftPart.startsWith(":") || leftPart.endsWith(":")
        || rightPart.startsWith(":") || rightPart.endsWith(":")) {
      return null;
    }
    int[] leftGroups = parseGroupList(leftPart, doubleColon < 0);
    int[] rightGroups = parseGroupList(rightPart, true);
    if (leftGroups == null || rightGroups == null) {
      return null;
    }
    return assembleIpv6Bytes(leftGroups, rightGroups, doubleColon >= 0);
  }

  private static boolean hasOnlyIpv6Chars(String text) {
    for (int i = 0; i < text.length(); i++) {
      char ch = text.charAt(i);
      boolean hex = (ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f');
      if (!hex && ch != ':' && ch != '.') {
        return false;
      }
    }
    return true;
  }

  private static int[] parseGroupList(String part, boolean allowIpv4Tail) {
    if (part.isEmpty()) {
      return new int[0];
    }
    String[] tokens = part.split(":", -1);
    int[] groups = new int[tokens.length + 1];
    int count = 0;
    for (int i = 0; i < tokens.length; i++) {
      String token = tokens[i];
      if (token.indexOf('.') >= 0) {
        if (!allowIpv4Tail || i != tokens.length - 1 || !isIpv4Literal(token)) {
          return null;
        }
        int ipv4 = parseIpv4Bits(token);
        groups[count++] = (ipv4 >>> 16) & 0xFFFF;
        groups[count++] = ipv4 & 0xFFFF;
        continue;
      }
      int hextet = parseHextet(token);
      if (hextet < 0) {
        return null;
      }
      groups[count++] = hextet;
    }
    int[] result = new int[count];
    System.arraycopy(groups, 0, result, 0, count);
    return result;
  }

  private static int parseHextet(String token) {
    if (token.isEmpty() || token.length() > 4) {
      return -1;
    }
    int value = 0;
    for (int i = 0; i < token.length(); i++) {
      int digit = Character.digit(token.charAt(i), 16);
      if (digit < 0) {
        return -1;
      }
      value = (value << 4) | digit;
    }
    return value;
  }

  private static byte[] assembleIpv6Bytes(int[] left, int[] right, boolean compressed) {
    int total = left.length + right.length;
    if (compressed ? total >= 8 : total != 8) {
      return null;
    }
    byte[] bytes = new byte[16];
    int pos = 0;
    for (int group : left) {
      bytes[pos++] = (byte) ((group >>> 8) & 0xFF);
      bytes[pos++] = (byte) (group & 0xFF);
    }
    pos += (8 - total) * 2;
    for (int group : right) {
      bytes[pos++] = (byte) ((group >>> 8) & 0xFF);
      bytes[pos++] = (byte) (group & 0xFF);
    }
    return bytes;
  }

  static boolean isIpv4Literal(String text) {
    if (text == null || text.isEmpty()) {
      return false;
    }
    int parts = 0;
    int start = 0;
    for (int i = 0; i <= text.length(); i++) {
      if (i == text.length() || text.charAt(i) == '.') {
        if (parseIpv4Octet(text, start, i) < 0) {
          return false;
        }
        parts++;
        start = i + 1;
      }
    }
    return parts == 4;
  }

  private static int parseIpv4Bits(String text) {
    if (!isIpv4Literal(text)) {
      return -1;
    }
    int bits = 0;
    int start = 0;
    for (int i = 0; i <= text.length(); i++) {
      if (i == text.length() || text.charAt(i) == '.') {
        bits = (bits << 8) | parseIpv4Octet(text, start, i);
        start = i + 1;
      }
    }
    return bits;
  }

  private static int parseIpv4Octet(String text, int start, int end) {
    int len = end - start;
    if (len < 1 || len > 3) {
      return -1;
    }
    int value = 0;
    for (int i = start; i < end; i++) {
      char ch = text.charAt(i);
      if (ch < '0' || ch > '9') {
        return -1;
      }
      value = value * 10 + (ch - '0');
    }
    return value <= 255 ? value : -1;
  }
}
