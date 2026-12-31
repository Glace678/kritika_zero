/* 【模块职责】提供事务内单调时钟快照、p12_event_config 窗口原子复查、单调业务日防倒填与过期判定守卫。
 * 【上游入口与下游输出】供 P12 活动、战令与登录发放服务在 runAtomic 持锁后单行调用，依托 P12EventConfigStore 与 DailyGrants 派生一致时间基。
 * 【线程模型与不变量】无内部可变状态；单调高水位委托 P12EventConfigStore.monotonicNowMillis 推进；所有校验仅复用当前写事务 Connection，拒绝时抛 BusinessRejectionException 触发回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改窗口判定、日切边界或标识符校验后，运行 L086_EventWindowToctouRaceTest 与 P12ConfiguredEventServiceRegression。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import java.util.regex.Pattern;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.P12EventConfigStore;

/**
 * In-transaction monotonic clock, event-window re-check, and monotonic business-day guard capsule.
 */
public final class L086_InTxClockWindowGuard {
  private static final ZoneId CST = ZoneId.of("Asia/Shanghai");
  private static final Pattern SQL_IDENTIFIER = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]*$");
  private static final String TABLE_EVENT_CONFIG = "p12_event_config";
  private static final String SQL_HAS_CONFIG_ROW =
      "SELECT 1 FROM p12_event_config WHERE event_key = ? LIMIT 1";

  /** Immutable clock snapshot captured once inside a write transaction. */
  public record TxClockSnapshot(
      long monotonicNowMillis,
      Instant instant,
      LocalDate businessDay,
      LocalDateTime localStamp) {
    public TxClockSnapshot {
      Objects.requireNonNull(instant, "instant");
      Objects.requireNonNull(businessDay, "businessDay");
      Objects.requireNonNull(localStamp, "localStamp");
    }

    /** Returns ISO-8601 business day string ({@code yyyy-MM-dd}) derived from the snapshot. */
    public String businessDayKey() {
      return businessDay.toString();
    }

    /** Returns monotonic epoch seconds derived from {@link #monotonicNowMillis}. */
    public long epochSeconds() {
      return monotonicNowMillis / 1000L;
    }
  }

  private L086_InTxClockWindowGuard() {}

  /**
   * Captures a single monotonic clock snapshot using {@link Clock#systemUTC()} inside the active
   * write transaction.
   */
  public static TxClockSnapshot captureInTx() {
    return captureInTx(Clock.systemUTC());
  }

  /**
   * Captures a single monotonic clock snapshot from {@code clock} inside the active write
   * transaction. Advances {@link P12EventConfigStore#monotonicNowMillis(long)} once and derives
   * {@link Instant}, {@link DailyGrants#businessDay(Instant)}, and CST {@link LocalDateTime} from
   * that exact millisecond value to eliminate split clock reads and clock rollback.
   */
  public static TxClockSnapshot captureInTx(Clock clock) {
    long rawMillis = Objects.requireNonNull(clock, "clock").millis();
    long monotonicMillis = P12EventConfigStore.monotonicNowMillis(rawMillis);
    Instant instant = Instant.ofEpochMilli(monotonicMillis);
    LocalDate businessDay = DailyGrants.businessDay(instant);
    LocalDateTime localStamp = LocalDateTime.ofInstant(instant, CST);
    return new TxClockSnapshot(monotonicMillis, instant, businessDay, localStamp);
  }

  /**
   * Atomically checks on the active transaction {@code connection} whether {@code configKey} is
   * allowed at {@code monotonicNowMillis}, falling back to {@code defaultCompatAllowed} only when
   * no row exists in {@code p12_event_config}.
   */
  public static boolean isEventAllowedInTx(
      Connection connection,
      String configKey,
      boolean defaultCompatAllowed,
      long monotonicNowMillis)
      throws SQLException {
    if (connection == null || configKey == null || configKey.isBlank()) {
      return false;
    }
    if (!TradeModels.tableExists(connection, TABLE_EVENT_CONFIG)) {
      return defaultCompatAllowed;
    }
    if (!hasConfigRowInTx(connection, configKey)) {
      return defaultCompatAllowed;
    }
    return P12EventConfigStore.isEventActiveInTx(connection, configKey, monotonicNowMillis);
  }

  /**
   * Atomically verifies inside the active write transaction that {@code configKey} is allowed at
   * {@code monotonicNowMillis}. Throws {@link BusinessRejectionException} to roll back the
   * transaction if the event is disabled, expired, or unregistered without compat fallback.
   */
  public static void requireEventAllowedInTx(
      Connection connection,
      String configKey,
      boolean defaultCompatAllowed,
      long monotonicNowMillis,
      String rejectMessage)
      throws SQLException {
    if (!isEventAllowedInTx(connection, configKey, defaultCompatAllowed, monotonicNowMillis)) {
      throw new BusinessRejectionException(
          effectiveRejectMessage(rejectMessage, "inactive or unregistered event: " + configKey));
    }
  }

  /**
   * Enforces strictly monotonic attendance business day ({@code businessDay.isAfter(lastDate)}) on
   * {@code table} inside the active transaction, matching {@code P12AttendanceRouletteService} L317
   * to prevent cross-day backfill and same-day duplicate claims.
   */
  public static void requireMonotonicBusinessDay(
      Connection connection,
      String table,
      String ownerColumn,
      long ownerId,
      String eventColumn,
      String eventValue,
      String dayColumn,
      LocalDate businessDay,
      String rejectMessage)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    Objects.requireNonNull(businessDay, "businessDay");
    if (ownerId <= 0L) {
      throw new BusinessRejectionException(
          effectiveRejectMessage(rejectMessage, "invalid attendance owner id"));
    }
    String safeTable = requireSqlIdentifier(table, "table");
    String safeOwnerColumn = requireSqlIdentifier(ownerColumn, "ownerColumn");
    String safeDayColumn = requireSqlIdentifier(dayColumn, "dayColumn");
    boolean hasEventScope = eventColumn != null && !eventColumn.isBlank();
    String safeEventColumn =
        hasEventScope ? requireSqlIdentifier(eventColumn, "eventColumn") : null;
    if (hasEventScope && eventValue == null) {
      throw new IllegalArgumentException("eventValue must not be null when eventColumn is set");
    }
    if (!TradeModels.tableExists(connection, safeTable)) {
      return;
    }
    String rawMaxDay =
        queryMaxBusinessDayInTx(
            connection,
            safeTable,
            safeOwnerColumn,
            ownerId,
            safeEventColumn,
            eventValue,
            safeDayColumn);
    if (rawMaxDay == null || rawMaxDay.isBlank()) {
      return;
    }
    LocalDate lastDate = parseBusinessDayStrict(safeTable, safeDayColumn, rawMaxDay);
    if (!businessDay.isAfter(lastDate)) {
      throw new BusinessRejectionException(
          effectiveRejectMessage(
              rejectMessage,
              "non-monotonic business day: " + businessDay + " <= " + lastDate));
    }
  }

  /**
   * Checks inside the active transaction whether a deadline {@code expireAtMillis} has not yet
   * expired relative to {@code snap}. Non-positive deadlines ({@code <= 0}) are treated as
   * unbounded, matching {@code P12PreventLeavingTimeAttackService} and {@code P12EventConfigStore}.
   */
  public static boolean isNotExpiredInTx(long expireAtMillis, TxClockSnapshot snap) {
    Objects.requireNonNull(snap, "snap");
    return expireAtMillis <= 0L || snap.monotonicNowMillis() <= expireAtMillis;
  }

  private static boolean hasConfigRowInTx(Connection connection, String configKey)
      throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(SQL_HAS_CONFIG_ROW)) {
      stmt.setString(1, configKey);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static String queryMaxBusinessDayInTx(
      Connection connection,
      String table,
      String ownerColumn,
      long ownerId,
      String eventColumn,
      String eventValue,
      String dayColumn)
      throws SQLException {
    String sql =
        eventColumn == null
            ? "SELECT MAX(" + dayColumn + ") FROM " + table + " WHERE " + ownerColumn + " = ?"
            : "SELECT MAX("
                + dayColumn
                + ") FROM "
                + table
                + " WHERE "
                + ownerColumn
                + " = ? AND "
                + eventColumn
                + " = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, ownerId);
      if (eventColumn != null) {
        stmt.setString(2, eventValue);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  private static LocalDate parseBusinessDayStrict(
      String table, String dayColumn, String rawMaxDay) {
    try {
      return LocalDate.parse(rawMaxDay.trim());
    } catch (DateTimeParseException corrupted) {
      throw new IllegalStateException(
          "Corrupted business day in " + table + "." + dayColumn + ": " + rawMaxDay, corrupted);
    }
  }

  private static String requireSqlIdentifier(String identifier, String fieldName) {
    if (identifier == null || !SQL_IDENTIFIER.matcher(identifier).matches()) {
      throw new IllegalArgumentException("Invalid SQL identifier for " + fieldName);
    }
    return identifier;
  }

  private static String effectiveRejectMessage(String rejectMessage, String fallback) {
    if (rejectMessage != null && !rejectMessage.isBlank()) {
      return rejectMessage;
    }
    return fallback;
  }
}
