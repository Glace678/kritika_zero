// 【模块职责】复现 L066 优惠券购买（0xE700）绕过限购、全服限量、冷却、等级门槛与非物品脏写漏洞，并验证 L066_CouponCatalogPolicyGuard 防线。
// 【上游入口与下游输出】在独立临时 SQLite 中驱动未接线 P12EntitlementTransactions.useDiscountCouponAtomic 基线与 L066_CouponCatalogPolicyGuard 守卫对比测试。
// 【线程模型与不变量】每次运行独占临时库并退出清理；覆盖跨账号越权、限购/限量/冷却/等级/非物品/容量上限拦截、旧库缺列兼容及合法优惠券成交。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 server-source/build.py 后以 JDK 21 编译执行本类，确保全部断言通过。

package org.jfzr.redteam.fuzz;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.redteam.guards.L066_CouponCatalogPolicyGuard;
import org.jfzr.redteam.guards.L066_CouponCatalogPolicyGuard.VerifiedCouponOffer;

/** Red-team exploit reproduction and guard verification suite for L066 (0xE700 coupon policy). */
public final class L066_CouponCatalogPolicyFuzzTest {
  private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private static final LocalDateTime FIXED_NOW = LocalDateTime.of(2027, 1, 1, 12, 0, 0);

  private static final long OID_LIMIT_ROLE = 660101L;
  private static final long OID_LIMIT_ACCOUNT = 660102L;
  private static final long OID_GLOBAL_STOCK = 660103L;
  private static final long OID_COOLDOWN = 660104L;
  private static final long OID_LEVEL_GATE = 660105L;
  private static final long OID_NON_ITEM = 660106L;
  private static final long OID_UNLIMITED_LEGIT = 660107L;
  private static final long OID_LIMITED_LEGIT = 660108L;

  private final Database db;
  private final P12WaveStateDao dao;
  private final Method baselineUseCoupon;
  private int assertions;

  private L066_CouponCatalogPolicyFuzzTest(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    initFeatureSchema();
    ensureCashProductLevelColumns();
    seedFixture();
    this.dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    Class<?> txClass = Class.forName("org.jfzr.feature.P12EntitlementTransactions");
    this.baselineUseCoupon =
        txClass.getDeclaredMethod(
            "useDiscountCouponAtomic", P12WaveStateDao.class, int.class, long.class, long.class);
    this.baselineUseCoupon.setAccessible(true);
  }

  private void initFeatureSchema() throws Exception {
    Class<?> layout = Class.forName("org.jfzr.feature.FeatureStorageLayout");
    Method createTables = layout.getDeclaredMethod("createTables", Connection.class);
    Method addColumns = layout.getDeclaredMethod("addColumns", Connection.class);
    createTables.setAccessible(true);
    addColumns.setAccessible(true);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0,"
              + " item_id TEXT NOT NULL, tab INTEGER NOT NULL DEFAULT 0,"
              + " slot_index INTEGER NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1,"
              + " equipped INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT,"
              + " InventoryTab TEXT, Name_cn TEXT, IconPath TEXT, IconPathByGrade_value TEXT,"
              + " EquipInfo_EquipPart TEXT)");
      createTables.invoke(null, conn);
      addColumns.invoke(null, conn);
    }
  }

  public static void main(String[] args) throws Exception {
    Path dbFile = Files.createTempFile("l066-coupon-policy-", ".db");
    try (Database database = new Database(dbFile.toString())) {
      L066_CouponCatalogPolicyFuzzTest suite = new L066_CouponCatalogPolicyFuzzTest(database);
      suite.runAll();
      P12WaveRouter.shutdownBatchEngine(database);
      System.out.println(
          "L066_CouponCatalogPolicyFuzzTest PASS (" + suite.assertions + " assertions)");
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
    }
  }

  private void runAll() throws Exception {
    testBaselineUnwired0xE700Bypasses();
    testGuardExpectedAccountOwnership();
    testGuardRoleAndAccountPurchaseLimits();
    testGuardGlobalStockAtomicAndUnlimited();
    testGuardPurchaseCooldown();
    testGuardLevelRangeAndLegacyMissingColumns();
    testGuardRejectsNonItemAndZeroItemRowId();
    testGuardStorageCapacityCap();
    testGuardedValidCouponPurchaseAndRollbackIsolation();
  }

  private void testBaselineUnwired0xE700Bypasses() throws Exception {
    // 1) Baseline bypasses purchase_limit
    insertOkPurchaseLog(1L, 101, "l066_limit_role", 100, FIXED_NOW.minusHours(1));
    long c1 = insertCoupon(101, OID_LIMIT_ROLE, 20);
    require(invokeBaselineCoupon(101, c1, OID_LIMIT_ROLE), "baseline bypasses role purchase_limit");

    // 2) Baseline bypasses global stock limit_product_count & does not increment sold_count
    int soldBefore = queryInt("SELECT sold_count FROM cash_product WHERE oid_product = " + OID_GLOBAL_STOCK);
    long c2 = insertCoupon(101, OID_GLOBAL_STOCK, 20);
    require(invokeBaselineCoupon(101, c2, OID_GLOBAL_STOCK), "baseline bypasses limit_product_count");
    int soldAfter = queryInt("SELECT sold_count FROM cash_product WHERE oid_product = " + OID_GLOBAL_STOCK);
    require(soldAfter == soldBefore, "baseline never increments sold_count");

    // 3) Baseline bypasses purchase_interval cooldown
    insertOkPurchaseLog(1L, 101, "l066_cooldown", 100, FIXED_NOW.minusHours(2));
    long c3 = insertCoupon(101, OID_COOLDOWN, 20);
    require(invokeBaselineCoupon(101, c3, OID_COOLDOWN), "baseline bypasses purchase_interval");

    // 4) Baseline bypasses min_level / max_level
    long c4 = insertCoupon(103, OID_LEVEL_GATE, 20); // char 103 is level 10, product requires 50..60
    require(invokeBaselineCoupon(103, c4, OID_LEVEL_GATE), "baseline bypasses min_level/max_level");

    // 5) Baseline allows non-item product_type=2 & item_row_id=0 and dirty-writes effectiveOid
    long c5 = insertCoupon(101, OID_NON_ITEM, 20);
    require(invokeBaselineCoupon(101, c5, OID_NON_ITEM), "baseline allows non-item product");
    int dirtyRows =
        queryInt(
            "SELECT COUNT(*) FROM character_cash_storage WHERE character_id = 101 AND item_row_id = "
                + OID_NON_ITEM);
    require(dirtyRows >= 1, "baseline wrote fallback effectiveOid as item_row_id into storage");
  }

  private void testGuardExpectedAccountOwnership() throws Exception {
    expectReject(
        "wrong expectedAccount rejected",
        () ->
            runGuardInTx(101, OID_UNLIMITED_LEGIT, "attacker_account", FIXED_NOW));
    VerifiedCouponOffer ok =
        runGuardInTx(101, OID_UNLIMITED_LEGIT, "acc_owner_1", FIXED_NOW);
    require(ok.accountId() == 1L, "matching expectedAccount allowed");
    require("l066_unlimited_legit".equals(ok.productId()), "verified productId matches");
  }

  private void testGuardRoleAndAccountPurchaseLimits() throws Exception {
    // Role 101 already has OK logs for l066_limit_role (purchase_limit = 1)
    expectReject(
        "role purchase_limit=1 rejected",
        () -> runGuardInTx(101, OID_LIMIT_ROLE, "acc_owner_1", FIXED_NOW));

    // Account 1 already buys l066_limit_account via char 101; char 102 on same account must be blocked
    insertOkPurchaseLog(1L, 101, "l066_limit_account", 100, FIXED_NOW.minusDays(2));
    expectReject(
        "account_max_quantity=1 rejected on sibling character",
        () -> runGuardInTx(102, OID_LIMIT_ACCOUNT, "acc_owner_1", FIXED_NOW));
  }

  private void testGuardGlobalStockAtomicAndUnlimited() throws Exception {
    // Product OID_GLOBAL_STOCK has limit_product_count=1, sold_count=0 (baseline did not increment it)
    int before = queryInt("SELECT sold_count FROM cash_product WHERE oid_product = " + OID_GLOBAL_STOCK);
    require(before == 0, "global stock starts at 0");
    VerifiedCouponOffer first =
        runGuardInTx(102, OID_GLOBAL_STOCK, "acc_owner_1", FIXED_NOW);
    require(first.soldCountAfter() == 1, "first guarded purchase increments sold_count to 1");
    int mid = queryInt("SELECT sold_count FROM cash_product WHERE oid_product = " + OID_GLOBAL_STOCK);
    require(mid == 1, "sold_count persisted as 1");

    // Second purchase must be rejected atomically
    expectReject(
        "sold out global stock rejected",
        () -> runGuardInTx(102, OID_GLOBAL_STOCK, "acc_owner_1", FIXED_NOW));
    int after = queryInt("SELECT sold_count FROM cash_product WHERE oid_product = " + OID_GLOBAL_STOCK);
    require(after == 1, "sold_count unchanged after sold-out rejection");

    // Unlimited product (limit_product_count = 0 or -1) must NOT be falsely blocked
    int unlimitedBefore =
        queryInt("SELECT sold_count FROM cash_product WHERE oid_product = " + OID_UNLIMITED_LEGIT);
    VerifiedCouponOffer unlim1 =
        runGuardInTx(102, OID_UNLIMITED_LEGIT, "acc_owner_1", FIXED_NOW);
    require(unlim1.soldCountAfter() == unlimitedBefore + 1, "unlimited product increments sold_count");
    try (Connection c = db.open(); Statement st = c.createStatement()) {
      st.execute(
          "UPDATE cash_product SET limit_product_count = -1 WHERE oid_product = "
              + OID_UNLIMITED_LEGIT);
    }
    VerifiedCouponOffer unlim2 =
        runGuardInTx(102, OID_UNLIMITED_LEGIT, "acc_owner_1", FIXED_NOW);
    require(unlim2.soldCountAfter() == unlimitedBefore + 2, "limit_product_count < 0 also treated as unlimited");
  }

  private void testGuardPurchaseCooldown() throws Exception {
    // Char 101 has OK purchase 2h ago; purchase_interval = 7 days
    expectReject(
        "active cooldown rejected",
        () -> runGuardInTx(101, OID_COOLDOWN, "acc_owner_1", FIXED_NOW));

    // 8 days later, cooldown expired -> allowed
    VerifiedCouponOffer afterCooldown =
        runGuardInTx(101, OID_COOLDOWN, "acc_owner_1", FIXED_NOW.plusDays(8));
    require(afterCooldown.oidProduct() == OID_COOLDOWN, "purchase allowed after cooldown expires");
  }

  private void testGuardLevelRangeAndLegacyMissingColumns() throws Exception {
    // OID_LEVEL_GATE requires level 50..60. Char 103 is level 10, char 104 is level 70, char 102 is level 55.
    expectReject(
        "below min_level rejected",
        () -> runGuardInTx(103, OID_LEVEL_GATE, "acc_owner_2", FIXED_NOW));
    expectReject(
        "above max_level rejected",
        () -> runGuardInTx(104, OID_LEVEL_GATE, "acc_owner_2", FIXED_NOW));
    VerifiedCouponOffer inRange =
        runGuardInTx(102, OID_LEVEL_GATE, "acc_owner_1", FIXED_NOW);
    require(inRange.minLevel() == 50 && inRange.maxLevel() == 60, "in-range level allowed");

    // Legacy SQLite fixture without min_level / max_level columns in cash_product
    Path legacyDb = Files.createTempFile("l066-legacy-schema-", ".db");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + legacyDb)) {
      conn.setAutoCommit(false);
      try (Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT NOT NULL, cash_point INTEGER NOT NULL)");
        st.execute(
            "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
                + " class_id INTEGER NOT NULL, level INTEGER NOT NULL, delete_at TEXT)");
        st.execute(
            "CREATE TABLE cash_product(product_id TEXT PRIMARY KEY, oid_product INTEGER NOT NULL,"
                + " item_row_id INTEGER NOT NULL, item_id TEXT NOT NULL, item_count INTEGER NOT NULL,"
                + " price_point INTEGER NOT NULL, discount_price INTEGER NOT NULL, on_shelf INTEGER NOT NULL,"
                + " is_cash_usable INTEGER NOT NULL, product_type INTEGER NOT NULL,"
                + " limit_product_count INTEGER NOT NULL, sold_count INTEGER NOT NULL)");
        st.execute(
            "CREATE TABLE character_cash_storage(id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + " character_id INTEGER NOT NULL, status TEXT NOT NULL)");
        st.execute("INSERT INTO account VALUES(1, 'legacy_user', 5000)");
        st.execute("INSERT INTO game_character VALUES(10, 1, 1, 5, NULL)");
        st.execute(
            "INSERT INTO cash_product VALUES('legacy_sku', 777001, 501, 'ITEM_LEGACY', 1,"
                + " 200, 0, 1, 1, 1, 0, 0)");
      }
      VerifiedCouponOffer legacyOffer =
          L066_CouponCatalogPolicyGuard.enforceAndReserveInTx(
              conn, 10, 777001L, "legacy_user", FIXED_NOW);
      conn.commit();
      require(legacyOffer.minLevel() == 0 && legacyOffer.maxLevel() == 0, "legacy schema defaults level to 0");
      require(legacyOffer.soldCountAfter() == 1, "legacy schema still reserves sold_count");
    } finally {
      Files.deleteIfExists(legacyDb);
    }
  }

  private void testGuardRejectsNonItemAndZeroItemRowId() throws Exception {
    expectReject(
        "non-item product_type=2 & item_row_id=0 rejected",
        () -> runGuardInTx(101, OID_NON_ITEM, "acc_owner_1", FIXED_NOW));
  }

  private void testGuardStorageCapacityCap() throws Exception {
    // Fill char 104 storage to FeatureConfig.STORAGE_CAP
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_cash_storage(character_id,item_row_id,item_id,product_id,status,tab,slot_index,stack_count)"
                    + " VALUES(104, 1001, 'ITEM_FILL', 'fill_sku', 'STORED', 'PURCHASE', ?, 1)")) {
      for (int i = 0; i < FeatureConfig.STORAGE_CAP; i++) {
        ps.setInt(1, i);
        ps.executeUpdate();
      }
    }
    expectReject(
        "storage at STORAGE_CAP rejected",
        () -> runGuardInTx(104, OID_UNLIMITED_LEGIT, "acc_owner_2", FIXED_NOW));
  }

  private void testGuardedValidCouponPurchaseAndRollbackIsolation() throws Exception {
    // Valid coupon purchase with guard + full transaction commit
    long validCoupon = insertCoupon(102, OID_LIMITED_LEGIT, 25);
    int cashBefore = queryInt("SELECT cash_point FROM account WHERE id = 1");
    int soldBefore = queryInt("SELECT sold_count FROM cash_product WHERE oid_product = " + OID_LIMITED_LEGIT);
    int storageBefore =
        queryInt("SELECT COUNT(*) FROM character_cash_storage WHERE character_id = 102 AND status = 'STORED'");

    dao.runAtomic(
        true,
        conn -> {
          VerifiedCouponOffer verified =
              L066_CouponCatalogPolicyGuard.enforceAndReserveInTx(
                  conn, 102, OID_LIMITED_LEGIT, "acc_owner_1", FIXED_NOW);
          long discounted = Math.max(1L, (verified.effectivePrice() * 75L) / 100L);
          try (PreparedStatement debit =
              conn.prepareStatement(
                  "UPDATE account SET cash_point = cash_point - ? WHERE id = ? AND cash_point >= ?")) {
            debit.setLong(1, discounted);
            debit.setLong(2, verified.accountId());
            debit.setLong(3, discounted);
            require(debit.executeUpdate() == 1, "debit cash_point");
          }
          try (PreparedStatement use =
              conn.prepareStatement(
                  "UPDATE p12_cashshop_coupon SET status = 'USED', used_oid_product = ?"
                      + " WHERE coupon_id = ? AND character_id = ? AND status = 'AVAILABLE'")) {
            use.setLong(1, verified.oidProduct());
            use.setLong(2, validCoupon);
            use.setInt(3, 102);
            require(use.executeUpdate() == 1, "mark coupon USED");
          }
          try (PreparedStatement deliver =
              conn.prepareStatement(
                  "INSERT INTO character_cash_storage(character_id,item_row_id,item_id,product_id,status,tab,slot_index,stack_count)"
                      + " VALUES(?, ?, ?, ?, 'STORED', 'PURCHASE', 1, ?)")) {
            deliver.setInt(1, 102);
            deliver.setLong(2, verified.itemRowId());
            deliver.setString(3, verified.itemId());
            deliver.setString(4, verified.productId());
            deliver.setInt(5, verified.itemCount());
            deliver.executeUpdate();
          }
          return true;
        });

    require(
        queryInt("SELECT cash_point FROM account WHERE id = 1") == cashBefore - 300,
        "valid coupon purchase deducted 25% discounted price (400 -> 300)");
    require(
        queryInt("SELECT sold_count FROM cash_product WHERE oid_product = " + OID_LIMITED_LEGIT)
            == soldBefore + 1,
        "valid coupon purchase incremented sold_count");
    require(
        queryInt("SELECT COUNT(*) FROM character_cash_storage WHERE character_id = 102 AND status = 'STORED'")
            == storageBefore + 1,
        "valid coupon purchase delivered item to character_cash_storage");
    require(
        "USED".equals(queryText("SELECT status FROM p12_cashshop_coupon WHERE coupon_id = " + validCoupon)),
        "coupon marked USED");

    // Now OID_LIMITED_LEGIT has limit_product_count=1 and sold_count=1; second attempt must roll back cleanly
    long secondCoupon = insertCoupon(102, OID_LIMITED_LEGIT, 25);
    expectReject(
        "second guarded coupon purchase on sold-out item rejected and rolled back",
        () -> runGuardInTx(102, OID_LIMITED_LEGIT, "acc_owner_1", FIXED_NOW));
    require(
        "AVAILABLE".equals(queryText("SELECT status FROM p12_cashshop_coupon WHERE coupon_id = " + secondCoupon)),
        "second coupon stays AVAILABLE after guard rejection");
  }

  private VerifiedCouponOffer runGuardInTx(
      int characterId, long oidProduct, String expectedAccount, LocalDateTime now) {
    return dao.runAtomic(
        true,
        conn ->
            L066_CouponCatalogPolicyGuard.enforceAndReserveInTx(
                conn, characterId, oidProduct, expectedAccount, now));
  }

  private boolean invokeBaselineCoupon(int characterId, long couponId, long targetOid)
      throws Exception {
    return Boolean.TRUE.equals(
        baselineUseCoupon.invoke(null, dao, characterId, couponId, targetOid));
  }

  private void ensureCashProductLevelColumns() throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      boolean hasMin = false;
      boolean hasMax = false;
      try (ResultSet rs = st.executeQuery("PRAGMA table_info(cash_product)")) {
        while (rs.next()) {
          String name = rs.getString("name");
          if ("min_level".equalsIgnoreCase(name)) {
            hasMin = true;
          } else if ("max_level".equalsIgnoreCase(name)) {
            hasMax = true;
          }
        }
      }
      if (!hasMin) {
        st.execute("ALTER TABLE cash_product ADD COLUMN min_level INTEGER NOT NULL DEFAULT 0");
      }
      if (!hasMax) {
        st.execute("ALTER TABLE cash_product ADD COLUMN max_level INTEGER NOT NULL DEFAULT 0");
      }
    }
  }

  private void seedFixture() throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point)"
              + " VALUES(1,'acc_owner_1','',50000,0),(2,'acc_owner_2','',50000,0)");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level)"
              + " VALUES(101,1,0,'Char101',1,55),"
              + "(102,1,1,'Char102',1,55),"
              + "(103,2,0,'CharLow',1,10),"
              + "(104,2,1,'CharHigh',1,70)");
      insertProduct(conn, "l066_limit_role", OID_LIMIT_ROLE, 1001, "ITEM_ROLE_LIM", 1, 100, 1, 0, 0, 0, 0, 1, 0);
      insertProduct(conn, "l066_limit_account", OID_LIMIT_ACCOUNT, 1002, "ITEM_ACC_LIM", 1, 100, 0, 1, 0, 0, 0, 1, 0);
      insertProduct(conn, "l066_global_stock", OID_GLOBAL_STOCK, 1003, "ITEM_STOCK", 1, 200, 0, 0, 0, 0, 0, 1, 1);
      insertProduct(conn, "l066_cooldown", OID_COOLDOWN, 1004, "ITEM_CD", 1, 200, 0, 0, 7, 0, 0, 1, 0);
      insertProduct(conn, "l066_level_gate", OID_LEVEL_GATE, 1005, "ITEM_LVL", 1, 200, 0, 0, 0, 50, 60, 1, 0);
      insertProduct(conn, "l066_non_item", OID_NON_ITEM, 0, "NON_ITEM_ENT", 1, 200, 0, 0, 0, 0, 0, 2, 0);
      insertProduct(conn, "l066_unlimited_legit", OID_UNLIMITED_LEGIT, 1007, "ITEM_UNLIM", 1, 300, 0, 0, 0, 0, 0, 1, 0);
      insertProduct(conn, "l066_limited_legit", OID_LIMITED_LEGIT, 1008, "ITEM_LIM_OK", 1, 400, 0, 0, 0, 0, 0, 1, 1);
    }
  }

  private void insertProduct(
      Connection conn,
      String productId,
      long oid,
      long itemRowId,
      String itemId,
      int itemCount,
      int price,
      int purchaseLimit,
      int accountMax,
      int purchaseInterval,
      int minLevel,
      int maxLevel,
      int productType,
      int limitProductCount)
      throws Exception {
    String sql =
        "INSERT INTO cash_product(product_id,item_row_id,item_id,category,sub_category,price_point,"
            + "discount_price,on_shelf,purchase_limit,oid_product,product_name,item_count,"
            + "usable_class,account_max_quantity,purchase_interval,is_cash_usable,product_type,"
            + "limit_product_count,sold_count,min_level,max_level)"
            + " VALUES(?,?,?,'CONSUME','',?,0,1,?,?,'CouponTest',?,0,?,?,1,?,?,0,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, productId);
      ps.setLong(2, itemRowId);
      ps.setString(3, itemId);
      ps.setInt(4, price);
      ps.setInt(5, purchaseLimit);
      ps.setLong(6, oid);
      ps.setInt(7, itemCount);
      ps.setInt(8, accountMax);
      ps.setInt(9, purchaseInterval);
      ps.setInt(10, productType);
      ps.setInt(11, limitProductCount);
      ps.setInt(12, minLevel);
      ps.setInt(13, maxLevel);
      ps.executeUpdate();
    }
  }

  private long insertCoupon(int characterId, long targetOid, int discountRate) throws Exception {
    return dao.runAtomic(
        true,
        conn -> {
          try (Statement st = conn.createStatement()) {
            st.execute(
                "CREATE TABLE IF NOT EXISTS p12_cashshop_coupon ("
                    + "coupon_id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "character_id INTEGER NOT NULL,"
                    + "target_oid_product INTEGER NOT NULL DEFAULT 0,"
                    + "discount_rate INTEGER NOT NULL DEFAULT 0,"
                    + "expires_at INTEGER NOT NULL DEFAULT 0,"
                    + "status TEXT NOT NULL DEFAULT 'AVAILABLE',"
                    + "used_at INTEGER NOT NULL DEFAULT 0,"
                    + "used_oid_product INTEGER NOT NULL DEFAULT 0)");
          }
          try (PreparedStatement ps =
              conn.prepareStatement(
                  "INSERT INTO p12_cashshop_coupon(character_id,target_oid_product,discount_rate,expires_at,status)"
                      + " VALUES(?,?,?,0,'AVAILABLE')")) {
            ps.setInt(1, characterId);
            ps.setLong(2, targetOid);
            ps.setInt(3, discountRate);
            ps.executeUpdate();
          }
          try (Statement st = conn.createStatement();
              ResultSet rs = st.executeQuery("SELECT last_insert_rowid()")) {
            rs.next();
            return rs.getLong(1);
          }
        });
  }

  private void insertOkPurchaseLog(
      long accountId, int characterId, String productId, int price, LocalDateTime at)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO cash_purchase_log(account_id,character_id,product_id,price_point,cash_point_after,result,at)"
                    + " VALUES(?,?,?,?,10000,'OK',?)")) {
      ps.setLong(1, accountId);
      ps.setInt(2, characterId);
      ps.setString(3, productId);
      ps.setInt(4, price);
      ps.setString(5, TS.format(at));
      ps.executeUpdate();
    }
  }

  private int queryInt(String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      require(rs.next(), "expected scalar row: " + sql);
      return rs.getInt(1);
    }
  }

  private String queryText(String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  private void require(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
    assertions++;
  }

  private void expectReject(String label, ThrowingRunnable action) {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      assertions++;
      return;
    } catch (Exception unexpected) {
      throw new AssertionError("Unexpected exception for " + label, unexpected);
    }
    throw new AssertionError("Expected BusinessRejectionException for: " + label);
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }
}
