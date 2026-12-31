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
      String candidate = parts[i].strip();
      if (!isValidIpv4(candidate)) {
        return "";
      }
      if (!trustedProxy.contains(candidate)) {
        return candidate;
      }
    }
    return null;
  }

  public record Cidr(int network, int mask) {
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

    public static Cidr parse(String parseKey) {
      String[] pair = parseKey.split("/", -1);
      check(pair.length <= 2, "CIDR");
      int prefix = pair.length == 2 ? Integer.parseInt(pair[1]) : 32;
      check(prefix >= 1 && prefix <= 32, "prefix");
      int mask = -1 << (32 - prefix);
      return new Cidr(bits(pair[0]) & mask, mask);
    }

    public boolean contains(String ip) {
      try {
        return (bits(ip) & mask) == network;
      } catch (IllegalArgumentException ex) {
        return false;
      }
    }
  }
}
