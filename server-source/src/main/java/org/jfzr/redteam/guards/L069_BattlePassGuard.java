/* 【模块职责】提供战令活跃且未过期赛季的权威解析与强校验守卫，阻断超期赛季与休赛期领奖及扣款。
 * 【上游入口与下游输出】由 BattlePassRewardService.resolveActiveSeason 与 P12CashShop.purchaseBattlePass 调用；只读 battle_pass_season。
 * 【线程模型与不变量】无共享可变状态；复用调用方 SQLite 事务连接，非空表无未过期活跃赛季时严格 fail-closed，不静默回退 S1。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动到期窗口或空表初始化口径后运行 L069_CashShopGachaExploitFuzzTest 与 BattlePassRoyalAndReturnRegression。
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

/** Authoritative guard enforcing active and unexpired battle-pass season windows. */
public final class L069_BattlePassGuard {
  public static final long SEASON_DURATION_SECONDS =
      BattlePassRewardService.DEFAULT_SEASON_DURATION_SECONDS;

  private L069_BattlePassGuard() {}

  /**
   * Resolves the current active and unexpired season, or throws {@link BusinessRejectionException}
   * during off-season or after the 30-day season expiry window.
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
   * Resolves the current active and unexpired season, preserving fresh-server default S1 only when
   * {@code battle_pass_season} is absent or empty.
   */
  public static SeasonConfig resolveActiveUnexpiredSeason(Connection conn, long nowEpochSeconds)
      throws SQLException {
    if (conn == null) {
      throw new IllegalArgumentException("Database connection is required");
    }
    if (nowEpochSeconds < 0L) {
      throw new IllegalArgumentException("nowEpochSeconds must be non-negative");
    }
    if (!TradeModels.tableExists(conn, "battle_pass_season") || isSeasonTableEmpty(conn)) {
      return defaultSeason();
    }
    String sql =
        "SELECT season_id, max_step, max_grade, updated_at FROM battle_pass_season "
            + "WHERE active = 1 ORDER BY updated_at DESC, season_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      if (!rs.next()) {
        return null;
      }
      return toUnexpiredSeason(
          rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getLong(4), nowEpochSeconds);
    }
  }

  private static boolean isSeasonTableEmpty(Connection conn) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM battle_pass_season");
        ResultSet rs = ps.executeQuery()) {
      return rs.next() && rs.getInt(1) == 0;
    }
  }

  private static SeasonConfig toUnexpiredSeason(
      String seasonId, int rawMaxStep, int rawMaxGrade, long updatedAt, long nowEpochSeconds) {
    if (seasonId == null || seasonId.isBlank() || updatedAt <= 0L) {
      return null;
    }
    if (isExpired(updatedAt, nowEpochSeconds)) {
      return null;
    }
    int maxStep = Math.max(1, Math.min(rawMaxStep, BattlePassRewardService.MAX_STEP));
    int maxGrade =
        Math.max(
            BattlePassRewardService.FREE_GRADE,
            Math.min(rawMaxGrade, BattlePassRewardService.MAX_GRADE));
    return new SeasonConfig(seasonId.trim(), maxStep, maxGrade);
  }

  private static boolean isExpired(long updatedAt, long nowEpochSeconds) {
    if (updatedAt > Long.MAX_VALUE - SEASON_DURATION_SECONDS) {
      return false;
    }
    return updatedAt + SEASON_DURATION_SECONDS <= nowEpochSeconds;
  }

  private static SeasonConfig defaultSeason() {
    return new SeasonConfig(
        BattlePassRewardService.DEFAULT_SEASON,
        BattlePassRewardService.MAX_STEP,
        BattlePassRewardService.MAX_GRADE);
  }
}
