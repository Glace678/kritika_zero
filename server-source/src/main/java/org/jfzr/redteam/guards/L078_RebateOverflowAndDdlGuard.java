// 【模块职责】提供冷启动 DDL 同步锁、返点 32 位整型上限守卫、直购异常兜底与保管箱错误码映射胶囊。
// 【上游入口与下游输出】供 CashShopStore、P12EntitlementTransactions、FeatureShopPurchases 与 FeatureService 解封后 1 行接线调用。
// 【线程模型与不变量】所有方法均线程安全；同 Database 实例 DDL 严格串行幂等；返点入账后 cash_point 永不突破 Integer.MAX_VALUE；异常永不静默丢包。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后执行 python3 server-source/build.py 并运行 L078_DdlRaceAndRebateOverflowTest 复核全套断言。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.FeatureService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L078_RebateOverflowAndDdlGuard {
  private static final Logger log =
      LoggerFactory.getLogger(L078_RebateOverflowAndDdlGuard.class);

  private static final ConcurrentHashMap<Database, Object> DB_LOCKS = new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Database, Boolean> ORDER_BINDING_READY =
      new ConcurrentHashMap<>();

  private static final String BOUNDED_CASH_CREDIT_SQL =
      "UPDATE account SET cash_point = cash_point + ? WHERE id = ? AND cash_point <= ? - ?";

  private L078_RebateOverflowAndDdlGuard() {}

  /** 基于 Database 实例锁的幂等订单绑定列迁移入口，串行化列存在性检查与 ALTER TABLE。 */
  public static void ensureOrderBindingSchemaSynchronized(Database db) {
    if (db == null || Boolean.TRUE.equals(ORDER_BINDING_READY.get(db))) {
      return;
    }
    Object lock = DB_LOCKS.computeIfAbsent(db, ignored -> new Object());
    synchronized (lock) {
      if (Boolean.TRUE.equals(ORDER_BINDING_READY.get(db))) {
        return;
      }
      try (Connection connection = db.open()) {
        if (ensureOrderBindingColumns(connection)) {
          ORDER_BINDING_READY.put(db, Boolean.TRUE);
        }
      } catch (SQLException failure) {
        throw new IllegalStateException(
            "Failed to migrate cashshop order binding schema", failure);
      }
    }
  }

  /** P12WaveStateDao 重载入口，委托给 Database 实例锁完成幂等迁移。 */
  public static void ensureOrderBindingSchemaSynchronized(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      return;
    }
    ensureOrderBindingSchemaSynchronized(stateDao.database());
  }

  /** 仅供隔离测试夹具释放已关闭 Database 的缓存标记与锁槽位。 */
  public static void resetSchemaCache(Database db) {
    if (db != null) {
      ORDER_BINDING_READY.remove(db);
      DB_LOCKS.remove(db);
    }
  }

  private static boolean ensureOrderBindingColumns(Connection connection) throws SQLException {
    boolean hasLog = TradeModels.tableExists(connection, "cash_purchase_log");
    boolean hasStorage = TradeModels.tableExists(connection, "character_cash_storage");
    if (hasLog) {
      ensurePurchaseLogColumns(connection);
    }
    if (hasStorage) {
      ensureStorageBindingColumn(connection);
    }
    return hasLog && hasStorage;
  }

  private static void ensurePurchaseLogColumns(Connection connection) throws SQLException {
    Set<String> cols = loadTableColumns(connection, "cash_purchase_log");
    try (Statement st = connection.createStatement()) {
      if (!cols.contains("paid_cash_point")) {
        st.execute(
            "ALTER TABLE cash_purchase_log"
                + " ADD COLUMN paid_cash_point INTEGER NOT NULL DEFAULT 0");
      }
      if (!cols.contains("paid_bound_cash_point")) {
        st.execute(
            "ALTER TABLE cash_purchase_log"
                + " ADD COLUMN paid_bound_cash_point INTEGER NOT NULL DEFAULT 0");
      }
    }
  }

  private static void ensureStorageBindingColumn(Connection connection) throws SQLException {
    Set<String> cols = loadTableColumns(connection, "character_cash_storage");
    if (cols.contains("purchase_log_id")) {
      return;
    }
    try (Statement st = connection.createStatement()) {
      st.execute(
          "ALTER TABLE character_cash_storage"
              + " ADD COLUMN purchase_log_id INTEGER NOT NULL DEFAULT 0");
    }
  }

  private static Set<String> loadTableColumns(Connection connection, String table)
      throws SQLException {
    Set<String> cols = new HashSet<>();
    try (PreparedStatement stmt = connection.prepareStatement("PRAGMA table_info(" + table + ")");
        ResultSet rows = stmt.executeQuery()) {
      while (rows.next()) {
        cols.add(rows.getString("name").toLowerCase(Locale.ROOT));
      }
    }
    return cols;
  }

  /**
   * 带 Integer.MAX_VALUE 上限守卫的事务内返点入账：对齐下游 ResultSet.getInt(1) 契约，
   * 余额超限时原子拒绝并抛出 BusinessRejectionException，触发外层事务回滚。
   */
  public static long creditAccountCashPointBoundedInTx(
      Connection connection, long accountId, long deltaPoints) throws SQLException {
    if (connection == null) {
      throw new IllegalArgumentException("connection must not be null");
    }
    if (accountId <= 0L) {
      throw new BusinessRejectionException("Invalid account id for rebate credit: " + accountId);
    }
    if (deltaPoints <= 0L || deltaPoints > Integer.MAX_VALUE) {
      throw new BusinessRejectionException(
          "Rebate credit delta out of 32-bit bounds: " + deltaPoints);
    }
    try (PreparedStatement stmt = connection.prepareStatement(BOUNDED_CASH_CREDIT_SQL)) {
      stmt.setLong(1, deltaPoints);
      stmt.setLong(2, accountId);
      stmt.setLong(3, Integer.MAX_VALUE);
      stmt.setLong(4, deltaPoints);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException(
            "Rebate credit rejected: cash_point would exceed Integer.MAX_VALUE or account missing");
      }
    }
    long balanceAfter = readAccountCashPoint(connection, accountId);
    if (balanceAfter < 0L || balanceAfter > Integer.MAX_VALUE) {
      throw new BusinessRejectionException(
          "Rebate credit post-check out of 32-bit bounds: " + balanceAfter);
    }
    return balanceAfter;
  }

  private static long readAccountCashPoint(Connection connection, long accountId)
      throws SQLException {
    try (PreparedStatement stmt =
        connection.prepareStatement("SELECT cash_point FROM account WHERE id = ?")) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Account not found after rebate credit");
        }
        return rows.getLong(1);
      }
    }
  }

  /**
   * FeatureShopPurchases 直购异常兜底辅助方法：将 BusinessRejectionException、
   * IllegalStateException 等非受检异常映射为明确失败结果而非静默丢包。
   */
  public static FeatureService.Result executePurchaseGuarded(
      Supplier<FeatureService.Result> action, IntSupplier fallbackCashPoint) {
    if (action == null) {
      return new FeatureService.Result(
          false, "PURCHASE_STATE_ERROR", "购买处理异常，请稍后重试", safeCash(fallbackCashPoint));
    }
    try {
      FeatureService.Result result = action.get();
      if (result == null) {
        return new FeatureService.Result(
            false, "EMPTY_RESULT", "购买服务未返回有效结果", safeCash(fallbackCashPoint));
      }
      return result;
    } catch (BusinessRejectionException rejected) {
      log.warn("[l078-guard] purchase business rejection: {}", rejected.getMessage());
      return new FeatureService.Result(
          false, "DUPLICATE", rejected.getMessage(), safeCash(fallbackCashPoint));
    } catch (IllegalStateException stateFailure) {
      log.warn("[l078-guard] purchase illegal state guarded: {}", stateFailure.getMessage());
      return new FeatureService.Result(
          false, "PURCHASE_STATE_ERROR", "购买处理异常，请稍后重试", safeCash(fallbackCashPoint));
    } catch (RuntimeException runtimeFailure) {
      log.warn("[l078-guard] purchase runtime failure guarded: {}", runtimeFailure.getMessage());
      return new FeatureService.Result(
          false, "PURCHASE_RUNTIME_ERROR", "购买处理失败，请稍后重试", safeCash(fallbackCashPoint));
    }
  }

  private static int safeCash(IntSupplier fallbackCashPoint) {
    if (fallbackCashPoint == null) {
      return 0;
    }
    try {
      return Math.max(0, fallbackCashPoint.getAsInt());
    } catch (RuntimeException failure) {
      log.warn("[l078-guard] fallback cashPoint lookup failed: {}", failure.getMessage());
      return 0;
    }
  }

  /**
   * FeatureService.claimWithChanges 错误码映射辅助方法：
   * 保留原有 OK / INVENTORY_FULL / ALREADY_RECEIVE 文案，修复 TRANSFER_FAILED 误报“保存箱内无此物品”。
   */
  public static String mapClaimTransferMessage(String claimCode) {
    if (claimCode == null || claimCode.isBlank()) {
      return "保存箱内无此物品";
    }
    return switch (claimCode) {
      case "OK" -> "领取成功";
      case "INVENTORY_FULL" -> "背包已满";
      case "ALREADY_RECEIVE" -> "物品已领取";
      case "TRANSFER_FAILED" -> "保管箱道具转入背包失败，请稍后重试";
      default -> "保存箱内无此物品";
    };
  }
}
