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
      verifyLargeArrayFieldLinearPerformance(workspace);
      verifyArrayDelimiterAndEmptyValueSemantics(workspace);
      verifyOversizedFieldCharsRejected(workspace);
      verifyExcessiveRecordsPerFileRejected(workspace);
      verifyExcessiveDirectoryDepthRejected(workspace);
      verifyManifestFileChecks(workspace);
      verifyExplicitManifestMapChecks(workspace);
      verifyStrictManifestPropertyCheck(workspace);
      verifyNullDirectoryRejected(workspace);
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

  private static void verifyLargeArrayFieldLinearPerformance(Path workspace) throws Exception {
    Path dir = Files.createDirectory(workspace.resolve("large-array-src"));
    int itemCount = 50_000;
    var xml = new StringBuilder(itemCount * 22 + 128);
    var expected = new StringBuilder(itemCount * 6);
    xml.append("<root><item type=\"Trial::LargeArray\"><Id value=\"arr1\"/><Tags>");
    for (int i = 0; i < itemCount; i++) {
      String token = "v" + i;
      xml.append("<item value=\"").append(token).append("\"/>");
      if (i > 0) {
        expected.append('|');
      }
      expected.append(token);
    }
    xml.append("</Tags></item></root>");
    Files.writeString(dir.resolve("large-array.xml"), xml.toString(), StandardCharsets.UTF_8);

    try (var db = new Database(workspace.resolve("large-array.db").toString())) {
      long startedNanos = System.nanoTime();
      new SdbImporter(db).importAll(dir);
      long elapsedMs = (System.nanoTime() - startedNanos) / 1_000_000L;
      String actual = querySingleString(db, "SELECT \"Tags\" FROM \"LargeArray\" WHERE \"Id\"='arr1'");
      require(expected.toString().equals(actual), "50k array field content mismatch");
      require(elapsedMs < 1_500L, "50k array import too slow (expected O(N)): " + elapsedMs + " ms");
      requireZeroLeases(db, "large-array");
    }
  }

  private static void verifyArrayDelimiterAndEmptyValueSemantics(Path workspace) throws Exception {
    Path dir = Files.createDirectory(workspace.resolve("array-delim-src"));
    String xml =
        "<root><item type=\"Trial::ArraySemantics\"><Id value=\"sem1\"/>"
            + "<Single><item value=\"only\"/></Single>"
            + "<LeadEmpty><item value=\"\"/><item value=\"a\"/></LeadEmpty>"
            + "<TrailEmpty><item value=\"a\"/><item value=\"\"/></TrailEmpty>"
            + "<BothEmpty><item value=\"\"/><item value=\"\"/></BothEmpty>"
            + "<IgnoreNull><item/><item value=\"x\"/><item/></IgnoreNull>"
            + "<PutThenAppend value=\"first\"/><PutThenAppend><item value=\"second\"/></PutThenAppend>"
            + "<AppendThenPut><item value=\"kept\"/></AppendThenPut><AppendThenPut value=\"ignored\"/>"
            + "</item></root>";
    Files.writeString(dir.resolve("array-sem.xml"), xml, StandardCharsets.UTF_8);

    try (var db = new Database(workspace.resolve("array-delim.db").toString())) {
      new SdbImporter(db).importAll(dir);
      require("only".equals(querySingleString(db, "SELECT \"Single\" FROM \"ArraySemantics\"")), "Single mismatch");
      require("|a".equals(querySingleString(db, "SELECT \"LeadEmpty\" FROM \"ArraySemantics\"")), "LeadEmpty mismatch");
      require("a|".equals(querySingleString(db, "SELECT \"TrailEmpty\" FROM \"ArraySemantics\"")), "TrailEmpty mismatch");
      require("|".equals(querySingleString(db, "SELECT \"BothEmpty\" FROM \"ArraySemantics\"")), "BothEmpty mismatch");
      require("x".equals(querySingleString(db, "SELECT \"IgnoreNull\" FROM \"ArraySemantics\"")), "IgnoreNull mismatch");
      require(
          "first|second".equals(querySingleString(db, "SELECT \"PutThenAppend\" FROM \"ArraySemantics\"")),
          "PutThenAppend mismatch");
      require(
          "kept".equals(querySingleString(db, "SELECT \"AppendThenPut\" FROM \"ArraySemantics\"")),
          "AppendThenPut mismatch");
      requireZeroLeases(db, "array-delim");
    }
  }

  private static void verifyOversizedFieldCharsRejected(Path workspace) throws Exception {
    Path arrDir = Files.createDirectory(workspace.resolve("oversized-array-field-src"));
    String chunk = "a".repeat(1_024);
    var arrXml = new StringBuilder(1_050_000);
    arrXml.append("<root><item type=\"Trial::HugeField\"><Tags>");
    for (int i = 0; i < 1_025; i++) {
      arrXml.append("<item value=\"").append(chunk).append("\"/>");
    }
    arrXml.append("</Tags></item></root>");
    Files.writeString(arrDir.resolve("huge-array.xml"), arrXml.toString(), StandardCharsets.UTF_8);

    try (var db = new Database(workspace.resolve("oversized-array-field.db").toString())) {
      IllegalStateException failure = expectThrows(IllegalStateException.class, () -> {
        new SdbImporter(db).importAll(arrDir);
      });
      require(
          failure.getCause() instanceof XMLStreamException,
          "oversized array field: expected XMLStreamException cause, got " + failure.getCause());
      assertNoResidue(db, "HugeField", "oversized-array-field");
    }

    Path scalarDir = Files.createDirectory(workspace.resolve("oversized-scalar-field-src"));
    String scalarXml =
        "<root><item type=\"Trial::HugeField\"><Payload value=\""
            + "b".repeat(1_024 * 1_024 + 1)
            + "\"/></item></root>";
    Files.writeString(scalarDir.resolve("huge-scalar.xml"), scalarXml, StandardCharsets.UTF_8);

    try (var db = new Database(workspace.resolve("oversized-scalar-field.db").toString())) {
      IllegalStateException failure = expectThrows(IllegalStateException.class, () -> {
        new SdbImporter(db).importAll(scalarDir);
      });
      require(
          failure.getCause() instanceof XMLStreamException,
          "oversized scalar field: expected XMLStreamException cause, got " + failure.getCause());
      assertNoResidue(db, "HugeField", "oversized-scalar-field");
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

  private static String querySingleString(Database db, String sql) throws SQLException {
    try (var conn = db.open();
        var stmt = conn.createStatement();
        var rs = stmt.executeQuery(sql)) {
      require(rs.next(), "expected query result for: " + sql);
      return rs.getString(1);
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
