// 【模块职责】验证 L078_RebateLedgerParityGuard 返点公式、禁事务内 DDL 与单机/非单机/会员三通道 32 线程齐射一致性。
// 【上游入口与下游输出】在隔离临时 SQLite 上运行 FeatureService、P12EconomyService 与 L078_RebateLedgerParityGuard。
// 【线程模型与不变量】32 线程齐射下单与领返点；验证 ok=1, fail=31, rebateRows=1, claimOk=1, claimFail=31 及绑券不产返点。
// 【安全修改指南】编译 server.jar 后以 java -ea CashExchangePointRaceTest 运行，不改存量业务代码。

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeatureService;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.redteam.guards.L078_RebateLedgerParityGuard;

public final class CashExchangePointRaceTest {
  private static final int THREADS = 32;
  private static int assertions;

  private CashExchangePointRaceTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l078-rebate-race-");
    verifyFormulaAndDdlGuard(dir);
    verifyGuardIdempotent32ThreadRace(dir);
    verifyProbe2BaselineUnwired(dir);
    verifySoloChannel32ThreadRace(dir);
    verifyNonSoloChannel32ThreadRace(dir);
    verifyMembershipChannel32ThreadRace(dir);
    System.out.println(
        "CashExchangePointRaceTest PASSED (" + assertions + " assertions)");
  }

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("CashExchangePointRaceTest failed: " + label);
    }
  }

  private static void verifyFormulaAndDdlGuard(Path dir) throws Exception {
    check(L078_RebateLedgerParityGuard.computeRebatePoints(0) == 0, "0 cash -> 0 rebate");
    check(L078_RebateLedgerParityGuard.computeRebatePoints(-500) == 0, "negative cash -> 0 rebate");
    check(L078_RebateLedgerParityGuard.computeRebatePoints(19) == 0, "19 cash -> floor 0 rebate");
    check(L078_RebateLedgerParityGuard.computeRebatePoints(20) == 1, "20 cash -> 1 rebate");
    check(L078_RebateLedgerParityGuard.computeRebatePoints(999) == 49, "999 cash -> floor 49");
    check(L078_RebateLedgerParityGuard.computeRebatePoints(1000) == 50, "1000 cash -> 50 rebate");
    check(
        L078_RebateLedgerParityGuard.computeRebatePoints(Integer.MAX_VALUE) == 107_374_182,
        "MAX_VALUE cash computes without int overflow");

    Path dbPath = dir.resolve("ddl-guard.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
        Connection conn = db.open()) {
      conn.setAutoCommit(false);
      boolean rejectedInTx = false;
      try {
        L078_RebateLedgerParityGuard.ensureLedgerReady(conn);
      } catch (IllegalStateException expected) {
        rejectedInTx = true;
      }
      conn.rollback();
      conn.setAutoCommit(true);
      check(rejectedInTx, "ensureLedgerReady forbids DDL inside active transaction");

      L078_RebateLedgerParityGuard.ensureLedgerReady(conn);
      L078_RebateLedgerParityGuard.ensureLedgerReady(conn);
      check(tableExists(db, "p12_cashshop_point_ledger"), "ensureLedgerReady creates ledger table");
      check(
          tableExists(db, "p12_cashshop_point_history"),
          "ensureLedgerReady creates history table");

      conn.setAutoCommit(false);
      boolean boundOnly =
          L078_RebateLedgerParityGuard.recordRebateIdempotentInTx(
              conn, 10L, "bound-only-1", 0, System.currentTimeMillis());
      conn.commit();
      conn.setAutoCommit(true);
      check(!boundOnly, "bound-cash-only purchase (realCashPaid=0) yields false");
      check(
          queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE account_id=10") == 0L,
          "bound-cash-only purchase inserts 0 ledger rows");
    }
  }

  private static void verifyGuardIdempotent32ThreadRace(Path dir) throws Exception {
    Path dbPath = dir.resolve("idempotent-race.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      try (Connection init = db.open()) {
        L078_RebateLedgerParityGuard.ensureLedgerReady(init);
      }
      long now = System.currentTimeMillis();
      int[] numeric = runIdempotentInsertRace(db, 101L, "778899", 1000, now);
      check(numeric[0] == 1 && numeric[1] == 31, "numeric purchaseId race: inserted=1, ignored=31");
      check(
          queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE account_id=101")
              == 1L,
          "numeric purchaseId race creates exactly 1 row");

      int[] symbolic = runIdempotentInsertRace(db, 102L, "order-non-solo-001", 2000, now);
      check(
          symbolic[0] == 1 && symbolic[1] == 31,
          "symbolic purchaseId race: inserted=1, ignored=31");
      check(
          queryLong(db, "SELECT rebate_points FROM p12_cashshop_point_ledger WHERE account_id=102")
              == 100L,
          "symbolic purchaseId race records exact 5% rebate=100");
    }
  }

  private static void verifyProbe2BaselineUnwired(Path dir) throws Exception {
    Path dbPath = dir.resolve("probe2-baseline.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedShopSchema(db);
      FeatureService service = new FeatureService(new FeatureDb(db));
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));

      FeatureService.Result bought = service.purchase(1L, 101L, "non_solo_item_1000");
      check(bought.ok() && bought.cashAfter() == 0, "baseline non-solo purchase debits 1000 cash");
      check(
          queryLong(db, "SELECT COUNT(*) FROM cash_purchase_log WHERE account_id=1") == 1L,
          "baseline non-solo purchase writes cash_purchase_log");
      check(
          !tableExists(db, "p12_cashshop_point_ledger"),
          "Probe 2 baseline: unwired non-solo purchase leaves ledgerTableExists=0");

      P12EconomyService.RebateClaimResult claim =
          P12EconomyService.claimCashShopPointRebates(dao, 101);
      check(
          !claim.claimed() && claim.resultCode() == 1,
          "Probe 2 baseline: claim returns claimResult=1 with 0 pending rebate");
    }
  }

  private static void verifySoloChannel32ThreadRace(Path dir) throws Exception {
    Path dbPath = dir.resolve("solo-channel.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedShopSchema(db);
      FeatureDb featureDb = new FeatureDb(db);
      FeatureService service = new FeatureService(featureDb);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));

      int[] buy = runConcurrent32(() -> service.purchase(1L, 101L, "solo_item_1000").ok());
      check(buy[0] == 1 && buy[1] == 31, "solo 32-thread barrage: ok=1, fail=31");
      check(
          queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE account_id=1") == 1L,
          "solo channel writes exactly 1 rebate row");
      check(
          queryLong(db, "SELECT rebate_points FROM p12_cashshop_point_ledger WHERE account_id=1")
              == 50L,
          "solo channel rebate_points == 50 (5% of 1000 real cash)");

      int[] claim =
          runConcurrent32(() -> P12EconomyService.claimCashShopPointRebates(dao, 101).claimed());
      check(claim[0] == 1 && claim[1] == 31, "solo 32-thread claim: claimOk=1, claimFail=31");
      check(
          queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 50L,
          "solo channel final cash_point == 50");

      // Bound-cash-only solo purchase must produce 0 rebate rows
      exec(db, "UPDATE account SET cash_point=0, bound_cash_point=1000 WHERE id=2");
      FeatureService.Result boundRes = service.purchase(2L, 201L, "solo_bound_item");
      check(boundRes.ok(), "solo bound-cash-only purchase succeeds");
      check(
          queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE account_id=2") == 0L,
          "solo bound-cash-only purchase creates 0 rebate rows");
    }
  }

  private static void verifyNonSoloChannel32ThreadRace(Path dir) throws Exception {
    Path dbPath = dir.resolve("non-solo-channel.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedShopSchema(db);
      try (Connection init = db.open()) {
        L078_RebateLedgerParityGuard.ensureLedgerReady(init);
      }
      FeatureService service = new FeatureService(new FeatureDb(db));
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));

      int[] buy =
          runConcurrent32(
              () -> {
                FeatureService.Result res = service.purchase(1L, 101L, "non_solo_item_1000");
                if (!res.ok()) {
                  return false;
                }
                recordGuardRebateForLatestPurchase(db, 1L, 101, 2002L, 1000);
                return true;
              });
      check(buy[0] == 1 && buy[1] == 31, "non-solo 32-thread barrage: ok=1, fail=31");
      check(
          queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE account_id=1") == 1L,
          "non-solo 32-thread barrage: rebateRows=1");
      check(
          queryLong(db, "SELECT rebate_points FROM p12_cashshop_point_ledger WHERE account_id=1")
              == 50L,
          "non-solo channel rebate_points == 50");

      int[] claim =
          runConcurrent32(() -> P12EconomyService.claimCashShopPointRebates(dao, 101).claimed());
      check(claim[0] == 1 && claim[1] == 31, "non-solo 32-thread claim: claimOk=1, claimFail=31");
      check(
          queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 50L,
          "non-solo channel final cash_point == 50");
    }
  }

  private static void verifyMembershipChannel32ThreadRace(Path dir) throws Exception {
    Path dbPath = dir.resolve("membership-channel.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedShopSchema(db);
      try (Connection init = db.open()) {
        L078_RebateLedgerParityGuard.ensureLedgerReady(init);
      }
      FeatureService service = new FeatureService(new FeatureDb(db));
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));

      int[] buy =
          runConcurrent32(
              () -> {
                FeatureService.Result res = service.purchase(1L, 101L, "vip_membership_1000");
                if (!res.ok()) {
                  return false;
                }
                recordGuardRebateForLatestPurchase(db, 1L, 101, 2003L, 1000);
                return true;
              });
      check(buy[0] == 1 && buy[1] == 31, "membership 32-thread barrage: ok=1, fail=31");
      check(
          queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE account_id=1") == 1L,
          "membership 32-thread barrage: rebateRows=1");
      check(
          queryLong(db, "SELECT rebate_points FROM p12_cashshop_point_ledger WHERE account_id=1")
              == 50L,
          "membership channel rebate_points == 50");

      int[] claim =
          runConcurrent32(() -> P12EconomyService.claimCashShopPointRebates(dao, 101).claimed());
      check(claim[0] == 1 && claim[1] == 31, "membership 32-thread claim: claimOk=1, claimFail=31");
      check(
          queryLong(db, "SELECT cash_point FROM account WHERE id=1") == 50L,
          "membership channel final cash_point == 50");
    }
  }

  private static void recordGuardRebateForLatestPurchase(
      Database db, long accountId, int characterId, long oidProduct, int realCashPaid) {
    try (Connection conn = db.open()) {
      long purchaseLogId =
          queryLongOnConn(
              conn,
              "SELECT COALESCE(MAX(id), 0) FROM cash_purchase_log WHERE account_id=?",
              accountId);
      conn.setAutoCommit(false);
      L078_RebateLedgerParityGuard.recordRebateIdempotentInTx(
          conn,
          accountId,
          characterId,
          oidProduct,
          Long.toString(purchaseLogId),
          realCashPaid,
          System.currentTimeMillis());
      conn.commit();
      conn.setAutoCommit(true);
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to record guarded rebate", ex);
    }
  }

  private static int[] runIdempotentInsertRace(
      Database db, long accountId, String purchaseId, int realCashPaid, long nowMs)
      throws Exception {
    return runConcurrent32(
        () -> insertIdempotentWithBusyRetry(db, accountId, purchaseId, realCashPaid, nowMs));
  }

  private static boolean insertIdempotentWithBusyRetry(
      Database db, long accountId, String purchaseId, int realCashPaid, long nowMs) {
    for (int attempt = 0; attempt < 40; attempt++) {
      try (Connection conn = db.open()) {
        conn.setAutoCommit(false);
        try {
          boolean inserted =
              L078_RebateLedgerParityGuard.recordRebateIdempotentInTx(
                  conn, accountId, purchaseId, realCashPaid, nowMs);
          conn.commit();
          return inserted;
        } catch (SQLException ex) {
          conn.rollback();
          if (!isBusy(ex) || attempt == 39) {
            throw ex;
          }
        }
      } catch (SQLException ex) {
        if (!isBusy(ex) || attempt == 39) {
          throw new IllegalStateException("Idempotent insert failed", ex);
        }
      }
      sleepQuietly(5L);
    }
    return false;
  }

  private static boolean isBusy(SQLException ex) {
    String msg = ex.getMessage();
    return msg != null && (msg.contains("SQLITE_BUSY") || msg.contains("database is locked"));
  }

  private static void sleepQuietly(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  @FunctionalInterface
  private interface BoolTask {
    boolean run() throws Exception;
  }

  private static int[] runConcurrent32(BoolTask task) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CountDownLatch ready = new CountDownLatch(THREADS);
    CountDownLatch start = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(THREADS);
    AtomicInteger ok = new AtomicInteger();
    AtomicInteger fail = new AtomicInteger();
    for (int i = 0; i < THREADS; i++) {
      pool.submit(
          () -> {
            ready.countDown();
            try {
              start.await(5, TimeUnit.SECONDS);
              if (task.run()) {
                ok.incrementAndGet();
              } else {
                fail.incrementAndGet();
              }
            } catch (Throwable err) {
              fail.incrementAndGet();
            } finally {
              done.countDown();
            }
          });
    }
    check(ready.await(5, TimeUnit.SECONDS), "all 32 worker threads ready");
    start.countDown();
    check(done.await(30, TimeUnit.SECONDS), "all 32 worker threads completed");
    pool.shutdownNow();
    return new int[] {ok.get(), fail.get()};
  }

  private static void seedShopSchema(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
            + " cash_point INTEGER NOT NULL DEFAULT 0, bound_cash_point INTEGER NOT NULL DEFAULT 0,"
            + " banned INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,"
            + " vip_step INTEGER NOT NULL DEFAULT 0, vip_point INTEGER NOT NULL DEFAULT 0,"
            + " membership_expire TEXT DEFAULT '', last_daily_grant TEXT DEFAULT '',"
            + " noble_ticket_expire TEXT DEFAULT '', updated_at TEXT DEFAULT '')");
    exec(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
            + " name TEXT, class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 70,"
            + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
            + " delete_at TEXT, updated_at TEXT)");
    exec(
        db,
        "CREATE TABLE character_cash_storage(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, item_id TEXT,"
            + " product_id TEXT, status TEXT NOT NULL DEFAULT 'STORED',"
            + " tab TEXT NOT NULL DEFAULT 'PURCHASE', slot_index INTEGER NOT NULL DEFAULT -1,"
            + " stack_count INTEGER NOT NULL DEFAULT 1)");
    exec(
        db,
        "CREATE TABLE cash_product(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " product_id TEXT NOT NULL UNIQUE, source TEXT NOT NULL DEFAULT 'CashOptionTable',"
            + " cash_option_id TEXT, item_row_id INTEGER NOT NULL DEFAULT 0, item_id TEXT DEFAULT '',"
            + " oid_product INTEGER NOT NULL DEFAULT 0, product_name TEXT DEFAULT '',"
            + " category TEXT NOT NULL DEFAULT 'AVATAR', sub_category TEXT NOT NULL DEFAULT '',"
            + " item_count INTEGER NOT NULL DEFAULT 1, price_point INTEGER NOT NULL DEFAULT 1,"
            + " discount_price INTEGER NOT NULL DEFAULT 0, on_shelf INTEGER NOT NULL DEFAULT 1,"
            + " purchase_limit INTEGER NOT NULL DEFAULT 0, featured INTEGER NOT NULL DEFAULT 0,"
            + " memo TEXT DEFAULT '', sort INTEGER NOT NULL DEFAULT 0,"
            + " usable_class INTEGER NOT NULL DEFAULT 0, category_id INTEGER NOT NULL DEFAULT 0,"
            + " expire_product INTEGER NOT NULL DEFAULT 0, kpoint_limit INTEGER NOT NULL DEFAULT 0,"
            + " account_max_quantity INTEGER NOT NULL DEFAULT 0,"
            + " purchase_interval INTEGER NOT NULL DEFAULT 0,"
            + " sale_period_start TEXT DEFAULT '', sale_period_end TEXT DEFAULT '',"
            + " is_refundable INTEGER NOT NULL DEFAULT 0, is_presentable INTEGER NOT NULL DEFAULT 0,"
            + " is_cash_usable INTEGER NOT NULL DEFAULT 1, is_kpoint_usable INTEGER NOT NULL DEFAULT 0,"
            + " is_mileage_usable INTEGER NOT NULL DEFAULT 0, is_gold_usable INTEGER NOT NULL DEFAULT 0,"
            + " is_relation_sort_desc INTEGER NOT NULL DEFAULT 0,"
            + " product_type INTEGER NOT NULL DEFAULT 1, product_tag INTEGER NOT NULL DEFAULT 0,"
            + " limit_product_count INTEGER NOT NULL DEFAULT 0, sold_count INTEGER NOT NULL DEFAULT 0,"
            + " order_category INTEGER NOT NULL DEFAULT 0, limit_week TEXT DEFAULT '',"
            + " limit_time TEXT DEFAULT '', is_buyable_vip INTEGER NOT NULL DEFAULT 0,"
            + " is_new INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
            + " price_point INTEGER, cash_point_after INTEGER, result TEXT)");
    exec(
        db,
        "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY, scope TEXT, code TEXT)");
    exec(
        db,
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Name_cn TEXT,"
            + " InventoryTab TEXT, IconPath TEXT, IconPathByGrade_value TEXT,"
            + " EquipInfo_EquipPart TEXT)");
    exec(
        db,
        "INSERT INTO account(id,login,cash_point,bound_cash_point,banned) VALUES"
            + "(1,'RaceBuyer',1000,0,0),(2,'BoundBuyer',0,1000,0)");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,name,class_id,level,gold,dia,delete_at,updated_at)"
            + " VALUES(101,1,'RaceBuyer',1,70,0,0,NULL,'now'),"
            + "(201,2,'BoundBuyer',1,70,0,0,NULL,'now')");
    exec(
        db,
        "INSERT INTO inventory_tab_map(tab_value,scope,code) VALUES(1,'NORMAL','CONSUME')");
    exec(
        db,
        "INSERT INTO ItemInfo(row_id,Id,Name_cn,InventoryTab,IconPath) VALUES"
            + "(9004,'item_bound','绑券道具','CONSUME','icon/bound.png')");
    exec(
        db,
        "INSERT INTO cash_product(product_id,item_row_id,item_id,oid_product,product_name,"
            + "category,item_count,price_point,on_shelf,is_cash_usable,is_kpoint_usable,memo) VALUES"
            + "('solo_item_1000',9001,'item_solo',2001,'单机道具','CONSUME',1,1000,1,1,1,''),"
            + "('solo_bound_item',9004,'item_bound',2004,'绑券道具','CONSUME',1,1000,0,1,1,''),"
            + "('non_solo_item_1000',9002,'item_nonsolo',2002,'非单机道具','CONSUME',1,1000,1,1,0,''),"
            + "('vip_membership_1000',0,'',2003,'会员直购','MEMBERSHIP',1,1000,1,1,0,'30')");
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static boolean tableExists(Database db, String tableName) throws Exception {
    return queryLong(
            db, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?", tableName)
        == 1L;
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open()) {
      return queryLongOnConn(conn, sql, args);
    }
  }

  private static long queryLongOnConn(Connection conn, String sql, Object... args)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }
}
