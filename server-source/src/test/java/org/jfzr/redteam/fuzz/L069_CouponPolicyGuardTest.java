// 【模块职责】L069 折扣券策略与库存防御胶囊专属渗透与回归测试，验证限量并发/连购、限购、冷却、等级、跨账号、非法 SKU、保管箱容量与正向持券下单。
// 【上游入口与下游输出】在隔离临时 SQLite 上构建与生产同构的 cash_product/p12_cashshop_coupon/cash_purchase_log/character_cash_storage 事务闭环，驱动 L069_CouponPolicyGuard 与 P12EconomyService。
// 【线程模型与不变量】单测独占临时 SQLite 并测试多线程并发争抢全服限量 SKU；所有拒绝路径必须保持余额、券状态、sold_count 与保管箱 0 漂移，退出时关闭批处理引擎并清理临时库。
// 【安全修改指南】执行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 后编译并运行 org.jfzr.redteam.fuzz.L069_CouponPolicyGuardTest。

package org.jfzr.redteam.fuzz;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.balance.SoloCatalogPolicy;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L069_CouponPolicyGuard;
import org.jfzr.session.Session;

/** Penetration and regression test suite for L069_CouponPolicyGuard. */
public final class L069_CouponPolicyGuardTest {
  private static final DateTimeFormatter LOG_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private static final LocalDateTime BASE_TIME = LocalDateTime.of(2026, 6, 15, 12, 0, 0);
  private static final Method QUERY_PRODUCT_DETAIL = lookupQueryProductDetail();

  private final Database db;
  private final P12WaveStateDao dao;
  private int assertions;

  private L069_CouponPolicyGuardTest(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    seedSchemaAndFixtures();
    this.dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
  }

  public static void main(String[] args) throws Exception {
    Path dbFile = Files.createTempFile("l069-coupon-policy-guard-", ".db");
    try (Database database = new Database(dbFile.toString())) {
      L069_CouponPolicyGuardTest suite = new L069_CouponPolicyGuardTest(database);
      try {
        suite.runAll();
        System.out.println(
            "L069_CouponPolicyGuardTest PASS (" + suite.assertions + " assertions)");
      } finally {
        P12WaveRouter.shutdownBatchEngine(database);
      }
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
    }
  }

  private void runAll() throws Exception {
    testBaselineUnpatchedStockBypassRepro();
    testGlobalLimitedStockSequentialAndConcurrent();
    testCharacterAndAccountPurchaseLimits();
    testPurchaseCooldown();
    testLevelBoundaries();
    testCrossAccountSessionHijack();
    testNonStorageAndInvalidItemRowIdRejected();
    testCashStorageCapacityFullRejected();
    testNormalCouponPurchaseControl();
  }

  private void seedSchemaAndFixtures() throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      createCatalogAndCouponTables(st);
      seedAccountsAndCharacters(st);
      seedProducts(st);
    }
  }

  private void createCatalogAndCouponTables(Statement st) throws SQLException {
    st.execute(
        "CREATE TABLE IF NOT EXISTS cash_product ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, product_id TEXT NOT NULL UNIQUE,"
            + " item_row_id INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL DEFAULT '',"
            + " category TEXT NOT NULL DEFAULT 'CONSUME', sub_category TEXT NOT NULL DEFAULT '',"
            + " price_point INTEGER NOT NULL DEFAULT 100, discount_price INTEGER NOT NULL DEFAULT 0,"
            + " on_shelf INTEGER NOT NULL DEFAULT 1, purchase_limit INTEGER NOT NULL DEFAULT 0,"
            + " account_max_quantity INTEGER NOT NULL DEFAULT 0,"
            + " purchase_interval INTEGER NOT NULL DEFAULT 0,"
            + " oid_product INTEGER NOT NULL DEFAULT 0, product_name TEXT NOT NULL DEFAULT '',"
            + " item_count INTEGER NOT NULL DEFAULT 1, usable_class INTEGER NOT NULL DEFAULT 0,"
            + " min_level INTEGER NOT NULL DEFAULT 0, max_level INTEGER NOT NULL DEFAULT 0,"
            + " is_cash_usable INTEGER NOT NULL DEFAULT 1, product_type INTEGER NOT NULL DEFAULT 1,"
            + " limit_product_count INTEGER NOT NULL DEFAULT 0,"
            + " sold_count INTEGER NOT NULL DEFAULT 0, is_buyable_vip INTEGER NOT NULL DEFAULT 0)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS character_cash_storage ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
            + " item_row_id INTEGER NOT NULL, item_id TEXT, product_id TEXT,"
            + " status TEXT NOT NULL DEFAULT 'STORED', tab TEXT NOT NULL DEFAULT 'PURCHASE',"
            + " slot_index INTEGER NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1,"
            + " purchase_log_id INTEGER)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS cash_purchase_log ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER, character_id INTEGER,"
            + " product_id TEXT, price_point INTEGER, cash_point_after INTEGER,"
            + " result TEXT, at TEXT DEFAULT CURRENT_TIMESTAMP)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS p12_cashshop_coupon ("
            + "coupon_id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
            + " target_oid_product INTEGER NOT NULL DEFAULT 0,"
            + " discount_rate INTEGER NOT NULL DEFAULT 0, expires_at INTEGER NOT NULL DEFAULT 0,"
            + " status TEXT NOT NULL DEFAULT 'AVAILABLE', used_at INTEGER NOT NULL DEFAULT 0,"
            + " used_oid_product INTEGER NOT NULL DEFAULT 0)");
  }

  private void seedAccountsAndCharacters(Statement st) throws SQLException {
    for (int id = 1; id <= 10; id++) {
      st.execute(
          "INSERT INTO account(id, login, cash_point) VALUES("
              + id + ", 'l069_user_" + id + "', 10000)");
    }
    insertCharacter(st, 301, 1, 0, "BaselineAttacker", 1, 50);
    insertCharacter(st, 302, 2, 0, "StockBuyer", 1, 50);
    insertCharacter(st, 303, 3, 0, "AcctCharA", 1, 50);
    insertCharacter(st, 304, 3, 1, "AcctCharB", 1, 50);
    insertCharacter(st, 305, 4, 0, "CooldownBuyer", 1, 50);
    insertCharacter(st, 306, 5, 0, "Level29Char", 1, 29);
    insertCharacter(st, 307, 5, 1, "Level30Char", 1, 30);
    insertCharacter(st, 308, 5, 2, "Level60Char", 1, 60);
    insertCharacter(st, 309, 5, 3, "Level61Char", 1, 61);
    insertCharacter(st, 310, 6, 0, "VictimOwner", 1, 50);
    insertCharacter(st, 311, 7, 0, "SkuFilterChar", 1, 50);
    insertCharacter(st, 312, 8, 0, "FullStorageChar", 1, 10);
    insertCharacter(st, 313, 9, 0, "NormalBuyer", 1, 50);
    for (int i = 0; i < 6; i++) {
      insertCharacter(st, 401 + i, 10, i, "RaceBuyer" + i, 1, 50);
    }
  }

  private void insertCharacter(
      Statement st, int charId, long accountId, int slot, String name, int classId, int level)
      throws SQLException {
    st.execute(
        "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold)"
            + " VALUES(" + charId + "," + accountId + "," + slot + ",'" + name + "',"
            + classId + "," + level + ",1000)");
  }

  private void seedProducts(Statement st) throws SQLException {
    insertProduct(st, "sku_base_lim1", 70001, 50001, "item_base_lim1", "CONSUME", 500, 0, 0, 0, 0, 0, 1, 1);
    insertProduct(st, "sku_seq_lim1", 70002, 50002, "item_seq_lim1", "CONSUME", 500, 0, 0, 0, 0, 0, 1, 1);
    insertProduct(st, "sku_race_lim2", 70003, 50003, "item_race_lim2", "CONSUME", 500, 0, 0, 0, 0, 0, 1, 2);
    insertProduct(st, "sku_char_lim1", 70004, 50004, "item_char_lim1", "CONSUME", 400, 1, 0, 0, 0, 0, 1, 0);
    insertProduct(st, "sku_acct_lim1", 70005, 50005, "item_acct_lim1", "CONSUME", 400, 0, 1, 0, 0, 0, 1, 0);
    insertProduct(st, "sku_cooldown3d", 70006, 50006, "item_cd3d", "CONSUME", 400, 0, 0, 3, 0, 0, 1, 0);
    insertProduct(st, "sku_lvl_30_60", 70007, 50007, "item_lvl", "CONSUME", 400, 0, 0, 0, 30, 60, 1, 0);
    insertProduct(st, "sku_membership", 70008, 50008, "item_vip", "MEMBERSHIP", 1000, 0, 0, 0, 0, 0, 1, 0);
    insertProduct(st, "sku_battlepass", 70009, 50009, "item_bp", "BATTLE_PASS", 1000, 0, 0, 0, 0, 0, 1, 0);
    insertProduct(st, "sku_bad_type", 70010, 50010, "item_type2", "CONSUME", 400, 0, 0, 0, 0, 0, 2, 0);
    insertProduct(st, "sku_zero_row", 70011, 0, "item_zero", "CONSUME", 400, 0, 0, 0, 0, 0, 1, 0);
    insertProduct(st, "sku_neg_row", 70012, -5, "item_neg", "CONSUME", 400, 0, 0, 0, 0, 0, 1, 0);
    insertProduct(st, "sku_normal_ok", 70013, 77001, "item_normal_ok", "CONSUME", 500, 0, 0, 0, 0, 0, 1, 10);
  }

  private void insertProduct(
      Statement st,
      String productId,
      long oid,
      long itemRowId,
      String itemId,
      String category,
      int price,
      int charLimit,
      int acctLimit,
      int intervalDays,
      int minLevel,
      int maxLevel,
      int productType,
      int globalLimit)
      throws SQLException {
    st.execute(
        "INSERT INTO cash_product(product_id, oid_product, item_row_id, item_id, category,"
            + " price_point, purchase_limit, account_max_quantity, purchase_interval,"
            + " min_level, max_level, product_type, limit_product_count, sold_count)"
            + " VALUES('" + productId + "'," + oid + "," + itemRowId + ",'" + itemId + "','"
            + category + "'," + price + "," + charLimit + "," + acctLimit + "," + intervalDays
            + "," + minLevel + "," + maxLevel + "," + productType + "," + globalLimit + ",0)");
  }

  private void testBaselineUnpatchedStockBypassRepro() throws Exception {
    long c1 = insertCoupon(301, 0L, 20);
    long c2 = insertCoupon(301, 0L, 20);
    Session attacker = sessionFor(1, "l069_user_1", 301);
    Map<String, Object> r1 = sendUseCoupon0xE700(301, attacker, c1, 70001L);
    Map<String, Object> r2 = sendUseCoupon0xE700(301, attacker, c2, 70001L);
    check(Integer.valueOf(0).equals(r1.get("Result")), "unpatched 0xE700 accepts 1st purchase");
    check(
        Integer.valueOf(0).equals(r2.get("Result")),
        "unpatched 0xE700 allows 2nd purchase on limit_product_count=1 SKU");
    check(
        queryInt("SELECT sold_count FROM cash_product WHERE product_id='sku_base_lim1'") == 0,
        "unpatched 0xE700 never incremented sold_count");
  }

  private void testGlobalLimitedStockSequentialAndConcurrent() throws Exception {
    long c1 = insertCoupon(302, 0L, 20);
    long c2 = insertCoupon(302, 0L, 20);
    check(
        redeemGuarded(302, "l069_user_2", c1, 70002L, BASE_TIME),
        "guarded 1st purchase on limit_product_count=1 succeeds");
    check(
        queryInt("SELECT sold_count FROM cash_product WHERE product_id='sku_seq_lim1'") == 1,
        "sold_count incremented to 1 after 1st purchase");
    check(
        !redeemGuarded(302, "l069_user_2", c2, 70002L, BASE_TIME),
        "guarded 2nd purchase on sold-out SKU rejected");
    check(
        queryInt("SELECT sold_count FROM cash_product WHERE product_id='sku_seq_lim1'") == 1,
        "sold_count stayed 1 after rejection");
    check(
        queryInt("SELECT cash_point FROM account WHERE id=2") == 9600,
        "cash_point untouched on sold-out rejection");
    check(
        "AVAILABLE".equals(queryString("SELECT status FROM p12_cashshop_coupon WHERE coupon_id=" + c2)),
        "2nd coupon remains AVAILABLE after sold-out rejection");

    List<Long> raceCoupons = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      raceCoupons.add(insertCoupon(401 + i, 0L, 20));
    }
    ExecutorService pool = Executors.newFixedThreadPool(6);
    CountDownLatch ready = new CountDownLatch(6);
    CountDownLatch go = new CountDownLatch(1);
    List<Future<Boolean>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < 6; i++) {
        final int charId = 401 + i;
        final long couponId = raceCoupons.get(i);
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  go.await(5, TimeUnit.SECONDS);
                  return redeemGuarded(charId, "l069_user_10", couponId, 70003L, BASE_TIME);
                }));
      }
      check(ready.await(5, TimeUnit.SECONDS), "all 6 concurrent coupon threads ready");
      go.countDown();
      int succeeded = 0;
      for (Future<Boolean> future : futures) {
        if (Boolean.TRUE.equals(future.get(10, TimeUnit.SECONDS))) {
          succeeded++;
        }
      }
      check(succeeded == 2, "concurrent limit_product_count=2 allows exactly 2 purchases");
      check(
          queryInt("SELECT sold_count FROM cash_product WHERE product_id='sku_race_lim2'") == 2,
          "concurrent sold_count strictly equals 2");
      check(
          queryInt("SELECT cash_point FROM account WHERE id=10") == 9200,
          "concurrent cash_point deducted exactly twice (800)");
      check(
          queryInt(
                  "SELECT COUNT(*) FROM p12_cashshop_coupon"
                      + " WHERE character_id BETWEEN 401 AND 406 AND status='USED'")
              == 2,
          "concurrently exactly 2 coupons marked USED");
      check(
          queryInt(
                  "SELECT COUNT(*) FROM p12_cashshop_coupon"
                      + " WHERE character_id BETWEEN 401 AND 406 AND status='AVAILABLE'")
              == 4,
          "concurrently 4 rejected coupons remain AVAILABLE");
    } finally {
      pool.shutdownNow();
    }
  }

  private void testCharacterAndAccountPurchaseLimits() throws Exception {
    long c1 = insertCoupon(303, 70004L, 10);
    long c2 = insertCoupon(303, 70004L, 10);
    check(
        redeemGuarded(303, "l069_user_3", c1, 70004L, BASE_TIME),
        "character limit=1 first purchase succeeds");
    int cashAfterFirst = queryInt("SELECT cash_point FROM account WHERE id=3");
    check(
        !redeemGuarded(303, "l069_user_3", c2, 70004L, BASE_TIME),
        "character limit=1 second purchase rejected");
    check(
        queryInt("SELECT cash_point FROM account WHERE id=3") == cashAfterFirst,
        "cash_point 0 drift on character limit rejection");
    check(
        "AVAILABLE".equals(queryString("SELECT status FROM p12_cashshop_coupon WHERE coupon_id=" + c2)),
        "coupon remains AVAILABLE on character limit rejection");

    long a1 = insertCoupon(303, 70005L, 10);
    long a2 = insertCoupon(304, 70005L, 10);
    check(
        redeemGuarded(303, "l069_user_3", a1, 70005L, BASE_TIME),
        "account limit=1 first purchase by CharA succeeds");
    int cashBeforeCharB = queryInt("SELECT cash_point FROM account WHERE id=3");
    check(
        !redeemGuarded(304, "l069_user_3", a2, 70005L, BASE_TIME),
        "account limit=1 second purchase by sibling CharB rejected");
    check(
        queryInt("SELECT cash_point FROM account WHERE id=3") == cashBeforeCharB,
        "cash_point 0 drift on account limit rejection");
    check(
        "AVAILABLE".equals(queryString("SELECT status FROM p12_cashshop_coupon WHERE coupon_id=" + a2)),
        "sibling coupon remains AVAILABLE on account limit rejection");
  }

  private void testPurchaseCooldown() throws Exception {
    long c1 = insertCoupon(305, 70006L, 25);
    long c2 = insertCoupon(305, 70006L, 25);
    long c3 = insertCoupon(305, 70006L, 25);
    check(
        redeemGuarded(305, "l069_user_4", c1, 70006L, BASE_TIME),
        "cooldown SKU first purchase succeeds");
    int cashAfterFirst = queryInt("SELECT cash_point FROM account WHERE id=4");
    check(
        !redeemGuarded(305, "l069_user_4", c2, 70006L, BASE_TIME.plusDays(2)),
        "cooldown SKU purchase at +2d rejected");
    check(
        queryInt("SELECT cash_point FROM account WHERE id=4") == cashAfterFirst,
        "cash_point 0 drift during cooldown rejection");
    check(
        "AVAILABLE".equals(queryString("SELECT status FROM p12_cashshop_coupon WHERE coupon_id=" + c2)),
        "coupon remains AVAILABLE during cooldown rejection");
    check(
        redeemGuarded(305, "l069_user_4", c3, 70006L, BASE_TIME.plusDays(3)),
        "cooldown SKU purchase at +3d unlock succeeds");
  }

  private void testLevelBoundaries() throws Exception {
    long c29 = insertCoupon(306, 70007L, 10);
    long c30 = insertCoupon(307, 70007L, 10);
    long c60 = insertCoupon(308, 70007L, 10);
    long c61 = insertCoupon(309, 70007L, 10);
    int initialCash = queryInt("SELECT cash_point FROM account WHERE id=5");
    check(
        !redeemGuarded(306, "l069_user_5", c29, 70007L, BASE_TIME),
        "level 29 below min_level=30 rejected");
    check(
        !redeemGuarded(309, "l069_user_5", c61, 70007L, BASE_TIME),
        "level 61 above max_level=60 rejected");
    check(
        queryInt("SELECT cash_point FROM account WHERE id=5") == initialCash,
        "cash_point 0 drift on level boundary rejections");
    check(
        "AVAILABLE".equals(queryString("SELECT status FROM p12_cashshop_coupon WHERE coupon_id=" + c29))
            && "AVAILABLE".equals(
                queryString("SELECT status FROM p12_cashshop_coupon WHERE coupon_id=" + c61)),
        "rejected level boundary coupons remain AVAILABLE");
    check(
        redeemGuarded(307, "l069_user_5", c30, 70007L, BASE_TIME),
        "level 30 exact min_level accepted");
    check(
        redeemGuarded(308, "l069_user_5", c60, 70007L, BASE_TIME),
        "level 60 exact max_level accepted");
  }

  private void testCrossAccountSessionHijack() throws Exception {
    long c1 = insertCoupon(310, 70013L, 20);
    int soldBefore = queryInt("SELECT sold_count FROM cash_product WHERE product_id='sku_normal_ok'");
    check(
        !redeemGuarded(310, "l069_attacker_session", c1, 70013L, BASE_TIME),
        "cross-account expectedAccount rejected");
    check(
        queryInt("SELECT cash_point FROM account WHERE id=6") == 10000,
        "victim cash_point untouched on cross-account rejection");
    check(
        "AVAILABLE".equals(queryString("SELECT status FROM p12_cashshop_coupon WHERE coupon_id=" + c1)),
        "victim coupon untouched on cross-account rejection");
    check(
        queryInt("SELECT sold_count FROM cash_product WHERE product_id='sku_normal_ok'") == soldBefore,
        "sold_count untouched on cross-account rejection");
  }

  private void testNonStorageAndInvalidItemRowIdRejected() throws Exception {
    long[] invalidOids = new long[] {70008L, 70009L, 70010L, 70011L, 70012L};
    int initialCash = queryInt("SELECT cash_point FROM account WHERE id=7");
    for (long oid : invalidOids) {
      long couponId = insertCoupon(311, 0L, 20);
      check(
          !redeemGuarded(311, "l069_user_7", couponId, oid, BASE_TIME),
          "non-storage or invalid item_row_id SKU rejected: oid=" + oid);
      check(
          "AVAILABLE".equals(
              queryString("SELECT status FROM p12_cashshop_coupon WHERE coupon_id=" + couponId)),
          "coupon remains AVAILABLE for rejected SKU oid=" + oid);
    }
    check(
        queryInt("SELECT cash_point FROM account WHERE id=7") == initialCash,
        "cash_point 0 drift across all invalid SKU rejections");
    check(
        queryInt("SELECT COUNT(*) FROM character_cash_storage WHERE character_id=311") == 0,
        "no storage row written for membership or invalid item_row_id SKUs");
  }

  private void testCashStorageCapacityFullRejected() throws Exception {
    int cap = SoloCatalogPolicy.storage(FeatureConfig.STORAGE_CAP, 10);
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_cash_storage(character_id,item_row_id,item_id,product_id,"
                    + "status,tab,slot_index,stack_count)"
                    + " VALUES(312,99001,'filler','filler','STORED','PURCHASE',?,1)")) {
      for (int i = 0; i < cap; i++) {
        ps.setInt(1, i);
        ps.addBatch();
      }
      ps.executeBatch();
    }
    long c1 = insertCoupon(312, 70013L, 20);
    int soldBefore = queryInt("SELECT sold_count FROM cash_product WHERE product_id='sku_normal_ok'");
    check(
        !redeemGuarded(312, "l069_user_8", c1, 70013L, BASE_TIME),
        "coupon purchase rejected when cash storage is full");
    check(
        queryInt("SELECT cash_point FROM account WHERE id=8") == 10000,
        "cash_point untouched when storage full");
    check(
        "AVAILABLE".equals(queryString("SELECT status FROM p12_cashshop_coupon WHERE coupon_id=" + c1)),
        "coupon remains AVAILABLE when storage full");
    check(
        queryInt("SELECT sold_count FROM cash_product WHERE product_id='sku_normal_ok'") == soldBefore,
        "sold_count untouched when storage full");
  }

  private void testNormalCouponPurchaseControl() throws Exception {
    long c1 = insertCoupon(313, 0L, 20);
    int soldBefore = queryInt("SELECT sold_count FROM cash_product WHERE product_id='sku_normal_ok'");
    check(
        redeemGuarded(313, "l069_user_9", c1, 70013L, BASE_TIME),
        "normal valid coupon purchase succeeds");
    check(
        queryInt("SELECT cash_point FROM account WHERE id=9") == 9600,
        "normal 20% discount deducted 400 cash from 500 price");
    check(
        "USED".equals(queryString("SELECT status FROM p12_cashshop_coupon WHERE coupon_id=" + c1)),
        "normal coupon marked USED");
    check(
        queryInt("SELECT sold_count FROM cash_product WHERE product_id='sku_normal_ok'")
            == soldBefore + 1,
        "normal purchase incremented sold_count by 1");
    check(
        queryInt(
                "SELECT item_row_id FROM character_cash_storage"
                    + " WHERE character_id=313 AND product_id='sku_normal_ok'")
            == 77001,
        "storage row delivered exact product item_row_id=77001");
    check(
        queryInt(
                "SELECT COUNT(*) FROM cash_purchase_log"
                    + " WHERE character_id=313 AND product_id='sku_normal_ok' AND result='OK'")
            == 1,
        "cash_purchase_log recorded OK purchase");
  }

  private boolean redeemGuarded(
      int characterId, String expectedAccount, long couponId, long targetOid, LocalDateTime now) {
    try {
      return dao.runAtomic(
          true,
          conn -> redeemGuardedInTx(conn, characterId, expectedAccount, couponId, targetOid, now));
    } catch (BusinessRejectionException rejected) {
      return false;
    }
  }

  private boolean redeemGuardedInTx(
      Connection conn,
      int characterId,
      String expectedAccount,
      long couponId,
      long targetOid,
      LocalDateTime now)
      throws SQLException {
    long[] coupon = loadCoupon(conn, characterId, couponId);
    long effectiveOid = targetOid > 0L ? targetOid : coupon[0];
    int discountRate = (int) coupon[1];
    long accountId = queryAccountId(conn, characterId);
    FeatureDb.Product product = invokeQueryProductDetail(conn, accountId, 1, effectiveOid);
    L069_CouponPolicyGuard.validateCouponPurchaseInTx(
        conn, characterId, expectedAccount, product, now);
    long discountedPrice = Math.max(1L, ((long) product.price() * (100L - discountRate)) / 100L);
    long balanceAfter = debitCash(conn, accountId, discountedPrice);
    markCouponUsed(conn, characterId, couponId, effectiveOid);
    long itemRowId =
        L069_CouponPolicyGuard.reserveStockAndRequireDeliverableItemRowIdInTx(
            conn, characterId, product);
    deliverStorageRow(conn, characterId, itemRowId, product);
    insertPurchaseLog(conn, accountId, characterId, product.productId(), discountedPrice, balanceAfter, now);
    return true;
  }

  private long[] loadCoupon(Connection conn, int characterId, long couponId) throws SQLException {
    String sql =
        "SELECT target_oid_product, discount_rate, status FROM p12_cashshop_coupon"
            + " WHERE coupon_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, couponId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next() || !"AVAILABLE".equals(rs.getString(3))) {
          throw new BusinessRejectionException("Coupon unavailable");
        }
        return new long[] {rs.getLong(1), rs.getInt(2)};
      }
    }
  }

  private long queryAccountId(Connection conn, int characterId) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT account_id FROM game_character WHERE id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Character not found");
        }
        return rs.getLong(1);
      }
    }
  }

  private long debitCash(Connection conn, long accountId, long amount) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "UPDATE account SET cash_point=cash_point-? WHERE id=? AND cash_point>=?")) {
      ps.setLong(1, amount);
      ps.setLong(2, accountId);
      ps.setLong(3, amount);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("Insufficient cash");
      }
    }
    try (PreparedStatement ps = conn.prepareStatement("SELECT cash_point FROM account WHERE id=?")) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private void markCouponUsed(Connection conn, int characterId, long couponId, long effectiveOid)
      throws SQLException {
    String sql =
        "UPDATE p12_cashshop_coupon SET status='USED', used_at=?, used_oid_product=?"
            + " WHERE coupon_id=? AND character_id=? AND status='AVAILABLE'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, System.currentTimeMillis());
      ps.setLong(2, effectiveOid);
      ps.setLong(3, couponId);
      ps.setInt(4, characterId);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("Coupon already used");
      }
    }
  }

  private void deliverStorageRow(
      Connection conn, int characterId, long itemRowId, FeatureDb.Product product)
      throws SQLException {
    String sql =
        "INSERT INTO character_cash_storage(character_id,item_row_id,item_id,product_id,"
            + "status,tab,slot_index,stack_count)"
            + " VALUES(?,?,?,?,'STORED','PURCHASE',0,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setLong(2, itemRowId);
      ps.setString(3, product.itemId());
      ps.setString(4, product.productId());
      ps.setInt(5, product.itemCount());
      ps.executeUpdate();
    }
  }

  private void insertPurchaseLog(
      Connection conn,
      long accountId,
      int characterId,
      String productId,
      long price,
      long balanceAfter,
      LocalDateTime now)
      throws SQLException {
    String sql =
        "INSERT INTO cash_purchase_log(account_id,character_id,product_id,price_point,"
            + "cash_point_after,result,at) VALUES(?,?,?,?,?,'OK',?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setInt(2, characterId);
      ps.setString(3, productId);
      ps.setLong(4, price);
      ps.setLong(5, balanceAfter);
      ps.setString(6, LOG_TS.format(now));
      ps.executeUpdate();
    }
  }

  private Map<String, Object> sendUseCoupon0xE700(
      int characterId, Session session, long couponId, long targetOid) {
    PacketWriter writer = new PacketWriter();
    writer.u64(couponId);
    writer.u32(targetOid);
    Packet pkt = new Packet(P12EconomyService.OP_CASHSHOP_USE_COUPON, writer.toByteArray());
    Map<String, Object> out = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, characterId, session, "CashShopSystem", pkt, out);
    return out;
  }

  private Session sessionFor(long accountId, String login, int charId) {
    Session session = new Session("l069-coupon-" + charId, null, null);
    session.accountId(accountId);
    session.account(login);
    session.characterId(charId);
    return session;
  }

  private long insertCoupon(int characterId, long targetOid, int discountRate) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO p12_cashshop_coupon(character_id,target_oid_product,discount_rate,"
                    + "expires_at,status) VALUES(?,?,?,0,'AVAILABLE')",
                Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, characterId);
      ps.setLong(2, targetOid);
      ps.setInt(3, discountRate);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        keys.next();
        return keys.getLong(1);
      }
    }
  }

  private int queryInt(String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private String queryString(String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : "";
    }
  }

  private void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }

  private static Method lookupQueryProductDetail() {
    try {
      Class<?> cls = Class.forName("org.jfzr.feature.CashCatalogQueries");
      Method m = cls.getDeclaredMethod("queryProductDetail", Connection.class, long.class, int.class, long.class);
      m.setAccessible(true);
      return m;
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private static FeatureDb.Product invokeQueryProductDetail(
      Connection conn, long accountId, int roleClass, long oid) throws SQLException {
    try {
      return (FeatureDb.Product) QUERY_PRODUCT_DETAIL.invoke(null, conn, accountId, roleClass, oid);
    } catch (Exception e) {
      throw new SQLException("queryProductDetail failed", e);
    }
  }
}
