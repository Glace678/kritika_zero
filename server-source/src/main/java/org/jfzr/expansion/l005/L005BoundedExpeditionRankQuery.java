// 【模块职责】提供远征排行榜有界只读 SQL 查询与 stageHash 白名单风控，拦截全表扫描、幽灵公会残留与堆内存溢出。
// 【上游入口与下游输出】供 GuildExpeditionService 的 0x2773/0x6E65/0xD65A 委派调用；仅只读查询 SQLite 并输出排行行或回包字段。
// 【线程模型与不变量】所有查询严格只读绝不建表或改表；强制 INNER JOIN game_guild、settled=1、week_key 与硬上限 LIMIT。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整白名单、LIMIT 或排序后运行 L005ExpeditionAntiFarmTest 与 GuildExpeditionQueryRegression。
package org.jfzr.expansion.l005;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.pvp.RaidInstanceService;

public final class L005BoundedExpeditionRankQuery {
  public static final int DEFAULT_GLOBAL_RANK_LIMIT = 100;
  public static final int DEFAULT_STAGE_RANK_LIMIT = 20;
  public static final int MAX_HARD_LIMIT = 100;
  public static final int RESULT_OK = GuildExpeditionService.RESULT_OK;
  public static final int RESULT_INVALID_STAGE_HASH = GuildExpeditionService.RESULT_INVALID_STATE;
  private static final int NATIVE_TRAILER_BYTES = 3;
  private static final int MAX_NATIVE_PAYLOAD_BYTES = 65526;

  public static final Set<Integer> DEFAULT_ALLOWED_STAGE_HASHES =
      Set.of(9401, 9402, 9403, 9404, 9405);

  private L005BoundedExpeditionRankQuery() {}

  public record GuildRankRow(
      long rankNumber,
      long oidGuild,
      String guildId,
      long guildLevel,
      long masterOid,
      String masterPlayerId,
      long joinMemberCount,
      long clearPoint,
      long clearTimeSec,
      long updatedAtMs) {}

  public record StageRankQueryResult(
      int resultCode,
      int stageHash,
      List<GuildRankRow> rows,
      String reason) {
    public boolean ok() {
      return resultCode == RESULT_OK;
    }
  }

  public static boolean isValidStageHash(int stageHash) {
    return isValidStageHash(stageHash, null);
  }

  public static boolean isValidStageHash(int stageHash, Set<Integer> allowedStageHashes) {
    if (stageHash == 0) {
      return false;
    }
    if (allowedStageHashes == null || allowedStageHashes.isEmpty()) {
      return true;
    }
    return allowedStageHashes.contains(stageHash);
  }

  public static int clampLimit(int requestedLimit, int maxAllowed) {
    int cap = Math.min(Math.max(1, maxAllowed), MAX_HARD_LIMIT);
    if (requestedLimit <= 0) {
      return cap;
    }
    return Math.min(requestedLimit, cap);
  }

  public static byte[] normalizeNativePayload(Packet packet) {
    if (packet == null) {
      return null;
    }
    byte[] body = packet.body();
    if (body == null
        || body.length < NATIVE_TRAILER_BYTES
        || body.length == 4
        || body.length > MAX_NATIVE_PAYLOAD_BYTES + NATIVE_TRAILER_BYTES) {
      return body;
    }
    try {
      return NativeRequestEnvelope.payload(packet, 0, MAX_NATIVE_PAYLOAD_BYTES);
    } catch (IllegalArgumentException trailerlessOrMalformed) {
      return body;
    }
  }

  public static int readStageHash(Packet packet) {
    byte[] body = normalizeNativePayload(packet);
    if (body == null || body.length != 4) {
      return 0;
    }
    return readIntLe(body);
  }

  public static List<GuildRankRow> queryGlobalRankBoard(
      Connection conn, String weekKey, int requestedLimit) throws SQLException {
    if (conn == null || !hasRankTables(conn)) {
      return List.of();
    }
    String safeWeek = resolveWeekKey(weekKey);
    int limit = clampLimit(requestedLimit, DEFAULT_GLOBAL_RANK_LIMIT);
    boolean hasCharName = hasTable(conn, "game_character")
        && hasColumn(conn, "game_character", "name");
    boolean hasNovice = hasColumn(conn, "game_guild", "novice");
    boolean hasLevel = hasColumn(conn, "game_guild", "level");
    String sql = L005ExpeditionRankSql.buildBoundedRankSql(hasCharName, false, hasNovice, hasLevel);
    return executeRankQuery(conn, sql, safeWeek, null, limit);
  }

  public static StageRankQueryResult queryStageTopBoard(
      Connection conn, int stageHash, String weekKey, int requestedLimit) throws SQLException {
    return queryStageTopBoard(conn, stageHash, weekKey, requestedLimit, null);
  }

  public static StageRankQueryResult queryStageTopBoard(
      Connection conn, int stageHash, String weekKey, int requestedLimit,
      Set<Integer> allowedStageHashes) throws SQLException {
    if (!isValidStageHash(stageHash, allowedStageHashes)) {
      return new StageRankQueryResult(
          RESULT_INVALID_STAGE_HASH, stageHash, List.of(), "StageHash not in configured whitelist");
    }
    if (conn == null || !hasRankTables(conn)) {
      return new StageRankQueryResult(RESULT_OK, stageHash, List.of(), "EMPTY");
    }
    String safeWeek = resolveWeekKey(weekKey);
    int limit = clampLimit(requestedLimit, DEFAULT_STAGE_RANK_LIMIT);
    boolean hasCharName = hasTable(conn, "game_character")
        && hasColumn(conn, "game_character", "name");
    boolean hasNovice = hasColumn(conn, "game_guild", "novice");
    boolean hasLevel = hasColumn(conn, "game_guild", "level");
    String sql = L005ExpeditionRankSql.buildBoundedRankSql(hasCharName, true, hasNovice, hasLevel);
    List<GuildRankRow> rows = executeRankQuery(conn, sql, safeWeek, stageHash, limit);
    return new StageRankQueryResult(RESULT_OK, stageHash, rows, "OK");
  }

  public static GuildRankRow queryMyRankInfo(
      Connection conn, int guildId, String weekKey, int boardLimit) throws SQLException {
    if (conn == null || guildId <= 0 || !hasRankTables(conn)) {
      return null;
    }
    int cap = clampLimit(boardLimit, DEFAULT_GLOBAL_RANK_LIMIT);
    List<GuildRankRow> board = queryGlobalRankBoard(conn, weekKey, cap);
    GuildRankRow found = findGuildRow(board, guildId);
    if (found != null || board.size() < cap) {
      return found;
    }
    return L005ExpeditionRankSql.querySingleGuildRank(conn, guildId, resolveWeekKey(weekKey));
  }

  public static void fillMyRankListOverrides(
      P12WaveStateDao dao, int characterId, Packet packet, String weekKey,
      Set<Integer> allowedStageHashes, Map<String, Object> overrides) {
    putZeroRankListOverrides(overrides);
    if (hasInvalidOptionalStageHash(packet, allowedStageHashes)) {
      overrides.put("Result", RESULT_INVALID_STAGE_HASH);
      return;
    }
    if (dao == null || characterId <= 0) {
      return;
    }
    try (Connection conn = dao.database().open()) {
      int myGuildId = resolveActiveCharacterGuildId(conn, characterId);
      if (myGuildId <= 0) {
        return;
      }
      List<GuildRankRow> topRows = queryGlobalRankBoard(conn, weekKey, DEFAULT_GLOBAL_RANK_LIMIT);
      GuildRankRow mine = findGuildRow(topRows, myGuildId);
      if (mine == null && topRows.size() == DEFAULT_GLOBAL_RANK_LIMIT) {
        mine = L005ExpeditionRankSql.querySingleGuildRank(conn, myGuildId, resolveWeekKey(weekKey));
      }
      if (mine == null) {
        return;
      }
      putRankScalars(overrides, mine);
      int cap = Math.min(topRows.size(), DEFAULT_STAGE_RANK_LIMIT);
      List<byte[]> items = new ArrayList<>(cap);
      for (int i = 0; i < cap; i++) {
        items.add(encodeRankInfo(topRows.get(i)));
      }
      overrides.put("MyRankList", ContainerPayload.arrayOf(items, GuildExpeditionService.RANK_INFO_TYPE16));
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read bounded expedition rank list", failure);
    }
  }

  public static void fillMyRankInfoOverrides(
      P12WaveStateDao dao, int characterId, Packet packet, String weekKey,
      Set<Integer> allowedStageHashes, Map<String, Object> overrides) {
    putZeroRankInfoOverrides(overrides);
    if (hasInvalidOptionalStageHash(packet, allowedStageHashes)) {
      overrides.put("Result", RESULT_INVALID_STAGE_HASH);
      return;
    }
    if (dao == null || characterId <= 0) {
      return;
    }
    try (Connection conn = dao.database().open()) {
      int myGuildId = resolveActiveCharacterGuildId(conn, characterId);
      if (myGuildId <= 0) {
        return;
      }
      GuildRankRow mine = queryMyRankInfo(conn, myGuildId, weekKey, DEFAULT_GLOBAL_RANK_LIMIT);
      if (mine == null) {
        return;
      }
      overrides.put("OidGuild", mine.oidGuild());
      overrides.put("RankNumber", mine.rankNumber());
      overrides.put("JoinMemberCount", mine.joinMemberCount());
      overrides.put("TotalPoint", mine.clearPoint());
      overrides.put("TotalClearSecond", mine.clearTimeSec());
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read bounded expedition rank info", failure);
    }
  }

  public static void fillStageTopRecordOverrides(
      P12WaveStateDao dao, Packet packet, String weekKey,
      Set<Integer> allowedStageHashes, Map<String, Object> overrides) {
    int stageHash = readStageHash(packet);
    overrides.put("StageHash", stageHash);
    overrides.put("TopRecordList", ContainerPayload.arrayOf(List.of(), GuildExpeditionService.RANK_INFO_TYPE16));
    overrides.put("UpdatedTime", 0L);
    if (!isValidStageHash(stageHash, allowedStageHashes)) {
      overrides.put("Result", RESULT_INVALID_STAGE_HASH);
      return;
    }
    if (dao == null) {
      return;
    }
    try (Connection conn = dao.database().open()) {
      StageRankQueryResult result = queryStageTopBoard(
          conn, stageHash, weekKey, DEFAULT_STAGE_RANK_LIMIT, allowedStageHashes);
      overrides.put("Result", result.resultCode());
      if (!result.ok() || result.rows().isEmpty()) {
        return;
      }
      List<byte[]> items = new ArrayList<>(result.rows().size());
      long latestMs = 0L;
      for (GuildRankRow row : result.rows()) {
        items.add(encodeRankInfo(row));
        if (row.updatedAtMs() > latestMs) {
          latestMs = row.updatedAtMs();
        }
      }
      overrides.put("TopRecordList", ContainerPayload.arrayOf(items, GuildExpeditionService.RANK_INFO_TYPE16));
      overrides.put("UpdatedTime", toAppleMicros(latestMs));
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read bounded stage top records", failure);
    }
  }

  public static String buildBoundedRankSql(boolean hasCharName, boolean filterStage) {
    return L005ExpeditionRankSql.buildBoundedRankSql(hasCharName, filterStage, true, true);
  }

  private static List<GuildRankRow> executeRankQuery(
      Connection conn, String sql, String weekKey, Integer stageHash, int limit)
      throws SQLException {
    List<GuildRankRow> rows = new ArrayList<>(limit);
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = 1;
      ps.setString(idx++, weekKey);
      if (stageHash != null) {
        ps.setInt(idx++, stageHash);
      }
      ps.setString(idx++, weekKey);
      if (stageHash != null) {
        ps.setInt(idx++, stageHash);
      }
      ps.setInt(idx, limit);
      try (ResultSet rs = ps.executeQuery()) {
        long rank = 1L;
        while (rs.next()) {
          rows.add(mapRankRow(rank++, rs));
        }
      }
    }
    return rows;
  }

  static GuildRankRow mapRankRow(long rank, ResultSet rs) throws SQLException {
    String guildName = rs.getString(2);
    String masterName = rs.getString(5);
    return new GuildRankRow(
        rank,
        rs.getLong(1),
        guildName == null ? "" : guildName,
        rs.getLong(3),
        rs.getLong(4),
        masterName == null ? "" : masterName,
        rs.getLong(6),
        rs.getLong(7),
        rs.getLong(8),
        rs.getLong(9));
  }

  private static boolean hasInvalidOptionalStageHash(
      Packet packet, Set<Integer> allowedStageHashes) {
    byte[] body = normalizeNativePayload(packet);
    if (body == null || body.length == 0) {
      return false;
    }
    if (body.length != 4) {
      return true;
    }
    return !isValidStageHash(readIntLe(body), allowedStageHashes);
  }

  private static int readIntLe(byte[] body) {
    return (body[0] & 0xFF)
        | ((body[1] & 0xFF) << 8)
        | ((body[2] & 0xFF) << 16)
        | ((body[3] & 0xFF) << 24);
  }

  private static int resolveActiveCharacterGuildId(Connection conn, int characterId)
      throws SQLException {
    if (characterId <= 0 || !hasTable(conn, "guild_member") || !hasTable(conn, "game_guild")) {
      return 0;
    }
    boolean hasDeleteAt = hasTable(conn, "game_character")
        && hasColumn(conn, "game_character", "delete_at");
    String sql = hasDeleteAt
        ? "SELECT g.id FROM guild_member m "
            + "INNER JOIN game_guild g ON g.id = m.guild_id "
            + "LEFT JOIN game_character ch ON ch.id = m.character_id "
            + "WHERE m.character_id = ? "
            + "AND (ch.id IS NULL OR ch.delete_at IS NULL OR trim(ch.delete_at) = '') LIMIT 1"
        : "SELECT g.id FROM guild_member m "
            + "INNER JOIN game_guild g ON g.id = m.guild_id "
            + "WHERE m.character_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static GuildRankRow findGuildRow(List<GuildRankRow> rows, int guildId) {
    for (GuildRankRow row : rows) {
      if (row.oidGuild() == guildId) {
        return row;
      }
    }
    return null;
  }

  private static boolean hasRankTables(Connection conn) throws SQLException {
    return hasTable(conn, "guild_expedition_run")
        && hasTable(conn, "guild_expedition_contrib")
        && hasTable(conn, "game_guild")
        && hasColumn(conn, "guild_expedition_run", "week_key");
  }

  private static String resolveWeekKey(String weekKey) {
    if (weekKey != null && !weekKey.isBlank()) {
      return weekKey;
    }
    return RaidInstanceService.weekKey(Instant.now());
  }

  private static void putZeroRankListOverrides(Map<String, Object> overrides) {
    overrides.put("Result", RESULT_OK);
    overrides.put("RankNumber", 0L);
    overrides.put("OidGuild", 0L);
    overrides.put("GuildId", "");
    overrides.put("GuildLevel", 0L);
    overrides.put("GuildMasterOidPlayer", 0L);
    overrides.put("GuildMasterPlayerId", "");
    overrides.put("JoinMemberCount", 0L);
    overrides.put("ClearPoint", 0L);
    overrides.put("ClearTime", 0L);
    overrides.put("MyRankList", ContainerPayload.arrayOf(List.of(), GuildExpeditionService.RANK_INFO_TYPE16));
  }

  private static void putZeroRankInfoOverrides(Map<String, Object> overrides) {
    overrides.put("Result", RESULT_OK);
    overrides.put("OidGuild", 0L);
    overrides.put("RankNumber", 0L);
    overrides.put("JoinMemberCount", 0L);
    overrides.put("TotalPoint", 0L);
    overrides.put("TotalClearSecond", 0L);
  }

  private static void putRankScalars(Map<String, Object> overrides, GuildRankRow row) {
    overrides.put("RankNumber", row.rankNumber());
    overrides.put("OidGuild", row.oidGuild());
    overrides.put("GuildId", row.guildId());
    overrides.put("GuildLevel", row.guildLevel());
    overrides.put("GuildMasterOidPlayer", row.masterOid());
    overrides.put("GuildMasterPlayerId", row.masterPlayerId());
    overrides.put("JoinMemberCount", row.joinMemberCount());
    overrides.put("ClearPoint", row.clearPoint());
    overrides.put("ClearTime", row.clearTimeSec());
  }

  private static byte[] encodeRankInfo(GuildRankRow row) {
    return new PacketWriter()
        .u32(row.rankNumber())
        .u64(row.oidGuild())
        .bytes(RoleListBuilder.wstr(row.guildId()))
        .u32(row.guildLevel())
        .u64(row.masterOid())
        .bytes(RoleListBuilder.wstr(row.masterPlayerId()))
        .u32(row.joinMemberCount())
        .u32(row.clearPoint())
        .u32(row.clearTimeSec())
        .toByteArray();
  }

  private static long toAppleMicros(long epochMillis) {
    if (epochMillis <= 0L) {
      return 0L;
    }
    return LoginProtocolCodec.appleMicroseconds(
        LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneOffset.UTC));
  }

  static boolean hasTable(Connection conn, String table) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, table);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static boolean hasColumn(Connection conn, String table, String column)
      throws SQLException {
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }
}
