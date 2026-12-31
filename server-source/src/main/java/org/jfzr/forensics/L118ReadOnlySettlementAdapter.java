// 【模块职责】以严格只读 SELECT 适配存量结算与排行表为 PARTIAL_TELEMETRY 取证样本，屏蔽奖励分伪 DPS。
// 【上游入口与下游输出】读取 stage_clear_commit、stage_settlement_run、g12_stage_wave_rank 等旧表；输出 L118StageClearSample 列表。
// 【线程模型与不变量】无状态且不持有连接；严禁任何写/DDL SQL，严禁将 g12_stage_wave_rank.dps 映射为真实伤害或 DPS。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增查询必须通过 assertReadOnlySelect 守卫并纳入 auditedQueries()；验证跑 L118StageClearOutlierDetectorTest。

package org.jfzr.forensics;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;

/**
 * 存量结算表与排行榜只读取证适配器。
 *
 * <p>严格不改写存量表结构、不创建新表、不执行任何写 SQL；对历史旧行只提取可用基础字段，
 * 显式丢弃 {@code g12_stage_wave_rank.dps}（该列由奖励分反推而非真实伤害速率），
 * 输出标记为 {@link L118StageClearSample.TelemetryCompleteness#PARTIAL_TELEMETRY} 的样本。
 */
public final class L118ReadOnlySettlementAdapter {
  private static final Pattern FORBIDDEN_SQL =
      Pattern.compile(
          "\\b(INSERT|UPDATE|DELETE|ALTER|CREATE|DROP|REPLACE|ATTACH|DETACH|VACUUM|REINDEX|PRAGMA)\\b",
          Pattern.CASE_INSENSITIVE);

  static final String SQL_TABLE_EXISTS =
      "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1";

  static final String SQL_CLEAR_COMMIT_WITH_CHAR =
      "SELECT COALESCE(gc.account_id, c.character_id) AS account_id, "
          + "c.stage_id, c.difficulty, COALESCE(gc.class_id, 0) AS class_type, "
          + "c.clear_time_sec "
          + "FROM stage_clear_commit c "
          + "LEFT JOIN game_character gc ON gc.id = c.character_id "
          + "WHERE c.clear_time_sec > 0 "
          + "ORDER BY c.committed_at DESC, c.character_id ASC "
          + "LIMIT ?";

  static final String SQL_CLEAR_COMMIT_ONLY =
      "SELECT c.character_id AS account_id, c.stage_id, c.difficulty, 0 AS class_type, "
          + "c.clear_time_sec "
          + "FROM stage_clear_commit c "
          + "WHERE c.clear_time_sec > 0 "
          + "ORDER BY c.committed_at DESC, c.character_id ASC "
          + "LIMIT ?";

  static final String SQL_SETTLEMENT_RUN_WITH_CHAR =
      "SELECT COALESCE(gc.account_id, r.character_id) AS account_id, "
          + "r.stage_id, r.difficulty, COALESCE(gc.class_id, 0) AS class_type, "
          + "c.clear_time_sec "
          + "FROM stage_settlement_run r "
          + "INNER JOIN stage_clear_commit c "
          + "ON c.character_id = r.character_id AND c.run_id = r.run_id "
          + "LEFT JOIN game_character gc ON gc.id = r.character_id "
          + "WHERE c.clear_time_sec > 0 "
          + "ORDER BY r.created_at DESC, r.character_id ASC "
          + "LIMIT ?";

  static final String SQL_SETTLEMENT_RUN_ONLY =
      "SELECT r.character_id AS account_id, r.stage_id, r.difficulty, 0 AS class_type, "
          + "c.clear_time_sec "
          + "FROM stage_settlement_run r "
          + "INNER JOIN stage_clear_commit c "
          + "ON c.character_id = r.character_id AND c.run_id = r.run_id "
          + "WHERE c.clear_time_sec > 0 "
          + "ORDER BY r.created_at DESC, r.character_id ASC "
          + "LIMIT ?";

  // 显式只读取 board_type/character_id/class_type/clear_time_ms/is_overcome，
  // 严禁读取或映射 g12_stage_wave_rank.dps 与 score_point 为真实伤害或 DPS。
  static final String SQL_WAVE_RANK_WITH_CHAR =
      "SELECT COALESCE(gc.account_id, w.character_id) AS account_id, "
          + "w.board_type, w.class_type, w.clear_time_ms, w.is_overcome "
          + "FROM g12_stage_wave_rank w "
          + "LEFT JOIN game_character gc ON gc.id = w.character_id "
          + "WHERE w.clear_time_ms > 0 "
          + "ORDER BY w.updated_at DESC, w.character_id ASC "
          + "LIMIT ?";

  static final String SQL_WAVE_RANK_ONLY =
      "SELECT w.character_id AS account_id, "
          + "w.board_type, w.class_type, w.clear_time_ms, w.is_overcome "
          + "FROM g12_stage_wave_rank w "
          + "WHERE w.clear_time_ms > 0 "
          + "ORDER BY w.updated_at DESC, w.character_id ASC "
          + "LIMIT ?";

  private static final List<String> AUDITED_QUERIES =
      List.of(
          SQL_TABLE_EXISTS,
          SQL_CLEAR_COMMIT_WITH_CHAR,
          SQL_CLEAR_COMMIT_ONLY,
          SQL_SETTLEMENT_RUN_WITH_CHAR,
          SQL_SETTLEMENT_RUN_ONLY,
          SQL_WAVE_RANK_WITH_CHAR,
          SQL_WAVE_RANK_ONLY);

  private L118ReadOnlySettlementAdapter() {}

  /** 返回本适配器使用的全部只读 SQL 语句，供审计与测试验证零写与伪 DPS 隔离。 */
  public static List<String> auditedQueries() {
    return AUDITED_QUERIES;
  }

  /** 强校验 SQL 必须为单条只读 SELECT 语句，拒绝任何写操作、DDL 或多语句拼接。 */
  public static String assertReadOnlySelect(String sql) {
    if (sql == null || sql.isBlank()) {
      throw new IllegalArgumentException("SQL must be non-blank");
    }
    String trimmed = sql.trim();
    if (!trimmed.toUpperCase(Locale.ROOT).startsWith("SELECT ")) {
      throw new IllegalArgumentException("Only read-only SELECT statements are permitted");
    }
    if (trimmed.contains(";")) {
      throw new IllegalArgumentException("Multiple SQL statements are not permitted");
    }
    if (FORBIDDEN_SQL.matcher(trimmed).find()) {
      throw new IllegalArgumentException("Write or DDL keyword detected in read-only SQL");
    }
    return trimmed;
  }

  public static List<L118StageClearSample> loadStageClearCommits(Path dbPath, int limit)
      throws SQLException {
    Objects.requireNonNull(dbPath, "dbPath");
    requirePositiveLimit(limit);
    try (Database db = Database.readOnlySnapshot(dbPath, SoloBalance.VANILLA);
        Connection conn = db.open()) {
      return loadStageClearCommits(conn, limit);
    }
  }

  public static List<L118StageClearSample> loadStageClearCommits(Connection conn, int limit)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    requirePositiveLimit(limit);
    if (!tableExists(conn, "stage_clear_commit")) {
      return List.of();
    }
    String sql =
        tableExists(conn, "game_character") ? SQL_CLEAR_COMMIT_WITH_CHAR : SQL_CLEAR_COMMIT_ONLY;
    return queryClearTimeSecTable(conn, sql, limit, "stage_clear_commit");
  }

  public static List<L118StageClearSample> loadStageSettlementRuns(Path dbPath, int limit)
      throws SQLException {
    Objects.requireNonNull(dbPath, "dbPath");
    requirePositiveLimit(limit);
    try (Database db = Database.readOnlySnapshot(dbPath, SoloBalance.VANILLA);
        Connection conn = db.open()) {
      return loadStageSettlementRuns(conn, limit);
    }
  }

  public static List<L118StageClearSample> loadStageSettlementRuns(Connection conn, int limit)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    requirePositiveLimit(limit);
    if (!tableExists(conn, "stage_settlement_run") || !tableExists(conn, "stage_clear_commit")) {
      return List.of();
    }
    String sql =
        tableExists(conn, "game_character")
            ? SQL_SETTLEMENT_RUN_WITH_CHAR
            : SQL_SETTLEMENT_RUN_ONLY;
    return queryClearTimeSecTable(conn, sql, limit, "stage_settlement_run");
  }

  public static List<L118StageClearSample> loadWaveRankSamples(Path dbPath, int limit)
      throws SQLException {
    Objects.requireNonNull(dbPath, "dbPath");
    requirePositiveLimit(limit);
    try (Database db = Database.readOnlySnapshot(dbPath, SoloBalance.VANILLA);
        Connection conn = db.open()) {
      return loadWaveRankSamples(conn, limit);
    }
  }

  public static List<L118StageClearSample> loadWaveRankSamples(Connection conn, int limit)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    requirePositiveLimit(limit);
    if (!tableExists(conn, "g12_stage_wave_rank")) {
      return List.of();
    }
    String sql =
        tableExists(conn, "game_character") ? SQL_WAVE_RANK_WITH_CHAR : SQL_WAVE_RANK_ONLY;
    List<L118StageClearSample> samples = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(assertReadOnlySelect(sql))) {
      ps.setInt(1, limit);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          L118StageClearSample sample = mapWaveRankRow(rs);
          if (sample != null) {
            samples.add(sample);
          }
        }
      }
    }
    return List.copyOf(samples);
  }

  private static List<L118StageClearSample> queryClearTimeSecTable(
      Connection conn, String sql, int limit, String sourceTag) throws SQLException {
    List<L118StageClearSample> samples = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(assertReadOnlySelect(sql))) {
      ps.setInt(1, limit);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          L118StageClearSample sample = mapClearTimeSecRow(rs, sourceTag);
          if (sample != null) {
            samples.add(sample);
          }
        }
      }
    }
    return List.copyOf(samples);
  }

  private static L118StageClearSample mapClearTimeSecRow(ResultSet rs, String sourceTag)
      throws SQLException {
    long accountId = Math.max(0L, rs.getLong(1));
    String stageId = rs.getString(2);
    String difficulty = rs.getString(3);
    int classType = Math.max(0, rs.getInt(4));
    double clearTimeSec = rs.getDouble(5);
    if (stageId == null || stageId.isBlank() || difficulty == null || difficulty.isBlank()) {
      return null;
    }
    if (!Double.isFinite(clearTimeSec) || clearTimeSec <= 0.0) {
      return null;
    }
    long clearTimeMs = Math.max(1L, Math.round(clearTimeSec * 1000.0));
    return L118StageClearSample.partialLegacy(
        accountId, stageId, difficulty, classType, clearTimeMs, sourceTag);
  }

  private static L118StageClearSample mapWaveRankRow(ResultSet rs) throws SQLException {
    long accountId = Math.max(0L, rs.getLong(1));
    String boardType = rs.getString(2);
    int classType = Math.max(0, rs.getInt(3));
    long clearTimeMs = rs.getLong(4);
    boolean overcome = rs.getInt(5) != 0;
    if (boardType == null || boardType.isBlank() || clearTimeMs <= 0L) {
      return null;
    }
    String difficulty = overcome ? "OVERCOME" : "NORMAL";
    return L118StageClearSample.partialLegacy(
        accountId, boardType, difficulty, classType, clearTimeMs, "g12_stage_wave_rank");
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(assertReadOnlySelect(SQL_TABLE_EXISTS))) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void requirePositiveLimit(int limit) {
    if (limit <= 0) {
      throw new IllegalArgumentException("limit must be positive");
    }
  }
}
