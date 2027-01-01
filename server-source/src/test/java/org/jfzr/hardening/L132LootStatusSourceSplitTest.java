/* 【模块职责】定向验证单人 Boss 保底与怪物掉落已鉴定模板装备的基础属性/SDB 词条双来源拆分。
 * 【上下游】使用独立临时 SQLite 库与 SDB XML 夹具调用 MonsterLootDao.death/claim，不触碰真实存档。
 * 【线程模型与不变量】单线程确定性随机种子执行；退出前清理临时目录并解绑 NpcClassifier。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅使用合成测试夹具，修改后直接运行本类 main 方法验证。 */
package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.MonsterLootDao;
import org.jfzr.economy.RepairAndOptionService;
import org.jfzr.protocol.NpcClassifier;

public final class L132LootStatusSourceSplitTest {
  private static final String PART = "MAIN_WEAPON";
  private static final String ITEM_ID = "RndLegendSword60";
  private static final int ITEM_LEVEL = 60;
  private static final double BASE_WEIGHT = 2.5;
  private static final double BASE_ATK_FACTOR = 100.0;
  private static final double AFFIX_ATK_FACTOR = 10.0;
  private static final double AFFIX_CRIT_FACTOR = 2.0;
  private static final double AFFIX_SPEED_FACTOR = 1.5;

  private L132LootStatusSourceSplitTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l132_loot_status_source_split_");
    try {
      verifySoloBossPityIdentifiedSplitAndOptionChoice(tempDir.resolve("solo_pity_split"));
      verifySoloBossPitySameKeyOverlapUsesIdentifySource(tempDir.resolve("solo_pity_overlap"));
      verifySoloBossPityNoPoolKeepsBaseSourceOnly(tempDir.resolve("solo_pity_nopool"));
      verifySoloBossPityLockedReidentifyEndToEnd(tempDir.resolve("solo_pity_locked_reid"));
      System.out.println("PASS: L132LootStatusSourceSplitTest all checks passed");
    } finally {
      NpcClassifier.bindDatabase(null);
      deleteRecursively(tempDir);
    }
  }

  private static void verifySoloBossPityIdentifiedSplitAndOptionChoice(Path dir) throws Exception {
    Files.createDirectories(dir);
    writeSdbPool(dir,
        "<item><Id value=\"Critical\"/><IncreaseType value=\"ADD\"/>"
            + "<ValueRange value=\"(10, 10)\"/><Probability value=\"1.0\"/></item>");
    try (var db = new Database(dir.resolve("solo_split.db").toString(), soloEnabled())) {
      seedSoloBossSchemaWithSource(db);
      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(701));
      var drops = dao.death(11L, "run-solo-split", "St60", "NORMAL", "sec1", 901, "Boss60", 10f, 0f, 10f);
      MonsterLootDao.Ground drop = findItemDrop(drops, ITEM_ID);
      check("monster-loot".equals(drop.item().statusSource("AttackPower")),
          "expected AttackPower source=monster-loot, got " + drop.item().statusSources());
      check("p3:SDB-identify".equals(drop.item().statusSource("Critical")),
          "expected Critical source=p3:SDB-identify, got " + drop.item().statusSources());
      check("monster-loot".equals(scalarText(db,
              "SELECT source FROM monster_ground_status WHERE loot_id=" + drop.id()
                  + " AND status_key='AttackPower'")),
          "ground AttackPower source must persist as monster-loot");
      check("p3:SDB-identify".equals(scalarText(db,
              "SELECT source FROM monster_ground_status WHERE loot_id=" + drop.id()
                  + " AND status_key='Critical'")),
          "ground Critical source must persist as p3:SDB-identify");

      var claim = dao.claim(11L, "run-solo-split", "sec1", drop.serial());
      check(claim.result() == 0 && claim.changes().size() == 1, "claim failed: " + claim.result());
      long instanceId = claim.changes().get(0).item().id();
      check("monster-loot".equals(scalarText(db,
              "SELECT source FROM equipment_instance_status WHERE instance_id=" + instanceId
                  + " AND kind='STATUS' AND status_key='AttackPower'")),
          "claimed AttackPower must have source=monster-loot");
      check("p3:SDB-identify".equals(scalarText(db,
              "SELECT source FROM equipment_instance_status WHERE instance_id=" + instanceId
                  + " AND kind='STATUS' AND status_key='Critical'")),
          "claimed Critical must have source=p3:SDB-identify");
      check("p3:SDB-identify".equals(scalarText(db,
              "SELECT option_choice FROM character_inventory WHERE id=" + instanceId)),
          "claimed solo boss pity gear must set option_choice=p3:SDB-identify");
      System.out.println("  [OK] Case 1: solo boss pity identified drop splits sources and syncs option_choice");
    }
  }

  private static void verifySoloBossPitySameKeyOverlapUsesIdentifySource(Path dir) throws Exception {
    Files.createDirectories(dir);
    writeSdbPool(dir,
        "<item><Id value=\"AttackPower\"/><IncreaseType value=\"MULTIPLY\"/>"
            + "<ValueRange value=\"(1.5, 1.5)\"/><Probability value=\"1.0\"/></item>");
    try (var db = new Database(dir.resolve("solo_overlap.db").toString(), soloEnabled())) {
      seedSoloBossSchemaWithSource(db);
      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(702));
      var drops = dao.death(11L, "run-solo-overlap", "St60", "NORMAL", "sec1", 902, "Boss60", 10f, 0f, 10f);
      MonsterLootDao.Ground drop = findItemDrop(drops, ITEM_ID);
      double expectedAtk = BASE_WEIGHT * BASE_ATK_FACTOR * 1.5 * AFFIX_ATK_FACTOR;
      check(Math.abs(drop.item().status().getOrDefault("AttackPower", 0d) - expectedAtk) < 1e-6,
          "expected multiplied AttackPower=" + expectedAtk + ", got " + drop.item().status());
      check("p3:SDB-identify".equals(drop.item().statusSource("AttackPower")),
          "overlapping AttackPower must take source=p3:SDB-identify, got " + drop.item().statusSources());
      var claim = dao.claim(11L, "run-solo-overlap", "sec1", drop.serial());
      check(claim.result() == 0 && claim.changes().size() == 1, "overlap claim failed");
      long instanceId = claim.changes().get(0).item().id();
      check("p3:SDB-identify".equals(scalarText(db,
              "SELECT option_choice FROM character_inventory WHERE id=" + instanceId)),
          "overlapping affix must still set option_choice=p3:SDB-identify");
      System.out.println("  [OK] Case 2: overlapping MULTIPLY affix preserves value and uses p3:SDB-identify");
    }
  }

  private static void verifySoloBossPityNoPoolKeepsBaseSourceOnly(Path dir) throws Exception {
    Files.createDirectories(dir);
    try (var db = new Database(dir.resolve("solo_nopool.db").toString(), soloEnabled())) {
      seedSoloBossSchemaWithSource(db);
      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(703));
      var drops = dao.death(11L, "run-solo-nopool", "St60", "NORMAL", "sec1", 903, "Boss60", 10f, 0f, 10f);
      MonsterLootDao.Ground drop = findItemDrop(drops, ITEM_ID);
      check(Map.of("AttackPower", "monster-loot").equals(drop.item().statusSources()),
          "without SDB pool, statusSources must contain only base monster-loot, got "
              + drop.item().statusSources());
      var claim = dao.claim(11L, "run-solo-nopool", "sec1", drop.serial());
      check(claim.result() == 0 && claim.changes().size() == 1, "nopool claim failed");
      long instanceId = claim.changes().get(0).item().id();
      String choice = scalarTextOrEmpty(db,
          "SELECT COALESCE(option_choice,'') FROM character_inventory WHERE id=" + instanceId);
      check(choice.isEmpty(), "without SDB affixes, option_choice must stay empty, got " + choice);
      System.out.println("  [OK] Case 3: without SDB pool, solo boss pity keeps base monster-loot only");
    }
  }

  private static void verifySoloBossPityLockedReidentifyEndToEnd(Path dir) throws Exception {
    Path resDir = Files.createDirectories(dir.resolve("Resource"));
    writeReidentifySupportResources(resDir);
    writeSoloLockedReidentifyPool(resDir.resolve("Common/Database"));
    try (var db = new Database(dir.resolve("solo_locked_reid.db").toString(), soloEnabled())) {
      seedSoloLockedReidentifySchema(db);
      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(704));
      var drops = dao.death(11L, "run-solo-lock", "St60", "NORMAL", "sec1", 904, "Boss60", 10f, 0f, 10f);
      MonsterLootDao.Ground drop = findItemDrop(drops, ITEM_ID);
      var claim = dao.claim(11L, "run-solo-lock", "sec1", drop.serial());
      check(claim.result() == 0 && claim.changes().size() == 1, "locked reid claim failed");
      long instanceId = claim.changes().get(0).item().id();
      int equipSlot = (int) scalarLong(db, "SELECT slot_index FROM character_inventory WHERE id=" + instanceId);
      double origSpeed = scalarDouble(db,
          "SELECT value FROM equipment_instance_status WHERE instance_id=" + instanceId
              + " AND status_key='AttackSpeed' AND source='p3:SDB-identify'");
      var service = new RepairAndOptionService(db, resDir);
      var result = service.reidentifyWithModifiers(
          11L, 0, equipSlot, "Cat_Good_01",
          new RepairAndOptionService.ReidentifyModifiers("", "", Map.of(0, "Lock_Stone_01")),
          2026L);
      check(result.lockedIndices().equals(List.of(0)),
          "expected lockedIndices=[0], got " + result.lockedIndices());
      check(!result.pending(),
          "without protector, reidentifyWithModifiers must apply immediately");
      check(Math.abs(scalarDouble(db,
              "SELECT value FROM equipment_instance_status WHERE instance_id=" + instanceId
                  + " AND status_key='AttackSpeed' AND source='p3:SDB-identify'") - origSpeed) < 1e-6,
          "locked AttackSpeed must stay unchanged");
      check(scalarLong(db, "SELECT count(*) FROM equipment_instance_status WHERE instance_id="
              + instanceId + " AND status_key='Critical'") == 0,
          "unlocked Critical must be replaced");
      check(scalarLong(db, "SELECT count(*) FROM equipment_instance_status WHERE instance_id="
              + instanceId + " AND status_key='MoveSpeed' AND source='p3:SDB-identify'") == 1,
          "unlocked slot must persist MoveSpeed with p3:SDB-identify");
      double baseAtk = BASE_WEIGHT * BASE_ATK_FACTOR;
      check(Math.abs(scalarDouble(db,
              "SELECT value FROM equipment_instance_status WHERE instance_id=" + instanceId
                  + " AND status_key='AttackPower' AND source='monster-loot'") - baseAtk) < 1e-6,
          "base AttackPower must remain intact with source=monster-loot");
      System.out.println("  [OK] Case 4: solo boss pity locked reidentify preserves locked affix and base stat");
    }
  }

  private static void writeReidentifySupportResources(Path resDir) throws Exception {
    Path dbDir = Files.createDirectories(resDir.resolve("Common/Database"));
    Path itemDir = Files.createDirectories(dbDir.resolve("Item"));
    Path luaDir = Files.createDirectories(resDir.resolve("Common/Script/Formula"));
    Files.writeString(dbDir.resolve("GeneralInfo_CN.xml"),
        "<root><item><RepairFeeRateOfEquipmentPrice value=\"0.1\"/>"
            + "<WeaponDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<ArmorDurabilityDecreasePerHit value=\"0.1\"/>"
            + "<AccessoryDurabilityDecreasePerHit value=\"0.1\"/></item></root>");
    Files.writeString(dbDir.resolve("IdentifyOptionList.xml"),
        "<root><list><item value=\"/Database/IdentifyOptionSoloBoss.xml\"/></list></root>");
    Files.writeString(itemDir.resolve("IdentifyUnsealCostInfo.xml"),
        "<root><item><IdentifyCost/></item></root>");
    Files.writeString(luaDir.resolve("PriceTable.lua"), "PriceTable = {}\n");
    Files.writeString(luaDir.resolve("GetPrice.lua"), "function GetSellPrice(l,g) return 100 end\n");
    Files.writeString(luaDir.resolve("GetDisassembleFee.lua"),
        "function GetDisassembleFee(l,g) return 10 end\n");
    Files.writeString(luaDir.resolve("GetDisassembleOutputId.lua"),
        "function GetDisassembleOutputId(l,g) return 'Mat' end\n");
  }

  private static void writeSoloLockedReidentifyPool(Path dbDir) throws Exception {
    var xml = new StringBuilder("<root><list>");
    for (String grade : List.of("LEGENDARY", "MYTH", "RARE", "HIGH")) {
      xml.append("<item><EquipPart value=\"").append(PART).append("\"/><Grade value=\"")
          .append(grade).append("\"/><EquipCategory value=\"\"/><Id value=\"\"/>")
          .append("<OptionDetails type=\"array\"><item><LevelRange value=\"(50, 70)\"/>")
          .append("<StatusCountRange value=\"(2, 2)\"/><EventOptionCountRange value=\"(0, 0)\"/>")
          .append("<MasteryStatusCountRange value=\"(0, 0)\"/><Statuses type=\"array\">")
          .append("<item><Id value=\"AttackSpeed\"/><IncreaseType value=\"ADD\"/>")
          .append("<ValueRange value=\"(2, 2)\"/><Probability value=\"1.0\"/></item>")
          .append("<item><Id value=\"Critical\"/><IncreaseType value=\"ADD\"/>")
          .append("<ValueRange value=\"(10, 10)\"/><Probability value=\"1.0\"/></item>")
          .append("</Statuses></item></OptionDetails>")
          .append("<GoodOptionDetails type=\"array\"><item><LevelRange value=\"(50, 70)\"/>")
          .append("<StatusCountRange value=\"(2, 2)\"/><EventOptionCountRange value=\"(0, 0)\"/>")
          .append("<MasteryStatusCountRange value=\"(0, 0)\"/><Statuses type=\"array\">")
          .append("<item><Id value=\"AttackSpeed\"/><IncreaseType value=\"ADD\"/>")
          .append("<ValueRange value=\"(5, 5)\"/><Probability value=\"1.0\"/></item>")
          .append("<item><Id value=\"MoveSpeed\"/><IncreaseType value=\"ADD\"/>")
          .append("<ValueRange value=\"(6, 6)\"/><Probability value=\"1.0\"/></item>")
          .append("</Statuses></item></GoodOptionDetails></item>");
    }
    xml.append("</list></root>");
    Files.writeString(dbDir.resolve("IdentifyOptionSoloBoss.xml"), xml.toString());
  }

  private static void seedSoloLockedReidentifySchema(Database db) throws Exception {
    seedSoloBossSchemaWithSource(db);
    exec(db,
        "DROP TABLE ItemInfo",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,"
            + "EquipInfo_EquipPart TEXT,ItemLevel INTEGER,EquipInfo_Identified TEXT,"
            + "EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT,"
            + "EquipInfo_SpecificIdentifyTableId TEXT,EquipInfo_EquipCategory TEXT,"
            + "EquipInfo_BaseStatusId TEXT,EquipInfo_LimitLevel TEXT,StatusCondition_key TEXT,"
            + "UsableInfo_UseEffect TEXT,UsableInfo_Params_key TEXT,UsableInfo_Params_value TEXT,"
            + "UsableInfo_TargetLimitGrade TEXT,UsableInfo_TargetLimitItemLevel TEXT,"
            + "UsableInfo_LimitLevel TEXT,MaxStackCount INTEGER,MaxPossessionLimit INTEGER,"
            + "Grade TEXT,InventoryTab TEXT,EquipInfo_MaxDurability INTEGER)",
        "INSERT INTO ItemInfo VALUES"
            + "(1,'" + ITEM_ID + "','Item/Equipment_Random.xml','" + PART + "'," + ITEM_LEVEL
            + ",'true',NULL,NULL,'','SWORD','','(1, 100)','','','','','','','',1,0,'LEGENDARY','EQUIPMENT_TAB',100),"
            + "(2,'" + EnhanceService.MATERIAL
            + "','Item/Consume.xml','',1,'true',NULL,NULL,'','','','','','','','','','','',999,0,'HIGH','CONSUME_TAB',0),"
            + "(3,'ep_1_manapotion_1','Item/Consume.xml','',1,'true',NULL,NULL,'','','','','','','','','','','',999,0,'LOW','CONSUME_TAB',0),"
            + "(4,'Cat_Good_01','','',1,'',NULL,NULL,'','','','','','REIDENTIFY_ALL_GOOD','TargetItemType','ALL','(0,0)','(0,0)','(0,0)',99,0,'RARE','CONSUME_TAB',0),"
            + "(5,'Lock_Stone_01','','',1,'',NULL,NULL,'','','','','','REIDENTIFY_LOCK','','','(0,0)','(0,0)','(0,0)',99,0,'RARE','CONSUME_TAB',0)",
        "INSERT INTO equipment_level_status VALUES(" + ITEM_LEVEL + ",'AttackSpeed'," + AFFIX_SPEED_FACTOR
            + ",'test'),(" + ITEM_LEVEL + ",'MoveSpeed',1.0,'test')",
        "DELETE FROM inventory_tab_map",
        "INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ACCOUNT'),('CONSUME_TAB',1,'ACCOUNT')",
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,option_choice,enhance_level) VALUES"
            + "(100,11,1,0,9001,0,'Cat_Good_01',4,'RARE',0,10,0,1,'',0),"
            + "(101,11,2,1,9002,0,'Lock_Stone_01',5,'RARE',0,10,0,1,'',0)",
        "CREATE TABLE item_detail(equip_id INTEGER PRIMARY KEY,item_def_id TEXT,item_level INTEGER,"
            + "grade TEXT,attack_power REAL,src_file TEXT)",
        "INSERT INTO item_detail VALUES(1,'" + ITEM_ID + "'," + ITEM_LEVEL + ",'LEGENDARY',"
            + "NULL,'Item/Equipment_Random.xml')",
        "CREATE TABLE character_equipment(character_id INTEGER,slot TEXT,equip_id INTEGER,instance_id INTEGER)");
  }

  private static long scalarLong(Database db, String sql) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement(); var rows = stmt.executeQuery(sql)) {
      check(rows.next(), "missing long row for: " + sql);
      return rows.getLong(1);
    }
  }

  private static double scalarDouble(Database db, String sql) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement(); var rows = stmt.executeQuery(sql)) {
      check(rows.next(), "missing double row for: " + sql);
      return rows.getDouble(1);
    }
  }

  private static SoloBalance soloEnabled() {
    return new SoloBalance(true, 12, 8, 12, 2, 12, 300);
  }

  private static MonsterLootDao.Ground findItemDrop(List<MonsterLootDao.Ground> drops, String itemId) {
    for (var drop : drops) {
      if (itemId.equals(drop.item().id())) {
        return drop;
      }
    }
    throw new AssertionError("expected drop for item " + itemId + ", got " + drops);
  }

  private static void writeSdbPool(Path dir, String statusXml) throws Exception {
    Path sdbDir = Files.createDirectories(dir.resolve("Resource/Common/Database"));
    Files.writeString(sdbDir.resolve("IdentifyOptionList.xml"),
        "<root><list><item value=\"/Database/IdentifyOptionSoloBoss.xml\"/></list></root>");
    var xml = new StringBuilder("<root><list>");
    for (String grade : List.of("LEGENDARY", "MYTH", "RARE", "HIGH")) {
      xml.append("<item><EquipPart value=\"").append(PART).append("\"/><Grade value=\"")
          .append(grade).append("\"/><EquipCategory value=\"\"/><Id value=\"\"/>")
          .append("<OptionDetails type=\"array\"><item><LevelRange value=\"(50, 70)\"/>")
          .append("<StatusCountRange value=\"(1, 1)\"/><EventOptionCountRange value=\"(0, 0)\"/>")
          .append("<MasteryStatusCountRange value=\"(0, 0)\"/><Statuses type=\"array\">")
          .append(statusXml)
          .append("</Statuses></item></OptionDetails></item>");
    }
    xml.append("</list></root>");
    Files.writeString(sdbDir.resolve("IdentifyOptionSoloBoss.xml"), xml.toString());
  }

  private static void seedSoloBossSchemaWithSource(Database db) throws Exception {
    String npcXml = "<item><Rank value=\"BOSS\"/><ClassType value=\"WARRIOR\"/><Level value=\"60\"/>"
        + "<DropItemWhenDie value=\"true\"/><ItemDropInfo><DropByType value=\"NONE\"/>"
        + "</ItemDropInfo></item>";
    exec(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,gold INTEGER,level INTEGER,class_id INTEGER)",
        "INSERT INTO game_character VALUES(11, 1000, 60, 1)",
        "CREATE TABLE class_equip_category(class_type INTEGER,category TEXT)",
        "INSERT INTO class_equip_category VALUES(1,'SWORD')",
        "CREATE TABLE solo_loot_pity(character_id INTEGER PRIMARY KEY,misses INTEGER NOT NULL)",
        "INSERT INTO solo_loot_pity VALUES(11, 100)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,"
            + "EquipInfo_EquipPart TEXT,ItemLevel INTEGER,EquipInfo_Identified TEXT,"
            + "EquipInfo_EquipCategory TEXT,EquipInfo_LimitLevel TEXT,StatusCondition_key TEXT,"
            + "MaxStackCount INTEGER,MaxPossessionLimit INTEGER,Grade TEXT,"
            + "InventoryTab TEXT,EquipInfo_MaxDurability INTEGER)",
        "INSERT INTO ItemInfo VALUES(1,'" + ITEM_ID + "','Item/Equipment_Random.xml','"
            + PART + "'," + ITEM_LEVEL + ",'true','SWORD','(1, 100)','',1,0,'LEGENDARY','BAG',100)",
        "INSERT INTO ItemInfo VALUES(2,'" + EnhanceService.MATERIAL
            + "','Item/Consume.xml','',1,'true','','','',999,0,'HIGH','BAG',0)",
        "INSERT INTO ItemInfo VALUES(3,'ep_1_manapotion_1','Item/Consume.xml','',1,'true','','','',999,0,'LOW','BAG',0)",
        "CREATE TABLE ItemGrade(Id TEXT,src_file TEXT,BonusItemLevel INTEGER)",
        "INSERT INTO ItemGrade VALUES('LEGENDARY','Item/ItemGrade.xml',5),"
            + "('MYTH','Item/ItemGrade.xml',5),('RARE','Item/ItemGrade.xml',5),('HIGH','Item/ItemGrade.xml',5)",
        "CREATE TABLE stage_settlement_template_status(item_id TEXT,status_key TEXT,weight REAL)",
        "INSERT INTO stage_settlement_template_status VALUES('" + ITEM_ID + "','AttackPower'," + BASE_WEIGHT + ")",
        "CREATE TABLE equipment_level_status(level INTEGER,status_key TEXT,factor REAL,source TEXT,"
            + "PRIMARY KEY(level,status_key))",
        "INSERT INTO equipment_level_status VALUES(" + (ITEM_LEVEL + 5) + ",'AttackPower',"
            + BASE_ATK_FACTOR + ",'test'),"
            + "(" + ITEM_LEVEL + ",'AttackPower'," + AFFIX_ATK_FACTOR + ",'test'),"
            + "(" + ITEM_LEVEL + ",'Critical'," + AFFIX_CRIT_FACTOR + ",'test')",
        "CREATE TABLE item_status_by_level(level INTEGER PRIMARY KEY,attack_power REAL)",
        "INSERT INTO item_status_by_level VALUES(" + (ITEM_LEVEL + 5) + "," + BASE_ATK_FACTOR + "),"
            + "(" + ITEM_LEVEL + "," + AFFIX_ATK_FACTOR + ")",
        "CREATE TABLE inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)",
        "INSERT INTO inventory_tab_map VALUES('BAG',1,'ACCOUNT')",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,"
            + "slot_key INTEGER,slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER,"
            + "item_id TEXT,item_row_id INTEGER,grade TEXT,durability INTEGER,stack_count INTEGER,"
            + "equipped INTEGER,tab INTEGER,option_choice TEXT,enhance_level INTEGER DEFAULT 0)",
        "CREATE TABLE equipment_instance_status(instance_id INTEGER,kind TEXT,status_key TEXT,"
            + "value REAL,source TEXT,PRIMARY KEY(instance_id,kind,status_key))",
        "CREATE TABLE character_quest(character_id INTEGER,quest_id TEXT,state TEXT)",
        "CREATE TABLE quest_rule_definition(quest_id TEXT,category TEXT,level INTEGER,definition_xml TEXT)",
        "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Level INTEGER,"
            + "ItemDropRule_Id TEXT,ItemDropRule_EquipableItemLevelRange TEXT)",
        "INSERT INTO StageInfo VALUES(1,'St60',60,'R60','(60,60)')",
        "CREATE TABLE Npc(row_id INTEGER PRIMARY KEY,Id TEXT,RaceId TEXT,Ignorable TEXT,"
            + "AiScript TEXT,HpGaugeLine TEXT)",
        "INSERT INTO Npc VALUES(1,'Boss60','Demon','false','AI_Boss','5')",
        "CREATE TABLE monster_loot_rank(rank TEXT PRIMARY KEY,wire_rank INTEGER)",
        "INSERT INTO monster_loot_rank VALUES('BOSS',4)",
        "CREATE TABLE monster_loot_gold(key TEXT PRIMARY KEY,value REAL)",
        "INSERT INTO monster_loot_gold VALUES('Basis',10),('Increment',5),('WARRIOR',1),('BossRate',2)",
        "CREATE TABLE monster_loot_npc_definition(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "CREATE TABLE monster_loot_npc(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "INSERT INTO monster_loot_npc_definition VALUES('Boss60','" + npcXml + "')",
        "INSERT INTO monster_loot_npc VALUES('Boss60','" + npcXml + "')",
        "CREATE TABLE monster_loot_death(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,"
            + "sector_id TEXT NOT NULL,npc_serial INTEGER NOT NULL,npc_id TEXT NOT NULL,"
            + "PRIMARY KEY(character_id,run_id,sector_id,npc_serial))",
        "CREATE TABLE monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,run_id TEXT NOT NULL,sector_id TEXT NOT NULL,"
            + "npc_serial INTEGER NOT NULL,ordinal INTEGER NOT NULL,run_serial INTEGER,"
            + "item_id TEXT NOT NULL,quantity INTEGER NOT NULL,gold INTEGER NOT NULL,"
            + "grade TEXT NOT NULL,status_xml TEXT NOT NULL,x REAL NOT NULL,y REAL NOT NULL,"
            + "z REAL NOT NULL,npc_rank INTEGER NOT NULL,enhance_level INTEGER NOT NULL DEFAULT 0,"
            + "state TEXT NOT NULL DEFAULT 'GROUND',inventory_id INTEGER,"
            + "UNIQUE(character_id,run_id,sector_id,npc_serial,ordinal),"
            + "UNIQUE(character_id,run_id,run_serial))",
        "CREATE TABLE monster_ground_status(loot_id INTEGER NOT NULL REFERENCES"
            + " monster_ground_loot(id) ON DELETE CASCADE,status_key TEXT NOT NULL,"
            + "value REAL NOT NULL,source TEXT NOT NULL DEFAULT 'monster-loot',"
            + "PRIMARY KEY(loot_id,status_key))");
  }

  private static void exec(Database db, String... statements) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      for (String sql : statements) {
        stmt.execute(sql);
      }
    }
  }

  private static String scalarText(Database db, String sql) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement(); var rows = stmt.executeQuery(sql)) {
      check(rows.next(), "missing text row for: " + sql);
      return rows.getString(1);
    }
  }

  private static String scalarTextOrEmpty(Database db, String sql) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement(); var rows = stmt.executeQuery(sql)) {
      return rows.next() && rows.getString(1) != null ? rows.getString(1) : "";
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
        }
      });
    }
  }
}
