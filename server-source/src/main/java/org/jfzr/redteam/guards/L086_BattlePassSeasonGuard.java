/* 【模块职责】提供战令跨赛季日常积分时间窗过滤、按赛季隔离付费权益校验与永久哨兵 0 过期时间安全合并的纯静态守卫胶囊。
 * 【上游入口与下游输出】供 BattlePassRewardService、P12CashShop、P12EntitlementTransactions 与 WaveCharacterState 次日一行接线调用；只读 battle_pass_season 与 p4_daily_mission，读写 p12_cashshop_entitlement。
 * 【线程模型与不变量】无状态纯静态工具类，依赖调用方传入的活动 SQLite 事务连接；绝不修改既有表结构或原版战令 EXP 曲线，永久哨兵值 0 在冲突合并时始终优先于历史过期时间戳。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py、python3 server-source/test.py 及 org.jfzr.redteam.race.BattlePassEventClaimRaceTest。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.economy.TradeModels;

/**
 * Stateless drop-in guard capsule for BattlePass cross-season daily point isolation,
 * season-scoped paid entitlement checks, and permanent-sentinel (0) expiry merging.
 */
public final class L086_BattlePassSeasonGuard {
  public static final String BATTLE_PASS_KEY_PREFIX = "battle_pass:";
  public static final String ENTITLEMENT_UPSERT_EXPIRY_SQL_EXPR =
      "CASE WHEN expires_at = 0 OR excluded.expires_at = 0 THEN 0 "
          + "ELSE MAX(expires_at, excluded.expires_at) END";

  private static final long MILLIS_EPOCH_THRESHOLD = 100_000_000_000L;

  private L086_BattlePassSeasonGuard() {}

  /**
   * Sums claimed daily mission points strictly on or after the season activation timestamp in
   * {@code battle_pass_season.updated_at}. Falls back safely to {@code 0L} when the season table
   * or row is absent.
   */
  public static int readSeasonScopedDailyPoints(
      Connection conn, long characterId, String seasonId) throws SQLException {
    if (conn == null
        || characterId <= 0L
        || !TradeModels.tableExists(conn, "p4_daily_mission")) {
      return 0;
    }
    long seasonStartSec = resolveSeasonStartEpochSeconds(conn, seasonId);
    String sql =
        "SELECT COALESCE(SUM(points), 0) FROM p4_daily_mission "
            + "WHERE owner = ? AND claimed_at > 0 "
            + "AND (CASE WHEN claimed_at >= ? THEN claimed_at / 1000 ELSE claimed_at END) >= ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, MILLIS_EPOCH_THRESHOLD);
      ps.setLong(3, seasonStartSec);
      try (ResultSet rs = ps.executeQuery()) {
        long total = rs.next() ? rs.getLong(1) : 0L;
        return clampToNonNegativeInt(total);
      }
    }
  }

  /** Builds a season-isolated entitlement key {@code "battle_pass:<seasonId>:<productId>"}. */
  public static String seasonScopedProductKey(String seasonId, long productId) {
    String cleanSeason = requireCleanSeasonId(seasonId);
    if (productId <= 0L) {
      throw new IllegalArgumentException("productId must be positive: " + productId);
    }
    return BATTLE_PASS_KEY_PREFIX + cleanSeason + ":" + productId;
  }

  /**
   * Checks whether the character holds an active, non-expired paid BattlePass entitlement strictly
   * scoped to {@code seasonId} ({@code battle_pass:<seasonId>:%}).
   */
  public static boolean hasSeasonScopedPaidEntitlement(
      Connection conn, long characterId, String seasonId, long nowMillis) throws SQLException {
    if (conn == null || characterId <= 0L || seasonId == null || seasonId.isBlank()) {
      return false;
    }
    String cleanSeason = seasonId.trim();
    if (cleanSeason.indexOf(':') >= 0) {
      return false;
    }
    if (!TradeModels.tableExists(conn, "p12_cashshop_entitlement")) {
      return false;
    }
    String prefixPattern = escapeLikePrefix(BATTLE_PASS_KEY_PREFIX + cleanSeason + ":") + "%";
    String sql =
        "SELECT 1 FROM p12_cashshop_entitlement "
            + "WHERE character_id = ? AND product_key LIKE ? ESCAPE '\\' "
            + "AND quantity > 0 AND (expires_at = 0 OR expires_at > ?) LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, prefixPattern);
      ps.setLong(3, nowMillis);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  /**
   * Merges entitlement expiration timestamps while preserving sentinel {@code 0L} (permanent).
   * Negative inputs are normalized to {@code 0L} consistent with existing cashshop storage rules.
   */
  public static long mergeEntitlementExpiry(long existingExpiresAt, long incomingExpiresAt) {
    long safeExisting = Math.max(0L, existingExpiresAt);
    long safeIncoming = Math.max(0L, incomingExpiresAt);
    if (safeExisting == 0L || safeIncoming == 0L) {
      return 0L;
    }
    return Math.max(safeExisting, safeIncoming);
  }

  /**
   * Upserts a {@code p12_cashshop_entitlement} row inside the caller's transaction so that a
   * permanent sentinel {@code expiresAt = 0L} overrides any previously expired timestamp.
   */
  public static int upsertEntitlementSafeInTx(
      Connection conn,
      int characterId,
      String productKey,
      int quantityDelta,
      long expiresAt,
      long nowMillis)
      throws SQLException {
    if (conn == null) {
      throw new IllegalArgumentException("Connection is required");
    }
    if (characterId <= 0) {
      throw new IllegalArgumentException("characterId must be positive: " + characterId);
    }
    if (productKey == null || productKey.isBlank()) {
      throw new IllegalArgumentException("productKey is required");
    }
    int safeDelta = Math.max(1, quantityDelta);
    long safeExpiry = Math.max(0L, expiresAt);
    long safeNow = nowMillis > 0L ? nowMillis : System.currentTimeMillis();
    String upsertSql =
        "INSERT INTO p12_cashshop_entitlement"
            + "(character_id, product_key, quantity, expires_at, updated_at) "
            + "VALUES (?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, product_key) DO UPDATE SET "
            + "quantity = quantity + excluded.quantity, "
            + "expires_at = "
            + ENTITLEMENT_UPSERT_EXPIRY_SQL_EXPR
            + ", "
            + "updated_at = excluded.updated_at RETURNING quantity";
    try (PreparedStatement ps = conn.prepareStatement(upsertSql)) {
      ps.setInt(1, characterId);
      ps.setString(2, productKey.trim());
      ps.setInt(3, safeDelta);
      ps.setLong(4, safeExpiry);
      ps.setLong(5, safeNow);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new SQLException("Entitlement upsert did not return updated quantity");
        }
        return rs.getInt(1);
      }
    }
  }

  private static long resolveSeasonStartEpochSeconds(Connection conn, String seasonId)
      throws SQLException {
    if (seasonId == null || seasonId.isBlank()) {
      return 0L;
    }
    if (!TradeModels.tableExists(conn, "battle_pass_season")) {
      return 0L;
    }
    String sql = "SELECT updated_at FROM battle_pass_season WHERE season_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, seasonId.trim());
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return 0L;
        }
        long raw = rs.getLong(1);
        return normalizeEpochSeconds(raw);
      }
    }
  }

  private static long normalizeEpochSeconds(long rawTimestamp) {
    if (rawTimestamp <= 0L) {
      return 0L;
    }
    if (rawTimestamp >= MILLIS_EPOCH_THRESHOLD) {
      return rawTimestamp / 1000L;
    }
    return rawTimestamp;
  }

  private static int clampToNonNegativeInt(long value) {
    if (value <= 0L) {
      return 0;
    }
    if (value >= Integer.MAX_VALUE) {
      return Integer.MAX_VALUE;
    }
    return (int) value;
  }

  private static String requireCleanSeasonId(String seasonId) {
    if (seasonId == null || seasonId.isBlank()) {
      throw new IllegalArgumentException("seasonId is required");
    }
    String trimmed = seasonId.trim();
    if (trimmed.indexOf(':') >= 0) {
      throw new IllegalArgumentException("seasonId must not contain ':' : " + trimmed);
    }
    return trimmed;
  }

  private static String escapeLikePrefix(String prefix) {
    StringBuilder escaped = new StringBuilder(prefix.length());
    for (int i = 0; i < prefix.length(); i++) {
      char ch = prefix.charAt(i);
      if (ch == '\\' || ch == '%' || ch == '_') {
        escaped.append('\\');
      }
      escaped.append(ch);
    }
    return escaped.toString();
  }
}
