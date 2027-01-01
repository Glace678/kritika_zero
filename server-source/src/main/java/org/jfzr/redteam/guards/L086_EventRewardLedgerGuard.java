/* 【模块职责】提供 EventRewardLedger 事务外一次性建表预热与基于 nowMillis（06:00 CST）且不含 count 污染的标准每日幂等键守卫胶囊。
 * 【上游入口与下游输出】供 EventRewardLedger 7 参重载及调用方事务外预热接入，委托 DailyGrants.businessDay(Instant) 与 EventRewardLedger.ensureSchema。
 * 【线程模型与不变量】WeakHashMap<Database, Boolean> 在锁内按库实例缓存预热状态；拒绝 nowMillis<=0 或负 recipientOid；事务内就绪检查严格只读零 DDL。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改幂等键格式、日切边界或建表预热逻辑后，运行 L086_EventRewardLedgerRaceTest 与 L142EventRewardHardeningTest。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.DailyGrants;
import org.jfzr.progression.social.EventRewardLedger;

/**
 * L086 zero-conflict guard capsule for {@link EventRewardLedger}: out-of-transaction schema warmup
 * cached per {@link Database} via {@link WeakHashMap} and count-free {@code 06:00 CST} daily
 * idempotency key derivation from {@code nowMillis}.
 */
public final class L086_EventRewardLedgerGuard {
  public static final String DAILY_KEY_PREFIX = "daily:";
  public static final String LEDGER_TABLE = "p12_event_reward_ledger";
  public static final String IDEMPOTENCY_COLUMN = "idempotency_key";
  public static final String IDEMPOTENCY_INDEX = "uq_p12_event_reward_ledger_idempotency";

  private static final String SQL_HAS_INDEX =
      "SELECT 1 FROM sqlite_master WHERE type = 'index' AND name = ? LIMIT 1";

  private static final WeakHashMap<Database, Boolean> WARMED_DATABASES = new WeakHashMap<>();

  private L086_EventRewardLedgerGuard() {}

  /**
   * Computes the {@code 06:00 CST} ({@code Asia/Shanghai}) business day strictly from {@code
   * nowMillis}. Rejects non-positive timestamps ({@code nowMillis <= 0}) with {@link
   * BusinessRejectionException}.
   */
  public static LocalDate businessDayOf(long nowMillis) {
    if (nowMillis <= 0L) {
      throw new BusinessRejectionException("invalid event reward timestamp: " + nowMillis);
    }
    return DailyGrants.businessDay(Instant.ofEpochMilli(nowMillis));
  }

  /**
   * Builds the canonical count-free daily idempotency key {@code "daily:" + businessDay + ":" +
   * recipientOid} derived strictly from {@code nowMillis} at the {@code 06:00 CST} boundary.
   */
  public static String dailyIdempotencyKey(long nowMillis, long recipientOid) {
    if (recipientOid < 0L) {
      throw new BusinessRejectionException("invalid event reward recipientOid: " + recipientOid);
    }
    LocalDate businessDay = businessDayOf(nowMillis);
    return DAILY_KEY_PREFIX + businessDay + ":" + recipientOid;
  }

  /**
   * Idempotently pre-warms {@code p12_event_reward_ledger} (including legacy column upgrade and
   * unique idempotency index) on a standalone connection outside any caller write transaction.
   *
   * @return {@code true} if schema warmup ran for this {@link Database} instance; {@code false} if
   *     already warmed in {@link #WARMED_DATABASES}.
   */
  public static boolean ensureSchemaOutsideTx(Database database) throws SQLException {
    Objects.requireNonNull(database, "database");
    synchronized (WARMED_DATABASES) {
      if (Boolean.TRUE.equals(WARMED_DATABASES.get(database))) {
        return false;
      }
      try (Connection connection = database.open()) {
        EventRewardLedger.ensureSchema(connection);
      }
      WARMED_DATABASES.put(database, Boolean.TRUE);
      return true;
    }
  }

  /**
   * Idempotently pre-warms {@code p12_event_reward_ledger} via {@link P12WaveStateDao} in its own
   * committed write turn before the caller opens a business write transaction.
   *
   * @return {@code true} if schema warmup ran for the underlying {@link Database}; {@code false} if
   *     already warmed.
   */
  public static boolean ensureSchemaOutsideTx(P12WaveStateDao dao) {
    Objects.requireNonNull(dao, "dao");
    Database database = Objects.requireNonNull(dao.database(), "dao.database()");
    synchronized (WARMED_DATABASES) {
      if (Boolean.TRUE.equals(WARMED_DATABASES.get(database))) {
        return false;
      }
      dao.runAtomic(
          true,
          connection -> {
            EventRewardLedger.ensureSchema(connection);
            return Boolean.TRUE;
          });
      WARMED_DATABASES.put(database, Boolean.TRUE);
      return true;
    }
  }

  /** Returns whether {@code database} has been warmed by {@link #ensureSchemaOutsideTx}. */
  public static boolean isSchemaWarmed(Database database) {
    if (database == null) {
      return false;
    }
    synchronized (WARMED_DATABASES) {
      return Boolean.TRUE.equals(WARMED_DATABASES.get(database));
    }
  }

  /**
   * Read-only in-transaction schema check with zero DDL: verifies that {@code
   * p12_event_reward_ledger}, column {@code idempotency_key}, and unique index {@code
   * uq_p12_event_reward_ledger_idempotency} are already present. Throws {@link
   * BusinessRejectionException} if the caller skipped out-of-transaction warmup.
   */
  public static void requireSchemaReadyInTx(Connection connection) throws SQLException {
    if (connection == null) {
      throw new BusinessRejectionException("missing database connection for event reward ledger");
    }
    if (!isSchemaReady(connection)) {
      throw new BusinessRejectionException(
          "event reward ledger schema not warmed outside transaction");
    }
  }

  /** Read-only check returning whether the reward ledger table, column, and unique index exist. */
  public static boolean isSchemaReady(Connection connection) throws SQLException {
    if (connection == null || !TradeModels.tableExists(connection, LEDGER_TABLE)) {
      return false;
    }
    return hasColumn(connection, LEDGER_TABLE, IDEMPOTENCY_COLUMN)
        && hasIndex(connection, IDEMPOTENCY_INDEX);
  }

  private static boolean hasColumn(Connection connection, String table, String column)
      throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement("PRAGMA table_info(" + table + ")");
        ResultSet rows = stmt.executeQuery()) {
      while (rows.next()) {
        if (column.equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static boolean hasIndex(Connection connection, String indexName) throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(SQL_HAS_INDEX)) {
      stmt.setString(1, indexName);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }
}
