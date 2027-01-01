// 【职责】查询当前公会攻城看板：红方竞价第一名、蓝方占领者和全部领地历史。
// 【上下游】远征协议将客户端筛选条件交给 fill；返回三张原协议映射和经过秒数。
// 【不变量】同一 SQL 行同时供占领榜和历史榜使用；落选竞价也计入最早事件时间。
// 【修改指南】保持 SQLite 列的排序、比较规则和选项缺表时的空榜，不新建表。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;

final class GuildSiegeBoard {
  private final List<Map.Entry<byte[], byte[]>> occupied = new ArrayList<>();
  private final List<Map.Entry<byte[], byte[]>> history = new ArrayList<>();
  private final List<Map.Entry<byte[], byte[]>> topBids = new ArrayList<>();
  private long earliest = Long.MAX_VALUE;

  static void fill(P12WaveStateDao dao, int character, byte[] body, Map<String, Object> out) {
    int zone = body != null && body.length >= 4 ? GuildExpeditionService.readLeInt(body, 0) : 0;
    long now = System.currentTimeMillis() / 1000L;
    GuildSiegeBoard board = new GuildSiegeBoard();
    try (var conn = dao.database().open()) {
      out.put("OidGuild", GuildExpeditionService.lookupReadOnlyGuildId(conn, character));
      if (PvpMatchService.hasTable(conn, "guild_siege_zone")) {
        board.readZones(conn, zone);
      }
      if (PvpMatchService.hasTable(conn, "guild_siege_bid")) {
        board.readBids(conn, GuildExpeditionService.siegeCycleKey(now * 1000L), zone);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read siege entry", failure);
    }
    out.put("RedTeamList", ContainerPayload.mapOf(board.topBids));
    out.put("BlueTeamList", ContainerPayload.mapOf(board.occupied));
    out.put("History", ContainerPayload.mapOf(board.history));
    float elapsed = board.earliest == Long.MAX_VALUE ? 0.0F : Math.max(0L, now - board.earliest);
    out.put("ElapsedCurrentStepSeconds", elapsed);
  }

  private void readZones(Connection conn, int filter) throws SQLException {
    String sql = "SELECT zone_id, owner_guild_id, occupied_at, state='OCCUPIED' FROM guild_siege_zone"
        + (filter > 0 ? " WHERE zone_id=?" : "") + " ORDER BY zone_id ASC";
    try (var query = conn.prepareStatement(sql)) {
      if (filter > 0) {
        query.setInt(1, filter);
      }
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          int zone = rows.getInt(1);
          int guild = rows.getInt(2);
          observeTime(rows.getLong(3));
          history.add(entry(zone, guild));
          if (rows.getBoolean(4)) {
            occupied.add(entry(zone, guild));
          }
        }
      }
    }
  }

  private void readBids(Connection conn, String cycle, int filter) throws SQLException {
    String sql = "SELECT zone_id, guild_id, updated_at FROM guild_siege_bid WHERE cycle_key=?"
        + (filter > 0 ? " AND zone_id=?" : "") + " ORDER BY zone_id ASC, bid_point DESC, updated_at ASC";
    var seen = new HashSet<Integer>();
    try (var query = conn.prepareStatement(sql)) {
      query.setString(1, cycle);
      if (filter > 0) {
        query.setInt(2, filter);
      }
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          int zone = rows.getInt(1);
          observeTime(rows.getLong(3));
          if (seen.add(zone)) {
            topBids.add(entry(zone, rows.getInt(2)));
          }
        }
      }
    }
  }

  private void observeTime(long value) {
    if (value > 0L) {
      earliest = Math.min(earliest, value);
    }
  }

  private static Map.Entry<byte[], byte[]> entry(int zone, int guild) {
    return Map.entry(GuildExpeditionService.int32Le(zone), GuildExpeditionService.int32Le(guild));
  }
}
