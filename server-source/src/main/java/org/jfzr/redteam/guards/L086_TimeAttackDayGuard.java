/* 【模块职责】封装 TimeAttack 分日兼容态编解码、单调营业日写入保护与 06:00 CST 当日在线资格守卫。
 * 【上游入口与下游输出】供 P12PreventLeavingTimeAttackStore/Service 一行接线调用，读写 p12_progression_state 而不改动表结构。
 * 【线程模型与不变量】纯静态无状态方法，SQL 复用调用方事务连接；兼容态仅接受严格匹配当日的 YYYY-MM-DD:<STATE> 记录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更编解码或日切逻辑后运行 org.jfzr.redteam.race.L086_TimeAttackRaceTest。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12PreventLeavingTimeAttackService;

/**
 * 零冲突 TimeAttack 分日兼容态守卫胶囊。
 *
 * <p>在不修改任何既有 schema 的前提下，将 {@code p12_progression_state.state_value} 编码为 {@code
 * "<businessDayCst>:<stateValue>"}，并在写入时强制营业日单调递增，同时将在线资格截断到当前 06:00 CST 营业日起点。
 */
public final class L086_TimeAttackDayGuard {
  public static final String STATE_KEY_COMPAT = P12PreventLeavingTimeAttackService.STATE_KEY_COMPAT;
  private static final String TABLE_PROGRESSION = "p12_progression_state";
  private static final ZoneId CST_ZONE = ZoneId.of("Asia/Shanghai");
  private static final LocalTime BUSINESS_DAY_CUT = LocalTime.of(6, 0);
  private static final long BUSINESS_DAY_CUT_HOURS = 6L;
  private static final char DAY_STATE_SEPARATOR = ':';
  private static final int ISO_DATE_LENGTH = 10;

  private static final String SELECT_COMPAT_SQL = """
      SELECT state_value, updated_at
      FROM p12_progression_state
      WHERE character_id = ? AND state_key = ?
      """;

  private static final String UPSERT_COMPAT_SQL = """
      INSERT INTO p12_progression_state (
        character_id, state_key, state_value, level_value, updated_at)
      VALUES (?, ?, ?, ?, ?)
      ON CONFLICT(character_id, state_key) DO UPDATE SET
        state_value = excluded.state_value,
        level_value = excluded.level_value,
        updated_at = excluded.updated_at
      """;

  private L086_TimeAttackDayGuard() {}

  /** 将营业日与状态值编码为 {@code "<businessDayCst>:<stateValue>"}。 */
  public static String encodeDayScopedCompat(String businessDayCst, String stateValue) {
    if (!isIsoBusinessDay(businessDayCst)) {
      throw new IllegalArgumentException("invalid businessDayCst: " + businessDayCst);
    }
    if (stateValue == null
        || stateValue.isBlank()
        || stateValue.indexOf(DAY_STATE_SEPARATOR) >= 0) {
      throw new IllegalArgumentException("invalid time attack compat state: " + stateValue);
    }
    return businessDayCst + DAY_STATE_SEPARATOR + stateValue.trim();
  }

  /**
   * 仅当兼容态具有合法日期前缀且严格等于 {@code expectedBusinessDayCst} 时返回状态值；
   * 对无日期前缀的遗留旧值或前一日记录一律返回空字符串 {@code ""}。
   */
  public static String extractStateForBusinessDay(
      String rawCompatValue, String expectedBusinessDayCst) {
    if (rawCompatValue == null || rawCompatValue.isBlank()) {
      return "";
    }
    if (!isIsoBusinessDay(expectedBusinessDayCst)) {
      return "";
    }
    int sep = rawCompatValue.indexOf(DAY_STATE_SEPARATOR);
    if (sep != ISO_DATE_LENGTH) {
      return "";
    }
    String storedDay = rawCompatValue.substring(0, sep);
    if (!isIsoBusinessDay(storedDay) || !expectedBusinessDayCst.equals(storedDay)) {
      return "";
    }
    String state = rawCompatValue.substring(sep + 1).trim();
    return state.isEmpty() ? "" : state;
  }

  /**
   * 单调营业日兼容态写入：写入前读取已存兼容态的营业日前缀（若无前缀则回退解析 {@code updated_at} 对应营业日），
   * 仅当 {@code businessDayCst >= existingBusinessDay} 时执行写入并返回 {@code true}；否则拒绝覆写并返回 {@code false}。
   */
  public static boolean syncCompatMonotonic(
      Connection conn,
      int characterId,
      String businessDayCst,
      String stateValue,
      int levelValue,
      long nowMillis)
      throws SQLException {
    if (conn == null || characterId <= 0) {
      throw new IllegalArgumentException("invalid connection or characterId");
    }
    String encoded = encodeDayScopedCompat(businessDayCst, stateValue);
    if (!TradeModels.tableExists(conn, TABLE_PROGRESSION)) {
      return false;
    }
    String existingDay = queryExistingBusinessDay(conn, characterId);
    if (existingDay != null && businessDayCst.compareTo(existingDay) < 0) {
      return false;
    }
    try (PreparedStatement statement = conn.prepareStatement(UPSERT_COMPAT_SQL)) {
      statement.setInt(1, characterId);
      statement.setString(2, STATE_KEY_COMPAT);
      statement.setString(3, encoded);
      statement.setInt(4, levelValue);
      statement.setLong(5, nowMillis);
      statement.executeUpdate();
    }
    return true;
  }

  /**
   * 按当前营业日起点截断有效在线起点，判定当日在线时长是否达到 {@code requiredQualifyMs}。
   */
  public static boolean isDayScopedOnlineQualified(
      long connectedAtMs,
      long nowMillis,
      long currentBusinessDayStartMs,
      long requiredQualifyMs) {
    if (connectedAtMs <= 0L || requiredQualifyMs < 0L) {
      return false;
    }
    long effectiveStartMs = Math.max(connectedAtMs, currentBusinessDayStartMs);
    return nowMillis >= effectiveStartMs && (nowMillis - effectiveStartMs) >= requiredQualifyMs;
  }

  /** 基于 {@code Asia/Shanghai} 与 {@code 06:00} 营业日切分点计算当前营业日起始毫秒时间戳。 */
  public static long businessDayStartMillisCst(long nowMillis) {
    LocalDate businessDay = businessDayLocalDateCst(nowMillis);
    return businessDay.atTime(BUSINESS_DAY_CUT).atZone(CST_ZONE).toInstant().toEpochMilli();
  }

  private static String queryExistingBusinessDay(Connection conn, int characterId)
      throws SQLException {
    try (PreparedStatement statement = conn.prepareStatement(SELECT_COMPAT_SQL)) {
      statement.setInt(1, characterId);
      statement.setString(2, STATE_KEY_COMPAT);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return resolveStoredBusinessDay(rows.getString(1), rows.getLong(2));
      }
    }
  }

  private static String resolveStoredBusinessDay(String rawCompatValue, long updatedAtMillis) {
    if (rawCompatValue != null && rawCompatValue.indexOf(DAY_STATE_SEPARATOR) == ISO_DATE_LENGTH) {
      String prefix = rawCompatValue.substring(0, ISO_DATE_LENGTH);
      if (isIsoBusinessDay(prefix)) {
        return prefix;
      }
    }
    if (updatedAtMillis > 0L) {
      return businessDayLocalDateCst(updatedAtMillis).toString();
    }
    return null;
  }

  private static LocalDate businessDayLocalDateCst(long epochMillis) {
    return Instant.ofEpochMilli(epochMillis)
        .atZone(CST_ZONE)
        .minusHours(BUSINESS_DAY_CUT_HOURS)
        .toLocalDate();
  }

  private static boolean isIsoBusinessDay(String value) {
    if (value == null || value.length() != ISO_DATE_LENGTH) {
      return false;
    }
    if (value.charAt(4) != '-' || value.charAt(7) != '-') {
      return false;
    }
    try {
      LocalDate.parse(value);
      return true;
    } catch (DateTimeParseException invalid) {
      return false;
    }
  }
}
