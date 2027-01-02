// 【模块职责】在线模式商城购买订单绑定、订单元表与 5% 消费返点原子落账守卫胶囊（L066）。
// 【上游入口与下游输出】供 FeatureLedger.purchase 在既有 SQLite 写事务内调用，写 cash_purchase_log/character_cash_storage/cash_purchase_order_meta/p12_cashshop_point_ledger。
// 【线程模型与不变量】复用调用方写事务连接，先写购买日志取 purchase_log_id 再写暂存箱与订单元表，任一写入影响行数不为 1 即抛 SQLException 触发完整回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅依赖 JDK 21、TradeModels 与 BusinessRejectionException；修改后以 L066_OnlineCashRefundParityTest 回归验证。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;

/**
 * 在线商城购买订单绑定与返点原子落账守卫（L066）。
 *
 * <p>使非单机在线模式（{@code FeatureLedger.purchase}）与单机模式（{@code CashShopStore.deliverAndDebit}）
 * 保持完全一致的落账顺序与数据结构，恢复 {@code 0x5706} 退货闭环与 5% 消费返利结算。
 *
 * <p>解冻窗口 1 行接线示例（{@code server-source/src/main/java/org/jfzr/feature/FeatureLedger.java:L202-L203}）：
 * <pre>{@code
 * // 建议在开启 WriteTxn 之前执行一次幂等 schema 预热：
 * // org.jfzr.redteam.guards.L066_OnlineCashOrderBindingGuard.ensureSchema(connection);
 * // 在 WriteTxn 内扣款（UPDATE account SET cash_point=...）之后替换 deliverPurchasedProduct + recordPurchase：
 * if (offer.membership()) {
 *   extend(connection, account, FeatureService.parseDays(offer.memo()), DailyGrants.now());
 *   org.jfzr.redteam.guards.L066_OnlineCashOrderBindingGuard.recordMembershipPurchaseAndRebateInTx(
 *       connection, account, role, id, price, cashAfter, System.currentTimeMillis());
 * } else {
 *   org.jfzr.redteam.guards.L066_OnlineCashOrderBindingGuard.recordBoundOnlinePurchaseInTx(
 *       connection, account, role, id, offer.itemRowId(), offer.itemId(),
 *       db.nextSlotIndex(connection, role, "PURCHASE"), offer.units(),
 *       price, cashAfter, System.currentTimeMillis());
 * }
 * // 保持下游 CashPointJournal.consume 与 UnifiedGameLedgerRepository.consumeAccount 不变。
 * }</pre>
 */
public final class L066_OnlineCashOrderBindingGuard {
  public static final int DEFAULT_REBATE_RATE_BPS = 500;
  private static final int BPS_DENOMINATOR = 10_000;
  private static final String REBATE_RATE_PROP = "jfzr.cashshop.rebateRateBps";

  public record BoundOrderReceipt(long purchaseLogId, long storageId, long rebatePoints) {}

  private L066_OnlineCashOrderBindingGuard() {}

  /**
   * 按与 {@code P12EntitlementTransactions.computeRebatePoints} 完全一致的整数公式计算消费返点。
   */
  public static long computeRebatePoints(long spentPoints) {
    int configured = Integer.getInteger(REBATE_RATE_PROP, DEFAULT_REBATE_RATE_BPS);
    int rateBps = Math.max(0, Math.min(BPS_DENOMINATOR, configured));
    if (spentPoints <= 0L || rateBps <= 0) {
      return 0L;
    }
    return Math.addExact(
        Math.multiplyExact(spentPoints / BPS_DENOMINATOR, (long) rateBps),
        ((spentPoints % BPS_DENOMINATOR) * rateBps) / BPS_DENOMINATOR);
  }

  /**
   * 幂等补齐在线商城订单绑定、退货标记与返点账本所需的全部列与表结构。
   * 建议在进入高频 {@code WriteTxn} 之前预热一次；在事务内重复调用亦保持幂等。
   */
  public static void ensureSchema(Connection connection) throws SQLException {
    if (connection == null) {
      throw new BusinessRejectionException("Database connection unavailable for order binding");
    }
    ensureOrderBindingColumns(connection);
    ensureOrderMetaTable(connection);
    ensurePointLedgerTables(connection);
  }

  /**
   * 在调用方已开启的 SQLite 写事务连接内，按原子顺序完成实体商城商品的购买落账：
   * 1) 写 {@code cash_purchase_log} 并获取主键 {@code purchaseLogId}；
   * 2) 写带 {@code purchase_log_id} 的 {@code character_cash_storage} 并获取 {@code storageId}；
   * 3) 写 {@code cash_purchase_order_meta} 绑定快照；
   * 4) 按 500 bps 写入 {@code p12_cashshop_point_ledger}（{@code status='PENDING'}）。
   */
  public static BoundOrderReceipt recordBoundOnlinePurchaseInTx(
      Connection connection,
      long accountId,
      long characterId,
      String productId,
      long itemRowId,
      String itemId,
      int slotIndex,
      int stackCount,
      int pricePoint,
      int cashAfter,
      long nowMs)
      throws SQLException {
    validateEntityOrderArgs(
        connection, accountId, characterId, productId, itemRowId, slotIndex, stackCount,
        pricePoint, cashAfter, nowMs);
    ensureSchema(connection);
    long purchaseLogId =
        insertPurchaseLogInTx(connection, accountId, characterId, productId, pricePoint, cashAfter);
    long storageId =
        insertCashStorageInTx(
            connection, characterId, itemRowId, itemId, productId, slotIndex, stackCount,
            purchaseLogId);
    insertOrderMetaInTx(
        connection, storageId, purchaseLogId, accountId, characterId, productId, pricePoint, nowMs);
    long rebatePoints =
        recordPendingRebateInTx(
            connection, purchaseLogId, accountId, characterId, productId, pricePoint, nowMs);
    return new BoundOrderReceipt(purchaseLogId, storageId, rebatePoints);
  }

  /**
   * 在调用方已开启的 SQLite 写事务连接内，为会员类商品写入 {@code cash_purchase_log}
   * 与 5% {@code p12_cashshop_point_ledger} 返点；不写入 {@code character_cash_storage}
   * 与 {@code cash_purchase_order_meta}。
   */
  public static BoundOrderReceipt recordMembershipPurchaseAndRebateInTx(
      Connection connection,
      long accountId,
      long characterId,
      String productId,
      int pricePoint,
      int cashAfter,
      long nowMs)
      throws SQLException {
    validateMembershipOrderArgs(
        connection, accountId, characterId, productId, pricePoint, cashAfter, nowMs);
    ensureSchema(connection);
    long purchaseLogId =
        insertPurchaseLogInTx(connection, accountId, characterId, productId, pricePoint, cashAfter);
    long rebatePoints =
        recordPendingRebateInTx(
            connection, purchaseLogId, accountId, characterId, productId, pricePoint, nowMs);
    return new BoundOrderReceipt(purchaseLogId, 0L, rebatePoints);
  }

  private static void validateEntityOrderArgs(
      Connection connection,
      long accountId,
      long characterId,
      String productId,
      long itemRowId,
      int slotIndex,
      int stackCount,
      int pricePoint,
      int cashAfter,
      long nowMs) {
    if (connection == null) {
      throw new BusinessRejectionException("Database connection unavailable for order binding");
    }
    if (accountId <= 0L || characterId <= 0L) {
      throw new BusinessRejectionException("Invalid accountId or characterId for order binding");
    }
    if (productId == null || productId.isBlank()) {
      throw new BusinessRejectionException("Invalid productId for order binding");
    }
    if (itemRowId <= 0L || slotIndex < 0 || stackCount <= 0) {
      throw new BusinessRejectionException("Invalid storage delivery parameters for order binding");
    }
    if (pricePoint <= 0 || cashAfter < 0 || nowMs < 0L) {
      throw new BusinessRejectionException("Invalid payment or timestamp parameters for order binding");
    }
  }

  private static void validateMembershipOrderArgs(
      Connection connection,
      long accountId,
      long characterId,
      String productId,
      int pricePoint,
      int cashAfter,
      long nowMs) {
    if (connection == null) {
      throw new BusinessRejectionException("Database connection unavailable for membership order");
    }
    if (accountId <= 0L || characterId < 0L) {
      throw new BusinessRejectionException("Invalid accountId or characterId for membership order");
    }
    if (productId == null || productId.isBlank()) {
      throw new BusinessRejectionException("Invalid productId for membership order");
    }
    if (pricePoint <= 0 || cashAfter < 0 || nowMs < 0L) {
      throw new BusinessRejectionException("Invalid payment or timestamp for membership order");
    }
  }

  private static void ensureOrderBindingColumns(Connection connection) throws SQLException {
    ensureColumn(
        connection, "character_cash_storage", "purchase_log_id", "INTEGER NOT NULL DEFAULT 0");
    ensureColumn(
        connection, "cash_purchase_log", "paid_cash_point", "INTEGER NOT NULL DEFAULT 0");
    ensureColumn(
        connection, "cash_purchase_log", "paid_bound_cash_point", "INTEGER NOT NULL DEFAULT 0");
    ensureColumn(connection, "cash_purchase_log", "refund_storage_id", "INTEGER");
    ensureColumn(connection, "cash_purchase_log", "refunded_at", "INTEGER");
  }

  private static void ensureOrderMetaTable(Connection connection) throws SQLException {
    try (Statement st = connection.createStatement()) {
      st.executeUpdate(
          "CREATE TABLE IF NOT EXISTS cash_purchase_order_meta("
              + "storage_id INTEGER PRIMARY KEY,"
              + " purchase_log_id INTEGER NOT NULL UNIQUE,"
              + " account_id INTEGER NOT NULL,"
              + " character_id INTEGER NOT NULL,"
              + " product_id TEXT NOT NULL,"
              + " price_point INTEGER NOT NULL,"
              + " cash_cost INTEGER NOT NULL DEFAULT 0,"
              + " bound_cost INTEGER NOT NULL DEFAULT 0,"
              + " refunded_at TEXT,"
              + " rebate_settled_points INTEGER NOT NULL DEFAULT 0,"
              + " created_at INTEGER NOT NULL DEFAULT 0)");
    }
    ensureColumn(connection, "cash_purchase_order_meta", "refunded_at", "TEXT");
    ensureColumn(
        connection,
        "cash_purchase_order_meta",
        "rebate_settled_points",
        "INTEGER NOT NULL DEFAULT 0");
    ensureColumn(
        connection, "cash_purchase_order_meta", "created_at", "INTEGER NOT NULL DEFAULT 0");
  }

  private static void ensurePointLedgerTables(Connection connection) throws SQLException {
    try (Statement st = connection.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_cashshop_point_ledger ("
              + "ledger_id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "purchase_log_id INTEGER NOT NULL UNIQUE,"
              + "account_id INTEGER NOT NULL,"
              + "character_id INTEGER NOT NULL,"
              + "oid_product INTEGER NOT NULL DEFAULT 0,"
              + "spent_points INTEGER NOT NULL,"
              + "rebate_points INTEGER NOT NULL,"
              + "status TEXT NOT NULL DEFAULT 'PENDING',"
              + "created_at INTEGER NOT NULL,"
              + "claimed_at INTEGER NOT NULL DEFAULT 0,"
              + "updated_at INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE INDEX IF NOT EXISTS idx_p12_point_ledger_acct_status"
              + " ON p12_cashshop_point_ledger("
              + "account_id, status, created_at DESC, ledger_id DESC)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_cashshop_point_history ("
              + "history_id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "account_id INTEGER NOT NULL,"
              + "character_id INTEGER NOT NULL,"
              + "event_type TEXT NOT NULL,"
              + "points INTEGER NOT NULL,"
              + "balance_after INTEGER NOT NULL DEFAULT 0,"
              + "ledger_count INTEGER NOT NULL DEFAULT 0,"
              + "created_at INTEGER NOT NULL)");
      st.execute(
          "CREATE INDEX IF NOT EXISTS idx_p12_point_history_acct_ts"
              + " ON p12_cashshop_point_history(account_id, created_at DESC, history_id DESC)");
    }
    ensureColumn(
        connection, "p12_cashshop_point_ledger", "updated_at", "INTEGER NOT NULL DEFAULT 0");
  }

  private static long insertPurchaseLogInTx(
      Connection connection,
      long accountId,
      long characterId,
      String productId,
      int pricePoint,
      int cashAfter)
      throws SQLException {
    String sql =
        "INSERT INTO cash_purchase_log("
            + "account_id, character_id, product_id, price_point, cash_point_after,"
            + " result, paid_cash_point, paid_bound_cash_point)"
            + " VALUES(?, ?, ?, ?, ?, 'OK', ?, 0)";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setLong(2, characterId);
      stmt.setString(3, productId);
      stmt.setInt(4, pricePoint);
      stmt.setInt(5, cashAfter);
      stmt.setInt(6, pricePoint);
      requireSingleRow(stmt.executeUpdate(), "cash_purchase_log insert");
    }
    long purchaseLogId = lastInsertRowId(connection);
    if (purchaseLogId <= 0L) {
      throw new SQLException("Failed to resolve inserted cash_purchase_log id");
    }
    return purchaseLogId;
  }

  private static long insertCashStorageInTx(
      Connection connection,
      long characterId,
      long itemRowId,
      String itemId,
      String productId,
      int slotIndex,
      int stackCount,
      long purchaseLogId)
      throws SQLException {
    String sql =
        "INSERT INTO character_cash_storage("
            + "character_id, item_row_id, item_id, product_id, status, tab,"
            + " slot_index, stack_count, purchase_log_id)"
            + " VALUES(?, ?, ?, ?, 'STORED', 'PURCHASE', ?, ?, ?)";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      stmt.setLong(2, itemRowId);
      stmt.setString(3, itemId);
      stmt.setString(4, productId);
      stmt.setInt(5, slotIndex);
      stmt.setInt(6, stackCount);
      stmt.setLong(7, purchaseLogId);
      requireSingleRow(stmt.executeUpdate(), "character_cash_storage insert");
    }
    long storageId = lastInsertRowId(connection);
    if (storageId <= 0L) {
      throw new SQLException("Failed to resolve inserted character_cash_storage id");
    }
    return storageId;
  }

  private static void insertOrderMetaInTx(
      Connection connection,
      long storageId,
      long purchaseLogId,
      long accountId,
      long characterId,
      String productId,
      int pricePoint,
      long nowMs)
      throws SQLException {
    String sql =
        "INSERT INTO cash_purchase_order_meta("
            + "storage_id, purchase_log_id, account_id, character_id, product_id,"
            + " price_point, cash_cost, bound_cost, refunded_at, rebate_settled_points, created_at)"
            + " VALUES(?, ?, ?, ?, ?, ?, ?, 0, NULL, 0, ?)";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, storageId);
      stmt.setLong(2, purchaseLogId);
      stmt.setLong(3, accountId);
      stmt.setLong(4, characterId);
      stmt.setString(5, productId);
      stmt.setInt(6, pricePoint);
      stmt.setInt(7, pricePoint);
      stmt.setLong(8, nowMs);
      requireSingleRow(stmt.executeUpdate(), "cash_purchase_order_meta insert");
    }
  }

  private static long recordPendingRebateInTx(
      Connection connection,
      long purchaseLogId,
      long accountId,
      long characterId,
      String productId,
      int pricePoint,
      long nowMs)
      throws SQLException {
    long rebatePoints = computeRebatePoints(pricePoint);
    if (rebatePoints <= 0L) {
      return 0L;
    }
    long oidProduct = resolveOidProduct(connection, productId);
    String sql =
        "INSERT INTO p12_cashshop_point_ledger("
            + "purchase_log_id, account_id, character_id, oid_product,"
            + " spent_points, rebate_points, status, created_at, claimed_at)"
            + " VALUES(?, ?, ?, ?, ?, ?, 'PENDING', ?, 0)";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, purchaseLogId);
      stmt.setLong(2, accountId);
      stmt.setLong(3, characterId);
      stmt.setLong(4, oidProduct);
      stmt.setLong(5, pricePoint);
      stmt.setLong(6, rebatePoints);
      stmt.setLong(7, nowMs);
      requireSingleRow(stmt.executeUpdate(), "p12_cashshop_point_ledger insert");
    }
    return rebatePoints;
  }

  private static long resolveOidProduct(Connection connection, String productId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "cash_product")
        || !loadTableColumns(connection, "cash_product").contains("oid_product")) {
      return 0L;
    }
    String sql = "SELECT COALESCE(oid_product, 0) FROM cash_product WHERE product_id = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setString(1, productId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? Math.max(0L, rows.getLong(1)) : 0L;
      }
    }
  }

  private static void ensureColumn(
      Connection connection, String table, String column, String columnDef) throws SQLException {
    if (!TradeModels.tableExists(connection, table)) {
      return;
    }
    Set<String> cols = loadTableColumns(connection, table);
    if (!cols.contains(column.toLowerCase(Locale.ROOT))) {
      try (Statement st = connection.createStatement()) {
        st.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + columnDef);
      }
    }
  }

  private static Set<String> loadTableColumns(Connection connection, String table)
      throws SQLException {
    Set<String> cols = new HashSet<>();
    try (Statement st = connection.createStatement();
        ResultSet rows = st.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rows.next()) {
        String name = rows.getString("name");
        if (name != null) {
          cols.add(name.toLowerCase(Locale.ROOT));
        }
      }
    }
    return cols;
  }

  private static long lastInsertRowId(Connection connection) throws SQLException {
    try (Statement st = connection.createStatement();
        ResultSet rows = st.executeQuery("SELECT last_insert_rowid()")) {
      return rows.next() ? rows.getLong(1) : 0L;
    }
  }

  private static void requireSingleRow(int affected, String label) throws SQLException {
    if (affected != 1) {
      throw new SQLException(label + " affected " + affected + " rows instead of 1");
    }
  }
}
