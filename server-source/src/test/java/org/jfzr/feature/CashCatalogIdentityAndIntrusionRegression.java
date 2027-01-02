// 【模块职责】在隔离 SQLite 库中回归 CashCatalogQueries 身份/excludeNew 重载与 0x2184 乱入商店可见性及折后价。
// 【上游入口与下游输出】直接调用 CashCatalogQueries、FeatureDb 与 P12EntitlementTransactions，验证候选池、货架落盘与计数口径。
// 【线程模型与不变量】所有账号、角色、VIP 与商品均在临时 SQLite 库中构造，不触碰真实存档或网络。
// 【安全修改指南（供人类与轻量 AI 阅读）】扩展目录可见性或乱入定价逻辑时，同步补充正反身份与旧签名兼容断言。

package org.jfzr.feature;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;

public final class CashCatalogIdentityAndIntrusionRegression {
  private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private static final int CAT_ID = 10;
  private static final long ACCT_VIP_CLASS1 = 101L;
  private static final int CHAR_VIP_CLASS1 = 1001;
  private static final long ACCT_PLAIN_CLASS2 = 102L;
  private static final int CHAR_PLAIN_CLASS2 = 1002;

  private static void require(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
  }

  private static Database openIsolatedDb(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    db.applySchema();
    try (Connection c = db.open()) {
      try (Statement sql = c.createStatement()) {
        sql.execute(
            "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + " character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0,"
                + " item_id TEXT NOT NULL, tab INTEGER NOT NULL DEFAULT 0,"
                + " slot_index INTEGER NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1,"
                + " equipped INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0)");
        sql.execute(
            "CREATE TABLE IF NOT EXISTS direct_purchase_product("
                + "oid_product INTEGER PRIMARY KEY, product_id TEXT, price INTEGER DEFAULT 0,"
                + " discount_price INTEGER DEFAULT 0, enabled INTEGER DEFAULT 1,"
                + " is_cash_usable INTEGER DEFAULT 1, is_gold_usable INTEGER DEFAULT 0,"
                + " usable_class INTEGER DEFAULT 0, min_level INTEGER DEFAULT 0,"
                + " max_level INTEGER DEFAULT 0, is_buyable_vip INTEGER DEFAULT 0,"
                + " sale_period_start TEXT DEFAULT '', sale_period_end TEXT DEFAULT '',"
                + " sale_period_micros INTEGER DEFAULT 0, limit_week TEXT DEFAULT '',"
                + " limit_time TEXT DEFAULT '', purchase_limit INTEGER DEFAULT 0,"
                + " account_max_quantity INTEGER DEFAULT 0, purchase_interval INTEGER DEFAULT 0,"
                + " limit_product_count INTEGER DEFAULT 0, sold_count INTEGER DEFAULT 0)");
      }
      FeatureStorageLayout.createTables(c);
      FeatureStorageLayout.addColumns(c);
      seedActorsAndCatalog(c);
    }
    return db;
  }

  private static void seedActorsAndCatalog(Connection c) throws Exception {
    String vipExpire = DailyGrants.now().plusDays(7).format(TS);
    try (Statement st = c.createStatement()) {
      st.execute(
          "INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point)"
              + " VALUES(101,'vip_c1','',5000,0),(102,'plain_c2','',5000,0)");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level)"
              + " VALUES(1001,101,0,'VipWarrior',1,50),(1002,102,0,'PlainMage',2,50)");
      st.execute(
          "INSERT INTO direct_purchase_product(oid_product,product_id,price,discount_price,"
              + "enabled,is_cash_usable) VALUES(104100801,'intrusion_renew_free',0,0,1,1)");
    }
    try (PreparedStatement st =
        c.prepareStatement(
            "INSERT INTO account_vip(account_id,vip_point,vip_step,membership_expire,noble_ticket_expire)"
                + " VALUES(?,100,1,?,NULL)")) {
      st.setLong(1, ACCT_VIP_CLASS1);
      st.setString(2, vipExpire);
      st.executeUpdate();
    }
    insertProduct(c, "p_common", 5001L, 1000, 700, 0, 0, 0, 1, 1);
    insertProduct(c, "p_class1", 5002L, 800, 0, 1, 0, 0, 1, 2);
    insertProduct(c, "p_vip", 5003L, 900, 0, 0, 1, 0, 1, 3);
    insertProduct(c, "p_new", 5004L, 600, 0, 1, 1, 1, 0, 4);
    insertProduct(c, "p_invalid_disc", 5005L, 1000, 1500, 0, 0, 0, 1, 5);
  }

  private static void insertProduct(
      Connection c,
      String productId,
      long oid,
      int pricePoint,
      int discountPrice,
      int usableClass,
      int buyableVip,
      int isNew,
      int featured,
      int sort)
      throws Exception {
    String sql =
        "INSERT INTO cash_product(product_id,item_row_id,item_id,category,sub_category,"
            + "price_point,discount_price,on_shelf,purchase_limit,featured,oid_product,"
            + "product_name,item_count,usable_class,category_id,is_cash_usable,product_type,"
            + "limit_product_count,sold_count,is_buyable_vip,is_new,sort)"
            + " VALUES(?,101,'ITEM_TEST','CONSUME','SUB1',?,?,1,0,?,?,?,1,?,?,1,1,0,0,?,?,?)";
    try (PreparedStatement st = c.prepareStatement(sql)) {
      st.setString(1, productId);
      st.setInt(2, pricePoint);
      st.setInt(3, discountPrice);
      st.setInt(4, featured);
      st.setLong(5, oid);
      st.setString(6, productId);
      st.setInt(7, usableClass);
      st.setInt(8, CAT_ID);
      st.setInt(9, buyableVip);
      st.setInt(10, isNew);
      st.setInt(11, sort);
      st.executeUpdate();
    }
  }

  private static Map<String, Integer> readShelfPrices(Database db, int characterId)
      throws Exception {
    Map<String, Integer> shelf = new HashMap<>();
    String sql =
        "SELECT product_id, price_point FROM p12_intrusion_shop_shelf WHERE character_id = ?";
    try (Connection c = db.open();
        PreparedStatement st = c.prepareStatement(sql)) {
      st.setInt(1, characterId);
      try (ResultSet rows = st.executeQuery()) {
        while (rows.next()) {
          shelf.put(rows.getString(1), rows.getInt(2));
        }
      }
    }
    return shelf;
  }

  private static void verifyIntrusionShopIdentityAndDiscount(Database db) throws Exception {
    try (Connection c = db.open()) {
      var candA = CashCatalogQueries.listIntrusionCandidates(c, ACCT_VIP_CLASS1, 1, 20);
      Map<String, Integer> mapA = new HashMap<>();
      for (var item : candA) {
        mapA.put(item.productId(), item.pricePoint());
      }
      require(
          mapA.keySet().equals(Set.of("p_common", "p_class1", "p_vip", "p_new")),
          "VIP class 1 candidates include common/class1/vip/new and exclude invalid_disc: "
              + mapA.keySet());
      require(mapA.get("p_common") == 700, "p_common candidate uses effectivePrice 700: " + mapA);

      var candB = CashCatalogQueries.listIntrusionCandidates(c, ACCT_PLAIN_CLASS2, 2, 20);
      require(
          candB.size() == 1
              && "p_common".equals(candB.get(0).productId())
              && candB.get(0).pricePoint() == 700,
          "Plain class 2 candidates only contain p_common at 700: " + candB);
    }

    P12WaveStateDao stateDao = new P12WaveStateDao(db);
    var quotaRule = new P12EntitlementTransactions.QuotaRule("intrusion_shop_renew", 10, false);

    var renewA =
        P12EntitlementTransactions.renewIntrusionShopAtomic(
            stateDao, CHAR_VIP_CLASS1, quotaRule, "vip_c1");
    require(renewA != null, "VIP class 1 intrusion renew succeeded");
    Map<String, Integer> shelfA = readShelfPrices(db, CHAR_VIP_CLASS1);
    require(
        shelfA.keySet().equals(Set.of("p_common", "p_class1", "p_vip", "p_new")),
        "VIP class 1 shelf persisted expected products: " + shelfA);
    require(
        shelfA.get("p_common") == 700,
        "VIP class 1 shelf persisted effective discount price 700 for p_common: " + shelfA);

    var renewB =
        P12EntitlementTransactions.renewIntrusionShopAtomic(
            stateDao, CHAR_PLAIN_CLASS2, quotaRule, "plain_c2");
    require(renewB != null, "Plain class 2 intrusion renew succeeded");
    Map<String, Integer> shelfB = readShelfPrices(db, CHAR_PLAIN_CLASS2);
    require(
        shelfB.equals(Map.of("p_common", 700)),
        "Plain class 2 shelf strictly filters class1/vip/invalid_disc and stores 700: " + shelfB);
  }

  private static void verifyCatalogOverloadsAndCountConsistency(Database db) throws Exception {
    FeatureDb featureDb = new FeatureDb(db);

    List<String> vipExcludeNew =
        CashCatalogQueries.productsByCategoryId(
                featureDb, CAT_ID, 20, true, 0, ACCT_VIP_CLASS1, 1)
            .stream()
            .map(FeatureDb.Product::productId)
            .toList();
    require(
        vipExcludeNew.equals(List.of("p_common", "p_class1", "p_vip")),
        "VIP class 1 productsByCategoryId(excludeNew=true): " + vipExcludeNew);
    require(
        CashCatalogQueries.countByCategoryId(featureDb, CAT_ID, true, ACCT_VIP_CLASS1, 1) == 3,
        "VIP class 1 countByCategoryId(excludeNew=true) == 3");

    List<String> vipIncludeNew =
        CashCatalogQueries.productsByCategoryId(
                featureDb, CAT_ID, 20, false, 0, ACCT_VIP_CLASS1, 1)
            .stream()
            .map(FeatureDb.Product::productId)
            .toList();
    require(
        vipIncludeNew.equals(List.of("p_common", "p_class1", "p_vip", "p_new")),
        "VIP class 1 productsByCategoryId(excludeNew=false): " + vipIncludeNew);
    require(
        CashCatalogQueries.countByCategoryId(featureDb, CAT_ID, false, ACCT_VIP_CLASS1, 1) == 4,
        "VIP class 1 countByCategoryId(excludeNew=false) == 4");

    List<String> plainExcludeNew =
        CashCatalogQueries.productsByCategoryId(
                featureDb, CAT_ID, 20, true, 0, ACCT_PLAIN_CLASS2, 2)
            .stream()
            .map(FeatureDb.Product::productId)
            .toList();
    require(
        plainExcludeNew.equals(List.of("p_common")),
        "Plain class 2 productsByCategoryId(excludeNew=true): " + plainExcludeNew);
    require(
        CashCatalogQueries.countByCategoryId(featureDb, CAT_ID, true, ACCT_PLAIN_CLASS2, 2) == 1,
        "Plain class 2 countByCategoryId(excludeNew=true) == 1");
  }

  private static void verifyFeaturedNewProductsAndParity(Database db) throws Exception {
    FeatureDb featureDb = new FeatureDb(db);

    require(
        CashCatalogQueries.countFeatured(featureDb, ACCT_VIP_CLASS1, 1) == 3,
        "VIP class 1 countFeatured == 3");
    List<String> featVip =
        CashCatalogQueries.productsFeatured(featureDb, 20, 0, ACCT_VIP_CLASS1, 1).stream()
            .map(FeatureDb.Product::productId)
            .toList();
    require(
        featVip.equals(List.of("p_common", "p_class1", "p_vip")),
        "VIP class 1 productsFeatured: " + featVip);

    List<String> newVip =
        CashCatalogQueries.productsNew(featureDb, 20, 0, ACCT_VIP_CLASS1, 1).stream()
            .map(FeatureDb.Product::productId)
            .toList();
    require(newVip.equals(List.of("p_new")), "VIP class 1 productsNew: " + newVip);

    List<String> newPlain =
        CashCatalogQueries.productsNew(featureDb, 20, 0, ACCT_PLAIN_CLASS2, 2).stream()
            .map(FeatureDb.Product::productId)
            .toList();
    require(newPlain.isEmpty(), "Plain class 2 productsNew hides class1+vip p_new: " + newPlain);

    List<String> prodsVip =
        CashCatalogQueries.products(featureDb, "CONSUME", "SUB1", false, 20, ACCT_VIP_CLASS1, 1)
            .stream()
            .map(FeatureDb.Product::productId)
            .toList();
    require(
        prodsVip.equals(List.of("p_common", "p_class1", "p_vip", "p_new")),
        "VIP class 1 products(): " + prodsVip);

    try (Connection c = db.open()) {
      List<String> hotVip =
          CashCatalogQueries.queryHotProducts(c, ACCT_VIP_CLASS1, 1, CAT_ID, 20, false).stream()
              .map(FeatureDb.Product::productId)
              .toList();
      require(
          Set.copyOf(hotVip).equals(Set.of("p_common", "p_class1", "p_vip", "p_new")),
          "queryHotProducts matches productsByCategoryId visibility: " + hotVip);
      require(
          CashCatalogQueries.queryProductDetail(c, ACCT_VIP_CLASS1, 1, 5003L) != null,
          "queryProductDetail visible for VIP");
      require(
          CashCatalogQueries.queryProductDetail(c, ACCT_PLAIN_CLASS2, 2, 5003L) == null,
          "queryProductDetail hidden for non-VIP");
    }
  }

  private static void verifyLegacySignatureCompatibility(Database db) throws Exception {
    FeatureDb featureDb = new FeatureDb(db);
    require(
        featureDb.countByCategoryId(CAT_ID) == 1,
        "Legacy FeatureDb.countByCategoryId defaults to (0L, 0, excludeNew=false)");
    require(
        CashCatalogQueries.countByCategoryId(featureDb, CAT_ID, true) == 1,
        "3-arg countByCategoryId(owner, catId, excludeNew) defaults to (0L, 0)");

    Method legacyIntrusion =
        CashCatalogQueries.class.getDeclaredMethod(
            "listIntrusionCandidates", Connection.class, int.class);
    try (Connection c = db.open()) {
      List<?> reflected = (List<?>) legacyIntrusion.invoke(null, c, 10);
      require(reflected.size() == 1, "Legacy 2-arg listIntrusionCandidates hides class/VIP items");
      var candidate = (CashCatalogQueries.IntrusionCandidate) reflected.get(0);
      require(
          "p_common".equals(candidate.productId()) && candidate.pricePoint() == 700,
          "Legacy 2-arg listIntrusionCandidates uses effectivePrice 700: " + candidate);
    }
  }

  public static void main(String[] args) throws Exception {
    Path workDir =
        args.length > 0 ? Path.of(args[0]) : Files.createTempDirectory("cash-catalog-c10-");
    Files.createDirectories(workDir);
    Path dbPath = workDir.resolve("c10-catalog.sqlite");
    Files.deleteIfExists(dbPath);
    try (Database db = openIsolatedDb(dbPath)) {
      try {
        verifyIntrusionShopIdentityAndDiscount(db);
        verifyCatalogOverloadsAndCountConsistency(db);
        verifyFeaturedNewProductsAndParity(db);
        verifyLegacySignatureCompatibility(db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
    System.out.println("PASS CashCatalogIdentityAndIntrusionRegression");
  }
}
