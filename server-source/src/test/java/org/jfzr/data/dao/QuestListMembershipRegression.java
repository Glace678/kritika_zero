// 【职责】通过现役 QuestDao 验证地图和前置任务的精确成员匹配、历史大小写与稳定顺序。
// 【上下游】W03 用新建角色空库和合成任务，读取正常 DAO，不连接客户端。
// 【不变量】前缀、下划线和百分号不得把另一张图或另一项任务混入；前置历史行保留重复。
// 【复核】普通单项、多项、标点、空输入、大小写与 NPC 精确查询。
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import org.jfzr.data.Database;

public final class QuestListMembershipRegression {
  private static void same(List<String> actual, String... expected) {
    if (!actual.equals(List.of(expected))) {
      throw new AssertionError("wrong authored membership: " + actual);
    }
  }

  private static void seed(Connection db) throws Exception {
    try (var sql = db.createStatement()) {
      sql.execute("""
          CREATE TABLE Quest(row_id INTEGER PRIMARY KEY,Id TEXT,AcceptNpc TEXT,
                             StageIds TEXT,AcceptCondition_PrecedingQuests TEXT)
          """);
      sql.execute("""
          INSERT INTO Quest VALUES(1,'QuestB','NPC_1','Ep01|Map_A|Percent%|Bang!','Q10|NEED_A'),
            (2,'QuestC','Other','Ep010|MapXA|PercentX|BangX','Q100|NEEDXA'),
            (3,'QuestA','NPC_1','ep01','q10'),(4,'QuestB','NPC_1','Ep01','Q10'),
            (5,'   ','NPC_1',NULL,NULL)
          """);
    }
  }

  private static void indexPaths(Connection db, String sql, String index) throws Exception {
    int branches;
    try (var plan = db.prepareStatement("EXPLAIN QUERY PLAN " + sql)) {
      plan.setString(1, "Ep01");
      plan.setString(2, "%|Ep01|%");
      try (var rows = plan.executeQuery()) {
        branches = countIndexSearches(rows, index);
      }
    }
    if (branches != 2) {
      throw new AssertionError("single and list branches must both seek " + index + ": " + branches);
    }
  }

  private static int countIndexSearches(java.sql.ResultSet rows, String index) throws Exception {
    int count = 0;
    while (rows.next()) {
      String detail = rows.getString("detail");
      if (detail.contains("SEARCH Quest") && detail.contains(index)) {
        count++;
      }
    }
    return count;
  }

  private static int schemaVersion(Database db) throws Exception {
    try (var connection = db.open();
        var query = connection.createStatement();
        var row = query.executeQuery("PRAGMA schema_version")) {
      if (!row.next()) {
        throw new AssertionError("missing schema version");
      }
      return row.getInt(1);
    }
  }

  private static void verifyLocationBoundaries(Database db) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT)");
      sql.execute("CREATE TABLE Sector(row_id INTEGER PRIMARY KEY,_parent_table,_parent_row_id,Id TEXT)");
      sql.execute("CREATE TABLE SectorSpecificEventInfo(row_id INTEGER PRIMARY KEY,_parent_table,"
          + "_parent_row_id,Id TEXT,Condition_SpecificConditionType TEXT)");
      sql.execute("CREATE TABLE LocationConditionInfo(row_id INTEGER PRIMARY KEY,_parent_table,"
          + "_parent_row_id,Position TEXT,Range TEXT,UserCount INTEGER)");
      sql.execute("INSERT INTO StageInfo VALUES(1,'scene')");
      sql.execute("INSERT INTO Sector VALUES(2,'StageInfo',1,'room')");
      sql.execute("INSERT INTO SectorSpecificEventInfo VALUES(3,'Sector',2,'B','ENTER_LOCATION'),"
          + "(4,'Sector',2,'A','ENTER_LOCATION'),(5,'Sector',2,'team','ENTER_LOCATION')");
      sql.execute("INSERT INTO LocationConditionInfo VALUES(10,'SectorSpecificEventInfo',3,'(0,0)','(4,4)',1),"
          + "(11,'SectorSpecificEventInfo',3,'(0,0)','(4,4)',1),"
          + "(12,'SectorSpecificEventInfo',4,'(0,0)','(4,4)',1),"
          + "(13,'SectorSpecificEventInfo',5,'(0,0)','(4,4)',2)");
      same(QuestSceneDao.locationsAt(connection, "scene", "room", 2, -2), "A", "B");
      same(QuestSceneDao.locationsAt(connection, "scene", "room", Math.nextUp(2.0), -2));
      same(QuestSceneDao.locationsAt(connection, "scene", "other", 0, 0));
      same(QuestSceneDao.locationsAt(connection, "scene", "room", Double.NaN, 0));
    }
  }

  private static void verifyReadOnlyPanels(Database db) throws Exception {
    var store = new QuestAuxiliaryDao(db);
    int empty = schemaVersion(db);
    var absent = store.titleMeta(90, "missing");
    if (!absent.eventOptions().isEmpty() || absent.expiresAt() != 0
        || !store.extendedRewards(90, "Q").isEmpty()) {
      throw new AssertionError("empty optional panel was not neutral");
    }
    if (schemaVersion(db) != empty) {
      throw new AssertionError("opening an empty quest panel wrote its optional schema");
    }
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE VIEW character_quest_title_meta AS SELECT 90 AS character_id, 'T' AS title_id,"
          + " 'open|close' AS event_options, 300 AS expires_at");
      sql.execute("CREATE VIEW character_quest_reward_ext AS SELECT 90 AS character_id, 'Q' AS quest_id,"
          + " 'one' AS reward_key, 'real-value' AS reward_payload");
    }
    int withViews = schemaVersion(db);
    var title = store.titleMeta(90, "T");
    same(title.eventOptions(), "open", "close");
    if (!title.activeAt(299) || title.activeAt(300) || !store.titleMeta(91, "T").eventOptions().isEmpty()) {
      throw new AssertionError("title expiry or role filter changed");
    }
    if (!store.extendedRewards(90, "Q").equals(java.util.Map.of("one", "real-value"))
        || !store.extendedRewards(91, "Q").isEmpty() || schemaVersion(db) != withViews) {
      throw new AssertionError("reward view or another role changed");
    }
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("DROP VIEW character_quest_title_meta");
      sql.execute("DROP VIEW character_quest_reward_ext");
      QuestAuxiliaryDao.ensureExtSchema(connection);
    }
  }

  public static void main(String[] args) throws Exception {
    Path file = Path.of(args[0]).toAbsolutePath();
    if (Files.exists(file)) {
      throw new IllegalArgumentException("new private fixture only");
    }
    try (var db = new Database(file.toString())) {
      verifyLocationBoundaries(db);
      verifyReadOnlyPanels(db);
      try (var connection = db.open(); var setup = connection.createStatement()) {
        setup.execute("CREATE VIEW Quest AS SELECT 'x' AS Id,'y' AS StageIds,'z' AS AcceptCondition_PrecedingQuests");
      }
      db.applySchema();
      try (var connection = db.open(); var setup = connection.createStatement()) {
        setup.execute("DROP VIEW Quest");
        seed(connection);
      }
      db.applySchema();
      try (var connection = db.open()) {
        indexPaths(connection, QuestDefinitionStore.STAGE_MEMBERS, "idx_quest_stage_members");
        indexPaths(connection, QuestDefinitionStore.PREREQUISITE_MEMBERS, "idx_quest_prerequisite_members");
      }
      var quest = new QuestDao(db);
      same(quest.questsOfStage("Ep01"), "QuestA", "QuestB");
      same(quest.questsOfStage("Map_A"), "QuestB");
      same(quest.questsOfStage("Percent%"), "QuestB");
      same(quest.questsOfStage("Bang!"), "QuestB");
      same(quest.questsOfStage("Ep01|Map_A"));
      same(quest.questsOfStage(null));
      same(quest.questsPrecedingOf("Q10"), "QuestB", "QuestA", "QuestB");
      same(quest.questsPrecedingOf("NEED_A"), "QuestB");
      same(quest.questsPrecedingOf("  "));
      same(quest.acceptQuestsOfNpc("NPC_1"), "QuestA", "QuestB");
    }
    System.out.println("PASS literal quest and stage membership, order, duplicates and NPC selectors");
  }
}
