/* 【模块职责】验证 CreateNpcInfos 动态刷怪计划契约、孤立刷怪任务前置拦截与死锁诊断，以及召唤怪不变量。
 * 【上游入口与下游输出】创建隔离 SQLite 正式 schema 夹具，调用 QuestSceneDao、QuestRuntimeDao、QuestDao 与 QuestDeadlockDoctor。
 * 【线程模型与不变量】单线程隔离临时库运行，不接触真实存档，退出清理临时文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变动 CreateNpcInfos 解析或接取拦截后重跑本回归并保留正负对照。
 */

package org.jfzr.world.quest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.data.dao.QuestRuntimeDao;
import org.jfzr.data.dao.QuestSceneDao;

public final class QuestCreateNpcPlanRegression {
  private static final long ACCOUNT = 1L;
  private static final long OWNER = 101L;
  private static final String STAGE_A = "Stage_CreatePlan_A";
  private static final String STAGE_B = "Stage_CreatePlan_B";
  private static final String SECTOR_1 = "Sector01";
  private static final String SECTOR_2 = "Sector02";
  private static final int DIFF_NORMAL = 1;
  private static final int DIFF_HARD = 2;

  private QuestCreateNpcPlanRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("quest-create-npc-plan-");
    Path file = dir.resolve("regression.db");
    try (var db = new Database(file.toString())) {
      seedSchema(db);
      verifyDynamicSpawnsContract(db);
      verifyOrphanGuardAndDeadlockDiagnosis(db, file);
      verifyPositiveRegularSpawnControls(db, file);
      verifySummonInvariant(db, file);
      System.out.println("PASS QuestCreateNpcPlanRegression");
    } finally {
      Files.deleteIfExists(file);
      Files.deleteIfExists(dir.resolve("regression.db-wal"));
      Files.deleteIfExists(dir.resolve("regression.db-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void seedSchema(Database db) throws Exception {
    db.applySchema();
    try (var conn = db.open(); var sql = conn.createStatement()) {
      for (String resource : List.of("/gameplay_defaults.sql", "/quest_runtime_defaults.sql",
          "/progression_defaults.sql")) {
        applySqlResource(sql, resource);
      }
      sql.execute("ALTER TABLE character_quest ADD COLUMN quest_type TEXT");
      sql.execute("ALTER TABLE character_quest_history ADD COLUMN quest_type TEXT");
      sql.execute("CREATE TABLE ClassInfo(ClassType TEXT,Id TEXT,EquipCategories TEXT,DefaultQuest TEXT)");
      sql.execute("CREATE TABLE Quest(row_id INTEGER PRIMARY KEY,Id TEXT,Category TEXT,Level TEXT,"
          + "AcceptNpc TEXT,CompleteNpc TEXT,StageIds TEXT,src_file TEXT)");
      sql.execute("CREATE TABLE NpcCondition(row_id INTEGER PRIMARY KEY,_parent_table TEXT,"
          + "_parent_row_id TEXT,_ordinal TEXT,Type TEXT,Key TEXT,Value TEXT,ApprovedStages TEXT,"
          + "SummonNpcHuntingCount TEXT,src_file TEXT)");
      sql.execute("CREATE TABLE quest_category_zh(category TEXT PRIMARY KEY,zh TEXT)");
      sql.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT)");
      sql.execute("CREATE TABLE Sector(row_id INTEGER PRIMARY KEY,_parent_table TEXT,"
          + "_parent_row_id TEXT,_ordinal TEXT,Id TEXT)");
      sql.execute("CREATE TABLE PopInfo(row_id INTEGER PRIMARY KEY,_parent_table TEXT,"
          + "_parent_row_id TEXT,_ordinal TEXT,NpcId TEXT)");
      sql.execute("CREATE TABLE AdditionalNpcPopInfosType(row_id INTEGER PRIMARY KEY,"
          + "_parent_table TEXT,_parent_row_id TEXT)");
      sql.execute("CREATE TABLE AdditionalNpcPopInfo(row_id INTEGER PRIMARY KEY,"
          + "_parent_table TEXT,_parent_row_id TEXT)");
      sql.execute("CREATE TABLE PopGroupInfo(row_id INTEGER PRIMARY KEY,"
          + "_parent_table TEXT,_parent_row_id TEXT)");
      sql.execute("CREATE TABLE FixedNpc(row_id INTEGER PRIMARY KEY,_parent_table TEXT,"
          + "_parent_row_id TEXT,Id TEXT)");
      sql.execute("CREATE TABLE FixedNpcByQuest(row_id INTEGER PRIMARY KEY,_parent_table TEXT,"
          + "_parent_row_id TEXT,Visible TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,slot_key INTEGER,"
          + "slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER DEFAULT 0,"
          + "item_id TEXT,item_row_id INTEGER,grade TEXT,durability REAL,stack_count INTEGER,"
          + "equipped INTEGER DEFAULT 0,tab INTEGER,option_choice TEXT,expire_time TEXT)");
      seedBaselineData(conn, sql);
    }
  }

  private static void applySqlResource(Statement sql, String resource) throws Exception {
    try (var in = QuestCreateNpcPlanRegression.class.getResourceAsStream(resource)) {
      check(in != null, "Missing schema resource: " + resource);
      String text = new String(in.readAllBytes(), StandardCharsets.UTF_8)
          .replaceAll("(?m)^\\s*--.*$", "");
      for (String stmt : text.split(";")) {
        String trimmed = stmt.trim();
        if (!trimmed.isEmpty()) {
          sql.execute(trimmed);
        }
      }
    }
  }

  private static void seedBaselineData(Connection conn, Statement sql) throws Exception {
    sql.execute("INSERT INTO ClassInfo VALUES('1','WARRIOR','SWORD','')");
    sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'create-plan-qa','fixture')");
    sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,gold)"
        + " VALUES(101,1,0,'Hero',20,1,0)");
    sql.execute("INSERT INTO character_progression(character_id,skill_points) VALUES(101,0)");
    sql.execute("INSERT INTO quest_category_zh VALUES('MAIN','主线'),('SIDE','支线')");
    sql.execute("INSERT OR REPLACE INTO gameplay_setting VALUES('quest.max_accepted','20','test'),"
        + "('quest.batch_main_level_gap','1','test')");
    sql.execute("INSERT OR REPLACE INTO stage_difficulty_enum(name,wire_value,source)"
        + " VALUES('NORMAL',1,'test'),('HARD',2,'test')");
    sql.execute("INSERT INTO StageInfo VALUES(1,'" + STAGE_A + "'),(2,'" + STAGE_B + "')");
    sql.execute("INSERT INTO Sector VALUES(10,'StageInfo','1','0','" + SECTOR_1 + "'),"
        + "(11,'StageInfo','1','1','" + SECTOR_2 + "'),(20,'StageInfo','2','0','" + SECTOR_1 + "')");
    sql.execute("INSERT INTO PopInfo VALUES(100,'Sector','10','0','Npc_In_Pop')");
    sql.execute("INSERT INTO AdditionalNpcPopInfosType VALUES(200,'Sector','10')");
    sql.execute("INSERT INTO AdditionalNpcPopInfo VALUES(201,'AdditionalNpcPopInfosType','200')");
    sql.execute("INSERT INTO PopGroupInfo VALUES(202,'AdditionalNpcPopInfo','201')");
    sql.execute("INSERT INTO PopInfo VALUES(203,'PopGroupInfo','202','0','Npc_In_AdditionalPop')");
    sql.execute("INSERT INTO FixedNpcByQuest VALUES(300,'Sector','11','true'),"
        + "(301,'Sector','11','false')");
    sql.execute("INSERT INTO FixedNpc VALUES(310,'FixedNpcByQuest','300','Npc_In_FixedByQuest'),"
        + "(311,'FixedNpcByQuest','301','Npc_Orphan_HiddenFixed')");
    insertRules(conn);
  }

  private static void insertRules(Connection conn) throws Exception {
    insertQuest(conn, 1, "Q_PLAN_ACTIVE", "SIDE", 1, STAGE_A, "Npc_Plan_Mob",
        planQuestXml("Q_PLAN_ACTIVE"));
    insertQuest(conn, 2, "Q_ORPHAN", "SIDE", 1, STAGE_A, "Npc_Orphan_HiddenFixed",
        singleCreateQuestXml("Q_ORPHAN", "Npc_Orphan_HiddenFixed", STAGE_A, SECTOR_2, "NORMAL"));
    insertQuest(conn, 3, "Q_ORPHAN_SWITCH", "SIDE", 1, STAGE_A, "Npc_Orphan_Only",
        singleCreateQuestXml("Q_ORPHAN_SWITCH", "Npc_Orphan_Only", STAGE_A, SECTOR_1, "NORMAL"));
    insertQuest(conn, 4, "Q_POP_CONTROL", "SIDE", 1, STAGE_A, "Npc_In_Pop",
        singleCreateQuestXml("Q_POP_CONTROL", "Npc_In_Pop", STAGE_A, SECTOR_2, "NORMAL"));
    insertQuest(conn, 5, "Q_FIXED_CONTROL", "SIDE", 1, STAGE_A, "Npc_In_FixedByQuest",
        singleCreateQuestXml("Q_FIXED_CONTROL", "Npc_In_FixedByQuest", STAGE_A, SECTOR_2, "NORMAL"));
    insertQuest(conn, 6, "Q_ADD_POP_CONTROL", "SIDE", 1, STAGE_A, "Npc_In_AdditionalPop",
        singleCreateQuestXml("Q_ADD_POP_CONTROL", "Npc_In_AdditionalPop", STAGE_A, SECTOR_1, "NORMAL"));
    insertSummonQuest(conn, 7, "Q_SUMMON", STAGE_A);
  }

  private static void insertQuest(Connection conn, long rowId, String questId, String category,
      int level, String stage, String npcId, String xml) throws Exception {
    try (var q = conn.prepareStatement("INSERT INTO Quest VALUES(?,?,?,?,?,?,?,?)");
        var n = conn.prepareStatement("INSERT INTO NpcCondition VALUES(?,?,?,?,?,?,?,?,?,?)");
        var r = conn.prepareStatement("INSERT INTO quest_rule_definition VALUES(?,?,?,?,?)")) {
      q.setLong(1, rowId);
      q.setString(2, questId);
      q.setString(3, category);
      q.setString(4, Integer.toString(level));
      q.setString(5, "AcceptNpc");
      q.setString(6, "CompleteNpc");
      q.setString(7, stage);
      q.setString(8, "Quest/Quest_CN.xml");
      q.executeUpdate();
      n.setLong(1, rowId * 10);
      n.setString(2, "Quest");
      n.setString(3, Long.toString(rowId));
      n.setString(4, "0");
      n.setString(5, "ID");
      n.setString(6, npcId);
      n.setString(7, "1");
      n.setString(8, stage);
      n.setString(9, null);
      n.setString(10, "Quest/Quest_CN.xml");
      n.executeUpdate();
      r.setString(1, questId);
      r.setString(2, category);
      r.setInt(3, level);
      r.setString(4, xml);
      r.setString(5, "Quest/Quest_CN.xml");
      r.executeUpdate();
    }
  }

  private static void insertSummonQuest(Connection conn, long rowId, String questId, String stage)
      throws Exception {
    String xml = """
        <item type="Apple::StaticDatabase::Quest::QuestInfo">
          <Id type="wstring" value="%s"/>
          <Category type="wstring" value="SIDE"/>
          <Level type="uint32" value="1"/>
          <StageIds type="array"><item type="wstring" value="%s"/></StageIds>
          <AcceptCondition type="Apple::StaticDatabase::Quest::Condition::AcceptCondition"/>
          <CompleteCondition type="Apple::StaticDatabase::Quest::Condition::CompleteCondition">
            <NpcConditions type="array">
              <item type="Apple::StaticDatabase::Quest::Condition::NpcCondition">
                <SummonNpcHuntingCount type="uint32" value="3"/>
                <ApprovedStages type="array"><item type="wstring" value="%s"/></ApprovedStages>
              </item>
            </NpcConditions>
          </CompleteCondition>
          <AcceptReward type="Apple::StaticDatabase::Quest::Reward::RewardInfo"/>
          <CompleteReward type="Apple::StaticDatabase::Quest::Reward::RewardInfo"/>
        </item>
        """.formatted(questId, stage, stage);
    try (var q = conn.prepareStatement("INSERT INTO Quest VALUES(?,?,?,?,?,?,?,?)");
        var n = conn.prepareStatement("INSERT INTO NpcCondition VALUES(?,?,?,?,?,?,?,?,?,?)");
        var r = conn.prepareStatement("INSERT INTO quest_rule_definition VALUES(?,?,?,?,?)")) {
      q.setLong(1, rowId);
      q.setString(2, questId);
      q.setString(3, "SIDE");
      q.setString(4, "1");
      q.setString(5, "AcceptNpc");
      q.setString(6, "CompleteNpc");
      q.setString(7, stage);
      q.setString(8, "Quest/Quest_CN.xml");
      q.executeUpdate();
      n.setLong(1, rowId * 10);
      n.setString(2, "Quest");
      n.setString(3, Long.toString(rowId));
      n.setString(4, "0");
      n.setString(5, null);
      n.setString(6, null);
      n.setString(7, null);
      n.setString(8, stage);
      n.setString(9, "3");
      n.setString(10, "Quest/Quest_CN.xml");
      n.executeUpdate();
      r.setString(1, questId);
      r.setString(2, "SIDE");
      r.setInt(3, 1);
      r.setString(4, xml);
      r.setString(5, "Quest/Quest_CN.xml");
      r.executeUpdate();
    }
  }

  private static String planQuestXml(String questId) {
    return """
        <item type="Apple::StaticDatabase::Quest::QuestInfo">
          <Id type="wstring" value="%s"/>
          <Category type="wstring" value="SIDE"/>
          <Level type="uint32" value="1"/>
          <StageIds type="array"><item type="wstring" value="%s"/></StageIds>
          <AcceptCondition type="Apple::StaticDatabase::Quest::Condition::AcceptCondition"/>
          <CompleteCondition type="Apple::StaticDatabase::Quest::Condition::CompleteCondition">
            <MinimumDifficulty type="wstring" value="HARD"/>
            <NpcConditions type="array">
              <item type="Apple::StaticDatabase::Quest::Condition::NpcCondition">
                <Type type="NpcConditionType" value="ID"/>
                <Key type="wstring" value="Npc_Plan_Mob"/>
                <Value type="uint32" value="1"/>
                <ApprovedStages type="array"><item type="wstring" value="%s"/></ApprovedStages>
              </item>
            </NpcConditions>
          </CompleteCondition>
          <CreateNpcInfos type="array">
            <item type="Apple::StaticDatabase::Quest::CreateNpcInfo">
              <SectorInfo type="Apple::StaticDatabase::Quest::SectorInfo">
                <StageId type="wstring" value="%s"/>
                <SectorId type="wstring" value="%s"/>
                <Difficulty type="wstring" value="HARD"/>
              </SectorInfo>
              <CreateNpcs type="array">
                <item type="Apple::StaticDatabase::Quest::CreateNpc">
                  <NpcId type="wstring" value="Npc_Plan_Mob"/>
                  <Position type="vector3" value="(12.5, 3.0, -4.5)"/>
                  <Direction type="vector3" value="(0.0, 0.0, -1.0)"/>
                  <Scale type="vector3" value="(1.5, 1.5, 1.5)"/>
                </item>
                <item type="Apple::StaticDatabase::Quest::CreateNpc">
                  <NpcId type="wstring" value="Npc_Bad_Vec"/>
                  <Position type="vector3" value="(NaN, 0.0, 0.0)"/>
                </item>
              </CreateNpcs>
              <CreateMiscs type="array">
                <item type="Apple::StaticDatabase::Quest::CreateMisc">
                  <NpcId type="wstring" value="Misc_Plan_Crate"/>
                  <Position type="vector2" value="(8.0, 16.0)"/>
                </item>
              </CreateMiscs>
            </item>
          </CreateNpcInfos>
          <AcceptReward type="Apple::StaticDatabase::Quest::Reward::RewardInfo"/>
          <CompleteReward type="Apple::StaticDatabase::Quest::Reward::RewardInfo"/>
        </item>
        """.formatted(questId, STAGE_A, STAGE_A, STAGE_A, SECTOR_2);
  }

  private static String singleCreateQuestXml(
      String questId, String npcId, String stage, String sector, String difficulty) {
    return """
        <item type="Apple::StaticDatabase::Quest::QuestInfo">
          <Id type="wstring" value="%s"/>
          <Category type="wstring" value="SIDE"/>
          <Level type="uint32" value="1"/>
          <StageIds type="array"><item type="wstring" value="%s"/></StageIds>
          <AcceptCondition type="Apple::StaticDatabase::Quest::Condition::AcceptCondition"/>
          <CompleteCondition type="Apple::StaticDatabase::Quest::Condition::CompleteCondition">
            <NpcConditions type="array">
              <item type="Apple::StaticDatabase::Quest::Condition::NpcCondition">
                <Type type="NpcConditionType" value="ID"/>
                <Key type="wstring" value="%s"/>
                <Value type="uint32" value="1"/>
                <ApprovedStages type="array"><item type="wstring" value="%s"/></ApprovedStages>
              </item>
            </NpcConditions>
          </CompleteCondition>
          <CreateNpcInfos type="array">
            <item type="Apple::StaticDatabase::Quest::CreateNpcInfo">
              <SectorInfo type="Apple::StaticDatabase::Quest::SectorInfo">
                <StageId type="wstring" value="%s"/>
                <SectorId type="wstring" value="%s"/>
                <Difficulty type="wstring" value="%s"/>
              </SectorInfo>
              <CreateNpcs type="array">
                <item type="Apple::StaticDatabase::Quest::CreateNpc">
                  <NpcId type="wstring" value="%s"/>
                  <Position type="vector3" value="(10.0, 0.0, 20.0)"/>
                  <Direction type="vector3" value="(0.0, 0.0, 1.0)"/>
                  <Scale type="vector3" value="(1.0, 1.0, 1.0)"/>
                </item>
              </CreateNpcs>
            </item>
          </CreateNpcInfos>
          <AcceptReward type="Apple::StaticDatabase::Quest::Reward::RewardInfo"/>
          <CompleteReward type="Apple::StaticDatabase::Quest::Reward::RewardInfo"/>
        </item>
        """.formatted(questId, stage, npcId, stage, stage, sector, difficulty, npcId);
  }

  private static void verifyDynamicSpawnsContract(Database db) throws Exception {
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("INSERT INTO character_quest(character_id,quest_id,state,state_num)"
          + " VALUES(101,'Q_PLAN_ACTIVE','ACCEPTED',3)");
      sql.execute("INSERT INTO character_quest_objective VALUES"
          + "(101,'Q_PLAN_ACTIVE','ID','Npc_Plan_Mob',1,1,'" + STAGE_A + "')");
    }
    var sceneDao = new QuestSceneDao(db);
    List<QuestSceneDao.DynamicSpawn> spawns =
        sceneDao.dynamicSpawns(OWNER, STAGE_A, SECTOR_2, DIFF_HARD);
    check(spawns.size() == 2, "Expected 1 NPC + 1 MISC spawn, got: " + spawns);
    QuestSceneDao.DynamicSpawn npc = spawns.get(0);
    check("Q_PLAN_ACTIVE".equals(npc.questId()) && "NPC".equals(npc.kind())
        && "Npc_Plan_Mob".equals(npc.npcId()) && STAGE_A.equals(npc.stageId())
        && SECTOR_2.equals(npc.sectorId()), "Unexpected NPC spawn identity: " + npc);
    check(npc.x() == 12.5f && npc.y() == 3.0f && npc.z() == -4.5f
        && npc.dx() == 0.0f && npc.dy() == 0.0f && npc.dz() == -1.0f
        && npc.sx() == 1.5f && npc.sy() == 1.5f && npc.sz() == 1.5f,
        "Unexpected NPC spawn vectors: " + npc);
    QuestSceneDao.DynamicSpawn misc = spawns.get(1);
    check("MISC".equals(misc.kind()) && "Misc_Plan_Crate".equals(misc.npcId())
        && misc.x() == 8.0f && misc.y() == 0.0f && misc.z() == 16.0f
        && misc.dz() == 1.0f && misc.sx() == 1.0f && misc.sy() == 1.0f && misc.sz() == 1.0f,
        "Unexpected MISC spawn: " + misc);
    check(sceneDao.dynamicSpawns(OWNER, STAGE_A, SECTOR_2, DIFF_NORMAL).isEmpty(),
        "Wrong difficulty must return empty");
    check(sceneDao.dynamicSpawns(OWNER, STAGE_A, SECTOR_1, DIFF_HARD).isEmpty(),
        "Wrong sector must return empty");
    check(sceneDao.dynamicSpawns(OWNER, STAGE_B, SECTOR_2, DIFF_HARD).isEmpty(),
        "Wrong stage must return empty");
    check(sceneDao.targetSectors(OWNER, STAGE_A, DIFF_HARD).equals(List.of(SECTOR_2)),
        "targetSectors must match CreateNpcInfos sector");
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("UPDATE character_quest_objective SET remaining_count=0"
          + " WHERE character_id=101 AND quest_id='Q_PLAN_ACTIVE'");
    }
    check(sceneDao.dynamicSpawns(OWNER, STAGE_A, SECTOR_2, DIFF_HARD).isEmpty(),
        "Completed objective must stop emitting dynamic spawns");
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("DELETE FROM character_quest_objective WHERE character_id=101");
      sql.execute("DELETE FROM character_quest WHERE character_id=101");
    }
  }

  private static void verifyOrphanGuardAndDeadlockDiagnosis(Database db, Path file)
      throws Exception {
    var runtime = new QuestRuntimeDao(db);
    var questDao = new QuestDao(db);
    var refused = runtime.accept(OWNER, "Q_ORPHAN");
    check(!refused.ok() && !refused.changed()
        && "ACCEPT_CONDITION_UNSUPPORTED|CreateNpcInfos".equals(refused.code()),
        "Expected orphan CreateNpcInfos rejection, got: " + refused.code());
    check(questDao.stateOf(OWNER, "Q_ORPHAN") == null, "Rejected quest must not be persisted");
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("INSERT INTO character_quest(character_id,quest_id,state,state_num)"
          + " VALUES(101,'Q_ORPHAN','ACCEPTED',3)");
    }
    var report = QuestDeadlockDoctor.inspect(file, ACCOUNT, OWNER);
    long diagnosed = report.findings().stream()
        .filter(f -> f.code() == QuestDeadlockDoctor.Code.UNSPAWNED_CREATE_NPC_OBJECTIVE
            && "Q_ORPHAN".equals(f.quest())
            && ("CreateNpcInfos=Npc_Orphan_HiddenFixed;ApprovedStages=" + STAGE_A)
                .equals(f.requirement()))
        .count();
    check(diagnosed == 1, "Expected UNSPAWNED_CREATE_NPC_OBJECTIVE finding: " + report.findings());
    System.setProperty(QuestCreateNpcGuard.ENABLED_PROPERTY, "true");
    try {
      var allowed = runtime.accept(OWNER, "Q_ORPHAN_SWITCH");
      check(allowed.ok() && allowed.changed(), "Rank 2 switch should allow acceptance");
      var switchedReport = QuestDeadlockDoctor.inspect(file, ACCOUNT, OWNER);
      check(switchedReport.findings().stream()
          .noneMatch(f -> f.code() == QuestDeadlockDoctor.Code.UNSPAWNED_CREATE_NPC_OBJECTIVE),
          "Rank 2 switch should clear UNSPAWNED_CREATE_NPC_OBJECTIVE");
    } finally {
      System.clearProperty(QuestCreateNpcGuard.ENABLED_PROPERTY);
    }
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("DELETE FROM character_quest_objective WHERE character_id=101");
      sql.execute("DELETE FROM character_quest WHERE character_id=101");
    }
  }

  private static void verifyPositiveRegularSpawnControls(Database db, Path file) throws Exception {
    var runtime = new QuestRuntimeDao(db);
    var sceneDao = new QuestSceneDao(db);
    var popAccept = runtime.accept(OWNER, "Q_POP_CONTROL");
    check(popAccept.ok() && popAccept.changed(), "PopInfo control must be accepted");
    var fixedAccept = runtime.accept(OWNER, "Q_FIXED_CONTROL");
    check(fixedAccept.ok() && fixedAccept.changed(), "FixedNpcByQuest control must be accepted");
    var addPopAccept = runtime.accept(OWNER, "Q_ADD_POP_CONTROL");
    check(addPopAccept.ok() && addPopAccept.changed(), "AdditionalPop control must be accepted");
    List<String> sectors = sceneDao.targetSectors(OWNER, STAGE_A, DIFF_NORMAL);
    check(sectors.equals(List.of(SECTOR_1, SECTOR_2)),
        "Control quests must highlight target sectors: " + sectors);
    var report = QuestDeadlockDoctor.inspect(file, ACCOUNT, OWNER);
    check(report.findings().stream()
        .noneMatch(f -> f.code() == QuestDeadlockDoctor.Code.UNSPAWNED_CREATE_NPC_OBJECTIVE),
        "Regular spawn controls must not trigger UNSPAWNED_CREATE_NPC_OBJECTIVE");
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("DELETE FROM character_quest_objective WHERE character_id=101");
      sql.execute("DELETE FROM character_quest WHERE character_id=101");
    }
  }

  private static void verifySummonInvariant(Database db, Path file) throws Exception {
    var runtime = new QuestRuntimeDao(db);
    var questDao = new QuestDao(db);
    var refused = runtime.accept(OWNER, "Q_SUMMON");
    check(!refused.ok()
        && "ACCEPT_CONDITION_UNSUPPORTED|SummonNpcHuntingCount".equals(refused.code()),
        "Summon quest rejection regressed: " + refused.code());
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("INSERT INTO character_quest(character_id,quest_id,state,state_num)"
          + " VALUES(101,'Q_SUMMON','ACCEPTED',3)");
    }
    check(!questDao.recordKill(OWNER, "Q_SUMMON", STAGE_A, "Npc_In_Pop"),
        "Ordinary kill must not satisfy summon quest");
    var report = QuestDeadlockDoctor.inspect(file, ACCOUNT, OWNER);
    check(report.findings().stream()
        .anyMatch(f -> f.code() == QuestDeadlockDoctor.Code.UNSUPPORTED_SUMMON_OBJECTIVE
            && "Q_SUMMON".equals(f.quest())),
        "Missing UNSUPPORTED_SUMMON_OBJECTIVE diagnosis");
  }

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
