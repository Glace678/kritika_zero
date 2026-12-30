// 【模块职责】隔离 SQLite 回归验证空 approved_stages 的 fail-closed 拒绝与 XML 权威关卡校验/回填。
// 【上游入口与下游输出】直接调用 QuestSceneDao、QuestDao 与 QuestNpcScope，不连接客户端或真实存档。
// 【线程模型与不变量】单 JVM 临时 SQLite 文件；空关卡永不通配，合法关卡按 XML 权威值校验并原子回填。
// 【安全修改指南（供人类与轻量 AI 阅读）】覆盖空值拒绝、错图拦截、合法回填、单关继承、缺规则与同键多目标。
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import org.jfzr.data.Database;

public final class QuestBlankApprovedStagesRegression {
  private static final long CHAR_ID = 101L;

  public static void main(String[] args) throws Exception {
    verifyApprovedSemantics();
    Path tempDir = Files.createTempDirectory("quest-blank-stages-reg-");
    Path dbPath = tempDir.resolve("fixture.db");
    try (var db = new Database(dbPath.toString())) {
      db.applySchema();
      seedBaseSchema(db);
      verifyBlankKillWithExplicitXml(db);
      verifyBlankKillWithSingleStageInheritance(db);
      verifyMissingXmlApprovedStagesRejected(db);
      verifyMissingRuleFailClosed(db);
      verifyDuplicateConditionKeyBackfillIsolation(db);
      verifySceneSceneryAndTargetSectors(db);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir);
    }
    System.out.println("PASS: QuestBlankApprovedStagesRegression");
  }

  private static void verifyApprovedSemantics() {
    check(!QuestSceneDao.approved("", "STAGE_WRONG_MAP"), "empty approved_stages must return false");
    check(!QuestSceneDao.approved(null, "STAGE_WRONG_MAP"), "null approved_stages must return false");
    check(!QuestSceneDao.approved("   ", "STAGE_A"), "blank approved_stages must return false");
    check(!QuestSceneDao.approved("STAGE_A", ""), "empty input stage must return false");
    check(!QuestSceneDao.approved("STAGE_A", null), "null input stage must return false");
    check(!QuestSceneDao.approved("STAGE_A", "   "), "blank input stage must return false");
    check(!QuestSceneDao.approved("STAGE_A|STAGE_B", "STAGE_A|STAGE_B"), "pipe input must return false");
    check(!QuestSceneDao.approved("STAGE_A_EXT", "STAGE_A"), "prefix must not match");
    check(QuestSceneDao.approved("STAGE_A", "STAGE_A"), "exact single stage must match");
    check(QuestSceneDao.approved("STAGE_A|STAGE_B", "STAGE_B"), "exact multi stage must match");
    check(QuestSceneDao.approved("|STAGE_A|", "STAGE_A"), "non-empty segment must match");
  }

  private static void seedBaseSchema(Database db) throws Exception {
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY,"
          + "category TEXT NOT NULL,level INTEGER NOT NULL,definition_xml TEXT NOT NULL,source TEXT NOT NULL)");
      sql.execute("CREATE TABLE IF NOT EXISTS character_quest_counter(character_id INTEGER NOT NULL,"
          + "quest_id TEXT NOT NULL,kind TEXT NOT NULL,target TEXT NOT NULL,"
          + "required_count INTEGER NOT NULL,remaining_count INTEGER NOT NULL,"
          + "PRIMARY KEY(character_id,quest_id,kind,target))");
      sql.execute("CREATE TABLE IF NOT EXISTS character_quest_reward_event(character_id INTEGER NOT NULL,"
          + "quest_id TEXT NOT NULL,event TEXT NOT NULL,cycle TEXT NOT NULL,"
          + "selected_item TEXT NOT NULL DEFAULT '',created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,"
          + "PRIMARY KEY(character_id,quest_id,event,cycle))");
      sql.execute("CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY,Id TEXT,"
          + "Category TEXT,src_file TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY,"
          + "ClassType TEXT,DefaultQuest TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY,_parent_table TEXT,"
          + "_parent_row_id TEXT,_ordinal TEXT,Id TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS PopInfo(row_id INTEGER PRIMARY KEY,_parent_table TEXT,"
          + "_parent_row_id TEXT,_ordinal TEXT,NpcId TEXT,TeamId TEXT,DefaultActionId TEXT,"
          + "LocationId TEXT,Position TEXT,Direction TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS Npc(row_id INTEGER PRIMARY KEY,Id TEXT,RaceId TEXT,"
          + "DefaultActionId TEXT,Scale TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS AdditionalNpcPopInfosType(row_id INTEGER PRIMARY KEY,"
          + "_parent_table TEXT,_parent_row_id TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS AdditionalNpcPopInfo(row_id INTEGER PRIMARY KEY,"
          + "_parent_table TEXT,_parent_row_id TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS PopGroupInfo(row_id INTEGER PRIMARY KEY,"
          + "_parent_table TEXT,_parent_row_id TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS FixedNpc(row_id INTEGER PRIMARY KEY,"
          + "_parent_table TEXT,_parent_row_id TEXT,Id TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS FixedNpcByQuest(row_id INTEGER PRIMARY KEY,"
          + "_parent_table TEXT,_parent_row_id TEXT,Visible TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY,wire_value INTEGER)");
      sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'reg','hash')");
      sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) "
          + "VALUES(101,1,0,'RegHero',1,10)");
      sql.execute("INSERT OR IGNORE INTO StageInfo VALUES(1,'STAGE_A'),(2,'STAGE_WRONG_MAP')");
      sql.execute("INSERT OR IGNORE INTO Sector VALUES"
          + "(10,'StageInfo','1','0','SEC_A'),(20,'StageInfo','2','0','SEC_WRONG')");
      sql.execute("INSERT OR IGNORE INTO PopInfo VALUES"
          + "(100,'Sector','10','0','MOB_SCENE','MISC','ACT','LOC','(1,2)','(0,1,0)'),"
          + "(200,'Sector','20','0','MOB_SCENE','MISC','ACT','LOC','(1,2)','(0,1,0)')");
      sql.execute("INSERT OR IGNORE INTO Npc VALUES"
          + "(1,'MOB_SCENE','Destructibleobject','ACT','(1,1,1)')");
    }
  }

  private static void verifyBlankKillWithExplicitXml(Database db) throws Exception {
    var dao = new QuestDao(db);
    String quest = "Q_EXPLICIT_STAGE";
    String xml = questXml(List.of("STAGE_A"),
        npcCondition("ID", "MOB_EXPLICIT", 2, List.of("STAGE_A")));
    insertQuestAndObjective(db, quest, xml, "MOB_EXPLICIT", 2, 2, "");

    check(!dao.recordKill(CHAR_ID, quest, "STAGE_WRONG_MAP", "MOB_EXPLICIT"),
        "wrong stage must be rejected for blank approved_stages");
    assertObjective(db, quest, "MOB_EXPLICIT", 2, "");

    check(dao.recordKill(CHAR_ID, quest, "STAGE_A", "MOB_EXPLICIT"),
        "legal stage must succeed and backfill blank approved_stages");
    assertObjective(db, quest, "MOB_EXPLICIT", 1, "STAGE_A");

    check(!dao.recordKill(CHAR_ID, quest, "STAGE_WRONG_MAP", "MOB_EXPLICIT"),
        "wrong stage must remain rejected after backfill");
    assertObjective(db, quest, "MOB_EXPLICIT", 1, "STAGE_A");
  }

  private static void verifyBlankKillWithSingleStageInheritance(Database db) throws Exception {
    var dao = new QuestDao(db);
    String quest = "Q_INHERIT_STAGE";
    String xml = questXml(List.of("STAGE_INHERIT"),
        npcConditionOmittedStages("ID", "MOB_INHERIT", 2));
    insertQuestAndObjective(db, quest, xml, "MOB_INHERIT", 2, 2, "");

    check(!dao.recordKill(CHAR_ID, quest, "STAGE_WRONG_MAP", "MOB_INHERIT"),
        "wrong stage must be rejected for inherited single stage");
    assertObjective(db, quest, "MOB_INHERIT", 2, "");

    check(dao.recordKill(CHAR_ID, quest, "STAGE_INHERIT", "MOB_INHERIT"),
        "inherited single stage must succeed and backfill");
    assertObjective(db, quest, "MOB_INHERIT", 1, "STAGE_INHERIT");
  }

  private static void verifyMissingXmlApprovedStagesRejected(Database db) throws Exception {
    var dao = new QuestDao(db);
    String qEmptyArray = "Q_EMPTY_ARRAY";
    String xmlEmpty = questXml(List.of("STAGE_A"),
        npcCondition("ID", "MOB_EMPTY", 1, List.of()));
    insertQuestAndObjective(db, qEmptyArray, xmlEmpty, "MOB_EMPTY", 1, 1, "");
    check(!dao.recordKill(CHAR_ID, qEmptyArray, "STAGE_A", "MOB_EMPTY"),
        "explicit empty ApprovedStages must reject every stage");
    assertObjective(db, qEmptyArray, "MOB_EMPTY", 1, "");

    String qMultiRoot = "Q_MULTI_ROOT_NO_STAGE";
    String xmlMulti = questXml(List.of("STAGE_A", "STAGE_B"),
        npcConditionOmittedStages("ID", "MOB_MULTI", 1));
    insertQuestAndObjective(db, qMultiRoot, xmlMulti, "MOB_MULTI", 1, 1, "");
    check(!dao.recordKill(CHAR_ID, qMultiRoot, "STAGE_A", "MOB_MULTI"),
        "omitted ApprovedStages with multiple root StageIds must reject every stage");
    assertObjective(db, qMultiRoot, "MOB_MULTI", 1, "");
  }

  private static void verifyMissingRuleFailClosed(Database db) throws Exception {
    var dao = new QuestDao(db);
    String quest = "Q_NO_RULE";
    insertQuestAndObjective(db, quest, null, "MOB_NORULE", 2, 2, "");

    check(!dao.recordKill(CHAR_ID, quest, "STAGE_A", "MOB_NORULE"),
        "missing XML rule with blank approved_stages must fail closed");
    assertObjective(db, quest, "MOB_NORULE", 2, "");

    String questValidDb = "Q_NO_RULE_VALID_DB";
    insertQuestAndObjective(db, questValidDb, null, "MOB_VALID_DB", 2, 2, "STAGE_A");
    check(dao.recordKill(CHAR_ID, questValidDb, "STAGE_A", "MOB_VALID_DB"),
        "existing non-blank approved_stages must remain functional");
    assertObjective(db, questValidDb, "MOB_VALID_DB", 1, "STAGE_A");
  }

  private static void verifyDuplicateConditionKeyBackfillIsolation(Database db) throws Exception {
    var dao = new QuestDao(db);
    String quest = "Q_DUP_KEY";
    String xml = questXml(List.of("STAGE_A", "STAGE_B"),
        npcCondition("ID", "MOB_DUP", 3, List.of("STAGE_A"))
            + npcCondition("ID", "MOB_DUP", 5, List.of("STAGE_B")));
    insertQuestAndObjective(db, quest, xml, "MOB_DUP", 5, 5, "");

    check(!dao.recordKill(CHAR_ID, quest, "STAGE_A", "MOB_DUP"),
        "kill for STAGE_A (required=3) must not backfill or decrement STAGE_B row (required=5)");
    assertObjective(db, quest, "MOB_DUP", 5, "");

    check(dao.recordKill(CHAR_ID, quest, "STAGE_B", "MOB_DUP"),
        "kill for STAGE_B (required=5) must match and backfill STAGE_B row");
    assertObjective(db, quest, "MOB_DUP", 4, "STAGE_B");
  }

  private static void verifySceneSceneryAndTargetSectors(Database db) throws Exception {
    clearActiveQuests(db);
    var sceneDao = new QuestSceneDao(db);
    String quest = "Q_SCENE_BLANK";
    String xml = questXml(List.of("STAGE_A"),
        npcCondition("ID", "MOB_SCENE", 1, List.of("STAGE_A")));
    insertQuestAndObjective(db, quest, xml, "MOB_SCENE", 1, 1, "");

    check(sceneDao.scenery(CHAR_ID, "STAGE_WRONG_MAP", "SEC_WRONG", 0, 1) == null,
        "scenery must not match blank approved_stages in wrong stage");
    check(sceneDao.scenery(CHAR_ID, "STAGE_A", "SEC_A", 0, 1) != null,
        "scenery must match blank approved_stages in XML authoritative stage");
    check(sceneDao.targetSectors(CHAR_ID, "STAGE_WRONG_MAP", 1).isEmpty(),
        "targetSectors must not match blank approved_stages in wrong stage");
    check(sceneDao.targetSectors(CHAR_ID, "STAGE_A", 1).equals(List.of("SEC_A")),
        "targetSectors must match blank approved_stages in XML authoritative stage");

    clearActiveQuests(db);
    String qNoStage = "Q_SCENE_NO_STAGE";
    String xmlNoStage = questXml(List.of("STAGE_A"),
        npcCondition("ID", "MOB_SCENE", 1, List.of()));
    insertQuestAndObjective(db, qNoStage, xmlNoStage, "MOB_SCENE", 1, 1, "");
    check(sceneDao.scenery(CHAR_ID, "STAGE_A", "SEC_A", 0, 1) == null,
        "scenery must fail closed when XML lacks valid ApprovedStages");
    check(sceneDao.targetSectors(CHAR_ID, "STAGE_A", 1).isEmpty(),
        "targetSectors must fail closed when XML lacks valid ApprovedStages");
  }

  private static void clearActiveQuests(Database db) throws Exception {
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("DELETE FROM character_quest_objective");
      sql.execute("DELETE FROM character_quest");
    }
  }

  private static void insertQuestAndObjective(Database db, String quest, String xml,
      String key, int required, int remaining, String approvedStages) throws Exception {
    try (var conn = db.open()) {
      if (xml != null) {
        try (var ps = conn.prepareStatement(
            "INSERT OR REPLACE INTO quest_rule_definition(quest_id,category,level,definition_xml,source) "
                + "VALUES(?,'MAIN',1,?,'Quest/Quest_CN.xml')")) {
          ps.setString(1, quest);
          ps.setString(2, xml);
          ps.executeUpdate();
        }
      }
      try (var ps = conn.prepareStatement(
          "INSERT OR REPLACE INTO character_quest(character_id,quest_id,state,state_num,source) "
              + "VALUES(?,?,'ACCEPTED',3,'test')")) {
        ps.setLong(1, CHAR_ID);
        ps.setString(2, quest);
        ps.executeUpdate();
      }
      try (var ps = conn.prepareStatement(
          "INSERT OR REPLACE INTO character_quest_objective VALUES(?,?,'ID',?,?,?,?)")) {
        ps.setLong(1, CHAR_ID);
        ps.setString(2, quest);
        ps.setString(3, key);
        ps.setInt(4, required);
        ps.setInt(5, remaining);
        ps.setString(6, approvedStages);
        ps.executeUpdate();
      }
    }
  }

  private static void assertObjective(Database db, String quest, String key,
      int expectedRemaining, String expectedStages) throws Exception {
    try (var conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT remaining_count,approved_stages FROM character_quest_objective "
                + "WHERE character_id=? AND quest_id=? AND condition_type='ID' AND condition_key=?")) {
      ps.setLong(1, CHAR_ID);
      ps.setString(2, quest);
      ps.setString(3, key);
      try (var rows = ps.executeQuery()) {
        check(rows.next(), "missing objective row for " + quest + "/" + key);
        int rem = rows.getInt(1);
        String stages = rows.getString(2);
        check(rem == expectedRemaining, quest + "/" + key + " remaining=" + rem + " expected=" + expectedRemaining);
        check(expectedStages.equals(stages), quest + "/" + key + " stages=" + stages + " expected=" + expectedStages);
      }
    }
  }

  private static String questXml(List<String> stageIds, String npcItemsXml) {
    var sb = new StringBuilder("<Quest type=\"Quest\"><StageIds type=\"array\">");
    for (String stage : stageIds) {
      sb.append("<item type=\"wstring\" value=\"").append(stage).append("\"/>");
    }
    sb.append("</StageIds><CompleteCondition type=\"CompleteCondition\"><NpcConditions type=\"array\">")
        .append(npcItemsXml)
        .append("</NpcConditions></CompleteCondition></Quest>");
    return sb.toString();
  }

  private static String npcCondition(String type, String key, int value, List<String> stages) {
    var sb = new StringBuilder(
        "<item type=\"Apple::StaticDatabase::Quest::Condition::NpcCondition\">"
            + "<Type type=\"NpcConditionType\" value=\"").append(type).append("\"/>"
        + "<Key type=\"wstring\" value=\"").append(key).append("\"/>"
        + "<Value type=\"uint32\" value=\"").append(value).append("\"/>"
        + "<ApprovedStages type=\"array\">");
    for (String stage : stages) {
      sb.append("<item type=\"wstring\" value=\"").append(stage).append("\"/>");
    }
    sb.append("</ApprovedStages></item>");
    return sb.toString();
  }

  private static String npcConditionOmittedStages(String type, String key, int value) {
    return "<item type=\"Apple::StaticDatabase::Quest::Condition::NpcCondition\">"
        + "<Type type=\"NpcConditionType\" value=\"" + type + "\"/>"
        + "<Key type=\"wstring\" value=\"" + key + "\"/>"
        + "<Value type=\"uint32\" value=\"" + value + "\"/>"
        + "</item>";
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
