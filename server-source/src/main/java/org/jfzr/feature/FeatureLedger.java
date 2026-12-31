// 【模块职责】把本地购买款项、发货和收据提交到同一事务。
// 【上游入口与下游输出】FeatureDb 调用，读取商品、账号钱包、容量和现金仓储计数。
// 【线程模型与不变量】在同一写预留内判断限额与扣款，不容许单写物品或单扣款。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算覆盖重复请求、超限和写后故障回滚。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Writes a local-game wallet debit, delivery and receipt under the same SQLite writer reservation.
 */
final class FeatureLedger {
  private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  private FeatureLedger() {}

  private static PreparedStatement query(Connection connection, String sql, Object... args)
      throws SQLException {
    var statement = connection.prepareStatement(sql);
    try {
      for (int i = 0; i < args.length; i++) {
        statement.setObject(i + 1, args[i]);
      }

      return statement;
    } catch (SQLException ex) {
      closeAfterFailure(statement, ex);
      throw ex;
    }
  }

  private static void closeAfterFailure(PreparedStatement statement, SQLException primary) {
    try {
      statement.close();
    } catch (SQLException close) {
      primary.addSuppressed(close);
    }
  }

  private static int value(Connection connection, String sql, Object... args) throws SQLException {
    try (var statement = query(connection, sql, args);
        var rows = statement.executeQuery()) {
      return rows.next() ? rows.getInt(1) : 0;
    }
  }

  private static String text(Connection connection, String sql, Object... args)
      throws SQLException {
    try (var statement = query(connection, sql, args);
        var rows = statement.executeQuery()) {
      return rows.next() ? rows.getString(1) : null;
    }
  }

  private static void write(Connection connection, String sql, Object... args) throws SQLException {
    try (var statement = query(connection, sql, args)) {
      if (statement.executeUpdate() != 1) {
        throw new SQLException("Local ledger update did not affect exactly one row");
      }
    }
  }

  private static Integer loadRoleClass(Connection connection, long account, long role)
      throws SQLException {
    try (var statement =
            query(
                connection,
                "SELECT class_id FROM game_character WHERE id=? AND account_id=?",
                role,
                account);
        var rows = statement.executeQuery()) {
      return rows.next() ? rows.getInt(1) : null;
    }
  }

  private static FeatureService.Result checkStorageCapacity(
      Connection connection, FeatureDb db, long role, CashShopCatalogPolicy.Offer offer, int cash)
      throws SQLException {
    if (offer.itemRowId() < 1 || db.soloEnabled()) {
      return new FeatureService.Result(false, "UNAVAILABLE", "商品不可用", cash);
    }
    if (value(
            connection,
            "SELECT COUNT(*) FROM character_cash_storage WHERE character_id=? AND status='STORED'",
            role)
        >= FeatureConfig.STORAGE_CAP) {
      return new FeatureService.Result(false, "STORAGE_FULL", "保存箱已满", cash);
    }
    return null;
  }

  private static FeatureService.Result checkLimitsAndStock(
      Connection connection,
      long account,
      long role,
      String id,
      CashShopCatalogPolicy.Offer offer,
      int cash)
      throws SQLException {
    if (!CashShopCatalogPolicy.withinPurchaseLimits(
            connection, account, role, id, offer.purchaseLimit(), offer.accountMaxQuantity())
        || !CashShopCatalogPolicy.reserveGlobalStock(connection, id)) {
      return new FeatureService.Result(false, "LIMIT", "已达限购", cash);
    }
    return null;
  }

  private static void deliverPurchasedProduct(
      Connection connection,
      FeatureDb db,
      long account,
      long role,
      String id,
      CashShopCatalogPolicy.Offer offer,
      long purchaseLogId)
      throws SQLException {
    if (offer.membership()) {
      extend(connection, account, FeatureService.parseDays(offer.memo()), DailyGrants.now());
      return;
    }
    int slot = db.nextSlotIndex(connection, role, "PURCHASE");
    int units = offer.units();
    boolean hasLogId = hasColumn(connection, "character_cash_storage", "purchase_log_id");
    if (hasLogId) {
      write(
          connection,
          "INSERT INTO"
              + " character_cash_storage(character_id,item_row_id,item_id,product_id,"
              + "status,tab,slot_index,stack_count,purchase_log_id)"
              + " VALUES(?,?,?,?,'STORED','PURCHASE',?,?,?)",
          role, offer.itemRowId(), offer.itemId(), id, slot, units, purchaseLogId);
      String saved = """
          SELECT 1 FROM character_cash_storage WHERE rowid=last_insert_rowid()
          AND character_id=? AND item_row_id=? AND item_id IS ? AND product_id=?
          AND status='STORED' AND tab='PURCHASE' AND slot_index=? AND stack_count=?
          AND purchase_log_id=?
          """;
      requireSaved(
          connection, saved, role, offer.itemRowId(), offer.itemId(), id, slot, units, purchaseLogId);
      return;
    }
    write(
        connection,
        "INSERT INTO"
            + " character_cash_storage(character_id,item_row_id,item_id,product_id,"
            + "status,tab,slot_index,stack_count)"
            + " VALUES(?,?,?,?,'STORED','PURCHASE',?,?)",
        role, offer.itemRowId(), offer.itemId(), id, slot, units);
    String saved = """
        SELECT 1 FROM character_cash_storage WHERE rowid=last_insert_rowid()
        AND character_id=? AND item_row_id=? AND item_id IS ? AND product_id=?
        AND status='STORED' AND tab='PURCHASE' AND slot_index=? AND stack_count=?
        """;
    requireSaved(connection, saved, role, offer.itemRowId(), offer.itemId(), id, slot, units);
  }

  private static FeatureService.Result validatePurchase(
      Connection connection,
      FeatureDb db,
      long account,
      long role,
      String id,
      CashShopCatalogPolicy.Offer offer,
      int cash)
      throws SQLException {
    if (offer == null) {
      return new FeatureService.Result(false, "NO_PRODUCT", "商品不存在", cash);
    }
    if (offer.onShelf() != 1) {
      return new FeatureService.Result(false, "OFF_SHELF", "商品已下架", cash);
    }
    int roleClass = 0;
    if (!offer.membership() || role > 0) {
      Integer foundClass = loadRoleClass(connection, account, role);
      if (foundClass == null) {
        return new FeatureService.Result(false, "UNAVAILABLE", "角色不可用", cash);
      }
      roleClass = foundClass;
    }
    if (!CashShopCatalogPolicy.isOfferAvailable(
        connection, offer, account, roleClass, DailyGrants.now())) {
      return new FeatureService.Result(false, "UNAVAILABLE", "商品不可用", cash);
    }
    int price = offer.effectivePrice();
    if (price < 1 || cash < price) {
      return new FeatureService.Result(false, "NO_CASH", "点券不足", cash);
    }
    if (!offer.membership()) {
      var storageFailure = checkStorageCapacity(connection, db, role, offer, cash);
      if (storageFailure != null) {
        return storageFailure;
      }
    }
    return checkLimitsAndStock(connection, account, role, id, offer, cash);
  }

  static FeatureService.Result purchase(FeatureDb db, long account, long role, String id) {
    return purchase(db, account, role, id, 0xC30D, null);
  }

  static FeatureService.Result purchase(
      FeatureDb db, long account, long role, String id, int opcode, String requestKey) {
    try (var connection = db.database().open();
        var tx = new WriteTxn(connection)) {
      int cash = value(connection, "SELECT cash_point FROM account WHERE id=?", account);
      var offer = CashShopCatalogPolicy.loadOffer(db, connection, id);
      var failure = validatePurchase(connection, db, account, role, id, offer, cash);
      if (failure != null) {
        return failure;
      }
      int price = offer.effectivePrice();
      int cashAfter = cash - price;
      write(
          connection,
          "UPDATE account SET cash_point=cash_point-? WHERE id=? AND cash_point>=?",
          price, account, price);
      long purchaseLogId = recordPurchase(connection, account, role, id, price, cashAfter);
      deliverPurchasedProduct(connection, db, account, role, id, offer, purchaseLogId);
      requireSaved(connection, "SELECT 1 FROM account WHERE id=? AND cash_point=?",
          account, cashAfter);
      org.jfzr.economy.zenith.CashPointJournal.consume(
          connection, opcode, requestKey, account, "cash_shop", price, 0L, cashAfter, 0L);
      if (org.jfzr.economy.zenith.UnifiedGameLedgerRepository.enabled()) {
        var ledger =
            new org.jfzr.economy.zenith.UnifiedGameLedgerRepository(connection, opcode, requestKey);
        ledger.consumeAccount(account, "cash_shop", "CASH_POINT", price, cashAfter);
      }
      tx.commit();
      String message =
          offer.membership()
              ? "会员续费 " + FeatureService.parseDays(offer.memo()) + " 天"
              : "购买成功";
      return new FeatureService.Result(true, "OK", message, cashAfter);
    } catch (SQLException ex) {
      throw new IllegalStateException("Local checkout rolled back", ex);
    }
  }

  private static void requireSaved(Connection connection, String sql, Object... args)
      throws SQLException {
    if (value(connection, sql, args) != 1) {
      throw new SQLException("Local ledger saved values differ from the purchase");
    }
  }

  private static long recordPurchase(
      Connection connection, long account, long role, String id, int price, int cashAfter)
      throws SQLException {
    boolean hasCashPaid =
        hasColumn(connection, "cash_purchase_log", "cash_paid")
            && hasColumn(connection, "cash_purchase_log", "bound_cash_paid");
    boolean hasLegacySplit =
        hasColumn(connection, "cash_purchase_log", "paid_cash_point")
            && hasColumn(connection, "cash_purchase_log", "paid_bound_cash_point");
    StringBuilder cols =
        new StringBuilder("account_id,character_id,product_id,price_point,cash_point_after,result");
    StringBuilder placeholders = new StringBuilder("?,?,?,?,?,'OK'");
    java.util.List<Object> params = new java.util.ArrayList<>();
    params.add(account);
    params.add(role);
    params.add(id);
    params.add(price);
    params.add(cashAfter);
    if (hasCashPaid) {
      cols.append(",cash_paid,bound_cash_paid");
      placeholders.append(",?,?");
      params.add(price);
      params.add(0);
    }
    if (hasLegacySplit) {
      cols.append(",paid_cash_point,paid_bound_cash_point");
      placeholders.append(",?,?");
      params.add(price);
      params.add(0);
    }
    write(
        connection,
        "INSERT INTO cash_purchase_log(" + cols + ") VALUES(" + placeholders + ")",
        params.toArray());
    long purchaseLogId = P12EntitlementTransactions.lastInsertRowId(connection);
    if (purchaseLogId <= 0L) {
      throw new SQLException("Failed to resolve inserted purchase_log_id");
    }
    String saved = """
        SELECT 1 FROM cash_purchase_log WHERE id=?
        AND account_id=? AND character_id=? AND product_id=? AND price_point=?
        AND cash_point_after=? AND result='OK'
        """;
    requireSaved(connection, saved, purchaseLogId, account, role, id, price, cashAfter);
    return purchaseLogId;
  }

  private static boolean hasColumn(Connection connection, String table, String column)
      throws SQLException {
    try (var statement = connection.prepareStatement("PRAGMA table_info(" + table + ")");
        var rows = statement.executeQuery()) {
      while (rows.next()) {
        if (column.equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  static void extend(FeatureDb db, long account, int days) {
    try (var connection = db.database().open();
        var tx = new WriteTxn(connection)) {
      extend(connection, account, days, DailyGrants.now());
      tx.commit();
    } catch (SQLException ex) {
      throw new IllegalStateException("Membership renewal rolled back", ex);
    }
  }

  private static LocalDateTime expire(String raw) {
    try {
      return FeaturePackets.parseExpire(raw);
    } catch (java.time.DateTimeException invalidLegacyDate) {
      return null;
    }
  }

  private static void extend(Connection connection, long account, int days, LocalDateTime now)
      throws SQLException {
    if (days < 1) {
      throw new IllegalArgumentException("Membership duration must be positive");
    }

    var previous =
        expire(
            text(
                connection,
                "SELECT membership_expire FROM account_vip WHERE account_id=?",
                account));
    var expiry =
        (previous != null && previous.isAfter(now) ? previous : now).plusDays(days).format(DATE);
    write(
        connection,
        "INSERT INTO account_vip(account_id,membership_expire) VALUES(?,?) ON CONFLICT(account_id)"
            + " DO UPDATE SET"
            + " membership_expire=excluded.membership_expire,updated_at=CURRENT_TIMESTAMP",
        account,
        expiry);
    requireSaved(connection,
        "SELECT 1 FROM account_vip WHERE account_id=? AND membership_expire=?", account, expiry);
  }

  private record DailySnapshot(long points, String lastDaily, String ticket) {}

  private static DailySnapshot dailySnapshot(Connection connection, long account) throws SQLException {
    String sql = "SELECT vip_point,last_daily_grant,noble_ticket_expire FROM account_vip WHERE account_id=?";
    try (var statement = query(connection, sql, account); var rows = statement.executeQuery()) {
      return rows.next()
          ? new DailySnapshot(rows.getLong(1), rows.getString(2), rows.getString(3))
          : new DailySnapshot(0, null, null);
    }
  }

  static boolean dailyVip(FeatureDb db, long account, LocalDateTime now) {
    try (var connection = db.database().open();
        var tx = new WriteTxn(connection)) {
      if (!dailyVipInTxn(connection, account, now)) {
        return false;
      }
      tx.commit();
      return true;
    } catch (SQLException ex) {
      throw new IllegalStateException("Daily loyalty grant rolled back", ex);
    }
  }

  static boolean dailyVipInTxn(Connection connection, long account, LocalDateTime now)
      throws SQLException {
    String day = DailyGrants.businessDay(now).toString();
    DailySnapshot snapshot = dailySnapshot(connection, account);
    String previousDay = snapshot.lastDaily();
    if (previousDay != null
        && previousDay.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")
        && previousDay.compareTo(day) >= 0) {
      return false;
    }
    long points = snapshot.points();
    if (points >= FeatureConfig.VIP_POINT_CAP) {
      return false;
    }

    var until = expire(snapshot.ticket());
    long grant =
        (long) FeatureConfig.DAILY_VIP_POINT * (until != null && until.isAfter(now) ? 2 : 1);
    long next = Math.min(FeatureConfig.VIP_POINT_CAP, points + grant);
    int step = FeatureConfig.stepFor(next);
    write(
        connection,
        "INSERT INTO account_vip(account_id,vip_point,vip_step,last_daily_grant) VALUES(?,?,?,?)"
            + " ON CONFLICT(account_id) DO UPDATE SET"
            + " vip_point=excluded.vip_point,vip_step=excluded.vip_step,"
            + "last_daily_grant=excluded.last_daily_grant,updated_at=CURRENT_TIMESTAMP",
        account,
        next,
        step,
        day);
    String saved = """
        SELECT 1 FROM account_vip
        WHERE account_id=? AND vip_point=? AND vip_step=? AND last_daily_grant=?
        """;
    if (value(connection, saved, account, next, step, day) != 1) {
      throw new SQLException("Daily loyalty grant differs from the recorded points and day");
    }
    // The timer, account-login and character-ready paths must commit the same role receipts.
    ProgressionRewardStore.recordDailySteps(connection, account, step);
    return true;
  }
}
