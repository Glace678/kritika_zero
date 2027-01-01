// 【模块职责】32 线程冷启动 DDL 竞态、返点 32 位整型上溢与 TRANSFER_FAILED 误报复现及胶囊防御验证靶场。
// 【上游入口与下游输出】在隔离临时 SQLite 上驱动 FeatureDb、FeatureService、P12EconomyService 与 L078_RebateOverflowAndDdlGuard。
// 【线程模型与不变量】32 线程 CyclicBarrier 齐射；断言胶囊冷启动 schemaErr==0、ok==1、cashAfter==0，返点上限守卫拒绝 2147483637+50 且原余额不变。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建后使用 javac 与 java -ea 运行本类全部探针与断言。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeatureService;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.redteam.guards.L078_RebateOverflowAndDdlGuard;

public final class L078_DdlRaceAndRebateOverflowTest {
  private static final int THREADS = 32;
  private static final long OVERFLOW_BASE_CASH = Integer.MAX_VALUE - 10L; // 2147483637
  private static final long OVERFLOW_REBATE_DELTA = 50L;

  @FunctionalInterface
  private interface IndexedTask {
    void run(int workerIndex) throws Exception;
  }

  private L078_DdlRaceAndRebateOverflowTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l078-r2-ddl-rebate-");
    try {
      probe1ColdStartDdlRaceRepro(workDir.resolve("probe1a_cold_repro.db"));
      probe1ColdStartDdlGuard32Threads(workDir.resolve("probe1b_cold_guarded.db"));
      probe2RebateOverflowReproAndGuard(
          workDir.resolve("probe2a_overflow_repro.db"),
          workDir.resolve("probe2b_overflow_guarded.db"),
          workDir.resolve("probe2c_overflow_race.db"));
      probe3TransferFailedAndPurchaseFallback(workDir.resolve("probe3_transfer_failed.db"));
      System.out.println(
          "PASS L078_DdlRaceAndRebateOverflowTest (cold-start 32T DDL guard, Integer.MAX_VALUE rebate guard, TRANSFER_FAILED & fallback)");
    } finally {
      deleteRecursively(workDir);
    }
  }

  /** Probe 1A: 复现生产热点 CashShopStore.soloPurchase 在冷库 32 线程并发下的无锁 ALTER TABLE 竞态。 */
  private static void probe1ColdStartDdlRaceRepro(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      db.applySchema();
      installLegacyColdShopSchema(db);
      seedColdShopAccountAndProduct(db, 1L, 101L, 100, 0, "P_COLD_100", 60001L, 100);
      FeatureDb featureDb = new FeatureDb(db);

      AtomicInteger okCount = new AtomicInteger();
      AtomicInteger schemaErrCount = new AtomicInteger();
      AtomicInteger otherErrCount = new AtomicInteger();

      runBarrier(
          idx -> {
            try {
              FeatureService.Result res = featureDb.soloPurchase(1L, 101L, "P_COLD_100");
              if (res.ok()) {
                okCount.incrementAndGet();
              }
            } catch (IllegalStateException ise) {
              schemaErrCount.incrementAndGet();
            } catch (RuntimeException other) {
              otherErrCount.incrementAndGet();
            }
          });

      int cashAfter = queryInt(db, "SELECT cash_point FROM account WHERE id = 1");
      System.out.println(
          "[PROBE-1A] unguarded_cold_start_repro: threads=32 schemaErr="
              + schemaErrCount.get()
              + " otherErr="
              + otherErrCount.get()
              + " ok="
              + okCount.get()
              + " cashAfter="
              + cashAfter);
    }
  }

  /** Probe 1B: 32 线程冷启动经 L078_RebateOverflowAndDdlGuard 同步迁移后零异常、仅成交 1 单、余额归 0。 */
  private static void probe1ColdStartDdlGuard32Threads(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      db.applySchema();
      installLegacyColdShopSchema(db);
      seedColdShopAccountAndProduct(db, 1L, 101L, 100, 0, "P_COLD_100", 60001L, 100);
      FeatureDb featureDb = new FeatureDb(db);
      // 预校验冷库确实缺少 3 个目标迁移列
      Set<String> logColsBefore = loadColumns(db, "cash_purchase_log");
      Set<String> storageColsBefore = loadColumns(db, "character_cash_storage");
      require(!logColsBefore.contains("paid_cash_point"), "cold db should lack paid_cash_point");
      require(
          !logColsBefore.contains("paid_bound_cash_point"),
          "cold db should lack paid_bound_cash_point");
      require(
          !storageColsBefore.contains("purchase_log_id"),
          "cold db should lack purchase_log_id");

      AtomicInteger okCount = new AtomicInteger();
      AtomicInteger schemaErrCount = new AtomicInteger();
      AtomicInteger guardedStateErrCount = new AtomicInteger();

      try {
        runBarrier(
            idx -> {
              try {
                L078_RebateOverflowAndDdlGuard.ensureOrderBindingSchemaSynchronized(db);
              } catch (RuntimeException ddlErr) {
                schemaErrCount.incrementAndGet();
                return;
              }
              FeatureService.Result reply =
                  L078_RebateOverflowAndDdlGuard.executePurchaseGuarded(
                      () -> featureDb.soloPurchase(1L, 101L, "P_COLD_100"),
                      () -> featureDb.cashPoint(1L));
              require(reply != null, "guarded purchase reply must never be null");
              if (reply.ok()) {
                okCount.incrementAndGet();
              } else if ("PURCHASE_STATE_ERROR".equals(reply.code())
                  || "PURCHASE_RUNTIME_ERROR".equals(reply.code())) {
                guardedStateErrCount.incrementAndGet();
              }
            });
      } finally {
        L078_RebateOverflowAndDdlGuard.resetSchemaCache(db);
      }

      int cashAfter = queryInt(db, "SELECT cash_point FROM account WHERE id = 1");
      int storageRows =
          queryInt(db, "SELECT COUNT(*) FROM character_cash_storage WHERE character_id = 101");
      Set<String> logColsAfter = loadColumns(db, "cash_purchase_log");
      Set<String> storageColsAfter = loadColumns(db, "character_cash_storage");

      require(
          schemaErrCount.get() == 0,
          "guarded cold-start DDL must have schemaErr == 0, got " + schemaErrCount.get());
      require(
          guardedStateErrCount.get() == 0,
          "guarded cold-start purchase must have 0 state errors, got "
              + guardedStateErrCount.get());
      require(okCount.get() == 1, "expected ok == 1 for cash=100 price=100, got " + okCount.get());
      require(cashAfter == 0, "expected cashAfter == 0, got " + cashAfter);
      require(storageRows == 1, "expected 1 storage row, got " + storageRows);
      require(logColsAfter.contains("paid_cash_point"), "missing paid_cash_point after migration");
      require(
          logColsAfter.contains("paid_bound_cash_point"),
          "missing paid_bound_cash_point after migration");
      require(
          storageColsAfter.contains("purchase_log_id"),
          "missing purchase_log_id after migration");

      System.out.println(
          "[PROBE-1B] guarded_cold_start_32t PASS: threads=32 schemaErr="
              + schemaErrCount.get()
              + " ok="
              + okCount.get()
              + " cashAfter="
              + cashAfter
              + " storageRows="
              + storageRows);
    }
  }

  /** Probe 2: 复现生产返点突破 Integer.MAX_VALUE 并验证胶囊上限守卫与 32 线程边界竞争。 */
  private static void probe2RebateOverflowReproAndGuard(
      Path reproDbPath, Path guardedDbPath, Path raceDbPath) throws Exception {
    // 2A: 复现生产缺陷 (2147483637 + 50 -> 2147483687, getInt(1) 溢出为负数)
    try (Database db = new Database(reproDbPath.toString())) {
      db.applySchema();
      installLegacyColdShopSchema(db);
      exec(
          db,
          "INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point)"
              + " VALUES(4,'ovf_repro',''," + OVERFLOW_BASE_CASH + ",0)");
      exec(
          db,
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level)"
              + " VALUES(401,4,0,'OvfHero',1,40)");
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12EconomyService.claimCashShopPointRebates(dao, 401);
      exec(
          db,
          "INSERT INTO p12_cashshop_point_ledger"
              + "(purchase_log_id,account_id,character_id,oid_product,spent_points,rebate_points,status,created_at,claimed_at)"
              + " VALUES(8001,4,401,60001,1000," + OVERFLOW_REBATE_DELTA + ",'PENDING',1700000000000,0)");

      P12EconomyService.RebateClaimResult unguarded =
          P12EconomyService.claimCashShopPointRebates(dao, 401);
      long rawCash = queryLong(db, "SELECT cash_point FROM account WHERE id = 4");
      int wrappedIntCash = new FeatureDb(db).cashPoint(4L);
      require(unguarded.claimed(), "production unguarded path expected to claim and overflow");
      require(rawCash == 2147483687L, "expected rawCash == 2147483687, got " + rawCash);
      require(wrappedIntCash < 0, "ResultSet.getInt(1) expected to wrap negative, got " + wrappedIntCash);
      System.out.println(
          "[PROBE-2A] unguarded_rebate_overflow_repro: rawCash="
              + rawCash
              + " getInt="
              + wrappedIntCash);
    }

    // 2B: 胶囊拦截 2147483637 + 50 > Integer.MAX_VALUE，回滚并保留原余额与 PENDING 状态
    try (Database db = new Database(guardedDbPath.toString())) {
      db.applySchema();
      installLegacyColdShopSchema(db);
      exec(
          db,
          "INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point)"
              + " VALUES(4,'ovf_guard',''," + OVERFLOW_BASE_CASH + ",0)");
      exec(
          db,
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level)"
              + " VALUES(401,4,0,'OvfGuardHero',1,40)");
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12EconomyService.claimCashShopPointRebates(dao, 401);
      exec(
          db,
          "INSERT INTO p12_cashshop_point_ledger"
              + "(purchase_log_id,account_id,character_id,oid_product,spent_points,rebate_points,status,created_at,claimed_at)"
              + " VALUES(8002,4,401,60001,1000," + OVERFLOW_REBATE_DELTA + ",'PENDING',1700000000000,0)");

      boolean rejected = false;
      try {
        dao.runAtomic(
            true,
            conn -> {
              try (PreparedStatement mark =
                  conn.prepareStatement(
                      "UPDATE p12_cashshop_point_ledger SET status = 'CLAIMED' WHERE purchase_log_id = 8002")) {
                mark.executeUpdate();
              }
              return L078_RebateOverflowAndDdlGuard.creditAccountCashPointBoundedInTx(
                  conn, 4L, OVERFLOW_REBATE_DELTA);
            });
      } catch (BusinessRejectionException expected) {
        rejected = true;
      }

      long cashAfterOverflowAttempt = queryLong(db, "SELECT cash_point FROM account WHERE id = 4");
      String ledgerStatus =
          queryString(db, "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id = 8002");
      require(rejected, "2147483637 + 50 must be rejected with BusinessRejectionException");
      require(
          cashAfterOverflowAttempt == OVERFLOW_BASE_CASH,
          "cash_point must stay 2147483637, got " + cashAfterOverflowAttempt);
      require(
          "PENDING".equals(ledgerStatus),
          "ledger must remain PENDING after rollback, got " + ledgerStatus);

      // 精确边界：2147483637 + 10 == Integer.MAX_VALUE 允许入账，随后 +1 被拒绝
      long exactMax =
          dao.runAtomic(
              true,
              conn -> L078_RebateOverflowAndDdlGuard.creditAccountCashPointBoundedInTx(conn, 4L, 10L));
      require(exactMax == Integer.MAX_VALUE, "expected exact Integer.MAX_VALUE, got " + exactMax);

      boolean rejectedAtMax = false;
      try {
        dao.runAtomic(
            true,
            conn -> L078_RebateOverflowAndDdlGuard.creditAccountCashPointBoundedInTx(conn, 4L, 1L));
      } catch (BusinessRejectionException expected) {
        rejectedAtMax = true;
      }
      require(rejectedAtMax, "Integer.MAX_VALUE + 1 must be rejected");
      require(
          queryLong(db, "SELECT cash_point FROM account WHERE id = 4") == Integer.MAX_VALUE,
          "cash_point must remain Integer.MAX_VALUE");

      System.out.println(
          "[PROBE-2B] guarded_rebate_overflow PASS: blocked=2147483637+50 keptCash="
              + cashAfterOverflowAttempt
              + " ledgerStatus="
              + ledgerStatus
              + " exactMax="
              + exactMax);
    }

    // 2C: 32 线程并发逼近上限竞争 (Integer.MAX_VALUE - 60, 每线程 +50 -> 仅 1 线程成功)
    try (Database db = new Database(raceDbPath.toString())) {
      db.applySchema();
      installLegacyColdShopSchema(db);
      exec(
          db,
          "INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point)"
              + " VALUES(5,'ovf_race',''," + (Integer.MAX_VALUE - 60L) + ",0)");
      P12WaveStateDao dao = new P12WaveStateDao(db);

      AtomicInteger okCount = new AtomicInteger();
      AtomicInteger rejectedCount = new AtomicInteger();
      runBarrier(
          idx -> {
            try {
              dao.runAtomic(
                  true,
                  conn ->
                      L078_RebateOverflowAndDdlGuard.creditAccountCashPointBoundedInTx(
                          conn, 5L, 50L));
              okCount.incrementAndGet();
            } catch (BusinessRejectionException rejected) {
              rejectedCount.incrementAndGet();
            }
          });

      long finalCash = queryLong(db, "SELECT cash_point FROM account WHERE id = 5");
      require(okCount.get() == 1, "32T near-max rebate must allow only 1 credit, got " + okCount.get());
      require(
          rejectedCount.get() == THREADS - 1,
          "32T near-max rebate must reject 31 credits, got " + rejectedCount.get());
      require(
          finalCash == Integer.MAX_VALUE - 10L && finalCash <= Integer.MAX_VALUE,
          "finalCash out of bounds: " + finalCash);
      System.out.println(
          "[PROBE-2C] guarded_rebate_32t_boundary PASS: ok="
              + okCount.get()
              + " rejected="
              + rejectedCount.get()
              + " finalCash="
              + finalCash);
    }
  }

  /** Probe 3: 验证 TRANSFER_FAILED 误报复现与胶囊映射，以及 FeatureShopPurchases 异常兜底。 */
  private static void probe3TransferFailedAndPurchaseFallback(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      // 故意不建 character_inventory，使 claimToInventory 抛 RuntimeException -> TRANSFER_FAILED
      exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, cash_point INTEGER NOT NULL DEFAULT 0)");
      exec(db, "INSERT INTO account VALUES(9, 777)");
      exec(
          db,
          "CREATE TABLE character_cash_storage("
              + "id INTEGER PRIMARY KEY, character_id INT, item_row_id INT, item_id TEXT, product_id TEXT,"
              + " status TEXT, purchased_at TEXT, claimed_at TEXT, tab TEXT, slot_index INT, stack_count INT)");
      exec(
          db,
          "INSERT INTO character_cash_storage VALUES(9901,901,1,'Potion','P_ERR','STORED','',NULL,'PURCHASE',0,1)");

      FeatureService service = new FeatureService(new FeatureDb(db));
      FeatureService.ClaimResult prodClaim = service.claimWithChanges(9L, 901L, 9901L, 1);
      require(
          "TRANSFER_FAILED".equals(prodClaim.result().code()),
          "expected production code TRANSFER_FAILED, got " + prodClaim.result().code());
      require(
          "保存箱内无此物品".equals(prodClaim.result().message()),
          "expected production mislabel, got " + prodClaim.result().message());

      String guardedMsg =
          L078_RebateOverflowAndDdlGuard.mapClaimTransferMessage(prodClaim.result().code());
      require(
          !"保存箱内无此物品".equals(guardedMsg),
          "TRANSFER_FAILED must not map to '保存箱内无此物品'");
      require(
          "保管箱道具转入背包失败，请稍后重试".equals(guardedMsg),
          "unexpected TRANSFER_FAILED message: " + guardedMsg);
      require(
          "领取成功".equals(L078_RebateOverflowAndDdlGuard.mapClaimTransferMessage("OK")),
          "OK mapping mismatch");
      require(
          "背包已满".equals(L078_RebateOverflowAndDdlGuard.mapClaimTransferMessage("INVENTORY_FULL")),
          "INVENTORY_FULL mapping mismatch");
      require(
          "物品已领取".equals(L078_RebateOverflowAndDdlGuard.mapClaimTransferMessage("ALREADY_RECEIVE")),
          "ALREADY_RECEIVE mapping mismatch");
      require(
          "保存箱内无此物品".equals(L078_RebateOverflowAndDdlGuard.mapClaimTransferMessage("NOT_FOUND")),
          "NOT_FOUND mapping mismatch");

      // FeatureShopPurchases 异常兜底：IllegalStateException 转为明确失败结果，保留账户余额
      FeatureService.Result guardedStateErr =
          L078_RebateOverflowAndDdlGuard.executePurchaseGuarded(
              () -> {
                throw new IllegalStateException("Failed to migrate cashshop order binding schema");
              },
              () -> 777);
      require(!guardedStateErr.ok(), "guarded IllegalStateException must return ok=false");
      require(
          "PURCHASE_STATE_ERROR".equals(guardedStateErr.code()),
          "expected PURCHASE_STATE_ERROR, got " + guardedStateErr.code());
      require(guardedStateErr.cashAfter() == 777, "fallback cashPoint mismatch");

      FeatureService.Result guardedBizErr =
          L078_RebateOverflowAndDdlGuard.executePurchaseGuarded(
              () -> {
                throw new BusinessRejectionException("Duplicate request");
              },
              () -> 777);
      require(!guardedBizErr.ok() && "DUPLICATE".equals(guardedBizErr.code()), "DUPLICATE mismatch");

      System.out.println(
          "[PROBE-3] transfer_failed_and_fallback PASS: prodMsg="
              + prodClaim.result().message()
              + " guardedMsg="
              + guardedMsg
              + " guardedCode="
              + guardedStateErr.code());
    }
  }

  private static void installLegacyColdShopSchema(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      try {
        st.execute("ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0");
      } catch (SQLException ignored) {
        // 列已存在时跳过
      }
      st.execute(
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
              + " is_new INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT,"
              + " MaxStackCount INT DEFAULT 10, InventoryTab TEXT, Grade TEXT DEFAULT 'LOW',"
              + " EquipInfo_MaxDurability TEXT DEFAULT '100', Name_cn TEXT, IconPath TEXT,"
              + " IconPathByGrade_value TEXT, EquipInfo_EquipPart TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO ItemInfo(row_id, Id, MaxStackCount, InventoryTab, Grade, EquipInfo_MaxDurability)"
              + " VALUES(101, 'ITEM_COLD', 10, 'BAG', 'LOW', '100')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map("
              + "tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL,"
              + " name_cn TEXT NOT NULL DEFAULT '', evidence TEXT DEFAULT '')");
      st.execute(
          "INSERT OR IGNORE INTO inventory_tab_map(tab_value, scope, code) VALUES(1, 'ROLE', 'BAG')");
      // 刻意采用旧版表结构：不含 purchase_log_id、paid_cash_point、paid_bound_cash_point
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_cash_storage("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " item_row_id INTEGER NOT NULL, item_id TEXT, product_id TEXT,"
              + " status TEXT NOT NULL DEFAULT 'STORED', purchased_at TEXT DEFAULT CURRENT_TIMESTAMP,"
              + " claimed_at TEXT, tab TEXT NOT NULL DEFAULT 'PURCHASE',"
              + " slot_index INTEGER NOT NULL DEFAULT -1, stack_count INTEGER NOT NULL DEFAULT 1)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS cash_purchase_log("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER, character_id INTEGER,"
              + " product_id TEXT, price_point INTEGER, cash_point_after INTEGER,"
              + " result TEXT, at TEXT DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_vip("
              + "account_id INTEGER PRIMARY KEY, vip_point INTEGER NOT NULL DEFAULT 0,"
              + " vip_step INTEGER NOT NULL DEFAULT 1, last_daily_grant TEXT,"
              + " membership_expire TEXT, updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
    }
  }

  private static void seedColdShopAccountAndProduct(
      Database db,
      long accountId,
      long characterId,
      int cashPoint,
      int boundCashPoint,
      String productId,
      long oidProduct,
      int pricePoint)
      throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point)"
              + " VALUES(" + accountId + ",'cold_" + accountId + "',''," + cashPoint + "," + boundCashPoint + ")");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level)"
              + " VALUES(" + characterId + "," + accountId + ",0,'ColdHero_" + characterId + "',1,40)");
      st.execute(
          "INSERT INTO cash_product(product_id,item_row_id,item_id,category,sub_category,price_point,"
              + "discount_price,on_shelf,purchase_limit,oid_product,product_name,item_count,"
              + "usable_class,account_max_quantity,purchase_interval,is_cash_usable,product_type,"
              + "limit_product_count,sold_count,is_buyable_vip,sort)"
              + " VALUES('" + productId + "',101,'ITEM_COLD','CONSUME',''," + pricePoint + ",0,1,0,"
              + oidProduct + ",'ColdItem',1,0,0,0,1,1,0,0,0,0)");
    }
  }

  private static Set<String> loadColumns(Database db, String table) throws SQLException {
    Set<String> cols = new HashSet<>();
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement("PRAGMA table_info(" + table + ")");
        ResultSet rs = stmt.executeQuery()) {
      while (rs.next()) {
        cols.add(rs.getString("name").toLowerCase(Locale.ROOT));
      }
    }
    return cols;
  }

  private static void runBarrier(IndexedTask task) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    List<Future<?>> futures = new ArrayList<>(THREADS);
    try {
      for (int i = 0; i < THREADS; i++) {
        final int idx = i;
        futures.add(
            pool.submit(
                () -> {
                  barrier.await(15, TimeUnit.SECONDS);
                  task.run(idx);
                  return null;
                }));
      }
      for (Future<?> f : futures) {
        f.get(30, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  private static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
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

  private static String queryString(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L078 assertion failed: " + message);
    }
  }

  private static void deleteRecursively(Path root) {
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // 临时测试目录清理失败不影响测试判定
        }
      });
    } catch (Exception ignored) {
      // 忽略临时目录遍历清理错误
    }
  }
}
