/* 【模块职责】验证 SDB 导入拦截保留表名与非 ASCII 标识符注入，并验证预编译语句有界淘汰无泄露。
 * 【上游入口与下游输出】独立 main 入口调用 SdbImporter.importAll，校验元数据表结构零变更与连接归零。
 * 【线程模型与不变量】独占临时目录与独立 SQLite 数据库；每个恶意导入必须整体回滚且租约归零。
 * 【安全修改指南（供人类与轻量 AI 阅读）】直接运行本类 main 入口即可复测保留表隔离、大小写绕过与缓存上限。
 */

package org.jfzr.zenith;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.sdb.SdbImporter;

public final class L048SdbReservedTableIsolationTest {
  private static final List<String> RESERVED_TYPES =
      List.of(
          "Evil::sdb_source_import_state",
          "Evil::sdb_loader_metadata",
          "Evil::sdb_source_field_map",
          "Evil::sdb_field_type_override",
          "Evil::sdb_type_map",
          "Evil::locale_text",
          "Evil::character_status_def",
          "Evil::sqlite_pwn",
          "Evil::sqlite_master",
          "Evil::SDB_Source_Import_State",
          "Evil::SQLITE_master",
          "Evil::LOCALE_TEXT",
          "Evil::Character_Status_Def",
          "Evil::sdb\u200b_pwn",
          "Evil::p12_content_shop_item",
          "Evil::P12_Content_Shop_Item",
          "Evil::character_inventory",
          "Evil::account",
          "Evil::Account",
          "Evil::l025_chaos_tower_rank",
          "Evil::v_shop");

  private L048SdbReservedTableIsolationTest() {}

  private static void expect(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void expectZeroLeases(Database db, String phase) {
    int[] counts = db.openLeaseCounts();
    for (int handles : counts) {
      expect(handles == 0, "borrowed handles after " + phase + ": " + Arrays.toString(counts));
    }
  }

  private static List<String> tableColumns(Database db, String table) throws SQLException {
    var cols = new ArrayList<String>();
    try (var conn = db.open();
        var stmt = conn.createStatement();
        var rs = stmt.executeQuery("PRAGMA table_info(\"" + table + "\")")) {
      while (rs.next()) {
        cols.add(rs.getString("name"));
      }
    }
    return cols;
  }

  private static boolean tableExists(Database db, String table) throws SQLException {
    try (var conn = db.open();
        var ps =
            conn.prepareStatement(
                "SELECT count(*) FROM sqlite_schema WHERE type='table' AND lower(name)=lower(?)")) {
      ps.setString(1, table);
      try (var rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) > 0;
      }
    }
  }

  private static int countRows(Database db, String table) throws SQLException {
    try (var conn = db.open();
        var stmt = conn.createStatement();
        var rs = stmt.executeQuery("SELECT count(*) FROM \"" + table + "\"")) {
      expect(rs.next(), "missing count row for " + table);
      return rs.getInt(1);
    }
  }

  private static void verifyReservedTablesRejected(Path workspace) throws Exception {
    int caseIndex = 0;
    for (String evilType : RESERVED_TYPES) {
      caseIndex++;
      Path srcDir = Files.createDirectory(workspace.resolve("evil-" + caseIndex));
      String xml =
          "<root><item type=\""
              + evilType
              + "\"><InjectedCol value=\"pwn\"/><Id value=\"1\"/></item></root>";
      Files.writeString(srcDir.resolve("evil.xml"), xml);
      Path dbPath = workspace.resolve("evil-" + caseIndex + ".db");
      try (var db = new Database(dbPath.toString())) {
        verifySingleReservedRejection(db, srcDir, evilType);
      }
    }
  }

  private static void verifySingleReservedRejection(Database db, Path srcDir, String evilType)
      throws SQLException {
    var importer = new SdbImporter(db);
    IllegalStateException caught = null;
    try {
      importer.importAll(srcDir);
    } catch (IllegalStateException expected) {
      caught = expected;
    }
    expect(caught != null, "expected importAll to reject reserved type: " + evilType);
    expect(
        caught.getCause() instanceof IllegalArgumentException,
        "expected IllegalArgumentException cause for " + evilType + ", got " + caught.getCause());
    expect(importer.tables().isEmpty(), "reserved type leaked into importer.tables(): " + evilType);
    expect(
        !tableExists(db, "sdb_source_import_state")
            || tableColumns(db, "sdb_source_import_state").equals(List.of("source_file", "sha256")),
        "sdb_source_import_state schema mutated by " + evilType);
    expect(
        !tableExists(db, "sdb_loader_metadata")
            || tableColumns(db, "sdb_loader_metadata")
                .equals(List.of("table_name", "sdb_file", "evidence_tier", "provenance", "note")),
        "sdb_loader_metadata schema mutated by " + evilType);
    expect(!tableExists(db, "locale_text"), "locale_text should not be created by " + evilType);
    expect(
        !tableExists(db, "character_status_def"),
        "character_status_def should not be created by " + evilType);
    expect(!tableExists(db, "sqlite_pwn"), "sqlite_pwn should not be created by " + evilType);
    expect(
        !tableExists(db, "p12_content_shop_item"),
        "p12_content_shop_item should not be created by " + evilType);
    expect(
        !tableExists(db, "character_inventory"),
        "character_inventory should not be created by " + evilType);
    expect(!tableExists(db, "account"), "account should not be created by " + evilType);
    expect(
        !tableExists(db, "l025_chaos_tower_rank"),
        "l025_chaos_tower_rank should not be created by " + evilType);
    expect(!tableExists(db, "v_shop"), "v_shop should not be created by " + evilType);
    expectZeroLeases(db, "reserved rejection " + evilType);
  }

  private static void verifyExistingMetadataTableUnchanged(Path workspace) throws Exception {
    Path srcDir = Files.createDirectory(workspace.resolve("meta-intact-src"));
    Files.writeString(
        srcDir.resolve("01-valid.xml"),
        "<root><item type=\"Apple::Sdb::ItemInfo\"><Id value=\"item_1\"/></item></root>");
    Files.writeString(
        srcDir.resolve("02-evil.xml"),
        "<root><item type=\"Evil::sdb_source_import_state\">"
            + "<InjectedEvil value=\"x\"/></item></root>");
    Path dbPath = workspace.resolve("meta-intact.db");
    try (var db = new Database(dbPath.toString())) {
      var importer = new SdbImporter(db);
      IllegalStateException caught = null;
      try {
        importer.importAll(srcDir);
      } catch (IllegalStateException expected) {
        caught = expected;
      }
      expect(caught != null && caught.getCause() instanceof IllegalArgumentException,
          "expected IllegalArgumentException cause on 02-evil.xml");
      expect(importer.tables().equals(Set.of("ItemInfo")),
          "expected only ItemInfo in committed tables, got " + importer.tables());
      expect(countRows(db, "ItemInfo") == 1, "first valid file should stay committed");
      expect(countRows(db, "sdb_source_import_state") == 1,
          "only first valid file should be stamped in sdb_source_import_state");
      expect(
          tableColumns(db, "sdb_source_import_state").equals(List.of("source_file", "sha256")),
          "sdb_source_import_state schema must remain untouched");
      expect(
          tableColumns(db, "sdb_loader_metadata")
              .equals(List.of("table_name", "sdb_file", "evidence_tier", "provenance", "note")),
          "sdb_loader_metadata schema must remain untouched");
      expectZeroLeases(db, "multi-file rollback");
    }
  }

  private static void verifyAsciiSanitizationAndNormalTables(Path workspace) throws Exception {
    Path srcDir = Files.createDirectory(workspace.resolve("normal-ascii-src"));
    String xml =
        "<root>"
            + "<item type=\"Apple::Sdb::ItemInfo\"><Id value=\"I1\"/><\u4e2d\u6587Field value=\"zh\"/></item>"
            + "<item type=\"Apple::Sdb::Npc\"><Id value=\"N1\"/></item>"
            + "<item type=\"Apple::Sdb::ShopInfo\"><Id value=\"S1\"/></item>"
            + "<item type=\"Apple::Sdb::SellItem\"><Id value=\"L1\"/></item>"
            + "<item type=\"Apple::Sdb::Skill\"><Id value=\"K1\"/></item>"
            + "</root>";
    Files.writeString(srcDir.resolve("normal.xml"), xml);
    Path dbPath = workspace.resolve("normal-ascii.db");
    try (var db = new Database(dbPath.toString())) {
      var importer = new SdbImporter(db);
      importer.importAll(srcDir);
      expect(
          importer.tables().equals(Set.of("ItemInfo", "Npc", "ShopInfo", "SellItem", "Skill")),
          "normal static tables did not import cleanly: " + importer.tables());
      List<String> itemCols = tableColumns(db, "ItemInfo");
      for (String col : itemCols) {
        expect(isPureAsciiIdent(col), "non-ASCII column leaked into DDL: " + col);
      }
      expect(itemCols.contains("__Field"), "expected Unicode field sanitized to __Field: " + itemCols);
      expectZeroLeases(db, "normal ASCII import");
    }
  }

  private static boolean isPureAsciiIdent(String name) {
    if (name == null || name.isEmpty()) {
      return false;
    }
    for (int i = 0; i < name.length(); i++) {
      char ch = name.charAt(i);
      boolean ok =
          (ch >= 'a' && ch <= 'z')
              || (ch >= 'A' && ch <= 'Z')
              || (ch >= '0' && ch <= '9')
              || ch == '_';
      if (!ok) {
        return false;
      }
    }
    return true;
  }

  private static void verifyBoundedStatementCacheImport(Path workspace) throws Exception {
    Path srcDir = Files.createDirectory(workspace.resolve("hetero-shapes-src"));
    int shapeCount = 200;
    int rehitCount = 20;
    StringBuilder xml = new StringBuilder("<root>");
    for (int i = 0; i < shapeCount; i++) {
      xml.append("<item type=\"Trial::HeteroCatalog\">")
          .append("<Id value=\"row_")
          .append(i)
          .append("\"/><Col_")
          .append(i)
          .append(" value=\"val_")
          .append(i)
          .append("\"/></item>");
    }
    for (int i = 0; i < rehitCount; i++) {
      xml.append("<item type=\"Trial::HeteroCatalog\">")
          .append("<Id value=\"rehit_")
          .append(i)
          .append("\"/><Col_")
          .append(i)
          .append(" value=\"val2_")
          .append(i)
          .append("\"/></item>");
    }
    xml.append("</root>");
    Files.writeString(srcDir.resolve("hetero.xml"), xml.toString());
    Path dbPath = workspace.resolve("hetero-shapes.db");
    int expectedRows = shapeCount + rehitCount;
    try (var db = new Database(dbPath.toString())) {
      var results = new SdbImporter(db).importAll(srcDir);
      expect(results.size() == 1, "expected 1 table result, got " + results.size());
      expect(countRows(db, "HeteroCatalog") == expectedRows,
          "expected " + expectedRows + " rows in HeteroCatalog");
      expect(countRows(db, "sdb_source_import_state") == 1,
          "expected 1 import stamp row after bounded cache import");
      expectZeroLeases(db, "bounded statement cache import");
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
            ? Files.createTempDirectory(Path.of(args[0]), "l048-sdb-isolation-")
            : Files.createTempDirectory("l048-sdb-isolation-");
    try {
      verifyReservedTablesRejected(workspace);
      verifyExistingMetadataTableUnchanged(workspace);
      verifyAsciiSanitizationAndNormalTables(workspace);
      verifyBoundedStatementCacheImport(workspace);
      System.out.println(
          "L048_SDB_RESERVED_TABLE_ISOLATION OK: reserved="
              + RESERVED_TYPES.size()
              + ", rollback=clean, asciiIdent=enforced, heteroShapes=200");
    } finally {
      deleteTree(workspace);
    }
  }
}
