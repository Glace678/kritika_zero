// 【模块职责】核对自有静态直购种子缺失、回读与普通迁移重跑。
// 【上游入口与下游输出】既有公会/装备/商品回归编译本类；摘要不输出商品内容。
// 【线程模型与不变量】每个数据库由此测试新建，只修改自有测试库而非玩家和原件。
// 【安全修改指南】只验证静态目录，不发起购买、扣款、登录或游戏协议。
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.DirectPurchaseMigration;

public final class DirectPurchaseSeedStorageCases {
  private static final List<String> MODES = List.of(
      "extra-entry", "missing-relation", "missing-relation-table", "missing-product",
      "ignore", "rewrite");

  private static void check(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError(reason);
    }
  }

  private static void sql(Database db, String... commands) throws Exception {
    try (var connection = db.open();
        var statement = connection.createStatement()) {
      for (String command : commands) {
        statement.execute(command);
      }
    }
  }

  private static long number(Database db, String query) throws Exception {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery(query)) {
      check(rows.next(), "missing fixture row");
      return rows.getLong(1);
    }
  }

  private static List<String> authoredProjection(Database db) throws Exception {
    return List.of(projection(db, "SELECT * FROM direct_purchase_product ORDER BY oid_product"),
        projection(db, "SELECT * FROM direct_purchase_catalog_entry ORDER BY ordinal"),
        projection(db, "SELECT * FROM direct_purchase_package ORDER BY parent_oid_product,ordinal"),
        projection(db, "SELECT * FROM direct_purchase_relation ORDER BY parent_oid_product,ordinal"),
        projection(db, "SELECT source_sha256,source_body_sha256,entry_count,product_count"
            + " FROM direct_purchase_seed_source ORDER BY source_sha256"));
  }

  private static String projection(Database db, String query) throws Exception {
    var digest = MessageDigest.getInstance("SHA-256");
    try (var connection = db.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery(query)) {
      int width = rows.getMetaData().getColumnCount();
      while (rows.next()) {
        digestRow(digest, rows, width);
      }
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private static void digestRow(MessageDigest digest, java.sql.ResultSet rows, int width)
      throws SQLException {
    for (int index = 1; index <= width; index++) {
      String value = rows.getString(index);
      byte[] text = value == null ? new byte[0] : value.getBytes(StandardCharsets.UTF_8);
      digest.update((byte) (value == null ? 0 : 1));
      digest.update(java.nio.ByteBuffer.allocate(4).putInt(text.length).array());
      digest.update(text);
    }
  }

  private static void normal(Path path) throws Exception {
    try (var db = new Database(path.toString())) {
      DirectPurchaseMigration.apply(db);
      var cold = authoredProjection(db);
      check(number(db, "SELECT count(*) FROM direct_purchase_product") == 276, "product count");
      check(number(db, "SELECT count(*) FROM direct_purchase_catalog_entry") == 280, "entry count");
      check(number(db, "SELECT count(*) FROM direct_purchase_relation") == 2, "relation count");
      for (int restart = 0; restart < 3; restart++) {
        DirectPurchaseMigration.apply(db);
        check(authoredProjection(db).equals(cold), "ordinary repeat changed authored rows");
      }
      System.out.println("OWNED_SHOP_SEED 276/280/2 " + cold);
    }
  }

  private static void damage(Path path, String mode) throws Exception {
    try (var db = new Database(path.toString())) {
      DirectPurchaseMigration.apply(db);
      long ordinal = number(db, "SELECT min(ordinal) FROM direct_purchase_catalog_entry");
      long item = number(db, "SELECT oid_product FROM direct_purchase_catalog_entry WHERE ordinal=" + ordinal);
      long custom = number(db, "SELECT max(oid_product) FROM direct_purchase_product WHERE oid_product<>" + item);
      var expected = authoredProjection(db);
      sql(db, "UPDATE direct_purchase_product SET product_name='owned-custom' WHERE oid_product=" + custom);
      var customized = authoredProjection(db);
      switch (mode) {
        case "extra-entry" -> sql(db, "DELETE FROM direct_purchase_catalog_entry WHERE ordinal=" + ordinal,
            "INSERT INTO direct_purchase_catalog_entry VALUES(900000," + item + ")");
        case "missing-relation" -> sql(db, "DELETE FROM direct_purchase_relation");
        case "missing-relation-table" -> sql(db, "DROP TABLE direct_purchase_relation");
        case "missing-product" -> deleteProduct(db, item);
        case "ignore", "rewrite" -> prepareFault(db, ordinal, mode);
        default -> throw new IllegalArgumentException(mode);
      }
      if (mode.equals("ignore") || mode.equals("rewrite")) {
        rejectPartial(db, ordinal, mode);
      }
      DirectPurchaseMigration.apply(db);
      check(number(db, "SELECT count(*) FROM direct_purchase_catalog_entry WHERE ordinal=" + ordinal) == 1,
          "ordinary authored entry missing after repair: " + mode);
      check(number(db, "SELECT count(*) FROM direct_purchase_relation") == 2,
          "ordinary authored relation missing after repair: " + mode);
      check(number(db, "SELECT count(*) FROM direct_purchase_product WHERE oid_product=" + item) == 1,
          "ordinary authored product missing after repair: " + mode);
      if (mode.equals("extra-entry")) {
        check(number(db, "SELECT count(*) FROM direct_purchase_catalog_entry WHERE ordinal=900000") == 1,
            "ordinary unrelated local entry erased");
        sql(db, "DELETE FROM direct_purchase_catalog_entry WHERE ordinal=900000");
      }
      check(authoredProjection(db).equals(customized),
          "authored repair or existing customization changed " + mode);
      check(!expected.equals(customized), "fixture custom edit not exercised");
      System.out.println("OWNED_SHOP_REPAIR " + mode + " exact static repair PASS");
    }
  }

  private static void deleteProduct(Database db, long item) throws Exception {
    sql(db, "DELETE FROM direct_purchase_catalog_entry WHERE oid_product=" + item,
        "DELETE FROM direct_purchase_relation WHERE parent_oid_product=" + item,
        "DELETE FROM direct_purchase_package WHERE parent_oid_product=" + item,
        "DELETE FROM direct_purchase_product WHERE oid_product=" + item);
  }

  private static void prepareFault(Database db, long ordinal, String mode) throws Exception {
    sql(db, "DELETE FROM direct_purchase_catalog_entry WHERE ordinal=" + ordinal,
        "DELETE FROM direct_purchase_relation");
    String trigger = mode.equals("ignore")
        ? "BEFORE INSERT ON direct_purchase_catalog_entry WHEN NEW.ordinal=" + ordinal
            + " BEGIN SELECT RAISE(IGNORE); END"
        : "AFTER INSERT ON direct_purchase_catalog_entry WHEN NEW.ordinal=" + ordinal
            + " BEGIN UPDATE direct_purchase_catalog_entry SET oid_product="
            + "(SELECT min(oid_product) FROM direct_purchase_product WHERE oid_product<>NEW.oid_product)"
            + " WHERE ordinal=NEW.ordinal; END";
    sql(db, "CREATE TRIGGER fixture_seed_write " + trigger);
  }

  private static void rejectPartial(Database db, long ordinal, String mode) throws Exception {
    var before = authoredProjection(db);
    boolean refused = false;
    try {
      DirectPurchaseMigration.apply(db);
    } catch (IllegalStateException error) {
      refused = error.getCause() instanceof SQLException;
    }
    check(refused, "incomplete ordinary seed write reported success: " + mode);
    check(authoredProjection(db).equals(before), "partial seed migration not rolled back");
    check(number(db, "SELECT count(*) FROM direct_purchase_catalog_entry WHERE ordinal=" + ordinal) == 0,
        "failed authored row was not rolled back");
    sql(db, "DROP TRIGGER fixture_seed_write");
  }

  private static void foreignSource(Path path) throws Exception {
    try (var db = new Database(path.toString())) {
      DirectPurchaseMigration.apply(db);
      sql(db, "UPDATE direct_purchase_seed_source SET source_sha256='owned-other-source'",
          "DELETE FROM direct_purchase_catalog_entry WHERE ordinal=(SELECT min(ordinal)"
              + " FROM direct_purchase_catalog_entry)");
      var before = authoredProjection(db);
      DirectPurchaseMigration.apply(db);
      check(authoredProjection(db).equals(before), "independently registered source was changed");
      System.out.println("OWNED_SHOP_OTHER_SOURCE preserved");
    }
  }

  public static void run(Path root) throws Exception {
    Files.createDirectory(root);
    normal(root.resolve("normal.sqlite"));
    foreignSource(root.resolve("other.sqlite"));
    for (String mode : MODES) {
      damage(root.resolve(mode + ".sqlite"), mode);
    }
  }

  public static void main(String[] args) throws Exception {
    Path root = Files.createDirectory(Path.of(args[0]));
    switch (args[1]) {
      case "normal" -> normal(root.resolve("normal.sqlite"));
      case "other-source" -> foreignSource(root.resolve("other.sqlite"));
      default -> damage(root.resolve("ordinary.sqlite"), args[1]);
    }
  }
}
