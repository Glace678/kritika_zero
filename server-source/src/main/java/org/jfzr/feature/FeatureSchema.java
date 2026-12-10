package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class FeatureSchema {
  private static final Logger log = LoggerFactory.getLogger(FeatureSchema.class);

  private FeatureSchema() {
  }

  public static void apply(Database database) {
    apply(database, null);
  }

  public static void apply(Database database, String resourceRoot) {
    final long start = System.nanoTime();
    boolean skipped = false;
    String source = readSourceStamp(resourceRoot);
    try (Connection c = database.open(); WriteTxn tx = new WriteTxn(c)) {
      createTables(c);
      Phase3Gear.schema(c);
      SoloGuildProgress.schema(c);
      Phase3Gear.revisions(c);
      Phase4FeatureSchema.apply(c);
      addColumns(c);
      try (var inventory = c.createStatement();
           var columns = inventory.executeQuery("SELECT 1 FROM pragma_table_info('character_inventory') WHERE name='item_serial'")) {
        if (columns.next()) try (var index = c.createStatement()) {
          index.execute("CREATE INDEX IF NOT EXISTS idx_inventory_item_serial ON character_inventory(item_serial)");
        }
      }
      if (source != null) {
        skipped = SeedStamp.matches(c, source);
        if (!skipped) {
          SeedStamp.clear(c);
          seedCatalog(c);
          SeedStamp.installInvalidators(c);
          SeedStamp.store(c, source);
        }
      } else {
        SeedStamp.clear(c);
        seedCatalog(c);
      }

      // These small migrations are not part of the materialized product catalog.
      seedVipRules(c);
      resetCashPoint(c);
      tx.commit();
    } catch (Exception failure) {
      throw new IllegalStateException("[feature] schema migration failed", failure);
    }

    log.info("[feature] catalog seed={} products={} time_ms={}", skipped ? "unchanged/skip" : "full",
        count(database, "cash_product"), (System.nanoTime() - start) / 1_000_000);
  }

  private static String readSourceStamp(String root) {
    if (!Boolean.parseBoolean(System.getProperty("jfzr.phase4.featureSeed", "true"))) return null;
    try {
      return SeedStamp.sourceDigest(root);
    } catch (Exception failure) {
      log.warn("[feature] source fingerprint unavailable; using full catalog pass: {}", failure.toString());
      return null;
    }
  }

  private static void seedCatalog(Connection c) throws Exception {
    seedProducts(c);
    markFeatured(c);
    seedGenericProduct(c);
    seedConsumeProducts(c);
    seedPackageProducts(c);
    seedAccessoryProducts(c);
    fillCategoryId(c);
    fillProductName(c);
    fillOidProduct(c);
    applyUserSalePolicy(c);
    applyProductTagNew(c);
    seedShopCategories(c);
    applyCategoryFromEquipPart(c);
    seedGenericCategory(c);
    seedPetCategory(c);
    applyCashProductType(c);
    applyCashOnlyUsable(c);
    seedNewFlag(c);
    seedMembership(c);
  }

  private static final class SeedStamp {
    // Bump on any change to the catalog seed rules or their source-column dependencies.
    private static final String VERSION = "1";
    private static final String MARKER = "feature_schema_seed_version";
    private static final String SOURCES = "feature_schema_seed_source_sha256";
    private static final List<String> TABLES = List.of("ItemInfo", "CashOptionTable", "cash_product", "cash_shop_category");
    private static final List<String> VERBS = List.of("INSERT", "UPDATE", "DELETE");
    // sold_count is intentionally excluded: sales do not change any seeded catalog field.
    private static final String CATALOG_COLUMNS = "id,product_id,source,cash_option_id,item_row_id,item_id,"
        + "category,sub_category,price_point,on_shelf,purchase_limit,featured,memo,sort,category_id,"
        + "product_name,oid_product,discount_price,is_cash_usable,is_kpoint_usable,product_type,product_tag,is_new,"
        + "sale_period_start,sale_period_end";

    private static String sourceDigest(String root) throws Exception {
      var digest = MessageDigest.getInstance("SHA-256");
      if (root != null && !root.isBlank()) {
        Path db = Path.of(root).resolve("Common/Database");
        var paths = new ArrayList<Path>();
        if (Files.isDirectory(db)) {
          try (var children = Files.list(db)) {
            children.filter(Files::isRegularFile).filter(SeedStamp::catalogSource).forEach(paths::add);
          }
          for (String directory : List.of("Item", "CashOption", "CashOptionTable")) {
            if (!Files.isDirectory(db.resolve(directory))) continue;
            try (var children = Files.walk(db.resolve(directory))) {
              children.filter(Files::isRegularFile).filter(p -> p.getFileName().toString()
                  .toLowerCase(Locale.ROOT).endsWith(".xml")).forEach(paths::add);
            }
          }
        }

        paths.sort(Comparator.comparing(p -> portable(db.relativize(p))));
        for (Path source : paths) {
          field(digest, portable(db.relativize(source)));
          field(digest, Long.toString(Files.size(source)));
          field(digest, Long.toString(Files.getLastModifiedTime(source).toMillis()));
        }
      }
      return HexFormat.of().formatHex(digest.digest());
    }

    private static String portable(Path relative) {
      return relative.toString().replace(java.io.File.separatorChar, '/');
    }

    private static boolean catalogSource(Path source) {
      String name = source.getFileName().toString().toLowerCase(Locale.ROOT);
      return name.equals("dblist.xml") || name.startsWith("fontconfig") && name.endsWith(".txt")
          || name.endsWith(".xml") && (name.startsWith("cash") || name.startsWith("item"));
    }

    private static void field(MessageDigest digest, String value) {
      if (value == null) {
        digest.update((byte) 0);
        return;
      }
      digest.update((byte) 1);
      byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
      int n = utf8.length;
      for (int shift = 24; shift >= 0; shift -= 8) {
        digest.update((byte) (n >>> shift));
      }
      digest.update(utf8);
    }

    private static String catalogDigest(Connection c) throws Exception {
      var digest = MessageDigest.getInstance("SHA-256");
      try (var statement = c.createStatement()) {
        rows(digest, statement, "SELECT " + CATALOG_COLUMNS + " FROM cash_product ORDER BY id");
        boolean categoryTable;
        try (var r = statement.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='cash_shop_category'")) {
          categoryTable = r.next();
        }
        if (categoryTable) rows(digest, statement, "SELECT id,name FROM cash_shop_category ORDER BY id");
      }
      return HexFormat.of().formatHex(digest.digest());
    }

    private static void rows(MessageDigest digest, Statement statement, String sql) throws Exception {
      field(digest, sql);
      try (var rows = statement.executeQuery(sql)) {
        int columns = rows.getMetaData().getColumnCount();
        while (rows.next()) {
          for (int i = 1; i <= columns; i++) field(digest, rows.getString(i));
        }
      }
    }

    private static boolean matches(Connection c, String source) throws Exception {
      try (var q = c.prepareStatement("SELECT v FROM feature_state WHERE k=?")) {
        if (!VERSION.equals(read(q, MARKER)) || !source.equals(read(q, SOURCES))) return false;
      }
      try (var q = c.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='trigger' AND name=?")) {
        for (String table : TABLES) for (String verb : VERBS) {
          q.setString(1, trigger(table, verb));
          try (var rows = q.executeQuery()) {
            if (!rows.next()) return false;
          }
        }
      }
      return true;
    }

    private static String read(PreparedStatement query, String key) throws Exception {
      query.setString(1, key);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }

    private static String trigger(String table, String verb) {
      return "feature_seed_invalidate_" + table.toLowerCase(Locale.ROOT) + "_" + verb.toLowerCase(Locale.ROOT);
    }

    private static void installInvalidators(Connection c) throws Exception {
      try (var statement = c.createStatement()) {
        for (String table : TABLES) for (String verb : VERBS) {
          String operation = table.equals("cash_product") && verb.equals("UPDATE")
              ? "UPDATE OF " + CATALOG_COLUMNS : verb;
          // Only constant SQL identifiers are interpolated. The marker is written after seeding.
          statement.execute("CREATE TRIGGER IF NOT EXISTS " + trigger(table, verb) + " AFTER "
              + operation + " ON " + table + " WHEN EXISTS(SELECT 1 FROM feature_state WHERE k='" + MARKER
              + "') BEGIN DELETE FROM feature_state WHERE k IN ('" + MARKER + "','" + SOURCES + "'); END");
        }
      }
    }

    private static void clear(Connection c) throws Exception {
      try (var q = c.prepareStatement("DELETE FROM feature_state WHERE k IN (?,?)")) {
        q.setString(1, MARKER);
        q.setString(2, SOURCES);
        q.executeUpdate();
      }
    }

    private static void store(Connection c, String source) throws Exception {
      try (var q = c.prepareStatement("INSERT OR REPLACE INTO feature_state(k,v) VALUES(?,?)")) {
        q.setString(1, MARKER);
        q.setString(2, VERSION);
        q.executeUpdate();
        q.setString(1, SOURCES);
        q.setString(2, source);
        q.executeUpdate();
      }
    }
  }

  private static void createTables(Connection var0) throws Exception {
    try (Statement var1 = var0.createStatement()) {
      var1.executeUpdate(
        "CREATE TABLE IF NOT EXISTS cash_product(id INTEGER PRIMARY KEY AUTOINCREMENT,product_id TEXT NOT NULL UNIQUE,source TEXT NOT NULL DEFAULT 'CashOptionTable',cash_option_id TEXT,item_row_id INTEGER NOT NULL,item_id TEXT,category TEXT NOT NULL DEFAULT 'AVATAR',sub_category TEXT NOT NULL DEFAULT '',price_point INTEGER NOT NULL DEFAULT 1,on_shelf INTEGER NOT NULL DEFAULT 1,purchase_limit INTEGER NOT NULL DEFAULT 0,featured INTEGER NOT NULL DEFAULT 0,memo TEXT DEFAULT '',sort INTEGER NOT NULL DEFAULT 0)"
      );
      var1.executeUpdate("CREATE INDEX IF NOT EXISTS idx_cash_product_cat ON cash_product(category, sub_category, on_shelf)");
      var1.executeUpdate(
        "CREATE TABLE IF NOT EXISTS character_cash_storage(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,item_row_id INTEGER NOT NULL,item_id TEXT,product_id TEXT,status TEXT NOT NULL DEFAULT 'STORED',purchased_at TEXT DEFAULT CURRENT_TIMESTAMP,claimed_at TEXT,tab TEXT NOT NULL DEFAULT 'PURCHASE',slot_index INTEGER NOT NULL DEFAULT -1,stack_count INTEGER NOT NULL DEFAULT 1)"
      );
      var1.executeUpdate("CREATE INDEX IF NOT EXISTS idx_cash_storage_char ON character_cash_storage(character_id, status)");
      var1.executeUpdate(
        "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY,vip_point INTEGER NOT NULL DEFAULT 0,vip_step INTEGER NOT NULL DEFAULT 1,last_daily_grant TEXT,membership_expire TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP)"
      );
      var1.executeUpdate(
        "CREATE TABLE IF NOT EXISTS character_vip_reward(character_id INTEGER NOT NULL,step INTEGER NOT NULL,granted_at TEXT DEFAULT CURRENT_TIMESTAMP,PRIMARY KEY(character_id, step))"
      );
      var1.executeUpdate(
        "CREATE TABLE IF NOT EXISTS cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,account_id INTEGER, character_id INTEGER,product_id TEXT, price_point INTEGER, cash_point_after INTEGER,result TEXT, at TEXT DEFAULT CURRENT_TIMESTAMP)"
      );
      var1.executeUpdate("CREATE INDEX IF NOT EXISTS idx_receipt_role_product ON cash_purchase_log(character_id,product_id,result)");
      var1.executeUpdate("CREATE INDEX IF NOT EXISTS idx_receipt_account_product ON cash_purchase_log(account_id,product_id,result)");
      var1.executeUpdate("CREATE TABLE IF NOT EXISTS feature_state(k TEXT PRIMARY KEY, v TEXT)");
      var1.executeUpdate(
        "CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY, tier TEXT NOT NULL, sub INTEGER NOT NULL,min_point INTEGER NOT NULL)"
      );
      var1.executeUpdate("CREATE TABLE IF NOT EXISTS cash_point_reset(account_id INTEGER PRIMARY KEY, old_point INTEGER,at TEXT DEFAULT CURRENT_TIMESTAMP)");
      var1.executeUpdate(
        "CREATE TABLE IF NOT EXISTS inventory_tab_map(tab_value INTEGER PRIMARY KEY,scope TEXT NOT NULL,code TEXT NOT NULL,name_cn TEXT NOT NULL,evidence TEXT)"
      );
      var1.executeUpdate(
        "INSERT OR IGNORE INTO inventory_tab_map VALUES(0,'ROLE','EQUIPMENT_TAB','\u89d2\u8272-\u88c5\u5907','\u771f\u673a2026-10-30: \u7269\u54c1\u843d\u5165\u6b66\u5668\u9875')"
      );
      var1.executeUpdate(
        "INSERT OR IGNORE INTO inventory_tab_map VALUES(7,'PET','PET_CONSUME_TAB','\u5ba0\u7269-\u6d88\u8017\u54c1','\u771f\u673a2026-10-30: \u9996u32=7\u65f6\u843d\u5230\u5ba0\u7269\u6d88\u8017\u54c1\u9875')"
      );
    }
  }

  private static void addColumns(Connection var0) throws Exception {
    add(var0, "account", "bound_cash_point INTEGER NOT NULL DEFAULT 0");
    add(var0, "character_inventory", "option_choice TEXT");
    add(var0, "character_inventory", "expire_time TEXT");
    add(var0, "character_inventory", "tab INTEGER NOT NULL DEFAULT 0");
    add(var0, "account_vip", "noble_ticket_expire TEXT");
    add(var0, "account", "daily_time TEXT");
    add(var0, "game_character", "daily_time TEXT");
    add(var0, "game_character", "revive_stone INTEGER NOT NULL DEFAULT 0");
    add(var0, "game_character", "revive_stone_daily INTEGER NOT NULL DEFAULT 0");
    add(var0, "game_character", "revive_daily_date TEXT");
    add(var0, "game_character", "revive_stone_pccafe INTEGER NOT NULL DEFAULT 0");
    add(var0, "character_cash_storage", "tab TEXT NOT NULL DEFAULT 'PURCHASE'");
    add(var0, "character_cash_storage", "slot_index INTEGER NOT NULL DEFAULT -1");
    add(var0, "character_cash_storage", "stack_count INTEGER NOT NULL DEFAULT 1");
    add(var0, "cash_product", "oid_product INTEGER NOT NULL DEFAULT 0");
    add(var0, "cash_product", "product_name TEXT DEFAULT ''");
    add(var0, "cash_product", "item_count INTEGER NOT NULL DEFAULT 1");
    add(var0, "cash_product", "usable_class INTEGER NOT NULL DEFAULT 0");
    add(var0, "cash_product", "discount_price INTEGER NOT NULL DEFAULT 0");
    add(var0, "cash_product", "category_id INTEGER NOT NULL DEFAULT 0");
    add(var0, "cash_product", "expire_product INTEGER NOT NULL DEFAULT 0");
    add(var0, "cash_product", "kpoint_limit INTEGER NOT NULL DEFAULT 0");
    add(var0, "cash_product", "account_max_quantity INTEGER NOT NULL DEFAULT 0");
    add(var0, "cash_product", "purchase_interval INTEGER NOT NULL DEFAULT 0");
    add(var0, "cash_product", "sale_period_start TEXT DEFAULT ''");
    add(var0, "cash_product", "sale_period_end TEXT DEFAULT ''");
    add(var0, "cash_product", "is_refundable INTEGER NOT NULL DEFAULT 0");
    add(var0, "cash_product", "is_presentable INTEGER NOT NULL DEFAULT 0");
    add(var0, "cash_product", "is_cash_usable INTEGER NOT NULL DEFAULT 1");
    add(var0, "cash_product", "is_kpoint_usable INTEGER NOT NULL DEFAULT 1");
    add(var0, "cash_product", "is_mileage_usable INTEGER NOT NULL DEFAULT 0");
    add(var0, "cash_product", "is_gold_usable INTEGER NOT NULL DEFAULT 0");
    add(var0, "cash_product", "is_relation_sort_desc INTEGER NOT NULL DEFAULT 0");
    add(var0, "cash_product", "product_type INTEGER NOT NULL DEFAULT 0");
    add(var0, "cash_product", "product_tag INTEGER NOT NULL DEFAULT 0");
    add(var0, "cash_product", "limit_product_count INTEGER NOT NULL DEFAULT 0");
    add(var0, "cash_product", "sold_count INTEGER NOT NULL DEFAULT 0");
    add(var0, "cash_product", "order_category INTEGER NOT NULL DEFAULT 0");
    add(var0, "cash_product", "limit_week TEXT DEFAULT ''");
    add(var0, "cash_product", "limit_time TEXT DEFAULT ''");
    add(var0, "cash_product", "is_buyable_vip INTEGER NOT NULL DEFAULT 0");
    add(var0, "cash_product", "is_new INTEGER NOT NULL DEFAULT 0");
  }

  private static void applyCashOnlyUsable(Connection var0) throws Exception {
    try (Statement var1 = var0.createStatement()) {
      int var2 = var1.executeUpdate("UPDATE cash_product SET is_kpoint_usable = 0, is_cash_usable = 1 WHERE is_kpoint_usable <> 0 OR is_cash_usable <> 1");
      if (var2 > 0) {
        log.info("[feature] \u5546\u54c1\u6539\u4e3a\u4ec5\u70b9\u5238\u53ef\u7528\uff08is_kpoint_usable=0, is_cash_usable=1\uff09\uff1a{} \u884c", var2);
      }
    }
  }

  private static void applyCashProductType(Connection var0) throws Exception {
    try (Statement var1 = var0.createStatement()) {
      int var2 = var1.executeUpdate("UPDATE cash_product SET product_type = 1 WHERE product_type <> 1");
      if (var2 > 0) {
        log.info("[feature] \u5546\u54c1\u5e01\u79cd\u7f6e\u4e3a\u70b9\u5238\u5546\u57ce\uff08product_type=1 CASH_SHOP\uff09\uff1a{} \u884c", var2);
      }
    }
  }

  private static void applyGenericCategory(Connection var0) throws Exception {
    try (Statement var1 = var0.createStatement()) {
      int var2 = var1.executeUpdate("UPDATE cash_product SET category_id = 1, sub_category = '' WHERE category_id <> 1 OR sub_category <> ''");
      if (var2 > 0) {
        log.info(
          "[feature] \u5546\u54c1\u7edf\u4e00\u4e3a\u901a\u7528\u5206\u7c7b\uff08category_id=101 UNTRADABLE\uff0csub_category \u6e05\u7a7a\uff09\uff1a{} \u884c",
          var2
        );
      }
    }
  }

  private static void applyProductTagNew(Connection var0) throws Exception {
    try (Statement var1 = var0.createStatement()) {
      int var2 = var1.executeUpdate("UPDATE cash_product SET product_tag = 0 WHERE product_tag <> 0");
      if (var2 > 0) {
        log.info(
          "[feature] \u5546\u54c1 ProductTag \u7f6e NONE(0)\uff08\u7528\u6237\u53e3\u5f84\uff1a\u7531\u201c\u65b0\u54c1\u201d\u6539\u4e3a\u201c\u6240\u6709\u5546\u54c1\u201d\uff09\uff1a{} \u884c",
          var2
        );
      }
    }
  }

  private static void applyUserSalePolicy(Connection var0) throws Exception {
    try (Statement var1 = var0.createStatement()) {
      int var2 = var1.executeUpdate("UPDATE cash_product SET price_point = 90, discount_price = 90 WHERE price_point <> 90 OR discount_price <> 90");
      int var3 = var1.executeUpdate("UPDATE cash_product SET purchase_limit = 9999 WHERE purchase_limit <> 9999");
      int var4 = var1.executeUpdate(
        "UPDATE cash_product SET sale_period_start = '', sale_period_end = '' WHERE sale_period_start <> '' OR sale_period_end <> ''"
      );
      if (var2 + var3 + var4 > 0) {
        log.info(
          "[feature] \u5546\u54c1\u552e\u5356\u53e3\u5f84\uff1aPrice=DiscountPrice=90\uff08\u5361\u7247\u4ef7\u683c\u53d6 DiscountPrice\uff0c\u89c1 SlotController:1229\uff09{} \u884c / \u9650\u8d2d9999 {} \u884c / \u6e05\u552e\u5356\u671f {} \u884c",
          new Object[]{var2, var3, var4}
        );
      }
    }
  }

  private static void fillOidProduct(Connection var0) throws Exception {
    try (Statement var1 = var0.createStatement()) {
      int var2 = var1.executeUpdate("UPDATE cash_product SET oid_product = id WHERE oid_product = 0");
      if (var2 > 0) {
        log.info("[feature] cash_product.oid_product \u5df2\u8d4b\u503c {} \u884c\uff08=id\uff0c\u81ea\u6d3d\u53e3\u5f84\uff09", var2);
      }
    }
  }

  private static void fillProductName(Connection var0) throws Exception {
    try (Statement var1 = var0.createStatement()) {
      int var2 = var1.executeUpdate(
        "UPDATE cash_product SET product_name = COALESCE((SELECT Name_cn FROM ItemInfo WHERE ItemInfo.row_id = cash_product.item_row_id), '') WHERE product_name IS NULL OR product_name = ''"
      );
      if (var2 > 0) {
        log.info("[feature] cash_product.product_name \u5df2\u56de\u586b {} \u884c\uff08ItemInfo.Name_cn\uff09", var2);
      }
    }
  }

  private static void fillCategoryId(Connection var0) throws Exception {
    try (Statement var1 = var0.createStatement()) {
      int var2 = var1.executeUpdate(
        "UPDATE cash_product SET category_id = CASE WHEN sub_category='HEAD' THEN 2 WHEN sub_category='FACE' THEN 3 WHEN sub_category='TOP' THEN 4 WHEN sub_category='BOTTOM' THEN 5 WHEN sub_category='HANDS' THEN 6 WHEN sub_category='SHOES' THEN 7 WHEN sub_category='UPPERACC' THEN 8 WHEN sub_category='BACK' THEN 9 WHEN sub_category='LOWER' THEN 10 WHEN sub_category='ASSORTED' THEN 11 WHEN category='MEMBERSHIP' THEN 202 WHEN category='PACKAGE' THEN 202 ELSE 101 END WHERE category_id = 0"
      );
      if (var2 > 0) {
        log.info("[feature] cash_product.category_id \u5df2\u586b\u5145 {} \u884c\uff08\u00a7\u5341\u4e03 \u6570\u503c\u8868\uff09", var2);
      }
    }
  }

  private static void seedShopCategories(Connection var0) throws Exception {
    try (Statement var1 = var0.createStatement()) {
      var1.executeUpdate("CREATE TABLE IF NOT EXISTS cash_shop_category(id INTEGER PRIMARY KEY, name TEXT NOT NULL UNIQUE)");
      String[][] var2 = new String[][]{
        {"1", "NONE"},
        {"2", "HEAD"},
        {"3", "FACE"},
        {"4", "TOP"},
        {"5", "BOTTOM"},
        {"6", "HANDS"},
        {"7", "SHOES"},
        {"8", "UPPERACC"},
        {"9", "BACK"},
        {"10", "LOWER"},
        {"11", "ASSORTED"},
        {"12", "ACC"},
        {"101", "UNTRADABLE"},
        {"102", "CONSUME"},
        {"103", "CONSUME_RANDOM"},
        {"104", "CONSUME_ENHANCE"},
        {"105", "CONSUME_COMBAT"},
        {"106", "CONSUME_TIMELIMIT"},
        {"107", "CONSUME_TITLE"},
        {"108", "CONSUME_ADMISSION"},
        {"201", "CONSUME_ETC"},
        {"202", "PACKAGE"},
        {"203", "PACKAGE_LIMIT"},
        {"301", "MEMBERSHIP"},
        {"401", "EVENT"},
        {"501", "PET"},
        {"502", "PET_MATERIAL"},
        {"503", "PET_CONSUME"},
        {"504", "PET_EQUIPMENT"},
        {"601", "SMARTOFFER"},
        {"701", "CARD"}
      };
      var1.executeUpdate("UPDATE cash_shop_category SET name='PET' WHERE id=501");
      var1.executeUpdate("UPDATE cash_shop_category SET name='MEMBERSHIP' WHERE id=301");
      var1.executeUpdate("DELETE FROM cash_shop_category WHERE id=257");
      int var3 = 0;

      for (String[] var7 : var2) {
        var3 += var1.executeUpdate("INSERT OR IGNORE INTO cash_shop_category(id,name) VALUES(" + var7[0] + ",'" + var7[1] + "')");
      }

      if (var3 > 0) {
        log.info(
          "[feature] \u5546\u57ce\u5206\u7c7b\u8868 cash_shop_category \u5df2\u79cd\u5b50 {} \u884c\uff08\u00a7\u4e94\u5341\u4e00 \u6307\u4ee4\u7ea7\u6620\u5c04\uff09",
          var3
        );
      }
    }
  }

  private static void applyPerItemCategory(Connection var0) throws Exception {
    try (Statement var1 = var0.createStatement()) {
      int var2 = var1.executeUpdate(
        "UPDATE cash_product SET category_id = CASE sub_category WHEN 'HEAD' THEN 2 WHEN 'FACE' THEN 3 WHEN 'TOP' THEN 4 WHEN 'BOTTOM' THEN 5 WHEN 'HANDS' THEN 6 WHEN 'SHOES' THEN 7 WHEN 'UPPERACC' THEN 8 WHEN 'BACK' THEN 9 WHEN 'LOWER' THEN 10 WHEN 'ASSORTED' THEN 11 WHEN 'ACC' THEN 12 ELSE category_id END WHERE sub_category <> ''"
      );
      if (var2 > 0) {
        log.info("[feature] \u6309 sub_category \u6062\u590d\u5546\u54c1\u5206\u7c7b category_id\uff1a{} \u884c", var2);
      }
    }
  }

  private static void restoreSubCategory(Connection var0) throws Exception {
    try (Statement var1 = var0.createStatement()) {
      int var2 = var1.executeUpdate(
        "UPDATE cash_product SET sub_category = CASE WHEN cash_option_id LIKE 'AvatarHEAD%' THEN 'HEAD' WHEN cash_option_id LIKE 'AvatarFACE%' THEN 'FACE' WHEN cash_option_id LIKE 'AvatarUPPERACC%' THEN 'UPPERACC' WHEN cash_option_id LIKE 'AvatarUPPER%' THEN 'TOP' WHEN cash_option_id LIKE 'AvatarLOWERACC%' THEN 'UPPERACC' WHEN cash_option_id LIKE 'AvatarLOWER%' THEN 'LOWER' WHEN cash_option_id LIKE 'AvatarHAND%' THEN 'HANDS' WHEN cash_option_id LIKE 'AvatarFOOT%' THEN 'SHOES' WHEN cash_option_id LIKE 'AvatarBACK%' THEN 'BACK' ELSE sub_category END WHERE sub_category = '' AND source = 'CashOptionTable'"
      );
      if (var2 > 0) {
        log.info("[feature] \u8fd8\u539f sub_category\uff1a{} \u884c", var2);
      }
    }
  }

  private static void seedGenericCategory(Connection var0) throws Exception {
    try (Statement var1 = var0.createStatement()) {
      int var2 = var1.executeUpdate("UPDATE cash_product SET category_id = 101 WHERE source = 'GenericTest'");
      if (var2 > 0) {
        log.info("[feature] \u8bd5\u9a8c\u5546\u54c1\u5206\u7c7b\u7f6e 101\uff08\u6d88\u8017\u54c1\u9875\uff09\uff1a{} \u884c", var2);
      }
    }
  }

  private static void seedPetCategory(Connection var0) throws Exception {
    try (
      Statement var1 = var0.createStatement();
      ResultSet var2 = var1.executeQuery("SELECT COUNT(*) FROM cash_product WHERE category_id=501");
    ) {
      if (!var2.next() || var2.getInt(1) > 0) {
        return;
      }
    }

    try (Statement var11 = var0.createStatement()) {
      int var12 = var11.executeUpdate(
        "UPDATE cash_product SET category_id=501, on_shelf=1, is_new=0 WHERE id IN (SELECT id FROM cash_product   WHERE (product_id LIKE '%PET%' OR item_id LIKE '%PET%')     AND source <> 'GenericTest' ORDER BY id LIMIT 50)"
      );
      if (var12 > 0) {
        log.info(
          "[feature] \u5ba0\u7269\u9875(PET=501)\u5546\u54c1\u64ad\u79cd\uff1a{} \u884c\uff08\u5e93\u9a71\u52a8\uff0c\u53ef\u540e\u671f\u6539\u5e93\uff09",
          var12
        );
      }
    }
  }

  private static void applyCategoryFromEquipPart(Connection var0) throws Exception {
    try (Statement var1 = var0.createStatement()) {
      int var2 = var1.executeUpdate(
        "UPDATE cash_product SET category_id = COALESCE((SELECT CASE i.EquipInfo_EquipPart WHEN 'HEAD' THEN 2 WHEN 'FACE' THEN 3 WHEN 'UPPER' THEN 4 WHEN 'LOWER' THEN 5 WHEN 'HAND' THEN 6 WHEN 'FOOT' THEN 7 WHEN 'UPPERACC' THEN 8 WHEN 'BACK' THEN 9 WHEN 'LOWERACC' THEN 10 ELSE NULL END FROM ItemInfo i WHERE i.row_id = cash_product.item_row_id), category_id) WHERE source='CashOptionTable'"
      );
      int var3 = var1.executeUpdate(
        "UPDATE cash_product SET sub_category = COALESCE((SELECT i.EquipInfo_EquipPart FROM ItemInfo i WHERE i.row_id = cash_product.item_row_id), sub_category) WHERE source='CashOptionTable'"
      );
      if (var2 > 0) {
        log.info("[feature] \u6743\u5a01\u90e8\u4f4d\u2192\u5206\u7c7b\uff1a{} \u884c\uff08\u542b sub_category {} \u884c\uff09", var2, var3);
      }
    }
  }

  private static void seedConsumeProducts(Connection var0) throws Exception {
    try (Statement var1 = var0.createStatement()) {
      int var2 = var1.executeUpdate(
        "INSERT OR IGNORE INTO cash_product(product_id, source, item_row_id, item_id, category, sub_category, price_point, on_shelf, purchase_limit, featured, memo, sort, category_id, product_tag) SELECT i.Id, 'CashConsume', i.row_id, i.Id, 'CONSUME', '', 90, 1, 9999, 0, '', i.row_id, 102, 0 FROM ItemInfo i WHERE i.src_file LIKE '%CashConsume%' AND i.Id IS NOT NULL"
      );
      if (var2 > 0) {
        log.info("[feature] \u6d88\u8017\u54c1\u5546\u54c1\u5165\u5e93\uff1a{} \u884c\uff08category_id=102 CONSUME\uff09", var2);
      }
    }
  }

  private static void seedPackageProducts(Connection var0) throws Exception {
    try (Statement var1 = var0.createStatement()) {
      int var2 = var1.executeUpdate(
        "INSERT OR IGNORE INTO cash_product(product_id, source, item_row_id, item_id, category, sub_category, price_point, on_shelf, purchase_limit, featured, memo, sort, category_id, product_tag) SELECT t.Id, 'ItemPackage', t.row_id, t.Id, 'PACKAGE', '', 90, 1, 9999, 0, '', t.row_id, CASE WHEN t.Id LIKE '%SET%' THEN 11 ELSE 202 END, 0 FROM ItemPackageInfo p JOIN ItemInfo t ON t.Id = p.Id WHERE t.Id IS NOT NULL GROUP BY t.Id"
      );
      int var3 = var1.executeUpdate("UPDATE cash_product SET category_id = 11 WHERE product_id IN (SELECT Id FROM ItemPackageInfo WHERE Id LIKE '%SET%')");
      int var4 = var1.executeUpdate("UPDATE cash_product SET category_id = 202 WHERE source = 'ItemPackage' AND category_id <> 11");
      if (var2 > 0 || var3 > 0 || var4 > 0) {
        log.info(
          "[feature] \u793c\u5305/\u5957\u88c5\uff1a\u65b0\u589e {} \u884c\uff1b\u5957\u88c5(11) \u91cd\u5224 {} \u884c\uff1b\u793c\u5305(202) \u91cd\u5224 {} \u884c",
          new Object[]{var2, var3, var4}
        );
      }
    }
  }

  private static void seedAccessoryProducts(Connection var0) throws Exception {
    try (Statement var1 = var0.createStatement()) {
      int var2 = var1.executeUpdate(
        "INSERT OR IGNORE INTO cash_product(product_id, source, item_row_id, item_id, category, sub_category, price_point, on_shelf, purchase_limit, featured, memo, sort, category_id, product_tag) SELECT i.Id, 'Accessory', i.row_id, i.Id, 'ACCESSORY', i.EquipInfo_EquipPart, 90, 1, 9999, 0, '', i.row_id, 12, 0 FROM ItemInfo i WHERE i.EquipInfo_EquipPart IN ('FINGER','EAR','NECK','BELTACC') AND i.Id IS NOT NULL GROUP BY i.Id"
      );
      if (var2 > 0) {
        log.info("[feature] \u9970\u54c1\u5546\u54c1\u5165\u5e93\uff1a{} \u884c\uff08category_id=12 ACC\uff09", var2);
      }
    }
  }

  private static void seedNewFlag(Connection var0) throws Exception {
    try (Statement var1 = var0.createStatement()) {
      int var2 = var1.executeUpdate("UPDATE cash_product SET is_new = 1 WHERE id IN (SELECT id FROM cash_product ORDER BY id DESC LIMIT 50)");
      if (var2 > 0) {
        log.info(
          "[feature] \u65b0\u54c1\u6807\u8bb0 is_new\uff1a\u9ed8\u8ba4\u6807\u8bb0\u6700\u65b0 {} \u4ef6\uff08\u53ef\u7531\u5e93\u8c03\u6574\uff09", var2
        );
      }
    }
  }

  private static void add(Connection var0, String var1, String var2) throws Exception {
    String var3 = var2.split(" ")[0];

    try (
      Statement var4 = var0.createStatement();
      ResultSet var5 = var4.executeQuery("PRAGMA table_info(" + var1 + ")");
    ) {
      while (var5.next()) {
        if (var3.equalsIgnoreCase(var5.getString("name"))) {
          return;
        }
      }
    }

    try (Statement var14 = var0.createStatement()) {
      var14.executeUpdate("ALTER TABLE " + var1 + " ADD COLUMN " + var2);
      log.info("[feature] {}.{} \u5df2\u65b0\u589e", var1, var3);
    }
  }

  private static void seedProducts(Connection var0) throws Exception {
    String var1 = "INSERT OR IGNORE INTO cash_product(product_id, source, cash_option_id, item_row_id, item_id, category, sub_category, price_point, on_shelf, purchase_limit, featured, memo, sort) SELECT c.Id, 'CashOptionTable', c.CashOptionId, c.Item_row_id, i.Id, 'AVATAR', CASE   WHEN c.CashOptionId LIKE 'AvatarHEAD%' THEN 'HEAD'   WHEN c.CashOptionId LIKE 'AvatarFACE%' THEN 'FACE'   WHEN c.CashOptionId LIKE 'AvatarUPPERACC%' THEN 'UPPERACC'   WHEN c.CashOptionId LIKE 'AvatarUPPER%' THEN 'TOP'   WHEN c.CashOptionId LIKE 'AvatarLOWERACC%' THEN 'UPPERACC'   WHEN c.CashOptionId LIKE 'AvatarLOWER%' THEN 'LOWER'   WHEN c.CashOptionId LIKE 'AvatarHAND%' THEN 'HANDS'   WHEN c.CashOptionId LIKE 'AvatarFOOT%' THEN 'SHOES'   WHEN c.CashOptionId LIKE 'AvatarBACK%' THEN 'BACK'   ELSE '' END, 1, 1, 0, 0, '', c.row_id FROM CashOptionTable c JOIN ItemInfo i ON i.row_id = c.Item_row_id WHERE c.Item_row_id > 0";

    try (Statement var2 = var0.createStatement()) {
      int var3 = var2.executeUpdate(var1);
      if (var3 > 0) {
        log.info("[feature] \u5546\u54c1\u79cd\u5b50\u5bfc\u5165 {} \u6761\uff08\u6e90\uff1aCashOptionTable\uff09", var3);
      }
    }
  }

  private static void seedGenericProduct(Connection var0) throws Exception {
    try (Statement var1 = var0.createStatement()) {
      int var2 = var1.executeUpdate(
        "INSERT OR IGNORE INTO cash_product(product_id, source, item_row_id, item_id, category, sub_category, price_point, on_shelf, purchase_limit, featured, memo, sort, category_id, product_tag) SELECT i.Id, 'GenericTest', i.row_id, i.Id, 'CONSUME', '', 1, 1, 9999, 0, '', i.row_id, 101, 4 FROM ItemInfo i WHERE i.Name_cn LIKE '%\u9274\u5b9a%' AND i.Id IS NOT NULL ORDER BY i.row_id LIMIT 1"
      );
      if (var2 > 0) {
        log.info(
          "[feature] \u901a\u7528\u8bd5\u9a8c\u5546\u54c1\u5df2\u8865\u5165 cash_product\uff1a{} \u884c\uff08ItemInfo \u540d\u79f0\u542b\u201c\u9274\u5b9a\u201d\uff09",
          var2
        );
      }
    }
  }

  private static void markFeatured(Connection var0) throws Exception {
    String var1 = "UPDATE cash_product SET featured=1 WHERE id IN ( SELECT id FROM (  SELECT p.id, ROW_NUMBER() OVER (PARTITION BY p.sub_category ORDER BY p.sort) rn  FROM cash_product p JOIN ItemInfo i ON i.row_id = p.item_row_id  WHERE p.category='AVATAR' AND p.sub_category <> '' AND i.Grade='LEGENDARY' ) WHERE rn <= 3)";

    try (Statement var2 = var0.createStatement()) {
      int var3 = var2.executeUpdate(var1);
      if (var3 > 0) {
        log.info("[feature] \u7cbe\u9009\u6807\u8bb0 {} \u4ef6", var3);
      }
    }
  }

  private static void seedMembership(Connection var0) throws Exception {
    long var1;
    String var3;
    try (
      Statement var4 = var0.createStatement();
      ResultSet var5 = var4.executeQuery("SELECT row_id, Id FROM ItemInfo WHERE Id='Cash_Contract_Membership_2Day' LIMIT 1");
    ) {
      if (!var5.next()) {
        log.warn("[feature] \u672a\u627e\u5230\u4f1a\u5458\u5238\u9053\u5177\uff0c\u8df3\u8fc7 MEMBERSHIP \u5546\u54c1\u79cd\u5b50");
        return;
      }

      var1 = var5.getLong(1);
      var3 = var5.getString(2);
    }

    String[][] var17 = new String[][]{{"JFZR_Membership_30D", "30"}, {"JFZR_Membership_180D", "180"}, {"JFZR_Membership_365D", "365"}};

    try (PreparedStatement var18 = var0.prepareStatement(
        "INSERT OR IGNORE INTO cash_product(product_id, source, cash_option_id, item_row_id, item_id, category, sub_category, price_point, on_shelf, purchase_limit, featured, memo, sort) VALUES(?, 'generated', 'MemberShip', ?, ?, 'MEMBERSHIP', 'MEMBERSHIP', 1, 1, 0, 0, ?, ?)"
      )) {
      int var6 = 900000;

      for (String[] var10 : var17) {
        var18.setString(1, var10[0]);
        var18.setLong(2, var1);
        var18.setString(3, var3);
        var18.setString(4, var10[1]);
        var18.setInt(5, var6++);
        var18.addBatch();
      }

      var18.executeBatch();
    }
  }

  private static void seedVipRules(Connection var0) throws Exception {
    String[][] var1 = new String[][]{
      {"1", "BRONZE", "1", "0"},
      {"2", "BRONZE", "2", "30"},
      {"3", "BRONZE", "3", "100"},
      {"4", "SILVER", "1", "200"},
      {"5", "SILVER", "2", "450"},
      {"6", "SILVER", "3", "800"},
      {"7", "GOLD", "1", "1200"},
      {"8", "GOLD", "2", "1700"},
      {"9", "GOLD", "3", "2250"},
      {"10", "DIAMOND", "1", "2800"},
      {"11", "DIAMOND", "2", "3650"},
      {"12", "DIAMOND", "3", "4200"},
      {"13", "MASTER", "1", "4800"},
      {"14", "BARON", "1", "5400"}
    };

    try (PreparedStatement var2 = var0.prepareStatement("INSERT OR REPLACE INTO vip_level_rule(level, tier, sub, min_point) VALUES(?,?,?,?)")) {
      for (String[] var6 : var1) {
        var2.setInt(1, Integer.parseInt(var6[0]));
        var2.setString(2, var6[1]);
        var2.setInt(3, Integer.parseInt(var6[2]));
        var2.setInt(4, Integer.parseInt(var6[3]));
        var2.addBatch();
      }

      var2.executeBatch();
    }
  }

  private static void resetCashPoint(Connection var0) throws Exception {
    try (Statement var1 = var0.createStatement()) {
      try (ResultSet var2 = var1.executeQuery("SELECT 1 FROM feature_state WHERE k='cash_reset_v1'")) {
        if (var2.next()) {
          return;
        }
      }

      var1.executeUpdate("INSERT OR IGNORE INTO cash_point_reset(account_id, old_point) SELECT id, cash_point FROM account WHERE cash_point <> 0");
      int var9 = var1.executeUpdate("UPDATE account SET cash_point = 0 WHERE cash_point <> 0");
      var1.executeUpdate("INSERT OR REPLACE INTO feature_state(k,v) VALUES('cash_reset_v1','done')");
      if (var9 > 0) {
        log.info("[feature] \u70b9\u5238\u9996\u6b21\u91cd\u7f6e\u4e3a 0\uff1a{} \u4e2a\u8d26\u53f7\uff08\u65e7\u503c\u5df2\u7559\u6863\uff09", var9);
      }
    }
  }

  private static int count(Database var0, String var1) {
    try {
      int var5;
      try (
        Connection var2 = var0.open();
        Statement var3 = var2.createStatement();
        ResultSet var4 = var3.executeQuery("SELECT count(*) FROM " + var1);
      ) {
        var5 = var4.next() ? var4.getInt(1) : 0;
      }

      return var5;
    } catch (Exception var13) {
      return -1;
    }
  }
}
