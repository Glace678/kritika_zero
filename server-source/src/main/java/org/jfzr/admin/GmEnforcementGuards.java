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
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;

final class GmEnforcementGuards {
  static final long SUPER_ADMIN_IP_TTL_SECONDS = 30L * 86_400L;
  private static final String TABLE_EXISTS_SQL =
      "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?";

  private GmEnforcementGuards() {}

  private static String normalizeAccount(String account) {
    return account.strip().toLowerCase(Locale.ROOT);
  }

  private static boolean hasGmRole(Connection connection, String normalizedAccount, String role)
      throws SQLException {
    if (!tableExists(connection, "p9_gm_roles")) {
      return false;
    }
    if (scalar(
            connection,
            "SELECT COUNT(*) FROM p9_gm_roles WHERE account=? AND role=?",
            normalizedAccount,
            role)
        > 0) {
      return true;
    }
    var candidates = rows(connection, "SELECT account FROM p9_gm_roles WHERE role=?", role);
    for (var row : candidates) {
      Object raw = row.get("account");
      if (raw != null && normalizeAccount(String.valueOf(raw)).equals(normalizedAccount)) {
        return true;
      }
    }
    return false;
  }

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
    return isProtectedTarget(connection, sessions, null, targetType, targetValue);
  }

  static boolean isProtectedTarget(
      Connection connection,
      SessionManager sessions,
      AdminAuth adminAuth,
      String targetType,
      String targetValue)
      throws SQLException {
    if (targetType == null || targetValue == null || targetValue.isBlank()) {
      return false;
    }
    String trimmed = targetValue.strip();
    return switch (targetType) {
      case "ACCOUNT" -> isProtectedAccount(connection, trimmed);
      case "CHARACTER" -> isProtectedCharacterTarget(connection, sessions, trimmed);
      case "IP" -> isProtectedIp(connection, sessions, adminAuth, trimmed);
      default -> false;
    };
  }

  static boolean isProtectedIp(
      Connection connection, SessionManager sessions, AdminAuth adminAuth, String ipTarget)
      throws SQLException {
    if (ipTarget == null || ipTarget.isBlank()) {
      return false;
    }
    String trimmed = ipTarget.trim();
    return hasProtectedIpSession(connection, sessions, trimmed)
        || hasProtectedWebSession(adminAuth, trimmed)
        || hasKnownSuperAdminIp(connection, trimmed);
  }

  static String canonicalIpLiteral(String raw) {
    InetAddress addr = parseIpLiteral(raw);
    return addr == null ? null : addr.getHostAddress();
  }

  static Set<String> loadProtectedSuperAdminAccounts(Connection connection) throws SQLException {
    Set<String> accounts = new HashSet<>();
    accounts.add("admin");
    if (!tableExists(connection, "p9_gm_roles")) {
      return Set.copyOf(accounts);
    }
    for (var row :
        rows(
            connection,
            "SELECT LOWER(account) AS account FROM p9_gm_roles WHERE role='SUPER_ADMIN'")) {
      Object acc = row.get("account");
      if (acc != null) {
        String normalized = String.valueOf(acc).trim().toLowerCase(Locale.ROOT);
        if (!normalized.isEmpty()) {
          accounts.add(normalized);
        }
      }
    }
    return Set.copyOf(accounts);
  }

  static int kickNonProtectedIpSessions(
      SessionManager sessions, String ipTarget, Set<String> protectedAccounts) {
    if (sessions == null || ipTarget == null || ipTarget.isBlank()) {
      return 0;
    }
    String trimmed = ipTarget.trim();
    InetAddress targetAddr = parseIpLiteral(trimmed);
    int kicked = 0;
    for (Session clientSession : sessions.all()) {
      if (clientSession == null || !matchesSessionIp(clientSession, trimmed, targetAddr)) {
        continue;
      }
      if (isProtectedSessionAccount(clientSession.account(), protectedAccounts)) {
        continue;
      }
      clientSession.revoke();
      if (clientSession.channel() != null) {
        clientSession.channel().close();
      }
      kicked++;
    }
    return kicked;
  }

  private static boolean isProtectedSessionAccount(String account, Set<String> protectedAccounts) {
    if (account == null || account.isBlank()) {
      return false;
    }
    String normalized = account.trim().toLowerCase(Locale.ROOT);
    return "admin".equals(normalized)
        || (protectedAccounts != null && protectedAccounts.contains(normalized));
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

  static String findProtectedActiveBanIssuer(
      Connection connection, AdminAuth.Login user, String targetType, String targetValue)
      throws SQLException {
    if (targetType == null
        || targetValue == null
        || targetValue.isBlank()
        || !tableExists(connection, "p9_fairplay_bans")) {
      return null;
    }
    String type = targetType.strip().toUpperCase(Locale.ROOT);
    String trimmed = targetValue.strip();
    long currentTime = now();
    if ("IP".equals(type)) {
      return findProtectedActiveIpBanIssuer(connection, user, trimmed, currentTime);
    }
    if (!"ACCOUNT".equals(type) && !"CHARACTER".equals(type)) {
      return null;
    }
    var activeRows =
        rows(
            connection,
            "SELECT actor FROM p9_fairplay_bans WHERE active=1 AND target_type=? "
                + "AND LOWER(target_value)=? AND (expires_at=0 OR expires_at>?) ORDER BY id DESC",
            type,
            trimmed.toLowerCase(Locale.ROOT),
            currentTime);
    for (var row : activeRows) {
      String issuer = row.get("actor") == null ? "" : String.valueOf(row.get("actor")).trim();
      if (!canOperatorUnban(connection, user, issuer)) {
        return issuer;
      }
    }
    return null;
  }

  private static String findProtectedActiveIpBanIssuer(
      Connection connection, AdminAuth.Login user, String ipTarget, long currentTime)
      throws SQLException {
    InetAddress targetAddr = parseIpLiteral(ipTarget);
    var activeRows =
        rows(
            connection,
            "SELECT target_value, actor FROM p9_fairplay_bans "
                + "WHERE active=1 AND target_type='IP' AND (expires_at=0 OR expires_at>?) "
                + "ORDER BY id DESC",
            currentTime);
    for (var row : activeRows) {
      Object rawTarget = row.get("target_value");
      if (rawTarget == null || !matchesIpAddress(String.valueOf(rawTarget), ipTarget, targetAddr)) {
        continue;
      }
      String issuer = row.get("actor") == null ? "" : String.valueOf(row.get("actor")).trim();
      if (!canOperatorUnban(connection, user, issuer)) {
        return issuer;
      }
    }
    return null;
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

  static String canonicalizeIpLiteral(String raw) {
    InetAddress addr = parseIpLiteral(raw);
    return addr == null ? null : addr.getHostAddress();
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

  private static boolean hasProtectedWebSession(AdminAuth adminAuth, String ipTarget) {
    if (adminAuth == null) {
      return false;
    }
    InetAddress targetAddr = parseIpLiteral(ipTarget);
    for (String addr : adminAuth.activeSuperAdminAddresses()) {
      if (matchesIpAddress(addr, ipTarget, targetAddr)) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasKnownSuperAdminIp(Connection connection, String ipTarget)
      throws SQLException {
    if (!tableExists(connection, "p9_super_admin_ips")) {
      return false;
    }
    long cutoff = now() - SUPER_ADMIN_IP_TTL_SECONDS;
    InetAddress targetAddr = parseIpLiteral(ipTarget);
    for (var row :
        rows(connection, "SELECT ip FROM p9_super_admin_ips WHERE last_seen_at >= ?", cutoff)) {
      Object rawIp = row.get("ip");
      if (rawIp != null && matchesIpAddress(String.valueOf(rawIp), ipTarget, targetAddr)) {
        return true;
      }
    }
    return false;
  }

  private static boolean matchesIpAddress(
      String candidateIp, String ipTarget, InetAddress targetAddr) {
    if (candidateIp == null || candidateIp.isBlank()) {
      return false;
    }
    String trimmedCandidate = candidateIp.trim();
    if (ipTarget != null && ipTarget.equals(trimmedCandidate)) {
      return true;
    }
    InetAddress candidateAddr = parseIpLiteral(trimmedCandidate);
    return targetAddr != null
        && candidateAddr != null
        && Arrays.equals(targetAddr.getAddress(), candidateAddr.getAddress());
  }

  static boolean matchesSessionIp(Session session, String ipTarget, InetAddress targetAddr) {
    if (session == null || session.channel() == null) {
      return false;
    }
    if (!(session.channel().remoteAddress() instanceof InetSocketAddress isa)) {
      return false;
    }
    InetAddress sessionAddr = isa.getAddress();
    if (sessionAddr == null) {
      sessionAddr = parseIpLiteral(isa.getHostString());
    }
    if (sessionAddr == null) {
      return false;
    }
    if (ipTarget != null && ipTarget.equals(sessionAddr.getHostAddress())) {
      return true;
    }
    return targetAddr != null
        && Arrays.equals(targetAddr.getAddress(), sessionAddr.getAddress());
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    return scalar(connection, TABLE_EXISTS_SQL, tableName) > 0;
  }
}
