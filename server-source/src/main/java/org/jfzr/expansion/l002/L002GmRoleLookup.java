// 【模块职责】只读核验会话有效性、FairPlay 封禁状态与 p9_gm_roles 授权角色（仅放行 SUPER_ADMIN 与 GM_OPERATOR）。
// 【上游入口与下游输出】DevEnvGuardRouter、L002MemoryProfileGuard 与 L002WatchModeRegistry 调用；只读查询 SQLite p9_gm_roles 与 FairPlayBanStore。
// 【线程模型与不变量】无状态纯只读检查，严格 Fail-Closed；缺表、空库、异常、无角色、已吊销、已封禁、VIEWER 及普通玩家一律拒绝，绝不写库。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持只读与 Fail-Closed 语义，禁止添加默认豁免账号，改后运行全部 3 份 L002 回归测试。

package org.jfzr.expansion.l002;

import java.net.InetSocketAddress;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Locale;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Unified zero-trust, fail-closed GM role and session eligibility verifier backed directly by
 * SQLite {@code p9_gm_roles} and {@link FairPlayBanStore}.
 */
public final class L002GmRoleLookup {
  private static final Logger log = LoggerFactory.getLogger(L002GmRoleLookup.class);
  private static final String TABLE_EXISTS_SQL =
      "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p9_gm_roles'";
  private static final String ROLE_QUERY_SQL =
      "SELECT role FROM p9_gm_roles WHERE LOWER(account)=? "
          + "ORDER BY granted_at DESC, rowid DESC LIMIT 1";
  private static final int MAX_ACCOUNT_LENGTH = 64;

  public enum Role {
    SUPER_ADMIN,
    GM_OPERATOR,
    VIEWER,
    NONE;

    public boolean canUseDevEnv() {
      return this == SUPER_ADMIN || this == GM_OPERATOR;
    }

    static Role parse(String raw) {
      if (raw == null || raw.isBlank()) {
        return NONE;
      }
      return switch (raw.trim().toUpperCase(Locale.ROOT)) {
        case "SUPER_ADMIN" -> SUPER_ADMIN;
        case "GM_OPERATOR" -> GM_OPERATOR;
        case "VIEWER" -> VIEWER;
        default -> NONE;
      };
    }
  }

  public record AuthDecision(
      boolean allowed, Role role, boolean sessionValid, boolean banned, String reason) {
    public boolean isAuthorizedOperator() {
      return allowed && sessionValid && !banned && role != null && role.canUseDevEnv();
    }

    static AuthDecision allow(Role role) {
      return new AuthDecision(true, role, true, false, "ok");
    }

    static AuthDecision deny(Role role, boolean sessionValid, boolean banned, String reason) {
      return new AuthDecision(false, role, sessionValid, banned, reason);
    }
  }

  private L002GmRoleLookup() {}

  public static AuthDecision authorize(Database db, Session session) {
    if (session == null) {
      return AuthDecision.deny(Role.NONE, false, false, "null_session");
    }
    if (session.isRevoked()) {
      return AuthDecision.deny(Role.NONE, false, false, "revoked_session");
    }
    if (session.characterId() <= 0) {
      return AuthDecision.deny(Role.NONE, false, false, "no_character");
    }
    String normalizedAccount = normalizeAccount(session.account());
    if (normalizedAccount.isEmpty()) {
      return AuthDecision.deny(Role.NONE, false, false, "blank_account");
    }
    if (db == null) {
      return AuthDecision.deny(Role.NONE, false, false, "db_unavailable");
    }
    String remoteIp = extractRemoteIp(session);
    if (FairPlayBanStore.isBanned(db, normalizedAccount, session.characterId(), remoteIp)) {
      return AuthDecision.deny(Role.NONE, true, true, "banned");
    }
    return evaluateRole(db, normalizedAccount);
  }

  public static Role lookupRole(Database db, String account) {
    if (db == null) {
      return Role.NONE;
    }
    String normalizedAccount = normalizeAccount(account);
    if (normalizedAccount.isEmpty()) {
      return Role.NONE;
    }
    try (Connection conn = db.open()) {
      if (!hasGmRolesTable(conn)) {
        return Role.NONE;
      }
      return queryRole(conn, normalizedAccount);
    } catch (SQLException failure) {
      log.warn(
          "[L002] Fail-closed p9_gm_roles lookup error account={} err={}",
          L002LogSanitizer.sanitizeMetadata(normalizedAccount),
          L002LogSanitizer.sanitizeMetadata(failure.getMessage()));
      return Role.NONE;
    }
  }

  static String normalizeAccount(String raw) {
    if (raw == null) {
      return "";
    }
    String trimmed = raw.trim();
    if (trimmed.isEmpty() || trimmed.length() > MAX_ACCOUNT_LENGTH) {
      return "";
    }
    if (trimmed.codePoints().anyMatch(Character::isISOControl)) {
      return "";
    }
    return trimmed.toLowerCase(Locale.ROOT);
  }

  static String extractRemoteIp(Session session) {
    if (session == null || session.channel() == null) {
      return "";
    }
    if (!(session.channel().remoteAddress() instanceof InetSocketAddress address)) {
      return "";
    }
    if (address.getAddress() != null) {
      return address.getAddress().getHostAddress();
    }
    String host = address.getHostString();
    return host == null ? "" : host;
  }

  private static AuthDecision evaluateRole(Database db, String normalizedAccount) {
    try (Connection conn = db.open()) {
      if (!hasGmRolesTable(conn)) {
        return AuthDecision.deny(Role.NONE, true, false, "not_gm");
      }
      Role role = queryRole(conn, normalizedAccount);
      if (role.canUseDevEnv()) {
        return AuthDecision.allow(role);
      }
      if (role == Role.VIEWER) {
        return AuthDecision.deny(Role.VIEWER, true, false, "viewer_role_denied");
      }
      return AuthDecision.deny(Role.NONE, true, false, "not_gm");
    } catch (Exception failure) {
      log.warn(
          "[L002] Fail-closed GM role lookup error account={} err={}",
          L002LogSanitizer.sanitizeMetadata(normalizedAccount),
          L002LogSanitizer.sanitizeMetadata(failure.getMessage()));
      return AuthDecision.deny(Role.NONE, true, false, "db_error");
    }
  }

  private static boolean hasGmRolesTable(Connection conn) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(TABLE_EXISTS_SQL);
        ResultSet rs = stmt.executeQuery()) {
      return rs.next() && rs.getLong(1) > 0L;
    }
  }

  private static Role queryRole(Connection conn, String normalizedAccount) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(ROLE_QUERY_SQL)) {
      stmt.setString(1, normalizedAccount);
      try (ResultSet rs = stmt.executeQuery()) {
        if (!rs.next()) {
          return Role.NONE;
        }
        return Role.parse(rs.getString(1));
      }
    }
  }
}
