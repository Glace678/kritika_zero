// 【模块职责】验证抽签前预过滤 DropCondition、StageIds 去空格匹配及全不匹配空池安全边界。
// 【上游入口与下游输出】独立运行于隔离临时 SQLite 数据库，通过 MonsterLootDao.death 覆盖规则必掉、规则随机与分类掉落。
// 【线程模型与不变量】每组用例使用独立临时库与固定随机种子；不修改原版权重语义且空池不抛出异常回滚事务。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅使用合成测试数据，不访问真实存档或静态库。
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.protocol.NpcClassifier;

public final class MonsterDropConditionRegression {
  private static final int KILL_TRIALS = 100;

  private MonsterDropConditionRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("monster_drop_condition_");
    try {
      verifySharedSureDropPoolNoDilution(tempDir.resolve("case1_sure_pool.db"));
      verifySharedRandomDropPoolNoDilution(tempDir.resolve("case2_random_pool.db"));
      verifyTrimmedStageIdsAcrossAllPaths(tempDir.resolve("case3_trimmed_stages.db"));
      verifyAllUnmatchedEmptyPoolKeepsGold(tempDir.resolve("case4_empty_pool.db"));
      System.out.println("PASS: MonsterDropConditionRegression all checks passed");
    } finally {
      NpcClassifier.bindDatabase(null);
      deleteRecursively(tempDir);
    }
  }

  private static void verifySharedSureDropPoolNoDilution(Path dbPath) throws Exception {
    String ruleXml =
        "<item>"
            + "<RandomDropInfo><DropCount value=\"0\"/><DropNothingProbability value=\"100\"/>"
            + "<Gold><Probability value=\"0\"/></Gold><Equipable><Probability value=\"0\"/></Equipable>"
            + "<DropInfos/></RandomDropInfo>"
            + "<SurelyDropInfo><Gold><DropCount value=\"(0,0)\"/></Gold>"
            + "<Equipable><DropCount value=\"(0,0)\"/></Equipable>"
            + "<Specific><DropCount value=\"(1,1)\"/><DropInfos>"
            + dropItemXml("ItemTarget", 100, "StTarget", "(10,20)")
            + dropItemXml("ItemOther1", 100, "StOther1", "(10,20)")
            + dropItemXml("ItemOther2", 100, "StOther2", "(10,20)")
            + dropItemXml("ItemOther3", 100, "StOther3", "(10,20)")
            + dropItemXml("ItemOther4", 100, "StOther4", "(10,20)")
            + "</DropInfos></Specific></SurelyDropInfo></item>";
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseSchema(db, "StTarget", 15, ruleXml, "");
      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(202601L));
      int targetHits = 0;
      for (int i = 1; i <= KILL_TRIALS; i++) {
        List<MonsterLootDao.Ground> drops =
            dao.death(11L, "run-sure", "StTarget", "NORMAL", "sec1", i, "Boss1", 1f, 2f, 3f);
        check(drops.size() == 1, "第 " + i + " 次必掉应恰有 1 件，实际 " + drops.size());
        String itemId = drops.get(0).item().id();
        check("ItemTarget".equals(itemId), "出现非目标关卡物品: " + itemId);
        targetHits++;
      }
      check(targetHits == KILL_TRIALS, "5 关卡共池必掉命中不足: " + targetHits + "/" + KILL_TRIALS);
      System.out.println("  [OK] Case 1: 5-stage shared SurelyDropInfo hit 100/100 without dilution");
    }
  }

  private static void verifySharedRandomDropPoolNoDilution(Path dbPath) throws Exception {
    String ruleXml =
        "<item>"
            + "<RandomDropInfo><DropCount value=\"1\"/><DropNothingProbability value=\"0\"/>"
            + "<Gold><Probability value=\"0\"/></Gold><Equipable><Probability value=\"0\"/></Equipable>"
            + "<DropInfos>"
            + dropItemXml("ItemTarget", 10, "StTarget", "(10,20)")
            + dropItemXml("ItemOther1", 900, "StOther1", "(10,20)")
            + dropItemXml("ItemOther2", 900, "StTarget", "(50,60)")
            + "</DropInfos></RandomDropInfo>"
            + "<SurelyDropInfo><Gold><DropCount value=\"(0,0)\"/></Gold>"
            + "<Equipable><DropCount value=\"(0,0)\"/></Equipable>"
            + "<Specific><DropCount value=\"(0,0)\"/><DropInfos/></Specific></SurelyDropInfo>"
            + "</item>";
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseSchema(db, "StTarget", 15, ruleXml, "");
      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(202602L));
      int targetHits = 0;
      for (int i = 1; i <= KILL_TRIALS; i++) {
        List<MonsterLootDao.Ground> drops =
            dao.death(11L, "run-rand", "StTarget", "NORMAL", "sec1", i, "Boss1", 1f, 2f, 3f);
        check(drops.size() == 1, "第 " + i + " 次随机掉落被无关条目稀释，数量=" + drops.size());
        String itemId = drops.get(0).item().id();
        check("ItemTarget".equals(itemId), "随机池出现无关关卡或等级段物品: " + itemId);
        targetHits++;
      }
      check(targetHits == KILL_TRIALS, "多关卡随机共池命中不足: " + targetHits + "/" + KILL_TRIALS);
      System.out.println("  [OK] Case 2: shared RandomDropInfo filters unmatched stage/level before roll");
    }
  }

  private static void verifyTrimmedStageIdsAcrossAllPaths(Path dbPath) throws Exception {
    String ruleXml =
        "<item>"
            + "<RandomDropInfo><DropCount value=\"1\"/><DropNothingProbability value=\"0\"/>"
            + "<Gold><Probability value=\"0\"/></Gold><Equipable><Probability value=\"0\"/></Equipable>"
            + "<DropInfos>"
            + dropItemChildStagesXml("ItemRandTrim", 100, " StOther1 ", " StTarget ")
            + dropItemXml("ItemOther1", 500, "StOther1, StOther2", "(10,20)")
            + "</DropInfos></RandomDropInfo>"
            + "<SurelyDropInfo><Gold><DropCount value=\"(0,0)\"/></Gold>"
            + "<Equipable><DropCount value=\"(0,0)\"/></Equipable>"
            + "<Specific><DropCount value=\"(1,1)\"/><DropInfos>"
            + dropItemXml("ItemSureTrim", 100, "StOther1, StTarget", "(10,20)")
            + dropItemXml("ItemOther2", 500, "StOther2 | StOther3", "(10,20)")
            + "</DropInfos></Specific></SurelyDropInfo>"
            + "<CategoryDropInfoIds value=\"CatTrim\"/>"
            + "</item>";
    String catXml =
        "<item><Id value=\"CatTrim\"/><DropProbability value=\"100\"/><DropCount value=\"1\"/>"
            + "<Gold><Probability value=\"0\"/><DropCount value=\"(0,0)\"/></Gold>"
            + "<DropInfos>"
            + dropItemXml("ItemCatTrim", 100, " StTarget | StOther2 ", "(10,20)")
            + dropItemXml("ItemOther3", 500, "StOther3, StOther4", "(10,20)")
            + "</DropInfos></item>";
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseSchema(db, "StTarget", 15, ruleXml, catXml);
      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(202603L));
      int sureHits = 0;
      int randHits = 0;
      int catHits = 0;
      for (int i = 1; i <= KILL_TRIALS; i++) {
        List<MonsterLootDao.Ground> drops =
            dao.death(11L, "run-trim", "StTarget", "NORMAL", "sec1", i, "Boss1", 1f, 2f, 3f);
        check(drops.size() == 3, "第 " + i + " 次三路径应共掉 3 件，实际 " + drops.size());
        for (MonsterLootDao.Ground g : drops) {
          String id = g.item().id();
          if ("ItemSureTrim".equals(id)) {
            sureHits++;
          } else if ("ItemRandTrim".equals(id)) {
            randHits++;
          } else if ("ItemCatTrim".equals(id)) {
            catHits++;
          } else {
            throw new AssertionError("带空格 StageIds 路径出现非法物品: " + id);
          }
        }
      }
      check(sureHits == KILL_TRIALS && randHits == KILL_TRIALS && catHits == KILL_TRIALS,
          "带空格 StageIds 命中异常 sure=" + sureHits + " rand=" + randHits + " cat=" + catHits);
      System.out.println("  [OK] Case 3: trimmed StageIds matched 100/100 in sure/random/category");
    }
  }

  private static void verifyAllUnmatchedEmptyPoolKeepsGold(Path dbPath) throws Exception {
    String ruleXml =
        "<item>"
            + "<RandomDropInfo><DropCount value=\"2\"/><DropNothingProbability value=\"0\"/>"
            + "<Gold><Probability value=\"0\"/></Gold><Equipable><Probability value=\"0\"/></Equipable>"
            + "<DropInfos>"
            + dropItemXml("ItemOther1", 100, "StOther1", "(10,20)")
            + "</DropInfos></RandomDropInfo>"
            + "<SurelyDropInfo><Gold><DropCount value=\"(1,1)\"/></Gold>"
            + "<Equipable><DropCount value=\"(0,0)\"/></Equipable>"
            + "<Specific><DropCount value=\"(1,1)\"/><DropInfos>"
            + dropItemXml("ItemOther2", 100, "StOther2, StOther3", "(10,20)")
            + "</DropInfos></Specific></SurelyDropInfo>"
            + "<CategoryDropInfoIds value=\"CatEmpty\"/>"
            + "</item>";
    String catXml =
        "<item><Id value=\"CatEmpty\"/><DropProbability value=\"100\"/><DropCount value=\"2\"/>"
            + "<Gold><Probability value=\"0\"/><DropCount value=\"(0,0)\"/></Gold>"
            + "<DropInfos>"
            + dropItemXml("ItemOther3", 100, "StOther4", "(10,20)")
            + "</DropInfos></item>";
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedBaseSchema(db, "StTarget", 15, ruleXml, catXml);
      NpcClassifier.bindDatabase(db);
      var dao = new MonsterLootDao(db, new Random(202604L));
      List<MonsterLootDao.Ground> drops =
          dao.death(11L, "run-empty", "StTarget", "NORMAL", "sec1", 1, "Boss1", 1f, 2f, 3f);
      check(drops.size() == 1, "空池边界下同事务必掉金币应保留 1 堆，实际 " + drops.size());
      check("Gold".equals(drops.get(0).item().id()) && drops.get(0).item().gold() > 0,
          "空池边界下必掉金币落库异常: " + drops.get(0).item());
      check(scalar(db, "SELECT count(*) FROM monster_ground_loot WHERE item_id='Gold'") == 1,
          "必掉金币未正常写入 monster_ground_loot");
      check(scalar(db, "SELECT count(*) FROM monster_loot_death WHERE run_id='run-empty'") == 1,
          "死亡记录未正常提交");
      System.out.println("  [OK] Case 4: all-unmatched empty pool returns safely and persists sure gold");
    }
  }

  private static String dropItemXml(String itemId, int prob, String stageIds, String levelRange) {
    return "<item><Id value=\"" + itemId + "\"/><Probability value=\"" + prob + "\"/>"
        + "<DropCount value=\"(1,1)\"/>"
        + "<DropCondition><StageIds value=\"" + stageIds + "\"/>"
        + "<StageLevelRange value=\"" + levelRange + "\"/></DropCondition></item>";
  }

  private static String dropItemChildStagesXml(String itemId, int prob, String s1, String s2) {
    return "<item><Id value=\"" + itemId + "\"/><Probability value=\"" + prob + "\"/>"
        + "<DropCount value=\"(1,1)\"/>"
        + "<DropCondition><StageIds><item value=\"" + s1 + "\"/><item value=\"" + s2 + "\"/>"
        + "</StageIds><StageLevelRange value=\"(10,20)\"/></DropCondition></item>";
  }

  private static void seedBaseSchema(
      Database db, String stageId, int stageLevel, String ruleXml, String catXml) throws Exception {
    String npcXml =
        "<item><Rank value=\"BOSS\"/><ClassType value=\"WARRIOR\"/><Level value=\"" + stageLevel
            + "\"/><DropItemWhenDie value=\"true\"/><ItemDropInfo>"
            + "<DropByType value=\"BY_RULE\"/></ItemDropInfo></item>";
    exec(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,gold INTEGER)",
        "INSERT INTO game_character VALUES(11, 100)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,MaxStackCount INTEGER,"
            + "MaxPossessionLimit INTEGER,Grade TEXT,InventoryTab TEXT,EquipInfo_MaxDurability INTEGER)",
        "INSERT INTO ItemInfo VALUES"
            + "(1,'ItemTarget',10,0,'HIGH','BAG',100),"
            + "(2,'ItemOther1',10,0,'HIGH','BAG',100),"
            + "(3,'ItemOther2',10,0,'HIGH','BAG',100),"
            + "(4,'ItemOther3',10,0,'HIGH','BAG',100),"
            + "(5,'ItemOther4',10,0,'HIGH','BAG',100),"
            + "(6,'ItemSureTrim',10,0,'HIGH','BAG',100),"
            + "(7,'ItemRandTrim',10,0,'HIGH','BAG',100),"
            + "(8,'ItemCatTrim',10,0,'HIGH','BAG',100)",
        "CREATE TABLE character_quest(character_id INTEGER,quest_id TEXT,state TEXT)",
        "CREATE TABLE quest_rule_definition(quest_id TEXT,category TEXT,level INTEGER,definition_xml TEXT)",
        "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Level INTEGER,"
            + "ItemDropRule_Id TEXT,ItemDropRule_EquipableItemLevelRange TEXT)",
        "INSERT INTO StageInfo VALUES(1,'" + stageId + "'," + stageLevel + ",'R_COND','(10,20)')",
        "CREATE TABLE Npc(row_id INTEGER PRIMARY KEY,Id TEXT,RaceId TEXT,Ignorable TEXT,"
            + "AiScript TEXT,HpGaugeLine TEXT)",
        "INSERT INTO Npc VALUES(1,'Boss1','Goblin','false','AI_Boss','3')",
        "CREATE TABLE monster_loot_rank(rank TEXT PRIMARY KEY,wire_rank INTEGER)",
        "INSERT INTO monster_loot_rank VALUES('BOSS',2)",
        "CREATE TABLE monster_loot_gold(key TEXT PRIMARY KEY,value REAL)",
        "INSERT INTO monster_loot_gold VALUES('Basis',10),('Increment',5),('WARRIOR',1),('BossRate',2)",
        "CREATE TABLE monster_loot_rule(rule_id TEXT,difficulty TEXT,rank TEXT,definition_xml TEXT)",
        "INSERT INTO monster_loot_rule VALUES('R_COND','NORMAL','BOSS','" + ruleXml + "')",
        "CREATE TABLE monster_loot_category(category_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "CREATE TABLE monster_loot_npc_definition(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "CREATE TABLE monster_loot_npc(npc_id TEXT PRIMARY KEY,definition_xml TEXT)",
        "INSERT INTO monster_loot_npc_definition VALUES('Boss1','" + npcXml + "')",
        "INSERT INTO monster_loot_npc VALUES('Boss1','" + npcXml + "')",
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
    if (!catXml.isBlank()) {
      String catId = catXml.contains("CatEmpty") ? "CatEmpty" : "CatTrim";
      exec(db, "INSERT INTO monster_loot_category VALUES('" + catId + "','" + catXml + "')");
    }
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
          // 临时目录清理失败不阻断回归结果判定
        }
      });
    }
  }
}
