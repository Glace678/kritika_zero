// 【模块职责】只读核验 p9_gm_roles 角色、会话有效性与 FairPlay 封禁状态，提供零信任鉴权判定。
// 【上游入口与下游输出】DevEnvGuardRouter_PR975 调入；只读查询 Database 的 p9_gm_roles 表并查询 FairPlayBanStore。
// 【线程模型与不变量】无状态纯只读查询，独立于 LiveGmOperator.activeInstance()；任何异常或缺表一律 Fail-Closed 拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持只读与 Fail-Closed 语义，禁止添加默认豁免账号，改后跑 L002DevEnvCheatGuardTest。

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
 * Zero-trust, read-only GM role and session eligibility verifier backed directly by SQLite {@code
 * p9_gm_roles} and {@link FairPlayBanStore}.
 */
public final class L002GmRoleLookup_PR975 {
  private static final Logger log = LoggerFactory.getLogger(L002GmRoleLookup_PR975.class);
  private static final String TABLE_EXISTS_SQL =
      "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p9_gm_roles'";
  private static final String ROLE_QUERY_SQL =
      "SELECT role FROM p9_gm_roles WHERE LOWER(account)=? "
          + "ORDER BY granted_at DESC, rowid DESC LIMIT 1";
  private static final int MAX_ACCOUNT_LENGTH = 64;

  public enum GmRole {
    SUPER_ADMIN,
    GM_OPERATOR,
    VIEWER;

    public boolean canUseDevEnv() {
      return this == SUPER_ADMIN || this == GM_OPERATOR;
    }

    static GmRole parseOrNull(String raw) {
      if (raw == null || raw.isBlank()) {
        return null;
      }
      String normalized = raw.trim().toUpperCase(Locale.ROOT);
      return switch (normalized) {
        case "SUPER_ADMIN" -> SUPER_ADMIN;
        case "GM_OPERATOR" -> GM_OPERATOR;
        case "VIEWER" -> VIEWER;
        default -> null;
      };
    }
  }

  public record AuthDecision(boolean allowed, GmRole role, String reason) {
    static AuthDecision allow(GmRole role) {
      return new AuthDecision(true, role, "ok");
    }

    static AuthDecision deny(GmRole role, String reason) {
      return new AuthDecision(false, role, reason);
    }
  }

  private L002GmRoleLookup_PR975() {}

  public static AuthDecision authorize(Database db, Session session) {
    if (session == null) {
      return AuthDecision.deny(null, "null_session");
    }
    if (session.isRevoked()) {
      return AuthDecision.deny(null, "revoked_session");
    }
    if (session.characterId() <= 0) {
      return AuthDecision.deny(null, "no_character");
    }
    String normalizedAccount = normalizeAccount(session.account());
    if (normalizedAccount.isEmpty()) {
      return AuthDecision.deny(null, "blank_account");
    }
    if (db == null) {
      return AuthDecision.deny(null, "db_unavailable");
    }
    String remoteIp = extractRemoteIp(session);
    if (FairPlayBanStore.isBanned(db, normalizedAccount, session.characterId(), remoteIp)) {
      return AuthDecision.deny(null, "banned");
    }
    return evaluateRole(db, normalizedAccount);
  }

  public static GmRole lookupRole(Database db, String account) throws SQLException {
    if (db == null) {
      return null;
    }
    String normalizedAccount = normalizeAccount(account);
    if (normalizedAccount.isEmpty()) {
      return null;
    }
    try (Connection conn = db.open()) {
      if (!hasGmRolesTable(conn)) {
        return null;
      }
      return queryRole(conn, normalizedAccount);
    }
  }

  static String extractRemoteIp(Session session) {
    if (session == null || session.channel() == null) {
      return "";
    }
    if (session.channel().remoteAddress() instanceof InetSocketAddress isa
        && isa.getAddress() != null) {
      return isa.getAddress().getHostAddress();
    }
    return "";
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

  private static AuthDecision evaluateRole(Database db, String normalizedAccount) {
    GmRole role;
    try {
      role = lookupRole(db, normalizedAccount);
    } catch (Exception failure) {
      log.warn(
          "[L002] Fail-closed GM role lookup error account={}: {}",
          normalizedAccount,
          failure.getMessage());
      return AuthDecision.deny(null, "db_error");
    }
    if (role == null) {
      return AuthDecision.deny(null, "not_gm");
    }
    if (!role.canUseDevEnv()) {
      return AuthDecision.deny(role, "viewer_role_denied");
    }
    return AuthDecision.allow(role);
  }

  private static boolean hasGmRolesTable(Connection conn) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(TABLE_EXISTS_SQL);
        ResultSet rs = stmt.executeQuery()) {
      return rs.next() && rs.getLong(1) > 0L;
    }
  }

  private static GmRole queryRole(Connection conn, String normalizedAccount) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(ROLE_QUERY_SQL)) {
      stmt.setString(1, normalizedAccount);
      try (ResultSet rs = stmt.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return GmRole.parseOrNull(rs.getString(1));
      }
    }
  }
}
