// 【模块职责】L066 染色点数购买(0xE036)防重放、双账本对账与并发连点对抗回归测试。
// 【上游入口与下游输出】直接驱动 L066_DyePointReplayGuard，校验临时 SQLite 业务表与双复式账本一致性。
// 【线程模型与不变量】每个用例使用独立临时 SQLite 库（PRAGMA foreign_keys=ON）与可控假时钟，并在并发用例中以多线程竞态验证零双扣。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L066_DyePointReplayGuard 或 CashPointJournal 后全量运行本类确保退出码为 0。

package org.jfzr.expansion;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.zenith.CashPointJournal;
import org.jfzr.expansion.l066.L066_DyePointReplayGuard;
import org.jfzr.expansion.l066.L066_DyePointReplayGuard.PurchaseResult;

public final class L066_DyePointReplayFuzzTest {
  private static final long ACCOUNT_ID = 1001L;
  private static final long CHAR_A = 2001L;
  private static final long CHAR_B = 2002L;
  private static final long PRODUCT_SMALL = 5001L;
  private static final long PRODUCT_LARGE = 5002L;
  private static final int PRICE_SMALL = 80;
  private static final int POINTS_SMALL = 10;
  private static final int PRICE_LARGE = 150;
  private static final int POINTS_LARGE = 25;
  private static final String PROP_LEGACY_FALLBACK = "jfzr.ledger.legacyFallback";

  private L066_DyePointReplayFuzzTest() {}

  public static void main(String[] args) throws Exception {
    String previousFallback = System.getProperty(PROP_LEGACY_FALLBACK);
    try {
      System.clearProperty(PROP_LEGACY_FALLBACK);
      testShortWindowReplayAndPostWindowPurchase();
      testCrossProductAndCrossCharacterIsolation();
      testDualLedgerBalanceAndRequestKeyParity();
      testLegacyFallbackSkipsLedgersButDebitsBusiness();
      testMultithreadedConcurrentDoubleClick();
      System.out.println("L066_DyePointReplayFuzzTest PASS (all 5 suites verified)");
    } finally {
      restoreProperty(PROP_LEGACY_FALLBACK, previousFallback);
    }
  }

  private static void testShortWindowReplayAndPostWindowPurchase() throws Exception {
    Path dir = Files.createTempDirectory("l066-dye-replay-");
    try (Database db = openInitializedDb(dir, 1000)) {
      AtomicLong clock = new AtomicLong(10_000L);
      L066_DyePointReplayGuard guard =
          new L066_DyePointReplayGuard(CashPointJournal.DEFAULT_REPLAY_WINDOW_MS, clock::get);

      PurchaseResult first = guard.purchase(db, ACCOUNT_ID, CHAR_A, PRODUCT_SMALL);
      require(first.success(), "first dye purchase must succeed");
      require(L066_DyePointReplayGuard.CODE_OK.equals(first.code()), "first code must be OK");
      require(first.unifiedLedgerWritten(), "first purchase must write unified ledger");
      require(first.requestKey() != null && !first.requestKey().isBlank(), "requestKey must be non-empty");
      require(first.purchase().cash() == 920, "cash after first purchase must be 920");
      require(first.purchase().after() == 10, "dye points after first purchase must be 10");

      // Replay within 3000ms window (at +500ms and +2999ms)
      clock.set(10_500L);
      PurchaseResult replay1 = guard.purchase(db, ACCOUNT_ID, CHAR_A, PRODUCT_SMALL);
      require(!replay1.success(), "replay at +500ms must be rejected");
      require(L066_DyePointReplayGuard.CODE_DUPLICATE.equals(replay1.code()), "replay code must be DUPLICATE");
      require(!replay1.unifiedLedgerWritten(), "replay must not write unified ledger");
      require(first.requestKey().equals(replay1.requestKey()), "replay must share same requestKey");
      require(replay1.purchase().cash() == 920, "replay snapshot cash must remain 920");
      require(replay1.purchase().after() == 10, "replay snapshot dye points must remain 10");

      clock.set(12_999L);
      PurchaseResult replay2 = guard.purchase(db, ACCOUNT_ID, CHAR_A, PRODUCT_SMALL);
      require(!replay2.success(), "replay at +2999ms must still be rejected");
      require(L066_DyePointReplayGuard.CODE_DUPLICATE.equals(replay2.code()), "replay2 code must be DUPLICATE");

      // Verify DB state only reflects 1 purchase
      try (Connection conn = db.open()) {
        require(scalar(conn, "SELECT cash_point FROM account WHERE id=?", ACCOUNT_ID) == 920L, "db cash=920");
        require(scalar(conn, "SELECT points FROM account_dye_point WHERE account_id=?", ACCOUNT_ID) == 10L, "db dye=10");
        require(scalar(conn, "SELECT count(*) FROM dye_point_purchase WHERE account_id=?", ACCOUNT_ID) == 1L, "1 receipt");
        require(scalar(conn, "SELECT count(*) FROM economy_cash_ledger_tx") == 1L, "1 cash ledger tx");
        require(scalar(conn, "SELECT count(*) FROM economy_ledger_tx") == 1L, "1 unified ledger tx");
      }

      // Advance past 3000ms window -> same product can be purchased again
      clock.set(13_000L);
      PurchaseResult afterWindow = guard.purchase(db, ACCOUNT_ID, CHAR_A, PRODUCT_SMALL);
      require(afterWindow.success(), "purchase after 3000ms window must succeed");
      require(afterWindow.unifiedLedgerWritten(), "post-window purchase must write unified ledger");
      require(!first.requestKey().equals(afterWindow.requestKey()), "post-window requestKey must differ");
      require(afterWindow.purchase().cash() == 840, "cash after second purchase must be 840");
      require(afterWindow.purchase().after() == 20, "dye points after second purchase must be 20");

      try (Connection conn = db.open()) {
        require(scalar(conn, "SELECT cash_point FROM account WHERE id=?", ACCOUNT_ID) == 840L, "db cash=840");
        require(scalar(conn, "SELECT points FROM account_dye_point WHERE account_id=?", ACCOUNT_ID) == 20L, "db dye=20");
        require(scalar(conn, "SELECT count(*) FROM dye_point_purchase WHERE account_id=?", ACCOUNT_ID) == 2L, "2 receipts");
        require(scalar(conn, "SELECT count(*) FROM economy_cash_ledger_tx") == 2L, "2 cash ledger tx");
        require(scalar(conn, "SELECT count(*) FROM economy_ledger_tx") == 2L, "2 unified ledger tx");
      }
      System.out.println("[PASS] testShortWindowReplayAndPostWindowPurchase");
    } finally {
      deleteTree(dir);
    }
  }

  private static void testCrossProductAndCrossCharacterIsolation() throws Exception {
    Path dir = Files.createTempDirectory("l066-dye-isolation-");
    try (Database db = openInitializedDb(dir, 1000)) {
      AtomicLong clock = new AtomicLong(20_000L);
      L066_DyePointReplayGuard guard =
          new L066_DyePointReplayGuard(CashPointJournal.DEFAULT_REPLAY_WINDOW_MS, clock::get);

      PurchaseResult r1 = guard.purchase(db, ACCOUNT_ID, CHAR_A, PRODUCT_SMALL);
      require(r1.success() && r1.purchase().cash() == 920 && r1.purchase().after() == 10, "charA productSmall ok");

      // Same window, same character, DIFFERENT product -> must succeed
      clock.set(20_200L);
      PurchaseResult r2 = guard.purchase(db, ACCOUNT_ID, CHAR_A, PRODUCT_LARGE);
      require(r2.success(), "different product in same window must not be falsely rejected");
      require(r2.purchase().cash() == 770 && r2.purchase().after() == 35, "charA productLarge balances");

      // Same window, DIFFERENT character, same product -> must succeed
      clock.set(20_400L);
      PurchaseResult r3 = guard.purchase(db, ACCOUNT_ID, CHAR_B, PRODUCT_SMALL);
      require(r3.success(), "different character in same window must not be falsely rejected");
      require(r3.purchase().cash() == 690 && r3.purchase().after() == 45, "charB productSmall balances");

      // Replay of charB productSmall within window -> must be rejected
      clock.set(20_600L);
      PurchaseResult r3Replay = guard.purchase(db, ACCOUNT_ID, CHAR_B, PRODUCT_SMALL);
      require(!r3Replay.success() && L066_DyePointReplayGuard.CODE_DUPLICATE.equals(r3Replay.code()),
          "charB replay must be rejected");

      try (Connection conn = db.open()) {
        require(scalar(conn, "SELECT count(*) FROM dye_point_purchase") == 3L, "3 distinct purchases recorded");
        require(scalar(conn, "SELECT count(*) FROM economy_cash_ledger_tx") == 3L, "3 cash tx");
        require(scalar(conn, "SELECT count(*) FROM economy_ledger_tx") == 3L, "3 unified tx");
      }
      System.out.println("[PASS] testCrossProductAndCrossCharacterIsolation");
    } finally {
      deleteTree(dir);
    }
  }

  private static void testDualLedgerBalanceAndRequestKeyParity() throws Exception {
    Path dir = Files.createTempDirectory("l066-dye-ledger-");
    try (Database db = openInitializedDb(dir, 500)) {
      AtomicLong clock = new AtomicLong(30_000L);
      L066_DyePointReplayGuard guard =
          new L066_DyePointReplayGuard(CashPointJournal.DEFAULT_REPLAY_WINDOW_MS, clock::get);

      PurchaseResult res = guard.purchase(db, ACCOUNT_ID, CHAR_A, PRODUCT_SMALL);
      require(res.success() && res.unifiedLedgerWritten(), "purchase must succeed and write dual ledgers");
      String expectedKey = res.requestKey();
      require(expectedKey != null && !expectedKey.isBlank(), "request_key must be non-null");

      try (Connection conn = db.open()) {
        require(scalar(conn, "PRAGMA foreign_keys") == 1L, "foreign_keys must remain ON");

        // 1. CashPointJournal: economy_cash_double_entry_journal (asset_type='CASH')
        require(scalar(conn, "SELECT count(*) FROM economy_cash_double_entry_journal") == 2L,
            "cash journal must have 1 debit/credit pair");
        require(scalar(conn, "SELECT sum(delta_amount) FROM economy_cash_double_entry_journal") == 0L,
            "cash journal double-entry sum must be 0");
        require(scalar(conn, """
            SELECT count(*) FROM economy_cash_double_entry_journal j
            JOIN economy_cash_ledger_tx t ON t.tx_id = j.tx_id
            WHERE t.request_key = ?
              AND t.reason_opcode = ?
              AND j.source_account = ?
              AND j.sink_account = 'system:dye_point'
              AND j.asset_type = 'CASH'
              AND j.side = -1
              AND j.delta_amount = -80
              AND j.balance_after = 420
            """, expectedKey, L066_DyePointReplayGuard.OPCODE_DYE_PURCHASE, "account:" + ACCOUNT_ID) == 1L,
            "cash journal debit leg must match exact contract");
        require(scalar(conn, """
            SELECT count(*) FROM economy_cash_double_entry_journal j
            JOIN economy_cash_ledger_tx t ON t.tx_id = j.tx_id
            WHERE t.request_key = ?
              AND j.sink_account = 'system:dye_point'
              AND j.asset_type = 'CASH'
              AND j.side = 1
              AND j.delta_amount = 80
              AND j.balance_after = 80
            """, expectedKey) == 1L,
            "cash journal credit leg must match exact contract");

        // 2. UnifiedGameLedgerRepository: economy_double_entry_journal (asset_type='CASH_POINT', item_uid=0)
        require(scalar(conn, "SELECT count(*) FROM economy_double_entry_journal") == 2L,
            "unified journal must have 1 debit/credit pair");
        require(scalar(conn, "SELECT sum(delta_amount) FROM economy_double_entry_journal") == 0L,
            "unified journal double-entry sum must be 0");
        require(scalar(conn, """
            SELECT count(*) FROM economy_double_entry_journal j
            JOIN economy_ledger_tx t ON t.tx_id = j.tx_id
            WHERE t.request_key = ?
              AND t.reason_opcode = ?
              AND j.source_account = ?
              AND j.sink_account = 'system:dye_point'
              AND j.asset_type = 'CASH_POINT'
              AND j.item_uid = 0
              AND j.side = -1
              AND j.delta_amount = -80
              AND j.balance_after = 420
            """, expectedKey, L066_DyePointReplayGuard.OPCODE_DYE_PURCHASE, "account:" + ACCOUNT_ID) == 1L,
            "unified journal debit leg must match exact contract");
        require(scalar(conn, """
            SELECT count(*) FROM economy_double_entry_journal j
            JOIN economy_ledger_tx t ON t.tx_id = j.tx_id
            WHERE t.request_key = ?
              AND j.sink_account = 'system:dye_point'
              AND j.asset_type = 'CASH_POINT'
              AND j.item_uid = 0
              AND j.side = 1
              AND j.delta_amount = 80
              AND j.balance_after = 80
            """, expectedKey) == 1L,
            "unified journal credit leg must match exact contract");

        // 3. Cross-ledger request_key equality and non-null verification
        String cashKey = queryString(conn, "SELECT request_key FROM economy_cash_ledger_tx LIMIT 1");
        String unifiedKey = queryString(conn, "SELECT request_key FROM economy_ledger_tx LIMIT 1");
        require(expectedKey.equals(cashKey) && expectedKey.equals(unifiedKey),
            "request_key must be identical and non-null across both ledgers");
      }
      System.out.println("[PASS] testDualLedgerBalanceAndRequestKeyParity");
    } finally {
      deleteTree(dir);
    }
  }

  private static void testLegacyFallbackSkipsLedgersButDebitsBusiness() throws Exception {
    Path dir = Files.createTempDirectory("l066-dye-legacy-");
    String prev = System.getProperty(PROP_LEGACY_FALLBACK);
    try (Database db = openInitializedDb(dir, 500)) {
      System.setProperty(PROP_LEGACY_FALLBACK, "true");
      AtomicLong clock = new AtomicLong(40_000L);
      L066_DyePointReplayGuard guard =
          new L066_DyePointReplayGuard(CashPointJournal.DEFAULT_REPLAY_WINDOW_MS, clock::get);

      PurchaseResult res = guard.purchase(db, ACCOUNT_ID, CHAR_A, PRODUCT_SMALL);
      require(res.success(), "legacy fallback purchase must succeed");
      require(!res.unifiedLedgerWritten(), "legacy fallback must skip unified ledger");
      require(res.purchase().cash() == 420 && res.purchase().after() == 10, "legacy business debit/credit exact");

      try (Connection conn = db.open()) {
        require(scalar(conn, "SELECT cash_point FROM account WHERE id=?", ACCOUNT_ID) == 420L, "db cash=420");
        require(scalar(conn, "SELECT points FROM account_dye_point WHERE account_id=?", ACCOUNT_ID) == 10L, "db dye=10");
        require(scalar(conn, "SELECT count(*) FROM dye_point_purchase") == 1L, "1 business receipt");
        require(!tableExists(conn, "economy_double_entry_journal"),
            "unified ledger table must not be created under legacyFallback=true");
        require(!tableExists(conn, "economy_cash_double_entry_journal"),
            "cash journal table must not be created under legacyFallback=true");
      }
      System.out.println("[PASS] testLegacyFallbackSkipsLedgersButDebitsBusiness");
    } finally {
      restoreProperty(PROP_LEGACY_FALLBACK, prev);
      deleteTree(dir);
    }
  }

  private static void testMultithreadedConcurrentDoubleClick() throws Exception {
    Path dir = Files.createTempDirectory("l066-dye-concurrency-");
    int threads = 8;
    int rounds = 5;
    int initialCash = PRICE_SMALL * rounds; // 400: exact cash for 5 rounds, 0 slack against double-debit
    try (Database db = openInitializedDb(dir, initialCash)) {
      AtomicLong clock = new AtomicLong(100_000L);
      L066_DyePointReplayGuard guard =
          new L066_DyePointReplayGuard(CashPointJournal.DEFAULT_REPLAY_WINDOW_MS, clock::get);

      ExecutorService pool = Executors.newFixedThreadPool(threads);
      try {
        for (int round = 0; round < rounds; round++) {
          clock.set(100_000L + round * 4_000L);
          CountDownLatch ready = new CountDownLatch(threads);
          CountDownLatch go = new CountDownLatch(1);
          List<Future<PurchaseResult>> futures = new ArrayList<>(threads);
          for (int t = 0; t < threads; t++) {
            futures.add(
                pool.submit(
                    () -> {
                      ready.countDown();
                      go.await(5, TimeUnit.SECONDS);
                      return guard.purchase(db, ACCOUNT_ID, CHAR_A, PRODUCT_SMALL);
                    }));
          }
          require(ready.await(5, TimeUnit.SECONDS), "all worker threads ready");
          go.countDown();

          int okCount = 0;
          int rejectedCount = 0;
          boolean hasRemainingCashAfterWin = round < rounds - 1;
          for (Future<PurchaseResult> future : futures) {
            PurchaseResult result = future.get(15, TimeUnit.SECONDS);
            if (result.success()) {
              okCount++;
              require(result.unifiedLedgerWritten(), "winning thread must write unified ledger");
            } else {
              if (hasRemainingCashAfterWin) {
                require(L066_DyePointReplayGuard.CODE_DUPLICATE.equals(result.code()),
                    "losing thread with remaining cash must get DUPLICATE, got: " + result.code());
              } else {
                require(
                    L066_DyePointReplayGuard.CODE_DUPLICATE.equals(result.code())
                        || L066_DyePointReplayGuard.CODE_REJECTED.equals(result.code()),
                    "losing thread on zero-balance round must get DUPLICATE or REJECTED, got: "
                        + result.code());
              }
              rejectedCount++;
            }
          }
          require(okCount == 1, "round " + round + " must have exactly 1 winner, got " + okCount);
          require(rejectedCount == threads - 1, "round " + round + " must reject all other threads");
        }
      } finally {
        pool.shutdownNow();
        pool.awaitTermination(5, TimeUnit.SECONDS);
      }

      try (Connection conn = db.open()) {
        long finalCash = scalar(conn, "SELECT cash_point FROM account WHERE id=?", ACCOUNT_ID);
        long finalDye = scalar(conn, "SELECT points FROM account_dye_point WHERE account_id=?", ACCOUNT_ID);
        require(finalCash == 0L, "final cash must be exactly 0 (no double debit, no negative), got " + finalCash);
        require(finalDye == (long) POINTS_SMALL * rounds, "final dye points must match rounds * 10");
        require(scalar(conn, "SELECT count(*) FROM dye_point_purchase") == rounds, "receipt count must equal rounds");
        require(scalar(conn, "SELECT count(*) FROM economy_cash_ledger_tx") == rounds, "cash tx count must equal rounds");
        require(scalar(conn, "SELECT count(*) FROM economy_ledger_tx") == rounds, "unified tx count must equal rounds");
        require(scalar(conn, "SELECT sum(delta_amount) FROM economy_cash_double_entry_journal") == 0L, "cash ledger balanced");
        require(scalar(conn, "SELECT sum(delta_amount) FROM economy_double_entry_journal") == 0L, "unified ledger balanced");
      }
      System.out.println("[PASS] testMultithreadedConcurrentDoubleClick");
    } finally {
      deleteTree(dir);
    }
  }

  private static Database openInitializedDb(Path dir, int initialCash) throws Exception {
    Path dbPath = dir.resolve("l066_dye_test.db");
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      require(scalar(conn, "PRAGMA foreign_keys") == 1L, "PRAGMA foreign_keys must be ON");
      st.execute("""
          CREATE TABLE IF NOT EXISTS account (
            id INTEGER PRIMARY KEY,
            login TEXT NOT NULL,
            password_hash TEXT NOT NULL,
            cash_point INTEGER NOT NULL DEFAULT 0,
            bound_cash_point INTEGER NOT NULL DEFAULT 0
          )""");
      st.execute("""
          CREATE TABLE IF NOT EXISTS game_character (
            id INTEGER PRIMARY KEY,
            account_id INTEGER NOT NULL,
            slot_index INTEGER NOT NULL,
            name TEXT NOT NULL,
            class_id INTEGER NOT NULL,
            level INTEGER NOT NULL DEFAULT 1,
            gold INTEGER NOT NULL DEFAULT 0,
            dia INTEGER NOT NULL DEFAULT 0,
            delete_at TEXT
          )""");
      st.execute("""
          CREATE TABLE IF NOT EXISTS direct_purchase_product (
            oid_product INTEGER PRIMARY KEY,
            price INTEGER NOT NULL,
            discount_price INTEGER NOT NULL DEFAULT 0,
            product_type INTEGER NOT NULL DEFAULT 7,
            enabled INTEGER NOT NULL DEFAULT 1,
            is_cash_usable INTEGER NOT NULL DEFAULT 1
          )""");
      st.execute("""
          CREATE TABLE IF NOT EXISTS dye_point_product (
            oid_product INTEGER PRIMARY KEY,
            points INTEGER NOT NULL
          )""");
      st.execute("""
          CREATE TABLE IF NOT EXISTS account_dye_point (
            account_id INTEGER PRIMARY KEY,
            points INTEGER NOT NULL
          )""");
      st.execute("""
          CREATE TABLE IF NOT EXISTS dye_point_purchase (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            account_id INTEGER NOT NULL,
            oid_product INTEGER NOT NULL,
            cash_cost INTEGER NOT NULL,
            points_added INTEGER NOT NULL,
            old_points INTEGER NOT NULL,
            new_points INTEGER NOT NULL
          )""");
      st.execute(
          "INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES ("
              + ACCOUNT_ID + ", 'l066_dye_tester', 'h', " + initialCash + ", 0)");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) VALUES ("
              + CHAR_A + ", " + ACCOUNT_ID + ", 0, 'DyeCharA', 1, 60), ("
              + CHAR_B + ", " + ACCOUNT_ID + ", 1, 'DyeCharB', 2, 60)");
      st.execute(
          "INSERT INTO direct_purchase_product(oid_product,price,discount_price,product_type,enabled,is_cash_usable) VALUES ("
              + PRODUCT_SMALL + ", " + PRICE_SMALL + ", 0, 7, 1, 1), ("
              + PRODUCT_LARGE + ", " + PRICE_LARGE + ", 0, 7, 1, 1)");
      st.execute(
          "INSERT INTO dye_point_product(oid_product,points) VALUES ("
              + PRODUCT_SMALL + ", " + POINTS_SMALL + "), ("
              + PRODUCT_LARGE + ", " + POINTS_LARGE + ")");
    }
    return db;
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    return scalar(conn, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name=?", tableName) == 1L;
  }

  private static long scalar(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        stmt.setObject(i + 1, args[i]);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        require(rows.next(), "expected scalar row for: " + sql);
        return rows.getLong(1);
      }
    }
  }

  private static String queryString(Connection conn, String sql) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql); ResultSet rows = stmt.executeQuery()) {
      require(rows.next(), "expected string row for: " + sql);
      return rows.getString(1);
    }
  }

  private static void restoreProperty(String key, String previousValue) {
    if (previousValue == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previousValue);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L066_DyePointReplayFuzzTest assertion failed: " + message);
    }
  }

  private static void deleteTree(Path dir) throws IOException {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (IOException ignored) {
          // Best-effort temp directory cleanup
        }
      });
    }
  }
}
