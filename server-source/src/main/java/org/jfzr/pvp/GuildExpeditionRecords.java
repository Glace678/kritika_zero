// 【职责】读取公会远征概要和本公会本周关卡成绩，不写运行数据。
// 【入口】公会远征正式查询；关卡记录保留原始排序、字段宽度与苹果纪元时间。
// 【不变量】先筛选公会与结算周；一场耗时只算一次，同一关卡的同一成员只算一次。
// 【复核】正式公会生命周期回归验证贡献、周边界、空公会和完整协议回包。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.PacketWriter;

final class GuildExpeditionRecords {
  private GuildExpeditionRecords() {}

  static void fillStages(P12WaveStateDao dao, int characterId, Map<String, Object> fields) {
    try (Connection connection = dao.database().open()) {
      boolean liveWorld = !dao.database().isReadOnlySnapshot();
      if (liveWorld) {
        connection.setAutoCommit(false);
      }
      fillSummary(connection, characterId, fields);
      var records = stageRecords(connection, characterId);
      fields.put("StageRecordList", ContainerPayload.mapOf(records, 0, GuildExpeditionService.STAGE_RECORD_TYPE16));
      if (liveWorld) {
        connection.commit();
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild stage records", failure);
    }
  }

  private static List<Map.Entry<byte[], byte[]>> stageRecords(Connection conn, int characterId)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_expedition_run")
        || !PvpMatchService.hasTable(conn, "guild_expedition_contrib")) {
      return List.of();
    }
    int guildId = GuildExpeditionService.resolveCharacterGuildId(conn, characterId);
    if (guildId <= 0) {
      return List.of();
    }
    boolean hasWeek = GuildExpeditionService.hasColumn(conn, "guild_expedition_run", "week_key");
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(stageSql(hasWeek))) {
      ps.setInt(1, guildId);
      if (hasWeek) {
        ps.setString(2, RaidInstanceService.weekKey(Instant.now()));
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int stageHash = rs.getInt(1);
          byte[] keyBytes = new PacketWriter().u32(stageHash).toByteArray();
          byte[] valBytes = new PacketWriter()
              .u32(stageHash)
              .u32(rs.getLong(2))
              .u32(rs.getLong(3))
              .u32(rs.getLong(4))
              .u64(GuildExpeditionService.toAppleMicros(rs.getLong(5)))
              .toByteArray();
          entries.add(Map.entry(keyBytes, valBytes));
        }
      }
    }
    return entries;
  }

  private static String stageSql(boolean hasWeek) {
    String membersWeek = hasWeek ? " AND r2.week_key = ?2" : "";
    String runsWeek = hasWeek ? " AND r.week_key = ?2" : "";
    return """
        SELECT r.stage_hash,
               COALESCE(SUM((SELECT SUM(c.clear_points) FROM guild_expedition_contrib c
                             WHERE c.run_id = r.run_id)), 0) AS points,
               COALESCE(SUM(r.clear_time_sec), 0) AS clear_sec,
               (SELECT COUNT(DISTINCT c2.character_id)
                FROM guild_expedition_run r2 JOIN guild_expedition_contrib c2 ON c2.run_id = r2.run_id
                WHERE r2.guild_id = r.guild_id AND r2.stage_hash = r.stage_hash
                  AND r2.settled = 1%s) AS members,
               MAX(CASE WHEN r.completed_at > 0 THEN r.completed_at ELSE r.started_at END) AS updated
        FROM guild_expedition_run r WHERE r.guild_id = ?1 AND r.settled = 1%s
        GROUP BY r.stage_hash ORDER BY r.stage_hash
        """.formatted(membersWeek, runsWeek);
  }

  static void fillSummary(P12WaveStateDao dao, int characterId, Map<String, Object> fields) {
    try (Connection conn = dao.database().open()) {
      fillSummary(conn, characterId, fields);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read expedition stats", failure);
    }
  }

  private static void fillSummary(Connection conn, int characterId, Map<String, Object> fields)
      throws SQLException {
    boolean hasRuns = PvpMatchService.hasTable(conn, "guild_expedition_run");
    if (hasRuns && readExpedition(conn, characterId, fields)) {
      return;
    }
    if (!hasRuns) {
      fields.put("GuildLevel", 0L);
    }
    fields.put("GuildName", "");
    fields.put("GuildId", "");
    fields.put("OidGuild", 0L);
    fields.put("RankNumber", 0L);
    fields.put("JoinMemberCount", 0L);
    fields.put("TotalPoint", 0L);
    fields.put("RatingPoint", 0);
  }

  private static boolean readExpedition(
      Connection conn, int characterId, Map<String, Object> overrides) throws SQLException {
    String sql = "SELECT r.guild_id, r.guild_name, COUNT(c.character_id), COALESCE(SUM(c.clear_points),0) "
        + "FROM guild_expedition_run r LEFT JOIN guild_expedition_contrib c ON c.run_id=r.run_id "
        + "WHERE EXISTS (SELECT 1 FROM guild_expedition_contrib me WHERE me.run_id=r.run_id AND me.character_id=?) "
        + "GROUP BY r.run_id ORDER BY r.run_id DESC LIMIT 1";
    try (var query = conn.prepareStatement(sql)) {
      query.setInt(1, characterId);
      try (var row = query.executeQuery()) {
        if (!row.next()) {
          return false;
        }
        long points = row.getLong(4);
        overrides.put("OidGuild", row.getLong(1));
        overrides.put("GuildId", row.getString(2));
        overrides.put("GuildName", row.getString(2));
        overrides.put("JoinMemberCount", row.getLong(3));
        overrides.put("TotalPoint", points);
        overrides.put("RatingPoint", (int) points);
        overrides.put("RankNumber", computeGuildExpeditionRank(conn, points));
        return true;
      }
    }
  }

  private static long computeGuildExpeditionRank(Connection conn, long myPoints)
      throws SQLException {
    String sql = "SELECT COUNT(*) + 1 FROM ("
        + "SELECT r.run_id, COALESCE(SUM(c.clear_points),0) AS pts "
        + "FROM guild_expedition_run r LEFT JOIN guild_expedition_contrib c ON c.run_id=r.run_id "
        + "GROUP BY r.run_id HAVING pts > ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, myPoints);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 1L;
      }
    }
  }
}
