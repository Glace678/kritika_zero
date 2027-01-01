// 【模块职责】集中提供管理模块的 JSON 和 SQLite 公共操作。
// 【上游入口与下游输出】控制层及管理查询调用辅助函数，得到结构化结果或更新计数。
// 【线程模型与不变量】数据库连接由调用方提供；语句与结果资源应在各自作用域关闭。
// 【安全修改指南（供人类与轻量 AI 阅读）】增减列时在隔离库对照合法查询结果与 JSON 结构。
package org.jfzr.admin;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.sql.*;
import java.util.*;

/**
 * Small JSON writer and parameterized SQL helpers; table/column names are never supplied by the
 * browser.
 */
public final class AdminSupport {
  private AdminSupport() {}

  static String normalizeAccountKey(String raw) {
    return raw == null ? "" : raw.strip().toLowerCase(Locale.ROOT);
  }

  public static void check(boolean ok, String code) {
    if (!ok) {
      throw new IllegalArgumentException(code);
    }
  }

  public static String json(Object inputValue) {
    if (inputValue == null) {
      return "null";
    }

    if (inputValue instanceof Number || inputValue instanceof Boolean) {
      return inputValue.toString();
    }

    if (inputValue instanceof Map<?, ?> map) {
      var stringJoiner = new StringJoiner(",", "{", "}");
      map.forEach(
          (capture863Of, value) ->
              stringJoiner.add(json(capture863Of.toString()) + ":" + json(value)));
      return stringJoiner.toString();
    }
    if (inputValue instanceof Iterable<?> sequence) {
      var currentStringJoiner = new StringJoiner(",", "[", "]");
      for (Object currentValue : sequence) {
        currentStringJoiner.add(json(currentValue));
      }
      return currentStringJoiner.toString();
    }
    var textBuilder = new StringBuilder("\"");
    for (char c : inputValue.toString().toCharArray()) {
      if (c == '"' || c == '\\') {
        textBuilder.append('\\').append(c);
      } else if (c < ' ' || c == '<' || c == '>' || c == '&') {
        textBuilder.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
      } else {
        textBuilder.append(c);
      }
    }
    return textBuilder.append('"').toString();
  }

  public static String sha(String value) throws GeneralSecurityException {
    return HexFormat.of()
        .formatHex(
            MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
  }

  static PreparedStatement prepare(Connection connection, String sql, Object... args)
      throws SQLException {
    var statement = connection.prepareStatement(sql);
    try {
      for (int i = 0; i < args.length; i++) {
        statement.setObject(i + 1, args[i]);
      }
      return statement;
    } catch (SQLException ex) {
      statement.close();
      throw ex;
    }
  }

  public static int update(Connection connection, String sql, Object... args) throws SQLException {
    try (var statement = prepare(connection, sql, args)) {
      return statement.executeUpdate();
    }
  }

  public static List<Map<String, Object>> rows(Connection connection, String sql, Object... args)
      throws SQLException {
    List<Map<String, Object>> out = new ArrayList<>();
    try (var statement = prepare(connection, sql, args);
        var currentRows = statement.executeQuery()) {
      var md = currentRows.getMetaData();
      while (currentRows.next()) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 1; i <= md.getColumnCount(); i++) {
          row.put(md.getColumnLabel(i), currentRows.getObject(i));
        }

        out.add(row);
      }
    }
    return out;
  }

  public static long scalar(Connection connection, String sql, Object... args) throws SQLException {
    try (var statement = prepare(connection, sql, args);
        var currentRows = statement.executeQuery()) {
      check(currentRows.next(), "not_found");
      return currentRows.getLong(1);
    }
  }

  static long number(Map<String, String> input, String key, long low, long high) {
    long n = Long.parseLong(input.getOrDefault(key, "0"));
    check(n >= low && n <= high, "range:" + key);
    return n;
  }

  static long requiredNumber(Map<String, String> input, String key, long low, long high) {
    check(input != null, "missing:" + key);
    String raw = input.get(key);
    check(raw != null && !raw.isBlank(), "missing:" + key);
    long n = Long.parseLong(raw.strip());
    check(n >= low && n <= high, "range:" + key);
    return n;
  }

  static String text(Map<String, String> input, String key, int length) {
    String currentText = input.getOrDefault(key, "").strip();
    check(
        !currentText.isBlank()
            && currentText.length() <= length
            && currentText.codePoints().noneMatch(Character::isISOControl),
        "field:" + key);
    return currentText;
  }

  static boolean hasControlChars(String value, boolean allowNewline) {
    if (value == null) {
      return false;
    }
    return value
        .codePoints()
        .anyMatch(cp -> Character.isISOControl(cp) && (!allowNewline || cp != '\n'));
  }

  static String sanitizeAuditField(String value, int maxLength) {
    if (value == null || value.isEmpty() || maxLength <= 0) {
      return "";
    }
    StringBuilder out = new StringBuilder(Math.min(value.length(), maxLength));
    for (int i = 0; i < value.length() && out.length() < maxLength; ) {
      int cp = value.codePointAt(i);
      int charCount = Character.charCount(cp);
      i += charCount;
      if (Character.isISOControl(cp)) {
        continue;
      }
      if (out.length() + charCount > maxLength) {
        break;
      }
      out.appendCodePoint(cp);
    }
    return out.toString();
  }

  public static long now() {
    return System.currentTimeMillis() / 1000;
  }

  public static boolean isValidIpv4(String address) {
    if (address == null) {
      return false;
    }
    try {
      Cidr.bits(address);
      return true;
    } catch (IllegalArgumentException ex) {
      return false;
    }
  }

  public static boolean isValidHost(String host) {
    if (host == null || host.isEmpty() || host.length() > 253) {
      return false;
    }
    if (isValidIpv4(host)) {
      return !"0.0.0.0".equals(host);
    }
    String[] labels = host.split("\\.", -1);
    for (String label : labels) {
      if (label.isEmpty() || label.length() > 63) {
        return false;
      }
      if (!label.matches("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")) {
        return false;
      }
    }
    String last = labels[labels.length - 1];
    return !last.matches("[0-9]+");
  }

  public record HostPort(String host, int port) {}

  public record PublicOrigin(
      String scheme, String host, int port, String canonicalOrigin, String canonicalAuthority) {
    public boolean isDefaultPort() {
      return ("https".equals(scheme) && port == 443) || ("http".equals(scheme) && port == 80);
    }
  }

  private static int parsePort(String rawPort) {
    if (rawPort == null || !rawPort.matches("[1-9][0-9]{0,4}")) {
      return -1;
    }
    int port = Integer.parseInt(rawPort);
    return port <= 65535 ? port : -1;
  }

  static HostPort parseHostPort(String rawHost) {
    if (rawHost == null || rawHost.isEmpty()) {
      return null;
    }
    int colon = rawHost.indexOf(':');
    if (colon == -1) {
      if (!isValidHost(rawHost)) {
        return null;
      }
      return new HostPort(rawHost.toLowerCase(Locale.ROOT), -1);
    }
    if (rawHost.indexOf(':', colon + 1) != -1) {
      return null;
    }
    String hostPart = rawHost.substring(0, colon);
    String portPart = rawHost.substring(colon + 1);
    if (!isValidHost(hostPart)) {
      return null;
    }
    int port = parsePort(portPart);
    if (port < 1) {
      return null;
    }
    return new HostPort(hostPart.toLowerCase(Locale.ROOT), port);
  }

  public static String normalizeHost(String rawHost) {
    HostPort parsed = parseHostPort(rawHost);
    if (parsed == null) {
      return null;
    }
    if (parsed.port() == -1) {
      return parsed.host();
    }
    return parsed.host() + ":" + parsed.port();
  }

  static PublicOrigin parseOriginOrNull(String rawOrigin) {
    if (rawOrigin == null || rawOrigin.isEmpty()) {
      return null;
    }
    int sep = rawOrigin.indexOf("://");
    if (sep <= 0) {
      return null;
    }
    String scheme = rawOrigin.substring(0, sep).toLowerCase(Locale.ROOT);
    if (!"http".equals(scheme) && !"https".equals(scheme)) {
      return null;
    }
    HostPort hostPort = parseHostPort(rawOrigin.substring(sep + 3));
    if (hostPort == null) {
      return null;
    }
    int defaultPort = "https".equals(scheme) ? 443 : 80;
    int effectivePort = hostPort.port() == -1 ? defaultPort : hostPort.port();
    String canonicalAuthority =
        effectivePort == defaultPort ? hostPort.host() : hostPort.host() + ":" + effectivePort;
    String canonicalOrigin = scheme + "://" + canonicalAuthority;
    return new PublicOrigin(
        scheme, hostPort.host(), effectivePort, canonicalOrigin, canonicalAuthority);
  }

  public static PublicOrigin parsePublicOrigin(String rawOrigin, boolean secureCookie) {
    PublicOrigin parsed = parseOriginOrNull(rawOrigin);
    check(parsed != null, "admin_public_origin");
    if (secureCookie) {
      check("https".equals(parsed.scheme()), "admin_public_origin");
    }
    return parsed;
  }

  public static String canonicalIpLiteral(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    String candidate = raw.strip();
    if (candidate.length() > 47) {
      return null;
    }
    if (isValidIpv4(candidate)) {
      return candidate;
    }
    if (candidate.startsWith("[") && candidate.endsWith("]") && candidate.length() >= 4) {
      candidate = candidate.substring(1, candidate.length() - 1);
      if (!candidate.contains(":")) {
        return null;
      }
    }
    byte[] ipv6 = parseIpv6Bytes(candidate);
    if (ipv6 == null) {
      return null;
    }
    byte[] mappedV4 = unwrapIpv4Mapped(ipv6);
    if (mappedV4 != null) {
      return formatIpv4(mappedV4);
    }
    return formatIpv6Canonical(ipv6);
  }

  private static byte[] parseIpv6Bytes(String text) {
    if (text == null || text.isEmpty() || text.length() > 45 || !text.contains(":")) {
      return null;
    }
    if (!text.matches("[0-9a-fA-F:.]+") || text.contains(":::")) {
      return null;
    }
    if ((text.startsWith(":") && !text.startsWith("::"))
        || (text.endsWith(":") && !text.endsWith("::"))) {
      return null;
    }
    int dc = text.indexOf("::");
    if (dc == -1) {
      int[] hextets = new int[8];
      int count = parseIpv6Groups(text, hextets, 0, true);
      return count == 8 ? hextetsToBytes(hextets) : null;
    }
    if (text.indexOf("::", dc + 2) != -1) {
      return null;
    }
    String left = text.substring(0, dc);
    String right = text.substring(dc + 2);
    int[] leftBuf = new int[8];
    int[] rightBuf = new int[8];
    int leftCount = left.isEmpty() ? 0 : parseIpv6Groups(left, leftBuf, 0, false);
    int rightCount = right.isEmpty() ? 0 : parseIpv6Groups(right, rightBuf, 0, true);
    if (leftCount < 0 || rightCount < 0 || leftCount + rightCount >= 8) {
      return null;
    }
    int[] hextets = new int[8];
    System.arraycopy(leftBuf, 0, hextets, 0, leftCount);
    System.arraycopy(rightBuf, 0, hextets, 8 - rightCount, rightCount);
    return hextetsToBytes(hextets);
  }

  private static int parseIpv6Groups(String segment, int[] out, int offset, boolean allowIpv4Tail) {
    String[] parts = segment.split(":", -1);
    int pos = offset;
    for (int i = 0; i < parts.length; i++) {
      String part = parts[i];
      if (part.contains(".")) {
        if (!allowIpv4Tail || i != parts.length - 1 || pos + 2 > out.length || !isValidIpv4(part)) {
          return -1;
        }
        int v4 = Cidr.bits(part);
        out[pos++] = (v4 >>> 16) & 0xFFFF;
        out[pos++] = v4 & 0xFFFF;
        continue;
      }
      if (pos >= out.length || !part.matches("[0-9a-fA-F]{1,4}")) {
        return -1;
      }
      out[pos++] = Integer.parseInt(part, 16);
    }
    return pos - offset;
  }

  private static byte[] hextetsToBytes(int[] hextets) {
    byte[] out = new byte[16];
    for (int i = 0; i < 8; i++) {
      out[i * 2] = (byte) (hextets[i] >>> 8);
      out[i * 2 + 1] = (byte) hextets[i];
    }
    return out;
  }

  private static byte[] unwrapIpv4Mapped(byte[] ipv6) {
    for (int i = 0; i < 10; i++) {
      if (ipv6[i] != 0) {
        return null;
      }
    }
    if (ipv6[10] != (byte) 0xFF || ipv6[11] != (byte) 0xFF) {
      return null;
    }
    return new byte[] {ipv6[12], ipv6[13], ipv6[14], ipv6[15]};
  }

  private static String formatIpv4(byte[] ipv4) {
    return (ipv4[0] & 0xFF)
        + "."
        + (ipv4[1] & 0xFF)
        + "."
        + (ipv4[2] & 0xFF)
        + "."
        + (ipv4[3] & 0xFF);
  }

  private static String formatIpv6Canonical(byte[] ipv6) {
    int[] h = new int[8];
    for (int i = 0; i < 8; i++) {
      h[i] = ((ipv6[i * 2] & 0xFF) << 8) | (ipv6[i * 2 + 1] & 0xFF);
    }
    int bestStart = -1;
    int bestLen = 0;
    int runStart = -1;
    for (int i = 0; i <= 8; i++) {
      if (i < 8 && h[i] == 0) {
        if (runStart == -1) {
          runStart = i;
        }
      } else if (runStart != -1) {
        int runLen = i - runStart;
        if (runLen >= 2 && runLen > bestLen) {
          bestStart = runStart;
          bestLen = runLen;
        }
        runStart = -1;
      }
    }
    StringBuilder out = new StringBuilder(39);
    for (int i = 0; i < 8; i++) {
      if (bestLen >= 2 && i == bestStart) {
        out.append("::");
        i += bestLen - 1;
        continue;
      }
      if (i > 0 && (bestLen < 2 || i != bestStart + bestLen)) {
        out.append(':');
      }
      out.append(Integer.toHexString(h[i]));
    }
    return out.toString();
  }

  public static String extractForwardedClientIp(
      List<String> forwardedForHeaders, Cidr trustedProxy, String fallbackPeer) {
    if (trustedProxy == null
        || fallbackPeer == null
        || !trustedProxy.contains(fallbackPeer)
        || forwardedForHeaders == null
        || forwardedForHeaders.isEmpty()) {
      return fallbackPeer;
    }
    for (int h = forwardedForHeaders.size() - 1; h >= 0; h--) {
      String resolved = parseForwardedHeader(forwardedForHeaders.get(h), trustedProxy);
      if (resolved != null) {
        return resolved.isEmpty() ? fallbackPeer : resolved;
      }
    }
    return fallbackPeer;
  }

  private static String parseForwardedHeader(String header, Cidr trustedProxy) {
    if (header == null || header.isBlank()) {
      return null;
    }
    String[] parts = header.split(",", -1);
    for (int i = parts.length - 1; i >= 0; i--) {
      String canonical = canonicalIpLiteral(parts[i].strip());
      if (canonical == null) {
        return "";
      }
      if (!trustedProxy.contains(canonical)) {
        return canonical;
      }
    }
    return null;
  }

  public static final class Cidr {
    private final byte[] network;
    private final int prefix;

    private Cidr(byte[] network, int prefix) {
      this.network = network;
      this.prefix = prefix;
    }

    public static int bits(String address) {
      String[] pcs = address.split("\\.", -1);
      check(pcs.length == 4, "IPv4");
      int value = 0;
      for (String part : pcs) {
        check(part.matches("0|[1-9][0-9]{0,2}") && Integer.parseInt(part) < 256, "IPv4");
        value = value << 8 | Integer.parseInt(part);
      }
      return value;
    }

    private static byte[] ipv4Bytes(int v4) {
      return new byte[] {
        (byte) (v4 >>> 24), (byte) (v4 >>> 16), (byte) (v4 >>> 8), (byte) v4
      };
    }

    private static int parsePrefix(String rawPrefix, int maxPrefix) {
      check(rawPrefix != null && rawPrefix.matches("[0-9]{1,3}"), "prefix");
      int parsed = Integer.parseInt(rawPrefix);
      check(parsed >= 1 && parsed <= maxPrefix, "prefix");
      return parsed;
    }

    private static byte[] applyMask(byte[] raw, int prefix) {
      byte[] masked = new byte[raw.length];
      int fullBytes = prefix / 8;
      System.arraycopy(raw, 0, masked, 0, fullBytes);
      int remBits = prefix % 8;
      if (remBits > 0) {
        int mask = (0xFF << (8 - remBits)) & 0xFF;
        masked[fullBytes] = (byte) (raw[fullBytes] & mask);
      }
      return masked;
    }

    public static Cidr parse(String parseKey) {
      check(parseKey != null && !parseKey.isBlank(), "CIDR");
      String[] pair = parseKey.split("/", -1);
      check(pair.length <= 2, "CIDR");
      String addrPart = pair[0].strip();
      if (addrPart.contains(":")) {
        byte[] v6 = parseIpv6Bytes(addrPart);
        check(v6 != null, "IPv6");
        int prefix = pair.length == 2 ? parsePrefix(pair[1].strip(), 128) : 128;
        return new Cidr(applyMask(v6, prefix), prefix);
      }
      int prefix = pair.length == 2 ? parsePrefix(pair[1].strip(), 32) : 32;
      return new Cidr(applyMask(ipv4Bytes(bits(addrPart)), prefix), prefix);
    }

    public boolean contains(String ip) {
      if (ip == null || ip.isBlank()) {
        return false;
      }
      byte[] candidate = parseCandidateBytes(ip.strip());
      if (candidate == null || candidate.length != network.length) {
        return false;
      }
      int fullBytes = prefix / 8;
      for (int i = 0; i < fullBytes; i++) {
        if (candidate[i] != network[i]) {
          return false;
        }
      }
      int remBits = prefix % 8;
      if (remBits > 0) {
        int mask = (0xFF << (8 - remBits)) & 0xFF;
        return (candidate[fullBytes] & mask) == (network[fullBytes] & mask);
      }
      return true;
    }

    private byte[] parseCandidateBytes(String candidate) {
      if (network.length == 16) {
        return parseIpv6Bytes(candidate);
      }
      if (isValidIpv4(candidate)) {
        return ipv4Bytes(bits(candidate));
      }
      byte[] v6 = parseIpv6Bytes(candidate);
      return v6 == null ? null : unwrapIpv4Mapped(v6);
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Cidr that
          && prefix == that.prefix
          && Arrays.equals(network, that.network);
    }

    @Override
    public int hashCode() {
      return 31 * Arrays.hashCode(network) + prefix;
    }

    @Override
    public String toString() {
      String addr = network.length == 4 ? formatIpv4(network) : formatIpv6Canonical(network);
      return addr + "/" + prefix;
    }
  }
}
