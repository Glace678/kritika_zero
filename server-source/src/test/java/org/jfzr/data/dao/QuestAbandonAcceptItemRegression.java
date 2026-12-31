// 【模块职责】验证放弃带前置任务道具任务时的全额回收判定、ACCEPT 回执保留/清除、不可放弃保护与 COMPLETE 防重发隔离。
// 【上游入口与下游输出】使用隔离临时 SQLite 正式 schema 夹具调用 QuestRuntimeDao 与 QuestDao；不触碰真实存档。
// 【线程模型与不变量】单线程串行执行；道具回收、进度清理与 ACCEPT 键删除须在同一事务内原子提交或回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建服务端后编译并运行本类，覆盖全额回收清回执、存仓/穿戴/部分移出/移除保留回执防刷、双入口不可放弃与 COMPLETE 保护。
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import org.jfzr.data.Database;

public final class QuestAbandonAcceptItemRegression {
  private static final long HERO_ID = 201L;

  private QuestAbandonAcceptItemRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("quest-abandon-accept-item-");
    Path file = dir.resolve("fixture.db");
    try (var db = new Database(file.toString())) {
      seedDatabase(db);
      var runtime = new QuestRuntimeDao(db);
      var legacy = new QuestDao(db);
      verifyLostItemAbandonReacceptComplete(db, runtime);
      verifyBankedItemAbandonPreservesAcceptReceipt(db, runtime);
      verifyEquippedItemAbandonPreservesAcceptReceipt(db, runtime);
      verifyPartialItemAbandonReclaimsRemainingAndPreservesReceipt(db, runtime);
      verifyDirectAbandonReclaimAndAntiDupe(db, runtime);
      verifyCannotGiveUpParity(db, runtime, legacy);
      verifyCompleteIdempotencyProtected(db, runtime, legacy);
      verifyAtomicRollbackOnFailure(db, runtime);
      System.out.println("PASS QuestAbandonAcceptItemRegression");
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
    sql.execute("CREATE TABLE IF NOT EXISTS p8_bank_item("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, owner_id INTEGER NOT NULL, "
        + "category INTEGER NOT NULL, page INTEGER NOT NULL, slot INTEGER NOT NULL, "
        + "item_row_id INTEGER NOT NULL, item_id TEXT NOT NULL, stack_count INTEGER NOT NULL, "
        + "enhance_level INTEGER NOT NULL DEFAULT 0, grade TEXT NOT NULL DEFAULT '', "
        + "durability REAL NOT NULL DEFAULT 0, option_choice TEXT NOT NULL DEFAULT '', "
        + "is_bound INTEGER NOT NULL DEFAULT 0, UNIQUE(owner_id, category, page, slot))");
  }

  private static void seedCatalogRows(Statement sql) throws Exception {
    sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");
    sql.execute("INSERT INTO ClassInfo VALUES(1,'WARRIOR','1','HEAVYARMOR|GREATSWORD')");
    sql.execute("INSERT INTO ItemInfo VALUES"
        + "(1,'quest_badge','CONSUME',99,0,'COMMON',0.0,''),"
        + "(2,'quest_seal','CONSUME',99,0,'COMMON',0.0,''),"
        + "(3,'main_key','CONSUME',99,0,'COMMON',0.0,''),"
        + "(4,'lock_key','CONSUME',99,0,'COMMON',0.0,''),"
        + "(5,'bank_token','CONSUME',99,0,'COMMON',0.0,''),"
        + "(6,'equip_charm','EQUIP',1,0,'COMMON',100.0,''),"
        + "(7,'partial_shard','CONSUME',99,0,'COMMON',0.0,''),"
        + "(8,'complete_token','CONSUME',99,0,'COMMON',0.0,'')");
    sql.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES"
        + "(0,'ROLE','EQUIP','装备',''),(1,'ROLE','CONSUME','消耗','')");
    sql.execute("INSERT OR IGNORE INTO quest_reward_by_level VALUES(1,10,50),(5,20,100)");
    sql.execute("INSERT OR IGNORE INTO quest_category_zh VALUES('MAIN','主线'),('SIDE','支线')");
    sql.execute("INSERT OR IGNORE INTO character_exp_curve VALUES(1,1000),(10,5000)");
    sql.execute("INSERT OR REPLACE INTO gameplay_setting(key,value) VALUES"
        + "('progression.max_level','70'),('quest.batch_main_level_gap','3'),"
        + "('quest.max_accepted','30')");
    sql.execute("INSERT INTO SkillPointInfo VALUES(1,'WARRIOR')");
    sql.execute("INSERT INTO SkillPointPerLevelInfo VALUES(1,'SkillPointInfo','1','(1, 70)',1)");
  }

  private static void seedCharacterAndQuests(Statement sql) throws Exception {
    sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'tester','x')");
    sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) "
        + "VALUES(201,1,0,'QuestHero',1,10,0,500)");
    sql.execute("INSERT INTO character_progression(character_id,skill_points) VALUES(201,0)");
    insertQuestRule(sql, "Q_LOST_RECOVER", "SIDE", 5, """
        <Quest>
          <AcceptReward><ItemsToGive>
            <item type="pair"><key value="quest_badge"/><value value="1"/></item>
          </ItemsToGive></AcceptReward>
          <CompleteCondition><Items>
            <item type="pair"><key value="quest_badge"/><value value="1"/></item>
          </Items></CompleteCondition>
          <CompleteReward><ItemsToRemove>
            <item type="pair"><key value="quest_badge"/><value value="1"/></item>
          </ItemsToRemove></CompleteReward>
        </Quest>""");
    insertQuestRule(sql, "Q_ANTI_DUPE", "SIDE", 5, """
        <Quest>
          <AcceptReward><ItemsToGive>
            <item type="pair"><key value="quest_seal"/><value value="1"/></item>
          </ItemsToGive></AcceptReward>
          <CompleteReward/>
        </Quest>""");
    insertQuestRule(sql, "Q_CANNOT_GIVEUP", "MAIN", 5, """
        <Quest>
          <CannotGiveUp value="true"/>
          <AcceptReward><ItemsToGive>
            <item type="pair"><key value="main_key"/><value value="1"/></item>
          </ItemsToGive></AcceptReward>
          <CompleteReward/>
        </Quest>""");
    insertQuestRule(sql, "Q_UNABLE_GIVEUP", "MAIN", 5, """
        <Quest>
          <UnableToGiveUp value="true"/>
          <AcceptReward><ItemsToGive>
            <item type="pair"><key value="lock_key"/><value value="1"/></item>
          </ItemsToGive></AcceptReward>
          <CompleteReward/>
        </Quest>""");
    insertQuestRule(sql, "Q_BANK_GUARD", "SIDE", 5, """
        <Quest>
          <AcceptReward>
            <ItemsToGive>
              <item type="pair"><key value="bank_token"/><value value="1"/></item>
            </ItemsToGive>
            <LicensesToGive>
              <item type="pair"><key value="STAGE_BANK_GUARD"/><value value="NORMAL"/></item>
            </LicensesToGive>
          </AcceptReward>
          <CompleteReward/>
        </Quest>""");
    insertQuestRule(sql, "Q_EQUIP_GUARD", "SIDE", 5, """
        <Quest>
          <AcceptReward><ItemsToGive>
            <item type="pair"><key value="equip_charm"/><value value="1"/></item>
          </ItemsToGive></AcceptReward>
          <CompleteReward/>
        </Quest>""");
    insertQuestRule(sql, "Q_PARTIAL_GUARD", "SIDE", 5, """
        <Quest>
          <AcceptReward><ItemsToGive>
            <item type="pair"><key value="partial_shard"/><value value="3"/></item>
          </ItemsToGive></AcceptReward>
          <CompleteReward/>
        </Quest>""");
    insertQuestRule(sql, "Q_COMPLETE_PROTECT", "SIDE", 5, """
        <Quest>
          <AcceptReward><ItemsToGive>
            <item type="pair"><key value="complete_token"/><value value="1"/></item>
          </ItemsToGive></AcceptReward>
          <CompleteCondition><Items>
            <item type="pair"><key value="complete_token"/><value value="1"/></item>
          </Items></CompleteCondition>
          <CompleteReward><ItemsToRemove>
            <item type="pair"><key value="complete_token"/><value value="1"/></item>
          </ItemsToRemove></CompleteReward>
        </Quest>""");
  }

  private static void insertQuestRule(
      Statement sql, String id, String category, int level, String xml) throws Exception {
    sql.execute("INSERT INTO Quest VALUES(NULL,'" + id + "','" + category + "','Quest/Quest_CN.xml')");
    sql.execute("INSERT INTO quest_rule_definition(quest_id,category,level,definition_xml) VALUES('"
        + id + "','" + category + "'," + level + ",'" + xml.replace("'", "''") + "')");
    sql.execute("INSERT INTO character_quest(character_id,quest_id,state,state_num,quest_type) "
        + "VALUES(201,'" + id + "','AVAILABLE',2,'" + category + "')");
  }

  private static void verifyLostItemAbandonReacceptComplete(Database db, QuestRuntimeDao runtime)
      throws Exception {
    var first = runtime.accept(HERO_ID, "Q_LOST_RECOVER");
    check(first.ok() && first.changed(), "first accept must succeed: " + first.code());
    try (var conn = db.open()) {
      check(RewardInventory.count(conn, HERO_ID, "quest_badge") == 1, "first accept itemCount=1");
      check(acceptEventCount(conn, "Q_LOST_RECOVER") == 1, "first accept ACCEPT row=1");
      RewardInventory.remove(conn, HERO_ID, "quest_badge", 1, true);
      check(RewardInventory.count(conn, HERO_ID, "quest_badge") == 0, "simulated item removal");
    }

    var outcome = runtime.giveUpWithOutcome(HERO_ID, "Q_LOST_RECOVER");
    check(outcome.changed(), "abandon after item removal must succeed");
    check(outcome.removed().isEmpty(), "no unequipped item left to reclaim");
    try (var conn = db.open()) {
      check("AVAILABLE".equals(questState(conn, "Q_LOST_RECOVER")), "state back to AVAILABLE");
      check(acceptEventCount(conn, "Q_LOST_RECOVER") == 1,
          "ACCEPT row must be preserved when reclaim is incomplete");
    }

    var reaccept = runtime.accept(HERO_ID, "Q_LOST_RECOVER");
    check(reaccept.ok() && reaccept.changed(), "re-accept must succeed: " + reaccept.code());
    try (var conn = db.open()) {
      check(RewardInventory.count(conn, HERO_ID, "quest_badge") == 0,
          "re-accept must not re-grant removed accept item");
      check(RewardInventory.totalCount(conn, HERO_ID, "quest_badge") == 0,
          "total holdings must not grow after re-accept");
      check(acceptEventCount(conn, "Q_LOST_RECOVER") == 1, "ACCEPT row remains 1");
      String state = questState(conn, "Q_LOST_RECOVER");
      check("ACCEPTED".equals(state) || "COMPLETABLE".equals(state), "re-accepted state=" + state);
    }
  }

  private static void verifyBankedItemAbandonPreservesAcceptReceipt(
      Database db, QuestRuntimeDao runtime) throws Exception {
    var first = runtime.accept(HERO_ID, "Q_BANK_GUARD");
    check(first.ok() && first.changed(), "bank guard accept must succeed: " + first.code());
    try (var conn = db.open(); var sql = conn.createStatement()) {
      check(RewardInventory.count(conn, HERO_ID, "bank_token") == 1, "bank_token granted=1");
      check(licenseCount(conn, "Q_BANK_GUARD") == 1, "initial quest license=1");
      RewardInventory.remove(conn, HERO_ID, "bank_token", 1, true);
      sql.execute("INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count)"
          + " VALUES(201,0,0,0,5,'bank_token',1)");
      check(RewardInventory.count(conn, HERO_ID, "bank_token") == 0, "unequipped bag=0");
      check(RewardInventory.totalCount(conn, HERO_ID, "bank_token") == 1, "total with bank=1");
    }

    var outcome = runtime.giveUpWithOutcome(HERO_ID, "Q_BANK_GUARD");
    check(outcome.changed(), "abandon with banked item must succeed");
    check(outcome.removed().isEmpty(), "banked item must not be removed from unequipped bag");
    try (var conn = db.open()) {
      check(acceptEventCount(conn, "Q_BANK_GUARD") == 1, "banked item must preserve ACCEPT row");
      check(licenseCount(conn, "Q_BANK_GUARD") == 0, "quest license revoked on abandon");
      check(RewardInventory.totalCount(conn, HERO_ID, "bank_token") == 1, "banked item intact");
    }

    var reaccept = runtime.accept(HERO_ID, "Q_BANK_GUARD");
    check(reaccept.ok() && reaccept.changed(), "re-accept after banked abandon must succeed");
    try (var conn = db.open()) {
      check(RewardInventory.count(conn, HERO_ID, "bank_token") == 0, "no duplicate item in bag");
      check(RewardInventory.totalCount(conn, HERO_ID, "bank_token") == 1,
          "total holdings with bank must stay 1");
      check(licenseCount(conn, "Q_BANK_GUARD") == 1, "quest license re-granted on re-accept");
      check(acceptEventCount(conn, "Q_BANK_GUARD") == 1, "ACCEPT row remains 1");
    }
  }

  private static void verifyEquippedItemAbandonPreservesAcceptReceipt(
      Database db, QuestRuntimeDao runtime) throws Exception {
    var first = runtime.accept(HERO_ID, "Q_EQUIP_GUARD");
    check(first.ok() && first.changed(), "equip guard accept must succeed: " + first.code());
    try (var conn = db.open(); var sql = conn.createStatement()) {
      check(RewardInventory.count(conn, HERO_ID, "equip_charm") == 1, "equip_charm granted=1");
      sql.execute("UPDATE character_inventory SET equipped=1"
          + " WHERE character_id=201 AND item_id='equip_charm'");
      check(RewardInventory.count(conn, HERO_ID, "equip_charm") == 0, "unequipped bag=0");
      check(RewardInventory.totalCount(conn, HERO_ID, "equip_charm") == 1, "total equipped=1");
    }

    var outcome = runtime.giveUpWithOutcome(HERO_ID, "Q_EQUIP_GUARD");
    check(outcome.changed(), "abandon with equipped item must succeed");
    check(outcome.removed().isEmpty(), "equipped item must not be removed");
    try (var conn = db.open()) {
      check(acceptEventCount(conn, "Q_EQUIP_GUARD") == 1, "equipped item must preserve ACCEPT row");
      check(RewardInventory.totalCount(conn, HERO_ID, "equip_charm") == 1, "equipped item intact");
    }

    var reaccept = runtime.accept(HERO_ID, "Q_EQUIP_GUARD");
    check(reaccept.ok() && reaccept.changed(), "re-accept after equipped abandon must succeed");
    try (var conn = db.open()) {
      check(RewardInventory.count(conn, HERO_ID, "equip_charm") == 0, "no duplicate equip in bag");
      check(RewardInventory.totalCount(conn, HERO_ID, "equip_charm") == 1,
          "total holdings with equipped item must stay 1");
      check(acceptEventCount(conn, "Q_EQUIP_GUARD") == 1, "ACCEPT row remains 1");
    }
  }

  private static void verifyPartialItemAbandonReclaimsRemainingAndPreservesReceipt(
      Database db, QuestRuntimeDao runtime) throws Exception {
    var first = runtime.accept(HERO_ID, "Q_PARTIAL_GUARD");
    check(first.ok() && first.changed(), "partial guard accept must succeed: " + first.code());
    try (var conn = db.open(); var sql = conn.createStatement()) {
      check(RewardInventory.count(conn, HERO_ID, "partial_shard") == 3, "partial_shard granted=3");
      RewardInventory.remove(conn, HERO_ID, "partial_shard", 1, true);
      sql.execute("INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count)"
          + " VALUES(201,0,0,1,7,'partial_shard',1)");
      check(RewardInventory.count(conn, HERO_ID, "partial_shard") == 2, "unequipped bag=2");
      check(RewardInventory.totalCount(conn, HERO_ID, "partial_shard") == 3, "total holdings=3");
    }

    var outcome = runtime.giveUpWithOutcome(HERO_ID, "Q_PARTIAL_GUARD");
    check(outcome.changed(), "abandon with partial unequipped items must succeed");
    check(outcome.removed().size() == 1
        && "partial_shard".equals(outcome.removed().getFirst().before().itemId()),
        "remaining unequipped partial_shard must be reclaimed");
    try (var conn = db.open()) {
      check(RewardInventory.count(conn, HERO_ID, "partial_shard") == 0, "remaining bag reclaimed=0");
      check(RewardInventory.totalCount(conn, HERO_ID, "partial_shard") == 1, "only banked 1 left");
      check(acceptEventCount(conn, "Q_PARTIAL_GUARD") == 1,
          "partial reclaim must preserve ACCEPT row");
    }

    var reaccept = runtime.accept(HERO_ID, "Q_PARTIAL_GUARD");
    check(reaccept.ok() && reaccept.changed(), "re-accept after partial abandon must succeed");
    try (var conn = db.open()) {
      check(RewardInventory.count(conn, HERO_ID, "partial_shard") == 0,
          "re-accept must not re-grant partial_shard");
      check(RewardInventory.totalCount(conn, HERO_ID, "partial_shard") == 1,
          "total partial_shard holdings must strictly not grow");
      check(acceptEventCount(conn, "Q_PARTIAL_GUARD") == 1, "ACCEPT row remains 1");
    }
  }

  private static void verifyDirectAbandonReclaimAndAntiDupe(Database db, QuestRuntimeDao runtime)
      throws Exception {
    for (int round = 1; round <= 3; round++) {
      var accept = runtime.accept(HERO_ID, "Q_ANTI_DUPE");
      check(accept.ok() && accept.changed(), "round " + round + " accept failed");
      try (var conn = db.open(); var sql = conn.createStatement()) {
        check(RewardInventory.count(conn, HERO_ID, "quest_seal") == 1, "round " + round + " count=1");
        sql.execute("CREATE TABLE IF NOT EXISTS p3_quest_stage_event("
            + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, quest_id TEXT NOT NULL,"
            + " event TEXT NOT NULL, PRIMARY KEY(character_id, run_id, quest_id, event))");
        sql.execute("INSERT OR IGNORE INTO p3_quest_stage_event VALUES(201,'run-" + round
            + "','Q_ANTI_DUPE','CLEAR')");
      }
      var outcome = runtime.giveUpWithOutcome(HERO_ID, "Q_ANTI_DUPE");
      check(outcome.changed(), "round " + round + " giveUpWithOutcome must change");
      check(outcome.removed().size() == 1
          && "quest_seal".equals(outcome.removed().getFirst().before().itemId()),
          "round " + round + " removed must include quest_seal");
      try (var conn = db.open()) {
        check(RewardInventory.count(conn, HERO_ID, "quest_seal") == 0, "reclaimed to 0");
        check(acceptEventCount(conn, "Q_ANTI_DUPE") == 0,
            "full reclaim must clear ACCEPT row on round " + round);
        check(count(conn, "SELECT COUNT(*) FROM p3_quest_stage_event"
            + " WHERE character_id=201 AND quest_id='Q_ANTI_DUPE'") == 0, "stage event cleared");
      }
    }
    var finalAccept = runtime.accept(HERO_ID, "Q_ANTI_DUPE");
    check(finalAccept.ok() && finalAccept.changed(), "final accept must succeed");
    try (var conn = db.open()) {
      check(RewardInventory.count(conn, HERO_ID, "quest_seal") == 1, "final total must stay 1");
    }
  }

  private static void verifyCannotGiveUpParity(
      Database db, QuestRuntimeDao runtime, QuestDao legacy) throws Exception {
    for (String questId : List.of("Q_CANNOT_GIVEUP", "Q_UNABLE_GIVEUP")) {
      String itemId = "Q_CANNOT_GIVEUP".equals(questId) ? "main_key" : "lock_key";
      var accept = runtime.accept(HERO_ID, questId);
      check(accept.ok() && accept.changed(), "accept protected quest " + questId);
      try (var conn = db.open(); var sql = conn.createStatement()) {
        sql.execute("INSERT INTO character_quest_counter VALUES(201,'" + questId + "','STAGE','S1',1,1)");
      }
      check(!runtime.giveUp(HERO_ID, questId), "runtime.giveUp must reject " + questId);
      check(!legacy.giveUp(HERO_ID, questId), "legacy.giveUp must reject " + questId);
      try (var conn = db.open()) {
        check("ACCEPTED".equals(questState(conn, questId))
            || "COMPLETABLE".equals(questState(conn, questId)), "state unchanged for " + questId);
        check(count(conn, "SELECT COUNT(*) FROM character_quest_counter"
            + " WHERE character_id=201 AND quest_id='" + questId + "'") == 1, "counter unchanged");
        check(acceptEventCount(conn, questId) == 1, "ACCEPT key unchanged for " + questId);
        check(RewardInventory.count(conn, HERO_ID, itemId) == 1, "item unchanged for " + questId);
      }
    }
  }

  private static void verifyCompleteIdempotencyProtected(
      Database db, QuestRuntimeDao runtime, QuestDao legacy) throws Exception {
    var accept = runtime.accept(HERO_ID, "Q_COMPLETE_PROTECT");
    check(accept.ok() && accept.changed(), "accept complete-protect quest: " + accept.code());
    var complete = runtime.complete(HERO_ID, "Q_COMPLETE_PROTECT", "", false);
    check(complete.ok() && complete.changed(), "complete must return OK: " + complete.code());
    try (var conn = db.open()) {
      check(count(conn, "SELECT COUNT(*) FROM character_quest_history"
          + " WHERE character_id=201 AND quest_id='Q_COMPLETE_PROTECT'") == 1, "history recorded");
      check(completeEventCount(conn, "Q_COMPLETE_PROTECT") == 1, "COMPLETE row must exist");
    }
    check(!runtime.giveUp(HERO_ID, "Q_COMPLETE_PROTECT"),
        "completed quest cannot be given up (runtime)");
    check(!legacy.giveUp(HERO_ID, "Q_COMPLETE_PROTECT"),
        "completed quest cannot be given up (legacy)");
    try (var conn = db.open()) {
      check(completeEventCount(conn, "Q_COMPLETE_PROTECT") == 1,
          "COMPLETE row must remain intact");
    }
  }

  private static void verifyAtomicRollbackOnFailure(Database db, QuestRuntimeDao runtime)
      throws Exception {
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("INSERT INTO character_quest_counter VALUES(201,'Q_ANTI_DUPE','STAGE','S1',1,1)");
      sql.execute("CREATE TRIGGER abort_counter_delete BEFORE DELETE ON character_quest_counter "
          + "WHEN OLD.quest_id='Q_ANTI_DUPE' BEGIN SELECT RAISE(ABORT,'forced-abandon-abort'); END");
    }
    boolean threw = false;
    try {
      runtime.giveUpWithOutcome(HERO_ID, "Q_ANTI_DUPE");
    } catch (IllegalStateException expected) {
      threw = true;
    } finally {
      try (var conn = db.open(); var sql = conn.createStatement()) {
        sql.execute("DROP TRIGGER IF EXISTS abort_counter_delete");
      }
    }
    check(threw, "forced abort must throw");
    try (var conn = db.open()) {
      check(RewardInventory.count(conn, HERO_ID, "quest_seal") == 1, "reclaim rolled back");
      check(acceptEventCount(conn, "Q_ANTI_DUPE") == 1, "ACCEPT deletion rolled back");
      check("COMPLETABLE".equals(questState(conn, "Q_ANTI_DUPE"))
          || "ACCEPTED".equals(questState(conn, "Q_ANTI_DUPE")), "quest state rolled back");
    }
  }

  private static String questState(Connection conn, String questId) throws Exception {
    return QuestProgressStore.readState(conn, HERO_ID, questId, "");
  }

  private static long acceptEventCount(Connection conn, String questId) throws Exception {
    return QuestEligibilityRules.number(conn,
        "SELECT COUNT(*) FROM character_quest_reward_event"
            + " WHERE character_id=? AND quest_id=? AND event='ACCEPT'",
        HERO_ID, questId);
  }

  private static long completeEventCount(Connection conn, String questId) throws Exception {
    return QuestEligibilityRules.number(conn,
        "SELECT COUNT(*) FROM character_quest_reward_event"
            + " WHERE character_id=? AND quest_id=? AND event='COMPLETE'",
        HERO_ID, questId);
  }

  private static long licenseCount(Connection conn, String questId) throws Exception {
    return QuestEligibilityRules.number(conn,
        "SELECT COUNT(*) FROM character_stage_license"
            + " WHERE character_id=? AND source=?",
        HERO_ID, "quest:" + questId);
  }

  private static long count(Connection conn, String sql) throws Exception {
    return QuestEligibilityRules.number(conn, sql);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
