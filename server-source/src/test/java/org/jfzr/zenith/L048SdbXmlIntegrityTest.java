/* 【模块职责】验证 SdbImporter 的 XML 安全属性、流式资源上限、空参防护与 SHA-256 基线清单校验。
 * 【上游入口与下游输出】独立 main 入口直接调用 SdbImporter.importAll，校验 SQLite 零脏写入与连接租约归零。
 * 【线程模型与不变量】独占临时目录与独立 SQLite 数据库；所有恶意或篡改样本必须在写库前熔断并回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅使用 /tmp 合成 XML 样本；变更限额或清单规则后运行本类全套用例。
 */

package org.jfzr.zenith;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import javax.xml.stream.XMLStreamException;
import org.jfzr.data.Database;
import org.jfzr.data.sdb.SdbImporter;

public final class L048SdbXmlIntegrityTest {
  private static final String DOCTYPE_XML =
      "<!DOCTYPE root [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]>"
          + "<root><item type=\"Trial::DropTable\"><Id value=\"&xxe;\"/></item></root>";

  private static final String BILLION_LAUGHS_XML =
      "<!DOCTYPE lolz ["
          + "<!ENTITY lol \"lol\">"
          + "<!ENTITY lol2 \"&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;\">"
          + "<!ENTITY lol3 \"&lol2;&lol2;&lol2;&lol2;&lol2;&lol2;&lol2;&lol2;&lol2;&lol2;\">"
          + "]><root><item type=\"Trial::DropTable\"><Id value=\"&lol3;\"/></item></root>";

  private static final String EXTERNAL_ENTITY_XML =
      "<root><item type=\"Trial::DropTable\"><Id value=\"ok\"/>&xxe;</item></root>";

  private static final String DROP_TABLE_CLEAN =
      "<root><item type=\"Apple::Sdb::DropTable\"><Id value=\"DROP_LEGIT\"/><Rate value=\"100\"/></item></root>";

  private static final String DROP_TABLE_TAMPERED =
      "<root><item type=\"Apple::Sdb::DropTable\"><Id value=\"DROP_LEGIT\"/><Rate value=\"999999\"/></item></root>";

  private L048SdbXmlIntegrityTest() {}

  public static void main(String[] args) throws Exception {
    Path workspace =
        args.length == 1
            ? Files.createTempDirectory(Path.of(args[0]), "l048-sdb-integrity-")
            : Files.createTempDirectory("l048-sdb-integrity-");
    try {
      verifyDoctypeExternalEntityAndBillionLaughsRejected(workspace);
      verifyDeepNestingRejected(workspace, "depth-128", 128);
      verifyDeepNestingRejected(workspace, "depth-2500", 2500);
      verifyOversizedFileRejected(workspace);
      verifyExcessiveFieldsPerRowRejected(workspace);
      verifyExcessiveRecordsPerFileRejected(workspace);
      verifyExcessiveDirectoryDepthRejected(workspace);
      verifyManifestFileChecks(workspace);
      verifyExplicitManifestMapChecks(workspace);
      verifyStrictManifestPropertyCheck(workspace);
      verifyNullDirectoryRejected(workspace);
      verifyScalarNestedFieldPathHasNoSentinel(workspace);
      System.out.println("PASS L048SdbXmlIntegrityTest");
    } finally {
      deleteTree(workspace);
    }
  }

  private static void verifyDoctypeExternalEntityAndBillionLaughsRejected(Path workspace)
      throws Exception {
    verifyMaliciousXmlRejected(workspace, "doctype", DOCTYPE_XML);
    verifyMaliciousXmlRejected(workspace, "external-entity", EXTERNAL_ENTITY_XML);
    verifyMaliciousXmlRejected(workspace, "billion-laughs", BILLION_LAUGHS_XML);
  }

  private static void verifyMaliciousXmlRejected(Path workspace, String label, String xml)
      throws Exception {
    Path dir = Files.createDirectory(workspace.resolve("mal-" + label));
    Files.writeString(dir.resolve("DropTable.xml"), xml, StandardCharsets.UTF_8);
    try (var db = new Database(workspace.resolve("mal-" + label + ".db").toString())) {
      IllegalStateException failure = expectThrows(IllegalStateException.class, () -> {
        new SdbImporter(db).importAll(dir);
      });
      require(
          failure.getCause() instanceof XMLStreamException,
          label + ": expected XMLStreamException cause, got " + failure.getCause());
      assertNoResidue(db, "DropTable", label);
    }
  }

  private static void verifyDeepNestingRejected(Path workspace, String label, int depth)
      throws Exception {
    Path dir = Files.createDirectory(workspace.resolve(label));
    var xml = new StringBuilder(depth * 12 + 128);
    xml.append("<root><item type=\"Trial::DeepNode\"><Id value=\"n1\"/>");
    for (int i = 0; i < depth; i++) {
      xml.append("<n>");
    }
    xml.append("<Leaf value=\"boom\"/>");
    for (int i = 0; i < depth; i++) {
      xml.append("</n>");
    }
    xml.append("</item></root>");
    Files.writeString(dir.resolve("deep.xml"), xml.toString(), StandardCharsets.UTF_8);

    try (var db = new Database(workspace.resolve(label + ".db").toString())) {
      IllegalStateException failure = expectThrows(IllegalStateException.class, () -> {
        new SdbImporter(db).importAll(dir);
      });
      require(
          failure.getCause() instanceof XMLStreamException,
          label + ": expected XMLStreamException cause, got " + failure.getCause());
      assertNoResidue(db, "DeepNode", label);
    }
  }

  private static void verifyOversizedFileRejected(Path workspace) throws Exception {
    Path dir = Files.createDirectory(workspace.resolve("oversized-src"));
    Path huge = dir.resolve("huge.xml");
    long overLimitBytes = 64L * 1024L * 1024L + 1L;
    try (var raf = new RandomAccessFile(huge.toFile(), "rw")) {
      raf.setLength(overLimitBytes);
    }
    try (var db = new Database(workspace.resolve("oversized.db").toString())) {
      IllegalStateException failure = expectThrows(IllegalStateException.class, () -> {
        new SdbImporter(db).importAll(dir);
      });
      require(
          failure.getCause() instanceof IllegalArgumentException,
          "oversized file: expected IllegalArgumentException cause, got " + failure.getCause());
      assertNoResidue(db, "DropTable", "oversized");
    }
  }

  private static void verifyExcessiveFieldsPerRowRejected(Path workspace) throws Exception {
    Path dir = Files.createDirectory(workspace.resolve("wide-row-src"));
    var xml = new StringBuilder(32_768);
    xml.append("<root><item type=\"Trial::WideRow\">");
    for (int i = 0; i < 1_005; i++) {
      xml.append("<F").append(i).append(" value=\"1\"/>");
    }
    xml.append("</item></root>");
    Files.writeString(dir.resolve("wide.xml"), xml.toString(), StandardCharsets.UTF_8);

    try (var db = new Database(workspace.resolve("wide-row.db").toString())) {
      IllegalStateException failure = expectThrows(IllegalStateException.class, () -> {
        new SdbImporter(db).importAll(dir);
      });
      require(
          failure.getCause() instanceof XMLStreamException,
          "wide row: expected XMLStreamException cause, got " + failure.getCause());
      assertNoResidue(db, "WideRow", "wide-row");
    }
  }

  private static void verifyExcessiveRecordsPerFileRejected(Path workspace) throws Exception {
    Path dir = Files.createDirectory(workspace.resolve("many-records-src"));
    Path file = dir.resolve("many.xml");
    try (var writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
      writer.write("<root>");
      for (int i = 0; i < 500_001; i++) {
        writer.write("<item type=\"Trial::BulkRow\"/>");
      }
      writer.write("</root>");
    }

    try (var db = new Database(workspace.resolve("many-records.db").toString())) {
      IllegalStateException failure = expectThrows(IllegalStateException.class, () -> {
        new SdbImporter(db).importAll(dir);
      });
      require(
          failure.getCause() instanceof XMLStreamException,
          "many records: expected XMLStreamException cause, got " + failure.getCause());
      assertNoResidue(db, "BulkRow", "many-records");
    }
  }

  private static void verifyExcessiveDirectoryDepthRejected(Path workspace) throws Exception {
    Path dir = Files.createDirectory(workspace.resolve("deep-dir-src"));
    Path cursor = dir;
    for (int i = 1; i <= 18; i++) {
      cursor = Files.createDirectory(cursor.resolve("d" + i));
    }
    Files.writeString(cursor.resolve("DropTable.xml"), DROP_TABLE_CLEAN, StandardCharsets.UTF_8);

    try (var db = new Database(workspace.resolve("deep-dir.db").toString())) {
      expectThrows(IllegalArgumentException.class, () -> new SdbImporter(db).importAll(dir));
      assertNoResidue(db, "DropTable", "deep-dir");
    }
  }

  private static void verifyManifestFileChecks(Path workspace) throws Exception {
    String cleanHash = sha256Hex(DROP_TABLE_CLEAN);

    // 1. Valid manifest allows import
    Path okDir = Files.createDirectory(workspace.resolve("manifest-ok"));
    Files.writeString(okDir.resolve("DropTable.xml"), DROP_TABLE_CLEAN, StandardCharsets.UTF_8);
    Files.writeString(
        okDir.resolve("sdb-manifest.sha256"),
        "# official baseline\n" + cleanHash + "  DropTable.xml\n",
        StandardCharsets.UTF_8);
    try (var db = new Database(workspace.resolve("manifest-ok.db").toString())) {
      new SdbImporter(db).importAll(okDir);
      require(countRows(db, "DropTable") == 1, "valid manifest should import 1 DropTable row");
      require(
          countRows(db, "sdb_source_import_state") == 1,
          "valid manifest should stamp 1 sdb_source_import_state row");
      requireZeroLeases(db, "manifest-ok");
    }

    // 2. Tampered DropTable.xml rejected before any write
    Path badDir = Files.createDirectory(workspace.resolve("manifest-tampered"));
    Files.writeString(badDir.resolve("DropTable.xml"), DROP_TABLE_TAMPERED, StandardCharsets.UTF_8);
    Files.writeString(
        badDir.resolve("sdb-manifest.sha256"),
        cleanHash + "  DropTable.xml\n",
        StandardCharsets.UTF_8);
    try (var db = new Database(workspace.resolve("manifest-tampered.db").toString())) {
      expectThrows(IllegalStateException.class, () -> new SdbImporter(db).importAll(badDir));
      assertNoResidue(db, "DropTable", "manifest-tampered");
    }

    // 3. Unlisted XML file rejected
    Path extraDir = Files.createDirectory(workspace.resolve("manifest-unlisted"));
    Files.writeString(extraDir.resolve("DropTable.xml"), DROP_TABLE_CLEAN, StandardCharsets.UTF_8);
    Files.writeString(extraDir.resolve("Rogue.xml"), DROP_TABLE_TAMPERED, StandardCharsets.UTF_8);
    Files.writeString(
        extraDir.resolve("sdb-manifest.sha256"),
        cleanHash + "  DropTable.xml\n",
        StandardCharsets.UTF_8);
    try (var db = new Database(workspace.resolve("manifest-unlisted.db").toString())) {
      expectThrows(IllegalStateException.class, () -> new SdbImporter(db).importAll(extraDir));
      require(
          countRows(db, "sdb_source_import_state") <= 1,
          "unlisted Rogue.xml must not be stamped in sdb_source_import_state");
      requireZeroLeases(db, "manifest-unlisted");
    }
  }

  private static void verifyExplicitManifestMapChecks(Path workspace) throws Exception {
    String cleanHash = sha256Hex(DROP_TABLE_CLEAN);
    Path dir = Files.createDirectory(workspace.resolve("explicit-map"));
    Files.writeString(dir.resolve("DropTable.xml"), DROP_TABLE_TAMPERED, StandardCharsets.UTF_8);

    try (var db = new Database(workspace.resolve("explicit-map-bad.db").toString())) {
      expectThrows(
          IllegalStateException.class,
          () -> new SdbImporter(db).importAll(dir, Map.of("DropTable.xml", cleanHash)));
      assertNoResidue(db, "DropTable", "explicit-map-tampered");
    }

    String tamperedHash = sha256Hex(DROP_TABLE_TAMPERED);
    try (var db = new Database(workspace.resolve("explicit-map-ok.db").toString())) {
      new SdbImporter(db).importAll(dir, Map.of("DropTable.xml", tamperedHash));
      require(countRows(db, "DropTable") == 1, "explicit matching map should import DropTable");
      requireZeroLeases(db, "explicit-map-ok");
    }
  }

  private static void verifyStrictManifestPropertyCheck(Path workspace) throws Exception {
    Path dir = Files.createDirectory(workspace.resolve("strict-no-manifest"));
    Files.writeString(dir.resolve("DropTable.xml"), DROP_TABLE_CLEAN, StandardCharsets.UTF_8);
    String previous = System.getProperty("jfzr.sdb.requireManifest");
    System.setProperty("jfzr.sdb.requireManifest", "true");
    try (var db = new Database(workspace.resolve("strict-no-manifest.db").toString())) {
      expectThrows(IllegalStateException.class, () -> new SdbImporter(db).importAll(dir));
      assertNoResidue(db, "DropTable", "strict-no-manifest");
    } finally {
      if (previous == null) {
        System.clearProperty("jfzr.sdb.requireManifest");
      } else {
        System.setProperty("jfzr.sdb.requireManifest", previous);
      }
    }
  }

  private static void verifyNullDirectoryRejected(Path workspace) throws Exception {
    try (var db = new Database(workspace.resolve("null-arg.db").toString())) {
      expectThrows(IllegalArgumentException.class, () -> new SdbImporter(db).importAll(null));
      expectThrows(
          IllegalArgumentException.class, () -> new SdbImporter(db).importAll(null, Map.of()));
      requireZeroLeases(db, "null-arg");
    }
  }

  private static void verifyScalarNestedFieldPathHasNoSentinel(Path workspace) throws Exception {
    String xml =
        "<root><item type=\"Trial::PathSample\">"
            + "<Outer value=\"1\"><Inner value=\"2\"/></Outer>"
            + "<Group><Sub value=\"g1\"/></Group>"
            + "<Tags><item value=\"a\"/><item value=\"b\"/></Tags>"
            + "<item value=\"r1\"/><item value=\"r2\"/>"
            + "<Node><Node value=\"nested\"/></Node>"
            + "<Dup value=\"d1\"><Dup value=\"d2\"/></Dup>"
            + "<Tail value=\"ok\"/>"
            + "</item></root>";
    Path dir = Files.createDirectory(workspace.resolve("scalar-nested-path"));
    Files.writeString(dir.resolve("PathSample.xml"), xml, StandardCharsets.UTF_8);

    try (var db = new Database(workspace.resolve("scalar-nested-path.db").toString())) {
      new SdbImporter(db).importAll(dir);
      Map<String, String> fieldMap = readFieldMap(db, "PathSample");
      assertCleanFieldMap(fieldMap);
      assertPathSampleRowValues(db);
      requireZeroLeases(db, "scalar-nested-path");
    }
  }

  private static Map<String, String> readFieldMap(Database db, String table) throws SQLException {
    var result = new HashMap<String, String>();
    try (var conn = db.open();
        var stmt =
            conn.prepareStatement(
                "SELECT raw_path, column_name FROM sdb_source_field_map WHERE table_name=?")) {
      stmt.setString(1, table);
      try (var rs = stmt.executeQuery()) {
        while (rs.next()) {
          result.put(rs.getString(1), rs.getString(2));
        }
      }
    }
    return result;
  }

  private static void assertCleanFieldMap(Map<String, String> fieldMap) {
    for (var entry : fieldMap.entrySet()) {
      String rawPath = entry.getKey();
      String colName = entry.getValue();
      require(rawPath.indexOf('\u0000') < 0, "raw_path 不得包含 NUL 字节: " + rawPath);
      require(!colName.startsWith("_skip_"), "column_name 不得包含 _skip_ 哨兵前缀: " + colName);
    }
    require("Outer".equals(fieldMap.get("Outer")), "缺少 Outer 字段映射: " + fieldMap);
    require("Outer_Inner".equals(fieldMap.get("Outer/Inner")), "缺少 Outer/Inner 映射: " + fieldMap);
    require("Group_Sub".equals(fieldMap.get("Group/Sub")), "缺少 Group/Sub 映射: " + fieldMap);
    require("Tags".equals(fieldMap.get("Tags")), "缺少 Tags 标量数组映射: " + fieldMap);
    require("array".equals(fieldMap.get("array")), "缺少根级 array 映射: " + fieldMap);
    require("Node_Node".equals(fieldMap.get("Node/Node")), "缺少同名对象嵌套 Node/Node 映射: " + fieldMap);
    require("Dup".equals(fieldMap.get("Dup")), "缺少同名标量外层 Dup 映射: " + fieldMap);
    require("Dup_Dup".equals(fieldMap.get("Dup/Dup")), "缺少同名标量嵌套 Dup/Dup 映射: " + fieldMap);
    require("Tail".equals(fieldMap.get("Tail")), "缺少后续兄弟字段 Tail 映射: " + fieldMap);
  }

  private static void assertPathSampleRowValues(Database db) throws SQLException {
    String sql =
        "SELECT Outer, Outer_Inner, Group_Sub, Tags, array, Node_Node, Dup, Dup_Dup, Tail"
            + " FROM PathSample";
    try (var conn = db.open();
        var stmt = conn.createStatement();
        var rs = stmt.executeQuery(sql)) {
      require(rs.next(), "PathSample 表应包含 1 行数据");
      require("1".equals(rs.getString("Outer")), "Outer 列值异常");
      require("2".equals(rs.getString("Outer_Inner")), "Outer_Inner 列值异常");
      require("g1".equals(rs.getString("Group_Sub")), "Group_Sub 列值异常");
      require("a|b".equals(rs.getString("Tags")), "Tags 标量数组聚合值异常");
      require("r1|r2".equals(rs.getString("array")), "根级 array 聚合值异常");
      require("nested".equals(rs.getString("Node_Node")), "Node_Node 列值异常");
      require("d1".equals(rs.getString("Dup")), "Dup 列值异常");
      require("d2".equals(rs.getString("Dup_Dup")), "Dup_Dup 列值异常");
      require("ok".equals(rs.getString("Tail")), "Tail 列值异常");
      require(!rs.next(), "PathSample 表不应超过 1 行");
    }
  }

  private static String sha256Hex(String content) throws Exception {
    byte[] digest =
        MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8));
    return HexFormat.of().formatHex(digest);
  }

  private static void assertNoResidue(Database db, String table, String label) throws SQLException {
    require(!tableExists(db, table), label + ": business table should not exist: " + table);
    require(
        !tableExists(db, "sdb_source_import_state")
            || countRows(db, "sdb_source_import_state") == 0,
        label + ": sdb_source_import_state must have zero rows");
    requireZeroLeases(db, label);
  }

  private static boolean tableExists(Database db, String table) throws SQLException {
    try (var conn = db.open();
        var stmt =
            conn.prepareStatement(
                "SELECT count(*) FROM sqlite_schema WHERE type='table' AND name=?")) {
      stmt.setString(1, table);
      try (var rs = stmt.executeQuery()) {
        return rs.next() && rs.getInt(1) > 0;
      }
    }
  }

  private static int countRows(Database db, String table) throws SQLException {
    try (var conn = db.open();
        var stmt = conn.createStatement();
        var rs = stmt.executeQuery("SELECT count(*) FROM \"" + table + "\"")) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static void requireZeroLeases(Database db, String label) {
    for (int handles : db.openLeaseCounts()) {
      require(handles == 0, label + ": leaked database handles: " + handles);
    }
  }

  private static <T extends Throwable> T expectThrows(Class<T> type, ThrowingRunnable action) {
    try {
      action.run();
    } catch (Throwable caught) {
      if (type.isInstance(caught)) {
        return type.cast(caught);
      }
      throw new AssertionError(
          "expected " + type.getSimpleName() + ", got " + caught.getClass().getName(), caught);
    }
    throw new AssertionError("expected " + type.getSimpleName() + " to be thrown");
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTree(Path root) throws IOException {
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }
}
