// 【模块职责】封装 L020 公会推帧所需的纯只读 SQLite 成员与进度查询。
// 【上游入口与下游输出】L020GuildPushModule 调用，仅只读查询 game_guild、guild_member、p3_guild_xp 与 sqlite_schema。
// 【线程模型与不变量】无状态纯只读查询；p3_guild_xp 缺表时安全降级为 xp=0，不执行任何 DDL/DML 写操作。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更查询语句后运行 L020GuildIsolationPushTest 验证缺表与隔离断言。

package org.jfzr.expansion.l020;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Set;
import org.jfzr.data.Database;

final class L020GuildReadQueries {
  private L020GuildReadQueries() {}

  static boolean isCurrentMember(Database database, long characterId, long guildOid) {
    if (characterId <= 0L || guildOid <= 0L) {
      return false;
    }
    String sql =
        "SELECT 1 FROM guild_member m JOIN game_guild g ON g.id = m.guild_id"
            + " WHERE m.character_id = ? AND m.guild_id = ? LIMIT 1";
    try (Connection connection = database.open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, characterId);
      statement.setLong(2, guildOid);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read-only guild membership check failed", failure);
    }
  }

  static Set<Long> readCurrentMemberIds(Database database, long guildOid) {
    String sql =
        "SELECT m.character_id FROM guild_member m JOIN game_guild g ON g.id = m.guild_id"
            + " WHERE m.guild_id = ?";
    Set<Long> memberIds = new HashSet<>();
    try (Connection connection = database.open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, guildOid);
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          memberIds.add(rows.getLong(1));
        }
      }
      return memberIds;
    } catch (SQLException failure) {
      throw new IllegalStateException("Read-only guild member scan failed", failure);
    }
  }

  static L020GuildPushModule.GuildProgressSnapshot readGuildProgress(
      Database database, long guildOid) {
    try (Connection connection = database.open()) {
      String sql =
          hasTable(connection, "p3_guild_xp")
              ? "SELECT g.level, COALESCE(x.xp, 0) FROM game_guild g"
                  + " LEFT JOIN p3_guild_xp x ON x.gid = g.id WHERE g.id = ?"
              : "SELECT level, 0 FROM game_guild WHERE id = ?";
      try (PreparedStatement statement = connection.prepareStatement(sql)) {
        statement.setLong(1, guildOid);
        try (ResultSet rows = statement.executeQuery()) {
          if (!rows.next()) {
            return null;
          }
          return new L020GuildPushModule.GuildProgressSnapshot(rows.getInt(1), rows.getInt(2));
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read-only guild progress query failed", failure);
    }
  }

  private static boolean hasTable(Connection connection, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_schema WHERE type = 'table' AND name = ? LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, tableName);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }
}
