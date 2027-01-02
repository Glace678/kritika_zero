// 【模块职责】验证非 ID 击杀（RANK/RACE/GROUP）、广义 EnhanceItems 推进与完成条件支持度单一真源。
// 【上游入口与下游输出】在隔离 SQLite 正式 schema 夹具上调用 QuestRuntimeDao、QuestDao 与 QuestDeadlockDoctor。
// 【线程模型与不变量】单线程隔离库运行，不触碰真实存档；核对状态转换、计数、拒绝码与只读诊断。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整完成条件白名单、非 ID 击杀或强化推进后重跑本回归。
package org.jfzr.data.dao;

import static org.jfzr.testing.GameAssertions.require;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.balance.RunMetrics;
import org.jfzr.data.Database;
import org.jfzr.world.quest.QuestDeadlockDoctor;

public final class QuestSubObjectivesRegression {
  private static final long ACCOUNT = 1L;
  private static final long OWNER = 101L;
  private static final String STAGE = "Ep01Stage02";
  private static final String OTHER_STAGE = "Ep01Stage03";
  private static final List<String> GRADES = List.of("NORMAL", "MAGIC", "RARE", "EPIC", "LEGEND");

  private QuestSubObjectivesRegression() {}

  public static void main(String[] args) throws Exception {
    Path file = args.length > 0
        ? Path.of(args[0]).toAbsolutePath()
        : Files.createTempDirectory("quest-subobjectives-").resolve("regression.db");
    if (Files.exists(file)) {
      throw new IllegalArgumentException("Expected fresh isolated db path: " + file);
    }
    try (var db = new Database(file.toString())) {
      seedSchema(db);
      verifyNonIdKills(db);
      verifyGeneralizedEnhance(db);
      verifyUnsupportedGatingAndDoctor(db, file);
    }
    System.out.println("PASS QuestSubObjectivesRegression");
  }

  private static void verifyNonIdKills(Database db) throws Exception {
    var runtime = new QuestRuntimeDao(db);
    var questDao = new QuestDao(db);

    require(runtime.accept(OWNER, "Q_KILL_RANK").ok(), "RANK quest accept failed");
    require(!questDao.recordKill(OWNER, "Q_KILL_RANK", STAGE, "NPC_NORMAL_1"), "NORMAL must not match ELITE");
    require(!questDao.recordKill(OWNER, "Q_KILL_RANK", OTHER_STAGE, "NPC_ELITE_1"), "Wrong stage must not match");
    require(remainingObjective(db, "Q_KILL_RANK", "RANK", "ELITE") == 1, "RANK count changed on negative control");
    require("NOT_COMPLETABLE".equals(runtime.complete(OWNER, "Q_KILL_RANK", "", false).code()), "RANK premature complete");
    require(questDao.recordKill(OWNER, "Q_KILL_RANK", STAGE, "NPC_ELITE_1"), "ELITE kill must match RANK");
    require(remainingObjective(db, "Q_KILL_RANK", "RANK", "ELITE") == 0, "RANK remaining_count must be 0");
    require("COMPLETABLE".equals(questDao.stateOf(OWNER, "Q_KILL_RANK")), "RANK must transition to COMPLETABLE");
    require(runtime.complete(OWNER, "Q_KILL_RANK", "", false).ok(), "RANK complete failed");

    require(runtime.accept(OWNER, "Q_KILL_RACE").ok(), "RACE quest accept failed");
    require(!questDao.recordKill(OWNER, "Q_KILL_RACE", STAGE, "NPC_ELITE_1"), "Undead must not match Goblin");
    require(questDao.recordKill(OWNER, "Q_KILL_RACE", STAGE, "NAMED_GOBLIN_CHIEF"), "NamedNpc inherited RACE must match");
    require(remainingObjective(db, "Q_KILL_RACE", "RACE", "Goblin") == 0, "RACE remaining_count must be 0");
    require(runtime.complete(OWNER, "Q_KILL_RACE", "", false).ok(), "RACE complete failed");

    require(runtime.accept(OWNER, "Q_KILL_GROUP").ok(), "GROUP quest accept failed");
    require(!questDao.recordKill(OWNER, "Q_KILL_GROUP", STAGE, "NPC_NORMAL_1"), "Wrong GroupId must not match");
    require(questDao.recordKill(OWNER, "Q_KILL_GROUP", OTHER_STAGE, "NPC_GROUP_1"), "Matching GroupId must match");
    require(remainingObjective(db, "Q_KILL_GROUP", "GROUP", "BanditSquad") == 0, "GROUP remaining_count must be 0");
    require(runtime.complete(OWNER, "Q_KILL_GROUP", "", false).ok(), "GROUP complete failed");

    require(runtime.accept(OWNER, "Q_KILL_ID").ok(), "ID quest accept failed");
    require(questDao.recordKill(OWNER, "Q_KILL_ID", STAGE, "NPC_NORMAL_1"), "ID kill parity failed");
    require(runtime.complete(OWNER, "Q_KILL_ID", "", false).ok(), "ID complete failed");
  }

  private static void verifyGeneralizedEnhance(Database db) throws Exception {
    var runtime = new QuestRuntimeDao(db);
    var questDao = new QuestDao(db);

    require(runtime.accept(OWNER, "Q_ENH_MAIN_ID").ok(), "MAIN specific ItemId enhance accept failed");
    require(triggerEnhance(db, 2002L, 2, 3).isEmpty(), "Wrong ItemId must not advance specific enhance quest");
    require(triggerEnhance(db, 2001L, 1, 2).isEmpty(), "Below target level must not advance");
    require(triggerEnhance(db, 2001L, 3, 3).isEmpty(), "Non-incrementing enhance must not advance");
    require("NOT_COMPLETABLE".equals(runtime.complete(OWNER, "Q_ENH_MAIN_ID", "", false).code()), "Premature enhance complete");
    require(Set.of("Q_ENH_MAIN_ID").equals(triggerEnhance(db, 2001L, 2, 3)), "Matching ItemId enhance must advance");
    require(remainingCounter(db, "Q_ENH_MAIN_ID", "ENHANCE", "authored_item_grade") == 0, "ENHANCE counter must be 0");
    require("COMPLETABLE".equals(questDao.stateOf(OWNER, "Q_ENH_MAIN_ID")), "MAIN enhance must be COMPLETABLE");
    require(runtime.complete(OWNER, "Q_ENH_MAIN_ID", "", false).ok(), "MAIN enhance complete failed");

    require(runtime.accept(OWNER, "Q_ENH_SUB_ALL").ok(), "SUB ALL enhance accept failed");
    require(triggerEnhance(db, 2004L, 15, 16).isEmpty(), "NORMAL grade must not satisfy MAGIC..LEGEND");
    require(Set.of("Q_ENH_SUB_ALL").equals(triggerEnhance(db, 2003L, 16, 17)), "current >= level above 15 must advance");
    require(runtime.complete(OWNER, "Q_ENH_SUB_ALL", "", false).ok(), "SUB ALL enhance complete failed");

    require(runtime.accept(OWNER, "Q_ENH_MULTI").ok(), "Multi-spec enhance accept failed");
    require(triggerEnhance(db, 2001L, 1, 2).isEmpty(), "First of two specs must not complete quest yet");
    require("ACCEPTED".equals(questDao.stateOf(OWNER, "Q_ENH_MULTI")), "Multi-spec must stay ACCEPTED after 1/2");
    require(Set.of("Q_ENH_MULTI").equals(triggerEnhance(db, 2005L, 1, 2)), "Second spec must complete multi-spec quest");
    require(runtime.complete(OWNER, "Q_ENH_MULTI", "", false).ok(), "Multi-spec enhance complete failed");
  }

  private static void verifyUnsupportedGatingAndDoctor(Database db, Path file) throws Exception {
    var runtime = new QuestRuntimeDao(db);
    var questDao = new QuestDao(db);

    var specificHit = runtime.accept(OWNER, "Q_HIT_SPECIFIC");
    require(!specificHit.ok() && "ACCEPT_CONDITION_UNSUPPORTED|GotHitBySpecificNpcs".equals(specificHit.code()),
        "Specific GotHitBySpecificNpcs must be rejected on accept: " + specificHit.code());
    require(questDao.stateOf(OWNER, "Q_HIT_SPECIFIC") == null, "Rejected quest must not write character_quest");

    var unknownNpc = runtime.accept(OWNER, "Q_NPC_UNKNOWN");
    require(!unknownNpc.ok() && "ACCEPT_CONDITION_UNSUPPORTED|NpcConditionType".equals(unknownNpc.code()),
        "Unknown NpcConditions.Type must be rejected: " + unknownNpc.code());
    require(questDao.stateOf(OWNER, "Q_NPC_UNKNOWN") == null, "Unknown NPC quest must not persist");

    var badEnhance = runtime.accept(OWNER, "Q_ENH_INVALID");
    require(!badEnhance.ok() && "ACCEPT_CONDITION_UNSUPPORTED|EnhanceItems".equals(badEnhance.code()),
        "Malformed EnhanceItems must be rejected: " + badEnhance.code());

    var unknownField = runtime.accept(OWNER, "Q_FIELD_UNKNOWN");
    require(!unknownField.ok() && "ACCEPT_CONDITION_UNSUPPORTED|UnknownFutureGoal".equals(unknownField.code()),
        "Unknown CompleteCondition field must be rejected: " + unknownField.code());

    require(runtime.accept(OWNER, "Q_HIT_GLOBAL").ok(), "Global GotHitBySpecificNpcs must be accepted");
    runtime.stageEvent(OWNER, STAGE, 1, true, "run-global-fail", new RunMetrics.QuestEvidence(5, Map.of(), Map.of()));
    require("ACCEPTED".equals(questDao.stateOf(OWNER, "Q_HIT_GLOBAL")), "hits >= cap must stay ACCEPTED");
    runtime.stageEvent(OWNER, STAGE, 1, true, "run-global-pass", new RunMetrics.QuestEvidence(2, Map.of(), Map.of()));
    require("COMPLETABLE".equals(questDao.stateOf(OWNER, "Q_HIT_GLOBAL")), "hits < cap must transition to COMPLETABLE");
    require(runtime.complete(OWNER, "Q_HIT_GLOBAL", "", false).ok(), "Global GotHitBySpecificNpcs complete failed");

    insertLegacyAccepted(db, "Q_HIT_SPECIFIC");
    var report = QuestDeadlockDoctor.inspect(file, ACCOUNT, OWNER);
    boolean diagnosed = report.findings().stream().anyMatch(f ->
        f.code() == QuestDeadlockDoctor.Code.UNSUPPORTED_COMPLETION_CONDITION
            && "Q_HIT_SPECIFIC".equals(f.quest())
            && "GotHitBySpecificNpcs".equals(f.requirement()));
    require(diagnosed, "QuestDeadlockDoctor must diagnose legacy unsupported completion condition");
  }

  private static Set<String> triggerEnhance(Database db, long itemId, int previous, int current) throws Exception {
    try (var conn = db.open(); var tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try (var update = conn.prepareStatement(
          "UPDATE character_inventory SET enhance_level=? WHERE id=? AND character_id=?")) {
        update.setInt(1, current);
        update.setLong(2, itemId);
        update.setLong(3, OWNER);
        require(update.executeUpdate() == 1, "Inventory item missing: " + itemId);
      }
      var changed = QuestRuntimeDao.recordSuccessfulEnhancement(conn, OWNER, itemId, previous, current, GRADES);
      tx.execute("COMMIT");
      return changed;
    }
  }

  private static int remainingObjective(Database db, String quest, String type, String key) throws Exception {
    String sql = "SELECT remaining_count FROM character_quest_objective "
        + "WHERE character_id=? AND quest_id=? AND condition_type=? AND condition_key=?";
    try (var conn = db.open(); var query = conn.prepareStatement(sql)) {
      query.setLong(1, OWNER);
      query.setString(2, quest);
      query.setString(3, type);
      query.setString(4, key);
      try (var rows = query.executeQuery()) {
        require(rows.next(), "Missing objective row: " + quest + "/" + type + "/" + key);
        return rows.getInt(1);
      }
    }
  }

  private static int remainingCounter(Database db, String quest, String kind, String target) throws Exception {
    String sql = "SELECT remaining_count FROM character_quest_counter "
        + "WHERE character_id=? AND quest_id=? AND kind=? AND target=?";
    try (var conn = db.open(); var query = conn.prepareStatement(sql)) {
      query.setLong(1, OWNER);
      query.setString(2, quest);
      query.setString(3, kind);
      query.setString(4, target);
      try (var rows = query.executeQuery()) {
        require(rows.next(), "Missing counter row: " + quest + "/" + kind + "/" + target);
        return rows.getInt(1);
      }
    }
  }

  private static void insertLegacyAccepted(Database db, String questId) throws Exception {
    try (var conn = db.open(); var stmt = conn.prepareStatement(
        "INSERT INTO character_quest(character_id,quest_id,state,state_num,source,on_notice,quest_type)"
            + " VALUES(?,?,'ACCEPTED',3,'legacy-fixture',0,'支线')")) {
      stmt.setLong(1, OWNER);
      stmt.setString(2, questId);
      stmt.executeUpdate();
    }
  }

  private static void seedSchema(Database db) throws Exception {
    db.applySchema();
    try (var conn = db.open(); var sql = conn.createStatement()) {
      for (String resource : List.of("/gameplay_defaults.sql", "/quest_runtime_defaults.sql",
          "/progression_defaults.sql")) {
        try (var in = QuestSubObjectivesRegression.class.getResourceAsStream(resource)) {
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
      sql.execute("ALTER TABLE character_quest ADD COLUMN quest_type TEXT");
      sql.execute("ALTER TABLE character_quest_history ADD COLUMN quest_type TEXT");
      sql.execute("ALTER TABLE character_exp_event ADD COLUMN base_amount INTEGER");
      sql.execute("ALTER TABLE character_exp_event ADD COLUMN multiplier INTEGER NOT NULL DEFAULT 1");
      createStaticTables(sql);
      seedData(conn, sql);
    }
  }

  private static void createStaticTables(Statement sql) throws Exception {
    sql.execute("CREATE TABLE ClassInfo(ClassType TEXT,Id TEXT,EquipCategories TEXT)");
    sql.execute("CREATE TABLE Quest(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,StageIds TEXT)");
    sql.execute("CREATE TABLE NpcCondition(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,"
        + "_ordinal TEXT,Type TEXT,Key TEXT,Value TEXT,ApprovedStages TEXT,src_file TEXT)");
    sql.execute("CREATE TABLE Npc(row_id INTEGER PRIMARY KEY,Id TEXT,Rank TEXT,RaceId TEXT,GroupId TEXT)");
    sql.execute("CREATE TABLE NamedNpc(row_id INTEGER PRIMARY KEY,Id TEXT,BaseNpcId TEXT,Rank TEXT)");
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
        + "item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'NORMAL',durability REAL DEFAULT 100,"
        + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,"
        + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,expire_time TEXT,"
        + "tab INTEGER NOT NULL DEFAULT 0)");
  }

  private static void seedData(Connection conn, Statement sql) throws Exception {
    sql.execute("INSERT OR IGNORE INTO character_exp_curve VALUES(20,1000,'test'),(21,2000,'test')");
    sql.execute("INSERT OR REPLACE INTO gameplay_setting VALUES('progression.max_level','75','test'),"
        + "('quest.max_accepted','20','test'),('quest.batch_main_level_gap','1','test')");
    sql.execute("INSERT INTO ClassInfo VALUES('1','WARRIOR','SWORD')");
    sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'subobj-login','fixture')");
    sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,gold)"
        + " VALUES(101,1,0,'Hero',20,1,0)");
    sql.execute("INSERT INTO character_progression(character_id,skill_points) VALUES(101,0)");
    sql.execute("INSERT INTO quest_category_zh VALUES('MAIN','主线'),('SUB','支线'),('SIDE','支线'),('LEARNING','教学')");
    sql.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1,'test')");
    sql.execute("INSERT OR REPLACE INTO quest_reward_by_level VALUES(10,0,0,'test')");
    sql.execute("INSERT INTO inventory_tab_map VALUES('EQUIP_TAB',0,'ROLE')");
    sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,16,0,'GeneralInfo_CN.xml')");

    sql.execute("INSERT INTO Npc VALUES(1,'NPC_NORMAL_1','NORMAL','Human','TownGuard'),"
        + "(2,'NPC_ELITE_1','ELITE','Undead','CryptGuard'),"
        + "(3,'NPC_GOBLIN_BASE','NORMAL','Goblin','GoblinClan'),"
        + "(4,'NPC_GROUP_1','NORMAL','Human','BanditSquad')");
    sql.execute("INSERT INTO NamedNpc VALUES(1,'NAMED_GOBLIN_CHIEF','NPC_GOBLIN_BASE','NAMED')");

    sql.execute("INSERT INTO ItemInfo VALUES(1,'EQUIP_SWORD_01','EQUIP_TAB',1,0,'RARE',100,'SWORD'),"
        + "(2,'EQUIP_SWORD_02','EQUIP_TAB',1,0,'RARE',100,'SWORD'),"
        + "(3,'EQUIP_EPIC_01','EQUIP_TAB',1,0,'EPIC',100,'SWORD'),"
        + "(4,'EQUIP_NORMAL_01','EQUIP_TAB',1,0,'NORMAL',100,'SWORD'),"
        + "(5,'EQUIP_ARMOR_01','EQUIP_TAB',1,0,'RARE',100,'SWORD')");
    sql.execute("INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,grade,stack_count,enhance_level)"
        + " VALUES(2001,101,0,0,10001,'EQUIP_SWORD_01',1,'RARE',1,0),"
        + "(2002,101,0,1,10002,'EQUIP_SWORD_02',2,'RARE',1,0),"
        + "(2003,101,0,2,10003,'EQUIP_EPIC_01',3,'EPIC',1,16),"
        + "(2004,101,0,3,10004,'EQUIP_NORMAL_01',4,'NORMAL',1,15),"
        + "(2005,101,0,4,10005,'EQUIP_ARMOR_01',5,'RARE',1,0)");

    insertRules(conn);
  }

  private static void insertRules(Connection conn) throws Exception {
    insertRule(conn, "Q_KILL_RANK", "SUB", npcXml("RANK", "ELITE", 1, STAGE));
    insertRule(conn, "Q_KILL_RACE", "SUB", npcXml("RACE", "Goblin", 1, STAGE));
    insertRule(conn, "Q_KILL_GROUP", "SUB", npcXml("GROUP", "BanditSquad", 1, ""));
    insertRule(conn, "Q_KILL_ID", "SUB", npcXml("ID", "NPC_NORMAL_1", 1, STAGE));
    insertRule(conn, "Q_ENH_MAIN_ID", "MAIN", enhanceXml(
        enhanceItem("EQUIP_SWORD_01", "RARE", "EPIC", 3)));
    insertRule(conn, "Q_ENH_SUB_ALL", "SUB", enhanceXml(
        enhanceItem("ALL", "MAGIC", "LEGEND", 16)));
    insertRule(conn, "Q_ENH_MULTI", "SUB", enhanceXml(
        enhanceItem("EQUIP_SWORD_01", "RARE", "RARE", 2)
            + enhanceItem("EQUIP_ARMOR_01", "RARE", "RARE", 2)));
    insertRule(conn, "Q_HIT_SPECIFIC", "SUB", hitXml(STAGE, "ID", "NPC_ELITE_1", 3));
    insertRule(conn, "Q_HIT_GLOBAL", "SUB", hitXml(STAGE, "NONE", "", 5));
    insertRule(conn, "Q_NPC_UNKNOWN", "SUB", npcXml("FACTION", "RED", 1, STAGE));
    insertRule(conn, "Q_ENH_INVALID", "SUB", enhanceXml(
        enhanceItem("ALL", "RARE", "EPIC", 0)));
    insertRule(conn, "Q_FIELD_UNKNOWN", "SUB",
        "<Quest><AcceptCondition/><CompleteCondition><UnknownFutureGoal value=\"1\"/></CompleteCondition></Quest>");
  }

  private static void insertRule(Connection conn, String id, String category, String xml) throws Exception {
    String header = "<Quest><Id value=\"" + id + "\"/><Category value=\"" + category + "\"/><Level value=\"10\"/>";
    String fullXml = xml.startsWith("<Quest>") ? header + xml.substring("<Quest>".length()) : xml;
    try (var rule = conn.prepareStatement("INSERT INTO quest_rule_definition VALUES(?,?,10,?,'test')");
        var listed = conn.prepareStatement("INSERT INTO Quest(Id,src_file,StageIds) VALUES(?,'test','')")) {
      rule.setString(1, id);
      rule.setString(2, category);
      rule.setString(3, fullXml);
      rule.executeUpdate();
      listed.setString(1, id);
      listed.executeUpdate();
    }
  }

  private static String npcXml(String type, String key, int value, String stage) {
    String stages = stage.isEmpty() ? "" : "<ApprovedStages type=\"array\"><item type=\"wstring\" value=\"" + stage + "\"/></ApprovedStages>";
    return "<Quest><AcceptCondition/><CompleteCondition><NpcConditions type=\"array\">"
        + "<item type=\"Apple::StaticDatabase::Quest::Condition::NpcCondition\">"
        + "<Type type=\"NpcConditionType\" value=\"" + type + "\"/>"
        + "<Key type=\"wstring\" value=\"" + key + "\"/>"
        + "<Value type=\"uint32\" value=\"" + value + "\"/>"
        + stages + "</item></NpcConditions></CompleteCondition></Quest>";
  }

  private static String enhanceItem(String itemId, String min, String max, int level) {
    return "<item type=\"Apple::Condition::EnhanceItemInfo\">"
        + "<ItemId type=\"wstring\" value=\"" + itemId + "\"/>"
        + "<MinGradeId type=\"wstring\" value=\"" + min + "\"/>"
        + "<MaxGradeId type=\"wstring\" value=\"" + max + "\"/>"
        + "<EnhanceLevel type=\"uint32\" value=\"" + level + "\"/>"
        + "</item>";
  }

  private static String enhanceXml(String items) {
    return "<Quest><AcceptCondition/><CompleteCondition><EnhanceItems type=\"array\">"
        + items + "</EnhanceItems></CompleteCondition></Quest>";
  }

  private static String hitXml(String stage, String type, String key, int maxHits) {
    return "<Quest><AcceptCondition/><CompleteCondition><StageConditions type=\"map\">"
        + "<item type=\"pair\"><key value=\"" + stage + "\"/><value>"
        + "<GotHitBySpecificNpcs type=\"array\"><item>"
        + "<Type value=\"" + type + "\"/><Key value=\"" + key + "\"/>"
        + "<GotHitCount value=\"" + maxHits + "\"/>"
        + "</item></GotHitBySpecificNpcs></value></item>"
        + "</StageConditions></CompleteCondition></Quest>";
  }

}
