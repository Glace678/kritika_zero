// 【模块职责】为本地功能安装所需 SQLite 结构并核查商品目录。
// 【上游入口与下游输出】Database 初始化调用；检查库存列和 cash_product 等目录结构。
// 【线程模型与不变量】迁移访问指定连接；目录摘要不表示实际商品已被购买。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更结构前验证新库与既有库重复运行，不对真实存档试写。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RaidTables;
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
    int products;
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
      products = productCount(connection);
      tx.commit();
    } catch (Exception failure) {
      throw new IllegalStateException("[feature] schema migration failed", failure);
    }

    log.info(
        "[feature] catalog seed={} products={} time_ms={}",
        skipped ? "unchanged/skip" : "full",
        products,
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
    // Install before listening: an empty directory is a valid page, not a database error.
    RaidTables.install(connection);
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

  // The baseline has no triggers on this catalog. Preserve row IDs and skip identical rows.
  static int seedVipRules(Connection connection) throws java.sql.SQLException {
    String sql = """
        INSERT INTO vip_level_rule(level, tier, sub, min_point) VALUES
          (1, 'BRONZE', 1, 0), (2, 'BRONZE', 2, 30), (3, 'BRONZE', 3, 100),
          (4, 'SILVER', 1, 200), (5, 'SILVER', 2, 450), (6, 'SILVER', 3, 800),
          (7, 'GOLD', 1, 1200), (8, 'GOLD', 2, 1700), (9, 'GOLD', 3, 2250),
          (10, 'DIAMOND', 1, 2800), (11, 'DIAMOND', 2, 3650), (12, 'DIAMOND', 3, 4200),
          (13, 'MASTER', 1, 4800), (14, 'BARON', 1, 5400)
        ON CONFLICT(level) DO UPDATE SET
          tier = excluded.tier,
          sub = excluded.sub,
          min_point = excluded.min_point
        WHERE vip_level_rule.tier IS NOT excluded.tier
           OR vip_level_rule.sub IS NOT excluded.sub
           OR vip_level_rule.min_point IS NOT excluded.min_point
        """;
    try (var statement = connection.createStatement()) {
      return statement.executeUpdate(sql);
    }
  }

  private static void resetCashPoint(Connection connection) throws SQLException {
    try (var statement = connection.createStatement()) {
      try (var marker = statement.executeQuery("SELECT 1 FROM feature_state WHERE k='cash_reset_v1'")) {
        if (marker.next()) {
          return;
        }
      }
      statement.executeUpdate("""
          INSERT OR IGNORE INTO cash_point_reset(account_id,old_point)
          SELECT id,cash_point FROM account WHERE cash_point<>0
          """);
      // An ignored archive row must never be followed by clearing the only copy of its value.
      try (var missing = statement.executeQuery("""
          SELECT 1 FROM account a WHERE a.cash_point<>0 AND NOT EXISTS
              (SELECT 1 FROM cash_point_reset r WHERE r.account_id=a.id) LIMIT 1
          """)) {
        if (missing.next()) {
          throw new SQLException("Missing initial cash-point archive");
        }
      }
      int cleared = statement.executeUpdate("UPDATE account SET cash_point=0 WHERE cash_point<>0");
      int saved = statement.executeUpdate("""
          INSERT INTO feature_state(k,v)
          SELECT 'cash_reset_v1','done' WHERE NOT EXISTS(SELECT 1 FROM account WHERE cash_point<>0)
          """);
      if (saved != 1) {
        throw new SQLException("Initial cash-point reset or completion marker was not saved");
      }
      if (cleared > 0) {
        log.info("[feature] 已归档并清除 {} 个初始点券余额", cleared);
      }
    }
  }

  private static int productCount(Connection connection) throws SQLException {
    try (var statement = connection.createStatement();
        var result = statement.executeQuery("SELECT count(*) FROM cash_product")) {
      result.next();
      return result.getInt(1);
    }
  }
}
