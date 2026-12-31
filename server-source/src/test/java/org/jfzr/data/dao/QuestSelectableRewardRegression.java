// 【模块职责】验证普通交任务 0x0138 与批量完成 0xC752 复用一致的可选奖励职业装备类别校验与回滚语义。
// 【上游入口与下游输出】使用隔离临时 SQLite 库调用 QuestRuntimeDao.complete 与 QuestRewardGrantor；不触碰玩家存档。
// 【线程模型与不变量】单线程串行执行；非法跨职业选择必须回滚事务，不归档任务、不扣减物品、不发奖励。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建服务端后编译并运行本类，同时覆盖本职业装备、异职业装备、通用道具与全不匹配边界。
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import org.jfzr.data.Database;

public final class QuestSelectableRewardRegression {
  private static final long WARRIOR_ID = 101L;

  private QuestSelectableRewardRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("quest-selectable-reward-");
    Path file = dir.resolve("fixture.db");
    try (var db = new Database(file.toString())) {
      verifyIndependentCatalogRewards(db);
      seedDatabase(db);
      verifyHelperRules(db);
      var runtime = new QuestRuntimeDao(db);
      verifyCrossClassRejectedAndSameClassAccepted(db, runtime);
      verifyUnrestrictedItemAccepted(db, runtime);
      verifyAllIncompatibleBoundary(db, runtime);
      verifyNoSelectableItems(db, runtime);
      System.out.println("PASS QuestSelectableRewardRegression");
    } finally {
      Files.deleteIfExists(file);
      Files.deleteIfExists(dir.resolve("fixture.db-wal"));
      Files.deleteIfExists(dir.resolve("fixture.db-shm"));
      Files.deleteIfExists(dir);
    }
  }

  static void verifyIndependentCatalogRewards(Database db) throws Exception {
    var catalog = new P12ContentCatalogDao(db);
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE Quest(Id TEXT PRIMARY KEY, Level INTEGER)");
      sql.execute("INSERT INTO Quest VALUES('catalog-quest',7)");
      checkCatalogReward(catalog, 0L, "");
      sql.execute("ALTER TABLE Quest ADD COLUMN CompleteReward_Gold INTEGER DEFAULT 125");
      checkCatalogReward(catalog, 125L, "");
      sql.execute("ALTER TABLE Quest ADD COLUMN CompleteReward_Title TEXT DEFAULT 'Scholar'");
      checkCatalogReward(catalog, 125L, "Scholar");
      sql.execute("ALTER TABLE Quest DROP COLUMN CompleteReward_Gold");
      checkCatalogReward(catalog, 0L, "Scholar");
      check(catalog.findQuestReward("missing-quest").isEmpty(), "absent quest remains absent");
      sql.execute("DROP TABLE Quest");
    }
  }

  private static void checkCatalogReward(P12ContentCatalogDao catalog, long gold, String title) {
    var expected = new P12ContentCatalogDao.QuestRewardRecord("catalog-quest", 7, gold, title);
    check(expected.equals(catalog.findQuestReward("catalog-quest").orElseThrow()),
        "independent quest rewards: gold=" + gold + ", title=" + title);
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    try (var conn = db.open(); var sql = conn.createStatement()) {
      seedStaticTables(sql);
      seedCatalogRows(sql);
      seedCharacterAndQuests(sql);
    }
  }

  private static void seedStaticTables(Statement sql) throws Exception {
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

  private static void seedCatalogRows(Statement sql) throws Exception {
    sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");
    sql.execute("INSERT INTO ClassInfo VALUES(1,'WARRIOR','1','HEAVYARMOR|GREATSWORD')");
    sql.execute("INSERT INTO ItemInfo VALUES"
        + "(1,'war_armor','EQUIP',1,0,'COMMON',100.0,'HEAVYARMOR'),"
        + "(2,'mage_robe','EQUIP',1,0,'COMMON',100.0,'CLOTHARMOR'),"
        + "(3,'common_potion','CONSUME',99,0,'COMMON',0.0,NULL),"
        + "(4,'blank_cat_mat','CONSUME',99,0,'COMMON',0.0,'   '),"
        + "(5,'quest_token','CONSUME',99,0,'COMMON',0.0,'')");
    sql.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES"
        + "(0,'ROLE','EQUIP','装备',''),(1,'ROLE','CONSUME','消耗','')");
    sql.execute("INSERT OR IGNORE INTO quest_reward_by_level VALUES(1,10,50),(5,20,100)");
    sql.execute("INSERT OR IGNORE INTO quest_category_zh VALUES('MAIN','主线'),('SIDE','支线')");
    sql.execute("INSERT OR IGNORE INTO character_exp_curve VALUES(1,1000),(10,5000)");
    sql.execute("INSERT OR REPLACE INTO gameplay_setting(key,value) VALUES"
        + "('progression.max_level','70'),('quest.batch_main_level_gap','3')");
    sql.execute("INSERT INTO SkillPointInfo VALUES(1,'WARRIOR')");
    sql.execute("INSERT INTO SkillPointPerLevelInfo VALUES(1,'SkillPointInfo','1','(1, 70)',1)");
  }

  private static void seedCharacterAndQuests(Statement sql) throws Exception {
    sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'tester','x')");
    sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) "
        + "VALUES(101,1,0,'WarHero',1,10,0,500)");
    sql.execute("INSERT INTO character_progression(character_id,skill_points) VALUES(101,0)");
    sql.execute("INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
        + "tab,item_row_id,item_id,stack_count,equipped,option_choice) "
        + "VALUES(1,101,100,0,1001,1,5,'quest_token',1,0,'')");
    insertQuestRule(sql, "Q_MULTI", "SIDE", 5, """
        <Quest><CompleteReward>
          <ItemsToRemove><item type="pair"><key value="quest_token"/><value value="1"/></item></ItemsToRemove>
          <SelectableItems>
            <item type="pair"><key value="war_armor"/><value value="1"/></item>
            <item type="pair"><key value="mage_robe"/><value value="1"/></item>
            <item type="pair"><key value="common_potion"/><value value="2"/></item>
          </SelectableItems>
        </CompleteReward></Quest>""");
    insertQuestRule(sql, "Q_COMMON", "SIDE", 5, """
        <Quest><CompleteReward><SelectableItems>
          <item type="pair"><key value="mage_robe"/><value value="1"/></item>
          <item type="pair"><key value="common_potion"/><value value="3"/></item>
          <item type="pair"><key value="blank_cat_mat"/><value value="2"/></item>
        </SelectableItems></CompleteReward></Quest>""");
    insertQuestRule(sql, "Q_ALL_BAD", "MAIN", 1, """
        <Quest><CompleteReward><SelectableItems>
          <item type="pair"><key value="mage_robe"/><value value="1"/></item>
        </SelectableItems></CompleteReward></Quest>""");
    insertQuestRule(sql, "Q_NO_SELECT", "SIDE", 5, "<Quest><CompleteReward/></Quest>");
  }

  private static void insertQuestRule(Statement sql, String id, String category, int level, String xml)
      throws Exception {
    sql.execute("INSERT INTO Quest VALUES(NULL,'" + id + "','" + category + "','Quest/Quest_CN.xml')");
    sql.execute("INSERT INTO quest_rule_definition(quest_id,category,level,definition_xml) VALUES('"
        + id + "','" + category + "'," + level + ",'" + xml.replace("'", "''") + "')");
    sql.execute("INSERT INTO character_quest(character_id,quest_id,state,state_num,quest_type) "
        + "VALUES(101,'" + id + "','COMPLETABLE',1,'" + category + "')");
  }

  private static void verifyHelperRules(Database db) throws Exception {
    var warrior = new QuestRuntimeDao.Role(10, "WARRIOR", "HEAVYARMOR|GREATSWORD", 500L);
    var noCats = new QuestRuntimeDao.Role(10, "NOVICE", null, 500L);
    try (var conn = db.open()) {
      check(QuestRewardGrantor.isSelectableForRole(conn, warrior, "war_armor"), "same-class allowed");
      check(!QuestRewardGrantor.isSelectableForRole(conn, warrior, "mage_robe"), "cross-class blocked");
      check(QuestRewardGrantor.isSelectableForRole(conn, warrior, "common_potion"), "null category allowed");
      check(QuestRewardGrantor.isSelectableForRole(conn, warrior, "blank_cat_mat"), "blank category allowed");
      check(!QuestRewardGrantor.isSelectableForRole(conn, warrior, "unknown_item"), "missing item blocked");
      check(QuestRewardGrantor.isSelectableForRole(conn, noCats, "common_potion"), "null role cats + common");
      check(!QuestRewardGrantor.isSelectableForRole(conn, noCats, "war_armor"), "null role cats + equip");
    }
  }

  private static void verifyCrossClassRejectedAndSameClassAccepted(Database db, QuestRuntimeDao runtime)
      throws Exception {
    var rejected = runtime.complete(WARRIOR_ID, "Q_MULTI", "mage_robe", false);
    check(!rejected.ok() && "INVALID_SELECTION".equals(rejected.code()), "cross-class must fail");
    try (var conn = db.open()) {
      check("COMPLETABLE".equals(questState(conn, "Q_MULTI")), "active quest must stay COMPLETABLE");
      check(count(conn, "SELECT COUNT(*) FROM character_quest_history WHERE quest_id='Q_MULTI'") == 0,
          "rejected quest must not be archived");
      check(count(conn, "SELECT COUNT(*) FROM character_quest_reward_event WHERE quest_id='Q_MULTI'") == 0,
          "rejected quest must not record reward event");
      check(RewardInventory.count(conn, WARRIOR_ID, "quest_token") == 1, "token must not be removed");
      check(RewardInventory.count(conn, WARRIOR_ID, "mage_robe") == 0, "mage_robe must not be granted");
      check(gold(conn) == 500L, "gold must stay unchanged");
    }
    var accepted = runtime.complete(WARRIOR_ID, "Q_MULTI", "war_armor", false);
    check(accepted.ok() && accepted.changed(), "same-class equip must succeed: " + accepted.code());
    try (var conn = db.open()) {
      check(questState(conn, "Q_MULTI").isEmpty(), "completed quest must leave active table");
      check(count(conn, "SELECT COUNT(*) FROM character_quest_history "
          + "WHERE quest_id='Q_MULTI' AND reward='war_armor'") == 1, "history must record war_armor");
      check(RewardInventory.count(conn, WARRIOR_ID, "quest_token") == 0, "token must be consumed");
      check(RewardInventory.count(conn, WARRIOR_ID, "war_armor") == 1, "war_armor must be granted");
    }
  }

  private static void verifyUnrestrictedItemAccepted(Database db, QuestRuntimeDao runtime) throws Exception {
    var ok = runtime.complete(WARRIOR_ID, "Q_COMMON", "common_potion", false);
    check(ok.ok() && ok.changed(), "common potion must succeed for any class");
    try (var conn = db.open()) {
      check(RewardInventory.count(conn, WARRIOR_ID, "common_potion") == 3, "potion count mismatch");
    }
  }

  private static void verifyAllIncompatibleBoundary(Database db, QuestRuntimeDao runtime) throws Exception {
    var normal = runtime.complete(WARRIOR_ID, "Q_ALL_BAD", "mage_robe", false);
    check(!normal.ok() && "INVALID_SELECTION".equals(normal.code()), "normal all-incompatible rejected");
    var batch = runtime.complete(WARRIOR_ID, "Q_ALL_BAD", "", true);
    check(!batch.ok() && "INVALID_SELECTION".equals(batch.code()), "batch all-incompatible rejected");
    try (var conn = db.open()) {
      check("COMPLETABLE".equals(questState(conn, "Q_ALL_BAD")), "all-bad quest remains COMPLETABLE");
      check(count(conn, "SELECT COUNT(*) FROM character_quest_history WHERE quest_id='Q_ALL_BAD'") == 0,
          "all-bad quest not archived");
      check(RewardInventory.count(conn, WARRIOR_ID, "mage_robe") == 0, "mage_robe never granted");
    }
  }

  private static void verifyNoSelectableItems(Database db, QuestRuntimeDao runtime) throws Exception {
    var bad = runtime.complete(WARRIOR_ID, "Q_NO_SELECT", "common_potion", false);
    check(!bad.ok() && "INVALID_SELECTION".equals(bad.code()), "unexpected selection must fail");
    var ok = runtime.complete(WARRIOR_ID, "Q_NO_SELECT", "", false);
    check(ok.ok() && ok.changed(), "empty selection must succeed when SelectableItems is empty");
    try (var conn = db.open()) {
      check(count(conn, "SELECT COUNT(*) FROM character_quest_history WHERE quest_id='Q_NO_SELECT'") == 1,
          "no-select quest must archive");
    }
  }

  private static String questState(Connection conn, String questId) throws Exception {
    return QuestProgressStore.readState(conn, WARRIOR_ID, questId, "");
  }

  private static long count(Connection conn, String sql) throws Exception {
    return QuestEligibilityRules.number(conn, sql);
  }

  private static long gold(Connection conn) throws Exception {
    return QuestEligibilityRules.number(conn, "SELECT gold FROM game_character WHERE id=?", WARRIOR_ID);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
