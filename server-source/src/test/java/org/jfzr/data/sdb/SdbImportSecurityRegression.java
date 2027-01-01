/* 【模块职责】验证 SdbImporter 拦截目录内符号链接逃逸并显式拒绝 DTD 与实体引用。
 * 【上游入口与下游输出】直接调用 SdbImporter.importAll，校验 SQLite 表行、来源摘要及连接归零。
 * 【线程模型与不变量】独占临时目录与独立 SQLite 数据库；符号链接用例需 POSIX 符号链接支持。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行本类 main 入口即可复测全部 5 项安全与正常导入场景。
 */

package org.jfzr.data.sdb;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import javax.xml.stream.XMLStreamException;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12ContentCatalogDao;

public final class SdbImportSecurityRegression {
  private static final String VALID_XML =
      "<root><item type=\"Trial::Sample\"><Id value=\"ok-1\"/></item></root>";
  private static final String EXTERNAL_XML =
      "<root><item type=\"Trial::Sample\"><Id value=\"escaped-secret\"/></item></root>";
  private static final String DOCTYPE_XML =
      "<!DOCTYPE root><root><item type=\"Trial::Sample\"><Id value=\"1\"/></item></root>";
  private static final String ENTITY_XML =
      "<root><item type=\"Trial::Sample\"><Id value=\"2\"/>&xxe;</item></root>";

  private SdbImportSecurityRegression() {}

  private static void expect(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void expectNoLeases(Database db) {
    for (int handles : db.openLeaseCounts()) {
      expect(handles == 0, "borrowed database handles after import: " + handles);
    }
  }

  private static boolean tableExists(Database db, String table) throws SQLException {
    try (var connection = db.open();
        var statement =
            connection.prepareStatement(
                "SELECT count(*) FROM sqlite_schema WHERE type='table' AND name=?")) {
      statement.setString(1, table);
      try (var rs = statement.executeQuery()) {
        expect(rs.next(), "missing sqlite_schema count row");
        return rs.getInt(1) > 0;
      }
    }
  }

  private static int countRows(Database db, String table) throws SQLException {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var rs = statement.executeQuery("SELECT count(*) FROM " + table)) {
      expect(rs.next(), "empty count for " + table);
      return rs.getInt(1);
    }
  }

  private static void createSymlinkOrFail(Path link, Path target) throws IOException {
    try {
      Files.createSymbolicLink(link, target);
    } catch (UnsupportedOperationException | SecurityException unsupported) {
      throw new IllegalStateException(
          "POSIX symbolic links are required to run SdbImportSecurityRegression", unsupported);
    }
  }

  private static void verifyNormalXmlImport(Path workspace) throws Exception {
    Path root = Files.createDirectory(workspace.resolve("normal-src"));
    Path nested = Files.createDirectory(root.resolve("nested"));
    Files.writeString(root.resolve("first.xml"), VALID_XML);
    Files.writeString(nested.resolve("second.xml"), VALID_XML.replace("ok-1", "ok-2"));
    try (var db = new Database(workspace.resolve("normal.db").toString())) {
      var results = new SdbImporter(db).importAll(root);
      expect(!results.isEmpty(), "normal import produced no table results");
      expect(countRows(db, "Sample") == 2, "normal import expected 2 Sample rows");
      expect(
          countRows(db, "sdb_source_import_state") == 2,
          "normal import expected 2 sdb_source_import_state rows");
      expectNoLeases(db);
    }
  }

  private static void verifyExternalFileSymlinkRejected(Path workspace) throws Exception {
    Path outside = Files.createDirectory(workspace.resolve("outside-file-dir"));
    Path secret = outside.resolve("secret.xml");
    Files.writeString(secret, EXTERNAL_XML);

    Path root = Files.createDirectory(workspace.resolve("symlink-file-src"));
    createSymlinkOrFail(root.resolve("escape.xml"), secret);

    try (var db = new Database(workspace.resolve("symlink-file.db").toString())) {
      try {
        new SdbImporter(db).importAll(root);
        throw new AssertionError("expected external file symlink to be rejected");
      } catch (IllegalArgumentException expected) {
        expect(expected.getMessage() != null, "missing rejection message");
      }
      expect(!tableExists(db, "Sample"), "external symlink XML was imported into Sample");
      expect(
          !tableExists(db, "sdb_source_import_state"),
          "external symlink wrote sdb_source_import_state");
      expectNoLeases(db);
    }
  }

  private static void verifyExternalDirSymlinkRejected(Path workspace) throws Exception {
    Path outside = Files.createDirectory(workspace.resolve("outside-subdir"));
    Files.writeString(outside.resolve("secret.xml"), EXTERNAL_XML);

    Path root = Files.createDirectory(workspace.resolve("symlink-dir-src"));
    createSymlinkOrFail(root.resolve("linked-dir"), outside);

    try (var db = new Database(workspace.resolve("symlink-dir.db").toString())) {
      try {
        new SdbImporter(db).importAll(root);
        throw new AssertionError("expected external directory symlink to be rejected");
      } catch (IllegalArgumentException expected) {
        expect(expected.getMessage() != null, "missing rejection message");
      }
      expect(!tableExists(db, "Sample"), "external directory symlink XML was imported");
      expect(
          !tableExists(db, "sdb_source_import_state"),
          "external directory symlink wrote sdb_source_import_state");
      expectNoLeases(db);
    }
  }

  private static void verifyDoctypeRejectedAndRolledBack(Path workspace) throws Exception {
    Path root = Files.createDirectory(workspace.resolve("doctype-src"));
    Files.writeString(root.resolve("doctype.xml"), DOCTYPE_XML);

    try (var db = new Database(workspace.resolve("doctype.db").toString())) {
      try {
        new SdbImporter(db).importAll(root);
        throw new AssertionError("expected DOCTYPE XML to be rejected");
      } catch (IllegalStateException expected) {
        expect(
            expected.getCause() instanceof XMLStreamException,
            "expected XMLStreamException cause for DOCTYPE, got " + expected.getCause());
      }
      expect(!tableExists(db, "Sample"), "DOCTYPE XML created Sample table");
      expect(
          !tableExists(db, "sdb_source_import_state")
              || countRows(db, "sdb_source_import_state") == 0,
          "DOCTYPE XML was not rolled back from sdb_source_import_state");
      expectNoLeases(db);
    }
  }

  private static void verifyEntityReferenceRejectedAndRolledBack(Path workspace) throws Exception {
    Path root = Files.createDirectory(workspace.resolve("entity-src"));
    Files.writeString(root.resolve("entity.xml"), ENTITY_XML);

    try (var db = new Database(workspace.resolve("entity.db").toString())) {
      try {
        new SdbImporter(db).importAll(root);
        throw new AssertionError("expected entity reference XML to be rejected");
      } catch (IllegalStateException expected) {
        expect(
            expected.getCause() instanceof XMLStreamException,
            "expected XMLStreamException cause for entity reference, got " + expected.getCause());
      }
      expect(!tableExists(db, "Sample"), "entity reference XML created Sample table");
      expect(
          !tableExists(db, "sdb_source_import_state")
              || countRows(db, "sdb_source_import_state") == 0,
          "entity reference XML was not rolled back from sdb_source_import_state");
      expectNoLeases(db);
    }
  }

  private static void verifyNoFollowDirectSymlinkReadRejected(Path workspace) throws Exception {
    Path outside = Files.createDirectory(workspace.resolve("outside-direct-read"));
    Path secret = outside.resolve("secret.xml");
    Files.writeString(secret, EXTERNAL_XML);
    Path link = workspace.resolve("direct-read-link.xml");
    createSymlinkOrFail(link, secret);
    try {
      SdbImporter.readRegularFileBytes(link);
      throw new AssertionError("expected NOFOLLOW_LINKS read to reject symbolic link");
    } catch (IOException expected) {
      expect(expected.getMessage() != null, "missing IOException message for NOFOLLOW_LINKS read");
    }
  }

  private static List<String> tableColumns(Database db, String table) throws SQLException {
    var columns = new ArrayList<String>();
    try (var connection = db.open();
        var statement = connection.createStatement();
        var rs = statement.executeQuery("PRAGMA table_info(\"" + table + "\")")) {
      while (rs.next()) {
        columns.add(rs.getString("name"));
      }
    }
    return columns;
  }

  private static boolean indexExists(Database db, String indexName) throws SQLException {
    try (var connection = db.open();
        var statement =
            connection.prepareStatement(
                "SELECT count(*) FROM sqlite_schema WHERE type='index' AND name=?")) {
      statement.setString(1, indexName);
      try (var rs = statement.executeQuery()) {
        expect(rs.next(), "missing sqlite_schema index count row");
        return rs.getInt(1) > 0;
      }
    }
  }

  private static void initFieldMapTable(Database db) throws SQLException {
    try (var connection = db.open();
        var statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE IF NOT EXISTS sdb_source_field_map ("
              + "table_name TEXT NOT NULL, raw_path TEXT NOT NULL, column_name TEXT NOT NULL, "
              + "PRIMARY KEY (table_name, raw_path))");
    }
  }

  static void verifyReservedRuntimeTablesAndP12Schema(Path workspace) throws Exception {
    List<String> rejectedNames =
        List.of(
            "p12_content_shop_item",
            "P12_Content_Shop_Item",
            "character_inventory",
            "account",
            "Account",
            "l025_chaos_tower_rank",
            "v_shop");
    try (var db = new Database(workspace.resolve("reserved-runtime.db").toString())) {
      initFieldMapTable(db);
      var rows = new SdbImportRows();
      var statements = new LinkedHashMap<String, PreparedStatement>();
      try (var connection = db.open()) {
        for (String name : rejectedNames) {
          assertValidateRejected(name);
          assertWriteRowRejected(connection, statements, rows, "Evil::" + name);
        }
      }
      expect(rows.tables().isEmpty(), "reserved runtime names leaked into SdbImportRows.tables()");
      expect(countRows(db, "sdb_source_field_map") == 0, "reserved names polluted field map");
      P12ContentCatalogDao.applyContentSchema(db);
      expect(
          tableExists(db, "p12_content_shop_item"),
          "p12_content_schema.sql did not create p12_content_shop_item");
      expect(
          indexExists(db, "idx_p12_content_shop_output_item"),
          "p12_content_schema.sql did not create idx_p12_content_shop_output_item");
      expectNoLeases(db);
    }
  }

  static void verifyExistingNonSdbTableShapeGuard(Path workspace) throws Exception {
    try (var db = new Database(workspace.resolve("non-sdb-guard.db").toString())) {
      initFieldMapTable(db);
      try (var connection = db.open();
          var statement = connection.createStatement()) {
        statement.execute("CREATE TABLE CustomRuntimeTable (id INTEGER PRIMARY KEY, val TEXT)");
      }
      var rows = new SdbImportRows();
      var statements = new LinkedHashMap<String, PreparedStatement>();
      try (var connection = db.open()) {
        assertWriteRowRejected(connection, statements, rows, "Custom::CustomRuntimeTable");
      }
      expect(rows.tables().isEmpty(), "non-SDB table leaked into SdbImportRows.tables()");
      expect(
          countRows(db, "sdb_source_field_map") == 0,
          "non-SDB table rejection polluted sdb_source_field_map");
      expect(
          tableColumns(db, "CustomRuntimeTable").equals(List.of("id", "val")),
          "CustomRuntimeTable schema mutated: " + tableColumns(db, "CustomRuntimeTable"));
      expectNoLeases(db);
    }
  }

  static void verifyLegalSdbTablesAndIncrementalAlter(Path workspace) throws Exception {
    List<String> legalTables =
        List.of("ItemInfo", "Quest", "Npc", "Skill", "Sector", "ShopInfo", "Alpha", "record");
    try (var db = new Database(workspace.resolve("legal-sdb-tables.db").toString())) {
      initFieldMapTable(db);
      try (var connection = db.open();
          var statement = connection.createStatement()) {
        statement.execute(
            "CREATE TABLE PreExistingSdb ("
                + "ROW_ID INTEGER PRIMARY KEY AUTOINCREMENT, SRC_FILE TEXT, "
                + "_parent_type TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT)");
      }
      var rows = new SdbImportRows();
      var statements = new LinkedHashMap<String, PreparedStatement>();
      try (var connection = db.open()) {
        for (String name : legalTables) {
          SdbImportRows.validateTargetTableName(name);
          var row = new SdbImportRows.Row("Apple::Sdb::" + name);
          row.put("Id", name + "_1");
          rows.writeRow(connection, statements, row, name + ".xml", "", 0L, 0);
        }
        var alterRow = new SdbImportRows.Row("Apple::Sdb::PreExistingSdb");
        alterRow.put("Id", "pre_1");
        alterRow.put("ExtraAttr", "added_ok");
        rows.writeRow(connection, statements, alterRow, "pre.xml", "", 0L, 0);
        for (PreparedStatement stmt : statements.values()) {
          stmt.close();
        }
      }
      for (String name : legalTables) {
        expect(countRows(db, name) == 1, "expected 1 row in legal SDB table " + name);
      }
      expect(
          tableColumns(db, "PreExistingSdb").contains("ExtraAttr"),
          "incremental ALTER TABLE ADD COLUMN missed ExtraAttr on PreExistingSdb");
      expect(countRows(db, "PreExistingSdb") == 1, "expected 1 row in PreExistingSdb");
      expectNoLeases(db);
    }
  }

  private static void assertValidateRejected(String tableName) {
    try {
      SdbImportRows.validateTargetTableName(tableName);
      throw new AssertionError("expected validateTargetTableName to reject: " + tableName);
    } catch (IllegalArgumentException expected) {
      expect(expected.getMessage() != null, "missing rejection message for " + tableName);
    }
  }

  private static void assertWriteRowRejected(
      java.sql.Connection connection,
      LinkedHashMap<String, PreparedStatement> statements,
      SdbImportRows rows,
      String rowType)
      throws SQLException {
    var row = new SdbImportRows.Row(rowType);
    row.put("Injected", "1");
    try {
      rows.writeRow(connection, statements, row, "evil.xml", "", 0L, 0);
      throw new AssertionError("expected writeRow to reject: " + rowType);
    } catch (IllegalArgumentException expected) {
      expect(expected.getMessage() != null, "missing writeRow rejection message for " + rowType);
    }
  }

  private static void deleteTree(Path root) throws IOException {
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path workspace =
        args.length == 1
            ? Files.createTempDirectory(Path.of(args[0]), "sdb-security-")
            : Files.createTempDirectory("sdb-security-");
    try {
      verifyNormalXmlImport(workspace);
      verifyExternalFileSymlinkRejected(workspace);
      verifyExternalDirSymlinkRejected(workspace);
      verifyNoFollowDirectSymlinkReadRejected(workspace);
      verifyDoctypeRejectedAndRolledBack(workspace);
      verifyEntityReferenceRejectedAndRolledBack(workspace);
      verifyReservedRuntimeTablesAndP12Schema(workspace);
      verifyExistingNonSdbTableShapeGuard(workspace);
      verifyLegalSdbTablesAndIncrementalAlter(workspace);
      System.out.println(
          "SDB_SECURITY_REGRESSION OK: normal=2, fileSymlink=rejected, dirSymlink=rejected,"
              + " noFollowRead=rejected, doctype=rejected, entityRef=rejected,"
              + " reservedRuntime=rejected, nonSdbShapeGuard=enforced, legalSdbTables=8");
    } finally {
      deleteTree(workspace);
    }
  }
}
