// 【模块职责】本地货币购买的归属、价格、容量和原子发货。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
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
      int cashAfter)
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
    deliverAndDebit(connection, account, character, id, offer, price, cashCost, boundCost, cashAfter);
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
