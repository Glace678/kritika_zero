/* 【模块职责】验证 L018VillageTeleportGuard 的任务授权村庄白名单、过场锁定态互斥与重放限流四类确定性断言。
 * 【上游入口与下游输出】直接实例化隔离的 L018CutsceneLockManager_PR883、L018VillageTeleportGuard 与临时 SQLite Database，校验放行与拒绝原因。
 * 【线程模型与不变量】单测独立运行且清理临时库文件；拒绝路径绝不消耗传送额度，二次重放与冷却期内严格拒绝。
 * 【安全修改指南（供人类与轻量 AI 阅读）】先运行 python3 server-source/build.py，再编译并执行 org.jfzr.expansion.L018VillageTeleportGuardTest。
 */

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.expansion.l018.L018CutsceneLockManager_PR883;
import org.jfzr.expansion.l018.L018VillageTeleportGuard;
import org.jfzr.expansion.l018.L018VillageTeleportGuard.Decision;
import org.jfzr.expansion.l018.L018VillageTeleportGuard.Policy;
import org.jfzr.expansion.l018.L018VillageTeleportGuard.RejectReason;

public final class L018VillageTeleportGuardTest {
  private int assertions;

  public static void main(String[] args) throws Exception {
    L018VillageTeleportGuardTest suite = new L018VillageTeleportGuardTest();
    suite.testAuthorizedDestinationPasses();
    suite.testUnauthorizedAndUnconfiguredVillageRejected();
    suite.testCutsceneLockBlocksTeleportWithoutConsumingQuota();
    suite.testSecondReplayAndCooldownRejected();
    suite.testReadOnlyDatabaseRuleLookupAndRequireAllowed();
    System.out.println(
        "L018VillageTeleportGuardTest PASS (" + suite.assertions + " assertions)");
  }

  private void testAuthorizedDestinationPasses() throws Exception {
    L018CutsceneLockManager_PR883 lockManager = new L018CutsceneLockManager_PR883();
    L018VillageTeleportGuard guard = new L018VillageTeleportGuard(lockManager, Policy.DEFAULT);

    QuestRulesDao.Rule singleVillageRule =
        ruleOf("Q_TELEPORT_SINGLE", "<Quest><TeleportVillage value=\"Village_Wind\"/></Quest>");
    Decision singleOk = guard.verifyAndConsume(singleVillageRule, 1001, "Village_Wind", 10_000L);
    check(singleOk.allowed(), "authorized single village teleport passes");
    check(singleOk.reason() == RejectReason.NONE, "allowed decision has RejectReason.NONE");
    check(singleOk.usedCount() == 1, "first teleport consumes 1 quota");

    QuestRulesDao.Rule multiVillageRule =
        ruleOf(
            "Q_TELEPORT_MULTI",
            "<Quest><AcceptCondition><TeleportVillages>"
                + "<Element value=\"Village_Wind\"/>"
                + "<Element value=\"Village_Harbor\"/>"
                + "</TeleportVillages></AcceptCondition></Quest>");
    Decision multiOk = guard.verifyAndConsume(multiVillageRule, 1001, "Village_Harbor", 11_000L);
    check(multiOk.allowed(), "authorized multi-village teleport passes");
    check(multiOk.usedCount() == 1, "different quest has independent quota");
  }

  private void testUnauthorizedAndUnconfiguredVillageRejected() throws Exception {
    L018CutsceneLockManager_PR883 lockManager = new L018CutsceneLockManager_PR883();
    L018VillageTeleportGuard guard = new L018VillageTeleportGuard(lockManager, Policy.DEFAULT);

    QuestRulesDao.Rule authorizedRule =
        ruleOf("Q_WHITELIST_ONLY", "<Quest><TeleportVillage value=\"Village_Wind\"/></Quest>");
    Decision wrongVillage =
        guard.verifyAndConsume(authorizedRule, 2001, "Village_Forbidden", 20_000L);
    check(!wrongVillage.allowed(), "unauthorized village destination is rejected");
    check(
        wrongVillage.reason() == RejectReason.UNAUTHORIZED_VILLAGE,
        "wrong village returns UNAUTHORIZED_VILLAGE");
    check(
        guard.currentUsedCount(2001, "Q_WHITELIST_ONLY") == 0,
        "unauthorized village rejection does not consume quota");

    QuestRulesDao.Rule noTeleportRule =
        ruleOf(
            "Q_NO_TELEPORT",
            "<Quest><AcceptReward><ItemsToGive>"
                + "<Element type=\"pair\"><key value=\"Quest_Potion\"/><value value=\"1\"/></Element>"
                + "</ItemsToGive></AcceptReward></Quest>");
    Decision unconfigured =
        guard.verifyAndConsume(noTeleportRule, 2001, "Village_Wind", 20_000L);
    check(!unconfigured.allowed(), "quest without village teleport config is rejected");
    check(
        unconfigured.reason() == RejectReason.TELEPORT_NOT_CONFIGURED,
        "unconfigured quest returns TELEPORT_NOT_CONFIGURED");

    Decision missingRule = guard.verifyAndConsume((QuestRulesDao.Rule) null, 2001, "Village_Wind", 20_000L);
    check(!missingRule.allowed(), "null quest rule is rejected");
    check(
        missingRule.reason() == RejectReason.QUEST_RULE_NOT_FOUND,
        "null rule returns QUEST_RULE_NOT_FOUND");

    Decision blankVillage = guard.verifyAndConsume(authorizedRule, 2001, "   ", 20_000L);
    check(!blankVillage.allowed(), "blank villageId is rejected");
    check(
        blankVillage.reason() == RejectReason.INVALID_REQUEST,
        "blank villageId returns INVALID_REQUEST");
  }

  private void testCutsceneLockBlocksTeleportWithoutConsumingQuota() throws Exception {
    L018CutsceneLockManager_PR883.shared().clear();
    L018VillageTeleportGuard guard = new L018VillageTeleportGuard();
    QuestRulesDao.Rule rule =
        ruleOf("Q_CUTSCENE_GUARD", "<Quest><TargetVillage value=\"Village_Wind\"/></Quest>");

    L018CutsceneLockManager_PR883.acquire(3001, 50_000L, 5_000L);
    check(L018CutsceneLockManager_PR883.isLocked(3001, 52_000L), "cutscene lock active inside window");

    Decision blocked = guard.verifyAndConsume(rule, 3001, "Village_Wind", 52_000L);
    check(!blocked.allowed(), "teleport during cutscene lock is rejected");
    check(blocked.reason() == RejectReason.CUTSCENE_LOCKED, "cutscene block returns CUTSCENE_LOCKED");
    check(
        guard.currentUsedCount(3001, "Q_CUTSCENE_GUARD") == 0,
        "cutscene lock rejection does not consume teleport quota");

    check(!L018CutsceneLockManager_PR883.isLocked(3001, 55_000L), "cutscene lock expires at boundary");
    Decision afterExpiry = guard.verifyAndConsume(rule, 3001, "Village_Wind", 55_000L);
    check(afterExpiry.allowed(), "teleport succeeds after cutscene lock expires");
    check(afterExpiry.usedCount() == 1, "post-cutscene teleport consumes quota once");
    L018CutsceneLockManager_PR883.shared().clear();
  }

  private void testSecondReplayAndCooldownRejected() throws Exception {
    L018CutsceneLockManager_PR883 lockManager = new L018CutsceneLockManager_PR883();
    L018VillageTeleportGuard defaultGuard =
        new L018VillageTeleportGuard(lockManager, Policy.DEFAULT);
    QuestRulesDao.Rule rule =
        ruleOf("Q_REPLAY_ONCE", "<Quest><TeleportVillage value=\"Village_Wind\"/></Quest>");

    Decision first = defaultGuard.verifyAndConsume(rule, 4001, "Village_Wind", 100_000L);
    check(first.allowed(), "first teleport for (characterId, questId) passes");

    Decision replay = defaultGuard.verifyAndConsume(rule, 4001, "Village_Wind", 105_000L);
    check(!replay.allowed(), "second replay for same (characterId, questId) is rejected");
    check(
        replay.reason() == RejectReason.REPLAY_LIMIT_EXCEEDED,
        "second replay returns REPLAY_LIMIT_EXCEEDED");

    Decision otherChar = defaultGuard.verifyAndConsume(rule, 4002, "Village_Wind", 105_000L);
    check(otherChar.allowed(), "different character has independent teleport quota");

    defaultGuard.resetQuestLifecycle(4001, "Q_REPLAY_ONCE");
    Decision afterReset = defaultGuard.verifyAndConsume(rule, 4001, "Village_Wind", 110_000L);
    check(afterReset.allowed(), "teleport passes again after quest lifecycle reset");

    L018VillageTeleportGuard cooldownGuard =
        new L018VillageTeleportGuard(lockManager, new Policy(2, 3_000L));
    Decision use1 = cooldownGuard.verifyAndConsume(rule, 4010, "Village_Wind", 200_000L);
    check(use1.allowed() && use1.usedCount() == 1, "cooldown policy first use passes");

    Decision tooFast = cooldownGuard.verifyAndConsume(rule, 4010, "Village_Wind", 202_000L);
    check(!tooFast.allowed(), "second use within cooldown window is rejected");
    check(tooFast.reason() == RejectReason.COOLDOWN_ACTIVE, "cooldown rejection returns COOLDOWN_ACTIVE");

    Decision use2 = cooldownGuard.verifyAndConsume(rule, 4010, "Village_Wind", 203_000L);
    check(use2.allowed() && use2.usedCount() == 2, "second use after cooldown passes");

    Decision use3 = cooldownGuard.verifyAndConsume(rule, 4010, "Village_Wind", 210_000L);
    check(!use3.allowed(), "third use beyond maxUses is rejected");
    check(
        use3.reason() == RejectReason.REPLAY_LIMIT_EXCEEDED,
        "exceeding configured maxUses returns REPLAY_LIMIT_EXCEEDED");
  }

  private void testReadOnlyDatabaseRuleLookupAndRequireAllowed() throws Exception {
    Path dbFile = Files.createTempFile("l018-teleport-guard-", ".db");
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS quest_rule_definition("
                + "quest_id TEXT PRIMARY KEY, category TEXT NOT NULL, level INTEGER NOT NULL, "
                + "definition_xml TEXT NOT NULL, source TEXT NOT NULL DEFAULT '')");
        st.execute(
            "INSERT INTO quest_rule_definition VALUES('Q_DB_TELEPORT','MAIN',15,"
                + "'<Quest><TeleportToVillage><VillageId value=\"Ep01Village01\"/></TeleportToVillage></Quest>',"
                + "'test')");
      }

      L018CutsceneLockManager_PR883 lockManager = new L018CutsceneLockManager_PR883();
      L018VillageTeleportGuard guard = new L018VillageTeleportGuard(lockManager, Policy.DEFAULT);
      try (Connection conn = db.open()) {
        guard.requireAllowed(conn, 5001, "Q_DB_TELEPORT", "Ep01Village01", 300_000L);
        check(
            guard.currentUsedCount(5001, "Q_DB_TELEPORT") == 1,
            "requireAllowed via Connection succeeds for authorized DB rule");

        boolean rejected = false;
        try {
          guard.requireAllowed(conn, 5001, "Q_DB_TELEPORT", "Ep01Village01", 301_000L);
        } catch (BusinessRejectionException expected) {
          rejected = true;
        }
        check(rejected, "requireAllowed throws BusinessRejectionException on replay");
      }
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
    }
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
