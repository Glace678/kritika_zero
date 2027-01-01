// 【模块职责】32 线程并发三通道对照靶场，验证非单机与会员直购漏记返点现状及 L078_RebateLedgerParityGuard 幂等补写防护。
// 【上游入口与下游输出】在隔离临时 SQLite 库中驱动 FeatureService 与 L078_RebateLedgerParityGuard，校验 p12_cashshop_point_ledger 状态。
// 【线程模型与不变量】32 线程 CyclicBarrier 齐射；断言生产现状 itemRebateRows=0/vipRebateRows=0、防护后三通道均严格写入 1 条 rebate_points=50、事务内 DDL 抛 IllegalStateException、绑券 0 返点。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅操作临时目录 SQLite，先执行 python3 server-source/build.py 再以 java -ea 运行本类。

package org.jfzr.redteam.race;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeatureService;
import org.jfzr.redteam.guards.L078_RebateLedgerParityGuard;

public final class L078_RebateParityR2Test {
  private static final int THREADS = 32;
  private static final int PRICE_POINTS = 1000;
  private static final int EXPECTED_REBATE = 50;
  private static final long FIXED_NOW_MS = 1_760_000_000_000L;

  private static final String CREATE_CASH_PRODUCT_SQL =
      "CREATE TABLE IF NOT EXISTS cash_product("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, product_id TEXT NOT NULL UNIQUE,"
          + " source TEXT NOT NULL DEFAULT 'CashOptionTable', cash_option_id TEXT,"
          + " item_row_id INTEGER NOT NULL, item_id TEXT, category TEXT NOT NULL DEFAULT 'ITEM',"
          + " sub_category TEXT NOT NULL DEFAULT '', price_point INTEGER NOT NULL DEFAULT 1,"
          + " discount_price INTEGER NOT NULL DEFAULT 0, on_shelf INTEGER NOT NULL DEFAULT 1,"
          + " purchase_limit INTEGER NOT NULL DEFAULT 0, featured INTEGER NOT NULL DEFAULT 0,"
          + " memo TEXT DEFAULT '', sort INTEGER NOT NULL DEFAULT 0,"
          + " oid_product INTEGER NOT NULL DEFAULT 0, product_name TEXT DEFAULT '',"
          + " item_count INTEGER NOT NULL DEFAULT 1, usable_class INTEGER NOT NULL DEFAULT 0,"
          + " category_id INTEGER NOT NULL DEFAULT 0, expire_product INTEGER NOT NULL DEFAULT 0,"
          + " kpoint_limit INTEGER NOT NULL DEFAULT 0, account_max_quantity INTEGER NOT NULL DEFAULT 0,"
          + " purchase_interval INTEGER NOT NULL DEFAULT 0, sale_period_start TEXT DEFAULT '',"
          + " sale_period_end TEXT DEFAULT '', is_refundable INTEGER NOT NULL DEFAULT 0,"
          + " is_presentable INTEGER NOT NULL DEFAULT 0, is_cash_usable INTEGER NOT NULL DEFAULT 1,"
          + " is_kpoint_usable INTEGER NOT NULL DEFAULT 0, is_mileage_usable INTEGER NOT NULL DEFAULT 0,"
          + " is_gold_usable INTEGER NOT NULL DEFAULT 0, is_relation_sort_desc INTEGER NOT NULL DEFAULT 0,"
          + " product_type INTEGER NOT NULL DEFAULT 0, product_tag INTEGER NOT NULL DEFAULT 0,"
          + " limit_product_count INTEGER NOT NULL DEFAULT 0, sold_count INTEGER NOT NULL DEFAULT 0,"
          + " order_category INTEGER NOT NULL DEFAULT 0, limit_week TEXT DEFAULT '',"
          + " limit_time TEXT DEFAULT '', is_buyable_vip INTEGER NOT NULL DEFAULT 0,"
          + " is_new INTEGER NOT NULL DEFAULT 0)";

  @FunctionalInterface
  private interface WorkerTask {
    void run(int workerIndex) throws Exception;
  }

  private record ChannelCase(
      String tag,
      SoloBalance balance,
      long accountId,
      long characterId,
      long oidProduct,
      String productId,
      String category,
      String memo,
      int expectedBaselineRows,
      int expectedGuardedInserted) {}

  private record RebateRow(
      long purchaseLogId,
      long accountId,
      int characterId,
      long oidProduct,
      int spentPoints,
      int rebatePoints,
      String status) {}

  private L078_RebateParityR2Test() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l078-rebate-parity-r2-");
    SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    try {
      verifyFormulaAndGuardContracts(workDir.resolve("guard_contracts.db"));
      verifyChannelParity(
          workDir.resolve("solo_normal.db"),
          new ChannelCase("CH1-SOLO", solo, 1001L, 101L, 51001L, "P_SOLO_1000", "CONSUME", "", 1, 0));
      verifyChannelParity(
          workDir.resolve("non_solo_normal.db"),
          new ChannelCase(
              "CH2-NONSOLO", SoloBalance.VANILLA, 2001L, 201L, 52001L, "P_NONSOLO_1000", "CONSUME", "", 0, 1));
      verifyChannelParity(
          workDir.resolve("membership_vip.db"),
          new ChannelCase(
              "CH3-MEMBERSHIP", solo, 3001L, 301L, 53001L, "P_VIP_30D_1000", "MEMBERSHIP", "30", 0, 1));
      System.out.println(
          "PASS L078_RebateParityR2Test (formula + tx-DDL guard + bound=0 + 3-channel 32-thread parity)");
    } finally {
      deleteRecursively(workDir);
    }
  }

  private static void verifyFormulaAndGuardContracts(Path dbPath) throws Exception {
    require(L078_RebateLedgerParityGuard.computeRebatePoints(1000) == 50, "1000 -> 50");
    require(L078_RebateLedgerParityGuard.computeRebatePoints(99) == 4, "99 -> 4");
    require(L078_RebateLedgerParityGuard.computeRebatePoints(19) == 0, "19 -> 0");
    require(L078_RebateLedgerParityGuard.computeRebatePoints(0) == 0, "0 -> 0");
    require(L078_RebateLedgerParityGuard.computeRebatePoints(-100) == 0, "-100 -> 0");

    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      assertEnsureLedgerReadyRejectsActiveTx(db);
      ensureLedgerReadyOutsideTx(db);
      assertBoundCashWritesZeroRebate(db);
    }
    System.out.println(
        "[CONTRACT] PASS: formula=floor(cash*5/100), tx-DDL threw IllegalStateException, bound(realCashPaid=0) returned false & rows=0");
  }

  private static void assertEnsureLedgerReadyRejectsActiveTx(Database db) throws SQLException {
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      boolean threw = false;
      try {
        L078_RebateLedgerParityGuard.ensureLedgerReady(conn);
      } catch (IllegalStateException expected) {
        threw = true;
      } finally {
        conn.rollback();
        conn.setAutoCommit(true);
      }
      require(threw, "ensureLedgerReady inside active tx must throw IllegalStateException");
    }
  }

  private static void assertBoundCashWritesZeroRebate(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    boolean written =
        dao.runAtomic(
            true,
            conn ->
                L078_RebateLedgerParityGuard.recordRebateIdempotentInTx(
                    conn, 7001L, 701, 70001L, "bound-only-purchase-1", 0, FIXED_NOW_MS));
    require(!written, "bound cash (realCashPaid=0) must return false");
    int rows = queryInt(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE account_id=7001");
    require(rows == 0, "bound cash (realCashPaid=0) must write 0 rebate rows, got " + rows);
  }

  private static void verifyChannelParity(Path dbPath, ChannelCase spec) throws Exception {
    try (Database db = new Database(dbPath.toString(), spec.balance())) {
      prepareShopDb(db, spec);
      FeatureService service = new FeatureService(new FeatureDb(db));

      int okCount = runPurchaseBarrage(service, spec.accountId(), spec.characterId(), spec.productId());
      int cashAfter = queryInt(db, "SELECT cash_point FROM account WHERE id=" + spec.accountId());
      int baselineRows =
          queryInt(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE account_id=" + spec.accountId());
      long purchaseLogId =
          queryLong(db, "SELECT id FROM cash_purchase_log WHERE account_id=" + spec.accountId() + " LIMIT 1");

      require(okCount == 1, spec.tag() + " expected ok=1, got " + okCount);
      require(cashAfter == 0, spec.tag() + " expected cashAfter=0, got " + cashAfter);
      require(
          baselineRows == spec.expectedBaselineRows(),
          spec.tag() + " baseline rebate rows mismatch: " + baselineRows);
      require(purchaseLogId > 0L, spec.tag() + " missing purchase_log_id");

      int inserted =
          runRebateGuardBarrage(
              db, spec.accountId(), (int) spec.characterId(), spec.oidProduct(), Long.toString(purchaseLogId));
      require(
          inserted == spec.expectedGuardedInserted(),
          spec.tag() + " guarded inserted mismatch: " + inserted);

      assertSingleRebateRow(db, spec.accountId(), (int) spec.characterId(), spec.oidProduct(), purchaseLogId);
      System.out.println(
          "[" + spec.tag() + "] PASS: ok=" + okCount + "/32 cashAfter=" + cashAfter
              + " baselineRebateRows=" + baselineRows + " guardedInserted=" + inserted
              + "/32 finalRebateRows=1 rebatePoints=50");
    }
  }

  private static int runPurchaseBarrage(
      FeatureService service, long accountId, long characterId, String productId) throws Exception {
    AtomicInteger okCount = new AtomicInteger();
    runBarrier(
        idx -> {
          if (service.purchase(accountId, characterId, productId).ok()) {
            okCount.incrementAndGet();
          }
        });
    return okCount.get();
  }

  private static int runRebateGuardBarrage(
      Database db, long accountId, int characterId, long oidProduct, String purchaseId)
      throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    AtomicInteger inserted = new AtomicInteger();
    runBarrier(
        idx -> {
          boolean ok =
              dao.runAtomic(
                  true,
                  conn ->
                      L078_RebateLedgerParityGuard.recordRebateIdempotentInTx(
                          conn,
                          accountId,
                          characterId,
                          oidProduct,
                          purchaseId,
                          PRICE_POINTS,
                          FIXED_NOW_MS));
          if (ok) {
            inserted.incrementAndGet();
          }
        });
    return inserted.get();
  }

  private static void assertSingleRebateRow(
      Database db, long accountId, int characterId, long oidProduct, long expectedLogId)
      throws SQLException {
    int count =
        queryInt(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE account_id=" + accountId);
    require(count == 1, "expected strictly 1 rebate row for account " + accountId + ", got " + count);

    RebateRow row = loadRebateRow(db, accountId);
    require(row != null, "rebate row missing for account " + accountId);
    require(row.purchaseLogId() == expectedLogId, "purchase_log_id mismatch: " + row.purchaseLogId());
    require(row.characterId() == characterId, "character_id mismatch: " + row.characterId());
    require(row.oidProduct() == oidProduct, "oid_product mismatch: " + row.oidProduct());
    require(row.spentPoints() == PRICE_POINTS, "spent_points mismatch: " + row.spentPoints());
    require(row.rebatePoints() == EXPECTED_REBATE, "rebate_points mismatch: " + row.rebatePoints());
    require("PENDING".equals(row.status()), "status expected PENDING, got " + row.status());
  }

  private static RebateRow loadRebateRow(Database db, long accountId) throws SQLException {
    String sql =
        "SELECT purchase_log_id, account_id, character_id, oid_product,"
            + " spent_points, rebate_points, status"
            + " FROM p12_cashshop_point_ledger WHERE account_id=? LIMIT 1";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new RebateRow(
            rs.getLong(1),
            rs.getLong(2),
            rs.getInt(3),
            rs.getLong(4),
            rs.getInt(5),
            rs.getInt(6),
            rs.getString(7));
      }
    }
  }

  private static void prepareShopDb(Database db, ChannelCase spec) throws SQLException {
    db.applySchema();
    installShopSchema(db);
    ensureLedgerReadyOutsideTx(db);
    seedAccountAndProduct(db, spec);
  }

  private static void ensureLedgerReadyOutsideTx(Database db) throws SQLException {
    try (Connection conn = db.open()) {
      L078_RebateLedgerParityGuard.ensureLedgerReady(conn);
      ensureColumnExists(conn, "p12_cashshop_point_ledger", "updated_at", "INTEGER NOT NULL DEFAULT 0");
    }
  }

  private static void installShopSchema(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      ensureColumnExists(conn, "account", "bound_cash_point", "INTEGER NOT NULL DEFAULT 0");
      st.execute(CREATE_CASH_PRODUCT_SQL);
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT,"
              + " MaxStackCount INT DEFAULT 10, InventoryTab TEXT, Grade TEXT DEFAULT 'LOW',"
              + " EquipInfo_MaxDurability TEXT DEFAULT '100', Name_cn TEXT, IconPath TEXT,"
              + " IconPathByGrade_value TEXT, EquipInfo_EquipPart TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO ItemInfo(row_id, Id, MaxStackCount, InventoryTab, Grade, EquipInfo_MaxDurability)"
              + " VALUES(101, 'ITEM_TEST', 10, 'BAG', 'LOW', '100')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map("
              + "tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL,"
              + " name_cn TEXT NOT NULL DEFAULT '', evidence TEXT DEFAULT '')");
      st.execute("INSERT OR IGNORE INTO inventory_tab_map(tab_value, scope, code) VALUES(1, 'ROLE', 'BAG')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_cash_storage("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " item_row_id INTEGER NOT NULL, item_id TEXT, product_id TEXT,"
              + " status TEXT NOT NULL DEFAULT 'STORED', purchased_at TEXT DEFAULT CURRENT_TIMESTAMP,"
              + " claimed_at TEXT, tab TEXT NOT NULL DEFAULT 'PURCHASE',"
              + " slot_index INTEGER NOT NULL DEFAULT -1, stack_count INTEGER NOT NULL DEFAULT 1,"
              + " purchase_log_id INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS cash_purchase_log("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER, character_id INTEGER,"
              + " product_id TEXT, price_point INTEGER, cash_point_after INTEGER,"
              + " result TEXT, at TEXT DEFAULT CURRENT_TIMESTAMP,"
              + " paid_cash_point INTEGER NOT NULL DEFAULT 0,"
              + " paid_bound_cash_point INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_vip("
              + "account_id INTEGER PRIMARY KEY, vip_point INTEGER NOT NULL DEFAULT 0,"
              + " vip_step INTEGER NOT NULL DEFAULT 1, last_daily_grant TEXT,"
              + " membership_expire TEXT, updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
    }
  }

  private static void ensureColumnExists(
      Connection conn, String table, String column, String columnDef) throws SQLException {
    boolean exists = false;
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString("name"))) {
          exists = true;
        }
      }
    }
    if (!exists) {
      try (Statement st = conn.createStatement()) {
        st.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + columnDef);
      }
    }
  }

  private static void seedAccountAndProduct(Database db, ChannelCase spec) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point)"
              + " VALUES(" + spec.accountId() + ",'u_" + spec.accountId() + "',''," + PRICE_POINTS + ",0)");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level)"
              + " VALUES(" + spec.characterId() + "," + spec.accountId() + ",0,'Hero_" + spec.characterId() + "',1,40)");
      st.execute(
          "INSERT INTO cash_product(product_id,item_row_id,item_id,category,sub_category,price_point,"
              + "discount_price,on_shelf,purchase_limit,memo,oid_product,product_name,item_count,"
              + "usable_class,account_max_quantity,purchase_interval,is_cash_usable,product_type,"
              + "limit_product_count,sold_count,is_buyable_vip,sort)"
              + " VALUES('" + spec.productId() + "',101,'ITEM_TEST','" + spec.category() + "',''," + PRICE_POINTS
              + ",0,1,0,'" + spec.memo() + "'," + spec.oidProduct() + ",'TestProduct',1,0,0,0,1,1,0,0,0,0)");
    }
  }

  private static void runBarrier(WorkerTask task) throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    try {
      List<Future<?>> futures = new ArrayList<>(THREADS);
      for (int i = 0; i < THREADS; i++) {
        int workerIndex = i;
        futures.add(
            pool.submit(
                () -> {
                  barrier.await();
                  task.run(workerIndex);
                  return null;
                }));
      }
      for (Future<?> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(10, TimeUnit.SECONDS);
    }
  }

  private static int queryInt(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static long queryLong(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L078_RebateParityR2Test failed: " + message);
    }
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(L078_RebateParityR2Test::deleteQuietly);
    }
  }

  private static void deleteQuietly(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (IOException ex) {
      throw new IllegalStateException("Failed to cleanup temp file: " + path, ex);
    }
  }
}
