// 【模块职责】回归验证商城目录可见性、限购边界、异常折扣 Fail-Closed 与保存箱业务时区口径。
// 【上游入口与下游输出】在隔离临时 SQLite 库中校验 CashShopCatalogPolicy、CashCatalogQueries 与 CashStorageStacks。
// 【线程模型与不变量】所有账号、商品与保存箱数据均在临时目录内合成，不接触真实存档并恢复 JVM 默认时区。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整目录可见性或限购策略后同步运行本回归与 CashShopCatalogPolicyRegression。

package org.jfzr.hardening;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TimeZone;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.FeatureDb;

public final class L146CashShopCatalogVisibilityTest {
  private static void require(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
  }

  private static Method findMethod(String className, String methodName, Class<?>... paramTypes)
      throws Exception {
    Class<?> clazz = Class.forName(className);
    Method method = clazz.getDeclaredMethod(methodName, paramTypes);
    method.setAccessible(true);
    return method;
  }

  private static void initCatalogSchema(Connection c) throws Exception {
    try (Statement sql = c.createStatement()) {
      sql.execute(
          "CREATE TABLE cash_product("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "product_id TEXT UNIQUE NOT NULL,"
              + "item_row_id INTEGER NOT NULL DEFAULT 101,"
              + "item_id TEXT NOT NULL DEFAULT 'ITEM_TEST',"
              + "category TEXT NOT NULL DEFAULT 'CONSUME',"
              + "sub_category TEXT NOT NULL DEFAULT 'SUB1',"
              + "price_point INTEGER NOT NULL DEFAULT 100,"
              + "on_shelf INTEGER NOT NULL DEFAULT 1,"
              + "purchase_limit INTEGER NOT NULL DEFAULT 0,"
              + "featured INTEGER NOT NULL DEFAULT 0,"
              + "memo TEXT DEFAULT '',"
              + "oid_product INTEGER NOT NULL DEFAULT 0,"
              + "product_name TEXT DEFAULT 'Test',"
              + "item_count INTEGER NOT NULL DEFAULT 1,"
              + "usable_class INTEGER NOT NULL DEFAULT 0,"
              + "discount_price INTEGER NOT NULL DEFAULT 0,"
              + "category_id INTEGER NOT NULL DEFAULT 10,"
              + "expire_product INTEGER NOT NULL DEFAULT 0,"
              + "kpoint_limit INTEGER NOT NULL DEFAULT 0,"
              + "account_max_quantity INTEGER NOT NULL DEFAULT 0,"
              + "purchase_interval INTEGER NOT NULL DEFAULT 0,"
              + "sale_period_start TEXT DEFAULT '',"
              + "sale_period_end TEXT DEFAULT '',"
              + "is_refundable INTEGER NOT NULL DEFAULT 0,"
              + "is_presentable INTEGER NOT NULL DEFAULT 0,"
              + "is_cash_usable INTEGER NOT NULL DEFAULT 1,"
              + "is_kpoint_usable INTEGER NOT NULL DEFAULT 0,"
              + "is_mileage_usable INTEGER NOT NULL DEFAULT 0,"
              + "is_gold_usable INTEGER NOT NULL DEFAULT 0,"
              + "is_relation_sort_desc INTEGER NOT NULL DEFAULT 0,"
              + "product_type INTEGER NOT NULL DEFAULT 1,"
              + "product_tag INTEGER NOT NULL DEFAULT 0,"
              + "limit_product_count INTEGER NOT NULL DEFAULT 0,"
              + "sold_count INTEGER NOT NULL DEFAULT 0,"
              + "order_category INTEGER NOT NULL DEFAULT 0,"
              + "limit_week TEXT DEFAULT '',"
              + "limit_time TEXT DEFAULT '',"
              + "is_buyable_vip INTEGER NOT NULL DEFAULT 0,"
              + "is_new INTEGER NOT NULL DEFAULT 0,"
              + "sort INTEGER NOT NULL DEFAULT 0)");
      sql.execute(
          "CREATE TABLE direct_purchase_product("
              + "oid_product INTEGER PRIMARY KEY,"
              + "product_id TEXT NOT NULL DEFAULT '#direct#',"
              + "price INTEGER NOT NULL DEFAULT 0,"
              + "discount_price INTEGER NOT NULL DEFAULT 0,"
              + "enabled INTEGER NOT NULL DEFAULT 1,"
              + "is_cash_usable INTEGER NOT NULL DEFAULT 1,"
              + "is_gold_usable INTEGER NOT NULL DEFAULT 0,"
              + "usable_class INTEGER NOT NULL DEFAULT 0,"
              + "min_level INTEGER NOT NULL DEFAULT 0,"
              + "max_level INTEGER NOT NULL DEFAULT 0,"
              + "is_buyable_vip INTEGER NOT NULL DEFAULT 0,"
              + "sale_period_start TEXT DEFAULT '',"
              + "sale_period_end TEXT DEFAULT '',"
              + "sale_period_micros INTEGER NOT NULL DEFAULT 0,"
              + "limit_week TEXT DEFAULT '',"
              + "limit_time TEXT DEFAULT '',"
              + "purchase_limit INTEGER NOT NULL DEFAULT 0,"
              + "account_max_quantity INTEGER NOT NULL DEFAULT 0,"
              + "purchase_interval INTEGER NOT NULL DEFAULT 0,"
              + "limit_product_count INTEGER NOT NULL DEFAULT 0,"
              + "sold_count INTEGER NOT NULL DEFAULT 0)");
      sql.execute(
          "CREATE TABLE cash_purchase_log("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "account_id INTEGER NOT NULL,"
              + "character_id INTEGER NOT NULL,"
              + "product_id TEXT NOT NULL,"
              + "result TEXT NOT NULL)");
      sql.execute(
          "CREATE TABLE account_vip("
              + "account_id INTEGER PRIMARY KEY,"
              + "membership_expire TEXT,"
              + "noble_ticket_expire TEXT)");
    }
  }

  private static void insertCatalogProduct(
      Connection c,
      String productId,
      long oid,
      int price,
      int discount,
      int onShelf,
      int featured,
      int isNew,
      int categoryId,
      int sort,
      int isCashUsable,
      int usableClass,
      int buyableVip,
      int limitCount,
      int soldCount,
      int purchaseInterval,
      String saleEnd)
      throws Exception {
    String sql =
        "INSERT INTO cash_product(product_id,oid_product,price_point,discount_price,on_shelf,"
            + "featured,is_new,category_id,sort,is_cash_usable,usable_class,is_buyable_vip,"
            + "limit_product_count,sold_count,purchase_interval,sale_period_end)"
            + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
    try (PreparedStatement st = c.prepareStatement(sql)) {
      st.setString(1, productId);
      st.setLong(2, oid);
      st.setInt(3, price);
      st.setInt(4, discount);
      st.setInt(5, onShelf);
      st.setInt(6, featured);
      st.setInt(7, isNew);
      st.setInt(8, categoryId);
      st.setInt(9, sort);
      st.setInt(10, isCashUsable);
      st.setInt(11, usableClass);
      st.setInt(12, buyableVip);
      st.setInt(13, limitCount);
      st.setInt(14, soldCount);
      st.setInt(15, purchaseInterval);
      st.setString(16, saleEnd);
      st.executeUpdate();
    }
  }

  private static void verifyCatalogFilteringAndPagination(Path dir) throws Exception {
    try (Database db = new Database(dir.resolve("catalog.db").toString())) {
      try (Connection c = db.open()) {
        initCatalogSchema(c);
        // 3 visible items (in category 10, featured=1, is_new=1)
        insertCatalogProduct(c, "vis_1", 1001, 500, 0, 1, 1, 1, 10, 1, 1, 0, 0, 0, 0, 0, "");
        insertCatalogProduct(c, "vis_2", 1002, 500, 300, 1, 1, 1, 10, 2, 1, 0, 0, 5, 2, 0, "");
        insertCatalogProduct(c, "vis_3", 1003, 800, 0, 1, 1, 1, 10, 3, 1, 0, 0, 0, 0, 0, "");
        // Invisible items that all have on_shelf=1, featured=1, is_new=1, category_id=10
        insertCatalogProduct(
            c, "inv_expired", 2001, 100, 0, 1, 1, 1, 10, 0, 1, 0, 0, 0, 0, 0, "2020-01-01 00:00:00");
        insertCatalogProduct(c, "inv_sold_out", 2002, 100, 0, 1, 1, 1, 10, 0, 1, 0, 0, 2, 2, 0, "");
        insertCatalogProduct(c, "inv_not_cash", 2003, 100, 0, 1, 1, 1, 10, 0, 0, 0, 0, 0, 0, 0, "");
        insertCatalogProduct(c, "inv_class", 2004, 100, 0, 1, 1, 1, 10, 0, 1, 3, 0, 0, 0, 0, "");
        insertCatalogProduct(c, "inv_vip", 2005, 100, 0, 1, 1, 1, 10, 0, 1, 0, 1, 0, 0, 0, "");
        insertCatalogProduct(c, "inv_neg_disc", 2006, 100, -10, 1, 1, 1, 10, 0, 1, 0, 0, 0, 0, 0, "");
        insertCatalogProduct(c, "inv_over_disc", 2007, 100, 150, 1, 1, 1, 10, 0, 1, 0, 0, 0, 0, 0, "");
        insertCatalogProduct(c, "inv_cooldown", 2008, 100, 0, 1, 1, 1, 10, 0, 1, 0, 0, 0, 0, 7, "");
        insertCatalogProduct(c, "inv_neg_limit", 2009, 100, 0, 1, 1, 1, 10, 0, 1, 0, 0, -1, 0, 0, "");
      }

      FeatureDb featureDb = new FeatureDb(db);
      List<String> expectedOrder = List.of("vis_1", "vis_2", "vis_3");

      // products()
      List<String> prodIds =
          featureDb.products("CONSUME", "SUB1", true, 10).stream()
              .map(FeatureDb.Product::productId)
              .toList();
      require(prodIds.equals(expectedOrder), "products() filters invisible items: " + prodIds);
      require(
          featureDb.products("CONSUME", "SUB1", true, 2).stream()
              .map(FeatureDb.Product::productId)
              .toList()
              .equals(List.of("vis_1", "vis_2")),
          "products() respects limit after filtering");

      // countFeatured() & productsFeatured() pagination
      require(featureDb.countFeatured() == 3, "countFeatured() == 3");
      List<String> featPage1 =
          featureDb.productsFeatured(2, 0).stream().map(FeatureDb.Product::productId).toList();
      List<String> featPage2 =
          featureDb.productsFeatured(2, 2).stream().map(FeatureDb.Product::productId).toList();
      List<String> featBeyond =
          featureDb.productsFeatured(2, 5).stream().map(FeatureDb.Product::productId).toList();
      require(featPage1.equals(List.of("vis_1", "vis_2")), "productsFeatured page 1: " + featPage1);
      require(featPage2.equals(List.of("vis_3")), "productsFeatured page 2: " + featPage2);
      require(featBeyond.isEmpty(), "productsFeatured offset beyond size returns empty");

      // countByCategoryId() & productsByCategoryId() pagination
      require(featureDb.countByCategoryId(10) == 3, "countByCategoryId(10) == 3");
      require(featureDb.countByCategoryId(0) == 3, "countByCategoryId(0) == 3");
      List<String> catPage1 =
          featureDb.productsByCategoryId(10, 2, false, 0).stream()
              .map(FeatureDb.Product::productId)
              .toList();
      List<String> catPage2 =
          featureDb.productsByCategoryId(10, 2, false, 2).stream()
              .map(FeatureDb.Product::productId)
              .toList();
      List<String> catBeyond =
          featureDb.productsByCategoryId(10, 2, false, 10).stream()
              .map(FeatureDb.Product::productId)
              .toList();
      require(catPage1.equals(List.of("vis_1", "vis_2")), "productsByCategoryId page 1: " + catPage1);
      require(catPage2.equals(List.of("vis_3")), "productsByCategoryId page 2: " + catPage2);
      require(catBeyond.isEmpty(), "productsByCategoryId offset beyond size returns empty");

      // productsNew() (ordered by id DESC)
      List<String> newPage1 =
          featureDb.productsNew(2, 0).stream().map(FeatureDb.Product::productId).toList();
      List<String> newPage2 =
          featureDb.productsNew(2, 2).stream().map(FeatureDb.Product::productId).toList();
      require(newPage1.equals(List.of("vis_3", "vis_2")), "productsNew page 1: " + newPage1);
      require(newPage2.equals(List.of("vis_1")), "productsNew page 2: " + newPage2);

      // listIntrusionCandidates()
      Method listIntrusion =
          findMethod(
              "org.jfzr.feature.CashCatalogQueries",
              "listIntrusionCandidates",
              Connection.class,
              int.class);
      Method candidateProductId =
          findMethod("org.jfzr.feature.CashCatalogQueries$IntrusionCandidate", "productId");
      try (Connection c = db.open()) {
        List<?> allCandidates = (List<?>) listIntrusion.invoke(null, c, 10);
        List<String> ids = new ArrayList<>();
        for (Object item : allCandidates) {
          ids.add((String) candidateProductId.invoke(item));
        }
        require(ids.equals(expectedOrder), "listIntrusionCandidates filters invisible: " + ids);

        List<?> limited = (List<?>) listIntrusion.invoke(null, c, 2);
        require(limited.size() == 2, "listIntrusionCandidates respects safeLimit");
      }
    }
  }

  private static void verifyOidEffectivePriceFailClosed(Path dir) throws Exception {
    try (Database db = new Database(dir.resolve("oid_price.db").toString())) {
      try (Connection c = db.open()) {
        initCatalogSchema(c);
        insertCatalogProduct(c, "cash_neg_disc", 3001, 500, -1, 1, 0, 0, 10, 1, 1, 0, 0, 0, 0, 0, "");
        insertCatalogProduct(c, "cash_over_disc", 3002, 500, 600, 1, 0, 0, 10, 2, 1, 0, 0, 0, 0, 0, "");
        insertCatalogProduct(c, "cash_valid_disc", 3003, 500, 350, 1, 0, 0, 10, 3, 1, 0, 0, 0, 0, 0, "");
        try (Statement st = c.createStatement()) {
          st.execute(
              "INSERT INTO direct_purchase_product(oid_product,price,discount_price,enabled,is_cash_usable)"
                  + " VALUES(4001,500,-5,1,1),(4002,500,501,1,1),(4003,500,250,1,1)");
        }
      }

      Method loadCols =
          findMethod(
              "org.jfzr.feature.CashCatalogQueries",
              "loadTableColumns",
              Connection.class,
              String.class);
      Method buildCashSql =
          findMethod("org.jfzr.feature.CashCatalogQueries", "buildCashProductByOidSql", Set.class);
      Method queryCash =
          findMethod(
              "org.jfzr.feature.CashCatalogQueries",
              "queryCashProductByOid",
              PreparedStatement.class,
              Set.class,
              long.class);
      Method buildDirectSql =
          findMethod(
              "org.jfzr.feature.CashCatalogQueries", "buildDirectPurchaseByOidSql", Set.class);
      Method queryDirect =
          findMethod(
              "org.jfzr.feature.CashCatalogQueries",
              "queryDirectPurchaseByOid",
              PreparedStatement.class,
              Set.class,
              long.class);
      Method effectivePrice =
          findMethod("org.jfzr.feature.CashCatalogQueries$CatalogProductRow", "effectivePrice");

      try (Connection c = db.open()) {
        Set<?> cashCols = (Set<?>) loadCols.invoke(null, c, "cash_product");
        String cashSql = (String) buildCashSql.invoke(null, cashCols);
        try (PreparedStatement st = c.prepareStatement(cashSql)) {
          Object neg = queryCash.invoke(null, st, cashCols, 3001L);
          Object over = queryCash.invoke(null, st, cashCols, 3002L);
          Object valid = queryCash.invoke(null, st, cashCols, 3003L);
          require((Long) effectivePrice.invoke(neg) == 0L, "queryCashProductByOid discount < 0 -> 0L");
          require(
              (Long) effectivePrice.invoke(over) == 0L,
              "queryCashProductByOid discount > basePrice -> 0L");
          require(
              (Long) effectivePrice.invoke(valid) == 350L,
              "queryCashProductByOid valid discount -> 350L");
        }

        Set<?> directCols = (Set<?>) loadCols.invoke(null, c, "direct_purchase_product");
        String directSql = (String) buildDirectSql.invoke(null, directCols);
        try (PreparedStatement st = c.prepareStatement(directSql)) {
          Object neg = queryDirect.invoke(null, st, directCols, 4001L);
          Object over = queryDirect.invoke(null, st, directCols, 4002L);
          Object valid = queryDirect.invoke(null, st, directCols, 4003L);
          require(
              (Long) effectivePrice.invoke(neg) == 0L,
              "queryDirectPurchaseByOid discount < 0 -> 0L");
          require(
              (Long) effectivePrice.invoke(over) == 0L,
              "queryDirectPurchaseByOid discount > basePrice -> 0L");
          require(
              (Long) effectivePrice.invoke(valid) == 250L,
              "queryDirectPurchaseByOid valid discount -> 250L");
        }
      }
    }
  }

  private static void verifyPolicyLimitsAndClassFailClosed(Path dir) throws Exception {
    try (Database db = new Database(dir.resolve("policy.db").toString())) {
      try (Connection c = db.open()) {
        initCatalogSchema(c);
        insertCatalogProduct(c, "class_only", 5001, 200, 0, 1, 0, 0, 10, 1, 1, 2, 0, 0, 0, 0, "");
        insertCatalogProduct(c, "neg_stock", 5002, 200, 0, 1, 0, 0, 10, 2, 1, 0, 0, -5, 0, 0, "");
        insertCatalogProduct(c, "unlimited_stock", 5003, 200, 0, 1, 0, 0, 10, 3, 1, 0, 0, 0, 0, 0, "");
      }

      FeatureDb featureDb = new FeatureDb(db);
      FeatureDb.Product classOnly = featureDb.product("class_only");
      FeatureDb.Product negStock = featureDb.product("neg_stock");

      Method isVisible =
          findMethod(
              "org.jfzr.feature.CashShopCatalogPolicy",
              "isCatalogProductVisible",
              Connection.class,
              FeatureDb.Product.class,
              long.class,
              int.class,
              LocalDateTime.class);
      Method withinLimits =
          findMethod(
              "org.jfzr.feature.CashShopCatalogPolicy",
              "withinPurchaseLimits",
              Connection.class,
              long.class,
              long.class,
              String.class,
              int.class,
              int.class);
      Method reserveStock =
          findMethod(
              "org.jfzr.feature.CashShopCatalogPolicy",
              "reserveGlobalStock",
              Connection.class,
              String.class);

      LocalDateTime now = LocalDateTime.now(ZoneId.of("Asia/Shanghai"));
      try (Connection c = db.open()) {
        require(
            !(Boolean) isVisible.invoke(null, c, classOnly, 1L, 0, now),
            "isCatalogProductVisible rejects roleClass=0 for class-restricted item");
        require(
            !(Boolean) isVisible.invoke(null, c, classOnly, 1L, -1, now),
            "isCatalogProductVisible rejects roleClass=-1 for class-restricted item");
        require(
            (Boolean) isVisible.invoke(null, c, classOnly, 1L, 2, now),
            "isCatalogProductVisible accepts matching roleClass=2");
        require(
            !(Boolean) isVisible.invoke(null, c, negStock, 1L, 2, now),
            "isCatalogProductVisible rejects negative limit_product_count");

        require(
            !(Boolean) withinLimits.invoke(null, c, 1L, 7L, "unlimited_stock", -1, 0),
            "withinPurchaseLimits rejects negative roleLimit");
        require(
            !(Boolean) withinLimits.invoke(null, c, 1L, 7L, "unlimited_stock", 0, -1),
            "withinPurchaseLimits rejects negative accountLimit");
        require(
            (Boolean) withinLimits.invoke(null, c, 1L, 7L, "unlimited_stock", 0, 0),
            "withinPurchaseLimits allows (0, 0)");

        require(
            !(Boolean) reserveStock.invoke(null, c, "neg_stock"),
            "reserveGlobalStock rejects negative limit_product_count");
        try (Statement st = c.createStatement();
            var rs = st.executeQuery("SELECT sold_count FROM cash_product WHERE product_id='neg_stock'")) {
          require(rs.next() && rs.getInt(1) == 0, "neg_stock sold_count remains 0");
        }
        require(
            (Boolean) reserveStock.invoke(null, c, "unlimited_stock"),
            "reserveGlobalStock allows limit_product_count=0");
      }
    }
  }

  private static void verifyStorageStackGuardAndTimezone(Path dir) throws Exception {
    try (Database db = new Database(dir.resolve("storage.db").toString())) {
      try (Connection c = db.open();
          Statement st = c.createStatement()) {
        st.execute(
            "CREATE TABLE character_inventory("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "character_id INTEGER NOT NULL,"
                + "tab INTEGER NOT NULL DEFAULT 0,"
                + "equipped INTEGER NOT NULL DEFAULT 0,"
                + "item_row_id INTEGER NOT NULL,"
                + "item_id TEXT NOT NULL,"
                + "slot_index INTEGER NOT NULL,"
                + "stack_count INTEGER NOT NULL,"
                + "item_serial INTEGER NOT NULL DEFAULT 100,"
                + "item_serial_hi INTEGER NOT NULL DEFAULT 0,"
                + "option_choice TEXT DEFAULT '')");
        st.execute(
            "INSERT INTO character_inventory(character_id,tab,equipped,item_row_id,item_id,"
                + "slot_index,stack_count,item_serial) VALUES(7,0,0,101,'ITEM_STACK',0,5,999)");
        st.execute(
            "CREATE TABLE character_cash_storage("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "character_id INTEGER NOT NULL,"
                + "status TEXT NOT NULL,"
                + "tab TEXT NOT NULL,"
                + "expire_at TEXT,"
                + "purchased_at TEXT,"
                + "product_id TEXT)");
        // 2026-06-01T00:30:00Z == 2026-06-01 08:30:00 Asia/Shanghai
        // Item 1 expires at 05:00 Asia/Shanghai -> expired in Shanghai, NOT expired if evaluated in UTC
        // Item 2 expires at 09:00 Asia/Shanghai -> still valid in Shanghai
        st.execute(
            "INSERT INTO character_cash_storage(id,character_id,status,tab,expire_at,product_id)"
                + " VALUES(1,7,'STORED','EVENT','2026-06-01 05:00:00','ev_1'),"
                + "(2,7,'STORED','EVENT','2026-06-01 09:00:00','ev_2')");
      }

      // 1. mergeCashStorageStacks with remaining <= 0 makes zero DB/grant changes
      Method mergeStacks =
          findMethod(
              "org.jfzr.feature.CashStorageStacks",
              "mergeCashStorageStacks",
              Connection.class,
              long.class,
              int.class,
              long.class,
              String.class,
              int.class,
              int.class,
              int.class,
              List.class);
      try (Connection c = db.open()) {
        List<Object> grants = new ArrayList<>();
        int zeroRet = (Integer) mergeStacks.invoke(null, c, 7L, 0, 101L, "ITEM_STACK", 24, 99, 0, grants);
        int negRet = (Integer) mergeStacks.invoke(null, c, 7L, 0, 101L, "ITEM_STACK", 24, 99, -5, grants);
        require(zeroRet == 0 && negRet == -5, "mergeCashStorageStacks returns remaining unchanged");
        require(grants.isEmpty(), "mergeCashStorageStacks grants empty for remaining <= 0");
        try (Statement st = c.createStatement();
            var rs = st.executeQuery("SELECT stack_count FROM character_inventory WHERE character_id=7")) {
          require(rs.next() && rs.getInt(1) == 5, "character_inventory stack_count unchanged (5)");
        }
      }

      // 2. deleteExpiredEventProducts uses Asia/Shanghai even when JVM default TimeZone is UTC
      Method deleteExpired =
          findMethod(
              "org.jfzr.feature.CashStorageStacks",
              "deleteExpiredEventProducts",
              P12WaveStateDao.class,
              int.class,
              long.class);
      TimeZone previousTz = TimeZone.getDefault();
      try {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        long nowMillis = Instant.parse("2026-06-01T00:30:00Z").toEpochMilli();
        P12WaveStateDao dao = new P12WaveStateDao(db);
        int deleted = (Integer) deleteExpired.invoke(null, dao, 7, nowMillis);
        require(deleted == 1, "deleteExpiredEventProducts deletes 1 item under UTC default TZ, got " + deleted);
        try (Connection c = db.open();
            Statement st = c.createStatement();
            var rs = st.executeQuery("SELECT id FROM character_cash_storage ORDER BY id")) {
          require(rs.next() && rs.getLong(1) == 2L && !rs.next(), "only unexpired id=2 remains");
        }
      } finally {
        TimeZone.setDefault(previousTz);
      }
    }
  }

  private static void verifyAuthenticatedCooldownAndOverflowPrice(Path dir) throws Exception {
    try (Database db = new Database(dir.resolve("cooldown_overflow.db").toString())) {
      try (Connection c = db.open();
          Statement st = c.createStatement()) {
        initCatalogSchema(c);
        st.execute("ALTER TABLE cash_purchase_log ADD COLUMN at TEXT");
        st.execute(
            "CREATE TABLE p12_cashshop_coupon("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "character_id INTEGER NOT NULL,"
                + "target_oid_product INTEGER NOT NULL DEFAULT 0,"
                + "status TEXT NOT NULL,"
                + "expires_at INTEGER NOT NULL DEFAULT 0)");
        insertCatalogProduct(c, "cd_acct", 6001, 200, 0, 1, 1, 0, 10, 1, 1, 0, 0, 0, 0, 3, "");
        st.execute(
            "INSERT INTO cash_product(product_id,oid_product,price_point,discount_price,on_shelf,"
                + "featured,is_new,category_id,sort,is_cash_usable,usable_class,is_buyable_vip,"
                + "limit_product_count,sold_count,purchase_interval)"
                + " VALUES('overflow_price',6002,4294967297,0,1,1,0,10,2,1,0,0,0,0,0),"
                + "('overflow_disc',6003,500,4294967297,1,1,0,10,3,1,0,0,0,0,0)");
        st.execute(
            "INSERT INTO cash_purchase_log(account_id,character_id,product_id,result,at)"
                + " VALUES(10,0,'cd_acct','OK','2026-06-01 10:00:00')");
        st.execute(
            "INSERT INTO p12_cashshop_coupon(character_id,target_oid_product,status,expires_at)"
                + " VALUES(77,6001,'AVAILABLE',0)");
      }

      FeatureDb featureDb = new FeatureDb(db);
      FeatureDb.Product cdProd = featureDb.product("cd_acct");
      FeatureDb.Product overflowPrice = featureDb.product("overflow_price");
      FeatureDb.Product overflowDisc = featureDb.product("overflow_disc");
      require(
          overflowPrice != null && overflowPrice.price() == 0 && overflowPrice.discountPrice() == 0,
          "readProduct normalizes 64-bit overflow price_point to 0");
      require(
          overflowDisc != null && overflowDisc.price() == 0 && overflowDisc.discountPrice() == 0,
          "readProduct normalizes 64-bit overflow discount_price to 0");

      Method isVisible =
          findMethod(
              "org.jfzr.feature.CashShopCatalogPolicy",
              "isCatalogProductVisible",
              Connection.class,
              FeatureDb.Product.class,
              long.class,
              int.class,
              LocalDateTime.class);
      Method loadOffer =
          findMethod(
              "org.jfzr.feature.CashShopCatalogPolicy",
              "loadOffer",
              FeatureDb.class,
              Connection.class,
              String.class);
      Method offerEffectivePrice =
          findMethod("org.jfzr.feature.CashShopCatalogPolicy$Offer", "effectivePrice");
      Method offerPricePoint =
          findMethod("org.jfzr.feature.CashShopCatalogPolicy$Offer", "pricePoint");
      Method isOfferAvailable =
          findMethod(
              "org.jfzr.feature.CashShopCatalogPolicy",
              "isOfferAvailable",
              Connection.class,
              Class.forName("org.jfzr.feature.CashShopCatalogPolicy$Offer"),
              long.class,
              int.class,
              LocalDateTime.class);
      Method queryCouponProducts =
          findMethod(
              "org.jfzr.feature.CashCatalogQueries",
              "queryDiscountCouponProducts",
              Connection.class,
              long.class,
              int.class,
              int.class);

      LocalDateTime duringCooldown = LocalDateTime.of(2026, 6, 3, 10, 0, 0);
      LocalDateTime afterCooldown = LocalDateTime.of(2026, 6, 4, 10, 0, 0);
      try (Connection c = db.open()) {
        require(
            !(Boolean) isVisible.invoke(null, c, cdProd, 0L, 0, afterCooldown),
            "anonymous catalog hides purchase_interval > 0 item");
        require(
            !(Boolean) isVisible.invoke(null, c, cdProd, 10L, 0, duringCooldown),
            "authenticated catalog hides cooldown item while in cooldown");
        require(
            (Boolean) isVisible.invoke(null, c, cdProd, 10L, 0, afterCooldown),
            "authenticated catalog shows cooldown item after cooldown expires");
        require(
            (Boolean) isVisible.invoke(null, c, cdProd, 20L, 0, duringCooldown),
            "other account is not poisoned by account 10 character_id=0 log");

        require(
            !(Boolean) isVisible.invoke(null, c, overflowPrice, 10L, 0, afterCooldown),
            "64-bit overflow price_point is hidden in catalog");
        require(
            !(Boolean) isVisible.invoke(null, c, overflowDisc, 10L, 0, afterCooldown),
            "64-bit overflow discount_price is hidden in catalog");

        Object ovPriceOffer = loadOffer.invoke(null, featureDb, c, "overflow_price");
        Object ovDiscOffer = loadOffer.invoke(null, featureDb, c, "overflow_disc");
        require(
            (Integer) offerPricePoint.invoke(ovPriceOffer) == 0
                && (Integer) offerEffectivePrice.invoke(ovPriceOffer) == 0,
            "loadOffer normalizes 64-bit overflow price_point to 0");
        require(
            (Integer) offerEffectivePrice.invoke(ovDiscOffer) == 0,
            "loadOffer normalizes 64-bit overflow discount_price to 0");
        require(
            !(Boolean) isOfferAvailable.invoke(null, c, ovPriceOffer, 10L, 0, afterCooldown),
            "isOfferAvailable rejects 64-bit overflow price_point");
        require(
            !(Boolean) isOfferAvailable.invoke(null, c, ovDiscOffer, 10L, 0, afterCooldown),
            "isOfferAvailable rejects 64-bit overflow discount_price");

        // Discount coupon catalog respects cooldown for the viewer account
        try (PreparedStatement ps =
            c.prepareStatement(
                "UPDATE cash_purchase_log SET at=? WHERE account_id=10 AND product_id='cd_acct'")) {
          ps.setString(
              1,
              LocalDateTime.now(ZoneId.of("Asia/Shanghai"))
                  .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
          ps.executeUpdate();
        }
        List<?> couponInCooldown = (List<?>) queryCouponProducts.invoke(null, c, 10L, 0, 77);
        require(
            couponInCooldown.isEmpty(),
            "queryDiscountCouponProducts hides item during cooldown: " + couponInCooldown.size());
        List<?> couponOtherAcct = (List<?>) queryCouponProducts.invoke(null, c, 20L, 0, 77);
        require(
            couponOtherAcct.size() == 1,
            "queryDiscountCouponProducts shows item for un-cooled account: " + couponOtherAcct.size());
      }
    }
  }

  private static void verifyDeletedOwnerAndSoloMembershipGuard(Path dir) throws Exception {
    java.util.Properties soloProps = new java.util.Properties();
    soloProps.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db =
        new Database(
            dir.resolve("solo_guards.db").toString(),
            org.jfzr.balance.SoloBalance.from(soloProps))) {
      db.applySchema();
      try (Connection c = db.open()) {
        try (Statement pre = c.createStatement()) {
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
        createTables.invoke(null, c);
        addColumns.invoke(null, c);
        try (Statement st = c.createStatement()) {
          st.execute(
              "INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point)"
                  + " VALUES(1,'guard_tester','',5000,1000)");
          st.execute(
              "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,delete_at)"
                  + " VALUES(11,1,0,'ActiveChar',1,40,NULL),"
                  + "(12,1,1,'DeletedChar',1,40,'2026-01-01 00:00:00')");
          st.execute(
              "INSERT INTO cash_product(product_id,item_row_id,item_id,category,sub_category,"
                  + "price_point,discount_price,on_shelf,purchase_limit,oid_product,product_name,"
                  + "item_count,usable_class,account_max_quantity,purchase_interval,"
                  + "sale_period_start,sale_period_end,is_cash_usable,product_type,"
                  + "limit_product_count,sold_count,limit_week,limit_time,is_buyable_vip,"
                  + "is_refundable,memo,sort)"
                  + " VALUES('vip_30d',0,'','MEMBERSHIP','',300,0,1,0,9001,'VIP30',"
                  + "1,0,0,0,'','',1,0,0,0,'','',0,0,'30',0)");
        }
      }

      Method loadOwner =
          findMethod(
              "org.jfzr.feature.CashShopStore",
              "loadPurchaseOwner",
              Connection.class,
              long.class,
              long.class);
      Method performSolo =
          findMethod(
              "org.jfzr.feature.CashShopStore",
              "performSoloPurchase",
              FeatureDb.class,
              Connection.class,
              long.class,
              long.class,
              String.class);

      FeatureDb featureDb = new FeatureDb(db);
      try (Connection c = db.open()) {
        require(loadOwner.invoke(null, c, 1L, 11L) != null, "active character loads purchase owner");
        boolean deletedRejected = false;
        try {
          loadOwner.invoke(null, c, 1L, 12L);
        } catch (java.lang.reflect.InvocationTargetException wrapped) {
          deletedRejected =
              wrapped.getCause() instanceof IllegalStateException
                  && "No shop owner".equals(wrapped.getCause().getMessage());
        }
        require(deletedRejected, "soft-deleted character must be rejected by loadPurchaseOwner");

        org.jfzr.feature.FeatureService.Result vipRes =
            (org.jfzr.feature.FeatureService.Result)
                performSolo.invoke(null, featureDb, c, 1L, 11L, "vip_30d");
        require(
            !vipRes.ok() && "UNAVAILABLE".equals(vipRes.code()),
            "performSoloPurchase rejects MEMBERSHIP with UNAVAILABLE, got " + vipRes);
        try (Statement st = c.createStatement()) {
          try (var rs = st.executeQuery("SELECT cash_point, bound_cash_point FROM account WHERE id=1")) {
            require(
                rs.next() && rs.getInt(1) == 5000 && rs.getInt(2) == 1000,
                "membership rejection must not deduct cash or bound cash");
          }
          try (var rs = st.executeQuery("SELECT COUNT(*) FROM character_cash_storage")) {
            require(
                rs.next() && rs.getInt(1) == 0,
                "membership rejection must not insert placeholder into character_cash_storage");
          }
        }
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l146-cashshop-visibility-");
    verifyCatalogFilteringAndPagination(tempDir);
    verifyOidEffectivePriceFailClosed(tempDir);
    verifyPolicyLimitsAndClassFailClosed(tempDir);
    verifyStorageStackGuardAndTimezone(tempDir);
    verifyAuthenticatedCooldownAndOverflowPrice(tempDir);
    verifyDeletedOwnerAndSoloMembershipGuard(tempDir);
    System.out.println("L146CashShopCatalogVisibilityTest PASSED");
  }
}
