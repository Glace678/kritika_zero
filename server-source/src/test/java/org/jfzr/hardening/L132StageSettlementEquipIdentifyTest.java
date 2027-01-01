// 【模块职责】验证副本翻牌随机模板装备的鉴定标记守卫、基础属性来源对齐与鉴定/重鉴定零主键冲突契约。
// 【上游入口与下游输出】在独立临时 SQLite 库与最小 SDB 资源目录上串联 StageSettlementDao 与 RepairAndOptionService。
// 【线程模型与不变量】每组用例独占临时目录并在结束时清理；不访问真实存档、生产静态库，不修改表结构。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改翻牌装备抽样或领取落盘后，直接运行本类 main 方法验证 5 组用例。
package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.StageSettlementMigration;
import org.jfzr.data.dao.MonsterLootDao;
import org.jfzr.data.dao.StageSettlementDao;
import org.jfzr.economy.RepairAndOptionService;

public final class L132StageSettlementEquipIdentifyTest {
  private static final long CHAR_ID = 11L;
  private static final String STAGE_ID = "L132IdentifyStage";
  private static final String GRADE = "LEGEND";
  private static final String PART = "MAIN_WEAPON";
  private static final String RANDOM_ITEM = "L132RndSword60";
  private static final String UNIQUE_ITEM = "L132UniqueSword60";
  private static final String CATALYST_ID = "Cat_Good_01";
  private static final int ITEM_LEVEL = 60;
  private static final int GRADE_BONUS = 5;
  private static final double BASE_ATK_WEIGHT = 2.5;
  private static final double BASE_HP_WEIGHT = 1.5;
  private static final double BASE_ATK_FACTOR = 100.0;
  private static final double BASE_HP_FACTOR = 80.0;
  private static final double AFFIX_ATK_FACTOR = 10.0;
  private static final double AFFIX_CRIT_FACTOR = 2.0;

  private L132StageSettlementEquipIdentifyTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l132-stage-equip-identify-");
    try {
      verifyUnidentifiedRandomEquipZeroPrewriteAndIdentify(tempDir.resolve("case1_unid"));
      verifyMissingIdentifiedColumnDefaultsToZeroPrewrite(tempDir.resolve("case2_no_col"));
      verifyIdentifiedRandomEquipReidentifySameKeyZeroConflict(tempDir.resolve("case3_reid"));
      verifyLegacyPendingRewardStatusClaimsWithMonsterLootSource(tempDir.resolve("case4_legacy"));
      verifyNonRandomEquipUnchanged(tempDir.resolve("case5_unique"));
      System.out.println("PASS: L132StageSettlementEquipIdentifyTest 全部 5 组翻牌装备鉴定用例通过");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyUnidentifiedRandomEquipZeroPrewriteAndIdentify(Path dir)
      throws Exception {
    Path resDir = writeSupportResources(dir.resolve("Resource"));
    writeIdentifyPoolXml(
        resDir.resolve("Common/Database"),
        "<item><Id value=\"AttackPower\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(12, 12)\"/><Probability value=\"1.0\"/></item>",
        "<item><Id value=\"Critical\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(10, 10)\"/><Probability value=\"1.0\"/></item>");
    try (var db = new Database(dir.resolve("unid.db").toString(), SoloBalance.VANILLA)) {
      seedSettlementFixture(db, true, "false", true);
      var dao = new StageSettlementDao(db, new Random(101L));
      var run = dao.prepare(CHAR_ID, "run-unid", STAGE_ID, "NORMAL", "SS", 1);
      var reward = run.cards().getFirst().rewards().getFirst();
      require(RANDOM_ITEM.equals(reward.itemId()), "应抽中随机模板装备: " + reward.itemId());
      require(reward.statuses().isEmpty(), "未鉴定翻牌随机模板装备不得预写属性: " + reward.statuses());
      require(scalar(db, "SELECT count(*) FROM stage_settlement_reward_status") == 0L,
          "未鉴定翻牌装备在 stage_settlement_reward_status 中应为零行");

      var claim = dao.claim(CHAR_ID, "run-unid", 0);
      require(claim.ok() && claim.changes().size() == 1, "翻牌领取应成功: " + claim.code());
      long instanceId = claim.changes().getFirst().item().id();
      int slotIndex = (int) scalar(db, "SELECT slot_index FROM character_inventory WHERE id=" + instanceId);
      require(scalar(db, "SELECT count(*) FROM equipment_instance_status WHERE instance_id=" + instanceId) == 0L,
          "未鉴定翻牌装备领取后 equipment_instance_status 应为零预写");

      var service = new RepairAndOptionService(db, resDir);
      var identified = service.identifyBag(CHAR_ID, 0, slotIndex, 2026L);
      require(identified.instance() == instanceId, "鉴定返回实例 ID 应匹配");
      require("p3:SDB-identify".equals(scalarText(db,
              "SELECT source FROM equipment_instance_status WHERE instance_id=" + instanceId
                  + " AND kind='STATUS' AND status_key='AttackPower'")),
          "鉴定后 AttackPower 应以 p3:SDB-identify 落盘且无主键冲突");
      require(MonsterLootDao.Item.DEFAULT_STATUS_SOURCE.equals(scalarText(db,
              "SELECT source FROM equipment_instance_status WHERE instance_id=" + instanceId
                  + " AND kind='STATUS' AND status_key='MaxHp'")),
          "鉴定后非冲突模板基础属性 MaxHp 应自动补齐为 monster-loot");
      System.out.println("  [OK] Case 1: 未鉴定翻牌随机模板装备零预写且鉴定成功无主键冲突");
    }
  }

  private static void verifyMissingIdentifiedColumnDefaultsToZeroPrewrite(Path dir) throws Exception {
    Files.createDirectories(dir);
    try (var db = new Database(dir.resolve("no_col.db").toString(), SoloBalance.VANILLA)) {
      seedSettlementFixture(db, false, null, true);
      var dao = new StageSettlementDao(db, new Random(102L));
      var run = dao.prepare(CHAR_ID, "run-nocol", STAGE_ID, "NORMAL", "SS", 1);
      var reward = run.cards().getFirst().rewards().getFirst();
      require(RANDOM_ITEM.equals(reward.itemId()), "旧库应正常抽中随机模板装备");
      require(reward.statuses().isEmpty(), "缺失 EquipInfo_Identified 列的旧库应安全默认零预写");

      var claim = dao.claim(CHAR_ID, "run-nocol", 0);
      require(claim.ok() && claim.changes().size() == 1, "旧库翻牌领取应成功");
      long instanceId = claim.changes().getFirst().item().id();
      require(scalar(db, "SELECT count(*) FROM equipment_instance_status WHERE instance_id=" + instanceId) == 0L,
          "旧库领取后 equipment_instance_status 应保持零预写");
      System.out.println("  [OK] Case 2: 缺失 EquipInfo_Identified 列的旧库安全默认零预写");
    }
  }

  private static void verifyIdentifiedRandomEquipReidentifySameKeyZeroConflict(Path dir)
      throws Exception {
    Path resDir = writeSupportResources(dir.resolve("Resource"));
    writeIdentifyPoolXml(
        resDir.resolve("Common/Database"),
        "<item><Id value=\"Critical\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(10, 10)\"/><Probability value=\"1.0\"/></item>",
        "<item><Id value=\"AttackPower\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(15, 15)\"/><Probability value=\"1.0\"/></item>");
    try (var db = new Database(dir.resolve("reid.db").toString(), SoloBalance.VANILLA)) {
      seedSettlementFixture(db, true, "true", true);
      var dao = new StageSettlementDao(db, new Random(103L));
      var run = dao.prepare(CHAR_ID, "run-id", STAGE_ID, "NORMAL", "SS", 1);
      var reward = run.cards().getFirst().rewards().getFirst();
      double expectedBaseAtk = BASE_ATK_WEIGHT * BASE_ATK_FACTOR;
      double expectedBaseHp = BASE_HP_WEIGHT * BASE_HP_FACTOR;
      require(Math.abs(reward.statuses().getOrDefault("AttackPower", 0d) - expectedBaseAtk) < 1e-6,
          "已鉴定翻牌装备应预写模板 AttackPower 基础属性");

      var claim = dao.claim(CHAR_ID, "run-id", 0);
      require(claim.ok() && claim.changes().size() == 1, "已鉴定翻牌领取应成功");
      long instanceId = claim.changes().getFirst().item().id();
      int slotIndex = (int) scalar(db, "SELECT slot_index FROM character_inventory WHERE id=" + instanceId);
      assertSourceAndValue(db, instanceId, "AttackPower", MonsterLootDao.Item.DEFAULT_STATUS_SOURCE, expectedBaseAtk);
      assertSourceAndValue(db, instanceId, "MaxHp", MonsterLootDao.Item.DEFAULT_STATUS_SOURCE, expectedBaseHp);

      var service = new RepairAndOptionService(db, resDir);
      service.reidentifyBag(CHAR_ID, 0, slotIndex, CATALYST_ID, 3001L);
      double expectedMergedAtk = expectedBaseAtk + 15.0 * AFFIX_ATK_FACTOR;
      assertSourceAndValue(db, instanceId, "AttackPower", "p3:SDB-identify", expectedMergedAtk);
      assertSourceAndValue(db, instanceId, "MaxHp", MonsterLootDao.Item.DEFAULT_STATUS_SOURCE, expectedBaseHp);

      writeIdentifyPoolXml(
          resDir.resolve("Common/Database"),
          "<item><Id value=\"Critical\"/><IncreaseType value=\"ADD\"/>"
              + "<ValueRange value=\"(10, 10)\"/><Probability value=\"1.0\"/></item>",
          "<item><Id value=\"MoveSpeed\"/><IncreaseType value=\"ADD\"/>"
              + "<ValueRange value=\"(4, 4)\"/><Probability value=\"1.0\"/></item>");
      var serviceMove = new RepairAndOptionService(db, resDir);
      serviceMove.reidentifyBag(CHAR_ID, 0, slotIndex, CATALYST_ID, 3002L);
      assertSourceAndValue(db, instanceId, "AttackPower", MonsterLootDao.Item.DEFAULT_STATUS_SOURCE, expectedBaseAtk);
      assertSourceAndValue(db, instanceId, "MaxHp", MonsterLootDao.Item.DEFAULT_STATUS_SOURCE, expectedBaseHp);
      assertSourceAndValue(db, instanceId, "MoveSpeed", "p3:SDB-identify", 4.0);
      System.out.println("  [OK] Case 3: 已鉴定翻牌随机模板装备重鉴定撞同 key 零冲突且基础属性正确替换与恢复");
    }
  }

  private static void verifyLegacyPendingRewardStatusClaimsWithMonsterLootSource(Path dir)
      throws Exception {
    Path resDir = writeSupportResources(dir.resolve("Resource"));
    writeIdentifyPoolXml(
        resDir.resolve("Common/Database"),
        "<item><Id value=\"Critical\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(8, 8)\"/><Probability value=\"1.0\"/></item>",
        "<item><Id value=\"AttackPower\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(10, 10)\"/><Probability value=\"1.0\"/></item>");
    try (var db = new Database(dir.resolve("legacy.db").toString(), SoloBalance.VANILLA)) {
      seedSettlementFixture(db, true, "true", true);
      double expectedBaseAtk = BASE_ATK_WEIGHT * BASE_ATK_FACTOR;
      exec(db,
          "INSERT INTO stage_settlement_run(character_id,run_id,stage_id,difficulty,clear_rank,rule_id,"
              + "stage_level,vip_active,reward_count,card_count) VALUES(" + CHAR_ID
              + ",'run-legacy','" + STAGE_ID + "','NORMAL','SS','R_L132',60,0,1,1)",
          "INSERT INTO stage_settlement_reward(character_id,run_id,card_index,reward_index,reward_type,"
              + "kind,item_id,item_row_id,quantity,gold,grade,item_level) VALUES(" + CHAR_ID
              + ",'run-legacy',0,0,0,'ITEM','" + RANDOM_ITEM + "',1,1,0,'" + GRADE + "'," + ITEM_LEVEL + ")",
          "INSERT INTO stage_settlement_reward_status(character_id,run_id,card_index,reward_index,status_key,value)"
              + " VALUES(" + CHAR_ID + ",'run-legacy',0,0,'AttackPower'," + expectedBaseAtk + ")");

      var claim = new StageSettlementDao(db).claim(CHAR_ID, "run-legacy", 0);
      require(claim.ok() && claim.changes().size() == 1, "历史未领取翻牌记录领取应成功");
      long instanceId = claim.changes().getFirst().item().id();
      int slotIndex = (int) scalar(db, "SELECT slot_index FROM character_inventory WHERE id=" + instanceId);
      assertSourceAndValue(db, instanceId, "AttackPower", MonsterLootDao.Item.DEFAULT_STATUS_SOURCE, expectedBaseAtk);

      new RepairAndOptionService(db, resDir).reidentifyBag(CHAR_ID, 0, slotIndex, CATALYST_ID, 4001L);
      assertSourceAndValue(db, instanceId, "AttackPower", "p3:SDB-identify", expectedBaseAtk + 10.0 * AFFIX_ATK_FACTOR);
      System.out.println("  [OK] Case 4: 历史未领取翻牌记录按 monster-loot 落盘且重鉴定撞同 key 零冲突");
    }
  }

  private static void verifyNonRandomEquipUnchanged(Path dir) throws Exception {
    Files.createDirectories(dir);
    try (var db = new Database(dir.resolve("unique.db").toString(), SoloBalance.VANILLA)) {
      seedSettlementFixture(db, true, "true", false);
      var dao = new StageSettlementDao(db, new Random(105L));
      var run = dao.prepare(CHAR_ID, "run-unique", STAGE_ID, "NORMAL", "SS", 1);
      var reward = run.cards().getFirst().rewards().getFirst();
      require(UNIQUE_ITEM.equals(reward.itemId()), "非随机模板分支应抽中固定装备: " + reward.itemId());
      require(reward.statuses().isEmpty(), "非随机模板装备翻牌不应写入模板基础属性");
      System.out.println("  [OK] Case 5: 非随机模板装备 (!randomType) 翻牌行为保持不变");
    }
  }

  private static void seedSettlementFixture(
      Database db, boolean includeIdentifiedCol, String identifiedValue, boolean randomType)
      throws Exception {
    db.applySchema();
    String ruleXml = buildRuleXml(randomType);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      StageSettlementMigration.createSettlementTables(st);
      createCommonTables(st, includeIdentifiedCol);
      seedCommonRows(st, includeIdentifiedCol, identifiedValue, ruleXml);
    }
  }

  private static void createCommonTables(Statement st, boolean includeIdentifiedCol) throws Exception {
    String identifiedCol = includeIdentifiedCol ? "EquipInfo_Identified TEXT," : "";
    for (String sql : List.of(
        "ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0",
        "CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY, membership_expire TEXT DEFAULT '')",
        "CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)",
        "CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER NOT NULL)",
        "CREATE TABLE IF NOT EXISTS character_exp_event(character_id INTEGER NOT NULL, event_key TEXT NOT NULL, amount INTEGER NOT NULL, base_amount INTEGER NOT NULL DEFAULT 0, source TEXT NOT NULL, old_level INTEGER NOT NULL DEFAULT 1, new_level INTEGER NOT NULL DEFAULT 1, old_exp INTEGER NOT NULL DEFAULT 0, new_exp INTEGER NOT NULL DEFAULT 0, old_sp INTEGER NOT NULL DEFAULT 0, new_sp INTEGER NOT NULL DEFAULT 0, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, event_key))",
        "CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL, updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)",
        "CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, ClearExp TEXT, ClearGold TEXT, Level INTEGER, StageClearRewardRule_Id TEXT, StageClearRewardRule_EquipableItemLevelRange TEXT, StageClearRewardRule_VipAdditionalRewardId TEXT)",
        "CREATE TABLE IF NOT EXISTS StageDifficultySettingInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageClearBonus_ExpBonusRate TEXT, StageClearBonus_GoldBonusRate TEXT)",
        "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT,"
            + "EquipInfo_EquipPart TEXT, ItemLevel INTEGER, " + identifiedCol
            + "NoDropFromStageClear TEXT, EquipInfo_IsTemplateItem TEXT,"
            + "EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT,"
            + "EquipInfo_SpecificIdentifyTableId TEXT, EquipInfo_EquipCategory TEXT,"
            + "UsableInfo_UseEffect TEXT, UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT,"
            + "UsableInfo_TargetLimitGrade TEXT, UsableInfo_TargetLimitItemLevel TEXT,"
            + "UsableInfo_LimitLevel TEXT, MaxStackCount INTEGER, MaxPossessionLimit INTEGER,"
            + "Grade TEXT, InventoryTab TEXT, EquipInfo_MaxDurability REAL)",
        "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, item_def_id TEXT, item_level INTEGER, grade TEXT, attack_power REAL, src_file TEXT)",
        "CREATE TABLE IF NOT EXISTS ItemGrade(row_id INTEGER PRIMARY KEY, src_file TEXT, Id TEXT, BonusItemLevel INTEGER)",
        "CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER, status_key TEXT, factor REAL, PRIMARY KEY(level, status_key))",
        "CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER PRIMARY KEY, attack_power REAL)",
        "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, option_choice TEXT DEFAULT '', expire_time TEXT DEFAULT '', tab INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER, slot TEXT, equip_id INTEGER, instance_id INTEGER)",
        "CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id, kind, status_key))")) {
      st.execute(sql);
    }
  }

  private static void seedCommonRows(
      Statement st, boolean includeIdentifiedCol, String identifiedValue, String ruleXml)
      throws Exception {
    String idPrefix = includeIdentifiedCol ? "'" + identifiedValue + "'," : "";
    String idBlank = includeIdentifiedCol ? "''," : "";
    for (String sql : List.of(
        "INSERT OR REPLACE INTO gameplay_setting VALUES('progression.max_level','150'),('progression.experience_multiplier','1')",
        "INSERT OR REPLACE INTO character_exp_curve VALUES(1,100),(60,60000),(61,70000)",
        "INSERT OR REPLACE INTO StageInfo VALUES(1,'" + STAGE_ID + "','STAGE','0','0',60,'R_L132','(60,60)','')",
        "INSERT OR REPLACE INTO StageDifficultySettingInfo VALUES(1,'NORMAL','0','0')",
        "INSERT OR REPLACE INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ACCOUNT'),('CONSUME_TAB',1,'ACCOUNT')",
        "INSERT OR REPLACE INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES(1,'l132_id_user','x',0,0)",
        "INSERT OR REPLACE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(" + CHAR_ID + ",1,0,'L132Hero',1,60,0,50000)",
        "INSERT OR REPLACE INTO character_progression(character_id,skill_points) VALUES(" + CHAR_ID + ",0)",
        "INSERT INTO stage_settlement_rule VALUES('R_L132','NORMAL','SS','" + ruleXml + "','test')",
        "INSERT INTO ItemInfo VALUES(1,'" + RANDOM_ITEM + "','Item/Equipment_Random.xml','" + PART + "'," + ITEM_LEVEL + "," + idPrefix + "'false','true',NULL,NULL,'','','','','','','','',1,0,'" + GRADE + "','EQUIPMENT_TAB',100.0)",
        "INSERT INTO ItemInfo VALUES(2,'" + UNIQUE_ITEM + "','Item/Equipment.xml','" + PART + "'," + ITEM_LEVEL + "," + idPrefix + "'false','false',NULL,NULL,'','','','','','','','',1,0,'" + GRADE + "','EQUIPMENT_TAB',100.0)",
        "INSERT INTO ItemInfo VALUES(3,'" + CATALYST_ID + "','','',1," + idBlank + "'false','false',NULL,NULL,'','','REIDENTIFY_ALL_GOOD','TargetItemType','ALL','(0,0)','(0,0)','(0,0)',99,0,'RARE','CONSUME_TAB',0.0)",
        "INSERT INTO item_detail VALUES(1,'" + RANDOM_ITEM + "'," + ITEM_LEVEL + ",'" + GRADE + "',NULL,'Item/Equipment_Random.xml')",
        "INSERT INTO ItemGrade VALUES(1,'Item/ItemGrade.xml','" + GRADE + "'," + GRADE_BONUS + ")",
        "INSERT INTO stage_settlement_template_status(item_id,status_key,weight,source) VALUES('" + RANDOM_ITEM + "','AttackPower'," + BASE_ATK_WEIGHT + ",'test'),('" + RANDOM_ITEM + "','MaxHp'," + BASE_HP_WEIGHT + ",'test')",
        "INSERT INTO equipment_level_status VALUES(" + (ITEM_LEVEL + GRADE_BONUS) + ",'AttackPower'," + BASE_ATK_FACTOR + "),(" + (ITEM_LEVEL + GRADE_BONUS) + ",'MaxHp'," + BASE_HP_FACTOR + "),(" + ITEM_LEVEL + ",'AttackPower'," + AFFIX_ATK_FACTOR + "),(" + ITEM_LEVEL + ",'Critical'," + AFFIX_CRIT_FACTOR + "),(" + ITEM_LEVEL + ",'MoveSpeed',1.0)",
        "INSERT INTO item_status_by_level VALUES(" + (ITEM_LEVEL + GRADE_BONUS) + "," + BASE_ATK_FACTOR + "),(" + ITEM_LEVEL + "," + AFFIX_ATK_FACTOR + ")",
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,enhance_level) VALUES(100," + CHAR_ID + ",1,0,9001,0,'" + CATALYST_ID + "',3,'RARE',0,10,0,1,'',0)")) {
      st.execute(sql);
    }
  }

  private static String buildRuleXml(boolean randomType) {
    String randomWeight = randomType ? "100" : "0";
    String uniqueWeight = randomType ? "0" : "100";
    return "<item><RandomDropInfo><DropCount value=\"1\"/><DropNothingProbability value=\"0\"/>"
        + "<Gold><Probability value=\"0\"/><AmountRange value=\"(0,0)\"/></Gold>"
        + "<Equipable><Probability value=\"100\"/>"
        + "<EquipPartProbabilities><item><EquipPart value=\"" + PART + "\"/><Probability value=\"100\"/></item></EquipPartProbabilities>"
        + "<GradeProbability><item><ItemGrade value=\"" + GRADE + "\"/><Probability value=\"100\"/></item></GradeProbability>"
        + "<CreateTypeProbabilities><RandomType value=\"" + randomWeight + "\"/><UniqueType value=\"" + uniqueWeight + "\"/></CreateTypeProbabilities>"
        + "</Equipable><DropInfos/></RandomDropInfo></item>";
  }

  private static Path writeSupportResources(Path resDir) throws Exception {
    Path dbDir = Files.createDirectories(resDir.resolve("Common/Database"));
    Path itemDir = Files.createDirectories(dbDir.resolve("Item"));
    Path luaDir = Files.createDirectories(resDir.resolve("Common/Script/Formula"));
    Files.writeString(dbDir.resolve("GeneralInfo_CN.xml"),
        "<root><item><RepairFeeRateOfEquipmentPrice value=\"0.1\"/>"
            + "<WeaponDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<ArmorDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<AccessoryDurabilityDecreasePerHit value=\"0.1\"/></item></root>");
    Files.writeString(dbDir.resolve("IdentifyOptionList.xml"),
        "<root><list><item value=\"/Database/IdentifyOptionLegend.xml\"/></list></root>");
    Files.writeString(itemDir.resolve("IdentifyUnsealCostInfo.xml"),
        "<root><item><IdentifyCost><item><CostType value=\"IDENTIFY\"/><Grade value=\"" + GRADE + "\"/>"
            + "<LevelRange value=\"(50, 70)\"/><Gold value=\"100\"/><Materials/></item></IdentifyCost></item></root>");
    Files.writeString(luaDir.resolve("PriceTable.lua"), "PriceTable = {}\n");
    Files.writeString(luaDir.resolve("GetPrice.lua"), "function GetSellPrice(l,g) return 100 end\n");
    Files.writeString(luaDir.resolve("GetDisassembleFee.lua"), "function GetDisassembleFee(l,g) return 10 end\n");
    Files.writeString(luaDir.resolve("GetDisassembleOutputId.lua"), "function GetDisassembleOutputId(l,g) return 'Mat' end\n");
    return resDir;
  }

  private static void writeIdentifyPoolXml(
      Path dbDir, String optionStatusesXml, String goodOptionStatusesXml) throws Exception {
    Files.writeString(dbDir.resolve("IdentifyOptionLegend.xml"),
        "<root><list><item><EquipPart value=\"MAIN_WEAPON\"/><Grade value=\"LEGEND\"/>"
            + "<EquipCategory value=\"\"/><Id value=\"\"/>"
            + "<OptionDetails type=\"array\"><item><LevelRange value=\"(50, 70)\"/>"
            + "<StatusCountRange value=\"(1, 1)\"/><EventOptionCountRange value=\"(0, 0)\"/>"
            + "<MasteryStatusCountRange value=\"(0, 0)\"/><Statuses type=\"array\">"
            + optionStatusesXml + "</Statuses></item></OptionDetails>"
            + "<GoodOptionDetails type=\"array\"><item><LevelRange value=\"(50, 70)\"/>"
            + "<StatusCountRange value=\"(1, 1)\"/><EventOptionCountRange value=\"(0, 0)\"/>"
            + "<MasteryStatusCountRange value=\"(0, 0)\"/><Statuses type=\"array\">"
            + goodOptionStatusesXml + "</Statuses></item></GoodOptionDetails>"
            + "</item></list></root>");
  }

  private static void assertSourceAndValue(
      Database db, long instanceId, String key, String expectedSource, double expectedValue)
      throws Exception {
    String actualSource = scalarText(db,
        "SELECT source FROM equipment_instance_status WHERE instance_id=" + instanceId
            + " AND kind='STATUS' AND status_key='" + key + "'");
    require(expectedSource.equals(actualSource),
        key + " source 不匹配: 期望 " + expectedSource + ", 实际 " + actualSource);
    double actualValue = scalarDouble(db,
        "SELECT value FROM equipment_instance_status WHERE instance_id=" + instanceId
            + " AND kind='STATUS' AND status_key='" + key + "'");
    require(Math.abs(actualValue - expectedValue) < 1e-6,
        key + " 数值不匹配: 期望 " + expectedValue + ", 实际 " + actualValue);
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      require(rs.next(), "缺少标量结果: " + sql);
      return rs.getLong(1);
    }
  }

  private static String scalarText(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      require(rs.next(), "缺少文本结果: " + sql);
      return rs.getString(1);
    }
  }

  private static double scalarDouble(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      require(rs.next(), "缺少浮点结果: " + sql);
      return rs.getDouble(1);
    }
  }

  private static void exec(Database db, String... sqls) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (String sql : sqls) {
        st.execute(sql);
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
