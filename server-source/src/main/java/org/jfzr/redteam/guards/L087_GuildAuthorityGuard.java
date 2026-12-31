// 【模块职责】提供基于既有 JDBC Connection 的统一公会权限矩阵裁决防线胶囊，收口 6 类高敏管理与发钻入口。
// 【上游入口与下游输出】供 GuildInvitations、GuildApplications、GuildExpeditionService、GuildDao 等单行接入，读取 guild_member、game_character 与 guild_management_authority。
// 【线程模型与不变量】无共享可变状态；复用调用方事务与数据库连接，只读查询绝不建表，MASTER 恒放行且无表/无记录时严格遵循 defaultManagerAllowed 回退语义。
// 【安全修改指南】改动权限位或回退语义后运行 server-source/build.py 与 org.jfzr.redteam.race.L087_GuildAuthorityMatrixBypassTest。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

public final class L087_GuildAuthorityGuard {
  public static final String GRADE_MASTER = "MASTER";
  public static final String GRADE_MANAGER = "MANAGER";
  public static final String GRADE_NORMAL = "NORMAL";

  public static final int BIT_MASTER = 1;
  public static final int BIT_MANAGER = 2;
  public static final int BIT_NORMAL = 4;

  public static final String KEY_KICK = "KICK";
  public static final String KEY_NOTICE = "NOTICE";
  public static final String KEY_PROMOTION = "PROMOTION";
  public static final String KEY_RECRUIT = "RECRUIT";
  public static final String KEY_SIEGE = "SIEGE";
  public static final String KEY_DISTRIBUTE_DIA = "DISTRIBUTE_DIA";
  public static final String KEY_MEMO = "MEMO";
  public static final String KEY_SUMMON_BOSS = "SUMMON_BOSS";
  public static final String KEY_GUILD_SKILL = "GUILD_SKILL";

  private static final String AUTHORITY_TABLE = "guild_management_authority";
  private static final String MEMBER_TABLE = "guild_member";
  private static final String CHARACTER_TABLE = "game_character";
  private static final String INVITATION_TABLE = "guild_invitation";

  private L087_GuildAuthorityGuard() {}

  public static boolean hasAuthority(
      Connection conn,
      long guildId,
      long characterId,
      String authorityKey,
      boolean defaultManagerAllowed)
      throws SQLException {
    if (conn == null || guildId <= 0L || characterId <= 0L || isBlank(authorityKey)) {
      return false;
    }
    String grade = loadLiveMemberGrade(conn, guildId, characterId);
    if (isBlank(grade)) {
      return false;
    }
    return evaluateGradeAuthority(conn, guildId, grade, authorityKey, defaultManagerAllowed);
  }

  public static boolean canInvite(Connection conn, long guildId, long inviterCharacterId)
      throws SQLException {
    return hasAuthority(conn, guildId, inviterCharacterId, KEY_RECRUIT, true);
  }

  public static boolean canAcceptInviteFrom(Connection conn, long guildId, long inviterCharacterId)
      throws SQLException {
    return hasAuthority(conn, guildId, inviterCharacterId, KEY_RECRUIT, true);
  }

  public static boolean verifyInviterOrRevoke(
      Connection conn, long guildId, long inviterCharacterId, long inviteeCharacterId)
      throws SQLException {
    if (canAcceptInviteFrom(conn, guildId, inviterCharacterId)) {
      return true;
    }
    if (conn != null && guildId > 0L && inviteeCharacterId > 0L && hasTable(conn, INVITATION_TABLE)) {
      deleteStaleInvitation(conn, guildId, inviteeCharacterId);
    }
    return false;
  }

  public static boolean canViewApplicants(Connection conn, long guildId, long viewerCharacterId)
      throws SQLException {
    return hasAuthority(conn, guildId, viewerCharacterId, KEY_RECRUIT, true);
  }

  public static boolean canViewApplicants(Database db, long guildId, long viewerCharacterId) {
    if (db == null || guildId <= 0L || viewerCharacterId <= 0L) {
      return false;
    }
    try (Connection conn = db.open()) {
      return canViewApplicants(conn, guildId, viewerCharacterId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to verify guild applicant view authority", failure);
    }
  }

  public static boolean canSettleExpedition(Connection conn, long guildId, long actorCharacterId)
      throws SQLException {
    return hasAuthority(conn, guildId, actorCharacterId, KEY_DISTRIBUTE_DIA, false);
  }

  public static void requireExpeditionSettlementAuthority(
      Connection conn, int guildId, int actorCharacterId) throws SQLException {
    if (conn == null || !hasTable(conn, MEMBER_TABLE) || !hasColumn(conn, MEMBER_TABLE, "grade")) {
      throw new BusinessRejectionException("Guild officer authority metadata unavailable");
    }
    if (!canSettleExpedition(conn, guildId, actorCharacterId)) {
      throw new BusinessRejectionException(
          "Character " + actorCharacterId
              + " lacks DISTRIBUTE_DIA authority for guild " + guildId);
    }
  }

  public static boolean canSummonGuildBoss(Connection conn, long guildId, long actorCharacterId)
      throws SQLException {
    return canSummonGuildBoss(conn, guildId, actorCharacterId, KEY_SUMMON_BOSS, true);
  }

  public static boolean canSummonGuildBoss(
      Connection conn,
      long guildId,
      long actorCharacterId,
      String authorityKey,
      boolean defaultManagerAllowed)
      throws SQLException {
    String effectiveKey = isBlank(authorityKey) ? KEY_SUMMON_BOSS : authorityKey;
    return hasAuthority(conn, guildId, actorCharacterId, effectiveKey, defaultManagerAllowed);
  }

  public static boolean canManageOfficerAction(
      Connection conn,
      long guildId,
      long actorCharacterId,
      String authorityKey,
      boolean defaultManagerAllowed)
      throws SQLException {
    return hasAuthority(conn, guildId, actorCharacterId, authorityKey, defaultManagerAllowed);
  }

  public static GuildDao.ActorGuild loadAuthorizedOfficerGuild(
      Connection conn,
      long characterId,
      String requestedGuildId,
      String authorityKey,
      boolean defaultManagerAllowed)
      throws SQLException {
    if (conn == null || characterId <= 0L || isBlank(authorityKey)) {
      return null;
    }
    GuildDao.ActorGuild actor = GuildDao.loadActorGuild(conn, characterId);
    if (actor == null || actor.novice()) {
      return null;
    }
    if (!isBlank(requestedGuildId) && !Objects.equals(actor.id(), requestedGuildId)) {
      return null;
    }
    if (!hasAuthority(conn, actor.oid(), characterId, authorityKey, defaultManagerAllowed)) {
      return null;
    }
    return actor;
  }

  public static int gradeBit(String grade) {
    if (GRADE_MANAGER.equals(grade)) {
      return BIT_MANAGER;
    }
    if (GRADE_NORMAL.equals(grade)) {
      return BIT_NORMAL;
    }
    return 0;
  }

  private static boolean evaluateGradeAuthority(
      Connection conn,
      long guildId,
      String grade,
      String authorityKey,
      boolean defaultManagerAllowed)
      throws SQLException {
    if (GRADE_MASTER.equals(grade)) {
      return true;
    }
    if (!hasTable(conn, AUTHORITY_TABLE)) {
      return defaultManagerAllowed && GRADE_MANAGER.equals(grade);
    }
    Integer grantedMask = loadGrantedMask(conn, guildId, authorityKey);
    if (grantedMask == null) {
      return defaultManagerAllowed && GRADE_MANAGER.equals(grade);
    }
    int bit = gradeBit(grade);
    return bit != 0 && (grantedMask & bit) != 0;
  }

  private static Integer loadGrantedMask(Connection conn, long guildId, String authorityKey)
      throws SQLException {
    String sql = "SELECT granted_mask FROM " + AUTHORITY_TABLE
        + " WHERE guild_id=? AND authority_key=?";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setLong(1, guildId);
      query.setString(2, authorityKey);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getInt(1) : null;
      }
    }
  }

  private static String loadLiveMemberGrade(Connection conn, long guildId, long characterId)
      throws SQLException {
    if (!hasTable(conn, MEMBER_TABLE) || !hasColumn(conn, MEMBER_TABLE, "grade")) {
      return "";
    }
    String sql = buildMemberGradeQuery(conn);
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setLong(1, guildId);
      query.setLong(2, characterId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? Objects.toString(rows.getString(1), "") : "";
      }
    }
  }

  private static String buildMemberGradeQuery(Connection conn) throws SQLException {
    if (!hasTable(conn, CHARACTER_TABLE)) {
      return "SELECT m.grade FROM guild_member m WHERE m.guild_id=? AND m.character_id=? LIMIT 1";
    }
    String aliveFilter = hasColumn(conn, CHARACTER_TABLE, "delete_at")
        ? " AND (ch.delete_at IS NULL OR trim(ch.delete_at) = '')"
        : "";
    return "SELECT m.grade FROM guild_member m "
        + "JOIN game_character ch ON ch.id=m.character_id "
        + "WHERE m.guild_id=? AND m.character_id=?" + aliveFilter + " LIMIT 1";
  }

  private static void deleteStaleInvitation(
      Connection conn, long guildId, long inviteeCharacterId) throws SQLException {
    String sql = "DELETE FROM " + INVITATION_TABLE + " WHERE guild_id=? AND character_id=?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, guildId);
      stmt.setLong(2, inviteeCharacterId);
      stmt.executeUpdate();
    }
  }

  private static boolean hasTable(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setString(1, tableName);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean hasColumn(Connection conn, String tableName, String columnName)
      throws SQLException {
    String sql = "PRAGMA table_info(" + tableName + ")";
    try (PreparedStatement query = conn.prepareStatement(sql);
        ResultSet rows = query.executeQuery()) {
      while (rows.next()) {
        if (columnName.equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
