// 【模块职责】验证 SDB f32-in-i32 修正、B 级证据标注与掉落/结算全路径无 UOE。
// 【上游入口与下游输出】仅写临时 SQLite 与 XML 目录；以只读模式抽样核验静态 jfzr.db 掉落定义。
// 【线程模型与不变量】单线程独立回归测试；绝不写入 ser/data/jfzr.db 或修改原始资源。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增断言须使用临时夹具，避免依赖随机种子偶然命中。

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.data.dao.MonsterLootDao;
import org.jfzr.data.dao.StageSettlementDao;
import org.jfzr.data.sdb.SdbImporter;
import org.jfzr.data.sdb.SdbScalarOverrides;
import org.jfzr.protocol.NpcClassifier;

public final class PhaseBSdbDropRegression {
  private static final String STATIC_DB = "jfzr.test.staticDb";

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("phase_b_sdb_drop_");
    if (args.length == 2 && args[0].equals("--owned-ground-write")) {
      verifyMonsterDropPolicies(tempDir);
      if (args[1].startsWith("pity-")) {
        OwnedGroundWriteRegression.verifyOwnedBossPity(tempDir, args[1]);
      } else {
        OwnedGroundWriteRegression.verifyIgnoredGroundWrite(tempDir, args[1]);
      }
      return;
    }
    if (args.length == 1) {
      verifyStageSettlementCategories(tempDir, args[0]);
      return;
    }
    verifySdbScalarOverrides();
    org.jfzr.data.NpcSourceMigrationRegression.run(tempDir);
    verifySdbImporterMetadataAndNormalization(tempDir);
    verifyStageSettlementCategories(tempDir, null);
    verifyMonsterDropPolicies(tempDir);
    verifyMonsterDropRollbackAndReplay(tempDir);
    org.jfzr.game.GroundDropFramesRegression.run(tempDir);
    verifyRealStaticDbCategories(tempDir);
    System.out.println("PASS: PhaseBSdbDropRegression all checks passed");
  }

  static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError("FAILED: " + message);
    }
  }

  static void exec(Database db, String... sqls) throws Exception {
    try (Connection con = db.open(); Statement st = con.createStatement()) {
      for (String sql : sqls) {
        st.execute(sql);
      }
    }
  }

  static long queryLong(Database db, String sql) throws Exception {
    try (Connection con = db.open();
        Statement st = con.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "Expected row for: " + sql);
      return rs.getLong(1);
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection con = db.open();
        Statement st = con.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "Expected row for: " + sql);
      return rs.getString(1);
    }
  }

  private static void verifySdbScalarOverrides() {
    float extra0 = SdbScalarOverrides.decodeSkillOverrideExtra0(1166518272);
    check(Float.compare(extra0, 4341.0f) == 0, "Extra0 1166518272 -> 4341.0f, got " + extra0);
    check(
        Float.compare(SdbScalarOverrides.decodeSkillOverrideExtra0("1166518272"), 4341.0f) == 0,
        "Extra0 string bits -> 4341.0f");
    check(SdbScalarOverrides.decodeSkillOverrideExtra1(0) == 0, "Extra1 stays i32 0");
    check(SdbScalarOverrides.decodeSkillOverrideExtra2(10000) == 10000, "Extra2 stays i32 10000");
    check(SdbScalarOverrides.decodeSkillOverrideExtraInt("10000", 0) == 10000, "Extra2 parse i32");
    check(
        "i32".equals(SdbScalarOverrides.semanticTypeOf("OverrideSkillInfo", "Extra1", "unknown")),
        "Extra1 semanticType=i32");
    check(
        "i32".equals(SdbScalarOverrides.semanticTypeOf("OverrideSkillInfo", "Extra2", "unknown")),
        "Extra2 semanticType=i32");
    check(SdbScalarOverrides.isF32BitsInI32("SkillList.db", "Extra0"), "Extra0 flagged f32-in-i32");

    float blood = SdbScalarOverrides.decodeBloodDeltaValue(1058642330);
    check(Math.abs(blood - 0.6f) < 1e-6f, "BloodDeltaValue 1058642330 -> 0.6f, got " + blood);
    check(
        Math.abs(SdbScalarOverrides.decodeBloodDeltaValue("1058642330") - 0.6f) < 1e-6f,
        "BloodDeltaValue string bits -> 0.6f");
    check(
        "0.6".equals(SdbScalarOverrides.normalizeImportedValue(
            "SkillBounsEffectInfo", "BloodDeltaValue", "1058642330")),
        "normalize BloodDeltaValue raw bits");
    check(
        "10.0".equals(SdbScalarOverrides.normalizeImportedValue("SkillBounsEffectInfo", "BloodDeltaValue", "10")),
        "normalize BloodDeltaValue preserves small XML int");
    check(SdbScalarOverrides.isF32BitsInI32("EventOptionInfoList.db", "BloodDeltaValue"),
        "BloodDeltaValue flagged");

    long hashPos = SdbScalarOverrides.decodeProjectileStatusHashKey(1159808598);
    long hashNeg = SdbScalarOverrides.decodeProjectileStatusHashKey(-1707448998);
    check(hashPos == 1159808598L, "DefaultStatusHash positive u32");
    check(hashNeg == 2587518298L, "DefaultStatusHash negative int -> unsigned u32, got " + hashNeg);
    check(
        SdbScalarOverrides.isUnsignedHashKey("ProjectileList.db", "DefaultStatusHash[].key"),
        "DefaultStatusHash flagged u32");
    check("B".equals(SdbScalarOverrides.evidenceTierOf("EventOptionGroupInfoList.db")), "Tier B on db");
    check("B".equals(SdbImporter.evidenceTierOf("EventOptionGroupInfoList")), "Tier B via SdbImporter");
    System.out.println("  [OK] SdbScalarOverrides decode/u32/tier-B checks");
  }

  private static void verifySdbImporterMetadataAndNormalization(Path tempDir) throws Exception {
    Path xmlDir = Files.createDirectory(tempDir.resolve("xml_in"));
    String xml =
        "<root>"
            + "<item type=\"Apple::Sdb::OverrideSkillInfo\">"
            + "<Extra0 type=\"int\" value=\"1166518272\"/>"
            + "<Extra1 type=\"int\" value=\"0\"/>"
            + "<Extra2 type=\"int\" value=\"10000\"/>"
            + "</item>"
            + "<item type=\"Apple::Sdb::SkillBounsEffectInfo\">"
            + "<BloodDeltaValue type=\"int\" value=\"1058642330\"/>"
            + "</item>"
            + "<item type=\"Apple::Sdb::Projectile\">"
            + "<DefaultStatusHash type=\"map\">"
            + "<item type=\"pair\"><key value=\"258768821\"/><value value=\"FromAttacker\"/></item>"
            + "</DefaultStatusHash>"
            + "</item>"
            + "</root>";
    Files.writeString(xmlDir.resolve("sample.xml"), xml);
    try (Database db = new Database(tempDir.resolve("sdb_import.db").toString())) {
      new SdbImporter(db).importAll(xmlDir);
      check(
          "4341.0".equals(queryString(db, "SELECT Extra0 FROM OverrideSkillInfo LIMIT 1")),
          "Imported Extra0 decoded to 4341.0");
      check(
          "0".equals(queryString(db, "SELECT Extra1 FROM OverrideSkillInfo LIMIT 1")),
          "Imported Extra1 stays i32 0");
      check(
          "10000".equals(queryString(db, "SELECT Extra2 FROM OverrideSkillInfo LIMIT 1")),
          "Imported Extra2 stays i32 10000");
      check(
          "0.6".equals(queryString(db, "SELECT BloodDeltaValue FROM SkillBounsEffectInfo LIMIT 1")),
          "Imported BloodDeltaValue decoded to 0.6");
      check(
          "258768821".equals(queryString(db, "SELECT DefaultStatusHash_key FROM Projectile LIMIT 1")),
          "Imported DefaultStatusHash_key stays u32");
      check(
          "B".equals(
              queryString(
                  db,
                  "SELECT evidence_tier FROM sdb_loader_metadata WHERE table_name='EventOptionGroupInfoList'")),
          "sdb_loader_metadata marks EventOptionGroupInfoList tier B");
      check(
          "f32".equals(
              queryString(
                  db,
                  "SELECT semantic_type FROM sdb_field_type_override WHERE table_name='OverrideSkillInfo'")),
          "sdb_field_type_override records OverrideSkillInfo f32");
      try (Connection con = db.open();
          Statement st = con.createStatement();
          ResultSet rs = st.executeQuery("SELECT Extra0 FROM OverrideSkillInfo LIMIT 1")) {
        check(rs.next(), "Extra0 row");
        check(Float.compare(SdbScalarOverrides.readSkillOverrideExtra0(rs, "Extra0"), 4341.0f) == 0, "RS Extra0");
      }
      try (Connection con = db.open();
          Statement st = con.createStatement();
          ResultSet rs = st.executeQuery("SELECT BloodDeltaValue FROM SkillBounsEffectInfo LIMIT 1")) {
        check(rs.next(), "BloodDeltaValue row");
        check(Math.abs(SdbScalarOverrides.readBloodDeltaValue(rs, "BloodDeltaValue") - 0.6f) < 1e-6f, "RS Blood");
      }
    }
    System.out.println("  [OK] SdbImporter normalization & tier-B SQLite metadata");
  }

  private static void verifyStageSettlementCategories(Path tempDir, String writeMode) throws Exception {
    try (Database db = new Database(tempDir.resolve("settlement.db").toString())) {
      seedSettlementDb(db);
      StageSettlementDao dao = new StageSettlementDao(db, new Random(7));
      StageSettlementDao.Run run1 = dao.prepare(1, "run_cat_xml", "StCatXml", "NORMAL", "SS", 2);
      check(!run1.cards().isEmpty(), "run1 cards populated");
      StageSettlementDao.Reward r1 = run1.cards().get(0).rewards().get(0);
      check("ITEM".equals(r1.kind()) && "TestSword".equals(r1.itemId()), "category XML reward item=" + r1);
      org.jfzr.data.dao.Phase18RewardTransfersParity.cardWrite(db, dao, writeMode);
      StageSettlementDao.Claim c1 = dao.claim(1, "run_cat_xml", 0);
      check(c1.ok(), "claim run_cat_xml ok=" + c1.code());
      check(queryLong(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=1 AND item_id='TestSword'") == 1L, "TestSword granted to inventory");

      StageSettlementDao.Run run2 = dao.prepare(1, "run_cat_sdb", "StCatSdb", "NORMAL", "SS", 2);
      StageSettlementDao.Reward r2 = run2.cards().get(0).rewards().get(0);
      check("ITEM".equals(r2.kind()) && "TestGem".equals(r2.itemId()), "CategoryDropInfo fallback reward=" + r2);
      check(dao.claim(1, "run_cat_sdb", 0).ok(), "claim run_cat_sdb ok");

      StageSettlementDao.Run run3 = dao.prepare(1, "run_cat_gold", "StCatGold", "NORMAL", "SS", 2);
      StageSettlementDao.Reward r3 = run3.cards().get(0).rewards().get(0);
      check("GOLD".equals(r3.kind()) && r3.gold() == 25L, "category Gold reward=" + r3);
      StageSettlementDao.Claim c3 = dao.claim(1, "run_cat_gold", 0);
      check(c3.ok() && c3.goldAfter() >= 25L, "category Gold granted");

      StageSettlementDao.Run run4 = dao.prepare(1, "run_empty", "StEmpty", "NORMAL", "SS", 2);
      check("NONE".equals(run4.cards().get(0).rewards().get(0).kind()), "empty distribution -> NONE");
    }
    System.out.println("  [OK] StageSettlementDao CategoryDropInfoIds (XML, SDB fallback, Gold, empty)");
  }

  private static void seedSettlementDb(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE account(id INTEGER PRIMARY KEY,cash_point INTEGER,bound_cash_point INTEGER)",
        "INSERT INTO account VALUES(1,0,0)",
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER,level INTEGER,exp INTEGER,gold INTEGER)",
        "INSERT INTO game_character VALUES(1,1,10,0,100)",
        "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,membership_expire TEXT)",
        "CREATE TABLE gameplay_setting(key TEXT PRIMARY KEY,value TEXT)",
        "INSERT INTO gameplay_setting VALUES('progression.max_level','70'),('experience.launch_cap','70')",
        "CREATE TABLE character_exp_curve(level INTEGER PRIMARY KEY,required_exp INTEGER)",
        "INSERT INTO character_exp_curve VALUES(10,1000)",
        "CREATE TABLE character_progression(character_id INTEGER PRIMARY KEY,skill_points INTEGER NOT NULL,updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)",
        "INSERT INTO character_progression(character_id,skill_points) VALUES(1,0)",
        "CREATE TABLE character_quest(character_id INTEGER,quest_id TEXT,state TEXT,state_num INTEGER,progress TEXT DEFAULT '',PRIMARY KEY(character_id,quest_id))",
        "CREATE TABLE character_quest_objective(character_id INTEGER,quest_id TEXT,condition_type TEXT,condition_key TEXT,required_count INTEGER,remaining_count INTEGER,approved_stages TEXT,PRIMARY KEY(character_id,quest_id,condition_type,condition_key))",
        "CREATE TABLE quest_rule_definition(quest_id TEXT PRIMARY KEY,category TEXT,level INTEGER,definition_xml TEXT)",
        "CREATE TABLE QuestItemDropInfo(row_id INTEGER PRIMARY KEY,QuestId TEXT,ItemId TEXT,NpcId TEXT,StageId TEXT,Difficulty TEXT,Probability TEXT,DropCount TEXT)",
        "CREATE TABLE stage_settlement_policy(key TEXT PRIMARY KEY,value TEXT)",
        "INSERT INTO stage_settlement_policy VALUES('default_clear_rank','SS'),('normal_reward_count','1'),('membership_reward_count','2'),('missing_vip_rule','BASE_RULE')",
        "CREATE TABLE StageDifficultySettingInfo(row_id INTEGER PRIMARY KEY,Id TEXT,StageClearBonus_ExpBonusRate TEXT,StageClearBonus_GoldBonusRate TEXT)",
        "INSERT INTO StageDifficultySettingInfo VALUES(1,'NORMAL','0','0')",
        "CREATE TABLE inventory_tab_map(code TEXT PRIMARY KEY,tab_value INTEGER,scope TEXT)",
        "INSERT INTO inventory_tab_map VALUES('EQUIP',0,'ROLE'),('MISC',1,'ROLE')",
        "CREATE TABLE InventoryExtendLevelInfo(src_file TEXT,ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER)",
        "INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml',1,40,0)",
        "CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,slot_key INTEGER,slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER,item_id TEXT,item_row_id INTEGER,grade TEXT,durability REAL,stack_count INTEGER,equipped INTEGER,tab INTEGER,option_choice TEXT,enhance_level INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Grade TEXT,ItemLevel INTEGER,InventoryTab TEXT,MaxStackCount INTEGER,MaxPossessionLimit INTEGER,EquipInfo_MaxDurability REAL)",
        "INSERT INTO ItemInfo VALUES(1,'TestSword','RARE',10,'EQUIP',1,0,100),(2,'TestGem','HIGH',10,'MISC',99,0,0)");
    seedSettlementRules(db);
  }

  private static void seedSettlementRules(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,StageType TEXT,Level INTEGER,ClearExp INTEGER,ClearGold INTEGER,StageClearRewardRule_Id TEXT,StageClearRewardRule_EquipableItemLevelRange TEXT,StageClearRewardRule_VipAdditionalRewardId TEXT,ItemDropRule_Id TEXT,ItemDropRule_EquipableItemLevelRange TEXT)",
        "INSERT INTO StageInfo VALUES(1,'StCatXml','STAGE',10,0,0,'R_XML','(10,10)','','MR_1','(10,10)'),(2,'StCatSdb','STAGE',10,0,0,'R_SDB','(10,10)','','MR_1','(10,10)'),(3,'StCatGold','STAGE',10,0,0,'R_GOLD','(10,10)','','MR_1','(10,10)'),(4,'StEmpty','STAGE',10,0,0,'R_EMPTY','(10,10)','','MR_1','(10,10)')",
        "CREATE TABLE stage_settlement_run(character_id INTEGER,run_id TEXT,stage_id TEXT,difficulty TEXT,clear_rank TEXT,rule_id TEXT,stage_level INTEGER,vip_active INTEGER,reward_count INTEGER,card_count INTEGER,chosen_index INTEGER,claimed_at TEXT,PRIMARY KEY(character_id,run_id))",
        "CREATE TABLE stage_settlement_reward(character_id INTEGER,run_id TEXT,card_index INTEGER,reward_index INTEGER,reward_type INTEGER,kind TEXT,item_id TEXT,item_row_id INTEGER,quantity INTEGER,gold INTEGER,grade TEXT,item_level INTEGER,inventory_id INTEGER,PRIMARY KEY(character_id,run_id,card_index,reward_index))",
        "CREATE TABLE stage_settlement_reward_status(character_id INTEGER,run_id TEXT,card_index INTEGER,reward_index INTEGER,status_key TEXT,value REAL)",
        "CREATE TABLE stage_settlement_rule(rule_id TEXT,difficulty TEXT,clear_rank TEXT,definition_xml TEXT)",
        "INSERT INTO stage_settlement_rule VALUES('R_XML','NORMAL','SS','<item><CategoryDropInfoIds><item value=\"CAT_XML\"/></CategoryDropInfoIds><RandomDropInfo><DropCount value=\"0\"/></RandomDropInfo></item>')",
        "INSERT INTO stage_settlement_rule VALUES('R_SDB','NORMAL','SS','<item><CategoryDropInfoIds value=\"CAT_SDB\"/><RandomDropInfo><DropCount value=\"0\"/></RandomDropInfo></item>')",
        "INSERT INTO stage_settlement_rule VALUES('R_GOLD','NORMAL','SS','<item><CategoryDropInfoIds><item value=\"CAT_GOLD\"/></CategoryDropInfoIds><RandomDropInfo><DropCount value=\"0\"/></RandomDropInfo></item>')",
        "INSERT INTO stage_settlement_rule VALUES('R_EMPTY','NORMAL','SS','<item><CategoryDropInfoIds/><RandomDropInfo><DropCount value=\"1\"/><DropNothingProbability value=\"0\"/><Gold><Probability value=\"0\"/></Gold><Equipable><Probability value=\"0\"/></Equipable></RandomDropInfo></item>')",
        "CREATE TABLE monster_loot_category(category_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "INSERT INTO monster_loot_category VALUES('CAT_XML','<item><DropCount value=\"1.0f\"/><DropProbability value=\"100.0f\"/><Gold><DropCount value=\"(0,0)\"/><Probability value=\"(0.00)\"/></Gold><DropInfos><item><Id value=\"TestSword\"/><Probability value=\"100.0\"/></item><item><Id value=\"MissingGhostItem\"/><Probability value=\"0.0\"/></item></DropInfos></item>')",
        "INSERT INTO monster_loot_category VALUES('CAT_GOLD','<item><DropCount value=\"1.0f\"/><DropProbability value=\"100.0f\"/><Gold><AmountRange value=\"(25,25)\"/><DropCount value=\"(1,1)\"/><Probability value=\"100.0\"/></Gold><DropInfos/></item>')",
        "CREATE TABLE CategoryDropInfo(row_id INTEGER PRIMARY KEY,Id TEXT,RandomEnhanceInfoId TEXT,DropCount TEXT,DropProbability TEXT,Gold_DropCount TEXT,Gold_Probability TEXT)",
        "INSERT INTO CategoryDropInfo VALUES(10,'CAT_SDB','','1.0f','100.0f','(0,0)','0')",
        "CREATE TABLE DropItemInfo(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,_ordinal TEXT,Id TEXT,Probability TEXT,DropCondition_StageIds TEXT,DropCondition_StageLevelRange TEXT,DropCount TEXT,RandomEnhanceInfoId TEXT)",
        "INSERT INTO DropItemInfo VALUES(1,'CategoryDropInfo','10','0','TestGem','100.0','','','','')",
        "CREATE TABLE character_exp_event(character_id INTEGER,event_key TEXT,source TEXT,amount INTEGER)");
  }

  private static void verifyMonsterDropPolicies(Path tempDir) throws Exception {
    try (Database db = new Database(tempDir.resolve("monster_drops.db").toString())) {
      seedSettlementDb(db);
      exec(
          db,
          "CREATE TABLE Npc(row_id INTEGER PRIMARY KEY,Id TEXT,RaceId TEXT,Ignorable TEXT,AiScript TEXT,HpGaugeLine TEXT)",
          "CREATE TABLE monster_loot_rank(rank TEXT PRIMARY KEY,wire_rank INTEGER)",
          "INSERT INTO monster_loot_rank VALUES('NORMAL',0),('BOSS',4)",
          "CREATE TABLE monster_loot_gold(key TEXT PRIMARY KEY,value REAL)",
          "INSERT INTO monster_loot_gold VALUES('Basis',10),('Increment',5),('WARRIOR',1),('BossRate',2)",
          "CREATE TABLE monster_loot_death(character_id INTEGER,run_id TEXT,sector_id TEXT,npc_serial INTEGER,npc_id TEXT)",
          "CREATE TABLE monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,run_id TEXT,sector_id TEXT,npc_serial INTEGER,ordinal INTEGER,item_id TEXT,quantity INTEGER,gold INTEGER,grade TEXT,status_xml TEXT,x REAL,y REAL,z REAL,npc_rank INTEGER,enhance_level INTEGER,state TEXT DEFAULT 'GROUND',inventory_id INTEGER)",
          "CREATE TABLE monster_ground_status(loot_id INTEGER,status_key TEXT,value REAL)",
          "CREATE TABLE monster_loot_npc_definition(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
          "CREATE TABLE monster_loot_npc(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
          "CREATE TABLE monster_loot_rule(rule_id TEXT,difficulty TEXT,rank TEXT,definition_xml TEXT)",
          "INSERT INTO monster_loot_rule VALUES('MR_1','NORMAL','NORMAL','<item><RandomDropInfo><DropCount value=\"0\"/></RandomDropInfo><SurelyDropInfo><Gold><DropCount value=\"(1,1)\"/></Gold></SurelyDropInfo><CategoryDropInfoIds><item value=\"CAT_XML\"/></CategoryDropInfoIds></item>')");
      String[] policies = {
        "BY_NPC_ITEM_LIST",
        "BY_CATEGORY",
        "BY_STAGE_RULE",
        "BY_DROP_RULE",
        "BY_BOTH",
        "NONE",
        "NO_DROP",
        "",
        "UNKNOWN_FUTURE_POLICY"
      };
      NpcClassifier.bindDatabase(db);
      MonsterLootDao dao = new MonsterLootDao(db, new Random(13));
      for (int i = 0; i < policies.length; i++) {
        String npcId = "Npc_" + i;
        String policy = policies[i];
        String xml =
            "<item><Rank value=\"NORMAL\"/><ClassType value=\"WARRIOR\"/><Level value=\"10\"/>"
                + "<DropItemWhenDie value=\"true\"/><CategoryDropInfoIds>"
                + "<item value=\"CAT_XML\"/></CategoryDropInfoIds>"
                + "<ItemDropInfo><DropByType value=\"" + policy + "\"/>"
                + "<ItemDropCount value=\"1\"/><DropNothingProbability value=\"0\"/>"
                + "<Items><item><Id value=\"TestGem\"/><Probability value=\"100\"/></item></Items>"
                + "</ItemDropInfo></item>";
        exec(
            db,
            "INSERT INTO Npc(Id,RaceId,Ignorable,AiScript,HpGaugeLine) VALUES('" + npcId + "','Goblin','false','AI_Normal','1')",
            "INSERT INTO monster_loot_npc_definition VALUES('" + npcId + "','" + xml + "')",
            "INSERT INTO monster_loot_npc VALUES('" + npcId + "','" + xml + "')");
        List<MonsterLootDao.Ground> drops =
            dao.death(1, "run_m", "StCatXml", "NORMAL", "sec1", 100 + i, npcId, 0f, 0f, 0f);
        if ("NONE".equals(policy) || "NO_DROP".equals(policy)) {
          check(drops.isEmpty(), "No-drop policy must emit 0 items: " + policy);
        } else {
          check(!drops.isEmpty(), "Policy should emit drop without UOE: " + policy);
        }
      }
      verifyNamedNpcInheritance(db);
      List<MonsterLootDao.Ground> firstDrops = dao.ground(1, "run_m", "sec1");
      check(!firstDrops.isEmpty(), "Ground loot persisted");
      MonsterLootDao.Claim claim = dao.claim(1, "run_m", "sec1", firstDrops.get(0).serial());
      check(claim.result() == 0, "Ground loot claim succeeded, result=" + claim.result());
    }
    System.out.println("  [OK] MonsterDropGeneration all DropByType policies (0 UOE)");
  }

  private static void verifyNamedNpcInheritance(Database db) throws Exception {
    exec(db, "CREATE TABLE IF NOT EXISTS NamedNpc(row_id INTEGER PRIMARY KEY,"
            + "Id TEXT,BaseNpcId TEXT,Rank TEXT,Ignorable TEXT)",
        "INSERT INTO NamedNpc(Id,BaseNpcId,Rank,Ignorable) VALUES('AliasBase','Npc_0','BOSS','true')",
        "INSERT INTO NamedNpc(Id,BaseNpcId,Rank,Ignorable) VALUES('AliasFinal','AliasBase','','false')");
    try (var sql = db.open()) {
      var rule = MonsterLootDao.npcDefinition(sql, "AliasFinal");
      check("AliasFinal".equals(rule.value("Id")) && "BOSS".equals(rule.value("Rank"))
          && "false".equals(rule.value("Ignorable")) && "WARRIOR".equals(rule.value("ClassType")),
          "two-level named monster must inherit unchanged fields and honor the final override");
    }
  }

  private static void verifyMonsterDropRollbackAndReplay(Path tempDir) throws Exception {
    try (var db = new Database(tempDir.resolve("monster_drops.db").toString())) {
      NpcClassifier.bindDatabase(db);
      var drops = new MonsterLootDao(db, new Random(13));
      exec(db, """
          CREATE TRIGGER injected_drop_rollback BEFORE INSERT ON monster_ground_loot
          WHEN NEW.run_id = 'run-retry' BEGIN SELECT RAISE(ROLLBACK,'isolated drop write failed'); END
          """);
      try {
        drops.death(1, "run-retry", "StCatXml", "NORMAL", "sec1", 200, "Npc_0", 0f, 0f, 0f);
        throw new AssertionError("failed ground write was accepted");
      } catch (IllegalStateException failure) {
        Throwable original = failure.getCause();
        check(original != null && original.getMessage().contains("isolated drop write failed"),
            "a rollback failure masked the original ground write: " + original);
        check(original.getSuppressed().length == 1, "lost the secondary rollback diagnostic");
      }
      check(receiptCount(db) == 0 && drops.ground(1, "run-retry", "sec1").isEmpty(),
          "an incomplete monster defeat or ground batch survived the failed transaction");
      exec(db, "DROP TRIGGER injected_drop_rollback");
      var first = drops.death(1, "run-retry", "StCatXml", "NORMAL", "sec1", 200, "Npc_0", 0f, 0f, 0f);
      var replay = drops.death(1, "run-retry", "StCatXml", "NORMAL", "sec1", 200, "Npc_0", 0f, 0f, 0f);
      check(!first.isEmpty() && replay.isEmpty() && receiptCount(db) == 1,
          "retry must persist the full normal drop once and no replay");
      check(drops.ground(1, "run-retry", "sec1").size() == first.size(), "replayed persisted drops");
    }
    System.out.println("  [OK] original drop error, clean rollback, successful retry and durable replay");
  }

  static int receiptCount(Database db) throws Exception {
    try (var con = db.open();
        var stmt = con.createStatement();
        var rows = stmt.executeQuery("SELECT COUNT(*) FROM monster_loot_death WHERE run_id='run-retry'")) {
      check(rows.next(), "missing receipt count");
      return rows.getInt(1);
    }
  }

  private static void verifyRealStaticDbCategories(Path tempDir) throws Exception {
    Path source = Path.of(System.getProperty(STATIC_DB, "E:/疾风之刃/kritika_test/ser/data/jfzr.db"));
    if (!Files.isRegularFile(source)) {
      if (System.getProperty(STATIC_DB) != null) {
        throw new java.nio.file.NoSuchFileException(source.toString());
      }
      System.out.println("  [SKIP] real static DB absent");
      return;
    }
    int checked = 0;
    try (Connection ro = DriverManager.getConnection(
            "jdbc:sqlite:" + source.toUri().toASCIIString() + "?mode=ro&immutable=1");
        Statement st = ro.createStatement();
        ResultSet rs =
            st.executeQuery(
                "SELECT category_id, definition_xml FROM monster_loot_category "
                    + "WHERE definition_xml LIKE '%(0.00)%' OR category_id LIKE 'Rg09_St%' LIMIT 20")) {
      try (Database tmp = new Database(tempDir.resolve("real_sample.db").toString())) {
        seedSettlementDb(tmp);
        exec(tmp, "DELETE FROM monster_loot_category");
        exec(tmp,
            "CREATE TABLE Npc(row_id INTEGER PRIMARY KEY,Id TEXT,RaceId TEXT,Ignorable TEXT,AiScript TEXT,HpGaugeLine TEXT)",
            "CREATE TABLE monster_loot_rank(rank TEXT PRIMARY KEY,wire_rank INTEGER)",
            "INSERT INTO monster_loot_rank VALUES('NORMAL',0)",
            "CREATE TABLE monster_loot_gold(key TEXT PRIMARY KEY,value REAL)",
            "INSERT INTO monster_loot_gold VALUES('Basis',10),('Increment',5),('WARRIOR',1)",
            "CREATE TABLE monster_loot_death(character_id INTEGER,run_id TEXT,sector_id TEXT,npc_serial INTEGER,npc_id TEXT)",
            "CREATE TABLE monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,run_id TEXT,sector_id TEXT,npc_serial INTEGER,ordinal INTEGER,item_id TEXT,quantity INTEGER,gold INTEGER,grade TEXT,status_xml TEXT,x REAL,y REAL,z REAL,npc_rank INTEGER,enhance_level INTEGER,state TEXT DEFAULT 'GROUND',inventory_id INTEGER)",
            "CREATE TABLE monster_ground_status(loot_id INTEGER,status_key TEXT,value REAL)",
            "CREATE TABLE monster_loot_npc_definition(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
            "CREATE TABLE monster_loot_npc(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
            "CREATE TABLE monster_loot_rule(rule_id TEXT,difficulty TEXT,rank TEXT,definition_xml TEXT)");
        while (rs.next()) {
          String cid = rs.getString(1);
          String xml = rs.getString(2);
          try (Connection rw = tmp.open();
              var ps = rw.prepareStatement("INSERT INTO monster_loot_category VALUES(?,?)")) {
            ps.setString(1, cid);
            ps.setString(2, xml);
            ps.executeUpdate();
          }
          String npcXml =
              "<item><Rank value=\"NORMAL\"/><ClassType value=\"WARRIOR\"/><Level value=\"70\"/>"
                  + "<DropItemWhenDie value=\"true\"/><CategoryDropInfoIds>"
                  + "<item value=\"" + cid + "\"/></CategoryDropInfoIds>"
                  + "<ItemDropInfo><DropByType value=\"BY_CATEGORY\"/></ItemDropInfo></item>";
          try (Connection rw = tmp.open();
              var ps1 = rw.prepareStatement("INSERT INTO monster_loot_npc_definition VALUES(?,?)");
              var ps2 = rw.prepareStatement("INSERT INTO monster_loot_npc VALUES(?,?)")) {
            ps1.setString(1, "Mob_" + checked);
            ps1.setString(2, npcXml);
            ps1.executeUpdate();
            ps2.setString(1, "Mob_" + checked);
            ps2.setString(2, npcXml);
            ps2.executeUpdate();
          }
          exec(tmp, "INSERT INTO Npc(Id,RaceId,Ignorable,AiScript,HpGaugeLine) VALUES('Mob_" + checked + "','Goblin','false','AI_Normal','1')");
          NpcClassifier.bindDatabase(tmp);
          new MonsterLootDao(tmp, new Random(checked + 1))
              .death(1, "real_run", "StCatXml", "NORMAL", "sec1", 500 + checked, "Mob_" + checked, 0f, 0f, 0f);
          checked++;
        }
      }
    }
    check(checked >= 14, "Expected >=14 real (0.00)/Rg09 categories sampled, got " + checked);
    System.out.println("  [OK] Real static jfzr.db read-only sample categories=" + checked + " (0 UOE/NFE)");
  }
}
