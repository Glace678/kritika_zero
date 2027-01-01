/* 【模块职责】用正常结算抽牌入口重复抽样，核对原有物品数、金币、装备派生属性和随机调用顺序。
 * 【上下游】隔离 SQLite 目录与固定随机种子输入，分别输出每张卡及下一个随机数用于跨版本对照。
 * 【线程模型】每次进程独占临时库；不使用真实人物、账号或服务器，不改变任何结算配置。
 * 【修改指南】负数校验要同时覆盖原本拒收的二元范围；不要为通过测试改报酬数值。 */
package org.jfzr.data.dao;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import org.jfzr.balance.SoloLootPolicy;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;
import org.jfzr.data.Database;

public final class StageSettlementCardDrawRegression {
  private StageSettlementCardDrawRegression() {}

  private static QuestRulesDao.Value node(String name, String raw, QuestRulesDao.Value... children) {
    return new QuestRulesDao.Value(name, "", raw, List.of(children));
  }

  private static QuestRulesDao.Value field(String name, String raw) {
    return node(name, raw);
  }

  private static QuestRulesDao.Value weighted(String field, String value) {
    return node("item", "", field(field, value), field("Probability", "1"));
  }

  private static QuestRulesDao.Value table(String branch, int variant) {
    var gold = node("Gold", "", field("Probability", branch.equals("gold") ? "1" : "0"),
        field("AmountRange", variant % 2 == 0 ? "" : "(40,43)"));
    var equipment = node("Equipable", "", field("Probability", branch.equals("equip") ? "1" : "0"),
        node("EquipPartProbabilities", "", weighted("EquipPart", "Hand")),
        node("GradeProbability", "", weighted("ItemGrade", "Rare")),
        node("CreateTypeProbabilities", "", field("UniqueType", variant % 2 == 0 ? "0" : "1"),
            field("RandomType", variant % 2 == 0 ? "1" : "0")));
    var stageIds = node("StageIds", variant == 4 ? "Other|Else" : "Alpha|Beta", field("item", "Alpha"));
    var limits = node("DropCondition", "", stageIds,
        field("StageLevelRange", variant == 5 ? "(35,40)" : "(1,20)"));
    var specific = node("item", "", field("Probability", branch.equals("specific") ? "1" : "0"), limits,
        field(variant % 2 == 0 ? "Id" : "ItemId", "MissionStone"),
        field("DropCount", variant == 3 ? "(0,0)" : "(2,4)"));
    return node("Reward", "", node("RandomDropInfo", "", field("DropCount", "1"),
        field("DropNothingProbability", branch.equals("nothing") ? "1" : "0"),
        gold, equipment, node("DropInfos", "", specific)));
  }

  private static void schema(Connection db) throws Exception {
    var sql = List.of(
        "CREATE TABLE StageRewardGoldElement(row_id INTEGER, StageLevel INTEGER, ClearRank TEXT, GoldRange TEXT)",
        "INSERT INTO StageRewardGoldElement VALUES(1,10,'A','(65,68)')",
        "CREATE TABLE ItemGrade(row_id INTEGER,src_file TEXT,Id TEXT,BonusItemLevel INT)",
        "INSERT INTO ItemGrade VALUES(1,'Item/ItemGrade.xml','Rare',2)",
        "CREATE TABLE stage_settlement_template_status(item_id TEXT,status_key TEXT,weight REAL)",
        "CREATE TABLE equipment_level_status(status_key TEXT,level INT,factor REAL)",
        "INSERT INTO equipment_level_status VALUES('attack',12,3.5)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Grade TEXT,ItemLevel INT,src_file TEXT,"
            + "EquipInfo_EquipPart TEXT,NoDropFromStageClear TEXT,EquipInfo_IsTemplateItem TEXT,"
            + "EquipInfo_EquipCategory TEXT,EquipInfo_Identified TEXT)",
        "INSERT INTO ItemInfo VALUES(1,'MissionStone','Common',10,'','None','','','','')",
        "INSERT INTO ItemInfo VALUES(2,'TemplateA','Rare',10,'Item/Equipment_Random.xml','Hand','','true','','true')",
        "INSERT INTO ItemInfo VALUES(3,'TemplateB','Rare',10,'Item/Equipment_Random.xml','Hand','','true','','true')",
        "INSERT INTO ItemInfo VALUES(4,'UniqueA','Rare',10,'','Hand','','','','')",
        "INSERT INTO ItemInfo VALUES(5,'UniqueB','Rare',10,'','Hand','','','','')",
        "INSERT INTO ItemInfo VALUES(6,'Disabled','Rare',10,'','Hand','true','','','')",
        "INSERT INTO stage_settlement_template_status VALUES('TemplateA','attack',2),('TemplateB','attack',3)");
    try (var statement = db.createStatement()) {
      for (String command : sql) {
        statement.execute(command);
      }
    }
  }

  private static void draw(StageSettlementDao owner, Connection db, String branch, int variant) throws Exception {
    var reward = owner.sample(db, table(branch, variant), "Alpha", 10, "A", "(8,12)", 2, 7);
    if (reward.rewardType() != 2 || reward.inventoryId() != null || reward.itemId().equals("Disabled")) {
      throw new AssertionError("Wrong ordinary reward classification");
    }
    if (branch.equals("specific") && variant < 3) {
      if (!reward.itemId().equals("MissionStone") || reward.count() < 2 || reward.count() > 4) {
        throw new AssertionError("Specific item or quantity changed");
      }
    }
    if (branch.equals("gold") && (reward.gold() < 40 || reward.gold() > 68)) {
      throw new AssertionError("Gold is outside both declared source intervals");
    }
    if (branch.equals("equip") && (reward.itemId().startsWith("Template") != (variant % 2 == 0)
        || reward.statuses().containsKey("attack") != (variant % 2 == 0))) {
      throw new AssertionError("Template grade factors or unique equipment filter changed");
    }
    System.out.println("CARD " + branch + "/" + variant + ":" + reward.kind() + "," + reward.itemId()
        + "," + reward.count() + "," + reward.gold() + "," + reward.itemRowId() + "," + reward.grade()
        + "," + new TreeMap<>(reward.statuses()));
  }

  private static void refuseNegative(String spelling) {
    try {
      StageSettlementRules.range(spelling);
    } catch (IllegalArgumentException refused) {
      return;
    }
    throw new AssertionError("Negative settlement quantity admitted: " + spelling);
  }

  private static void seededCards(Database database, Connection db, int seed) throws Exception {
    var rng = new Random(451729L + seed);
    var owner = new StageSettlementDao(database, rng);
    for (String branch : List.of("nothing", "gold", "specific", "equip")) {
      for (int variant = 0; variant < 6; variant++) {
        draw(owner, db, branch, variant);
      }
    }
    System.out.println("NEXT " + rng.nextLong());
  }

  private static void checkStoredBoard(StageSettlementDao owner, String stage, long character) {
    String runId = "original-draw-" + stage + "-" + character;
    var first = owner.prepare(character, runId, stage, "NORMAL", "SS", 8);
    var replay = owner.prepare(character, runId, stage, "NORMAL", "SS", 8);
    if (!first.equals(replay) || first.cards().size() != 8 || first.vip() != (character == 8)) {
      throw new AssertionError("Ordinary saved cards, membership or replay changed");
    }
    System.out.println("SAVED " + stage + " " + character + " " + first.rewardCount());
  }

  private static void persistedOriginal(Path fixture, boolean solo) throws Exception {
    var policy = new org.jfzr.balance.SoloBalance(solo, 0, 0, 0, 1, 150, 0);
    var rng = new Random(7519364L);
    try (var db = new Database(fixture.toString(), policy)) {
      var owner = new StageSettlementDao(db, rng);
      for (String stage : List.of("Ep01Stage01", "Ep02Stage01")) {
        for (long character : new long[] {7, 8}) {
          checkStoredBoard(owner, stage, character);
        }
      }
      System.out.println("NEXT " + rng.nextLong());
    }
  }

  private static List<Integer> staticClasses(Connection catalog) throws Exception {
    var classes = new ArrayList<Integer>();
    String sql = "SELECT DISTINCT class_type FROM class_equip_category ORDER BY class_type";
    try (var statement = catalog.createStatement(); var rows = statement.executeQuery(sql)) {
      while (rows.next()) {
        classes.add(rows.getInt(1));
      }
    }
    classes.add(Integer.MIN_VALUE);  // Unmapped classes never consume a guaranteed draw.
    return classes;
  }

  private static void digest(MessageDigest hash, String value) {
    hash.update(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    hash.update((byte) 10);
  }

  private static void gearCatalogue(Path file) throws Exception {
    String uri = "jdbc:sqlite:" + file.toRealPath().toUri() + "?mode=ro&immutable=1";
    try (var catalog = DriverManager.getConnection(uri)) {
      var loot = new SoloLootPolicy();
      var rng = new Random(7519364L);
      var hash = MessageDigest.getInstance("SHA-256");
      var classes = staticClasses(catalog);
      int attempts = 0;
      int hits = 0;
      for (int cls : classes) {
        for (int level : List.of(1, 15, 45, 75, 120, 150)) {
          var owner = new SoloLootPolicy.Owner(level, cls);
          hits += sampleGear(catalog, loot, owner, rng, hash);
          attempts += 20;
        }
      }
      if (hits == 0 || hits == attempts || classes.size() < 2) {
        throw new AssertionError("test catalog did not exercise chosen and unavailable gear");
      }
      System.out.printf("static gear selections=%d chosen=%d class-cases=%d next=%d sha256=%s%n",
          attempts, hits, classes.size(), rng.nextLong(), HexFormat.of().formatHex(hash.digest()));
    }
  }

  private static int sampleGear(Connection db, SoloLootPolicy loot, SoloLootPolicy.Owner owner,
      Random rng, MessageDigest hash) throws Exception {
    int chosen = 0;
    for (String grade : List.of("LOW", "HIGH", "RARE", "LEGENDARY", "fixture-missing-grade")) {
      for (int flags = 0; flags < 4; flags++) {
        var ticket = new SoloLootPolicy.Ticket(grade, (flags & 1) != 0, (flags & 2) != 0);
        var gear = loot.pick(db, owner, owner.level(), ticket, rng);
        if (gear == null) {
          digest(hash, "none");
          continue;
        }
        chosen++;
        boolean fits = loot.nativeWearable(db, owner, gear.id());
        digest(hash, gear.row() + ":" + gear.id() + ":" + gear.level() + ":" + gear.grade()
            + ":" + gear.wearable() + ":" + fits + ":" + new TreeMap<>(gear.stats()));
      }
    }
    return chosen;
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 2 && args[0].equals("--static-gear")) {
      gearCatalogue(Path.of(args[1]));
      return;
    }
    if (args.length == 3 && args[0].equals("--original-store")) {
      persistedOriginal(Path.of(args[1]), Boolean.parseBoolean(args[2]));
      return;
    }
    if (args.length == 1 && args[0].equals("--negative-range")) {
      refuseNegative("(-3,-3)");
      refuseNegative("-3");
      System.out.println("PASS rejected both negative reward quantities");
      return;
    }
    try (var database = new Database(Path.of(args[0]).toString()); var db = database.open()) {
      schema(db);
      for (int seed = 0; seed < 16; seed++) {
        seededCards(database, db, seed);
      }
    }
  }
}
