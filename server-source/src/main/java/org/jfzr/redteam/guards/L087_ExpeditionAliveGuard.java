// 【模块职责】提供公会远征与公会领奖入口的活体角色防线胶囊，阻断 72 小时软删除宽限期角色参与分摊与越权领奖。
// 【上游入口与下游输出】供 GuildExpeditionService 6 处成员/贡献查询及 L087 回归测试调用；仅依赖 JDBC Connection，零修改存量表结构。
// 【线程模型与不变量】无状态纯静态工具类，所有查询只读不写库；存在 game_character.delete_at 时严格对齐 GuildDao.alivePredicate 语义，缺失时安全降级。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改存活谓词或 SQL 片段后必须运行 L087_ExpeditionSoftDeleteDilutionTest 与 server-source/test.py --skip-probes。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.pvp.GuildExpeditionService.MemberShare;

public final class L087_ExpeditionAliveGuard {
  private static final Pattern SAFE_ALIAS = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");
  private static final String DEFAULT_MEMBER_ALIAS = "guild_member";

  private L087_ExpeditionAliveGuard() {}

  public static String aliveCharacterJoinClause(Connection conn, String memberAlias)
      throws SQLException {
    if (conn == null) {
      throw new IllegalArgumentException("Connection must not be null");
    }
    String alias = sanitizeAlias(memberAlias);
    if (!hasAliveCharacterSchema(conn)) {
      return "";
    }
    return " INNER JOIN game_character gc ON gc.id = "
        + alias
        + ".character_id AND (gc.delete_at IS NULL OR trim(gc.delete_at) = '') ";
  }

  public static boolean isAliveGuildMember(Connection conn, int guildId, int characterId)
      throws SQLException {
    if (conn == null || guildId <= 0 || characterId <= 0) {
      return false;
    }
    if (!hasTable(conn, "guild_member")) {
      return false;
    }
    String sql = "SELECT 1 FROM guild_member gm"
        + aliveCharacterJoinClause(conn, "gm")
        + " WHERE gm.character_id=? AND gm.guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  public static void requireAliveMemberOrThrow(Connection conn, int guildId, int characterId)
      throws SQLException {
    if (conn == null || !hasTable(conn, "guild_member")) {
      throw new BusinessRejectionException("Guild membership table unavailable");
    }
    if (!isAliveGuildMember(conn, guildId, characterId)) {
      throw new BusinessRejectionException(
          "Character " + characterId + " is not an active member of guild " + guildId);
    }
  }

  public static List<MemberShare> loadAliveRawContributions(
      Connection conn, long runId, int guildId, int stageHash, String weekKey)
      throws SQLException {
    if (conn == null || !hasTable(conn, "guild_member")) {
      throw new BusinessRejectionException("Guild membership table unavailable");
    }
    List<MemberShare> list = new ArrayList<>();
    String sql = "SELECT c.character_id, c.player_name, c.damage_dealt "
        + "FROM guild_expedition_contrib c "
        + "INNER JOIN guild_member gm ON gm.character_id = c.character_id AND gm.guild_id = ? "
        + aliveCharacterJoinClause(conn, "gm")
        + "WHERE c.run_id=? AND c.damage_dealt>0 "
        + "AND NOT EXISTS (SELECT 1 FROM guild_expedition_claim_lock l "
        + "WHERE l.character_id = c.character_id AND l.stage_hash = ? AND l.week_key = ?) "
        + "ORDER BY c.character_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setLong(2, runId);
      ps.setInt(3, stageHash);
      ps.setString(4, weekKey);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          list.add(new MemberShare(rs.getInt(1), rs.getString(2), rs.getLong(3), 0L));
        }
      }
    }
    return list;
  }

  private static boolean hasAliveCharacterSchema(Connection conn) throws SQLException {
    return hasTable(conn, "game_character") && hasColumn(conn, "game_character", "delete_at");
  }

  private static boolean hasTable(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasColumn(Connection conn, String tableName, String columnName)
      throws SQLException {
    String safeTable = sanitizeAlias(tableName);
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + safeTable + ")")) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  private static String sanitizeAlias(String memberAlias) {
    if (memberAlias == null || memberAlias.isBlank()) {
      return DEFAULT_MEMBER_ALIAS;
    }
    String trimmed = memberAlias.trim();
    if (!SAFE_ALIAS.matcher(trimmed).matches()) {
      throw new IllegalArgumentException("Invalid SQL table alias: " + memberAlias);
    }
    return trimmed;
  }
}
