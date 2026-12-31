// 【模块职责】提供赛季归档不可逆封板锁、双唯一键领奖核销与单事务已封板赛季解析，阻止 L088 Check 3 二次归档双冠军与跨事务选季 TOCTOU。
// 【上游入口与下游输出】由 RankingPersistenceService 归档与 OP_KIRENOS_REWARD 写事务调用，维护 l088_rank_season_seal 与 l088_rank_reward_claim 两张独立表。
// 【线程模型与不变量】所有 *InTx 方法必须在调用方写事务（BEGIN IMMEDIATE / SAVEPOINT）内执行；同赛季仅封板一次，同 (season_key, stage_group_id, claimed_rank) 与同 (season_key, stage_group_id, character_id) 均最多核销一次。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更建表约束或查询条件后运行 L088_PvpBettingRankingRaceTest 核验单测与 32 线程并发齐射。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.regex.Pattern;
import org.jfzr.pvp.RankingPersistenceService;

public final class L088_RankingArchiveSealGuard {
  public static final String TABLE_SEASON_SEAL = "l088_rank_season_seal";
  public static final String TABLE_REWARD_CLAIM = "l088_rank_reward_claim";

  private static final String DEFAULT_SEASON_KEY = "CURRENT";
  private static final int MAX_KEY_LEN = 64;
  private static final Pattern KEY_PATTERN = Pattern.compile("[A-Za-z0-9_.:-]+");

  private static final String SEASON_SEAL_DDL =
      "CREATE TABLE IF NOT EXISTS l088_rank_season_seal ("
          + "season_key TEXT PRIMARY KEY, "
          + "sealed_at INTEGER NOT NULL)";

  private static final String REWARD_CLAIM_DDL =
      "CREATE TABLE IF NOT EXISTS l088_rank_reward_claim ("
          + "season_key TEXT NOT NULL, "
          + "stage_group_id TEXT NOT NULL, "
          + "character_id INTEGER NOT NULL, "
          + "claimed_rank INTEGER NOT NULL, "
          + "claimed_at INTEGER NOT NULL, "
          + "UNIQUE(season_key, stage_group_id, claimed_rank), "
          + "UNIQUE(season_key, stage_group_id, character_id))";

  private static final String ARCHIVE_COPY_SQL =
      "INSERT OR IGNORE INTO rank_dps_record("
          + "character_id,player_name,class_type,level,stage_group_id,guild_name,"
          + "dps,clear_time_ms,is_overcome,season_key,updated_at) "
          + "SELECT character_id,player_name,class_type,level,stage_group_id,guild_name,"
          + "dps,clear_time_ms,is_overcome,?,updated_at "
          + "FROM rank_dps_record WHERE season_key='CURRENT'";

  private static final String ARCHIVED_STAGE_RANK_SQL =
      "SELECT 1 + (SELECT COUNT(*) FROM rank_dps_record o "
          + "WHERE o.season_key=r.season_key AND o.stage_group_id=r.stage_group_id AND o.dps>0 "
          + "AND (o.dps>r.dps "
          + "OR (o.dps=r.dps AND (CASE WHEN o.clear_time_ms>0 THEN o.clear_time_ms ELSE 999999999 END)"
          + "<(CASE WHEN r.clear_time_ms>0 THEN r.clear_time_ms ELSE 999999999 END)) "
          + "OR (o.dps=r.dps AND (CASE WHEN o.clear_time_ms>0 THEN o.clear_time_ms ELSE 999999999 END)"
          + "=(CASE WHEN r.clear_time_ms>0 THEN r.clear_time_ms ELSE 999999999 END) "
          + "AND o.character_id<r.character_id))) "
          + "FROM rank_dps_record r "
          + "WHERE r.season_key=? AND r.stage_group_id=? AND r.character_id=? AND r.dps>0 "
          + "LIMIT 1";

  private L088_RankingArchiveSealGuard() {}

  public static void ensureSchema(Connection conn) throws SQLException {
    if (conn == null) {
      throw new IllegalArgumentException("Connection must not be null");
    }
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(SEASON_SEAL_DDL);
      stmt.execute(REWARD_CLAIM_DDL);
    }
  }

  /**
   * 在当前写事务内对指定归档赛季写入不可逆封板记录；首次封板返回 true，已封板或参数非法返回 false。
   */
  public static boolean sealSeasonOnceInTx(Connection conn, String seasonKey, long nowMs)
      throws SQLException {
    String normalizedSeason = normalizeArchiveSeasonKey(seasonKey);
    if (conn == null || normalizedSeason == null) {
      return false;
    }
    ensureSchema(conn);
    long sealedAt = nowMs > 0L ? nowMs : System.currentTimeMillis();
    String sql = "INSERT OR IGNORE INTO l088_rank_season_seal(season_key, sealed_at) VALUES(?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, normalizedSeason);
      ps.setLong(2, sealedAt);
      return ps.executeUpdate() == 1;
    }
  }

  /**
   * 在当前写事务内原子封板并归档 CURRENT 赛季快照；若目标赛季已封板则直接返回 0，拒绝任何追加写入。
   */
  public static int archiveCurrentSeasonSealedInTx(Connection conn, String seasonKey, long nowMs)
      throws SQLException {
    String normalizedSeason = normalizeArchiveSeasonKey(seasonKey);
    if (conn == null || normalizedSeason == null) {
      return 0;
    }
    RankingPersistenceService.ensureSchema(conn);
    if (!sealSeasonOnceInTx(conn, normalizedSeason, nowMs)) {
      return 0;
    }
    try (PreparedStatement ps = conn.prepareStatement(ARCHIVE_COPY_SQL)) {
      ps.setString(1, normalizedSeason);
      return ps.executeUpdate();
    }
  }

  /**
   * 在当前事务内解析最新已封板赛季，消除领奖路径跨事务选季 TOCTOU；空库或未封板时返回 null 且不建表。
   */
  public static String resolveLatestSealedSeasonInTx(Connection conn) throws SQLException {
    if (conn == null || !hasTable(conn, TABLE_SEASON_SEAL)) {
      return null;
    }
    String sql = "SELECT season_key FROM l088_rank_season_seal "
        + "WHERE season_key <> 'CURRENT' AND season_key <> '' "
        + "ORDER BY sealed_at DESC, season_key DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  /**
   * 在当前事务内核销已封板赛季指定分组与名次的唯一领奖资格；双唯一键同时防同名次双派与同角色重领。
   */
  public static boolean claimArchivedRankOnceInTx(
      Connection conn, String seasonKey, String stageGroupId, int characterId, int rank)
      throws SQLException {
    String normalizedSeason = normalizeArchiveSeasonKey(seasonKey);
    String normalizedStage = normalizeStageGroupId(stageGroupId);
    if (conn == null || normalizedSeason == null || normalizedStage == null
        || characterId <= 0 || rank <= 0) {
      return false;
    }
    ensureSchema(conn);
    if (!isSeasonSealedInTx(conn, normalizedSeason)) {
      return false;
    }
    String sql = "INSERT OR IGNORE INTO l088_rank_reward_claim("
        + "season_key, stage_group_id, character_id, claimed_rank, claimed_at) "
        + "VALUES(?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, normalizedSeason);
      ps.setString(2, normalizedStage);
      ps.setInt(3, characterId);
      ps.setInt(4, rank);
      ps.setLong(5, System.currentTimeMillis());
      return ps.executeUpdate() == 1;
    }
  }

  /**
   * 在当前事务内按原版 DPS 排序规则查询角色在指定已归档赛季与 stage_group_id 内的名次（未上榜返回 0）。
   */
  public static int queryArchivedRankInStageGroupInTx(
      Connection conn, String seasonKey, String stageGroupId, int characterId) throws SQLException {
    String normalizedSeason = normalizeArchiveSeasonKey(seasonKey);
    String normalizedStage = normalizeStageGroupId(stageGroupId);
    if (conn == null || normalizedSeason == null || normalizedStage == null || characterId <= 0) {
      return 0;
    }
    if (!hasTable(conn, "rank_dps_record")) {
      return 0;
    }
    try (PreparedStatement ps = conn.prepareStatement(ARCHIVED_STAGE_RANK_SQL)) {
      ps.setString(1, normalizedSeason);
      ps.setString(2, normalizedStage);
      ps.setInt(3, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  public static boolean isSeasonSealedInTx(Connection conn, String seasonKey) throws SQLException {
    String normalizedSeason = normalizeArchiveSeasonKey(seasonKey);
    if (conn == null || normalizedSeason == null || !hasTable(conn, TABLE_SEASON_SEAL)) {
      return false;
    }
    String sql = "SELECT 1 FROM l088_rank_season_seal WHERE season_key = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, normalizedSeason);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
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

  private static String normalizeArchiveSeasonKey(String seasonKey) {
    if (seasonKey == null || seasonKey.isBlank()) {
      return null;
    }
    String trimmed = seasonKey.trim();
    if (DEFAULT_SEASON_KEY.equalsIgnoreCase(trimmed) || trimmed.length() > MAX_KEY_LEN) {
      return null;
    }
    return KEY_PATTERN.matcher(trimmed).matches() ? trimmed : null;
  }

  private static String normalizeStageGroupId(String stageGroupId) {
    if (stageGroupId == null || stageGroupId.isBlank()) {
      return null;
    }
    String trimmed = stageGroupId.trim();
    if (trimmed.length() > MAX_KEY_LEN || !KEY_PATTERN.matcher(trimmed).matches()) {
      return null;
    }
    return trimmed;
  }
}
