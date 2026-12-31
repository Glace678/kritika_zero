// 【模块职责】端到端回归商城折扣券入口的账号归属校验、钱包同步、完整商品策略、保管箱容量与全服库存原子预留。
// 【上游入口与下游输出】在隔离临时 SQLite 中调用 P12CashShop.handleCashShop 与 P12EntitlementTransactions.useDiscountCouponAtomic，验证余额、账本、返利、库存与回滚。
// 【线程模型与不变量】包含多线程并发争夺最后 1 件全服限量商品的竞态验证；所有失败必须完整回滚，不扣点券、不耗券、不写日志。
// 【安全修改指南】新增折扣券策略或价格校验后需同步在此补充正反回归用例并执行 build.py 与本测试。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.DayOfWeek;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class DiscountCouponPolicyStockRegression {
  private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm");

  private static void require(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      require(rs.next(), "expected row for: " + sql);
      return rs.getLong(1);
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  private static Session makeSession(String account, long accountId, int characterId) {
    Session session = new Session("coupon-test-" + account + "-" + characterId, null, Stage.GAME);
    session.account(account);
    session.accountId(accountId);
    session.characterId(characterId);
    return session;
  }

  private static Map<String, Object> useCouponViaHandler(
      P12WaveStateDao dao, Session session, int characterId, long couponId, long targetOid) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    byte[] body = new PacketWriter().u64(couponId).u32(targetOid).toByteArray();
    P12CashShop.handleCashShop(
        dao,
        characterId,
        session,
        P12EconomyService.OP_CASHSHOP_USE_COUPON,
        new Packet(P12EconomyService.OP_CASHSHOP_USE_COUPON, body),
        overrides);
    return overrides;
  }

  private static Database openTestDb(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    db.applySchema();
    try (Connection conn = db.open()) {
      try (Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + " character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0,"
                + " item_id TEXT NOT NULL, tab INTEGER NOT NULL DEFAULT 0,"
                + " slot_index INTEGER NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1,"
                + " equipped INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0)");
      }
      FeatureStorageLayout.createTables(conn);
      FeatureStorageLayout.addColumns(conn);
      try (Statement st = conn.createStatement()) {
        st.execute("ALTER TABLE cash_product ADD COLUMN min_level INTEGER NOT NULL DEFAULT 0");
        st.execute("ALTER TABLE cash_product ADD COLUMN max_level INTEGER NOT NULL DEFAULT 0");
        st.execute(
            "INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES"
                + "(1,'alice','',100000,0),"
                + "(2,'mallory','',100000,0)");
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) VALUES"
                + "(101,1,0,'AliceMain',1,40),"
                + "(102,1,1,'AliceAlt',1,40),"
                + "(201,2,0,'Mallory',1,40)");
      }
    }
    return db;
  }

  private static void insertCoupon(
      Database db, long couponId, int characterId, long targetOid, int discountRate)
      throws Exception {
    long futureMs = System.currentTimeMillis() + 86_400_000L;
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO p12_cashshop_coupon(coupon_id,character_id,target_oid_product,"
                    + "discount_rate,expires_at,status) VALUES(?,?,?,?,?,'AVAILABLE')")) {
      ps.setLong(1, couponId);
      ps.setInt(2, characterId);
      ps.setLong(3, targetOid);
      ps.setInt(4, discountRate);
      ps.setLong(5, futureMs);
      ps.executeUpdate();
    }
  }

  private static void insertProduct(
      Database db,
      String productId,
      long oid,
      long pricePoint,
      long discountPrice,
      int purchaseLimit,
      int accountMax,
      int purchaseInterval,
      int limitProductCount,
      int minLevel,
      int maxLevel,
      int buyableVip,
      String saleStart,
      String saleEnd,
      String limitWeek,
      String limitTime)
      throws Exception {
    String sql =
        "INSERT INTO cash_product(product_id,item_row_id,item_id,category,sub_category,price_point,"
            + "discount_price,on_shelf,purchase_limit,oid_product,product_name,item_count,"
            + "usable_class,account_max_quantity,purchase_interval,sale_period_start,"
            + "sale_period_end,is_cash_usable,product_type,limit_product_count,sold_count,"
            + "limit_week,limit_time,is_buyable_vip,min_level,max_level,memo,sort)"
            + " VALUES(?,1001,'ITEM_COUPON','CONSUME','',?,?,1,?,?,'CouponItem',1,0,?,?,?,?,1,1,?,0,?,?,?,?,?,'',0)";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, productId);
      ps.setLong(2, pricePoint);
      ps.setLong(3, discountPrice);
      ps.setInt(4, purchaseLimit);
      ps.setLong(5, oid);
      ps.setInt(6, accountMax);
      ps.setInt(7, purchaseInterval);
      ps.setString(8, saleStart);
      ps.setString(9, saleEnd);
      ps.setInt(10, limitProductCount);
      ps.setString(11, limitWeek);
      ps.setString(12, limitTime);
      ps.setInt(13, buyableVip);
      ps.setInt(14, minLevel);
      ps.setInt(15, maxLevel);
      ps.executeUpdate();
    }
  }

  private static void verifyOwnershipWalletSyncAndDoubleEntry(Database db, P12WaveStateDao dao)
      throws Exception {
    insertProduct(db, "prod_owner", 50001L, 1000L, 0L, 0, 0, 0, 10, 0, 0, 0, "", "", "", "");
    P12EntitlementTransactions.ensureCouponSchema(dao);
    insertCoupon(db, 1001L, 101, 50001L, 20);

    Session mallory = makeSession("mallory", 2L, 201);
    Session alice = makeSession("alice", 1L, 101);
    long aliceCashBefore = queryLong(db, "SELECT cash_point FROM account WHERE id=1");

    // Cross-account forged characterId (mallory session calling with alice's characterId 101)
    Map<String, Object> forged = useCouponViaHandler(dao, mallory, 101, 1001L, 50001L);
    require(Integer.valueOf(1).equals(forged.get("Result")), "cross-account coupon use rejected");
    require(!Boolean.TRUE.equals(forged.get(P12StockSaveBridge.STOCK_CASH_SYNC_KEY)),
        "rejected cross-account coupon must not set wallet sync");
    require("AVAILABLE".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=1001")),
        "rejected cross-account coupon remains AVAILABLE");
    require(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == aliceCashBefore,
        "rejected cross-account coupon zero debit");
    require(queryLong(db, "SELECT sold_count FROM cash_product WHERE product_id='prod_owner'") == 0L,
        "rejected cross-account coupon sold_count stays 0");

    // Legitimate owner purchase: 1000 * 80% = 800
    Map<String, Object> ok = useCouponViaHandler(dao, alice, 101, 1001L, 50001L);
    require(Integer.valueOf(0).equals(ok.get("Result")), "owner coupon use succeeds");
    require(Boolean.TRUE.equals(ok.get(P12StockSaveBridge.STOCK_CASH_SYNC_KEY)),
        "owner coupon use triggers markWalletSync");
    require("USED".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=1001")),
        "owner coupon marked USED");
    require(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == aliceCashBefore - 800L,
        "owner coupon debits exact discounted price 800");
    require(queryLong(db, "SELECT sold_count FROM cash_product WHERE product_id='prod_owner'") == 1L,
        "owner coupon increments sold_count to 1");
    require(queryLong(db, "SELECT COUNT(*) FROM cash_purchase_log WHERE character_id=101 AND product_id='prod_owner' AND result='OK'") == 1L,
        "owner coupon writes cash_purchase_log");
    require(queryLong(db, "SELECT SUM(delta_amount) FROM economy_cash_double_entry_journal") == 0L,
        "double-entry cash journal stays balanced");
    require(queryLong(db, "SELECT COUNT(*) FROM economy_cash_double_entry_journal WHERE source_account='account:1' AND delta_amount=-800") == 1L,
        "double-entry cash journal records exact -800 debit");
    long expectedRebate = P12EntitlementTransactions.computeRebatePoints(800L);
    require(queryLong(db, "SELECT rebate_points FROM p12_cashshop_point_ledger WHERE account_id=1 AND oid_product=50001") == expectedRebate,
        "point rebate matches discounted spend");
  }

  private static void verifyRoleAccountLimitsAndCooldown(Database db, P12WaveStateDao dao)
      throws Exception {
    Session aliceMain = makeSession("alice", 1L, 101);
    Session aliceAlt = makeSession("alice", 1L, 102);

    // 1. Role limit = 1
    insertProduct(db, "prod_role_lim", 50002L, 500L, 0L, 1, 0, 0, 10, 0, 0, 0, "", "", "", "");
    insertCoupon(db, 2001L, 101, 50002L, 20);
    insertCoupon(db, 2002L, 101, 50002L, 20);
    require(Integer.valueOf(0).equals(useCouponViaHandler(dao, aliceMain, 101, 2001L, 50002L).get("Result")),
        "first role-limited coupon purchase succeeds");
    long cashAfterFirst = queryLong(db, "SELECT cash_point FROM account WHERE id=1");
    require(Integer.valueOf(1).equals(useCouponViaHandler(dao, aliceMain, 101, 2002L, 50002L).get("Result")),
        "second role-limited coupon purchase rejected");
    require("AVAILABLE".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=2002")),
        "rejected role-limited coupon remains AVAILABLE");
    require(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashAfterFirst,
        "rejected role-limited coupon zero debit");
    require(queryLong(db, "SELECT sold_count FROM cash_product WHERE product_id='prod_role_lim'") == 1L,
        "rejected role-limited coupon leaves sold_count at 1");

    // 2. Account limit = 1 (AliceMain buys, AliceAlt blocked)
    insertProduct(db, "prod_acct_lim", 50003L, 500L, 0L, 0, 1, 0, 10, 0, 0, 0, "", "", "", "");
    insertCoupon(db, 2003L, 101, 50003L, 20);
    insertCoupon(db, 2004L, 102, 50003L, 20);
    require(Integer.valueOf(0).equals(useCouponViaHandler(dao, aliceMain, 101, 2003L, 50003L).get("Result")),
        "first account-limited coupon purchase succeeds");
    long cashAfterAcct = queryLong(db, "SELECT cash_point FROM account WHERE id=1");
    require(Integer.valueOf(1).equals(useCouponViaHandler(dao, aliceAlt, 102, 2004L, 50003L).get("Result")),
        "alt character rejected by account_max_quantity=1");
    require("AVAILABLE".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=2004")),
        "rejected account-limited coupon remains AVAILABLE");
    require(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashAfterAcct,
        "rejected account-limited coupon zero debit");

    // 3. Cooldown interval = 7 days
    insertProduct(db, "prod_cd_7d", 50004L, 500L, 0L, 0, 0, 7, 10, 0, 0, 0, "", "", "", "");
    insertCoupon(db, 2005L, 101, 50004L, 20);
    insertCoupon(db, 2006L, 101, 50004L, 20);
    require(Integer.valueOf(0).equals(useCouponViaHandler(dao, aliceMain, 101, 2005L, 50004L).get("Result")),
        "first 7d cooldown coupon purchase succeeds");
    long cashAfterCd = queryLong(db, "SELECT cash_point FROM account WHERE id=1");
    require(Integer.valueOf(1).equals(useCouponViaHandler(dao, aliceMain, 101, 2006L, 50004L).get("Result")),
        "repurchase within 7d cooldown rejected");
    require("AVAILABLE".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=2006")),
        "rejected cooldown coupon remains AVAILABLE");
    require(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashAfterCd,
        "rejected cooldown coupon zero debit");

    // Backdate purchase log by 8 days -> cooldown expires -> coupon succeeds
    String eightDaysAgo = DailyGrants.now().minusDays(8).format(TS);
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "UPDATE cash_purchase_log SET at=? WHERE character_id=101 AND product_id='prod_cd_7d'")) {
      ps.setString(1, eightDaysAgo);
      ps.executeUpdate();
    }
    require(Integer.valueOf(0).equals(useCouponViaHandler(dao, aliceMain, 101, 2006L, 50004L).get("Result")),
        "coupon purchase succeeds after 7d cooldown expires");
  }

  private static void verifyLevelVipAndSaleWindow(Database db, P12WaveStateDao dao)
      throws Exception {
    Session alice = makeSession("alice", 1L, 101);
    LocalDateTime now = DailyGrants.now();
    DayOfWeek otherDay = now.getDayOfWeek().plus(1);
    LocalTime offStart = now.toLocalTime().plusHours(2);
    LocalTime offEnd = offStart.plusMinutes(5);

    insertProduct(db, "prod_lvl", 50005L, 400L, 0L, 0, 0, 0, 0, 50, 60, 0, "", "", "", "");
    insertProduct(db, "prod_vip", 50006L, 400L, 0L, 0, 0, 0, 0, 0, 0, 1, "", "", "", "");
    insertProduct(db, "prod_expired", 50007L, 400L, 0L, 0, 0, 0, 0, 0, 0, 0,
        "2020-01-01 00:00:00", "2020-01-02 00:00:00", "", "");
    insertProduct(db, "prod_week", 50008L, 400L, 0L, 0, 0, 0, 0, 0, 0, 0,
        "", "", Integer.toString(otherDay.getValue()), "");
    insertProduct(db, "prod_time", 50009L, 400L, 0L, 0, 0, 0, 0, 0, 0, 0,
        "", "", "", offStart.format(HM) + "-" + offEnd.format(HM));

    insertCoupon(db, 3001L, 101, 50005L, 25);
    insertCoupon(db, 3002L, 101, 50006L, 25);
    insertCoupon(db, 3003L, 101, 50007L, 25);
    insertCoupon(db, 3004L, 101, 50008L, 25);
    insertCoupon(db, 3005L, 101, 50009L, 25);

    long cashBefore = queryLong(db, "SELECT cash_point FROM account WHERE id=1");
    require(Integer.valueOf(1).equals(useCouponViaHandler(dao, alice, 101, 3001L, 50005L).get("Result")),
        "level 40 rejected for min_level=50");
    exec(db, "UPDATE game_character SET level=70 WHERE id=101");
    require(Integer.valueOf(1).equals(useCouponViaHandler(dao, alice, 101, 3001L, 50005L).get("Result")),
        "level 70 rejected for max_level=60");
    require(Integer.valueOf(1).equals(useCouponViaHandler(dao, alice, 101, 3002L, 50006L).get("Result")),
        "non-VIP rejected for is_buyable_vip=1");
    require(Integer.valueOf(1).equals(useCouponViaHandler(dao, alice, 101, 3003L, 50007L).get("Result")),
        "expired sale_period rejected");
    require(Integer.valueOf(1).equals(useCouponViaHandler(dao, alice, 101, 3004L, 50008L).get("Result")),
        "non-matching limit_week rejected");
    require(Integer.valueOf(1).equals(useCouponViaHandler(dao, alice, 101, 3005L, 50009L).get("Result")),
        "non-matching limit_time rejected");
    require(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashBefore,
        "all policy rejections deduct zero cash");
    require(queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_coupon WHERE coupon_id BETWEEN 3001 AND 3005 AND status='AVAILABLE'") == 5L,
        "all policy rejections preserve AVAILABLE status");

    // Level 55 + active VIP -> succeed
    exec(db, "UPDATE game_character SET level=55 WHERE id=101");
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO account_vip(account_id,vip_point,vip_step,membership_expire) VALUES(1,100,2,?)")) {
      ps.setString(1, now.plusDays(1).format(TS));
      ps.executeUpdate();
    }
    require(Integer.valueOf(0).equals(useCouponViaHandler(dao, alice, 101, 3001L, 50005L).get("Result")),
        "level 55 succeeds for 50..60 product");
    require(Integer.valueOf(0).equals(useCouponViaHandler(dao, alice, 101, 3002L, 50006L).get("Result")),
        "active VIP succeeds for is_buyable_vip=1 product");
  }

  private static void verifyStorageCapAndPriceOverflow(Database db, P12WaveStateDao dao)
      throws Exception {
    Session aliceAlt = makeSession("alice", 1L, 102);

    // Price overflow and invalid discount rate
    insertProduct(db, "prod_huge", 50010L, Long.MAX_VALUE / 10L, 0L, 0, 0, 0, 10, 0, 0, 0, "", "", "", "");
    insertProduct(db, "prod_bad_disc", 50011L, 100L, 200L, 0, 0, 0, 10, 0, 0, 0, "", "", "", "");
    insertCoupon(db, 4001L, 102, 50010L, 10);
    insertCoupon(db, 4002L, 102, 50011L, 10);
    insertCoupon(db, 4003L, 102, 50001L, 105);
    long cashBefore = queryLong(db, "SELECT cash_point FROM account WHERE id=1");
    require(Integer.valueOf(1).equals(useCouponViaHandler(dao, aliceAlt, 102, 4001L, 50010L).get("Result")),
        "multiplication overflow rejected fail-closed");
    require(Integer.valueOf(1).equals(useCouponViaHandler(dao, aliceAlt, 102, 4002L, 50011L).get("Result")),
        "discount_price > price_point rejected fail-closed");
    require(Integer.valueOf(1).equals(useCouponViaHandler(dao, aliceAlt, 102, 4003L, 50001L).get("Result")),
        "discount_rate > 100 rejected fail-closed");
    require(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashBefore,
        "price/overflow rejections deduct zero cash");
    require(queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_coupon WHERE coupon_id BETWEEN 4001 AND 4003 AND status='AVAILABLE'") == 3L,
        "price/overflow rejections preserve AVAILABLE status");

    // Storage capacity limit (STORAGE_CAP)
    insertProduct(db, "prod_cap", 50012L, 100L, 0L, 0, 0, 0, 5, 0, 0, 0, "", "", "", "");
    insertCoupon(db, 4004L, 102, 50012L, 10);
    long existingStored =
        queryLong(db, "SELECT COUNT(*) FROM character_cash_storage WHERE character_id=102 AND status='STORED'");
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_cash_storage(character_id,item_row_id,item_id,product_id,"
                    + "status,tab,slot_index,stack_count) VALUES(102,1001,'FILL','fill','STORED','PURCHASE',?,1)")) {
      for (long i = existingStored; i < FeatureConfig.STORAGE_CAP; i++) {
        ps.setInt(1, (int) i + 100);
        ps.executeUpdate();
      }
    }
    require(Integer.valueOf(1).equals(useCouponViaHandler(dao, aliceAlt, 102, 4004L, 50012L).get("Result")),
        "full storage (STORAGE_CAP) rejects coupon purchase");
    require("AVAILABLE".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=4004")),
        "full storage preserves coupon AVAILABLE status");
    require(queryLong(db, "SELECT sold_count FROM cash_product WHERE product_id='prod_cap'") == 0L,
        "full storage does not increment sold_count");
    require(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashBefore,
        "full storage deducts zero cash");
  }

  private static void verifyGlobalStockAndConcurrency(Database db, P12WaveStateDao dao)
      throws Exception {
    Session alice = makeSession("alice", 1L, 101);
    Session mallory = makeSession("mallory", 2L, 201);

    // Sequential limit_product_count=1
    insertProduct(db, "prod_stock_seq", 50013L, 200L, 0L, 0, 0, 0, 1, 0, 0, 0, "", "", "", "");
    insertCoupon(db, 5001L, 101, 50013L, 50);
    insertCoupon(db, 5002L, 201, 50013L, 50);
    require(Integer.valueOf(0).equals(useCouponViaHandler(dao, alice, 101, 5001L, 50013L).get("Result")),
        "first sequential global-stock coupon succeeds");
    long malloryCashBefore = queryLong(db, "SELECT cash_point FROM account WHERE id=2");
    require(Integer.valueOf(1).equals(useCouponViaHandler(dao, mallory, 201, 5002L, 50013L).get("Result")),
        "second sequential global-stock coupon rejected as sold out");
    require("AVAILABLE".equals(queryString(db, "SELECT status FROM p12_cashshop_coupon WHERE coupon_id=5002")),
        "sold-out coupon stays AVAILABLE");
    require(queryLong(db, "SELECT cash_point FROM account WHERE id=2") == malloryCashBefore,
        "sold-out coupon deducts zero cash");
    require(queryLong(db, "SELECT sold_count FROM cash_product WHERE product_id='prod_stock_seq'") == 1L,
        "sold_count remains 1 after sold-out rejection");

    // Concurrent race on limit_product_count=1
    insertProduct(db, "prod_stock_race", 50014L, 200L, 0L, 0, 0, 0, 1, 0, 0, 0, "", "", "", "");
    int threads = 6;
    for (int i = 0; i < threads; i++) {
      insertCoupon(db, 6000L + i, 201, 50014L, 50);
    }
    long raceCashBefore = queryLong(db, "SELECT cash_point FROM account WHERE id=2");
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch go = new CountDownLatch(1);
    AtomicInteger wins = new AtomicInteger(0);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        final long cid = 6000L + i;
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  try {
                    go.await();
                  } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                  }
                  Map<String, Object> res = useCouponViaHandler(dao, mallory, 201, cid, 50014L);
                  if (Integer.valueOf(0).equals(res.get("Result"))) {
                    wins.incrementAndGet();
                  }
                }));
      }
      ready.await();
      go.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
    require(wins.get() == 1, "concurrent last-stock race allows exactly 1 winner, got " + wins.get());
    require(queryLong(db, "SELECT sold_count FROM cash_product WHERE product_id='prod_stock_race'") == 1L,
        "concurrent race leaves sold_count=1");
    require(queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_coupon WHERE coupon_id BETWEEN 6000 AND 6005 AND status='USED'") == 1L,
        "concurrent race consumes exactly 1 coupon");
    require(queryLong(db, "SELECT COUNT(*) FROM p12_cashshop_coupon WHERE coupon_id BETWEEN 6000 AND 6005 AND status='AVAILABLE'") == threads - 1,
        "concurrent race preserves remaining coupons AVAILABLE");
    require(queryLong(db, "SELECT cash_point FROM account WHERE id=2") == raceCashBefore - 100L,
        "concurrent race deducts exactly 1 discounted purchase (100)");
    require(queryLong(db, "SELECT COUNT(*) FROM cash_purchase_log WHERE product_id='prod_stock_race' AND result='OK'") == 1L,
        "concurrent race writes exactly 1 purchase log");
    require(queryLong(db, "SELECT COUNT(*) FROM character_cash_storage WHERE character_id=201 AND product_id='prod_stock_race' AND status='STORED'") == 1L,
        "concurrent race delivers exactly 1 storage item");
  }

  public static void main(String[] args) throws Exception {
    Path workDir = args.length > 0 ? Path.of(args[0]) : Files.createTempDirectory("coupon-policy-");
    Files.createDirectories(workDir);
    Database db = openTestDb(workDir.resolve("coupon-policy.sqlite"));
    P12WaveStateDao dao = new P12WaveStateDao(db);
    try {
      verifyOwnershipWalletSyncAndDoubleEntry(db, dao);
      verifyRoleAccountLimitsAndCooldown(db, dao);
      verifyLevelVipAndSaleWindow(db, dao);
      verifyStorageCapAndPriceOverflow(db, dao);
      verifyGlobalStockAndConcurrency(db, dao);
      System.out.println(
          "PASS DiscountCouponPolicyStockRegression (ownership, wallet sync, limits, cooldown, level/VIP/window, STORAGE_CAP, global stock, concurrency, overflow)");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
    }
  }
}
