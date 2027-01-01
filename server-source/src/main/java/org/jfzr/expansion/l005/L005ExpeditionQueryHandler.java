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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import org.jfzr.data.Database;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.RaidInstanceService;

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
  private static final int MAX_CLEAR_STAGE_ROWS = 100;
  private static final int MAX_CLEAR_PLAYER_ROWS = 100;

  public static final String STAGE_HASH_PREFIX = "stage_hash:";
  public static final Map<Integer, String> KNOWN_STAGE_IDS = Map.of(
      9401, "GuildExpedition_Stage01",
      9402, "GuildExpedition_Stage02",
      9403, "GuildExpedition_Stage03",
      9404, "GuildExpedition_Stage04",
      9405, "GuildExpedition_Stage05");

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

  public static String formatStageId(int stageHash) {
    return formatStageId(stageHash, null);
  }

  public static String formatStageId(int stageHash, Map<Integer, String> customStageIds) {
    if (customStageIds != null) {
      String custom = customStageIds.get(stageHash);
      if (custom != null && !custom.isBlank()) {
        return custom;
      }
    }
    String known = KNOWN_STAGE_IDS.get(stageHash);
    if (known != null) {
      return known;
    }
    return STAGE_HASH_PREFIX + Integer.toUnsignedString(stageHash);
  }

  public static ClearInfoSnapshot queryClearInfo(
      Database database, long characterId, boolean guildScope) {
    return queryClearInfo(database, characterId, guildScope, null);
  }

  public static ClearInfoSnapshot queryClearInfo(
      Database database, long characterId, boolean guildScope, String weekKey) {
    if (characterId <= 0L) {
      return new ClearInfoSnapshot(0L, List.of(), List.of(), 0L, guildScope);
    }
    try (Connection conn = database.open()) {
      if (!hasExpeditionTables(conn)) {
        return new ClearInfoSnapshot(0L, List.of(), List.of(), 0L, guildScope);
      }
      boolean hasWeekKey = hasColumn(conn, "guild_expedition_run", "week_key");
      String safeWeek = resolveWeekKey(weekKey);
      if (guildScope) {
        int guildId = resolveActiveGuildId(conn, characterId);
        if (guildId <= 0) {
          return new ClearInfoSnapshot(0L, List.of(), List.of(), 0L, true);
        }
        return loadGuildClearInfo(conn, guildId, safeWeek, hasWeekKey);
      }
      if (isCharacterSoftDeleted(conn, characterId)) {
        return new ClearInfoSnapshot(0L, List.of(), List.of(), 0L, false);
      }
      return loadPersonalClearInfo(conn, characterId, safeWeek, hasWeekKey);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read expedition clear info", failure);
    }
  }

  public static TopRankSnapshot queryTopRankList(Database database) {
    return queryTopRankList(database, null);
  }

  public static TopRankSnapshot queryTopRankList(Database database, String weekKey) {
    try (Connection conn = database.open()) {
      if (!hasExpeditionTables(conn)) {
        return new TopRankSnapshot(0L, List.of(), 0L);
      }
      boolean hasWeekKey = hasColumn(conn, "guild_expedition_run", "week_key");
      String safeWeek = resolveWeekKey(weekKey);
      boolean hasGuild = hasTable(conn, "game_guild") && hasColumn(conn, "game_guild", "guild_id");
      boolean hasLevel = hasGuild && hasColumn(conn, "game_guild", "level");
      boolean hasNovice = hasGuild && hasColumn(conn, "game_guild", "novice");
      boolean hasMaster = hasGuild && hasColumn(conn, "game_guild", "master_character_id");
      boolean hasChar = hasTable(conn, "game_character");
      boolean hasCharName = hasMaster && hasChar && hasColumn(conn, "game_character", "name");
      boolean hasCharDeleteAt = hasCharName && hasColumn(conn, "game_character", "delete_at");
      return loadTopRanks(
          conn, safeWeek, hasWeekKey, hasGuild, hasLevel, hasNovice, hasMaster,
          hasCharName, hasCharDeleteAt);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read expedition top rank list", failure);
    }
  }

  private static ClearInfoSnapshot loadGuildClearInfo(
      Connection conn, int guildId, String weekKey, boolean hasWeekKey) throws SQLException {
    String andWeek = hasWeekKey ? " AND r.week_key = ?" : "";
    String stageSql = "SELECT DISTINCT r.stage_hash, "
        + "CASE WHEN r.completed_at > 0 THEN r.completed_at ELSE r.started_at END "
        + "FROM guild_expedition_run r "
        + "WHERE r.guild_id = ? AND r.settled = 1 AND r.state = 'CLEARED'" + andWeek
        + " ORDER BY r.stage_hash ASC LIMIT ?";
    TreeSet<String> stageIds = new TreeSet<>();
    long latestMs = 0L;
    try (PreparedStatement ps = conn.prepareStatement(stageSql)) {
      int idx = 1;
      ps.setInt(idx++, guildId);
      if (hasWeekKey) {
        ps.setString(idx++, weekKey);
      }
      ps.setInt(idx, MAX_CLEAR_STAGE_ROWS);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          stageIds.add(formatStageId(rs.getInt(1)));
          latestMs = Math.max(latestMs, rs.getLong(2));
        }
      }
    }
    List<ClearPlayerRow> players = loadGuildClearPlayers(conn, guildId, weekKey, hasWeekKey);
    return new ClearInfoSnapshot(
        0L, List.copyOf(stageIds), players, SoloGuildProgress.toAppleMicros(latestMs), true);
  }

  private static List<ClearPlayerRow> loadGuildClearPlayers(
      Connection conn, int guildId, String weekKey, boolean hasWeekKey) throws SQLException {
    boolean hasDeleteAt = hasTable(conn, "game_character")
        && hasColumn(conn, "game_character", "delete_at");
    String joinChar = hasDeleteAt
        ? "LEFT JOIN game_character ch ON ch.id = c.character_id " : "";
    String activeChar = hasDeleteAt
        ? "AND (ch.id IS NULL OR ch.delete_at IS NULL OR trim(ch.delete_at) = '') " : "";
    String andWeek = hasWeekKey ? "AND r.week_key = ? " : "";
    String sql = "SELECT c.character_id, MAX(c.player_name), "
        + "COALESCE(SUM(c.clear_points), 0) AS pts, COALESCE(SUM(c.damage_dealt), 0) AS dmg "
        + "FROM guild_expedition_run r "
        + "INNER JOIN guild_expedition_contrib c ON c.run_id = r.run_id "
        + joinChar
        + "WHERE r.guild_id = ? AND r.settled = 1 AND r.state = 'CLEARED' "
        + andWeek + activeChar
        + "GROUP BY c.character_id ORDER BY pts DESC, dmg DESC, c.character_id ASC LIMIT ?";
    return readClearPlayerRows(conn, sql, guildId, hasWeekKey ? weekKey : null, MAX_CLEAR_PLAYER_ROWS);
  }

  private static ClearInfoSnapshot loadPersonalClearInfo(
      Connection conn, long characterId, String weekKey, boolean hasWeekKey) throws SQLException {
    String andWeek = hasWeekKey ? " AND r.week_key = ?" : "";
    String stageSql = "SELECT DISTINCT r.stage_hash, "
        + "CASE WHEN r.completed_at > 0 THEN r.completed_at ELSE r.started_at END "
        + "FROM guild_expedition_run r "
        + "INNER JOIN guild_expedition_contrib c ON c.run_id = r.run_id "
        + "WHERE c.character_id = ? AND r.settled = 1 AND r.state = 'CLEARED'" + andWeek
        + " ORDER BY r.stage_hash ASC LIMIT ?";
    TreeSet<String> stageIds = new TreeSet<>();
    long latestMs = 0L;
    try (PreparedStatement ps = conn.prepareStatement(stageSql)) {
      int idx = 1;
      ps.setLong(idx++, characterId);
      if (hasWeekKey) {
        ps.setString(idx++, weekKey);
      }
      ps.setInt(idx, MAX_CLEAR_STAGE_ROWS);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          stageIds.add(formatStageId(rs.getInt(1)));
          latestMs = Math.max(latestMs, rs.getLong(2));
        }
      }
    }
    String playerSql = "SELECT c.character_id, MAX(c.player_name), "
        + "COALESCE(SUM(c.clear_points), 0) AS pts, COALESCE(SUM(c.damage_dealt), 0) AS dmg "
        + "FROM guild_expedition_run r "
        + "INNER JOIN guild_expedition_contrib c ON c.run_id = r.run_id "
        + "WHERE c.character_id = ? AND r.settled = 1 AND r.state = 'CLEARED'" + andWeek
        + " GROUP BY c.character_id LIMIT ?";
    List<ClearPlayerRow> players =
        readClearPlayerRows(conn, playerSql, characterId, hasWeekKey ? weekKey : null, 1);
    return new ClearInfoSnapshot(
        0L, List.copyOf(stageIds), players, SoloGuildProgress.toAppleMicros(latestMs), false);
  }

  private static List<ClearPlayerRow> readClearPlayerRows(
      Connection conn, String sql, long filterId, String weekKey, int limit) throws SQLException {
    List<ClearPlayerRow> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = 1;
      ps.setLong(idx++, filterId);
      if (weekKey != null) {
        ps.setString(idx++, weekKey);
      }
      ps.setInt(idx, limit);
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
      Connection conn, String weekKey, boolean hasWeekKey, boolean hasGuild, boolean hasLevel,
      boolean hasNovice, boolean hasMaster, boolean hasCharName, boolean hasCharDeleteAt)
      throws SQLException {
    String sql = buildTopRankSql(
        hasWeekKey, hasGuild, hasLevel, hasNovice, hasMaster, hasCharName, hasCharDeleteAt);
    List<RankRow> rows = new ArrayList<>(MAX_TOP_RANK_ROWS);
    long latestMs = 0L;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = 1;
      if (hasWeekKey) {
        ps.setString(idx++, weekKey);
        ps.setString(idx++, weekKey);
      }
      ps.setInt(idx, MAX_TOP_RANK_ROWS);
      try (ResultSet rs = ps.executeQuery()) {
        long rank = 1L;
        while (rs.next()) {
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
    }
    return new TopRankSnapshot(0L, List.copyOf(rows), SoloGuildProgress.toAppleMicros(latestMs));
  }

  static String buildTopRankSql(
      boolean hasWeekKey, boolean hasGuild, boolean hasLevel, boolean hasNovice,
      boolean hasMaster, boolean hasCharName, boolean hasCharDeleteAt) {
    return L005ExpeditionRankSql.buildTopRankSql(
        hasWeekKey, hasGuild, hasLevel, hasNovice, hasMaster, hasCharName, hasCharDeleteAt);
  }

  private static String resolveWeekKey(String weekKey) {
    if (weekKey != null && !weekKey.isBlank()) {
      return weekKey;
    }
    return RaidInstanceService.weekKey(Instant.now());
  }

  private static boolean isCharacterSoftDeleted(Connection conn, long characterId)
      throws SQLException {
    if (!hasTable(conn, "game_character") || !hasColumn(conn, "game_character", "delete_at")) {
      return false;
    }
    String sql = "SELECT 1 FROM game_character WHERE id = ? "
        + "AND delete_at IS NOT NULL AND trim(delete_at) != '' LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static int resolveActiveGuildId(Connection conn, long characterId) throws SQLException {
    if (!hasTable(conn, "guild_member")) {
      return 0;
    }
    boolean hasGuild = hasTable(conn, "game_guild");
    boolean hasDeleteAt = hasTable(conn, "game_character")
        && hasColumn(conn, "game_character", "delete_at");
    String joinGuild = hasGuild ? "INNER JOIN game_guild g ON g.id = m.guild_id " : "";
    String joinChar = hasDeleteAt ? "LEFT JOIN game_character ch ON ch.id = m.character_id " : "";
    String activeChar = hasDeleteAt
        ? "AND (ch.id IS NULL OR ch.delete_at IS NULL OR trim(ch.delete_at) = '') " : "";
    String sql = "SELECT m.guild_id FROM guild_member m "
        + joinGuild + joinChar
        + "WHERE m.character_id = ? " + activeChar + "LIMIT 1";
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
