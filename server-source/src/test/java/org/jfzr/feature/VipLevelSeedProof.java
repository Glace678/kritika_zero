// 【职责】只读复制 VIP 规则，并核查商店目录重复启动、触发器缺口和真实字段变更。
// 【输入输出】真实创建好的目录 DB → 新内存库中的变更计数，不打开玩家表。
// 【不变量】原目录只读；无差异时不制造写入，缺失或损坏的一行仍会恢复。
// 【复核】JDK 21 + 项目 SQLite JDBC，执行本类 main 及完整生产启动。
package org.jfzr.feature;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;

public final class VipLevelSeedProof {
  private static final String FIELDS = "level,tier,sub,min_point";

  private static void importRules(Connection source, Connection target) throws Exception {
    try (var read = source.createStatement(); var write = target.createStatement()) {
      try (var schema = read.executeQuery("SELECT sql FROM sqlite_master WHERE type='table' AND name='vip_level_rule'")) {
        if (!schema.next()) {
          throw new IllegalStateException("missing catalog table");
        }
        write.execute(schema.getString(1));
      }
      try (var rows = read.executeQuery("SELECT " + FIELDS + " FROM vip_level_rule ORDER BY level");
          var insert = target.prepareStatement("INSERT INTO vip_level_rule VALUES (?,?,?,?)")) {
        while (rows.next()) {
          copyRow(rows, insert);
        }
        insert.executeBatch();
      }
    }
  }

  private static void copyRow(java.sql.ResultSet row, java.sql.PreparedStatement insert)
      throws java.sql.SQLException {
    for (int col = 1; col <= 4; col++) {
      insert.setObject(col, row.getObject(col));
    }
    insert.addBatch();
  }

  private static void require(boolean check, String message) {
    if (!check) {
      throw new AssertionError(message);
    }
  }

  private static void productCatalogTriggers() throws Exception {
    try (var db = DriverManager.getConnection("jdbc:sqlite::memory:"); var sql = db.createStatement()) {
      sql.execute("CREATE TABLE feature_state(k TEXT PRIMARY KEY,v TEXT)");
      sql.execute("CREATE TABLE ItemInfo(id INTEGER)");
      sql.execute("CREATE TABLE CashOptionTable(id INTEGER)");
      sql.execute("CREATE TABLE cash_product(id INTEGER PRIMARY KEY, price_point INTEGER, sold_count INTEGER)");
      sql.execute("CREATE TABLE cash_shop_category(id INTEGER, name TEXT)");
      sql.execute("INSERT INTO cash_product VALUES(1,10,0)");
      CatalogSeedStamp.installInvalidators(db);
      CatalogSeedStamp.store(db, "fixture-source");
      require(CatalogSeedStamp.matches(db, "fixture-source"), "complete product invalidators not found");
      require(!CatalogSeedStamp.matches(db, "different-source"), "different product source reused a marker");
      sql.execute("DROP TRIGGER feature_seed_invalidate_iteminfo_delete");
      sql.execute("CREATE TRIGGER feature_seed_invalidate_iteminfo_delete_copy "
          + "AFTER DELETE ON ItemInfo BEGIN SELECT 1; END");
      require(!CatalogSeedStamp.matches(db, "fixture-source"), "similar trigger substituted for a missing one");
      CatalogSeedStamp.installInvalidators(db);
      confirmRenamedTableRepair(db, sql);
      confirmMixedCaseMarker(db, sql);
      sql.execute("UPDATE cash_product SET sold_count=1 WHERE id=1");
      require(CatalogSeedStamp.matches(db, "fixture-source"), "an ordinary sale invalidated static data");
      sql.execute("UPDATE cash_product SET price_point=11 WHERE id=1");
      require(!CatalogSeedStamp.matches(db, "fixture-source"), "a changed catalog price kept a stale marker");
    }
  }

  private static void confirmRenamedTableRepair(Connection db, java.sql.Statement sql) throws Exception {
    sql.execute("ALTER TABLE ItemInfo RENAME TO PreviousItemInfo");
    sql.execute("CREATE TABLE ItemInfo(id INTEGER)");
    require(!CatalogSeedStamp.matches(db, "fixture-source"),
        "renamed table retained all three reserved trigger names");
    CatalogSeedStamp.installInvalidators(db);
    require(CatalogSeedStamp.matches(db, "fixture-source"), "rebuilt table did not regain its invalidators");
    sql.execute("INSERT INTO PreviousItemInfo VALUES(4)");
    require(CatalogSeedStamp.matches(db, "fixture-source"),
        "a retired table invalidated the live product catalog");
    sql.execute("INSERT INTO ItemInfo VALUES(7)");
    require(!CatalogSeedStamp.matches(db, "fixture-source"), "new item did not invalidate the rebuilt catalog");
    try (var custom = sql.executeQuery("SELECT count(*) FROM sqlite_master "
        + "WHERE type='trigger' AND name='feature_seed_invalidate_iteminfo_delete_copy'")) {
      require(custom.next() && custom.getInt(1) == 1, "an unrelated similarly named trigger was lost");
    }
    CatalogSeedStamp.store(db, "fixture-source");
    System.out.println("PASS ordinary SQLite table rename: "
        + "moved guards rejected and rebound, custom trigger kept");
  }

  private static void confirmMixedCaseMarker(Connection db, java.sql.Statement sql) throws Exception {
    String name = "feature_seed_invalidate_iteminfo_delete";
    String restored;
    try (var row = sql.executeQuery("SELECT sql FROM sqlite_master WHERE name='" + name + "'")) {
      require(row.next(), "missing canonical item-delete guard");
      restored = row.getString(1).replace(name, name.toUpperCase(java.util.Locale.ROOT));
    }
    sql.execute("DROP TRIGGER " + name);
    sql.execute(restored);
    require(CatalogSeedStamp.matches(db, "fixture-source"),
        "SQLite identifier case invalidated a healthy guard");
    CatalogSeedStamp.installInvalidators(db);
    sql.execute("DELETE FROM ItemInfo");
    require(!CatalogSeedStamp.matches(db, "fixture-source"), "case-folded live delete guard did not fire");
    CatalogSeedStamp.store(db, "fixture-source");
    System.out.println("PASS mixed-case owned trigger still belongs to the live SQLite table");
  }

  public static void main(String[] args) throws Exception {
    if (args.length < 1 || args.length > 2) {
      throw new IllegalArgumentException("Expected: read-only static catalog [resource root].");
    }
    productCatalogTriggers();
    if (args.length == 2) {
      System.out.println("catalog_source_metadata_sha256=" + CatalogSeedStamp.sourceDigest(args[1]));
    }
    String sourceUri = Path.of(args[0]).toRealPath().toUri().toASCIIString() + "?mode=ro&immutable=1";
    try (var source = DriverManager.getConnection("jdbc:sqlite:" + sourceUri);
        var tmp = DriverManager.getConnection("jdbc:sqlite::memory:");
        var edit = tmp.createStatement()) {
      importRules(source, tmp);
      int first = FeatureSchema.seedVipRules(tmp);
      require(FeatureSchema.seedVipRules(tmp) == 0, "unchanged rules wrote rows");
      edit.executeUpdate("UPDATE vip_level_rule SET min_point=-1 WHERE level=5");
      edit.executeUpdate("DELETE FROM vip_level_rule WHERE level=7");
      edit.executeUpdate("INSERT INTO vip_level_rule VALUES(99,'EXTERNAL',1,887)");
      require(FeatureSchema.seedVipRules(tmp) == 2, "expected one repair and one insertion");
      require(FeatureSchema.seedVipRules(tmp) == 0, "restored rules were not stable");
      try (var rows = edit.executeQuery("""
          SELECT count(*) FROM vip_level_rule WHERE (level=5 AND tier='SILVER' AND sub=2 AND min_point=450)
             OR (level=7 AND tier='GOLD' AND sub=1 AND min_point=1200)
             OR (level=99 AND tier='EXTERNAL' AND min_point=887)
          """)) {
        require(rows.next() && rows.getInt(1) == 3, "values or unrelated catalog row changed");
      }
      System.out.println("{\"first_changed\":" + first
          + ",\"unchanged_writes\":0,\"repairs\":2,\"after_repair_writes\":0,\"unrelated_preserved\":true}");
    }
  }
}
