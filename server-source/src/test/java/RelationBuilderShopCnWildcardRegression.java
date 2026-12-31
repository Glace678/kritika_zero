import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.sdb.RelationBuilder;

/**
 * 验证 RelationBuilder 在商店 Region 标注与 IsCanonical 优选时正确转义 _CN 下划线通配符：
 * 非 _CN 文件（含 pcN/icn 等字符组合）不误标为 CN 也不抢占规范行，真实 _CN/_cn 覆盖文件仍优先。
 */
public final class RelationBuilderShopCnWildcardRegression {
  private static int assertions;

  private record ShopRow(String id, String srcFile, String region, int isCanonical) {}

  private RelationBuilderShopCnWildcardRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("relation-builder-cn-wildcard-");
    try {
      verifyShopCnWildcardEscaping(tempDir.resolve("shop-wildcard.db"));
      System.out.println(
          "PASS RelationBuilderShopCnWildcardRegression (" + assertions + " assertions)");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyShopCnWildcardEscaping(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedShopInfoFixture(db);

      var builder = new RelationBuilder(db);
      RelationBuilder.Report firstReport = builder.build();
      check(!firstReport.hasFailures(), "首次 RelationBuilder.build() 不应存在失败阶段: " + firstReport);
      assertShopRows(readShopRows(db));

      RelationBuilder.Report secondReport = builder.build();
      check(!secondReport.hasFailures(), "重复 RelationBuilder.build() 不应存在失败阶段: " + secondReport);
      assertShopRows(readShopRows(db));
    }
  }

  private static void seedShopInfoFixture(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement ddl = conn.createStatement()) {
      ddl.executeUpdate(
          "CREATE TABLE ShopInfo ("
              + "row_id INTEGER PRIMARY KEY, "
              + "Id TEXT, "
              + "src_file TEXT)");
      String insertSql = "INSERT INTO ShopInfo(row_id, Id, src_file) VALUES (?, ?, ?)";
      try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
        insertRow(ps, 1L, "SHOP_001", "Shop/BaseShop.xml");
        insertRow(ps, 2L, "SHOP_001", "Shop/NpcName.xml");
        insertRow(ps, 3L, "SHOP_002", "Shop/PicnicEvent.xml");
        insertRow(ps, 4L, "SHOP_003", "Shop/Base3.xml");
        insertRow(ps, 5L, "SHOP_003", "Shop/ShopInfo_CN.xml");
        insertRow(ps, 6L, "SHOP_004", "Shop/Base4.xml");
        insertRow(ps, 7L, "SHOP_004", "Shop/ShopInfo_cn.xml");
        insertRow(ps, 8L, "SHOP_005", null);
        insertRow(ps, 9L, "SHOP_006", "");
        insertRow(ps, 10L, "SHOP_007", "Shop\\NpcName.xml");
        insertRow(ps, 11L, "SHOP_007", "Shop\\ShopInfo_CN.xml");
        ps.executeBatch();
      }
    }
  }

  private static void insertRow(PreparedStatement ps, long rowId, String id, String srcFile)
      throws Exception {
    ps.setLong(1, rowId);
    ps.setString(2, id);
    if (srcFile == null) {
      ps.setNull(3, java.sql.Types.VARCHAR);
    } else {
      ps.setString(3, srcFile);
    }
    ps.addBatch();
  }

  private static Map<Long, ShopRow> readShopRows(Database db) throws Exception {
    var rows = new LinkedHashMap<Long, ShopRow>();
    String sql = "SELECT row_id, Id, src_file, Region, IsCanonical FROM ShopInfo ORDER BY row_id";
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery(sql)) {
      while (rs.next()) {
        rows.put(
            rs.getLong(1),
            new ShopRow(rs.getString(2), rs.getString(3), rs.getString(4), rs.getInt(5)));
      }
    }
    return rows;
  }

  private static void assertShopRows(Map<Long, ShopRow> rows) {
    assertRow(rows, 1L, "BASE", 1, "BaseShop.xml 应为 BASE 且获得 SHOP_001 规范行");
    assertRow(rows, 2L, "BASE", 0, "NpcName.xml 仅含 pcN，不应误标 CN 或抢占规范行");
    assertRow(rows, 3L, "BASE", 1, "PicnicEvent.xml 仅含 icn，不应误标 CN");
    assertRow(rows, 4L, "BASE", 0, "Base3.xml 在同 Id 下应让位于 _CN 文件");
    assertRow(rows, 5L, "CN", 1, "ShopInfo_CN.xml 应标 CN 并优先获得 SHOP_003 规范行");
    assertRow(rows, 6L, "BASE", 0, "Base4.xml 在同 Id 下应让位于小写 _cn 文件");
    assertRow(rows, 7L, "CN", 1, "ShopInfo_cn.xml 应兼容 ASCII 大小写不敏感标 CN 并优先");
    assertRow(rows, 8L, "BASE", 1, "src_file 为 NULL 时应安全落入 BASE");
    assertRow(rows, 9L, "BASE", 1, "src_file 为空字符串时应安全落入 BASE");
    assertRow(rows, 10L, "BASE", 0, "反斜杠路径 NpcName.xml 不应误标 CN");
    assertRow(rows, 11L, "CN", 1, "反斜杠路径 ShopInfo_CN.xml 应标 CN 并优先");
  }

  private static void assertRow(
      Map<Long, ShopRow> rows, long rowId, String expectedRegion, int expectedCanonical, String msg) {
    ShopRow row = rows.get(rowId);
    check(row != null, "缺少行 row_id=" + rowId);
    check(
        expectedRegion.equals(row.region()),
        msg + "（row_id=" + rowId + ", src_file=" + row.srcFile() + ", actualRegion=" + row.region() + "）");
    check(
        row.isCanonical() == expectedCanonical,
        msg
            + "（row_id="
            + rowId
            + ", src_file="
            + row.srcFile()
            + ", actualIsCanonical="
            + row.isCanonical()
            + "）");
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
