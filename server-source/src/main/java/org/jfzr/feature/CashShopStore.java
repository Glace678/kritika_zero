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
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;

final class CashShopStore {
  private static final int OP_CASHSHOP_CANCEL_PURCHASE = 0x5706;

  private static final String CREATE_ORDER_META = """
      CREATE TABLE IF NOT EXISTS cash_purchase_order_meta (
        storage_id INTEGER PRIMARY KEY,
        purchase_log_id INTEGER NOT NULL UNIQUE,
        account_id INTEGER NOT NULL,
        character_id INTEGER NOT NULL,
        product_id TEXT NOT NULL,
        price_point INTEGER NOT NULL,
        cash_cost INTEGER NOT NULL CHECK(cash_cost >= 0),
        bound_cost INTEGER NOT NULL CHECK(bound_cost >= 0),
        created_at INTEGER NOT NULL,
        refunded_at INTEGER,
        CHECK(cash_cost + bound_cost = price_point)
      )
      """;

  private static final String CREATE_CASH_LEDGER_TX = """
      CREATE TABLE IF NOT EXISTS economy_cash_ledger_tx (
        tx_id INTEGER PRIMARY KEY AUTOINCREMENT, timestamp_ms INTEGER NOT NULL,
        reason_opcode INTEGER NOT NULL CHECK(reason_opcode BETWEEN 1 AND 65535),
        request_key TEXT UNIQUE, UNIQUE(tx_id, timestamp_ms, reason_opcode)
      ) STRICT
      """;

  private static final String CREATE_CASH_JOURNAL = """
      CREATE TABLE IF NOT EXISTS economy_cash_double_entry_journal (
        tx_id INTEGER NOT NULL, timestamp_ms INTEGER NOT NULL,
        source_account TEXT NOT NULL, sink_account TEXT NOT NULL,
        asset_type TEXT NOT NULL,
        delta_amount INTEGER NOT NULL CHECK(delta_amount BETWEEN -2147483647 AND 2147483647),
        reason_opcode INTEGER NOT NULL, balance_after INTEGER NOT NULL,
        pair_no INTEGER NOT NULL CHECK(pair_no > 0),
        side INTEGER NOT NULL CHECK(side IN (-1,1) AND side * delta_amount > 0),
        opposite INTEGER GENERATED ALWAYS AS (-delta_amount) STORED,
        PRIMARY KEY(tx_id,pair_no,side),
        CHECK(source_account <> sink_account),
        CHECK(asset_type IN ('CASH','BOUND_CASH')),
        CHECK((source_account GLOB 'account:[1-9]*' OR source_account GLOB 'system:?*')
              AND (sink_account GLOB 'account:[1-9]*' OR sink_account GLOB 'system:?*')),
        CHECK(balance_after>=0 OR (side<0 AND source_account GLOB 'system:*')
              OR (side>0 AND sink_account GLOB 'system:*')),
        FOREIGN KEY(tx_id,timestamp_ms,reason_opcode)
          REFERENCES economy_cash_ledger_tx(tx_id,timestamp_ms,reason_opcode),
        UNIQUE(tx_id,pair_no,source_account,sink_account,asset_type,delta_amount),
        FOREIGN KEY(tx_id,pair_no,source_account,sink_account,asset_type,opposite)
          REFERENCES economy_cash_double_entry_journal(
            tx_id,pair_no,source_account,sink_account,asset_type,delta_amount)
          DEFERRABLE INITIALLY DEFERRED
      ) STRICT, WITHOUT ROWID
      """;

  private static final String CREATE_CASH_SYSTEM_ACCOUNT = """
      CREATE TABLE IF NOT EXISTS economy_cash_system_account (
        account TEXT NOT NULL,
        asset TEXT NOT NULL CHECK(asset IN ('CASH','BOUND_CASH')),
        balance INTEGER NOT NULL,
        PRIMARY KEY(account,asset)
      ) STRICT, WITHOUT ROWID
      """;

  private static final String INSERT_CASH_LEDGER_TX = """
      INSERT INTO economy_cash_ledger_tx(timestamp_ms,reason_opcode,request_key)
      VALUES(?,?,?) ON CONFLICT(request_key) DO NOTHING RETURNING tx_id
      """;

  private static final String INSERT_CASH_JOURNAL_PAIR = """
      INSERT INTO economy_cash_double_entry_journal
        (tx_id,timestamp_ms,source_account,sink_account,asset_type,
         delta_amount,reason_opcode,balance_after,pair_no,side)
      VALUES (?1,?2,?3,?4,?5,-?6,?7,?8,?9,-1),
             (?1,?2,?3,?4,?5, ?6,?7,?10,?9,1)
      """;

  private static final String UPDATE_CASH_SYSTEM_BALANCE = """
      INSERT INTO economy_cash_system_account(account,asset,balance) VALUES(?,?,?)
      ON CONFLICT(account,asset) DO UPDATE SET balance=balance+excluded.balance
      RETURNING balance
      """;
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
    if (price < 1 || cashCost < 0 || boundCost < 0 || (long) cashCost + boundCost != price) {
      throw new BusinessRejectionException("Invalid payment currency split");
    }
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
    if (storageId <= 0L || purchaseLogId <= 0L) {
      throw new SQLException("Failed to capture purchase order identifiers");
    }
    long nowMs = System.currentTimeMillis();
    persistOrderMetaInTx(
        connection, storageId, purchaseLogId, account, character, id, price, cashCost, boundCost, nowMs);
    if (cashCost > 0) {
      long oidProduct = P12EntitlementTransactions.resolveOidProduct(connection, id);
      P12EntitlementTransactions.recordPointRebateInTx(
          connection,
          purchaseLogId,
          account,
          (int) character,
          oidProduct,
          cashCost,
          nowMs);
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
    boolean hasBoundColumn = TradeModels.columnExists(connection, "account", "bound_cash_point");
    RefundSplit split =
        loadRefundSplit(
            connection, resolvedAccount, characterId, row.storageId(), row.productId(), hasBoundColumn);
    markStorageRefunded(connection, row.storageId(), characterId);
    if (split.hasOrderMeta()) {
      markOrderMetaRefunded(connection, row.storageId(), System.currentTimeMillis());
    }
    WalletAfter walletAfter =
        creditRefundSplit(
            connection, resolvedAccount, split.cashCost(), split.boundCost(), hasBoundColumn);
    recordRefundCashJournalInTx(
        connection,
        row.storageId(),
        resolvedAccount,
        split.cashCost(),
        split.boundCost(),
        walletAfter.cashAfter(),
        walletAfter.boundAfter());
    if (meta.hasSoldCount()) {
      decrementSoldCount(connection, row.productId());
    }
    insertRefundLog(
        connection,
        resolvedAccount,
        characterId,
        row.productId(),
        split.pricePoint(),
        walletAfter.cashAfter());
    return true;
  }

  private record StorageCancelRow(long storageId, String productId, int stackCount) {}

  private record ProductRefundMeta(int itemCount, boolean hasSoldCount) {}

  private record RefundSplit(int pricePoint, int cashCost, int boundCost, boolean hasOrderMeta) {}

  private record WalletAfter(int cashAfter, int boundAfter) {}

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

  private static void persistOrderMetaInTx(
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
    try (Statement st = connection.createStatement()) {
      st.execute(CREATE_ORDER_META);
    }
    String sql =
        "INSERT INTO cash_purchase_order_meta(storage_id, purchase_log_id, account_id,"
            + " character_id, product_id, price_point, cash_cost, bound_cost, created_at)"
            + " VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?)";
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
      if (stmt.executeUpdate() != 1) {
        throw new SQLException("Failed to persist purchase order split metadata");
      }
    }
  }

  private static RefundSplit loadRefundSplit(
      Connection connection,
      long accountId,
      int characterId,
      long storageId,
      String productId,
      boolean hasBoundColumn)
      throws SQLException {
    if (TradeModels.tableExists(connection, "cash_purchase_order_meta")) {
      String sql =
          "SELECT account_id, character_id, product_id, price_point, cash_cost, bound_cost,"
              + " refunded_at FROM cash_purchase_order_meta WHERE storage_id = ?";
      try (PreparedStatement stmt = connection.prepareStatement(sql)) {
        stmt.setLong(1, storageId);
        try (ResultSet rows = stmt.executeQuery()) {
          if (rows.next()) {
            return validateOrderMetaRow(rows, accountId, characterId, productId, hasBoundColumn);
          }
        }
      }
    }
    if (hasBoundColumn) {
      throw new BusinessRejectionException("Missing payment currency split");
    }
    int paid = loadRefundablePaidAmount(connection, accountId, characterId, productId);
    return new RefundSplit(paid, paid, 0, false);
  }

  private static RefundSplit validateOrderMetaRow(
      ResultSet rows, long accountId, int characterId, String productId, boolean hasBoundColumn)
      throws SQLException {
    if (rows.getObject(7) != null) {
      throw new BusinessRejectionException("Order already refunded");
    }
    long metaAccount = rows.getLong(1);
    long metaCharacter = rows.getLong(2);
    String metaProduct = rows.getString(3);
    int pricePoint = rows.getInt(4);
    int cashCost = rows.getInt(5);
    int boundCost = rows.getInt(6);
    if (metaAccount != accountId || metaCharacter != characterId || !productId.equals(metaProduct)) {
      throw new BusinessRejectionException("Order payment metadata mismatch");
    }
    if (pricePoint <= 0 || cashCost < 0 || boundCost < 0 || (long) cashCost + boundCost != pricePoint) {
      throw new BusinessRejectionException("Invalid payment currency split");
    }
    if (boundCost > 0 && !hasBoundColumn) {
      throw new BusinessRejectionException("Bound cash column unavailable");
    }
    return new RefundSplit(pricePoint, cashCost, boundCost, true);
  }

  private static void markOrderMetaRefunded(Connection connection, long storageId, long refundedAt)
      throws SQLException {
    String sql =
        "UPDATE cash_purchase_order_meta SET refunded_at = ?"
            + " WHERE storage_id = ? AND refunded_at IS NULL";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, refundedAt);
      stmt.setLong(2, storageId);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Order already refunded");
      }
    }
  }

  private static WalletAfter creditRefundSplit(
      Connection connection,
      long accountId,
      int cashRefund,
      int boundRefund,
      boolean hasBoundColumn)
      throws SQLException {
    if (cashRefund < 0 || boundRefund < 0 || (cashRefund == 0 && boundRefund == 0)) {
      throw new BusinessRejectionException("Invalid refund split amount");
    }
    if (!hasBoundColumn) {
      return creditRefundCashOnly(connection, accountId, cashRefund, boundRefund);
    }
    long currentCash;
    long currentBound;
    try (PreparedStatement read =
        connection.prepareStatement("SELECT cash_point, bound_cash_point FROM account WHERE id = ?")) {
      read.setLong(1, accountId);
      try (ResultSet rows = read.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Account not found for refund");
        }
        currentCash = rows.getLong(1);
        currentBound = rows.getLong(2);
      }
    }
    long nextCash = currentCash + cashRefund;
    long nextBound = currentBound + boundRefund;
    if (currentCash < 0L || currentBound < 0L
        || nextCash > Integer.MAX_VALUE || nextBound > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Account refund balance overflow");
    }
    String updateSql =
        "UPDATE account SET cash_point = cash_point + ?, bound_cash_point = bound_cash_point + ?"
            + " WHERE id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(updateSql)) {
      stmt.setInt(1, cashRefund);
      stmt.setInt(2, boundRefund);
      stmt.setLong(3, accountId);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Account refund update failed");
      }
    }
    return new WalletAfter((int) nextCash, (int) nextBound);
  }

  private static WalletAfter creditRefundCashOnly(
      Connection connection, long accountId, int cashRefund, int boundRefund) throws SQLException {
    if (boundRefund > 0) {
      throw new BusinessRejectionException("Bound cash column unavailable");
    }
    long currentCash;
    try (PreparedStatement read =
        connection.prepareStatement("SELECT cash_point FROM account WHERE id = ?")) {
      read.setLong(1, accountId);
      try (ResultSet rows = read.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Account not found for refund");
        }
        currentCash = rows.getLong(1);
      }
    }
    long nextCash = currentCash + cashRefund;
    if (currentCash < 0L || nextCash > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Account refund balance overflow");
    }
    try (PreparedStatement stmt =
        connection.prepareStatement("UPDATE account SET cash_point = cash_point + ? WHERE id = ?")) {
      stmt.setInt(1, cashRefund);
      stmt.setLong(2, accountId);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Account refund update failed");
      }
    }
    return new WalletAfter((int) nextCash, 0);
  }

  private static void recordRefundCashJournalInTx(
      Connection connection,
      long storageId,
      long accountId,
      int cashRefund,
      int boundRefund,
      int cashAfter,
      int boundAfter)
      throws SQLException {
    if (!UnifiedGameLedgerRepository.enabled()) {
      return;
    }
    if (accountId <= 0L || cashRefund < 0 || boundRefund < 0
        || (cashRefund == 0 && boundRefund == 0)) {
      throw new BusinessRejectionException("Invalid cash refund journal metadata");
    }
    assertRefundAccountBalances(connection, accountId, cashRefund, boundRefund, cashAfter, boundAfter);
    ensureCashJournalSchema(connection);
    String requestKey = "cashshop_refund:" + storageId;
    if (queryScalarLong(
            connection, "SELECT count(*) FROM economy_cash_ledger_tx WHERE request_key=?", requestKey)
        != 0L) {
      throw new BusinessRejectionException("Duplicate cash refund settlement");
    }
    long timestamp = System.currentTimeMillis();
    long txId =
        queryScalarLong(
            connection, INSERT_CASH_LEDGER_TX, timestamp, OP_CASHSHOP_CANCEL_PURCHASE, requestKey);
    String source = "system:cash_shop";
    String sink = "account:" + accountId;
    int pair = 0;
    if (cashRefund > 0) {
      postRefundJournalLeg(
          connection, txId, timestamp, source, sink, "CASH", cashRefund, cashAfter, ++pair);
    }
    if (boundRefund > 0) {
      postRefundJournalLeg(
          connection, txId, timestamp, source, sink, "BOUND_CASH", boundRefund, boundAfter, ++pair);
    }
  }

  private static void assertRefundAccountBalances(
      Connection connection,
      long accountId,
      int cashRefund,
      int boundRefund,
      int cashAfter,
      int boundAfter)
      throws SQLException {
    if (cashRefund > 0) {
      long matched =
          queryScalarLong(
              connection,
              "SELECT count(*) FROM account WHERE id=? AND typeof(cash_point)='integer' AND cash_point=?",
              accountId,
              cashAfter);
      if (matched != 1L) {
        throw new BusinessRejectionException("Cash point postcondition failed");
      }
    }
    if (boundRefund > 0) {
      long matched =
          queryScalarLong(
              connection,
              "SELECT count(*) FROM account WHERE id=? AND typeof(bound_cash_point)='integer'"
                  + " AND bound_cash_point=?",
              accountId,
              boundAfter);
      if (matched != 1L) {
        throw new BusinessRejectionException("Bound cash point postcondition failed");
      }
    }
  }

  private static void ensureCashJournalSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      try (ResultSet rows = statement.executeQuery("PRAGMA foreign_keys")) {
        if (!rows.next() || rows.getInt(1) != 1) {
          throw new SQLException("Cash ledger requires SQLite foreign keys");
        }
      }
      if (TradeModels.tableExists(connection, "economy_cash_ledger_tx")
          && TradeModels.tableExists(connection, "economy_cash_double_entry_journal")
          && TradeModels.tableExists(connection, "economy_cash_system_account")) {
        return;
      }
      statement.execute(CREATE_CASH_LEDGER_TX);
      statement.execute(CREATE_CASH_JOURNAL);
      statement.execute(CREATE_CASH_SYSTEM_ACCOUNT);
      installCashJournalImmutableTriggers(
          statement,
          "economy_cash_double_entry_journal",
          "tx_id=NEW.tx_id AND pair_no=NEW.pair_no AND side=NEW.side");
      installCashJournalImmutableTriggers(
          statement,
          "economy_cash_ledger_tx",
          "tx_id=NEW.tx_id OR request_key=NEW.request_key");
    }
  }

  private static void installCashJournalImmutableTriggers(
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

  private static void postRefundJournalLeg(
      Connection connection,
      long txId,
      long timestamp,
      String source,
      String sink,
      String asset,
      int amount,
      int sinkAfter,
      int pair)
      throws SQLException {
    long sourceAfter =
        queryScalarLong(connection, UPDATE_CASH_SYSTEM_BALANCE, source, asset, -(long) amount);
    try (PreparedStatement stmt = connection.prepareStatement(INSERT_CASH_JOURNAL_PAIR)) {
      stmt.setLong(1, txId);
      stmt.setLong(2, timestamp);
      stmt.setString(3, source);
      stmt.setString(4, sink);
      stmt.setString(5, asset);
      stmt.setInt(6, amount);
      stmt.setInt(7, OP_CASHSHOP_CANCEL_PURCHASE);
      stmt.setLong(8, sourceAfter);
      stmt.setInt(9, pair);
      stmt.setInt(10, sinkAfter);
      if (stmt.executeUpdate() != 2) {
        throw new SQLException("Incomplete cash refund credit/debit pair");
      }
    }
  }

  private static long queryScalarLong(Connection connection, String sql, Object... args)
      throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        stmt.setObject(i + 1, args[i]);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Expected one cash ledger row");
        }
        long value = rows.getLong(1);
        if (rows.wasNull() || rows.next()) {
          throw new BusinessRejectionException("Missing or ambiguous cash ledger value");
        }
        return value;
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
