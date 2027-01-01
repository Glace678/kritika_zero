// 【职责】在隔离临时 SQLite 库中通过公开入口 FeatureSchema.apply 验证商城目录种子默认生产安全与显式开发开关。
// 【上下游】调用 FeatureSchema.apply(Database)；核对 cash_product 定价、限购、售卖期、支付开关、测试品、会员与宠物上架状态。
// 【不变量】仅操作临时 SQLite 文件，finally 清理系统属性与临时文件，不触碰真实存档。
// 【复核】javac --release 21 编译并以 java -ea org.jfzr.hardening.L146CatalogSeedsSafetyTest 运行。

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureSchema;

public final class L146CatalogSeedsSafetyTest {
  private static final String DEV_OVERRIDES_PROP = "jfzr.catalog.allowDevOverrides";

  private L146CatalogSeedsSafetyTest() {}

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("L146CatalogSeedsSafetyTest failed: " + label);
    }
  }

  private static Database createIsolatedDb(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,"
              + "item_row_id INTEGER NOT NULL DEFAULT 0,"
              + "item_id TEXT NOT NULL,"
              + "tab INTEGER NOT NULL DEFAULT 0,"
              + "slot_index INTEGER NOT NULL DEFAULT 0,"
              + "stack_count INTEGER NOT NULL DEFAULT 1,"
              + "equipped INTEGER NOT NULL DEFAULT 0,"
              + "enhance_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_fatigue("
              + "character_id INTEGER PRIMARY KEY,"
              + "business_day TEXT,"
              + "base_spent INTEGER NOT NULL DEFAULT 0,"
              + "membership_spent INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat("
              + "character_id INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_guild("
              + "id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 1,"
              + " novice INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_member("
              + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_equipment("
              + "character_id INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_instance_status("
              + "instance_id INTEGER PRIMARY KEY)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY,"
              + "Id TEXT,"
              + "Name_cn TEXT,"
              + "src_file TEXT,"
              + "EquipInfo_EquipPart TEXT,"
              + "Grade TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS CashOptionTable("
              + "row_id INTEGER PRIMARY KEY,"
              + "Id TEXT,"
              + "CashOptionId TEXT,"
              + "Item_row_id INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS ItemPackageInfo(Id TEXT)");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, Name_cn, src_file, EquipInfo_EquipPart, Grade)"
              + " VALUES"
              + "(1001, 'Item_Appraise_Test', '装备鉴定卷轴', 'ItemInfo.xml', '', 'RARE'),"
              + "(1002, 'Cash_Contract_Membership_2Day', '疾风贵族会员券', 'CashConsume.xml', '', 'EPIC'),"
              + "(1003, 'Avatar_Head_Sample', '示例时装头饰', 'ItemInfo.xml', 'HEAD', 'LEGENDARY'),"
              + "(1004, 'Cash_Consume_Potion', '商城药水示例', 'CashConsume.xml', '', 'RARE'),"
              + "(1005, 'Pkg_Starter_Box', '新手礼包示例', 'ItemInfo.xml', '', 'EPIC'),"
              + "(1006, 'Pkg_Avatar_SET_Box', '时装套装礼包示例', 'ItemInfo.xml', '', 'EPIC'),"
              + "(1007, 'Acc_Ring_Sample', '示例戒指', 'ItemInfo.xml', 'FINGER', 'RARE'),"
              + "(1008, 'Acc_Ear_Sample', '示例耳环', 'ItemInfo.xml', 'EAR', 'RARE')");
      st.execute(
          "INSERT INTO CashOptionTable(row_id, Id, CashOptionId, Item_row_id)"
              + " VALUES(2001, 'CO_AVATAR_HEAD_01', 'AvatarHEAD_01', 1003)");
      st.execute(
          "INSERT INTO ItemPackageInfo(Id) VALUES('Pkg_Starter_Box'), ('Pkg_Avatar_SET_Box')");
    }
    return db;
  }

  private static int queryInt(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "expected row for: " + sql);
        return rs.getInt(1);
      }
    }
  }

  private static String queryText(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "expected row for: " + sql);
        return rs.getString(1);
      }
    }
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  private static void testCase1PricingLimitSaleWindowAndCashUsable(Path dir) throws Exception {
    Path dbPath = dir.resolve("case1_pricing.db");
    try (Database db = createIsolatedDb(dbPath)) {
      FeatureSchema.apply(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO cash_product("
                + "product_id, source, item_row_id, item_id, category, sub_category,"
                + "price_point, discount_price, on_shelf, purchase_limit,"
                + "sale_period_start, sale_period_end, is_cash_usable, is_kpoint_usable)"
                + " VALUES('P_CUSTOM', 'Manual', 1001, 'Item_Appraise_Test', 'CONSUME', '',"
                + " 1200, 980, 1, 3, '2026-01-01', '2026-12-31', 0, 1)");
      }
      FeatureSchema.apply(db);

      check(queryInt(db, "SELECT price_point FROM cash_product WHERE product_id=?", "P_CUSTOM") == 1200,
          "P_CUSTOM price_point preserved as 1200");
      check(queryInt(db, "SELECT discount_price FROM cash_product WHERE product_id=?", "P_CUSTOM") == 980,
          "P_CUSTOM discount_price preserved as 980");
      check(queryInt(db, "SELECT purchase_limit FROM cash_product WHERE product_id=?", "P_CUSTOM") == 3,
          "P_CUSTOM purchase_limit preserved as 3");
      check("2026-01-01".equals(
              queryText(db, "SELECT sale_period_start FROM cash_product WHERE product_id=?", "P_CUSTOM")),
          "P_CUSTOM sale_period_start preserved");
      check("2026-12-31".equals(
              queryText(db, "SELECT sale_period_end FROM cash_product WHERE product_id=?", "P_CUSTOM")),
          "P_CUSTOM sale_period_end preserved");
      check(queryInt(db, "SELECT is_cash_usable FROM cash_product WHERE product_id=?", "P_CUSTOM") == 0,
          "P_CUSTOM is_cash_usable preserved as 0");
      check(queryInt(db, "SELECT is_kpoint_usable FROM cash_product WHERE product_id=?", "P_CUSTOM") == 1,
          "P_CUSTOM is_kpoint_usable preserved as 1");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void testCase2GenericTestBlockedAndLegacyOffShelf(Path dir) throws Exception {
    Path dbPath = dir.resolve("case2_generic.db");
    try (Database db = createIsolatedDb(dbPath)) {
      FeatureSchema.apply(db);
      check(queryInt(db, "SELECT COUNT(*) FROM cash_product WHERE source='GenericTest' AND on_shelf=1") == 0,
          "default mode inserts no on-shelf GenericTest product");
      check(queryInt(db, "SELECT COUNT(*) FROM cash_product WHERE source='GenericTest'") == 0,
          "default mode inserts no GenericTest row at all");

      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO cash_product("
                + "product_id, source, item_row_id, item_id, category, sub_category,"
                + "price_point, on_shelf, purchase_limit, category_id)"
                + " VALUES('LEGACY_GENERIC', 'GenericTest', 1001, 'Item_Appraise_Test',"
                + " 'CONSUME', '', 1, 1, 9999, 202)");
      }
      FeatureSchema.apply(db);

      check(queryInt(db, "SELECT on_shelf FROM cash_product WHERE product_id=?", "LEGACY_GENERIC") == 0,
          "residual GenericTest product automatically set to on_shelf=0");
      check(queryInt(db, "SELECT category_id FROM cash_product WHERE product_id=?", "LEGACY_GENERIC") == 202,
          "seedGenericCategory skipped in default mode");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void testCase3MembershipSafeDefaultsAndLegacyCleanup(Path dir) throws Exception {
    Path dbPath = dir.resolve("case3_membership.db");
    try (Database db = createIsolatedDb(dbPath)) {
      FeatureSchema.apply(db);

      for (String id : new String[] {
          "JFZR_Membership_30D", "JFZR_Membership_180D", "JFZR_Membership_365D"}) {
        check(queryInt(db, "SELECT on_shelf FROM cash_product WHERE product_id=?", id) == 0,
            id + " seeded with on_shelf=0 in default mode");
      }

      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        // Simulate operator-configured formal membership (must be preserved).
        st.execute(
            "UPDATE cash_product SET price_point=3000, on_shelf=1"
                + " WHERE product_id='JFZR_Membership_30D'");
        // Simulate historical auto-generated 1-point on-shelf membership (must be taken off-shelf).
        st.execute(
            "UPDATE cash_product SET price_point=1, on_shelf=1"
                + " WHERE product_id='JFZR_Membership_180D'");
        st.execute(
            "INSERT INTO cash_product("
                + "product_id, source, cash_option_id, item_row_id, item_id, category,"
                + "sub_category, price_point, on_shelf, purchase_limit, memo, sort)"
                + " VALUES('JFZR_Membership_LEGACY_1PT', 'generated', 'MemberShip', 1002,"
                + " 'Cash_Contract_Membership_2Day', 'MEMBERSHIP', 'MEMBERSHIP', 1, 1, 0, '30', 900099)");
      }
      FeatureSchema.apply(db);

      check(queryInt(db, "SELECT price_point FROM cash_product WHERE product_id=?", "JFZR_Membership_30D") == 3000,
          "operator-configured membership price_point=3000 preserved");
      check(queryInt(db, "SELECT on_shelf FROM cash_product WHERE product_id=?", "JFZR_Membership_30D") == 1,
          "operator-configured membership on_shelf=1 preserved");
      check(queryInt(db, "SELECT on_shelf FROM cash_product WHERE product_id=?", "JFZR_Membership_180D") == 0,
          "legacy generated 1-point membership 180D taken off-shelf");
      check(queryInt(db, "SELECT on_shelf FROM cash_product WHERE product_id=?", "JFZR_Membership_LEGACY_1PT") == 0,
          "legacy generated 1-point membership row taken off-shelf");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void testCase4OffShelfPetsNeverRelisted(Path dir) throws Exception {
    Path dbPath = dir.resolve("case4_pets.db");
    try (Database db = createIsolatedDb(dbPath)) {
      FeatureSchema.apply(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO cash_product("
                + "product_id, source, item_row_id, item_id, category, sub_category,"
                + "price_point, on_shelf, category_id)"
                + " VALUES"
                + "('PET_ON', 'Manual', 1001, 'ITEM_PET_ON', 'CONSUME', '', 500, 1, 0),"
                + "('PET_OFF', 'Manual', 1001, 'ITEM_PET_OFF', 'CONSUME', '', 500, 0, 0)");
      }
      FeatureSchema.apply(db);

      check(queryInt(db, "SELECT category_id FROM cash_product WHERE product_id=?", "PET_ON") == 501,
          "PET_ON categorized to category_id=501");
      check(queryInt(db, "SELECT on_shelf FROM cash_product WHERE product_id=?", "PET_ON") == 1,
          "PET_ON remains on_shelf=1");
      check(queryInt(db, "SELECT on_shelf FROM cash_product WHERE product_id=?", "PET_OFF") == 0,
          "PET_OFF strictly stays on_shelf=0");
      check(queryInt(db, "SELECT category_id FROM cash_product WHERE product_id=?", "PET_OFF") != 501,
          "PET_OFF is not placed into pet category 501");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void testCase5ExplicitDevOverrideOptIn(Path dir) throws Exception {
    Path dbPath = dir.resolve("case5_dev_override.db");
    String previous = System.getProperty(DEV_OVERRIDES_PROP);
    try (Database db = createIsolatedDb(dbPath)) {
      FeatureSchema.apply(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("DELETE FROM cash_product");
        st.execute(
            "INSERT INTO cash_product("
                + "product_id, source, item_row_id, item_id, category, sub_category,"
                + "price_point, discount_price, on_shelf, purchase_limit, is_cash_usable,"
                + "category_id, product_type)"
                + " VALUES"
                + "('P_DEV', 'Manual', 1001, 'Item_Appraise_Test', 'CONSUME', '', 1200, 980, 1, 3, 0, 102, 2),"
                + "('PET_OFF_DEV', 'Manual', 1001, 'ITEM_PET_OFF_DEV', 'CONSUME', '', 500, 0, 0, 1, 1, 0, 1)");
      }
      System.setProperty(DEV_OVERRIDES_PROP, "true");
      FeatureSchema.apply(db);

      check(queryInt(db, "SELECT price_point FROM cash_product WHERE product_id=?", "P_DEV") == 90,
          "dev override updates P_DEV price_point to 90");
      check(queryInt(db, "SELECT is_cash_usable FROM cash_product WHERE product_id=?", "P_DEV") == 1,
          "dev override sets is_cash_usable=1");
      check(queryInt(db, "SELECT product_type FROM cash_product WHERE product_id=?", "P_DEV") == 1,
          "dev override forces P_DEV product_type to 1");
      check(queryInt(db, "SELECT COUNT(*) FROM cash_product WHERE source='GenericTest' AND on_shelf=1 AND category_id=101") == 1,
          "dev override seeds and categorizes GenericTest");
      check(queryInt(db, "SELECT on_shelf FROM cash_product WHERE product_id=?", "JFZR_Membership_30D") == 1,
          "dev override seeds membership with on_shelf=1");
      check(queryInt(db, "SELECT on_shelf FROM cash_product WHERE product_id=?", "PET_OFF_DEV") == 0,
          "even under dev override, seedPetCategory never re-lists off-shelf pets");
      for (String src : new String[] {"CashOptionTable", "CashConsume", "ItemPackage", "Accessory"}) {
        check(
            queryInt(
                    db,
                    "SELECT COUNT(*) FROM cash_product WHERE source=? AND on_shelf=1",
                    src)
                > 0,
            "dev override seeds on_shelf=1 rows for source=" + src);
      }
    } finally {
      if (previous == null) {
        System.clearProperty(DEV_OVERRIDES_PROP);
      } else {
        System.setProperty(DEV_OVERRIDES_PROP, previous);
      }
      deleteDbFiles(dbPath);
    }
  }

  private static void testCase6ProdFourSeedSourcesOffShelfAndNoAutoInsertOnExistingDb(Path dir)
      throws Exception {
    Path dbPath = dir.resolve("case6_four_sources_prod.db");
    try (Database db = createIsolatedDb(dbPath)) {
      FeatureSchema.apply(db);

      for (String src : new String[] {"CashOptionTable", "CashConsume", "ItemPackage", "Accessory"}) {
        check(
            queryInt(db, "SELECT COUNT(*) FROM cash_product WHERE source=?", src) > 0,
            "cold start seeds offline skeleton for source=" + src);
      }
      check(
          queryInt(
                  db,
                  "SELECT COUNT(*) FROM cash_product WHERE source IN"
                      + " ('CashOptionTable','CashConsume','ItemPackage','Accessory') AND"
                      + " on_shelf=1")
              == 0,
          "prod default mode keeps all four fallback seed sources off-shelf (on_shelf=0)");
      check(
          queryInt(db, "SELECT category_id FROM cash_product WHERE product_id=?", "Pkg_Avatar_SET_Box")
              == 11,
          "SET package seeded with category_id=11");
      check(
          queryInt(db, "SELECT category_id FROM cash_product WHERE product_id=?", "Pkg_Starter_Box")
              == 202,
          "normal package seeded with category_id=202");

      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        // Operator adjusts a package category and prices an avatar formally.
        st.execute("UPDATE cash_product SET category_id=203 WHERE product_id='Pkg_Starter_Box'");
        st.execute(
            "UPDATE cash_product SET price_point=8800, on_shelf=1, purchase_limit=5"
                + " WHERE product_id='CO_AVATAR_HEAD_01'");
        // Simulate new catalog resource rows added after production launch.
        st.execute(
            "INSERT INTO ItemInfo(row_id, Id, Name_cn, src_file, EquipInfo_EquipPart, Grade)"
                + " VALUES"
                + "(1009, 'Avatar_New_Prod', '新增时装', 'ItemInfo.xml', 'HEAD', 'EPIC'),"
                + "(1010, 'Cash_Consume_New', '新增消耗品', 'CashConsume.xml', '', 'RARE'),"
                + "(1011, 'Pkg_New_Prod', '新增礼包', 'ItemInfo.xml', '', 'EPIC'),"
                + "(1012, 'Acc_New_Neck', '新增项链', 'ItemInfo.xml', 'NECK', 'RARE')");
        st.execute(
            "INSERT INTO CashOptionTable(row_id, Id, CashOptionId, Item_row_id)"
                + " VALUES(2002, 'CO_AVATAR_NEW_02', 'AvatarHEAD_02', 1009)");
        st.execute("INSERT INTO ItemPackageInfo(Id) VALUES('Pkg_New_Prod')");
      }
      FeatureSchema.apply(db);

      for (String newId :
          new String[] {"CO_AVATAR_NEW_02", "Cash_Consume_New", "Pkg_New_Prod", "Acc_New_Neck"}) {
        check(
            queryInt(db, "SELECT COUNT(*) FROM cash_product WHERE product_id=?", newId) == 0,
            "existing prod db does not auto-insert new fallback product " + newId);
      }
      check(
          queryInt(db, "SELECT category_id FROM cash_product WHERE product_id=?", "Pkg_Starter_Box")
              == 203,
          "operator-adjusted package category_id=203 preserved on restart");
      check(
          queryInt(db, "SELECT price_point FROM cash_product WHERE product_id=?", "CO_AVATAR_HEAD_01")
              == 8800,
          "operator-configured formal avatar price_point=8800 preserved");
      check(
          queryInt(db, "SELECT on_shelf FROM cash_product WHERE product_id=?", "CO_AVATAR_HEAD_01")
              == 1,
          "operator-configured formal avatar on_shelf=1 preserved");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void testCase7ProductTypePreservedAndMissingBackfilled(Path dir)
      throws Exception {
    Path dbPath = dir.resolve("case7_product_type.db");
    try (Database db = createIsolatedDb(dbPath)) {
      FeatureSchema.apply(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO cash_product("
                + "product_id, source, item_row_id, item_id, category, sub_category,"
                + "price_point, on_shelf, product_type)"
                + " VALUES"
                + "('P_NON_CASH_TYPE2', 'Manual', 1001, 'Item_Appraise_Test', 'CONSUME', '', 500, 1, 2),"
                + "('P_NON_CASH_TYPE3', 'Manual', 1001, 'Item_Appraise_Test', 'CONSUME', '', 600, 1, 3),"
                + "('P_MISSING_TYPE0', 'Manual', 1001, 'Item_Appraise_Test', 'CONSUME', '', 700, 1, 0)");
      }
      FeatureSchema.apply(db);

      check(
          queryInt(db, "SELECT product_type FROM cash_product WHERE product_id=?", "P_NON_CASH_TYPE2")
              == 2,
          "non-cash product_type=2 preserved in prod default mode");
      check(
          queryInt(db, "SELECT product_type FROM cash_product WHERE product_id=?", "P_NON_CASH_TYPE3")
              == 3,
          "non-cash product_type=3 preserved in prod default mode");
      check(
          queryInt(db, "SELECT product_type FROM cash_product WHERE product_id=?", "P_MISSING_TYPE0")
              == 1,
          "missing product_type=0 backfilled to 1 in prod default mode");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void testCase8MembershipCategoryIdMappedTo301(Path dir) throws Exception {
    Path dbPath = dir.resolve("case8_membership_cat.db");
    try (Database db = createIsolatedDb(dbPath)) {
      FeatureSchema.apply(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO cash_product("
                + "product_id, source, item_row_id, item_id, category, sub_category,"
                + "price_point, on_shelf, category_id)"
                + " VALUES('P_MEMBERSHIP_UNCAT', 'Manual', 1002, 'Cash_Contract_Membership_2Day',"
                + " 'MEMBERSHIP', 'MEMBERSHIP', 3000, 1, 0)");
      }
      FeatureSchema.apply(db);

      check(
          queryInt(db, "SELECT category_id FROM cash_product WHERE product_id=?", "P_MEMBERSHIP_UNCAT")
              == 301,
          "MEMBERSHIP product with category_id=0 mapped to 301 (not 202)");
      check(
          queryInt(db, "SELECT category_id FROM cash_product WHERE product_id=?", "JFZR_Membership_30D")
              == 301,
          "seeded JFZR_Membership_30D mapped to category_id=301 on fillCategoryId");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  public static void main(String[] args) throws Exception {
    String previous = System.getProperty(DEV_OVERRIDES_PROP);
    Path dir = Files.createTempDirectory("l146-catalog-seeds-safety-");
    try {
      System.clearProperty(DEV_OVERRIDES_PROP);
      testCase1PricingLimitSaleWindowAndCashUsable(dir);
      testCase2GenericTestBlockedAndLegacyOffShelf(dir);
      testCase3MembershipSafeDefaultsAndLegacyCleanup(dir);
      testCase4OffShelfPetsNeverRelisted(dir);
      testCase5ExplicitDevOverrideOptIn(dir);
      testCase6ProdFourSeedSourcesOffShelfAndNoAutoInsertOnExistingDb(dir);
      testCase7ProductTypePreservedAndMissingBackfilled(dir);
      testCase8MembershipCategoryIdMappedTo301(dir);
      System.out.println("L146CatalogSeedsSafetyTest PASSED (8 cases)");
    } finally {
      if (previous == null) {
        System.clearProperty(DEV_OVERRIDES_PROP);
      } else {
        System.setProperty(DEV_OVERRIDES_PROP, previous);
      }
      Files.deleteIfExists(dir);
    }
  }
}
