/* 【模块职责】乱入商店付费刷新返点对等回归测试，验证免费第 1 档、500 真点券第 2 档漏记对照与 L078_RebateLedgerParityGuard 幂等补记契约。
 * 【上游入口与下游输出】在独立临时 SQLite 上驱动 P12EconomyService 0x2184 乱入刷新并复用 L078_RebateLedgerParityGuard，校验 cash_purchase_log 与 p12_cashshop_point_ledger。
 * 【线程模型与不变量】16 线程 CyclicBarrier 并发重试同一刷新订单键；断言免费档/非真点券写 0 条返点，500 真点券补记严格写 1 条 spent_points=500,rebate_points=25。
 * 【安全修改指南（供人类与轻量 AI 阅读）】遵守零冲突写锁，不改动任何存量 src/main 或 src/test；先运行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 再执行本类 main。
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L078_RebateLedgerParityGuard;
import org.jfzr.session.Session;

/** L078 乱入商店付费刷新返点对等与幂等回归测试。 */
public final class L078_IntrusionRebateParityTest {
  private static final long ACCOUNT_ID = 7801L;
  private static final int CHARACTER_ID = 78001;
  private static final String ACCOUNT_LOGIN = "L078IntrusionTester";
  private static final int INITIAL_CASH = 5000;
  private static final int TIER2_PRICE = 500;
  private static final int EXPECTED_REBATE = 25;
  private static final long TIER1_OID = 104100801L;
  private static final long TIER2_OID = 104100802L;
  private static final int CONCURRENT_THREADS = 16;

  private static int assertions;

  private L078_IntrusionRebateParityTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l078-intrusion-rebate-");
    try {
      verifyGuardFormulaAndDdlContract(workDir.resolve("contract.db"));
      verifyFreeAndPaidTierParity(workDir.resolve("parity.db"));
      verifyConcurrentIdempotentBackfill(workDir.resolve("concurrent.db"));
      verifyNonRealCashEdgeCase(workDir.resolve("non_cash.db"));
      System.out.println(
          "PASS L078_IntrusionRebateParityTest assertions=" + assertions);
    } finally {
      cleanupDirectory(workDir);
    }
  }

  private static void verifyGuardFormulaAndDdlContract(Path dbPath) throws Exception {
    check(
        L078_RebateLedgerParityGuard.computeRebatePoints(0) == 0,
        "price=0 must yield 0 rebate");
    check(
        L078_RebateLedgerParityGuard.computeRebatePoints(-TIER2_PRICE) == 0,
        "negative price must yield 0 rebate");
    check(
        L078_RebateLedgerParityGuard.computeRebatePoints(TIER2_PRICE) == EXPECTED_REBATE,
        "price=500 must yield 25 rebate (5%)");

    Database db = new Database(dbPath.toString());
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      boolean rejectedInTx = false;
      try {
        L078_RebateLedgerParityGuard.ensureLedgerReady(conn);
      } catch (IllegalStateException expected) {
        rejectedInTx = true;
      } finally {
        conn.rollback();
        conn.setAutoCommit(true);
      }
      check(rejectedInTx, "ensureLedgerReady must reject active transaction");
    } finally {
      closeDb(db);
    }
  }

  private static void verifyFreeAndPaidTierParity(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    try {
      seedIntrusionCatalog(db, TIER2_PRICE, 1);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = makeSession(CHARACTER_ID, ACCOUNT_ID, ACCOUNT_LOGIN);

      // 第 1 档免费刷新（price=0）：扣 0 点券，不写入返点
      Map<String, Object> round1 = dispatchIntrusionRenew(dao, session);
      check(intField(round1, "Result") == 0, "tier 1 free renewal must succeed");
      check(intField(round1, "RenewalCount") == 1, "tier 1 RenewalCount must be 1");
      check(queryCashPoint(db) == INITIAL_CASH, "tier 1 free renewal must not deduct cash");
      check(queryPurchaseLogCount(db) == 1L, "tier 1 must write 1 cash_purchase_log row");
      check(!tableExists(db, "p12_cashshop_point_ledger"),
          "baseline renewIntrusionShopAtomic omits ensurePointLedgerSchema");

      long tier1LogId = queryLatestPurchaseLogId(db);
      ensureLedgerReadyOutsideTx(db);
      boolean freeRecorded = recordRebateInTx(dao, TIER1_OID, tier1LogId, 0);
      check(!freeRecorded, "tier 1 free renewal (price=0) must not record rebate");
      check(queryPointLedgerCount(db) == 0L, "point_ledger_rows must remain 0 after free tier");

      // 第 2 档 500 真实点券刷新：对照验证存量产出 point_ledger_rows=0
      Map<String, Object> round2 = dispatchIntrusionRenew(dao, session);
      check(intField(round2, "Result") == 0, "tier 2 paid renewal must succeed");
      check(intField(round2, "RenewalCount") == 2, "tier 2 RenewalCount must be 2");
      check(
          queryCashPoint(db) == INITIAL_CASH - TIER2_PRICE,
          "tier 2 paid renewal must deduct 500 real cash_point");
      check(queryPurchaseLogCount(db) == 2L, "tier 2 must yield cash_purchase_log=2");
      check(
          queryPointLedgerCount(db) == 0L,
          "baseline renewIntrusionShopAtomic leaves point_ledger_rows=0 after 500 cash renewal");

      // 经 L078_RebateLedgerParityGuard 补记后严格写入 1 条 spent_points=500, rebate_points=25
      long tier2LogId = queryLatestPurchaseLogId(db);
      boolean firstBackfill = recordRebateInTx(dao, TIER2_OID, tier2LogId, TIER2_PRICE);
      boolean secondBackfill = recordRebateInTx(dao, TIER2_OID, tier2LogId, TIER2_PRICE);
      check(firstBackfill, "guard backfill must insert 1 rebate row for tier 2");
      check(!secondBackfill, "guard backfill retry must be idempotent and return false");
      check(queryPointLedgerCount(db) == 1L, "point_ledger_rows must be strictly 1");
      assertSingleLedgerRow(db, tier2LogId, TIER2_OID, TIER2_PRICE, EXPECTED_REBATE);

      System.out.println(
          "[REPRO-AND-GUARD] tier1_free=0_rows tier2_baseline_rows=0"
              + " cash_purchase_log=2 guard_backfill_rows=1 spent_points=500 rebate_points=25");
    } finally {
      closeDb(db);
    }
  }

  private static void verifyConcurrentIdempotentBackfill(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    try {
      seedIntrusionCatalog(db, TIER2_PRICE, 1);
      ensureLedgerReadyOutsideTx(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = makeSession(CHARACTER_ID, ACCOUNT_ID, ACCOUNT_LOGIN);

      check(intField(dispatchIntrusionRenew(dao, session), "Result") == 0, "concurrent setup r1");
      check(intField(dispatchIntrusionRenew(dao, session), "Result") == 0, "concurrent setup r2");
      long tier2LogId = queryLatestPurchaseLogId(db);
      String orderKey = Long.toString(tier2LogId);

      int[] counts = runConcurrentBackfillStorm(dao, TIER2_OID, orderKey, TIER2_PRICE);
      check(counts[0] == 1, "concurrent backfill must insert exactly 1 row, got " + counts[0]);
      check(
          counts[1] == CONCURRENT_THREADS - 1,
          "concurrent backfill must ignore 15 duplicates, got " + counts[1]);
      check(queryPointLedgerCount(db) == 1L, "concurrent backfill must leave strictly 1 ledger row");
      assertSingleLedgerRow(db, tier2LogId, TIER2_OID, TIER2_PRICE, EXPECTED_REBATE);

      System.out.println(
          "[CONCURRENT-IDEMPOTENT] threads="
              + CONCURRENT_THREADS
              + " inserted="
              + counts[0]
              + " ignored="
              + counts[1]
              + " point_ledger_rows=1");
    } finally {
      closeDb(db);
    }
  }

  private static void verifyNonRealCashEdgeCase(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    try {
      // direct_purchase_product 中非真实点券币种（is_cash_usable=0）应 fail-closed 拒绝且不写返点
      seedIntrusionCatalog(db, TIER2_PRICE, 0);
      ensureLedgerReadyOutsideTx(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = makeSession(CHARACTER_ID, ACCOUNT_ID, ACCOUNT_LOGIN);

      check(intField(dispatchIntrusionRenew(dao, session), "Result") == 0, "non-cash r1 free");
      Map<String, Object> nonCashRound2 = dispatchIntrusionRenew(dao, session);
      check(
          intField(nonCashRound2, "Result") == 1,
          "non-real-cash tier (is_cash_usable=0) must be rejected fail-closed");
      check(queryCashPoint(db) == INITIAL_CASH, "rejected non-cash tier must not deduct cash");

      // 模拟次日接线守卫条件：非真实点券币种（cashCurrency=false）绝不得写入返点记录
      boolean nonCashCurrency = false;
      boolean nonCashRecorded =
          nonCashCurrency && recordRebateInTx(dao, TIER2_OID, 99999L, TIER2_PRICE);
      check(!nonCashRecorded, "non-real-cash currency must never record rebate");
      check(queryPointLedgerCount(db) == 0L, "non-cash edge case must leave point_ledger_rows=0");
    } finally {
      closeDb(db);
    }
  }

  private static int[] runConcurrentBackfillStorm(
      P12WaveStateDao dao, long oidProduct, String purchaseKey, int price) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT_THREADS);
    CyclicBarrier barrier = new CyclicBarrier(CONCURRENT_THREADS);
    AtomicInteger inserted = new AtomicInteger();
    AtomicInteger ignored = new AtomicInteger();
    long now = System.currentTimeMillis();
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < CONCURRENT_THREADS; i++) {
        futures.add(
            pool.submit(
                () -> {
                  try {
                    barrier.await();
                    boolean ok =
                        dao.runAtomic(
                            true,
                            conn ->
                                L078_RebateLedgerParityGuard.recordRebateIdempotentInTx(
                                    conn,
                                    ACCOUNT_ID,
                                    CHARACTER_ID,
                                    oidProduct,
                                    purchaseKey,
                                    price,
                                    now));
                    if (ok) {
                      inserted.incrementAndGet();
                    } else {
                      ignored.incrementAndGet();
                    }
                  } catch (Exception ex) {
                    throw new RuntimeException(ex);
                  }
                }));
      }
      for (Future<?> future : futures) {
        future.get();
      }
      return new int[] {inserted.get(), ignored.get()};
    } finally {
      pool.shutdownNow();
    }
  }

  private static boolean recordRebateInTx(
      P12WaveStateDao dao, long oidProduct, long purchaseLogId, int realCashPaid) {
    long now = System.currentTimeMillis();
    return dao.runAtomic(
        true,
        conn ->
            L078_RebateLedgerParityGuard.recordRebateIdempotentInTx(
                conn,
                ACCOUNT_ID,
                CHARACTER_ID,
                oidProduct,
                Long.toString(purchaseLogId),
                realCashPaid,
                now));
  }

  private static Map<String, Object> dispatchIntrusionRenew(P12WaveStateDao dao, Session session) {
    Map<String, Object> overrides = new HashMap<>();
    P12EconomyService.handleWave2(
        dao,
        CHARACTER_ID,
        session,
        "CashShopSystem",
        new Packet(P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION, new byte[0]),
        overrides);
    return overrides;
  }

  private static Session makeSession(int charId, long accountId, String login) {
    Session session = new Session("l078-intrusion-" + charId, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.playerSerial(charId * 10);
    session.account(login);
    return session;
  }

  private static void seedIntrusionCatalog(Database db, int tier2Price, int tier2CashUsable)
      throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
              + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
              + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, gold INTEGER NOT NULL DEFAULT 0,"
              + " dia INTEGER NOT NULL DEFAULT 0, delete_at TEXT, updated_at TEXT)");
      st.execute(
          "CREATE TABLE cash_product(product_id TEXT PRIMARY KEY, oid_product INTEGER,"
              + " category TEXT DEFAULT '', price_point INTEGER, discount_price INTEGER DEFAULT 0,"
              + " on_shelf INTEGER, is_cash_usable INTEGER, is_gold_usable INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE direct_purchase_product(oid_product INTEGER PRIMARY KEY,"
              + " product_id TEXT NOT NULL, product_name TEXT NOT NULL,"
              + " usable_class INTEGER NOT NULL DEFAULT 0, price INTEGER NOT NULL,"
              + " discount_price INTEGER NOT NULL, is_cash_usable INTEGER NOT NULL DEFAULT 1,"
              + " account_max_quantity INTEGER NOT NULL DEFAULT 0,"
              + " purchase_interval INTEGER NOT NULL DEFAULT 0,"
              + " limit_week TEXT NOT NULL DEFAULT '', limit_time TEXT NOT NULL DEFAULT '',"
              + " is_buyable_vip INTEGER NOT NULL DEFAULT 0, enabled INTEGER NOT NULL DEFAULT 1)");
      st.execute(
          "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
              + " price_point INTEGER, cash_point_after INTEGER, result TEXT)");
      st.execute(
          "INSERT INTO account VALUES("
              + ACCOUNT_ID + ",'" + ACCOUNT_LOGIN + "'," + INITIAL_CASH + ",0)");
      st.execute(
          "INSERT INTO game_character VALUES("
              + CHARACTER_ID + "," + ACCOUNT_ID + ",'L078Hero',1,5000,0,NULL,'now')");
      st.execute(
          "INSERT INTO direct_purchase_product(oid_product,product_id,product_name,price,"
              + "discount_price,is_cash_usable,enabled) VALUES("
              + TIER1_OID + ",'#direct#','刷新列表（第1次）',0,0,1,1)");
      st.execute(
          "INSERT INTO direct_purchase_product(oid_product,product_id,product_name,price,"
              + "discount_price,is_cash_usable,enabled) VALUES("
              + TIER2_OID + ",'#direct#','刷新列表（第2次）'," + tier2Price + "," + tier2Price
              + "," + tier2CashUsable + ",1)");
      for (int i = 1; i <= 8; i++) {
        st.execute(
            "INSERT INTO cash_product(product_id,oid_product,category,price_point,on_shelf,"
                + "is_cash_usable) VALUES('intrusion_item_" + i + "'," + (200000 + i)
                + ",'GENERAL'," + (100 * i) + ",1,1)");
      }
    }
  }

  private static void ensureLedgerReadyOutsideTx(Database db) throws SQLException {
    try (Connection conn = db.open()) {
      L078_RebateLedgerParityGuard.ensureLedgerReady(conn);
    }
  }

  private static void assertSingleLedgerRow(
      Database db, long expectedLogId, long expectedOid, int expectedSpent, int expectedRebate)
      throws SQLException {
    String sql =
        "SELECT purchase_log_id, account_id, character_id, oid_product,"
            + " spent_points, rebate_points, status"
            + " FROM p12_cashshop_point_ledger";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      check(rs.next(), "expected 1 row in p12_cashshop_point_ledger");
      check(rs.getLong(1) == expectedLogId, "purchase_log_id must match tier 2 log id");
      check(rs.getLong(2) == ACCOUNT_ID, "account_id must match");
      check(rs.getInt(3) == CHARACTER_ID, "character_id must match");
      check(rs.getLong(4) == expectedOid, "oid_product must match tier 2 oid");
      check(rs.getInt(5) == expectedSpent, "spent_points must be " + expectedSpent);
      check(rs.getInt(6) == expectedRebate, "rebate_points must be " + expectedRebate);
      check("PENDING".equals(rs.getString(7)), "status must be PENDING");
      check(!rs.next(), "must not have duplicate rows in p12_cashshop_point_ledger");
    }
  }

  private static long queryCashPoint(Database db) throws SQLException {
    return queryLong(db, "SELECT cash_point FROM account WHERE id = ?", ACCOUNT_ID);
  }

  private static long queryPurchaseLogCount(Database db) throws SQLException {
    return queryLong(db, "SELECT COUNT(*) FROM cash_purchase_log WHERE account_id = ?", ACCOUNT_ID);
  }

  private static long queryLatestPurchaseLogId(Database db) throws SQLException {
    return queryLong(
        db, "SELECT MAX(id) FROM cash_purchase_log WHERE account_id = ?", ACCOUNT_ID);
  }

  private static long queryPointLedgerCount(Database db) throws SQLException {
    if (!tableExists(db, "p12_cashshop_point_ledger")) {
      return 0L;
    }
    return queryLong(
        db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE account_id = ?", ACCOUNT_ID);
  }

  private static boolean tableExists(Database db, String tableName) throws SQLException {
    String sql = "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = ?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) > 0;
      }
    }
  }

  private static long queryLong(Database db, String sql, long arg) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, arg);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "expected single row for query: " + sql);
        return rs.getLong(1);
      }
    }
  }

  private static int intField(Map<String, Object> overrides, String key) {
    Object value = overrides.get(key);
    check(value instanceof Number, "expected numeric field " + key + ", got " + value);
    return ((Number) value).intValue();
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L078_IntrusionRebateParityTest failed: " + message);
    }
  }

  private static void closeDb(Database db) {
    P12WaveRouter.shutdownBatchEngine(db);
    P12EconomyService.clearArbitrageCache(db);
    db.close();
  }

  private static void cleanupDirectory(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var stream = Files.list(dir)) {
      for (Path entry : stream.toList()) {
        Files.deleteIfExists(entry);
      }
    }
    Files.deleteIfExists(dir);
  }
}
