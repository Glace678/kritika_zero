// 【模块职责】维护独立公会得分归属账本 l004_guild_score_attribution，固化得分瞬间 guild_id 与 achieved_at，并提供冷启动只读回退 SQL 构造。
// 【上游入口与下游输出】写入由公会 Boss/争霸结算入口调用，读取由 L004GuildRankQueryService 只读消费；不修改任何存量共享表。
// 【线程模型与不变量】建表 DDL 在事务外幂等提交；只读路径绝不建表；得分增量严格 > 0，退会换会后历史分数永不迁移。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更表结构或回退对齐逻辑后运行 L004GuildMentorIsolationTest 与 WorldBossMentorKirenosRankRegression。
package org.jfzr.expansion.l004;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;

public final class L004GuildScoreAttributionStore {
  public static final String TABLE_ATTRIBUTION = "l004_guild_score_attribution";
  public static final String TABLE_LEGACY_COMP = "p12_guild_competition";
  public static final String MODE_GUILD_BOSS = "GUILD_BOSS";
  public static final String MODE_GUILD_COMPETITION = "COMPETITION";
  public static final String MODE_GUILD_WAR_POINT = "WAR_POINT";
  public static final String DEFAULT_SEASON_KEY = "CURRENT";

  private static final Set<String> ALLOWED_INSPECT_TABLES = Set.of(
      TABLE_ATTRIBUTION,
      TABLE_LEGACY_COMP,
      "game_guild",
      "guild_member",
      "game_character",
      "account",
      "p12_mentor_binding",
      "p12_mentor_bond");

  private static final String CREATE_TABLE_SQL =
      "CREATE TABLE IF NOT EXISTS l004_guild_score_attribution ("
          + "character_id INTEGER NOT NULL,"
          + "guild_id INTEGER NOT NULL,"
          + "mode TEXT NOT NULL,"
          + "season_key TEXT NOT NULL DEFAULT 'CURRENT',"
          + "score INTEGER NOT NULL DEFAULT 0 CHECK(score >= 0),"
          + "stage_cleared INTEGER NOT NULL DEFAULT 0 CHECK(stage_cleared >= 0),"
          + "achieved_at INTEGER NOT NULL,"
          + "PRIMARY KEY (character_id, guild_id, mode, season_key))";

  private static final String CREATE_INDEX_SQL =
      "CREATE INDEX IF NOT EXISTS idx_l004_guild_attr_mode_season_guild "
          + "ON l004_guild_score_attribution(mode, season_key, guild_id)";

  private static final String UPSERT_SCORE_SQL =
      "INSERT INTO l004_guild_score_attribution("
          + "character_id, guild_id, mode, season_key, score, stage_cleared, achieved_at) "
          + "VALUES(?, ?, ?, ?, ?, ?, ?) "
          + "ON CONFLICT(character_id, guild_id, mode, season_key) DO UPDATE SET "
          + "score = score + excluded.score, "
          + "stage_cleared = MAX(stage_cleared, excluded.stage_cleared), "
          + "achieved_at = MAX(achieved_at, excluded.achieved_at)";

  private L004GuildScoreAttributionStore() {}

  /** 幂等惰性建表：必须在事务外调用，避免业务回滚撤销 DDL。 */
  public static void ensureSchema(Database database) {
    if (database == null) {
      throw new IllegalArgumentException("database must not be null");
    }
    try (Connection conn = database.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(CREATE_TABLE_SQL);
      stmt.execute(CREATE_INDEX_SQL);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to initialize l004_guild_score_attribution", failure);
    }
  }

  /** 按显式固化的 guildId 记录一次有效公会得分增量与达成时间戳。 */
  public static boolean recordScoreDelta(
      P12WaveStateDao dao,
      int characterId,
      int guildId,
      String mode,
      String seasonKey,
      long scoreDelta,
      int stageCleared,
      long achievedAt) {
    if (dao == null || characterId <= 0 || guildId <= 0 || scoreDelta <= 0L || stageCleared < 0) {
      return false;
    }
    String safeMode = normalizeMode(mode);
    String safeSeason = normalizeSeason(seasonKey);
    long ts = normalizeTimestamp(achievedAt);
    ensureSchema(dao.database());
    return dao.runAtomic(true, conn -> {
      upsertRow(conn, characterId, guildId, safeMode, safeSeason, scoreDelta, stageCleared, ts);
      return true;
    });
  }

  /** 在写事务内快照角色当前所属 guild_member.guild_id 并固化得分归属；无公会时拒绝写入。 */
  public static boolean recordScoreForCurrentGuild(
      P12WaveStateDao dao,
      int characterId,
      String mode,
      String seasonKey,
      long scoreDelta,
      int stageCleared,
      long achievedAt) {
    if (dao == null || characterId <= 0 || scoreDelta <= 0L || stageCleared < 0) {
      return false;
    }
    String safeMode = normalizeMode(mode);
    String safeSeason = normalizeSeason(seasonKey);
    long ts = normalizeTimestamp(achievedAt);
    ensureSchema(dao.database());
    return dao.runAtomic(true, conn -> {
      int guildId = findCurrentGuildId(conn, characterId);
      if (guildId <= 0) {
        return false;
      }
      upsertRow(conn, characterId, guildId, safeMode, safeSeason, scoreDelta, stageCleared, ts);
      return true;
    });
  }

  private static void upsertRow(
      Connection conn,
      int characterId,
      int guildId,
      String mode,
      String seasonKey,
      long scoreDelta,
      int stageCleared,
      long achievedAt) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(UPSERT_SCORE_SQL)) {
      ps.setInt(1, characterId);
      ps.setInt(2, guildId);
      ps.setString(3, mode);
      ps.setString(4, seasonKey);
      ps.setLong(5, scoreDelta);
      ps.setInt(6, stageCleared);
      ps.setLong(7, achievedAt);
      ps.executeUpdate();
    }
  }

  private static int findCurrentGuildId(Connection conn, int characterId) throws SQLException {
    if (!hasTable(conn, "guild_member")) {
      return 0;
    }
    String sql = "SELECT guild_id FROM guild_member WHERE character_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  /**
   * 构造只读得分来源子查询：优先读取 l004_guild_score_attribution，并对尚未写入账本的存量
   * p12_guild_competition 行执行冷启动回退对齐（强制 c.updated_at >= gm.joined_at 防跨会迁移）。
   */
  static ScoreSourcePlan buildReadOnlyScoreSource(Connection conn) throws SQLException {
    boolean hasLedger = hasTable(conn, TABLE_ATTRIBUTION);
    boolean hasLegacy = hasTable(conn, TABLE_LEGACY_COMP) && hasTable(conn, "guild_member");
    boolean hasLegacySeason = hasLegacy && hasColumn(conn, TABLE_LEGACY_COMP, "season_key");
    boolean hasJoinedAt = hasLegacy && hasColumn(conn, "guild_member", "joined_at");
    if (!hasLedger && !hasLegacy) {
      return new ScoreSourcePlan(false, false, false, false, "");
    }
    StringBuilder sql = new StringBuilder();
    if (hasLedger) {
      sql.append(
          "SELECT character_id, guild_id, score, stage_cleared, achieved_at "
              + "FROM l004_guild_score_attribution "
              + "WHERE mode = ? AND season_key = ? AND score > 0");
    }
    if (hasLegacy) {
      if (hasLedger) {
        sql.append(" UNION ALL ");
      }
      sql.append(buildLegacyFallbackSql(hasLedger, hasLegacySeason, hasJoinedAt));
    }
    return new ScoreSourcePlan(hasLedger, hasLegacy, hasLegacySeason, hasJoinedAt, sql.toString());
  }

  private static String buildLegacyFallbackSql(
      boolean hasLedger, boolean hasLegacySeason, boolean hasJoinedAt) {
    StringBuilder legacy = new StringBuilder(
        "SELECT gm.character_id, gm.guild_id, c.score, c.stage_cleared, c.updated_at AS achieved_at "
            + "FROM guild_member gm "
            + "INNER JOIN p12_guild_competition c ON c.character_id = gm.character_id "
            + "WHERE c.mode = ? AND c.score > 0");
    if (hasLegacySeason) {
      legacy.append(" AND c.season_key = ?");
    }
    if (hasJoinedAt) {
      legacy.append(" AND c.updated_at >= gm.joined_at");
    }
    if (hasLedger) {
      legacy.append(
          " AND NOT EXISTS ("
              + "SELECT 1 FROM l004_guild_score_attribution a "
              + "WHERE a.character_id = c.character_id AND a.mode = c.mode AND a.season_key = ?)");
    }
    return legacy.toString();
  }

  static int bindScoreSourceParams(
      PreparedStatement ps, int startIdx, ScoreSourcePlan plan, String mode, String seasonKey)
      throws SQLException {
    int idx = startIdx;
    if (plan.hasLedger()) {
      ps.setString(idx++, mode);
      ps.setString(idx++, seasonKey);
    }
    if (plan.hasLegacy()) {
      ps.setString(idx++, mode);
      if (plan.hasLegacySeason()) {
        ps.setString(idx++, seasonKey);
      }
      if (plan.hasLedger()) {
        ps.setString(idx++, seasonKey);
      }
    }
    return idx;
  }

  static boolean hasTable(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) > 0;
      }
    }
  }

  static boolean hasColumn(Connection conn, String tableName, String columnName) throws SQLException {
    if (!ALLOWED_INSPECT_TABLES.contains(tableName)) {
      throw new IllegalArgumentException("Unsupported table inspection: " + tableName);
    }
    try (PreparedStatement ps = conn.prepareStatement("PRAGMA table_info(" + tableName + ")");
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  public static String normalizeMode(String mode) {
    if (mode == null || mode.isBlank()) {
      return MODE_GUILD_COMPETITION;
    }
    return mode.trim().toUpperCase();
  }

  public static String normalizeSeason(String seasonKey) {
    if (seasonKey == null || seasonKey.isBlank()) {
      return DEFAULT_SEASON_KEY;
    }
    return seasonKey.trim();
  }

  private static long normalizeTimestamp(long achievedAt) {
    if (achievedAt > 0L) {
      return achievedAt;
    }
    return Instant.now().getEpochSecond();
  }

  record ScoreSourcePlan(
      boolean hasLedger,
      boolean hasLegacy,
      boolean hasLegacySeason,
      boolean hasJoinedAt,
      String sql) {
    boolean hasAnySource() {
      return hasLedger || hasLegacy;
    }
  }
}
