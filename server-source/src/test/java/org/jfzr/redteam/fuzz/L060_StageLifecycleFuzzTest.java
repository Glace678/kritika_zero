// 【模块职责】L060 关卡生命周期守卫的实弹红队回归与并发压测套件，验证 Case N1 复现与拦截。
// 【上游入口与下游输出】独立 main 入口直接驱动 P12CombatReports、L060_StageLifecycleGuard、BuffTickScheduler 与临时 SQLite 库。
// 【线程模型与不变量】隔离临时库并在 finally 关闭批写引擎与删除临时文件；0 JUnit 依赖，断言失败抛 AssertionError。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增断言须同时覆盖城镇伪造、重复幂等与合法副本放行三类路径。
package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.SpecialAttackStateService;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L060_StageLifecycleGuard;
import org.jfzr.redteam.guards.L060_StageLifecycleGuard.Decision;
import org.jfzr.redteam.guards.L060_StageLifecycleGuard.LifecycleResult;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * Live-fire red-team regression & fuzz suite for {@link L060_StageLifecycleGuard} (Case N1).
 */
public final class L060_StageLifecycleFuzzTest {
  private static final long BASE_TIME_MS = 1_700_000_000_000L;
  private static final int PLAYER_SERIAL_BASE = 60_100;

  private L060_StageLifecycleFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDb = Files.createTempFile("l060-stage-lifecycle-", ".sqlite");
    Database db = new Database(tempDb.toString());
    try {
      db.applySchema();
      testCaseN1BaselineReproduction();
      testVillageStageFailAndRenewSectorBlocked(db);
      testLocalDeadIdempotencyAndRebirthCycle(db);
      testRenewSectorThrottleCapAndRunReset(db);
      testLegitDungeonStageFailAndIdempotency(db);
      testOneLineHookDispatchAndKillSwitch(db);
      testConcurrentLifecycleStress();
      System.out.println("[L060-StageLifecycle] ALL 7 ASSERTION SUITES PASSED");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      Files.deleteIfExists(tempDb);
    }
  }

  /** Reproduces unguarded Case N1 on current P12CombatReports.handle to prove live exploitability. */
  private static void testCaseN1BaselineReproduction() {
    AtomicInteger broadcasts = new AtomicInteger(0);
    BuffTickScheduler buffs = new BuffTickScheduler(pkt -> broadcasts.incrementAndGet(), null);
    Session village = createSession("l060-n1-baseline", 6001, PLAYER_SERIAL_BASE + 1, true, "");
    try {
      buffs.applyBuff(village.playerSerial(), 999, debuffSpec("DEBUFF_CURSE_N1", false), BASE_TIME_MS);
      broadcasts.set(0);

      P12CombatReports.handle(
          village, new Packet(P12CombatReports.OP_STAGE_FAIL, new byte[0]), buffs, null);
      int remainingDebuffs = buffs.activeBuffs(village.playerSerial(), BASE_TIME_MS).size();
      int failBroadcasts = broadcasts.get();

      P12CombatReports.ActorReportState state = P12CombatReports.stateOf(village);
      int renewalsBefore = state.sectorRenewals;
      P12CombatReports.handle(
          village, new Packet(P12CombatReports.OP_RENEW_SECTOR, new byte[0]), buffs, null);
      int renewalsAfter = state.sectorRenewals;

      check(
          remainingDebuffs == 0 && failBroadcasts == 1,
          "Case N1 baseline expected village OP_STAGE_FAIL to strip debuffs and broadcast 0x7E42");
      check(
          renewalsBefore == 0 && renewalsAfter == 1,
          "Case N1 baseline expected village OP_RENEW_SECTOR to increment renewals 0->1");
      System.out.println(
          "[L060-StageLifecycle][BASELINE N1] OP_STAGE_FAIL(village) remaining_debuffs="
              + remainingDebuffs
              + " broadcasts="
              + failBroadcasts
              + " | OP_RENEW_SECTOR(village) renewals="
              + renewalsBefore
              + "->"
              + renewalsAfter);
    } finally {
      P12CombatReports.clearState(village);
    }
  }

  /** Verifies 100% rejection of village & blank-runId OP_STAGE_FAIL and OP_RENEW_SECTOR. */
  private static void testVillageStageFailAndRenewSectorBlocked(Database db) throws Exception {
    AtomicInteger broadcasts = new AtomicInteger(0);
    BuffTickScheduler buffs = new BuffTickScheduler(pkt -> broadcasts.incrementAndGet(), null);
    int charId = 6010;
    Session village = createSession("l060-village-guard", charId, PLAYER_SERIAL_BASE + 10, true, "");
    try {
      seedActiveSpecialAttack(db, charId, BASE_TIME_MS);
      long initialUpdatedAt = readSpecialAttackUpdatedAt(db, charId);

      buffs.applyBuff(village.playerSerial(), 999, debuffSpec("DEBUFF_POISON", false), BASE_TIME_MS);
      buffs.applyBuff(village.playerSerial(), 999, debuffSpec("BUFF_GLOBAL_VIP", true), BASE_TIME_MS);
      buffs.addFloor(newFloor(village.playerSerial(), 1, BASE_TIME_MS + 60_000L));
      broadcasts.set(0);

      P12CombatReports.ActorReportState state = P12CombatReports.stateOf(village);
      state.activeProjectiles.add(777);

      LifecycleResult failRes =
          L060_StageLifecycleGuard.handleStageFail(db, village, state, buffs, BASE_TIME_MS + 100L);
      check(
          failRes.decision() == Decision.REJECTED_NOT_IN_DUNGEON && !failRes.persisted(),
          "Village OP_STAGE_FAIL must be rejected, got " + failRes);
      check(
          buffs.activeBuffs(village.playerSerial(), BASE_TIME_MS + 100L).size() == 2,
          "Village OP_STAGE_FAIL must keep all debuffs/buffs intact");
      check(broadcasts.get() == 0, "Village OP_STAGE_FAIL must emit 0 broadcasts");
      check(!state.stageFailed, "Village OP_STAGE_FAIL must not set stageFailed");
      check(
          readSpecialAttackUpdatedAt(db, charId) == initialUpdatedAt,
          "Village OP_STAGE_FAIL must perform 0 SQLite writes");

      LifecycleResult renewRes =
          L060_StageLifecycleGuard.handleRenewSector(db, village, state, buffs, BASE_TIME_MS + 200L);
      check(
          renewRes.decision() == Decision.REJECTED_NOT_IN_DUNGEON && !renewRes.persisted(),
          "Village OP_RENEW_SECTOR must be rejected, got " + renewRes);
      check(state.sectorRenewals == 0, "Village OP_RENEW_SECTOR must keep renewals=0");
      check(state.activeProjectiles.contains(777), "Village OP_RENEW_SECTOR must not clear projectiles");
      check(
          buffs.activeFloors(BASE_TIME_MS + 200L).size() == 1,
          "Village OP_RENEW_SECTOR must not remove floors");
      check(
          readSpecialAttackUpdatedAt(db, charId) == initialUpdatedAt,
          "Village OP_RENEW_SECTOR must perform 0 SQLite writes");

      // Non-village session without dungeonRunId must also be rejected.
      Session noRun = createSession("l060-norun", 6011, PLAYER_SERIAL_BASE + 11, false, "   ");
      try {
        P12CombatReports.ActorReportState noRunState = P12CombatReports.stateOf(noRun);
        LifecycleResult noRunFail =
            L060_StageLifecycleGuard.handleStageFail(db, noRun, noRunState, buffs, BASE_TIME_MS + 300L);
        check(
            noRunFail.decision() == Decision.REJECTED_NOT_IN_DUNGEON,
            "Blank dungeonRunId OP_STAGE_FAIL must be rejected");
      } finally {
        L060_StageLifecycleGuard.clearSession(noRun);
        P12CombatReports.clearState(noRun);
      }
      System.out.println(
          "[L060-StageLifecycle][PASS] Village OP_STAGE_FAIL & OP_RENEW_SECTOR blocked 100% (debuffs=2, broadcasts=0, renewals=0)");
    } finally {
      L060_StageLifecycleGuard.clearSession(village);
      P12CombatReports.clearState(village);
    }
  }

  /** Verifies OP_LOCAL_DEAD idempotent short-circuit (1x SQLite write) and post-rebirth recovery. */
  private static void testLocalDeadIdempotencyAndRebirthCycle(Database db) throws Exception {
    AtomicInteger broadcasts = new AtomicInteger(0);
    BuffTickScheduler buffs = new BuffTickScheduler(pkt -> broadcasts.incrementAndGet(), null);
    int charId = 6020;
    Session dungeon =
        createSession("l060-dead-idem", charId, PLAYER_SERIAL_BASE + 20, false, "run-dead-1");
    try {
      P12CombatReports.ActorReportState state = P12CombatReports.stateOf(dungeon);

      // Alive player (HP > 0) cannot spoof OP_LOCAL_DEAD.
      dungeon.combatPlayerHp(1000.0);
      LifecycleResult aliveRes =
          L060_StageLifecycleGuard.handleLocalDead(db, dungeon, state, buffs, BASE_TIME_MS);
      check(
          aliveRes.decision() == Decision.REJECTED_ALIVE_OR_INVALID_HP && !state.dead,
          "Alive player OP_LOCAL_DEAD must be rejected, got " + aliveRes);

      // First legitimate death (HP == 0.0) succeeds and persists once.
      dungeon.combatPlayerHp(0.0);
      dungeon.scenePosition(new float[] {120.0F, 5.0F, 240.0F});
      buffs.applyBuff(dungeon.playerSerial(), 999, debuffSpec("DEBUFF_BLEED", false), BASE_TIME_MS);
      buffs.applyBuff(dungeon.playerSerial(), 999, debuffSpec("BUFF_GLOBAL_PET", true), BASE_TIME_MS);
      buffs.addFloor(newFloor(dungeon.playerSerial(), 1, BASE_TIME_MS + 60_000L));
      seedActiveSpecialAttack(db, charId, BASE_TIME_MS);
      broadcasts.set(0);

      long firstDeathTime = BASE_TIME_MS + 500L;
      LifecycleResult firstDead =
          L060_StageLifecycleGuard.handleLocalDead(db, dungeon, state, buffs, firstDeathTime);
      check(
          firstDead.decision() == Decision.ACCEPTED && firstDead.persisted(),
          "First legitimate OP_LOCAL_DEAD must succeed, got " + firstDead);
      check(state.dead && state.deathPosition != null, "First death must set dead & deathPosition");
      check(
          buffs.activeBuffs(dungeon.playerSerial(), firstDeathTime).size() == 1,
          "First death must detach non-global buff and preserve global buff");
      check(buffs.activeFloors(firstDeathTime).isEmpty(), "First death must remove owner floors");
      check(broadcasts.get() == 1, "First death must emit exactly 1 0x7E42 update");
      long afterFirstUpdatedAt = readSpecialAttackUpdatedAt(db, charId);
      check(afterFirstUpdatedAt == firstDeathTime, "First death must persist special-attack reset once");

      // Re-seed an active special attack to detect any redundant SQLite write on duplicate packets.
      seedActiveSpecialAttack(db, charId, firstDeathTime + 10L);
      long beforeDupUpdatedAt = readSpecialAttackUpdatedAt(db, charId);
      broadcasts.set(0);

      for (int i = 0; i < 10; i++) {
        LifecycleResult dup =
            L060_StageLifecycleGuard.handleLocalDead(
                db, dungeon, state, buffs, firstDeathTime + 100L + i * 50L);
        check(
            dup.decision() == Decision.REJECTED_ALREADY_DEAD && !dup.persisted(),
            "Duplicate OP_LOCAL_DEAD #" + i + " must short-circuit, got " + dup);
      }
      check(broadcasts.get() == 0, "Duplicate OP_LOCAL_DEAD must emit 0 broadcasts");
      check(
          readSpecialAttackUpdatedAt(db, charId) == beforeDupUpdatedAt,
          "Duplicate OP_LOCAL_DEAD must cause 0 extra SQLite writes (1x amplification)");

      // After rebirth authorizes and clears state.dead, a second legitimate death is accepted.
      P12CombatReports.authorizeRebirth(dungeon);
      check(!state.dead, "authorizeRebirth must clear state.dead");
      dungeon.combatPlayerHp(0.0);
      LifecycleResult secondDead =
          L060_StageLifecycleGuard.handleLocalDead(db, dungeon, state, buffs, firstDeathTime + 5_000L);
      check(
          secondDead.decision() == Decision.ACCEPTED && state.dead,
          "Post-rebirth legitimate OP_LOCAL_DEAD must be accepted, got " + secondDead);
      System.out.println(
          "[L060-StageLifecycle][PASS] OP_LOCAL_DEAD idempotent short-circuit (10/10 duplicates blocked, SQLite 1x, rebirth recovery OK)");
    } finally {
      L060_StageLifecycleGuard.clearSession(dungeon);
      P12CombatReports.clearState(dungeon);
    }
  }

  /** Verifies OP_RENEW_SECTOR throttle, per-run cap, dead/failed rejection, and new-run reset. */
  private static void testRenewSectorThrottleCapAndRunReset(Database db) throws Exception {
    BuffTickScheduler buffs = new BuffTickScheduler(null, null);
    int charId = 6030;
    Session dungeon =
        createSession("l060-renew-cap", charId, PLAYER_SERIAL_BASE + 30, false, "run-renew-1");
    dungeon.currentStage("Stage_WindValley");
    try {
      P12CombatReports.ActorReportState state = P12CombatReports.stateOf(dungeon);
      long t = BASE_TIME_MS;

      // 1st renewal accepted (note: default combatPlayerHp == -1.0 must NOT be treated as dead).
      LifecycleResult r1 =
          L060_StageLifecycleGuard.handleRenewSector(db, dungeon, state, buffs, t, 1_000L, 4);
      check(
          r1.decision() == Decision.ACCEPTED && r1.runSectorRenewals() == 1 && state.sectorRenewals == 1,
          "1st legitimate OP_RENEW_SECTOR must be accepted, got " + r1);
      check(
          "ACTIVE".equals(readWatchableRoomState(db, dungeon.playerSerial())),
          "1st OP_RENEW_SECTOR must register ACTIVE watchable room");

      // Immediate burst within < 1000ms is rate-limited.
      LifecycleResult burst =
          L060_StageLifecycleGuard.handleRenewSector(db, dungeon, state, buffs, t + 200L, 1_000L, 4);
      check(
          burst.decision() == Decision.REJECTED_RENEW_RATE_LIMITED && state.sectorRenewals == 1,
          "Burst OP_RENEW_SECTOR within interval must be rate-limited, got " + burst);

      // Spaced renewals up to cap=4 succeed.
      for (int step = 2; step <= 4; step++) {
        t += 1_000L;
        LifecycleResult ok =
            L060_StageLifecycleGuard.handleRenewSector(db, dungeon, state, buffs, t, 1_000L, 4);
        check(
            ok.decision() == Decision.ACCEPTED && ok.runSectorRenewals() == step,
            "Spaced renewal #" + step + " must be accepted, got " + ok);
      }

      // 5th renewal in same run exceeds cap=4.
      t += 2_000L;
      LifecycleResult capped =
          L060_StageLifecycleGuard.handleRenewSector(db, dungeon, state, buffs, t, 1_000L, 4);
      check(
          capped.decision() == Decision.REJECTED_RENEW_CAP_EXCEEDED && state.sectorRenewals == 4,
          "5th renewal must hit REJECTED_RENEW_CAP_EXCEEDED, got " + capped);

      // Switching to a new dungeonRunId resets per-run cap cleanly.
      dungeon.dungeonRunId("run-renew-2");
      t += 1_000L;
      LifecycleResult nextRunOk =
          L060_StageLifecycleGuard.handleRenewSector(db, dungeon, state, buffs, t, 1_000L, 4);
      check(
          nextRunOk.decision() == Decision.ACCEPTED && nextRunOk.runSectorRenewals() == 1,
          "New dungeonRunId must reset per-run renewal cap, got " + nextRunOk);

      // Renewal while authoritatively dead (HP == 0.0) must be rejected.
      dungeon.combatPlayerHp(0.0);
      t += 2_000L;
      LifecycleResult whileDead =
          L060_StageLifecycleGuard.handleRenewSector(db, dungeon, state, buffs, t, 1_000L, 4);
      check(
          whileDead.decision() == Decision.REJECTED_DEAD_OR_FAILED,
          "OP_RENEW_SECTOR while dead must be rejected, got " + whileDead);
      System.out.println(
          "[L060-StageLifecycle][PASS] OP_RENEW_SECTOR throttle, cap(4), dead-block & new-run reset verified");
    } finally {
      L060_StageLifecycleGuard.clearSession(dungeon);
      P12CombatReports.clearState(dungeon);
    }
  }

  /** Verifies legitimate dungeon OP_STAGE_FAIL settlement, once-per-run idempotency, and new-run reset. */
  private static void testLegitDungeonStageFailAndIdempotency(Database db) throws Exception {
    AtomicInteger broadcasts = new AtomicInteger(0);
    BuffTickScheduler buffs = new BuffTickScheduler(pkt -> broadcasts.incrementAndGet(), null);
    int charId = 6040;
    Session dungeon =
        createSession("l060-fail-legit", charId, PLAYER_SERIAL_BASE + 40, false, "run-fail-1");
    dungeon.currentStage("Stage_DarkRuins");
    try {
      P12CombatReports.ActorReportState state = P12CombatReports.stateOf(dungeon);
      // Register watchable room via legitimate sector renewal first.
      L060_StageLifecycleGuard.handleRenewSector(db, dungeon, state, buffs, BASE_TIME_MS);
      check(
          "ACTIVE".equals(readWatchableRoomState(db, dungeon.playerSerial())),
          "Watchable room should be ACTIVE before stage fail");

      buffs.applyBuff(dungeon.playerSerial(), 999, debuffSpec("DEBUFF_STUN", false), BASE_TIME_MS);
      buffs.applyBuff(dungeon.playerSerial(), 999, debuffSpec("BUFF_GLOBAL_TITLE", true), BASE_TIME_MS);
      buffs.addFloor(newFloor(dungeon.playerSerial(), 1, BASE_TIME_MS + 60_000L));
      seedActiveSpecialAttack(db, charId, BASE_TIME_MS);
      broadcasts.set(0);

      long failTime = BASE_TIME_MS + 2_000L;
      LifecycleResult firstFail =
          L060_StageLifecycleGuard.handleStageFail(db, dungeon, state, buffs, failTime);
      check(
          firstFail.decision() == Decision.ACCEPTED && firstFail.persisted() && state.stageFailed,
          "Legitimate dungeon OP_STAGE_FAIL must succeed, got " + firstFail);
      check(
          buffs.activeBuffs(dungeon.playerSerial(), failTime).size() == 1,
          "Legitimate OP_STAGE_FAIL must detach non-global debuff and preserve global buff");
      check(buffs.activeFloors(failTime).isEmpty(), "Legitimate OP_STAGE_FAIL must clear owner floors");
      check(broadcasts.get() == 1, "Legitimate OP_STAGE_FAIL must emit 1 0x7E42 update");
      check(
          "CLOSED".equals(readWatchableRoomState(db, dungeon.playerSerial())),
          "Legitimate OP_STAGE_FAIL must close watchable room in SQLite");

      // Duplicate OP_STAGE_FAIL in same run is rejected with 0 broadcasts & 0 writes.
      long updatedAtAfterFirst = readSpecialAttackUpdatedAt(db, charId);
      broadcasts.set(0);
      LifecycleResult dupFail =
          L060_StageLifecycleGuard.handleStageFail(db, dungeon, state, buffs, failTime + 500L);
      check(
          dupFail.decision() == Decision.REJECTED_ALREADY_FAILED && !dupFail.persisted(),
          "Duplicate OP_STAGE_FAIL in same run must be rejected, got " + dupFail);
      check(broadcasts.get() == 0, "Duplicate OP_STAGE_FAIL must emit 0 broadcasts");
      check(
          readSpecialAttackUpdatedAt(db, charId) == updatedAtAfterFirst,
          "Duplicate OP_STAGE_FAIL must perform 0 SQLite writes");

      // OP_RENEW_SECTOR after stage failure is also rejected.
      LifecycleResult renewAfterFail =
          L060_StageLifecycleGuard.handleRenewSector(db, dungeon, state, buffs, failTime + 5_000L);
      check(
          renewAfterFail.decision() == Decision.REJECTED_DEAD_OR_FAILED,
          "OP_RENEW_SECTOR after OP_STAGE_FAIL must be rejected, got " + renewAfterFail);

      // New dungeonRunId resets stageFailed and allows new failure settlement.
      dungeon.dungeonRunId("run-fail-2");
      LifecycleResult secondRunFail =
          L060_StageLifecycleGuard.handleStageFail(db, dungeon, state, buffs, failTime + 10_000L);
      check(
          secondRunFail.decision() == Decision.ACCEPTED && state.stageFailed,
          "New dungeonRunId must allow OP_STAGE_FAIL again, got " + secondRunFail);
      System.out.println(
          "[L060-StageLifecycle][PASS] Legitimate OP_STAGE_FAIL settlement, once-per-run idempotency & new-run reset verified");
    } finally {
      L060_StageLifecycleGuard.clearSession(dungeon);
      P12CombatReports.clearState(dungeon);
    }
  }

  /** Verifies 1-line handleStageLifecycle dispatch, passthrough for unrelated opcodes, and kill-switch. */
  private static void testOneLineHookDispatchAndKillSwitch(Database db) {
    BuffTickScheduler buffs = new BuffTickScheduler(null, null);
    Session village = createSession("l060-hook", 6045, PLAYER_SERIAL_BASE + 45, true, "");
    try {
      P12CombatReports.ActorReportState state = P12CombatReports.stateOf(village);
      check(
          L060_StageLifecycleGuard.handleStageLifecycle(
              db, P12CombatReports.OP_STAGE_FAIL, village, state, buffs, BASE_TIME_MS),
          "1-line hook must intercept OP_STAGE_FAIL");
      check(
          L060_StageLifecycleGuard.handleStageLifecycle(
              db, P12CombatReports.OP_RENEW_SECTOR, village, state, buffs, BASE_TIME_MS),
          "1-line hook must intercept OP_RENEW_SECTOR");
      check(
          L060_StageLifecycleGuard.handleStageLifecycle(
              db, P12CombatReports.OP_LOCAL_DEAD, village, state, buffs, BASE_TIME_MS),
          "1-line hook must intercept OP_LOCAL_DEAD");
      check(
          !L060_StageLifecycleGuard.handleStageLifecycle(
              db, P12CombatReports.OP_UPDATE_DPS, village, state, buffs, BASE_TIME_MS),
          "1-line hook must pass through unrelated opcodes such as OP_UPDATE_DPS");

      System.setProperty(L060_StageLifecycleGuard.PROP_GUARD_ENABLED, "false");
      try {
        check(
            !L060_StageLifecycleGuard.handleStageLifecycle(
                db, P12CombatReports.OP_STAGE_FAIL, village, state, buffs, BASE_TIME_MS),
            "Kill-switch=false must bypass handleStageLifecycle");
      } finally {
        System.clearProperty(L060_StageLifecycleGuard.PROP_GUARD_ENABLED);
      }
      System.out.println(
          "[L060-StageLifecycle][PASS] 1-line hook dispatch, unrelated opcode passthrough & kill-switch verified");
    } finally {
      L060_StageLifecycleGuard.clearSession(village);
      P12CombatReports.clearState(village);
    }
  }

  /** Verifies atomic single-winner concurrency on duplicate OP_STAGE_FAIL & OP_LOCAL_DEAD. */
  private static void testConcurrentLifecycleStress() throws Exception {
    int threads = 8;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    Session dungeon =
        createSession("l060-concurrent", 6050, PLAYER_SERIAL_BASE + 50, false, "run-conc-1");
    dungeon.combatPlayerHp(0.0);
    P12CombatReports.ActorReportState state = P12CombatReports.stateOf(dungeon);
    BuffTickScheduler buffs = new BuffTickScheduler(null, null);
    try {
      CountDownLatch start = new CountDownLatch(1);
      List<Future<LifecycleResult>> deadFutures = new ArrayList<>();
      List<Future<LifecycleResult>> failFutures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        deadFutures.add(
            pool.submit(
                () -> {
                  start.await();
                  return L060_StageLifecycleGuard.handleLocalDead(
                      null, dungeon, state, buffs, BASE_TIME_MS);
                }));
        failFutures.add(
            pool.submit(
                () -> {
                  start.await();
                  return L060_StageLifecycleGuard.handleStageFail(
                      null, dungeon, state, buffs, BASE_TIME_MS);
                }));
      }
      start.countDown();
      int deadAccepted = 0;
      for (Future<LifecycleResult> f : deadFutures) {
        if (f.get().accepted()) {
          deadAccepted++;
        }
      }
      int failAccepted = 0;
      for (Future<LifecycleResult> f : failFutures) {
        if (f.get().accepted()) {
          failAccepted++;
        }
      }
      check(deadAccepted == 1, "Concurrent OP_LOCAL_DEAD must accept exactly 1, got " + deadAccepted);
      check(failAccepted == 1, "Concurrent OP_STAGE_FAIL must accept exactly 1, got " + failAccepted);
      System.out.println(
          "[L060-StageLifecycle][PASS] 8-thread concurrency stress: deadAccepted=1, failAccepted=1");
    } finally {
      pool.shutdownNow();
      L060_StageLifecycleGuard.clearSession(dungeon);
      P12CombatReports.clearState(dungeon);
    }
  }

  private static Session createSession(
      String id, int charId, int playerSerial, boolean villageEntry, String runId) {
    Session session = new Session(id, null, Stage.GAME);
    session.accountId(charId + 100_000L);
    session.characterId(charId);
    session.playerSerial(playerSerial);
    session.villageEntry(villageEntry);
    session.dungeonRunId(runId);
    return session;
  }

  private static BuffTickScheduler.BuffSpec debuffSpec(String id, boolean global) {
    return new BuffTickScheduler.BuffSpec(
        id, "debuff", 1, 1, 60_000L, 0L, 0.0, 0.0, Map.of(), true, global);
  }

  private static BuffTickScheduler.FloorEffect newFloor(int ownerSerial, int floorSerial, long endMs) {
    return new BuffTickScheduler.FloorEffect(
        ownerSerial, floorSerial, "FLOOR_L060", 10.0F, 0.0F, 20.0F, 1.0F, 0.0F, 0.0F, endMs, true);
  }

  private static void seedActiveSpecialAttack(Database db, int charId, long nowMs) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    SpecialAttackStateService.chargeGauge(dao, charId, 200, nowMs);
    dao.runAtomic(
        true,
        conn -> {
          String sql =
              "UPDATE p12_special_attack_session "
                  + "SET state = 'ACTIVATED', expires_at_ms = ?, updated_at = ? "
                  + "WHERE character_id = ?";
          try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, nowMs + 60_000L);
            ps.setLong(2, nowMs);
            ps.setInt(3, charId);
            ps.executeUpdate();
          }
          return null;
        });
  }

  private static long readSpecialAttackUpdatedAt(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT updated_at FROM p12_special_attack_session WHERE character_id = ?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static String readWatchableRoomState(Database db, long roomNumber) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT state FROM g12_watchable_stage_room WHERE room_number = ?")) {
      ps.setLong(1, roomNumber);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
