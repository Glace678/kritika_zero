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
  static final Logger log = LoggerFactory.getLogger(FeatureSchema.class);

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
      prepareStorage(database, connection);
      if (source != null) {
        skipped = CatalogSeedStamp.matches(connection, source);
        if (!skipped) {
          CatalogSeedStamp.clear(connection);
          seedCatalog(connection);
          CatalogSeedStamp.installInvalidators(connection);
          CatalogSeedStamp.store(connection, source);
        }
      } else {
        CatalogSeedStamp.clear(connection);
        seedCatalog(connection);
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

  private static void prepareStorage(Database database, Connection connection) throws Exception {
    FeatureStorageLayout.createTables(connection);
    if (nativeAvatarBag(database)) {
      seedNativeAvatarBag(connection);
    }
    Phase3Gear.schema(connection);
    SoloGuildProgress.schema(connection);
    Phase3Gear.revisions(connection);
    Phase4FeatureSchema.apply(connection);
    FeatureStorageLayout.addColumns(connection);
    try (var inventory = connection.createStatement();
        var columns =
            inventory.executeQuery(
                "SELECT 1 FROM pragma_table_info('character_inventory') WHERE"
                    + " name='item_serial'")) {
      if (columns.next()) {
        try (var index = connection.createStatement()) {
          index.execute(
              "CREATE INDEX IF NOT EXISTS idx_inventory_item_serial ON"
                  + " character_inventory(item_serial)");
        }
      }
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

  private static void seedCatalog(Connection connection) throws Exception {
    CatalogProductSeeds.seedProducts(connection);
    CatalogProductSeeds.markFeatured(connection);
    CatalogProductSeeds.seedGenericProduct(connection);
    CatalogProductSeeds.seedConsumeProducts(connection);
    CatalogProductSeeds.seedPackageProducts(connection);
    CatalogProductSeeds.seedAccessoryProducts(connection);
    CatalogGroupSeeds.fillCategoryId(connection);
    CatalogProductSeeds.fillProductName(connection);
    CatalogProductSeeds.fillOidProduct(connection);
    CatalogProductSeeds.applyUserSalePolicy(connection);
    CatalogProductSeeds.applyProductTagNew(connection);
    CatalogGroupSeeds.seedShopCategories(connection);
    CatalogGroupSeeds.applyCategoryFromEquipPart(connection);
    CatalogGroupSeeds.seedGenericCategory(connection);
    CatalogGroupSeeds.seedPetCategory(connection);
    CatalogProductSeeds.applyCashProductType(connection);
    CatalogProductSeeds.applyCashOnlyUsable(connection);
    CatalogProductSeeds.seedNewFlag(connection);
    CatalogProductSeeds.seedMembership(connection);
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
