/* 【模块职责】真实 CN 任务在链杀副本结算前后的隔离持久化回归。
 * 【上游入口与下游输出】只读 Resource/Common/Database；只写新临时测试库。
 * 【线程模型与不变量】单线程独立 JVM；仅验证生产 DAO 与计数器，不启动服务器、不授奖。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不得读取玩家库或把历史种子当实战证据。
 */

package org.jfzr.data;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import org.jfzr.balance.RunMetrics;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.QuestRuntimeDao;
import org.jfzr.world.quest.QuestXmlCorpus;

public final class QuestChainProgressRegression {
  private static final String ID = "Ep03Stage01_002_Uh";
  private static final String STAGE = "Ep03Stage01";
  private static final String BEFORE = "Ep02Stage06_007_Uh";
  private static final int OWNER = 1;

  public static void main(String[] args) throws Exception {
    if (args.length == 4 && args[2].startsWith("guide-")) {
      guideImportFault(Path.of(args[0]), Path.of(args[1]), args[2], Path.of(args[3]));
      return;
    }
    if (args.length == 4 && args[2].startsWith("quest-marker-")) {
      questMarkerFault(Path.of(args[0]), Path.of(args[1]), args[2], Path.of(args[3]));
      return;
    }
    runChain(args);
  }

  private static void runChain(String[] args) throws Exception {
    if (args.length != 2 && args.length != 3) {
      throw new IllegalArgumentException("Expected Database root and separate test work directory");
    }
    Path resource = Path.of(args[0]).toRealPath();
    Path work = Path.of(args[1]).toRealPath();
    if (work.startsWith(resource.getParent().getParent())) {
      throw new IllegalArgumentException("Work cannot be inside original Resource");
    }
    Path path = Files.createTempDirectory(work, "chain-trial-").resolve("test-only.db");
    System.out.println("pid=" + ProcessHandle.current().pid());
    try (var db = new Database(path.toString())) {
      prepare(db, resource);
      var dao = new QuestRuntimeDao(db);
      if (args.length == 3 && args[2].equals("ignored-initial-counter")) {
        checkInitialCounterFault(db, dao);
        return;
      }
      var result = dao.accept(OWNER, ID);
      System.out.println("accept=" + result);
      expect(db, "ACCEPTED");
      if (args.length == 3) {
        checkStageFault(db, dao, args[2]);
        return;
      }
      removeOnlyTrialChainCounter(db);
      dao.refresh(OWNER);
      expect(db, "ACCEPTED");
      dao.stageEvent(OWNER, "Ep03Stage02", 1, true, "other-stage", metrics(4, 10).questEvidence());
      expect(db, "ACCEPTED");
      dao.stageEvent(OWNER, STAGE, 1, true, "short", metrics(4, 9).questEvidence());
      expect(db, "ACCEPTED");
      dao.stageEvent(OWNER, STAGE, 1, true, "few", metrics(3, 10).questEvidence());
      expect(db, "ACCEPTED");
      dao.stageEvent(OWNER, STAGE, 1, true, "few", metrics(4, 10).questEvidence());
      expect(db, "ACCEPTED");
      dao.stageEvent(OWNER, STAGE, 1, true, "one-chain", metrics(1, 40).questEvidence());
      expect(db, "ACCEPTED");
      dao.stageEvent(OWNER, STAGE, 1, false, "entry", metrics(4, 10).questEvidence());
      expect(db, "ACCEPTED");
      dao.stageEvent(OWNER, STAGE, 1, true, "empty", null);
      expect(db, "ACCEPTED");
      dao.stageEvent(OWNER, STAGE, 1, true, "proper", metrics(4, 10).questEvidence());
      expect(db, "COMPLETABLE");
    }
    try (var db = new Database(path.toString());
        var conn = db.open();
        var st = conn.createStatement()) {
      expect(db, "COMPLETABLE");
      try (var rows = st.executeQuery("SELECT COUNT(*) FROM character_quest_reward_event WHERE event='COMPLETE'")) {
        if (!rows.next() || rows.getInt(1) != 0) {
          throw new AssertionError("Unrequested award");
        }
      }
    }
    System.out.println("chain states and reopen passed");
  }

  private static void questMarkerFault(Path source, Path work, String mode, Path seed) throws Exception {
    source = source.toRealPath();
    work = work.toRealPath();
    if (work.startsWith(source.getParent().getParent())) {
      throw new IllegalArgumentException("Separate original source and isolated fixture");
    }
    String tag = switch (mode) {
      case "quest-marker-v1" -> "quest-runtime-v1";
      case "quest-marker-v2" -> "quest-enabled-catalog-v2";
      default -> throw new IllegalArgumentException("Unknown quest marker");
    };
    int expected = QuestXmlCorpus.read(source).enabled().size();
    Path file = Files.createTempDirectory(work, "quest-marker-private-").resolve("only.db");
    try (var db = new Database(file.toString());
        var connection = db.open();
        var sql = connection.createStatement()) {
      setupQuestFixture(connection, seed);
      sql.execute("CREATE TRIGGER ignore_marker BEFORE INSERT ON gameplay_import_state WHEN NEW.source='"
          + tag + "' BEGIN SELECT RAISE(IGNORE); END");
      boolean refused = false;
      try {
        QuestRulesMigration.apply(db, source.getParent().getParent().toString());
      } catch (IllegalStateException failure) {
        refused = failure.getCause() != null && failure.getCause().getMessage().contains("marker was not saved");
      }
      int total = guideCount(sql, "quest_rule_definition");
      int marks = guideCount(sql, "gameplay_import_state");
      System.out.printf("quest marker %s refused=%s rows=%d marker=%d%n", tag, refused, total, marks);
      if (!refused || total != 0 || marks != 0) {
        throw new AssertionError("Quest rules without complete import receipt were committed");
      }
      sql.execute("DROP TRIGGER ignore_marker");
      QuestRulesMigration.apply(db, source.getParent().getParent().toString());
      QuestRulesMigration.apply(db, source.getParent().getParent().toString());
      if (guideCount(sql, "quest_rule_definition") != expected || guideCount(sql, "gameplay_import_state") != 2
          || guideCount(sql, "quest_reward_by_level") == 0) {
        throw new AssertionError("Quest migration retry did not publish the whole original catalogue");
      }
    }
    System.out.printf("PASS real quest source receipt rollback and retry %d%n", expected);
  }

  private static void setupQuestFixture(java.sql.Connection db, Path seed) throws Exception {
    try (var setup = db.createStatement()) {
      setup.execute("CREATE TABLE Quest(Id TEXT,Category TEXT,Level TEXT,src_file TEXT)");
      setup.execute("CREATE TABLE gameplay_import_state(source TEXT PRIMARY KEY,stamp TEXT)");
      setup.execute("CREATE TABLE gameplay_setting(key TEXT PRIMARY KEY,value TEXT,source TEXT)");
      setup.execute("CREATE TABLE quest_rule_definition(quest_id TEXT PRIMARY KEY,category TEXT,level INTEGER,"
          + "definition_xml TEXT,source TEXT)");
    }
    String url = "jdbc:sqlite:" + seed.toRealPath().toUri().toASCIIString() + "?mode=ro&immutable=1";
    try (var reference = java.sql.DriverManager.getConnection(url);
        var query = reference.createStatement();
        var rows = query.executeQuery("SELECT Id,Category,Level,src_file FROM Quest ORDER BY row_id");
        var insert = db.prepareStatement("INSERT INTO Quest VALUES(?,?,?,?)")) {
      while (rows.next()) {
        for (int index = 1; index <= 4; index++) {
          insert.setString(index, rows.getString(index));
        }
        insert.addBatch();
      }
      insert.executeBatch();
    }
  }

  private static void guideImportFault(Path source, Path work, String mode, Path seed) throws Exception {
    source = source.toRealPath();
    work = work.toRealPath();
    if (work.startsWith(source.getParent().getParent())) {
      throw new IllegalArgumentException("Separate original source and isolated fixture");
    }
    var catalog = QuestXmlCorpus.read(source);
    var expected = catalog.enabled().values().stream().map(QuestXmlCorpus.Definition::rule)
        .filter(rule -> rule.category().equals("GUIDE")).map(QuestRulesDao.Rule::id).sorted().toList();
    if (expected.size() < 2) {
      throw new AssertionError("Original GUIDE definition sample changed");
    }
    Path file = Files.createTempDirectory(work, "guide-fault-private-").resolve("only.db");
    try (var db = new Database(file.toString());
        var connection = db.open();
        var sql = connection.createStatement()) {
      setupGuideFixture(connection, seed);
      try (var preserve = connection.prepareStatement("INSERT INTO quest_rule_definition VALUES(?,'GUIDE',1,'owned override','admin')")) {
        preserve.setString(1, expected.getFirst());
        preserve.executeUpdate();
      }
      String trigger = mode.equals("guide-marker") ? "BEFORE INSERT ON gameplay_import_state"
          : "BEFORE INSERT ON quest_rule_definition WHEN NEW.quest_id='" + expected.get(1) + "'";
      sql.execute("CREATE TRIGGER guide_fault " + trigger + " BEGIN SELECT RAISE(IGNORE); END");
      boolean refused = false;
      try {
        GuideQuestRulesMigration.apply(db, source.getParent().getParent().toString());
      } catch (IllegalStateException failure) {
        refused = failure.getCause() != null && failure.getCause().getMessage().contains("was not saved");
      }
      int total = guideCount(sql, "quest_rule_definition");
      int marks = guideCount(sql, "gameplay_import_state");
      System.out.printf("guide fault %s refused=%s rows=%d marker=%d%n", mode, refused, total, marks);
      if (!refused || total != 1 || marks != 0) {
        throw new AssertionError("Partial guide catalogue published");
      }
      sql.execute("DROP TRIGGER guide_fault");
      GuideQuestRulesMigration.apply(db, source.getParent().getParent().toString());
      GuideQuestRulesMigration.apply(db, source.getParent().getParent().toString());
      verifyGuideRows(sql, expected);
    }
    System.out.printf("PASS real source guide migration rollback, retry and administrator preservation %d%n",
        expected.size());
  }

  private static void setupGuideFixture(java.sql.Connection db, Path seed) throws Exception {
    try (var setup = db.createStatement()) {
      setup.execute("CREATE TABLE Quest(Id TEXT,src_file TEXT,Category TEXT)");
      setup.execute("CREATE TABLE gameplay_import_state(source TEXT PRIMARY KEY,stamp TEXT)");
      setup.execute("CREATE TABLE quest_rule_definition(quest_id TEXT PRIMARY KEY,category TEXT,level INTEGER,"
          + "definition_xml TEXT,source TEXT)");
    }
    String url = "jdbc:sqlite:" + seed.toRealPath().toUri().toASCIIString() + "?mode=ro&immutable=1";
    try (var reference = java.sql.DriverManager.getConnection(url);
        var query = reference.createStatement();
        var rows = query.executeQuery("SELECT Id,src_file,Category FROM Quest WHERE Category='GUIDE' ORDER BY row_id");
        var insert = db.prepareStatement("INSERT INTO Quest VALUES(?,?,?)")) {
      while (rows.next()) {
        for (int index = 1; index <= 3; index++) {
          insert.setString(index, rows.getString(index));
        }
        insert.addBatch();
      }
      insert.executeBatch();
    }
  }

  private static int guideCount(java.sql.Statement sql, String table) throws Exception {
    try (var rows = sql.executeQuery("SELECT COUNT(*) FROM " + table)) {
      if (!rows.next()) {
        throw new AssertionError("Missing fixture count");
      }
      return rows.getInt(1);
    }
  }

  private static void verifyGuideRows(java.sql.Statement sql, java.util.List<String> expected) throws Exception {
    var actual = new java.util.ArrayList<String>();
    try (var rows = sql.executeQuery("SELECT quest_id,definition_xml,source FROM quest_rule_definition ORDER BY quest_id")) {
      while (rows.next()) {
        String id = rows.getString(1);
        actual.add(id);
        if (id.equals(expected.getFirst())
            && (!"owned override".equals(rows.getString(2)) || !"admin".equals(rows.getString(3)))) {
          throw new AssertionError("Administrator rule overwritten");
        }
      }
    }
    if (!actual.equals(expected) || guideCount(sql, "gameplay_import_state") != 1) {
      throw new AssertionError("Wrong guide catalogue or receipt");
    }
  }

  private static void checkInitialCounterFault(Database db, QuestRuntimeDao dao) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      checkCount(sql, "SELECT COUNT(*) FROM character_quest WHERE character_id=1 AND quest_id='" + ID + "'", 0);
      sql.execute("CREATE TRIGGER initial_chain_fault BEFORE INSERT ON character_quest_counter "
          + "WHEN NEW.kind='CHAINS' BEGIN UPDATE game_character SET level=99 WHERE id=1; "
          + "SELECT RAISE(IGNORE); END");
    }
    try {
      dao.accept(OWNER, ID);
      throw new AssertionError("missing initial quest counter accepted");
    } catch (IllegalStateException failure) {
      if (failure.getCause() == null || !failure.getCause().getMessage().contains("counter was not persisted")) {
        throw new AssertionError("lost ignored counter failure", failure);
      }
    }
    try (var connection = db.open(); var sql = connection.createStatement()) {
      checkCount(sql, "SELECT level FROM game_character WHERE id=1", 17);
      checkCount(sql, "SELECT COUNT(*) FROM character_quest WHERE character_id=1 AND quest_id='" + ID + "'", 0);
      checkCount(sql, "SELECT COUNT(*) FROM character_quest_counter WHERE character_id=1", 0);
      sql.execute("DROP TRIGGER initial_chain_fault");
    }
    dao.accept(OWNER, ID);
    expect(db, "ACCEPTED");
    dao.accept(OWNER, ID);
    try (var connection = db.open(); var sql = connection.createStatement()) {
      checkCount(sql, "SELECT remaining_count FROM character_quest_counter "
          + "WHERE character_id=1 AND kind='CHAINS'", 1);
      checkCount(sql, "SELECT COUNT(*) FROM character_quest_counter "
          + "WHERE character_id=1 AND kind='CHAINS'", 1);
    }
    System.out.println("INITIAL_COUNTER_FAULT acceptance, level and counters rolled back; retry once");
  }

  private static void checkStageFault(Database db, QuestRuntimeDao dao, String mode) throws Exception {
    dao.stageEvent(OWNER, "Ep03Stage02", 1, true, "setup", metrics(1, 1).questEvidence());
    String trigger = switch (mode) {
      case "ignored" -> "CREATE TRIGGER stage_fault BEFORE INSERT ON p3_quest_stage_event "
          + "WHEN NEW.run_id='fault' BEGIN UPDATE character_quest_counter SET remaining_count=0 "
          + "WHERE character_id=1 AND kind='CHAINS'; SELECT RAISE(IGNORE); END";
      case "rolled-back" -> "CREATE TRIGGER stage_fault BEFORE UPDATE OF remaining_count "
          + "ON character_quest_counter WHEN OLD.kind='CHAINS' AND NEW.remaining_count=0 "
          + "BEGIN SELECT RAISE(ROLLBACK,'quest-stage-counter-fault'); END";
      default -> throw new IllegalArgumentException("Unknown isolated fault " + mode);
    };
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute(trigger);
    }
    String expected = mode.equals("ignored")
        ? "Quest stage receipt was not persisted" : "quest-stage-counter-fault";
    try {
      dao.stageEvent(OWNER, STAGE, 1, true, "fault", metrics(4, 10).questEvidence());
      throw new AssertionError("stage event failure ignored");
    } catch (IllegalStateException failure) {
      if (failure.getCause() == null || !failure.getCause().getMessage().contains(expected)) {
        throw new AssertionError("lost original stage failure", failure);
      }
    }
    expect(db, "ACCEPTED");
    checkStageReceipt(db, 0, 1);
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("DROP TRIGGER stage_fault");
    }
    dao.stageEvent(OWNER, STAGE, 1, true, "fault", metrics(4, 10).questEvidence());
    expect(db, "COMPLETABLE");
    dao.stageEvent(OWNER, STAGE, 1, true, "fault", metrics(4, 10).questEvidence());
    checkStageReceipt(db, 1, 0);
    System.out.println("STAGE_FAULT " + mode + " original cause, no partial receipt/counter, retry once");
  }

  private static void checkStageReceipt(Database db, int receipts, int remaining) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      checkCount(sql, "SELECT COUNT(*) FROM p3_quest_stage_event WHERE character_id=1 AND run_id='fault'",
          receipts);
      checkCount(sql, "SELECT remaining_count FROM character_quest_counter WHERE character_id=1 AND kind='CHAINS'",
          remaining);
    }
  }

  private static void checkCount(java.sql.Statement statement, String query, int expected) throws Exception {
    try (var rows = statement.executeQuery(query)) {
      if (!rows.next() || rows.getInt(1) != expected || rows.next()) {
        throw new AssertionError("stage receipt or chain counter was not atomic");
      }
    }
  }

  private static void removeOnlyTrialChainCounter(Database db) throws Exception {
    try (var connection = db.open(); var statement = connection.prepareStatement(
        "DELETE FROM character_quest_counter WHERE character_id=1 AND quest_id=? AND kind='CHAINS'")) {
      statement.setString(1, ID);
      statement.executeUpdate();
    }
  }

  private static void expect(Database db, String target) throws Exception {
    try (var conn = db.open(); var q = conn.prepareStatement(
        "SELECT state FROM character_quest WHERE character_id=1 AND quest_id=?")) {
      q.setString(1, ID);
      try (var rows = q.executeQuery()) {
        String state = rows.next() ? rows.getString(1) : "MISSING";
        if (!state.equals(target)) {
          throw new AssertionError("expected " + target + " got " + state);
        }
      }
    }
  }

  private static RunMetrics metrics(int groups, int size) {
    RunMetrics output = new RunMetrics();
    long now = 1_000_000_000L;
    for (int group = 0; group < groups; group++) {
      for (int index = 0; index < size; index++) {
        output.kill(now);
        now += 1_000_000_000L;
      }
      now += 3_000_000_000L;
    }
    return output;
  }

  private static void prepare(Database db, Path root) throws Exception {
    var catalog = QuestXmlCorpus.read(root);
    var quest = catalog.enabled().get(ID);
    if (!quest.source().equals("Quest/Quest_CN.xml")) {
      throw new AssertionError("Wrong enabled CN source");
    }
    var rule = quest.rule();
    var chains = rule.complete().child("StageConditions").children().getFirst();
    if (!STAGE.equals(chains.value("key"))
        || !java.util.Map.of("10", "4").equals(chains.child("value").child("Chains").pairs())) {
      throw new AssertionError("Authored Chain shape changed");
    }
    db.applySchema();
    try (var conn = db.open(); var st = conn.createStatement()) {
      for (String file : java.util.List.of("/gameplay_defaults.sql", "/quest_runtime_defaults.sql")) {
        try (var in = QuestChainProgressRegression.class.getResourceAsStream(file)) {
          String schema = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
          for (var stmt : Database.splitStatements(schema)) {
            st.execute(stmt);
          }
        }
      }
      var settings = QuestRulesDao.document(root.resolve("QuestSetting.xml")).getDocumentElement();
      var limit = QuestRulesDao.read(settings).child("QuestSettingInfo").value("MaximumNumberOfAcceptedQuests");
      try (var setting = conn.prepareStatement("INSERT INTO gameplay_setting VALUES('quest.max_accepted',?,?)")) {
        setting.setInt(1, Integer.parseInt(limit));
        setting.setString(2, "QuestSetting.xml");
        setting.executeUpdate();
      }
      st.execute("ALTER TABLE character_quest ADD COLUMN quest_type TEXT");
      st.execute("ALTER TABLE character_quest_history ADD COLUMN quest_type TEXT");
      st.execute("CREATE TABLE quest_category_zh(category TEXT PRIMARY KEY, zh TEXT NOT NULL)");
      st.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'official default')");
      st.execute("CREATE TABLE ClassInfo(Id TEXT,ClassType TEXT,EquipCategories TEXT)");
      projectClass(conn, root);
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'owned-only','fixture')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,level,class_id) VALUES(1,1,0,'OwnedChain',17,6)");
      try (PreparedStatement insert = conn.prepareStatement("INSERT INTO quest_rule_definition VALUES(?,?,?,?,?)")) {
        insert.setString(1, ID);
        insert.setString(2, rule.category());
        insert.setInt(3, rule.level());
        insert.setString(4, quest.xml());
        insert.setString(5, quest.source());
        insert.executeUpdate();
      }
      try (var start = conn.prepareStatement(
          "INSERT INTO character_quest_history(character_id,quest_id) VALUES(1,?)")) {
        start.setString(1, BEFORE);
        start.executeUpdate();
      }
    }
  }

  private static void projectClass(java.sql.Connection conn, Path root) throws Exception {
    var classDoc = QuestRulesDao.document(root.resolve("Class/Assassin.xml")).getDocumentElement();
    var definitions = QuestRulesDao.read(classDoc).child("Class").children();
    if (definitions.size() != 1) {
      throw new AssertionError("Ambiguous class projection");
    }
    var assassin = definitions.getFirst();
    if (!assassin.value("Id").equals("ASSASSIN") || assassin.number("ClassType", -1) != 6) {
      throw new AssertionError("Wrong source for legal quest class");
    }
    try (var insert = conn.prepareStatement("INSERT INTO ClassInfo VALUES(?,?,?)")) {
      insert.setString(1, assassin.value("Id"));
      insert.setString(2, assassin.value("ClassType"));
      insert.setString(3, String.join("|", assassin.child("EquipCategories").strings()));
      insert.executeUpdate();
    }
  }
}
