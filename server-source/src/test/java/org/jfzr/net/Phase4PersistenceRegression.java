package org.jfzr.net;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuestRuntimeDao;
import org.jfzr.feature.DailyGrants;

/** Runs against freshly generated SQLite data, never a game database. */
public final class Phase4PersistenceRegression {
  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void execute(Connection connection, String... sql) throws Exception {
    try (var statement = connection.createStatement()) {
      for (String command : sql) {
        statement.execute(command);
      }
    }
  }

  private static void insertRule(
      Connection connection, String id, String category, String conditions, boolean listed)
      throws Exception {
    try (var insertQuestRuleDefinition =
        connection.prepareStatement("INSERT INTO quest_rule_definition VALUES(?,?,1,?)")) {
      insertQuestRuleDefinition.setString(1, id);
      insertQuestRuleDefinition.setString(2, category);
      insertQuestRuleDefinition.setString(
          3, "<Quest><AcceptCondition>" + conditions + "</AcceptCondition></Quest>");
      insertQuestRuleDefinition.executeUpdate();
    }
    if (listed) {
      try (var insertQuest = connection.prepareStatement("INSERT INTO Quest VALUES(?)")) {
        insertQuest.setString(1, id);
        insertQuest.executeUpdate();
      }
    }
  }

  private static final String INVENTORY_CONDITION =
      """
      <Items><item type="pair"><key value="fixture-token"/><value value="2"/></item></Items>
      """;
  private static final String LICENSE_CONDITION =
      """
      <Licenses><item type="pair"><key value="LocalStage"/><value value="NORMAL"/></item></Licenses>
      """;

  private static void fixtures(Database db) throws Exception {
    try (var connection = db.open()) {
      execute(
          connection,
          "CREATE TABLE Quest(Id TEXT)",
          "CREATE INDEX idx_Quest_Id ON Quest(Id)",
          "CREATE TABLE quest_rule_definition(quest_id TEXT PRIMARY KEY,category TEXT,level INTEGER,definition_xml TEXT)",
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY,level INTEGER,class_id INTEGER,gold INTEGER)",
          "CREATE TABLE ClassInfo(ClassType TEXT,Id TEXT,EquipCategories TEXT)",
          "CREATE TABLE character_quest_history(character_id INTEGER,quest_id TEXT,PRIMARY KEY(character_id,quest_id))",
          "CREATE TABLE character_quest(character_id INTEGER,quest_id TEXT,state TEXT,source TEXT,on_notice INTEGER,"
              + "quest_type TEXT,PRIMARY KEY(character_id,quest_id))",
          "CREATE TABLE character_quest_reward_event(character_id INTEGER,quest_id TEXT,event TEXT,cycle TEXT)",
          "CREATE TABLE character_stage_license(character_id INTEGER,stage_id TEXT,difficulty TEXT)",
          "CREATE TABLE character_inventory(character_id INTEGER,item_id TEXT,stack_count INTEGER,equipped INTEGER,"
              + "slot_index INTEGER)",
          "CREATE TABLE quest_category_zh(category TEXT PRIMARY KEY,zh TEXT)",
          "INSERT INTO game_character VALUES (1,15,10,0),(2,15,10,0),(3,15,10,0),(4,55,10,0)",
          "INSERT INTO ClassInfo VALUES ('10','WARRIOR','BASIC')",
          "INSERT INTO quest_category_zh VALUES ('STORY','Story')");
      for (int i = 1; i <= 3; i++) {
        execute(
            connection,
            "INSERT INTO character_quest_history VALUES(" + i + ",'prereq')",
            "INSERT INTO character_quest(character_id,quest_id,state) VALUES("
                + i
                + ",'ongoing','ACCEPTED')",
            "INSERT INTO character_stage_license VALUES(" + i + ",'LocalStage','NORMAL')",
            "INSERT INTO character_inventory VALUES(" + i + ",'fixture-token',2,0,0)",
            "INSERT INTO character_quest_reward_event VALUES("
                + i
                + ",'daily-done','COMPLETE','"
                + DailyGrants.businessDay()
                + "')");
      }
      installQuestRules(connection);
    }
  }

  private static List<String> listed(Database db) throws Exception {
    return read(db, "SELECT Id FROM Quest ORDER BY Id");
  }

  private static List<String> read(Database db, String sql) throws Exception {
    try (var connection = db.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery(sql)) {
      var result = new ArrayList<String>();
      while (rows.next()) {
        result.add(rows.getString(1));
      }

      return result;
    }
  }

  private static void questParity(Database db) throws Exception {
    fixtures(db);
    var original = new QuestRuntimeDao(db);
    var index = new QuestRuntimeDao(db, true);
    require(index.hasStageIndex(), "synthetic rules did not warm");
    int a = original.registerAvailable(1, listed(db));
    int b = index.registerStageAvailable(2, List.of(), true);
    var expected =
        List.of("any", "boundary", "class-valid", "history", "item-and-license", "repeat");
    var sql =
        "SELECT quest_id FROM character_quest WHERE state='AVAILABLE' AND character_id=%s ORDER BY quest_id";
    require(a == b && b == expected.size(), "insert counts changed");
    require(
        read(db, sql.formatted(1)).equals(expected) && read(db, sql.formatted(2)).equals(expected),
        "eligible ID set changed");
    require(
        index.registerStageAvailable(2, List.of(), true) == 0, "registration no longer idempotent");
    require(
        index.registerStageAvailable(
                3, List.of("specific-list-only", "specific-list-only", "future"), false)
            == 1,
        "explicit-list de-duplication/eligibility changed");
    require(
        index.registerStageAvailable(4, List.of(), true) == 224, "bulk registration lost a chunk");
    var chunkRows =
        read(
            db,
            "SELECT quest_id FROM character_quest WHERE character_id=4 "
                + "AND quest_id LIKE 'chunk-%' AND quest_type='Story' ORDER BY quest_id");
    require(chunkRows.size() == 220, "bulk registration changed seeded category values");
    require(
        index.registerStageAvailable(4, List.of(), true) == 0,
        "bulk registration is not idempotent");
    System.out.println(
        "quest_index_parity=6 explicit_dedup=true live_preconditions=true bulk_chunk_rows=220");
  }

  public static void main(String[] args) throws Exception {
    Path dbFile = Path.of(args[0]).resolve("phase4-synthetic.db");
    if (Files.exists(dbFile)) {
      throw new IllegalArgumentException("disposable fixture path already in use");
    }

    try (var db = new Database(dbFile.toString())) {
      questParity(db);
    }
    Path wal = dbFile.resolveSibling(dbFile.getFileName() + "-wal");
    require(
        !Files.exists(wal) || Files.size(wal) == 0,
        "WAL remained after all owned handles shut down");
    System.out.println("sqlite_wal_shutdown_clean=true");
  }

  private static void installQuestRules(Connection connection) throws Exception {
    insertRule(connection, "boundary", "STORY", "<Level value=\"(15,15)\"/>", true);
    insertRule(connection, "future", "STORY", "<Level value=\"(16,40)\"/>", true);
    insertRule(
        connection, "class-valid", "STORY", "<Classes><item value=\"WARRIOR\"/></Classes>", true);
    insertRule(
        connection, "class-other", "STORY", "<Classes><item value=\"OTHER\"/></Classes>", true);
    insertRule(
        connection,
        "history",
        "STORY",
        "<PrecedingQuests><item value=\"prereq\"/></PrecedingQuests>",
        true);
    insertRule(
        connection,
        "exclusive",
        "STORY",
        "<InacceptableQuests><item value=\"ongoing\"/></InacceptableQuests>",
        true);
    insertRule(
        connection,
        "any",
        "STORY",
        "<PrecedingQuestsTypeOr><item value=\"no\"/><item value=\"prereq\"/>"
            + "</PrecedingQuestsTypeOr>",
        true);
    insertRule(connection, "daily-done", "DAILY", "", true);
    insertRule(connection, "repeat", "REPEAT", "", true);
    insertRule(
        connection, "item-and-license", "STORY", INVENTORY_CONDITION + LICENSE_CONDITION, true);
    insertRule(connection, "no-authority", "STORY", "<Unsupported value=\"1\"/>", true);
    insertRule(connection, "specific-list-only", "STORY", "", false);
    for (int i = 0; i < 220; i++) {
      insertRule(connection, "chunk-" + i, "STORY", "<Level value=\"(55,55)\"/>", true);
    }
  }
}
