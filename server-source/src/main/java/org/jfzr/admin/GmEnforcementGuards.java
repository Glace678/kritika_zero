// 【模块职责】集中校验 GM 封禁、解封、踢人与禁言的角色层级、保留地址和签发来源边界。
// 【上游入口与下游输出】LiveGmOperator 与 GmCommunityOperations 在写入前调用，返回放行或拒绝原因。
// 【线程模型与不变量】所有数据库查询复用调用方连接；只读判定不改业务表，IP 解析禁止触发 DNS。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 LiveGmAndBanRegression 与全量管理面回归。
package org.jfzr.admin;

import static org.jfzr.admin.AdminSupport.*;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Set;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;

public final class GmEnforcementGuards {
  private static final String TABLE_EXISTS_SQL =
      "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?";

  private GmEnforcementGuards() {}

  static boolean isProtectedAccount(Connection connection, String account) throws SQLException {
    if (account == null || account.isBlank()) {
      return false;
    }
    String normalized = account.trim();
    if ("admin".equalsIgnoreCase(normalized)) {
      return true;
    }
    if (!tableExists(connection, "p9_gm_roles")) {
      return false;
    }
    return scalar(
            connection,
            "SELECT COUNT(*) FROM p9_gm_roles WHERE LOWER(account)=LOWER(?) AND role='SUPER_ADMIN'",
            normalized)
        > 0;
  }

  static boolean isProtectedCharacter(
      Connection connection, SessionManager sessions, long characterId) throws SQLException {
    if (characterId <= 0) {
      return false;
    }
    if (hasProtectedCharacterSession(connection, sessions, characterId)) {
      return true;
    }
    if (!tableExists(connection, "game_character") || !tableExists(connection, "account")) {
      return false;
    }
    var found =
        rows(
            connection,
            "SELECT a.login FROM game_character gc JOIN account a ON a.id = gc.account_id "
                + "WHERE gc.id = ?",
            characterId);
    for (var row : found) {
      if (isProtectedAccount(connection, String.valueOf(row.get("login")))) {
        return true;
      }
    }
    return false;
  }

  static boolean isProtectedTarget(
      Connection connection, SessionManager sessions, String targetType, String targetValue)
      throws SQLException {
    if (targetType == null || targetValue == null || targetValue.isBlank()) {
      return false;
    }
    String trimmed = targetValue.trim();
    return switch (targetType) {
      case "ACCOUNT" -> isProtectedAccount(connection, trimmed);
      case "CHARACTER" -> isProtectedCharacterTarget(connection, sessions, trimmed);
      case "IP" -> hasProtectedIpSession(connection, sessions, trimmed);
      default -> false;
    };
  }

  static boolean canOperatorUnban(Connection connection, AdminAuth.Login user, String issuer)
      throws SQLException {
    if (issuer == null || issuer.isBlank()) {
      return false;
    }
    String who = issuer.trim();
    if ("fairplay-engine".equalsIgnoreCase(who) || "system".equalsIgnoreCase(who)) {
      return false;
    }
    if (isProtectedAccount(connection, who)) {
      return false;
    }
    if (who.equalsIgnoreCase(user.user()) || "operator".equalsIgnoreCase(who)) {
      return true;
    }
    if (!tableExists(connection, "p9_gm_roles")) {
      return false;
    }
    return scalar(
            connection,
            "SELECT COUNT(*) FROM p9_gm_roles WHERE LOWER(account)=LOWER(?) AND role='GM_OPERATOR'",
            who)
        > 0;
  }

  static String validateBanIp(String targetValue, Set<String> adminBindHosts) {
    String stripped = targetValue == null ? "" : targetValue.trim();
    if ("localhost".equalsIgnoreCase(stripped)) {
      return "reserved_ip_target";
    }
    InetAddress addr = parseIpLiteral(stripped);
    if (addr == null) {
      return "invalid_ip_target";
    }
    if (addr.isLoopbackAddress() || addr.isAnyLocalAddress()) {
      return "reserved_ip_target";
    }
    if (matchesAnyBindHost(addr, adminBindHosts)) {
      return "reserved_ip_target";
    }
    return null;
  }

  public static InetAddress parseIpLiteral(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    String candidate = stripBracketsAndZone(raw.trim());
    if (candidate.isEmpty()) {
      return null;
    }
    if (isValidIpv4(candidate)) {
      return ipv4FromBits(Cidr.bits(candidate));
    }
    byte[] ipv6Bytes = parseIpv6Bytes(candidate);
    if (ipv6Bytes == null) {
      return null;
    }
    try {
      return InetAddress.getByAddress(ipv6Bytes);
    } catch (UnknownHostException ex) {
      return null;
    }
  }

  private static InetAddress ipv4FromBits(int bits) {
    byte[] bytes =
        new byte[] {
          (byte) (bits >>> 24), (byte) (bits >>> 16), (byte) (bits >>> 8), (byte) bits
        };
    try {
      return InetAddress.getByAddress(bytes);
    } catch (UnknownHostException ex) {
      return null;
    }
  }

  private static byte[] parseIpv6Bytes(String candidate) {
    if (!candidate.contains(":")) {
      return null;
    }
    int[] groups = new int[8];
    int expectedHexGroups = 8;
    String hexPart = candidate;
    if (candidate.indexOf('.') >= 0) {
      int lastColon = candidate.lastIndexOf(':');
      if (lastColon <= 0) {
        return null;
      }
      String ipv4Tail = candidate.substring(lastColon + 1);
      if (!isValidIpv4(ipv4Tail)) {
        return null;
      }
      int bits = Cidr.bits(ipv4Tail);
      groups[6] = (bits >>> 16) & 0xFFFF;
      groups[7] = bits & 0xFFFF;
      expectedHexGroups = 6;
      hexPart =
          candidate.charAt(lastColon - 1) == ':'
              ? candidate.substring(0, lastColon + 1)
              : candidate.substring(0, lastColon);
    }
    if (!parseHextetGroups(hexPart, expectedHexGroups, groups)) {
      return null;
    }
    byte[] bytes = new byte[16];
    for (int i = 0; i < 8; i++) {
      bytes[i * 2] = (byte) ((groups[i] >>> 8) & 0xFF);
      bytes[i * 2 + 1] = (byte) (groups[i] & 0xFF);
    }
    if (isIpv4Mapped(bytes)) {
      return Arrays.copyOfRange(bytes, 12, 16);
    }
    return bytes;
  }

  private static boolean parseHextetGroups(String hexPart, int expectedGroups, int[] outGroups) {
    int doubleColon = hexPart.indexOf("::");
    if (doubleColon < 0) {
      String[] parts = hexPart.split(":", -1);
      if (parts.length != expectedGroups) {
        return false;
      }
      return fillHextets(parts, 0, outGroups);
    }
    if (hexPart.indexOf("::", doubleColon + 2) >= 0) {
      return false;
    }
    String left = hexPart.substring(0, doubleColon);
    String right = hexPart.substring(doubleColon + 2);
    String[] leftParts = left.isEmpty() ? new String[0] : left.split(":", -1);
    String[] rightParts = right.isEmpty() ? new String[0] : right.split(":", -1);
    if (leftParts.length + rightParts.length >= expectedGroups) {
      return false;
    }
    if (!fillHextets(leftParts, 0, outGroups)) {
      return false;
    }
    return fillHextets(rightParts, expectedGroups - rightParts.length, outGroups);
  }

  private static boolean fillHextets(String[] parts, int offset, int[] outGroups) {
    for (int i = 0; i < parts.length; i++) {
      int value = parseHextet(parts[i]);
      if (value < 0) {
        return false;
      }
      outGroups[offset + i] = value;
    }
    return true;
  }

  private static int parseHextet(String token) {
    int len = token.length();
    if (len < 1 || len > 4) {
      return -1;
    }
    int value = 0;
    for (int i = 0; i < len; i++) {
      int digit = Character.digit(token.charAt(i), 16);
      if (digit < 0) {
        return -1;
      }
      value = (value << 4) | digit;
    }
    return value;
  }

  private static boolean isIpv4Mapped(byte[] addr16) {
    for (int i = 0; i < 10; i++) {
      if (addr16[i] != 0) {
        return false;
      }
    }
    return (addr16[10] & 0xFF) == 0xFF && (addr16[11] & 0xFF) == 0xFF;
  }

  private static String stripBracketsAndZone(String text) {
    String value = text;
    if (value.startsWith("[") && value.endsWith("]") && value.length() >= 2) {
      value = value.substring(1, value.length() - 1).trim();
    }
    int zone = value.indexOf('%');
    return zone >= 0 ? value.substring(0, zone).trim() : value;
  }

  private static boolean matchesAnyBindHost(InetAddress target, Set<String> bindHosts) {
    if (bindHosts == null || bindHosts.isEmpty()) {
      return false;
    }
    byte[] targetBytes = target.getAddress();
    for (String host : bindHosts) {
      InetAddress bindAddr = parseIpLiteral(host);
      if (bindAddr != null && Arrays.equals(targetBytes, bindAddr.getAddress())) {
        return true;
      }
    }
    return false;
  }

  private static boolean isProtectedCharacterTarget(
      Connection connection, SessionManager sessions, String targetValue) throws SQLException {
    long charId;
    try {
      charId = Long.parseLong(targetValue);
    } catch (NumberFormatException ex) {
      return false;
    }
    return isProtectedCharacter(connection, sessions, charId);
  }

  private static boolean hasProtectedCharacterSession(
      Connection connection, SessionManager sessions, long characterId) throws SQLException {
    if (sessions == null) {
      return false;
    }
    for (Session session : sessions.all()) {
      if (session != null
          && session.characterId() == characterId
          && isProtectedAccount(connection, session.account())) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasProtectedIpSession(
      Connection connection, SessionManager sessions, String ipTarget) throws SQLException {
    if (sessions == null) {
      return false;
    }
    InetAddress targetAddr = parseIpLiteral(ipTarget);
    for (Session session : sessions.all()) {
      if (session == null || !matchesSessionIp(session, ipTarget, targetAddr)) {
        continue;
      }
      if (isProtectedAccount(connection, session.account())) {
        return true;
      }
    }
    return false;
  }

  private static boolean matchesSessionIp(
      Session session, String ipTarget, InetAddress targetAddr) {
    if (session.channel() == null) {
      return false;
    }
    if (!(session.channel().remoteAddress() instanceof InetSocketAddress isa)
        || isa.getAddress() == null) {
      return false;
    }
    if (ipTarget.equals(isa.getAddress().getHostAddress())) {
      return true;
    }
    return targetAddr != null
        && Arrays.equals(targetAddr.getAddress(), isa.getAddress().getAddress());
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    return scalar(connection, TABLE_EXISTS_SQL, tableName) > 0;
  }
}
