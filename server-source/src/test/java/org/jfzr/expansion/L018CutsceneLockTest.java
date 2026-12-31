// 【模块职责】回归验证 L018CutsceneLockManager、L018CutsceneCombatGuard 与跨模块共享锁态的状态机、硬超时回收、畸形帧拒收与攻击包硬隔离。
// 【上游入口与下游输出】独立测试主入口，零外部依赖，输出断言总数与 PASS/FAIL 退出码。
// 【线程模型与不变量】采用可控模拟时钟确定性验证惰性与定时回收，不污染真实数据库或全局静态状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 org.jfzr.expansion.l018 后必须执行本测试并保证 0 失败。

package org.jfzr.expansion;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.expansion.l018.L018CutsceneCombatGuard;
import org.jfzr.expansion.l018.L018CutsceneLockManager;
import org.jfzr.expansion.l018.L018CutsceneLockManager.CutsceneLock;
import org.jfzr.expansion.l018.L018CutsceneLockManager.LockState;
import org.jfzr.expansion.l018.L018PartyCutsceneCoordinator;
import org.jfzr.expansion.l018.L018VillageTeleportGuard;
import org.jfzr.expansion.l018.L018VillageTeleportGuard.Decision;
import org.jfzr.expansion.l018.L018VillageTeleportGuard.RejectReason;
import org.jfzr.fairplay.Signal;

public final class L018CutsceneLockTest {
  private static int assertions;

  public static void main(String[] args) throws Exception {
    testNormalEnterAckReleaseRestoresCombat();
    testRedTeamDropEndFrameBlocksCombatAndHardTimeoutReclaims();
    testMalformedSkipFrameRejectedWithoutExtendingDeadline();
    testDisconnectAndSectorChangeImmediateRelease();
    testTimeoutCeilingDefaultAndPeriodicSweep();
    testCrossModuleSharedLockVisibilityAndTimeoutRelease();
    System.out.println("PASS L018CutsceneLockTest (" + assertions + " assertions)");
  }

  private static void testNormalEnterAckReleaseRestoresCombat() {
    AtomicLong clock = new AtomicLong(10_000L);
    L018CutsceneLockManager manager = new L018CutsceneLockManager(clock::get);
    L018CutsceneCombatGuard guard = new L018CutsceneCombatGuard(manager);
    long charId = 1001L;
    String runId = "run-normal-1";
    String scriptId = "Q_101_INTRO";

    assertEquals(LockState.IDLE, manager.stateOf(charId, clock.get()), "initial state must be IDLE");
    assertTrue(
        guard.allowCombatPacket(charId, L018CutsceneCombatGuard.OP_USE_SKILL, clock.get()),
        "combat allowed before cutscene");

    CutsceneLock lock = manager.enterCutscene(charId, runId, 1L, "Q_101", scriptId, 12_000L, clock.get());
    assertEquals(LockState.LOCKED_INVINCIBLE, manager.stateOf(charId, clock.get()), "locked state");
    assertTrue(lock.invincibleActive(), "invincible active on enter");
    assertEquals(
        10_000L + 12_000L + L018CutsceneLockManager.GRACE_MS,
        lock.hardDeadlineMs(),
        "hard deadline matches authoredDuration + grace");
    assertTrue(manager.isInvincible(charId, clock.get()), "isInvincible true during cutscene");
    assertFalse(
        guard.allowCombatPacket(charId, L018CutsceneCombatGuard.OP_USE_SKILL, clock.get()),
        "skill blocked during cutscene");

    clock.set(15_000L);
    byte[] validEnd = L018CutsceneLockManager.encodeAckPayload(scriptId, false);
    assertTrue(
        manager.acknowledgeEndOrSkip(charId, runId, scriptId, validEnd, clock.get()),
        "valid end frame accepted");
    assertEquals(LockState.RELEASED, manager.stateOf(charId, clock.get()), "released after ack");
    assertFalse(manager.isInvincible(charId, clock.get()), "invincible false after ack");
    assertTrue(
        guard.allowCombatPacket(charId, L018CutsceneCombatGuard.OP_USE_SKILL, clock.get()),
        "skill allowed after release");
    assertTrue(
        guard.allowCombatPacket(charId, L018CutsceneCombatGuard.OP_REQUEST_PROJECTILE_HIT, clock.get()),
        "projectile hit allowed after release");
  }

  private static void testRedTeamDropEndFrameBlocksCombatAndHardTimeoutReclaims() {
    AtomicLong clock = new AtomicLong(50_000L);
    List<Signal> alerts = new ArrayList<>();
    L018CutsceneLockManager manager = new L018CutsceneLockManager(clock::get);
    L018CutsceneCombatGuard guard =
        new L018CutsceneCombatGuard(manager, (charId, signal) -> alerts.add(signal));
    long charId = 2002L;
    String runId = "run-redteam-1";
    String scriptId = "Q_BOSS_INTRO";

    CutsceneLock lock = manager.enterCutscene(charId, runId, 3L, "Q_202", scriptId, 10_000L, clock.get());
    long deadline = lock.hardDeadlineMs();
    assertEquals(63_000L, deadline, "expected 50000 + 10000 + 3000 deadline");

    int[] attackOpcodes = {
      L018CutsceneCombatGuard.OP_USE_SKILL,
      L018CutsceneCombatGuard.OP_REQUEST_PROJECTILE_HIT,
      L018CutsceneCombatGuard.OP_COMBAT_REPORT_04B1,
      L018CutsceneCombatGuard.OP_COMBAT_REPORT_2F74,
      L018CutsceneCombatGuard.OP_COMBAT_REPORT_493E,
      L018CutsceneCombatGuard.OP_COMBAT_REPORT_8FBC
    };

    clock.set(deadline - 1L);
    for (int opcode : attackOpcodes) {
      assertFalse(
          guard.allowCombatPacket(charId, opcode, clock.get()),
          "attack opcode must be blocked before deadline: 0x" + Integer.toHexString(opcode));
    }
    assertEquals((long) attackOpcodes.length, guard.blockedCount(charId), "all attack packets counted");
    assertEquals(attackOpcodes.length, alerts.size(), "fairplay signal emitted for each blocked packet");
    for (Signal signal : alerts) {
      assertFalse(signal.allowedEvent(), "alert signal must be non-OK");
      assertEquals(Signal.Kind.PHASE, signal.kind(), "alert kind must be PHASE");
      assertEquals(L018CutsceneCombatGuard.CUTSCENE_COMBAT_ALERT_WEIGHT, signal.weight(), "alert weight");
    }
    assertTrue(guard.allowCombatPacket(charId, 43611, clock.get()), "non-combat opcode stays allowed");
    assertTrue(
        guard.verifyInvincibilityWindow(charId, clock.get()).allowedEvent(),
        "invincibility window within CombatConsistencyValidator ceiling");

    // Client drops end frame; advance clock to hardDeadlineMs -> 100% auto-reclaimed.
    clock.set(deadline);
    assertFalse(manager.isInvincible(charId, clock.get()), "invincible auto-reclaimed at hardDeadlineMs");
    assertEquals(LockState.RELEASED, manager.stateOf(charId, clock.get()), "state auto-released");
    assertEquals(1L, manager.totalTimeoutReclaimCount(), "timeout reclaim recorded");
    for (int opcode : attackOpcodes) {
      assertTrue(
          guard.allowCombatPacket(charId, opcode, clock.get()),
          "combat restored immediately after timeout: 0x" + Integer.toHexString(opcode));
    }
  }

  private static void testMalformedSkipFrameRejectedWithoutExtendingDeadline() {
    AtomicLong clock = new AtomicLong(100_000L);
    L018CutsceneLockManager manager = new L018CutsceneLockManager(clock::get);
    long charId = 3003L;
    String runId = "run-malformed-1";
    String scriptId = "Q_303_SCENE";

    CutsceneLock lock = manager.enterCutscene(charId, runId, 2L, "Q_303", scriptId, 20_000L, clock.get());
    long originalDeadline = lock.hardDeadlineMs();

    clock.set(110_000L);
    byte[] validForWrongScript = L018CutsceneLockManager.encodeAckPayload("OTHER_SCRIPT", true);
    byte[] truncated = new byte[] {L018CutsceneLockManager.ACK_MAGIC, L018CutsceneLockManager.ACK_VERSION};
    byte[] oversized = new byte[L018CutsceneLockManager.MAX_ACK_PAYLOAD_BYTES + 8];
    byte[] badAction = L018CutsceneLockManager.encodeAckPayload(scriptId, true);
    badAction[2] = 0x7F;
    byte[] trailingGarbage = new byte[L018CutsceneLockManager.encodeAckPayload(scriptId, true).length + 2];
    byte[] valid = L018CutsceneLockManager.encodeAckPayload(scriptId, true);
    System.arraycopy(valid, 0, trailingGarbage, 0, valid.length);

    assertFalse(manager.acknowledgeEndOrSkip(charId, runId, scriptId, null, clock.get()), "null rejected");
    assertFalse(manager.acknowledgeEndOrSkip(charId, runId, scriptId, truncated, clock.get()), "short rejected");
    assertFalse(manager.acknowledgeEndOrSkip(charId, runId, scriptId, oversized, clock.get()), "oversized rejected");
    assertFalse(manager.acknowledgeEndOrSkip(charId, runId, scriptId, badAction, clock.get()), "bad action rejected");
    assertFalse(
        manager.acknowledgeEndOrSkip(charId, runId, scriptId, trailingGarbage, clock.get()),
        "trailing bytes rejected");
    assertFalse(
        manager.acknowledgeEndOrSkip(charId, runId, scriptId, validForWrongScript, clock.get()),
        "wrong payload scriptId rejected");
    assertFalse(
        manager.acknowledgeEndOrSkip(charId, "wrong-run", scriptId, valid, clock.get()),
        "wrong dungeonRunId rejected");

    assertEquals(7L, manager.malformedAckCount(charId), "malformed risk count incremented");
    assertEquals(7L, manager.totalMalformedAckCount(), "total malformed count matches");
    Optional<CutsceneLock> stillLocked = manager.activeLock(charId, clock.get());
    assertTrue(stillLocked.isPresent(), "lock still active after malformed frames");
    assertEquals(
        originalDeadline,
        stillLocked.get().hardDeadlineMs(),
        "malformed frames must never extend hardDeadlineMs");
  }

  private static void testDisconnectAndSectorChangeImmediateRelease() {
    AtomicLong clock = new AtomicLong(200_000L);
    L018CutsceneLockManager manager = new L018CutsceneLockManager(clock::get);
    L018CutsceneCombatGuard guard = new L018CutsceneCombatGuard(manager);

    // 1. Disconnect / stage exit immediately clears lock with no residual state.
    long charA = 4001L;
    manager.enterCutscene(charA, "run-dc", 1L, "Q_401", "SCRIPT_A", 15_000L, clock.get());
    assertTrue(manager.isInvincible(charA, clock.get()), "charA locked");
    manager.onDisconnectOrStageExit(charA);
    assertFalse(manager.isInvincible(charA, clock.get()), "charA unlocked on disconnect");
    assertTrue(manager.activeLock(charA, clock.get()).isEmpty(), "charA has no residual active lock");
    assertTrue(manager.lastLock(charA).isEmpty(), "charA entry fully removed on disconnect");
    assertTrue(
        guard.allowCombatPacket(charA, L018CutsceneCombatGuard.OP_USE_SKILL, clock.get()),
        "charA combat restored on disconnect");

    // 2. Sector transition immediately releases old sector lock.
    long charB = 4002L;
    manager.enterCutscene(charB, "run-sec", 5L, "Q_402", "SCRIPT_B", 15_000L, clock.get());
    assertTrue(manager.isInvincible(charB, clock.get()), "charB locked in sector gen 5");
    manager.onSectorChange(charB, "run-sec", 6L);
    assertFalse(manager.isInvincible(charB, clock.get()), "charB unlocked on sector change");
    assertEquals(LockState.RELEASED, manager.stateOf(charB, clock.get()), "charB state released");

    // 3. Re-entering cutscene in a newer generation auto-cleans stale generation.
    manager.enterCutscene(charB, "run-sec", 6L, "Q_403", "SCRIPT_C", 15_000L, clock.get());
    CutsceneLock newer = manager.enterCutscene(charB, "run-sec", 7L, "Q_404", "SCRIPT_D", 10_000L, clock.get());
    assertEquals(7L, newer.sectorGeneration(), "new generation installed");
    assertEquals("SCRIPT_D", manager.activeLock(charB, clock.get()).orElseThrow().scriptId(), "new script active");
  }

  private static void testTimeoutCeilingDefaultAndPeriodicSweep() {
    AtomicLong clock = new AtomicLong(300_000L);
    L018CutsceneLockManager manager = new L018CutsceneLockManager(clock::get);

    // Oversized authored duration must be capped at MAX_HARD_TIMEOUT_MS (120_000L).
    CutsceneLock capped =
        manager.enterCutscene(5001L, "run-cap", 1L, "Q_501", "SCRIPT_LONG", 999_999L, clock.get());
    assertEquals(
        300_000L + L018CutsceneLockManager.MAX_HARD_TIMEOUT_MS,
        capped.hardDeadlineMs(),
        "hard deadline capped at MAX_HARD_TIMEOUT_MS");

    // Missing/non-positive authored duration defaults to DEFAULT_DURATION_MS (30_000L) + GRACE_MS.
    CutsceneLock defaulted =
        manager.enterCutscene(5002L, "run-def", 1L, "Q_502", "SCRIPT_DEF", 0L, clock.get());
    assertEquals(
        300_000L + L018CutsceneLockManager.DEFAULT_DURATION_MS + L018CutsceneLockManager.GRACE_MS,
        defaulted.hardDeadlineMs(),
        "missing duration uses DEFAULT_DURATION_MS + GRACE_MS");

    // Periodic sweep reclaims expired lock without requiring a per-character query first.
    clock.set(defaulted.hardDeadlineMs());
    int reclaimed = manager.sweepExpired(clock.get());
    assertEquals(1, reclaimed, "sweepExpired reclaimed exactly 1 expired lock");
    assertEquals(LockState.RELEASED, manager.stateOf(5002L, clock.get()), "5002 released by sweep");
    assertEquals(LockState.LOCKED_INVINCIBLE, manager.stateOf(5001L, clock.get()), "5001 still active");

    clock.set(capped.hardDeadlineMs());
    assertEquals(1, manager.sweepExpired(clock.get()), "sweepExpired reclaimed capped lock");
    assertFalse(manager.isInvincible(5001L, clock.get()), "5001 invincible false after sweep");
    manager.close();
  }

  private static void testCrossModuleSharedLockVisibilityAndTimeoutRelease() throws Exception {
    L018CutsceneLockManager.shared().clear();
    int charId = 6001;
    L018VillageTeleportGuard.shared().clearCharacter(charId);
    try {
      L018PartyCutsceneCoordinator coordinator = new L018PartyCutsceneCoordinator();
      long startMs = 400_000L;
      long timeoutMs = 15_000L;
      long deadlineMs = startMs + timeoutMs;
      coordinator.beginPartyCutscene(
          "run-cross-module", 60, List.of(charId, 6002), "BOSS_SHARED_INTRO", startMs, timeoutMs);

      QuestRulesDao.Rule rule =
          new QuestRulesDao.Rule(
              "Q_CROSS_TELEPORT",
              "MAIN",
              10,
              QuestRulesDao.parse("<Quest><TeleportVillage value=\"Village_Wind\"/></Quest>"));

      // Immediately after coordinator locks, combat guard and village teleport guard both block.
      assertTrue(
          L018CutsceneLockManager.shared().isLocked(charId, startMs + 1_000L),
          "shared lock visible across modules");
      assertFalse(
          L018CutsceneCombatGuard.shared()
              .allowCombatPacket(charId, L018CutsceneCombatGuard.OP_USE_SKILL, startMs + 1_000L),
          "combat guard immediately blocks party-locked member");
      Decision blockedTeleport =
          L018VillageTeleportGuard.shared()
              .verifyAndConsume(rule, charId, "Village_Wind", startMs + 1_000L);
      assertFalse(blockedTeleport.allowed(), "village teleport guard blocks party-locked member");
      assertEquals(
          RejectReason.CUTSCENE_LOCKED,
          blockedTeleport.reason(),
          "village teleport rejection reason must be CUTSCENE_LOCKED");

      // Advance past hardDeadlineMs -> lazy timeout releases lock; all three allow immediately.
      assertFalse(
          L018CutsceneLockManager.shared().isLocked(charId, deadlineMs),
          "shared lock auto-reclaimed at hardDeadlineMs");
      assertTrue(
          L018CutsceneCombatGuard.shared()
              .allowCombatPacket(charId, L018CutsceneCombatGuard.OP_USE_SKILL, deadlineMs),
          "combat guard allows after timeout");
      Decision allowedTeleport =
          L018VillageTeleportGuard.shared()
              .verifyAndConsume(rule, charId, "Village_Wind", deadlineMs);
      assertTrue(allowedTeleport.allowed(), "village teleport guard allows after timeout");
      assertTrue(
          coordinator.pollTimeout("run-cross-module", deadlineMs).isReleased(),
          "coordinator releases session at timeout");
    } finally {
      L018CutsceneLockManager.shared().clear();
      L018VillageTeleportGuard.shared().clearCharacter(charId);
    }
  }

  private static void assertTrue(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }

  private static void assertFalse(boolean condition, String message) {
    assertTrue(!condition, message);
  }

  private static void assertEquals(Object expected, Object actual, String message) {
    assertions++;
    if (!java.util.Objects.equals(expected, actual)) {
      throw new AssertionError(
          "Assertion failed (" + message + "): expected=" + expected + ", actual=" + actual);
    }
  }
}
