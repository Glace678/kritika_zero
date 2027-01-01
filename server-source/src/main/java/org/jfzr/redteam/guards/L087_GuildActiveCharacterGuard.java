// 【模块职责】提供公会全链路活跃角色防线胶囊，统一校验 game_character.delete_at 阻断软删除幽灵角色越权并解除会长继任阻塞。
// 【上游入口与下游输出】供 GuildExpeditionService、GuildDao、GuildMembership 9 处接线及 L087 回归测试调用；仅依赖 JDBC Connection，不改动存量表结构。
// 【线程模型与不变量】无状态纯静态工具类；兼容 delete_at 为 NULL 或空/空白字符串两种活跃形态，存在 game_character.delete_at 时强制内联校验，缺失时安全降级。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改活跃谓词或继任逻辑后必须运行 python3 server-source/build.py 与 L087_GuildSoftDeleteFullChainTest。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.pvp.GuildExpeditionService;

public final class L087_GuildActiveCharacterGuard {
  public static final String ACTIVE_CHAR_CLAUSE = "(c.delete_at IS NULL OR TRIM(c.delete_at) = '')";

  public record ActiveGuildActor(
      long guildId,
      String guildName,
      long masterCharacterId,
      int guildLevel,
      boolean novice,
      String grade,
      String characterName) {}

  public record SuccessionOutcome(
      boolean validMaster,
      long promotedMasterId,
      boolean dissolved,
      int prunedRows) {}

  private L087_GuildActiveCharacterGuard() {}

  public static boolean isActiveGuildMember(Connection conn, long guildId, long characterId)
      throws SQLException {
    if (conn == null || guildId <= 0L || characterId <= 0L || !hasTable(conn, "guild_member")) {
      return false;
    }
    String sql = activeMemberJoinSql(conn, "m", "SELECT 1 FROM guild_member m")
        + " WHERE m.guild_id=? AND m.character_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  public static ActiveGuildActor loadActiveGuildActor(Connection conn, long characterId)
      throws SQLException {
    if (conn == null || characterId <= 0L
        || !hasTable(conn, "guild_member") || !hasTable(conn, "game_guild")) {
      return null;
    }
    boolean hasChar = hasTable(conn, "game_character");
    String nameExpr = hasChar && hasColumn(conn, "game_character", "name")
        ? "COALESCE(c.name,'')" : "''";
    String guildNameExpr = hasColumn(conn, "game_guild", "guild_id")
        ? "COALESCE(g.guild_id,'')" : "''";
    String masterExpr = hasColumn(conn, "game_guild", "master_character_id")
        ? "COALESCE(g.master_character_id,0)" : "0";
    String sql = "SELECT g.id, " + guildNameExpr + ", " + masterExpr
        + ", g.level, g.novice, COALESCE(m.grade,''), " + nameExpr
        + " FROM guild_member m JOIN game_guild g ON g.id = m.guild_id"
        + activeCharacterJoinClause(conn, "m")
        + " WHERE m.character_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new ActiveGuildActor(
            rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getInt(4),
            rs.getInt(5) != 0, rs.getString(6), rs.getString(7));
      }
    }
  }

  public static ActiveGuildActor loadActiveGuildOfficer(
      Connection conn, long actorCharacterId, boolean masterOnly) throws SQLException {
    ActiveGuildActor actor = loadActiveGuildActor(conn, actorCharacterId);
    if (actor == null || actor.novice()) {
      return null;
    }
    if (masterOnly && !"MASTER".equals(actor.grade())) {
      return null;
    }
    return actor;
  }

  public static ActiveGuildActor loadActiveGuildOfficer(
      Connection conn, long guildId, long actorCharacterId, int authorityKey) throws SQLException {
    if (guildId <= 0L) {
      return null;
    }
    ActiveGuildActor actor = loadActiveGuildOfficer(conn, actorCharacterId, false);
    if (actor == null || actor.guildId() != guildId) {
      return null;
    }
    if (!GuildExpeditionService.hasAuthority(conn, guildId, actor.grade(), authorityKey)) {
      return null;
    }
    return actor;
  }

  public static ActiveGuildActor requireActiveGuildOfficer(
      Connection conn, long guildId, long actorCharacterId, int authorityKey) throws SQLException {
    ActiveGuildActor officer = loadActiveGuildOfficer(conn, guildId, actorCharacterId, authorityKey);
    if (officer == null) {
      throw new BusinessRejectionException(
          "Character " + actorCharacterId + " lacks active officer authority for guild " + guildId);
    }
    return officer;
  }

  public static boolean hasActiveValidMaster(Connection conn, long guildId, long masterId)
      throws SQLException {
    if (conn == null || guildId <= 0L || masterId <= 0L || !hasTable(conn, "guild_member")) {
      return false;
    }
    return isActiveGuildMember(conn, guildId, masterId);
  }

  public static boolean hasAnyActiveMember(Connection conn, long guildId) throws SQLException {
    if (conn == null || guildId <= 0L || !hasTable(conn, "guild_member")) {
      return false;
    }
    String sql = activeMemberJoinSql(conn, "m", "SELECT 1 FROM guild_member m")
        + " WHERE m.guild_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  public static int pruneSoftDeletedGuildMembers(Connection conn, long guildId)
      throws SQLException {
    if (conn == null || guildId <= 0L || !hasTable(conn, "game_character")) {
      return 0;
    }
    String activeIdSubquery = hasDeleteAtColumn(conn)
        ? "SELECT c.id FROM game_character c WHERE " + ACTIVE_CHAR_CLAUSE
        : "SELECT c.id FROM game_character c";
    int totalDeleted = 0;
    for (String table : List.of("guild_member", "guild_application")) {
      if (!hasTable(conn, table)) {
        continue;
      }
      String sql = "DELETE FROM " + table + " WHERE guild_id=?"
          + " AND character_id NOT IN (" + activeIdSubquery + ")";
      totalDeleted += executeGuildDelete(conn, sql, guildId);
    }
    totalDeleted += pruneSoftDeletedInvitations(conn, guildId, activeIdSubquery);
    return totalDeleted;
  }

  public static SuccessionOutcome reconcileMasterSuccessionOrDissolve(Connection conn, long guildId)
      throws SQLException {
    if (conn == null || guildId <= 0L || !hasTable(conn, "game_guild")) {
      return new SuccessionOutcome(false, 0L, false, 0);
    }
    long currentMasterId = loadGuildMasterId(conn, guildId);
    if (currentMasterId < 0L) {
      return new SuccessionOutcome(false, 0L, false, 0);
    }
    if (hasActiveValidMaster(conn, guildId, currentMasterId)) {
      return new SuccessionOutcome(true, currentMasterId, false, 0);
    }
    int pruned = pruneSoftDeletedGuildMembers(conn, guildId);
    long successorId = findActiveSuccessor(conn, guildId);
    if (successorId > 0L) {
      promoteActiveSuccessor(conn, guildId, successorId);
      return new SuccessionOutcome(false, successorId, false, pruned);
    }
    if (hasAnyActiveMember(conn, guildId)) {
      return new SuccessionOutcome(false, 0L, false, pruned);
    }
    dissolveEmptyGuild(conn, guildId);
    return new SuccessionOutcome(false, 0L, true, pruned);
  }

  private static int pruneSoftDeletedInvitations(
      Connection conn, long guildId, String activeIdSubquery) throws SQLException {
    if (!hasTable(conn, "guild_invitation") || !hasColumn(conn, "guild_invitation", "guild_id")) {
      return 0;
    }
    String sql = hasColumn(conn, "guild_invitation", "inviter_id")
        ? "DELETE FROM guild_invitation WHERE guild_id=? AND (character_id NOT IN ("
            + activeIdSubquery + ") OR inviter_id NOT IN (" + activeIdSubquery + "))"
        : "DELETE FROM guild_invitation WHERE guild_id=? AND character_id NOT IN ("
            + activeIdSubquery + ")";
    return executeGuildDelete(conn, sql, guildId);
  }

  private static long loadGuildMasterId(Connection conn, long guildId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT COALESCE(master_character_id,0) FROM game_guild WHERE id=?")) {
      ps.setLong(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static long findActiveSuccessor(Connection conn, long guildId) throws SQLException {
    String sql = activeMemberJoinSql(conn, "m", "SELECT m.character_id FROM guild_member m")
        + " WHERE m.guild_id=?"
        + " ORDER BY CASE m.grade WHEN 'MANAGER' THEN 0 ELSE 1 END,"
        + " m.joined_at ASC, m.character_id ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void promoteActiveSuccessor(Connection conn, long guildId, long successorId)
      throws SQLException {
    try (PreparedStatement memberUp = conn.prepareStatement(
        "UPDATE guild_member SET grade='MASTER' WHERE guild_id=? AND character_id=?")) {
      memberUp.setLong(1, guildId);
      memberUp.setLong(2, successorId);
      memberUp.executeUpdate();
    }
    try (PreparedStatement guildUp = conn.prepareStatement(
        "UPDATE game_guild SET master_character_id=? WHERE id=?")) {
      guildUp.setLong(1, successorId);
      guildUp.setLong(2, guildId);
      guildUp.executeUpdate();
    }
  }

  private static void dissolveEmptyGuild(Connection conn, long guildId) throws SQLException {
    for (String table : List.of("guild_member", "guild_application", "guild_invitation",
        "guild_skill_state", "guild_rename_cooldown")) {
      if (hasTable(conn, table)) {
        executeGuildDelete(conn, "DELETE FROM " + table + " WHERE guild_id=?", guildId);
      }
    }
    executeGuildDelete(conn, "DELETE FROM game_guild WHERE id=?", guildId);
  }

  private static int executeGuildDelete(Connection conn, String sql, long guildId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildId);
      return ps.executeUpdate();
    }
  }

  private static String activeMemberJoinSql(Connection conn, String memberAlias, String selectFrom)
      throws SQLException {
    return selectFrom + activeCharacterJoinClause(conn, memberAlias);
  }

  private static String activeCharacterJoinClause(Connection conn, String memberAlias)
      throws SQLException {
    if (!hasTable(conn, "game_character")) {
      return "";
    }
    if (hasDeleteAtColumn(conn)) {
      return " INNER JOIN game_character c ON c.id = " + memberAlias
          + ".character_id AND " + ACTIVE_CHAR_CLAUSE;
    }
    return " INNER JOIN game_character c ON c.id = " + memberAlias + ".character_id";
  }

  private static boolean hasDeleteAtColumn(Connection conn) throws SQLException {
    return hasTable(conn, "game_character") && hasColumn(conn, "game_character", "delete_at");
  }

  private static boolean hasTable(Connection conn, String tableName) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasColumn(Connection conn, String tableName, String columnName)
      throws SQLException {
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + tableName + ")")) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }
}
