// 【模块职责】管理公会关卡最短通关榜与成员周战功持久化，并提供 GuildSync 只读投影。
// 【上游入口与下游输出】GuildCompetitionService 查询榜单；GuildSync 只读投影 StageClearRecords、GuildCompetition 与周战功。
// 【线程模型与不变量】所有只读查询先查 sqlite_master 且绝不建表；写入经 P12WaveStateDao.runAtomic 原子提交。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更排序或只读投影后运行 GuildCompetitionAndRankRegression 与 ZenithGuildStageRegression。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.OpcodeHash;

public final class GuildRankStore {
  private static final String TABLE_ENTRY = "guild_comp_entry";
  private static final String TABLE_STAGE_CLEAR = "guild_stage_clear_record";
  private static final String TABLE_WEEKLY_WAR = "guild_member_weekly_war";

  private GuildRankStore() {}

  public record StageClearRankRow(
      long guildId, String guildName, int stageHash, String stageId,
      long bestDurationMs, String players, long achievedAt) {}

  public record MemberWarRankRow(long characterId, long weeklyWarPoint) {}

  public static String currentWeekKey() {
    return RaidInstanceService.weekKey(Instant.now());
  }

  public static void recordStageClear(
      P12WaveStateDao dao, long guildId, int stageHash, String stageId,
      long durationMs, String players, long achievedAt) {
    if (dao == null || guildId <= 0L || durationMs <= 0L) {
      return;
    }
    dao.runAtomic(true, conn -> {
      recordStageClearAtomic(conn, guildId, stageHash, stageId, durationMs, players, achievedAt);
      return null;
    });
  }

  public static void recordStageClearAtomic(
      Connection conn, long guildId, int stageHash, String stageId,
      long durationMs, String players, long achievedAt) throws SQLException {
    if (conn == null || guildId <= 0L || durationMs <= 0L) {
      return;
    }
    String safeStage = stageId == null ? "" : stageId;
    int resolvedHash = stageHash != 0 ? stageHash : OpcodeHash.hash16(safeStage);
    String safePlayers = players == null ? "" : players;
    long ts = achievedAt > 0L ? achievedAt : System.currentTimeMillis();
    GuildCompetitionStore.ensureSchema(conn);
    String sql = "INSERT INTO guild_stage_clear_record("
        + "guild_id,stage_hash,stage_id,best_duration_ms,players,achieved_at) "
        + "VALUES(?,?,?,?,?,?) ON CONFLICT(guild_id,stage_hash) DO UPDATE SET "
        + "stage_id=CASE WHEN excluded.stage_id<>'' THEN excluded.stage_id ELSE stage_id END, "
        + "best_duration_ms=CASE WHEN excluded.best_duration_ms < best_duration_ms "
        + "THEN excluded.best_duration_ms ELSE best_duration_ms END, "
        + "players=CASE WHEN excluded.best_duration_ms < best_duration_ms "
        + "THEN excluded.players ELSE players END, "
        + "achieved_at=CASE WHEN excluded.best_duration_ms < best_duration_ms "
        + "THEN excluded.achieved_at ELSE achieved_at END";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildId);
      ps.setInt(2, resolvedHash);
      ps.setString(3, safeStage);
      ps.setLong(4, durationMs);
      ps.setString(5, safePlayers);
      ps.setLong(6, ts);
      ps.executeUpdate();
    }
  }

  public static void addMemberWeeklyWarPoint(
      P12WaveStateDao dao, String weekKey, long guildId, long characterId, long delta) {
    if (dao == null || guildId <= 0L || characterId <= 0L || delta <= 0L) {
      return;
    }
    long now = System.currentTimeMillis();
    dao.runAtomic(true, conn -> {
      addMemberWeeklyWarPointAtomic(conn, weekKey, guildId, characterId, delta, now);
      return null;
    });
  }

  public static void addMemberWeeklyWarPointAtomic(
      Connection conn, String weekKey, long guildId, long characterId, long delta, long nowMs)
      throws SQLException {
    if (conn == null || guildId <= 0L || characterId <= 0L || delta <= 0L) {
      return;
    }
    String safeWeek = weekKey == null || weekKey.isBlank() ? currentWeekKey() : weekKey;
    long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
    GuildCompetitionStore.ensureSchema(conn);
    String sql = "INSERT INTO guild_member_weekly_war("
        + "week_key,guild_id,character_id,weekly_contribution_war_point,updated_at) "
        + "VALUES(?,?,?,?,?) ON CONFLICT(week_key,guild_id,character_id) DO UPDATE SET "
        + "weekly_contribution_war_point="
        + "weekly_contribution_war_point+excluded.weekly_contribution_war_point, "
        + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, safeWeek);
      ps.setLong(2, guildId);
      ps.setLong(3, characterId);
      ps.setLong(4, delta);
      ps.setLong(5, ts);
      ps.executeUpdate();
    }
  }

  public static List<StageClearRankRow> loadStageClearTops(Connection conn) throws SQLException {
    if (!PvpMatchService.hasTable(conn, TABLE_STAGE_CLEAR)) {
      return List.of();
    }
    boolean hasGuild = PvpMatchService.hasTable(conn, "game_guild");
    String sql = hasGuild
        ? "SELECT r.guild_id, COALESCE(g.guild_id,''), r.stage_hash, r.stage_id, "
            + "r.best_duration_ms, r.players, r.achieved_at "
            + "FROM guild_stage_clear_record r LEFT JOIN game_guild g ON g.id = r.guild_id "
            + "ORDER BY r.stage_hash ASC, r.best_duration_ms ASC, r.achieved_at ASC, r.guild_id ASC"
        : "SELECT guild_id, '', stage_hash, stage_id, best_duration_ms, players, achieved_at "
            + "FROM guild_stage_clear_record "
            + "ORDER BY stage_hash ASC, best_duration_ms ASC, achieved_at ASC, guild_id ASC";
    Map<Integer, StageClearRankRow> bestByStage = new LinkedHashMap<>();
    try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(sql)) {
      while (rs.next()) {
        int hash = rs.getInt(3);
        bestByStage.putIfAbsent(hash, readStageRow(rs));
      }
    }
    return List.copyOf(bestByStage.values());
  }

  public static List<StageClearRankRow> loadStageClearRanks(
      Connection conn, int stageHashFilter, String stageIdFilter) throws SQLException {
    if (!PvpMatchService.hasTable(conn, TABLE_STAGE_CLEAR)) {
      return List.of();
    }
    boolean hasGuild = PvpMatchService.hasTable(conn, "game_guild");
    boolean filterByHash = stageHashFilter != 0;
    boolean filterById = !filterByHash && stageIdFilter != null && !stageIdFilter.isBlank();
    String base = hasGuild
        ? "SELECT r.guild_id, COALESCE(g.guild_id,''), r.stage_hash, r.stage_id, "
            + "r.best_duration_ms, r.players, r.achieved_at "
            + "FROM guild_stage_clear_record r LEFT JOIN game_guild g ON g.id = r.guild_id "
        : "SELECT r.guild_id, '', r.stage_hash, r.stage_id, "
            + "r.best_duration_ms, r.players, r.achieved_at FROM guild_stage_clear_record r ";
    String where = "";
    if (filterByHash) {
      where = "WHERE r.stage_hash=? ";
    } else if (filterById) {
      where = "WHERE r.stage_id=? ";
    }
    String sql = base + where + "ORDER BY r.best_duration_ms ASC, r.achieved_at ASC, r.guild_id ASC LIMIT 100";
    List<StageClearRankRow> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (filterByHash) {
        ps.setInt(1, stageHashFilter);
      } else if (filterById) {
        ps.setString(1, stageIdFilter);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(readStageRow(rs));
        }
      }
    }
    return rows;
  }

  private static StageClearRankRow readStageRow(ResultSet rs) throws SQLException {
    return new StageClearRankRow(
        rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getString(4),
        rs.getLong(5), rs.getString(6), rs.getLong(7));
  }

  public static List<MemberWarRankRow> loadMemberWeeklyWarRanks(
      Connection conn, String weekKey, long guildId) throws SQLException {
    if (guildId <= 0L || !PvpMatchService.hasTable(conn, TABLE_WEEKLY_WAR)) {
      return List.of();
    }
    String sql = "SELECT character_id, weekly_contribution_war_point FROM guild_member_weekly_war "
        + "WHERE week_key=? AND guild_id=? "
        + "ORDER BY weekly_contribution_war_point DESC, character_id ASC LIMIT 100";
    List<MemberWarRankRow> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, weekKey);
      ps.setLong(2, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(new MemberWarRankRow(rs.getLong(1), rs.getLong(2)));
        }
      }
    }
    return rows;
  }

  public static List<Map<String, Object>> readStageClearRecords(Database db, long guildId) {
    if (db == null || guildId <= 0L) {
      return List.of();
    }
    try (Connection conn = db.open()) {
      if (!PvpMatchService.hasTable(conn, TABLE_STAGE_CLEAR)) {
        return List.of();
      }
      return queryStageClearSyncRows(conn, guildId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild stage clear records", failure);
    }
  }

  private static List<Map<String, Object>> queryStageClearSyncRows(Connection conn, long guildId)
      throws SQLException {
    String sql = "SELECT stage_hash, stage_id, best_duration_ms, players "
        + "FROM guild_stage_clear_record WHERE guild_id=? ORDER BY stage_hash ASC";
    List<Map<String, Object>> records = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String stageId = rs.getString(2);
          String key = stageId != null && !stageId.isBlank() ? stageId : String.valueOf(rs.getInt(1));
          Map<String, Object> value = new LinkedHashMap<>();
          value.put("ClearTime", rs.getLong(3));
          value.put("Players", rs.getString(4) == null ? "" : rs.getString(4));
          Map<String, Object> entry = new LinkedHashMap<>();
          entry.put("Key", key);
          entry.put("Value", value);
          records.add(entry);
        }
      }
    }
    return records;
  }

  public static Map<String, Object> readGuildCompetitionPoints(Database db, long guildId) {
    Map<String, Object> points = new LinkedHashMap<>();
    points.put("RatingPoint", 0L);
    points.put("WarPoint", 0L);
    if (db == null || guildId <= 0L) {
      return points;
    }
    try (Connection conn = db.open()) {
      if (!PvpMatchService.hasTable(conn, TABLE_ENTRY)) {
        return points;
      }
      String sql = "SELECT rating_point, war_point FROM guild_comp_entry "
          + "WHERE season_key=? AND guild_id=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, GuildCompetitionStore.DEFAULT_SEASON_KEY);
        ps.setLong(2, guildId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            points.put("RatingPoint", rs.getLong(1));
            points.put("WarPoint", rs.getLong(2));
          }
        }
      }
      return points;
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read guild competition points", failure);
    }
  }

  public static long readMemberWeeklyWarPoint(Database db, long guildId, long characterId) {
    if (db == null || guildId <= 0L || characterId <= 0L) {
      return 0L;
    }
    try (Connection conn = db.open()) {
      if (!PvpMatchService.hasTable(conn, TABLE_WEEKLY_WAR)) {
        return 0L;
      }
      String sql = "SELECT weekly_contribution_war_point FROM guild_member_weekly_war "
          + "WHERE week_key=? AND guild_id=? AND character_id=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, currentWeekKey());
        ps.setLong(2, guildId);
        ps.setLong(3, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getLong(1) : 0L;
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read member weekly war point", failure);
    }
  }
}
