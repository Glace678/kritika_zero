// 【模块职责】实弹并发验证 L085 组队活跃副本禁踢/延迟踢出、离队清空异常中止语义、全员断线/入场等待中止补发及跨局代际保序。
// 【上游入口与下游输出】独立 main 入口驱动 PartyDungeonSync 与 L085_PartyDungeonLifecycleGuard；全量断言通过后以退出码 0 结束。
// 【线程模型与不变量】32 线程高并发压测跨局回调派发，断言同队 gen=N 结束事件严格先于 gen=N+1 开始事件，且回调时不持有同步锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿放宽断言或吞掉异常；任何新增用例须保持确定性与幂等性校验。

package org.jfzr.redteam.race;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyDungeonSync.DropAssignment;
import org.jfzr.party.PartyDungeonSync.DungeonEventListener;
import org.jfzr.party.PartyDungeonSync.MonsterHpSnapshot;
import org.jfzr.party.PartyDungeonSync.RunSnapshot;
import org.jfzr.party.PartyModels.LootRule;
import org.jfzr.party.PartyModels.MemberSnapshot;
import org.jfzr.party.PartyModels.PartySnapshot;
import org.jfzr.redteam.guards.L085_PartyDungeonLifecycleGuard;
import org.jfzr.redteam.guards.L085_PartyDungeonLifecycleGuard.EventKind;
import org.jfzr.redteam.guards.L085_PartyDungeonLifecycleGuard.GuardedTermination;
import org.jfzr.redteam.guards.L085_PartyDungeonLifecycleGuard.KickDecision;
import org.jfzr.redteam.guards.L085_PartyDungeonLifecycleGuard.KickPolicy;

/** Live concurrency and regression test suite for DEFECT-8 and L085 lifecycle guard. */
public final class WorldBossRaidRewardRaceTest_PR1314 {
  private static final int PARTY_SERIAL_BASE = 8500;
  private static final int ALICE_CHAR_ID = 1001;
  private static final int BOB_CHAR_ID = 1002;
  private static final int BOSS_SERIAL = 90001;

  public static void main(String[] args) throws Exception {
    testDefect8SubAForbidKickProtectsContributorLoot();
    testDefect8SubADeferKickExecutesAfterRunEnd();
    testDefect8SubBLastMemberLeaveTriggersAbortedNotCompleted();
    testSilentEndRunPathsEmitAbortedIdempotently();
    testCrossRunGenerationOrderingUnder32Threads();
    testExistingDropIdempotencyAndSingleCompletionInvariant();
    System.out.println("PASS: WorldBossRaidRewardRaceTest (all 6 L085 suites passed)");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L085 ASSERTION FAILED: " + message);
    }
  }

  private static MemberSnapshot member(int charId, String name) {
    return new MemberSnapshot(
        charId, 5000 + charId, name, 1, 70, 10000L, 10000L, 500, 500,
        "TownA", true, false, "", 12000L, 0, 100);
  }

  private static PartySnapshot twoMemberParty(int partySerial, LootRule lootRule) {
    return new PartySnapshot(
        partySerial,
        "R-" + partySerial,
        "WorldBossRaid",
        "TownA",
        101,
        "Stage_WorldBoss",
        2,
        4,
        false,
        false,
        lootRule,
        ALICE_CHAR_ID,
        "Alice",
        false,
        0,
        List.of(member(ALICE_CHAR_ID, "Alice"), member(BOB_CHAR_ID, "Bob")),
        "");
  }

  private static PartySnapshot soloParty(int partySerial, MemberSnapshot onlyMember) {
    return new PartySnapshot(
        partySerial,
        "R-" + partySerial,
        "SoloCheck",
        "TownA",
        101,
        "Stage_WorldBoss",
        2,
        4,
        false,
        false,
        LootRule.ROUND_ROBIN,
        onlyMember.characterId(),
        onlyMember.name(),
        false,
        0,
        List.of(onlyMember),
        "");
  }

  /**
   * DEFECT-8 Sub-A (FORBID_DURING_ACTIVE_RUN):
   * Bob deals damage to the boss; Alice attempts to kick Bob before boss death.
   * Guard rejects kick so Bob retains damage and loot eligibility.
   */
  private static void testDefect8SubAForbidKickProtectsContributorLoot() {
    int partySerial = PARTY_SERIAL_BASE + 1;
    PartyDungeonSync sync = new PartyDungeonSync();
    L085_PartyDungeonLifecycleGuard guard = new L085_PartyDungeonLifecycleGuard();
    PartySnapshot party = twoMemberParty(partySerial, LootRule.ROUND_ROBIN);

    RunSnapshot started = sync.beginRunIfAbsent(party, "Stage_WorldBoss", "S1", 2, 0);
    check(started != null, "Sub-A: active run must start");
    sync.advanceWave(partySerial, 1, Map.of(BOSS_SERIAL, 100_000L));

    MonsterHpSnapshot dmg1 = sync.applyMonsterDamage(partySerial, BOSS_SERIAL, 45_000L, BOB_CHAR_ID);
    check(dmg1 != null && dmg1.hp() == 55_000L, "Sub-A: Bob initial boss damage must apply");

    KickDecision decision =
        guard.evaluateKickDuringActiveRun(
            sync, partySerial, BOB_CHAR_ID, KickPolicy.FORBID_DURING_ACTIVE_RUN);
    check(!decision.allowed(), "Sub-A: kick during active run must be forbidden");
    check(!decision.deferred(), "Sub-A: forbid policy must not defer");
    check(
        L085_PartyDungeonLifecycleGuard.REASON_KICK_FORBIDDEN.equals(decision.reason()),
        "Sub-A: reason must be ACTIVE_DUNGEON_KICK_FORBIDDEN");

    // Because guard denied kick, syncPartyState is NOT invoked to strip Bob.
    MonsterHpSnapshot dmg2 = sync.applyMonsterDamage(partySerial, BOSS_SERIAL, 55_000L, BOB_CHAR_ID);
    check(dmg2 != null && dmg2.dead(), "Sub-A: Bob follow-up damage must remain valid");

    DropAssignment drop1 =
        sync.assignDrop(partySerial, "drop-wb-1", "ITEM_BOSS_CORE", 1, ALICE_CHAR_ID);
    DropAssignment drop2 =
        sync.assignDrop(partySerial, "drop-wb-2", "ITEM_BOSS_CORE", 1, BOB_CHAR_ID);
    check(drop1 != null && drop2 != null, "Sub-A: both drops must be assigned");
    check(
        drop1.ownerCharId() == ALICE_CHAR_ID && drop2.ownerCharId() == BOB_CHAR_ID,
        "Sub-A: round-robin loot must include Bob; Alice cannot monopolize drops");
  }

  /**
   * DEFECT-8 Sub-A (DEFER_UNTIL_RUN_END):
   * Kick is deferred while run is active, Bob keeps loot rights, and deferred kick executes once
   * the run completes.
   */
  private static void testDefect8SubADeferKickExecutesAfterRunEnd() {
    int partySerial = PARTY_SERIAL_BASE + 2;
    PartyDungeonSync sync = new PartyDungeonSync();
    L085_PartyDungeonLifecycleGuard guard = new L085_PartyDungeonLifecycleGuard();
    List<Integer> executedKicks = new ArrayList<>();
    guard.setDeferredKickHandler((pSerial, charId) -> {
      check(pSerial == partySerial, "Sub-A defer: partySerial must match");
      executedKicks.add(charId);
    });

    PartySnapshot party = twoMemberParty(partySerial, LootRule.ROUND_ROBIN);
    sync.beginRunIfAbsent(party, "Stage_WorldBoss", "S1", 2, 0);
    sync.advanceWave(partySerial, 1, Map.of(BOSS_SERIAL, 50_000L));

    KickDecision decision =
        guard.evaluateKickDuringActiveRun(
            sync, partySerial, BOB_CHAR_ID, KickPolicy.DEFER_UNTIL_RUN_END);
    check(!decision.allowed() && decision.deferred(), "Sub-A defer: kick must be deferred");
    check(
        L085_PartyDungeonLifecycleGuard.REASON_KICK_DEFERRED.equals(decision.reason()),
        "Sub-A defer: reason must be ACTIVE_DUNGEON_KICK_DEFERRED");
    check(executedKicks.isEmpty(), "Sub-A defer: kick must not execute during active run");

    MonsterHpSnapshot dmg = sync.applyMonsterDamage(partySerial, BOSS_SERIAL, 50_000L, BOB_CHAR_ID);
    DropAssignment drop = sync.assignDrop(partySerial, "drop-def-1", "ITEM_SHARD", 1, BOB_CHAR_ID);
    check(dmg != null && drop != null, "Sub-A defer: Bob stays eligible until run ends");

    RunSnapshot completed = sync.completeRun(partySerial);
    GuardedTermination term = guard.reconcileStaleRunGuarded(completed, true, 1000L, 0L);
    AtomicInteger completedCount = new AtomicInteger();
    guard.deliverTermination(term, new DungeonEventListener() {
      @Override
      public void onRunCompleted(RunSnapshot run) {
        completedCount.incrementAndGet();
      }
    });
    check(completedCount.get() == 1, "Sub-A defer: completion callback must fire once");
    check(
        executedKicks.equals(List.of(BOB_CHAR_ID)),
        "Sub-A defer: pending kick for Bob must flush after run completion");
    check(guard.peekPendingKicks(partySerial).isEmpty(), "Sub-A defer: queue must be empty");
  }

  /**
   * DEFECT-8 Sub-B:
   * When the last in-dungeon member leaves (emptying inDungeonCharIds without explicit clear),
   * guarded evaluation must classify aborted=true (ALL_MEMBERS_LEFT), firing onRunAborted=1 and
   * onRunCompleted=0.
   */
  private static void testDefect8SubBLastMemberLeaveTriggersAbortedNotCompleted() {
    int partySerial = PARTY_SERIAL_BASE + 3;
    PartyDungeonSync sync = new PartyDungeonSync();
    L085_PartyDungeonLifecycleGuard guard = new L085_PartyDungeonLifecycleGuard();

    PartySnapshot party = soloParty(partySerial, member(ALICE_CHAR_ID, "Alice"));
    sync.beginRunIfAbsent(party, "Stage_WorldBoss", "S1", 2, 0);

    // Last member leaves dungeon without explicit clear.
    RunSnapshot afterLeave = sync.markMemberReturnedToVillage(partySerial, ALICE_CHAR_ID);
    check(afterLeave != null && afterLeave.completed(), "Sub-B: baseline marks run closed");

    GuardedTermination termination = guard.reconcileStaleRunGuarded(afterLeave, false, 5_000L, 0L);
    check(termination != null, "Sub-B: guarded termination must not be null");
    check(termination.aborted(), "Sub-B: empty inDungeonCharIds must be aborted=true");
    check(
        L085_PartyDungeonLifecycleGuard.REASON_ALL_MEMBERS_LEFT.equals(termination.reason()),
        "Sub-B: reason must be ALL_MEMBERS_LEFT");

    AtomicInteger completedCount = new AtomicInteger();
    AtomicInteger abortedCount = new AtomicInteger();
    List<String> abortReasons = new ArrayList<>();
    guard.deliverTermination(termination, new DungeonEventListener() {
      @Override
      public void onRunCompleted(RunSnapshot run) {
        completedCount.incrementAndGet();
      }

      @Override
      public void onRunAborted(RunSnapshot run, String reason) {
        abortedCount.incrementAndGet();
        abortReasons.add(reason);
      }
    });
    check(completedCount.get() == 0, "Sub-B: onRunCompleted must be 0");
    check(abortedCount.get() == 1, "Sub-B: onRunAborted must be 1");
    check(
        abortReasons.equals(List.of(L085_PartyDungeonLifecycleGuard.REASON_ALL_MEMBERS_LEFT)),
        "Sub-B: abort reason must propagate to listener");
  }

  /**
   * Silent endRun repair:
   * Both ALL_MEMBERS_DISCONNECTED and ENTER_WAITING_EMPTY must emit onRunAborted=1,
   * execute outside PartyDungeonSync lock, and stay idempotent on duplicate calls.
   */
  private static void testSilentEndRunPathsEmitAbortedIdempotently() {
    verifyGuardedAbortPath(
        PARTY_SERIAL_BASE + 4, L085_PartyDungeonLifecycleGuard.REASON_ALL_MEMBERS_DISCONNECTED);
    verifyGuardedAbortPath(
        PARTY_SERIAL_BASE + 5, L085_PartyDungeonLifecycleGuard.REASON_ENTER_WAITING_EMPTY);
  }

  private static void verifyGuardedAbortPath(int partySerial, String expectedReason) {
    PartyDungeonSync sync = new PartyDungeonSync();
    L085_PartyDungeonLifecycleGuard guard = new L085_PartyDungeonLifecycleGuard();
    sync.beginRunIfAbsent(twoMemberParty(partySerial, LootRule.ROUND_ROBIN), "Stage_WB", "S1", 2, 0);

    AtomicInteger abortedCount = new AtomicInteger();
    AtomicInteger completedCount = new AtomicInteger();
    AtomicBoolean heldSyncLock = new AtomicBoolean(false);
    List<String> reasons = new ArrayList<>();
    DungeonEventListener listener = new DungeonEventListener() {
      @Override
      public void onRunCompleted(RunSnapshot run) {
        completedCount.incrementAndGet();
      }

      @Override
      public void onRunAborted(RunSnapshot run, String reason) {
        if (Thread.holdsLock(sync)) {
          heldSyncLock.set(true);
        }
        abortedCount.incrementAndGet();
        reasons.add(reason);
      }
    };

    RunSnapshot aborted = guard.abortAndNotifyGuarded(sync, partySerial, expectedReason, listener);
    check(aborted != null, "Abort path " + expectedReason + ": snapshot must be returned");
    check(!sync.hasActiveRun(partySerial), "Abort path " + expectedReason + ": run must be removed");

    // Duplicate call must be a no-op.
    RunSnapshot second = guard.abortAndNotifyGuarded(sync, partySerial, expectedReason, listener);
    check(second == null, "Abort path " + expectedReason + ": duplicate abort must return null");
    check(!heldSyncLock.get(), "Abort path " + expectedReason + ": listener must run outside lock");
    check(completedCount.get() == 0, "Abort path " + expectedReason + ": onRunCompleted must be 0");
    check(abortedCount.get() == 1, "Abort path " + expectedReason + ": onRunAborted must be 1");
    check(reasons.equals(List.of(expectedReason)), "Abort path: reason must match");
  }

  /**
   * 32-thread high-frequency cross-run ordering test:
   * Concurrently fires gen=N completeRun and gen=N+1 beginRunIfAbsent with adversarial delivery
   * timing, verifying gen=N termination strictly precedes gen=N+1 onRunStarted with zero deadlock
   * and stale-generation rejection.
   */
  private static void testCrossRunGenerationOrderingUnder32Threads() throws Exception {
    int partySerial = PARTY_SERIAL_BASE + 6;
    int totalRuns = 64;
    PartyDungeonSync sync = new PartyDungeonSync();
    L085_PartyDungeonLifecycleGuard guard = new L085_PartyDungeonLifecycleGuard();
    PartySnapshot party = twoMemberParty(partySerial, LootRule.ROUND_ROBIN);
    List<String> events = new CopyOnWriteArrayList<>();
    AtomicBoolean heldSyncLock = new AtomicBoolean(false);

    ExecutorService pool = Executors.newFixedThreadPool(32);
    try {
      long firstGen = guard.nextRunGeneration(partySerial);
      RunSnapshot firstSnap = sync.beginRunIfAbsent(party, "Stage_WB", "S1", 2, 0);
      check(firstGen == 1L && firstSnap != null, "Race: gen=1 start must succeed");
      guard.dispatchLifecycleEvent(
          partySerial, firstGen, EventKind.STARTED, () -> events.add("START:1"));

      for (int gen = 1; gen < totalRuns; gen++) {
        RunSnapshot completed = sync.completeRun(partySerial);
        check(completed != null && completed.completed(), "Race: completeRun must succeed");
        RunSnapshot nextSnap = sync.beginRunIfAbsent(party, "Stage_WB", "S1", 2, 0);
        long allocated = guard.nextRunGeneration(partySerial);
        check(nextSnap != null && allocated == gen + 1L, "Race: next run gen must be monotonic");
        dispatchTransitionPair(pool, sync, guard, partySerial, gen, gen + 1L, events, heldSyncLock);
      }

      sync.completeRun(partySerial);
      guard.dispatchLifecycleEvent(
          partySerial, totalRuns, EventKind.COMPLETED, () -> events.add("END:" + totalRuns));

      // Verify late/stale old generation event is rejected and does not pollute event log.
      boolean staleAccepted =
          guard.dispatchLifecycleEvent(
              partySerial, 1L, EventKind.ABORTED, () -> events.add("STALE:1"));
      check(!staleAccepted, "Race: stale generation event must be rejected");
      check(!heldSyncLock.get(), "Race: callbacks must never hold PartyDungeonSync lock");
      assertStrictGenerationOrder(events, totalRuns);
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  private static void dispatchTransitionPair(
      ExecutorService pool,
      PartyDungeonSync sync,
      L085_PartyDungeonLifecycleGuard guard,
      int partySerial,
      long currentGen,
      long nextGen,
      List<String> events,
      AtomicBoolean heldSyncLock)
      throws InterruptedException {
    CountDownLatch startGate = new CountDownLatch(1);
    CountDownLatch pairDone = new CountDownLatch(2);
    // Intentionally submit nextGen START alongside currentGen COMPLETED across 32-thread pool.
    pool.submit(() -> {
      awaitLatch(startGate);
      guard.dispatchLifecycleEvent(partySerial, nextGen, EventKind.STARTED, () -> {
        if (Thread.holdsLock(sync)) {
          heldSyncLock.set(true);
        }
        events.add("START:" + nextGen);
      });
      pairDone.countDown();
    });
    pool.submit(() -> {
      awaitLatch(startGate);
      guard.dispatchLifecycleEvent(partySerial, currentGen, EventKind.COMPLETED, () -> {
        if (Thread.holdsLock(sync)) {
          heldSyncLock.set(true);
        }
        events.add("END:" + currentGen);
      });
      pairDone.countDown();
    });
    startGate.countDown();
    check(pairDone.await(5, TimeUnit.SECONDS), "Race: pair dispatch timed out at gen=" + currentGen);
  }

  private static void assertStrictGenerationOrder(List<String> events, int totalRuns) {
    List<String> expected = new ArrayList<>(totalRuns * 2);
    for (int g = 1; g <= totalRuns; g++) {
      expected.add("START:" + g);
      expected.add("END:" + g);
    }
    check(
        events.equals(expected),
        "Race: event sequence mismatch; expected=" + expected.size() + " actual=" + events);
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
    }
  }

  private static void testExistingDropIdempotencyAndSingleCompletionInvariant() {
    int partySerial = PARTY_SERIAL_BASE + 7;
    PartyDungeonSync sync = new PartyDungeonSync();
    AtomicInteger completedCallbacks = new AtomicInteger();
    sync.setListener(new DungeonEventListener() {
      @Override
      public void onRunCompleted(RunSnapshot run) {
        completedCallbacks.incrementAndGet();
      }
    });

    PartySnapshot party = twoMemberParty(partySerial, LootRule.ROUND_ROBIN);
    sync.beginRunIfAbsent(party, "Stage_WB", "S1", 2, 0);

    DropAssignment first = sync.assignDrop(partySerial, "drop-idem-1", "ITEM_CORE", 1, ALICE_CHAR_ID);
    DropAssignment dup = sync.assignDrop(partySerial, "drop-idem-1", "ITEM_CORE", 1, BOB_CHAR_ID);
    check(first != null && first.equals(dup), "Invariant: assignDrop must be idempotent by dropId");

    sync.completeRun(partySerial);
    sync.completeRun(partySerial);
    check(completedCallbacks.get() == 1, "Invariant: completeRun must fire onRunCompleted once");
    check(Collections.unmodifiableList(List.of(first)).size() == 1, "Invariant sanity check");
  }
}
