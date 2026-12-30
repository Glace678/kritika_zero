// 【模块职责】独立真实SQLite核对普通场景物件逐个查询与整扇区快照。
// 【上游】自建Quest、NPC与场景表；不访问任何实际用户库、网络或原客户端。
// 【不变量】重复序号保持首条原顺序，错误向量仍拒绝，角色、任务、难度隔离不变。
// 【复核】在相同运行时以旧单项和新整扇区比较全部字段和真实线程CPU/墙时。
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;
import org.jfzr.data.Database;

public final class QuestSceneryBatchRegression {
  private QuestSceneryBatchRegression() {}
  private static final int POPS = 64;

  private interface Lookup {
    Map<Integer, QuestSceneDao.Scenery> find(long owner, String stage, String sector,
        int difficulty, int count);
  }

  private static void require(boolean actual, String message) {
    if (!actual) {
      throw new AssertionError(message);
    }
  }

  private static void schema(Statement sql) throws Exception {
    String definitions = """
        CREATE TABLE Quest(row_id INTEGER PRIMARY KEY,Id TEXT,Category TEXT,src_file TEXT);
        CREATE TABLE character_quest(character_id INT,quest_id TEXT,state TEXT,on_notice INT,
          notice_order INT,completed_at TEXT);
        CREATE TABLE character_quest_objective(character_id INT,quest_id TEXT,condition_type TEXT,
          condition_key TEXT,required_count INT,remaining_count INT,approved_stages TEXT);
        CREATE TABLE character_quest_counter(character_id INT,quest_id TEXT,target TEXT,kind TEXT,
          remaining_count INT);
        CREATE TABLE character_quest_history(character_id INT,quest_id TEXT,completed_at TEXT,
          submitted_at TEXT,archived_at TEXT);
        CREATE TABLE quest_rule_definition(quest_id TEXT PRIMARY KEY,category TEXT,level INT,
          definition_xml TEXT);
        CREATE TABLE game_character(id INTEGER PRIMARY KEY,class_id INT);
        CREATE TABLE ClassInfo(ClassType INT,DefaultQuest TEXT);
        CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT);
        CREATE TABLE Sector(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,Id TEXT);
        CREATE TABLE PopInfo(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,_ordinal TEXT,
          NpcId TEXT,TeamId TEXT,DefaultActionId TEXT,LocationId TEXT,Position TEXT,Direction TEXT);
        CREATE TABLE Npc(row_id INTEGER PRIMARY KEY,Id TEXT,RaceId TEXT,DefaultActionId TEXT,Scale TEXT);
        CREATE TABLE stage_difficulty_enum(name TEXT,wire_value INT);
        """;
    for (String query : definitions.split(";")) {
      if (!query.isBlank()) {
        sql.execute(query);
      }
    }
  }

  private static void quests(Statement sql) throws Exception {
    sql.execute("""
        INSERT INTO Quest VALUES(1,'qA','MAIN','Quest/Quest_CN.xml'),
          (2,'qBlocked','SIDE','Quest/Quest_CN.xml'),(3,'qComplete','SIDE','Quest/Quest_CN.xml'),
          (4,'qOther','MAIN','Quest/Quest_CN.xml')
        """);
    sql.execute("""
        INSERT INTO character_quest VALUES(7,'qA','ACCEPTED',0,NULL,NULL),
          (7,'qBlocked','ACCEPTED',0,NULL,NULL),(7,'qComplete','COMPLETABLE',0,NULL,NULL),
          (8,'qOther','ACCEPTED',0,NULL,NULL)
        """);
    sql.execute("""
        INSERT INTO character_quest_objective VALUES
          (7,'qA','ID','TargetA',2,1,'scene'),(7,'qA','ID','TargetB',3,2,'scene|other'),
          (7,'qA','ID','WrongStage',1,1,'different'),(7,'qA','ID','DoneTarget',1,0,'scene'),
          (7,'qA','NAME','WrongType',1,1,'scene'),(7,'qBlocked','ID','TargetBlocked',1,1,'scene'),
          (7,'qComplete','ID','TargetComplete',1,1,'scene'),(8,'qOther','ID','TargetOther',1,1,'scene')
        """);
    sql.execute("""
        INSERT INTO quest_rule_definition VALUES( 'qA','MAIN',1,'<item><CompleteCondition/></item>'),
          ('qBlocked','SIDE',1,'<item><CompleteCondition>' ||
            '<MinimumDifficulty value="HARD"/></CompleteCondition></item>'),
          ('qComplete','SIDE',1,'<item><CompleteCondition/></item>'),
          ('qOther','MAIN',1,'<item><CompleteCondition/></item>')
        """);
    sql.execute("INSERT INTO stage_difficulty_enum VALUES('HARD',3)");
  }

  private static void scenery(Statement sql) throws Exception {
    sql.execute("INSERT INTO StageInfo VALUES(1,'scene'),(2,'scene')");
    sql.execute("INSERT INTO Sector VALUES(11,'StageInfo','1','room'),(21,'StageInfo','2','room')");
    sql.execute("""
        INSERT INTO Npc VALUES(1,'TargetA','Destructibleobject','DefaultA','(1,2,3)'),
          (2,'TargetA','Destructibleobject','LaterA','(9,9,9)'),
          (3,'TargetB','Destructibleobject','DefaultB','(4,5,6)'),
          (4,'NotMember','Destructibleobject','Unused','(1,1,1)'),
          (5,'TargetBlocked','Destructibleobject','Blocked','(1,1,1)'),
          (6,'TargetOther','Destructibleobject','Other','(1,1,1)'),
          (7,'TargetComplete','Destructibleobject','Complete','(1,1,1)'),
          (8,'WrongStage','Destructibleobject','Wrong','(1,1,1)')
        """);
  }

  private static void populations(Connection db) throws Exception {
    String[] names = {"TargetA", "NotMember", "TargetB", "TargetBlocked",
        "TargetOther", "TargetComplete", "TargetA", "WrongStage"};
    try (var insert = db.prepareStatement("INSERT INTO PopInfo VALUES(?,?,?,?,?,?,?,?,?,?)")) {
      for (int ordinal = 0; ordinal < POPS; ordinal++) {
        int kind = ordinal % names.length;
        String team = kind == 6 ? "ENEMY" : "MISC";
        String action = kind == 2 ? "ExplicitB" : "";
        String position = kind == 1 ? "broken unused coordinate" : "(" + ordinal + ",2)";
        putPop(insert, ordinal * 3 + 1, 11, ordinal, names[kind], team, action, position);
        if (kind == 0 || kind == 1) {
          putPop(insert, ordinal * 3 + 2, 11, ordinal, "TargetA", "MISC", "LaterPop", "(1,3)");
        }
      }
      putPop(insert, 999, 21, 6, "TargetA", "MISC", "LaterStage", "(91,4)");
    }
  }

  private static void putPop(java.sql.PreparedStatement insert, int row, int parent, int ordinal,
      String npc, String team, String action, String position) throws Exception {
    insert.setInt(1, row);
    insert.setString(2, "Sector");
    insert.setString(3, Integer.toString(parent));
    insert.setString(4, Integer.toString(ordinal));
    insert.setString(5, npc);
    insert.setString(6, team);
    insert.setString(7, action);
    insert.setNull(8, java.sql.Types.VARCHAR);
    insert.setString(9, position);
    insert.setString(10, "(0,0,1)");
    require(insert.executeUpdate() == 1, "seed one ordinary fixture object");
  }

  private static Map<Integer, QuestSceneDao.Scenery> single(QuestSceneDao dao, long owner,
      String stage, String sector, int difficulty, int count) {
    var result = new LinkedHashMap<Integer, QuestSceneDao.Scenery>();
    for (int i = 0; i < count; i++) {
      var value = dao.scenery(owner, stage, sector, i, difficulty);
      if (value != null) {
        result.put(i, value);
      }
    }
    return result;
  }

  private static List<Integer> expected(IntFunction<Boolean> condition) {
    return java.util.stream.IntStream.range(0, POPS).filter(i -> condition.apply(i)).boxed().toList();
  }

  private static Map<Integer, QuestSceneDao.Scenery> verify(Lookup lookup) {
    var ordinary = lookup.find(7, "scene", "room", 2, POPS);
    require(new ArrayList<>(ordinary.keySet()).equals(expected(i -> i % 8 == 0 || i % 8 == 2 || i == 6)),
        "ordinary per-ordinal first visible row");
    require(ordinary.get(0).npc().equals("TargetA") && ordinary.get(0).action().equals("DefaultA")
        && ordinary.get(0).sx() == 1.0f && ordinary.get(0).sy() == 2.0f
        && ordinary.get(0).sz() == 3.0f, "first native NPC and default action");
    require(ordinary.get(2).action().equals("ExplicitB") && ordinary.get(2).location().isEmpty()
        && ordinary.get(2).x() == 2.0f && ordinary.get(2).z() == 2.0f,
        "explicit action, location and coordinates");
    require(ordinary.get(6).action().equals("LaterStage") && ordinary.get(6).x() == 91.0f,
        "earlier non-MISC object excluded before row selection");
    var hard = lookup.find(7, "scene", "room", 3, POPS);
    require(new ArrayList<>(hard.keySet()).equals(
        expected(i -> i % 8 == 0 || i % 8 == 2 || i % 8 == 3 || i == 6)), "minimum difficulty");
    require(new ArrayList<>(lookup.find(8, "scene", "room", 2, POPS).keySet())
        .equals(expected(i -> i % 8 == 4)), "separate fixture owner");
    require(lookup.find(9, "scene", "room", 2, POPS).isEmpty(), "no active quest");
    require(lookup.find(7, "scene", "unspecified", 2, POPS).isEmpty(), "other sector");
    require(lookup.find(7, "scene", "room", 2, 0).isEmpty(), "empty roster");
    return ordinary;
  }

  private static void malformed(Database db, Lookup lookup) throws Exception {
    try (var connection = db.open();
        var sql = connection.createStatement()) {
      sql.execute("UPDATE PopInfo SET Position='broken' WHERE row_id=1");
      try {
        lookup.find(7, "scene", "room", 2, POPS);
        throw new AssertionError("accepted an invalid chosen scenery vector");
      } catch (IllegalStateException failure) {
        require(failure.getMessage().equals("Read configured quest scenery failed"), "same failure contract");
      }
      sql.execute("UPDATE PopInfo SET Position='(0,2)' WHERE row_id=1");
    }
  }

  private static void timing(Lookup lookup, Map<Integer, QuestSceneDao.Scenery> reference) {
    var clock = java.lang.management.ManagementFactory.getThreadMXBean();
    require(clock.isCurrentThreadCpuTimeSupported(), "controlled CPU measurement unavailable");
    // Windows thread CPU clock can tick at roughly 15 ms. Aggregate equal batches
    // instead of treating a single zero-resolution measurement as zero CPU work.
    for (int i = -1; i < 4; i++) {
      long begin = System.nanoTime();
      long cpu = clock.getCurrentThreadCpuTime();
      for (int repeat = 0; repeat < 8; repeat++) {
        var result = lookup.find(7, "scene", "room", 2, POPS);
        require(result.equals(reference), "scenery changed during timing");
      }
      long cpuElapsed = clock.getCurrentThreadCpuTime() - cpu;
      long elapsed = System.nanoTime() - begin;
      if (i >= 0) {
        System.out.printf("SCENERY_TIMING 8 %d %d%n", elapsed, cpuElapsed);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path file = Path.of(args[0]);
    require(!Files.exists(file), "new private scene database only");
    try (var db = new Database(file.toString())) {
      try (var connection = db.open();
          var sql = connection.createStatement()) {
        schema(sql);
        quests(sql);
        scenery(sql);
        populations(connection);
      }
      var dao = new QuestSceneDao(db);
      Lookup lookup = args[1].equals("batch")
          ? dao::sceneryForSector
          : (owner, stage, sector, difficulty, count) -> single(dao, owner, stage, sector, difficulty, count);
      var result = verify(lookup);
      malformed(db, lookup);
      require(verify(lookup).equals(result), "read-only retry changed ordinary geometry");
      String sha = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
          .digest(result.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
      System.out.printf("SCENERY_CONTRACT rows=%d sha256=%s%n", result.size(), sha);
      timing(lookup, result);
    }
  }
}
