// 【模块职责】独立在临时 SQLite 运行真实任务 DAO，比较旧、新生产 JAR 的存储行为。
// 【上游入口与下游输出】只接受尚不存在的临时数据库；输出一条稳定摘要。
// 【线程模型与不变量】串行事务；失败发生在角色状态写入后，必须整体回滚。
// 【安全修改指南】不连接游戏服，不读写真实玩家数据；不要将构造关卡当作原版任务实测。
package org.jfzr.world.quest;

import static org.jfzr.testing.GameAssertions.require;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Statement;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.data.dao.QuestRuntimeDao;

public final class Phase18QuestDaoParity {
  private static void schema(Statement sql) throws Exception {
    sql.execute("CREATE TABLE character_quest(character_id INTEGER,quest_id TEXT,state TEXT,state_num INTEGER,"
        + "source TEXT,progress TEXT,accepted_at TEXT,completed_at TEXT,updated_at TEXT,"
        + "PRIMARY KEY(character_id,quest_id))");
    sql.execute("CREATE TABLE character_quest_objective(character_id INTEGER,quest_id TEXT)");
    sql.execute("CREATE TABLE character_quest_history(character_id INTEGER,quest_id TEXT,state TEXT,"
        + "reward TEXT,accepted_at TEXT,completed_at TEXT,submitted_at TEXT,source TEXT,archived_at TEXT,"
        + "PRIMARY KEY(character_id,quest_id))");
    sql.execute("CREATE TABLE quest_rule_definition(quest_id TEXT PRIMARY KEY,category TEXT,level INTEGER,definition_xml TEXT)");
    sql.execute("CREATE TABLE stage_difficulty_enum(name TEXT,wire_value INTEGER)");
    sql.execute("INSERT INTO stage_difficulty_enum VALUES('TEST_MINIMUM',4)");
    sql.execute("INSERT INTO quest_rule_definition VALUES('TEST','MAIN',1,"
        + "'<item><CompleteCondition><MinimumDifficulty value=\"TEST_MINIMUM\"/></CompleteCondition></item>')");
  }

  private static void distinctPopLocations(Statement db, QuestDao quests) throws Exception {
    db.execute("CREATE TABLE StageInfo(row_id INTEGER,Id TEXT)");
    db.execute("CREATE TABLE Sector(row_id INTEGER,Id TEXT,_parent_table TEXT,_parent_row_id TEXT)");
    db.execute("CREATE TABLE PopInfo(row_id INTEGER,NpcId TEXT,_parent_table TEXT,_parent_row_id TEXT,_ordinal TEXT)");
    db.execute("INSERT INTO StageInfo VALUES(1,'Town:North'),(2,'Town')");
    db.execute("INSERT INTO Sector VALUES(11,'Gate','StageInfo','1'),(22,'North:Gate','StageInfo','2')");
    db.execute("INSERT INTO PopInfo VALUES(101,'keeper','Sector','11','0'),(202,'lake','Sector','22','0')");
    require("keeper".equals(quests.npcForPopInfo("Town:North", "Gate", 0)), "first composite location");
    require("lake".equals(quests.npcForPopInfo("Town", "North:Gate", 0)), "distinct stage/sector location");
    require(quests.npcForPopInfo("Town", "North:Gate", 1) == null, "missing occurrence");
    db.execute("INSERT INTO PopInfo VALUES(203,'clerk','Sector','22','1')");
    require("clerk".equals(quests.npcForPopInfo("Town", "North:Gate", 1)), "missing location is not cached");
  }

  private static void registered(QuestDao quests) {
    require(quests.stateOrNull(7,"TEST") == null, "missing quest must remain null");
    require(quests.markAvailableIfAbsent(7,"TEST",2,"test"), "first registration");
    require(!quests.markAvailableIfAbsent(7,"TEST",2,"test"), "duplicate registration");
    quests.upsert(7,"TEST","ACCEPTED",3,"test");
    quests.upsert(8,"TEST","ACCEPTED",3,"test");
    quests.setNotice(7,"TEST",true,1);
    require(quests.noticeList(7).equals(List.of("TEST")), "original notice path");
  }

  private static void forcedRollback(Statement sql, QuestDao quests) throws Exception {
    sql.execute("INSERT INTO character_quest_objective VALUES(7,'TEST'),(8,'TEST')");
    sql.execute("CREATE TRIGGER refuse_delete BEFORE DELETE ON character_quest_objective "
        + "WHEN old.character_id=7 BEGIN SELECT RAISE(ABORT,'phase18-test-rollback'); END");
    try {
      quests.giveUp(7, "TEST");
      throw new AssertionError("failure was not returned");
    } catch (IllegalStateException expected) {
      Throwable cause = expected;
      while (cause.getCause() != null) {
        cause = cause.getCause();
      }
      require(cause.getMessage().contains("phase18-test-rollback"), "unexpected failure: " + cause);
    }
    require(quests.stateOf(7, "TEST").equals("ACCEPTED"), "failed delete rolled back state");
    require(quests.noticeList(7).equals(List.of("TEST")), "failed delete rolled back notice");
    sql.execute("DROP TRIGGER refuse_delete");
    require(quests.giveUp(7, "TEST") && !quests.giveUp(7, "TEST"), "only first give-up may change state");
    require(quests.stateOf(8, "TEST").equals("ACCEPTED"), "other role isolation");
    try (var rows = sql.executeQuery("SELECT character_id FROM character_quest_objective ORDER BY 1")) {
      require(rows.next() && rows.getLong(1)==8 && !rows.next(), "only target owner's objective removed");
    }
  }

  private static void runtime(Database db, QuestDao quests) {
    var runtime = new QuestRuntimeDao(db);
    require(!runtime.hasStageIndex(), "default live path");
    require(runtime.accept(7,"NO_QUEST").code().equals("UNKNOWN_QUEST"), "original rejection code");
    require(!runtime.allowsDifficulty("NO_QUEST",8), "missing quest difficulty");
    require(!runtime.allowsDifficulty("TEST",3) && runtime.allowsDifficulty("TEST",4), "difficulty boundary");
    quests.archiveCompleted(7,"TEST","fixture-reward","fixture");
    require(quests.stateOrNull(7,"TEST") == null, "completed row archived");
    require(quests.completedHistory(7).equals(List.of("TEST")), "completion history");
    require(quests.completedHistory(8).isEmpty(), "private owner history");
  }

  private static void ignoredAbandon(Path file, String mode) throws Exception {
    try (var db = new Database(file.toString());
        var connection = db.open();
        var sql = connection.createStatement()) {
      schema(sql);
      var quests = new QuestDao(db);
      registered(quests);
      sql.execute("CREATE TABLE character_quest_counter(character_id INTEGER,quest_id TEXT)");
      sql.execute("INSERT INTO character_quest_objective VALUES(7,'TEST'),(8,'TEST')");
      sql.execute("INSERT INTO character_quest_counter VALUES(7,'TEST'),(8,'TEST')");
      String table = mode.equals("runtime-counter-ignore") ? "character_quest_counter"
          : "character_quest_objective";
      boolean legacy = mode.equals("legacy-objective-ignore");
      var runtime = new QuestRuntimeDao(db);
      sql.execute("CREATE TRIGGER ignored_abandon BEFORE DELETE ON " + table
          + " WHEN OLD.character_id=7 BEGIN SELECT RAISE(IGNORE); END");
      try {
        giveUp(quests, runtime, legacy);
        throw new AssertionError("false successful quest abandonment " + mode
            + " state=" + quests.stateOf(7, "TEST"));
      } catch (IllegalStateException expected) {
        require(expected.getCause() instanceof java.sql.SQLException, expected.toString());
      }
      require(quests.stateOf(7, "TEST").equals("ACCEPTED") && quests.noticeList(7).equals(List.of("TEST")),
          "state and notice must roll back");
      require(count(sql, "character_quest_objective", 7) == 1 && count(sql, "character_quest_counter", 7) == 1,
          "one or both progress tables lost their prior values");
      sql.execute("DROP TRIGGER ignored_abandon");
      require(giveUp(quests, runtime, legacy) && !giveUp(quests, runtime, legacy), "ordinary retry exactly once");
      require(count(sql, "character_quest_objective", 7) == 0
          && count(sql, "character_quest_counter", 7) == (legacy ? 1 : 0),
          "abandon cleanup did not preserve the normal path scope");
      require(count(sql, "character_quest_objective", 8) == 1 && count(sql, "character_quest_counter", 8) == 1,
          "another role was altered");
      require(quests.stateOf(8, "TEST").equals("ACCEPTED"), "another role state changed");
      System.out.println("PASS ordinary abandoned quest rollback and retry " + mode);
    }
  }

  private static boolean giveUp(QuestDao quests, QuestRuntimeDao runtime, boolean legacy) {
    return legacy ? quests.giveUp(7, "TEST") : runtime.giveUp(7, "TEST");
  }

  private static long count(Statement sql, String table, int character) throws Exception {
    try (var row = sql.executeQuery("SELECT count(*) FROM " + table + " WHERE character_id=" + character)) {
      require(row.next(), "missing count");
      return row.getLong(1);
    }
  }

  private static final String OBJECTIVE = "OwnedKill";
  private static final String WOLF = "OwnedWolf";
  private static final String BIRD = "OwnedBird";

  private static void objectiveSchema(Statement sql, String operation) throws Exception {
    sql.execute("""
        CREATE TABLE character_quest(character_id INTEGER,quest_id TEXT,state TEXT,state_num INTEGER,
          source TEXT,progress TEXT,accepted_at TEXT,completed_at TEXT,updated_at TEXT,
          quest_type TEXT,on_notice INTEGER DEFAULT 0,notice_order INTEGER,
          PRIMARY KEY(character_id,quest_id))
        """);
    sql.execute("""
        CREATE TABLE character_quest_objective(character_id INTEGER,quest_id TEXT,
          condition_type TEXT,condition_key TEXT,required_count INTEGER,remaining_count INTEGER,
          approved_stages TEXT NOT NULL,PRIMARY KEY(character_id,quest_id,condition_type,condition_key))
        """);
    sql.execute("CREATE TABLE character_quest_history(character_id INTEGER,quest_id TEXT)");
    sql.execute("CREATE TABLE quest_rule_definition(quest_id TEXT PRIMARY KEY,category TEXT,"
        + "level INT,definition_xml TEXT)");
    sql.execute("""
        CREATE TABLE Quest(row_id INTEGER PRIMARY KEY,Id TEXT,AcceptNpc TEXT,CompleteNpc TEXT,StageIds TEXT,
          Category TEXT,CompleteCondition_MinimumDifficulty TEXT,AcceptCondition_Classes TEXT,src_file TEXT)
        """);
    sql.execute("CREATE TABLE quest_category_zh(category TEXT,zh TEXT)");
    sql.execute("""
        CREATE TABLE NpcCondition(row_id INTEGER PRIMARY KEY,Type TEXT,Key TEXT,Value TEXT,ApprovedStages TEXT,
          _parent_table TEXT,_parent_row_id TEXT,_ordinal INTEGER)
        """);
    sql.execute("INSERT INTO Quest VALUES(1,'OwnedKill','Keeper','Keeper','Field','SIDE','','','owned.xml')");
    sql.execute("INSERT INTO quest_category_zh VALUES('SIDE','OwnedCategory')");
    sql.execute("""
        INSERT INTO NpcCondition VALUES
          (1,'ID','OwnedWolf','3','Field','Quest','1',0),
          (2,'ID','OwnedBird','2','Field','Quest','1',1)
        """);
    sql.execute("""
        INSERT INTO character_quest(character_id,quest_id,state,state_num,source)
          VALUES(7,'OwnedKill','ACCEPTED',3,'fixture'),(8,'OwnedKill','ACCEPTED',3,'fixture')
        """);
    sql.execute("""
        INSERT INTO character_quest_objective VALUES
          (7,'OwnedKill','ID','OwnedWolf',3,2,'Field'),(8,'OwnedKill','ID','OwnedWolf',3,3,'Field')
        """);
    if (operation.equals("accept")) {
      sql.execute("UPDATE character_quest SET state='AVAILABLE',state_num=2 WHERE character_id=7");
    }
    if (operation.equals("kill")) {
      sql.execute("UPDATE character_quest_objective SET remaining_count=3 WHERE character_id=7");
      sql.execute("INSERT INTO character_quest_objective VALUES(7,'OwnedKill','ID','OwnedBird',2,2,'Field')");
    }
  }

  private static void objectiveFault(Statement sql, String mode) throws Exception {
    String owner = " WHEN NEW.character_id=7";
    String action = switch (mode) {
      case "accept-clear-ignore" -> "BEFORE DELETE ON character_quest_objective"
          + " WHEN OLD.character_id=7 BEGIN SELECT RAISE(IGNORE); END";
      case "accept-insert-ignore", "init-insert-ignore" -> "BEFORE INSERT ON character_quest_objective"
          + owner + " AND NEW.condition_key='OwnedBird' BEGIN SELECT RAISE(IGNORE); END";
      case "accept-insert-rewrite", "init-insert-rewrite" -> "AFTER INSERT ON character_quest_objective"
          + owner + " AND NEW.condition_key='OwnedBird' BEGIN UPDATE character_quest_objective"
          + " SET remaining_count=0 WHERE character_id=7 AND condition_key='OwnedBird'; END";
      case "accept-state-rewrite" -> "AFTER UPDATE OF state ON character_quest"
          + owner + " AND NEW.state='ACCEPTED' BEGIN UPDATE character_quest SET state='AVAILABLE'"
          + " WHERE character_id=7 AND quest_id='OwnedKill'; END";
      case "kill-ignore" -> "BEFORE UPDATE OF remaining_count ON character_quest_objective"
          + owner + " BEGIN SELECT RAISE(IGNORE); END";
      case "kill-rewrite" -> "AFTER UPDATE OF remaining_count ON character_quest_objective"
          + owner + " AND NEW.condition_key='OwnedWolf' BEGIN UPDATE character_quest_objective"
          + " SET remaining_count=0 WHERE character_id=7 AND condition_key='OwnedWolf'; END";
      case "kill-extra-objective" -> "AFTER UPDATE OF remaining_count ON character_quest_objective"
          + owner + " AND NEW.condition_key='OwnedWolf' BEGIN UPDATE character_quest_objective"
          + " SET remaining_count=0 WHERE character_id=7 AND condition_key='OwnedBird'; END";
      default -> throw new IllegalArgumentException(mode);
    };
    sql.execute("CREATE TRIGGER refuse_objective " + action);
  }

  private static List<String> objectiveSnapshot(Statement sql, boolean includeTimestamps) throws Exception {
    var values = new java.util.ArrayList<String>();
    String fields = "character_id,quest_id,state,state_num,source,quest_type,on_notice,notice_order";
    if (includeTimestamps) {
      fields += ",accepted_at,completed_at,updated_at";
    }
    snapshotRows(sql, "SELECT " + fields + " FROM character_quest ORDER BY character_id,quest_id", values);
    snapshotRows(sql, "SELECT * FROM character_quest_objective ORDER BY character_id,quest_id,condition_key",
        values);
    return List.copyOf(values);
  }

  private static void snapshotRows(Statement sql, String query, List<String> values) throws Exception {
    try (var rows = sql.executeQuery(query)) {
      int columns = rows.getMetaData().getColumnCount();
      while (rows.next()) {
        var parts = new java.util.ArrayList<String>();
        for (int column = 1; column <= columns; column++) {
          parts.add(String.valueOf(rows.getObject(column)));
        }
        values.add(String.join("|", parts));
      }
    }
  }

  private static boolean objectiveOperation(QuestDao quests, String operation) {
    return switch (operation) {
      case "accept" -> quests.accept(7, quests.definition(OBJECTIVE));
      case "init" -> {
        quests.initializeObjectives(7, OBJECTIVE);
        yield true;
      }
      case "kill" -> quests.recordKill(7, OBJECTIVE, "Field", WOLF);
      default -> throw new IllegalArgumentException(operation);
    };
  }

  private static void objectiveExpected(Statement sql, QuestDao quests, String operation) throws Exception {
    require("ACCEPTED".equals(quests.stateOf(7, OBJECTIVE)), "normal objective state");
    var rows = objectiveSnapshot(sql, false);
    require(rows.stream().anyMatch(row -> row.equals("7|OwnedKill|ID|" + BIRD + "|2|2|Field")),
        "normal second objective");
    int wolf = operation.equals("accept") ? 3 : 2;
    require(rows.stream().anyMatch(row -> row.equals("7|OwnedKill|ID|" + WOLF + "|3|" + wolf + "|Field")),
        "normal first objective");
    require(rows.stream().anyMatch(row -> row.equals("8|OwnedKill|ID|OwnedWolf|3|3|Field")),
        "other synthetic role unaffected");
    if (operation.equals("accept")) {
      require(quests.noticeList(7).equals(List.of(OBJECTIVE)), "ordinary acceptance notice");
      require(!objectiveOperation(quests, operation), "duplicate acceptance false");
    }
    if (operation.equals("kill")) {
      require(!quests.recordKill(7, OBJECTIVE, "Elsewhere", WOLF), "stage mismatch false");
      require(!quests.recordKill(7, OBJECTIVE, "Field", "UnknownOwnedNpc"), "different target false");
    }
    if (operation.equals("init")) {
      quests.initializeObjectives(7, OBJECTIVE);
    }
    require(objectiveSnapshot(sql, false).equals(rows), "normal repeat or inapplicable operation changed rows");
  }

  private static void objectiveReceipts(Path file, String mode) throws Exception {
    String operation = mode.split("-", 2)[0];
    boolean fault = !mode.endsWith("-normal");
    try (var db = new Database(file.toString());
        var conn = db.open();
        var sql = conn.createStatement()) {
      objectiveSchema(sql, operation);
      var quests = new QuestDao(db);
      if (fault) {
        verifyObjectiveFault(sql, quests, mode, operation);
      }
      require(objectiveOperation(quests, operation), "normal ordinary objective action did not succeed");
      objectiveExpected(sql, quests, operation);
      System.out.println("PASS ordinary objective " + mode + " exact " + objectiveSnapshot(sql, false));
    }
  }

  private static void verifyObjectiveFault(Statement sql, QuestDao quests, String mode, String operation)
      throws Exception {
    var before = objectiveSnapshot(sql, true);
    objectiveFault(sql, mode);
    try {
      boolean returned = objectiveOperation(quests, operation);
      throw new AssertionError("ordinary objective silently succeeded or lost write: " + mode
          + " returned=" + returned + " rows=" + objectiveSnapshot(sql, true));
    } catch (IllegalStateException expected) {
      require(expected.getCause() instanceof java.sql.SQLException, expected.toString());
    }
    require(objectiveSnapshot(sql, true).equals(before), "ordinary objective rollback must restore every row");
    sql.execute("DROP TRIGGER refuse_objective");
  }

  public static void main(String[] argv) throws Exception {
    boolean fault = argv.length == 3 && argv[0].equals("--giveup-fault");
    boolean objective = argv.length == 3 && argv[0].equals("--objective-receipt");
    require(argv.length == 1 || fault || objective, "one new temporary file");
    Path file = Path.of(argv[fault || objective ? 1 : 0]).toAbsolutePath().normalize();
    require(Files.notExists(file) && file.getParent().getFileName().toString().startsWith("phase18-quest-"),
        "only a new file in a dedicated test directory");
    if (objective) {
      objectiveReceipts(file, argv[2]);
      return;
    }
    if (fault) {
      ignoredAbandon(file, argv[2]);
      return;
    }
    try (var db = new Database(file.toString());
        var connection = db.open();
        var sql = connection.createStatement()) {
      schema(sql);
      var quests = new QuestDao(db);
      distinctPopLocations(sql, quests);
      registered(quests);
      forcedRollback(sql,quests);
      runtime(db,quests);
    }
    System.out.println("quest-parity=ok registration=1 duplicate=0 abort=restored notice=restored "
        + "owner7=archived otherOwner=ACCEPTED minDifficulty=4 unknown=UNKNOWN_QUEST");
  }
}
