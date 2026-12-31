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

final class GmEnforcementGuards {
  private static final String TABLE_EXISTS_SQL =
      "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?";

  private GmEnforcementGuards() {}

  static boolean isProtectedAccount(Connection connection, String account) throws SQLException {
    String normalized = normalizeAccountKey(account);
    if (normalized.isEmpty()) {
      return false;
    }
    if ("admin".equals(normalized)) {
      return true;
    }
    if (!tableExists(connection, "p9_gm_roles")) {
      return false;
    }
    return hasRole(connection, normalized, "SUPER_ADMIN");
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
    String normalizedIssuer = normalizeAccountKey(issuer);
    if (normalizedIssuer.isEmpty()) {
      return false;
    }
    if ("fairplay-engine".equals(normalizedIssuer) || "system".equals(normalizedIssuer)) {
      return false;
    }
    if (isProtectedAccount(connection, normalizedIssuer)) {
      return false;
    }
    String normalizedUser = user == null ? "" : normalizeAccountKey(user.user());
    if (normalizedIssuer.equals(normalizedUser) || "operator".equals(normalizedIssuer)) {
      return true;
    }
    if (!tableExists(connection, "p9_gm_roles")) {
      return false;
    }
    return hasRole(connection, normalizedIssuer, "GM_OPERATOR");
  }

  private static boolean hasRole(
      Connection connection, String normalizedAccount, String role) throws SQLException {
    if (scalar(
            connection,
            "SELECT COUNT(*) FROM p9_gm_roles WHERE account = ? AND role = ?",
            normalizedAccount,
            role)
        > 0) {
      return true;
    }
    for (var row : rows(connection, "SELECT account FROM p9_gm_roles WHERE role = ?", role)) {
      Object rawAccount = row.get("account");
      if (rawAccount != null
          && normalizedAccount.equals(normalizeAccountKey(String.valueOf(rawAccount)))) {
        return true;
      }
    }
    return false;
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

  static InetAddress parseIpLiteral(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    String candidate = stripBracketsAndZone(raw.trim());
    if (isValidIpv4(candidate)) {
      int bits = Cidr.bits(candidate);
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
    if (!candidate.contains(":") || !candidate.matches("[0-9a-fA-F:.]+")) {
      return null;
    }
    try {
      return InetAddress.getByName(candidate);
    } catch (UnknownHostException ex) {
      return null;
    }
  }

  private static String stripBracketsAndZone(String text) {
    String value = text;
    if (value.startsWith("[") && value.endsWith("]") && value.length() >= 2) {
      value = value.substring(1, value.length() - 1);
    }
    int zone = value.indexOf('%');
    return zone >= 0 ? value.substring(0, zone) : value;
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
