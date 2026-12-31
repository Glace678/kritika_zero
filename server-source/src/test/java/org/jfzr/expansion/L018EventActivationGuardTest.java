/* 【模块职责】在隔离 SQLite 上验证 L018EventQuestActivationGuard 对 0x1B6D 的前置拓扑、空间半径与幂等防重放校验。
 * 【上游入口与下游输出】创建临时 Database 与只读规则/场景夹具，调用 L018EventQuestActivationGuard 并核对返回码与 p12_progression_state。
 * 【线程模型与不变量】单测独占临时库并在结束时清理；不读取真实存档，严格验证拒绝路径零落库副作用。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 server-source/build.py 后编译并执行 org.jfzr.expansion.L018EventActivationGuardTest。
 */

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l018.L018ActivationResult;
import org.jfzr.expansion.l018.L018ActivationResult.ErrorCode;
import org.jfzr.expansion.l018.L018EventQuestActivationGuard;
import org.jfzr.session.Session;

public final class L018EventActivationGuardTest {
  private final Database db;
  private final P12WaveStateDao stateDao;
  private int assertions;

  private L018EventActivationGuardTest(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    initFixtures(db);
    this.stateDao = new P12WaveStateDao(db);
  }

  public static void main(String[] args) throws Exception {
    Path dbFile = Files.createTempFile("l018-event-guard-", ".db");
    try (Database database = new Database(dbFile.toString())) {
      L018EventActivationGuardTest suite = new L018EventActivationGuardTest(database);
      suite.runAll();
      System.out.println(
          "L018EventActivationGuardTest PASS (" + suite.assertions + " assertions)");
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
    }
  }

  private void runAll() throws Exception {
    testCase1PrerequisiteTopologyLevelAndClassRejected();
    testCase2StageLocationAndNpcRadiusRejected();
    testCase3ValidTriggerConsumesAndBlocksReplay();
    testCase4BatchAtomicityZeroPartialWrites();
  }

  private void testCase1PrerequisiteTopologyLevelAndClassRejected() throws Exception {
    L018EventQuestActivationGuard guard = new L018EventQuestActivationGuard();
    // Character 301: Lv.20 F_WARRIOR, no completed quests yet
    Session s301 = sessionAt(301, "Stage_HiddenRuins", "Sector_A", 100.0f, 0.0f, 100.0f);

    // 1a. Missing PrecedingQuests (AND) -> 100% rejected
    L018ActivationResult missingAnd =
        guard.verifyAndConsume(stateDao, 301, s301, List.of("Q_EVT_MAIN_CHAIN"), "EVT_RUINS_01");
    check(!missingAnd.accepted(), "missing AND prerequisite rejected");
    check(
        missingAnd.errorCode() == ErrorCode.PRECEDING_QUEST_REQUIRED,
        "missing AND error code is PRECEDING_QUEST_REQUIRED");
    check(l018StateCount(301) == 0, "missing AND wrote 0 ledger rows");

    // 1b. Missing PrecedingQuestsTypeOr (OR) -> 100% rejected
    L018ActivationResult missingOr =
        guard.verifyAndConsume(stateDao, 301, s301, List.of("Q_EVT_OR_GATE"), "EVT_RUINS_01");
    check(!missingOr.accepted(), "missing OR prerequisite rejected");
    check(
        missingOr.errorCode() == ErrorCode.PRECEDING_QUEST_OR_REQUIRED,
        "missing OR error code is PRECEDING_QUEST_OR_REQUIRED");

    // 1c. InacceptableQuests (active conflict) -> 100% rejected
    executeSql(
        "INSERT INTO character_quest(character_id, quest_id, state) "
            + "VALUES(301, 'Q_CONFLICT_BRANCH', 'ACCEPTED')");
    L018ActivationResult exclusiveConflict =
        guard.verifyAndConsume(stateDao, 301, s301, List.of("Q_EVT_EXCLUSIVE"), "EVT_RUINS_01");
    check(!exclusiveConflict.accepted(), "exclusive active quest rejected");
    check(
        exclusiveConflict.errorCode() == ErrorCode.EXCLUSIVE_QUEST_CONFLICT,
        "exclusive conflict error code matches");

    // 1d. Insufficient level (Char 302 is Lv.5, quest requires 15..50) -> 100% rejected
    Session s302 = sessionAt(302, "Stage_HiddenRuins", "Sector_A", 100.0f, 0.0f, 100.0f);
    L018ActivationResult lowLevel =
        guard.verifyAndConsume(stateDao, 302, s302, List.of("Q_EVT_MAIN_CHAIN"), "EVT_RUINS_01");
    check(!lowLevel.accepted(), "under-level character rejected");
    check(lowLevel.errorCode() == ErrorCode.LEVEL_REQUIRED, "under-level error code matches");

    // 1e. Wrong class (Char 303 is Lv.25 THIEF, quest requires F_WARRIOR) -> 100% rejected
    Session s303 = sessionAt(303, "Stage_HiddenRuins", "Sector_A", 100.0f, 0.0f, 100.0f);
    L018ActivationResult wrongClass =
        guard.verifyAndConsume(stateDao, 303, s303, List.of("Q_EVT_MAIN_CHAIN"), "EVT_RUINS_01");
    check(!wrongClass.accepted(), "wrong class character rejected");
    check(wrongClass.errorCode() == ErrorCode.CLASS_REQUIRED, "wrong class error code matches");
    check(l018StateCount(301) == 0 && l018StateCount(302) == 0 && l018StateCount(303) == 0,
        "all Case 1 rejections wrote 0 rows");
  }

  private void testCase2StageLocationAndNpcRadiusRejected() throws Exception {
    L018EventQuestActivationGuard guard = new L018EventQuestActivationGuard();
    // Character 304: Lv.25 F_WARRIOR with Q_MAIN_PRE_1 completed
    // 2a. Wrong stage -> 100% rejected
    Session wrongStage = sessionAt(304, "Stage_WrongTown", "Sector_A", 100.0f, 0.0f, 100.0f);
    L018ActivationResult stageRej =
        guard.verifyAndConsume(
            stateDao, 304, wrongStage, List.of("Q_EVT_MAIN_CHAIN"), "EVT_RUINS_01");
    check(!stageRej.accepted(), "wrong stage rejected");
    check(stageRej.errorCode() == ErrorCode.STAGE_MISMATCH, "wrong stage error code matches");

    // 2b. Correct stage/sector, but outside QuestSceneDao.locationsAt trigger box
    // Trigger box EVT_RUINS_01 is centered at (100, 100) with range (200, 200) -> x,z in [0, 200]
    Session outsideBox = sessionAt(304, "Stage_HiddenRuins", "Sector_A", 350.0f, 0.0f, 100.0f);
    L018ActivationResult locRej =
        guard.verifyAndConsume(
            stateDao, 304, outsideBox, List.of("Q_EVT_MAIN_CHAIN"), "EVT_RUINS_01");
    check(!locRej.accepted(), "position outside location trigger rejected");
    check(
        locRej.errorCode() == ErrorCode.LOCATION_OUT_OF_RANGE,
        "outside location error code matches");

    // 2c. NPC-triggered quest in Sector_B (NPC_HIDDEN_SAGE at (1000, 1000))
    // Distance = 700 > default MAX_NPC_INTERACT_RADIUS (600.0f) -> 100% rejected
    Session tooFarNpc = sessionAt(304, "Stage_HiddenRuins", "Sector_B", 300.0f, 0.0f, 1000.0f);
    L018ActivationResult npcFarRej =
        guard.verifyAndConsume(
            stateDao, 304, tooFarNpc, List.of("Q_EVT_NPC_SECRET"), "EVT_NPC_TALK");
    check(!npcFarRej.accepted(), "distance 700 > 600 rejected");
    check(
        npcFarRej.errorCode() == ErrorCode.NPC_OUT_OF_RANGE,
        "NPC out of range error code matches");

    // 2d. Custom tighter radius (250.0f): distance 300 rejected
    L018EventQuestActivationGuard tightGuard = new L018EventQuestActivationGuard(250.0f);
    Session midDistNpc = sessionAt(304, "Stage_HiddenRuins", "Sector_B", 700.0f, 0.0f, 1000.0f);
    L018ActivationResult tightRej =
        tightGuard.verifyAndConsume(
            stateDao, 304, midDistNpc, List.of("Q_EVT_NPC_SECRET"), "EVT_NPC_TALK");
    check(!tightRej.accepted(), "custom radius 250 rejects distance 300");
    check(tightRej.errorCode() == ErrorCode.NPC_OUT_OF_RANGE, "custom radius error code matches");

    // 2e. NPC missing from current sector -> 100% rejected
    Session wrongSectorNpc = sessionAt(304, "Stage_HiddenRuins", "Sector_C", 1000.0f, 0.0f, 1000.0f);
    L018ActivationResult missingNpcRej =
        guard.verifyAndConsume(
            stateDao, 304, wrongSectorNpc, List.of("Q_EVT_NPC_SECRET"), "EVT_NPC_TALK");
    check(!missingNpcRej.accepted(), "missing NPC in sector rejected");
    check(
        missingNpcRej.errorCode() == ErrorCode.NPC_NOT_IN_SCENE,
        "missing NPC error code matches");
    check(l018StateCount(304) == 0, "all Case 2 rejections wrote 0 rows");
  }

  private void testCase3ValidTriggerConsumesAndBlocksReplay() throws Exception {
    L018EventQuestActivationGuard guard = new L018EventQuestActivationGuard();
    // Character 304 inside EVT_RUINS_01 box (100, 100) with valid prereq/level/class
    Session validLoc = sessionAt(304, "Stage_HiddenRuins", "Sector_A", 120.0f, 0.0f, 80.0f);

    L018ActivationResult first =
        guard.verifyAndConsume(
            stateDao, 304, validLoc, List.of("Q_EVT_MAIN_CHAIN"), "EVT_RUINS_01");
    check(first.accepted(), "valid first trigger succeeds");
    check(first.errorCode() == ErrorCode.OK, "first trigger returns OK");
    check(
        List.of("Q_EVT_MAIN_CHAIN").equals(first.activatedQuestIds()),
        "first trigger returns activated quest id");
    check(
        "EVT_RUINS_01".equals(
            stateDao.loadProgressionValue(
                304, L018EventQuestActivationGuard.stateKeyFor("Q_EVT_MAIN_CHAIN"), "")),
        "first trigger persisted l018_event_activated:<questId> in p12_progression_state");

    // Second replay on same guard instance -> 100% blocked
    L018ActivationResult secondSameGuard =
        guard.verifyAndConsume(
            stateDao, 304, validLoc, List.of("Q_EVT_MAIN_CHAIN"), "EVT_RUINS_01");
    check(!secondSameGuard.accepted(), "second replay on same guard blocked");
    check(
        secondSameGuard.errorCode() == ErrorCode.REPLAY_ALREADY_CONSUMED,
        "second replay returns REPLAY_ALREADY_CONSUMED");

    // Third replay on fresh guard instance (simulating server restart) -> 100% blocked by SQLite
    L018EventQuestActivationGuard restartedGuard = new L018EventQuestActivationGuard();
    L018ActivationResult thirdAfterRestart =
        restartedGuard.verifyAndConsume(
            stateDao, 304, validLoc, List.of("Q_EVT_MAIN_CHAIN"), "EVT_RUINS_01");
    check(!thirdAfterRestart.accepted(), "replay after restart blocked by DB");
    check(
        thirdAfterRestart.errorCode() == ErrorCode.REPLAY_ALREADY_CONSUMED,
        "restart replay returns REPLAY_ALREADY_CONSUMED");

    // Valid NPC trigger within radius (distance = 300 <= 600.0f) -> succeeds once, then blocks replay
    Session validNpc = sessionAt(304, "Stage_HiddenRuins", "Sector_B", 700.0f, 0.0f, 1000.0f);
    L018ActivationResult npcFirst =
        guard.verifyAndConsume(
            stateDao, 304, validNpc, List.of("Q_EVT_NPC_SECRET"), "EVT_NPC_TALK");
    check(npcFirst.accepted(), "valid NPC trigger within 600 radius succeeds");
    L018ActivationResult npcReplay =
        guard.verifyAndConsume(
            stateDao, 304, validNpc, List.of("Q_EVT_NPC_SECRET"), "EVT_NPC_TALK");
    check(!npcReplay.accepted(), "NPC trigger replay blocked");
    check(
        npcReplay.errorCode() == ErrorCode.REPLAY_ALREADY_CONSUMED,
        "NPC replay returns REPLAY_ALREADY_CONSUMED");
    check(l018StateCount(304) == 2, "exactly 2 idempotent keys persisted for char 304");
  }

  private void testCase4BatchAtomicityZeroPartialWrites() throws Exception {
    L018EventQuestActivationGuard guard = new L018EventQuestActivationGuard();
    // Character 305: Lv.25 F_WARRIOR with Q_MAIN_PRE_1 & Q_OR_B completed, in Sector_A trigger box
    Session s305 = sessionAt(305, "Stage_HiddenRuins", "Sector_A", 100.0f, 0.0f, 100.0f);

    // Batch with 1 valid quest (Q_EVT_OR_GATE) + 1 invalid quest (Q_UNKNOWN_999) -> 0 rows written
    L018ActivationResult mixed =
        guard.verifyAndConsume(
            stateDao,
            305,
            s305,
            List.of("Q_EVT_OR_GATE", "Q_UNKNOWN_999"),
            "EVT_RUINS_01");
    check(!mixed.accepted(), "batch with invalid quest rejected atomically");
    check(mixed.errorCode() == ErrorCode.QUEST_NOT_FOUND, "batch rejection code is QUEST_NOT_FOUND");
    check(l018StateCount(305) == 0, "failed batch wrote 0 rows");

    // Now submit valid quest alone -> succeeds (proving prior failed batch left no ledger pollution)
    L018ActivationResult clean =
        guard.verifyAndConsume(stateDao, 305, s305, List.of("Q_EVT_OR_GATE"), "EVT_RUINS_01");
    check(clean.accepted(), "valid OR-prereq quest succeeds after prior failed batch");
    check(l018StateCount(305) == 1, "clean activation wrote exactly 1 row");
  }

  private static void initFixtures(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS ClassInfo("
              + "row_id INTEGER PRIMARY KEY, ClassType TEXT, Id TEXT, EquipCategories TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS quest_rule_definition("
              + "quest_id TEXT PRIMARY KEY, category TEXT NOT NULL, level INTEGER NOT NULL, "
              + "definition_xml TEXT NOT NULL, source TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS Sector("
              + "row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, "
              + "_ordinal TEXT, Id TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS SectorSpecificEventInfo("
              + "row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, "
              + "Id TEXT, Condition_SpecificConditionType TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS LocationConditionInfo("
              + "row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, "
              + "Position TEXT, Range TEXT, UserCount TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS FixedNpc("
              + "row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, "
              + "_ordinal TEXT, Id TEXT, Position TEXT, Direction TEXT, Scale TEXT)");

      st.execute("INSERT INTO ClassInfo VALUES(1, '1', 'F_WARRIOR', 'SWORD')");
      st.execute("INSERT INTO ClassInfo VALUES(2, '2', 'THIEF', 'DAGGER')");

      insertCharacter(st, 301, "GuardHero301", 20, 1);
      insertCharacter(st, 302, "GuardLowLv302", 5, 1);
      insertCharacter(st, 303, "GuardThief303", 25, 2);
      insertCharacter(st, 304, "GuardReady304", 25, 1);
      insertCharacter(st, 305, "GuardBatch305", 25, 1);

      st.execute("INSERT INTO character_quest_history(character_id, quest_id) VALUES(304, 'Q_MAIN_PRE_1')");
      st.execute("INSERT INTO character_quest_history(character_id, quest_id) VALUES(305, 'Q_MAIN_PRE_1')");
      st.execute("INSERT INTO character_quest_history(character_id, quest_id) VALUES(305, 'Q_OR_B')");

      st.execute(
          "INSERT INTO quest_rule_definition VALUES('Q_EVT_MAIN_CHAIN', 'MAIN', 15, "
              + "'<Quest><StageIds><Element value=\"Stage_HiddenRuins\"/></StageIds>"
              + "<AcceptCondition>"
              + "<Level value=\"(15, 50)\"/>"
              + "<Classes><Element value=\"F_WARRIOR\"/></Classes>"
              + "<PrecedingQuests><Element value=\"Q_MAIN_PRE_1\"/></PrecedingQuests>"
              + "</AcceptCondition></Quest>', 'test')");
      st.execute(
          "INSERT INTO quest_rule_definition VALUES('Q_EVT_OR_GATE', 'SUB', 10, "
              + "'<Quest><StageIds value=\"Stage_HiddenRuins\"/>"
              + "<AcceptCondition>"
              + "<PrecedingQuestsTypeOr><Element value=\"Q_OR_A\"/><Element value=\"Q_OR_B\"/></PrecedingQuestsTypeOr>"
              + "</AcceptCondition></Quest>', 'test')");
      st.execute(
          "INSERT INTO quest_rule_definition VALUES('Q_EVT_EXCLUSIVE', 'SUB', 10, "
              + "'<Quest><StageIds value=\"Stage_HiddenRuins\"/>"
              + "<AcceptCondition>"
              + "<InacceptableQuests><Element value=\"Q_CONFLICT_BRANCH\"/></InacceptableQuests>"
              + "</AcceptCondition></Quest>', 'test')");
      st.execute(
          "INSERT INTO quest_rule_definition VALUES('Q_EVT_NPC_SECRET', 'SUB', 15, "
              + "'<Quest><StageIds value=\"Stage_HiddenRuins\"/>"
              + "<AcceptNpc value=\"NPC_HIDDEN_SAGE\"/>"
              + "<AcceptCondition>"
              + "<PrecedingQuests><Element value=\"Q_MAIN_PRE_1\"/></PrecedingQuests>"
              + "</AcceptCondition></Quest>', 'test')");

      // Scene topology: Stage_HiddenRuins -> Sector_A (ENTER_LOCATION), Sector_B (NPC_HIDDEN_SAGE), Sector_C (empty)
      st.execute("INSERT INTO StageInfo VALUES(1, 'Stage_HiddenRuins')");
      st.execute("INSERT INTO Sector VALUES(10, 'StageInfo', '1', '0', 'Sector_A')");
      st.execute("INSERT INTO Sector VALUES(11, 'StageInfo', '1', '1', 'Sector_B')");
      st.execute("INSERT INTO Sector VALUES(12, 'StageInfo', '1', '2', 'Sector_C')");
      st.execute(
          "INSERT INTO SectorSpecificEventInfo VALUES(100, 'Sector', '10', 'EVT_RUINS_01', 'ENTER_LOCATION')");
      st.execute(
          "INSERT INTO LocationConditionInfo VALUES(200, 'SectorSpecificEventInfo', '100', '(100, 100)', '(200, 200)', '1')");
      st.execute(
          "INSERT INTO FixedNpc VALUES(300, 'Sector', '11', '0', 'NPC_HIDDEN_SAGE', '(1000, 1000)', '(0, 0, 1)', '(1, 1, 1)')");
    }
  }

  private static void insertCharacter(Statement st, int id, String name, int level, int classId)
      throws Exception {
    st.execute("INSERT INTO account(id, login, cash_point) VALUES(" + id + ", 'u_" + id + "', 0)");
    st.execute(
        "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold) "
            + "VALUES(" + id + ", " + id + ", 0, '" + name + "', " + classId + ", " + level + ", 1000)");
  }

  private static Session sessionAt(
      int characterId, String stage, String sector, float x, float y, float z) {
    Session session = new Session("l018-test-" + characterId, null, null);
    session.characterId(characterId);
    session.accountId(characterId);
    session.account("u_" + characterId);
    session.currentStage(stage);
    session.combatSector(sector);
    session.scenePosition(new float[] {x, y, z});
    return session;
  }

  private int l018StateCount(int characterId) throws Exception {
    String sql =
        "SELECT COUNT(*) FROM p12_progression_state "
            + "WHERE character_id = " + characterId
            + " AND state_key LIKE '" + L018EventQuestActivationGuard.STATE_KEY_PREFIX + "%'";
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private void executeSql(String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }
}
