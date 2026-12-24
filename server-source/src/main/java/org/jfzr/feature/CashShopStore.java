// 【模块职责】本地货币购买的归属、价格、容量和原子发货。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;

final class CashShopStore {
  // Embedded single-player currency only. Read ownership, price and delivery capacity inside one
  // lock.
  record PurchaseOwner(int cash, int roleClass, int bound, int level) {}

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

  record PurchaseOffer(
      long row,
      String item,
      int units,
      int price,
      int limit,
      int accountLimit,
      boolean allowBound) {}

  static PurchaseOffer loadPurchaseOffer(FeatureDb owner, Connection connection, String id, int cls)
      throws java.sql.SQLException {
    long row;
    String item;
    int units, price, limit, accountLimit;
    boolean allowBound;
    try (var statement =
        connection.prepareStatement(
            "SELECT"
                + " item_row_id,item_id,item_count,price_point,purchase_limit,"
                + "account_max_quantity,usable_class,product_type,is_cash_usable,on_shelf,"
                + "purchase_interval,sale_period_start,sale_period_end,solo_offer"
                + " FROM "
                + owner.catalog()
                + " WHERE product_id=?")) {
      statement.setString(1, id);
      try (var currentRows = statement.executeQuery()) {
        if (!currentRows.next()
            || currentRows.getInt("on_shelf") != 1
            || currentRows.getInt("is_cash_usable") != 1
            || currentRows.getInt("product_type") != 1
            || currentRows.getInt("usable_class") != 0 && currentRows.getInt("usable_class") != cls
            || currentRows.getInt("purchase_interval") != 0
            || currentRows.getString("sale_period_start") != null
                && !currentRows.getString("sale_period_start").isBlank()
            || currentRows.getString("sale_period_end") != null
                && !currentRows.getString("sale_period_end").isBlank()) {
          return null;
        }
        row = currentRows.getLong("item_row_id");
        item = currentRows.getString("item_id");
        units = currentRows.getInt("item_count");
        price = currentRows.getInt("price_point");
        limit = currentRows.getInt("purchase_limit");
        accountLimit = currentRows.getInt("account_max_quantity");
        allowBound = currentRows.getInt("solo_offer") == 1;
      }
    }
    return new PurchaseOffer(row, item, units, price, limit, accountLimit, allowBound);
  }

  static boolean withinPurchaseLimits(
      Connection connection,
      long character,
      String id,
      long account,
      int level,
      int limit,
      int accountLimit)
      throws java.sql.SQLException {
    try (var findCharacterCashStorage =
        connection.prepareStatement(
            "SELECT (SELECT COUNT(*) FROM character_cash_storage WHERE character_id=? AND"
                + " status='STORED') AS stored_count,(SELECT COUNT(*) FROM cash_purchase_log WHERE character_id=?"
                + " AND product_id=? AND result='OK') AS role_count,(SELECT COUNT(*) FROM cash_purchase_log WHERE"
                + " account_id=? AND product_id=? AND result='OK') AS account_count")) {
      findCharacterCashStorage.setLong(1, character);
      findCharacterCashStorage.setLong(2, character);
      findCharacterCashStorage.setString(3, id);
      findCharacterCashStorage.setLong(4, account);
      findCharacterCashStorage.setString(5, id);
      try (var localRows = findCharacterCashStorage.executeQuery()) {
        localRows.next();
        if (localRows.getInt("stored_count")
                >= org.jfzr.balance.SoloCatalogPolicy.storage(FeatureConfig.STORAGE_CAP, level)
            || limit > 0 && localRows.getInt("role_count") >= limit
            || accountLimit > 0 && localRows.getInt("account_count") >= accountLimit) {
          return false;
        }
      }
    }
    return true;
  }

  static FeatureService.Result performSoloPurchase(
      FeatureDb owner, Connection connection, long account, long character, String id)
      throws Exception {
    var buyer = loadPurchaseOwner(connection, account, character);
    int cash = buyer.cash(), cls = buyer.roleClass(), bound = buyer.bound(), level = buyer.level();
    var offer = loadPurchaseOffer(owner, connection, id, cls);
    if (offer == null) {
      return new FeatureService.Result(false, "UNAVAILABLE", "此商品不适用于当前角色或活动。", cash);
    }
    long row = offer.row();
    String item = offer.item();
    int units = offer.units(),
        price = offer.price(),
        limit = offer.limit(),
        accountLimit = offer.accountLimit();
    boolean allowBound = offer.allowBound();
    int boundCost = allowBound ? Math.min(Math.max(0, bound), price) : 0;
    int cashCost = price - boundCost;
    if (price < 1 || units < 1 || units > 9999 || row <= 0 || cash < cashCost) {
      return new FeatureService.Result(false, "NO_CASH", "点券不足或商品配置无效。", cash);
    }
    if (!withinPurchaseLimits(connection, character, id, account, level, limit, accountLimit)) {
      return new FeatureService.Result(false, "LIMIT", "保存箱已满或超出购买限额。", cash);
    }
    int slot = InventoryStorageStore.nextSlotIndex(owner, connection, character, "PURCHASE");
    try (var insertCharacterCashStorage =
        connection.prepareStatement(
            "INSERT INTO"
                + " character_cash_storage(character_id,item_row_id,item_id,product_id,"
                + "status,tab,slot_index,stack_count)"
                + " VALUES(?,?,?,?,'STORED','PURCHASE',?,?)")) {
      insertCharacterCashStorage.setLong(1, character);
      insertCharacterCashStorage.setLong(2, row);
      insertCharacterCashStorage.setString(3, item);
      insertCharacterCashStorage.setString(4, id);
      insertCharacterCashStorage.setInt(5, slot);
      insertCharacterCashStorage.setInt(6, units);
      insertCharacterCashStorage.executeUpdate();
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
    try (var insertCashPurchaseLog =
        connection.prepareStatement(
            "INSERT INTO"
                + " cash_purchase_log(account_id,character_id,product_id,price_point,cash_point_after,result)"
                + " VALUES(?,?,?,?,?,'OK')")) {
      insertCashPurchaseLog.setLong(1, account);
      insertCashPurchaseLog.setLong(2, character);
      insertCashPurchaseLog.setString(3, id);
      insertCashPurchaseLog.setInt(4, price);
      insertCashPurchaseLog.setInt(5, cash - cashCost);
      insertCashPurchaseLog.executeUpdate();
    }
    return new FeatureService.Result(true, "OK", "购买成功", cash - cashCost);
  }

  static FeatureService.Result soloPurchase(
      FeatureDb owner, long account, long character, String id) {
    if (!owner.db.solo().enabled()) {
      throw new IllegalStateException("Solo purchase requires the solo profile");
    }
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
    try (Connection connection = owner.db.open();
        PreparedStatement insertCashPurchaseLog =
            connection.prepareStatement(
                "INSERT INTO cash_purchase_log(account_id, character_id, product_id, price_point,"
                    + " cash_point_after, result) VALUES(?,?,?,?,?,?)"); ) {
      insertCashPurchaseLog.setLong(1, logPurchaseId);
      insertCashPurchaseLog.setLong(2, inputLogPurchaseId);
      insertCashPurchaseLog.setString(3, logPurchaseKey);
      insertCashPurchaseLog.setInt(4, logPurchaseIndex);
      insertCashPurchaseLog.setInt(5, inputLogPurchaseIndex);
      insertCashPurchaseLog.setString(6, inputLogPurchaseKey);
      insertCashPurchaseLog.executeUpdate();
    } catch (Exception currentFailure) {
      FeatureDb.log.warn(
          "[feature] \u8d2d\u4e70\u65e5\u5fd7\u5199\u5165\u5931\u8d25: {}",
          currentFailure.getMessage());
    }
  }
}
