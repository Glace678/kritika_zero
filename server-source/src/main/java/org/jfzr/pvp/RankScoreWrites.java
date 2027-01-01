// 【模块职责】更新角色 DPS、战力、职业和上报节流。
// 【上游入口与下游输出】战斗和榜单写入调用同一现有数据库事务。
// 【线程模型与不变量】保留时间窗口、分数上限、职业和角色元数据。
// 【安全修改指南（供人类与轻量 AI 阅读）】核对同分、重复上报及换角色后的落库。
package org.jfzr.pvp;

import static org.jfzr.pvp.RankingPersistenceService.DEFAULT_COMBAT_REPORT_THROTTLE_MS;
import static org.jfzr.pvp.RankingPersistenceService.DEFAULT_SEASON_KEY;
import static org.jfzr.pvp.RankingPersistenceService.STAGE_GROUP_GLOBAL;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.session.Session;

final class RankScoreWrites {
  private RankScoreWrites() {}

  private static final int MAX_THROTTLE_CACHE_SIZE = 10_000;
  private static final ConcurrentHashMap<String, Long> COMBAT_REPORT_LAST_WRITE_MS =
      new ConcurrentHashMap<>();

  private static final long MAX_DPS = 1_000_000_000_000L;
  private static final long MAX_COMBAT_POWER = 1_000_000_000_000L;
  private static final long MAX_CLEAR_TIME_MS = 86_400_000L;
  private static final int MAX_LEVEL = 200;
  private static final int MAX_CLASS_TYPE = 100;
  static final int MAX_STAGE_GROUP_LEN = 64;
  static final int MAX_PLAYER_NAME_LEN = 64;
  static final Pattern STAGE_GROUP_PATTERN = Pattern.compile("[A-Za-z0-9_.:-]+");
  private static final String BETTER_DPS_RUN_SQL =
      "(excluded.dps>rank_dps_record.dps OR (excluded.dps=rank_dps_record.dps "
          + "AND excluded.clear_time_ms>0 AND (rank_dps_record.clear_time_ms<=0 "
          + "OR excluded.clear_time_ms<rank_dps_record.clear_time_ms)))";

  private record CharacterMeta(String playerName, int classType, int level, String guildName) {}

  static void recordDps(
      P12WaveStateDao dao, int characterId, String playerName, int classType, int level,
      String stageGroupId, String guildName, long dps, long clearTimeMs, boolean overcome) {
    if (dao == null || characterId <= 0 || dps <= 0L || dps > MAX_DPS
        || clearTimeMs < 0L || clearTimeMs > MAX_CLEAR_TIME_MS
        || level < 1 || level > MAX_LEVEL || classType < 0 || classType > MAX_CLASS_TYPE) {
      return;
    }
    String stage = stageGroupId == null || stageGroupId.isBlank() ? "GLOBAL" : stageGroupId;
    if (stage.length() > MAX_STAGE_GROUP_LEN || !STAGE_GROUP_PATTERN.matcher(stage).matches()) {
      return;
    }
    dao.runAtomic(true, conn -> {
      RankingPersistenceService.ensureSchema(conn);
      String sql = "INSERT INTO rank_dps_record(character_id,player_name,class_type,level,"
          + "stage_group_id,guild_name,dps,clear_time_ms,is_overcome,season_key,updated_at) "
          + "VALUES(?,?,?,?,?,?,?,?,?,'CURRENT',?) ON CONFLICT(character_id,stage_group_id,season_key) DO UPDATE SET "
          + "player_name=excluded.player_name, level=excluded.level, guild_name=excluded.guild_name, "
          + "dps=CASE WHEN " + BETTER_DPS_RUN_SQL + " THEN excluded.dps ELSE rank_dps_record.dps END, "
          + "clear_time_ms=CASE WHEN " + BETTER_DPS_RUN_SQL
          + " THEN excluded.clear_time_ms ELSE rank_dps_record.clear_time_ms END, "
          + "is_overcome=CASE WHEN " + BETTER_DPS_RUN_SQL
          + " THEN excluded.is_overcome ELSE rank_dps_record.is_overcome END, "
          + "updated_at=excluded.updated_at";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        ps.setString(2, playerName == null ? "" : playerName);
        ps.setInt(3, classType);
        ps.setInt(4, level);
        ps.setString(5, stage);
        ps.setString(6, guildName == null ? "" : guildName);
        ps.setLong(7, dps);
        ps.setLong(8, clearTimeMs);
        ps.setInt(9, overcome ? 1 : 0);
        ps.setLong(10, System.currentTimeMillis());
        ps.executeUpdate();
      }
      return null;
    });
  }

  static void recordCombatPower(
      P12WaveStateDao dao, int characterId, String playerName, int classType,
      int level, String guildName, long combatPower) {
    if (dao == null || characterId <= 0 || combatPower <= 0L || combatPower > MAX_COMBAT_POWER
        || level < 1 || level > MAX_LEVEL || classType < 0 || classType > MAX_CLASS_TYPE) {
      return;
    }
    dao.runAtomic(true, conn -> {
      RankingPersistenceService.ensureSchema(conn);
      String sql = "INSERT INTO rank_combat_power(character_id,player_name,class_type,level,"
          + "guild_name,combat_power,updated_at) VALUES(?,?,?,?,?,?,?) "
          + "ON CONFLICT(character_id) DO UPDATE SET player_name=excluded.player_name, "
          + "level=excluded.level, guild_name=excluded.guild_name, "
          + "combat_power=excluded.combat_power, updated_at=excluded.updated_at";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        ps.setString(2, playerName == null ? "" : playerName);
        ps.setInt(3, classType);
        ps.setInt(4, level);
        ps.setString(5, guildName == null ? "" : guildName);
        ps.setLong(6, combatPower);
        ps.setLong(7, System.currentTimeMillis());
        ps.executeUpdate();
      }
      return null;
    });
  }

  static boolean recordDpsFromCombatReport(
      P12WaveStateDao dao, Session session, int characterId, String stageGroupId,
      long dps, long clearTimeMs, boolean overcome) {
    return recordDpsFromCombatReport(
        dao, session, characterId, stageGroupId, dps, clearTimeMs, overcome,
        System.currentTimeMillis(), DEFAULT_COMBAT_REPORT_THROTTLE_MS);
  }

  static boolean recordDpsFromCombatReport(
      P12WaveStateDao dao, Session session, int characterId, String stageGroupId,
      long dps, long clearTimeMs, boolean overcome, long nowMs, long throttleWindowMs) {
    if (dao == null || characterId <= 0 || dps <= 0L || dps > MAX_DPS
        || clearTimeMs < 0L || clearTimeMs > MAX_CLEAR_TIME_MS) {
      return false;
    }
    String stage = normalizeStageGroup(stageGroupId, STAGE_GROUP_GLOBAL);
    if (!isValidStageGroup(stage)
        || !allowCombatReportWrite(characterId, stage, nowMs, throttleWindowMs)) {
      return false;
    }
    long writeTs = nowMs > 0L ? nowMs : System.currentTimeMillis();
    dao.runAtomic(true, conn -> {
      RankingPersistenceService.ensureSchema(conn);
      CharacterMeta meta = loadCharacterMeta(conn, session, characterId);
      upsertCombatReportDps(conn, characterId, meta, stage, dps, clearTimeMs, overcome, writeTs);
      return null;
    });
    return true;
  }

  static void resetCombatReportThrottleForTest() {
    COMBAT_REPORT_LAST_WRITE_MS.clear();
  }

  private static boolean allowCombatReportWrite(
      int characterId, String stageGroup, long nowMs, long throttleWindowMs) {
    if (throttleWindowMs <= 0L) {
      return true;
    }
    String throttleKey = characterId + ":" + stageGroup;
    boolean[] allowed = {false};
    COMBAT_REPORT_LAST_WRITE_MS.compute(
        throttleKey,
        (ignored, prev) -> {
          if (prev != null && nowMs >= prev && (nowMs - prev) < throttleWindowMs) {
            return prev;
          }
          allowed[0] = true;
          return nowMs;
        });
    if (allowed[0] && COMBAT_REPORT_LAST_WRITE_MS.size() > MAX_THROTTLE_CACHE_SIZE) {
      evictExpiredThrottleEntries(nowMs, throttleWindowMs);
    }
    return allowed[0];
  }

  private static void evictExpiredThrottleEntries(long nowMs, long throttleWindowMs) {
    COMBAT_REPORT_LAST_WRITE_MS.entrySet().removeIf(
        entry -> {
          Long ts = entry.getValue();
          return ts == null || (nowMs >= ts && (nowMs - ts) >= throttleWindowMs);
        });
    int excess = COMBAT_REPORT_LAST_WRITE_MS.size() - MAX_THROTTLE_CACHE_SIZE;
    if (excess <= 0) {
      return;
    }
    var iterator = COMBAT_REPORT_LAST_WRITE_MS.entrySet().iterator();
    while (excess > 0 && iterator.hasNext()) {
      iterator.next();
      iterator.remove();
      excess--;
    }
  }

  static String loadCharacterName(Connection conn, int characterId) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "game_character")) {
      return "";
    }
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT name FROM game_character WHERE id=? LIMIT 1")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next() && rs.getString(1) != null) {
          return rs.getString(1).trim();
        }
      }
    }
    return "";
  }

  private static CharacterMeta loadCharacterMeta(
      Connection conn, Session session, int characterId) throws SQLException {
    String playerName = session != null && session.account() != null ? session.account() : "";
    int classType = 0;
    int level = 1;
    String guildName = "";
    if (PvpMatchService.hasTable(conn, "game_character")) {
      String sql = "SELECT name, class_id, level FROM game_character WHERE id=? LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            playerName = rs.getString(1) == null ? "" : rs.getString(1);
            classType = Math.clamp(rs.getInt(2), 0, MAX_CLASS_TYPE);
            level = Math.clamp(rs.getInt(3), 1, MAX_LEVEL);
          }
        }
      }
    }
    if (PvpMatchService.hasTable(conn, "guild_member")
        && PvpMatchService.hasTable(conn, "game_guild")) {
      String sql = "SELECT g.guild_id FROM guild_member gm "
          + "JOIN game_guild g ON g.id=gm.guild_id WHERE gm.character_id=? LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next() && rs.getString(1) != null) {
            guildName = rs.getString(1);
          }
        }
      }
    }
    return new CharacterMeta(playerName, classType, level, guildName);
  }

  private static void upsertCombatReportDps(
      Connection conn, int characterId, CharacterMeta meta, String stage,
      long dps, long clearTimeMs, boolean overcome, long updatedAt) throws SQLException {
    String sql = "INSERT INTO rank_dps_record(character_id,player_name,class_type,level,"
        + "stage_group_id,guild_name,dps,clear_time_ms,is_overcome,season_key,updated_at) "
        + "VALUES(?,?,?,?,?,?,?,?,?,'CURRENT',?) ON CONFLICT(character_id,stage_group_id,season_key) "
        + "DO UPDATE SET "
        + "player_name=CASE WHEN excluded.player_name<>'' THEN excluded.player_name ELSE rank_dps_record.player_name END, "
        + "class_type=CASE WHEN excluded.class_type>0 THEN excluded.class_type ELSE rank_dps_record.class_type END, "
        + "level=CASE WHEN excluded.level>rank_dps_record.level THEN excluded.level ELSE rank_dps_record.level END, "
        + "guild_name=CASE WHEN excluded.guild_name<>'' THEN excluded.guild_name ELSE rank_dps_record.guild_name END, "
        + "dps=CASE WHEN " + BETTER_DPS_RUN_SQL + " THEN excluded.dps ELSE rank_dps_record.dps END, "
        + "clear_time_ms=CASE WHEN " + BETTER_DPS_RUN_SQL
        + " THEN excluded.clear_time_ms ELSE rank_dps_record.clear_time_ms END, "
        + "is_overcome=CASE WHEN " + BETTER_DPS_RUN_SQL
        + " THEN excluded.is_overcome ELSE rank_dps_record.is_overcome END, "
        + "updated_at=CASE WHEN " + BETTER_DPS_RUN_SQL + " THEN excluded.updated_at ELSE rank_dps_record.updated_at END";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, meta.playerName());
      ps.setInt(3, meta.classType());
      ps.setInt(4, meta.level());
      ps.setString(5, stage);
      ps.setString(6, meta.guildName());
      ps.setLong(7, dps);
      ps.setLong(8, clearTimeMs);
      ps.setInt(9, overcome ? 1 : 0);
      ps.setLong(10, updatedAt);
      ps.executeUpdate();
    }
  }

  private static String normalizeStageGroup(String stageGroupId, String fallback) {
    return stageGroupId == null || stageGroupId.isBlank() ? fallback : stageGroupId.trim();
  }

  static boolean isValidStageGroup(String stage) {
    return stage != null && !stage.isEmpty() && stage.length() <= MAX_STAGE_GROUP_LEN
        && STAGE_GROUP_PATTERN.matcher(stage).matches();
  }

  static boolean isValidArchiveSeasonKey(String seasonKey) {
    if (seasonKey == null || seasonKey.isBlank()) {
      return false;
    }
    String trimmed = seasonKey.trim();
    return !DEFAULT_SEASON_KEY.equalsIgnoreCase(trimmed)
        && trimmed.length() <= MAX_STAGE_GROUP_LEN
        && STAGE_GROUP_PATTERN.matcher(trimmed).matches();
  }
}
