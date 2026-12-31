// 【模块职责】本地货币购买的归属、价格、容量和原子发货。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.pvp.RankingPersistenceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class CashShopStore {
  private static final Logger log = LoggerFactory.getLogger(CashShopStore.class);
  // Embedded single-player currency only. Read ownership, price and delivery capacity inside one
  // lock.
  record PurchaseOwner(int cash, int roleClass, int bound, int level) {}
  private record SoloPurchaseOutcome(
      FeatureService.Result result, long cashCost, long purchaseLogId) {}

  record CustomPackageItem(long oidProduct, String productId, int itemCount) {}

  static List<CustomPackageItem> loadCustomPackageItemsInTx(
      Connection connection, long parentOidProduct) throws SQLException {
    if (parentOidProduct <= 0L || !TradeModels.tableExists(connection, "direct_purchase_package")) {
      return List.of();
    }
    String sql =
        "SELECT oid_product, product_id, item_count FROM direct_purchase_package"
            + " WHERE parent_oid_product = ? ORDER BY ordinal ASC";
    List<CustomPackageItem> items = new ArrayList<>();
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, parentOidProduct);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          String itemId = rows.getString(2);
          int count = rows.getInt(3);
          if (itemId != null && !itemId.isBlank() && !"#direct#".equals(itemId) && count > 0) {
            items.add(new CustomPackageItem(rows.getLong(1), itemId, count));
          }
        }
      }
    }
    return items;
  }

  static void grantCustomPackageItemsInTx(
      Connection connection,
      int characterId,
      long parentOidProduct,
      List<CustomPackageItem> items)
      throws SQLException {
    if (items == null || items.isEmpty()) {
      throw new BusinessRejectionException("Custom package has no configured items");
    }
    String productKey = "custom_package:" + parentOidProduct;
    for (CustomPackageItem item : items) {
      grantStorageRewardInTx(
          connection, characterId, item.oidProduct(), item.productId(), productKey, item.itemCount());
    }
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

  private static long deliverAndDebit(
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
    ensurePurchaseSplitColumns(connection);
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
            "INSERT INTO cash_purchase_log("
                + "account_id,character_id,product_id,price_point,cash_cost,bound_cost,"
                + "cash_point_after,result) VALUES(?,?,?,?,?,?,?,'OK')")) {
      insertLog.setLong(1, account);
      insertLog.setLong(2, character);
      insertLog.setString(3, id);
      insertLog.setInt(4, price);
      insertLog.setInt(5, cashCost);
      insertLog.setInt(6, boundCost);
      insertLog.setInt(7, cashAfter);
      insertLog.executeUpdate();
    }
    long purchaseLogId = P12EntitlementTransactions.lastInsertRowId(connection);
    int slot = InventoryStorageStore.nextSlotIndex(connection, character, "PURCHASE");
    try (var insertStorage =
        connection.prepareStatement(
            "INSERT INTO character_cash_storage("
                + "character_id,item_row_id,item_id,product_id,"
                + "status,tab,slot_index,stack_count,purchase_log_id)"
                + " VALUES(?,?,?,?,'STORED','PURCHASE',?,?,?)")) {
      insertStorage.setLong(1, character);
      insertStorage.setLong(2, offer.itemRowId());
      insertStorage.setString(3, offer.itemId());
      insertStorage.setString(4, id);
      insertStorage.setInt(5, slot);
      insertStorage.setInt(6, offer.units());
      insertStorage.setLong(7, purchaseLogId);
      insertStorage.executeUpdate();
    }
    long storageId = P12EntitlementTransactions.lastInsertRowId(connection);
    if (storageId <= 0L || purchaseLogId <= 0L) {
      throw new IllegalStateException("Failed to resolve purchase order binding ids");
    }
    insertOrderMeta(connection, storageId, purchaseLogId, account, character, id, price, cashCost, boundCost);
    if (purchaseLogId > 0L && cashCost > 0) {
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
    return purchaseLogId;
  }

  static FeatureService.Result performSoloPurchase(
      FeatureDb owner, Connection connection, long account, long character, String id)
      throws Exception {
    return performSoloPurchaseDetailed(owner, connection, account, character, id).result();
  }

  private static SoloPurchaseOutcome performSoloPurchaseDetailed(
      FeatureDb owner, Connection connection, long account, long character, String id)
      throws Exception {
    var buyer = loadPurchaseOwner(connection, account, character);
    int cash = buyer.cash();
    var offer = CashShopCatalogPolicy.loadOffer(owner, connection, id);
    if (!CashShopCatalogPolicy.isOfferAvailable(
        connection, offer, account, buyer.roleClass(), DailyGrants.now())) {
      return new SoloPurchaseOutcome(
          new FeatureService.Result(false, "UNAVAILABLE", "此商品不适用于当前角色或活动。", cash), 0L, 0L);
    }
    int price = offer.effectivePrice();
    int boundCost = offer.allowBound() ? Math.min(Math.max(0, buyer.bound()), price) : 0;
    int cashCost = price - boundCost;
    if (price < 1 || cash < cashCost) {
      return new SoloPurchaseOutcome(
          new FeatureService.Result(false, "NO_CASH", "点券不足或商品配置无效。", cash), 0L, 0L);
    }
    if (storageFull(connection, character, buyer.level())
        || !CashShopCatalogPolicy.withinPurchaseLimits(
            connection, account, character, id, offer.purchaseLimit(), offer.accountMaxQuantity())
        || !CashShopCatalogPolicy.reserveGlobalStock(connection, id)) {
      return new SoloPurchaseOutcome(
          new FeatureService.Result(false, "LIMIT", "保存箱已满或超出购买限额。", cash), 0L, 0L);
    }
    int cashAfter = cash - cashCost;
    int boundAfter = buyer.bound() - boundCost;
    long purchaseLogId =
        deliverAndDebit(
            connection,
            account,
            character,
            id,
            offer,
            price,
            cashCost,
            boundCost,
            cashAfter,
            boundAfter);
    return new SoloPurchaseOutcome(
        new FeatureService.Result(true, "OK", "购买成功", cashAfter), cashCost, purchaseLogId);
  }

  static FeatureService.Result soloPurchase(
      FeatureDb owner, long account, long character, String id) {
    if (!owner.db.solo().enabled()) {
      throw new IllegalStateException("Solo purchase requires the solo profile");
    }
    P12EntitlementTransactions.ensurePointLedgerSchema(owner.db);
    SoloPurchaseOutcome outcome;
    try (var connection = owner.db.open()) {
      outcome =
          SqliteTx.withTransaction(
              connection,
              c -> performSoloPurchaseDetailed(owner, c, account, character, id),
              o -> o.result().ok());
    } catch (Exception failure) {
      throw new IllegalStateException("Local-currency checkout failed", failure);
    }
    if (outcome.result().ok() && outcome.cashCost() > 0L) {
      recordVipCashUsagePostCommit(
          owner.db, (int) character, outcome.cashCost(), "cashshop:solo:" + outcome.purchaseLogId());
    }
    return outcome.result();
  }

  static void recordVipCashUsagePostCommit(
      org.jfzr.data.Database db, int characterId, long cashSpent, String txKey) {
    if (!Boolean.parseBoolean(System.getProperty("jfzr.ranking.vipCashWrite", "true"))
        || db == null
        || characterId <= 0
        || cashSpent <= 0L) {
      return;
    }
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      RankingPersistenceService.recordVipCashUsage(dao, characterId, "", cashSpent, txKey);
    } catch (RuntimeException failure) {
      log.warn(
          "[vip-rank] post-commit cash usage record failed char={} amount={} tx={}: {}",
          characterId,
          cashSpent,
          txKey,
          failure.getMessage());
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
    if (row.stackCount() <= 0 || row.stackCount() < meta.itemCount()) {
      throw new BusinessRejectionException("Partially split storage item cannot be refunded");
    }
    OrderRefundMeta orderMeta = null;
    if (TradeModels.tableExists(connection, "cash_purchase_order_meta")) {
      try {
        orderMeta = loadRefundableOrder(connection, row.storageId(), resolvedAccount, characterId, row.productId());
      } catch (BusinessRejectionException ignored) {
        orderMeta = null;
      }
    }
    if (orderMeta != null) {
      markOrderMetaRefunded(connection, row.storageId(), resolvedAccount, characterId, row.productId());
    }
    PurchaseSplit paid =
        loadRefundablePurchaseSplit(
            connection, resolvedAccount, characterId, row.productId(), row.purchaseLogId());
    P12EntitlementTransactions.cancelRebateForPurchaseInTx(
        connection, row.purchaseLogId(), resolvedAccount, System.currentTimeMillis());
    markStorageRefunded(connection, row.storageId(), characterId);
    RefundBalances after =
        creditRefundCurrencies(connection, resolvedAccount, paid.cashCost(), paid.boundCost());
    org.jfzr.economy.zenith.CashPointJournal.refund(
        connection,
        P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
        "cancel_purchase:" + row.storageId() + ":" + row.purchaseLogId(),
        resolvedAccount,
        "cash_shop",
        paid.cashCost(),
        paid.boundCost(),
        after.cashAfter(),
        after.boundAfter());
    if (meta.hasSoldCount()) {
      decrementSoldCount(connection, row.productId());
    }
    insertRefundLog(connection, resolvedAccount, characterId, row.productId(), paid, after.cashAfter());
    return true;
  }

  private record StorageCancelRow(
      long storageId, String productId, int stackCount, long purchaseLogId) {}

  private record ProductRefundMeta(int itemCount, boolean hasSoldCount) {}

  private record OrderRefundMeta(
      long purchaseLogId, int pricePoint, int cashRefund, int boundRefund) {}

  private static void ensureOrderMetaTable(Connection connection) throws SQLException {
    try (var stmt = connection.createStatement()) {
      stmt.executeUpdate(
          "CREATE TABLE IF NOT EXISTS cash_purchase_order_meta("
              + "storage_id INTEGER PRIMARY KEY,"
              + " purchase_log_id INTEGER NOT NULL UNIQUE,"
              + " account_id INTEGER NOT NULL,"
              + " character_id INTEGER NOT NULL,"
              + " product_id TEXT NOT NULL,"
              + " price_point INTEGER NOT NULL,"
              + " cash_cost INTEGER NOT NULL DEFAULT 0,"
              + " bound_cost INTEGER NOT NULL DEFAULT 0,"
              + " refunded_at TEXT)");
    }
  }

  private static void insertOrderMeta(
      Connection connection,
      long storageId,
      long purchaseLogId,
      long accountId,
      long characterId,
      String productId,
      int pricePoint,
      int cashCost,
      int boundCost)
      throws SQLException {
    ensureOrderMetaTable(connection);
    String sql =
        "INSERT INTO cash_purchase_order_meta("
            + "storage_id, purchase_log_id, account_id, character_id, product_id,"
            + " price_point, cash_cost, bound_cost, refunded_at)"
            + " VALUES(?, ?, ?, ?, ?, ?, ?, ?, NULL)";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, storageId);
      stmt.setLong(2, purchaseLogId);
      stmt.setLong(3, accountId);
      stmt.setLong(4, characterId);
      stmt.setString(5, productId);
      stmt.setInt(6, pricePoint);
      stmt.setInt(7, cashCost);
      stmt.setInt(8, boundCost);
      stmt.executeUpdate();
    }
  }

  private record PurchaseSplit(int pricePoint, int cashCost, int boundCost) {}

  private record RefundBalances(int cashAfter, int boundAfter) {}

  static void ensurePurchaseSplitColumns(Connection connection) throws SQLException {
    if (TradeModels.tableExists(connection, "cash_purchase_log")) {
      Set<String> logCols = loadTableColumns(connection, "cash_purchase_log");
      addColumnIfMissing(
          connection, "cash_purchase_log", logCols, "cash_cost", "INTEGER NOT NULL DEFAULT 0");
      addColumnIfMissing(
          connection, "cash_purchase_log", logCols, "bound_cost", "INTEGER NOT NULL DEFAULT 0");
    }
    if (TradeModels.tableExists(connection, "character_cash_storage")) {
      Set<String> storageCols = loadTableColumns(connection, "character_cash_storage");
      addColumnIfMissing(
          connection,
          "character_cash_storage",
          storageCols,
          "purchase_log_id",
          "INTEGER NOT NULL DEFAULT 0");
    }
  }

  private static void addColumnIfMissing(
      Connection connection, String table, Set<String> cols, String column, String definition)
      throws SQLException {
    if (cols.contains(column.toLowerCase(Locale.ROOT))) {
      return;
    }
    try (Statement st = connection.createStatement()) {
      st.executeUpdate("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
    } catch (SQLException ex) {
      String msg = ex.getMessage();
      if (msg == null || !msg.toLowerCase(Locale.ROOT).contains("duplicate column")) {
        throw ex;
      }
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
    boolean hasTab = cols.contains("tab");
    boolean hasPurchaseLogId = cols.contains("purchase_log_id");
    String stackExpr = cols.contains("stack_count") ? "COALESCE(stack_count, 1)" : "1";
    String tabExpr = hasTab ? "tab" : "'PURCHASE'";
    String tabFilter = hasTab ? " AND tab = 'PURCHASE'" : "";
    String sql =
        "SELECT id, product_id, status, " + stackExpr + ", " + tabExpr
            + ", " + (hasPurchaseLogId ? "COALESCE(purchase_log_id, 0)" : "0")
            + " FROM character_cash_storage WHERE id = ? AND character_id = ?" + tabFilter;
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, storageId);
      stmt.setInt(2, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Storage entry not found");
        }
        String productId = rows.getString(2);
        String status = rows.getString(3);
        int stackCount = rows.getInt(4);
        String tab = rows.getString(5);
        long purchaseLogId = rows.getLong(6);
        if (!"STORED".equals(status) || (hasTab && !"PURCHASE".equals(tab))
            || productId == null || productId.isBlank()) {
          throw new BusinessRejectionException("Storage entry not refundable");
        }
        if (purchaseLogId <= 0L) {
          throw new BusinessRejectionException("Unlinked storage item cannot be refunded");
        }
        return new StorageCancelRow(rows.getLong(1), productId, stackCount, purchaseLogId);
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

  private static OrderRefundMeta loadRefundableOrder(
      Connection connection, long storageId, long accountId, int characterId, String productId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "cash_purchase_order_meta")) {
      throw new BusinessRejectionException("No bound purchase order for storage item");
    }
    String sql =
        "SELECT purchase_log_id, account_id, character_id, product_id,"
            + " price_point, cash_cost, bound_cost, refunded_at"
            + " FROM cash_purchase_order_meta WHERE storage_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, storageId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("No bound purchase order for storage item");
        }
        long metaAccount = rows.getLong(2);
        int metaChar = rows.getInt(3);
        String metaProduct = rows.getString(4);
        int pricePoint = rows.getInt(5);
        int cashCost = rows.getInt(6);
        int boundCost = rows.getInt(7);
        String refundedAt = rows.getString(8);
        if (metaAccount != accountId
            || metaChar != characterId
            || !productId.equals(metaProduct)
            || refundedAt != null) {
          throw new BusinessRejectionException("No bound purchase order for storage item");
        }
        return resolveOrderRefundSplit(rows.getLong(1), pricePoint, cashCost, boundCost);
      }
    }
  }

  private static OrderRefundMeta resolveOrderRefundSplit(
      long purchaseLogId, int pricePoint, int cashCost, int boundCost) {
    if (pricePoint <= 0 || cashCost < 0 || boundCost < 0) {
      throw new BusinessRejectionException("Invalid original payment amount");
    }
    if (cashCost == 0 && boundCost == 0) {
      return new OrderRefundMeta(purchaseLogId, pricePoint, pricePoint, 0);
    }
    if ((long) cashCost + (long) boundCost != pricePoint) {
      throw new BusinessRejectionException("Invalid original payment amount");
    }
    return new OrderRefundMeta(purchaseLogId, pricePoint, cashCost, boundCost);
  }

  private static void markOrderMetaRefunded(
      Connection connection, long storageId, long accountId, int characterId, String productId)
      throws SQLException {
    String sql =
        "UPDATE cash_purchase_order_meta SET refunded_at = CURRENT_TIMESTAMP"
            + " WHERE storage_id = ? AND account_id = ? AND character_id = ?"
            + " AND product_id = ? AND refunded_at IS NULL";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, storageId);
      stmt.setLong(2, accountId);
      stmt.setInt(3, characterId);
      stmt.setString(4, productId);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Purchase order already refunded");
      }
    }
  }

  private static PurchaseSplit loadRefundablePurchaseSplit(
      Connection connection,
      long accountId,
      int characterId,
      String productId,
      long purchaseLogId)
      throws SQLException {
    Set<String> logCols = loadTableColumns(connection, "cash_purchase_log");
    if (!logCols.contains("cash_cost") || !logCols.contains("bound_cost")) {
      throw new BusinessRejectionException("Purchase payment split unavailable");
    }
    String dupSql =
        "SELECT COUNT(*) FROM character_cash_storage"
            + " WHERE purchase_log_id = ? AND status = 'REFUNDED'";
    try (PreparedStatement stmt = connection.prepareStatement(dupSql)) {
      stmt.setLong(1, purchaseLogId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (rows.next() && rows.getInt(1) > 0) {
          throw new BusinessRejectionException("Purchase log already refunded");
        }
      }
    }
    String paidSql =
        "SELECT account_id, character_id, product_id, price_point,"
            + " COALESCE(cash_cost, 0), COALESCE(bound_cost, 0), result"
            + " FROM cash_purchase_log WHERE id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(paidSql)) {
      stmt.setLong(1, purchaseLogId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Original purchase log not found");
        }
        long logAccount = rows.getLong(1);
        int logCharacter = rows.getInt(2);
        String logProduct = rows.getString(3);
        int pricePoint = rows.getInt(4);
        int cashCost = rows.getInt(5);
        int boundCost = rows.getInt(6);
        String result = rows.getString(7);
        if (logAccount != accountId
            || logCharacter != characterId
            || !productId.equals(logProduct)
            || !"OK".equals(result)) {
          throw new BusinessRejectionException("Purchase log ownership or status mismatch");
        }
        if (pricePoint <= 0
            || cashCost < 0
            || boundCost < 0
            || (long) cashCost + (long) boundCost != (long) pricePoint) {
          throw new BusinessRejectionException("Invalid or unproven original payment split");
        }
        return new PurchaseSplit(pricePoint, cashCost, boundCost);
      }
    }
  }

  private static void markStorageRefunded(Connection connection, long storageId, int characterId)
      throws SQLException {
    boolean hasTab = TradeModels.columnExists(connection, "character_cash_storage", "tab");
    String tabFilter = hasTab ? " AND tab = 'PURCHASE'" : "";
    String sql =
        "UPDATE character_cash_storage SET status = 'REFUNDED'"
            + " WHERE id = ? AND character_id = ? AND status = 'STORED'"
            + tabFilter;
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, storageId);
      stmt.setInt(2, characterId);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Storage status changed concurrently");
      }
    }
  }

  private static int creditRefundCash(
      Connection connection, long accountId, int cashRefund, int boundRefund) throws SQLException {
    if (cashRefund < 0 || boundRefund < 0 || (cashRefund == 0 && boundRefund == 0)) {
      throw new BusinessRejectionException("Invalid original payment amount");
    }
    boolean hasBound = TradeModels.columnExists(connection, "account", "bound_cash_point");
    if (boundRefund > 0 && !hasBound) {
      throw new BusinessRejectionException("Bound cash column unavailable");
    }
    verifyRefundOverflow(connection, accountId, cashRefund, boundRefund, hasBound);
    applyRefundUpdate(connection, accountId, cashRefund, boundRefund);
    return readAccountCashChecked(connection, accountId);
  }

  private static void verifyRefundOverflow(
      Connection connection, long accountId, int cashRefund, int boundRefund, boolean hasBound)
      throws SQLException {
    String sql =
        hasBound
            ? "SELECT cash_point, COALESCE(bound_cash_point, 0) FROM account WHERE id = ?"
            : "SELECT cash_point FROM account WHERE id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Account refund update failed");
        }
        long currentCash = rows.getLong(1);
        long currentBound = hasBound ? rows.getLong(2) : 0L;
        if (cashRefund > 0
            && (currentCash < 0L || currentCash + (long) cashRefund > Integer.MAX_VALUE)) {
          throw new BusinessRejectionException("Account cash balance would overflow");
        }
        if (boundRefund > 0
            && (currentBound < 0L || currentBound + (long) boundRefund > Integer.MAX_VALUE)) {
          throw new BusinessRejectionException("Account cash balance would overflow");
        }
      }
    }
  }

  private static void applyRefundUpdate(
      Connection connection, long accountId, int cashRefund, int boundRefund) throws SQLException {
    if (boundRefund > 0) {
      String sql =
          "UPDATE account SET cash_point = cash_point + ?,"
              + " bound_cash_point = COALESCE(bound_cash_point, 0) + ?"
              + " WHERE id = ? AND cash_point >= 0 AND cash_point <= ?"
              + " AND COALESCE(bound_cash_point, 0) >= 0 AND COALESCE(bound_cash_point, 0) <= ?";
      try (PreparedStatement stmt = connection.prepareStatement(sql)) {
        stmt.setInt(1, cashRefund);
        stmt.setInt(2, boundRefund);
        stmt.setLong(3, accountId);
        stmt.setInt(4, Integer.MAX_VALUE - cashRefund);
        stmt.setInt(5, Integer.MAX_VALUE - boundRefund);
        if (stmt.executeUpdate() != 1) {
          throw new BusinessRejectionException("Account cash balance would overflow");
        }
      }
      return;
    }
    String sql =
        "UPDATE account SET cash_point = cash_point + ?"
            + " WHERE id = ? AND cash_point >= 0 AND cash_point <= ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, cashRefund);
      stmt.setLong(2, accountId);
      stmt.setInt(3, Integer.MAX_VALUE - cashRefund);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Account cash balance would overflow");
      }
    }
  }

  private static int readAccountCashChecked(Connection connection, long accountId)
      throws SQLException {
    try (PreparedStatement read =
        connection.prepareStatement("SELECT cash_point FROM account WHERE id = ?")) {
      read.setLong(1, accountId);
      try (ResultSet rows = read.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Account refund update failed");
        }
        long after = rows.getLong(1);
        if (after < 0L || after > Integer.MAX_VALUE) {
          throw new BusinessRejectionException("Account cash balance would overflow");
        }
        return (int) after;
      }
    }
    }
  }

  private static RefundBalances creditRefundCurrencies(
      Connection connection, long accountId, int cashRefund, int boundRefund) throws SQLException {
    boolean hasBoundCol = loadTableColumns(connection, "account").contains("bound_cash_point");
    if (boundRefund > 0 && !hasBoundCol) {
      throw new BusinessRejectionException("Bound cash column unavailable");
    }
    long currentCash;
    long currentBound = 0L;
    String readSql =
        hasBoundCol
            ? "SELECT cash_point, bound_cash_point FROM account WHERE id = ?"
            : "SELECT cash_point FROM account WHERE id = ?";
    try (PreparedStatement read = connection.prepareStatement(readSql)) {
      read.setLong(1, accountId);
      try (ResultSet rows = read.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Account not found for refund");
        }
        currentCash = rows.getLong(1);
        if (hasBoundCol) {
          currentBound = rows.getLong(2);
        }
      }
    }
    long newCash = currentCash + cashRefund;
    long newBound = currentBound + boundRefund;
    if (newCash > Integer.MAX_VALUE || newBound > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Refund exceeds account currency cap");
    }
    String updateSql =
        hasBoundCol
            ? "UPDATE account SET cash_point = cash_point + ?, bound_cash_point = bound_cash_point + ?"
                + " WHERE id = ? AND cash_point = ? AND bound_cash_point = ?"
            : "UPDATE account SET cash_point = cash_point + ? WHERE id = ? AND cash_point = ?";
    try (PreparedStatement stmt = connection.prepareStatement(updateSql)) {
      if (hasBoundCol) {
        stmt.setInt(1, cashRefund);
        stmt.setInt(2, boundRefund);
        stmt.setLong(3, accountId);
        stmt.setLong(4, currentCash);
        stmt.setLong(5, currentBound);
      } else {
        stmt.setInt(1, cashRefund);
        stmt.setLong(2, accountId);
        stmt.setLong(3, currentCash);
      }
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Account refund update failed");
      }
    }
    return new RefundBalances((int) newCash, (int) newBound);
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
      PurchaseSplit paid,
      int cashAfter)
      throws SQLException {
    String sql =
        "INSERT INTO cash_purchase_log(account_id, character_id, product_id, price_point,"
            + " cash_cost, bound_cost, cash_point_after, result)"
            + " VALUES(?, ?, ?, ?, ?, ?, ?, 'REFUND')";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setInt(2, characterId);
      stmt.setString(3, productId);
      stmt.setInt(4, -paid.pricePoint());
      stmt.setInt(5, -paid.cashCost());
      stmt.setInt(6, -paid.boundCost());
      stmt.setInt(7, cashAfter);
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
