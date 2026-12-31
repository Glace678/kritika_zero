/* 【模块职责】提供战令赛季绑定权益键生成与按当前活跃赛季强绑定校验的守卫胶囊，阻断旧赛季永久权益跨赛季解锁。
 * 【上游入口与下游输出】供 P12CashShop.purchaseBattlePass、BattlePassRewardService.hasActivePaidEntitlement 与红队测试调用；只读 p12_cashshop_entitlement 与 battle_pass_season。
 * 【线程模型与不变量】无状态纯函数与只读 SQL 查询，可安全复用外层 BEGIN IMMEDIATE 事务连接；严格拒绝 expires_at <= 0、expires_at <= nowMillis、耗尽或跨赛季权益。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动键格式或校验 SQL 后运行 build.py、L069_CashShopGachaExploitFuzzTest_PR1350 与 BattlePassRoyalAndReturnRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;

/** Season-bound battle-pass entitlement guard capsule (L069). */
public final class L069_BattlePassGuard_PR1350 {
  public static final String KEY_PREFIX = "battle_pass:";
  private static final long MILLIS_PER_SECOND = 1000L;

  public record SeasonEntitlementSpec(String seasonId, String productKey, long expiresAtMillis) {}

  private L069_BattlePassGuard_PR1350() {}

  /**
   * Builds a season-bound battle-pass entitlement key in the form
   * {@code battle_pass:<seasonId>:<productId>}.
   */
  public static String seasonEntitlementKey(String seasonId, long productId) {
    String cleanSeason = normalizeSeasonId(seasonId);
    if (cleanSeason == null) {
      throw new IllegalArgumentException("Invalid battle pass seasonId: " + seasonId);
    }
    if (productId <= 0L) {
      throw new IllegalArgumentException("Invalid battle pass productId: " + productId);
    }
    return KEY_PREFIX + cleanSeason + ":" + productId;
  }

  /**
   * Checks whether {@code characterId} holds an active, non-permanent paid battle-pass entitlement
   * strictly bound to {@code seasonId}.
   */
  public static boolean hasActiveSeasonPaidEntitlement(
      Connection conn, long characterId, String seasonId, long nowMillis) throws SQLException {
    String cleanSeason = normalizeSeasonId(seasonId);
    if (conn == null || characterId <= 0L || cleanSeason == null || nowMillis < 0L) {
      return false;
    }
    if (!TradeModels.tableExists(conn, "p12_cashshop_entitlement")) {
      return false;
    }
    String pattern = KEY_PREFIX + escapeLike(cleanSeason) + ":%";
    String sql =
        "SELECT 1 FROM p12_cashshop_entitlement "
            + "WHERE character_id = ? "
            + "AND product_key LIKE ? ESCAPE '\\' "
            + "AND quantity > 0 "
            + "AND expires_at > 0 "
            + "AND expires_at > ? "
            + "LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, pattern);
      ps.setLong(3, nowMillis);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  /**
   * Resolves the currently active season and validates a season-bound paid entitlement for it.
   * Returns {@code false} fail-closed when no season is active.
   */
  public static boolean hasActiveCurrentSeasonPaidEntitlement(
      Connection conn, long characterId, long nowMillis) throws SQLException {
    if (conn == null || characterId <= 0L || nowMillis < 0L) {
      return false;
    }
    String activeSeasonId = BattlePassRewardService.resolveActiveSeasonId(conn);
    if (activeSeasonId == null) {
      return false;
    }
    return hasActiveSeasonPaidEntitlement(conn, characterId, activeSeasonId, nowMillis);
  }

  /**
   * Resolves the active season's entitlement key and expiry timestamp in milliseconds for purchase
   * wiring. Returns {@code null} when no active season exists or inputs are invalid.
   */
  public static SeasonEntitlementSpec resolveActiveSeasonSpec(
      P12WaveStateDao stateDao, long productId, long nowMillis) {
    if (stateDao == null || productId <= 0L || nowMillis < 0L) {
      return null;
    }
    return stateDao.runAtomic(
        false,
        conn -> {
          String activeSeasonId = BattlePassRewardService.resolveActiveSeasonId(conn);
          String cleanSeason = normalizeSeasonId(activeSeasonId);
          if (cleanSeason == null) {
            return null;
          }
          String key = seasonEntitlementKey(cleanSeason, productId);
          long expiresAt = resolveSeasonExpiresAtMillis(conn, cleanSeason, nowMillis);
          return new SeasonEntitlementSpec(cleanSeason, key, expiresAt);
        });
  }

  /**
   * Computes the battle-pass season end timestamp in epoch milliseconds from
   * {@code battle_pass_season.updated_at + DEFAULT_SEASON_DURATION_SECONDS}.
   */
  public static long resolveSeasonExpiresAtMillis(
      Connection conn, String seasonId, long nowMillis) throws SQLException {
    String cleanSeason = normalizeSeasonId(seasonId);
    if (cleanSeason == null) {
      throw new IllegalArgumentException("Invalid battle pass seasonId: " + seasonId);
    }
    long baseEpochSeconds = Math.max(0L, nowMillis / MILLIS_PER_SECOND);
    if (conn != null && TradeModels.tableExists(conn, "battle_pass_season")) {
      long configuredEpoch = readSeasonUpdatedAtSeconds(conn, cleanSeason);
      if (configuredEpoch > 0L) {
        baseEpochSeconds = configuredEpoch;
      }
    }
    long endEpochSeconds =
        Math.addExact(baseEpochSeconds, BattlePassRewardService.DEFAULT_SEASON_DURATION_SECONDS);
    return Math.multiplyExact(endEpochSeconds, MILLIS_PER_SECOND);
  }

  private static long readSeasonUpdatedAtSeconds(Connection conn, String seasonId)
      throws SQLException {
    String sql = "SELECT updated_at FROM battle_pass_season WHERE season_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, seasonId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static String normalizeSeasonId(String seasonId) {
    if (seasonId == null || seasonId.isBlank()) {
      return null;
    }
    String trimmed = seasonId.trim();
    if (trimmed.indexOf(':') >= 0 || containsWhitespace(trimmed)) {
      return null;
    }
    return trimmed;
  }

  private static boolean containsWhitespace(String text) {
    for (int i = 0; i < text.length(); i++) {
      if (Character.isWhitespace(text.charAt(i))) {
        return true;
      }
    }
    return false;
  }

  private static String escapeLike(String value) {
    StringBuilder out = new StringBuilder(value.length());
    for (int i = 0; i < value.length(); i++) {
      char ch = value.charAt(i);
      if (ch == '\\' || ch == '%' || ch == '_') {
        out.append('\\');
      }
      out.append(ch);
    }
    return out.toString();
  }
}
