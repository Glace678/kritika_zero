/* 【模块职责】统一战令活跃赛季起止时间窗解析与到期判活守卫，优先使用 started_at/ends_at 并兼容缺列旧表回退 updated_at+30 天。
 * 【上游入口与下游输出】供 BattlePassRewardService.resolveActiveSeason(L533) 与 P12CashShop.purchaseBattlePass(L1075) 1 行替换接入；只读 battle_pass_season。
 * 【线程模型与不变量】无状态纯函数，复用调用方 SQLite 连接；非空表无活跃赛季或 endEpochSeconds <= nowEpochSeconds 一律 fail-closed，仅缺表/空表回退默认 S1。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动后执行 python3 server-source/build.py 并运行 org.jfzr.redteam.fuzz.L069_BattlePassSeasonWindowTest。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.BattlePassRewardService;
import org.jfzr.feature.BattlePassRewardService.SeasonConfig;

/**
 * Unified season-window guard capsule for L069 battle pass season resolution and expiry checks.
 *
 * <p>Reads {@code started_at} and {@code ends_at} when present (falling back to {@code updated_at}
 * and {@code startEpoch + 30d} for legacy schemas), constructs the full 5-argument {@link
 * SeasonConfig}, and strictly rejects expired seasons where {@code endEpochSeconds <=
 * nowEpochSeconds}.
 */
public final class L069_BattlePassSeasonWindowGuard {
  public static final long SEASON_DURATION_SECONDS =
      BattlePassRewardService.DEFAULT_SEASON_DURATION_SECONDS;

  private static final String TABLE_SEASON = "battle_pass_season";

  private L069_BattlePassSeasonWindowGuard() {}

  /**
   * Resolves the current active and unexpired season with its authoritative window, or throws
   * {@link BusinessRejectionException} during off-season or once {@code endEpochSeconds <=
   * nowEpochSeconds}.
   */
  public static SeasonConfig requireActiveUnexpiredSeason(Connection conn, long nowEpochSeconds)
      throws SQLException {
    SeasonConfig active = resolveActiveUnexpiredSeason(conn, nowEpochSeconds);
    if (active == null) {
      throw new BusinessRejectionException("No active unexpired battle pass season");
    }
    return active;
  }

  /**
   * Resolves the current active and unexpired season as a 5-argument {@link SeasonConfig}.
   * Preserves fresh-server default {@code S1} only when {@code battle_pass_season} is absent or
   * empty.
   */
  public static SeasonConfig resolveActiveUnexpiredSeason(Connection conn, long nowEpochSeconds)
      throws SQLException {
    if (conn == null) {
      throw new IllegalArgumentException("Database connection is required");
    }
    if (nowEpochSeconds < 0L) {
      throw new IllegalArgumentException("nowEpochSeconds must be non-negative");
    }
    if (!TradeModels.tableExists(conn, TABLE_SEASON) || isSeasonTableEmpty(conn)) {
      return defaultSeason();
    }
    String sql = buildActiveSeasonQuery(conn);
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      if (!rs.next()) {
        return null;
      }
      return toUnexpiredSeason(
          rs.getString(1),
          rs.getInt(2),
          rs.getInt(3),
          rs.getLong(4),
          rs.getLong(5),
          rs.getLong(6),
          nowEpochSeconds);
    }
  }

  private static String buildActiveSeasonQuery(Connection conn) throws SQLException {
    boolean hasStartedAt = TradeModels.columnExists(conn, TABLE_SEASON, "started_at");
    boolean hasEndsAt = TradeModels.columnExists(conn, TABLE_SEASON, "ends_at");
    String startedExpr = hasStartedAt ? "COALESCE(started_at, 0)" : "0";
    String endsExpr = hasEndsAt ? "COALESCE(ends_at, 0)" : "0";
    return "SELECT season_id, max_step, max_grade, "
        + startedExpr
        + ", "
        + endsExpr
        + ", COALESCE(updated_at, 0) FROM "
        + TABLE_SEASON
        + " WHERE active = 1 ORDER BY updated_at DESC, season_id DESC LIMIT 1";
  }

  private static boolean isSeasonTableEmpty(Connection conn) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM " + TABLE_SEASON);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() && rs.getInt(1) == 0;
    }
  }

  private static SeasonConfig toUnexpiredSeason(
      String seasonId,
      int rawMaxStep,
      int rawMaxGrade,
      long startedAt,
      long endsAt,
      long updatedAt,
      long nowEpochSeconds) {
    if (seasonId == null || seasonId.isBlank()) {
      return null;
    }
    long startEpoch = resolveWindowStart(startedAt, updatedAt);
    if (startEpoch <= 0L) {
      return null;
    }
    long endEpoch = resolveWindowEnd(endsAt, startEpoch);
    if (endEpoch <= startEpoch || endEpoch <= nowEpochSeconds) {
      return null;
    }
    int maxStep = Math.max(1, Math.min(rawMaxStep, BattlePassRewardService.MAX_STEP));
    int maxGrade =
        Math.max(
            BattlePassRewardService.FREE_GRADE,
            Math.min(rawMaxGrade, BattlePassRewardService.MAX_GRADE));
    return new SeasonConfig(seasonId.trim(), maxStep, maxGrade, startEpoch, endEpoch);
  }

  private static long resolveWindowStart(long startedAt, long updatedAt) {
    if (startedAt > 0L) {
      return startedAt;
    }
    if (updatedAt > 0L) {
      return updatedAt;
    }
    return 0L;
  }

  private static long resolveWindowEnd(long endsAt, long startEpoch) {
    if (endsAt > 0L) {
      return endsAt;
    }
    if (startEpoch > Long.MAX_VALUE - SEASON_DURATION_SECONDS) {
      return Long.MAX_VALUE;
    }
    return startEpoch + SEASON_DURATION_SECONDS;
  }

  private static SeasonConfig defaultSeason() {
    return new SeasonConfig(
        BattlePassRewardService.DEFAULT_SEASON,
        BattlePassRewardService.MAX_STEP,
        BattlePassRewardService.MAX_GRADE);
  }
}
