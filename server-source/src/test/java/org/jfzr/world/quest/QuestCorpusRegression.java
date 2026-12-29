/* 【模块职责】逐条核对启用树与静态种子，复验旧标记迁移、回滚、服务索引和只读诊断。
 * 【上游入口与下游输出】接受资源根、只读静态种子、隔离目录；只在新建临时库构造合成角色与规则。
 * 【线程模型与不变量】单 JVM 顺序执行；绝不复用玩家库，不提交任务或触发奖励，退出清除临时库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】从仓库根运行 python tools/zenith_quest_verify.py --help 查看复验参数。
 */

package org.jfzr.world.quest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.jfzr.data.Database;
import org.jfzr.data.GuideQuestRulesMigration;
import org.jfzr.data.QuestRulesMigration;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.QuestRuntimeDao;
import org.jfzr.world.quest.UniversalQuestUniverse.Prerequisites;

public final class QuestCorpusRegression {
  private static final String COUNT = "SELECT COUNT(*) FROM quest_rule_definition";
  private static final String MARKS = "SELECT COUNT(*) FROM gameplay_import_state WHERE source=";
  private static final String VERSION = "'quest-enabled-catalog-v2'";
  private static final String BROKEN = "TitleC_1_9_Quest";
  private static final String COLLECTION = "Ep01Stage03_009";
  private static final String COLLECTION_ITEM_ID = "Ep01Stage03_009_QuestItem_001";

  private QuestCorpusRegression() {}

  public static void main(String[] args) throws Exception {
    if (args.length == 2 && args[0].equals("--fingerprint")) {
      fingerprint(Path.of(args[1]));
      return;
    }
    if (args.length == 5 && args[0].equals("--catalog-receipt-fault")) {
      catalogReceiptFault(Path.of(args[1]).toRealPath(), Path.of(args[2]).toRealPath(),
          Path.of(args[3]).toRealPath(), args[4]);
      return;
    }
    if (args.length == 5 && args[0].equals("--defaults-fault")) {
      defaultsFault(Path.of(args[1]).toRealPath(), Path.of(args[2]).toRealPath(),
          Path.of(args[3]).toRealPath(), args[4]);
      return;
    }
    if (args.length != 4) {
      throw new IllegalArgumentException("Expected Resource root, static-only seed, scratch directory and Sdb");
    }
    Path root = Path.of(args[0]).toRealPath();
    Path seed = Path.of(args[1]).toRealPath();
    Path scratch = Path.of(args[2]).toRealPath();
    if (!seed.getFileName().toString().equals("static-only.db")) {
      throw new IllegalArgumentException("Only the static-only seed is accepted");
    }
    testGraph();
    var catalog = QuestXmlCorpus.read(root.resolve("Common/Database"));
    checkCatalog(catalog);
    Path file = Files.createTempFile(scratch, "quest-isolated-", ".db");
    String url = "jdbc:sqlite:" + seed.toUri().toASCIIString() + "?mode=ro&immutable=1";
    try (var reference = DriverManager.getConnection(url); var isolated = new Database(file.toString())) {
      checkAgainst(reference, catalog, "staticOnly");
      verifyDifficulty(reference, catalog);
      QuestPromotionCoverage.verify(reference, catalog, Path.of(args[3]));
      createFixture(isolated, reference);
      migration(isolated, root, catalog);
      runtime(isolated, catalog);
      diagnosis(isolated, file);
      QuestDoctorSnapshots.verify(isolated, file, catalog);
      QuestReferenceRegression.verify(isolated, root, Path.of(args[3]), scratch);
      System.out.println("questRegression=passed syntheticOnly=true distinctFromGameplay=true");
    } finally {
      Files.deleteIfExists(file);
      Files.deleteIfExists(Path.of(file + "-wal"));
      Files.deleteIfExists(Path.of(file + "-shm"));
    }
  }

  private static void fingerprint(Path root) throws Exception {
    var bean = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
    if (!bean.isThreadAllocatedMemoryEnabled()) {
      bean.setThreadAllocatedMemoryEnabled(true);
    }
    String expected = QuestXmlCorpus.fingerprint(root);
    long id = Thread.currentThread().threadId();
    for (int round = 0; round < 5; round++) {
      long startBytes = bean.getThreadAllocatedBytes(id);
      long start = System.nanoTime();
      String hash = QuestXmlCorpus.fingerprint(root);
      long elapsed = System.nanoTime() - start;
      long bytes = bean.getThreadAllocatedBytes(id) - startBytes;
      require(expected.equals(hash), "unchanged original authored tree");
      System.out.println("FINGERPRINT " + hash + " " + elapsed + " " + bytes);
    }
  }

  private static void catalogReceiptFault(Path root, Path seed, Path scratch, String fault)
      throws Exception {
    require(seed.getFileName().toString().equals("static-only.db"), "static projection only");
    Path file = scratch.resolve("quest-catalog-receipt.db");
    require(Files.notExists(file), "fresh isolated fixture");
    String url = "jdbc:sqlite:" + seed.toUri().toASCIIString() + "?mode=ro&immutable=1";
    try (var reference = DriverManager.getConnection(url);
        var db = new Database(file.toString())) {
      createFixture(db, reference);
      QuestRulesMigration.apply(db, root.toString());
      try (var connection = db.open();
          var sql = connection.createStatement()) {
        sql.execute("DELETE FROM quest_rule_definition WHERE quest_id='" + BROKEN + "'");
        sql.execute("DELETE FROM gameplay_import_state WHERE source=" + VERSION);
        sql.execute("INSERT INTO quest_rule_definition VALUES('local-catalog-override','MAIN',1,"
            + "'<item/>','manual')");
        sql.execute("CREATE TRIGGER fixture_catalog " + catalogFault(fault));
        expectCatalogWriteFailure(db, root, fault);
        require(number(connection, "SELECT COUNT(*) FROM quest_rule_definition WHERE quest_id='"
            + BROKEN + "'") == 0, "rewritten definition escaped rollback");
        require(number(connection, MARKS + VERSION) == 0, "bad marker escaped rollback");
        sql.execute("DROP TRIGGER fixture_catalog");
        QuestRulesMigration.apply(db, root.toString());
        QuestRulesMigration.apply(db, root.toString());
        verifyCatalogRepair(connection, root);
      }
    }
  }

  private static String catalogFault(String fault) {
    return switch (fault) {
      case "definition-rewritten" -> "AFTER INSERT ON quest_rule_definition WHEN NEW.quest_id='"
          + BROKEN + "' BEGIN UPDATE quest_rule_definition SET definition_xml='<item/>' "
          + "WHERE quest_id=NEW.quest_id; END";
      case "source-rewritten" -> "AFTER INSERT ON quest_rule_definition WHEN NEW.quest_id='"
          + BROKEN + "' BEGIN UPDATE quest_rule_definition SET source='wrong' "
          + "WHERE quest_id=NEW.quest_id; END";
      case "marker-rewritten" -> "AFTER INSERT ON gameplay_import_state WHEN NEW.source="
          + VERSION + " BEGIN UPDATE gameplay_import_state SET stamp='bad' WHERE source=NEW.source; END";
      default -> throw new IllegalArgumentException(fault);
    };
  }

  private static void expectCatalogWriteFailure(Database db, Path root, String fault) {
    try {
      QuestRulesMigration.apply(db, root.toString());
      throw new AssertionError("Incomplete authored quest catalog reported success: " + fault);
    } catch (IllegalStateException failure) {
      require(failure.getCause() instanceof java.sql.SQLException, "wrong primary catalog failure");
    }
  }

  private static void verifyCatalogRepair(Connection connection, Path root) throws Exception {
    var catalog = QuestXmlCorpus.read(root.resolve("Common/Database"));
    var original = catalog.enabled().get(BROKEN);
    require(original != null && number(connection, COUNT) == 2068, "repair did not restore one rule");
    require(number(connection, "SELECT COUNT(*) FROM quest_rule_definition WHERE "
        + "quest_id='local-catalog-override' AND source='manual'") == 1, "local rule overwritten");
    try (var query = connection.prepareStatement(
        "SELECT category,level,definition_xml,source FROM quest_rule_definition WHERE quest_id=?")) {
      query.setString(1, BROKEN);
      try (var row = query.executeQuery()) {
        require(row.next() && original.rule().category().equals(row.getString(1))
            && original.rule().level() == row.getInt(2) && original.xml().equals(row.getString(3))
            && original.source().equals(row.getString(4)), "exact authored definition not restored");
      }
    }
    require(number(connection, MARKS + VERSION) == 1, "missing final catalog marker");
    System.out.println("PASS authored quest catalog exact rollback and retry");
  }

  private static void defaultsFault(Path root, Path seed, Path scratch, String mode) throws Exception {
    require(seed.getFileName().toString().equals("static-only.db"), "static projection only");
    require(!scratch.startsWith(root), "separate scratch");
    Path file = scratch.resolve("quest-default-fixture.db");
    require(Files.notExists(file), "fresh isolated fixture");
    String url = "jdbc:sqlite:" + seed.toUri().toASCIIString() + "?mode=ro&immutable=1";
    try (var reference = DriverManager.getConnection(url);
        var database = new Database(file.toString())) {
      createFixture(database, reference);
      try (var connection = database.open();
          var sql = connection.createStatement()) {
        prepareDefaultsFault(sql, mode);
        if (mode.equals("warm-partial")) {
          QuestRulesMigration.apply(database, root.toString());
          sql.execute("DELETE FROM quest_reward_by_level WHERE level=75");
          sql.execute("DELETE FROM gameplay_setting WHERE key='quest.max_accepted'");
          QuestRulesMigration.apply(database, root.toString());
          assertDefaults(connection, 150);
          System.out.println("PASS repaired marked ordinary quest defaults");
          return;
        }
        verifyDefaultsRollback(database, connection, root, mode);
        sql.execute("DROP TRIGGER ignore_default");
        QuestRulesMigration.apply(database, root.toString());
        assertDefaults(connection, 150);
        sql.execute("""
            CREATE TRIGGER forbid_curve_rewrite BEFORE INSERT ON quest_reward_by_level
            BEGIN SELECT RAISE(ABORT,'ordinary warm curve rewritten'); END
            """);
        QuestRulesMigration.apply(database, root.toString());
        assertDefaults(connection, 150);
        System.out.println("PASS complete ordinary quest defaults rollback and retry " + mode);
      }
    }
  }

  private static void prepareDefaultsFault(java.sql.Statement sql, String mode) throws Exception {
    sql.execute("""
        CREATE TABLE quest_reward_by_level(level INTEGER PRIMARY KEY,exp INTEGER NOT NULL,
          gold INTEGER NOT NULL,source TEXT NOT NULL)
        """);
    sql.execute("INSERT INTO quest_reward_by_level VALUES(1,777,888,'administrator')");
    switch (mode) {
      case "curve-ignore" -> sql.execute("""
          CREATE TRIGGER ignore_default BEFORE INSERT ON quest_reward_by_level
          WHEN NEW.level=75 BEGIN SELECT RAISE(IGNORE); END
          """);
      case "limit-ignore" -> sql.execute("""
          CREATE TRIGGER ignore_default BEFORE INSERT ON gameplay_setting
          WHEN NEW.key='quest.max_accepted' BEGIN SELECT RAISE(IGNORE); END
          """);
      case "batch-gap-ignore" -> sql.execute("""
          CREATE TRIGGER ignore_default BEFORE INSERT ON gameplay_setting
          WHEN NEW.key='quest.batch_main_level_gap' BEGIN SELECT RAISE(IGNORE); END
          """);
      case "warm-partial" -> { }
      default -> throw new IllegalArgumentException("Unknown defaults case: " + mode);
    }
  }

  private static void verifyDefaultsRollback(Database database, Connection connection, Path root, String mode)
      throws Exception {
    try {
      QuestRulesMigration.apply(database, root.toString());
      throw new AssertionError("false successful ordinary quest defaults " + mode);
    } catch (IllegalStateException expected) {
      require(expected.getCause() instanceof java.sql.SQLException, expected.toString());
    }
    require(number(connection, "SELECT COUNT(*) FROM quest_reward_by_level") == 1, "partial curve");
    require(number(connection, "SELECT COUNT(*) FROM gameplay_setting") == 0, "partial settings");
    require(number(connection, "SELECT COUNT(*) FROM gameplay_import_state") == 0, "premature receipts");
    require(number(connection, "SELECT COUNT(*) FROM sqlite_master WHERE name='quest_rule_definition'") == 0,
        "partial schema and rules");
    require(number(connection, "SELECT exp FROM quest_reward_by_level WHERE level=1") == 777,
        "administrator level changed during rollback");
  }

  private static void assertDefaults(Connection connection, int expected) throws Exception {
    require(number(connection, "SELECT COUNT(*) FROM quest_reward_by_level") == expected, "incomplete reward curve");
    require(number(connection, "SELECT exp FROM quest_reward_by_level WHERE level=1") == 777,
        "administrator level changed");
    require(number(connection, "SELECT COUNT(*) FROM gameplay_setting WHERE key='quest.max_accepted'") == 1,
        "missing quest limit");
    require(number(connection, "SELECT COUNT(*) FROM gameplay_setting WHERE key='quest.batch_main_level_gap'") == 1,
        "missing batch default");
    require(number(connection, "SELECT COUNT(*) FROM gameplay_import_state") == 2, "incomplete receipts");
  }

  private static void verifyDifficulty(Connection reference, QuestXmlCorpus.Snapshot catalog) throws Exception {
    var wires = new java.util.TreeSet<Integer>();
    var byName = new java.util.TreeMap<String, Integer>();
    String query = "SELECT name,wire_value FROM stage_difficulty_enum";
    try (var statement = reference.createStatement(); var rows = statement.executeQuery(query)) {
      while (rows.next()) {
        String key = rows.getString(1);
        if (!key.endsWith("_END") && !"UNDEFINED".equals(key)) {
          byName.put(key, rows.getInt(2));
          wires.add(rows.getInt(2));
        }
      }
    }
    var histogram = new java.util.TreeMap<String, Integer>();
    int below = 0;
    for (var row : catalog.enabled().values()) {
      String id = row.rule().id();
      String name = row.rule().complete().value("MinimumDifficulty");
      histogram.merge(name.isBlank() ? "UNSPECIFIED" : name, 1, Integer::sum);
      if (name.isBlank()) {
        for (int wire : List.of(wires.first(), byName.get("NORMAL"), wires.last())) {
          require(QuestRuntimeDao.allowsDifficulty(reference, id, wire), "Unexpected minimum " + id);
        }
        continue;
      }
      int wire = byName.get(name);
      int previous = wires.lower(wire);
      int next = wires.higher(wire);
      require(!QuestRuntimeDao.allowsDifficulty(reference, id, previous), "Too low " + id);
      require(QuestRuntimeDao.allowsDifficulty(reference, id, wire), "Exact minimum " + id);
      require(QuestRuntimeDao.allowsDifficulty(reference, id, next), "Above minimum " + id);
      below++;
    }
    require(below == 1961 && histogram.get("UNSPECIFIED") == 106, "Difficulty coverage");
    System.out.printf("daoDifficultyChecks=%d rejectedBelow=%d byMinimum=%s%n",
        catalog.enabled().size() * 3, below, histogram);
  }

  private static void checkCatalog(QuestXmlCorpus.Snapshot catalog) {
    long bytes = catalog.sources().stream().mapToLong(QuestXmlCorpus.Source::bytes).sum();
    var inactive = new TreeSet<>(catalog.questIds());
    inactive.removeAll(catalog.enabled().keySet());
    var mislabelledItems = new TreeSet<>(catalog.rawIds());
    mislabelledItems.removeAll(catalog.questIds());
    require(catalog.sources().size() == 22 && catalog.rawIds().size() == 2107, "XML inventory");
    require(catalog.questIds().size() == 2070 && catalog.enabled().size() == 2067, "enabled rules");
    require(mislabelledItems.size() == 37 && catalog.itemIds().containsAll(mislabelledItems), "item IDs");
    require(inactive.equals(Set.of("Bg01_St01_001", "Quest_Guide_18", "Quest_Guide_19")), "inactive");
    require(catalog.duplicateIds().size() == 12 && catalog.conflictingIds().size() == 2, "duplicates");
    System.out.printf("files=%d bytes=%d raw=%d uniqueQuest=%d enabled=%d items=%d oldItemTypes=%d%n",
        catalog.sources().size(), bytes, catalog.rawIds().size(), catalog.questIds().size(),
        catalog.enabled().size(), catalog.itemIds().size(), mislabelledItems.size());
    System.out.printf("disabled=%s duplicates=%d divergent=%s%n",
        inactive, catalog.duplicateIds().size(), catalog.conflictingIds());
    for (var source : catalog.sources()) {
      System.out.printf("source=%s enabled=%b container=%s bytes=%d rows=%d sha256=%s%n",
          source.path(), source.enabled(), source.container(), source.bytes(), source.rows(), source.sha256());
    }
  }

  private static void checkAgainst(Connection connection, QuestXmlCorpus.Snapshot catalog, String mode)
      throws Exception {
    String sql = "SELECT quest_id,category,level,source,definition_xml FROM quest_rule_definition";
    var ids = new TreeSet<String>();
    try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
      while (rows.next()) {
        String id = rows.getString(1);
        var original = catalog.enabled().get(id);
        require(ids.add(id) && original != null, mode + " unidentified " + id);
        require(original.rule().category().equals(rows.getString(2)), mode + " category " + id);
        require(original.rule().level() == rows.getInt(3), mode + " level " + id);
        require(original.source().equals(rows.getString(4)), mode + " source " + id);
        require(original.rule().root().equals(QuestRulesDao.parse(rows.getString(5))), mode + " tree " + id);
      }
    }
    require(ids.equals(catalog.enabled().keySet()), "different rule sets");
    System.out.printf("matched=%s ids=%d staticSourceCategoryLevelAndParsedTree=true%n", mode, ids.size());
  }

  private static void createFixture(Database database, Connection seed) throws Exception {
    try (var connection = database.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE gameplay_import_state(source TEXT PRIMARY KEY,stamp TEXT)");
      sql.execute("CREATE TABLE gameplay_setting(key TEXT PRIMARY KEY,value TEXT,source TEXT)");
      sql.execute("CREATE TABLE Quest(row_id INTEGER PRIMARY KEY,Id TEXT,Category TEXT,Level TEXT,src_file TEXT)");
      sql.execute("CREATE TABLE ClassInfo(ClassType INTEGER,Id TEXT,EquipCategories TEXT)");
      sql.execute("INSERT INTO ClassInfo VALUES(1,'WARRIOR','')");
      sql.execute("CREATE TABLE game_character(id INT,account_id INT,level INT,class_id INT,gold INT)");
      sql.execute("INSERT INTO game_character VALUES(81,31,1,1,0),(82,32,1,1,0)");
      sql.execute("CREATE TABLE character_quest(character_id INTEGER,quest_id TEXT,state TEXT)");
      sql.execute("CREATE TABLE character_quest_history(character_id INTEGER,quest_id TEXT)");
      sql.execute("CREATE TABLE character_stage_license(character_id INTEGER,stage_id TEXT,difficulty TEXT)");
      sql.execute("""
          CREATE TABLE character_inventory(
            character_id INTEGER,item_id TEXT,stack_count INTEGER,equipped INTEGER,slot_index INTEGER)
          """);
      copyStaticKeys(seed, connection);
    }
  }

  private static void copyStaticKeys(Connection seed, Connection destination) throws Exception {
    String query = "SELECT row_id,Id,Category,Level,src_file FROM Quest ORDER BY row_id";
    try (var statement = seed.createStatement();
        var rows = statement.executeQuery(query);
        var insert = destination.prepareStatement("INSERT INTO Quest VALUES(?,?,?,?,?)")) {
      destination.setAutoCommit(false);
      while (rows.next()) {
        for (int column = 1; column <= 5; column++) {
          insert.setObject(column, rows.getObject(column));
        }
        insert.addBatch();
      }
      insert.executeBatch();
      destination.commit();
    }
  }

  private static void migration(Database database, Path root, QuestXmlCorpus.Snapshot catalog) throws Exception {
    QuestRulesMigration.apply(database, root.toString());
    GuideQuestRulesMigration.apply(database, root.toString());
    try (var connection = database.open(); var sql = connection.createStatement()) {
      checkAgainst(connection, catalog, "cold");
      require(number(connection, "SELECT COUNT(*) FROM quest_reward_by_level") == 150, "curve");
      require(number(connection, MARKS + "'quest-runtime-v1'") == 1, "v1");
      require(number(connection, MARKS + VERSION) == 1, "v2");
      sql.execute("DELETE FROM gameplay_import_state WHERE source=" + VERSION);
      sql.execute("DELETE FROM quest_rule_definition WHERE rowid NOT IN "
          + "(SELECT rowid FROM quest_rule_definition ORDER BY rowid LIMIT 232)");
      sql.execute("CREATE TABLE kept AS SELECT rowid AS original_id,* FROM quest_rule_definition");
      require(number(connection, COUNT) == 232, "fixture size");
      sql.execute("""
          CREATE TRIGGER stop_late BEFORE INSERT ON quest_rule_definition
          WHEN (SELECT COUNT(*) FROM quest_rule_definition)>=1900
          BEGIN SELECT RAISE(ABORT,'injected late failure'); END
          """);
      boolean failed = false;
      try {
        QuestRulesMigration.apply(database, root.toString());
      } catch (IllegalStateException failure) {
        failed = failure.getCause().getMessage().contains("injected late failure");
      }
      require(failed && number(connection, COUNT) == 232, "late failure did not roll back");
      require(number(connection, MARKS + VERSION) == 0, "premature marker");
      sql.execute("DROP TRIGGER stop_late");
      QuestRulesMigration.apply(database, root.toString());
      checkAgainst(connection, catalog, "legacyPartial");
      require(number(connection, """
          SELECT COUNT(*) FROM kept k JOIN quest_rule_definition d
          ON k.quest_id=d.quest_id AND k.original_id=d.rowid AND k.definition_xml=d.definition_xml
          """) == 232, "retained rows modified");
      repeatMigration(database, connection, root);
    }
  }

  private static void repeatMigration(Database database, Connection connection, Path root) throws Exception {
    try (var sql = connection.createStatement()) {
      sql.execute("""
          CREATE TRIGGER no_reinsert BEFORE INSERT ON quest_rule_definition
          BEGIN SELECT RAISE(ABORT,'unexpected reinsert'); END
          """);
      QuestRulesMigration.apply(database, root.toString());
      QuestRulesMigration.apply(database, root.resolve("no-resources").toString());
      require(number(connection, COUNT) == 2067, "idempotence");
      sql.execute("DROP TRIGGER no_reinsert");
      sql.execute("DELETE FROM quest_rule_definition WHERE quest_id='" + BROKEN + "'");
      sql.execute("""
          INSERT INTO quest_rule_definition VALUES(
            'preserved-custom','MAIN',1,'<item/>','custom-excluded-from-test')
          """);
      require(number(connection, COUNT) == 2067, "equal-count test not prepared");
      QuestRulesMigration.apply(database, root.toString());
      require(number(connection, COUNT) == 2068, "equal-count replacement hid missing definition");
      require(sql.executeUpdate("DELETE FROM quest_rule_definition WHERE quest_id='preserved-custom'") == 1,
          "custom entry not retained");
      sourceCompatibility(database, connection, root);
      System.out.println("syntheticPartial=232 retained=232 added=1835 rollbackAt=1900"
          + " v2MissingRuleRecovered=true repeatedNoReinsert=true seededNoXmlPreserved=true");
    }
  }

  private static void sourceCompatibility(Database database, Connection connection, Path root) throws Exception {
    try (var sql = connection.createStatement()) {
      sql.execute("DELETE FROM quest_rule_definition WHERE quest_id='" + BROKEN + "'");
      sql.execute("CREATE TABLE original_source AS SELECT * FROM Quest WHERE Id='" + BROKEN + "'");
      sql.execute("DELETE FROM Quest WHERE Id='" + BROKEN + "'");
      QuestRulesMigration.apply(database, root.toString());
      require(number(connection, COUNT) == 2066 && number(connection, MARKS + VERSION) == 0,
          "legacy source mismatch falsely promoted");
      sql.execute("DELETE FROM gameplay_import_state WHERE source='quest-runtime-v1'");
      boolean refused = false;
      try {
        QuestRulesMigration.apply(database, root.toString());
      } catch (IllegalStateException failure) {
        refused = failure.getCause().getMessage().contains("Missing static source rows");
      }
      require(refused && number(connection, COUNT) == 2066, "cold missing source incorrectly accepted");
      sql.execute("INSERT INTO Quest SELECT * FROM original_source");
      QuestRulesMigration.apply(database, root.toString());
      require(number(connection, COUNT) == 2067 && number(connection, MARKS + VERSION) == 1, "recovery");
      System.out.println("legacyUnverifiedSourceDeferred=true coldSourceMismatchRejected=true"
          + " restoredSourceReconciled=true equalSizeKeyMismatchRecovered=true customPreserved=true");
    }
  }

  private static void runtime(Database database, QuestXmlCorpus.Snapshot catalog) throws Exception {
    var service = new QuestRuntimeDao(database, true);
    require(service.hasStageIndex(), "service index");
    require(service.registerStageAvailable(81, List.of(BROKEN), false) == 0, "unverified predecessor");
    try (var connection = database.open()) {
      var graph = UniversalQuestUniverse.read(connection);
      var expected = UniversalQuestUniverse.from(catalog);
      require(graph.nodes().equals(expected.nodes()), "database vs file graph");
      var analysis = graph.analysis();
      require(analysis.reached().size() == 2065, "closure");
      require(analysis.blocked().equals(Set.of(BROKEN, "Rg08Village01_001")), "blocked");
      require(analysis.missing().equals(Set.of(
          "Ep02Stage01_001_SIDECHARACTER5_Uh", "Rg05_Raid05_001", "RgEx_St03_001")), "missing");
      require(analysis.reached().contains("Ep02Stage01_003_MONK_Uh"), "OR should be reachable");
      System.out.printf("andOrClosure=%d blocked=%s missing=%s mixedGraphAndCycle=true%n",
          analysis.reached().size(), new TreeSet<>(analysis.blocked()), new TreeSet<>(analysis.missing()));
      require(number(connection, "SELECT COUNT(*) FROM character_quest") == 0, "unexpected grant");
      QuestDoctorRegression.verify(graph);
    }
  }

  private static void diagnosis(Database database, Path file) throws Exception {
    try (var connection = database.open(); var sql = connection.createStatement()) {
      sql.execute("INSERT INTO character_quest VALUES(81,'" + COLLECTION + "','ACCEPTED')");
      sql.execute("INSERT INTO character_quest VALUES(81,'" + BROKEN + "','ACCEPTED')");
      sql.execute("INSERT INTO character_quest VALUES(81,'gone','GIVEN_UP'),(82,'foreign','ACCEPTED')");
      sql.execute("INSERT INTO character_inventory VALUES(82,'" + COLLECTION_ITEM_ID + "',5,0,0)");
      sql.execute("INSERT INTO character_inventory VALUES(81,'" + COLLECTION_ITEM_ID + "',5,1,0)");
      sql.execute("INSERT INTO character_inventory VALUES(81,'" + COLLECTION_ITEM_ID + "',5,0,-1)");
      long before = number(connection, "PRAGMA data_version");
      var report = QuestDeadlockDoctor.inspect(file, 31, 81);
      require(report.inProgress() == 2 && report.history() == 0, "owner scope");
      require(report.findings().stream().anyMatch(finding -> finding.requirement().equals(COLLECTION_ITEM_ID)
          && finding.shortage() == 1), "ownership, slot and equipment filter");
      boolean rejected = false;
      try {
        QuestDeadlockDoctor.inspect(file, 32, 81);
      } catch (IllegalArgumentException expected) {
        rejected = expected.getMessage().contains("ownership");
      }
      require(rejected, "foreign owner accepted");
      QuestDeadlockDoctor.main(new String[] {file.toString(), "31", "81"});
      require(before == number(connection, "PRAGMA data_version"), "unexpected doctor write");
      require(number(connection, "SELECT COUNT(*) FROM character_quest_reward_event") == 0, "rewards");
      require(number(connection, "SELECT COUNT(*) FROM character_stage_license") == 0, "licenses");
      require(number(connection, "SELECT COUNT(*) FROM character_quest_history") == 0, "history");
      System.out.println("doctorCli=true ownerRejected=true changedDatabase=false rewards=0 licenses=0 history=0");
    }
  }

  private static void testGraph() {
    var seed = new Prerequisites(Set.of(), Set.of());
    var mixed = new Prerequisites(Set.of("root"), Set.of("alternative", "missing"));
    var result = UniversalQuestUniverse.analyze(Map.of(
        "root", seed, "alternative", seed, "mixed", mixed,
        "cycle1", new Prerequisites(Set.of("cycle2"), Set.of()),
        "cycle2", new Prerequisites(Set.of("cycle1"), Set.of()),
        "blocked", new Prerequisites(Set.of("cycle1"), Set.of("root"))));
    require(result.reached().equals(Set.of("root", "alternative", "mixed")), "synthetic closure");
    require(result.missing().equals(Set.of("missing")), "dangling reference");
    require(!mixed.satisfiedBy(Set.of("root")) && !mixed.satisfiedBy(Set.of("alternative")), "mixed");
  }

  private static long number(Connection connection, String sql) throws Exception {
    try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
      require(rows.next(), "missing scalar");
      return rows.getLong(1);
    }
  }

  static void require(boolean value, String reason) {
    if (!value) {
      throw new AssertionError(reason);
    }
  }
}
