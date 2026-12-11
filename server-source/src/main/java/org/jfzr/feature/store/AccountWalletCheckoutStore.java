package org.jfzr.feature.store;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Objects;
import org.jfzr.balance.SoloCatalogPolicy;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.feature.FeatureService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 账号点券/绑定点券钱包、角色金币查询、购买审计日志与单机原子结账领域存储（Store）。
 */
public final class AccountWalletCheckoutStore {
  private static final Logger log = LoggerFactory.getLogger(AccountWalletCheckoutStore.class);
  private final Database database;

  /**
   * 构造账号钱包与商城结账 Store。
   *
   * @param database 数据库连接源
   */
  public AccountWalletCheckoutStore(Database database) {
    this.database = Objects.requireNonNull(database, "database");
  }

  /** 返回当前模式对应的商城商品表或单机策略视图名。 */
  public String catalogTable() {
    return this.database.solo().enabled() ? SoloCatalogPolicy.VIEW : "cash_product";
  }

  /**
   * 执行单机模式点券商城原子购买（在单次 {@code BEGIN IMMEDIATE} 事务中校验归属、限购、保存箱容量并扣费入箱）。
   */
  public FeatureService.Result soloPurchase(long accountId, long characterId, String productId) {
    if (!this.database.solo().enabled()) {
      throw new IllegalStateException("Solo purchase requires the solo profile");
    }
    try (Connection connection = this.database.open(); Statement txnStatement = connection.createStatement()) {
      txnStatement.execute("BEGIN IMMEDIATE");
      try {
        int cashBalance;
        int roleClassId;
        int boundCashBalance;
        int roleLevel;
        try (PreparedStatement ownerQuery = connection.prepareStatement(
            "SELECT a.cash_point,ch.class_id,a.bound_cash_point,ch.level "
            + "FROM account a JOIN game_character ch ON ch.account_id=a.id WHERE a.id=? AND ch.id=?")) {
          ownerQuery.setLong(1, accountId);
          ownerQuery.setLong(2, characterId);
          try (ResultSet ownerRow = ownerQuery.executeQuery()) {
            if (!ownerRow.next()) {
              throw new IllegalStateException("No shop owner");
            }
            cashBalance = ownerRow.getInt(1);
            roleClassId = ownerRow.getInt(2);
            boundCashBalance = ownerRow.getInt(3);
            roleLevel = ownerRow.getInt(4);
          }
        }

        long itemRowId;
        String itemId;
        int itemUnits;
        int pricePoint;
        int characterLimit;
        int accountLimit;
        boolean allowBoundCash;
        try (PreparedStatement productQuery = connection.prepareStatement(
            "SELECT item_row_id,item_id,item_count,price_point,purchase_limit,account_max_quantity,"
            + "usable_class,product_type,is_cash_usable,on_shelf,purchase_interval,sale_period_start,"
            + "sale_period_end,solo_offer FROM " + this.catalogTable() + " WHERE product_id=?")) {
          productQuery.setString(1, productId);
          try (ResultSet productRow = productQuery.executeQuery()) {
            if (!productRow.next()
                || productRow.getInt(10) != 1
                || productRow.getInt(9) != 1
                || productRow.getInt(8) != 1
                || (productRow.getInt(7) != 0 && productRow.getInt(7) != roleClassId)
                || productRow.getInt(11) != 0
                || (productRow.getString(12) != null && !productRow.getString(12).isBlank())
                || (productRow.getString(13) != null && !productRow.getString(13).isBlank())) {
              txnStatement.execute("ROLLBACK");
              return new FeatureService.Result(false, "UNAVAILABLE", "此商品不适用于当前角色或活动。", cashBalance);
            }
            itemRowId = productRow.getLong(1);
            itemId = productRow.getString(2);
            itemUnits = productRow.getInt(3);
            pricePoint = productRow.getInt(4);
            characterLimit = productRow.getInt(5);
            accountLimit = productRow.getInt(6);
            allowBoundCash = productRow.getInt(14) == 1;
          }
        }

        int boundDeduction = allowBoundCash ? Math.min(Math.max(0, boundCashBalance), pricePoint) : 0;
        int cashDeduction = pricePoint - boundDeduction;
        if (pricePoint < 1 || itemUnits < 1 || itemUnits > 9999 || itemRowId <= 0 || cashBalance < cashDeduction) {
          txnStatement.execute("ROLLBACK");
          return new FeatureService.Result(false, "NO_CASH", "点券不足或商品配置无效。", cashBalance);
        }

        try (PreparedStatement quotaQuery = connection.prepareStatement(
            "SELECT "
            + "(SELECT COUNT(*) FROM character_cash_storage WHERE character_id=? AND status='STORED'),"
            + "(SELECT COUNT(*) FROM cash_purchase_log WHERE character_id=? AND product_id=? AND result='OK'),"
            + "(SELECT COUNT(*) FROM cash_purchase_log WHERE account_id=? AND product_id=? AND result='OK')")) {
          quotaQuery.setLong(1, characterId);
          quotaQuery.setLong(2, characterId);
          quotaQuery.setString(3, productId);
          quotaQuery.setLong(4, accountId);
          quotaQuery.setString(5, productId);
          try (ResultSet quotaRow = quotaQuery.executeQuery()) {
            quotaRow.next();
            int storedCount = quotaRow.getInt(1);
            int charBoughtCount = quotaRow.getInt(2);
            int accountBoughtCount = quotaRow.getInt(3);
            if (storedCount >= SoloCatalogPolicy.storage(FeatureConfig.STORAGE_CAP, roleLevel)
                || (characterLimit > 0 && charBoughtCount >= characterLimit)
                || (accountLimit > 0 && accountBoughtCount >= accountLimit)) {
              txnStatement.execute("ROLLBACK");
              return new FeatureService.Result(false, "LIMIT", "保存箱已满或超出购买限额。", cashBalance);
            }
          }
        }

        int targetSlot = PackageVipStorageStore.nextStorageSlotIndex(connection, characterId, "PURCHASE");
        try (PreparedStatement insertStorage = connection.prepareStatement(
            "INSERT INTO character_cash_storage(character_id,item_row_id,item_id,product_id,status,tab,slot_index,stack_count) "
            + "VALUES(?,?,?,?,'STORED','PURCHASE',?,?)")) {
          insertStorage.setLong(1, characterId);
          insertStorage.setLong(2, itemRowId);
          insertStorage.setString(3, itemId);
          insertStorage.setString(4, productId);
          insertStorage.setInt(5, targetSlot);
          insertStorage.setInt(6, itemUnits);
          insertStorage.executeUpdate();
        }
        try (PreparedStatement updateWallet = connection.prepareStatement(
            "UPDATE account SET cash_point=cash_point-?,bound_cash_point=bound_cash_point-? "
            + "WHERE id=? AND cash_point>=? AND bound_cash_point>=?")) {
          updateWallet.setInt(1, cashDeduction);
          updateWallet.setInt(2, boundDeduction);
          updateWallet.setLong(3, accountId);
          updateWallet.setInt(4, cashDeduction);
          updateWallet.setInt(5, boundDeduction);
          if (updateWallet.executeUpdate() != 1) {
            throw new IllegalStateException("Wallet changed while checking out");
          }
        }
        int remainingCash = cashBalance - cashDeduction;
        try (PreparedStatement insertLog = connection.prepareStatement(
            "INSERT INTO cash_purchase_log(account_id,character_id,product_id,price_point,cash_point_after,result) "
            + "VALUES(?,?,?,?,?,'OK')")) {
          insertLog.setLong(1, accountId);
          insertLog.setLong(2, characterId);
          insertLog.setString(3, productId);
          insertLog.setInt(4, pricePoint);
          insertLog.setInt(5, remainingCash);
          insertLog.executeUpdate();
        }
        txnStatement.execute("COMMIT");
        return new FeatureService.Result(true, "OK", "购买成功", remainingCash);
      } catch (Exception innerFailure) {
        try {
          txnStatement.execute("ROLLBACK");
        } catch (java.sql.SQLException rollbackFailure) {
          innerFailure.addSuppressed(rollbackFailure);
        }
        throw innerFailure;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Local-currency checkout failed", failure);
    }
  }

  /** 查询账号普通点券余额。 */
  public int cashPoint(long accountId) {
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement("SELECT cash_point FROM account WHERE id=?")) {
      statement.setLong(1, accountId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("读取点券失败: " + accountId, failure);
    }
  }

  /** 查询账号绑定点券余额。 */
  public int boundCashPoint(long accountId) {
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement("SELECT bound_cash_point FROM account WHERE id=?")) {
      statement.setLong(1, accountId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    } catch (Exception ignored) {
      return 0;
    }
  }

  /** 原子扣减账号普通点券（仅当余额充足且扣减额为正时扣减成功）。 */
  public boolean deductCash(long accountId, int amount) {
    if (amount <= 0) {
      return false;
    }
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement(
            "UPDATE account SET cash_point = cash_point - ? WHERE id=? AND cash_point >= ?")) {
      statement.setInt(1, amount);
      statement.setLong(2, accountId);
      statement.setInt(3, amount);
      return statement.executeUpdate() == 1;
    } catch (Exception failure) {
      throw new IllegalStateException("扣点券失败: " + accountId, failure);
    }
  }

  /** 查询角色持有金币数量。 */
  public long gold(long characterId) {
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      statement.setLong(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    } catch (Exception failure) {
      log.warn("[gold] 读取失败: {}", failure.getMessage());
      return 0L;
    }
  }

  /** 写入商城点券购买审计日志。 */
  public void logPurchase(
      long accountId,
      long characterId,
      String productId,
      int pricePoint,
      int cashPointAfter,
      String result) {
    try (Connection connection = this.database.open();
        PreparedStatement statement = connection.prepareStatement(
            "INSERT INTO cash_purchase_log(account_id, character_id, product_id, price_point, cash_point_after, result) "
            + "VALUES(?,?,?,?,?,?)")) {
      statement.setLong(1, accountId);
      statement.setLong(2, characterId);
      statement.setString(3, productId);
      statement.setInt(4, pricePoint);
      statement.setInt(5, cashPointAfter);
      statement.setString(6, result);
      statement.executeUpdate();
    } catch (Exception failure) {
      log.warn("[feature] 购买日志写入失败: {}", failure.getMessage());
    }
  }
}
