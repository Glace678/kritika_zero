// 【模块职责】验证 NamedNpc 基类专属掉落继承、环状引用保护以及 SDB CategoryDropInfo 固定金币区间回退。
// 【上游入口与下游输出】独立运行于隔离临时 SQLite 数据库，调用 MonsterLootDao.death 校验生成掉落。
// 【线程模型与不变量】每组用例使用独立临时库；命名变体忠实继承基类掉落，环状引用不死循环，缺列优雅回退。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅使用合成测试数据，不访问真实存档或静态库。
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.protocol.NpcClassifier;

public final class MonsterNamedNpcAndSdbGoldRegression {
  private MonsterNamedNpcAndSdbGoldRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("monster_named_npc_sdb_gold_");
    try {
      verifyNamedNpcInheritsBaseBossLoot(tempDir.resolve("case1_named_npc.db"));
      verifyCyclicNamedNpcTerminatesSafely(tempDir.resolve("case2_cyclic_named_npc.db"));
      verifySdbCategoryFixedGoldRange(tempDir.resolve("case3_sdb_fixed_gold.db"));
      verifyLegacySdbCategoryWithoutAmountRangeFallsBack(tempDir.resolve("case4_sdb_legacy_gold.db"));
      System.out.println("PASS: MonsterNamedNpcAndSdbGoldRegression all checks passed");
    } finally {
      NpcClassifier.bindDatabase(null);
      deleteRecursively(tempDir);
    }
  }

  private static void verifyNamedNpcInheritsBaseBossLoot(Path dbPath) throws Exception {
    String baseDefXml =
        "<item><Rank value=\"BOSS\"/><ClassType value=\"WARRIOR\"/><Level value=\"10\"/>"
            + "<DropItemWhenDie value=\"true\"/></item>";
    String baseLootXml =
        "<item><ItemDropInfo><DropByType value=\"BY_NPC_ITEM_LIST\"/>"
            + "<ItemDropCount value=\"1\"/><DropNothingProbability value=\"0\"/><Items>"
            + "<item><Id value=\"BossRelic\"/><Probability value=\"100\"/></item>"
            + "</Items></ItemDropInfo></item>";
    try (var db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      exec(
          db,
          "INSERT INTO ItemInfo VALUES(1,'BossRelic',10,0,'EPIC','BAG',100)",
          "INSERT INTO Npc VALUES(1,'BaseBoss','Demon','false','AI_Boss','5')",
          "INSERT INTO Npc VALUES(2,'NamedVariantBoss','Demon','false','AI_Boss','5')",
          "CREATE TABLE NamedNpc(row_id INTEGER PRIMARY KEY,Id TEXT,BaseNpcId TEXT,Rank TEXT,Ignorable TEXT)",
          "INSERT INTO NamedNpc VALUES(1,'NamedVariantBoss','BaseBoss','BOSS','false')",
          "INSERT INTO NamedNpc VALUES(2,'NamedVariantBossTier2','NamedVariantBoss','BOSS','false')",
          "INSERT INTO monster_loot_npc_definition VALUES('BaseBoss','" + baseDefXml + "')",
          "INSERT INTO monster_loot_npc VALUES('BaseBoss','" + baseLootXml + "')");

      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(17));
      List<MonsterLootDao.Ground> drops1 =
          dao.death(11L, "run-named", "St1", "NORMAL", "sec1", 101, "NamedVariantBoss", 1f, 0f, 1f);
      check(
          drops1.size() == 1 && "BossRelic".equals(drops1.get(0).item().id()),
          "NamedVariantBoss must inherit BaseBoss loot, got " + drops1);

      List<MonsterLootDao.Ground> drops2 =
          dao.death(
              11L, "run-named", "St1", "NORMAL", "sec1", 102, "NamedVariantBossTier2", 2f, 0f, 2f);
      check(
          drops2.size() == 1 && "BossRelic".equals(drops2.get(0).item().id()),
          "Multi-hop NamedNpc must inherit BaseBoss loot, got " + drops2);
      System.out.println("  [OK] Case 1: NamedNpc inherits base monster_loot_npc (1-hop & 2-hop)");
    }
  }

  private static void verifyCyclicNamedNpcTerminatesSafely(Path dbPath) throws Exception {
    String fallbackDefXml =
        "<item><Rank value=\"BOSS\"/><ClassType value=\"WARRIOR\"/><Level value=\"10\"/>"
            + "<DropItemWhenDie value=\"true\"/><ItemDropInfo><DropByType value=\"BY_NPC_ITEM_LIST\"/>"
            + "<ItemDropCount value=\"1\"/><DropNothingProbability value=\"0\"/><Items>"
            + "<item><Id value=\"FallbackGem\"/><Probability value=\"100\"/></item>"
            + "</Items></ItemDropInfo></item>";
    try (var db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      exec(
          db,
          "INSERT INTO ItemInfo VALUES(1,'FallbackGem',10,0,'HIGH','BAG',100)",
          "INSERT INTO Npc VALUES(1,'CycleA','Demon','false','AI_Boss','3')",
          "CREATE TABLE NamedNpc(row_id INTEGER PRIMARY KEY,Id TEXT,BaseNpcId TEXT,Rank TEXT,Ignorable TEXT)",
          "INSERT INTO NamedNpc VALUES(1,'CycleA','CycleB','BOSS','false')",
          "INSERT INTO NamedNpc VALUES(2,'CycleB','CycleA','BOSS','false')",
          "INSERT INTO monster_loot_npc_definition VALUES('CycleA','" + fallbackDefXml + "')");

      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(19));
      List<MonsterLootDao.Ground> drops =
          dao.death(11L, "run-cycle", "St1", "NORMAL", "sec1", 201, "CycleA", 1f, 0f, 1f);
      check(
          drops.size() == 1 && "FallbackGem".equals(drops.get(0).item().id()),
          "Cyclic NamedNpc must terminate safely and fall back to currentValue, got " + drops);
      System.out.println("  [OK] Case 2: cyclic NamedNpc terminates safely and falls back");
    }
  }

  private static void verifySdbCategoryFixedGoldRange(Path dbPath) throws Exception {
    String mobXml =
        "<item><Rank value=\"NORMAL\"/><ClassType value=\"WARRIOR\"/><Level value=\"10\"/>"
            + "<DropItemWhenDie value=\"true\"/><ItemDropInfo><DropByType value=\"BY_CATEGORY\"/>"
            + "<CategoryDropInfoIds value=\"CatFixedGold\"/></ItemDropInfo></item>";
    try (var db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      exec(
          db,
          "INSERT INTO Npc VALUES(1,'GoldMob','Goblin','false','AI_Normal','1')",
          "INSERT INTO monster_loot_npc_definition VALUES('GoldMob','" + mobXml + "')",
          "INSERT INTO monster_loot_npc VALUES('GoldMob','" + mobXml + "')",
          "CREATE TABLE CategoryDropInfo(row_id INTEGER PRIMARY KEY,Id TEXT,"
              + "RandomEnhanceInfoId TEXT,DropCount TEXT,DropProbability TEXT,"
              + "Gold_DropCount TEXT,Gold_Probability TEXT,Gold_AmountRange TEXT)",
          "INSERT INTO CategoryDropInfo VALUES(1,'CatFixedGold','','1','100','(1,1)','100','(500,500)')");

      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(23));
      List<MonsterLootDao.Ground> drops =
          dao.death(11L, "run-sdb-gold", "St1", "NORMAL", "sec1", 301, "GoldMob", 1f, 0f, 1f);
      check(
          drops.size() == 1
              && "Gold".equals(drops.get(0).item().id())
              && drops.get(0).item().gold() == 500L,
          "Expected exact 500 fixed gold from SDB Gold_AmountRange, got " + drops);
      System.out.println("  [OK] Case 3: SDB CategoryDropInfo Gold_AmountRange=(500,500) drops 500 gold");
    }
  }

  private static void verifyLegacySdbCategoryWithoutAmountRangeFallsBack(Path dbPath)
      throws Exception {
    String mobXml =
        "<item><Rank value=\"NORMAL\"/><ClassType value=\"WARRIOR\"/><Level value=\"10\"/>"
            + "<DropItemWhenDie value=\"true\"/><ItemDropInfo><DropByType value=\"BY_CATEGORY\"/>"
            + "<CategoryDropInfoIds value=\"CatLegacyGold\"/></ItemDropInfo></item>";
    try (var db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      exec(
          db,
          "INSERT INTO Npc VALUES(1,'LegacyMob','Goblin','false','AI_Normal','1')",
          "INSERT INTO monster_loot_npc_definition VALUES('LegacyMob','" + mobXml + "')",
          "INSERT INTO monster_loot_npc VALUES('LegacyMob','" + mobXml + "')",
          "CREATE TABLE CategoryDropInfo(row_id INTEGER PRIMARY KEY,Id TEXT,"
              + "RandomEnhanceInfoId TEXT,DropCount TEXT,DropProbability TEXT,"
              + "Gold_DropCount TEXT,Gold_Probability TEXT)",
          "INSERT INTO CategoryDropInfo VALUES(1,'CatLegacyGold','','1','100','(1,1)','100')");

      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(29));
      List<MonsterLootDao.Ground> drops =
          dao.death(11L, "run-legacy-gold", "St1", "NORMAL", "sec1", 401, "LegacyMob", 1f, 0f, 1f);
      // Dynamic gold formula: (Basis=10 + Increment=5 * (Level=10 - 1)) * WARRIOR=1 = 55
      check(
          drops.size() == 1
              && "Gold".equals(drops.get(0).item().id())
              && drops.get(0).item().gold() == 55L,
          "Expected legacy CategoryDropInfo without Gold_AmountRange to fall back to 55 gold, got "
              + drops);
      System.out.println(
          "  [OK] Case 4: legacy CategoryDropInfo without Gold_AmountRange falls back to dynamic 55 gold");
    }
  }

  private static void seedBaseSchema(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,gold INTEGER)",
        "INSERT INTO game_character VALUES(11, 100)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,MaxStackCount INTEGER,"
            + "MaxPossessionLimit INTEGER,Grade TEXT,InventoryTab TEXT,EquipInfo_MaxDurability INTEGER)",
        "CREATE TABLE character_quest(character_id INTEGER,quest_id TEXT,state TEXT)",
        "CREATE TABLE quest_rule_definition(quest_id TEXT,category TEXT,level INTEGER,definition_xml TEXT)",
        "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Level INTEGER,"
            + "ItemDropRule_Id TEXT,ItemDropRule_EquipableItemLevelRange TEXT)",
        "INSERT INTO StageInfo VALUES(1,'St1',10,'R1','(1,10)')",
        "CREATE TABLE Npc(row_id INTEGER PRIMARY KEY,Id TEXT,RaceId TEXT,Ignorable TEXT,"
            + "AiScript TEXT,HpGaugeLine TEXT)",
        "CREATE TABLE monster_loot_rank(rank TEXT PRIMARY KEY,wire_rank INTEGER)",
        "INSERT INTO monster_loot_rank VALUES('NORMAL',0),('BOSS',4)",
        "CREATE TABLE monster_loot_gold(key TEXT PRIMARY KEY,value REAL)",
        "INSERT INTO monster_loot_gold VALUES('Basis',10),('Increment',5),('WARRIOR',1),('BossRate',2)",
        "CREATE TABLE monster_loot_rule(rule_id TEXT,difficulty TEXT,rank TEXT,definition_xml TEXT)",
        "CREATE TABLE monster_loot_npc_definition(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "CREATE TABLE monster_loot_npc(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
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
      walk.sorted((a, b) -> b.compareTo(a))
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                }
              });
    }
  }
}
