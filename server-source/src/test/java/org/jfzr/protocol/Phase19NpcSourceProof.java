// 【职责】验证只有基础 NPC 表、具有名字覆盖、剧情友方这三种实际资料布局。
// 【输入】使用临时内存 SQLite；不读取玩家数据库。
// 【边界】刻意保留错误表结构的异常；不可将真的数据库故障吞成缺怪。
// 【入口】运行 main；空行与缺失表不自动伪造成敌怪。
package org.jfzr.protocol;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.PopStageDao;
import org.jfzr.data.dao.NpcVitalDao;

public final class Phase19NpcSourceProof {
  public static void main(String[] args) throws Exception {
    if (args.length == 3 && args[0].equals("--vital")) {
      explicitVitalLife(Path.of(args[1]), List.of(args[2]));
      return;
    }
    try (var db = DriverManager.getConnection("jdbc:sqlite::memory:"); var sql = db.createStatement()) {
      check(NpcKindSource.fromDatabase(db, "Missing"), null);
      sql.execute("CREATE TABLE Npc(row_id INTEGER,Id TEXT,RaceId TEXT,Ignorable TEXT,AiScript TEXT,HpGaugeLine TEXT)");
      sql.execute("INSERT INTO Npc VALUES(1,'Warrior','Humanoid','0','AI_Melee','1'),(2,'Prop','Rock','0','AI_Object','')");
      check(NpcKindSource.fromDatabase(db, "Warrior"), NpcClassifier.Kind.HOSTILE);
      check(NpcKindSource.fromDatabase(db, "Prop"), NpcClassifier.Kind.NEUTRAL);
      check(NpcKindSource.fromDatabase(db, "Missing"), null);
      sql.execute("CREATE TABLE NamedNpc(Id TEXT,BaseNpcId TEXT,Ignorable TEXT)");
      sql.execute("INSERT INTO NamedNpc VALUES('Guide','Warrior','1')");
      check(NpcKindSource.fromDatabase(db, "Guide"), NpcClassifier.Kind.FRIENDLY);
      sql.execute("ALTER TABLE Npc RENAME COLUMN AiScript TO InvalidShape");
      verifyDamagedSchema(db);
    }
    if (args.length == 1) {
      Path root = Path.of(args[0]);
      snapshot(root);
      stageChoices(root);
      explicitVitalLife(root, List.of("Counter", "Absolute", "Subunit", "Nonfinite", "Normal"));
    }
    System.out.println("NPC classification: base/named/friendly/scene and real SQL errors PASS");
  }

  private static void verifyDamagedSchema(Connection db) throws SQLException {
    try {
      NpcKindSource.fromDatabase(db, "Warrior");
      throw new AssertionError("damaged schema became an empty fallback");
    } catch (SQLException expected) {
      if (!expected.getMessage().contains("AiScript")) {
        throw expected;
      }
    }
  }

  private static Path npcSource(Path root, int value) throws Exception {
    Path directory = Files.createDirectories(root.resolve("Common/Database/NpcList"));
    Path file = directory.resolve("owned.xml");
    String xml = """
        <root><item type="Apple::Sdb::Npc"><Id value="Alpha"/><Hp type="int" value="%d"/></item>
        <item type="Apple::Sdb::Npc"><Id value="Beta"/><Hp type="int" value="%d"/></item></root>
        """.formatted(value, value);
    Files.writeString(file, xml);
    return file;
  }

  private static void snapshot(Path root) throws Exception {
    Path left = root.resolve("left"), right = root.resolve("right");
    npcSource(left, 41);
    npcSource(right, 21);
    var first = new NpcXmlCatalog.SpawnLookup(left.toString());
    var other = new NpcXmlCatalog.SpawnLookup(right.toString());
    if (first.get("Alpha").explicitHp() != 41 || other.get("Alpha").explicitHp() != 21) {
      throw new AssertionError("ordinary isolated lookup");
    }
    npcSource(left, 59);
    if (NpcXmlCatalog.spawnTraits(left.toString(), "Beta").explicitHp() != 59
        || first.get("Beta").explicitHp() != 41 || other.get("Beta").explicitHp() != 21) {
      throw new AssertionError("mixed snapshots across two wave views");
    }
    if (first.get("Missing") != NpcSpawnTraits.DEFAULT || first.get("Alpha").explicitHp() != 41) {
      throw new AssertionError("unexpected fallback or warm result");
    }
    System.out.println("NPC_PINNED_LOOKUP two roots and revised source: 41/21/59, retained 41/21");
  }

  private static void stageChoices(Path root) throws Exception {
    try (var db = new Database(root.resolve("ordinary-stages.sqlite").toString());
        var connection = db.open();
        var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE StageInfo(row_id INTEGER,Id TEXT,RecommandLevel TEXT,StageType TEXT)");
      sql.execute("""
          INSERT INTO StageInfo VALUES (1,'A','(20,40)','STAGE'),(2,'B',NULL,'STAGE'),
            (3,'C','(bogus,50)','STAGE'),(4,'A','(20,40)','STAGE'),(5,'D','(1,99)','PRACTICE'),
            (6,'E','(1,2,3)','STAGE'),(7,' ','(1,99)','STAGE'),(8,'F','empty','STAGE')
          """);
      var choices = new PopStageDao(db);
      var cases = java.util.Map.of(1, List.of("B", "C", "E", "F"), 20, List.of("A", "B", "C", "F"),
          40, List.of("A", "B", "C", "F"), 41, List.of("B", "C", "F"));
      for (var entry : cases.entrySet()) {
        if (!choices.selectableStages(entry.getKey()).equals(entry.getValue())) {
          throw new AssertionError("stage range/order changed: " + entry.getKey());
        }
      }
    }
    System.out.println("ORDINARY_STAGE_RANGES empty/malformed, endpoints, order and practice pass");
  }

  private static void seedVitals(Database db) throws SQLException {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE Npc(row_id INTEGER,Id TEXT,RaceId,ClassType,Rank,Ignorable,DeltaLevel,Level,_parent_type)");
      sql.execute("""
          INSERT INTO Npc VALUES
           (1,'Counter','Destructibleobject','WARRIOR','NORMAL','0',-100,0,NULL),
           (2,'Absolute','Beast','WARRIOR','NORMAL','1',-20,0,NULL),
           (3,'Fraction','Destructibleobject','WARRIOR','NORMAL','0',0,0,NULL),
           (4,'Nonfinite','Destructibleobject','WARRIOR','NORMAL','0',0,0,NULL),
           (5,'Curve','Beast','WARRIOR','ELITE','1',-20,0,NULL),
           (6,'Combat','Beast','WARRIOR','ELITE','0',-20,0,NULL),
           (7,'Absent','Destructibleobject','WARRIOR','NORMAL','0',0,0,NULL),
           (8,'Subunit','Destructibleobject','WARRIOR','NORMAL','0',0,0,NULL)
          """);
      sql.execute("CREATE TABLE npc_vital_default(npc_id TEXT,hit_counter,absolute_hp,hp_rate,little_hp)");
      sql.execute("""
          INSERT INTO npc_vital_default VALUES
           ('Counter',9007199254740993,NULL,1,0),('Absolute',NULL,9007199254740995,1,0),
           ('Fraction',42.75,NULL,1,0),('Nonfinite',1e999,NULL,1,0),('Curve',NULL,NULL,1.5,1),
           ('Subunit',0.5,NULL,1,0)
          """);
      sql.execute("CREATE TABLE StageInfo(row_id INTEGER,Id TEXT,Level INTEGER)");
      sql.execute("INSERT INTO StageInfo VALUES(1,'OwnedStage',100)");
      sql.execute("CREATE TABLE npc_vital_level(level,kind,value)");
      sql.execute("INSERT INTO npc_vital_level VALUES(80,'Basis',100),(80,'EliteRate',2)");
      sql.execute("CREATE TABLE npc_vital_class(class_type,rate)");
      sql.execute("INSERT INTO npc_vital_class VALUES('WARRIOR',2)");
      sql.execute("CREATE TABLE npc_vital_race(race_id,hp_rate)");
      sql.execute("INSERT INTO npc_vital_race VALUES('Beast',3)");
      sql.execute("CREATE TABLE npc_vital_policy(key,value)");
      sql.execute("INSERT INTO npc_vital_policy VALUES('little_hp_rate',0.5)");
    }
  }

  private static void explicitVitalLife(Path root, List<String> scenarios) throws SQLException {
    try (var db = new Database(root.resolve("ordinary-NPC-vitals.sqlite").toString())) {
      seedVitals(db);
      var vital = new NpcVitalDao(db);
      for (String scenario : scenarios) {
        switch (scenario) {
          case "Counter" -> requireLife(vital, scenario, 9_007_199_254_740_993L);
          case "Absolute" -> requireLife(vital, scenario, 9_007_199_254_740_995L);
          case "Subunit" -> requireLife(vital, scenario, 1L);
          case "Nonfinite" -> refuseNonfinite(vital);
          case "Normal" -> usualVitalCases(vital);
          default -> throw new IllegalArgumentException(scenario);
        }
      }
    }
    System.out.println("NPC_VITAL exact i64, finite real and negative delta: " + scenarios);
  }

  private static void requireLife(NpcVitalDao vital, String id, long expected) {
    long actual = vital.maximum(id, "OwnedStage").orElseThrow();
    if (actual != expected) {
      throw new AssertionError("NPC vital precision " + id + ": " + actual + " != " + expected);
    }
  }

  private static void usualVitalCases(NpcVitalDao vital) {
    requireLife(vital, "Fraction", 42L);
    requireLife(vital, "Curve", 900L);
    if (vital.maximum("Absent", "OwnedStage").isPresent()
        || vital.maximum("Combat", "OwnedStage").isPresent()
        || vital.maximum("Curve", "Missing").isPresent()) {
      throw new AssertionError("absent or combat NPC life became a configured hit counter");
    }
  }

  private static void refuseNonfinite(NpcVitalDao vital) {
    try {
      vital.maximum("Nonfinite", "OwnedStage");
      throw new AssertionError("unrepresentable hit counter was silently saturated");
    } catch (IllegalStateException failure) {
      if (!failure.getCause().getMessage().contains("representable")) {
        throw failure;
      }
    }
  }

  private static void check(NpcClassifier.Kind actual, NpcClassifier.Kind expected) {
    if (actual != expected) {
      throw new AssertionError(actual + " != " + expected);
    }
  }
}
