// 【模块职责】本地货币购买的归属、价格、容量和原子发货。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;

final class CashShopStore {
  private static final Map<Database, Boolean> ORDER_BINDING_SCHEMA_READY =
      Collections.synchronizedMap(new WeakHashMap<>());
  private static final String CREATE_CASH_TX =
      "CREATE TABLE IF NOT EXISTS economy_cash_ledger_tx ("
          + "tx_id INTEGER PRIMARY KEY AUTOINCREMENT, timestamp_ms INTEGER NOT NULL,"
          + " reason_opcode INTEGER NOT NULL CHECK(reason_opcode BETWEEN 1 AND 65535),"
          + " request_key TEXT UNIQUE, UNIQUE(tx_id, timestamp_ms, reason_opcode)"
          + ") STRICT";
  private static final String CREATE_CASH_JOURNAL =
      "CREATE TABLE IF NOT EXISTS economy_cash_double_entry_journal ("
          + "tx_id INTEGER NOT NULL, timestamp_ms INTEGER NOT NULL,"
          + " source_account TEXT NOT NULL, sink_account TEXT NOT NULL,"
          + " asset_type TEXT NOT NULL,"
          + " delta_amount INTEGER NOT NULL CHECK(delta_amount BETWEEN -2147483647 AND 2147483647),"
          + " reason_opcode INTEGER NOT NULL, balance_after INTEGER NOT NULL,"
          + " pair_no INTEGER NOT NULL CHECK(pair_no > 0),"
          + " side INTEGER NOT NULL CHECK(side IN (-1,1) AND side * delta_amount > 0),"
          + " opposite INTEGER GENERATED ALWAYS AS (-delta_amount) STORED,"
          + " PRIMARY KEY(tx_id,pair_no,side),"
          + " CHECK(source_account <> sink_account),"
          + " CHECK(asset_type IN ('CASH','BOUND_CASH')),"
          + " CHECK((source_account GLOB 'account:[1-9]*' OR source_account GLOB 'system:?*')"
          + "   AND (sink_account GLOB 'account:[1-9]*' OR sink_account GLOB 'system:?*')),"
          + " CHECK(balance_after>=0 OR (side<0 AND source_account GLOB 'system:*')"
          + "   OR (side>0 AND sink_account GLOB 'system:*')),"
          + " FOREIGN KEY(tx_id,timestamp_ms,reason_opcode)"
          + "   REFERENCES economy_cash_ledger_tx(tx_id,timestamp_ms,reason_opcode),"
          + " UNIQUE(tx_id,pair_no,source_account,sink_account,asset_type,delta_amount),"
          + " FOREIGN KEY(tx_id,pair_no,source_account,sink_account,asset_type,opposite)"
          + "   REFERENCES economy_cash_double_entry_journal("
          + "     tx_id,pair_no,source_account,sink_account,asset_type,delta_amount)"
          + "   DEFERRABLE INITIALLY DEFERRED"
          + ") STRICT, WITHOUT ROWID";
  private static final String CREATE_CASH_SYSTEM_ACCOUNT =
      "CREATE TABLE IF NOT EXISTS economy_cash_system_account ("
          + "account TEXT NOT NULL,"
          + " asset TEXT NOT NULL CHECK(asset IN ('CASH','BOUND_CASH')),"
          + " balance INTEGER NOT NULL,"
          + " PRIMARY KEY(account,asset)"
          + ") STRICT, WITHOUT ROWID";

  // Embedded single-player currency only. Read ownership, price and delivery capacity inside one
  // lock.
  record PurchaseOwner(int cash, int roleClass, int bound, int level) {}

  static void ensureOrderBindingSchema(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      return;
    }
    Database db = stateDao.database();
    if (Boolean.TRUE.equals(ORDER_BINDING_SCHEMA_READY.get(db))) {
      return;
    }
    boolean ready = stateDao.runAtomic(true, CashShopStore::ensureOrderBindingColumns);
    if (ready) {
      ORDER_BINDING_SCHEMA_READY.put(db, Boolean.TRUE);
    }
  }

  static void ensureOrderBindingSchema(Database db) {
    if (db == null || Boolean.TRUE.equals(ORDER_BINDING_SCHEMA_READY.get(db))) {
      return;
    }
    try (Connection connection = db.open()) {
      if (ensureOrderBindingColumns(connection)) {
        ORDER_BINDING_SCHEMA_READY.put(db, Boolean.TRUE);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to migrate cashshop order binding schema", failure);
    }
  }

  private static boolean ensureOrderBindingColumns(Connection connection) throws SQLException {
    boolean hasLog = TradeModels.tableExists(connection, "cash_purchase_log");
    boolean hasStorage = TradeModels.tableExists(connection, "character_cash_storage");
    try (Statement st = connection.createStatement()) {
      if (hasLog) {
        Set<String> logCols = loadTableColumns(connection, "cash_purchase_log");
        if (!logCols.contains("paid_cash_point")) {
          st.execute(
              "ALTER TABLE cash_purchase_log"
                  + " ADD COLUMN paid_cash_point INTEGER NOT NULL DEFAULT 0");
        }
        if (!logCols.contains("paid_bound_cash_point")) {
          st.execute(
              "ALTER TABLE cash_purchase_log"
                  + " ADD COLUMN paid_bound_cash_point INTEGER NOT NULL DEFAULT 0");
        }
      }
      if (hasStorage) {
        Set<String> storageCols = loadTableColumns(connection, "character_cash_storage");
        if (!storageCols.contains("purchase_log_id")) {
          st.execute(
              "ALTER TABLE character_cash_storage"
                  + " ADD COLUMN purchase_log_id INTEGER NOT NULL DEFAULT 0");
        }
      }
    }
    return hasLog && hasStorage;
  }

  static void grantStorageRewardInTx(
      Connection connection,
      long characterId,
      long fallbackItemRowId,
      String itemId,
      String productId,
      int quantity)
      throws SQLException {
    if (characterId <= 0L || itemId == null || itemId.isBlank() || quantity <= 0) {
      throw new BusinessRejectionException("Invalid cash storage reward");
    }
    if (!TradeModels.tableExists(connection, "character_cash_storage")) {
      throw new BusinessRejectionException("Cash storage table unavailable");
    }
    int level = readCharacterLevelSafe(connection, characterId);
    if (storageFull(connection, characterId, level)) {
      throw new BusinessRejectionException("Cash storage full");
    }
    long itemRowId = resolveItemRowId(connection, itemId, fallbackItemRowId);
    int slot = InventoryStorageStore.nextSlotIndex(connection, characterId, "PURCHASE");
    String sql =
        "INSERT INTO character_cash_storage(character_id,item_row_id,item_id,product_id,"
            + "status,tab,slot_index,stack_count) VALUES(?,?,?,?,'STORED','PURCHASE',?,?)";
    try (PreparedStatement insertStorage = connection.prepareStatement(sql)) {
      insertStorage.setLong(1, characterId);
      insertStorage.setLong(2, itemRowId);
      insertStorage.setString(3, itemId);
      insertStorage.setString(4, productId);
      insertStorage.setInt(5, slot);
      insertStorage.setInt(6, quantity);
      insertStorage.executeUpdate();
    }
  }

  private static int readCharacterLevelSafe(Connection connection, long characterId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "game_character")
        || !TradeModels.columnExists(connection, "game_character", "level")) {
      return 1;
    }
    try (PreparedStatement ps =
        connection.prepareStatement("SELECT COALESCE(level, 1) FROM game_character WHERE id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next() ? Math.max(1, rows.getInt(1)) : 1;
      }
    }
  }

  private static long resolveItemRowId(
      Connection connection, String itemId, long fallbackItemRowId) throws SQLException {
    if (TradeModels.tableExists(connection, "ItemInfo")) {
      try (PreparedStatement ps =
          connection.prepareStatement("SELECT row_id FROM ItemInfo WHERE Id=? LIMIT 1")) {
        ps.setString(1, itemId);
        try (ResultSet rows = ps.executeQuery()) {
          if (rows.next() && rows.getLong(1) > 0L) {
            return rows.getLong(1);
          }
        }
      }
    }
    return Math.max(1L, fallbackItemRowId);
  }

  static PurchaseOwner loadPurchaseOwner(Connection connection, long account, long character)
      throws java.sql.SQLException {
    int cash, cls, bound, level;
    try (var findAccount =
        connection.prepareStatement(
            "SELECT a.cash_point,ch.class_id,a.bound_cash_point,ch.level FROM account a JOIN"
                + " game_character ch ON ch.account_id=a.id WHERE a.id=? AND ch.id=?")) {
      findAccount.setLong(1, account);
      findAccount.setLong(2, character);
      try (var rows = findAccount.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("No shop owner");
        }
        cash = rows.getInt("cash_point");
        cls = rows.getInt("class_id");
        bound = rows.getInt("bound_cash_point");
        level = rows.getInt("level");
      }
    }
    return new PurchaseOwner(cash, cls, bound, level);
  }

  private static boolean storageFull(Connection connection, long character, int level)
      throws java.sql.SQLException {
    try (var findStored =
        connection.prepareStatement(
            "SELECT COUNT(*) FROM character_cash_storage WHERE character_id=? AND status='STORED'")) {
      findStored.setLong(1, character);
      try (var rows = findStored.executeQuery()) {
        rows.next();
        int cap = org.jfzr.balance.SoloCatalogPolicy.storage(FeatureConfig.STORAGE_CAP, level);
        return rows.getInt(1) >= cap;
      }
    }
  }

  private static void deliverAndDebit(
      Connection connection,
      long account,
      long character,
      String id,
      CashShopCatalogPolicy.Offer offer,
      int price,
      int cashCost,
      int boundCost,
      int cashAfter,
      int boundAfter)
      throws java.sql.SQLException {
    try (var updateAccount =
        connection.prepareStatement(
            "UPDATE account SET cash_point=cash_point-?,bound_cash_point=bound_cash_point-? WHERE"
                + " id=? AND cash_point>=? AND bound_cash_point>=?")) {
      updateAccount.setInt(1, cashCost);
      updateAccount.setInt(2, boundCost);
      updateAccount.setLong(3, account);
      updateAccount.setInt(4, cashCost);
      updateAccount.setInt(5, boundCost);
      if (updateAccount.executeUpdate() != 1) {
        throw new IllegalStateException("Wallet changed while checking out");
      }
    }
    long purchaseLogId =
        insertPurchaseLogInTx(
            connection, account, character, id, price, cashAfter, "OK", cashCost, boundCost);
    if (purchaseLogId <= 0L) {
      throw new SQLException("Missing inserted purchase_log_id");
    }
    insertPurchasedStorageInTx(connection, character, id, offer, purchaseLogId);
    if (cashCost > 0) {
      long oidProduct = P12EntitlementTransactions.resolveOidProduct(connection, id);
      P12EntitlementTransactions.recordPointRebateInTx(
          connection,
          purchaseLogId,
          account,
          (int) character,
          oidProduct,
          cashCost,
          System.currentTimeMillis());
    }
    org.jfzr.economy.zenith.CashPointJournal.consume(
        connection, 0xC30D, null, account, "cash_shop", cashCost, boundCost, cashAfter, boundAfter);
  }

  private static long insertPurchaseLogInTx(
      Connection connection,
      long account,
      long character,
      String productId,
      int price,
      int cashAfter,
      String result,
      int paidCash,
      int paidBound)
      throws SQLException {
    Set<String> cols = loadTableColumns(connection, "cash_purchase_log");
    boolean hasSplit = cols.contains("paid_cash_point") && cols.contains("paid_bound_cash_point");
    String sql =
        hasSplit
            ? "INSERT INTO cash_purchase_log(account_id,character_id,product_id,price_point,"
                + "cash_point_after,result,paid_cash_point,paid_bound_cash_point)"
                + " VALUES(?,?,?,?,?,?,?,?)"
            : "INSERT INTO cash_purchase_log(account_id,character_id,product_id,price_point,"
                + "cash_point_after,result) VALUES(?,?,?,?,?,?)";
    try (var insertLog = connection.prepareStatement(sql)) {
      insertLog.setLong(1, account);
      insertLog.setLong(2, character);
      insertLog.setString(3, productId);
      insertLog.setInt(4, price);
      insertLog.setInt(5, cashAfter);
      insertLog.setString(6, result);
      if (hasSplit) {
        insertLog.setInt(7, paidCash);
        insertLog.setInt(8, paidBound);
      }
      insertLog.executeUpdate();
    }
    return P12EntitlementTransactions.lastInsertRowId(connection);
  }

  private static void insertPurchasedStorageInTx(
      Connection connection,
      long character,
      String productId,
      CashShopCatalogPolicy.Offer offer,
      long purchaseLogId)
      throws SQLException {
    int slot = InventoryStorageStore.nextSlotIndex(connection, character, "PURCHASE");
    Set<String> cols = loadTableColumns(connection, "character_cash_storage");
    boolean hasLogId = cols.contains("purchase_log_id");
    String sql =
        hasLogId
            ? "INSERT INTO character_cash_storage(character_id,item_row_id,item_id,product_id,"
                + "status,tab,slot_index,stack_count,purchase_log_id)"
                + " VALUES(?,?,?,?,'STORED','PURCHASE',?,?,?)"
            : "INSERT INTO character_cash_storage(character_id,item_row_id,item_id,product_id,"
                + "status,tab,slot_index,stack_count)"
                + " VALUES(?,?,?,?,'STORED','PURCHASE',?,?)";
    try (var insertStorage = connection.prepareStatement(sql)) {
      insertStorage.setLong(1, character);
      insertStorage.setLong(2, offer.itemRowId());
      insertStorage.setString(3, offer.itemId());
      insertStorage.setString(4, productId);
      insertStorage.setInt(5, slot);
      insertStorage.setInt(6, offer.units());
      if (hasLogId) {
        insertStorage.setLong(7, purchaseLogId);
      }
      insertStorage.executeUpdate();
    }
  }

  static FeatureService.Result performSoloPurchase(
      FeatureDb owner, Connection connection, long account, long character, String id)
      throws Exception {
    var buyer = loadPurchaseOwner(connection, account, character);
    int cash = buyer.cash();
    var offer = CashShopCatalogPolicy.loadOffer(owner, connection, id);
    if (!CashShopCatalogPolicy.isOfferAvailable(
        connection, offer, account, buyer.roleClass(), DailyGrants.now())) {
      return new FeatureService.Result(false, "UNAVAILABLE", "此商品不适用于当前角色或活动。", cash);
    }
    int price = offer.effectivePrice();
    int boundCost = offer.allowBound() ? Math.min(Math.max(0, buyer.bound()), price) : 0;
    int cashCost = price - boundCost;
    if (price < 1 || cash < cashCost) {
      return new FeatureService.Result(false, "NO_CASH", "点券不足或商品配置无效。", cash);
    }
    if (storageFull(connection, character, buyer.level())
        || !CashShopCatalogPolicy.withinPurchaseLimits(
            connection, account, character, id, offer.purchaseLimit(), offer.accountMaxQuantity())
        || !CashShopCatalogPolicy.reserveGlobalStock(connection, id)) {
      return new FeatureService.Result(false, "LIMIT", "保存箱已满或超出购买限额。", cash);
    }
    int cashAfter = cash - cashCost;
    int boundAfter = buyer.bound() - boundCost;
    deliverAndDebit(
        connection, account, character, id, offer, price, cashCost, boundCost, cashAfter, boundAfter);
    return new FeatureService.Result(true, "OK", "购买成功", cashAfter);
  }

  static FeatureService.Result soloPurchase(
      FeatureDb owner, long account, long character, String id) {
    if (!owner.db.solo().enabled()) {
      throw new IllegalStateException("Solo purchase requires the solo profile");
    }
    ensureOrderBindingSchema(owner.db);
    P12EntitlementTransactions.ensurePointLedgerSchema(owner.db);
    try (var connection = owner.db.open()) {
      return SqliteTx.withTransaction(
          connection,
          c -> performSoloPurchase(owner, c, account, character, id),
          FeatureService.Result::ok);
    } catch (Exception failure) {
      throw new IllegalStateException("Local-currency checkout failed", failure);
    }
  }

  static boolean cancelPurchase(
      P12WaveStateDao stateDao, long accountId, int characterId, long storageIdOrOrderId) {
    if (stateDao == null || characterId <= 0 || storageIdOrOrderId <= 0L) {
      return false;
    }
    ensureOrderBindingSchema(stateDao);
    P12EntitlementTransactions.ensurePointLedgerSchema(stateDao);
    try {
      return stateDao.runAtomic(
          true,
          connection -> cancelPurchaseInTx(connection, accountId, characterId, storageIdOrOrderId));
    } catch (BusinessRejectionException rejected) {
      return false;
    }
  }

  static boolean cancelPurchaseInTx(
      Connection connection, long accountId, int characterId, long storageIdOrOrderId)
      throws SQLException {
    if (!hasCancelTables(connection)) {
      throw new BusinessRejectionException("Cancel tables unavailable");
    }
    long resolvedAccount = resolveCancelAccount(connection, accountId, characterId);
    StorageCancelRow row = loadStoredCancelRow(connection, characterId, storageIdOrOrderId);
    ProductRefundMeta meta = loadRefundableProduct(connection, row.productId());
    if (meta.itemCount() > 1 && row.stackCount() > 0 && row.stackCount() < meta.itemCount()) {
      throw new BusinessRejectionException("Partially split storage item cannot be refunded");
    }
    long now = System.currentTimeMillis();
    RefundSplit split = resolveRefundSplitAndVoidRebateInTx(connection, resolvedAccount, characterId, row, now);
    markStorageRefunded(connection, row.storageId(), characterId);
    RefundBalanceAfter after = creditRefundBalances(connection, resolvedAccount, split);
    if (meta.hasSoldCount()) {
      decrementSoldCount(connection, row.productId());
    }
    insertRefundLog(connection, resolvedAccount, characterId, row.productId(), split, after.cashAfter());
    recordCashCreditJournalInTx(
        connection,
        P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
        null,
        resolvedAccount,
        "cash_shop",
        split.cashAmount(),
        split.boundAmount(),
        after.cashAfter(),
        after.boundAfter());
    return true;
  }

  private record StorageCancelRow(
      long storageId, String productId, int stackCount, long purchaseLogId) {}

  private record ProductRefundMeta(int itemCount, boolean hasSoldCount) {}

  private record RefundSplit(int cashAmount, int boundAmount) {
    int total() {
      return Math.addExact(cashAmount, boundAmount);
    }
  }

  private record RefundBalanceAfter(int cashAfter, int boundAfter) {}

  private static boolean hasCancelTables(Connection connection) throws SQLException {
    return TradeModels.tableExists(connection, "character_cash_storage")
        && TradeModels.tableExists(connection, "cash_product")
        && TradeModels.tableExists(connection, "account")
        && TradeModels.tableExists(connection, "game_character")
        && TradeModels.tableExists(connection, "cash_purchase_log");
  }

  private static long resolveCancelAccount(Connection connection, long accountId, int characterId)
      throws SQLException {
    String sql = "SELECT account_id FROM game_character WHERE id = ? AND delete_at IS NULL";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Character not found");
        }
        long ownerAccount = rows.getLong(1);
        if (accountId > 0L && ownerAccount != accountId) {
          throw new BusinessRejectionException("Account ownership mismatch");
        }
        return ownerAccount;
      }
    }
  }

  private static StorageCancelRow loadStoredCancelRow(
      Connection connection, int characterId, long storageId) throws SQLException {
    Set<String> cols = loadTableColumns(connection, "character_cash_storage");
    String stackExpr = cols.contains("stack_count") ? "COALESCE(stack_count, 1)" : "1";
    String logIdExpr = cols.contains("purchase_log_id") ? "COALESCE(purchase_log_id, 0)" : "0";
    String sql =
        "SELECT id, product_id, status, " + stackExpr + ", " + logIdExpr
            + " FROM character_cash_storage WHERE id = ? AND character_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, storageId);
      stmt.setInt(2, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Storage entry not found");
        }
        String productId = rows.getString(2);
        String status = rows.getString(3);
        if (!"STORED".equals(status) || productId == null || productId.isBlank()) {
          throw new BusinessRejectionException("Storage entry not refundable");
        }
        return new StorageCancelRow(rows.getLong(1), productId, rows.getInt(4), rows.getLong(5));
      }
    }
  }

  private static ProductRefundMeta loadRefundableProduct(Connection connection, String productId)
      throws SQLException {
    Set<String> cols = loadTableColumns(connection, "cash_product");
    if (!cols.contains("is_refundable")) {
      throw new BusinessRejectionException("Refundable flag unavailable");
    }
    String countExpr = cols.contains("item_count") ? "COALESCE(item_count, 1)" : "1";
    String sql =
        "SELECT COALESCE(is_refundable, 0), " + countExpr + " FROM cash_product WHERE product_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setString(1, productId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next() || rows.getInt(1) != 1) {
          throw new BusinessRejectionException("Product is not refundable");
        }
        return new ProductRefundMeta(Math.max(1, rows.getInt(2)), cols.contains("sold_count"));
      }
    }
  }

  private static RefundSplit resolveRefundSplitAndVoidRebateInTx(
      Connection connection, long accountId, int characterId, StorageCancelRow row, long now)
      throws SQLException {
    if (row.purchaseLogId() > 0L) {
      voidOrBlockOrderRebateInTx(connection, accountId, row.purchaseLogId(), now);
      return loadOrderRefundSplit(
          connection, accountId, characterId, row.productId(), row.purchaseLogId());
    }
    rejectLegacyCancelIfPendingRebate(connection, accountId, row.productId());
    return loadLegacyRefundSplit(connection, accountId, characterId, row.productId());
  }

  private static void voidOrBlockOrderRebateInTx(
      Connection connection, long accountId, long purchaseLogId, long now) throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_cashshop_point_ledger")) {
      return;
    }
    String status = null;
    String readSql =
        "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id = ? AND account_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(readSql)) {
      stmt.setLong(1, purchaseLogId);
      stmt.setLong(2, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (rows.next()) {
          status = rows.getString(1);
        }
      }
    }
    if (status == null) {
      return;
    }
    if ("CLAIMED".equalsIgnoreCase(status)) {
      throw new BusinessRejectionException("Order rebate already claimed");
    }
    if (!"PENDING".equalsIgnoreCase(status)) {
      return;
    }
    boolean hasUpdatedAt = loadTableColumns(connection, "p12_cashshop_point_ledger").contains("updated_at");
    String voidSql =
        hasUpdatedAt
            ? "UPDATE p12_cashshop_point_ledger SET status = 'VOIDED', updated_at = ?"
                + " WHERE purchase_log_id = ? AND account_id = ? AND status = 'PENDING'"
            : "UPDATE p12_cashshop_point_ledger SET status = 'VOIDED'"
                + " WHERE purchase_log_id = ? AND account_id = ? AND status = 'PENDING'";
    try (PreparedStatement stmt = connection.prepareStatement(voidSql)) {
      int idx = 1;
      if (hasUpdatedAt) {
        stmt.setLong(idx++, now);
      }
      stmt.setLong(idx++, purchaseLogId);
      stmt.setLong(idx, accountId);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Rebate ledger status changed concurrently");
      }
    }
  }

  private static void rejectLegacyCancelIfPendingRebate(
      Connection connection, long accountId, String productId) throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_cashshop_point_ledger")) {
      return;
    }
    long oidProduct = P12EntitlementTransactions.resolveOidProduct(connection, productId);
    String sql =
        "SELECT COUNT(*) FROM p12_cashshop_point_ledger l"
            + " LEFT JOIN cash_purchase_log p ON p.id = l.purchase_log_id"
            + " WHERE l.account_id = ? AND l.status = 'PENDING'"
            + " AND (p.product_id = ? OR (p.id IS NULL AND (l.oid_product = ? OR l.oid_product = 0)))";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setString(2, productId);
      stmt.setLong(3, oidProduct);
      try (ResultSet rows = stmt.executeQuery()) {
        if (rows.next() && rows.getLong(1) > 0L) {
          throw new BusinessRejectionException("Legacy cancel blocked while pending rebates exist");
        }
      }
    }
  }

  private static RefundSplit loadOrderRefundSplit(
      Connection connection, long accountId, int characterId, String productId, long purchaseLogId)
      throws SQLException {
    Set<String> cols = loadTableColumns(connection, "cash_purchase_log");
    boolean hasSplit = cols.contains("paid_cash_point") && cols.contains("paid_bound_cash_point");
    String sql =
        hasSplit
            ? "SELECT price_point, COALESCE(paid_cash_point, 0), COALESCE(paid_bound_cash_point, 0)"
                + " FROM cash_purchase_log"
                + " WHERE id = ? AND account_id = ? AND character_id = ? AND product_id = ? AND result = 'OK'"
            : "SELECT price_point, 0, 0 FROM cash_purchase_log"
                + " WHERE id = ? AND account_id = ? AND character_id = ? AND product_id = ? AND result = 'OK'";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, purchaseLogId);
      stmt.setLong(2, accountId);
      stmt.setInt(3, characterId);
      stmt.setString(4, productId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Bound purchase log not found");
        }
        int pricePoint = rows.getInt(1);
        int paidCash = rows.getInt(2);
        int paidBound = rows.getInt(3);
        if (pricePoint <= 0 || paidCash < 0 || paidBound < 0) {
          throw new BusinessRejectionException("Invalid original payment split");
        }
        if (paidCash == 0 && paidBound == 0) {
          return new RefundSplit(pricePoint, 0);
        }
        if (Math.addExact(paidCash, paidBound) > pricePoint) {
          throw new BusinessRejectionException("Corrupted payment split exceeds price");
        }
        return new RefundSplit(paidCash, paidBound);
      }
    }
  }

  private static RefundSplit loadLegacyRefundSplit(
      Connection connection, long accountId, int characterId, String productId) throws SQLException {
    String countSql =
        "SELECT SUM(CASE WHEN result = 'OK' THEN 1 ELSE 0 END),"
            + " SUM(CASE WHEN result = 'REFUND' THEN 1 ELSE 0 END)"
            + " FROM cash_purchase_log WHERE account_id = ? AND character_id = ? AND product_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(countSql)) {
      stmt.setLong(1, accountId);
      stmt.setInt(2, characterId);
      stmt.setString(3, productId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next() || rows.getInt(1) <= rows.getInt(2)) {
          throw new BusinessRejectionException("No refundable purchase log");
        }
      }
    }
    String paidSql =
        "SELECT MIN(price_point) FROM cash_purchase_log"
            + " WHERE account_id = ? AND character_id = ? AND product_id = ?"
            + " AND result = 'OK' AND price_point > 0";
    try (PreparedStatement stmt = connection.prepareStatement(paidSql)) {
      stmt.setLong(1, accountId);
      stmt.setInt(2, characterId);
      stmt.setString(3, productId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next() || rows.getInt(1) <= 0) {
          throw new BusinessRejectionException("Invalid original payment amount");
        }
        return new RefundSplit(rows.getInt(1), 0);
      }
    }
  }

  private static void markStorageRefunded(Connection connection, long storageId, int characterId)
      throws SQLException {
    String sql =
        "UPDATE character_cash_storage SET status = 'REFUNDED'"
            + " WHERE id = ? AND character_id = ? AND status = 'STORED'";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, storageId);
      stmt.setInt(2, characterId);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Storage status changed concurrently");
      }
    }
  }

  private static RefundBalanceAfter creditRefundBalances(
      Connection connection, long accountId, RefundSplit split) throws SQLException {
    boolean hasBoundCol = loadTableColumns(connection, "account").contains("bound_cash_point");
    if (split.boundAmount() > 0 && !hasBoundCol) {
      throw new BusinessRejectionException("Bound cash column unavailable");
    }
    if (split.cashAmount() > 0 && split.boundAmount() > 0) {
      String sql =
          "UPDATE account SET cash_point = cash_point + ?, bound_cash_point = bound_cash_point + ?"
              + " WHERE id = ?";
      try (PreparedStatement stmt = connection.prepareStatement(sql)) {
        stmt.setInt(1, split.cashAmount());
        stmt.setInt(2, split.boundAmount());
        stmt.setLong(3, accountId);
        if (stmt.executeUpdate() != 1) {
          throw new BusinessRejectionException("Account refund update failed");
        }
      }
    } else if (split.cashAmount() > 0) {
      String sql = "UPDATE account SET cash_point = cash_point + ? WHERE id = ?";
      try (PreparedStatement stmt = connection.prepareStatement(sql)) {
        stmt.setInt(1, split.cashAmount());
        stmt.setLong(2, accountId);
        if (stmt.executeUpdate() != 1) {
          throw new BusinessRejectionException("Account refund update failed");
        }
      }
    } else if (split.boundAmount() > 0) {
      String sql = "UPDATE account SET bound_cash_point = bound_cash_point + ? WHERE id = ?";
      try (PreparedStatement stmt = connection.prepareStatement(sql)) {
        stmt.setInt(1, split.boundAmount());
        stmt.setLong(2, accountId);
        if (stmt.executeUpdate() != 1) {
          throw new BusinessRejectionException("Account bound refund update failed");
        }
      }
    }
    String readSql =
        hasBoundCol
            ? "SELECT cash_point, bound_cash_point FROM account WHERE id = ?"
            : "SELECT cash_point, 0 FROM account WHERE id = ?";
    try (PreparedStatement read = connection.prepareStatement(readSql)) {
      read.setLong(1, accountId);
      try (ResultSet rows = read.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Account missing after refund");
        }
        return new RefundBalanceAfter(rows.getInt(1), rows.getInt(2));
      }
    }
  }

  private static void decrementSoldCount(Connection connection, String productId)
      throws SQLException {
    String sql =
        "UPDATE cash_product SET sold_count = MAX(0, COALESCE(sold_count, 0) - 1)"
            + " WHERE product_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setString(1, productId);
      stmt.executeUpdate();
    }
  }

  private static void insertRefundLog(
      Connection connection,
      long accountId,
      int characterId,
      String productId,
      RefundSplit split,
      int cashAfter)
      throws SQLException {
    insertPurchaseLogInTx(
        connection,
        accountId,
        characterId,
        productId,
        -split.total(),
        cashAfter,
        "REFUND",
        -split.cashAmount(),
        -split.boundAmount());
  }

  static void recordCashCreditJournalInTx(
      Connection connection,
      int opcode,
      String requestKey,
      long accountId,
      String source,
      long cashAmount,
      long boundAmount,
      long cashAfter,
      long boundAfter)
      throws SQLException {
    if (!UnifiedGameLedgerRepository.enabled()) {
      return;
    }
    validateCreditJournalArgs(opcode, accountId, source, cashAmount, boundAmount, cashAfter, boundAfter);
    assertAccountCreditBalances(connection, accountId, cashAmount, boundAmount, cashAfter, boundAfter);
    installCashJournalTables(connection);
    long timestamp = System.currentTimeMillis();
    long txId = openCashJournalTx(connection, timestamp, opcode, requestKey);
    String sourceAccount = "system:" + source;
    String sinkAccount = "account:" + accountId;
    int pair = 0;
    if (cashAmount > 0L) {
      postCashCreditLeg(
          connection, txId, timestamp, opcode, sourceAccount, sinkAccount, "CASH", cashAmount, cashAfter, ++pair);
    }
    if (boundAmount > 0L) {
      postCashCreditLeg(
          connection, txId, timestamp, opcode, sourceAccount, sinkAccount, "BOUND_CASH", boundAmount, boundAfter, ++pair);
    }
  }

  private static void validateCreditJournalArgs(
      int opcode,
      long accountId,
      String source,
      long cashAmount,
      long boundAmount,
      long cashAfter,
      long boundAfter) {
    if (opcode < 1 || opcode > 65535 || accountId <= 0L || source == null || source.isBlank()) {
      throw new BusinessRejectionException("Invalid cash credit journal metadata");
    }
    if (cashAmount < 0L
        || boundAmount < 0L
        || (cashAmount == 0L && boundAmount == 0L)
        || cashAmount > Integer.MAX_VALUE
        || boundAmount > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Invalid cash credit journal amount");
    }
    if ((cashAmount > 0L && cashAfter < 0L) || (boundAmount > 0L && boundAfter < 0L)) {
      throw new BusinessRejectionException("Negative cash balance after credit");
    }
  }

  private static void assertAccountCreditBalances(
      Connection connection,
      long accountId,
      long cashAmount,
      long boundAmount,
      long cashAfter,
      long boundAfter)
      throws SQLException {
    if (cashAmount > 0L) {
      long matched =
          queryScalar(
              connection,
              "SELECT count(*) FROM account WHERE id=? AND typeof(cash_point)='integer' AND cash_point=?",
              accountId,
              cashAfter);
      if (matched != 1L) {
        throw new BusinessRejectionException("Cash point credit postcondition failed");
      }
    }
    if (boundAmount > 0L) {
      long matched =
          queryScalar(
              connection,
              "SELECT count(*) FROM account WHERE id=? AND typeof(bound_cash_point)='integer'"
                  + " AND bound_cash_point=?",
              accountId,
              boundAfter);
      if (matched != 1L) {
        throw new BusinessRejectionException("Bound cash point credit postcondition failed");
      }
    }
  }

  private static void installCashJournalTables(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      try (ResultSet rows = statement.executeQuery("PRAGMA foreign_keys")) {
        if (!rows.next() || rows.getInt(1) != 1) {
          throw new SQLException("Cash ledger requires SQLite foreign keys");
        }
      }
      if (TradeModels.tableExists(connection, "economy_cash_double_entry_journal")) {
        return;
      }
      statement.execute(CREATE_CASH_TX);
      statement.execute(CREATE_CASH_JOURNAL);
      statement.execute(CREATE_CASH_SYSTEM_ACCOUNT);
      installImmutableTriggers(
          statement,
          "economy_cash_double_entry_journal",
          "tx_id=NEW.tx_id AND pair_no=NEW.pair_no AND side=NEW.side");
      installImmutableTriggers(
          statement, "economy_cash_ledger_tx", "tx_id=NEW.tx_id OR request_key=NEW.request_key");
    }
  }

  private static void installImmutableTriggers(
      Statement statement, String table, String duplicate) throws SQLException {
    for (String action : new String[] {"UPDATE", "DELETE", "INSERT"}) {
      String guard =
          "INSERT".equals(action)
              ? " WHEN EXISTS(SELECT 1 FROM " + table + " WHERE " + duplicate + ")"
              : "";
      String name = table + "_immutable_" + action;
      statement.execute(
          "CREATE TRIGGER IF NOT EXISTS "
              + name
              + " BEFORE "
              + action
              + " ON "
              + table
              + guard
              + " BEGIN SELECT RAISE(ABORT,'Immutable economy record'); END");
    }
  }

  private static long openCashJournalTx(
      Connection connection, long timestamp, int opcode, String requestKey) throws SQLException {
    if (requestKey != null
        && queryScalar(
                connection,
                "SELECT count(*) FROM economy_cash_ledger_tx WHERE request_key=?",
                requestKey)
            != 0L) {
      throw new BusinessRejectionException("Duplicate cash credit settlement");
    }
    return queryScalar(
        connection,
        "INSERT INTO economy_cash_ledger_tx(timestamp_ms,reason_opcode,request_key)"
            + " VALUES(?,?,?) ON CONFLICT(request_key) DO NOTHING RETURNING tx_id",
        timestamp,
        opcode,
        requestKey);
  }

  private static void postCashCreditLeg(
      Connection connection,
      long txId,
      long timestamp,
      int opcode,
      String sourceAccount,
      String sinkAccount,
      String asset,
      long amount,
      long sinkAfter,
      int pair)
      throws SQLException {
    long sourceAfter =
        queryScalar(
            connection,
            "INSERT INTO economy_cash_system_account(account,asset,balance) VALUES(?,?,?)"
                + " ON CONFLICT(account,asset) DO UPDATE SET balance=balance+excluded.balance"
                + " RETURNING balance",
            sourceAccount,
            asset,
            -amount);
    String insertPair =
        "INSERT INTO economy_cash_double_entry_journal"
            + " (tx_id,timestamp_ms,source_account,sink_account,asset_type,"
            + "  delta_amount,reason_opcode,balance_after,pair_no,side)"
            + " VALUES (?1,?2,?3,?4,?5,-?6,?7,?8,?9,-1),"
            + "        (?1,?2,?3,?4,?5, ?6,?7,?10,?9,1)";
    try (PreparedStatement stmt = connection.prepareStatement(insertPair)) {
      stmt.setLong(1, txId);
      stmt.setLong(2, timestamp);
      stmt.setString(3, sourceAccount);
      stmt.setString(4, sinkAccount);
      stmt.setString(5, asset);
      stmt.setLong(6, amount);
      stmt.setInt(7, opcode);
      stmt.setLong(8, sourceAfter);
      stmt.setInt(9, pair);
      stmt.setLong(10, sinkAfter);
      if (stmt.executeUpdate() != 2) {
        throw new SQLException("Incomplete cash credit/debit pair");
      }
    }
  }

  private static long queryScalar(Connection connection, String sql, Object... args)
      throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        stmt.setObject(i + 1, args[i]);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Expected scalar cash journal row");
        }
        return rows.getLong(1);
      }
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

  static void logPurchase(
      FeatureDb owner,
      long logPurchaseId,
      long inputLogPurchaseId,
      String logPurchaseKey,
      int logPurchaseIndex,
      int inputLogPurchaseIndex,
      String inputLogPurchaseKey) {
    ensureOrderBindingSchema(owner.db);
    boolean recordRebate = "OK".equals(inputLogPurchaseKey) && logPurchaseIndex > 0;
    if (recordRebate) {
      P12EntitlementTransactions.ensurePointLedgerSchema(owner.db);
    }
    try (Connection connection = owner.db.open()) {
      SqliteTx.withTransaction(
          connection,
          txConn -> {
            int paidCash = recordRebate ? logPurchaseIndex : 0;
            long purchaseLogId =
                insertPurchaseLogInTx(
                    txConn,
                    logPurchaseId,
                    inputLogPurchaseId,
                    logPurchaseKey,
                    logPurchaseIndex,
                    inputLogPurchaseIndex,
                    inputLogPurchaseKey,
                    paidCash,
                    0);
            if (recordRebate) {
              if (purchaseLogId <= 0L) {
                throw new SQLException("Missing inserted purchase_log_id");
              }
              long oidProduct = P12EntitlementTransactions.resolveOidProduct(txConn, logPurchaseKey);
              P12EntitlementTransactions.recordPointRebateInTx(
                  txConn,
                  purchaseLogId,
                  logPurchaseId,
                  (int) inputLogPurchaseId,
                  oidProduct,
                  logPurchaseIndex,
                  System.currentTimeMillis());
            }
            return Boolean.TRUE;
          },
          Boolean::booleanValue);
    } catch (Exception currentFailure) {
      FeatureDb.log.warn(
          "[feature] \u8d2d\u4e70\u65e5\u5fd7\u5199\u5165\u5931\u8d25: {}",
          currentFailure.getMessage());
      throw new IllegalStateException("Purchase log write failed", currentFailure);
    }
  }
}
