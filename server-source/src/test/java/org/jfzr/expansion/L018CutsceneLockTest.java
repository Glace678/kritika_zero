// 【模块职责】回归验证 L018CutsceneLockManager_PR869 与 L018CutsceneCombatGuard 的状态机、硬超时回收、畸形帧拒收与攻击包硬隔离。
// 【上游入口与下游输出】独立测试主入口，零外部依赖，输出断言总数与 PASS/FAIL 退出码。
// 【线程模型与不变量】采用可控模拟时钟确定性验证惰性与定时回收，不污染真实数据库或全局静态状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 org.jfzr.expansion.l018 后必须执行本测试并保证 0 失败。

package org.jfzr.expansion;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.expansion.l018.L018CutsceneCombatGuard;
import org.jfzr.expansion.l018.L018CutsceneLockManager_PR869;
import org.jfzr.expansion.l018.L018CutsceneLockManager_PR869.CutsceneLock;
import org.jfzr.expansion.l018.L018CutsceneLockManager_PR869.LockState;
import org.jfzr.fairplay.Signal;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.quest.QuestCinematicDispatcher.DispatchCue;
import org.jfzr.world.quest.QuestCinematicSink;
import org.jfzr.world.quest.QuestCinematics.Line;
import org.jfzr.world.quest.QuestSceneIndex.When;

public final class L018CutsceneLockTest {
  private static int assertions;

  public static void main(String[] args) throws Exception {
    testNormalEnterAckReleaseRestoresCombat();
    testRedTeamDropEndFrameBlocksCombatAndHardTimeoutReclaims();
    testMalformedSkipFrameRejectedWithoutExtendingDeadline();
    testDisconnectAndSectorChangeImmediateRelease();
    testTimeoutCeilingDefaultAndPeriodicSweep();
    testExpandedCombatOpcodeSetAndOpcodeCatalogParity();
    testSoloDungeonBlankRunIdLockDurationEstimationAndTimeout();
    testVerifyInvincibilityWindowPureTimeAndRealVitals();
    System.out.println("PASS L018CutsceneLockTest (" + assertions + " assertions)");
  }

  private static void testNormalEnterAckReleaseRestoresCombat() {
    AtomicLong clock = new AtomicLong(10_000L);
    L018CutsceneLockManager_PR869 manager = new L018CutsceneLockManager_PR869(clock::get);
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
        10_000L + 12_000L + L018CutsceneLockManager_PR869.GRACE_MS,
        lock.hardDeadlineMs(),
        "hard deadline matches authoredDuration + grace");
    assertTrue(manager.isInvincible(charId, clock.get()), "isInvincible true during cutscene");
    assertFalse(
        guard.allowCombatPacket(charId, L018CutsceneCombatGuard.OP_USE_SKILL, clock.get()),
        "skill blocked during cutscene");

    clock.set(15_000L);
    byte[] validEnd = L018CutsceneLockManager_PR869.encodeAckPayload(scriptId, false);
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
    L018CutsceneLockManager_PR869 manager = new L018CutsceneLockManager_PR869(clock::get);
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
    L018CutsceneLockManager_PR869 manager = new L018CutsceneLockManager_PR869(clock::get);
    long charId = 3003L;
    String runId = "run-malformed-1";
    String scriptId = "Q_303_SCENE";

    CutsceneLock lock = manager.enterCutscene(charId, runId, 2L, "Q_303", scriptId, 20_000L, clock.get());
    long originalDeadline = lock.hardDeadlineMs();

    clock.set(110_000L);
    byte[] validForWrongScript = L018CutsceneLockManager_PR869.encodeAckPayload("OTHER_SCRIPT", true);
    byte[] truncated = new byte[] {L018CutsceneLockManager_PR869.ACK_MAGIC, L018CutsceneLockManager_PR869.ACK_VERSION};
    byte[] oversized = new byte[L018CutsceneLockManager_PR869.MAX_ACK_PAYLOAD_BYTES + 8];
    byte[] badAction = L018CutsceneLockManager_PR869.encodeAckPayload(scriptId, true);
    badAction[2] = 0x7F;
    byte[] trailingGarbage = new byte[L018CutsceneLockManager_PR869.encodeAckPayload(scriptId, true).length + 2];
    byte[] valid = L018CutsceneLockManager_PR869.encodeAckPayload(scriptId, true);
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
    L018CutsceneLockManager_PR869 manager = new L018CutsceneLockManager_PR869(clock::get);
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
    L018CutsceneLockManager_PR869 manager = new L018CutsceneLockManager_PR869(clock::get);

    // Oversized authored duration must be capped at MAX_HARD_TIMEOUT_MS (120_000L).
    CutsceneLock capped =
        manager.enterCutscene(5001L, "run-cap", 1L, "Q_501", "SCRIPT_LONG", 999_999L, clock.get());
    assertEquals(
        300_000L + L018CutsceneLockManager_PR869.MAX_HARD_TIMEOUT_MS,
        capped.hardDeadlineMs(),
        "hard deadline capped at MAX_HARD_TIMEOUT_MS");

    // Missing/non-positive authored duration defaults to DEFAULT_DURATION_MS (30_000L) + GRACE_MS.
    CutsceneLock defaulted =
        manager.enterCutscene(5002L, "run-def", 1L, "Q_502", "SCRIPT_DEF", 0L, clock.get());
    assertEquals(
        300_000L + L018CutsceneLockManager_PR869.DEFAULT_DURATION_MS + L018CutsceneLockManager_PR869.GRACE_MS,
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

  private static void testExpandedCombatOpcodeSetAndOpcodeCatalogParity() throws Exception {
    assertOpcodeCatalogMatch("OP_USE_SKILL", L018CutsceneCombatGuard.OP_USE_SKILL);
    assertOpcodeCatalogMatch("OP_REQUEST_PROJECTILE_HIT", L018CutsceneCombatGuard.OP_REQUEST_PROJECTILE_HIT);
    assertOpcodeCatalogMatch("OP_COMBAT_REPORT_04B1", L018CutsceneCombatGuard.OP_COMBAT_REPORT_04B1);
    assertOpcodeCatalogMatch("OP_COMBAT_REPORT_2F74", L018CutsceneCombatGuard.OP_COMBAT_REPORT_2F74);
    assertOpcodeCatalogMatch("OP_COMBAT_REPORT_493E", L018CutsceneCombatGuard.OP_COMBAT_REPORT_493E);
    assertOpcodeCatalogMatch("OP_COMBAT_REPORT_8FBC", L018CutsceneCombatGuard.OP_COMBAT_REPORT_8FBC);
    assertOpcodeCatalogMatch("OP_STAGE_DESTROY", L018CutsceneCombatGuard.OP_STAGE_DESTROY);
    assertOpcodeCatalogMatch("OP_CHANGE_STATUS", L018CutsceneCombatGuard.OP_CHANGE_STATUS);
    assertOpcodeCatalogMatch("OP_START_STATUS_DELTA", L018CutsceneCombatGuard.OP_START_STATUS_DELTA);
    assertOpcodeCatalogMatch("OP_COMBAT_PRESENTATION_BF6A", L018CutsceneCombatGuard.OP_COMBAT_PRESENTATION_BF6A);
    assertOpcodeCatalogMatch("OP_SKILL_ACTION_SYNC", L018CutsceneCombatGuard.OP_SKILL_ACTION_SYNC);
    assertOpcodeCatalogMatch("OP_COMBAT_REVIVE", L018CutsceneCombatGuard.OP_COMBAT_REVIVE);

    int[] expandedOpcodes = {
      L018CutsceneCombatGuard.OP_STAGE_DESTROY,
      L018CutsceneCombatGuard.OP_CHANGE_STATUS,
      L018CutsceneCombatGuard.OP_START_STATUS_DELTA,
      L018CutsceneCombatGuard.OP_COMBAT_PRESENTATION_BF6A,
      L018CutsceneCombatGuard.OP_SKILL_ACTION_SYNC,
      L018CutsceneCombatGuard.OP_COMBAT_REVIVE,
      P12CombatReports.OP_REBIRTH_POS,
      P12CombatReports.OP_START_AIR,
      P12CombatReports.OP_RESERVE_AIR,
      P12CombatReports.OP_CANCEL_AIR,
      P12CombatReports.OP_VILLAGE_ACTION,
      P12CombatReports.OP_HIT_EVENT_OPT,
      P12CombatReports.OP_EVENT_OPT,
      P12CombatReports.OP_FALLING_ACTORS,
      P12CombatReports.OP_PROJ_BOUND,
      P12CombatReports.OP_DESTROY_PROJ,
      P12CombatReports.OP_LOCAL_DEAD,
      P12CombatReports.OP_RENEW_SECTOR,
      P12CombatReports.OP_STAGE_FAIL,
      P12CombatReports.OP_UPDATE_DPS,
      P12CombatReports.OP_STOP_POPUP_SCORE,
      P12CombatReports.OP_SWITCH_POPUP,
      P12CombatReports.OP_DETACH_ALL,
      P12CombatReports.OP_DETACH_BY_ID,
      P12CombatReports.OP_DETACH,
      P12CombatReports.OP_DETACH_BY_CAT,
      P12CombatReports.OP_REMOVE_FLOOR,
      P12CombatReports.OP_ADD_FLOOR,
      P12CombatReports.OP_CHANGE_FLOOR,
      P12CombatReports.OP_DEADLY_GAUGE
    };

    AtomicLong clock = new AtomicLong(400_000L);
    List<Signal> alerts = new ArrayList<>();
    L018CutsceneLockManager_PR869 manager = new L018CutsceneLockManager_PR869(clock::get);
    L018CutsceneCombatGuard guard = new L018CutsceneCombatGuard(manager, (id, sig) -> alerts.add(sig));
    long charId = 6001L;

    CutsceneLock lock = manager.enterCutscene(charId, "run-full-set", 1L, "Q_601", "S_BOSS", 8_000L, clock.get());
    for (int opcode : expandedOpcodes) {
      assertTrue(L018CutsceneCombatGuard.isGuardedCombatOpcode(opcode), "guarded opcode: " + opcode);
      assertFalse(
          guard.allowCombatPacket(charId, opcode, clock.get()),
          "expanded combat opcode blocked during cutscene: 0x" + Integer.toHexString(opcode));
    }
    assertEquals((long) expandedOpcodes.length, guard.blockedCount(charId), "all 30 expanded opcodes counted");
    assertEquals(expandedOpcodes.length, alerts.size(), "each blocked opcode emits Signal");
    for (Signal signal : alerts) {
      assertFalse(signal.allowedEvent(), "alert must be non-OK");
      assertEquals(Signal.Kind.PHASE, signal.kind(), "alert kind must be PHASE");
    }

    // Non-combat packets (heartbeat, position sync) must remain allowed.
    assertFalse(L018CutsceneCombatGuard.isGuardedCombatOpcode(43611), "heartbeat unguarded");
    assertFalse(
        L018CutsceneCombatGuard.isGuardedCombatOpcode(P12CombatReports.OP_POSITION_SYNC),
        "position sync unguarded");
    assertTrue(guard.allowCombatPacket(charId, 43611, clock.get()), "heartbeat allowed during cutscene");
    assertTrue(
        guard.allowCombatPacket(charId, P12CombatReports.OP_POSITION_SYNC, clock.get()),
        "position sync allowed during cutscene");

    // After hard timeout, all expanded opcodes are allowed again.
    clock.set(lock.hardDeadlineMs());
    for (int opcode : expandedOpcodes) {
      assertTrue(
          guard.allowCombatPacket(charId, opcode, clock.get()),
          "expanded combat opcode allowed after hard timeout: 0x" + Integer.toHexString(opcode));
    }
  }

  private static void testSoloDungeonBlankRunIdLockDurationEstimationAndTimeout() {
    AtomicLong clock = new AtomicLong(500_000L);
    Map<String, List<Line>> scripts = Map.of(
        "SOLO_BOSS_INTRO", List.of(
            new Line("NPC_A", 0, "line1", List.of(), "", "", 4.5f, List.of(), "NORMAL", "DEFAULT"),
            new Line("NPC_B", 1, "line2", List.of(), "", "", 5.5f, List.of(), "NORMAL", "DEFAULT")),
        "LONG_SCRIPT", List.of(
            new Line("NPC_A", 0, "long", List.of(), "", "", 180.0f, List.of(), "NORMAL", "DEFAULT")));
    L018CutsceneLockManager_PR869 manager =
        new L018CutsceneLockManager_PR869(clock::get, id -> scripts.getOrDefault(id, List.of()));
    L018CutsceneCombatGuard guard = new L018CutsceneCombatGuard(manager);

    // 1. Solo dungeon with blank dungeonRunId locks under solo:<stageId>:<sectorId>.
    Session soloSession = new Session("solo-sess", null, Stage.GAME);
    soloSession.villageEntry(false);
    soloSession.dungeonRunId("   ");
    soloSession.currentStage("STAGE_01_02");
    soloSession.combatSector("SECTOR_BOSS");
    CharacterDao.Character soloChar =
        new CharacterDao.Character(7001L, 1L, 0, "SoloHero", 1, 60, 0L, 0L, 0L, new int[7], new int[7]);
    DispatchCue soloCue = new DispatchCue("Q_SOLO", When.ENTER_SECTOR, "", "SOLO_BOSS_INTRO", "");
    manager.asCinematicSink().emit(new QuestCinematicSink.Context(null, soloSession, soloChar, true), soloCue);

    Optional<CutsceneLock> active = manager.activeLock(7001L, clock.get());
    assertTrue(active.isPresent(), "solo dungeon cutscene with blank dungeonRunId must lock");
    assertEquals("solo:STAGE_01_02:SECTOR_BOSS", active.get().dungeonRunId(), "deterministic solo runKey");
    assertEquals(
        500_000L + 10_000L + L018CutsceneLockManager_PR869.GRACE_MS,
        active.get().hardDeadlineMs(),
        "deadline derived from 10s script lines + grace");
    assertFalse(
        guard.allowCombatPacket(7001L, L018CutsceneCombatGuard.OP_STAGE_DESTROY, clock.get()),
        "0x8C56 blocked in solo cutscene");
    assertFalse(
        guard.allowCombatPacket(7001L, P12CombatReports.OP_ADD_FLOOR, clock.get()),
        "OP_ADD_FLOOR blocked in solo cutscene");

    // Hard timeout automatically reclaims solo lock and restores combat.
    clock.set(active.get().hardDeadlineMs());
    assertFalse(manager.isInvincible(7001L, clock.get()), "solo lock reclaimed at hardDeadlineMs");
    assertTrue(
        guard.allowCombatPacket(7001L, L018CutsceneCombatGuard.OP_STAGE_DESTROY, clock.get()),
        "0x8C56 allowed after solo hard timeout");

    // 2. Oversized script duration is clamped at MAX_HARD_TIMEOUT_MS.
    assertEquals(
        L018CutsceneLockManager_PR869.MAX_HARD_TIMEOUT_MS,
        L018CutsceneLockManager_PR869.estimateAuthoredDurationMs(scripts.get("LONG_SCRIPT")),
        "script duration clamped to MAX_HARD_TIMEOUT_MS");

    // 3. Town non-combat phase (villageEntry=true + When.ACCEPTED) must NOT lock.
    Session townSession = new Session("town-sess", null, Stage.GAME);
    townSession.villageEntry(true);
    townSession.dungeonRunId(null);
    CharacterDao.Character townChar =
        new CharacterDao.Character(7002L, 1L, 0, "TownHero", 1, 60, 0L, 0L, 0L, new int[7], new int[7]);
    DispatchCue townCue = new DispatchCue("Q_TOWN", When.ACCEPTED, "", "SOLO_BOSS_INTRO", "");
    manager.asCinematicSink().emit(new QuestCinematicSink.Context(null, townSession, townChar, true), townCue);
    assertFalse(manager.isInvincible(7002L, clock.get()), "town non-combat phase must not lock");
    assertEquals(LockState.IDLE, manager.stateOf(7002L, clock.get()), "town character stays IDLE");
  }

  private static void testVerifyInvincibilityWindowPureTimeAndRealVitals() {
    AtomicLong clock = new AtomicLong(600_000L);
    L018CutsceneLockManager_PR869 manager = new L018CutsceneLockManager_PR869(clock::get);
    L018CutsceneCombatGuard guard = new L018CutsceneCombatGuard(manager);
    long charId = 8001L;

    manager.enterCutscene(charId, "run-vitals", 1L, "Q_801", "S_801", 10_000L, clock.get());

    // 2-arg pure time-window check passes within window and rejects negative clock.
    assertTrue(guard.verifyInvincibilityWindow(charId, clock.get()).allowedEvent(), "pure time window OK");
    assertFalse(guard.verifyInvincibilityWindow(charId, -1L).allowedEvent(), "negative clock rejected");

    // 6-arg real vitals overload absorbs incoming damage while invincible.
    Signal invincibleHit = guard.verifyInvincibilityWindow(charId, clock.get(), 750L, 1000L, 50L, 300L);
    assertTrue(invincibleHit.allowedEvent(), "invincible lock absorbs real damage");

    // Invalid HP > maxHp is flagged even during cutscene lock.
    Signal overMaxHp = guard.verifyInvincibilityWindow(charId, clock.get(), 1200L, 1000L, 0L, 0L);
    assertFalse(overMaxHp.allowedEvent(), "currentHp > maxHp must fail");
    assertEquals(Signal.Kind.HP, overMaxHp.kind(), "over-maxHp signal kind is HP");

    // After timeout, unmitigated damage with unchanged HP fails real vitals check.
    clock.set(600_000L + 10_000L + L018CutsceneLockManager_PR869.GRACE_MS);
    Signal expiredUnmitigated = guard.verifyInvincibilityWindow(charId, clock.get(), 750L, 1000L, 50L, 300L);
    assertFalse(expiredUnmitigated.allowedEvent(), "expired lock must not absorb unmitigated damage");
    assertEquals(Signal.Kind.HP, expiredUnmitigated.kind(), "expired unmitigated damage kind is HP");
    assertTrue(
        guard.verifyInvincibilityWindow(charId, clock.get(), 750L, 1000L, 50L, 0L).allowedEvent(),
        "zero damage after expiry stays OK");
  }

  private static void assertOpcodeCatalogMatch(String fieldName, int actualValue) throws Exception {
    Class<?> catalog = Class.forName("org.jfzr.handler.OpcodeCatalog");
    Field field = catalog.getDeclaredField(fieldName);
    field.setAccessible(true);
    int expected = field.getInt(null);
    assertEquals(expected, actualValue, "OpcodeCatalog." + fieldName + " parity");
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
