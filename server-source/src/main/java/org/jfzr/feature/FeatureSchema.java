// 【模块职责】为本地功能安装所需 SQLite 结构并核查商品目录。
// 【上游入口与下游输出】Database 初始化调用；检查库存列和 cash_product 等目录结构。
// 【线程模型与不变量】迁移访问指定连接；目录摘要不表示实际商品已被购买。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更结构前验证新库与既有库重复运行，不对真实存档试写。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class FeatureSchema {
  private static final Logger log = LoggerFactory.getLogger(FeatureSchema.class);

  private FeatureSchema() {}

  public static void apply(Database database) {
    apply(database, null);
  }

  public static void apply(Database database, String resourceRoot) {
    final long start = System.nanoTime();
    boolean skipped = false;
    String source = readSourceStamp(resourceRoot);
    try (Connection connection = database.open();
        WriteTxn tx = new WriteTxn(connection)) {
      createTables(connection);
      if (nativeAvatarBag(database)) {
        seedNativeAvatarBag(connection);
      }
      Phase3Gear.schema(connection);
      SoloGuildProgress.schema(connection);
      Phase3Gear.revisions(connection);
      Phase4FeatureSchema.apply(connection);
      addColumns(connection);
      indexInventorySerial(connection);
      if (source != null) {
        skipped = CatalogSeedStamp.matches(connection, source);
        if (!skipped) {
          CatalogSeedStamp.clear(connection);
          CashCatalogSeed.seedCatalog(connection);
          CatalogSeedStamp.installInvalidators(connection);
          CatalogSeedStamp.store(connection, source);
        }
      } else {
        CatalogSeedStamp.clear(connection);
        CashCatalogSeed.seedCatalog(connection);
      }

      // These small migrations are not part of the materialized product catalog.
      seedVipRules(connection);
      resetCashPoint(connection);
      tx.commit();
    } catch (Exception failure) {
      throw new IllegalStateException("[feature] schema migration failed", failure);
    }

    log.info(
        "[feature] catalog seed={} products={} time_ms={}",
        skipped ? "unchanged/skip" : "full",
        count(database, "cash_product"),
        (System.nanoTime() - start) / 1_000_000);
  }

  private static void indexInventorySerial(Connection connection) throws Exception {
    try (var inventory = connection.createStatement();
        var columns = inventory.executeQuery(
            "SELECT 1 FROM pragma_table_info('character_inventory') WHERE name='item_serial'")) {
      if (!columns.next()) {
        return;
      }
    }
    try (var index = connection.createStatement()) {
      index.execute("CREATE INDEX IF NOT EXISTS idx_inventory_item_serial ON character_inventory(item_serial)");
    }
  }

  private static String readSourceStamp(String root) {
    if (!Boolean.parseBoolean(System.getProperty("jfzr.phase4.featureSeed", "true"))) {
      return null;
    }

    try {
      return CatalogSeedStamp.sourceDigest(root);
    } catch (Exception failure) {
      log.warn(
          "[feature] source fingerprint unavailable; using full catalog pass: {}",
          failure.toString());
      return null;
    }
  }

  static boolean nativeAvatarBag(Database database) {
    return database.solo().enabled() && Boolean.getBoolean("jfzr.p14.nativeAvatarBag");
  }

  static void seedNativeAvatarBag(Connection connection) throws Exception {
    try (var sql = connection.createStatement()) {
      sql.execute("""
          INSERT INTO inventory_tab_map(tab_value,scope,code,name_cn,evidence)
          SELECT 4,'AVATAR','AVATAR_TAB','时装背包','同版原生双向页签表'
          WHERE NOT EXISTS(SELECT 1 FROM inventory_tab_map WHERE tab_value=4 OR code='AVATAR_TAB')
          """);
    }
  }

  private static void createInventoryTabMap(Statement currentStatement) throws Exception {
    currentStatement.executeUpdate(
        "CREATE TABLE IF NOT EXISTS inventory_tab_map(tab_value INTEGER PRIMARY KEY,scope TEXT"
            + " NOT NULL,code TEXT NOT NULL,name_cn TEXT NOT NULL,evidence TEXT)");
    currentStatement.executeUpdate(
        "INSERT OR IGNORE INTO inventory_tab_map"
            + " VALUES(0,'ROLE','EQUIPMENT_TAB','\u89d2\u8272-\u88c5\u5907','\u771f\u673a2026-10-30:"
            + " \u7269\u54c1\u843d\u5165\u6b66\u5668\u9875')");
    seedRoleConsumableTab(currentStatement);
    currentStatement.executeUpdate(
        "INSERT OR IGNORE INTO inventory_tab_map"
            + " VALUES(7,'PET','PET_CONSUME_TAB','\u5ba0\u7269-\u6d88\u8017\u54c1','\u771f\u673a2026-10-30:"
            + " \u9996u32=7\u65f6\u843d\u5230\u5ba0\u7269\u6d88\u8017\u54c1\u9875')");
  }

  private static void seedRoleConsumableTab(Statement statement) throws Exception {
    int tab = org.jfzr.util.InventoryTabIndex.of("CONSUME_TAB");
    statement.executeUpdate("""
        INSERT OR IGNORE INTO inventory_tab_map(tab_value,scope,code,name_cn,evidence)
        SELECT %d,'ROLE','CONSUME_TAB','角色-消耗品','InventoryTabIndex: first-party role consumables'
        WHERE NOT EXISTS(SELECT 1 FROM inventory_tab_map WHERE code='CONSUME_TAB')
        """.formatted(tab));
  }

  private static void createTables(Connection connection) throws Exception {
    try (Statement currentStatement = connection.createStatement()) {
      currentStatement.executeUpdate(
          "CREATE TABLE IF NOT EXISTS cash_product(id INTEGER PRIMARY KEY AUTOINCREMENT,product_id"
              + " TEXT NOT NULL UNIQUE,source TEXT NOT NULL DEFAULT"
              + " 'CashOptionTable',cash_option_id TEXT,item_row_id INTEGER NOT NULL,item_id"
              + " TEXT,category TEXT NOT NULL DEFAULT 'AVATAR',sub_category TEXT NOT NULL DEFAULT"
              + " '',price_point INTEGER NOT NULL DEFAULT 1,on_shelf INTEGER NOT NULL DEFAULT"
              + " 1,purchase_limit INTEGER NOT NULL DEFAULT 0,featured INTEGER NOT NULL DEFAULT"
              + " 0,memo TEXT DEFAULT '',sort INTEGER NOT NULL DEFAULT 0)");
      currentStatement.executeUpdate(
          "CREATE INDEX IF NOT EXISTS idx_cash_product_cat ON cash_product(category, sub_category,"
              + " on_shelf)");
      currentStatement.executeUpdate(
          "CREATE TABLE IF NOT EXISTS character_cash_storage(id INTEGER PRIMARY KEY"
              + " AUTOINCREMENT,character_id INTEGER NOT NULL,item_row_id INTEGER NOT NULL,item_id"
              + " TEXT,product_id TEXT,status TEXT NOT NULL DEFAULT 'STORED',purchased_at TEXT"
              + " DEFAULT CURRENT_TIMESTAMP,claimed_at TEXT,tab TEXT NOT NULL DEFAULT"
              + " 'PURCHASE',slot_index INTEGER NOT NULL DEFAULT -1,stack_count INTEGER NOT NULL"
              + " DEFAULT 1)");
      currentStatement.executeUpdate(
          "CREATE INDEX IF NOT EXISTS idx_cash_storage_char ON character_cash_storage(character_id,"
              + " status)");
      currentStatement.executeUpdate(
          "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY,vip_point INTEGER"
              + " NOT NULL DEFAULT 0,vip_step INTEGER NOT NULL DEFAULT 1,last_daily_grant"
              + " TEXT,membership_expire TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      currentStatement.executeUpdate(
          "CREATE TABLE IF NOT EXISTS character_vip_reward(character_id INTEGER NOT NULL,step"
              + " INTEGER NOT NULL,granted_at TEXT DEFAULT CURRENT_TIMESTAMP,PRIMARY"
              + " KEY(character_id, step))");
      createPurchaseHistory(currentStatement);
      createInventoryTabMap(currentStatement);
    }
  }

  private static void createPurchaseHistory(Statement currentStatement) throws Exception {
    currentStatement.executeUpdate(
        "CREATE TABLE IF NOT EXISTS cash_purchase_log(id INTEGER PRIMARY KEY"
            + " AUTOINCREMENT,account_id INTEGER, character_id INTEGER,product_id TEXT,"
            + " price_point INTEGER, cash_point_after INTEGER,result TEXT, at TEXT DEFAULT"
            + " CURRENT_TIMESTAMP)");
    currentStatement.executeUpdate(
        "CREATE INDEX IF NOT EXISTS idx_receipt_role_product ON"
            + " cash_purchase_log(character_id,product_id,result)");
    currentStatement.executeUpdate(
        "CREATE INDEX IF NOT EXISTS idx_receipt_account_product ON"
            + " cash_purchase_log(account_id,product_id,result)");
    currentStatement.executeUpdate(
        "CREATE TABLE IF NOT EXISTS feature_state(k TEXT PRIMARY KEY, v TEXT)");
    currentStatement.executeUpdate(
        "CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER PRIMARY KEY, tier TEXT NOT NULL,"
            + " sub INTEGER NOT NULL,min_point INTEGER NOT NULL)");
    currentStatement.executeUpdate(
        "CREATE TABLE IF NOT EXISTS cash_point_reset(account_id INTEGER PRIMARY KEY, old_point"
            + " INTEGER,at TEXT DEFAULT CURRENT_TIMESTAMP)");
  }

  private static void addColumns(Connection connection) throws Exception {
    add(connection, "account", "bound_cash_point INTEGER NOT NULL DEFAULT 0");
    add(connection, "character_inventory", "option_choice TEXT");
    add(connection, "character_inventory", "expire_time TEXT");
    add(connection, "character_inventory", "tab INTEGER NOT NULL DEFAULT 0");
    add(connection, "account_vip", "noble_ticket_expire TEXT");
    add(connection, "account", "daily_time TEXT");
    add(connection, "game_character", "daily_time TEXT");
    add(connection, "game_character", "revive_stone INTEGER NOT NULL DEFAULT 0");
    add(connection, "game_character", "revive_stone_daily INTEGER NOT NULL DEFAULT 0");
    add(connection, "game_character", "revive_daily_date TEXT");
    add(connection, "game_character", "revive_stone_pccafe INTEGER NOT NULL DEFAULT 0");
    add(connection, "character_cash_storage", "tab TEXT NOT NULL DEFAULT 'PURCHASE'");
    add(connection, "character_cash_storage", "slot_index INTEGER NOT NULL DEFAULT -1");
    add(connection, "character_cash_storage", "stack_count INTEGER NOT NULL DEFAULT 1");
    add(connection, "cash_product", "oid_product INTEGER NOT NULL DEFAULT 0");
    add(connection, "cash_product", "product_name TEXT DEFAULT ''");
    add(connection, "cash_product", "item_count INTEGER NOT NULL DEFAULT 1");
    add(connection, "cash_product", "usable_class INTEGER NOT NULL DEFAULT 0");
    add(connection, "cash_product", "discount_price INTEGER NOT NULL DEFAULT 0");
    add(connection, "cash_product", "category_id INTEGER NOT NULL DEFAULT 0");
    add(connection, "cash_product", "expire_product INTEGER NOT NULL DEFAULT 0");
    add(connection, "cash_product", "kpoint_limit INTEGER NOT NULL DEFAULT 0");
    add(connection, "cash_product", "account_max_quantity INTEGER NOT NULL DEFAULT 0");
    add(connection, "cash_product", "purchase_interval INTEGER NOT NULL DEFAULT 0");
    add(connection, "cash_product", "sale_period_start TEXT DEFAULT ''");
    add(connection, "cash_product", "sale_period_end TEXT DEFAULT ''");
    add(connection, "cash_product", "is_refundable INTEGER NOT NULL DEFAULT 0");
    add(connection, "cash_product", "is_presentable INTEGER NOT NULL DEFAULT 0");
    add(connection, "cash_product", "is_cash_usable INTEGER NOT NULL DEFAULT 1");
    add(connection, "cash_product", "is_kpoint_usable INTEGER NOT NULL DEFAULT 1");
    add(connection, "cash_product", "is_mileage_usable INTEGER NOT NULL DEFAULT 0");
    add(connection, "cash_product", "is_gold_usable INTEGER NOT NULL DEFAULT 0");
    add(connection, "cash_product", "is_relation_sort_desc INTEGER NOT NULL DEFAULT 0");
    add(connection, "cash_product", "product_type INTEGER NOT NULL DEFAULT 0");
    add(connection, "cash_product", "product_tag INTEGER NOT NULL DEFAULT 0");
    add(connection, "cash_product", "limit_product_count INTEGER NOT NULL DEFAULT 0");
    add(connection, "cash_product", "sold_count INTEGER NOT NULL DEFAULT 0");
    add(connection, "cash_product", "order_category INTEGER NOT NULL DEFAULT 0");
    add(connection, "cash_product", "limit_week TEXT DEFAULT ''");
    add(connection, "cash_product", "limit_time TEXT DEFAULT ''");
    add(connection, "cash_product", "is_buyable_vip INTEGER NOT NULL DEFAULT 0");
    add(connection, "cash_product", "is_new INTEGER NOT NULL DEFAULT 0");
  }

  private static void add(Connection connection, String addKey, String inputAddKey)
      throws Exception {
    String text = inputAddKey.split(" ")[0];

    try (Statement currentStatement = connection.createStatement();
        ResultSet currentRows =
            currentStatement.executeQuery("PRAGMA table_info(" + addKey + ")"); ) {
      while (currentRows.next()) {
        if (text.equalsIgnoreCase(currentRows.getString("name"))) {
          return;
        }
      }
    }

    try (Statement localStatement = connection.createStatement()) {
      localStatement.executeUpdate("ALTER TABLE " + addKey + " ADD COLUMN " + inputAddKey);
      log.info("[feature] {}.{} \u5df2\u65b0\u589e", addKey, text);
    }
  }

  private static void seedVipRules(Connection connection) throws Exception {
    String[][] stringArray =
        new String[][] {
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

    try (PreparedStatement insertVipLevelRule =
        connection.prepareStatement(
            "INSERT OR REPLACE INTO vip_level_rule(level, tier, sub, min_point) VALUES(?,?,?,?)")) {
      for (String[] parts : stringArray) {
        insertVipLevelRule.setInt(1, Integer.parseInt(parts[0]));
        insertVipLevelRule.setString(2, parts[1]);
        insertVipLevelRule.setInt(3, Integer.parseInt(parts[2]));
        insertVipLevelRule.setInt(4, Integer.parseInt(parts[3]));
        insertVipLevelRule.addBatch();
      }

      insertVipLevelRule.executeBatch();
    }
  }

  private static void resetCashPoint(Connection connection) throws Exception {
    try (Statement currentStatement = connection.createStatement()) {
      try (ResultSet currentRows =
          currentStatement.executeQuery("SELECT 1 FROM feature_state WHERE k='cash_reset_v1'")) {
        if (currentRows.next()) {
          return;
        }
      }

      currentStatement.executeUpdate(
          "INSERT OR IGNORE INTO cash_point_reset(account_id, old_point) SELECT id, cash_point FROM"
              + " account WHERE cash_point <> 0");
      int executeUpdate =
          currentStatement.executeUpdate("UPDATE account SET cash_point = 0 WHERE cash_point <> 0");
      currentStatement.executeUpdate(
          "INSERT OR REPLACE INTO feature_state(k,v) VALUES('cash_reset_v1','done')");
      if (executeUpdate > 0) {
        log.info(
            "[feature] \u70b9\u5238\u9996\u6b21\u91cd\u7f6e\u4e3a 0\uff1a{}"
                + " \u4e2a\u8d26\u53f7\uff08\u65e7\u503c\u5df2\u7559\u6863\uff09",
            executeUpdate);
      }
    }
  }

  private static int count(Database inputDatabase, String countKey) {
    try {
      int number;
      try (Connection connection = inputDatabase.open();
          Statement currentStatement = connection.createStatement();
          ResultSet currentRows =
              currentStatement.executeQuery("SELECT count(*) FROM " + countKey); ) {
        number = currentRows.next() ? currentRows.getInt(1) : 0;
      }

      return number;
    } catch (Exception currentFailure) {
      return -1;
    }
  }
}
