/* 【模块职责】验证 L018VillageTeleportGuard 的真实村庄白名单、空 villageId 契约、SQLite 持久化冷却/幂等重发、损坏元数据降级与统一过场锁互斥。
 * 【上游入口与下游输出】实例化隔离的 L018CutsceneLockManager、L018VillageTeleportGuard 与临时 SQLite Database，校验放行、拒绝与持久化状态。
 * 【线程模型与不变量】单测独立运行且清理临时库文件；拒绝路径（含过场锁）绝不写入 p12_progression_state 或消耗额度，跨实例重启后冷却依然生效。
 * 【安全修改指南（供人类与轻量 AI 阅读）】先运行 python3 server-source/build.py，再编译并执行 org.jfzr.expansion.L018VillageTeleportGuardTest。
 */

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.expansion.l018.L018CutsceneLockManager;
import org.jfzr.expansion.l018.L018VillageTeleportGuard;
import org.jfzr.expansion.l018.L018VillageTeleportGuard.Decision;
import org.jfzr.expansion.l018.L018VillageTeleportGuard.Policy;
import org.jfzr.expansion.l018.L018VillageTeleportGuard.RejectReason;
import org.jfzr.expansion.l018.L018VillageTeleportGuard.ReplayMode;

public final class L018VillageTeleportGuardTest {
  private int assertions;

  public static void main(String[] args) throws Exception {
    L018VillageTeleportGuardTest suite = new L018VillageTeleportGuardTest();
    suite.testExplicitAndStageIdsInMemoryRules();
    suite.testEmptyVillageIdContractPasses();
    suite.testRealSchemaWhitelistWithoutCustomTagsAndIllegalVillageBlocked();
    suite.testPersistentCooldownAndIdempotencyAcrossRestart();
    suite.testCorruptedMetadataDegradesSafelyAndOverwrites();
    suite.testCutsceneLockBlocksWithoutWritingOrConsumingPersistentQuota();
    suite.testQuestStateAndPrerequisitesEnforced();
    System.out.println(
        "L018VillageTeleportGuardTest PASS (" + suite.assertions + " assertions)");
  }

  private void testExplicitAndStageIdsInMemoryRules() throws Exception {
    L018CutsceneLockManager lockManager = new L018CutsceneLockManager();
    L018VillageTeleportGuard guard = new L018VillageTeleportGuard(lockManager, Policy.DEFAULT);

    QuestRulesDao.Rule explicitRule =
        ruleOf("Q_EXPLICIT", "<Quest><TeleportVillage value=\"Village_Wind\"/></Quest>");
    Decision ok = guard.verifyAndConsume(explicitRule, 1001, "Village_Wind", 10_000L);
    check(ok.allowed() && ok.reason() == RejectReason.NONE && ok.usedCount() == 1,
        "explicit village rule passes");

    QuestRulesDao.Rule realStageIdsRule =
        ruleOf("Q_STAGE_IDS",
            "<Quest><StageIds><Element value=\"Ep01Village01\"/><Element value=\"Ep02Village01\"/></StageIds></Quest>");
    Decision stageOk = guard.verifyAndConsume(realStageIdsRule, 1001, "Ep02Village01", 11_000L);
    check(stageOk.allowed() && stageOk.usedCount() == 1, "real StageIds quest passes in-memory");

    Decision wrongVillage = guard.verifyAndConsume(realStageIdsRule, 1002, "Village_Forbidden", 11_000L);
    check(!wrongVillage.allowed() && wrongVillage.reason() == RejectReason.UNAUTHORIZED_VILLAGE,
        "unauthorized village rejected in-memory");
    check(guard.currentUsedCount(1002, "Q_STAGE_IDS") == 0, "rejection consumes 0 quota");

    QuestRulesDao.Rule emptyRule =
        ruleOf("Q_EMPTY", "<Quest><AcceptReward><ItemsToGive/></AcceptReward></Quest>");
    Decision unconfigured = guard.verifyAndConsume(emptyRule, 1002, "Village_Wind", 11_000L);
    check(!unconfigured.allowed() && unconfigured.reason() == RejectReason.TELEPORT_NOT_CONFIGURED,
        "in-memory quest without DB or StageIds stays fail-closed");

    Decision missingRule = guard.verifyAndConsume((QuestRulesDao.Rule) null, 1002, "Village_Wind", 11_000L);
    check(!missingRule.allowed() && missingRule.reason() == RejectReason.QUEST_RULE_NOT_FOUND,
        "null rule returns QUEST_RULE_NOT_FOUND");
  }

  private void testEmptyVillageIdContractPasses() throws Exception {
    Path dbFile = Files.createTempFile("l018-teleport-empty-", ".db");
    try (Database db = new Database(dbFile.toString())) {
      initSchemaAndBaseData(db);
      L018CutsceneLockManager lockManager = new L018CutsceneLockManager();
      L018VillageTeleportGuard guard = new L018VillageTeleportGuard(lockManager, Policy.DEFAULT);

      try (Connection conn = db.open()) {
        Decision emptyOk = guard.verifyAndConsume(conn, 2001, "Q_REAL_NO_TAGS", "", 50_000L);
        check(emptyOk.allowed() && emptyOk.reason() == RejectReason.NONE,
            "empty villageId resolves default bound village instead of INVALID_REQUEST");
        check(guard.currentUsedCount(conn, 2001, "Q_REAL_NO_TAGS") == 1,
            "empty villageId persisted count=1");

        Decision nullRetryOk = guard.verifyAndConsume(conn, 2001, "Q_REAL_NO_TAGS", null, 51_000L);
        check(nullRetryOk.allowed() && nullRetryOk.usedCount() == 1,
            "null villageId aligns with empty default village and replays idempotently");
      }

      QuestRulesDao.Rule inMemRule =
          ruleOf("Q_MEM_EMPTY", "<Quest><StageIds><Element value=\"Ep01Village01\"/></StageIds></Quest>");
      Decision inMemEmpty = guard.verifyAndConsume(inMemRule, 2002, "", 52_000L);
      check(inMemEmpty.allowed(), "in-memory empty villageId allowed as default bound village");
    } finally {
      cleanupDb(dbFile);
    }
  }

  private void testRealSchemaWhitelistWithoutCustomTagsAndIllegalVillageBlocked() throws Exception {
    Path dbFile = Files.createTempFile("l018-teleport-real-", ".db");
    try (Database db = new Database(dbFile.toString())) {
      initSchemaAndBaseData(db);
      L018CutsceneLockManager lockManager = new L018CutsceneLockManager();
      L018VillageTeleportGuard guard = new L018VillageTeleportGuard(lockManager, Policy.DEFAULT);

      try (Connection conn = db.open()) {
        Decision dungeonTarget = guard.verifyAndConsume(conn, 2001, "Q_REAL_NO_TAGS", "Ep01Stage01", 60_000L);
        check(!dungeonTarget.allowed() && dungeonTarget.reason() == RejectReason.UNAUTHORIZED_VILLAGE,
            "dungeon StageType='STAGE' is rejected as illegal village");

        Decision lockedVillage = guard.verifyAndConsume(conn, 2001, "Q_REAL_NO_TAGS", "Ep05Village01", 60_000L);
        check(!lockedVillage.allowed() && lockedVillage.reason() == RejectReason.UNAUTHORIZED_VILLAGE,
            "un-unlocked village is rejected");

        Decision bogusVillage = guard.verifyAndConsume(conn, 2001, "Q_REAL_NO_TAGS", "Village_Fake", 60_000L);
        check(!bogusVillage.allowed() && bogusVillage.reason() == RejectReason.UNAUTHORIZED_VILLAGE,
            "unknown village is rejected");
        check(countMetaRows(conn, 2001, "Q_REAL_NO_TAGS") == 0,
            "rejected illegal villages write 0 rows to p12_progression_state");

        Decision validReal = guard.verifyAndConsume(conn, 2001, "Q_REAL_NO_TAGS", "Ep01Village01", 60_000L);
        check(validReal.allowed() && validReal.usedCount() == 1,
            "real quest without custom XML tags passes for unlocked StageInfo village");

        Decision wrongBound = guard.verifyAndConsume(conn, 2001, "Q_BOUND_VILLAGE", "Ep02Village01", 61_000L);
        check(!wrongBound.allowed() && wrongBound.reason() == RejectReason.UNAUTHORIZED_VILLAGE,
            "quest with village in StageIds rejects other unlocked village");

        Decision rightBound = guard.verifyAndConsume(conn, 2001, "Q_BOUND_VILLAGE", "Ep01Village01", 61_000L);
        check(rightBound.allowed(), "quest with village in StageIds allows bound village");
      }
    } finally {
      cleanupDb(dbFile);
    }
  }

  private void testPersistentCooldownAndIdempotencyAcrossRestart() throws Exception {
    Path dbFile = Files.createTempFile("l018-teleport-persist-", ".db");
    try (Database db = new Database(dbFile.toString())) {
      initSchemaAndBaseData(db);
      L018CutsceneLockManager lockManager = new L018CutsceneLockManager();

      // 1) Default policy: IDEMPOTENT_SAME_TARGET across simulated restart
      L018VillageTeleportGuard beforeRestart = new L018VillageTeleportGuard(lockManager, Policy.DEFAULT);
      try (Connection conn = db.open()) {
        Decision first = beforeRestart.verifyAndConsume(conn, 2001, "Q_REAL_NO_TAGS", "Ep01Village01", 100_000L);
        check(first.allowed() && first.usedCount() == 1, "first teleport succeeds and persists");
      }

      // Brand-new guard instance simulates server restart (empty in-memory map)
      L018VillageTeleportGuard afterRestart = new L018VillageTeleportGuard(lockManager, Policy.DEFAULT);
      try (Connection conn = db.open()) {
        Decision idempotentSame = afterRestart.verifyAndConsume(conn, 2001, "Q_REAL_NO_TAGS", "Ep01Village01", 101_000L);
        check(idempotentSame.allowed() && idempotentSame.usedCount() == 1,
            "same (questId, villageId) allowed idempotently after restart (QuestWave4AuxiliaryRegression compat)");

        Decision crossVillage = afterRestart.verifyAndConsume(conn, 2001, "Q_REAL_NO_TAGS", "Ep02Village01", 101_500L);
        check(!crossVillage.allowed() && crossVillage.reason() == RejectReason.REPLAY_LIMIT_EXCEEDED,
            "cross-village switch blocked after restart by persisted quota");
      }

      // 2) Strict cooldown policy across simulated restart
      Policy strictPolicy = new Policy(2, 5_000L, ReplayMode.STRICT_COOLDOWN);
      L018VillageTeleportGuard strict1 = new L018VillageTeleportGuard(lockManager, strictPolicy);
      try (Connection conn = db.open()) {
        Decision use1 = strict1.verifyAndConsume(conn, 2001, "Q_BOUND_VILLAGE", "Ep01Village01", 200_000L);
        check(use1.allowed() && use1.usedCount() == 1, "strict mode first use passes");
      }

      L018VillageTeleportGuard strict2 = new L018VillageTeleportGuard(lockManager, strictPolicy);
      try (Connection conn = db.open()) {
        Decision tooFast = strict2.verifyAndConsume(conn, 2001, "Q_BOUND_VILLAGE", "Ep01Village01", 203_000L);
        check(!tooFast.allowed() && tooFast.reason() == RejectReason.COOLDOWN_ACTIVE,
            "new guard instance enforces persisted SQLite cooldown after restart");

        Decision afterCooldown = strict2.verifyAndConsume(conn, 2001, "Q_BOUND_VILLAGE", "Ep01Village01", 205_000L);
        check(afterCooldown.allowed() && afterCooldown.usedCount() == 2,
            "second use after cooldown passes across restart");

        boolean rejected = false;
        try {
          strict2.requireAllowed(conn, 2001, "Q_BOUND_VILLAGE", "Ep01Village01", 220_000L);
        } catch (BusinessRejectionException expected) {
          rejected = true;
        }
        check(rejected, "third use beyond maxUses throws BusinessRejectionException");
      }
    } finally {
      cleanupDb(dbFile);
    }
  }

  private void testCorruptedMetadataDegradesSafelyAndOverwrites() throws Exception {
    Path dbFile = Files.createTempFile("l018-teleport-corrupt-", ".db");
    try (Database db = new Database(dbFile.toString())) {
      initSchemaAndBaseData(db);
      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement(
              "INSERT INTO p12_progression_state(character_id,state_key,state_value,level_value,updated_at) "
                  + "VALUES(?,?,?,?,?)")) {
        ps.setInt(1, 2001);
        ps.setString(2, L018VillageTeleportGuard.metaStateKey("Q_REAL_NO_TAGS"));
        ps.setString(3, "CORRUPTED_NOT_A_NUMBER|abc");
        ps.setInt(4, 99);
        ps.setLong(5, 0L);
        ps.executeUpdate();
      }

      L018VillageTeleportGuard guard = new L018VillageTeleportGuard(new L018CutsceneLockManager(), Policy.DEFAULT);
      try (Connection conn = db.open()) {
        Decision recovered = guard.verifyAndConsume(conn, 2001, "Q_REAL_NO_TAGS", "Ep01Village01", 300_000L);
        check(recovered.allowed() && recovered.usedCount() == 1,
            "corrupted p12_progression_state metadata degrades safely to first teleport");
        String stored = readMetaValue(conn, 2001, "Q_REAL_NO_TAGS");
        check("300000|1|Ep01Village01".equals(stored),
            "corrupted metadata overwritten with canonical format, got: " + stored);
      }
    } finally {
      cleanupDb(dbFile);
    }
  }

  private void testCutsceneLockBlocksWithoutWritingOrConsumingPersistentQuota() throws Exception {
    Path dbFile = Files.createTempFile("l018-teleport-cutscene-", ".db");
    try (Database db = new Database(dbFile.toString())) {
      initSchemaAndBaseData(db);
      L018CutsceneLockManager lockManager = new L018CutsceneLockManager();
      L018VillageTeleportGuard guard = new L018VillageTeleportGuard(lockManager, Policy.DEFAULT);

      lockManager.acquire(2001, "run-boss-01", "script_intro", 400_000L, 410_000L);
      try (Connection conn = db.open()) {
        Decision blocked = guard.verifyAndConsume(conn, 2001, "Q_REAL_NO_TAGS", "Ep01Village01", 405_000L);
        check(!blocked.allowed() && blocked.reason() == RejectReason.CUTSCENE_LOCKED,
            "cutscene lock blocks village teleport");
        check(countMetaRows(conn, 2001, "Q_REAL_NO_TAGS") == 0,
            "cutscene lock rejection writes 0 rows to p12_progression_state");
        check(guard.currentUsedCount(conn, 2001, "Q_REAL_NO_TAGS") == 0,
            "cutscene lock rejection consumes 0 persistent quota");

        Decision afterDeadline = guard.verifyAndConsume(conn, 2001, "Q_REAL_NO_TAGS", "Ep01Village01", 410_000L);
        check(afterDeadline.allowed() && afterDeadline.usedCount() == 1,
            "teleport succeeds once cutscene hardDeadlineMs is reached");
      }
    } finally {
      cleanupDb(dbFile);
    }
  }

  private void testQuestStateAndPrerequisitesEnforced() throws Exception {
    Path dbFile = Files.createTempFile("l018-teleport-prereq-", ".db");
    try (Database db = new Database(dbFile.toString())) {
      initSchemaAndBaseData(db);
      L018VillageTeleportGuard guard = new L018VillageTeleportGuard(new L018CutsceneLockManager(), Policy.DEFAULT);

      try (Connection conn = db.open()) {
        Decision inactive = guard.verifyAndConsume(conn, 2001, "Q_NOT_ACCEPTED", "Ep01Village01", 500_000L);
        check(!inactive.allowed() && inactive.reason() == RejectReason.QUEST_NOT_ACTIVE,
            "unaccepted quest is rejected with QUEST_NOT_ACTIVE");

        Decision missingPrereq = guard.verifyAndConsume(conn, 2001, "Q_NEEDS_PREREQ", "Ep01Village01", 500_000L);
        check(!missingPrereq.allowed() && missingPrereq.reason() == RejectReason.PREREQUISITE_NOT_MET,
            "missing PrecedingQuests rejected with PREREQUISITE_NOT_MET");

        try (Statement st = conn.createStatement()) {
          st.execute("INSERT INTO character_quest_history(character_id, quest_id) VALUES(2001, 'Q_PRIOR_DONE')");
        }
        Decision withPrereq = guard.verifyAndConsume(conn, 2001, "Q_NEEDS_PREREQ", "Ep01Village01", 500_000L);
        check(withPrereq.allowed(), "quest with completed prerequisite passes");
      }
    } finally {
      cleanupDb(dbFile);
    }
  }

  private static void initSchemaAndBaseData(Database db) throws Exception {
    db.applySchema();
    new P12WaveStateDao(db).runAtomic(true, conn -> null);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS quest_rule_definition("
          + "quest_id TEXT PRIMARY KEY, category TEXT NOT NULL, level INTEGER NOT NULL, "
          + "definition_xml TEXT NOT NULL, source TEXT NOT NULL DEFAULT '')");
      st.execute("CREATE TABLE IF NOT EXISTS StageInfo("
          + "row_id INTEGER PRIMARY KEY AUTOINCREMENT, Id TEXT NOT NULL, StageType TEXT NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS character_stage_license("
          + "character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, difficulty TEXT NOT NULL DEFAULT 'NORMAL')");
      st.execute("CREATE TABLE IF NOT EXISTS character_quest("
          + "character_id INTEGER NOT NULL, quest_id TEXT NOT NULL, state TEXT NOT NULL, "
          + "PRIMARY KEY(character_id, quest_id))");
      st.execute("CREATE TABLE IF NOT EXISTS character_quest_history("
          + "character_id INTEGER NOT NULL, quest_id TEXT NOT NULL, PRIMARY KEY(character_id, quest_id))");

      st.execute("INSERT OR IGNORE INTO account(id,login,cash_point) VALUES(2001,'teleport_test',0)");
      st.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,level,gold) "
          + "VALUES(2001,2001,0,'Hero2001',20,5000)");
      st.execute("INSERT INTO StageInfo(Id, StageType) VALUES('Ep01Village01', 'VILLAGE')");
      st.execute("INSERT INTO StageInfo(Id, StageType) VALUES('Ep02Village01', 'VILLAGE')");
      st.execute("INSERT INTO StageInfo(Id, StageType) VALUES('Ep05Village01', 'VILLAGE')");
      st.execute("INSERT INTO StageInfo(Id, StageType) VALUES('Ep01Stage01', 'STAGE')");

      st.execute("INSERT INTO character_stage_license(character_id, stage_id) VALUES(2001, 'Ep01Village01')");
      st.execute("INSERT INTO character_stage_license(character_id, stage_id) VALUES(2001, 'Ep02Village01')");

      st.execute("INSERT INTO quest_rule_definition VALUES('Q_REAL_NO_TAGS','MAIN',10,"
          + "'<Quest><StageIds><Element value=\"Ep01Stage01\"/></StageIds></Quest>','test')");
      st.execute("INSERT INTO quest_rule_definition VALUES('Q_BOUND_VILLAGE','MAIN',10,"
          + "'<Quest><StageIds><Element value=\"Ep01Village01\"/></StageIds></Quest>','test')");
      st.execute("INSERT INTO quest_rule_definition VALUES('Q_NOT_ACCEPTED','MAIN',10,"
          + "'<Quest><StageIds><Element value=\"Ep01Village01\"/></StageIds></Quest>','test')");
      st.execute("INSERT INTO quest_rule_definition VALUES('Q_NEEDS_PREREQ','MAIN',10,"
          + "'<Quest><AcceptCondition><PrecedingQuests><Element value=\"Q_PRIOR_DONE\"/></PrecedingQuests></AcceptCondition></Quest>','test')");

      st.execute("INSERT INTO character_quest(character_id, quest_id, state) VALUES(2001, 'Q_REAL_NO_TAGS', 'ACCEPTED')");
      st.execute("INSERT INTO character_quest(character_id, quest_id, state) VALUES(2001, 'Q_BOUND_VILLAGE', 'COMPLETABLE')");
      st.execute("INSERT INTO character_quest(character_id, quest_id, state) VALUES(2001, 'Q_NEEDS_PREREQ', 'ACCEPTED')");
    }
  }

  private static int countMetaRows(Connection conn, int characterId, String questId) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT COUNT(*) FROM p12_progression_state WHERE character_id=? AND state_key=?")) {
      ps.setInt(1, characterId);
      ps.setString(2, L018VillageTeleportGuard.metaStateKey(questId));
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static String readMetaValue(Connection conn, int characterId, String questId) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT state_value FROM p12_progression_state WHERE character_id=? AND state_key=?")) {
      ps.setInt(1, characterId);
      ps.setString(2, L018VillageTeleportGuard.metaStateKey(questId));
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static void cleanupDb(Path dbFile) throws Exception {
    Files.deleteIfExists(dbFile);
    Files.deleteIfExists(Path.of(dbFile + "-wal"));
    Files.deleteIfExists(Path.of(dbFile + "-shm"));
  }

  private static QuestRulesDao.Rule ruleOf(String questId, String xml) throws Exception {
    return new QuestRulesDao.Rule(questId, "MAIN", 10, QuestRulesDao.parse(xml));
  }

  private void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }
}
