// 【模块职责】提供普通公会会长删角前置阻断、软删感知会长/成员存活校验与事务内公会自愈继任或解散能力。
// 【上游入口与下游输出】供 CharacterDao/CharacterLifecycle 删角事务与 GuildDao/GuildGovernance 自愈入口调用，只读写原有 SQLite 公会与角色表。
// 【线程模型与不变量】所有方法均复用调用方传入的 SQLite Connection 与事务边界；严格排除新手公会，绝不吞咽 SQLException。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改查询或自愈逻辑后须同步运行 L055_GuildMasterDeleteFuzzTest 与 build.py 编译校验。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import org.jfzr.data.dao.GuildDao;

public final class L055_GuildMasterDeleteGuard {
  private static final List<String> CORE_GUILD_TABLES =
      List.of("guild_member", "guild_application", "guild_invitation");
  private static final List<String> OPTIONAL_GUILD_TABLES =
      List.of("guild_skill_state", "guild_rename_cooldown");

  private L055_GuildMasterDeleteGuard() {}

  public enum HealAction {
    VALID_MASTER,
    PROMOTED_SUCCESSOR,
    DISSOLVED_EMPTY_GUILD,
    SKIPPED_NOT_APPLICABLE
  }

  public record HealOutcome(
      HealAction action,
      long guildId,
      long previousMasterId,
      long currentMasterId,
      boolean guildDissolved) {}

  private record GuildHeader(long id, String guildKey, long masterId, boolean novice) {}

  public static boolean isBlockingGuildMaster(Connection conn, long characterId)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (characterId <= 0L || !GuildDao.hasTable(conn, "game_guild")) {
      return false;
    }
    String noviceId = readNoviceGuildId(conn);
    boolean hasNoviceId = noviceId != null && !noviceId.isBlank();
    String sql =
        hasNoviceId
            ? "SELECT 1 FROM game_guild WHERE master_character_id = ? "
                + "AND COALESCE(novice, 0) = 0 AND guild_id <> ? LIMIT 1"
            : "SELECT 1 FROM game_guild WHERE master_character_id = ? "
                + "AND COALESCE(novice, 0) = 0 LIMIT 1";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setLong(1, characterId);
      if (hasNoviceId) {
        query.setString(2, noviceId);
      }
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  public static boolean hasValidAliveMaster(Connection conn, long guildId, long masterId)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (guildId <= 0L || masterId <= 0L) {
      return false;
    }
    String sql =
        "SELECT 1 FROM guild_member m JOIN game_character ch ON ch.id = m.character_id"
            + " WHERE m.guild_id = ? AND m.character_id = ? AND "
            + alivePredicate(conn, "ch")
            + " LIMIT 1";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setLong(1, guildId);
      query.setLong(2, masterId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  public static boolean hasAnyAliveMember(Connection conn, long guildId) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (guildId <= 0L) {
      return false;
    }
    String sql =
        "SELECT 1 FROM guild_member m JOIN game_character ch ON ch.id = m.character_id"
            + " WHERE m.guild_id = ? AND "
            + alivePredicate(conn, "ch")
            + " LIMIT 1";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setLong(1, guildId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  public static HealOutcome healSoftDeletedMasterInTx(Connection conn, long guildId)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (guildId <= 0L) {
      return new HealOutcome(HealAction.SKIPPED_NOT_APPLICABLE, guildId, 0L, 0L, false);
    }
    GuildHeader guild = loadGuildHeader(conn, guildId);
    if (guild == null || isNoviceGuild(conn, guild)) {
      return new HealOutcome(HealAction.SKIPPED_NOT_APPLICABLE, guildId, 0L, 0L, false);
    }
    if (hasValidAliveMaster(conn, guildId, guild.masterId())) {
      return new HealOutcome(
          HealAction.VALID_MASTER, guildId, guild.masterId(), guild.masterId(), false);
    }
    pruneHardDeletedOrphans(conn, guildId);
    long successorId = findAliveSuccessor(conn, guildId);
    if (successorId > 0L) {
      promoteSuccessorInTx(conn, guildId, successorId, guild.masterId());
      return new HealOutcome(
          HealAction.PROMOTED_SUCCESSOR, guildId, guild.masterId(), successorId, false);
    }
    if (hasAnyAliveMember(conn, guildId)) {
      return new HealOutcome(
          HealAction.SKIPPED_NOT_APPLICABLE, guildId, guild.masterId(), guild.masterId(), false);
    }
    dissolveGuildInTx(conn, guildId);
    return new HealOutcome(HealAction.DISSOLVED_EMPTY_GUILD, guildId, guild.masterId(), 0L, true);
  }

  private static String alivePredicate(Connection conn, String alias) throws SQLException {
    if (!hasDeleteAtColumn(conn)) {
      return "1=1";
    }
    if (alias == null || alias.isEmpty()) {
      return "(delete_at IS NULL OR trim(delete_at) = '')";
    }
    return "(" + alias + ".delete_at IS NULL OR trim(" + alias + ".delete_at) = '')";
  }

  private static boolean hasDeleteAtColumn(Connection conn) throws SQLException {
    try (PreparedStatement query = conn.prepareStatement("PRAGMA table_info(game_character)");
        ResultSet rows = query.executeQuery()) {
      while (rows.next()) {
        if ("delete_at".equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static String readNoviceGuildId(Connection conn) throws SQLException {
    if (!GuildDao.hasTable(conn, "guild_rule")) {
      return null;
    }
    try (PreparedStatement query =
        conn.prepareStatement("SELECT value FROM guild_rule WHERE key = 'novice_id' LIMIT 1")) {
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  private static GuildHeader loadGuildHeader(Connection conn, long guildId) throws SQLException {
    String sql =
        "SELECT id, guild_id, COALESCE(master_character_id, 0), COALESCE(novice, 0)"
            + " FROM game_guild WHERE id = ? LIMIT 1";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setLong(1, guildId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new GuildHeader(
            rows.getLong(1), rows.getString(2), rows.getLong(3), rows.getInt(4) != 0);
      }
    }
  }

  private static boolean isNoviceGuild(Connection conn, GuildHeader guild) throws SQLException {
    if (guild.novice()) {
      return true;
    }
    String noviceId = readNoviceGuildId(conn);
    return noviceId != null && !noviceId.isBlank() && noviceId.equals(guild.guildKey());
  }

  private static void pruneHardDeletedOrphans(Connection conn, long guildId) throws SQLException {
    String[][] statements = {
      {
        "guild_member",
        "DELETE FROM guild_member WHERE guild_id = ? AND character_id NOT IN (SELECT id FROM game_character)"
      },
      {
        "guild_application",
        "DELETE FROM guild_application WHERE guild_id = ? AND character_id NOT IN (SELECT id FROM game_character)"
      },
      {
        "guild_invitation",
        "DELETE FROM guild_invitation WHERE guild_id = ? AND ("
            + "character_id NOT IN (SELECT id FROM game_character)"
            + " OR inviter_id NOT IN (SELECT id FROM game_character))"
      }
    };
    for (String[] entry : statements) {
      if (!GuildDao.hasTable(conn, entry[0])) {
        continue;
      }
      try (PreparedStatement delete = conn.prepareStatement(entry[1])) {
        delete.setLong(1, guildId);
        delete.executeUpdate();
      }
    }
  }

  private static long findAliveSuccessor(Connection conn, long guildId) throws SQLException {
    String sql =
        "SELECT m.character_id FROM guild_member m JOIN game_character ch ON ch.id = m.character_id"
            + " WHERE m.guild_id = ? AND "
            + alivePredicate(conn, "ch")
            + " ORDER BY CASE m.grade WHEN 'MANAGER' THEN 0 ELSE 1 END,"
            + " m.joined_at ASC, m.character_id ASC LIMIT 1";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setLong(1, guildId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static void promoteSuccessorInTx(
      Connection conn, long guildId, long successorId, long oldMasterId) throws SQLException {
    if (oldMasterId > 0L && oldMasterId != successorId) {
      try (PreparedStatement demoteOld =
          conn.prepareStatement(
              "UPDATE guild_member SET grade = 'NORMAL' "
                  + "WHERE guild_id = ? AND character_id = ? AND grade = 'MASTER'")) {
        demoteOld.setLong(1, guildId);
        demoteOld.setLong(2, oldMasterId);
        demoteOld.executeUpdate();
      }
    }
    try (PreparedStatement promote =
        conn.prepareStatement(
            "UPDATE guild_member SET grade = 'MASTER' WHERE guild_id = ? AND character_id = ?")) {
      promote.setLong(1, guildId);
      promote.setLong(2, successorId);
      if (promote.executeUpdate() != 1) {
        throw new SQLException("Failed to promote guild master successor: " + successorId);
      }
    }
    try (PreparedStatement updateGuild =
        conn.prepareStatement("UPDATE game_guild SET master_character_id = ? WHERE id = ?")) {
      updateGuild.setLong(1, successorId);
      updateGuild.setLong(2, guildId);
      if (updateGuild.executeUpdate() != 1) {
        throw new SQLException("Failed to update game_guild master_character_id: " + guildId);
      }
    }
    if (oldMasterId > 0L && GuildDao.hasTable(conn, "guild_invitation")) {
      try (PreparedStatement revoke =
          conn.prepareStatement(
              "DELETE FROM guild_invitation WHERE guild_id = ? AND inviter_id = ?")) {
        revoke.setLong(1, guildId);
        revoke.setLong(2, oldMasterId);
        revoke.executeUpdate();
      }
    }
  }

  private static void dissolveGuildInTx(Connection conn, long guildId) throws SQLException {
    for (String table : CORE_GUILD_TABLES) {
      if (GuildDao.hasTable(conn, table)) {
        deleteRowsByColumn(conn, table, "guild_id", guildId);
      }
    }
    for (String optionalTable : OPTIONAL_GUILD_TABLES) {
      if (GuildDao.hasTable(conn, optionalTable)) {
        deleteRowsByColumn(conn, optionalTable, "guild_id", guildId);
      }
    }
    deleteRowsByColumn(conn, "game_guild", "id", guildId);
    requireDissolved(conn, guildId);
  }

  private static void deleteRowsByColumn(
      Connection conn, String table, String column, long guildId) throws SQLException {
    try (PreparedStatement delete =
        conn.prepareStatement("DELETE FROM " + table + " WHERE " + column + " = ?")) {
      delete.setLong(1, guildId);
      delete.executeUpdate();
    }
  }

  private static void requireDissolved(Connection conn, long guildId) throws SQLException {
    if (hasRowByColumn(conn, "game_guild", "id", guildId)) {
      throw new SQLException("Guild dissolution left persisted row in game_guild");
    }
    for (String table : CORE_GUILD_TABLES) {
      if (GuildDao.hasTable(conn, table) && hasRowByColumn(conn, table, "guild_id", guildId)) {
        throw new SQLException("Guild dissolution left persisted rows in " + table);
      }
    }
    for (String optionalTable : OPTIONAL_GUILD_TABLES) {
      if (GuildDao.hasTable(conn, optionalTable)
          && hasRowByColumn(conn, optionalTable, "guild_id", guildId)) {
        throw new SQLException("Guild dissolution left persisted rows in " + optionalTable);
      }
    }
  }

  private static boolean hasRowByColumn(
      Connection conn, String table, String column, long guildId) throws SQLException {
    try (PreparedStatement query =
        conn.prepareStatement("SELECT 1 FROM " + table + " WHERE " + column + " = ? LIMIT 1")) {
      query.setLong(1, guildId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }
}
