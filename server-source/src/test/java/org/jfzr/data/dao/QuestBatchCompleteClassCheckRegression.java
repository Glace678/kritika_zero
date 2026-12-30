// 【模块职责】验证主线批量完成 0xC752 复用 CompleteCondition.Classes 校验并阻断未满足职业。
// 【上游入口与下游输出】使用隔离临时 SQLite 库调用 QuestRuntimeDao.complete 与 QuestCollectionProgress.matchesCompleteClasses。
// 【线程模型与不变量】单线程隔离库运行；职业不符时必须回滚事务，不留脏活动任务、不写历史、不发放金币。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建服务端后编译并运行本回归，覆盖未转职阻断、已接取阻断、转职后放行与空职业列表兼容。
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import org.jfzr.data.Database;

public final class QuestBatchCompleteClassCheckRegression {
  private static final long CHAR_ID = 201L;

  private QuestBatchCompleteClassCheckRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("quest-batch-class-check-");
    Path file = dir.resolve("fixture.db");
    try (var db = new Database(file.toString())) {
      seedDatabase(db);
      verifyHelperMatchesCompleteClasses(db);
      var runtime = new QuestRuntimeDao(db, false);
      verifyUnpromotedWarriorBlockedBeforeAutoAccept(db, runtime);
      verifyUnpromotedWarriorBlockedWhenAlreadyAccepted(db, runtime);
      verifyPromotedBerserkerBatchCompletes(db, runtime);
      verifyEmptyCompleteClassesUnrestricted(db, runtime);
      System.out.println("PASS QuestBatchCompleteClassCheckRegression");
    } finally {
      Files.deleteIfExists(file);
      Files.deleteIfExists(dir.resolve("fixture.db-wal"));
      Files.deleteIfExists(dir.resolve("fixture.db-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    try (var conn = db.open(); var sql = conn.createStatement()) {
      for (String resource : List.of("/gameplay_defaults.sql", "/quest_runtime_defaults.sql",
          "/progression_defaults.sql")) {
        try (var in = QuestBatchCompleteClassCheckRegression.class.getResourceAsStream(resource)) {
          String schema = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
              .replaceAll("(?m)^\\s*--.*$", "");
          for (String statement : schema.split(";")) {
            String trimmed = statement.trim();
            if (!trimmed.isEmpty()) {
              sql.execute(trimmed);
            }
          }
        }
      }
      seedSchemaExtensions(sql);
      seedActorsAndQuests(conn, sql);
    }
  }

  private static void seedSchemaExtensions(Statement sql) throws Exception {
    sql.execute("ALTER TABLE character_quest ADD COLUMN quest_type TEXT");
    sql.execute("ALTER TABLE character_quest_history ADD COLUMN quest_type TEXT");
    sql.execute("ALTER TABLE character_exp_event ADD COLUMN base_amount INTEGER");
    sql.execute("ALTER TABLE character_exp_event ADD COLUMN multiplier INTEGER NOT NULL DEFAULT 1");
    sql.execute("CREATE TABLE ClassInfo(ClassType TEXT,Id TEXT,EquipCategories TEXT)");
    sql.execute("CREATE TABLE Quest(row_id INTEGER PRIMARY KEY,Id TEXT)");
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
    sql.execute("INSERT OR REPLACE INTO gameplay_setting VALUES('progression.max_level','75','test'),"
        + "('quest.max_accepted','20','test'),('quest.batch_main_level_gap','1','test')");
  }

  private static void seedActorsAndQuests(Connection conn, Statement sql) throws Exception {
    sql.execute("INSERT INTO ClassInfo VALUES('1','WARRIOR','SWORD'),('10','BERSERKER','SWORD')");
    sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'tester','fixture')");
    sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,gold)"
        + " VALUES(201,1,0,'Hero',20,1,100)");
    sql.execute("INSERT INTO character_progression(character_id,skill_points) VALUES(201,0)");
    sql.execute("INSERT INTO quest_category_zh VALUES('MAIN','主线'),('SIDE','支线')");
    sql.execute("INSERT OR REPLACE INTO quest_reward_by_level VALUES(10,0,0,'test')");
    insertMainRule(conn, "Q_MAIN_WARRIOR_TO_BERSERKER", List.of("WARRIOR"), List.of("BERSERKER"), 9999);
    insertMainRule(conn, "Q_MAIN_SHARED_TO_BERSERKER", List.of("WARRIOR", "BERSERKER"), List.of("BERSERKER"), 9999);
    insertMainRule(conn, "Q_MAIN_OPEN_COMPLETE", List.of("WARRIOR"), List.of(), 500);
  }

  private static void insertMainRule(
      Connection conn, String id, List<String> acceptClasses, List<String> completeClasses, int gold)
      throws Exception {
    String xml = "<Quest><Id value=\"" + id + "\"/><Category value=\"MAIN\"/><Level value=\"10\"/>"
        + "<AcceptCondition>" + classesXml(acceptClasses) + "</AcceptCondition>"
        + "<CompleteCondition>" + classesXml(completeClasses) + "</CompleteCondition>"
        + "<CompleteReward><Gold value=\"" + gold + "\"/></CompleteReward></Quest>";
    try (var rule = conn.prepareStatement("INSERT INTO quest_rule_definition VALUES(?,'MAIN',10,?,'test')");
        var listed = conn.prepareStatement("INSERT INTO Quest(Id) VALUES(?)")) {
      rule.setString(1, id);
      rule.setString(2, xml);
      rule.executeUpdate();
      listed.setString(1, id);
      listed.executeUpdate();
    }
  }

  private static String classesXml(List<String> classes) {
    if (classes.isEmpty()) {
      return "";
    }
    var sb = new StringBuilder("<Classes>");
    for (String cls : classes) {
      sb.append("<item value=\"").append(cls).append("\"/>");
    }
    return sb.append("</Classes>").toString();
  }

  private static void verifyHelperMatchesCompleteClasses(Database db) throws Exception {
    var rules = new QuestRulesDao(db);
    var restricted = rules.find("Q_MAIN_WARRIOR_TO_BERSERKER");
    var open = rules.find("Q_MAIN_OPEN_COMPLETE");
    check(!QuestCollectionProgress.matchesCompleteClasses(restricted, "WARRIOR"),
        "WARRIOR must not match BERSERKER complete classes");
    check(QuestCollectionProgress.matchesCompleteClasses(restricted, "BERSERKER"),
        "BERSERKER must match BERSERKER complete classes");
    check(!QuestCollectionProgress.matchesCompleteClasses(restricted, null),
        "null classCode must not match restricted complete classes");
    check(QuestCollectionProgress.matchesCompleteClasses(open, "WARRIOR"),
        "empty CompleteCondition.Classes must allow WARRIOR");
    check(QuestCollectionProgress.matchesCompleteClasses(open, null),
        "empty CompleteCondition.Classes must allow null classCode");
  }

  private static void verifyUnpromotedWarriorBlockedBeforeAutoAccept(
      Database db, QuestRuntimeDao runtime) throws Exception {
    long goldBefore = goldOf(db);
    var outcome = runtime.complete(CHAR_ID, "Q_MAIN_WARRIOR_TO_BERSERKER", "", true);
    check(!outcome.ok() && "INELIGIBLE".equals(outcome.code()),
        "WARRIOR batch complete must fail with INELIGIBLE, got " + outcome.code());
    check(goldOf(db) == goldBefore, "gold must remain unchanged after rejected batch complete");
    checkCount(db, "SELECT COUNT(*) FROM character_quest WHERE character_id=? AND quest_id='Q_MAIN_WARRIOR_TO_BERSERKER'", 0);
    checkCount(db, "SELECT COUNT(*) FROM character_quest_history WHERE character_id=? AND quest_id='Q_MAIN_WARRIOR_TO_BERSERKER'", 0);
    checkCount(db, "SELECT COUNT(*) FROM character_quest_reward_event WHERE character_id=? AND quest_id='Q_MAIN_WARRIOR_TO_BERSERKER'", 0);
  }

  private static void verifyUnpromotedWarriorBlockedWhenAlreadyAccepted(
      Database db, QuestRuntimeDao runtime) throws Exception {
    check(runtime.accept(CHAR_ID, "Q_MAIN_SHARED_TO_BERSERKER").ok(),
        "WARRIOR must be able to accept Q_MAIN_SHARED_TO_BERSERKER");
    long goldBefore = goldOf(db);
    var outcome = runtime.complete(CHAR_ID, "Q_MAIN_SHARED_TO_BERSERKER", "", true);
    check(!outcome.ok() && "INELIGIBLE".equals(outcome.code()),
        "accepted WARRIOR batch complete must fail with INELIGIBLE, got " + outcome.code());
    check(goldOf(db) == goldBefore, "gold must remain unchanged for accepted WARRIOR rejection");
    checkCount(db, "SELECT COUNT(*) FROM character_quest_history WHERE character_id=? AND quest_id='Q_MAIN_SHARED_TO_BERSERKER'", 0);
    checkCount(db, "SELECT COUNT(*) FROM character_quest_reward_event WHERE character_id=? AND quest_id='Q_MAIN_SHARED_TO_BERSERKER' AND event='COMPLETE'", 0);
  }

  private static void verifyPromotedBerserkerBatchCompletes(
      Database db, QuestRuntimeDao runtime) throws Exception {
    setCharacterClass(db, 10);
    long goldBefore = goldOf(db);
    var outcome = runtime.complete(CHAR_ID, "Q_MAIN_SHARED_TO_BERSERKER", "", true);
    check(outcome.ok(), "BERSERKER batch complete must succeed, got " + outcome.code());
    check(goldOf(db) == goldBefore + 9999L, "BERSERKER must receive 9999 gold reward");
    checkCount(db, "SELECT COUNT(*) FROM character_quest_history WHERE character_id=? AND quest_id='Q_MAIN_SHARED_TO_BERSERKER'", 1);
    checkCount(db, "SELECT COUNT(*) FROM character_quest_reward_event WHERE character_id=? AND quest_id='Q_MAIN_SHARED_TO_BERSERKER' AND event='COMPLETE'", 1);
  }

  private static void verifyEmptyCompleteClassesUnrestricted(
      Database db, QuestRuntimeDao runtime) throws Exception {
    setCharacterClass(db, 1);
    long goldBefore = goldOf(db);
    var outcome = runtime.complete(CHAR_ID, "Q_MAIN_OPEN_COMPLETE", "", true);
    check(outcome.ok(), "unrestricted MAIN quest batch complete must succeed, got " + outcome.code());
    check(goldOf(db) == goldBefore + 500L, "unrestricted MAIN quest must grant 500 gold reward");
    checkCount(db, "SELECT COUNT(*) FROM character_quest_history WHERE character_id=? AND quest_id='Q_MAIN_OPEN_COMPLETE'", 1);
  }

  private static void setCharacterClass(Database db, int classId) throws Exception {
    try (var conn = db.open();
        var ps = conn.prepareStatement("UPDATE game_character SET class_id=? WHERE id=?")) {
      ps.setInt(1, classId);
      ps.setLong(2, CHAR_ID);
      ps.executeUpdate();
    }
  }

  private static long goldOf(Database db) throws Exception {
    try (var conn = db.open()) {
      return QuestEligibilityRules.number(conn, "SELECT gold FROM game_character WHERE id=?", CHAR_ID);
    }
  }

  private static void checkCount(Database db, String sql, long expected) throws Exception {
    try (var conn = db.open()) {
      long actual = QuestEligibilityRules.number(conn, sql, CHAR_ID);
      check(actual == expected, "count mismatch: expected=" + expected + " actual=" + actual + " sql=" + sql);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
