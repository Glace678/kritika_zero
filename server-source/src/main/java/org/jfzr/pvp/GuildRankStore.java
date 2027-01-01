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

  public record StageClearRankPage(
      List<StageClearRankRow> topRows, long myGuildRank, long myGuildDurationMs) {}

  public record MemberWarRankRow(long characterId, long weeklyWarPoint, String playerName) {
    public MemberWarRankRow(long characterId, long weeklyWarPoint) {
      this(characterId, weeklyWarPoint, "");
    }
  }

  public record MemberWarRankPage(
      List<MemberWarRankRow> topRows, long myRank, long myWeeklyWarPoint, MemberWarRankRow selfRow) {
    public List<MemberWarRankRow> rowsIncludingSelf() {
      if (selfRow == null) {
        return topRows;
      }
      for (MemberWarRankRow row : topRows) {
        if (row.characterId() == selfRow.characterId()) {
          return topRows;
        }
      }
      List<MemberWarRankRow> merged = new ArrayList<>(topRows.size() + 1);
      merged.addAll(topRows);
      merged.add(selfRow);
      return List.copyOf(merged);
    }
  }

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
            + "FROM guild_stage_clear_record r INNER JOIN game_guild g ON g.id = r.guild_id "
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
    return loadStageClearRankPage(conn, stageHashFilter, stageIdFilter, 0L).topRows();
  }

  public static StageClearRankPage loadStageClearRankPage(
      Connection conn, int stageHashFilter, String stageIdFilter, long myGuildId)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, TABLE_STAGE_CLEAR)) {
      return new StageClearRankPage(List.of(), 0L, 0L);
    }
    boolean hasGuild = PvpMatchService.hasTable(conn, "game_guild");
    boolean filterById = stageHashFilter == 0 && stageIdFilter != null && !stageIdFilter.isBlank();
    int resolvedHash = stageHashFilter;
    if (resolvedHash == 0 && !filterById) {
      Integer latest = resolveLatestStageHash(conn, hasGuild);
      if (latest == null) {
        return new StageClearRankPage(List.of(), 0L, 0L);
      }
      resolvedHash = latest;
    }
    List<StageClearRankRow> topRows = queryTopStageClearRows(
        conn, hasGuild, !filterById, resolvedHash, stageIdFilter);
    if (myGuildId <= 0L) {
      return new StageClearRankPage(topRows, 0L, 0L);
    }
    for (int i = 0; i < topRows.size(); i++) {
      StageClearRankRow row = topRows.get(i);
      if (row.guildId() == myGuildId) {
        return new StageClearRankPage(topRows, i + 1L, row.bestDurationMs());
      }
    }
    return queryFullGuildRank(conn, hasGuild, !filterById, resolvedHash, stageIdFilter, myGuildId, topRows);
  }

  private static Integer resolveLatestStageHash(Connection conn, boolean hasGuild)
      throws SQLException {
    String join = hasGuild ? "INNER JOIN game_guild g ON g.id = r.guild_id " : "";
    String sql = "SELECT r.stage_hash FROM guild_stage_clear_record r " + join
        + "ORDER BY r.achieved_at DESC, r.stage_hash ASC LIMIT 1";
    try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : null;
    }
  }

  private static List<StageClearRankRow> queryTopStageClearRows(
      Connection conn, boolean hasGuild, boolean filterByHash, int stageHash, String stageId)
      throws SQLException {
    String base = hasGuild
        ? "SELECT r.guild_id, COALESCE(g.guild_id,''), r.stage_hash, r.stage_id, "
            + "r.best_duration_ms, r.players, r.achieved_at "
            + "FROM guild_stage_clear_record r INNER JOIN game_guild g ON g.id = r.guild_id "
        : "SELECT r.guild_id, '', r.stage_hash, r.stage_id, "
            + "r.best_duration_ms, r.players, r.achieved_at FROM guild_stage_clear_record r ";
    String where = filterByHash ? "WHERE r.stage_hash=? " : "WHERE r.stage_id=? ";
    String sql = base + where
        + "ORDER BY r.best_duration_ms ASC, r.achieved_at ASC, r.guild_id ASC LIMIT 100";
    List<StageClearRankRow> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      bindStageFilter(ps, 1, filterByHash, stageHash, stageId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(readStageRow(rs));
        }
      }
    }
    return rows;
  }

  private static StageClearRankPage queryFullGuildRank(
      Connection conn, boolean hasGuild, boolean filterByHash, int stageHash, String stageId,
      long myGuildId, List<StageClearRankRow> topRows) throws SQLException {
    String join = hasGuild ? "INNER JOIN game_guild g ON g.id = r.guild_id " : "";
    String stageCond = filterByHash ? "r.stage_hash=?" : "r.stage_id=?";
    String selfSql = "SELECT r.best_duration_ms, r.achieved_at FROM guild_stage_clear_record r "
        + join + "WHERE " + stageCond + " AND r.guild_id=? LIMIT 1";
    long myDuration;
    long myAchievedAt;
    try (PreparedStatement ps = conn.prepareStatement(selfSql)) {
      bindStageFilter(ps, 1, filterByHash, stageHash, stageId);
      ps.setLong(2, myGuildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new StageClearRankPage(topRows, 0L, 0L);
        }
        myDuration = rs.getLong(1);
        myAchievedAt = rs.getLong(2);
      }
    }
    String rankSql = "SELECT COUNT(*) + 1 FROM guild_stage_clear_record r " + join
        + "WHERE " + stageCond + " AND (r.best_duration_ms < ? "
        + "OR (r.best_duration_ms = ? AND r.achieved_at < ?) "
        + "OR (r.best_duration_ms = ? AND r.achieved_at = ? AND r.guild_id < ?))";
    try (PreparedStatement ps = conn.prepareStatement(rankSql)) {
      bindStageFilter(ps, 1, filterByHash, stageHash, stageId);
      ps.setLong(2, myDuration);
      ps.setLong(3, myDuration);
      ps.setLong(4, myAchievedAt);
      ps.setLong(5, myDuration);
      ps.setLong(6, myAchievedAt);
      ps.setLong(7, myGuildId);
      try (ResultSet rs = ps.executeQuery()) {
        long rank = rs.next() ? rs.getLong(1) : 0L;
        return new StageClearRankPage(topRows, rank, myDuration);
      }
    }
  }

  private static void bindStageFilter(
      PreparedStatement ps, int index, boolean filterByHash, int stageHash, String stageId)
      throws SQLException {
    if (filterByHash) {
      ps.setInt(index, stageHash);
    } else {
      ps.setString(index, stageId);
    }
  }

  private static StageClearRankRow readStageRow(ResultSet rs) throws SQLException {
    return new StageClearRankRow(
        rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getString(4),
        rs.getLong(5), rs.getString(6), rs.getLong(7));
  }

  public static List<MemberWarRankRow> loadMemberWeeklyWarRanks(
      Connection conn, String weekKey, long guildId) throws SQLException {
    if (guildId <= 0L || !PvpMatchService.hasTable(conn, TABLE_WEEKLY_WAR)
        || !PvpMatchService.hasTable(conn, "guild_member")) {
      return List.of();
    }
    boolean hasChar = PvpMatchService.hasTable(conn, "game_character");
    String sql = hasChar
        ? "SELECT w.character_id, w.weekly_contribution_war_point, COALESCE(c.name, '') "
            + "FROM guild_member_weekly_war w "
            + "INNER JOIN guild_member m ON m.guild_id = w.guild_id AND m.character_id = w.character_id "
            + "INNER JOIN game_character c ON c.id = w.character_id AND c.delete_at IS NULL "
            + "WHERE w.week_key=? AND w.guild_id=? "
            + "ORDER BY w.weekly_contribution_war_point DESC, w.character_id ASC LIMIT 100"
        : "SELECT w.character_id, w.weekly_contribution_war_point, '' "
            + "FROM guild_member_weekly_war w "
            + "INNER JOIN guild_member m ON m.guild_id = w.guild_id AND m.character_id = w.character_id "
            + "WHERE w.week_key=? AND w.guild_id=? "
            + "ORDER BY w.weekly_contribution_war_point DESC, w.character_id ASC LIMIT 100";
    List<MemberWarRankRow> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, weekKey);
      ps.setLong(2, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(new MemberWarRankRow(rs.getLong(1), rs.getLong(2), rs.getString(3)));
        }
      }
    }
    return rows;
  }

  public static MemberWarRankPage loadMemberWeeklyWarRankPage(
      Connection conn, String weekKey, long guildId, long myCharacterId) throws SQLException {
    List<MemberWarRankRow> topRows = loadMemberWeeklyWarRanks(conn, weekKey, guildId);
    if (myCharacterId <= 0L || topRows.isEmpty()) {
      return new MemberWarRankPage(topRows, 0L, 0L, null);
    }
    for (int i = 0; i < topRows.size(); i++) {
      MemberWarRankRow row = topRows.get(i);
      if (row.characterId() == myCharacterId) {
        return new MemberWarRankPage(topRows, i + 1L, row.weeklyWarPoint(), row);
      }
    }
    return querySelfWeeklyWarRank(conn, weekKey, guildId, myCharacterId, topRows);
  }

  private static MemberWarRankPage querySelfWeeklyWarRank(
      Connection conn, String weekKey, long guildId, long myCharacterId,
      List<MemberWarRankRow> topRows) throws SQLException {
    boolean hasChar = PvpMatchService.hasTable(conn, "game_character");
    String nameExpr = hasChar ? "COALESCE(c.name, '')" : "''";
    String charJoinOuter = hasChar
        ? "INNER JOIN game_character c ON c.id = w.character_id AND c.delete_at IS NULL " : "";
    String charJoinInner = hasChar
        ? "INNER JOIN game_character c2 ON c2.id = w2.character_id AND c2.delete_at IS NULL " : "";
    String sql = "SELECT w.character_id, w.weekly_contribution_war_point, " + nameExpr + ", "
        + "(SELECT COUNT(*) + 1 FROM guild_member_weekly_war w2 "
        + "INNER JOIN guild_member m2 ON m2.guild_id = w2.guild_id AND m2.character_id = w2.character_id "
        + charJoinInner
        + "WHERE w2.week_key = w.week_key AND w2.guild_id = w.guild_id "
        + "AND (w2.weekly_contribution_war_point > w.weekly_contribution_war_point "
        + "OR (w2.weekly_contribution_war_point = w.weekly_contribution_war_point "
        + "AND w2.character_id < w.character_id))) "
        + "FROM guild_member_weekly_war w "
        + "INNER JOIN guild_member m ON m.guild_id = w.guild_id AND m.character_id = w.character_id "
        + charJoinOuter
        + "WHERE w.week_key=? AND w.guild_id=? AND w.character_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, weekKey);
      ps.setLong(2, guildId);
      ps.setLong(3, myCharacterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new MemberWarRankPage(topRows, 0L, 0L, null);
        }
        MemberWarRankRow self = new MemberWarRankRow(rs.getLong(1), rs.getLong(2), rs.getString(3));
        return new MemberWarRankPage(topRows, rs.getLong(4), self.weeklyWarPoint(), self);
      }
    }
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
