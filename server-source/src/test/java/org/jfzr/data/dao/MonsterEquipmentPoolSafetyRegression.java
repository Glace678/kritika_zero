// 【模块职责】验证装备候选池过滤、模板等级因子 SDB 回退与单条掉落异常隔离，确保不触发整单回滚与白板紫装。
// 【上游入口与下游输出】独立运行于隔离临时 SQLite 数据库，调用 MonsterLootDao.death 验证落库与属性。
// 【线程模型与不变量】每组用例使用独立临时库；异常装备/规则条目仅跳过，同事务必掉与金币完整保留。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅使用合成 SDB 结构与数据，不依赖真实存档或外部静态库。
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.protocol.NpcClassifier;

public final class MonsterEquipmentPoolSafetyRegression {
  private MonsterEquipmentPoolSafetyRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("monster_equip_pool_safety_");
    try {
      verifyEmptyPoolPreservesBossSureDropsAndGold(tempDir.resolve("case1_empty_pool.db"));
      verifyTemplateFilterRejectsBlankAndInvalidEquipment(tempDir.resolve("case2_template_filter.db"));
      verifyAttackPowerAndLevelOverflowFallback(tempDir.resolve("case3_factor_fallback.db"));
      verifyBracketedNumbersZeroWeightsMissingItems(tempDir.resolve("case4_rule_safety.db"));
      System.out.println("PASS: MonsterEquipmentPoolSafetyRegression all 4 cases passed");
    } finally {
      NpcClassifier.bindDatabase(null);
      deleteRecursively(tempDir);
    }
  }

  private static void verifyEmptyPoolPreservesBossSureDropsAndGold(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      String ruleXml = "<item>"
          + "<RandomDropInfo><DropCount value=\"0\"/><DropNothingProbability value=\"100\"/></RandomDropInfo>"
          + "<SurelyDropInfo>"
          + "<Gold><DropCount value=\"(1,1)\"/><AmountRange value=\"(250,250)\"/></Gold>"
          + "<Equipable><DropCount value=\"(1,1)\"/>"
          + "<EquipPartProbabilities><item><EquipPart value=\"RING\"/><Probability value=\"100\"/></item></EquipPartProbabilities>"
          + "<GradeProbability><item><ItemGrade value=\"LEGENDARY\"/><Probability value=\"100\"/></item></GradeProbability>"
          + "<CreateTypeProbabilities><RandomType value=\"100\"/><UniqueType value=\"0\"/></CreateTypeProbabilities>"
          + "<LevelRange value=\"(90,99)\"/>"
          + "</Equipable>"
          + "<Specific><DropCount value=\"(1,1)\"/><DropInfos>"
          + "<item><Id value=\"BossExclusiveToken\"/><Probability value=\"100\"/><DropCount value=\"(1,1)\"/></item>"
          + "</DropInfos></Specific>"
          + "</SurelyDropInfo>"
          + "</item>";
      exec(db,
          "INSERT INTO ItemInfo(row_id,Id,src_file,Grade,InventoryTab,EquipInfo_EquipPart,"
              + "ItemLevel,NoDropFromNpc,EquipInfo_IsTemplateItem,StatusCondition_key)"
              + " VALUES(1,'BossExclusiveToken','Item/Etc.xml','RARE','ETC_TAB','',10,'false','false','')",
          "INSERT INTO monster_loot_rule VALUES('R_BOSS','NORMAL','BOSS','" + ruleXml + "')");

      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(101));
      List<MonsterLootDao.Ground> drops =
          dao.death(11L, "run-boss-1", "StBoss", "NORMAL", "sec1", 501, "BossNpc", 1f, 2f, 3f);

      check(scalar(db, "SELECT count(*) FROM monster_loot_death WHERE character_id=11 AND run_id='run-boss-1'") == 1,
          "空装备池不应回滚 monster_loot_death");
      boolean hasToken = drops.stream().anyMatch(d -> "BossExclusiveToken".equals(d.item().id()));
      boolean hasGold = drops.stream().anyMatch(d -> "Gold".equals(d.item().id()) && d.item().gold() == 250L);
      check(hasToken, "BossExclusiveToken 必掉必须保留");
      check(hasGold, "Boss 必掉金币必须保留");
      check(drops.size() == 2, "空装备池跳过后应仅剩必掉与金币，实际=" + drops.size());
      System.out.println("  [OK] Case 1: 空装备池单条跳过，Boss 必掉与金币完整落库");
    }
  }

  private static void verifyTemplateFilterRejectsBlankAndInvalidEquipment(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      String ruleXml = "<item>"
          + "<RandomDropInfo><DropCount value=\"0\"/><DropNothingProbability value=\"100\"/></RandomDropInfo>"
          + "<SurelyDropInfo>"
          + "<Equipable><DropCount value=\"(1,1)\"/>"
          + "<EquipPartProbabilities><item><EquipPart value=\"WEAPON\"/><Probability value=\"100\"/></item></EquipPartProbabilities>"
          + "<GradeProbability><item><ItemGrade value=\"EPIC\"/><Probability value=\"100\"/></item></GradeProbability>"
          + "<CreateTypeProbabilities><RandomType value=\"100\"/><UniqueType value=\"0\"/></CreateTypeProbabilities>"
          + "<LevelRange value=\"(50,55)\"/>"
          + "</Equipable>"
          + "</SurelyDropInfo>"
          + "</item>";
      String staticRuleXml = "<item>"
          + "<RandomDropInfo><DropCount value=\"0\"/><DropNothingProbability value=\"100\"/></RandomDropInfo>"
          + "<SurelyDropInfo>"
          + "<Equipable><DropCount value=\"(1,1)\"/>"
          + "<EquipPartProbabilities><item><EquipPart value=\"WEAPON\"/><Probability value=\"100\"/></item></EquipPartProbabilities>"
          + "<GradeProbability><item><ItemGrade value=\"RARE\"/><Probability value=\"100\"/></item></GradeProbability>"
          + "<CreateTypeProbabilities><RandomType value=\"0\"/><UniqueType value=\"100\"/></CreateTypeProbabilities>"
          + "<LevelRange value=\"(50,55)\"/>"
          + "</Equipable>"
          + "</SurelyDropInfo>"
          + "</item>";
      exec(db,
          "INSERT INTO ItemInfo(row_id,Id,src_file,Grade,InventoryTab,EquipInfo_EquipPart,"
              + "ItemLevel,NoDropFromNpc,EquipInfo_IsTemplateItem,StatusCondition_key) VALUES"
              + "(10,'BlankPurpleTemplate','Item/Equipment_Random.xml','EPIC','EQUIPMENT_TAB','WEAPON',50,'false','true',''),"
              + "(11,'CondPurpleTemplate','Item/Equipment_Random.xml','EPIC','EQUIPMENT_TAB','WEAPON',50,'false','true','COND_RESTRICTED'),"
              + "(12,'ValidPurpleTemplate','Item/Equipment_Random.xml','EPIC','EQUIPMENT_TAB','WEAPON',50,'false','true',''),"
              + "(13,'NonEquipTabWeapon','Item/Equipment_Unique.xml','RARE','CONSUME_TAB','WEAPON',50,'false','false',''),"
              + "(14,'ValidStaticWeapon','Item/Equipment_Unique.xml','RARE','EQUIPMENT_TAB','WEAPON',50,'false','false','')",
          "INSERT INTO stage_settlement_template_status VALUES"
              + "('CondPurpleTemplate','AttackPower',1.2),"
              + "('ValidPurpleTemplate','AttackPower',1.5),"
              + "('ValidPurpleTemplate','MaxHp',2.0)",
          "INSERT INTO equipment_level_status VALUES"
              + "(55,'AttackPower',100.0),"
              + "(55,'MaxHp',50.0)",
          "INSERT INTO monster_loot_rule VALUES('R_BOSS','NORMAL','BOSS','" + ruleXml + "')",
          "INSERT INTO monster_loot_rule VALUES('R_BOSS','HARD','BOSS','" + staticRuleXml + "')");

      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(202));
      for (int i = 0; i < 50; i++) {
        List<MonsterLootDao.Ground> drops =
            dao.death(11L, "run-tpl-" + i, "StBoss", "NORMAL", "sec1", 600 + i, "BossNpc", 0f, 0f, 0f);
        check(drops.size() == 1, "第 " + i + " 次应产出 1 件合法模板装");
        var item = drops.get(0).item();
        check("ValidPurpleTemplate".equals(item.id()),
            "不得选出无状态行或带 StatusCondition_key 的模板，实际=" + item.id());
        check(!item.status().isEmpty(), "随机模板装 status 不得为空");
        check(Math.abs(item.status().get("AttackPower") - 150.0) < 1e-6, "AttackPower 计算错误");
      }

      List<MonsterLootDao.Ground> staticDrops =
          dao.death(11L, "run-static", "StBoss", "HARD", "sec1", 700, "BossNpc", 0f, 0f, 0f);
      check(staticDrops.size() == 1 && "ValidStaticWeapon".equals(staticDrops.get(0).item().id()),
          "静态装备池必须过滤非 EQUIPMENT_TAB 项，实际=" + staticDrops);
      System.out.println("  [OK] Case 2: 50 次抽取 0 白板模板装，且过滤 StatusCondition_key 与非 EQUIPMENT_TAB");
    }
  }

  private static void verifyAttackPowerAndLevelOverflowFallback(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      String ruleXml = "<item>"
          + "<RandomDropInfo><DropCount value=\"0\"/><DropNothingProbability value=\"100\"/></RandomDropInfo>"
          + "<SurelyDropInfo>"
          + "<Gold><DropCount value=\"(1,1)\"/><AmountRange value=\"(120,120)\"/></Gold>"
          + "<Equipable><DropCount value=\"(1,1)\"/>"
          + "<EquipPartProbabilities><item><EquipPart value=\"WEAPON\"/><Probability value=\"100\"/></item></EquipPartProbabilities>"
          + "<GradeProbability><item><ItemGrade value=\"LEGENDARY\"/><Probability value=\"100\"/></item></GradeProbability>"
          + "<CreateTypeProbabilities><RandomType value=\"100\"/><UniqueType value=\"0\"/></CreateTypeProbabilities>"
          + "<LevelRange value=\"(60,70)\"/>"
          + "</Equipable>"
          + "</SurelyDropInfo>"
          + "</item>";
      exec(db,
          "INSERT INTO ItemInfo(row_id,Id,src_file,Grade,InventoryTab,EquipInfo_EquipPart,"
              + "ItemLevel,NoDropFromNpc,EquipInfo_IsTemplateItem,StatusCondition_key) VALUES"
              + "(20,'HighTierWeapon','Item/Equipment_Random.xml','LEGENDARY','EQUIPMENT_TAB','WEAPON',70,'false','true','')",
          "INSERT INTO stage_settlement_template_status VALUES"
              + "('HighTierWeapon','AttackPower',2.0),"
              + "('HighTierWeapon','Defence',1.5)",
          // equipment_level_status 不含 AttackPower，且最大等级仅 70（低于 effectiveLevel=70+10=80）
          "INSERT INTO equipment_level_status VALUES(70,'Defence',40.0)",
          // item_status_by_level 最大等级 75（低于 effectiveLevel=80），应回退到 level=75
          "INSERT INTO item_status_by_level VALUES(70,300.0),(75,350.0)",
          "INSERT INTO monster_loot_rule VALUES('R_BOSS','NORMAL','BOSS','" + ruleXml + "')");

      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(303));
      List<MonsterLootDao.Ground> drops =
          dao.death(11L, "run-fallback", "StBoss", "NORMAL", "sec1", 801, "BossNpc", 0f, 0f, 0f);

      var weapon = drops.stream()
          .filter(d -> "HighTierWeapon".equals(d.item().id()))
          .findFirst()
          .orElseThrow(() -> new AssertionError("高品级越界模板装应正常回退计算并掉落"));
      check(Math.abs(weapon.item().status().get("AttackPower") - 700.0) < 1e-6,
          "AttackPower 应回退 item_status_by_level 最高有效等级 75 (2.0 * 350.0 = 700.0)，实际="
              + weapon.item().status().get("AttackPower"));
      check(Math.abs(weapon.item().status().get("Defence") - 60.0) < 1e-6,
          "Defence 应回退 equipment_level_status 最高有效等级 70 (1.5 * 40.0 = 60.0)，实际="
              + weapon.item().status().get("Defence"));

      // 再测试完全无因子时单条跳过，同事务金币仍保留
      exec(db, "DELETE FROM equipment_level_status");
      List<MonsterLootDao.Ground> skippedDrops =
          dao.death(11L, "run-missing-factor", "StBoss", "NORMAL", "sec1", 802, "BossNpc", 0f, 0f, 0f);
      check(skippedDrops.size() == 1 && "Gold".equals(skippedDrops.get(0).item().id()),
          "彻底缺失因子时应仅跳过该装备并保留同事务金币，实际=" + skippedDrops);
      System.out.println("  [OK] Case 3: AttackPower 与高品级越界正确回退 SDB 因子，彻底缺失时不回滚整单");
    }
  }

  private static void verifyBracketedNumbersZeroWeightsMissingItems(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      String ruleXml = "<item>"
          + "<RandomDropInfo>"
          + "<DropCount value=\"(2.00)\"/>"
          + "<DropNothingProbability value=\"(0.00)\"/>"
          + "<Gold><Probability value=\"(0.00)\"/><DropCount value=\"(1,1)\"/></Gold>"
          + "<Equipable><Probability value=\"(0.00)\"/></Equipable>"
          + "<DropInfos>"
          + "<item><Id value=\"NonExistentItem999\"/><Probability value=\"(0.00)\"/></item>"
          + "</DropInfos>"
          + "</RandomDropInfo>"
          + "<SurelyDropInfo>"
          + "<Gold><DropCount value=\"(1,1)\"/><AmountRange value=\"(180,180)\"/></Gold>"
          + "<Specific><DropCount value=\"(1,1)\"/><DropInfos>"
          + "<item><ItemId value=\"NonExistentItem999\"/><Probability value=\"(100.00)\"/><DropCount value=\"(1,1)\"/></item>"
          + "</DropInfos></Specific>"
          + "</SurelyDropInfo>"
          + "</item>";
      String missingEnhanceRule = "<item>"
          + "<RandomDropInfo><DropCount value=\"0\"/><DropNothingProbability value=\"100\"/></RandomDropInfo>"
          + "<SurelyDropInfo>"
          + "<Specific><DropCount value=\"(1,1)\"/><DropInfos>"
          + "<item><Id value=\"ValidPotion\"/><Probability value=\"(100.00)\"/><DropCount value=\"(1,1)\"/>"
          + "<RandomEnhanceInfoId value=\"MissingEnhanceTable\"/></item>"
          + "</DropInfos></Specific>"
          + "</SurelyDropInfo>"
          + "</item>";
      exec(db,
          "INSERT INTO ItemInfo(row_id,Id,src_file,Grade,InventoryTab,EquipInfo_EquipPart,"
              + "ItemLevel,NoDropFromNpc,EquipInfo_IsTemplateItem,StatusCondition_key) VALUES"
              + "(30,'ValidPotion','Item/Etc.xml','HIGH','ETC_TAB','',10,'false','false','')",
          "INSERT INTO monster_loot_rule VALUES('R_BOSS','NORMAL','BOSS','" + ruleXml + "')",
          "INSERT INTO monster_loot_rule VALUES('R_BOSS','HARD','BOSS','" + missingEnhanceRule + "')");

      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(404));
      List<MonsterLootDao.Ground> drops =
          dao.death(11L, "run-rules-1", "StBoss", "NORMAL", "sec1", 901, "BossNpc", 0f, 0f, 0f);
      check(scalar(db, "SELECT count(*) FROM monster_loot_death WHERE run_id='run-rules-1'") == 1,
          "括号概率/零权重/缺失物品不得回滚整单");
      check(drops.size() == 1 && "Gold".equals(drops.get(0).item().id()) && drops.get(0).item().gold() == 180L,
          "同事务合法金币必须完整保留，实际=" + drops);

      List<MonsterLootDao.Ground> enhanceDrops =
          dao.death(11L, "run-rules-2", "StBoss", "HARD", "sec1", 902, "BossNpc", 0f, 0f, 0f);
      check(enhanceDrops.size() == 1
              && "ValidPotion".equals(enhanceDrops.get(0).item().id())
              && enhanceDrops.get(0).item().enhanceLevel() == 0,
          "缺失强化表时应保留未强化原物品而非抛异常，实际=" + enhanceDrops);
      System.out.println("  [OK] Case 4: 括号概率、全零权重、缺失物品 ID 与缺失强化表均安全跳过/保底");
    }
  }

  private static void seedBaseSchema(Database db) throws Exception {
    String npcXml = "<item><Rank value=\"BOSS\"/><ClassType value=\"WARRIOR\"/><Level value=\"60\"/>"
        + "<DropItemWhenDie value=\"true\"/><ItemDropInfo><DropByType value=\"BY_RULE\"/></ItemDropInfo></item>";
    exec(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,gold INTEGER)",
        "INSERT INTO game_character VALUES(11, 100)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,Grade TEXT,"
            + "InventoryTab TEXT,EquipInfo_EquipPart TEXT,ItemLevel INTEGER,"
            + "NoDropFromNpc TEXT,EquipInfo_IsTemplateItem TEXT,StatusCondition_key TEXT,"
            + "EquipInfo_Identified TEXT DEFAULT 'true')",
        "CREATE TABLE ItemGrade(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,BonusItemLevel INTEGER)",
        "INSERT INTO ItemGrade VALUES(1,'EPIC','Item/ItemGrade.xml',5),(2,'LEGENDARY','Item/ItemGrade.xml',10)",
        "CREATE TABLE stage_settlement_template_status(item_id TEXT,status_key TEXT,weight REAL)",
        "CREATE TABLE equipment_level_status(level INTEGER,status_key TEXT,factor REAL)",
        "CREATE TABLE item_status_by_level(level INTEGER,attack_power REAL)",
        "CREATE TABLE RandomEnhanceInfo(row_id INTEGER PRIMARY KEY,Id TEXT)",
        "CREATE TABLE EnhanceProbability(row_id INTEGER PRIMARY KEY,_parent_table TEXT,"
            + "_parent_row_id TEXT,_ordinal INTEGER,EnhanceLevel INTEGER,Probability TEXT)",
        "CREATE TABLE character_quest(character_id INTEGER,quest_id TEXT,state TEXT)",
        "CREATE TABLE quest_rule_definition(quest_id TEXT,category TEXT,level INTEGER,definition_xml TEXT)",
        "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Level INTEGER,"
            + "ItemDropRule_Id TEXT,ItemDropRule_EquipableItemLevelRange TEXT)",
        "INSERT INTO StageInfo VALUES(1,'StBoss',60,'R_BOSS','(50,70)')",
        "CREATE TABLE Npc(row_id INTEGER PRIMARY KEY,Id TEXT,RaceId TEXT,Ignorable TEXT,"
            + "AiScript TEXT,HpGaugeLine TEXT)",
        "INSERT INTO Npc VALUES(1,'BossNpc','Demon','false','AI_Boss','5')",
        "CREATE TABLE monster_loot_rank(rank TEXT PRIMARY KEY,wire_rank INTEGER)",
        "INSERT INTO monster_loot_rank VALUES('BOSS',4)",
        "CREATE TABLE monster_loot_gold(key TEXT PRIMARY KEY,value REAL)",
        "INSERT INTO monster_loot_gold VALUES('Basis',10),('Increment',5),('WARRIOR',1),('BossRate',2)",
        "CREATE TABLE monster_loot_rule(rule_id TEXT,difficulty TEXT,rank TEXT,definition_xml TEXT)",
        "CREATE TABLE monster_loot_npc_definition(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "CREATE TABLE monster_loot_npc(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "INSERT INTO monster_loot_npc_definition VALUES('BossNpc','" + npcXml + "')",
        "INSERT INTO monster_loot_npc VALUES('BossNpc','" + npcXml + "')",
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
            + "value REAL NOT NULL,PRIMARY KEY(loot_id,status_key))");
  }

  private static void exec(Database db, String... statements) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      for (String sql : statements) {
        stmt.execute(sql);
      }
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement(); var rows = stmt.executeQuery(sql)) {
      check(rows.next(), "missing scalar row for: " + sql);
      return rows.getLong(1);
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
