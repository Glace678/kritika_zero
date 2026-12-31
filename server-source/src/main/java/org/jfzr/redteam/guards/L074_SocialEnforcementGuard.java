/* 【模块职责】提供跨社交与交易通道的统一只读/Fail-Closed 账号级禁言与黑名单执法判定胶囊。
 * 【上游入口与下游输出】邮件、师徒公告板、组队、交易、公会与团本入口调用本类；只读联查 game_character、p9_character_mutes 与 p12_friend_relation 返回结构化决策。
 * 【线程模型与不变量】无状态纯只读查询，绝不建表或写入 SQLite；入参非法、表未初始化或发生 SQLite 异常时一律 Fail-Closed 返回 DENY_DB_ERROR。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 SQL 或判定顺序后必须运行 python3 server-source/build.py 与 L074_ChatWhisperChannelFuzzTest 验证全场景阻断与放行。
 */
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.admin.AdminSupport;
import org.jfzr.admin.ServerTuning;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L074_SocialEnforcementGuard {
  private static final Logger log = LoggerFactory.getLogger(L074_SocialEnforcementGuard.class);

  private static final String SQL_TABLE_EXISTS =
      "SELECT 1 FROM sqlite_schema WHERE type='table' AND name=? LIMIT 1";

  private static final String SQL_CHAR_EXISTS =
      "SELECT 1 FROM game_character WHERE id = ? LIMIT 1";

  private static final String SQL_ACCOUNT_MUTED =
      "SELECT 1 FROM game_character owner_ch "
          + "JOIN game_character sibling ON sibling.account_id = owner_ch.account_id "
          + "JOIN p9_character_mutes m ON m.character_id = sibling.id "
          + "WHERE owner_ch.id = ? AND m.mute_until > ? LIMIT 1";

  private static final String SQL_ACCOUNT_BLOCKED =
      "SELECT 1 FROM game_character recipient_ch "
          + "JOIN game_character blocker ON blocker.account_id = recipient_ch.account_id "
          + "JOIN p12_friend_relation rel "
          + "ON rel.character_id = blocker.id AND rel.relation_type = 'BLOCKED' "
          + "JOIN game_character sender_ch ON sender_ch.id = ? "
          + "JOIN game_character sibling ON sibling.account_id = sender_ch.account_id "
          + "WHERE recipient_ch.id = ? AND rel.target_name = sibling.name LIMIT 1";

  public enum Decision {
    ALLOW,
    DENY_MUTED,
    DENY_BLOCKED,
    DENY_DB_ERROR;

    public boolean isAllowed() {
      return this == ALLOW;
    }
  }

  private L074_SocialEnforcementGuard() {}

  /**
   * 校验发送者是否允许发表跨通道社交文本（如邮件、公告板发帖、组队标题、公会公告等）。
   * 仅执行账号级禁言检查，任何数据库异常、锁超时、表未初始化或角色无效均 Fail-Closed。
   */
  public static Decision checkCanSendSocialText(Database db, long senderCharId) {
    if (db == null || senderCharId <= 0L) {
      log.warn("[L074] 拒绝无效的文本发送校验参数: dbNull={}, senderCharId={}", db == null, senderCharId);
      return Decision.DENY_DB_ERROR;
    }
    if (ServerTuning.silenced(db, senderCharId)) {
      return Decision.DENY_MUTED;
    }
    try (Connection conn = db.open()) {
      if (!hasRequiredTables(conn, "game_character", "p9_character_mutes")) {
        log.warn("[L074] 禁言判定依赖表未初始化，Fail-Closed 拦截 sender={}", senderCharId);
        return Decision.DENY_DB_ERROR;
      }
      if (!characterExists(conn, senderCharId)) {
        log.warn("[L074] 发送者角色不存在，Fail-Closed 拦截 sender={}", senderCharId);
        return Decision.DENY_DB_ERROR;
      }
      if (isAccountMuted(conn, senderCharId, AdminSupport.now())) {
        return Decision.DENY_MUTED;
      }
      return Decision.ALLOW;
    } catch (SQLException ex) {
      log.warn("[L074] 禁言状态查询异常，Fail-Closed 拦截 sender={}: {}", senderCharId, ex.getMessage());
      return Decision.DENY_DB_ERROR;
    }
  }

  /**
   * 校验发送者是否允许向目标角色发起跨通道定向交互（邮件、师徒回复、组队/交易/公会/团本邀请等）。
   * 顺序执行账号级禁言检查、自交互边界放行与账号级黑名单检查，异常时一律 Fail-Closed。
   */
  public static Decision checkCanInteract(Database db, long senderCharId, long targetCharId) {
    if (db == null || senderCharId <= 0L || targetCharId <= 0L) {
      log.warn(
          "[L074] 拒绝无效的交互校验参数: dbNull={}, sender={}, target={}",
          db == null,
          senderCharId,
          targetCharId);
      return Decision.DENY_DB_ERROR;
    }
    if (ServerTuning.silenced(db, senderCharId)) {
      return Decision.DENY_MUTED;
    }
    try (Connection conn = db.open()) {
      if (!hasRequiredTables(conn, "game_character", "p9_character_mutes", "p12_friend_relation")) {
        log.warn(
            "[L074] 社交执法依赖表未初始化，Fail-Closed 拦截 sender={}, target={}",
            senderCharId,
            targetCharId);
        return Decision.DENY_DB_ERROR;
      }
      if (!characterExists(conn, senderCharId) || !characterExists(conn, targetCharId)) {
        log.warn(
            "[L074] 发送者或目标角色不存在，Fail-Closed 拦截 sender={}, target={}",
            senderCharId,
            targetCharId);
        return Decision.DENY_DB_ERROR;
      }
      if (isAccountMuted(conn, senderCharId, AdminSupport.now())) {
        return Decision.DENY_MUTED;
      }
      if (senderCharId == targetCharId) {
        return Decision.ALLOW;
      }
      if (isAccountBlocked(conn, targetCharId, senderCharId)) {
        return Decision.DENY_BLOCKED;
      }
      return Decision.ALLOW;
    } catch (SQLException ex) {
      log.warn(
          "[L074] 社交执法查询异常，Fail-Closed 拦截 sender={}, target={}: {}",
          senderCharId,
          targetCharId,
          ex.getMessage());
      return Decision.DENY_DB_ERROR;
    }
  }

  private static boolean hasRequiredTables(Connection conn, String... tableNames)
      throws SQLException {
    for (String tableName : tableNames) {
      if (!tableExists(conn, tableName)) {
        return false;
      }
    }
    return true;
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SQL_TABLE_EXISTS)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean characterExists(Connection conn, long charId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SQL_CHAR_EXISTS)) {
      ps.setLong(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean isAccountMuted(Connection conn, long senderCharId, long nowEpochSec)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SQL_ACCOUNT_MUTED)) {
      ps.setLong(1, senderCharId);
      ps.setLong(2, nowEpochSec);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean isAccountBlocked(Connection conn, long targetCharId, long senderCharId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SQL_ACCOUNT_BLOCKED)) {
      ps.setLong(1, senderCharId);
      ps.setLong(2, targetCharId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }
}
