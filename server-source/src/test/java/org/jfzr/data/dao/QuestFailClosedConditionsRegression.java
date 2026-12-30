// 【模块职责】验证未实现的 NPC 类型与指定 NPC 受击条件在可用性索引与接取阶段 fail-closed 拦截。
// 【上游入口与下游输出】创建隔离 SQLite 合成库，直接调用 QuestRuntimeDao、QuestDao、QuestAvailabilityIndex 与 QuestNpcScope。
// 【线程模型与不变量】单线程隔离库运行，不接触真实存档；核对拒绝码、零脏写入及合法击杀/全图受击上限正常完成。
// 【安全修改指南（供人类与轻量 AI 阅读）】变动 QuestNpcScope 或 GotHitBySpecificNpcs 校验时重跑本回归。
package org.jfzr.data.dao;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.RunMetrics;
import org.jfzr.data.Database;
import org.jfzr.world.quest.QuestNpcScope;

public final class QuestFailClosedConditionsRegression {
  private static final long OWNER = 201L;
  private static final String STAGE = "Ep01Stage02";

  private QuestFailClosedConditionsRegression() {}

  public static void main(String[] args) throws Exception {
    Path file = args.length > 0
        ? Path.of(args[0]).toAbsolutePath()
        : Files.createTempDirectory("quest-fail-closed-").resolve("regression.db");
    if (Files.exists(file)) {
      throw new IllegalArgumentException("A fresh isolated db path is required: " + file);
    }
    try (var db = new Database(file.toString())) {
      seedSchema(db);
      verifyAvailabilityFiltersUnsupportedQuests(db);
      verifyUnsupportedNpcGradeRejected(db);
      verifyUnsupportedSpecificHitRejected(db);
      verifyValidIdKillQuestCompletes(db);
      verifyValidAllNpcHitCapQuestCompletes(db);
    }
    System.out.println("PASS QuestFailClosedConditionsRegression");
  }

  private static void seedSchema(Database db) throws Exception {
    db.applySchema();
    try (var conn = db.open(); var sql = conn.createStatement()) {
      for (String resource : List.of("/gameplay_defaults.sql", "/quest_runtime_defaults.sql",
          "/progression_defaults.sql")) {
        applyResourceSql(sql, resource);
      }
      sql.execute("ALTER TABLE character_quest ADD COLUMN quest_type TEXT");
      sql.execute("ALTER TABLE character_quest_history ADD COLUMN quest_type TEXT");
      sql.execute("ALTER TABLE character_exp_event ADD COLUMN base_amount INTEGER");
      sql.execute("ALTER TABLE character_exp_event ADD COLUMN multiplier INTEGER NOT NULL DEFAULT 1");
      sql.execute("CREATE TABLE ClassInfo(ClassType TEXT,Id TEXT,EquipCategories TEXT)");
      sql.execute("CREATE TABLE Quest(row_id INTEGER PRIMARY KEY,Id TEXT,AcceptNpc TEXT,"
          + "CompleteNpc TEXT,Category TEXT,StageIds TEXT,CompleteCondition_MinimumDifficulty TEXT,"
          + "AcceptCondition_Classes TEXT,src_file TEXT)");
      sql.execute("CREATE TABLE NpcCondition(row_id INTEGER PRIMARY KEY,_parent_table TEXT,"
          + "_parent_row_id TEXT,_ordinal TEXT,Type TEXT,Key TEXT,Value TEXT,ApprovedStages TEXT)");
      sql.execute("CREATE TABLE quest_category_zh(category TEXT PRIMARY KEY,zh TEXT)");
      sql.execute("CREATE TABLE skill_level_growth_rule(skill_id TEXT PRIMARY KEY,enabled INTEGER,source TEXT)");
      sql.execute("CREATE TABLE Skill(Id TEXT,OwnerClassType TEXT,UsableClassTypeList TEXT,SkillType TEXT,"
          + "SkillDetailInfo_SpToLearn TEXT,SkillDetailInfo_MinLevelToLearn INTEGER,"
          + "SkillDetailInfo_LearnInterval INTEGER,SkillDetailInfo_MaxLevel INTEGER,"
          + "SkillDetailInfo_AutoLearnSkillLevel INTEGER,SkillDetailInfo_LimitedLevel INTEGER)");
      sql.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,InventoryTab TEXT,"
          + "MaxStackCount INTEGER,MaxPossessionLimit INTEGER,Grade TEXT,"
          + "EquipInfo_MaxDurability REAL,EquipInfo_EquipCategory TEXT)");
      sql.execute("CREATE TABLE inventory_tab_map(code TEXT PRIMARY KEY,tab_value INTEGER,scope TEXT)");
      sql.execute("CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER,SlotSize INTEGER,"
          + "CashInventoryNumber INTEGER,src_file TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER)");
      sql.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
          + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,"
          + "item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,"
          + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,"
          + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,expire_time TEXT,"
          + "tab INTEGER NOT NULL DEFAULT 0)");
      sql.execute("INSERT OR IGNORE INTO character_exp_curve VALUES(20,1000,'test'),(21,2000,'test')");
      sql.execute("INSERT OR REPLACE INTO gameplay_setting VALUES('progression.max_level','75','test')");
      seedActorsAndRules(conn, sql);
    }
  }

  private static void applyResourceSql(Statement sql, String resource) throws Exception {
    try (var in = QuestFailClosedConditionsRegression.class.getResourceAsStream(resource)) {
      String schema = new String(in.readAllBytes(), StandardCharsets.UTF_8)
          .replaceAll("(?m)^\\s*--.*$", "");
      for (String statement : schema.split(";")) {
        String trimmed = statement.trim();
        if (!trimmed.isEmpty()) {
          sql.execute(trimmed);
        }
      }
    }
  }

  private static void seedActorsAndRules(Connection conn, Statement sql) throws Exception {
    sql.execute("INSERT INTO ClassInfo VALUES('1','WARRIOR','SWORD')");
    sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'test-login','fixture')");
    sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,gold)"
        + " VALUES(201,1,0,'Hero',20,1,0)");
    sql.execute("INSERT INTO character_progression(character_id,skill_points) VALUES(201,0)");
    sql.execute("INSERT INTO quest_category_zh VALUES('MAIN','主线'),('SIDE','支线')");
    sql.execute("INSERT OR REPLACE INTO gameplay_setting VALUES('quest.max_accepted','20','test'),"
        + "('quest.batch_main_level_gap','1','test')");
    sql.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test')");
    sql.execute("INSERT OR REPLACE INTO quest_reward_by_level VALUES(10,0,0,'test')");
    sql.execute("INSERT INTO inventory_tab_map VALUES('MATERIAL_TAB',2,'ROLE')");
    sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,4,0,'GeneralInfo_CN.xml')");

    insertRule(conn, 1, "Q_NPC_GRADE", "SIDE", npcQuestXml("GRADE", "BOSS", 1, STAGE));
    insertRule(conn, 2, "Q_HIT_SPECIFIC", "SIDE", hitQuestXml(STAGE, "ID", "M_BOSS_1", 1));
    insertRule(conn, 3, "Q_HIT_NONE_KEY", "SIDE", hitQuestXml(STAGE, "NONE", "M_BOSS_1", 1));
    insertRule(conn, 4, "Q_NPC_ID_OK", "SIDE", npcQuestXml("ID", "M_SLIME_1", 2, STAGE));
    insertRule(conn, 5, "Q_HIT_ALL_OK", "SIDE", hitQuestXml(STAGE, "NONE", "", 3));
    sql.execute("INSERT INTO NpcCondition VALUES(1,'Quest','1','0','GRADE','BOSS','1','" + STAGE + "')");
    sql.execute("INSERT INTO NpcCondition VALUES(2,'Quest','4','0','ID','M_SLIME_1','2','" + STAGE + "')");
  }

  private static void insertRule(Connection conn, int rowId, String id, String category, String xml)
      throws Exception {
    try (PreparedStatement insertQuest = conn.prepareStatement(
        "INSERT INTO Quest(row_id,Id,Category,StageIds,src_file) VALUES(?,?,?,?,?)")) {
      insertQuest.setInt(1, rowId);
      insertQuest.setString(2, id);
      insertQuest.setString(3, category);
      insertQuest.setString(4, STAGE);
      insertQuest.setString(5, "Quest/Quest_CN.xml");
      insertQuest.executeUpdate();
    }
    try (PreparedStatement insertRule = conn.prepareStatement(
        "INSERT INTO quest_rule_definition(quest_id,category,level,source,definition_xml)"
            + " VALUES(?,?,10,'Quest/Quest_CN.xml',?)")) {
      insertRule.setString(1, id);
      insertRule.setString(2, category);
      insertRule.setString(3, xml);
      insertRule.executeUpdate();
    }
  }

  private static void verifyAvailabilityFiltersUnsupportedQuests(Database db) throws Exception {
    var indexed = new QuestRuntimeDao(db, true);
    check(indexed.hasStageIndex(), "Expected prewarmed stage availability index");
    int registered = indexed.registerStageAvailable(OWNER, List.of(), true);
    check(registered == 2, "Expected only 2 supported quests registered via index, got " + registered);
    try (var conn = db.open()) {
      check(count(conn, "character_quest", "Q_NPC_GRADE") == 0, "Q_NPC_GRADE must not be available");
      check(count(conn, "character_quest", "Q_HIT_SPECIFIC") == 0, "Q_HIT_SPECIFIC must not be available");
      check(count(conn, "character_quest", "Q_HIT_NONE_KEY") == 0, "Q_HIT_NONE_KEY must not be available");
      check(count(conn, "character_quest", "Q_NPC_ID_OK") == 1, "Q_NPC_ID_OK must be available");
      check(count(conn, "character_quest", "Q_HIT_ALL_OK") == 1, "Q_HIT_ALL_OK must be available");
    }

    var unindexed = new QuestRuntimeDao(db, false);
    int extra = unindexed.registerAvailable(
        OWNER, List.of("Q_NPC_GRADE", "Q_HIT_SPECIFIC", "Q_HIT_NONE_KEY"));
    check(extra == 0, "Unindexed registerAvailable must reject unsupported quests, got " + extra);
  }

  private static void verifyUnsupportedNpcGradeRejected(Database db) throws Exception {
    var runtime = new QuestRuntimeDao(db, true);
    var questDao = new QuestDao(db);
    var rules = new QuestRulesDao(db);
    try (var conn = db.open()) {
      String problem = QuestNpcScope.problem(conn, OWNER, rules.find("Q_NPC_GRADE"));
      check(QuestNpcScope.TYPE.equals(problem), "Expected NpcConditionType problem, got " + problem);
    }
    var outcome = runtime.accept(OWNER, "Q_NPC_GRADE");
    check(!outcome.ok(), "Q_NPC_GRADE accept must fail");
    check(("ACCEPT_CONDITION_UNSUPPORTED|" + QuestNpcScope.TYPE).equals(outcome.code()),
        "Unexpected refusal code: " + outcome.code());
    check(!questDao.accept(OWNER, questDao.definition("Q_NPC_GRADE")),
        "Legacy QuestDao.accept must reject Q_NPC_GRADE");
    assertNoQuestRows(db, "Q_NPC_GRADE");
  }

  private static void verifyUnsupportedSpecificHitRejected(Database db) throws Exception {
    var runtime = new QuestRuntimeDao(db, true);
    for (String questId : List.of("Q_HIT_SPECIFIC", "Q_HIT_NONE_KEY")) {
      var outcome = runtime.accept(OWNER, questId);
      check(!outcome.ok(), questId + " accept must fail");
      check("ACCEPT_CONDITION_UNSUPPORTED|GotHitBySpecificNpcs".equals(outcome.code()),
          "Unexpected refusal code for " + questId + ": " + outcome.code());
      assertNoQuestRows(db, questId);
    }
  }

  private static void verifyValidIdKillQuestCompletes(Database db) throws Exception {
    var runtime = new QuestRuntimeDao(db, true);
    var questDao = new QuestDao(db);
    var accepted = runtime.accept(OWNER, "Q_NPC_ID_OK");
    check(accepted.ok(), "Q_NPC_ID_OK accept failed: " + accepted.code());
    check("ACCEPTED".equals(questDao.stateOf(OWNER, "Q_NPC_ID_OK")), "Expected ACCEPTED state");
    check(questDao.recordKill(OWNER, "Q_NPC_ID_OK", STAGE, "M_SLIME_1"), "First kill must decrement");
    check("ACCEPTED".equals(questDao.stateOf(OWNER, "Q_NPC_ID_OK")), "Still ACCEPTED after 1/2 kills");
    check(questDao.recordKill(OWNER, "Q_NPC_ID_OK", STAGE, "M_SLIME_1"), "Second kill must decrement");
    check("COMPLETABLE".equals(questDao.stateOf(OWNER, "Q_NPC_ID_OK")), "Expected COMPLETABLE after 2/2 kills");
    var completed = runtime.complete(OWNER, "Q_NPC_ID_OK", "", false);
    check(completed.ok(), "Q_NPC_ID_OK complete failed: " + completed.code());
  }

  private static void verifyValidAllNpcHitCapQuestCompletes(Database db) throws Exception {
    var runtime = new QuestRuntimeDao(db, true);
    var questDao = new QuestDao(db);
    var accepted = runtime.accept(OWNER, "Q_HIT_ALL_OK");
    check(accepted.ok(), "Q_HIT_ALL_OK accept failed: " + accepted.code());
    check("ACCEPTED".equals(questDao.stateOf(OWNER, "Q_HIT_ALL_OK")), "Expected ACCEPTED state");

    runtime.stageEvent(OWNER, STAGE, 1, true, "run-hit-fail",
        new RunMetrics.QuestEvidence(3L, Map.of(), Map.of()));
    check("ACCEPTED".equals(questDao.stateOf(OWNER, "Q_HIT_ALL_OK")), "3 hits must not satisfy <3 cap");
    var premature = runtime.complete(OWNER, "Q_HIT_ALL_OK", "", false);
    check(!premature.ok() && "NOT_COMPLETABLE".equals(premature.code()),
        "Expected NOT_COMPLETABLE, got " + premature.code());

    runtime.stageEvent(OWNER, STAGE, 1, true, "run-hit-pass",
        new RunMetrics.QuestEvidence(2L, Map.of(), Map.of()));
    check("COMPLETABLE".equals(questDao.stateOf(OWNER, "Q_HIT_ALL_OK")), "2 hits must satisfy <3 cap");
    var completed = runtime.complete(OWNER, "Q_HIT_ALL_OK", "", false);
    check(completed.ok(), "Q_HIT_ALL_OK complete failed: " + completed.code());
  }

  private static void assertNoQuestRows(Database db, String questId) throws Exception {
    try (var conn = db.open()) {
      check(count(conn, "character_quest", questId) == 0, "Unexpected character_quest row for " + questId);
      check(count(conn, "character_quest_objective", questId) == 0,
          "Unexpected character_quest_objective row for " + questId);
      check(count(conn, "character_quest_counter", questId) == 0,
          "Unexpected character_quest_counter row for " + questId);
      check(count(conn, "character_quest_reward_event", questId) == 0,
          "Unexpected character_quest_reward_event row for " + questId);
    }
  }

  private static long count(Connection conn, String table, String questId) throws Exception {
    return QuestEligibilityRules.number(
        conn, "SELECT COUNT(*) FROM " + table + " WHERE character_id=? AND quest_id=?", OWNER, questId);
  }

  private static String npcQuestXml(String type, String key, int value, String stage) {
    return "<Quest><StageIds type=\"array\"><item type=\"wstring\" value=\"" + stage + "\"/></StageIds>"
        + "<AcceptCondition/>"
        + "<CompleteCondition><NpcConditions type=\"array\">"
        + "<item type=\"Apple::StaticDatabase::Quest::Condition::NpcCondition\">"
        + "<Type type=\"NpcConditionType\" value=\"" + type + "\"/>"
        + "<Key type=\"wstring\" value=\"" + key + "\"/>"
        + "<Value type=\"uint32\" value=\"" + value + "\"/>"
        + "<ApprovedStages type=\"array\"><item type=\"wstring\" value=\"" + stage + "\"/></ApprovedStages>"
        + "</item></NpcConditions></CompleteCondition></Quest>";
  }

  private static String hitQuestXml(String stage, String type, String key, int hitCap) {
    return "<Quest><AcceptCondition/><CompleteCondition><StageConditions type=\"map\">"
        + "<item type=\"pair\"><key type=\"wstring\" value=\"" + stage + "\"/>"
        + "<value><GotHitBySpecificNpcs type=\"array\"><item>"
        + "<Type value=\"" + type + "\"/><Key value=\"" + key + "\"/>"
        + "<GotHitCount value=\"" + hitCap + "\"/>"
        + "</item></GotHitBySpecificNpcs></value></item>"
        + "</StageConditions></CompleteCondition></Quest>";
  }

  private static void check(boolean valid, String message) {
    if (!valid) {
      throw new AssertionError(message);
    }
  }
}
