/* 【模块职责】提供战令赛季时间窗每日积分隔离守卫，阻断跨赛季历史日常积分滚存。
 * 【上游入口与下游输出】供 BattlePassRewardService.readClaimedDailyPoints 接线调用；只读 p4_daily_mission 与 battle_pass_season，不执行写操作。
 * 【线程模型与不变量】无状态纯只读守卫，调用方持有 SQLite Connection 事务；显式归一化秒/毫秒时间戳，非法窗 fail-closed 返回 0，结果安全封顶 Integer.MAX_VALUE。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改时间窗或单位归一化逻辑后运行 build.py、L069_CashShopGachaExploitFuzzTest 与 BattlePassRoyalAndReturnRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.economy.TradeModels;

/** L069 战令赛季时间窗积分隔离守卫胶囊。 */
public final class L069_BattlePassGuard {
  /** 秒级与毫秒级 Unix 时间戳分界阈值（10^11 毫秒约 1973-03-03，10^11 秒约 5138 年）。 */
  public static final long EPOCH_MILLIS_THRESHOLD = 100_000_000_000L;

  private static final long SEASON_DURATION_MILLIS =
      BattlePassRewardService.DEFAULT_SEASON_DURATION_SECONDS * 1000L;

  private static final String SUM_SEASON_POINTS_SQL =
      "SELECT COALESCE(SUM(points), 0) FROM p4_daily_mission "
          + "WHERE owner = ? AND claimed_at > 0 AND points > 0 "
          + "AND (CASE WHEN claimed_at < ? THEN claimed_at * 1000 ELSE claimed_at END) >= ? "
          + "AND (CASE WHEN claimed_at < ? THEN claimed_at * 1000 ELSE claimed_at END) < ?";

  private L069_BattlePassGuard() {}

  /** 赛季生效时间窗（左闭右开毫秒区间 [startMillis, endMillis)）。 */
  public record SeasonWindow(String seasonId, long startMillis, long endMillis) {}

  /**
   * 按显式赛季时间窗汇总角色在当季领取的日常任务积分。
   *
   * <p>时间窗为左闭右开区间 {@code [seasonStartMillis, seasonEndMillis)}；内部对输入窗口与
   * {@code p4_daily_mission.claimed_at} 统一按毫秒归一化比较，并对汇总结果安全封顶
   * {@link Integer#MAX_VALUE}。任意非法参数或缺失表均 fail-closed 返回 0。
   */
  public static int readSeasonClaimedDailyPoints(
      Connection conn, long characterId, long seasonStartMillis, long seasonEndMillis)
      throws SQLException {
    if (conn == null || characterId <= 0L) {
      return 0;
    }
    long startMillis = normalizeToMillis(seasonStartMillis);
    long endMillis = normalizeToMillis(seasonEndMillis);
    if (startMillis <= 0L || endMillis <= startMillis) {
      return 0;
    }
    if (!TradeModels.tableExists(conn, "p4_daily_mission")) {
      return 0;
    }
    try (PreparedStatement ps = conn.prepareStatement(SUM_SEASON_POINTS_SQL)) {
      ps.setLong(1, characterId);
      ps.setLong(2, EPOCH_MILLIS_THRESHOLD);
      ps.setLong(3, startMillis);
      ps.setLong(4, EPOCH_MILLIS_THRESHOLD);
      ps.setLong(5, endMillis);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? clampNonNegativeInt(rs.getObject(1)) : 0;
      }
    }
  }

  /**
   * 解析当前活跃赛季时间窗并汇总该赛季内的日常任务积分（供 1 行接线调用）。
   */
  public static int readActiveSeasonClaimedDailyPoints(Connection conn, long characterId)
      throws SQLException {
    if (conn == null || characterId <= 0L) {
      return 0;
    }
    SeasonWindow window = resolveActiveSeasonWindow(conn);
    if (window == null) {
      return 0;
    }
    return readSeasonClaimedDailyPoints(conn, characterId, window.startMillis(), window.endMillis());
  }

  /**
   * 从 {@code battle_pass_season} 解析当前活跃赛季的毫秒级时间窗。
   */
  public static SeasonWindow resolveActiveSeasonWindow(Connection conn) throws SQLException {
    if (conn == null || !TradeModels.tableExists(conn, "battle_pass_season")) {
      return null;
    }
    String sql =
        "SELECT season_id, updated_at FROM battle_pass_season "
            + "WHERE active = 1 ORDER BY updated_at DESC, season_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      if (!rs.next()) {
        return null;
      }
      return buildSeasonWindow(rs.getString(1), rs.getLong(2));
    }
  }

  /**
   * 按指定赛季 ID 解析毫秒级时间窗，用于显式校验或跨季切换对账。
   */
  public static SeasonWindow resolveSeasonWindow(Connection conn, String seasonId)
      throws SQLException {
    if (conn == null || seasonId == null || seasonId.isBlank()) {
      return null;
    }
    if (!TradeModels.tableExists(conn, "battle_pass_season")) {
      return null;
    }
    String sql = "SELECT updated_at FROM battle_pass_season WHERE season_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, seasonId.trim());
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return buildSeasonWindow(seasonId.trim(), rs.getLong(1));
      }
    }
  }

  /**
   * 将 Unix 时间戳显式归一化为毫秒，消除 {@code claimed_at} 与 {@code updated_at} 的秒/毫秒混用偏差。
   */
  public static long normalizeToMillis(long epoch) {
    if (epoch <= 0L) {
      return 0L;
    }
    if (epoch < EPOCH_MILLIS_THRESHOLD) {
      return epoch * 1000L;
    }
    return epoch;
  }

  /**
   * 按当季积分推导战令解锁步数，确保上限不越界。
   */
  public static int deriveUnlockedStep(int seasonPoints, int maxStep) {
    if (seasonPoints <= 0 || maxStep <= 0) {
      return 0;
    }
    int cappedMaxStep = Math.min(maxStep, BattlePassRewardService.MAX_STEP);
    return Math.min(cappedMaxStep, seasonPoints / BattlePassRewardService.POINTS_PER_STEP);
  }

  private static SeasonWindow buildSeasonWindow(String seasonId, long rawStart) {
    long startMillis = normalizeToMillis(rawStart);
    if (startMillis <= 0L) {
      return null;
    }
    long endMillis =
        startMillis > Long.MAX_VALUE - SEASON_DURATION_MILLIS
            ? Long.MAX_VALUE
            : startMillis + SEASON_DURATION_MILLIS;
    return new SeasonWindow(seasonId, startMillis, endMillis);
  }

  private static int clampNonNegativeInt(Object value) {
    if (!(value instanceof Number number)) {
      return 0;
    }
    if (number instanceof Double || number instanceof Float) {
      double floating = number.doubleValue();
      if (Double.isNaN(floating) || floating <= 0.0d) {
        return 0;
      }
      return floating >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) floating;
    }
    long total = number.longValue();
    if (total <= 0L) {
      return 0;
    }
    return total >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) total;
  }
}
