// 【模块职责】L071 红队渗透与模糊测试：验证活动本显式白名单拒绝普通副本，以及无战斗实例/缺举证 6 秒空刷 100% 拒绝且金币经验零增长。
// 【上游入口与下游输出】独立 main 入口在隔离临时 SQLite 库与 Netty EmbeddedChannel 中压测 L071_EventHuntingClearGuard。
// 【线程模型与不变量】单线程确定性矩阵 + 实时在线 Session 快照验证；正常击杀/结算 100% 发奖，未挂载战斗实例或普通本 100% 拒绝且余额不变。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L071_EventHuntingClearGuard 或 StageEventLimitStore 后执行本套件回归。

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Comparator;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.StageEventLimitStore;
import org.jfzr.redteam.guards.L071_EventHuntingClearGuard;
import org.jfzr.redteam.guards.L071_EventHuntingClearGuard.ClearAuthorization;
import org.jfzr.redteam.guards.L071_EventHuntingClearGuard.ClearSettlementOutcome;
import org.jfzr.redteam.guards.L071_EventHuntingClearGuard.ExplicitRuleDecision;
import org.jfzr.redteam.guards.L071_EventHuntingClearGuard.OnlineClearSnapshot;
import org.jfzr.session.Session;

public final class L071_EventHuntingClearFuzzTest {
  private static final String NORMAL_STAGE = "NormalStage_01";
  private static final String EVENT_STAGE = "EventStage_L071_Hunt";
  private static final String DISABLED_EVENT_STAGE = "EventStage_L071_Disabled";
  private static final long BASE_NOW_MS = 1_780_000_000_000L;
  private static final long SIX_SECONDS_MS = 6_000L;
  private static int assertions;

  private L071_EventHuntingClearFuzzTest() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L071_EventHuntingClearFuzzTest failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l071-event-hunting-fuzz-");
    Path dbPath = tempDir.resolve("l071_event_hunting.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedFixture(db, dao);

      testNormalStageWhitelistRejected(db);
      testEnabledAndDisabledEventRules(db);
      testMissingRuleTableFailClosed(tempDir);
      testNoCombatInstanceAtSixSecondsZeroGrowth(db);
      testCombatInstanceWithoutClearProofRejected(db);
      testValidCombatKillProofGrantsRewardOnce(db);
      testValidSettlementDoneGrantsReward(db);
      testRealOnlineSessionSnapshots(db);
      testExhaustiveSnapshotAndFuzzMatrix(db);

      System.out.println(
          "PASS: L071_EventHuntingClearFuzzTest (assertions=" + assertions + ")");
    } finally {
      deleteRecursive(tempDir);
    }
  }

  private static void seedFixture(Database db, P12WaveStateDao dao) throws SQLException {
    dao.runAtomic(
        true,
        conn -> {
          StageEventLimitStore.ensureSchema(conn);
          return null;
        });
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS StageInfo (Id TEXT PRIMARY KEY, StageType TEXT)");
      st.executeUpdate(
          "INSERT OR REPLACE INTO StageInfo(Id, StageType) VALUES('"
              + NORMAL_STAGE
              + "', 'STAGE')");
      st.executeUpdate(
          "INSERT OR REPLACE INTO StageInfo(Id, StageType) VALUES('Village_01', 'VILLAGE')");
      st.executeUpdate(
          "INSERT OR REPLACE INTO StageInfo(Id, StageType) VALUES('"
              + EVENT_STAGE
              + "', 'STAGE')");
      st.executeUpdate("INSERT OR REPLACE INTO account(id, login) VALUES(7101, 'l071_acct')");
      for (int charId = 7101; charId <= 7105; charId++) {
        int slot = charId - 7101;
        st.executeUpdate(
            "INSERT OR REPLACE INTO game_character(id, account_id, slot_index, name, level, exp, gold) "
                + "VALUES("
                + charId
                + ", 7101, "
                + slot
                + ", 'Hero"
                + charId
                + "', 60, 1000, 10000)");
      }
    }
    StageEventLimitStore.configureStageLimitRule(dao, EVENT_STAGE, 3, 10, true, 20);
    StageEventLimitStore.configureStageLimitRule(dao, DISABLED_EVENT_STAGE, 3, 10, false, 1);
  }

  /**
   * 验收项 1：普通副本 NormalStage_01（虽存在于 StageInfo 且非 VILLAGE）发起活动开本 100% 拒绝。
   */
  private static void testNormalStageWhitelistRejected(Database db) throws SQLException {
    try (Connection conn = db.open()) {
      String[] variants = {
        NORMAL_STAGE,
        NORMAL_STAGE.toLowerCase(),
        "  " + NORMAL_STAGE + "  ",
        "Village_01",
        "",
        "   ",
        null
      };
      for (String candidate : variants) {
        ExplicitRuleDecision decision =
            L071_EventHuntingClearGuard.requireExplicitEventRule(conn, candidate);
        check(!decision.allowed(), "normal/invalid stage must be rejected: " + candidate);
        check(decision.rule() == null, "rejected decision must not synthesize rule: " + candidate);
      }
    }
  }

  private static void testEnabledAndDisabledEventRules(Database db) throws SQLException {
    try (Connection conn = db.open()) {
      ExplicitRuleDecision ok =
          L071_EventHuntingClearGuard.requireExplicitEventRule(conn, EVENT_STAGE);
      check(ok.allowed(), "configured enabled=1 event stage allowed");
      check(EVENT_STAGE.equals(ok.rule().stageKey()), "canonical stageKey preserved");
      check(ok.rule().minLevel() == 20, "configured minLevel preserved");

      ExplicitRuleDecision caseOk =
          L071_EventHuntingClearGuard.requireExplicitEventRule(conn, EVENT_STAGE.toLowerCase());
      check(caseOk.allowed(), "case-insensitive lookup matches explicit rule");

      ExplicitRuleDecision disabled =
          L071_EventHuntingClearGuard.requireExplicitEventRule(conn, DISABLED_EVENT_STAGE);
      check(!disabled.allowed(), "disabled event rule (enabled=0) rejected");
      check(
          L071_EventHuntingClearGuard.REASON_RULE_DISABLED.equals(disabled.reason()),
          "disabled reason recorded");
    }
  }

  private static void testMissingRuleTableFailClosed(Path tempDir) throws Exception {
    Path emptyDbPath = tempDir.resolve("empty_no_rules.sqlite");
    try (Database emptyDb = new Database(emptyDbPath.toString());
        Connection conn = emptyDb.open()) {
      ExplicitRuleDecision d =
          L071_EventHuntingClearGuard.requireExplicitEventRule(conn, EVENT_STAGE);
      check(!d.allowed(), "missing rule table must fail-closed");
      check(
          L071_EventHuntingClearGuard.REASON_RULE_TABLE_MISSING.equals(d.reason()),
          "missing table reason recorded");
    }
  }

  /**
   * 验收项 2：合法配置活动本在无战斗实例挂载时 6 秒发结算包 100% 拒绝且金币/经验零增长。
   */
  private static void testNoCombatInstanceAtSixSecondsZeroGrowth(Database db) throws SQLException {
    int charId = 7101;
    long startedAt = BASE_NOW_MS;
    long settleAt = startedAt + SIX_SECONDS_MS;
    try (Connection conn = db.open()) {
      insertActiveHuntingSession(conn, charId, EVENT_STAGE, startedAt);
      long expBefore = queryCharColumn(conn, charId, "exp");
      long goldBefore = queryCharColumn(conn, charId, "gold");

      OnlineClearSnapshot noCombat =
          new OnlineClearSnapshot(true, EVENT_STAGE, true, false, false, false, false, 0);
      for (int i = 0; i < 20; i++) {
        ClearAuthorization auth =
            L071_EventHuntingClearGuard.authorizeOnlineHuntingClear(
                noCombat, EVENT_STAGE, startedAt, settleAt + i * 1000L);
        check(
            auth == ClearAuthorization.SOFT_REJECT,
            "no combat instance at T+6s must SOFT_REJECT (iter=" + i + ")");

        ClearSettlementOutcome outcome =
            L071_EventHuntingClearGuard.settleGuardedOnlineHuntingClear(
                conn, charId, noCombat, settleAt + i * 1000L);
        check(outcome.authorization() == ClearAuthorization.SOFT_REJECT, "settlement soft rejects");
        check(!outcome.closed() && !outcome.rewardGranted(), "no reward granted without combat");
      }

      check(queryCharColumn(conn, charId, "exp") == expBefore, "zero exp growth without combat");
      check(queryCharColumn(conn, charId, "gold") == goldBefore, "zero gold growth without combat");
      check(queryLedgerCount(conn, charId) == 0, "zero ledger entries without combat");
    }
  }

  private static void testCombatInstanceWithoutClearProofRejected(Database db) throws SQLException {
    int charId = 7102;
    long startedAt = BASE_NOW_MS;
    long settleAt = startedAt + SIX_SECONDS_MS;
    try (Connection conn = db.open()) {
      insertActiveHuntingSession(conn, charId, EVENT_STAGE, startedAt);
      long expBefore = queryCharColumn(conn, charId, "exp");
      long goldBefore = queryCharColumn(conn, charId, "gold");

      OnlineClearSnapshot[] badSnapshots = {
        new OnlineClearSnapshot(true, EVENT_STAGE, true, true, false, false, false, 0),
        new OnlineClearSnapshot(true, EVENT_STAGE, true, true, false, true, false, 15),
        new OnlineClearSnapshot(true, EVENT_STAGE, true, true, false, true, true, 0),
        new OnlineClearSnapshot(true, EVENT_STAGE, true, true, false, false, true, 12)
      };
      for (int i = 0; i < badSnapshots.length; i++) {
        ClearSettlementOutcome out =
            L071_EventHuntingClearGuard.settleGuardedOnlineHuntingClear(
                conn, charId, badSnapshots[i], settleAt);
        check(
            out.authorization() == ClearAuthorization.SOFT_REJECT,
            "missing clear proof rejected case=" + i);
        check(!out.rewardGranted(), "no reward on missing clear proof case=" + i);
      }

      // Stage mismatch must hard-reject and fail the active session
      OnlineClearSnapshot wrongStage =
          new OnlineClearSnapshot(true, NORMAL_STAGE, true, true, true, true, true, 10);
      ClearSettlementOutcome mismatch =
          L071_EventHuntingClearGuard.settleGuardedOnlineHuntingClear(
              conn, charId, wrongStage, settleAt);
      check(
          mismatch.authorization() == ClearAuthorization.HARD_REJECT_FAIL_SESSION,
          "stage mismatch returns HARD_REJECT_FAIL_SESSION");
      check(queryCharColumn(conn, charId, "exp") == expBefore, "zero exp after rejected proofs");
      check(queryCharColumn(conn, charId, "gold") == goldBefore, "zero gold after rejected proofs");
    }
  }

  /**
   * 验收项 3a：合法活动本挂载战斗实例并完成击杀举证后 100% 正常发奖，且重放不二次发奖。
   */
  private static void testValidCombatKillProofGrantsRewardOnce(Database db) throws SQLException {
    int charId = 7103;
    long startedAt = BASE_NOW_MS;
    long settleAt = startedAt + SIX_SECONDS_MS;
    try (Connection conn = db.open()) {
      insertActiveHuntingSession(conn, charId, EVENT_STAGE, startedAt);
      long expBefore = queryCharColumn(conn, charId, "exp");
      long goldBefore = queryCharColumn(conn, charId, "gold");

      // minLevel=20 -> tier = (20 + 9) / 10 = 2
      OnlineClearSnapshot validKill =
          new OnlineClearSnapshot(true, EVENT_STAGE, true, true, false, true, true, 8);
      ClearSettlementOutcome first =
          L071_EventHuntingClearGuard.settleGuardedOnlineHuntingClear(
              conn, charId, validKill, settleAt);
      check(first.authorization() == ClearAuthorization.AUTHORIZED, "valid kill proof authorized");
      check(first.closed() && first.rewardGranted(), "valid kill proof grants reward");
      check(first.expGranted() == 4_000L, "tier-2 exp granted (4000)");
      check(first.goldGranted() == 10_000L, "tier-2 gold granted (10000)");
      check(queryCharColumn(conn, charId, "exp") == expBefore + 4_000L, "exp persisted");
      check(queryCharColumn(conn, charId, "gold") == goldBefore + 10_000L, "gold persisted");
      check(queryLedgerCount(conn, charId) == 1, "one ledger entry written");

      // Replay must be rejected
      ClearSettlementOutcome replay =
          L071_EventHuntingClearGuard.settleGuardedOnlineHuntingClear(
              conn, charId, validKill, settleAt + 1000L);
      check(!replay.rewardGranted(), "replay grants no duplicate reward");
      check(queryCharColumn(conn, charId, "gold") == goldBefore + 10_000L, "gold unchanged replay");
    }
  }

  /**
   * 验收项 3b：合法活动本挂载战斗实例并完成 settlementDone 后 100% 正常发奖。
   */
  private static void testValidSettlementDoneGrantsReward(Database db) throws SQLException {
    int charId = 7104;
    long startedAt = BASE_NOW_MS;
    long settleAt = startedAt + SIX_SECONDS_MS;
    try (Connection conn = db.open()) {
      insertActiveHuntingSession(conn, charId, EVENT_STAGE, startedAt);
      long expBefore = queryCharColumn(conn, charId, "exp");
      long goldBefore = queryCharColumn(conn, charId, "gold");

      OnlineClearSnapshot settled =
          new OnlineClearSnapshot(true, EVENT_STAGE, true, true, true, false, false, 0);
      ClearSettlementOutcome outcome =
          L071_EventHuntingClearGuard.settleGuardedOnlineHuntingClear(
              conn, charId, settled, settleAt);
      check(outcome.authorization() == ClearAuthorization.AUTHORIZED, "settlementDone authorized");
      check(outcome.closed() && outcome.rewardGranted(), "settlementDone grants reward");
      check(queryCharColumn(conn, charId, "exp") == expBefore + 4_000L, "exp persisted settled");
      check(queryCharColumn(conn, charId, "gold") == goldBefore + 10_000L, "gold persisted settled");
    }
  }

  /**
   * 使用真实 Netty EmbeddedChannel + Session + StageCombatState 验证快照采集与举证闭环。
   */
  private static void testRealOnlineSessionSnapshots(Database db) throws SQLException {
    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session session = new Session("l071-fuzz-online", ch, null);
      session.characterId(7105);
      session.accountId(7101L);
      session.currentStage(EVENT_STAGE);

      long startedAt = BASE_NOW_MS;
      long settleAt = startedAt + SIX_SECONDS_MS;

      // 1. Fresh session in stage without dungeonRunId / monsters / settlement -> !hasCombatInstance
      OnlineClearSnapshot bareSnap =
          L071_EventHuntingClearGuard.captureOnlineClearSnapshot(session);
      check(bareSnap.online() && bareSnap.inCombatDungeon(), "bare session is online in stage");
      check(!bareSnap.hasCombatInstance(), "bare session has no combat instance");
      check(
          L071_EventHuntingClearGuard.authorizeOnlineHuntingClear(
                  session, EVENT_STAGE, startedAt, settleAt)
              == ClearAuthorization.SOFT_REJECT,
          "real bare session at T+6s is SOFT_REJECT");

      // 2. Mount combat instance (runId) without clear proof -> still SOFT_REJECT
      session.dungeonRunId("l071-run-7105");
      OnlineClearSnapshot unprovedSnap =
          L071_EventHuntingClearGuard.captureOnlineClearSnapshot(session);
      check(unprovedSnap.hasCombatInstance(), "mounted session has combat instance");
      check(
          L071_EventHuntingClearGuard.authorizeOnlineHuntingClear(
                  session, EVENT_STAGE, startedAt, settleAt)
              == ClearAuthorization.SOFT_REJECT,
          "mounted session without clear proof is SOFT_REJECT");

      // 3. Complete sector clear + combat hits on owner lane (0 alive monsters) -> AUTHORIZED
      session.clearedSectors().add("Sector01");
      session.combatHits(5);
      OnlineClearSnapshot clearedSnap =
          L071_EventHuntingClearGuard.captureOnlineClearSnapshot(session);
      check(clearedSnap.hasCombatInstance(), "cleared session has combat instance");
      check(
          clearedSnap.hasClearedSector()
              && clearedSnap.monstersCleared()
              && clearedSnap.combatHits() == 5,
          "cleared session captured real kill proof on EmbeddedChannel lane");
      try (Connection conn = db.open()) {
        insertActiveHuntingSession(conn, 7105, EVENT_STAGE, startedAt);
        ClearSettlementOutcome out =
            L071_EventHuntingClearGuard.settleGuardedOnlineHuntingClear(
                conn, 7105, clearedSnap, settleAt);
        check(out.authorization() == ClearAuthorization.AUTHORIZED, "real session settled OK");
        check(out.rewardGranted(), "real session settled grants reward");
      }
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void testExhaustiveSnapshotAndFuzzMatrix(Database db) throws SQLException {
    long startedAt = BASE_NOW_MS;
    long settleAt = startedAt + SIX_SECONDS_MS;
    // Exhaustive truth table over all 5 boolean proof flags when online=true & inCombatDungeon=true
    for (int mask = 0; mask < 32; mask++) {
      boolean hasCombat = (mask & 1) != 0;
      boolean settled = (mask & 2) != 0;
      boolean clearedSector = (mask & 4) != 0;
      boolean monstersCleared = (mask & 8) != 0;
      int hits = (mask & 16) != 0 ? 3 : 0;
      OnlineClearSnapshot snap =
          new OnlineClearSnapshot(
              true, EVENT_STAGE, true, hasCombat, settled, clearedSector, monstersCleared, hits);
      ClearAuthorization actual =
          L071_EventHuntingClearGuard.authorizeOnlineHuntingClear(
              snap, EVENT_STAGE, startedAt, settleAt);
      boolean expectedAllow =
          hasCombat && (settled || (clearedSector && monstersCleared && hits > 0));
      ClearAuthorization expected =
          expectedAllow ? ClearAuthorization.AUTHORIZED : ClearAuthorization.SOFT_REJECT;
      check(actual == expected, "truth table mismatch mask=" + mask);
    }

    // Randomized StageInfo normal maps must 100% be rejected by requireExplicitEventRule
    Random rng = new Random(0x71071BEEFL);
    try (Connection conn = db.open()) {
      for (int i = 0; i < 64; i++) {
        String normalMap = "NormalStage_Fuzz_" + rng.nextInt(100_000);
        try (PreparedStatement ps =
            conn.prepareStatement(
                "INSERT OR REPLACE INTO StageInfo(Id, StageType) VALUES(?, 'STAGE')")) {
          ps.setString(1, normalMap);
          ps.executeUpdate();
        }
        ExplicitRuleDecision d =
            L071_EventHuntingClearGuard.requireExplicitEventRule(conn, normalMap);
        check(!d.allowed(), "fuzzed StageInfo normal map rejected: " + normalMap);
      }
    }
  }

  private static void insertActiveHuntingSession(
      Connection conn, int charId, String stageKey, long startedAt) throws SQLException {
    String sql =
        "INSERT OR REPLACE INTO g12_npc_hunting_session "
            + "(character_id, stage_key, state, started_at, ended_at) "
            + "VALUES (?, ?, 'ACTIVE', ?, 0)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setString(2, stageKey);
      ps.setLong(3, startedAt);
      ps.executeUpdate();
    }
  }

  private static long queryCharColumn(Connection conn, int charId, String col) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT " + col + " FROM game_character WHERE id = ?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int queryLedgerCount(Connection conn, int charId) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT COUNT(*) FROM g12_npc_hunting_reward_ledger WHERE character_id = ?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
