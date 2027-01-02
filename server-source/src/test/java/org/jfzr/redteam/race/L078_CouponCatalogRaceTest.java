// 【模块职责】L078 优惠券目录风控 32 线程并发压测与双阶段对照靶场（存量漏洞复现 vs 胶囊 100% 拦截）。
// 【上游入口与下游输出】独立创建临时 SQLite 数据库，分别驱动存量 P12EntitlementTransactions.useDiscountCouponAtomic 与 L078_CouponCatalogGuard。
// 【线程模型与不变量】32 线程 CyclicBarrier 同步齐射；用例间临时库完全隔离并在 finally 清理，零修改存量代码与正式存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L078_CouponCatalogGuard 后用 javac + java -ea 执行本类 main 验证全部断言。

package org.jfzr.redteam.race;

import java.lang.reflect.Method;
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
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.redteam.guards.L078_CouponCatalogGuard;
import org.jfzr.redteam.guards.L078_CouponCatalogGuard.CouponRedeemResult;
import org.jfzr.redteam.guards.L078_CouponCatalogGuard.RejectCode;

public final class L078_CouponCatalogRaceTest {
  private static final int THREADS = 32;
  private static final long ACCOUNT_ID = 7801L;
  private static final String OWNER_LOGIN = "l078_owner";
  private static final int CHAR_MAIN = 78001;
  private static final int CHAR_ALT = 78002;
  private static final int CHAR_LOW_LEVEL = 78003;
  private static final long INITIAL_CASH = 100_000L;
  private static final long OID_LIMITED = 9001L;
  private static final long OID_MEMBERSHIP = 9002L;
  private static final long OID_MIN_LEVEL_60 = 9003L;
  private static final long OID_PURCHASE_LIMIT = 9004L;
  private static final long OID_COOLDOWN = 9005L;
  private static int assertions;

  private L078_CouponCatalogRaceTest() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.p12.waves", "true");
    testBaselineExploitReproduction();
    testGuardedGlobalStock32ThreadRace();
    testGuardedPurchaseLimit32ThreadRace();
    testGuardedCooldown32ThreadRace();
    testGuardedLevelAndMembershipRejection();
    testGuardedAccountOwnershipRejection();
    System.out.println("PASS L078_CouponCatalogRaceTest assertions=" + assertions);
  }

  private static void testBaselineExploitReproduction() throws Exception {
    Path dbPath = Files.createTempFile("l078_baseline_", ".db");
    try {
      Database db = new Database(dbPath.toString());
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedSchemaAndCatalog(db);
      seedCoupons(db, CHAR_MAIN, OID_LIMITED, 50, THREADS);
      long lowLevelCoupon = insertSingleCoupon(db, CHAR_LOW_LEVEL, OID_MIN_LEVEL_60, 50);
      long membershipCoupon = insertSingleCoupon(db, CHAR_MAIN, OID_MEMBERSHIP, 50);

      Method legacyMethod = resolveLegacyCouponMethod();
      List<Boolean> results = fire32Baseline(dao, legacyMethod, CHAR_MAIN, OID_LIMITED);
      int okCount = (int) results.stream().filter(Boolean::booleanValue).count();
      int soldCount = querySoldCount(db, "prod_limited_9001");
      int storageRows = queryStorageCount(db, CHAR_MAIN, "prod_limited_9001");
      check(okCount == THREADS, "baseline 32-thread limited stock bypass okCount==32, got=" + okCount);
      check(soldCount == 0, "baseline sold_count remains 0, got=" + soldCount);
      check(storageRows == THREADS, "baseline storageRows==32, got=" + storageRows);

      boolean lowLevelOk = invokeLegacy(legacyMethod, dao, CHAR_LOW_LEVEL, lowLevelCoupon, OID_MIN_LEVEL_60);
      check(lowLevelOk, "baseline level-1 character bypasses min_level=60");

      boolean membershipOk = invokeLegacy(legacyMethod, dao, CHAR_MAIN, membershipCoupon, OID_MEMBERSHIP);
      int vipRows = queryVipCount(db, ACCOUNT_ID);
      long dirtyItemRowId = queryStorageItemRowId(db, CHAR_MAIN, "prod_membership_9002");
      check(membershipOk, "baseline membership coupon erroneously succeeds");
      check(vipRows == 0, "baseline membership grants 0 VIP rows, got=" + vipRows);
      check(dirtyItemRowId == OID_MEMBERSHIP, "baseline writes dirty storage item_row_id==oid_product");

      System.out.println(
          "[BASELINE-REPRO] PASS: threads=32 okCount=" + okCount
              + " sold_count=" + soldCount
              + " storageRows=" + storageRows
              + " lowLevelBypass=" + lowLevelOk
              + " membershipOk=" + membershipOk
              + " vipRows=" + vipRows
              + " dirtyItemRowId=" + dirtyItemRowId);
    } finally {
      cleanupSqliteFiles(dbPath);
    }
  }

  private static void testGuardedGlobalStock32ThreadRace() throws Exception {
    Path dbPath = Files.createTempFile("l078_guard_stock_", ".db");
    try {
      Database db = new Database(dbPath.toString());
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedSchemaAndCatalog(db);
      L078_CouponCatalogGuard.ensureSchemas(dao);
      List<Long> couponIds = seedCoupons(db, CHAR_MAIN, OID_LIMITED, 50, THREADS);

      List<CouponRedeemResult> results =
          fire32Guarded(dao, couponIds, i -> CHAR_MAIN, OID_LIMITED, OWNER_LOGIN);
      int okCount = 0;
      int outOfStock = 0;
      CouponRedeemResult winner = null;
      CouponRedeemResult loser = null;
      for (CouponRedeemResult r : results) {
        if (r.ok()) {
          okCount++;
          winner = r;
        } else {
          if (r.rejectCode() == RejectCode.OUT_OF_STOCK) {
            outOfStock++;
          }
          loser = r;
        }
      }

      int soldCount = querySoldCount(db, "prod_limited_9001");
      int storageRows = queryStorageCount(db, CHAR_MAIN, "prod_limited_9001");
      long storedItemRowId = queryStorageItemRowId(db, CHAR_MAIN, "prod_limited_9001");
      long cashAfter = queryCash(db, ACCOUNT_ID);
      int usedCoupons = queryCouponCountByStatus(db, CHAR_MAIN, "USED");
      int availableCoupons = queryCouponCountByStatus(db, CHAR_MAIN, "AVAILABLE");
      long rebateSum = queryPendingRebateSum(db, ACCOUNT_ID);

      check(okCount == 1, "guarded 32-thread stock race okCount==1, got=" + okCount);
      check(outOfStock == THREADS - 1, "guarded 31 threads reject OUT_OF_STOCK, got=" + outOfStock);
      check(soldCount == 1, "guarded sold_count==1, got=" + soldCount);
      check(storageRows == 1, "guarded storageRows==1, got=" + storageRows);
      check(storedItemRowId == 5001L, "guarded storage uses real item_row_id=5001, got=" + storedItemRowId);
      check(usedCoupons == 1 && availableCoupons == THREADS - 1, "guarded coupon conservation 1 used / 31 available");
      check(INITIAL_CASH - cashAfter == 500L, "guarded cash conservation drift==0, spent=" + (INITIAL_CASH - cashAfter));
      check(rebateSum == 25L, "guarded 5% rebate preserved (25 pts), got=" + rebateSum);

      check(winner != null && winner.syncCashWallet() && winner.wireResultCode() == 0, "winner requests wallet sync");
      Map<String, Object> winOverrides = new HashMap<>();
      winner.applyToOverrides(winOverrides);
      check(Integer.valueOf(0).equals(winOverrides.get("Result")), "winner override Result=0");
      check(Boolean.TRUE.equals(winOverrides.get(P12StockSaveBridge.STOCK_CASH_SYNC_KEY)), "winner sets STOCK_CASH_SYNC_KEY");

      check(loser != null && !loser.syncCashWallet() && loser.wireResultCode() == 1, "loser does not sync wallet");
      Map<String, Object> loseOverrides = new HashMap<>();
      loser.applyToOverrides(loseOverrides);
      check(Integer.valueOf(1).equals(loseOverrides.get("Result")), "loser override Result=1");
      check(!loseOverrides.containsKey(P12StockSaveBridge.STOCK_CASH_SYNC_KEY), "loser omits STOCK_CASH_SYNC_KEY");

      System.out.println(
          "[GUARD-STOCK-32T] PASS: threads=32 okCount=" + okCount
              + " outOfStock=" + outOfStock
              + " sold_count=" + soldCount
              + " storageRows=" + storageRows
              + " cashSpent=" + (INITIAL_CASH - cashAfter)
              + " rebate=" + rebateSum);
    } finally {
      cleanupSqliteFiles(dbPath);
    }
  }

  private static void testGuardedPurchaseLimit32ThreadRace() throws Exception {
    Path dbPath = Files.createTempFile("l078_guard_limit_", ".db");
    try {
      Database db = new Database(dbPath.toString());
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedSchemaAndCatalog(db);
      L078_CouponCatalogGuard.ensureSchemas(dao);
      List<Long> couponIds = new ArrayList<>(THREADS);
      for (int i = 0; i < THREADS; i++) {
        int charId = (i % 2 == 0) ? CHAR_MAIN : CHAR_ALT;
        couponIds.add(insertSingleCoupon(db, charId, OID_PURCHASE_LIMIT, 50));
      }

      List<CouponRedeemResult> results =
          fire32Guarded(dao, couponIds, i -> (i % 2 == 0) ? CHAR_MAIN : CHAR_ALT, OID_PURCHASE_LIMIT, OWNER_LOGIN);
      int okCount = (int) results.stream().filter(CouponRedeemResult::ok).count();
      int limitRejected =
          (int) results.stream().filter(r -> r.rejectCode() == RejectCode.PURCHASE_LIMIT_REACHED).count();
      int totalStorage =
          queryStorageCount(db, CHAR_MAIN, "prod_limit_9004")
              + queryStorageCount(db, CHAR_ALT, "prod_limit_9004");
      long cashAfter = queryCash(db, ACCOUNT_ID);

      check(okCount == 1, "guarded purchase_limit/account_max_quantity okCount==1, got=" + okCount);
      check(limitRejected == THREADS - 1, "guarded 31 threads reject PURCHASE_LIMIT_REACHED, got=" + limitRejected);
      check(totalStorage == 1, "guarded limit race totalStorage==1, got=" + totalStorage);
      check(INITIAL_CASH - cashAfter == 500L, "guarded limit race cashSpent==500");

      System.out.println(
          "[GUARD-LIMIT-32T] PASS: threads=32 okCount=" + okCount
              + " limitRejected=" + limitRejected
              + " totalStorage=" + totalStorage);
    } finally {
      cleanupSqliteFiles(dbPath);
    }
  }

  private static void testGuardedCooldown32ThreadRace() throws Exception {
    Path dbPath = Files.createTempFile("l078_guard_cooldown_", ".db");
    try {
      Database db = new Database(dbPath.toString());
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedSchemaAndCatalog(db);
      L078_CouponCatalogGuard.ensureSchemas(dao);
      List<Long> couponIds = seedCoupons(db, CHAR_MAIN, OID_COOLDOWN, 50, THREADS);

      List<CouponRedeemResult> results =
          fire32Guarded(dao, couponIds, i -> CHAR_MAIN, OID_COOLDOWN, OWNER_LOGIN);
      int okCount = (int) results.stream().filter(CouponRedeemResult::ok).count();
      int cooldownRejected =
          (int) results.stream().filter(r -> r.rejectCode() == RejectCode.PURCHASE_COOLDOWN_ACTIVE).count();
      int storageRows = queryStorageCount(db, CHAR_MAIN, "prod_cooldown_9005");
      long cashAfter = queryCash(db, ACCOUNT_ID);

      check(okCount == 1, "guarded 7-day cooldown race okCount==1, got=" + okCount);
      check(cooldownRejected == THREADS - 1, "guarded 31 threads reject PURCHASE_COOLDOWN_ACTIVE, got=" + cooldownRejected);
      check(storageRows == 1, "guarded cooldown race storageRows==1, got=" + storageRows);
      check(INITIAL_CASH - cashAfter == 500L, "guarded cooldown race cashSpent==500");

      System.out.println(
          "[GUARD-COOLDOWN-32T] PASS: threads=32 okCount=" + okCount
              + " cooldownRejected=" + cooldownRejected
              + " storageRows=" + storageRows);
    } finally {
      cleanupSqliteFiles(dbPath);
    }
  }

  private static void testGuardedLevelAndMembershipRejection() throws Exception {
    Path dbPath = Files.createTempFile("l078_guard_lvl_vip_", ".db");
    try {
      Database db = new Database(dbPath.toString());
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedSchemaAndCatalog(db);
      L078_CouponCatalogGuard.ensureSchemas(dao);
      long lowLevelCoupon = insertSingleCoupon(db, CHAR_LOW_LEVEL, OID_MIN_LEVEL_60, 50);
      long membershipCoupon = insertSingleCoupon(db, CHAR_MAIN, OID_MEMBERSHIP, 50);

      CouponRedeemResult levelRes =
          L078_CouponCatalogGuard.useDiscountCouponAtomic(
              dao, CHAR_LOW_LEVEL, lowLevelCoupon, OID_MIN_LEVEL_60, OWNER_LOGIN);
      check(!levelRes.ok(), "guarded level-1 rejected on min_level=60");
      check(levelRes.rejectCode() == RejectCode.LEVEL_RESTRICTED, "rejectCode==LEVEL_RESTRICTED");
      check(queryCash(db, ACCOUNT_ID) == INITIAL_CASH, "level rejection zero cash debit");
      check(queryCouponCountByStatus(db, CHAR_LOW_LEVEL, "AVAILABLE") == 1, "level rejection preserves coupon");
      check(queryStorageCount(db, CHAR_LOW_LEVEL, "prod_lvl60_9003") == 0, "level rejection zero storage rows");

      CouponRedeemResult memRes =
          L078_CouponCatalogGuard.useDiscountCouponAtomic(
              dao, CHAR_MAIN, membershipCoupon, OID_MEMBERSHIP, OWNER_LOGIN);
      check(!memRes.ok(), "guarded MEMBERSHIP rejected for discount coupon");
      check(memRes.rejectCode() == RejectCode.MEMBERSHIP_COUPON_UNSUPPORTED, "rejectCode==MEMBERSHIP_COUPON_UNSUPPORTED");
      check(queryCash(db, ACCOUNT_ID) == INITIAL_CASH, "membership rejection zero cash debit");
      check(queryCouponCountByStatus(db, CHAR_MAIN, "AVAILABLE") == 1, "membership rejection preserves coupon");
      check(queryVipCount(db, ACCOUNT_ID) == 0, "membership rejection zero VIP rows");
      check(queryStorageCount(db, CHAR_MAIN, "prod_membership_9002") == 0, "membership rejection zero dirty storage rows");

      System.out.println(
          "[GUARD-LEVEL-MEMBERSHIP] PASS: levelReject=" + levelRes.rejectCode()
              + " membershipReject=" + memRes.rejectCode()
              + " cashUnchanged=" + (queryCash(db, ACCOUNT_ID) == INITIAL_CASH));
    } finally {
      cleanupSqliteFiles(dbPath);
    }
  }

  private static void testGuardedAccountOwnershipRejection() throws Exception {
    Path dbPath = Files.createTempFile("l078_guard_owner_", ".db");
    try {
      Database db = new Database(dbPath.toString());
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedSchemaAndCatalog(db);
      L078_CouponCatalogGuard.ensureSchemas(dao);
      long couponId = insertSingleCoupon(db, CHAR_MAIN, OID_LIMITED, 50);

      CouponRedeemResult res =
          L078_CouponCatalogGuard.useDiscountCouponAtomic(
              dao, CHAR_MAIN, couponId, OID_LIMITED, "forged_attacker_account");
      check(!res.ok(), "guarded mismatched session account rejected");
      check(res.rejectCode() == RejectCode.ACCOUNT_OWNERSHIP_MISMATCH, "rejectCode==ACCOUNT_OWNERSHIP_MISMATCH");
      check(queryCash(db, ACCOUNT_ID) == INITIAL_CASH, "ownership rejection zero cash debit");
      check(queryCouponCountByStatus(db, CHAR_MAIN, "AVAILABLE") == 1, "ownership rejection preserves coupon");
      check(querySoldCount(db, "prod_limited_9001") == 0, "ownership rejection sold_count==0");

      System.out.println("[GUARD-OWNERSHIP] PASS: rejectCode=" + res.rejectCode());
    } finally {
      cleanupSqliteFiles(dbPath);
    }
  }

  @FunctionalInterface
  private interface IntMapper {
    int map(int index);
  }

  private static List<Boolean> fire32Baseline(
      P12WaveStateDao dao, Method legacyMethod, int characterId, long targetOid) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    List<Future<Boolean>> futures = new ArrayList<>(THREADS);
    try {
      for (int i = 0; i < THREADS; i++) {
        long couponId = i + 1L;
        futures.add(
            pool.submit(
                () -> {
                  barrier.await();
                  return invokeLegacy(legacyMethod, dao, characterId, couponId, targetOid);
                }));
      }
      List<Boolean> out = new ArrayList<>(THREADS);
      for (Future<Boolean> f : futures) {
        out.add(f.get());
      }
      return out;
    } finally {
      pool.shutdownNow();
    }
  }

  private static List<CouponRedeemResult> fire32Guarded(
      P12WaveStateDao dao,
      List<Long> couponIds,
      IntMapper charMapper,
      long targetOid,
      String expectedAccount)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    List<Future<CouponRedeemResult>> futures = new ArrayList<>(THREADS);
    try {
      for (int i = 0; i < THREADS; i++) {
        int idx = i;
        futures.add(
            pool.submit(
                () -> {
                  barrier.await();
                  return L078_CouponCatalogGuard.useDiscountCouponAtomic(
                      dao, charMapper.map(idx), couponIds.get(idx), targetOid, expectedAccount);
                }));
      }
      List<CouponRedeemResult> out = new ArrayList<>(THREADS);
      for (Future<CouponRedeemResult> f : futures) {
        out.add(f.get());
      }
      return out;
    } finally {
      pool.shutdownNow();
    }
  }

  private static Method resolveLegacyCouponMethod() throws Exception {
    Class<?> cls = Class.forName("org.jfzr.feature.P12EntitlementTransactions");
    Method method =
        cls.getDeclaredMethod(
            "useDiscountCouponAtomic", P12WaveStateDao.class, int.class, long.class, long.class);
    method.setAccessible(true);
    return method;
  }

  private static boolean invokeLegacy(
      Method method, P12WaveStateDao dao, int characterId, long couponId, long targetOid)
      throws Exception {
    return (Boolean) method.invoke(null, dao, characterId, couponId, targetOid);
  }

  private static void seedSchemaAndCatalog(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE account ("
              + "id INTEGER PRIMARY KEY, login TEXT NOT NULL, cash_point INTEGER NOT NULL DEFAULT 0,"
              + " bound_cash_point INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, class_id INTEGER NOT NULL DEFAULT 1,"
              + " level INTEGER NOT NULL DEFAULT 70, gold INTEGER NOT NULL DEFAULT 0, delete_at TEXT)");
      st.execute(
          "CREATE TABLE account_vip ("
              + "account_id INTEGER PRIMARY KEY, membership_expire TEXT, noble_ticket_expire TEXT)");
      st.execute(
          "CREATE TABLE cash_product ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, product_id TEXT NOT NULL UNIQUE,"
              + " oid_product INTEGER NOT NULL UNIQUE, item_row_id INTEGER NOT NULL DEFAULT 0,"
              + " item_id TEXT NOT NULL DEFAULT '', category TEXT NOT NULL DEFAULT 'ITEM',"
              + " sub_category TEXT NOT NULL DEFAULT '', price_point INTEGER NOT NULL DEFAULT 0,"
              + " discount_price INTEGER NOT NULL DEFAULT 0, on_shelf INTEGER NOT NULL DEFAULT 1,"
              + " purchase_limit INTEGER NOT NULL DEFAULT 0, account_max_quantity INTEGER NOT NULL DEFAULT 0,"
              + " usable_class INTEGER NOT NULL DEFAULT 0, min_level INTEGER NOT NULL DEFAULT 0,"
              + " max_level INTEGER NOT NULL DEFAULT 0, item_count INTEGER NOT NULL DEFAULT 1,"
              + " product_type INTEGER NOT NULL DEFAULT 1, is_cash_usable INTEGER NOT NULL DEFAULT 1,"
              + " is_gold_usable INTEGER NOT NULL DEFAULT 0, purchase_interval INTEGER NOT NULL DEFAULT 0,"
              + " sale_period_start TEXT NOT NULL DEFAULT '', sale_period_end TEXT NOT NULL DEFAULT '',"
              + " limit_product_count INTEGER NOT NULL DEFAULT 0, sold_count INTEGER NOT NULL DEFAULT 0,"
              + " limit_week TEXT NOT NULL DEFAULT '', limit_time TEXT NOT NULL DEFAULT '',"
              + " is_buyable_vip INTEGER NOT NULL DEFAULT 0, featured INTEGER NOT NULL DEFAULT 0,"
              + " memo TEXT NOT NULL DEFAULT '')");
      st.execute(
          "CREATE TABLE character_cash_storage ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " item_row_id INTEGER NOT NULL, item_id TEXT NOT NULL, product_id TEXT NOT NULL,"
              + " status TEXT NOT NULL DEFAULT 'STORED', tab TEXT NOT NULL DEFAULT 'PURCHASE',"
              + " slot_index INTEGER NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1,"
              + " purchase_log_id INTEGER)");
      st.execute(
          "CREATE TABLE cash_purchase_log ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER NOT NULL,"
              + " character_id INTEGER NOT NULL, product_id TEXT NOT NULL,"
              + " price_point INTEGER NOT NULL, cash_point_after INTEGER NOT NULL,"
              + " result TEXT NOT NULL, at TEXT)");
      st.execute(
          "CREATE TABLE p12_cashshop_coupon ("
              + "coupon_id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " target_oid_product INTEGER NOT NULL DEFAULT 0, discount_rate INTEGER NOT NULL DEFAULT 0,"
              + " expires_at INTEGER NOT NULL DEFAULT 0, status TEXT NOT NULL DEFAULT 'AVAILABLE',"
              + " used_at INTEGER NOT NULL DEFAULT 0, used_oid_product INTEGER NOT NULL DEFAULT 0)");

      st.execute(
          "INSERT INTO account(id, login, cash_point, bound_cash_point) VALUES("
              + ACCOUNT_ID + ", '" + OWNER_LOGIN + "', " + INITIAL_CASH + ", 0)");
      st.execute(
          "INSERT INTO game_character(id, account_id, class_id, level, gold, delete_at) VALUES("
              + CHAR_MAIN + ", " + ACCOUNT_ID + ", 1, 70, 0, NULL)");
      st.execute(
          "INSERT INTO game_character(id, account_id, class_id, level, gold, delete_at) VALUES("
              + CHAR_ALT + ", " + ACCOUNT_ID + ", 1, 70, 0, NULL)");
      st.execute(
          "INSERT INTO game_character(id, account_id, class_id, level, gold, delete_at) VALUES("
              + CHAR_LOW_LEVEL + ", " + ACCOUNT_ID + ", 1, 1, 0, NULL)");

      // 1. Global limited stock (limit_product_count=1)
      st.execute(
          "INSERT INTO cash_product(product_id, oid_product, item_row_id, item_id, category,"
              + " price_point, on_shelf, product_type, is_cash_usable, limit_product_count, sold_count)"
              + " VALUES('prod_limited_9001', " + OID_LIMITED + ", 5001, 'item_rare_5001', 'ITEM',"
              + " 1000, 1, 1, 1, 1, 0)");
      // 2. MEMBERSHIP product with item_row_id=0
      st.execute(
          "INSERT INTO cash_product(product_id, oid_product, item_row_id, item_id, category,"
              + " price_point, on_shelf, product_type, is_cash_usable)"
              + " VALUES('prod_membership_9002', " + OID_MEMBERSHIP + ", 0, '', 'MEMBERSHIP',"
              + " 2000, 1, 0, 1)");
      // 3. Level-restricted product (min_level=60)
      st.execute(
          "INSERT INTO cash_product(product_id, oid_product, item_row_id, item_id, category,"
              + " price_point, on_shelf, product_type, is_cash_usable, min_level)"
              + " VALUES('prod_lvl60_9003', " + OID_MIN_LEVEL_60 + ", 5003, 'item_lvl60_5003', 'ITEM',"
              + " 1000, 1, 1, 1, 60)");
      // 4. Purchase limit product (purchase_limit=1, account_max_quantity=1)
      st.execute(
          "INSERT INTO cash_product(product_id, oid_product, item_row_id, item_id, category,"
              + " price_point, on_shelf, product_type, is_cash_usable, purchase_limit, account_max_quantity)"
              + " VALUES('prod_limit_9004', " + OID_PURCHASE_LIMIT + ", 5004, 'item_limit_5004', 'ITEM',"
              + " 1000, 1, 1, 1, 1, 1)");
      // 5. Purchase cooldown product (purchase_interval=7 days)
      st.execute(
          "INSERT INTO cash_product(product_id, oid_product, item_row_id, item_id, category,"
              + " price_point, on_shelf, product_type, is_cash_usable, purchase_interval)"
              + " VALUES('prod_cooldown_9005', " + OID_COOLDOWN + ", 5005, 'item_cd_5005', 'ITEM',"
              + " 1000, 1, 1, 1, 7)");
    }
  }

  private static List<Long> seedCoupons(
      Database db, int characterId, long targetOid, int discountRate, int count) throws SQLException {
    List<Long> ids = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      ids.add(insertSingleCoupon(db, characterId, targetOid, discountRate));
    }
    return ids;
  }

  private static long insertSingleCoupon(
      Database db, int characterId, long targetOid, int discountRate) throws SQLException {
    String sql =
        "INSERT INTO p12_cashshop_coupon(character_id, target_oid_product, discount_rate, expires_at, status)"
            + " VALUES(?, ?, ?, 0, 'AVAILABLE')";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        Statement st = conn.createStatement()) {
      ps.setInt(1, characterId);
      ps.setLong(2, targetOid);
      ps.setInt(3, discountRate);
      ps.executeUpdate();
      try (ResultSet rs = st.executeQuery("SELECT last_insert_rowid()")) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private static int querySoldCount(Database db, String productId) throws SQLException {
    return queryInt(db, "SELECT sold_count FROM cash_product WHERE product_id = ?", productId);
  }

  private static int queryStorageCount(Database db, int characterId, String productId) throws SQLException {
    String sql = "SELECT COUNT(*) FROM character_cash_storage WHERE character_id = ? AND product_id = ?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, productId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long queryStorageItemRowId(Database db, int characterId, String productId) throws SQLException {
    String sql =
        "SELECT item_row_id FROM character_cash_storage WHERE character_id = ? AND product_id = ? LIMIT 1";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, productId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static long queryCash(Database db, long accountId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT cash_point FROM account WHERE id = ?")) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int queryVipCount(Database db, long accountId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM account_vip WHERE account_id = ?")) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int queryCouponCountByStatus(Database db, int characterId, String status) throws SQLException {
    String sql = "SELECT COUNT(*) FROM p12_cashshop_coupon WHERE character_id = ? AND status = ?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, status);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long queryPendingRebateSum(Database db, long accountId) throws SQLException {
    String sql =
        "SELECT COALESCE(SUM(rebate_points), 0) FROM p12_cashshop_point_ledger"
            + " WHERE account_id = ? AND status = 'PENDING'";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static int queryInt(Database db, String sql, String param) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L078_CouponCatalogRaceTest failed: " + label);
    }
  }

  private static void cleanupSqliteFiles(Path dbPath) {
    String base = dbPath.toString();
    for (String suffix : new String[] {"", "-wal", "-shm"}) {
      try {
        Files.deleteIfExists(Path.of(base + suffix));
      } catch (Exception ignored) {
        // Best-effort temp cleanup.
      }
    }
  }
}
