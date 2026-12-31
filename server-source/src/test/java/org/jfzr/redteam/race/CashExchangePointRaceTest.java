/* 【模块职责】32 线程并发实弹回归套件，验证 L078_CashShopRefundGuard 对 Probe 4/5A/5B 漏洞的封堵效果。
 * 【上游入口与下游输出】在独立临时 SQLite 库中运行 CyclicBarrier 齐射，校验点券余额、绑定点券与复式账本守恒。
 * 【线程模型与不变量】32 线程并发通过 P12WaveStateDao.runAtomic 竞争；断言 netMinted=0、boundLaundered=0、journalDrift=0。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅使用临时目录数据库，禁止接触正式存档；运行前确保已完成 build.py 编译。
 */

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.CashPointJournal;
import org.jfzr.redteam.guards.L078_CashShopRefundGuard;
import org.jfzr.redteam.guards.L078_CashShopRefundGuard.CancelResult;

public final class CashExchangePointRaceTest {
  private static final int THREADS = 32;
  private static final long ACCOUNT_ID = 1001L;
  private static final int CHARACTER_ID = 2001;
  private static final int OPCODE_PURCHASE = 0xC30D;
  private static final int PURCHASE_PRICE = 1000;
  private static final int REBATE_AMOUNT = 50;
  private static final int SOLO_BOUND_PRICE = 24;

  private record PurchaseReceipt(long storageId, long purchaseLogId, long ledgerId) {}

  private CashExchangePointRaceTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l078-cashshop-race-");
    long netMinted = runProbe5ARegression(workDir.resolve("probe5a.db"));
    long boundLaundered = runProbe5BRegression(workDir.resolve("probe5b.db"));
    long probe4Drift = runProbe4Regression(workDir.resolve("probe4.db"));
    long edgeDrift = runMissingSplitAndOverflowRegression(workDir.resolve("edge.db"));
    long journalDrift = probe4Drift + edgeDrift;

    require(netMinted == 0L, "Probe 5A expected netMinted=0, got " + netMinted);
    require(boundLaundered == 0L, "Probe 5B expected boundLaundered=0, got " + boundLaundered);
    require(journalDrift == 0L, "Expected journalDrift=0, got " + journalDrift);

    System.out.println(
        "PASS CashExchangePointRaceTest netMinted="
            + netMinted
            + " boundLaundered="
            + boundLaundered
            + " journalDrift="
            + journalDrift);
  }

  private static long runProbe5ARegression(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db, 10000, 0);
      L078_CashShopRefundGuard.ensureSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      int initialCash = readInt(db, "SELECT cash_point FROM account WHERE id = ?", ACCOUNT_ID);
      for (int round = 1; round <= 5; round++) {
        PurchaseReceipt receipt =
            executePurchaseInTx(dao, "cash_offer_" + round, PURCHASE_PRICE, 0, REBATE_AMOUNT);
        boolean claimed = claimSingleRebateGuarded(dao, receipt.ledgerId());
        require(claimed, "Probe 5A round " + round + " rebate claim must succeed");

        CancelResult cancel = runConcurrentCancelStorm(dao, receipt.storageId());
        require(!cancel.ok(), "Probe 5A round " + round + " cancel must be rejected after claim");
        require(
            L078_CashShopRefundGuard.CODE_REBATE_ALREADY_CLAIMED.equals(cancel.code()),
            "Probe 5A round " + round + " expected REBATE_ALREADY_CLAIMED, got " + cancel.code());
      }

      // Also verify cancel-before-claim revokes PENDING rebate so subsequent claim yields 0.
      PurchaseReceipt revocable =
          executePurchaseInTx(dao, "cash_offer_revoke", PURCHASE_PRICE, 0, REBATE_AMOUNT);
      CancelResult revokedCancel = runConcurrentCancelStorm(dao, revocable.storageId());
      require(revokedCancel.ok(), "Cancel before rebate claim must succeed");
      require(revokedCancel.cashRefunded() == PURCHASE_PRICE, "Full cash refund expected");
      require(
          !claimSingleRebateGuarded(dao, revocable.ledgerId()),
          "Claiming revoked rebate must fail");
      String ledgerStatus =
          readString(
              db,
              "SELECT status FROM p12_cashshop_point_ledger WHERE ledger_id = ?",
              revocable.ledgerId());
      require("REVOKED".equals(ledgerStatus), "Rebate status must be REVOKED, got " + ledgerStatus);

      int finalCash = readInt(db, "SELECT cash_point FROM account WHERE id = ?", ACCOUNT_ID);
      long expectedCash = initialCash - (5L * (PURCHASE_PRICE - REBATE_AMOUNT));
      long netMinted = finalCash - expectedCash;
      long journalNet = readAccountJournalNet(db, ACCOUNT_ID, "CASH");
      long drift = (finalCash - initialCash) - journalNet;
      require(drift == 0L, "Probe 5A journal drift expected 0, got " + drift);
      assertDoubleEntryBalanced(db);
      return netMinted;
    }
  }

  private static long runProbe5BRegression(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db, 0, SOLO_BOUND_PRICE);
      L078_CashShopRefundGuard.ensureSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      PurchaseReceipt receipt = executePurchaseInTx(dao, "solo_offer", 0, SOLO_BOUND_PRICE, 0);
      require(
          readInt(db, "SELECT cash_point FROM account WHERE id = ?", ACCOUNT_ID) == 0,
          "Probe 5B cash after purchase must be 0");
      require(
          readInt(db, "SELECT bound_cash_point FROM account WHERE id = ?", ACCOUNT_ID) == 0,
          "Probe 5B bound after purchase must be 0");

      CancelResult cancel = runConcurrentCancelStorm(dao, receipt.storageId());
      require(cancel.ok(), "Probe 5B guarded cancel must succeed");
      require(cancel.cashRefunded() == 0, "Probe 5B cashRefunded must be 0");
      require(cancel.boundRefunded() == SOLO_BOUND_PRICE, "Probe 5B boundRefunded must be 24");

      int cashAfter = readInt(db, "SELECT cash_point FROM account WHERE id = ?", ACCOUNT_ID);
      int boundAfter = readInt(db, "SELECT bound_cash_point FROM account WHERE id = ?", ACCOUNT_ID);
      require(cashAfter == 0, "Probe 5B cash_point must remain 0, got " + cashAfter);
      require(
          boundAfter == SOLO_BOUND_PRICE,
          "Probe 5B bound_cash_point must return to 24, got " + boundAfter);
      require(
          readAccountJournalNet(db, ACCOUNT_ID, "CASH") == 0L,
          "Probe 5B CASH journal net must be 0");
      require(
          readAccountJournalNet(db, ACCOUNT_ID, "BOUND_CASH") == 0L,
          "Probe 5B BOUND_CASH journal net must be 0");
      assertDoubleEntryBalanced(db);
      return cashAfter;
    }
  }

  private static long runProbe4Regression(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db, 1000, 0);
      L078_CashShopRefundGuard.ensureSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      long ledgerId = insertPendingRebateRow(dao, 9001L, PURCHASE_PRICE, REBATE_AMOUNT);
      int beforeCash = readInt(db, "SELECT cash_point FROM account WHERE id = ?", ACCOUNT_ID);

      AtomicInteger successes = new AtomicInteger();
      CyclicBarrier barrier = new CyclicBarrier(THREADS);
      ExecutorService pool = Executors.newFixedThreadPool(THREADS);
      try {
        List<Future<?>> futures = new ArrayList<>(THREADS);
        for (int i = 0; i < THREADS; i++) {
          futures.add(
              pool.submit(
                  () -> {
                    barrier.await();
                    if (claimSingleRebateGuarded(dao, ledgerId)) {
                      successes.incrementAndGet();
                    }
                    return null;
                  }));
        }
        for (Future<?> future : futures) {
          future.get();
        }
      } finally {
        pool.shutdownNow();
      }

      require(successes.get() == 1, "Probe 4 must allow exactly 1 claim, got " + successes.get());
      int afterCash = readInt(db, "SELECT cash_point FROM account WHERE id = ?", ACCOUNT_ID);
      long cashDelta = afterCash - beforeCash;
      long journalDelta = readAccountJournalNet(db, ACCOUNT_ID, "CASH");
      require(cashDelta == REBATE_AMOUNT, "Probe 4 cashDelta must be 50, got " + cashDelta);
      require(
          journalDelta == REBATE_AMOUNT,
          "Probe 4 journalDelta must be 50, got " + journalDelta);
      assertDoubleEntryBalanced(db);
      return cashDelta - journalDelta;
    }
  }

  private static long runMissingSplitAndOverflowRegression(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db, Integer.MAX_VALUE - 10, 0);
      L078_CashShopRefundGuard.ensureSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      CancelResult missing =
          dao.runAtomic(
              true,
              conn ->
                  L078_CashShopRefundGuard.executeGuardedCancelInTx(
                      conn, ACCOUNT_ID, CHARACTER_ID, 999_999L));
      require(!missing.ok(), "Missing split record must be rejected");
      require(
          L078_CashShopRefundGuard.CODE_REFUND_SPLIT_MISSING.equals(missing.code()),
          "Expected REFUND_SPLIT_MISSING, got " + missing.code());

      boolean overflowBlocked = false;
      try {
        dao.runAtomic(
            true,
            conn ->
                L078_CashShopRefundGuard.creditRebateWithJournalInTx(
                    conn, ACCOUNT_ID, REBATE_AMOUNT, "cashshop_rebate:overflow_check"));
      } catch (BusinessRejectionException rejected) {
        overflowBlocked =
            L078_CashShopRefundGuard.CODE_OVERFLOW_REJECTED.equals(rejected.getMessage());
      }
      require(overflowBlocked, "Integer overflow rebate credit must be rejected");
      int cashAfter = readInt(db, "SELECT cash_point FROM account WHERE id = ?", ACCOUNT_ID);
      require(cashAfter == Integer.MAX_VALUE - 10, "Overflow rejection must preserve balance");
      return readAccountJournalNet(db, ACCOUNT_ID, "CASH");
    }
  }

  private static CancelResult runConcurrentCancelStorm(P12WaveStateDao dao, long storageId)
      throws Exception {
    AtomicInteger okCount = new AtomicInteger();
    List<CancelResult> results = java.util.Collections.synchronizedList(new ArrayList<>(THREADS));
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    try {
      List<Future<?>> futures = new ArrayList<>(THREADS);
      for (int i = 0; i < THREADS; i++) {
        futures.add(
            pool.submit(
                () -> {
                  barrier.await();
                  CancelResult res =
                      dao.runAtomic(
                          true,
                          conn ->
                              L078_CashShopRefundGuard.executeGuardedCancelInTx(
                                  conn, ACCOUNT_ID, CHARACTER_ID, storageId));
                  if (res.ok()) {
                    okCount.incrementAndGet();
                  }
                  results.add(res);
                  return null;
                }));
      }
      for (Future<?> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }
    require(okCount.get() <= 1, "At most 1 thread may succeed on cancel, got " + okCount.get());
    for (CancelResult res : results) {
      if (res.ok()) {
        return res;
      }
    }
    return results.get(0);
  }

  private static PurchaseReceipt executePurchaseInTx(
      P12WaveStateDao dao, String productId, int cashCost, int boundCost, int rebatePoints) {
    return dao.runAtomic(
        true,
        conn -> {
          long storageId = insertCashStorage(conn, productId);
          debitAccount(conn, cashCost, boundCost);
          int cashAfter = readAccountCol(conn, "cash_point");
          int boundAfter = readAccountCol(conn, "bound_cash_point");
          long purchaseLogId = insertPurchaseLog(conn, productId, cashCost + boundCost, cashAfter);
          long ledgerId =
              rebatePoints > 0
                  ? insertRebateInTx(conn, purchaseLogId, cashCost, rebatePoints)
                  : 0L;
          CashPointJournal.consume(
              conn,
              OPCODE_PURCHASE,
              "purchase:" + storageId,
              ACCOUNT_ID,
              "cash_shop",
              cashCost,
              boundCost,
              cashAfter,
              boundAfter);
          L078_CashShopRefundGuard.recordPurchaseSplitInTx(
              conn,
              ACCOUNT_ID,
              storageId,
              Long.toString(purchaseLogId),
              cashCost,
              boundCost,
              ledgerId > 0L ? Long.toString(ledgerId) : null);
          return new PurchaseReceipt(storageId, purchaseLogId, ledgerId);
        });
  }

  private static boolean claimSingleRebateGuarded(P12WaveStateDao dao, long ledgerId) {
    return dao.runAtomic(
        true,
        conn -> {
          int rebatePoints = readPendingRebatePoints(conn, ledgerId);
          if (rebatePoints <= 0) {
            return false;
          }
          String sql =
              "UPDATE p12_cashshop_point_ledger SET status = 'CLAIMED', claimed_at = ?"
                  + " WHERE ledger_id = ? AND account_id = ? AND status = 'PENDING'";
          try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, System.currentTimeMillis());
            ps.setLong(2, ledgerId);
            ps.setLong(3, ACCOUNT_ID);
            if (ps.executeUpdate() != 1) {
              return false;
            }
          }
          L078_CashShopRefundGuard.creditRebateWithJournalInTx(
              conn, ACCOUNT_ID, rebatePoints, "cashshop_rebate:" + ledgerId);
          return true;
        });
  }

  private static int readPendingRebatePoints(Connection conn, long ledgerId) throws SQLException {
    String sql =
        "SELECT rebate_points FROM p12_cashshop_point_ledger"
            + " WHERE ledger_id = ? AND account_id = ? AND status = 'PENDING'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, ledgerId);
      ps.setLong(2, ACCOUNT_ID);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long insertPendingRebateRow(
      P12WaveStateDao dao, long purchaseLogId, int spentPoints, int rebatePoints) {
    return dao.runAtomic(
        true, conn -> insertRebateInTx(conn, purchaseLogId, spentPoints, rebatePoints));
  }

  private static long insertRebateInTx(
      Connection conn, long purchaseLogId, int spentPoints, int rebatePoints) throws SQLException {
    String sql =
        "INSERT INTO p12_cashshop_point_ledger("
            + "purchase_log_id, account_id, character_id, oid_product,"
            + " spent_points, rebate_points, status, created_at, claimed_at)"
            + " VALUES(?, ?, ?, 1001, ?, ?, 'PENDING', ?, 0)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, purchaseLogId);
      ps.setLong(2, ACCOUNT_ID);
      ps.setInt(3, CHARACTER_ID);
      ps.setInt(4, spentPoints);
      ps.setInt(5, rebatePoints);
      ps.setLong(6, System.currentTimeMillis());
      ps.executeUpdate();
    }
    return lastInsertRowId(conn);
  }

  private static long insertCashStorage(Connection conn, String productId) throws SQLException {
    String sql =
        "INSERT INTO character_cash_storage("
            + "character_id, item_row_id, item_id, product_id, status, tab, slot_index, stack_count)"
            + " VALUES(?, 101, 'ITEM_TEST', ?, 'STORED', 'PURCHASE', 0, 1)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, CHARACTER_ID);
      ps.setString(2, productId);
      ps.executeUpdate();
    }
    return lastInsertRowId(conn);
  }

  private static void debitAccount(Connection conn, int cashCost, int boundCost)
      throws SQLException {
    String sql =
        "UPDATE account SET cash_point = cash_point - ?, bound_cash_point = bound_cash_point - ?"
            + " WHERE id = ? AND cash_point >= ? AND bound_cash_point >= ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, cashCost);
      ps.setInt(2, boundCost);
      ps.setLong(3, ACCOUNT_ID);
      ps.setInt(4, cashCost);
      ps.setInt(5, boundCost);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("Insufficient balance");
      }
    }
  }

  private static long insertPurchaseLog(
      Connection conn, String productId, int price, int cashAfter) throws SQLException {
    String sql =
        "INSERT INTO cash_purchase_log("
            + "account_id, character_id, product_id, price_point, cash_point_after, result)"
            + " VALUES(?, ?, ?, ?, ?, 'OK')";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, ACCOUNT_ID);
      ps.setInt(2, CHARACTER_ID);
      ps.setString(3, productId);
      ps.setInt(4, price);
      ps.setInt(5, cashAfter);
      ps.executeUpdate();
    }
    return lastInsertRowId(conn);
  }

  private static int readAccountCol(Connection conn, String col) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT " + col + " FROM account WHERE id = ?")) {
      ps.setLong(1, ACCOUNT_ID);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "Account missing");
        return rs.getInt(1);
      }
    }
  }

  private static long lastInsertRowId(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT last_insert_rowid()")) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void seedBaseSchema(Database db, int cashPoint, int boundCashPoint)
      throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE account("
              + "id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
              + " cash_point INTEGER NOT NULL DEFAULT 0,"
              + " bound_cash_point INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
              + " name TEXT NOT NULL, class_id INTEGER NOT NULL DEFAULT 1,"
              + " level INTEGER NOT NULL DEFAULT 60, delete_at TEXT)");
      st.execute(
          "CREATE TABLE character_cash_storage("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " item_row_id INTEGER NOT NULL, item_id TEXT NOT NULL, product_id TEXT NOT NULL,"
              + " status TEXT NOT NULL, tab TEXT NOT NULL, slot_index INTEGER NOT NULL,"
              + " stack_count INTEGER NOT NULL DEFAULT 1)");
      st.execute(
          "CREATE TABLE cash_purchase_log("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER NOT NULL,"
              + " character_id INTEGER NOT NULL, product_id TEXT NOT NULL,"
              + " price_point INTEGER NOT NULL, cash_point_after INTEGER NOT NULL,"
              + " result TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE p12_cashshop_point_ledger("
              + "ledger_id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " purchase_log_id INTEGER NOT NULL UNIQUE,"
              + " account_id INTEGER NOT NULL, character_id INTEGER NOT NULL,"
              + " oid_product INTEGER NOT NULL DEFAULT 0,"
              + " spent_points INTEGER NOT NULL, rebate_points INTEGER NOT NULL,"
              + " status TEXT NOT NULL DEFAULT 'PENDING',"
              + " created_at INTEGER NOT NULL, claimed_at INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "INSERT INTO account(id, login, cash_point, bound_cash_point)"
              + " VALUES("
              + ACCOUNT_ID
              + ", 'l078_tester', "
              + cashPoint
              + ", "
              + boundCashPoint
              + ")");
      st.execute(
          "INSERT INTO game_character(id, account_id, name, class_id, level)"
              + " VALUES("
              + CHARACTER_ID
              + ", "
              + ACCOUNT_ID
              + ", 'L078Hero', 1, 60)");
    }
  }

  private static long readAccountJournalNet(Database db, long accountId, String assetType)
      throws SQLException {
    String acct = "account:" + accountId;
    String sql =
        "SELECT COALESCE(SUM("
            + "CASE WHEN side = -1 AND source_account = ? THEN delta_amount"
            + " WHEN side = 1 AND sink_account = ? THEN delta_amount"
            + " ELSE 0 END), 0)"
            + " FROM economy_cash_double_entry_journal WHERE asset_type = ?";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, acct);
      ps.setString(2, acct);
      ps.setString(3, assetType);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void assertDoubleEntryBalanced(Database db) throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM ("
            + "SELECT tx_id, pair_no, SUM(delta_amount) AS net"
            + " FROM economy_cash_double_entry_journal"
            + " GROUP BY tx_id, pair_no HAVING net <> 0)";
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      require(rs.next() && rs.getLong(1) == 0L, "Double-entry journal must balance to 0 per pair");
    }
  }

  private static int readInt(Database db, String sql, long arg) throws SQLException {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, arg);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "Expected scalar row");
        return rs.getInt(1);
      }
    }
  }

  private static String readString(Database db, String sql, long arg) throws SQLException {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, arg);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("CashExchangePointRaceTest FAILED: " + message);
    }
  }
}
