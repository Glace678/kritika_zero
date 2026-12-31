/* 【模块职责】为 P12ConfiguredEventService 的校园签到与幸运抽奖提供多别名规范键归一化及事务内配置开关判定。
 * 【上游入口与下游输出】供 P12ConfiguredEventService 次日单行接线及红队回归套件调用，读取 p12_event_config 并输出统一去重/配额键。
 * 【线程模型与不变量】纯静态无状态工具；resolveAllowedInTx 严格只读且绝不建表或写入；自定义显式活动键不会被合并到默认键。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更别名映射或配置回退优先级后，执行 L086_ConfiguredEventMultiKeyRaceTest 与 P12ConfiguredEventServiceRegression。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Set;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12ConfiguredEventService;

/**
 * 零冲突守卫胶囊：统一校园签到 V1/V2 与幸运抽奖兼容别名的去重/配额键，并在单事务内完成配置窗口判定。
 */
public final class L086_ConfiguredEventKeyGuard {
  public static final String SCHOOL_DEFAULT_KEY = P12ConfiguredEventService.SCHOOL_DEFAULT_KEY;
  public static final String LUCKY_DRAW_DEFAULT_KEY =
      P12ConfiguredEventService.LUCKY_DRAW_KEY_PREFIX + "default";

  public static final Set<String> COMPAT_SCHOOL_ALIASES =
      Set.of("", "Campus", "P12_SCHOOL_ATTENDANCE_DEFAULT");
  public static final Set<String> COMPAT_LUCKY_DRAW_ALIASES =
      Set.of("record", "P12_LUCKY_DRAW_DEFAULT");

  private static final String SELECT_EVENT_CONFIG_SQL =
      "SELECT enabled, start_at, end_at FROM p12_event_config WHERE event_key = ? LIMIT 1";

  private L086_ConfiguredEventKeyGuard() {}

  /**
   * 归并校园签到 V1/V2 兼容别名到统一去重键，同时保留显式配置的自定义活动键隔离性。
   */
  public static String canonicalSchoolDedupKey(boolean isV2, String rawEventId) {
    if (!isV2 || rawEventId == null || rawEventId.isBlank()) {
      return SCHOOL_DEFAULT_KEY;
    }
    if (COMPAT_SCHOOL_ALIASES.contains(rawEventId)) {
      return SCHOOL_DEFAULT_KEY;
    }
    return P12ConfiguredEventService.SCHOOL_KEY_PREFIX + rawEventId;
  }

  /**
   * 归并幸运抽奖默认兼容别名到共享配额键，同时保留显式配置的自定义活动键隔离性。
   */
  public static String canonicalLuckyDrawQuotaKey(String rawEventId) {
    if (rawEventId == null || rawEventId.isBlank()) {
      return LUCKY_DRAW_DEFAULT_KEY;
    }
    if (COMPAT_LUCKY_DRAW_ALIASES.contains(rawEventId)) {
      return LUCKY_DRAW_DEFAULT_KEY;
    }
    return P12ConfiguredEventService.LUCKY_DRAW_KEY_PREFIX + rawEventId;
  }

  /**
   * 在当前 SQLite 事务连接内按显式配置行优先判定活动开关与时间窗，消除对事务外双连接查询的依赖。
   * 优先匹配原始键（支持单别名精确关停），再匹配规范键（支持统一默认键关停），均无配置行时回退 compatAllowed。
   */
  public static boolean resolveAllowedInTx(
      Connection connection,
      String rawConfigKey,
      String canonicalConfigKey,
      boolean compatAllowed,
      long nowMillis)
      throws SQLException {
    if (connection == null) {
      return false;
    }
    boolean hasRaw = rawConfigKey != null && !rawConfigKey.isBlank();
    boolean hasCanonical = canonicalConfigKey != null && !canonicalConfigKey.isBlank();
    if (!hasRaw && !hasCanonical) {
      return false;
    }
    if (!TradeModels.tableExists(connection, "p12_event_config")) {
      return compatAllowed;
    }
    if (hasRaw) {
      Boolean rawActive = queryConfigRowActive(connection, rawConfigKey, nowMillis);
      if (rawActive != null) {
        return rawActive;
      }
    }
    if (hasCanonical && !canonicalConfigKey.equals(rawConfigKey)) {
      Boolean canonicalActive = queryConfigRowActive(connection, canonicalConfigKey, nowMillis);
      if (canonicalActive != null) {
        return canonicalActive;
      }
    }
    return compatAllowed;
  }

  private static Boolean queryConfigRowActive(
      Connection connection, String eventKey, long nowMillis) throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(SELECT_EVENT_CONFIG_SQL)) {
      stmt.setString(1, eventKey);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        boolean enabled = rows.getInt(1) != 0;
        long startAt = rows.getLong(2);
        long endAt = rows.getLong(3);
        return enabled && withinWindow(startAt, endAt, nowMillis);
      }
    }
  }

  private static boolean withinWindow(long startAt, long endAt, long nowMillis) {
    if (startAt > 0L && endAt > 0L && startAt > endAt) {
      return false;
    }
    boolean afterStart = startAt <= 0L || nowMillis >= startAt;
    boolean beforeEnd = endAt <= 0L || nowMillis <= endAt;
    return afterStart && beforeEnd;
  }
}
