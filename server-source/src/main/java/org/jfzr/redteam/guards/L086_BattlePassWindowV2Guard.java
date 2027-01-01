/* 【模块职责】提供战令真实赛季窗口解析、严格付费权益校验（拒绝对零过期放行）与过期权益重购安全覆盖 UPSERT 的纯静态守卫胶囊。
 * 【上游入口与下游输出】供 BattlePassRewardService、P12EntitlementTransactions 与 WaveCharacterState 次日单行接线调用；只读 battle_pass_season 与 p4_daily_mission，读写 p12_cashshop_entitlement。
 * 【线程模型与不变量】无状态纯静态工具类，完全复用调用方事务连接；优先读取显式 started_at/ends_at 防止配置 UPDATE 静默续期，严格拒绝 expires_at<=0 战令记录，旧权益过期或新购永久时绝不被 MAX 锁死。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后在 server-source 执行 python3 build.py，并编译运行 org.jfzr.redteam.race.L086_BattlePassR4RegressionRaceTest。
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
 * L086 战令赛季窗口与权益覆盖防线胶囊（V2）。
 *
 * <p>用于修复提交 {@code c76e293b7} 引入的三类核心缺陷：
 * 1. {@code BattlePassRewardService.resolveActiveSeason} 丢弃 {@code started_at}/{@code ends_at} 并硬编码宽窗口；
 * 2. {@code hasActivePaidEntitlement} 放行 {@code expires_at = 0} 打破 {@code BattlePassRoyalAndReturnRegression:L152}；
 * 3. {@code P12EntitlementTransactions.upsertEntitlementInTx} 的 {@code MAX} 公式导致历史过期权益重购被永久锁死。
 */
public final class L086_BattlePassWindowV2Guard {
  public static final String BATTLE_PASS_KEY_PREFIX = "battle_pass:";
  public static final long DEFAULT_SEASON_DURATION_SECONDS =
      BattlePassRewardService.DEFAULT_SEASON_DURATION_SECONDS;

  /**
   * 权益冲突覆盖 SQL 表达式：新购永久（0）直接覆盖为 0；旧记录已过期（{@code expires_at <= excluded.updated_at}）
   * 直接采用新 {@code excluded.expires_at}；双方均未过期时保留较大截止时间。
   */
  public static final String ENTITLEMENT_OVERWRITE_EXPIRY_SQL_EXPR =
      "CASE WHEN excluded.expires_at = 0 THEN 0 "
          + "WHEN expires_at <= excluded.updated_at THEN excluded.expires_at "
          + "ELSE MAX(expires_at, excluded.expires_at) END";

  private static final long MILLIS_EPOCH_THRESHOLD = 100_000_000_000L;

  private L086_BattlePassWindowV2Guard() {}

  /**
   * 在当前事务内解析活跃且未过期的战令赛季窗口，不存在或已过期时抛出业务拒绝异常。
   */
  public static SeasonConfig requireActiveSeasonWindow(Connection conn, long nowEpochSeconds)
      throws SQLException {
    SeasonConfig active = resolveActiveSeasonWindow(conn, nowEpochSeconds);
    if (active == null) {
      throw new BusinessRejectionException("当前无活跃且未过期的战令赛季");
    }
    return active;
  }

  /**
   * 在当前事务内解析 {@code battle_pass_season(started_at, ends_at, updated_at)}。
   *
   * <p>优先使用显式 {@code started_at}/{@code ends_at}；仅在旧表缺失窗口列或列值缺失时回退 {@code updated_at}，
   * 杜绝因配置 {@code UPDATE} 刷新 {@code updated_at} 而静默续期 30 天；并严格校验 {@code nowEpochSeconds < endsAt}。
   */
  public static SeasonConfig resolveActiveSeasonWindow(Connection conn, long nowEpochSeconds)
      throws SQLException {
    if (conn == null) {
      throw new IllegalArgumentException("数据库连接不能为空");
    }
    if (nowEpochSeconds < 0L) {
      throw new IllegalArgumentException("当前纪元秒不能为负数: " + nowEpochSeconds);
    }
    if (!TradeModels.tableExists(conn, "battle_pass_season") || isSeasonTableEmpty(conn)) {
      return buildDefaultFreshSeason(nowEpochSeconds);
    }
    boolean hasWindowCols = hasSeasonWindowColumns(conn);
    String sql =
        hasWindowCols
            ? "SELECT season_id, max_step, max_grade, started_at, ends_at, updated_at "
                + "FROM battle_pass_season WHERE active = 1 "
                + "ORDER BY updated_at DESC, season_id DESC LIMIT 1"
            : "SELECT season_id, max_step, max_grade, updated_at "
                + "FROM battle_pass_season WHERE active = 1 "
                + "ORDER BY updated_at DESC, season_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      if (!rs.next()) {
        return null;
      }
      return parseSeasonRow(rs, hasWindowCols, nowEpochSeconds);
    }
  }

  /**
   * 仅汇总落在 {@code [season.startEpochSeconds(), season.endEpochSeconds())} 真实窗口内的每日任务积分。
   */
  public static int readWindowedDailyPoints(
      Connection conn, long characterId, SeasonConfig season) throws SQLException {
    if (conn == null
        || characterId <= 0L
        || season == null
        || !TradeModels.tableExists(conn, "p4_daily_mission")) {
      return 0;
    }
    long windowStart = Math.max(1L, season.startEpochSeconds());
    long windowEnd = season.endEpochSeconds();
    if (windowEnd <= windowStart) {
      return 0;
    }
    String sql =
        "SELECT COALESCE(SUM(points), 0) FROM p4_daily_mission "
            + "WHERE owner = ? AND claimed_at > 0 "
            + "AND (CASE WHEN claimed_at >= ? THEN claimed_at / 1000 ELSE claimed_at END) >= ? "
            + "AND (CASE WHEN claimed_at >= ? THEN claimed_at / 1000 ELSE claimed_at END) < ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, MILLIS_EPOCH_THRESHOLD);
      ps.setLong(3, windowStart);
      ps.setLong(4, MILLIS_EPOCH_THRESHOLD);
      ps.setLong(5, windowEnd);
      try (ResultSet rs = ps.executeQuery()) {
        long total = rs.next() ? rs.getLong(1) : 0L;
        return clampToNonNegativeInt(total);
      }
    }
  }

  /**
   * 严格校验角色是否持有指定赛季的有效付费战令权益。
   *
   * <p>按 {@code battle_pass:<seasonId>} 作用域过滤（支持精确键与 {@code battle_pass:<seasonId>:%} 子键），
   * 并强制拒绝 {@code expires_at <= 0} 与 {@code expires_at <= nowMillis} 的记录。
   */
  public static boolean hasStrictActivePaidEntitlement(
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
    String exactKey = BATTLE_PASS_KEY_PREFIX + cleanSeason;
    String prefixPattern = escapeLikeLiteral(exactKey + ":") + "%";
    String sql =
        "SELECT 1 FROM p12_cashshop_entitlement "
            + "WHERE character_id = ? "
            + "AND (product_key LIKE ? ESCAPE '\\' OR product_key = ?) "
            + "AND quantity > 0 AND expires_at > 0 AND expires_at > ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, prefixPattern);
      ps.setString(3, exactKey);
      ps.setLong(4, nowMillis);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  /**
   * 纯函数计算权益重购后的目标截止时间：
   * 新购为永久（0）直接返回 0；旧记录已过期（{@code existing <= nowMillis}）直接采用新截止时间；
   * 否则返回两者较大值以保留更长有效期限。
   */
  public static long mergeEntitlementExpiry(
      long existingExpiresAt, long incomingExpiresAt, long nowMillis) {
    long safeExisting = Math.max(0L, existingExpiresAt);
    long safeIncoming = Math.max(0L, incomingExpiresAt);
    if (safeIncoming == 0L) {
      return 0L;
    }
    if (safeExisting <= nowMillis) {
      return safeIncoming;
    }
    return Math.max(safeExisting, safeIncoming);
  }

  /**
   * 事务内安全覆盖写入 {@code p12_cashshop_entitlement}，避免历史过期记录被 {@code MAX} 锁死。
   */
  public static int upsertEntitlementOverwriteInTx(
      Connection conn,
      int characterId,
      String productKey,
      int quantityDelta,
      long expiresAt,
      long nowMillis)
      throws SQLException {
    if (conn == null) {
      throw new IllegalArgumentException("数据库连接不能为空");
    }
    if (characterId <= 0) {
      throw new IllegalArgumentException("角色编号必须为正整数: " + characterId);
    }
    if (productKey == null || productKey.isBlank()) {
      throw new IllegalArgumentException("权益商品键不能为空");
    }
    int safeDelta = Math.max(1, quantityDelta);
    long safeExpiry = Math.max(0L, expiresAt);
    long safeNow = nowMillis > 0L ? nowMillis : System.currentTimeMillis();
    String upsertSql =
        "INSERT INTO p12_cashshop_entitlement"
            + "(character_id, product_key, quantity, expires_at, updated_at) "
            + "VALUES (?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, product_key) DO UPDATE SET "
            + "quantity = MIN(2147483647, MAX(0, quantity) + excluded.quantity), "
            + "expires_at = "
            + ENTITLEMENT_OVERWRITE_EXPIRY_SQL_EXPR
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
          throw new SQLException("权益覆盖写入未返回更新后数量");
        }
        return rs.getInt(1);
      }
    }
  }

  private static SeasonConfig parseSeasonRow(
      ResultSet rs, boolean hasWindowCols, long nowEpochSeconds) throws SQLException {
    String seasonId = rs.getString(1);
    int rawMaxStep = rs.getInt(2);
    int rawMaxGrade = rs.getInt(3);
    long rawStarted = hasWindowCols ? rs.getLong(4) : 0L;
    long rawEnds = hasWindowCols ? rs.getLong(5) : 0L;
    long rawUpdated = hasWindowCols ? rs.getLong(6) : rs.getLong(4);
    if (seasonId == null || seasonId.isBlank()) {
      return null;
    }
    long startedAt = resolveWindowStart(rawStarted, rawUpdated);
    if (startedAt <= 0L) {
      return null;
    }
    long endsAt = resolveWindowEnd(rawEnds, startedAt);
    if (endsAt <= startedAt || nowEpochSeconds >= endsAt) {
      return null;
    }
    int maxStep = Math.max(1, Math.min(rawMaxStep, BattlePassRewardService.MAX_STEP));
    int maxGrade =
        Math.max(
            BattlePassRewardService.FREE_GRADE,
            Math.min(rawMaxGrade, BattlePassRewardService.MAX_GRADE));
    return new SeasonConfig(seasonId.trim(), maxStep, maxGrade, startedAt, endsAt);
  }

  private static long resolveWindowStart(long rawStartedAt, long rawUpdatedAt) {
    long startedAt = normalizeEpochSeconds(rawStartedAt);
    if (startedAt > 0L) {
      return startedAt;
    }
    return normalizeEpochSeconds(rawUpdatedAt);
  }

  private static long resolveWindowEnd(long rawEndsAt, long startedAt) {
    long endsAt = normalizeEpochSeconds(rawEndsAt);
    if (endsAt > 0L) {
      return endsAt;
    }
    return safeAdd(startedAt, DEFAULT_SEASON_DURATION_SECONDS);
  }

  private static SeasonConfig buildDefaultFreshSeason(long nowEpochSeconds) {
    long endsAt = safeAdd(nowEpochSeconds, DEFAULT_SEASON_DURATION_SECONDS);
    return new SeasonConfig(
        BattlePassRewardService.DEFAULT_SEASON,
        BattlePassRewardService.MAX_STEP,
        BattlePassRewardService.MAX_GRADE,
        1L,
        endsAt);
  }

  private static boolean hasSeasonWindowColumns(Connection conn) throws SQLException {
    return TradeModels.columnExists(conn, "battle_pass_season", "started_at")
        && TradeModels.columnExists(conn, "battle_pass_season", "ends_at");
  }

  private static boolean isSeasonTableEmpty(Connection conn) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM battle_pass_season");
        ResultSet rs = ps.executeQuery()) {
      return rs.next() && rs.getInt(1) == 0;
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

  private static long safeAdd(long base, long delta) {
    if (base > Long.MAX_VALUE - delta) {
      return Long.MAX_VALUE;
    }
    return base + delta;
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

  private static String escapeLikeLiteral(String raw) {
    StringBuilder escaped = new StringBuilder(raw.length());
    for (int i = 0; i < raw.length(); i++) {
      char ch = raw.charAt(i);
      if (ch == '\\' || ch == '%' || ch == '_') {
        escaped.append('\\');
      }
      escaped.append(ch);
    }
    return escaped.toString();
  }
}
