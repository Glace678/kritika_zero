// 【模块职责】复现副本死亡态切扇区满血脱死与 0x3BBF 死亡态通关结算漏洞，并验证 L061_DeadStateSectorClearGuard 的拦截与零误杀边界。
// 【上游入口与下游输出】直接以独立 main 入口运行；通过反射对照未接线基线行为，并验证胶囊在死亡/非有限血量/哨兵/存活/城镇/并发/回退开关下的决策与计数。
// 【线程模型与不变量】无数据库、无网络依赖；多线程并发压测验证无状态决策线程安全且零未捕获异常。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅用于验证 L061 死亡态切图与结算防线，不得放宽任何边界断言或跳过基线漏洞对照。
package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.protocol.ActorEquipmentStatusSync;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.redteam.guards.L056_DeadStateGateGuard;
import org.jfzr.redteam.guards.L061_DeadStateSectorClearGuard;
import org.jfzr.redteam.guards.L061_DeadStateSectorClearGuard.Decision;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * Standalone red-team reproduction and boundary verification suite for {@link
 * L061_DeadStateSectorClearGuard}.
 */
public final class L061_DeadStateBypassTest {
  private L061_DeadStateBypassTest() {}

  public static void main(String[] args) throws Exception {
    verifyBaselineStageClearAllowsDeadSession();
    verifyBaselineCrossStageResetRefillsDeadHp();
    verifyL056WhitelistContractAlignment();
    verifyDeadStateBlocksSectorChangeAndStageClear();
    verifyNonFiniteAndCorruptedNegativeHpBlocked();
    verifyUninitializedSentinelAllowed();
    verifyAliveVillagePreCharNullZeroFalsePositives();
    verifyEmergencyKillSwitchRollback();
    verifyConcurrentThreadSafetyAndAuditCounts();

    System.out.println(
        "PASS: L061_DeadStateBypassTest verified baseline exploits, dead-state blocks "
            + "(0xD753/0x3BBF), non-finite HP, -1.0 sentinel pass-through, alive/village/pre-char "
            + "zero false positives, L056 whitelist alignment, kill-switch rollback, and concurrency.");
  }

  private static void verifyBaselineStageClearAllowsDeadSession() throws Exception {
    Session dead = newSession(1001, false, 0.0);
    dead.currentStage("Ep01Stage01");
    dead.combatSector("Sector03_Boss");
    dead.combatBossSector(true);
    dead.dungeonRunId("run-dead-clear-1001");
    publishSettlementDone(dead.stageRoom().combat());

    Class<?> clearClass = Class.forName("org.jfzr.handler.StageClearRewards");
    Method hasClearAuthority =
        clearClass.getDeclaredMethod("hasClearAuthority", Session.class, String.class);
    hasClearAuthority.setAccessible(true);
    boolean baselineAllowed = (boolean) hasClearAuthority.invoke(null, dead, "Ep01Stage01");
    assertTrue(
        baselineAllowed,
        "baseline unwired StageClearRewards.hasClearAuthority should return true at combatPlayerHp==0.0");

    Decision guarded = L061_DeadStateSectorClearGuard.evaluateStageClear(dead);
    assertTrue(!guarded.allowed(), "L061 guard must deny dead session stage clear");
    assertEq(
        L061_DeadStateSectorClearGuard.REASON_DEAD_CLEAR_DENY,
        guarded.reasonCode(),
        "stage clear deny reason");
  }

  private static void verifyBaselineCrossStageResetRefillsDeadHp() throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session dead = new Session("l061-dead-cross-1002", channel, Stage.GAME);
      dead.characterId(1002);
      dead.villageEntry(false);
      dead.combatPlayerHp(0.0);
      dead.currentStage("Ep01Stage01");
      dead.combatSector("Sector02");
      dead.dungeonRunId("run-dead-cross-1002");

      Decision guardedBeforeTransfer = L061_DeadStateSectorClearGuard.evaluateSectorChange(dead);
      assertTrue(
          !guardedBeforeTransfer.allowed(),
          "L061 guard must block 0xD753 before cross-stage HP reset chain");

      Class<?> lifecycleClass = Class.forName("org.jfzr.handler.StageLifecycleRouter");
      Method resetRunCombatState =
          lifecycleClass.getDeclaredMethod(
              "resetRunCombatState", Session.class, boolean.class, String.class);
      resetRunCombatState.setAccessible(true);
      resetRunCombatState.invoke(null, dead, false, "run-next-stage-1002");
      assertTrue(
          L061_DeadStateSectorClearGuard.isUninitializedHpSentinel(dead.combatPlayerHp()),
          "baseline resetRunCombatState resets dead HP 0.0 to -1.0 sentinel");

      Method updateCombatPlayerHp =
          ActorEquipmentStatusSync.class.getDeclaredMethod(
              "updateCombatPlayerHp", Session.class, Map.class);
      updateCombatPlayerHp.setAccessible(true);
      updateCombatPlayerHp.invoke(null, dead, Map.of("MaxHp", 5000.0));
      assertTrue(
          Double.compare(dead.combatPlayerHp(), 5000.0) == 0,
          "baseline ActorEquipmentStatusSync refills -1.0 sentinel to MaxHp=5000.0 without revive stone");
    } finally {
      channel.close();
    }
  }

  private static void verifyL056WhitelistContractAlignment() {
    Set<Integer> l056Whitelist = L056_DeadStateGateGuard.whitelistedOpcodes();
    assertTrue(
        !l056Whitelist.contains(L061_DeadStateSectorClearGuard.OP_CHANGE_SECTOR),
        "0xD753 must NOT be in L056 dead-state whitelist");
    assertTrue(
        !l056Whitelist.contains(L061_DeadStateSectorClearGuard.OP_STAGE_CLEAR),
        "0x3BBF must NOT be in L056 dead-state whitelist");
    assertTrue(
        L061_DeadStateSectorClearGuard.isAlignedWithL056Whitelist(),
        "L061 guard must report alignment with L056 whitelist");
    assertTrue(
        L061_DeadStateSectorClearGuard.isAllowedDeadStateEscapeOpcode(
            L056_DeadStateGateGuard.OP_COMBAT_REVIVE),
        "0xBF61 combat revive must remain allowed escape opcode");
    assertTrue(
        L061_DeadStateSectorClearGuard.isAllowedDeadStateEscapeOpcode(
            L056_DeadStateGateGuard.OP_RETURN_VILLAGE),
        "0x943F return village must remain allowed escape opcode");
    assertTrue(
        !L061_DeadStateSectorClearGuard.isAllowedDeadStateEscapeOpcode(
            L061_DeadStateSectorClearGuard.OP_CHANGE_SECTOR),
        "0xD753 must not be an allowed escape opcode");
    assertTrue(
        !L061_DeadStateSectorClearGuard.isAllowedDeadStateEscapeOpcode(
            L061_DeadStateSectorClearGuard.OP_STAGE_CLEAR),
        "0x3BBF must not be an allowed escape opcode");
  }

  private static void verifyDeadStateBlocksSectorChangeAndStageClear() {
    L061_DeadStateSectorClearGuard.resetAuditStateForTest();
    for (double deadHp : new double[] {0.0, -0.0}) {
      Session dead = newSession(2001, false, deadHp);
      assertTrue(L061_DeadStateSectorClearGuard.isDeadState(dead), "isDeadState for hp=" + deadHp);

      Decision sectorDecision = L061_DeadStateSectorClearGuard.evaluateSectorChange(dead);
      assertTrue(!sectorDecision.allowed(), "sector change must be denied at hp=" + deadHp);
      assertTrue(sectorDecision.deadStateActive(), "deadStateActive must be true");
      assertEq("0xD753", sectorDecision.opcodeHex(), "sector opcode hex");
      assertEq(
          L061_DeadStateSectorClearGuard.REASON_DEAD_SECTOR_DENY,
          sectorDecision.reasonCode(),
          "sector deny reason");

      Decision clearDecision = L061_DeadStateSectorClearGuard.evaluateStageClear(dead);
      assertTrue(!clearDecision.allowed(), "stage clear must be denied at hp=" + deadHp);
      assertTrue(clearDecision.deadStateActive(), "deadStateActive must be true");
      assertEq("0x3BBF", clearDecision.opcodeHex(), "clear opcode hex");
      assertEq(
          L061_DeadStateSectorClearGuard.REASON_DEAD_CLEAR_DENY,
          clearDecision.reasonCode(),
          "clear deny reason");

      assertTrue(L061_DeadStateSectorClearGuard.shouldBlockSectorChange(dead), "shouldBlockSectorChange");
      assertTrue(L061_DeadStateSectorClearGuard.shouldBlockStageClear(dead), "shouldBlockStageClear");
    }
    assertEq(2L, L061_DeadStateSectorClearGuard.sectorChangeBlockedHits(), "sector blocked hits");
    assertEq(2L, L061_DeadStateSectorClearGuard.stageClearBlockedHits(), "clear blocked hits");
    assertEq(4L, L061_DeadStateSectorClearGuard.blockedHits(), "total blocked hits");
  }

  private static void verifyNonFiniteAndCorruptedNegativeHpBlocked() {
    double[] invalidHps = {
      Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -0.5, -50.0
    };
    for (double hp : invalidHps) {
      Session bad = newSession(2002, false, hp);
      assertTrue(L061_DeadStateSectorClearGuard.isDeadState(bad), "expected dead state for hp=" + hp);
      assertTrue(
          !L061_DeadStateSectorClearGuard.evaluateSectorChange(bad).allowed(),
          "sector change denied for hp=" + hp);
      assertTrue(
          !L061_DeadStateSectorClearGuard.evaluateStageClear(bad).allowed(),
          "stage clear denied for hp=" + hp);
    }
  }

  private static void verifyUninitializedSentinelAllowed() {
    Session entering = newSession(3001, false, L061_DeadStateSectorClearGuard.UNINITIALIZED_HP_SENTINEL);
    assertTrue(
        !L061_DeadStateSectorClearGuard.isDeadState(entering),
        "-1.0 sentinel must NOT be treated as dead state");
    Decision sectorDecision = L061_DeadStateSectorClearGuard.evaluateSectorChange(entering);
    assertTrue(sectorDecision.allowed(), "-1.0 sentinel must allow sector change");
    assertTrue(!sectorDecision.deadStateActive(), "-1.0 sentinel deadStateActive=false");
    assertEq(
        L061_DeadStateSectorClearGuard.REASON_UNINITIALIZED_HP,
        sectorDecision.reasonCode(),
        "sentinel sector reason");

    Decision clearDecision = L061_DeadStateSectorClearGuard.evaluateStageClear(entering);
    assertTrue(clearDecision.allowed(), "-1.0 sentinel must allow stage clear gate");
    assertEq(
        L061_DeadStateSectorClearGuard.REASON_UNINITIALIZED_HP,
        clearDecision.reasonCode(),
        "sentinel clear reason");
    assertTrue(!L061_DeadStateSectorClearGuard.shouldBlockSectorChange(entering), "sentinel not blocked");
    assertTrue(!L061_DeadStateSectorClearGuard.shouldBlockStageClear(entering), "sentinel not blocked");
  }

  private static void verifyAliveVillagePreCharNullZeroFalsePositives() {
    for (double aliveHp : new double[] {0.001, 1.0, 2500.0}) {
      Session alive = newSession(4001, false, aliveHp);
      assertTrue(!L061_DeadStateSectorClearGuard.isDeadState(alive), "alive hp=" + aliveHp);
      assertAllowed(
          L061_DeadStateSectorClearGuard.evaluateSectorChange(alive),
          L061_DeadStateSectorClearGuard.REASON_ALIVE);
      assertAllowed(
          L061_DeadStateSectorClearGuard.evaluateStageClear(alive),
          L061_DeadStateSectorClearGuard.REASON_ALIVE);
    }

    for (double villageHp : new double[] {0.0, -1.0, Double.NaN, 100.0}) {
      Session village = newSession(4002, true, villageHp);
      assertTrue(!L061_DeadStateSectorClearGuard.isDeadState(village), "village hp=" + villageHp);
      assertAllowed(
          L061_DeadStateSectorClearGuard.evaluateSectorChange(village),
          L061_DeadStateSectorClearGuard.REASON_VILLAGE_STATE);
      assertAllowed(
          L061_DeadStateSectorClearGuard.evaluateStageClear(village),
          L061_DeadStateSectorClearGuard.REASON_VILLAGE_STATE);
    }

    Session preChar = newSession(0, false, 0.0);
    assertTrue(!L061_DeadStateSectorClearGuard.isDeadState(preChar), "pre-character not dead");
    assertAllowed(
        L061_DeadStateSectorClearGuard.evaluateSectorChange(preChar),
        L061_DeadStateSectorClearGuard.REASON_PRE_CHARACTER);
    assertAllowed(
        L061_DeadStateSectorClearGuard.evaluateStageClear(preChar),
        L061_DeadStateSectorClearGuard.REASON_PRE_CHARACTER);

    assertTrue(!L061_DeadStateSectorClearGuard.isDeadState(null), "null session not dead");
    assertAllowed(
        L061_DeadStateSectorClearGuard.evaluateSectorChange(null),
        L061_DeadStateSectorClearGuard.REASON_NO_SESSION);
    assertAllowed(
        L061_DeadStateSectorClearGuard.evaluateStageClear(null),
        L061_DeadStateSectorClearGuard.REASON_NO_SESSION);
  }

  private static void verifyEmergencyKillSwitchRollback() {
    String previous = System.getProperty(L061_DeadStateSectorClearGuard.ENABLED_PROPERTY);
    try {
      System.setProperty(L061_DeadStateSectorClearGuard.ENABLED_PROPERTY, "false");
      assertTrue(!L061_DeadStateSectorClearGuard.isEnabled(), "kill switch should disable guard");
      Session dead = newSession(5001, false, 0.0);
      assertAllowed(
          L061_DeadStateSectorClearGuard.evaluateSectorChange(dead),
          L061_DeadStateSectorClearGuard.REASON_GUARD_DISABLED);
      assertAllowed(
          L061_DeadStateSectorClearGuard.evaluateStageClear(dead),
          L061_DeadStateSectorClearGuard.REASON_GUARD_DISABLED);
      assertTrue(!L061_DeadStateSectorClearGuard.shouldBlockSectorChange(dead), "disabled pass-through");
      assertTrue(!L061_DeadStateSectorClearGuard.shouldBlockStageClear(dead), "disabled pass-through");
    } finally {
      if (previous == null) {
        System.clearProperty(L061_DeadStateSectorClearGuard.ENABLED_PROPERTY);
      } else {
        System.setProperty(L061_DeadStateSectorClearGuard.ENABLED_PROPERTY, previous);
      }
    }
    assertTrue(L061_DeadStateSectorClearGuard.isEnabled(), "guard restored after clearing property");
  }

  private static void verifyConcurrentThreadSafetyAndAuditCounts() throws Exception {
    L061_DeadStateSectorClearGuard.resetAuditStateForTest();
    int workers = 4;
    int iterations = 250;
    ExecutorService pool = Executors.newFixedThreadPool(workers);
    try {
      List<Callable<Integer>> tasks = new ArrayList<>();
      for (int worker = 0; worker < workers; worker++) {
        final int charId = 6000 + worker;
        tasks.add(() -> runConcurrentWorker(charId, iterations));
      }
      for (Future<Integer> future : pool.invokeAll(tasks)) {
        assertEq(iterations * 2, future.get(), "per-worker blocked count");
      }
      assertEq(
          (long) workers * iterations,
          L061_DeadStateSectorClearGuard.sectorChangeBlockedHits(),
          "concurrent sector blocked hits");
      assertEq(
          (long) workers * iterations,
          L061_DeadStateSectorClearGuard.stageClearBlockedHits(),
          "concurrent clear blocked hits");
      assertEq(
          (long) workers * iterations * 2L,
          L061_DeadStateSectorClearGuard.blockedHits(),
          "concurrent total blocked hits");
    } finally {
      pool.shutdownNow();
    }
  }

  private static int runConcurrentWorker(int charId, int iterations) {
    Session dead = newSession(charId, false, 0.0);
    Session alive = newSession(charId + 100, false, 1200.0);
    Session sentinel = newSession(charId + 200, false, -1.0);
    int blocked = 0;
    for (int i = 0; i < iterations; i++) {
      if (L061_DeadStateSectorClearGuard.shouldBlockSectorChange(dead)) {
        blocked++;
      }
      if (L061_DeadStateSectorClearGuard.shouldBlockStageClear(dead)) {
        blocked++;
      }
      assertTrue(!L061_DeadStateSectorClearGuard.shouldBlockSectorChange(alive), "alive allowed");
      assertTrue(!L061_DeadStateSectorClearGuard.shouldBlockStageClear(sentinel), "sentinel allowed");
    }
    return blocked;
  }

  private static void publishSettlementDone(StageCombatState combat) throws Exception {
    Field settlementField = StageCombatState.class.getDeclaredField("settlement");
    settlementField.setAccessible(true);
    Object settlement = settlementField.get(combat);
    Method publish = settlement.getClass().getDeclaredMethod("publish");
    publish.setAccessible(true);
    synchronized (combat) {
      publish.invoke(settlement);
    }
    assertTrue(combat.settlementDone(), "settlementDone must be true after publish()");
  }

  private static Session newSession(int characterId, boolean villageEntry, double hp) {
    Session session = new Session("l061-dead-test-" + characterId, null, Stage.GAME);
    session.characterId(characterId);
    session.villageEntry(villageEntry);
    session.combatPlayerHp(hp);
    return session;
  }

  private static void assertAllowed(Decision decision, String expectedReason) {
    assertTrue(decision.allowed(), "expected allowed for reason=" + expectedReason);
    assertTrue(!decision.deadStateActive(), "expected deadStateActive=false");
    assertEq(expectedReason, decision.reasonCode(), "decision reasonCode");
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }

  private static void assertEq(long expected, long actual, String message) {
    if (expected != actual) {
      throw new AssertionError(message + " expected=" + expected + " actual=" + actual);
    }
  }

  private static void assertEq(String expected, String actual, String message) {
    if (!expected.equals(actual)) {
      throw new AssertionError(message + " expected=" + expected + " actual=" + actual);
    }
  }
}
