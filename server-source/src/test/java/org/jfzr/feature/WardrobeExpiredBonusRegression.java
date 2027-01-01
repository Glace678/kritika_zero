// 【职责】专项回归测试：校验 WardrobeStatusBonuses 对已过期/非法穿戴时装与宠物的 fail-closed 过滤。
// 【输入输出】独立临时 SQLite 库与合成 Worn，验证 breakdown、bonuses 与 Phase3Gear.bonuses 返回值。
// 【不变量】已过期、脏日期或未穿戴实例不提供单件属性且不计入套装件数；永久与未过期实例保留原加成。
// 【修改指南】编译后运行 org.jfzr.feature.WardrobeExpiredBonusRegression，同时保持既有单测兼容。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.Phase3Gear.Worn;

public final class WardrobeExpiredBonusRegression {
  private static int checks;

  private WardrobeExpiredBonusRegression() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("wardrobe-expired-reg-");
    try {
      testExpiredSingleAvatarAndPet(work.resolve("single-and-pet.db"));
      testExpiredSetThresholds(work.resolve("set-thresholds.db"));
      testPermanentUnexpiredAndEdgeCases(work.resolve("edge-cases.db"));
      testSyntheticAndMissingTableCompatibility(work.resolve("compat.db"));
      System.out.println("PASS WardrobeExpiredBonusRegression checks=" + checks);
    } finally {
      deleteTree(work);
    }
  }

  private static void testExpiredSingleAvatarAndPet(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedFullSchema(db);
      sql(db,
          "INSERT INTO ItemInfo VALUES"
              + "(1,'ExpiredAvatarHead','RARE','','','SET_4','Attack','300.0'),"
              + "(2,'ExpiredPet','RARE','PET_01','','','CritRate','50.0')",
          "INSERT INTO character_inventory VALUES"
              + "(101,1,0,-1,101,0,1,'ExpiredAvatarHead',4,1,'RARE',100.0,0,'2020-01-01 00:00:00'),"
              + "(102,1,0,-1,102,0,2,'ExpiredPet',5,1,'RARE',100.0,0,'2020-01-01T00:00:00Z')",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
              + "(1,1,1,101,1),(1,3,0,102,1)");

      var breakdown = WardrobeStatusBonuses.breakdown(db, 1L);
      require(breakdown.itemBonuses().isEmpty(), "expired single avatar and pet yield zero item stats");
      require(breakdown.setBonuses().isEmpty(), "expired single avatar yields zero set stats");
      require(breakdown.totalBonuses().isEmpty(), "expired single avatar and pet yield zero total stats");

      try (var conn = db.open()) {
        var worn = Phase3Gear.worn(db, 1L);
        require(worn.isEmpty(), "Phase3Gear.worn filters expired avatar and pet rows");
        require(Phase3Gear.bonuses(conn, worn).isEmpty(), "Phase3Gear.bonuses returns empty map");
      }
    }
  }

  private static void testExpiredSetThresholds(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedFullSchema(db);
      sql(db,
          "INSERT INTO ItemInfo VALUES"
              + "(1,'AvHead','RARE','','','SET_4','Attack','10'),"
              + "(2,'AvUpper','RARE','','','SET_4','Attack','20'),"
              + "(3,'AvLower','RARE','','','SET_4','Attack','30'),"
              + "(4,'AvShoes','RARE','','','SET_4','Attack','40')",
          "INSERT INTO character_inventory VALUES"
              + "(201,1,0,-1,201,0,1,'AvHead',4,1,'RARE',100.0,0,'2099-12-31 23:59:59'),"
              + "(202,1,0,-1,202,0,2,'AvUpper',4,1,'RARE',100.0,0,''),"
              + "(203,1,0,-1,203,0,3,'AvLower',4,1,'RARE',100.0,0,NULL),"
              + "(204,1,0,-1,204,0,4,'AvShoes',4,1,'RARE',100.0,0,'2020-01-01 00:00:00')",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
              + "(1,1,1,201,1),(1,1,4,202,1),(1,1,7,203,1),(1,1,8,204,1)");

      // 3 active + 1 expired => triggers 2-piece (+100) and 3-piece (+200), NOT 4-piece (+400)
      var threeActive = WardrobeStatusBonuses.breakdown(db, 1L);
      require(Double.compare(threeActive.itemBonuses().get("Attack"), 60.0) == 0,
          "3 active pieces item Attack = 10 + 20 + 30");
      require(Double.compare(threeActive.setBonuses().get("Attack"), 300.0) == 0,
          "3 active pieces set Attack = 100 (2pc) + 200 (3pc), no 4pc");
      require(threeActive.setDetails().size() == 2, "only 2pc and 3pc set tiers triggered");
      require(threeActive.setDetails().get(0).matchedParts().equals(Set.of("HEAD", "LOWER", "UPPER")),
          "expired SHOES excluded from matchedParts");

      // Expire 3rd piece => 2 active => triggers 2-piece (+100) only, NOT 3-piece
      sql(db, "UPDATE character_inventory SET expire_time='2020-06-01 00:00:00' WHERE id=203");
      var twoActive = WardrobeStatusBonuses.breakdown(db, 1L);
      require(Double.compare(twoActive.itemBonuses().get("Attack"), 30.0) == 0,
          "2 active pieces item Attack = 10 + 20");
      require(Double.compare(twoActive.setBonuses().get("Attack"), 100.0) == 0,
          "2 active pieces set Attack = 100 (2pc) only");
      require(twoActive.setDetails().size() == 1, "only 2pc tier triggered");

      // Expire 2nd piece => 1 active => triggers NO set bonus
      sql(db, "UPDATE character_inventory SET expire_time='2020-06-01 00:00:00' WHERE id=202");
      var oneActive = WardrobeStatusBonuses.breakdown(db, 1L);
      require(Double.compare(oneActive.itemBonuses().get("Attack"), 10.0) == 0,
          "1 active piece item Attack = 10");
      require(oneActive.setBonuses().isEmpty() && oneActive.setDetails().isEmpty(),
          "1 active piece triggers zero set bonus");
    }
  }

  private static void testPermanentUnexpiredAndEdgeCases(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedFullSchema(db);
      sql(db,
          "INSERT INTO character_inventory VALUES"
              + "(301,1,0,-1,301,0,1,'PermNull',4,1,'RARE',100.0,0,NULL),"
              + "(302,1,0,-1,302,0,2,'PermEmpty',4,1,'RARE',100.0,0,''),"
              + "(303,1,0,-1,303,0,3,'PermBlank',4,1,'RARE',100.0,0,'  \t '),"
              + "(304,1,0,-1,304,0,4,'FuturePet',5,1,'RARE',100.0,0,'2099-12-31T23:59:59Z'),"
              + "(305,1,0,-1,305,0,5,'CorruptDate',4,1,'RARE',100.0,0,'not-a-date'),"
              + "(306,1,0,-1,306,0,6,'UnequippedRow',4,0,'RARE',100.0,0,'2099-12-31 23:59:59')");

      var wear = List.of(
          new Worn(1, 1, 301L, 1L, "PermNull", "RARE", 100f, 301L, 0, true, "", "SET_4", "Attack", "11"),
          new Worn(1, 4, 302L, 2L, "PermEmpty", "RARE", 100f, 302L, 0, true, "", "SET_4", "Attack", "22"),
          new Worn(1, 7, 303L, 3L, "PermBlank", "RARE", 100f, 303L, 0, true, "", "", "HP", "33"),
          new Worn(3, 0, 304L, 4L, "FuturePet", "RARE", 100f, 304L, 0, true, "PET_01", "", "Crit", "44"),
          new Worn(1, 8, 305L, 5L, "CorruptDate", "RARE", 100f, 305L, 0, true, "", "SET_4", "Attack", "500"),
          new Worn(1, 9, 306L, 6L, "UnequippedRow", "RARE", 100f, 306L, 0, true, "", "SET_4", "Attack", "600"),
          new Worn(1, 10, 9999L, 7L, "MissingRow", "RARE", 100f, 9999L, 0, true, "", "SET_4", "Attack", "700"),
          new Worn(1, 2, 0L, 8L, "SyntheticZero", "RARE", 100f, 0L, 0, true, "", "", "DEF", "5"));

      try (var conn = db.open()) {
        var breakdown = WardrobeStatusBonuses.breakdown(conn, wear);
        require(Double.compare(breakdown.itemBonuses().get("Attack"), 33.0) == 0,
            "NULL and empty expire_time preserved; corrupt, unequipped, missing skipped");
        require(Double.compare(breakdown.itemBonuses().get("HP"), 33.0) == 0,
            "whitespace-only expire_time treated as permanent");
        require(Double.compare(breakdown.itemBonuses().get("Crit"), 44.0) == 0,
            "future unexpired pet preserved");
        require(Double.compare(breakdown.itemBonuses().get("DEF"), 5.0) == 0,
            "synthetic instance <= 0 preserved even when character_inventory exists");
        require(Double.compare(breakdown.setBonuses().get("Attack"), 100.0) == 0,
            "only 2 valid SET_4 pieces trigger 2-piece bonus");
      }
    }
  }

  private static void testSyntheticAndMissingTableCompatibility(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      // DB without character_inventory table at all
      sql(db,
          "CREATE TABLE EquipmentSetInfo(row_id INTEGER PRIMARY KEY,Id TEXT,EquipParts TEXT,src_file TEXT)",
          "CREATE TABLE EquipEffectInfo(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,MinEquipedCount INTEGER)",
          "CREATE TABLE IncreaseStatus(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,Id TEXT,IncreaseType TEXT,Value REAL)");

      var syntheticWear = List.of(
          new Worn(1, 1, 7001L, 1L, "SynthHead", "RARE", 100f, 7001L, 0, true, "", "", "Attack", "15"),
          new Worn(3, 0, 7002L, 2L, "SynthPet", "RARE", 100f, 7002L, 0, true, "PET_01", "", "Crit", "9"));

      try (var conn = db.open()) {
        var breakdown = WardrobeStatusBonuses.breakdown(conn, syntheticWear);
        require(Double.compare(breakdown.totalBonuses().get("Attack"), 15.0) == 0
            && Double.compare(breakdown.totalBonuses().get("Crit"), 9.0) == 0,
            "DB without character_inventory remains compatible with synthetic Worn");
      }

      var nullConnBreakdown = WardrobeStatusBonuses.breakdown((Connection) null, syntheticWear);
      require(Double.compare(nullConnBreakdown.totalBonuses().get("Attack"), 15.0) == 0
          && Double.compare(nullConnBreakdown.totalBonuses().get("Crit"), 9.0) == 0,
          "null connection with non-set synthetic Worn does not throw");
    }
  }

  private static void seedFullSchema(Database db) throws Exception {
    sql(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY)",
        "INSERT INTO game_character VALUES(1)",
        "CREATE TABLE EquipmentSetInfo(row_id INTEGER PRIMARY KEY,Id TEXT,EquipParts TEXT,src_file TEXT)",
        "CREATE TABLE EquipEffectInfo(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,MinEquipedCount INTEGER)",
        "CREATE TABLE IncreaseStatus(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,Id TEXT,IncreaseType TEXT,Value REAL)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Grade TEXT,"
            + "EquipInfo_PetInfoId TEXT,EquipInfo_EquipPart TEXT,EquipInfo_EquipmentSetInfoId TEXT,"
            + "EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,slot_key INTEGER,"
            + "slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER DEFAULT 0,item_row_id INTEGER,"
            + "item_id TEXT,tab INTEGER,equipped INTEGER,grade TEXT DEFAULT 'RARE',durability REAL DEFAULT 100.0,"
            + "enhance_level INTEGER DEFAULT 0,expire_time TEXT)",
        "INSERT INTO EquipmentSetInfo VALUES(1,'SET_4','HEAD|UPPER|LOWER|SHOES','Item/EquipmentSetAvatarInfo_CN.xml')",
        "INSERT INTO EquipEffectInfo VALUES"
            + "(10,'EquipmentSetInfo','1',2),"
            + "(11,'EquipmentSetInfo','1',3),"
            + "(12,'EquipmentSetInfo','1',4)",
        "INSERT INTO IncreaseStatus VALUES"
            + "(100,'EquipEffectInfo','10','Attack','ADD',100.0),"
            + "(101,'EquipEffectInfo','11','Attack','ADD',200.0),"
            + "(102,'EquipEffectInfo','12','Attack','ADD',400.0)");
    try (var conn = db.open()) {
      GearRevisionSchema.schema(conn);
      WearPreferences.schema(conn);
    }
  }

  private static void sql(Database db, String... statements) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      for (String sql : statements) {
        stmt.executeUpdate(sql);
      }
    }
  }

  private static void require(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // best-effort temp cleanup
        }
      });
    }
  }
}
