// 【模块职责】处理公会远征通关查询 0x7C2A 与全服远征总榜查询 0xD84B 的只读查库与组包。
// 【上游入口与下游输出】L005ExpeditionRouter 委派请求包，本类只读查询远征表并输出 0xC2CC / 0xC6F4。
// 【线程模型与不变量】纯只读 SQLite 查询，严禁建表或写入 p12_guild_competition；严格校验 3 字节包尾与 guildScope。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动 SQL 过滤或字段语义后运行 L005ExpeditionQueryAndPushTest 与两项既有远征回归。
package org.jfzr.expansion.l005;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.TreeSet;
import org.jfzr.data.Database;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.Packet;

public final class L005ExpeditionQueryHandler {
  public static final int OP_CLEAR_INFO_REQ = 0x7C2A;
  public static final int OP_CLEAR_INFO_RES = 0xC2CC;
  /** opcodes.csv 中 hash16(md5(fullname)) 静态推导别名；原生结构表 native_structured_schema.xml 以 0xC2CC 为准。 */
  public static final int OP_CLEAR_INFO_RES_CATALOG_ALIAS = 0xFD95;

  public static final int OP_TOP_RANK_LIST_REQ = 0xD84B;
  public static final int OP_TOP_RANK_LIST_RES = 0xC6F4;
  /** opcodes.csv 中 hash16(md5(fullname)) 静态推导别名；原生结构表 native_structured_schema.xml 以 0xC6F4 为准。 */
  public static final int OP_TOP_RANK_LIST_RES_CATALOG_ALIAS = 0x3987;

  private static final int MAX_TOP_RANK_ROWS = 20;

  private L005ExpeditionQueryHandler() {}

  public record ClearPlayerRow(
      long characterId, String playerName, long clearPoint, long damageDealt) {}

  public record ClearInfoSnapshot(
      long result,
      List<String> clearStageIds,
      List<ClearPlayerRow> clearPlayers,
      long updateTimeMicros,
      boolean guildClearInfo) {}

  public record RankRow(
      long rankNumber,
      long oidGuild,
      String guildId,
      long guildLevel,
      long masterOid,
      String masterPlayerId,
      long joinMemberCount,
      long clearPoint,
      long clearTimeSec) {}

  public record TopRankSnapshot(
      long result, List<RankRow> topRankList, long lastUpdatedTimeMicros) {}

  public static Packet handle(Database database, long characterId, Packet packet) {
    Objects.requireNonNull(database, "database");
    Objects.requireNonNull(packet, "packet");
    if (packet.opcode() == OP_CLEAR_INFO_REQ) {
      return handleClearInfo(database, characterId, packet);
    }
    if (packet.opcode() == OP_TOP_RANK_LIST_REQ) {
      return handleTopRankList(database, packet);
    }
    throw new IllegalArgumentException(
        "Unsupported L005 expedition query opcode: 0x" + Integer.toHexString(packet.opcode()));
  }

  public static Packet handleClearInfo(Database database, long characterId, Packet packet) {
    int guildScope = decodeClearInfoScope(packet);
    ClearInfoSnapshot snapshot = queryClearInfo(database, characterId, guildScope == 1);
    return L005ExpeditionWireCodec.encodeClearInfo(snapshot);
  }

  public static Packet handleTopRankList(Database database, Packet packet) {
    if (packet == null || packet.opcode() != OP_TOP_RANK_LIST_REQ) {
      throw new IllegalArgumentException("Expected 0xD84B RequestGuildExpeditionTopRankList");
    }
    NativeRequestEnvelope.payload(packet, 0, 0);
    TopRankSnapshot snapshot = queryTopRankList(database);
    return L005ExpeditionWireCodec.encodeTopRankList(snapshot);
  }

  public static int decodeClearInfoScope(Packet packet) {
    if (packet == null || packet.opcode() != OP_CLEAR_INFO_REQ) {
      throw new IllegalArgumentException("Expected 0x7C2A RequestGuildExpeditionClearInfo");
    }
    byte[] payload = NativeRequestEnvelope.payload(packet, 1, 1);
    int guildScope = payload[0] & 0xFF;
    if (guildScope != 0 && guildScope != 1) {
      throw new IllegalArgumentException("Invalid expedition guildScope: " + guildScope);
    }
    return guildScope;
  }

  public static ClearInfoSnapshot decodeClearInfo(byte[] body) {
    return L005ExpeditionWireCodec.decodeClearInfo(body);
  }

  public static TopRankSnapshot decodeTopRankList(byte[] body) {
    return L005ExpeditionWireCodec.decodeTopRankList(body);
  }

  public static ClearInfoSnapshot queryClearInfo(
      Database database, long characterId, boolean guildScope) {
    if (characterId <= 0L) {
      return new ClearInfoSnapshot(0L, List.of(), List.of(), 0L, guildScope);
    }
    try (Connection conn = database.open()) {
      if (!hasExpeditionTables(conn)) {
        return new ClearInfoSnapshot(0L, List.of(), List.of(), 0L, guildScope);
      }
      if (guildScope) {
        int guildId = resolveActiveGuildId(conn, characterId);
        if (guildId <= 0) {
          return new ClearInfoSnapshot(0L, List.of(), List.of(), 0L, true);
        }
        return loadGuildClearInfo(conn, guildId);
      }
      return loadPersonalClearInfo(conn, characterId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read expedition clear info", failure);
    }
  }

  public static TopRankSnapshot queryTopRankList(Database database) {
    try (Connection conn = database.open()) {
      if (!hasExpeditionTables(conn)) {
        return new TopRankSnapshot(0L, List.of(), 0L);
      }
      boolean hasGuild = hasTable(conn, "game_guild") && hasColumn(conn, "game_guild", "guild_id");
      boolean hasNovice = hasGuild && hasColumn(conn, "game_guild", "novice");
      boolean hasMaster = hasGuild && hasColumn(conn, "game_guild", "master_character_id");
      boolean hasCharName = hasMaster
          && hasTable(conn, "game_character")
          && hasColumn(conn, "game_character", "name");
      return loadTopRanks(conn, hasGuild, hasNovice, hasMaster, hasCharName);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read expedition top rank list", failure);
    }
  }

  private static ClearInfoSnapshot loadGuildClearInfo(Connection conn, int guildId)
      throws SQLException {
    String stageSql = "SELECT DISTINCT r.stage_hash, "
        + "CASE WHEN r.completed_at > 0 THEN r.completed_at ELSE r.started_at END "
        + "FROM guild_expedition_run r "
        + "WHERE r.guild_id = ? AND r.settled = 1 AND r.state = 'CLEARED'";
    TreeSet<String> stageIds = new TreeSet<>();
    long latestMs = 0L;
    try (PreparedStatement ps = conn.prepareStatement(stageSql)) {
      ps.setInt(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          stageIds.add(Integer.toString(rs.getInt(1)));
          latestMs = Math.max(latestMs, rs.getLong(2));
        }
      }
    }
    List<ClearPlayerRow> players = loadGuildClearPlayers(conn, guildId);
    return new ClearInfoSnapshot(
        0L, List.copyOf(stageIds), players, SoloGuildProgress.toAppleMicros(latestMs), true);
  }

  private static List<ClearPlayerRow> loadGuildClearPlayers(Connection conn, int guildId)
      throws SQLException {
    String sql = "SELECT c.character_id, MAX(c.player_name), "
        + "COALESCE(SUM(c.clear_points), 0) AS pts, COALESCE(SUM(c.damage_dealt), 0) AS dmg "
        + "FROM guild_expedition_run r "
        + "INNER JOIN guild_expedition_contrib c ON c.run_id = r.run_id "
        + "WHERE r.guild_id = ? AND r.settled = 1 AND r.state = 'CLEARED' "
        + "GROUP BY c.character_id ORDER BY pts DESC, dmg DESC, c.character_id ASC";
    return readClearPlayerRows(conn, sql, guildId);
  }

  private static ClearInfoSnapshot loadPersonalClearInfo(Connection conn, long characterId)
      throws SQLException {
    String stageSql = "SELECT DISTINCT r.stage_hash, "
        + "CASE WHEN r.completed_at > 0 THEN r.completed_at ELSE r.started_at END "
        + "FROM guild_expedition_run r "
        + "INNER JOIN guild_expedition_contrib c ON c.run_id = r.run_id "
        + "WHERE c.character_id = ? AND r.settled = 1 AND r.state = 'CLEARED'";
    TreeSet<String> stageIds = new TreeSet<>();
    long latestMs = 0L;
    try (PreparedStatement ps = conn.prepareStatement(stageSql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          stageIds.add(Integer.toString(rs.getInt(1)));
          latestMs = Math.max(latestMs, rs.getLong(2));
        }
      }
    }
    String playerSql = "SELECT c.character_id, MAX(c.player_name), "
        + "COALESCE(SUM(c.clear_points), 0) AS pts, COALESCE(SUM(c.damage_dealt), 0) AS dmg "
        + "FROM guild_expedition_run r "
        + "INNER JOIN guild_expedition_contrib c ON c.run_id = r.run_id "
        + "WHERE c.character_id = ? AND r.settled = 1 AND r.state = 'CLEARED' "
        + "GROUP BY c.character_id";
    List<ClearPlayerRow> players = readClearPlayerRows(conn, playerSql, characterId);
    return new ClearInfoSnapshot(
        0L, List.copyOf(stageIds), players, SoloGuildProgress.toAppleMicros(latestMs), false);
  }

  private static List<ClearPlayerRow> readClearPlayerRows(
      Connection conn, String sql, long filterId) throws SQLException {
    List<ClearPlayerRow> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, filterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String name = rs.getString(2);
          rows.add(new ClearPlayerRow(
              rs.getLong(1), name == null ? "" : name, rs.getLong(3), rs.getLong(4)));
        }
      }
    }
    return List.copyOf(rows);
  }

  private static TopRankSnapshot loadTopRanks(
      Connection conn, boolean hasGuild, boolean hasNovice, boolean hasMaster, boolean hasCharName)
      throws SQLException {
    String sql = buildTopRankSql(hasGuild, hasNovice, hasMaster, hasCharName);
    List<RankRow> rows = new ArrayList<>();
    long latestMs = 0L;
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      long rank = 1L;
      while (rs.next() && rows.size() < MAX_TOP_RANK_ROWS) {
        String gName = rs.getString(2);
        String mName = rs.getString(5);
        rows.add(new RankRow(
            rank++,
            rs.getLong(1),
            gName == null ? "" : gName,
            rs.getLong(3),
            rs.getLong(4),
            mName == null ? "" : mName,
            rs.getLong(6),
            rs.getLong(7),
            rs.getLong(8)));
        latestMs = Math.max(latestMs, rs.getLong(9));
      }
    }
    return new TopRankSnapshot(0L, List.copyOf(rows), SoloGuildProgress.toAppleMicros(latestMs));
  }

  private static String buildTopRankSql(
      boolean hasGuild, boolean hasNovice, boolean hasMaster, boolean hasCharName) {
    String guildNameExpr = hasGuild ? "COALESCE(g.guild_id, agg.guild_name)" : "agg.guild_name";
    String guildLevelExpr = hasGuild ? "COALESCE(g.level, 0)" : "0";
    String masterOidExpr = hasMaster ? "COALESCE(g.master_character_id, 0)" : "0";
    String masterNameExpr = hasCharName ? "COALESCE(ch.name, '')" : "''";
    // INNER JOIN game_guild 自动排除已解散公会的历史远征残留行。
    String joinGuild = hasGuild ? "INNER JOIN game_guild g ON g.id = agg.guild_id " : "";
    String joinChar = hasCharName ? "LEFT JOIN game_character ch ON ch.id = g.master_character_id " : "";
    String whereActive = hasNovice ? "WHERE g.novice = 0 " : "";
    return "SELECT agg.guild_id, " + guildNameExpr + ", " + guildLevelExpr + ", "
        + masterOidExpr + ", " + masterNameExpr + ", "
        + "agg.join_members, agg.total_points, agg.total_clear_sec, agg.latest_ts "
        + "FROM ("
        + "  SELECT r.guild_id, MAX(r.guild_name) AS guild_name, "
        + "    (SELECT COUNT(DISTINCT c2.character_id) FROM guild_expedition_run r2 "
        + "      INNER JOIN guild_expedition_contrib c2 ON c2.run_id = r2.run_id "
        + "      WHERE r2.guild_id = r.guild_id AND r2.settled = 1 AND r2.state = 'CLEARED') AS join_members, "
        + "    COALESCE(SUM(c.run_points), 0) AS total_points, "
        + "    COALESCE(SUM(r.clear_time_sec), 0) AS total_clear_sec, "
        + "    MAX(CASE WHEN r.completed_at > 0 THEN r.completed_at ELSE r.started_at END) AS latest_ts "
        + "  FROM guild_expedition_run r "
        + "  LEFT JOIN (SELECT run_id, COALESCE(SUM(clear_points), 0) AS run_points "
        + "    FROM guild_expedition_contrib GROUP BY run_id) c ON c.run_id = r.run_id "
        + "  WHERE r.settled = 1 AND r.state = 'CLEARED' "
        + "  GROUP BY r.guild_id"
        + ") agg "
        + joinGuild + joinChar + whereActive
        + "ORDER BY agg.total_points DESC, "
        + "CASE WHEN agg.total_clear_sec > 0 THEN agg.total_clear_sec ELSE 2147483647 END ASC, "
        + "agg.guild_id ASC";
  }

  private static int resolveActiveGuildId(Connection conn, long characterId) throws SQLException {
    if (!hasTable(conn, "guild_member")) {
      return 0;
    }
    String sql = hasTable(conn, "game_guild")
        ? "SELECT m.guild_id FROM guild_member m INNER JOIN game_guild g ON g.id = m.guild_id "
            + "WHERE m.character_id = ? LIMIT 1"
        : "SELECT guild_id FROM guild_member WHERE character_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static boolean hasExpeditionTables(Connection conn) throws SQLException {
    return hasTable(conn, "guild_expedition_run") && hasTable(conn, "guild_expedition_contrib");
  }

  static boolean hasTable(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static boolean hasColumn(Connection conn, String tableName, String columnName)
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
