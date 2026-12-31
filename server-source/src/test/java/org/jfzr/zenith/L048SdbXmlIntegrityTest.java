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
      verifyExcessiveRecordsPerFileRejected(workspace);
      verifyExcessiveDirectoryDepthRejected(workspace);
      verifyManifestFileChecks(workspace);
      verifyMissingManifestFilesRejected(workspace);
      verifyEmptyManifestRejected(workspace);
      verifyManifestPrecheckBlocksPartialWrites(workspace);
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
      assertNoResidue(db, "DropTable", "manifest-unlisted");
    }
  }

  private static void verifyMissingManifestFilesRejected(Path workspace) throws Exception {
    String cleanHash = sha256Hex(DROP_TABLE_CLEAN);

    // 1. 清单登记 DropTable.xml 但目录为空时，预检失败并报告缺失文件名且零写入
    Path emptyDir = Files.createDirectory(workspace.resolve("manifest-missing-empty"));
    Files.writeString(
        emptyDir.resolve("sdb-manifest.sha256"),
        cleanHash + "  DropTable.xml\n",
        StandardCharsets.UTF_8);
    try (var db = new Database(workspace.resolve("manifest-missing-empty.db").toString())) {
      IllegalStateException failure =
          expectThrows(IllegalStateException.class, () -> new SdbImporter(db).importAll(emptyDir));
      require(
          failure.getMessage() != null && failure.getMessage().contains("DropTable.xml"),
          "missing file error should mention DropTable.xml: " + failure.getMessage());
      assertNoResidue(db, "DropTable", "manifest-missing-empty");
    }

    // 2. 清单登记多个文件但缺失其一时，预检失败且合法文件不会被提前写入
    String tableAClean =
        "<root><item type=\"Apple::Sdb::TableA\"><Id value=\"A1\"/></item></root>";
    Path partialDir = Files.createDirectory(workspace.resolve("manifest-missing-partial"));
    Files.writeString(partialDir.resolve("A.xml"), tableAClean, StandardCharsets.UTF_8);
    Files.writeString(
        partialDir.resolve("sdb-manifest.sha256"),
        sha256Hex(tableAClean) + "  A.xml\n" + cleanHash + "  DropTable.xml\n",
        StandardCharsets.UTF_8);
    try (var db = new Database(workspace.resolve("manifest-missing-partial.db").toString())) {
      IllegalStateException failure =
          expectThrows(IllegalStateException.class, () -> new SdbImporter(db).importAll(partialDir));
      require(
          failure.getMessage() != null && failure.getMessage().contains("DropTable.xml"),
          "partial missing error should mention DropTable.xml: " + failure.getMessage());
      assertNoResidue(db, "TableA", "manifest-missing-partial");
    }
  }

  private static void verifyEmptyManifestRejected(Path workspace) throws Exception {
    String cleanHash = sha256Hex(DROP_TABLE_CLEAN);

    // 1. 空内容磁盘 sdb-manifest.sha256 拒绝导入且零写入
    Path blankManifestDir = Files.createDirectory(workspace.resolve("manifest-blank-file"));
    Files.writeString(
        blankManifestDir.resolve("DropTable.xml"), DROP_TABLE_CLEAN, StandardCharsets.UTF_8);
    Files.writeString(
        blankManifestDir.resolve("sdb-manifest.sha256"),
        "# only comments\n   \n",
        StandardCharsets.UTF_8);
    try (var db = new Database(workspace.resolve("manifest-blank-file.db").toString())) {
      expectThrows(
          IllegalStateException.class, () -> new SdbImporter(db).importAll(blankManifestDir));
      assertNoResidue(db, "DropTable", "manifest-blank-file");
    }

    // 2. 显式传入空清单 Map.of() 必须立即拒绝，不得回退至无校验或磁盘清单
    Path explicitEmptyDir = Files.createDirectory(workspace.resolve("explicit-empty-map"));
    Files.writeString(
        explicitEmptyDir.resolve("DropTable.xml"), DROP_TABLE_CLEAN, StandardCharsets.UTF_8);
    Files.writeString(
        explicitEmptyDir.resolve("sdb-manifest.sha256"),
        cleanHash + "  DropTable.xml\n",
        StandardCharsets.UTF_8);
    try (var db = new Database(workspace.resolve("explicit-empty-map.db").toString())) {
      expectThrows(
          IllegalArgumentException.class,
          () -> new SdbImporter(db).importAll(explicitEmptyDir, Map.of()));
      assertNoResidue(db, "DropTable", "explicit-empty-map");
    }
  }

  private static void verifyManifestPrecheckBlocksPartialWrites(Path workspace) throws Exception {
    String tableAXml = "<root><item type=\"Apple::Sdb::TableA\"><Id value=\"A1\"/></item></root>";
    String tableZClean = "<root><item type=\"Apple::Sdb::TableZ\"><Id value=\"Z1\"/></item></root>";
    String tableZTampered =
        "<root><item type=\"Apple::Sdb::TableZ\"><Id value=\"Z999\"/></item></root>";
    String hashA = sha256Hex(tableAXml);
    String hashZ = sha256Hex(tableZClean);

    // 1. 合法 A.xml + 清单外 Z.xml：预检失败，A.xml 零落库
    Path unlistedDir = Files.createDirectory(workspace.resolve("precheck-unlisted"));
    Files.writeString(unlistedDir.resolve("A.xml"), tableAXml, StandardCharsets.UTF_8);
    Files.writeString(unlistedDir.resolve("Z.xml"), tableZClean, StandardCharsets.UTF_8);
    Files.writeString(
        unlistedDir.resolve("sdb-manifest.sha256"),
        hashA + "  A.xml\n",
        StandardCharsets.UTF_8);
    try (var db = new Database(workspace.resolve("precheck-unlisted.db").toString())) {
      IllegalStateException failure =
          expectThrows(IllegalStateException.class, () -> new SdbImporter(db).importAll(unlistedDir));
      require(
          failure.getMessage() != null && failure.getMessage().contains("Z.xml"),
          "unlisted error should mention Z.xml: " + failure.getMessage());
      assertNoResidue(db, "TableA", "precheck-unlisted-A");
      assertNoResidue(db, "TableZ", "precheck-unlisted-Z");
    }

    // 2. 合法 A.xml + 被篡改 Z.xml：预检失败，A.xml 零落库
    Path tamperedDir = Files.createDirectory(workspace.resolve("precheck-tampered"));
    Files.writeString(tamperedDir.resolve("A.xml"), tableAXml, StandardCharsets.UTF_8);
    Files.writeString(tamperedDir.resolve("Z.xml"), tableZTampered, StandardCharsets.UTF_8);
    Files.writeString(
        tamperedDir.resolve("sdb-manifest.sha256"),
        hashA + "  A.xml\n" + hashZ + "  Z.xml\n",
        StandardCharsets.UTF_8);
    try (var db = new Database(workspace.resolve("precheck-tampered.db").toString())) {
      IllegalStateException failure =
          expectThrows(IllegalStateException.class, () -> new SdbImporter(db).importAll(tamperedDir));
      require(
          failure.getMessage() != null && failure.getMessage().contains("Z.xml"),
          "tampered error should mention Z.xml: " + failure.getMessage());
      assertNoResidue(db, "TableA", "precheck-tampered-A");
      assertNoResidue(db, "TableZ", "precheck-tampered-Z");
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
