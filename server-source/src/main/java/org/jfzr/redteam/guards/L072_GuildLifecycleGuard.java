// 【模块职责】提供 L072 公会软删存活校验、孤儿行回收、金库分钻存活检查与解散扩展表级联清理的无状态防御胶囊。
// 【上游入口与下游输出】供 GuildDao、GuildMembership、GuildExpeditionService、GuildGovernance 次日一行接线委托，复用调用方 SQLite 连接。
// 【线程模型与不变量】无共享可变状态；purgeExtendedGuildTables 必须与 dissolveGuild 在同一写事务内调用以保证原子性。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后需执行 python3 server-source/build.py 并运行 org.jfzr.redteam.fuzz.GuildWarBankFuzzTest 验证。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

public final class L072_GuildLifecycleGuard {
  private static final List<String> EXTENDED_GUILD_TABLES =
      List.of(
          "guild_management_authority",
          "guild_treasury_dia",
          "guild_siege_zone",
          "guild_siege_stats",
          "guild_siege_bid",
          "guild_boss_spawn");

  private L072_GuildLifecycleGuard() {}

  public static boolean hasAliveMaster(Connection connection, long guildId, long masterId)
      throws SQLException {
    if (connection == null || guildId <= 0L || masterId <= 0L) {
      return false;
    }
    String sql =
        "SELECT 1 FROM guild_member m JOIN game_character ch ON ch.id = m.character_id"
            + " WHERE m.guild_id = ? AND m.character_id = ? AND m.grade = 'MASTER'"
            + " AND "
            + alivePredicate(connection, "ch")
            + " LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, guildId);
      query.setLong(2, masterId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  public static void pruneDeadOrphanRows(Connection connection, long guildId)
      throws SQLException {
    if (connection == null || guildId <= 0L || !tableExists(connection, "game_character")) {
      return;
    }
    String aliveSubquery = aliveCharacterIdSubquery(connection);
    String[][] statements = {
      {
        "guild_member",
        "DELETE FROM guild_member WHERE guild_id = ? AND character_id NOT IN ("
            + aliveSubquery
            + ")"
      },
      {
        "guild_application",
        "DELETE FROM guild_application WHERE guild_id = ? AND character_id NOT IN ("
            + aliveSubquery
            + ")"
      },
      {
        "guild_invitation",
        "DELETE FROM guild_invitation WHERE guild_id = ? AND (character_id NOT IN ("
            + aliveSubquery
            + ") OR inviter_id NOT IN ("
            + aliveSubquery
            + "))"
      }
    };
    for (String[] entry : statements) {
      if (!tableExists(connection, entry[0])) {
        continue;
      }
      try (PreparedStatement delete = connection.prepareStatement(entry[1])) {
        delete.setLong(1, guildId);
        delete.executeUpdate();
      }
    }
  }

  public static boolean isAliveGuildMember(Connection conn, int guildId, int targetCharacterId)
      throws SQLException {
    if (conn == null || guildId <= 0 || targetCharacterId <= 0) {
      return false;
    }
    String sql =
        "SELECT 1 FROM guild_member m JOIN game_character ch ON ch.id = m.character_id"
            + " WHERE m.character_id = ? AND m.guild_id = ?"
            + " AND "
            + alivePredicate(conn, "ch")
            + " LIMIT 1";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setInt(1, targetCharacterId);
      query.setInt(2, guildId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  public static void purgeExtendedGuildTables(Connection connection, long guildId)
      throws SQLException {
    if (connection == null || guildId <= 0L) {
      return;
    }
    for (String table : EXTENDED_GUILD_TABLES) {
      if (!tableExists(connection, table)) {
        continue;
      }
      String column = resolveGuildIdColumn(connection, table);
      if (column == null) {
        continue;
      }
      String sql = "DELETE FROM " + table + " WHERE " + column + " = ?";
      try (PreparedStatement delete = connection.prepareStatement(sql)) {
        delete.setLong(1, guildId);
        delete.executeUpdate();
      }
    }
  }

  private static String aliveCharacterIdSubquery(Connection connection) throws SQLException {
    if (!hasColumn(connection, "game_character", "delete_at")) {
      return "SELECT id FROM game_character WHERE id IS NOT NULL";
    }
    return "SELECT id FROM game_character WHERE id IS NOT NULL AND " + alivePredicate(connection, "");
  }

  private static String alivePredicate(Connection connection, String alias) throws SQLException {
    if (!hasColumn(connection, "game_character", "delete_at")) {
      return "1=1";
    }
    String columnRef = (alias == null || alias.isEmpty()) ? "delete_at" : alias + ".delete_at";
    return "("
        + columnRef
        + " IS NULL OR trim(CAST("
        + columnRef
        + " AS TEXT)) = '' OR trim(CAST("
        + columnRef
        + " AS TEXT)) = '0')";
  }

  private static String resolveGuildIdColumn(Connection connection, String table)
      throws SQLException {
    if ("guild_siege_zone".equals(table) && hasColumn(connection, table, "owner_guild_id")) {
      return "owner_guild_id";
    }
    if (hasColumn(connection, table, "guild_id")) {
      return "guild_id";
    }
    return null;
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, tableName);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean hasColumn(Connection connection, String tableName, String columnName)
      throws SQLException {
    String sql = "PRAGMA table_info(" + tableName + ")";
    try (PreparedStatement query = connection.prepareStatement(sql);
        ResultSet rows = query.executeQuery()) {
      while (rows.next()) {
        if (columnName.equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }
}
