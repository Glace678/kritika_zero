// 【模块职责】验证任务事务单次快照透传 cycle 及 COMPLETE 幂等冲突时回滚拒绝不静默归档。
// 【上游入口与下游输出】使用隔离临时 SQLite 库调用 QuestAcceptanceRules、QuestRewardCommit 与 QuestRuntimeDao。
// 【线程模型与不变量】单线程串行执行；校验与落库共享单一 cycle，COMPLETE 冲突必须回滚且保留活动任务。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建服务端后编译并运行本类，覆盖透传校验、冲突回滚、日周常首通与重接去重。
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.feature.DailyGrants;

public final class QuestCycleSnapshotAndRollbackRegression {
  private static final long OWNER = 201L;

  private QuestCycleSnapshotAndRollbackRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("quest-cycle-snapshot-rollback-");
    Path file = dir.resolve("fixture.db");
    try (var db = new Database(file.toString())) {
      seedDatabase(db);
      var runtime = new QuestRuntimeDao(db);
      verifyPrepareMethodsUsePassedCycle(db);
      verifyCompleteConflictRollsBackAndKeepsActiveQuest(db, runtime);
      verifyNormalDailyAndWeeklyCompletion(db, runtime);
      verifyAcceptReacceptSkipsDuplicateReward(db, runtime);
      System.out.println("PASS QuestCycleSnapshotAndRollbackRegression");
    } finally {
      Files.deleteIfExists(file);
      Files.deleteIfExists(dir.resolve("fixture.db-wal"));
      Files.deleteIfExists(dir.resolve("fixture.db-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void verifyPrepareMethodsUsePassedCycle(Database db) throws Exception {
    String syntheticCycle = DailyGrants.businessDay().minusDays(10).toString();
    try (var conn = db.open(); var tx = conn.createStatement()) {
      insertRewardEvent(conn, "Q_DAILY_CYCLE", "COMPLETE", syntheticCycle);
      insertRewardEvent(conn, "Q_MAIN_BATCH", "COMPLETE", syntheticCycle);
      var dailyRule = QuestRulesDao.find(conn, "Q_DAILY_CYCLE");
      var mainRule = QuestRulesDao.find(conn, "Q_MAIN_BATCH");
      var role = QuestEligibilityRules.role(conn, OWNER);

      tx.execute("BEGIN IMMEDIATE");
      var acceptFail = QuestAcceptanceRules.prepareQuestAcceptance(
          conn, tx, OWNER, dailyRule, role, "", syntheticCycle);
      assertTrue(acceptFail != null && "QUEST_CYCLE_COMPLETED".equals(acceptFail.code()),
          "prepareQuestAcceptance must use caller-supplied cycle without re-reading clock");
      assertNoLingeringTransaction(tx);

      tx.execute("BEGIN IMMEDIATE");
      var normalFail = QuestAcceptanceRules.prepareNormalCompletion(
          conn, tx, OWNER, dailyRule, "COMPLETABLE", syntheticCycle);
      assertTrue(normalFail != null && "QUEST_CYCLE_COMPLETED".equals(normalFail.code()),
          "prepareNormalCompletion must use caller-supplied cycle without re-reading clock");
      assertNoLingeringTransaction(tx);

      tx.execute("BEGIN IMMEDIATE");
      var batchFail = QuestAcceptanceRules.prepareBatchCompletion(
          conn, tx, OWNER, mainRule, role, "", syntheticCycle);
      assertTrue(batchFail != null && "INELIGIBLE".equals(batchFail.code()),
          "prepareBatchCompletion must forward caller-supplied cycle to eligibility check");
      assertNoLingeringTransaction(tx);
    }
  }

  private static void verifyCompleteConflictRollsBackAndKeepsActiveQuest(
      Database db, QuestRuntimeDao runtime) throws Exception {
    String cycle = DailyGrants.businessDay().toString();
    try (var conn = db.open(); var tx = conn.createStatement()) {
      insertActiveQuest(conn, "Q_DAILY_CONFLICT", "COMPLETABLE", "每日");
      insertRewardEvent(conn, "Q_DAILY_CONFLICT", "COMPLETE", cycle);
      long goldBefore = readGold(conn);
      var rule = QuestRulesDao.find(conn, "Q_DAILY_CONFLICT");
      var role = QuestEligibilityRules.role(conn, OWNER);

      tx.execute("BEGIN IMMEDIATE");
      var outcome = QuestRewardCommit.commitQuestReward(
          runtime, conn, tx, OWNER, "Q_DAILY_CONFLICT", "", false, false,
          rule, role, "COMPLETE", cycle, rule.reward("COMPLETE"), Map.of());

      assertTrue("QUEST_CYCLE_COMPLETED".equals(outcome.code()),
          "COMPLETE conflict must return QUEST_CYCLE_COMPLETED, got " + outcome.code());
      assertTrue(!outcome.ok() && !outcome.changed() && !outcome.freshCompletionReceipt(),
          "COMPLETE conflict outcome must be failed and unchanged");
      assertTrue(readGold(conn) == goldBefore, "Gold must remain unchanged on COMPLETE conflict");
      assertTrue(countActiveQuest(conn, "Q_DAILY_CONFLICT") == 1,
          "Active character_quest row must not be archived/deleted on COMPLETE conflict");
      assertTrue(countQuestHistory(conn, "Q_DAILY_CONFLICT") == 0,
          "character_quest_history must not record quest on COMPLETE conflict");
      assertNoLingeringTransaction(tx);
    }
  }

  private static void verifyNormalDailyAndWeeklyCompletion(
      Database db, QuestRuntimeDao runtime) throws Exception {
    try (var conn = db.open()) {
      insertActiveQuest(conn, "Q_DAILY_OK", "COMPLETABLE", "每日");
      insertActiveQuest(conn, "Q_WEEKLY_OK", "COMPLETABLE", "每周");
      long goldStart = readGold(conn);

      var daily = runtime.complete(OWNER, "Q_DAILY_OK", "", false);
      assertTrue(daily.ok() && daily.freshCompletionReceipt(),
          "Normal DAILY completion must succeed with freshCompletionReceipt=true");
      assertTrue(readGold(conn) == goldStart + 120L, "DAILY gold reward must be applied");
      assertTrue(countActiveQuest(conn, "Q_DAILY_OK") == 0
          && countQuestHistory(conn, "Q_DAILY_OK") == 1,
          "DAILY quest must be archived after normal completion");

      var weekly = runtime.complete(OWNER, "Q_WEEKLY_OK", "", false);
      assertTrue(weekly.ok() && weekly.freshCompletionReceipt(),
          "Normal WEEKLY completion must succeed with freshCompletionReceipt=true");
      assertTrue(readGold(conn) == goldStart + 370L, "WEEKLY gold reward must be applied");
      assertTrue(countActiveQuest(conn, "Q_WEEKLY_OK") == 0
          && countQuestHistory(conn, "Q_WEEKLY_OK") == 1,
          "WEEKLY quest must be archived after normal completion");
    }
  }

  private static void verifyAcceptReacceptSkipsDuplicateReward(
      Database db, QuestRuntimeDao runtime) throws Exception {
    try (var conn = db.open()) {
      var firstAccept = runtime.accept(OWNER, "Q_DAILY_REACCEPT");
      assertTrue(firstAccept.ok() && !firstAccept.freshCompletionReceipt(),
          "First ACCEPT must succeed");
      assertTrue(RewardInventory.count(conn, OWNER, "accept_token") == 1L,
          "First ACCEPT must grant accept item reward once");

      assertTrue(runtime.giveUp(OWNER, "Q_DAILY_REACCEPT"),
          "Abandoning active quest must succeed");

      var secondAccept = runtime.accept(OWNER, "Q_DAILY_REACCEPT");
      assertTrue(secondAccept.ok() && secondAccept.changed(),
          "Re-accepting quest in same cycle must succeed");
      assertTrue(RewardInventory.count(conn, OWNER, "accept_token") == 1L,
          "Re-accepting in same cycle must skip duplicate accept reward");
      assertTrue(countActiveQuest(conn, "Q_DAILY_REACCEPT") == 1,
          "Re-accepted quest must be active");
    }
  }

  private static void assertNoLingeringTransaction(Statement tx) throws Exception {
    tx.execute("BEGIN IMMEDIATE");
    tx.execute("ROLLBACK");
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    try (var conn = db.open(); var sql = conn.createStatement()) {
      seedTables(sql);
      seedCatalogAndCharacter(sql);
      seedQuestRules(conn);
    }
  }

  private static void seedTables(Statement sql) throws Exception {
    sql.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, "
        + "EquipCategories TEXT)");
    sql.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
        + "MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, "
        + "EquipInfo_MaxDurability REAL, EquipInfo_EquipCategory TEXT)");
    sql.execute("CREATE TABLE SkillPointInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
    sql.execute("CREATE TABLE SkillPointPerLevelInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, "
        + "_parent_row_id TEXT, LevelRange TEXT, GainSkillPoint INTEGER)");
    sql.execute("CREATE TABLE Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, src_file TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(tab_value INTEGER PRIMARY KEY, "
        + "scope TEXT NOT NULL, code TEXT NOT NULL, name_cn TEXT NOT NULL, evidence TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + "character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
        + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,"
        + "item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,"
        + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,enhance_level INTEGER DEFAULT 0,"
        + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,expire_time TEXT,"
        + "tab INTEGER NOT NULL DEFAULT 0)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
        + "character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER NOT NULL DEFAULT 0,"
        + "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    sql.execute("ALTER TABLE character_quest ADD COLUMN quest_type TEXT DEFAULT ''");
    sql.execute("ALTER TABLE character_quest_history ADD COLUMN quest_type TEXT DEFAULT ''");
    sql.execute("CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY, "
        + "category TEXT, level INTEGER, definition_xml TEXT, source TEXT DEFAULT 'test')");
    sql.execute("CREATE TABLE IF NOT EXISTS quest_reward_by_level(level INTEGER PRIMARY KEY, "
        + "exp INTEGER, gold INTEGER)");
    sql.execute("CREATE TABLE IF NOT EXISTS quest_category_zh(category TEXT PRIMARY KEY, zh TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_quest_reward_event(character_id INTEGER, "
        + "quest_id TEXT, event TEXT, cycle TEXT, selected_item TEXT DEFAULT '', "
        + "PRIMARY KEY(character_id, quest_id, event, cycle))");
    sql.execute("CREATE TABLE IF NOT EXISTS character_quest_counter(character_id INTEGER, "
        + "quest_id TEXT, kind TEXT, target TEXT, required_count INTEGER, remaining_count INTEGER)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER NOT NULL,"
        + "stage_id TEXT NOT NULL,difficulty TEXT NOT NULL,oid INTEGER NOT NULL,"
        + "license_type INTEGER NOT NULL DEFAULT 0,source TEXT NOT NULL,"
        + "granted_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,"
        + "PRIMARY KEY(character_id,stage_id,difficulty),UNIQUE(oid))");
    sql.execute("CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY, "
        + "required_exp INTEGER)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, "
        + "skill_points INTEGER, updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_exp_event(character_id INTEGER, event_key TEXT, "
        + "amount INTEGER, source TEXT, old_level INTEGER, new_level INTEGER, old_exp INTEGER, "
        + "new_exp INTEGER, old_sp INTEGER, new_sp INTEGER, base_amount INTEGER, multiplier INTEGER, "
        + "PRIMARY KEY(character_id, event_key))");
    sql.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
    sql.execute("CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, "
        + "CashInventoryNumber INTEGER, src_file TEXT)");
    sql.execute("CREATE TABLE skill_level_growth_rule(skill_id TEXT, enabled INTEGER)");
    sql.execute("CREATE TABLE Skill(Id TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT, "
        + "SkillType TEXT, SkillDetailInfo_SpToLearn TEXT, SkillDetailInfo_MinLevelToLearn INTEGER, "
        + "SkillDetailInfo_LearnInterval INTEGER, SkillDetailInfo_MaxLevel INTEGER, "
        + "SkillDetailInfo_AutoLearnSkillLevel INTEGER, SkillDetailInfo_LimitedLevel INTEGER)");
  }

  private static void seedCatalogAndCharacter(Statement sql) throws Exception {
    sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");
    sql.execute("INSERT INTO ClassInfo VALUES(1,'WARRIOR','1','HEAVYARMOR|GREATSWORD')");
    sql.execute("INSERT INTO ItemInfo VALUES"
        + "(1,'accept_token','CONSUME',99,0,'COMMON',0.0,'')");
    sql.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES"
        + "(0,'ROLE','EQUIP','装备',''),(1,'ROLE','CONSUME','消耗','')");
    sql.execute("INSERT OR IGNORE INTO quest_reward_by_level VALUES(1,0,0),(10,0,0)");
    sql.execute("INSERT OR IGNORE INTO quest_category_zh VALUES"
        + "('MAIN','主线'),('DAILY','每日'),('WEEKLY','每周')");
    sql.execute("INSERT OR IGNORE INTO character_exp_curve VALUES(1,1000),(10,5000),(20,10000)");
    sql.execute("INSERT OR REPLACE INTO gameplay_setting(key,value) VALUES"
        + "('progression.max_level','70'),('quest.batch_main_level_gap','3'),"
        + "('quest.max_accepted','20')");
    sql.execute("INSERT INTO SkillPointInfo VALUES(1,'WARRIOR')");
    sql.execute("INSERT INTO SkillPointPerLevelInfo VALUES(1,'SkillPointInfo','1','(1, 70)',1)");
    sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'tester','x')");
    sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) "
        + "VALUES(" + OWNER + ",1,0,'CycleTester',1,20,0,1000)");
    sql.execute("INSERT INTO character_progression(character_id,skill_points) VALUES(" + OWNER + ",0)");
  }

  private static void seedQuestRules(Connection conn) throws Exception {
    insertRule(conn, "Q_DAILY_CYCLE", "DAILY", 10, questXml("Q_DAILY_CYCLE", "DAILY", 10, 0, 100));
    insertRule(conn, "Q_MAIN_BATCH", "MAIN", 1, questXml("Q_MAIN_BATCH", "MAIN", 1, 0, 100));
    insertRule(conn, "Q_DAILY_CONFLICT", "DAILY", 10,
        questXml("Q_DAILY_CONFLICT", "DAILY", 10, 0, 150));
    insertRule(conn, "Q_DAILY_OK", "DAILY", 10, questXml("Q_DAILY_OK", "DAILY", 10, 0, 120));
    insertRule(conn, "Q_WEEKLY_OK", "WEEKLY", 10, questXml("Q_WEEKLY_OK", "WEEKLY", 10, 0, 250));
    insertRule(conn, "Q_DAILY_REACCEPT", "DAILY", 10,
        "<Quest Id=\"Q_DAILY_REACCEPT\" Category=\"DAILY\" Level=\"10\">"
            + "<AcceptCondition><Level value=\"(1, 70)\"/></AcceptCondition>"
            + "<AcceptReward><ItemsToGive>"
            + "<item type=\"pair\"><key value=\"accept_token\"/><value value=\"1\"/></item>"
            + "</ItemsToGive></AcceptReward>"
            + "<CompleteCondition/>"
            + "<CompleteReward><Gold value=\"100\"/></CompleteReward></Quest>");
  }

  private static String questXml(
      String id, String category, int level, int acceptGold, int completeGold) {
    return "<Quest Id=\"" + id + "\" Category=\"" + category + "\" Level=\"" + level + "\">"
        + "<AcceptCondition><Level value=\"(1, 70)\"/></AcceptCondition>"
        + "<AcceptReward><Gold value=\"" + acceptGold + "\"/></AcceptReward>"
        + "<CompleteCondition/>"
        + "<CompleteReward><Gold value=\"" + completeGold + "\"/></CompleteReward>"
        + "</Quest>";
  }

  private static void insertRule(
      Connection conn, String id, String category, int level, String xml) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO quest_rule_definition(quest_id,category,level,definition_xml) VALUES(?,?,?,?)")) {
      ps.setString(1, id);
      ps.setString(2, category);
      ps.setInt(3, level);
      ps.setString(4, xml);
      ps.executeUpdate();
    }
  }

  private static void insertActiveQuest(
      Connection conn, String questId, String state, String questType) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO character_quest(character_id,quest_id,state,state_num,source,on_notice,quest_type) "
            + "VALUES(?,?,?,1,'test',0,?)")) {
      ps.setLong(1, OWNER);
      ps.setString(2, questId);
      ps.setString(3, state);
      ps.setString(4, questType);
      ps.executeUpdate();
    }
  }

  private static void insertRewardEvent(
      Connection conn, String questId, String event, String cycle) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO character_quest_reward_event(character_id,quest_id,event,cycle,selected_item) "
            + "VALUES(?,?,?,?,'')")) {
      ps.setLong(1, OWNER);
      ps.setString(2, questId);
      ps.setString(3, event);
      ps.setString(4, cycle);
      ps.executeUpdate();
    }
  }

  private static long readGold(Connection conn) throws Exception {
    return queryLong(conn, "SELECT gold FROM game_character WHERE id=?", OWNER);
  }

  private static long countActiveQuest(Connection conn, String questId) throws Exception {
    return queryLong(conn,
        "SELECT COUNT(*) FROM character_quest WHERE character_id=? AND quest_id=?", OWNER, questId);
  }

  private static long countQuestHistory(Connection conn, String questId) throws Exception {
    return queryLong(conn,
        "SELECT COUNT(*) FROM character_quest_history WHERE character_id=? AND quest_id=?",
        OWNER, questId);
  }

  private static long queryLong(Connection conn, String sql, Object... args) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
