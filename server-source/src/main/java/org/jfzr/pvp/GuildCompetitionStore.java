// 【模块职责】管理公会竞赛报名、禁技、对阵匹配与轮次战绩的独立 SQLite 持久化。
// 【上游入口与下游输出】GuildCompetitionService 读写 guild_comp_entry 与 guild_comp_round；确保与远征表隔离。
// 【线程模型与不变量】所有只读查询先查 sqlite_master 且绝不建表；写操作统一经 P12WaveStateDao.runAtomic 落库。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更竞赛表结构后运行 GuildCompetitionAndRankRegression 与既有 5 套件回归。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.OpcodeHash;

public final class GuildCompetitionStore {
  public static final String DEFAULT_SEASON_KEY = "CURRENT";
  public static final int STATE_IDLE = 0;
  public static final int STATE_APPLIED = 1;
  public static final int STATE_ACTIVE = 2;
  public static final int STATE_SETTLED = 3;
  public static final int DEFAULT_RATING_POINT = 1000;
  public static final int DEFAULT_MIN_GUILD_LEVEL = 2;
  public static final int DEFAULT_MIN_GUILD_MEMBERS = 2;
  public static final int MAX_STAGE_ATTEMPTS = 3;
  public static final String RULE_MAX_ROUNDS = "GuildCompetitionMaxRounds";
  public static final String RULE_ALLOWED_STAGES = "GuildCompetitionAllowedStages";
  public static final String RULE_MAX_ROUND_ROWS = "GuildCompetitionMaxRoundRows";
  public static final int DEFAULT_MAX_ROUNDS = 8;
  public static final int HARD_MAX_ROUNDS = 64;
  public static final int DEFAULT_MAX_ROUND_ROWS = 32;
  public static final int HARD_MAX_ROUND_ROWS = 256;
  public static final String DEFAULT_STAGE_ID = "GuildCompStage01";
  public static final Set<String> DEFAULT_ALLOWED_STAGES = Set.of(DEFAULT_STAGE_ID, "CompStage_01", "CompStage_02");

  private static final String TABLE_ENTRY = "guild_comp_entry";
  private static final String TABLE_ROUND = "guild_comp_round";

  private static final String[] SCHEMA_DDL = {
    "CREATE TABLE IF NOT EXISTS guild_comp_entry ("
        + "season_key TEXT NOT NULL, guild_id INTEGER NOT NULL, "
        + "applied INTEGER NOT NULL DEFAULT 0, rating_point INTEGER NOT NULL DEFAULT 1000, "
        + "war_point INTEGER NOT NULL DEFAULT 0, ban_skills_json TEXT NOT NULL DEFAULT '[]', "
        + "opponent_guild_id INTEGER NOT NULL DEFAULT 0, "
        + "is_no_opponent INTEGER NOT NULL DEFAULT 1, state INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL, PRIMARY KEY (season_key, guild_id))",
    "CREATE TABLE IF NOT EXISTS guild_comp_round ("
        + "round_id INTEGER PRIMARY KEY AUTOINCREMENT, season_key TEXT NOT NULL, "
        + "guild_id INTEGER NOT NULL, opponent_guild_id INTEGER NOT NULL DEFAULT 0, "
        + "round_no INTEGER NOT NULL, stage_id TEXT NOT NULL, "
        + "stage_hash INTEGER NOT NULL DEFAULT 0, clear_time_ms INTEGER NOT NULL DEFAULT 0, "
        + "my_score INTEGER NOT NULL DEFAULT 0, opponent_score INTEGER NOT NULL DEFAULT 0, "
        + "result_code INTEGER NOT NULL DEFAULT 0, victory_guild TEXT NOT NULL DEFAULT '', "
        + "history_note TEXT NOT NULL DEFAULT '', attempt_count INTEGER NOT NULL DEFAULT 1, "
        + "updated_at INTEGER NOT NULL, "
        + "UNIQUE (season_key, guild_id, round_no, stage_id))",
    "CREATE TABLE IF NOT EXISTS guild_stage_clear_record ("
        + "guild_id INTEGER NOT NULL, stage_hash INTEGER NOT NULL, "
        + "stage_id TEXT NOT NULL DEFAULT '', best_duration_ms INTEGER NOT NULL, "
        + "players TEXT NOT NULL DEFAULT '', achieved_at INTEGER NOT NULL, "
        + "PRIMARY KEY (guild_id, stage_hash))",
    "CREATE TABLE IF NOT EXISTS guild_member_weekly_war ("
        + "week_key TEXT NOT NULL, guild_id INTEGER NOT NULL, "
        + "character_id INTEGER NOT NULL, "
        + "weekly_contribution_war_point INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL, PRIMARY KEY (week_key, guild_id, character_id))"
  };

  private GuildCompetitionStore() {}

  public record GuildActor(
      long guildId, String guildName, int guildLevel, boolean novice, String grade, int memberCount) {}

  public record CompEntry(
      String seasonKey, long guildId, String guildName, boolean applied, int ratingPoint,
      int warPoint, String banSkillsJson, long opponentGuildId, String opponentGuildName,
      int opponentRatingPoint, boolean isNoOpponent, int state, long updatedAt) {}

  public record CompRound(
      int roundNo, String stageId, int stageHash, long clearTimeMs, int myScore,
      int opponentScore, int resultCode, String victoryGuild, String historyNote,
      int attemptCount, long updatedAt) {}

  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      for (String ddl : SCHEMA_DDL) {
        stmt.execute(ddl);
      }
      if (!hasColumn(conn, TABLE_ROUND, "attempt_count")) {
        stmt.execute(
            "ALTER TABLE guild_comp_round ADD COLUMN attempt_count INTEGER NOT NULL DEFAULT 1");
      }
    }
  }

  private static boolean hasColumn(Connection conn, String table, String column)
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

  public static GuildActor loadActor(Connection conn, int characterId) throws SQLException {
    if (characterId <= 0 || !PvpMatchService.hasTable(conn, "guild_member")
        || !PvpMatchService.hasTable(conn, "game_guild")) {
      return null;
    }
    String sql = "SELECT g.id, g.guild_id, g.level, g.novice, m.grade, "
        + "(SELECT COUNT(*) FROM guild_member mc WHERE mc.guild_id = g.id) "
        + "FROM guild_member m INNER JOIN game_guild g ON g.id = m.guild_id "
        + "WHERE m.character_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new GuildActor(
            rs.getLong(1), rs.getString(2), rs.getInt(3),
            rs.getInt(4) != 0, rs.getString(5), rs.getInt(6));
      }
    }
  }

  public static int readRuleInt(Connection conn, String key, int fallback) throws SQLException {
    return parsePositiveInt(readRuleString(conn, key), fallback);
  }

  public static int readMaxRounds(Connection conn) throws SQLException {
    return Math.min(readRuleInt(conn, RULE_MAX_ROUNDS, DEFAULT_MAX_ROUNDS), HARD_MAX_ROUNDS);
  }

  public static int readMaxRoundRows(Connection conn) throws SQLException {
    return Math.min(readRuleInt(conn, RULE_MAX_ROUND_ROWS, DEFAULT_MAX_ROUND_ROWS), HARD_MAX_ROUND_ROWS);
  }

  public static Set<String> readAllowedStages(Connection conn) throws SQLException {
    String raw = readRuleString(conn, RULE_ALLOWED_STAGES);
    if (raw == null || raw.isBlank()) {
      return DEFAULT_ALLOWED_STAGES;
    }
    Set<String> stages = new LinkedHashSet<>();
    for (String part : raw.split(",")) {
      String trimmed = part.trim();
      if (!trimmed.isEmpty()) {
        stages.add(trimmed);
      }
    }
    return stages.isEmpty() ? DEFAULT_ALLOWED_STAGES : Set.copyOf(stages);
  }

  private static String readRuleString(Connection conn, String key) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_rule")) {
      return null;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT value FROM guild_rule WHERE key = ?")) {
      ps.setString(1, key);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static int parsePositiveInt(String raw, int fallback) {
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      int parsed = Integer.parseInt(raw.trim());
      return parsed > 0 ? parsed : fallback;
    } catch (NumberFormatException ignored) {
      return fallback;
    }
  }

  public static void applyCompetition(Connection conn, String seasonKey, long guildId)
      throws SQLException {
    ensureSchema(conn);
    long now = System.currentTimeMillis();
    String sql = "INSERT INTO guild_comp_entry(season_key,guild_id,applied,rating_point,"
        + "war_point,ban_skills_json,opponent_guild_id,is_no_opponent,state,updated_at) "
        + "VALUES(?,?,1,?,0,'[]',0,1,?,?) ON CONFLICT(season_key,guild_id) DO UPDATE SET "
        + "applied=1, state=MAX(state,1), updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, seasonKey);
      ps.setLong(2, guildId);
      ps.setInt(3, DEFAULT_RATING_POINT);
      ps.setInt(4, STATE_APPLIED);
      ps.setLong(5, now);
      ps.executeUpdate();
    }
    tryAutoPairOpponent(conn, seasonKey, guildId, now);
  }

  private static void tryAutoPairOpponent(
      Connection conn, String seasonKey, long guildId, long now) throws SQLException {
    if (findCurrentOpponent(conn, seasonKey, guildId) > 0L) {
      return;
    }
    long candidate = findUnpairedOpponent(conn, seasonKey, guildId);
    if (candidate <= 0L) {
      return;
    }
    pairOpponentsAtomic(conn, seasonKey, guildId, candidate, now);
  }

  private static long findCurrentOpponent(Connection conn, String seasonKey, long guildId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT opponent_guild_id FROM guild_comp_entry WHERE season_key=? AND guild_id=?")) {
      ps.setString(1, seasonKey);
      ps.setLong(2, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long findUnpairedOpponent(Connection conn, String seasonKey, long guildId)
      throws SQLException {
    String sql = "SELECT guild_id FROM guild_comp_entry "
        + "WHERE season_key=? AND guild_id<>? AND applied=1 AND opponent_guild_id=0 "
        + "ORDER BY updated_at ASC, guild_id ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, seasonKey);
      ps.setLong(2, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void pairOpponentsAtomic(
      Connection conn, String seasonKey, long guildA, long guildB, long now) throws SQLException {
    String sql = "UPDATE guild_comp_entry SET opponent_guild_id=?, is_no_opponent=0, "
        + "state=MAX(state,?), updated_at=? WHERE season_key=? AND guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, guildB);
      ps.setInt(2, STATE_ACTIVE);
      ps.setLong(3, now);
      ps.setString(4, seasonKey);
      ps.setLong(5, guildA);
      ps.executeUpdate();
      ps.setLong(1, guildA);
      ps.setLong(5, guildB);
      ps.executeUpdate();
    }
  }

  public static boolean updateBanSkills(
      Connection conn, String seasonKey, long guildId, String banSkillsJson) throws SQLException {
    ensureSchema(conn);
    String sql = "UPDATE guild_comp_entry SET ban_skills_json=?, updated_at=? "
        + "WHERE season_key=? AND guild_id=? AND applied=1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, banSkillsJson);
      ps.setLong(2, System.currentTimeMillis());
      ps.setString(3, seasonKey);
      ps.setLong(4, guildId);
      return ps.executeUpdate() > 0;
    }
  }

  public static boolean recordStageAttempt(
      Connection conn, String seasonKey, long guildId, int roundNo, String stageId)
      throws SQLException {
    if (roundNo < 1 || stageId == null || stageId.isBlank()) {
      return false;
    }
    ensureSchema(conn);
    CompEntry entry = loadEntry(conn, seasonKey, guildId);
    if (!canStartStage(entry)) {
      return false;
    }
    if (!canAcceptRoundRow(conn, seasonKey, guildId, roundNo, stageId)) {
      return false;
    }
    long now = System.currentTimeMillis();
    String sql = "INSERT INTO guild_comp_round(season_key,guild_id,opponent_guild_id,round_no,"
        + "stage_id,stage_hash,clear_time_ms,my_score,opponent_score,result_code,"
        + "victory_guild,history_note,attempt_count,updated_at) "
        + "VALUES(?,?,?,?,?,?,0,0,0,0,'','STARTED',1,?) "
        + "ON CONFLICT(season_key,guild_id,round_no,stage_id) DO UPDATE SET "
        + "opponent_guild_id=excluded.opponent_guild_id, "
        + "attempt_count=attempt_count+1, updated_at=excluded.updated_at "
        + "WHERE attempt_count < ?";
    int affected;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, seasonKey);
      ps.setLong(2, guildId);
      ps.setLong(3, entry.opponentGuildId());
      ps.setInt(4, roundNo);
      ps.setString(5, stageId);
      ps.setInt(6, OpcodeHash.hash16(stageId));
      ps.setLong(7, now);
      ps.setInt(8, MAX_STAGE_ATTEMPTS);
      affected = ps.executeUpdate();
    }
    if (affected <= 0) {
      return false;
    }
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE guild_comp_entry SET state=MAX(state,?), updated_at=? WHERE season_key=? AND guild_id=?")) {
      up.setInt(1, STATE_ACTIVE);
      up.setLong(2, now);
      up.setString(3, seasonKey);
      up.setLong(4, guildId);
      up.executeUpdate();
    }
    return true;
  }

  private static boolean canAcceptRoundRow(
      Connection conn, String seasonKey, long guildId, int roundNo, String stageId)
      throws SQLException {
    String sql = "SELECT COUNT(*), "
        + "COALESCE(SUM(CASE WHEN round_no=? AND stage_id=? THEN 1 ELSE 0 END), 0) "
        + "FROM guild_comp_round WHERE season_key=? AND guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roundNo);
      ps.setString(2, stageId);
      ps.setString(3, seasonKey);
      ps.setLong(4, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return !rs.next() || rs.getInt(2) > 0 || rs.getInt(1) < readMaxRoundRows(conn);
      }
    }
  }

  private static boolean canStartStage(CompEntry entry) {
    if (entry == null || !entry.applied()) {
      return false;
    }
    if (entry.isNoOpponent() || entry.opponentGuildId() <= 0L) {
      return false;
    }
    return entry.state() == STATE_APPLIED || entry.state() == STATE_ACTIVE;
  }

  public static void recordRoundResult(
      P12WaveStateDao dao, String seasonKey, long guildId, long opponentGuildId,
      int roundNo, String stageId, long clearTimeMs, int myScore, int opponentScore,
      int resultCode, String victoryGuild, int ratingDelta, int warPointDelta) {
    if (dao == null || guildId <= 0L || stageId == null || stageId.isBlank()) {
      return;
    }
    long now = System.currentTimeMillis();
    dao.runAtomic(true, conn -> {
      recordRoundResultAtomic(
          conn, seasonKey, guildId, opponentGuildId, roundNo, stageId,
          clearTimeMs, myScore, opponentScore, resultCode, victoryGuild,
          ratingDelta, warPointDelta, now);
      return null;
    });
  }

  public static void recordRoundResultAtomic(
      Connection conn, String seasonKey, long guildId, long opponentGuildId,
      int roundNo, String stageId, long clearTimeMs, int myScore, int opponentScore,
      int resultCode, String victoryGuild, int ratingDelta, int warPointDelta, long nowMs)
      throws SQLException {
    if (conn == null || guildId <= 0L || stageId == null || stageId.isBlank()) {
      return;
    }
    String safeSeason = seasonKey == null || seasonKey.isBlank() ? DEFAULT_SEASON_KEY : seasonKey;
    long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
    ensureSchema(conn);
    upsertRoundResultRow(
        conn, safeSeason, guildId, opponentGuildId, roundNo, stageId,
        clearTimeMs, myScore, opponentScore, resultCode, victoryGuild, ts);
    updateEntryPoints(conn, safeSeason, guildId, ratingDelta, warPointDelta, ts);
  }

  private static void upsertRoundResultRow(
      Connection conn, String seasonKey, long guildId, long opponentGuildId, int roundNo,
      String stageId, long clearTimeMs, int myScore, int opponentScore,
      int resultCode, String victoryGuild, long now) throws SQLException {
    String sql = "INSERT INTO guild_comp_round(season_key,guild_id,opponent_guild_id,round_no,"
        + "stage_id,stage_hash,clear_time_ms,my_score,opponent_score,result_code,"
        + "victory_guild,history_note,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,'SETTLED',?) "
        + "ON CONFLICT(season_key,guild_id,round_no,stage_id) DO UPDATE SET "
        + "opponent_guild_id=excluded.opponent_guild_id, clear_time_ms=excluded.clear_time_ms, "
        + "my_score=excluded.my_score, opponent_score=excluded.opponent_score, "
        + "result_code=excluded.result_code, victory_guild=excluded.victory_guild, "
        + "history_note='SETTLED', updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, seasonKey);
      ps.setLong(2, guildId);
      ps.setLong(3, opponentGuildId);
      ps.setInt(4, Math.max(1, roundNo));
      ps.setString(5, stageId);
      ps.setInt(6, OpcodeHash.hash16(stageId));
      ps.setLong(7, Math.max(0L, clearTimeMs));
      ps.setInt(8, Math.max(0, myScore));
      ps.setInt(9, Math.max(0, opponentScore));
      ps.setInt(10, resultCode);
      ps.setString(11, victoryGuild == null ? "" : victoryGuild);
      ps.setLong(12, now);
      ps.executeUpdate();
    }
  }

  private static void updateEntryPoints(
      Connection conn, String seasonKey, long guildId,
      int ratingDelta, int warPointDelta, long now) throws SQLException {
    String sql = "UPDATE guild_comp_entry SET rating_point=MAX(0,rating_point+?), "
        + "war_point=MAX(0,war_point+?), updated_at=? WHERE season_key=? AND guild_id=?";
    try (PreparedStatement up = conn.prepareStatement(sql)) {
      up.setInt(1, ratingDelta);
      up.setInt(2, warPointDelta);
      up.setLong(3, now);
      up.setString(4, seasonKey);
      up.setLong(5, guildId);
      up.executeUpdate();
    }
  }

  public static CompEntry loadEntry(Connection conn, String seasonKey, long guildId)
      throws SQLException {
    if (guildId <= 0L || !PvpMatchService.hasTable(conn, TABLE_ENTRY)) {
      return null;
    }
    String sql = "SELECT e.applied, e.rating_point, e.war_point, e.ban_skills_json, "
        + "e.opponent_guild_id, e.is_no_opponent, e.state, e.updated_at, "
        + "COALESCE(g.guild_id,''), COALESCE(og.guild_id,''), COALESCE(oe.rating_point,0) "
        + "FROM guild_comp_entry e "
        + "LEFT JOIN game_guild g ON g.id = e.guild_id "
        + "LEFT JOIN game_guild og ON og.id = e.opponent_guild_id "
        + "LEFT JOIN guild_comp_entry oe ON oe.season_key = e.season_key "
        + "AND oe.guild_id = e.opponent_guild_id "
        + "WHERE e.season_key = ? AND e.guild_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, seasonKey);
      ps.setLong(2, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new CompEntry(
            seasonKey, guildId, rs.getString(9), rs.getInt(1) != 0, rs.getInt(2),
            rs.getInt(3), rs.getString(4), rs.getLong(5), rs.getString(10),
            rs.getInt(11), rs.getInt(6) != 0, rs.getInt(7), rs.getLong(8));
      }
    }
  }

  public static List<CompRound> loadRounds(Connection conn, String seasonKey, long guildId)
      throws SQLException {
    if (guildId <= 0L || !PvpMatchService.hasTable(conn, TABLE_ROUND)) {
      return List.of();
    }
    int maxRows = readMaxRoundRows(conn);
    boolean hasAttempts = hasColumn(conn, TABLE_ROUND, "attempt_count");
    String attemptExpr = hasAttempts ? "attempt_count" : "1";
    String sql = "SELECT round_no, stage_id, stage_hash, clear_time_ms, my_score, "
        + "opponent_score, result_code, victory_guild, history_note, " + attemptExpr + ", updated_at "
        + "FROM guild_comp_round WHERE season_key=? AND guild_id=? "
        + "ORDER BY round_no ASC, round_id ASC LIMIT ?";
    List<CompRound> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, seasonKey);
      ps.setLong(2, guildId);
      ps.setInt(3, maxRows);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(new CompRound(
              rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getLong(4), rs.getInt(5),
              rs.getInt(6), rs.getInt(7), rs.getString(8), rs.getString(9),
              Math.max(1, rs.getInt(10)), rs.getLong(11)));
        }
      }
    }
    return rows;
  }
}
