// 【模块职责】只读校验会话有效性、封禁状态与 p9_gm_roles 授权角色（仅放行 SUPER_ADMIN 与 GM_OPERATOR）。
// 【上游入口与下游输出】L002MemoryProfileGuard 调用；只读查询 SQLite p9_gm_roles 与 FairPlayBanStore。
// 【线程模型与不变量】无状态只读检查，严格 Fail-Closed；异常、缺表、VIEWER 及普通玩家一律拒绝，绝不写库。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更角色判定或会话校验后运行 L002MemoryProfileGuardTest。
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

/** Zero-trust, fail-closed GM role and session validity checker backed by p9_gm_roles. */
public final class L002GmRoleLookup {
  private static final Logger log = LoggerFactory.getLogger(L002GmRoleLookup.class);
  private static final String TABLE_EXISTS_SQL =
      "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p9_gm_roles'";
  private static final String ROLE_QUERY_SQL =
      "SELECT role FROM p9_gm_roles WHERE LOWER(account)=LOWER(?) LIMIT 1";

  public enum Role {
    SUPER_ADMIN,
    GM_OPERATOR,
    VIEWER,
    NONE
  }

  public record CheckResult(
      Role role, boolean sessionValid, boolean banned, String rejectReason) {
    public boolean isAuthorizedOperator() {
      return sessionValid
          && !banned
          && (role == Role.SUPER_ADMIN || role == Role.GM_OPERATOR);
    }
  }

  private L002GmRoleLookup() {}

  public static CheckResult check(Database db, Session session) {
    if (session == null || session.isRevoked()) {
      return new CheckResult(Role.NONE, false, false, "session_invalid");
    }
    String account = session.account();
    if (account == null || account.isBlank()) {
      return new CheckResult(Role.NONE, false, false, "account_unbound");
    }
    if (db == null) {
      return new CheckResult(Role.NONE, false, false, "database_unavailable");
    }
    String remoteIp = extractRemoteIp(session);
    if (FairPlayBanStore.isBanned(db, account, session.characterId(), remoteIp)) {
      return new CheckResult(Role.NONE, true, true, "session_banned");
    }
    Role role = lookupRole(db, account.trim());
    if (role == Role.SUPER_ADMIN || role == Role.GM_OPERATOR) {
      return new CheckResult(role, true, false, "");
    }
    if (role == Role.VIEWER) {
      return new CheckResult(Role.VIEWER, true, false, "viewer_not_permitted");
    }
    return new CheckResult(Role.NONE, true, false, "non_gm_account");
  }

  public static Role lookupRole(Database db, String account) {
    if (db == null || account == null || account.isBlank()) {
      return Role.NONE;
    }
    try (Connection connection = db.open()) {
      if (!hasGmRolesTable(connection)) {
        return Role.NONE;
      }
      return queryAccountRole(connection, account.trim());
    } catch (SQLException failure) {
      log.warn(
          "[L002] fail-closed p9_gm_roles lookup error account={} err={}",
          L002LogSanitizer.sanitizeMetadata(account),
          L002LogSanitizer.sanitizeMetadata(failure.getMessage()));
      return Role.NONE;
    }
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
    return address.getHostString() == null ? "" : address.getHostString();
  }

  private static boolean hasGmRolesTable(Connection connection) throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(TABLE_EXISTS_SQL);
        ResultSet rs = stmt.executeQuery()) {
      return rs.next() && rs.getInt(1) > 0;
    }
  }

  private static Role queryAccountRole(Connection connection, String account) throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(ROLE_QUERY_SQL)) {
      stmt.setString(1, account);
      try (ResultSet rs = stmt.executeQuery()) {
        if (!rs.next()) {
          return Role.NONE;
        }
        return parseRole(rs.getString(1));
      }
    }
  }

  private static Role parseRole(String raw) {
    if (raw == null || raw.isBlank()) {
      return Role.NONE;
    }
    return switch (raw.trim().toUpperCase(Locale.ROOT)) {
      case "SUPER_ADMIN" -> Role.SUPER_ADMIN;
      case "GM_OPERATOR" -> Role.GM_OPERATOR;
      case "VIEWER" -> Role.VIEWER;
      default -> Role.NONE;
    };
  }
}
