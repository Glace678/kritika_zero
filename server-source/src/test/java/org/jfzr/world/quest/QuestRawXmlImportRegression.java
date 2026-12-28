/* 【模块职责】对静态文本普查中的十二份异常原文件逐份调用真实 SdbImporter，区分字节解析预警和入库故障。
 * 【上游入口与下游输出】zenith_quest_xml_import.py 传入已核对的只读源和冻结服务；每份单独空库，复核导入标记。
 * 【线程模型与不变量】离线单线程；只链接摘要一致、不可写的原件，失败不能残留记录，每次试验后清除临时库和链接。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更候选范围前重跑全库文本核查；失败只记录解析器技术错误，不输出正文。
 */

package org.jfzr.world.quest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import javax.xml.stream.XMLStreamException;
import org.jfzr.data.Database;
import org.jfzr.data.sdb.SdbImporter;

public final class QuestRawXmlImportRegression {
  private static final Set<String> CASES = Set.of(
      "EmeGeneralInfo.xml", "GuidePopupInfo.xml", "ItemCollectionInfo_CN.xml", "ParallelMazeInfo.xml",
      "PartyMiniGameInfo.xml", "Title/TitleInfo_CN.xml", "TransformCollectionInfo.xml", "Item/EnchantInfo.xml",
      "ItemDisassemblyInfo_CN.xml", "EventInfo.xml", "PeriodEventInfo.xml", "ReturneeInfo.xml");

  private record Input(String relative, Path file, String digest) {}
  private record Counts(int tables, long rows, int stamps) {}
  private record Attempt(int line, int column, String technicalError, int reportedTables, long reportedRows) {
    boolean ok() {
      return technicalError.isEmpty();
    }
  }

  private QuestRawXmlImportRegression() {}

  public static void main(String[] args) throws Exception {
    if (args.length == 4 && args[0].equals("--title-fault")) {
      titleFault(Path.of(args[1]).toRealPath(), Path.of(args[2]), args[3]);
      return;
    }
    check(args.length == CASES.size() + 3, "Expected exactly twelve static XML sources");
    Path root = Path.of(args[0]).toRealPath();
    Path work = Path.of(args[1]).toRealPath();
    Path jar = Path.of(args[2]).toRealPath();
    check(!work.startsWith(root), "Choose separate scratch space");
    for (var type : List.of(Database.class, SdbImporter.class, SdbImporter.TableResult.class)) {
      Path loaded = Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI());
      check(loaded.toRealPath().equals(jar), "Unexpected business class origin");
    }
    var queue = new TreeMap<String, Input>();
    for (int i = 3; i < args.length; i++) {
      String[] pair = args[i].split("=", -1);
      check(pair.length == 2 && CASES.contains(pair[0]), "Unknown XML candidate");
      Path path = root.resolve(pair[0]);
      check(path.toRealPath().equals(path) && path.startsWith(root), "Indirect source");
      var input = new Input(pair[0], path, pair[1]);
      validate(input);
      check(queue.put(input.relative(), input) == null, "Repeated input");
    }
    check(queue.keySet().equals(CASES), "Missing source");
    for (var input : queue.values()) {
      isolated(input, work);
    }
    System.out.println("xmlCases=" + queue.size() + " transientDatabases=0 sourceWrites=0");
  }

  private static void validate(Input input) throws Exception {
    Path file = input.file();
    check(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS), "Need regular input");
    check(!Files.isWritable(file), "Need read-only source");
    check(file.toRealPath().equals(file), "Changing source path");
    var digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file));
    check(HexFormat.of().formatHex(digest).equals(input.digest()), "Unexpected input hash");
  }

  private static void isolated(Input input, Path work) throws Exception {
    Path scratch = Files.createTempDirectory(work, "xml-private-");
    Path mirror = scratch.resolve("source");
    Path link = mirror.resolve(input.relative());
    Path db = scratch.resolve("cold.db");
    try {
      validate(input);
      Files.createDirectories(link.getParent());
      check(link.getParent().toRealPath().startsWith(scratch), "Unexpected mirror parent");
      Files.createSymbolicLink(link, input.file());
      check(Files.isSymbolicLink(link) && link.toRealPath().equals(input.file()), "Link mismatch");
      compare(db, mirror, input);
      check(link.toRealPath().equals(input.file()), "Changing mirror");
      validate(input);
    } finally {
      if (Files.isSymbolicLink(link)) {
        Files.delete(link);
      }
      if (!link.getParent().equals(mirror)) {
        Files.deleteIfExists(link.getParent());
      }
      Files.deleteIfExists(mirror);
      for (String suffix : List.of("", "-wal", "-shm", "-journal")) {
        Files.deleteIfExists(scratch.resolve("cold.db" + suffix));
      }
      Files.deleteIfExists(scratch);
    }
  }

  private static void compare(Path file, Path mirror, Input input) throws Exception {
    Attempt first;
    Counts counts;
    check(!Files.exists(file), "Expected empty database");
    try (var database = new Database(file.toString())) {
      first = invoke(database, mirror, input.relative());
      counts = verify(database, input, first.ok());
      check(first.reportedRows() == counts.rows(), "Row count mismatch");
      check(first.reportedTables() == counts.tables(), "Table count mismatch");
    }
    validate(input);
    try (var database = new Database(file.toString())) {
      check(counts.equals(verify(database, input, first.ok())), "Reopen changed persisted state");
      Attempt again = invoke(database, mirror, input.relative());
      check(again.reportedRows() == 0 && again.reportedTables() == 0, "Repeated import added rows");
      check(again.ok() == first.ok() && (first.ok() || first.equals(again)), "Inconsistent parser error");
      check(counts.equals(verify(database, input, again.ok())), "Unexpected second import result");
    }
    String error = first.ok() ? "none" : first.technicalError();
    System.out.printf("xmlInput=%s ok=%s line=%d column=%d tables=%d rows=%d stamps=%d "
        + "secondRows=0 reopened=true errorHex=%s%n",
        input.relative(), first.ok(), first.line(), first.column(), counts.tables(), counts.rows(),
        counts.stamps(), error);
  }

  private static Attempt invoke(Database database, Path directory, String name) {
    try {
      var result = new SdbImporter(database).importAll(directory);
      long rows = result.stream().mapToLong(SdbImporter.TableResult::rows).sum();
      return new Attempt(0, 0, "", result.size(), rows);
    } catch (IllegalStateException failure) {
      if (failure.getCause() instanceof XMLStreamException parser) {
        check(failure.getMessage().replace('\\', '/').equals("SDB import stopped at " + name), "Wrong source");
        String text = parser.getMessage();
        check(text.length() < 1024 && StandardCharsets.US_ASCII.newEncoder().canEncode(text), "Review error");
        var location = parser.getLocation();
        int line = location == null ? -1 : location.getLineNumber();
        int column = location == null ? -1 : location.getColumnNumber();
        String encoded = HexFormat.of().formatHex(text.getBytes(StandardCharsets.UTF_8));
        return new Attempt(line, column, encoded, 0, 0);
      }
      throw failure;
    }
  }

  private static Counts verify(Database database, Input input, boolean ok) throws Exception {
    try (var db = database.open()) {
      var tables = new HashSet<String>();
      String sql = "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'";
      try (var statement = db.createStatement(); var rows = statement.executeQuery(sql)) {
        while (rows.next()) {
          tables.add(rows.getString(1));
        }
      }
      if (!ok) {
        check(tables.isEmpty(), "Failed import left persistent metadata or rows");
        return new Counts(0, 0, 0);
      }
      check(tables.remove("sdb_source_import_state"), "Missing source stamp table");
      check(tables.remove("sdb_source_field_map"), "Missing field map");
      String stamps = "SELECT * FROM sdb_source_import_state";
      try (var query = db.createStatement(); var rows = query.executeQuery(stamps)) {
        check(rows.next() && input.relative().equals(rows.getString(1)), "Wrong stamp name");
        check(input.digest().equals(rows.getString(2)) && !rows.next(), "Missing or duplicate input digest");
      }
      long total = 0;
      for (String table : tables) {
        total += tableRows(db, table, input.relative());
      }
      return new Counts(tables.size(), total, 1);
    }
  }

  private static long tableRows(Connection db, String name, String source) throws Exception {
    String table = "\"" + name.replace("\"", "\"\"") + "\"";
    String sql = "SELECT COUNT(*),COUNT(CASE WHEN src_file=? THEN 1 END) FROM " + table;
    try (var query = db.prepareStatement(sql)) {
      query.setString(1, source);
      try (var rows = query.executeQuery()) {
        check(rows.next() && rows.getLong(1) == rows.getLong(2), "Wrong source rows");
        return rows.getLong(1);
      }
    }
  }

  private static void titleFault(Path resource, Path scratch, String fault) throws Exception {
    check(!Files.exists(scratch) && !scratch.toAbsolutePath().startsWith(resource),
        "fresh separate title fixture");
    Files.createDirectories(scratch);
    var expected = titleIds(resource);
    check(expected.size() > 1, "original title definitions unavailable");
    var ids = expected.iterator();
    String local = ids.next(), rejected = ids.next();
    try (var db = new Database(scratch.resolve("owned-title.sqlite").toString());
        var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE gameplay_import_state(source TEXT PRIMARY KEY,stamp TEXT)");
      sql.execute("CREATE TABLE quest_title_definition(title_id TEXT PRIMARY KEY,definition_xml TEXT,source TEXT)");
      try (var insert = connection.prepareStatement("INSERT INTO quest_title_definition VALUES(?,'administrator','local')")) {
        insert.setString(1, local);
        insert.executeUpdate();
      }
      String trigger = switch (fault) {
        case "title-ignore" -> "INSERT ON quest_title_definition WHEN NEW.title_id='"
            + rejected.replace("'", "''") + "'";
        case "marker-ignore" -> "INSERT ON gameplay_import_state WHEN NEW.source='quest-title-v1'";
        default -> throw new IllegalArgumentException(fault);
      };
      sql.execute("CREATE TRIGGER ignored_title BEFORE " + trigger + " BEGIN SELECT RAISE(IGNORE); END");
      try {
        org.jfzr.data.QuestAuxiliaryMigration.apply(db, resource.toString());
        throw new AssertionError("false successful title catalog " + fault + " rows=" + titleCount(sql));
      } catch (IllegalStateException expectedFailure) {
        check(expectedFailure.getCause() instanceof java.sql.SQLException, expectedFailure.toString());
      }
      check(titleCount(sql) == 1 && rowCount(sql, "SELECT count(*) FROM gameplay_import_state") == 0,
          "title migration partial commit");
      sql.execute("DROP TRIGGER ignored_title");
      org.jfzr.data.QuestAuxiliaryMigration.apply(db, resource.toString());
      org.jfzr.data.QuestAuxiliaryMigration.apply(db, resource.toString());
      check(titleCount(sql) == expected.size(), "missing original definitions after retry");
      check(rowCount(sql, "SELECT count(*) FROM gameplay_import_state WHERE source='quest-title-v1'") == 1,
          "title marker should survive replay once");
      check(rowCount(sql, "SELECT count(*) FROM quest_title_definition WHERE definition_xml='administrator'") == 1,
          "local title override changed");
      System.out.println("PASS actual title catalog " + expected.size()
          + " rows with write rollback, exact retry and replay");
    }
  }

  private static java.util.Set<String> titleIds(Path resource) throws Exception {
    byte[] data = Files.readAllBytes(resource.resolve("Common/Database/Title/TitleInfo_CN.xml"));
    boolean wide = data.length > 1 && (data[0] & 255) == 255 && (data[1] & 255) == 254;
    String text = new String(data, wide ? StandardCharsets.UTF_16LE : StandardCharsets.UTF_8);
    if (text.startsWith("\ufeff")) {
      text = text.substring(1);
    }
    var nodes = org.jfzr.data.dao.QuestRulesDao.documentText(text).getElementsByTagName("item");
    var ids = new java.util.LinkedHashSet<String>();
    for (int index = 0; index < nodes.getLength(); index++) {
      var item = (org.w3c.dom.Element) nodes.item(index);
      if (item.getAttribute("type").equals("Apple::Sdb::TitleInfo")) {
        ids.add(org.jfzr.data.dao.QuestRulesDao.read(item).value("Id"));
      }
    }
    return ids;
  }

  private static long titleCount(java.sql.Statement sql) throws Exception {
    return rowCount(sql, "SELECT count(*) FROM quest_title_definition");
  }

  private static long rowCount(java.sql.Statement sql, String query) throws Exception {
    try (var row = sql.executeQuery(query)) {
      if (!row.next()) {
        throw new AssertionError("missing fixture row");
      }
      return row.getLong(1);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
