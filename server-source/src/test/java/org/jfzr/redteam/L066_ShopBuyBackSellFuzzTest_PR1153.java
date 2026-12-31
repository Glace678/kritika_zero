/* 【模块职责】L066 支付拆分与原路退款防御胶囊靶场测试，覆盖纯绑定点券洗白、混合点券原路退款、折扣/原价双单错配、溢出/重放与历史存量兜底。
 * 【上游入口与下游输出】在隔离临时 SQLite 上驱动 CashPointJournal.consume 与 L066_CashRefundSplitGuard，核对账户余额、拆分表与复式点券流水。
 * 【线程模型与不变量】单测独占临时库并启用 WAL 与外键；绑定点券退款不得产生非绑定点券增量，所有复式分录借贷平衡。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L066_CashRefundSplitGuard 或 CashShopStore 退款链路后以 java -ea org.jfzr.redteam.L066_ShopBuyBackSellFuzzTest 重跑。
 */

package org.jfzr.redteam;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.CashPointJournal;
import org.jfzr.redteam.guards.L066_CashRefundSplitGuard;
import org.jfzr.redteam.guards.L066_CashRefundSplitGuard.PaymentSplit;
import org.jfzr.redteam.guards.L066_CashRefundSplitGuard.RefundOutcome;

public final class L066_ShopBuyBackSellFuzzTest_PR1153 {
  private static final int OP_SOLO_BUY = 0xC30D;
  private static final String PRODUCT_ID = "l066_pack_alpha";
  private static int checks;

  private record SimulatedOrder(long storageId, long purchaseLogId, int cashCost, int boundCost) {}

  private L066_ShopBuyBackSellFuzzTest_PR1153() {}

  public static void main(String[] args) throws Exception {
    verifyPureBoundCashLaunderingBlocked();
    verifyMixedCurrencyOriginalRouteRefund();
    verifyDiscountAndFullPriceDualOrderMismatch();
    verifyReplayDuplicateAndOverflowGuards();
    verifyLegacyUnrecordedStorageConservativeFallback();
    verifyDeterministicFuzzConservation();
    System.out.println("PASS L066_ShopBuyBackSellFuzzTest checks=" + checks);
  }

  private static void verifyPureBoundCashLaunderingBlocked() throws Exception {
    Path dir = Files.createTempDirectory("l066-pure-bound-");
    try (Database db = new Database(dir.resolve("pure_bound.db").toString(), SoloBalance.VANILLA)) {
      seedSchema(db, 1000, 1500);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      SimulatedOrder order = simulatePurchase(dao, 1L, 101, PRODUCT_ID, 1000, true);
      need(order.cashCost() == 0 && order.boundCost() == 1000, "pure bound purchase split 0/1000");
      assertBalances(db, 1L, 1000, 500);

      RefundOutcome outcome = executeGuardedCancel(dao, 1L, 101, order.storageId());
      need(!outcome.split().legacyFallback(), "recorded split used");
      need(outcome.split().cashCost() == 0 && outcome.split().boundCost() == 1000,
          "pure bound refund split strictly 0 cash + 1000 bound");
      need(outcome.cashAfter() == 1000 && outcome.boundAfter() == 1500,
          "unbound cash delta strictly 0 and bound cash restored to 1500");
      assertBalances(db, 1L, 1000, 1500);
      assertJournalBalanced(db);
      need(queryLong(db, "SELECT count(*) FROM economy_cash_double_entry_journal"
              + " WHERE reason_opcode=? AND asset_type='CASH'",
              L066_CashRefundSplitGuard.OP_CASHSHOP_CANCEL_PURCHASE) == 0L,
          "pure bound refund writes 0 CASH refund journal rows");
      need(queryLong(db, "SELECT count(*) FROM economy_cash_double_entry_journal"
              + " WHERE reason_opcode=? AND asset_type='BOUND_CASH'",
              L066_CashRefundSplitGuard.OP_CASHSHOP_CANCEL_PURCHASE) == 2L,
          "pure bound refund writes 2 BOUND_CASH refund journal rows");
      need(queryLong(db, "SELECT balance FROM economy_cash_system_account"
              + " WHERE account='system:cash_shop' AND asset='BOUND_CASH'") == 0L,
          "system:cash_shop BOUND_CASH net balance returns to 0");
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyMixedCurrencyOriginalRouteRefund() throws Exception {
    Path dir = Files.createTempDirectory("l066-mixed-");
    try (Database db = new Database(dir.resolve("mixed.db").toString(), SoloBalance.VANILLA)) {
      seedSchema(db, 2000, 300);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      SimulatedOrder order = simulatePurchase(dao, 1L, 101, PRODUCT_ID, 1000, true);
      need(order.boundCost() == 300 && order.cashCost() == 700, "mixed purchase split 700/300");
      assertBalances(db, 1L, 1300, 0);

      RefundOutcome outcome = executeGuardedCancel(dao, 1L, 101, order.storageId());
      need(outcome.split().cashCost() == 700 && outcome.split().boundCost() == 300,
          "mixed refund split strictly 700 cash + 300 bound");
      need(outcome.cashAfter() == 2000 && outcome.boundAfter() == 300,
          "mixed refund restores cash_point=2000 and bound_cash_point=300");
      assertBalances(db, 1L, 2000, 300);
      assertJournalBalanced(db);
      need(queryLong(db, "SELECT count(*) FROM economy_cash_double_entry_journal"
              + " WHERE reason_opcode=?",
              L066_CashRefundSplitGuard.OP_CASHSHOP_CANCEL_PURCHASE) == 4L,
          "mixed refund writes 4 double-entry rows (CASH + BOUND_CASH)");
      need(queryLong(db, "SELECT balance FROM economy_cash_system_account"
              + " WHERE account='system:cash_shop' AND asset='CASH'") == 0L,
          "system:cash_shop CASH net balance returns to 0");
      need(queryLong(db, "SELECT balance FROM economy_cash_system_account"
              + " WHERE account='system:cash_shop' AND asset='BOUND_CASH'") == 0L,
          "system:cash_shop BOUND_CASH net balance returns to 0");
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyDiscountAndFullPriceDualOrderMismatch() throws Exception {
    Path dir = Files.createTempDirectory("l066-dual-price-");
    try (Database db = new Database(dir.resolve("dual_price.db").toString(), SoloBalance.VANILLA)) {
      seedSchema(db, 5000, 200);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // Order 1 at discounted price 500 (200 bound + 300 cash).
      SimulatedOrder discountOrder = simulatePurchase(dao, 1L, 101, PRODUCT_ID, 500, true);
      need(discountOrder.boundCost() == 200 && discountOrder.cashCost() == 300,
          "discount order split 300 cash + 200 bound");
      assertBalances(db, 1L, 4700, 0);

      // Price restored to 1000, Order 2 purchased (0 bound + 1000 cash).
      SimulatedOrder fullPriceOrder = simulatePurchase(dao, 1L, 101, PRODUCT_ID, 1000, true);
      need(fullPriceOrder.boundCost() == 0 && fullPriceOrder.cashCost() == 1000,
          "full price order split 1000 cash + 0 bound");
      assertBalances(db, 1L, 3700, 0);

      // Cancel older discounted storage entry: must refund 500 (300 cash + 200 bound), NOT 1000.
      RefundOutcome firstRefund = executeGuardedCancel(dao, 1L, 101, discountOrder.storageId());
      need(firstRefund.totalRefund() == 500, "cancelling older discount order refunds strictly 500");
      need(firstRefund.split().cashCost() == 300 && firstRefund.split().boundCost() == 200,
          "older discount order refunds exact 300 cash + 200 bound");
      assertBalances(db, 1L, 4000, 200);

      // Cancel newer full-price storage entry: must refund 1000 (1000 cash + 0 bound).
      RefundOutcome secondRefund = executeGuardedCancel(dao, 1L, 101, fullPriceOrder.storageId());
      need(secondRefund.totalRefund() == 1000, "cancelling newer full-price order refunds strictly 1000");
      need(secondRefund.split().cashCost() == 1000 && secondRefund.split().boundCost() == 0,
          "newer full-price order refunds exact 1000 cash + 0 bound");
      assertBalances(db, 1L, 5000, 200);
      assertJournalBalanced(db);
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyReplayDuplicateAndOverflowGuards() throws Exception {
    Path dir = Files.createTempDirectory("l066-guards-");
    try (Database db = new Database(dir.resolve("guards.db").toString(), SoloBalance.VANILLA)) {
      seedSchema(db, 1000, 500);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      SimulatedOrder order = simulatePurchase(dao, 1L, 101, PRODUCT_ID, 600, true);

      // Duplicate storageId or purchaseLogId recording rejected.
      expectRejected(
          () -> dao.runAtomic(true, c -> {
            L066_CashRefundSplitGuard.recordPaymentSplitInTx(c, order.storageId(), 99999L, 100, 0);
            return true;
          }),
          "duplicate storageId split rejected");
      expectRejected(
          () -> dao.runAtomic(true, c -> {
            L066_CashRefundSplitGuard.recordPaymentSplitInTx(c, 99999L, order.purchaseLogId(), 100, 0);
            return true;
          }),
          "duplicate purchaseLogId split rejected");

      // Invalid negative / zero / overflow split rejected.
      expectRejected(
          () -> dao.runAtomic(true, c -> {
            L066_CashRefundSplitGuard.recordPaymentSplitInTx(c, 888L, 888L, -1, 100);
            return true;
          }),
          "negative cashCost rejected");
      expectRejected(
          () -> dao.runAtomic(true, c -> {
            L066_CashRefundSplitGuard.recordPaymentSplitInTx(c, 889L, 889L, 0, 0);
            return true;
          }),
          "zero total split rejected");
      expectRejected(
          () -> dao.runAtomic(true, c -> {
            L066_CashRefundSplitGuard.recordPaymentSplitInTx(c, 890L, 890L, Integer.MAX_VALUE, 1);
            return true;
          }),
          "overflow total split rejected");

      // Overflow guard when account balance is near Integer.MAX_VALUE.
      exec(db, "UPDATE account SET cash_point=" + (Integer.MAX_VALUE - 50) + " WHERE id=1");
      expectRejected(
          () -> executeGuardedCancel(dao, 1L, 101, order.storageId()),
          "cash_point overflow on refund rejected and rolled back");
      need(queryLong(db, "SELECT status='ACTIVE' FROM l066_cash_payment_split WHERE storage_id=?",
              order.storageId()) == 1L,
          "rolled-back overflow refund leaves split ACTIVE");

      // Bound cash overflow guard.
      exec(db, "UPDATE account SET cash_point=900, bound_cash_point="
          + (Integer.MAX_VALUE - 10) + " WHERE id=1");
      expectRejected(
          () -> executeGuardedCancel(dao, 1L, 101, order.storageId()),
          "bound_cash_point overflow on refund rejected and rolled back");

      // Restore normal balance -> refund succeeds once, second replay rejected.
      exec(db, "UPDATE account SET cash_point=900, bound_cash_point=0 WHERE id=1");
      RefundOutcome ok = executeGuardedCancel(dao, 1L, 101, order.storageId());
      need(ok.cashAfter() == 1000 && ok.boundAfter() == 500, "valid refund succeeds after restore");
      expectRejected(
          () -> dao.runAtomic(true, c -> {
            L066_CashRefundSplitGuard.resolveAndConsumeRefundSplitInTx(c, order.storageId());
            return true;
          }),
          "second consume of same storageId rejected");
      assertBalances(db, 1L, 1000, 500);
      assertJournalBalanced(db);
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyLegacyUnrecordedStorageConservativeFallback() throws Exception {
    Path dir = Files.createTempDirectory("l066-legacy-");
    try (Database db = new Database(dir.resolve("legacy.db").toString(), SoloBalance.VANILLA)) {
      seedSchema(db, 3000, 100);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // Seed two legacy orders directly (no rows in l066_cash_payment_split): 500 then 1000.
      long legacyStorageDiscount = insertLegacyOrder(db, 1L, 101, PRODUCT_ID, 500, 2500);
      insertLegacyOrder(db, 1L, 101, PRODUCT_ID, 1000, 1500);
      exec(db, "UPDATE account SET cash_point=1500, bound_cash_point=100 WHERE id=1");

      RefundOutcome legacyRefund = executeGuardedCancel(dao, 1L, 101, legacyStorageDiscount);
      need(legacyRefund.split().legacyFallback(), "legacy fallback flag set");
      need(legacyRefund.totalRefund() == 500,
          "legacy fallback uses historical minimum paid price 500, never latest 1000");
      need(legacyRefund.split().cashCost() == 0 && legacyRefund.split().boundCost() == 500,
          "legacy fallback credits bound_cash_point only (0 cash laundering)");
      assertBalances(db, 1L, 1500, 600);

      // Replay on same legacy storageId must be rejected.
      expectRejected(
          () -> dao.runAtomic(true, c -> {
            L066_CashRefundSplitGuard.resolveAndConsumeRefundSplitInTx(c, legacyStorageDiscount);
            return true;
          }),
          "legacy storageId cannot be refunded twice");
      assertJournalBalanced(db);
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyDeterministicFuzzConservation() throws Exception {
    Path dir = Files.createTempDirectory("l066-fuzz-");
    try (Database db = new Database(dir.resolve("fuzz.db").toString(), SoloBalance.VANILLA)) {
      int initialCash = 100_000;
      int initialBound = 40_000;
      seedSchema(db, initialCash, initialBound);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Random rng = new Random(2026066L);
      List<SimulatedOrder> active = new ArrayList<>();

      for (int i = 0; i < 40; i++) {
        int price = 100 + rng.nextInt(1900);
        boolean allowBound = rng.nextBoolean();
        active.add(simulatePurchase(dao, 1L, 101, PRODUCT_ID, price, allowBound));
      }
      Collections.shuffle(active, rng);
      for (SimulatedOrder order : active) {
        long cashBefore = queryLong(db, "SELECT cash_point FROM account WHERE id=1");
        long boundBefore = queryLong(db, "SELECT bound_cash_point FROM account WHERE id=1");
        RefundOutcome out = executeGuardedCancel(dao, 1L, 101, order.storageId());
        need(out.cashAfter() - cashBefore == order.cashCost(),
            "fuzz cash refund matches original cashCost");
        need(out.boundAfter() - boundBefore == order.boundCost(),
            "fuzz bound refund matches original boundCost");
      }
      assertBalances(db, 1L, initialCash, initialBound);
      assertJournalBalanced(db);
      need(queryLong(db, "SELECT balance FROM economy_cash_system_account"
              + " WHERE account='system:cash_shop' AND asset='CASH'") == 0L,
          "fuzz CASH system balance returns to 0");
      need(queryLong(db, "SELECT balance FROM economy_cash_system_account"
              + " WHERE account='system:cash_shop' AND asset='BOUND_CASH'") == 0L,
          "fuzz BOUND_CASH system balance returns to 0");
    } finally {
      deleteTree(dir);
    }
  }

  private static SimulatedOrder simulatePurchase(
      P12WaveStateDao dao,
      long accountId,
      int characterId,
      String productId,
      int price,
      boolean allowBound) {
    return dao.runAtomic(
        true,
        conn -> {
          int[] bal = readBalances(conn, accountId);
          int boundCost = allowBound ? Math.min(Math.max(0, bal[1]), price) : 0;
          int cashCost = price - boundCost;
          int cashAfter = bal[0] - cashCost;
          int boundAfter = bal[1] - boundCost;
          long storageId = insertStorageRow(conn, characterId, productId);
          debitAccount(conn, accountId, cashCost, boundCost);
          long logId = insertPurchaseLog(conn, accountId, characterId, productId, price, cashAfter);
          L066_CashRefundSplitGuard.recordPaymentSplitInTx(conn, storageId, logId, cashCost, boundCost);
          CashPointJournal.consume(
              conn, OP_SOLO_BUY, "l066_buy:" + storageId, accountId, "cash_shop",
              cashCost, boundCost, cashAfter, boundAfter);
          return new SimulatedOrder(storageId, logId, cashCost, boundCost);
        });
  }

  private static RefundOutcome executeGuardedCancel(
      P12WaveStateDao dao, long accountId, int characterId, long storageId) {
    return dao.runAtomic(
        true,
        conn -> {
          RefundOutcome outcome =
              L066_CashRefundSplitGuard.refundSplitInTx(conn, accountId, storageId);
          try (PreparedStatement stmt = conn.prepareStatement(
              "UPDATE character_cash_storage SET status='REFUNDED'"
                  + " WHERE id=? AND character_id=? AND status='STORED'")) {
            stmt.setLong(1, storageId);
            stmt.setInt(2, characterId);
            if (stmt.executeUpdate() != 1) {
              throw new BusinessRejectionException("Storage status changed concurrently");
            }
          }
          try (PreparedStatement stmt = conn.prepareStatement(
              "INSERT INTO cash_purchase_log(account_id,character_id,product_id,price_point,"
                  + "cash_point_after,result) VALUES(?,?,?,?,?,'REFUND')")) {
            stmt.setLong(1, accountId);
            stmt.setInt(2, characterId);
            stmt.setString(3, PRODUCT_ID);
            stmt.setInt(4, -outcome.totalRefund());
            stmt.setInt(5, outcome.cashAfter());
            stmt.executeUpdate();
          }
          return outcome;
        });
  }

  private static long insertLegacyOrder(
      Database db, long accountId, int characterId, String productId, int price, int cashAfter)
      throws Exception {
    try (Connection conn = db.open()) {
      long storageId = insertStorageRow(conn, characterId, productId);
      insertPurchaseLog(conn, accountId, characterId, productId, price, cashAfter);
      return storageId;
    }
  }

  private static long insertStorageRow(Connection conn, int characterId, String productId)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(
        "INSERT INTO character_cash_storage(character_id,item_row_id,item_id,product_id,"
            + "status,tab,slot_index,stack_count) VALUES(?,1001,'ITEM_L066',?,'STORED','PURCHASE',0,1)")) {
      stmt.setInt(1, characterId);
      stmt.setString(2, productId);
      stmt.executeUpdate();
    }
    return lastInsertRowId(conn);
  }

  private static void debitAccount(Connection conn, long accountId, int cashCost, int boundCost)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(
        "UPDATE account SET cash_point=cash_point-?, bound_cash_point=bound_cash_point-?"
            + " WHERE id=? AND cash_point>=? AND bound_cash_point>=?")) {
      stmt.setInt(1, cashCost);
      stmt.setInt(2, boundCost);
      stmt.setLong(3, accountId);
      stmt.setInt(4, cashCost);
      stmt.setInt(5, boundCost);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Insufficient wallet balance");
      }
    }
  }

  private static long insertPurchaseLog(
      Connection conn, long accountId, int characterId, String productId, int price, int cashAfter)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(
        "INSERT INTO cash_purchase_log(account_id,character_id,product_id,price_point,"
            + "cash_point_after,result) VALUES(?,?,?,?,?,'OK')")) {
      stmt.setLong(1, accountId);
      stmt.setInt(2, characterId);
      stmt.setString(3, productId);
      stmt.setInt(4, price);
      stmt.setInt(5, cashAfter);
      stmt.executeUpdate();
    }
    return lastInsertRowId(conn);
  }

  private static int[] readBalances(Connection conn, long accountId) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(
        "SELECT cash_point, bound_cash_point FROM account WHERE id=?")) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Account missing");
        }
        return new int[] {rows.getInt(1), rows.getInt(2)};
      }
    }
  }

  private static long lastInsertRowId(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT last_insert_rowid()")) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void seedSchema(Database db, int cashPoint, int boundCashPoint) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0,"
        + " bound_cash_point INTEGER NOT NULL DEFAULT 0,"
        + " banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 60,"
        + " delete_at TEXT)");
    exec(db, "CREATE TABLE cash_product(product_id TEXT PRIMARY KEY, price_point INTEGER,"
        + " is_refundable INTEGER NOT NULL DEFAULT 1, item_count INTEGER NOT NULL DEFAULT 1,"
        + " sold_count INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
        + " price_point INTEGER, cash_point_after INTEGER, result TEXT)");
    exec(db, "CREATE TABLE character_cash_storage(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, item_id TEXT,"
        + " product_id TEXT, status TEXT NOT NULL DEFAULT 'STORED',"
        + " tab TEXT NOT NULL DEFAULT 'PURCHASE', slot_index INTEGER NOT NULL DEFAULT 0,"
        + " stack_count INTEGER NOT NULL DEFAULT 1)");
    exec(db, "INSERT INTO account(id,login,cash_point,bound_cash_point,banned)"
        + " VALUES(1,'L066Tester'," + cashPoint + "," + boundCashPoint + ",0)");
    exec(db, "INSERT INTO game_character(id,account_id,name,class_id,level,delete_at)"
        + " VALUES(101,1,'L066Hero',1,60,NULL)");
    exec(db, "INSERT INTO cash_product(product_id,price_point,is_refundable,item_count,sold_count)"
        + " VALUES('" + PRODUCT_ID + "',1000,1,1,0)");
  }

  private static void assertBalances(Database db, long accountId, int expectedCash, int expectedBound)
      throws Exception {
    long actualCash = queryLong(db, "SELECT cash_point FROM account WHERE id=?", accountId);
    long actualBound = queryLong(db, "SELECT bound_cash_point FROM account WHERE id=?", accountId);
    need(actualCash == expectedCash,
        "cash_point expected=" + expectedCash + " actual=" + actualCash);
    need(actualBound == expectedBound,
        "bound_cash_point expected=" + expectedBound + " actual=" + actualBound);
  }

  private static void assertJournalBalanced(Database db) throws Exception {
    long unbalanced = queryLong(db,
        "SELECT count(*) FROM (SELECT tx_id, pair_no FROM economy_cash_double_entry_journal"
            + " GROUP BY tx_id, pair_no HAVING count(*)<>2 OR sum(delta_amount)<>0)");
    need(unbalanced == 0L, "economy_cash_double_entry_journal pairs strictly balanced");
  }

  private static void expectRejected(Runnable action, String label) {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      checks++;
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException: " + label);
  }

  private static void need(boolean condition, String label) {
    checks++;
    if (!condition) {
      throw new AssertionError("L066_ShopBuyBackSellFuzzTest failed: " + label);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void deleteTree(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort temp cleanup.
        }
      });
    }
  }
}
