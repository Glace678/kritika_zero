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
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;

final class CashShopStore {
  // Embedded single-player currency only. Read ownership, price and delivery capacity inside one
  // lock.
  record PurchaseOwner(int cash, int roleClass, int bound, int level) {}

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
    int slot = InventoryStorageStore.nextSlotIndex(connection, character, "PURCHASE");
    try (var insertStorage =
        connection.prepareStatement(
            "INSERT INTO"
                + " character_cash_storage(character_id,item_row_id,item_id,product_id,"
                + "status,tab,slot_index,stack_count)"
                + " VALUES(?,?,?,?,'STORED','PURCHASE',?,?)")) {
      insertStorage.setLong(1, character);
      insertStorage.setLong(2, offer.itemRowId());
      insertStorage.setString(3, offer.itemId());
      insertStorage.setString(4, id);
      insertStorage.setInt(5, slot);
      insertStorage.setInt(6, offer.units());
      insertStorage.executeUpdate();
    }
    long storageId = P12EntitlementTransactions.lastInsertRowId(connection);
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
    try (var insertLog =
        connection.prepareStatement(
            "INSERT INTO"
                + " cash_purchase_log(account_id,character_id,product_id,price_point,cash_point_after,result)"
                + " VALUES(?,?,?,?,?,'OK')")) {
      insertLog.setLong(1, account);
      insertLog.setLong(2, character);
      insertLog.setString(3, id);
      insertLog.setInt(4, price);
      insertLog.setInt(5, cashAfter);
      insertLog.executeUpdate();
    }
    long purchaseLogId = P12EntitlementTransactions.lastInsertRowId(connection);
    long now = System.currentTimeMillis();
    if (storageId > 0L && purchaseLogId > 0L) {
      insertOrderMetaInTx(
          connection, storageId, purchaseLogId, account, character, id, price, cashCost, boundCost, now);
    }
    if (purchaseLogId > 0L && cashCost > 0) {
      long oidProduct = P12EntitlementTransactions.resolveOidProduct(connection, id);
      P12EntitlementTransactions.recordPointRebateInTx(
          connection,
          purchaseLogId,
          account,
          (int) character,
          oidProduct,
          cashCost,
          now);
    }
    org.jfzr.economy.zenith.CashPointJournal.consume(
        connection, 0xC30D, null, account, "cash_shop", cashCost, boundCost, cashAfter, boundAfter);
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
    int refundableCash =
        loadRefundablePaidAmount(connection, resolvedAccount, characterId, row.productId());
    markStorageRefunded(connection, row.storageId(), characterId);
    int netCashRefund =
        settlePurchaseRebateOnCancelInTx(
            connection,
            resolvedAccount,
            characterId,
            row.storageId(),
            row.productId(),
            refundableCash);
    int cashAfter =
        netCashRefund > 0
            ? creditRefundCash(connection, resolvedAccount, netCashRefund)
            : readAccountCashPoint(connection, resolvedAccount);
    if (meta.hasSoldCount()) {
      decrementSoldCount(connection, row.productId());
    }
    insertRefundLog(
        connection, resolvedAccount, characterId, row.productId(), netCashRefund, cashAfter);
    return true;
  }

  private record StorageCancelRow(long storageId, String productId, int stackCount) {}

  private record ProductRefundMeta(int itemCount, boolean hasSoldCount) {}

  private record RebateLedgerRow(long ledgerId, long rebatePoints, String status) {}

  private static void ensureOrderMetaTableInTx(Connection connection) throws SQLException {
    if (TradeModels.tableExists(connection, "cash_purchase_order_meta")) {
      return;
    }
    try (Statement st = connection.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS cash_purchase_order_meta ("
              + "storage_id INTEGER PRIMARY KEY,"
              + "purchase_log_id INTEGER NOT NULL UNIQUE,"
              + "account_id INTEGER NOT NULL,"
              + "character_id INTEGER NOT NULL,"
              + "product_id TEXT NOT NULL,"
              + "price_point INTEGER NOT NULL,"
              + "cash_cost INTEGER NOT NULL,"
              + "bound_cost INTEGER NOT NULL DEFAULT 0,"
              + "rebate_settled_points INTEGER NOT NULL DEFAULT 0,"
              + "created_at INTEGER NOT NULL)");
    }
  }

  private static void insertOrderMetaInTx(
      Connection connection,
      long storageId,
      long purchaseLogId,
      long accountId,
      long characterId,
      String productId,
      int pricePoint,
      int cashCost,
      int boundCost,
      long createdAt)
      throws SQLException {
    ensureOrderMetaTableInTx(connection);
    String sql =
        "INSERT INTO cash_purchase_order_meta("
            + "storage_id, purchase_log_id, account_id, character_id, product_id,"
            + " price_point, cash_cost, bound_cost, rebate_settled_points, created_at)"
            + " VALUES(?, ?, ?, ?, ?, ?, ?, ?, 0, ?)";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, storageId);
      stmt.setLong(2, purchaseLogId);
      stmt.setLong(3, accountId);
      stmt.setLong(4, characterId);
      stmt.setString(5, productId);
      stmt.setInt(6, pricePoint);
      stmt.setInt(7, cashCost);
      stmt.setInt(8, boundCost);
      stmt.setLong(9, createdAt);
      stmt.executeUpdate();
    }
  }

  private static int settlePurchaseRebateOnCancelInTx(
      Connection connection,
      long accountId,
      int characterId,
      long storageId,
      String productId,
      int refundableCash)
      throws SQLException {
    ensureOrderMetaTableInTx(connection);
    if (!TradeModels.tableExists(connection, "p12_cashshop_point_ledger")) {
      return refundableCash;
    }
    long mappedPurchaseLogId = loadOrderMetaPurchaseLogId(connection, storageId, accountId, characterId);
    boolean hasOrderMeta = mappedPurchaseLogId > 0L;
    RebateLedgerRow ledger =
        hasOrderMeta
            ? loadRebateLedgerByPurchaseLogId(connection, mappedPurchaseLogId, accountId)
            : loadLegacyUnsettledRebateLedger(connection, accountId, characterId, productId);
    if (ledger == null) {
      return refundableCash;
    }
    String status = ledger.status() == null ? "" : ledger.status().trim().toUpperCase(Locale.ROOT);
    if ("PENDING".equals(status)) {
      revokePendingRebateInTx(connection, ledger.ledgerId(), accountId, System.currentTimeMillis());
      return refundableCash;
    }
    if ("CLAIMED".equals(status)) {
      return clawbackClaimedRebateInTx(
          connection, ledger, accountId, storageId, hasOrderMeta, refundableCash);
    }
    throw new BusinessRejectionException("Rebate ledger already settled: " + status);
  }

  private static long loadOrderMetaPurchaseLogId(
      Connection connection, long storageId, long accountId, int characterId) throws SQLException {
    String sql =
        "SELECT purchase_log_id FROM cash_purchase_order_meta"
            + " WHERE storage_id = ? AND account_id = ? AND character_id = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, storageId);
      stmt.setLong(2, accountId);
      stmt.setInt(3, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static RebateLedgerRow loadRebateLedgerByPurchaseLogId(
      Connection connection, long purchaseLogId, long accountId) throws SQLException {
    String sql =
        "SELECT ledger_id, rebate_points, status FROM p12_cashshop_point_ledger"
            + " WHERE purchase_log_id = ? AND account_id = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, purchaseLogId);
      stmt.setLong(2, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new RebateLedgerRow(rows.getLong(1), rows.getLong(2), rows.getString(3));
      }
    }
  }

  private static RebateLedgerRow loadLegacyUnsettledRebateLedger(
      Connection connection, long accountId, int characterId, String productId)
      throws SQLException {
    long oidProduct = P12EntitlementTransactions.resolveOidProduct(connection, productId);
    String sql =
        "SELECT ledger_id, rebate_points, status FROM p12_cashshop_point_ledger"
            + " WHERE account_id = ? AND character_id = ? AND oid_product = ?"
            + " AND status IN ('PENDING', 'CLAIMED')"
            + " ORDER BY ledger_id DESC LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setInt(2, characterId);
      stmt.setLong(3, oidProduct);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new RebateLedgerRow(rows.getLong(1), rows.getLong(2), rows.getString(3));
      }
    }
  }

  private static void revokePendingRebateInTx(
      Connection connection, long ledgerId, long accountId, long now) throws SQLException {
    String sql =
        "UPDATE p12_cashshop_point_ledger"
            + " SET status = 'REVOKED', rebate_points = 0, claimed_at = ?"
            + " WHERE ledger_id = ? AND account_id = ? AND status = 'PENDING'";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, now);
      stmt.setLong(2, ledgerId);
      stmt.setLong(3, accountId);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Pending rebate ledger status changed concurrently");
      }
    }
  }

  private static int clawbackClaimedRebateInTx(
      Connection connection,
      RebateLedgerRow ledger,
      long accountId,
      long storageId,
      boolean hasOrderMeta,
      int refundableCash)
      throws SQLException {
    long rebatePoints = ledger.rebatePoints();
    if (rebatePoints < 0L || rebatePoints > refundableCash) {
      throw new BusinessRejectionException("Claimed rebate exceeds refundable cash");
    }
    String sql =
        "UPDATE p12_cashshop_point_ledger SET status = 'CLAWBACK'"
            + " WHERE ledger_id = ? AND account_id = ? AND status = 'CLAIMED'";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, ledger.ledgerId());
      stmt.setLong(2, accountId);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Claimed rebate ledger status changed concurrently");
      }
    }
    if (hasOrderMeta) {
      recordOrderMetaRebateSettledInTx(connection, storageId, accountId, rebatePoints);
    }
    return refundableCash - (int) rebatePoints;
  }

  private static void recordOrderMetaRebateSettledInTx(
      Connection connection, long storageId, long accountId, long rebatePoints)
      throws SQLException {
    String sql =
        "UPDATE cash_purchase_order_meta SET rebate_settled_points = ?"
            + " WHERE storage_id = ? AND account_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, rebatePoints);
      stmt.setLong(2, storageId);
      stmt.setLong(3, accountId);
      stmt.executeUpdate();
    }
  }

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
    String sql =
        "SELECT id, product_id, status, " + stackExpr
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
        return new StorageCancelRow(rows.getLong(1), productId, rows.getInt(4));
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

  private static int loadRefundablePaidAmount(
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
        "SELECT price_point FROM cash_purchase_log"
            + " WHERE account_id = ? AND character_id = ? AND product_id = ? AND result = 'OK'"
            + " ORDER BY id DESC LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(paidSql)) {
      stmt.setLong(1, accountId);
      stmt.setInt(2, characterId);
      stmt.setString(3, productId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next() || rows.getInt(1) <= 0) {
          throw new BusinessRejectionException("Invalid original payment amount");
        }
        return rows.getInt(1);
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

  private static int creditRefundCash(Connection connection, long accountId, int refundAmount)
      throws SQLException {
    String updateSql = "UPDATE account SET cash_point = cash_point + ? WHERE id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(updateSql)) {
      stmt.setInt(1, refundAmount);
      stmt.setLong(2, accountId);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Account refund update failed");
      }
    }
    return readAccountCashPoint(connection, accountId);
  }

  private static int readAccountCashPoint(Connection connection, long accountId)
      throws SQLException {
    try (PreparedStatement read =
        connection.prepareStatement("SELECT cash_point FROM account WHERE id = ?")) {
      read.setLong(1, accountId);
      try (ResultSet rows = read.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Account not found for refund");
        }
        return rows.getInt(1);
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
      int refundAmount,
      int cashAfter)
      throws SQLException {
    String sql =
        "INSERT INTO cash_purchase_log(account_id, character_id, product_id, price_point,"
            + " cash_point_after, result) VALUES(?, ?, ?, ?, ?, 'REFUND')";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setInt(2, characterId);
      stmt.setString(3, productId);
      stmt.setInt(4, -refundAmount);
      stmt.setInt(5, cashAfter);
      stmt.executeUpdate();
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
    boolean recordRebate = "OK".equals(inputLogPurchaseKey) && logPurchaseIndex > 0;
    if (recordRebate) {
      P12EntitlementTransactions.ensurePointLedgerSchema(owner.db);
    }
    try (Connection connection = owner.db.open()) {
      SqliteTx.withTransaction(
          connection,
          txConn -> {
            try (PreparedStatement insertCashPurchaseLog =
                txConn.prepareStatement(
                    "INSERT INTO cash_purchase_log(account_id, character_id, product_id, price_point,"
                        + " cash_point_after, result) VALUES(?,?,?,?,?,?)")) {
              insertCashPurchaseLog.setLong(1, logPurchaseId);
              insertCashPurchaseLog.setLong(2, inputLogPurchaseId);
              insertCashPurchaseLog.setString(3, logPurchaseKey);
              insertCashPurchaseLog.setInt(4, logPurchaseIndex);
              insertCashPurchaseLog.setInt(5, inputLogPurchaseIndex);
              insertCashPurchaseLog.setString(6, inputLogPurchaseKey);
              insertCashPurchaseLog.executeUpdate();
            }
            if (recordRebate) {
              long purchaseLogId = P12EntitlementTransactions.lastInsertRowId(txConn);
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
    }
  }
}
