// 【模块职责】回归验证商城与直购限购/冷却查询排除已退款订单及旧表缺列兼容。
// 【上游入口与下游输出】在隔离临时 SQLite 库中驱动 FeatureService、CashShopStore、CashShopCatalogPolicy 与 P12EntitlementCatalogGuard。
// 【线程模型与不变量】所有测试数据均在临时目录合成，不触碰真实存档；失败即抛 AssertionError。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整未退款过滤谓词或撤单标记列后需同步验证限购释放、冷却回退、直购守卫与缺列兼容。

package org.jfzr.hardening;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeatureService;

public final class L146UnrefundedLimitCooldownTest {
  private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
  private static final DateTimeFormatter TS_FMT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private static final int OP_BUY_CUSTOM = 0xE0E9;

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l146-unrefunded-limit-cooldown-");
    try {
      verifyRoleAndAccountLimitReleaseAfterCancel(tempDir.resolve("limits.db"));
      verifyCooldownReleaseAndFallbackToUnrefunded(tempDir.resolve("cooldown.db"));
      verifyEntitlementGuardPrecheckAndTxConsistency(tempDir.resolve("entitlement.db"));
      verifyLegacySchemaWithoutRefundColumns(tempDir.resolve("legacy.db"));
      System.out.println("L146UnrefundedLimitCooldownTest PASS");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyRoleAndAccountLimitReleaseAfterCancel(Path dbPath) throws Exception {
    Properties soloProps = new Properties();
    soloProps.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(soloProps))) {
      initSchemaAndSeed(db);
      FeatureDb featureDb = new FeatureDb(db);
      FeatureService service = new FeatureService(featureDb);

      // 1. Role limit = 1, account limit = 1 product
      FeatureService.Result first = service.purchase(1L, 7L, "limit_both_1");
      require(first.ok() && "OK".equals(first.code()), "first purchase must return OK: " + first);
      require(queryLong(db, "SELECT sold_count FROM cash_product WHERE product_id='limit_both_1'") == 1L,
          "sold_count must increment to 1");

      long storageId = queryLong(db,
          "SELECT id FROM character_cash_storage WHERE product_id='limit_both_1' AND status='STORED' LIMIT 1");
      try (Connection conn = db.open()) {
        boolean refunded = invokeCancelPurchaseInTx(conn, 1L, 7, storageId);
        require(refunded, "cancelPurchaseInTx must return true");
      }
      require(queryLong(db, "SELECT sold_count FROM cash_product WHERE product_id='limit_both_1'") == 0L,
          "sold_count must revert to 0 after cancel");
      verifyRefundedOkRowMarked(db, "limit_both_1", storageId);

      // Repurchase after cancel must succeed
      FeatureService.Result second = service.purchase(1L, 7L, "limit_both_1");
      require(second.ok() && "OK".equals(second.code()),
          "repurchase after cancel must return OK: " + second);

      // Third purchase without cancel must be rejected with LIMIT (same role and another role on same account)
      FeatureService.Result thirdSameRole = service.purchase(1L, 7L, "limit_both_1");
      require(!thirdSameRole.ok() && "LIMIT".equals(thirdSameRole.code()),
          "third purchase on same role must return LIMIT: " + thirdSameRole);

      FeatureService.Result thirdOtherRole = service.purchase(1L, 8L, "limit_both_1");
      require(!thirdOtherRole.ok() && "LIMIT".equals(thirdOtherRole.code()),
          "purchase on second role of same account must return LIMIT: " + thirdOtherRole);
    }
  }

  private static void verifyCooldownReleaseAndFallbackToUnrefunded(Path dbPath) throws Exception {
    Properties soloProps = new Properties();
    soloProps.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(soloProps))) {
      initSchemaAndSeed(db);
      FeatureDb featureDb = new FeatureDb(db);
      FeatureService service = new FeatureService(featureDb);

      // Buy 7-day cooldown item, cancel it, then repurchase immediately -> OK
      FeatureService.Result first = service.purchase(1L, 7L, "cooldown_7d");
      require(first.ok() && "OK".equals(first.code()), "cooldown first purchase must succeed: " + first);
      long storageId = queryLong(db,
          "SELECT id FROM character_cash_storage WHERE product_id='cooldown_7d' AND status='STORED' LIMIT 1");
      try (Connection conn = db.open()) {
        require(invokeCancelPurchaseInTx(conn, 1L, 7, storageId), "cooldown cancel must succeed");
      }
      FeatureService.Result repurchase = service.purchase(1L, 7L, "cooldown_7d");
      require(repurchase.ok() && "OK".equals(repurchase.code()),
          "immediate repurchase after cancel must return OK: " + repurchase);

      // Fallback test: earlier unrefunded OK order 2 days ago + newer refunded OK order today
      LocalDateTime now = shanghaiNow();
      String twoDaysAgo = now.minusDays(2).format(TS_FMT);
      String today = now.format(TS_FMT);
      try (Connection conn = db.open()) {
        insertLogRow(conn, 1L, 7, "cooldown_fallback_7d", twoDaysAgo, null, null);
        insertLogRow(conn, 1L, 7, "cooldown_fallback_7d", today, 999L, System.currentTimeMillis());
        assertCooldown(conn, 1L, 7, "cooldown_fallback_7d", 7, now, false, 5L,
            "fallback to 2-day-old unrefunded order");
      }
      FeatureService.Result blocked = service.purchase(1L, 7L, "cooldown_fallback_7d");
      require(!blocked.ok() && "UNAVAILABLE".equals(blocked.code()),
          "purchase with 2-day-old unrefunded order must return UNAVAILABLE: " + blocked);
    }
  }

  private static void verifyEntitlementGuardPrecheckAndTxConsistency(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      initSchemaAndSeed(db);
      try (Connection conn = db.open()) {
        invokeEnsurePurchaseRefundSchema(conn);
        String nowTs = shanghaiNow().format(TS_FMT);
        insertLogRow(conn, 1L, 7, "custom_package_1", nowTs, 501L, System.currentTimeMillis());

        int charCount = invokeCountPurchaseLog(conn, "character_id", 7L, "custom_package_1");
        int acctCount = invokeCountPurchaseLog(conn, "account_id", 1L, "custom_package_1");
        require(charCount == 0, "refunded row must not count toward character limit, got " + charCount);
        require(acctCount == 0, "refunded row must not count toward account limit, got " + acctCount);

        Object offer = buildCatalogOffer("custom_package_1", 1, 1);
        // Should pass without throwing BusinessRejectionException
        invokeValidatePurchaseLimits(conn, 1L, 7, OP_BUY_CUSTOM, "custom_package_1", offer);

        // Insert unrefunded OK row -> counts become 1 and validatePurchaseLimits rejects
        insertLogRow(conn, 1L, 7, "custom_package_1", nowTs, null, null);
        require(invokeCountPurchaseLog(conn, "character_id", 7L, "custom_package_1") == 1,
            "unrefunded row must count as 1 for character");
        require(invokeCountPurchaseLog(conn, "account_id", 1L, "custom_package_1") == 1,
            "unrefunded row must count as 1 for account");

        assertThrowsBusinessRejection(
            () -> invokeValidatePurchaseLimits(conn, 1L, 7, OP_BUY_CUSTOM, "custom_package_1", offer),
            "character limit reached");

        Object acctOnlyOffer = buildCatalogOffer("custom_package_1", 0, 1);
        assertThrowsBusinessRejection(
            () -> invokeValidatePurchaseLimits(conn, 1L, 8, OP_BUY_CUSTOM, "custom_package_1", acctOnlyOffer),
            "account limit reached");
      }
    }
  }

  private static void verifyLegacySchemaWithoutRefundColumns(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      db.applySchema();
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + " account_id INTEGER NOT NULL, character_id INTEGER NOT NULL,"
                + " product_id TEXT NOT NULL, price_point INTEGER NOT NULL,"
                + " cash_point_after INTEGER NOT NULL, result TEXT NOT NULL, at TEXT NOT NULL)");
        LocalDateTime now = LocalDateTime.of(2027, 1, 1, 12, 0, 0);
        try (PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO cash_purchase_log(account_id,character_id,product_id,price_point,"
                + "cash_point_after,result,at) VALUES(1,7,'legacy_prod',100,900,'OK',?)")) {
          ps.setString(1, now.minusDays(1).format(TS_FMT));
          ps.executeUpdate();
        }
        require(!invokeWithinPurchaseLimits(conn, 1L, 7L, "legacy_prod", 1, 0),
            "legacy schema must still block role limit");
        require(!invokeWithinPurchaseLimits(conn, 1L, 8L, "legacy_prod", 0, 1),
            "legacy schema must still block account limit");
        require(invokeWithinPurchaseLimits(conn, 1L, 7L, "legacy_prod", 2, 2),
            "legacy schema must allow when under limit");
        assertCooldown(conn, 1L, 7, "legacy_prod", 7, now, false, 6L, "legacy schema cooldown");
        require(invokeCountPurchaseLog(conn, "character_id", 7L, "legacy_prod") == 1,
            "legacy schema countPurchaseLog must return 1");
      }
    }
  }

  private static void verifyRefundedOkRowMarked(Database db, String productId, long storageId)
      throws Exception {
    String sql =
        "SELECT result, refunded_at, refund_storage_id FROM cash_purchase_log"
            + " WHERE product_id=? AND result='OK' ORDER BY id DESC LIMIT 1";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, productId);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "expected original OK log row for " + productId);
        require("OK".equals(rs.getString(1)), "original row must retain result='OK'");
        require(rs.getLong(2) > 0L, "refunded_at must be > 0");
        require(rs.getLong(3) == storageId, "refund_storage_id must match storageId");
      }
    }
  }

  private static void initSchemaAndSeed(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open()) {
      try (Statement pre = conn.createStatement()) {
        pre.execute(
            "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + " character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0,"
                + " item_id TEXT NOT NULL, tab INTEGER NOT NULL DEFAULT 0,"
                + " slot_index INTEGER NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1,"
                + " equipped INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0)");
        pre.execute(
            "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT,"
                + " InventoryTab TEXT, Name_cn TEXT, IconPath TEXT, IconPathByGrade_value TEXT,"
                + " EquipInfo_EquipPart TEXT)");
      }
      Class<?> layout = Class.forName("org.jfzr.feature.FeatureStorageLayout");
      Method createTables = layout.getDeclaredMethod("createTables", Connection.class);
      Method addColumns = layout.getDeclaredMethod("addColumns", Connection.class);
      createTables.setAccessible(true);
      addColumns.setAccessible(true);
      createTables.invoke(null, conn);
      addColumns.invoke(null, conn);

      try (Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point)"
                + " VALUES(1,'limit_tester','',50000,0)");
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level)"
                + " VALUES(7,1,0,'RoleA',1,40),(8,1,1,'RoleB',1,40)");
        st.execute(
            "INSERT INTO cash_product(product_id,item_row_id,item_id,category,sub_category,"
                + "price_point,discount_price,on_shelf,purchase_limit,oid_product,product_name,"
                + "item_count,usable_class,account_max_quantity,purchase_interval,"
                + "sale_period_start,sale_period_end,is_cash_usable,product_type,"
                + "limit_product_count,sold_count,limit_week,limit_time,is_buyable_vip,"
                + "is_refundable,memo,sort) VALUES"
                + "('limit_both_1',101,'ITEM_LIM','CONSUME','',100,0,1,1,9101,'LimitItem',"
                + "1,0,1,0,'','',1,1,0,0,'','',0,1,'',0),"
                + "('cooldown_7d',102,'ITEM_CD','CONSUME','',100,0,1,0,9102,'CooldownItem',"
                + "1,0,0,7,'','',1,1,0,0,'','',0,1,'',0),"
                + "('cooldown_fallback_7d',103,'ITEM_CDF','CONSUME','',100,0,1,0,9103,'CooldownFallback',"
                + "1,0,0,7,'','',1,1,0,0,'','',0,1,'',0)");
      }
    }
  }

  private static void insertLogRow(
      Connection conn,
      long accountId,
      int characterId,
      String productId,
      String at,
      Long refundStorageId,
      Long refundedAt)
      throws Exception {
    String sql =
        "INSERT INTO cash_purchase_log(account_id,character_id,product_id,price_point,"
            + "cash_point_after,result,at,refund_storage_id,refunded_at)"
            + " VALUES(?,?,?,100,49900,'OK',?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setInt(2, characterId);
      ps.setString(3, productId);
      ps.setString(4, at);
      if (refundStorageId == null) {
        ps.setNull(5, java.sql.Types.BIGINT);
      } else {
        ps.setLong(5, refundStorageId);
      }
      if (refundedAt == null) {
        ps.setNull(6, java.sql.Types.BIGINT);
      } else {
        ps.setLong(6, refundedAt);
      }
      ps.executeUpdate();
    }
  }

  private static Object buildCatalogOffer(String productId, int purchaseLimit, int accountMax)
      throws Exception {
    Class<?> entOfferClass =
        Class.forName("org.jfzr.feature.P12EntitlementTransactions$EntitlementOffer");
    Constructor<?> entCtor =
        entOfferClass.getDeclaredConstructor(String.class, long.class, boolean.class);
    entCtor.setAccessible(true);
    Object baseOffer = entCtor.newInstance(productId, 100L, true);

    Class<?> catOfferClass =
        Class.forName("org.jfzr.feature.P12EntitlementCatalogGuard$CatalogOffer");
    Constructor<?> catCtor = catOfferClass.getDeclaredConstructors()[0];
    catCtor.setAccessible(true);
    return catCtor.newInstance(
        baseOffer, "CUSTOM_PACKAGE", 0, 0, 0, 0, "", "", 0L, "", "",
        purchaseLimit, accountMax, 0, 0, true, true, false, 0L);
  }

  private static void invokeValidatePurchaseLimits(
      Connection conn,
      long accountId,
      int characterId,
      int opcode,
      String entitlementKey,
      Object offer)
      throws Exception {
    Class<?> guard = Class.forName("org.jfzr.feature.P12EntitlementCatalogGuard");
    Class<?> catOfferClass =
        Class.forName("org.jfzr.feature.P12EntitlementCatalogGuard$CatalogOffer");
    Method method =
        guard.getDeclaredMethod(
            "validatePurchaseLimits",
            Connection.class,
            long.class,
            int.class,
            int.class,
            String.class,
            catOfferClass);
    method.setAccessible(true);
    try {
      method.invoke(null, conn, accountId, characterId, opcode, entitlementKey, offer);
    } catch (InvocationTargetException ex) {
      if (ex.getCause() instanceof Exception cause) {
        throw cause;
      }
      throw ex;
    }
  }

  private static int invokeCountPurchaseLog(
      Connection conn, String ownerColumn, long ownerId, String productId) throws Exception {
    Class<?> guard = Class.forName("org.jfzr.feature.P12EntitlementCatalogGuard");
    Method method =
        guard.getDeclaredMethod(
            "countPurchaseLog", Connection.class, String.class, long.class, String.class);
    method.setAccessible(true);
    return (Integer) method.invoke(null, conn, ownerColumn, ownerId, productId);
  }

  private static boolean invokeWithinPurchaseLimits(
      Connection conn,
      long accountId,
      long characterId,
      String productId,
      int roleLimit,
      int accountLimit)
      throws Exception {
    Class<?> policy = Class.forName("org.jfzr.feature.CashShopCatalogPolicy");
    Method method =
        policy.getDeclaredMethod(
            "withinPurchaseLimits",
            Connection.class,
            long.class,
            long.class,
            String.class,
            int.class,
            int.class);
    method.setAccessible(true);
    return (Boolean) method.invoke(null, conn, accountId, characterId, productId, roleLimit, accountLimit);
  }

  private static void assertCooldown(
      Connection conn,
      long accountId,
      int characterId,
      String productId,
      int intervalDays,
      LocalDateTime now,
      boolean expectedAllowed,
      long expectedRemainDays,
      String label)
      throws Exception {
    Class<?> policy = Class.forName("org.jfzr.feature.CashShopCatalogPolicy");
    Method eval =
        policy.getDeclaredMethod(
            "evaluatePurchaseCooldown",
            Connection.class,
            long.class,
            int.class,
            String.class,
            int.class,
            LocalDateTime.class);
    eval.setAccessible(true);
    Object result = eval.invoke(null, conn, accountId, characterId, productId, intervalDays, now);
    Method allowedMethod = result.getClass().getDeclaredMethod("allowed");
    Method remainDaysMethod = result.getClass().getDeclaredMethod("remainDays");
    Method logUnavailableMethod = result.getClass().getDeclaredMethod("logUnavailable");
    allowedMethod.setAccessible(true);
    remainDaysMethod.setAccessible(true);
    logUnavailableMethod.setAccessible(true);
    boolean allowed = (Boolean) allowedMethod.invoke(result);
    long remainDays = (Long) remainDaysMethod.invoke(result);
    boolean logUnavailable = (Boolean) logUnavailableMethod.invoke(result);
    require(
        allowed == expectedAllowed && remainDays == expectedRemainDays && !logUnavailable,
        label
            + " expected allowed=" + expectedAllowed
            + " remainDays=" + expectedRemainDays
            + ", got allowed=" + allowed
            + " remainDays=" + remainDays
            + " logUnavailable=" + logUnavailable);
  }

  private static boolean invokeCancelPurchaseInTx(
      Connection conn, long accountId, int characterId, long storageId) throws Exception {
    Class<?> store = Class.forName("org.jfzr.feature.CashShopStore");
    Method cancel =
        store.getDeclaredMethod(
            "cancelPurchaseInTx", Connection.class, long.class, int.class, long.class);
    cancel.setAccessible(true);
    return (Boolean) cancel.invoke(null, conn, accountId, characterId, storageId);
  }

  private static void invokeEnsurePurchaseRefundSchema(Connection conn) throws Exception {
    Class<?> store = Class.forName("org.jfzr.feature.CashShopStore");
    Method ensure = store.getDeclaredMethod("ensurePurchaseRefundSchema", Connection.class);
    ensure.setAccessible(true);
    ensure.invoke(null, conn);
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void assertThrowsBusinessRejection(ThrowingRunnable action, String label)
      throws Exception {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      return;
    }
    throw new AssertionError("FAILED: expected BusinessRejectionException for " + label);
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      require(rs.next(), "expected scalar row: " + sql);
      return rs.getLong(1);
    }
  }

  private static LocalDateTime shanghaiNow() {
    return ZonedDateTime.now(SHANGHAI).toLocalDateTime().withNano(0);
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }
}
