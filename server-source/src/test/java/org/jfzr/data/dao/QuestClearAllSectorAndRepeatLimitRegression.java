// 【模块职责】验证 ClearAllSector 独立计数、ClearCount 下限、存量 CLEAR 兼容与 REPEAT 次数上限。
// 【上游入口与下游输出】创建隔离 SQLite 合成库，直接调用 QuestRuntimeDao、QuestEligibilityRules 与 QuestAvailabilityIndex。
// 【线程模型与不变量】单线程隔离库运行，不接触真实存档；核对计数、状态转换、拒绝码与周期去重键。
// 【安全修改指南（供人类与轻量 AI 阅读）】变动全扇区清理或重复上限规则时重跑本回归及 Phase18QuestSnapshotProof。
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.data.Database;
import org.jfzr.world.quest.QuestDeadlockDoctor;

public final class QuestClearAllSectorAndRepeatLimitRegression {
  private static final long OWNER = 101L;
  private static final String STAGE = "Ep01Stage02";
  private static final String OTHER_STAGE = "Ep01Stage03";

  private QuestClearAllSectorAndRepeatLimitRegression() {}

  public static void main(String[] args) throws Exception {
    Path file = args.length > 0
        ? Path.of(args[0]).toAbsolutePath()
        : Files.createTempDirectory("quest-clear-repeat-").resolve("regression.db");
    if (Files.exists(file)) {
      throw new IllegalArgumentException("A fresh isolated db path is required: " + file);
    }
    try (var db = new Database(file.toString())) {
      seedSchema(db);
      verifyClearAllSectorZeroCount(db);
      verifyClearAllSectorMultiCount(db);
      verifyOrdinaryClearUnaffected(db);
      verifyLegacyClearCompatibility(db);
      verifyRepeatLimitEnforcement(db);
      verifyRootRepeatCountAndPrecedence(db);
      verifyUnlimitedRepeatCompatibility(db);
      verifyExpiryAndTimedItemFiltering(db);
      verifyPermanentStackIsolationAndFullBagRollback(db);
      verifyConcurrentQuestSubmission(db);
      verifyBlankRunIdRejected(db);
      verifySameRunIdDeduplicatedAndConcurrent(db);
      verifyClearAllSectorSameRunFollowupAndConcurrent(db);
      verifyStageEventPartialFailureRollback(db);
      verifyInacceptableWhenCompleted(db, file);
      verifyExclusiveCompletionSequential(db);
      verifyExclusiveCompletionConcurrent(db);
    }
    System.out.println("PASS QuestClearAllSectorAndRepeatLimitRegression");
  }

  private static void seedSchema(Database db) throws Exception {
    db.applySchema();
    try (var conn = db.open(); var sql = conn.createStatement()) {
      for (String resource : List.of("/gameplay_defaults.sql", "/quest_runtime_defaults.sql",
          "/progression_defaults.sql")) {
        try (var in = QuestClearAllSectorAndRepeatLimitRegression.class.getResourceAsStream(resource)) {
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
          + "character_id INTEGER,slot_key INTEGER,slot_index INTEGER,item_serial INTEGER,"
          + "item_serial_hi INTEGER DEFAULT 0,item_id TEXT,item_row_id INTEGER,grade TEXT,"
          + "durability REAL,stack_count INTEGER,equipped INTEGER DEFAULT 0,tab INTEGER,"
          + "option_choice TEXT,expire_time TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS monster_ground_loot(character_id INTEGER,run_id TEXT,"
          + "sector_id TEXT,item_id TEXT,quantity INTEGER,state TEXT)");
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

  private static void seedActorsAndRules(Connection conn, Statement sql) throws Exception {
    sql.execute("INSERT INTO ClassInfo VALUES('1','WARRIOR','SWORD')");
    sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'test-login','fixture')");
    sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,gold)"
        + " VALUES(101,1,0,'Hero',20,1,0)");
    sql.execute("INSERT INTO character_progression(character_id,skill_points) VALUES(101,0)");
    sql.execute("INSERT INTO quest_category_zh VALUES('MAIN','主线'),('SIDE','支线'),('REPEAT','重复'),('DAILY','日常')");
    sql.execute("INSERT OR REPLACE INTO gameplay_setting VALUES('quest.max_accepted','20','test'),"
        + "('quest.batch_main_level_gap','1','test')");
    sql.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test')");
    sql.execute("INSERT OR REPLACE INTO quest_reward_by_level VALUES(10,0,0,'test')");
    sql.execute("INSERT INTO inventory_tab_map VALUES('MATERIAL_TAB',2,'ROLE')");
    sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,4,0,'GeneralInfo_CN.xml')");
    sql.execute("INSERT INTO ItemInfo VALUES(1,'ITEM_COLLECT','MATERIAL_TAB',99,0,'NORMAL',0,''),"
        + "(2,'ITEM_REWARD','MATERIAL_TAB',99,0,'NORMAL',0,''),"
        + "(3,'ITEM_FILLER','MATERIAL_TAB',1,0,'NORMAL',0,'')");
    insertRule(conn, "Q_ALL_ZERO", "SIDE", stageXml(STAGE, 0, true));
    insertRule(conn, "Q_ALL_TWO", "SIDE", stageXml(STAGE, 2, true));
    insertRule(conn, "Q_ORD_ONE", "SIDE", stageXml(STAGE, 1, false));
    insertRule(conn, "Q_LEGACY_ACTIVE", "SIDE", stageXml(STAGE, 0, true));
    insertRule(conn, "Q_LEGACY_DONE", "SIDE", stageXml(STAGE, 0, true));
    insertRule(conn, "Q_REP_TWO", "REPEAT", repeatXml(2));
    insertRule(conn, "Q_REP_ROOT_TWO", "REPEAT", rootRepeatXml(2));
    insertRule(conn, "Q_REP_ACCEPT_OVERRIDE", "REPEAT",
        "<Quest><RepeatCount value=\"3\"/><AcceptCondition><RepeatCount value=\"1\"/></AcceptCondition>"
            + "<CompleteCondition/></Quest>");
    insertRule(conn, "Q_REP_BLANK_FALLBACK", "REPEAT",
        "<Quest><RepeatCount value=\"1\"/><AcceptCondition><RepeatCount value=\"   \"/></AcceptCondition>"
            + "<CompleteCondition/></Quest>");
    insertRule(conn, "Q_REP_ZERO", "REPEAT", repeatXml(0));
    insertRule(conn, "Q_REP_OMIT", "REPEAT", "<Quest><AcceptCondition/><CompleteCondition/></Quest>");
    insertRule(conn, "Q_EXP_DISALLOW", "SIDE", collectXml("ITEM_COLLECT", 2, "false", "ITEM_REWARD", 5));
    insertRule(conn, "Q_EXP_ALLOW", "SIDE", collectXml("ITEM_COLLECT", 2, null, null, 0));
    insertRule(conn, "Q_ACCEPT_ITEM", "SIDE", acceptItemXml("ITEM_COLLECT", 1));
    insertRule(conn, "Q_EXP_FULL", "SIDE", collectXml("ITEM_COLLECT", 2, "false", "ITEM_REWARD", 5));
    insertRule(conn, "Q_CONCURRENT", "SIDE", collectXml("ITEM_COLLECT", 2, "false", "ITEM_REWARD", 3));
    insertRule(conn, "Q_RUNID_TWO", "SIDE", stageXml(STAGE, 2, false));
    insertRule(conn, "Q_RUNID_CONC", "SIDE", stageXml(STAGE, 2, false));
    insertRule(conn, "Q_RUNID_ROLLBACK", "SIDE", stageXml(STAGE, 2, false));
    insertRule(conn, "Q_ALL_FOLLOWUP", "SIDE", stageXml(STAGE, 1, true));
    insertRule(conn, "Q_ALL_DUP_TWO", "SIDE", stageXml(STAGE, 2, true));
    insertRule(conn, "Q_ORD_FOLLOWUP_TWO", "SIDE", stageXml(STAGE, 2, false));
    insertRule(conn, "Q_ALL_CONC_TWO", "SIDE", stageXml(STAGE, 2, true));
    insertRule(conn, "Q_REP_ONCE", "REPEAT",
        "<Quest><AcceptCondition><RepeatCount value=\"5\"/>"
            + "<InacceptableWhenCompleted type=\"bool\" value=\"true\"/></AcceptCondition>"
            + "<CompleteCondition/></Quest>");
    insertRule(conn, "Q_DAILY_ONCE", "DAILY",
        "<Quest><AcceptCondition><InacceptableWhenCompleted type=\"bool\" value=\"true\"/></AcceptCondition>"
            + "<CompleteCondition/></Quest>");
    insertRule(conn, "Q_EXCL_A", "SIDE", exclusiveXml("Q_EXCL_B", 500));
    insertRule(conn, "Q_EXCL_B", "SIDE", exclusiveXml("Q_EXCL_A", 500));
    insertRule(conn, "Q_CONC_A", "SIDE", exclusiveXml("Q_CONC_B", 700));
    insertRule(conn, "Q_CONC_B", "SIDE", exclusiveXml("Q_CONC_A", 700));
  }

  private static void insertRule(Connection conn, String id, String category, String xml) throws Exception {
    String header = "<Quest><Id value=\"" + id + "\"/><Category value=\"" + category + "\"/><Level value=\"10\"/>";
    String fullXml = xml.startsWith("<Quest>") ? header + xml.substring("<Quest>".length()) : xml;
    try (var rule = conn.prepareStatement("INSERT INTO quest_rule_definition VALUES(?,?,10,?,'test')");
        var listed = conn.prepareStatement("INSERT INTO Quest(Id) VALUES(?)")) {
      rule.setString(1, id);
      rule.setString(2, category);
      rule.setString(3, fullXml);
      rule.executeUpdate();
      listed.setString(1, id);
      listed.executeUpdate();
    }
  }

  private static String stageXml(String stage, int clearCount, boolean clearAllSector) {
    return "<Quest><AcceptCondition/><CompleteCondition><StageConditions>"
        + "<item type=\"pair\"><key value=\"" + stage + "\"/><value>"
        + "<ClearCount value=\"" + clearCount + "\"/>"
        + "<ClearAllSector value=\"" + clearAllSector + "\"/>"
        + "</value></item></StageConditions></CompleteCondition></Quest>";
  }

  private static String repeatXml(int repeatCount) {
    return "<Quest><AcceptCondition><RepeatCount value=\"" + repeatCount + "\"/></AcceptCondition>"
        + "<CompleteCondition/></Quest>";
  }

  private static String rootRepeatXml(int repeatCount) {
    return "<Quest><RepeatCount value=\"" + repeatCount + "\"/><AcceptCondition/><CompleteCondition/></Quest>";
  }

  private static String collectXml(
      String item, int need, String allowExpirable, String rewardItem, int rewardQty) {
    String expTag = allowExpirable == null
        ? "" : "<IsAllowExpirableItems type=\"bool\" value=\"" + allowExpirable + "\"/>";
    String giveTag = rewardItem == null ? "" : "<ItemsToGive><item type=\"pair\"><key value=\""
        + rewardItem + "\"/><value value=\"" + rewardQty + "\"/></item></ItemsToGive>";
    return "<Quest><AcceptCondition/><CompleteCondition>" + expTag
        + "<Items type=\"map\"><item type=\"pair\"><key value=\"" + item
        + "\"/><value value=\"" + need + "\"/></item></Items></CompleteCondition>"
        + "<QuestItemDropInfos><item><ItemId value=\"" + item + "\"/><Type value=\"ID\"/>"
        + "<Key value=\"NPC_DROP\"/><Probability value=\"1.0\"/></item></QuestItemDropInfos>"
        + "<CompleteReward><ItemsToRemove><item type=\"pair\"><key value=\"" + item
        + "\"/><value value=\"" + need + "\"/></item></ItemsToRemove>"
        + giveTag + "</CompleteReward></Quest>";
  }

  private static String acceptItemXml(String item, int need) {
    return "<Quest><AcceptCondition><Items type=\"map\"><item type=\"pair\"><key value=\"" + item
        + "\"/><value value=\"" + need + "\"/></item></Items></AcceptCondition><CompleteCondition/></Quest>";
  }

  private static String exclusiveXml(String other, int gold) {
    return "<Quest><AcceptCondition><InacceptableQuests><item value=\"" + other
        + "\"/></InacceptableQuests></AcceptCondition><CompleteCondition/>"
        + "<CompleteReward><Gold value=\"" + gold + "\"/></CompleteReward></Quest>";
  }

  private static void verifyClearAllSectorZeroCount(Database db) throws Exception {
    var runtime = new QuestRuntimeDao(db, false);
    check(runtime.accept(OWNER, "Q_ALL_ZERO").ok(), "accept Q_ALL_ZERO failed");
    checkCounter(db, "Q_ALL_ZERO", "CLEAR_ALL_SECTOR", STAGE, 1, 1);
    checkCount(db, "SELECT COUNT(*) FROM character_quest_counter WHERE character_id=? AND quest_id='Q_ALL_ZERO' AND kind='CLEAR'", 0);
    checkState(db, "Q_ALL_ZERO", "ACCEPTED");
    runtime.stageEvent(OWNER, STAGE, 1, true, "run-normal-1", null, false);
    checkCounter(db, "Q_ALL_ZERO", "CLEAR_ALL_SECTOR", STAGE, 1, 1);
    check(!runtime.complete(OWNER, "Q_ALL_ZERO", "", false).ok(), "normal clear must not complete ClearAllSector");
    runtime.stageEvent(OWNER, STAGE, 1, false, "run-enter-1", null, true);
    checkCounter(db, "Q_ALL_ZERO", "CLEAR_ALL_SECTOR", STAGE, 1, 1);
    runtime.stageEvent(OWNER, OTHER_STAGE, 1, true, "run-other-1", null, true);
    checkCounter(db, "Q_ALL_ZERO", "CLEAR_ALL_SECTOR", STAGE, 1, 1);
    runtime.stageEvent(OWNER, STAGE, 1, true, "run-all-1", null, true);
    checkCounter(db, "Q_ALL_ZERO", "CLEAR_ALL_SECTOR", STAGE, 1, 0);
    checkState(db, "Q_ALL_ZERO", "COMPLETABLE");
    check(runtime.complete(OWNER, "Q_ALL_ZERO", "", false).ok(), "all-sector clear must complete Q_ALL_ZERO");
  }

  private static void verifyClearAllSectorMultiCount(Database db) throws Exception {
    var runtime = new QuestRuntimeDao(db, false);
    check(runtime.accept(OWNER, "Q_ALL_TWO").ok(), "accept Q_ALL_TWO failed");
    checkCounter(db, "Q_ALL_TWO", "CLEAR_ALL_SECTOR", STAGE, 2, 2);
    runtime.stageEvent(OWNER, STAGE, 1, true, "run-m1", null, true);
    checkCounter(db, "Q_ALL_TWO", "CLEAR_ALL_SECTOR", STAGE, 2, 1);
    checkState(db, "Q_ALL_TWO", "ACCEPTED");
    runtime.stageEvent(OWNER, STAGE, 1, true, "run-m2", null, false);
    checkCounter(db, "Q_ALL_TWO", "CLEAR_ALL_SECTOR", STAGE, 2, 1);
    runtime.stageEvent(OWNER, STAGE, 1, true, "run-m3", null, true);
    checkCounter(db, "Q_ALL_TWO", "CLEAR_ALL_SECTOR", STAGE, 2, 0);
    checkState(db, "Q_ALL_TWO", "COMPLETABLE");
    check(runtime.complete(OWNER, "Q_ALL_TWO", "", false).ok(), "second all-sector clear must complete Q_ALL_TWO");
  }

  private static void verifyOrdinaryClearUnaffected(Database db) throws Exception {
    var runtime = new QuestRuntimeDao(db, false);
    check(runtime.accept(OWNER, "Q_ORD_ONE").ok(), "accept Q_ORD_ONE failed");
    checkCounter(db, "Q_ORD_ONE", "CLEAR", STAGE, 1, 1);
    runtime.stageEvent(OWNER, STAGE, 1, true, "run-ord-1", null, false);
    checkCounter(db, "Q_ORD_ONE", "CLEAR", STAGE, 1, 0);
    checkState(db, "Q_ORD_ONE", "COMPLETABLE");
    check(runtime.complete(OWNER, "Q_ORD_ONE", "", false).ok(), "ordinary clear must complete Q_ORD_ONE");
  }

  private static void verifyLegacyClearCompatibility(Database db) throws Exception {
    var runtime = new QuestRuntimeDao(db, false);
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("INSERT INTO character_quest(character_id,quest_id,state,state_num,source,on_notice,quest_type)"
          + " VALUES(101,'Q_LEGACY_ACTIVE','ACCEPTED',3,'legacy',0,'支线'),"
          + " (101,'Q_LEGACY_DONE','COMPLETABLE',1,'legacy',0,'支线')");
      sql.execute("INSERT INTO character_quest_counter VALUES(101,'Q_LEGACY_ACTIVE','CLEAR','" + STAGE + "',1,1),"
          + " (101,'Q_LEGACY_DONE','CLEAR','" + STAGE + "',1,0)");
    }
    runtime.refresh(OWNER);
    checkCount(db, "SELECT COUNT(*) FROM character_quest_counter WHERE character_id=? AND quest_id='Q_LEGACY_ACTIVE' AND kind='CLEAR_ALL_SECTOR'", 0);
    runtime.stageEvent(OWNER, STAGE, 1, true, "run-legacy-1", null, false);
    checkState(db, "Q_LEGACY_ACTIVE", "COMPLETABLE");
    check(runtime.complete(OWNER, "Q_LEGACY_ACTIVE", "", false).ok(), "legacy active quest must complete");
    check(runtime.complete(OWNER, "Q_LEGACY_DONE", "", false).ok(), "legacy completable quest must complete");
  }

  private static void verifyRepeatLimitEnforcement(Database db) throws Exception {
    var rules = new QuestRulesDao(db);
    check(rules.find("Q_REP_TWO").repeatCount() == 2, "Rule.repeatCount must expose 2");
    var plain = new QuestRuntimeDao(db, false);
    var indexed = new QuestRuntimeDao(db, true);
    check(indexed.hasStageIndex(), "indexed runtime expected");
    check(indexed.registerStageAvailable(OWNER, List.of("Q_REP_TWO"), false) == 1, "initial index registration");
    completeRepeatCycle(plain, "Q_REP_TWO");
    check(plain.registerAvailable(OWNER, List.of("Q_REP_TWO")) == 1, "second registration allowed");
    completeRepeatCycle(plain, "Q_REP_TWO");
    checkCount(db, "SELECT COUNT(*) FROM character_quest_reward_event WHERE character_id=? AND quest_id='Q_REP_TWO' AND event='COMPLETE'", 2);
    check(plain.registerAvailable(OWNER, List.of("Q_REP_TWO")) == 0, "non-indexed must exclude after limit");
    check(indexed.registerStageAvailable(OWNER, List.of("Q_REP_TWO"), false) == 0, "indexed must exclude after limit");
    check(indexed.registerStageAvailable(OWNER, List.of(), true) >= 0, "whole-stage scan must succeed");
    checkCount(db, "SELECT COUNT(*) FROM character_quest WHERE character_id=? AND quest_id='Q_REP_TWO'", 0);
    var third = plain.accept(OWNER, "Q_REP_TWO");
    check(!third.ok() && "QUEST_REPEAT_LIMIT".equals(third.code()), "expected QUEST_REPEAT_LIMIT, got " + third.code());
  }

  private static void verifyRootRepeatCountAndPrecedence(Database db) throws Exception {
    var rules = new QuestRulesDao(db);
    check(rules.find("Q_REP_ROOT_TWO").repeatCount() == 2, "root-level RepeatCount must expose 2");
    check(rules.find("Q_REP_ACCEPT_OVERRIDE").repeatCount() == 1,
        "AcceptCondition RepeatCount must override root-level RepeatCount");
    check(rules.find("Q_REP_BLANK_FALLBACK").repeatCount() == 1,
        "blank AcceptCondition RepeatCount must fall back to root-level RepeatCount");
    var plain = new QuestRuntimeDao(db, false);
    var indexed = new QuestRuntimeDao(db, true);
    check(indexed.hasStageIndex(), "indexed runtime expected");
    verifyRepeatQuestLimitReached(db, plain, indexed, "Q_REP_ROOT_TWO", 2);
    verifyRepeatQuestLimitReached(db, plain, indexed, "Q_REP_ACCEPT_OVERRIDE", 1);
    verifyRepeatQuestLimitReached(db, plain, indexed, "Q_REP_BLANK_FALLBACK", 1);
  }

  private static void verifyRepeatQuestLimitReached(
      Database db, QuestRuntimeDao plain, QuestRuntimeDao indexed, String questId, int limit) throws Exception {
    deleteActive(db, questId);
    check(indexed.registerStageAvailable(OWNER, List.of(questId), false) == 1,
        "initial index registration failed for " + questId);
    for (int i = 0; i < limit; i++) {
      if (i > 0) {
        check(plain.registerAvailable(OWNER, List.of(questId)) == 1,
            "subsequent registration allowed for " + questId);
      }
      completeRepeatCycle(plain, questId);
    }
    checkCount(db, "SELECT COUNT(*) FROM character_quest_reward_event WHERE character_id=? AND quest_id='"
        + questId + "' AND event='COMPLETE'", limit);
    check(plain.registerAvailable(OWNER, List.of(questId)) == 0,
        "non-indexed must exclude after limit for " + questId);
    check(indexed.registerStageAvailable(OWNER, List.of(questId), false) == 0,
        "indexed must exclude after limit for " + questId);
    check(indexed.registerStageAvailable(OWNER, List.of(), true) >= 0,
        "whole-stage scan must succeed for " + questId);
    checkCount(db, "SELECT COUNT(*) FROM character_quest WHERE character_id=? AND quest_id='"
        + questId + "'", 0);
    var extra = plain.accept(OWNER, questId);
    check(!extra.ok() && "QUEST_REPEAT_LIMIT".equals(extra.code()),
        "expected QUEST_REPEAT_LIMIT for " + questId + ", got " + extra.code());
  }

  private static void verifyUnlimitedRepeatCompatibility(Database db) throws Exception {
    var rules = new QuestRulesDao(db);
    check(rules.find("Q_REP_ZERO").repeatCount() == 0, "repeatCount=0 expected");
    check(rules.find("Q_REP_OMIT").repeatCount() == 0, "omitted repeatCount defaults to 0");
    var plain = new QuestRuntimeDao(db, false);
    var indexed = new QuestRuntimeDao(db, true);
    for (int i = 0; i < 3; i++) {
      completeRepeatCycle(plain, "Q_REP_ZERO");
      completeRepeatCycle(plain, "Q_REP_OMIT");
    }
    check(indexed.registerStageAvailable(OWNER, List.of("Q_REP_ZERO", "Q_REP_OMIT"), false) == 2,
        "unlimited repeat quests must stay available");
    check(plain.accept(OWNER, "Q_REP_ZERO").ok(), "4th accept of repeatCount=0 must succeed");
    check(plain.accept(OWNER, "Q_REP_OMIT").ok(), "4th accept of omitted repeatCount must succeed");
  }

  private static void verifyBlankRunIdRejected(Database db) throws Exception {
    var runtime = new QuestRuntimeDao(db, false);
    check(runtime.accept(OWNER, "Q_RUNID_TWO").ok(), "accept Q_RUNID_TWO failed");
    checkCounter(db, "Q_RUNID_TWO", "CLEAR", STAGE, 2, 2);
    runtime.stageEvent(OWNER, STAGE, 1, true, null, null, false);
    runtime.stageEvent(OWNER, STAGE, 1, true, "", null, false);
    runtime.stageEvent(OWNER, STAGE, 1, true, "   ", null, false);
    checkCounter(db, "Q_RUNID_TWO", "CLEAR", STAGE, 2, 2);
    checkState(db, "Q_RUNID_TWO", "ACCEPTED");
    checkCount(db, "SELECT COUNT(*) FROM p3_quest_stage_event WHERE character_id=? AND quest_id='Q_RUNID_TWO'", 0);
  }

  private static void verifySameRunIdDeduplicatedAndConcurrent(Database db) throws Exception {
    var runtime = new QuestRuntimeDao(db, false);
    runtime.stageEvent(OWNER, STAGE, 1, true, "run-dedup-1", null, false);
    runtime.stageEvent(OWNER, STAGE, 1, true, " run-dedup-1 ", null, false);
    checkCounter(db, "Q_RUNID_TWO", "CLEAR", STAGE, 2, 1);
    checkState(db, "Q_RUNID_TWO", "ACCEPTED");
    checkCount(db, "SELECT COUNT(*) FROM p3_quest_stage_event WHERE character_id=? AND quest_id='Q_RUNID_TWO' AND run_id='run-dedup-1'", 1);

    check(runtime.accept(OWNER, "Q_RUNID_CONC").ok(), "accept Q_RUNID_CONC failed");
    var start = new CountDownLatch(1);
    var failure = new AtomicReference<Throwable>();
    Thread first = startConcurrentStageEvent(runtime, start, failure, "run-concurrent-1");
    Thread second = startConcurrentStageEvent(runtime, start, failure, " run-concurrent-1 ");
    start.countDown();
    first.join();
    second.join();
    check(failure.get() == null, "concurrent stageEvent failed: " + failure.get());
    checkCounter(db, "Q_RUNID_CONC", "CLEAR", STAGE, 2, 1);
    checkState(db, "Q_RUNID_CONC", "ACCEPTED");
    checkCount(db, "SELECT COUNT(*) FROM p3_quest_stage_event WHERE character_id=? AND quest_id='Q_RUNID_CONC' AND run_id='run-concurrent-1'", 1);
  }

  private static Thread startConcurrentStageEvent(
      QuestRuntimeDao runtime, CountDownLatch start, AtomicReference<Throwable> failure, String runId) {
    return startConcurrentStageEvent(runtime, start, failure, runId, false);
  }

  private static Thread startConcurrentStageEvent(
      QuestRuntimeDao runtime, CountDownLatch start, AtomicReference<Throwable> failure,
      String runId, boolean allSectorsCleared) {
    Thread worker = new Thread(() -> {
      try {
        start.await();
        runtime.stageEvent(OWNER, STAGE, 1, true, runId, null, allSectorsCleared);
      } catch (Throwable error) {
        failure.compareAndSet(null, error);
      }
    });
    worker.start();
    return worker;
  }

  private static void verifyClearAllSectorSameRunFollowupAndConcurrent(Database db) throws Exception {
    var runtime = new QuestRuntimeDao(db, false);
    // 场景 1：同 runId 先传 (true, false) 再传 (true, true)，全清任务正常扣减并转为 COMPLETABLE
    check(runtime.accept(OWNER, "Q_ALL_FOLLOWUP").ok(), "accept Q_ALL_FOLLOWUP failed");
    check(runtime.accept(OWNER, "Q_ORD_FOLLOWUP_TWO").ok(), "accept Q_ORD_FOLLOWUP_TWO failed");
    runtime.stageEvent(OWNER, STAGE, 1, true, "run-followup-1", null, false);
    checkCounter(db, "Q_ALL_FOLLOWUP", "CLEAR_ALL_SECTOR", STAGE, 1, 1);
    checkState(db, "Q_ALL_FOLLOWUP", "ACCEPTED");
    checkCounter(db, "Q_ORD_FOLLOWUP_TWO", "CLEAR", STAGE, 2, 1);
    checkState(db, "Q_ORD_FOLLOWUP_TWO", "ACCEPTED");
    runtime.stageEvent(OWNER, STAGE, 1, true, "run-followup-1", null, true);
    checkCounter(db, "Q_ALL_FOLLOWUP", "CLEAR_ALL_SECTOR", STAGE, 1, 0);
    checkState(db, "Q_ALL_FOLLOWUP", "COMPLETABLE");
    checkCount(db, "SELECT COUNT(*) FROM p3_quest_stage_event WHERE character_id=? AND quest_id='Q_ALL_FOLLOWUP'"
        + " AND run_id='run-followup-1' AND event IN ('CLEAR','CLEAR_ALL_SECTOR')", 2);
    check(runtime.complete(OWNER, "Q_ALL_FOLLOWUP", "", false).ok(), "same-run followup must complete Q_ALL_FOLLOWUP");
    // 场景 3：同 runId 先 (true, false) 后 (true, true) 时普通 CLEAR 任务不重复扣减
    checkCounter(db, "Q_ORD_FOLLOWUP_TWO", "CLEAR", STAGE, 2, 1);
    checkState(db, "Q_ORD_FOLLOWUP_TWO", "ACCEPTED");

    // 场景 2：同 runId 连续两次传 (true, true) 不双扣 CLEAR_ALL_SECTOR
    check(runtime.accept(OWNER, "Q_ALL_DUP_TWO").ok(), "accept Q_ALL_DUP_TWO failed");
    runtime.stageEvent(OWNER, STAGE, 1, true, "run-dup-all-1", null, true);
    runtime.stageEvent(OWNER, STAGE, 1, true, " run-dup-all-1 ", null, true);
    checkCounter(db, "Q_ALL_DUP_TWO", "CLEAR_ALL_SECTOR", STAGE, 2, 1);
    checkState(db, "Q_ALL_DUP_TWO", "ACCEPTED");
    checkCount(db, "SELECT COUNT(*) FROM p3_quest_stage_event WHERE character_id=? AND quest_id='Q_ALL_DUP_TWO'"
        + " AND run_id='run-dup-all-1' AND event IN ('CLEAR','CLEAR_ALL_SECTOR')", 2);

    // 场景 4：并发混合 (true, false) 与 (true, true) 仅扣减 1 次 CLEAR_ALL_SECTOR
    check(runtime.accept(OWNER, "Q_ALL_CONC_TWO").ok(), "accept Q_ALL_CONC_TWO failed");
    var start = new CountDownLatch(1);
    var failure = new AtomicReference<Throwable>();
    Thread normalClear = startConcurrentStageEvent(runtime, start, failure, "run-conc-all-1", false);
    Thread fullClear = startConcurrentStageEvent(runtime, start, failure, " run-conc-all-1 ", true);
    start.countDown();
    normalClear.join();
    fullClear.join();
    check(failure.get() == null, "concurrent mixed stageEvent failed: " + failure.get());
    checkCounter(db, "Q_ALL_CONC_TWO", "CLEAR_ALL_SECTOR", STAGE, 2, 1);
    checkState(db, "Q_ALL_CONC_TWO", "ACCEPTED");
    checkCount(db, "SELECT COUNT(*) FROM p3_quest_stage_event WHERE character_id=? AND quest_id='Q_ALL_CONC_TWO'"
        + " AND run_id='run-conc-all-1' AND event IN ('CLEAR','CLEAR_ALL_SECTOR')", 2);
  }

  private static void verifyStageEventPartialFailureRollback(Database db) throws Exception {
    var runtime = new QuestRuntimeDao(db, false);
    check(runtime.accept(OWNER, "Q_RUNID_ROLLBACK").ok(), "accept Q_RUNID_ROLLBACK failed");
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("CREATE TRIGGER stage_rollback_fault BEFORE UPDATE OF remaining_count "
          + "ON character_quest_counter WHEN OLD.quest_id='Q_RUNID_ROLLBACK' "
          + "BEGIN SELECT RAISE(ROLLBACK,'stage-counter-update-fault'); END");
    }
    try {
      runtime.stageEvent(OWNER, STAGE, 1, true, "run-rollback-1", null, false);
      throw new AssertionError("expected counter update failure");
    } catch (IllegalStateException expected) {
      check(expected.getCause() != null
          && expected.getCause().getMessage().contains("stage-counter-update-fault"),
          "unexpected rollback failure cause: " + expected);
    }
    checkCounter(db, "Q_RUNID_ROLLBACK", "CLEAR", STAGE, 2, 2);
    checkCount(db, "SELECT COUNT(*) FROM p3_quest_stage_event WHERE character_id=? AND quest_id='Q_RUNID_ROLLBACK' AND run_id='run-rollback-1'", 0);
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("DROP TRIGGER stage_rollback_fault");
    }
    runtime.stageEvent(OWNER, STAGE, 1, true, "run-rollback-1", null, false);
    checkCounter(db, "Q_RUNID_ROLLBACK", "CLEAR", STAGE, 2, 1);
    checkCount(db, "SELECT COUNT(*) FROM p3_quest_stage_event WHERE character_id=? AND quest_id='Q_RUNID_ROLLBACK' AND run_id='run-rollback-1'", 1);
  }

  private static void verifyInacceptableWhenCompleted(Database db, Path dbFile) throws Exception {
    deleteActive(db, "Q_REP_ONCE");
    deleteActive(db, "Q_DAILY_ONCE");
    var plain = new QuestRuntimeDao(db, false);
    var indexed = new QuestRuntimeDao(db, true);
    var rules = new QuestRulesDao(db);
    check(indexed.registerStageAvailable(OWNER, List.of("Q_REP_ONCE", "Q_DAILY_ONCE"), false) == 2,
        "initial registration for InacceptableWhenCompleted quests failed");
    completeRepeatCycle(plain, "Q_REP_ONCE");
    completeRepeatCycle(plain, "Q_DAILY_ONCE");
    try (var conn = db.open()) {
      check("QUEST_ALREADY_COMPLETED".equals(
          QuestEligibilityRules.eligibilityFailure(conn, OWNER, rules.find("Q_REP_ONCE"), false)),
          "eligibilityFailure must reject completed REPEAT quest with InacceptableWhenCompleted=true");
      check("QUEST_ALREADY_COMPLETED".equals(
          QuestEligibilityRules.eligibilityFailure(conn, OWNER, rules.find("Q_DAILY_ONCE"), false)),
          "eligibilityFailure must reject completed DAILY quest with InacceptableWhenCompleted=true");
    }
    check(plain.registerAvailable(OWNER, List.of("Q_REP_ONCE", "Q_DAILY_ONCE")) == 0,
        "plain registerAvailable must exclude InacceptableWhenCompleted quests");
    check(indexed.registerStageAvailable(OWNER, List.of("Q_REP_ONCE", "Q_DAILY_ONCE"), false) == 0,
        "indexed registerStageAvailable must exclude InacceptableWhenCompleted quests");
    var repReaccept = plain.accept(OWNER, "Q_REP_ONCE");
    check(!repReaccept.ok() && "QUEST_ALREADY_COMPLETED".equals(repReaccept.code()),
        "expected QUEST_ALREADY_COMPLETED for Q_REP_ONCE, got " + repReaccept.code());
    var dailyReaccept = plain.accept(OWNER, "Q_DAILY_ONCE");
    check(!dailyReaccept.ok() && "QUEST_ALREADY_COMPLETED".equals(dailyReaccept.code()),
        "expected QUEST_ALREADY_COMPLETED for Q_DAILY_ONCE, got " + dailyReaccept.code());
    insertActive(db, "Q_REP_ONCE", "重复");
    var report = QuestDeadlockDoctor.inspect(dbFile, 1L, OWNER);
    var expectedFinding = new QuestDeadlockDoctor.Finding(
        QuestDeadlockDoctor.Code.COMPLETED_ONCE, "Q_REP_ONCE", "", 0);
    check(report.findings().contains(expectedFinding),
        "QuestDeadlockDoctor must report COMPLETED_ONCE for InacceptableWhenCompleted=true");
    var staleComplete = plain.complete(OWNER, "Q_REP_ONCE", "", false);
    check(!staleComplete.ok() && "QUEST_ALREADY_COMPLETED".equals(staleComplete.code()),
        "stale active InacceptableWhenCompleted quest must be rejected on complete, got " + staleComplete.code());
    deleteActive(db, "Q_REP_ONCE");
  }

  private static void verifyExclusiveCompletionSequential(Database db) throws Exception {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute("DELETE FROM character_inventory WHERE character_id=" + OWNER);
    }
    var runtime = new QuestRuntimeDao(db, false);
    insertActive(db, "Q_EXCL_A", "支线");
    insertActive(db, "Q_EXCL_B", "支线");
    long goldBefore = goldOf(db);
    var first = runtime.complete(OWNER, "Q_EXCL_A", "", false);
    check(first.ok(), "first exclusive quest Q_EXCL_A must complete");
    var second = runtime.complete(OWNER, "Q_EXCL_B", "", false);
    check(!second.ok() && "EXCLUSIVE_QUEST_ACTIVE|Q_EXCL_A".equals(second.code()),
        "expected EXCLUSIVE_QUEST_ACTIVE|Q_EXCL_A, got " + second.code());
    check(goldOf(db) == goldBefore + 500L, "second exclusive quest must not grant gold");
    checkCount(db, "SELECT COUNT(*) FROM character_quest_history WHERE character_id=? AND quest_id='Q_EXCL_A'", 1);
    checkCount(db, "SELECT COUNT(*) FROM character_quest_history WHERE character_id=? AND quest_id='Q_EXCL_B'", 0);
    checkCount(db, "SELECT COUNT(*) FROM character_quest_reward_event WHERE character_id=? AND quest_id='Q_EXCL_B'", 0);
    checkCount(db, "SELECT COUNT(*) FROM character_inventory WHERE character_id=?", 0);
    deleteActive(db, "Q_EXCL_B");
  }

  private static void verifyExclusiveCompletionConcurrent(Database db) throws Exception {
    var runtime = new QuestRuntimeDao(db, false);
    insertActive(db, "Q_CONC_A", "支线");
    insertActive(db, "Q_CONC_B", "支线");
    long goldBefore = goldOf(db);
    var ready = new CountDownLatch(2);
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      Future<QuestRuntimeDao.Outcome> futureA = pool.submit(() -> completeAtBarrier(runtime, "Q_CONC_A", ready, start));
      Future<QuestRuntimeDao.Outcome> futureB = pool.submit(() -> completeAtBarrier(runtime, "Q_CONC_B", ready, start));
      ready.await();
      start.countDown();
      var outA = futureA.get();
      var outB = futureB.get();
      check(outA.ok() ^ outB.ok(), "exactly one concurrent exclusive quest must succeed");
      String winner = outA.ok() ? "Q_CONC_A" : "Q_CONC_B";
      var loser = outA.ok() ? outB : outA;
      check(("EXCLUSIVE_QUEST_ACTIVE|" + winner).equals(loser.code()),
          "expected EXCLUSIVE_QUEST_ACTIVE|" + winner + ", got " + loser.code());
    }
    check(goldOf(db) == goldBefore + 700L, "concurrent exclusive quests must only grant one reward");
    checkCount(db, "SELECT COUNT(*) FROM character_quest_history WHERE character_id=? AND quest_id IN ('Q_CONC_A','Q_CONC_B')", 1);
    checkCount(db, "SELECT COUNT(*) FROM character_quest_reward_event WHERE character_id=? AND quest_id IN ('Q_CONC_A','Q_CONC_B')", 1);
    deleteActive(db, "Q_CONC_A");
    deleteActive(db, "Q_CONC_B");
  }

  private static QuestRuntimeDao.Outcome completeAtBarrier(
      QuestRuntimeDao runtime, String questId, CountDownLatch ready, CountDownLatch start) throws Exception {
    ready.countDown();
    start.await();
    return runtime.complete(OWNER, questId, "", false);
  }

  private static void insertActive(Database db, String questId, String questType) throws Exception {
    try (var conn = db.open();
        var ps = conn.prepareStatement("INSERT OR REPLACE INTO character_quest"
            + "(character_id,quest_id,state,state_num,source,on_notice,quest_type)"
            + " VALUES(?,?,'ACCEPTED',3,'test',0,?)")) {
      ps.setLong(1, OWNER);
      ps.setString(2, questId);
      ps.setString(3, questType);
      ps.executeUpdate();
    }
  }

  private static void deleteActive(Database db, String questId) throws Exception {
    try (var conn = db.open();
        var ps = conn.prepareStatement("DELETE FROM character_quest WHERE character_id=? AND quest_id=?")) {
      ps.setLong(1, OWNER);
      ps.setString(2, questId);
      ps.executeUpdate();
    }
  }

  private static long goldOf(Database db) throws Exception {
    try (var conn = db.open()) {
      return QuestEligibilityRules.number(conn, "SELECT gold FROM game_character WHERE id=?", OWNER);
    }
  }

  private static void completeRepeatCycle(QuestRuntimeDao runtime, String questId) {
    check(runtime.accept(OWNER, questId).ok(), "accept failed for " + questId);
    runtime.refresh(OWNER);
    check(runtime.complete(OWNER, questId, "", false).ok(), "complete failed for " + questId);
  }

  private static void verifyExpiryAndTimedItemFiltering(Database db) throws Exception {
    clearInventory(db);
    insertInv(db, 0, "ITEM_COLLECT", 1L, 3, "2020-01-01 00:00:00");
    insertInv(db, 1, "ITEM_COLLECT", 1L, 2, "2099-01-01 00:00:00");
    insertInv(db, 2, "ITEM_COLLECT", 1L, 1, null);
    var runtime = new QuestRuntimeDao(db, false);
    var rules = new QuestRulesDao(db);
    try (var conn = db.open()) {
      check(RewardInventory.count(conn, OWNER, "ITEM_COLLECT", true) == 3L, "allowExpirable=true must be 3");
      check(RewardInventory.count(conn, OWNER, "ITEM_COLLECT", false) == 1L, "allowExpirable=false must be 1");
      check(runtime.accept(OWNER, "Q_EXP_DISALLOW").ok(), "accept Q_EXP_DISALLOW failed");
      check(!QuestCollectionProgress.ready(conn, OWNER, rules.find("Q_EXP_DISALLOW")),
          "timed/expired items must not satisfy IsAllowExpirableItems=false");
      var drops = new ArrayList<MonsterLootDao.Item>();
      QuestCollectionProgress.appendCollectibles(
          conn, OWNER, "run-exp", "sec-1", STAGE, "NORMAL", "NPC_DROP", "NORMAL", drops,
          new java.util.Random(1L));
      check(drops.size() == 1 && "ITEM_COLLECT".equals(drops.get(0).id()),
          "drop deficit must ignore expirable items when IsAllowExpirableItems=false");
    }
    var denied = runtime.complete(OWNER, "Q_EXP_DISALLOW", "", false);
    check(!denied.ok() && "NOT_COMPLETABLE".equals(denied.code()),
        "expected NOT_COMPLETABLE, got " + denied.code());
    checkCount(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=?"
        + " AND item_id='ITEM_COLLECT'", 6);
    insertInv(db, 3, "ITEM_COLLECT", 1L, 1, null);
    check(runtime.complete(OWNER, "Q_EXP_DISALLOW", "", false).ok(), "2 permanent items must complete");
    checkCount(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=?"
        + " AND item_id='ITEM_COLLECT' AND coalesce(expire_time,'')=''", 0);
    checkCount(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=?"
        + " AND item_id='ITEM_COLLECT' AND expire_time='2099-01-01 00:00:00'", 2);
    checkCount(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=?"
        + " AND item_id='ITEM_COLLECT' AND expire_time='2020-01-01 00:00:00'", 3);
    check(runtime.accept(OWNER, "Q_EXP_ALLOW").ok(), "accept Q_EXP_ALLOW failed");
    check(runtime.complete(OWNER, "Q_EXP_ALLOW", "", false).ok(), "default quest must accept non-expired timed");
    checkCount(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=?"
        + " AND item_id='ITEM_COLLECT' AND expire_time='2099-01-01 00:00:00'", 0);
    checkCount(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=?"
        + " AND item_id='ITEM_COLLECT' AND expire_time='2020-01-01 00:00:00'", 3);
    var acceptDenied = runtime.accept(OWNER, "Q_ACCEPT_ITEM");
    check(!acceptDenied.ok() && "ACCEPT_ITEM_REQUIRED|ITEM_COLLECT|1".equals(acceptDenied.code()),
        "expired item must not satisfy accept requirement, got " + acceptDenied.code());
  }

  private static void verifyPermanentStackIsolationAndFullBagRollback(Database db) throws Exception {
    clearInventory(db);
    insertInv(db, 0, "ITEM_REWARD", 2L, 1, "2099-01-01 00:00:00");
    try (var conn = db.open(); var tx = new org.jfzr.feature.WriteTxn(conn)) {
      RewardInventory.give(conn, OWNER, "ITEM_REWARD", 5);
      tx.commit();
    }
    checkCount(db, "SELECT stack_count FROM character_inventory WHERE character_id=? AND slot_index=0"
        + " AND expire_time='2099-01-01 00:00:00'", 1);
    checkCount(db, "SELECT stack_count FROM character_inventory WHERE character_id=?"
        + " AND item_id='ITEM_REWARD' AND expire_time IS NULL", 5);
    clearInventory(db);
    insertInv(db, 0, "ITEM_REWARD", 2L, 1, "2099-01-01 00:00:00");
    insertInv(db, 1, "ITEM_COLLECT", 1L, 3, null);
    insertInv(db, 2, "ITEM_FILLER", 3L, 1, null);
    insertInv(db, 3, "ITEM_FILLER", 3L, 1, null);
    var runtime = new QuestRuntimeDao(db, false);
    check(runtime.accept(OWNER, "Q_EXP_FULL").ok(), "accept Q_EXP_FULL failed");
    runtime.refresh(OWNER);
    var full = runtime.complete(OWNER, "Q_EXP_FULL", "", false);
    check(!full.ok() && "INVENTORY_FULL".equals(full.code()), "expected INVENTORY_FULL, got " + full.code());
    checkState(db, "Q_EXP_FULL", "COMPLETABLE");
    checkCount(db, "SELECT COUNT(*) FROM character_quest_history WHERE character_id=? AND quest_id='Q_EXP_FULL'", 0);
    checkCount(db, "SELECT stack_count FROM character_inventory WHERE character_id=? AND item_id='ITEM_COLLECT'", 3);
    checkCount(db, "SELECT stack_count FROM character_inventory WHERE character_id=? AND slot_index=0"
        + " AND expire_time='2099-01-01 00:00:00'", 1);
  }

  private static void verifyConcurrentQuestSubmission(Database db) throws Exception {
    clearInventory(db);
    insertInv(db, 0, "ITEM_COLLECT", 1L, 4, null);
    var runtime = new QuestRuntimeDao(db, false);
    check(runtime.accept(OWNER, "Q_CONCURRENT").ok(), "accept Q_CONCURRENT failed");
    runtime.refresh(OWNER);
    var barrier = new CyclicBarrier(2);
    var pool = Executors.newFixedThreadPool(2);
    try {
      Future<QuestRuntimeDao.Outcome> first = pool.submit(() -> {
        barrier.await();
        return runtime.complete(OWNER, "Q_CONCURRENT", "", false);
      });
      Future<QuestRuntimeDao.Outcome> second = pool.submit(() -> {
        barrier.await();
        return runtime.complete(OWNER, "Q_CONCURRENT", "", false);
      });
      var outcomes = List.of(first.get(), second.get());
      long okCount = outcomes.stream().filter(QuestRuntimeDao.Outcome::ok).count();
      long rejected = outcomes.stream()
          .filter(o -> !o.ok() && ("NOT_ACTIVE".equals(o.code()) || "QUEST_ALREADY_COMPLETED".equals(o.code())))
          .count();
      check(okCount == 1 && rejected == 1, "expected 1 OK + 1 rejected, got " + outcomes);
    } finally {
      pool.shutdownNow();
    }
    checkCount(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=?"
        + " AND item_id='ITEM_COLLECT'", 2);
    checkCount(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=?"
        + " AND item_id='ITEM_REWARD' AND expire_time IS NULL", 3);
  }

  private static void clearInventory(Database db) throws Exception {
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("DELETE FROM character_inventory WHERE character_id=" + OWNER);
    }
  }

  private static void insertInv(
      Database db, int slot, String itemId, long rowId, int count, String expireTime) throws Exception {
    try (var conn = db.open();
        var ps = conn.prepareStatement("INSERT INTO character_inventory(character_id,slot_key,slot_index,"
            + "item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
            + "expire_time) VALUES(?,?,?,?,0,?,?,'NORMAL',0,?,0,2,?)")) {
      ps.setLong(1, OWNER);
      ps.setInt(2, org.jfzr.util.SlotKey.of(slot));
      ps.setInt(3, slot);
      ps.setLong(4, 1000L + slot);
      ps.setString(5, itemId);
      ps.setLong(6, rowId);
      ps.setInt(7, count);
      ps.setString(8, expireTime);
      ps.executeUpdate();
    }
  }

  private static void checkCounter(Database db, String quest, String kind, String target,
      int required, int remaining) throws Exception {
    try (var conn = db.open();
        var ps = conn.prepareStatement("SELECT required_count,remaining_count FROM character_quest_counter"
            + " WHERE character_id=? AND quest_id=? AND kind=? AND target=?")) {
      ps.setLong(1, OWNER);
      ps.setString(2, quest);
      ps.setString(3, kind);
      ps.setString(4, target);
      try (var rows = ps.executeQuery()) {
        check(rows.next(), "missing counter " + quest + "/" + kind + "/" + target);
        check(rows.getInt(1) == required && rows.getInt(2) == remaining,
            "unexpected counter " + quest + "/" + kind + ": req=" + rows.getInt(1) + " rem=" + rows.getInt(2));
      }
    }
  }

  private static void checkState(Database db, String quest, String expected) throws Exception {
    try (var conn = db.open()) {
      String actual = QuestProgressStore.readState(conn, OWNER, quest, "");
      check(expected.equals(actual), "state mismatch for " + quest + ": expected=" + expected + " actual=" + actual);
    }
  }

  private static void checkCount(Database db, String sql, long expected) throws Exception {
    try (var conn = db.open()) {
      long actual = QuestEligibilityRules.number(conn, sql, OWNER);
      check(actual == expected, "count mismatch: expected=" + expected + " actual=" + actual + " sql=" + sql);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
