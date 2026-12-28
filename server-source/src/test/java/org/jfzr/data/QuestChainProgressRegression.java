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
