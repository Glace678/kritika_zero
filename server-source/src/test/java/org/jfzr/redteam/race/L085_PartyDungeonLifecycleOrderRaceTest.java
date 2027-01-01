// 【模块职责】32线程实弹压测与回归套件：验证 L085_PartyDungeonLifecycleV2Guard 对弃本误报、静默删局、跨局乱序、ABA回城与主城重连分掉的全面防线。
// 【上游入口与下游输出】独立 main 入口零 JUnit 依赖驱动 PartyDungeonSync、PartyRuntimeService 与 V2 防御胶囊；全量 5 组用例 PASS 后返回退出码 0。
// 【线程模型与不变量】32 线程 150 轮（>=1,200 局）并发切局校验 outOfOrder=0、dupRunComplete=0 且回调均在锁外执行；单局 assignDrop 按 dropId 幂等。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿弱化断言或跳过基线对照；运行前须先执行 python3 server-source/build.py 更新 server.jar。

package org.jfzr.redteam.race;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyDungeonSync.DropAssignment;
import org.jfzr.party.PartyDungeonSync.DungeonEventListener;
import org.jfzr.party.PartyDungeonSync.RunSnapshot;
import org.jfzr.party.PartyModels.LootRule;
import org.jfzr.party.PartyModels.MemberSnapshot;
import org.jfzr.party.PartyModels.PartySnapshot;
import org.jfzr.party.PartyModels.Status;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.redteam.guards.L085_PartyDungeonLifecycleV2Guard;
import org.jfzr.redteam.guards.L085_PartyDungeonLifecycleV2Guard.EventKind;
import org.jfzr.redteam.guards.L085_PartyDungeonLifecycleV2Guard.GuardedTermination;
import org.jfzr.redteam.guards.L085_PartyDungeonLifecycleV2Guard.VillageReturnOutcome;
import org.jfzr.redteam.guards.L085_PartyDungeonLifecycleV2Guard.VillageReturnResult;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

/** 32-thread race and regression test suite for L085_PartyDungeonLifecycleV2Guard. */
public final class L085_PartyDungeonLifecycleOrderRaceTest {
  private static final int ALICE_CHAR_ID = 701;
  private static final int BOB_CHAR_ID = 702;
  private static final String STAGE_DUNGEON = "Stage_Dungeon_01";
  private static final String STAGE_TOWN = "TownA";

  public static void main(String[] args) throws Exception {
    runCase1AbandonAndSilentCleanupControl();
    runCase2CrossRunOrdering32Threads150Rounds();
    runCase3AbaDelayedVillageReturnProtection();
    runCase4VillageReconnectDropIsolation();
    runCase5DropIdempotencyInvariant();
    System.out.println("ALL PASS: L085_PartyDungeonLifecycleOrderRaceTest (Cases 1-5)");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L085 V2 ASSERTION FAILED: " + message);
    }
  }

  private static MemberSnapshot member(int charId, String name) {
    return new MemberSnapshot(
        charId, 5000 + charId, name, 1, 70, 10000L, 10000L, 500, 500,
        STAGE_TOWN, true, false, "", 12000L, 0, 100);
  }

  private static PartySnapshot partySnapshot(int serial, LootRule rule, List<MemberSnapshot> members) {
    int leaderId = members.isEmpty() ? 0 : members.get(0).characterId();
    String leaderName = members.isEmpty() ? "" : members.get(0).name();
    return new PartySnapshot(
        serial, "R-" + serial, "DungeonParty", STAGE_TOWN, 101, STAGE_DUNGEON,
        2, 4, false, false, rule, leaderId, leaderName, false, 0, members, "");
  }

  private static Session makeSession(
      SessionManager sm, int charId, int playerSerial, String name, String stage, String dungeonRunId) {
    Session s = new Session("l085-" + charId + "-" + playerSerial, new EmbeddedChannel(), Stage.GAME);
    s.account(name);
    s.characterId(charId);
    s.playerSerial(playerSerial);
    s.villageEntry(STAGE_TOWN.equals(stage));
    s.currentStage(stage);
    s.dungeonRunId(dungeonRunId);
    s.combatSector("S1");
    s.identityFrameSent(true);
    s.villageASent(true);
    s.sceneIdentity(new RoleBusinessFrames.Scene(
        playerSerial, 1, 1, "town", 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, charId, false, true));
    sm.add(s);
    return s;
  }

  /**
   * Case 1: 4 last-member-exit paths & 2 silent deletion paths baseline vs V2 guard.
   */
  private static void runCase1AbandonAndSilentCleanupControl() {
    // 1A. Baseline: 20 rounds of last-member leave misreport onRunCompleted=20, onRunAborted=0.
    PartyDungeonSync baselineSync = new PartyDungeonSync();
    AtomicInteger baseCompleted = new AtomicInteger();
    AtomicInteger baseAborted = new AtomicInteger();
    baselineSync.setListener(new DungeonEventListener() {
      @Override
      public void onRunCompleted(RunSnapshot run) {
        baseCompleted.incrementAndGet();
      }

      @Override
      public void onRunAborted(RunSnapshot run, String reason) {
        baseAborted.incrementAndGet();
      }
    });
    for (int i = 0; i < 20; i++) {
      int pSerial = 9100 + i;
      PartySnapshot solo = partySnapshot(pSerial, LootRule.ROUND_ROBIN, List.of(member(ALICE_CHAR_ID, "Alice")));
      baselineSync.beginRunIfAbsent(solo, STAGE_DUNGEON, "S1", 2, 0);
      baselineSync.markMemberReturnedToVillage(pSerial, ALICE_CHAR_ID);
    }
    check(baseCompleted.get() == 20 && baseAborted.get() == 0,
        "Case 1 baseline: expected 20/20 misreported completions, got completed="
            + baseCompleted.get() + " aborted=" + baseAborted.get());

    // 1B. Baseline silent cleanup: syncPartyState(empty) & endRun emit 0 onRunAborted.
    AtomicInteger silentBaseAborted = new AtomicInteger();
    AtomicInteger silentBaseCompleted = new AtomicInteger();
    PartyDungeonSync silentSync = new PartyDungeonSync();
    silentSync.setListener(new DungeonEventListener() {
      @Override
      public void onRunCompleted(RunSnapshot run) {
        silentBaseCompleted.incrementAndGet();
      }

      @Override
      public void onRunAborted(RunSnapshot run, String reason) {
        silentBaseAborted.incrementAndGet();
      }
    });
    PartySnapshot p1 = partySnapshot(9150, LootRule.ROUND_ROBIN, List.of(member(ALICE_CHAR_ID, "Alice")));
    silentSync.beginRunIfAbsent(p1, STAGE_DUNGEON, "S1", 2, 0);
    silentSync.syncPartyState(9150, partySnapshot(9150, LootRule.ROUND_ROBIN, List.of()));
    PartySnapshot p2 = partySnapshot(9151, LootRule.ROUND_ROBIN, List.of(member(ALICE_CHAR_ID, "Alice")));
    silentSync.beginRunIfAbsent(p2, STAGE_DUNGEON, "S1", 2, 0);
    silentSync.endRun(9151);
    check(silentBaseAborted.get() == 0 && silentBaseCompleted.get() == 0,
        "Case 1 baseline silent cleanup must emit 0 callbacks");

    // 1C. V2 Guard: 20/20 rounds strictly emit onRunAborted=20, onRunCompleted=0.
    PartyDungeonSync guardedSync = new PartyDungeonSync();
    L085_PartyDungeonLifecycleV2Guard guard = new L085_PartyDungeonLifecycleV2Guard();
    AtomicInteger guardCompleted = new AtomicInteger();
    AtomicInteger guardAborted = new AtomicInteger();
    List<String> abortReasons = new ArrayList<>();
    DungeonEventListener guardListener = new DungeonEventListener() {
      @Override
      public void onRunCompleted(RunSnapshot run) {
        guardCompleted.incrementAndGet();
      }

      @Override
      public void onRunAborted(RunSnapshot run, String reason) {
        check(!Thread.holdsLock(guardedSync), "Case 1: listener must run outside sync lock");
        guardAborted.incrementAndGet();
        abortReasons.add(reason);
      }
    };
    for (int i = 0; i < 20; i++) {
      int pSerial = 9200 + i;
      PartySnapshot solo = partySnapshot(pSerial, LootRule.ROUND_ROBIN, List.of(member(ALICE_CHAR_ID, "Alice")));
      RunSnapshot started = guardedSync.beginRunIfAbsent(solo, STAGE_DUNGEON, "S1", 2, 0);
      VillageReturnResult res = guard.markMemberReturnedToVillageGuarded(
          guardedSync, pSerial, started.runId(), ALICE_CHAR_ID, guardListener);
      check(res.outcome() == VillageReturnOutcome.ABORTED_LAST_MEMBER,
          "Case 1 guarded: expected ABORTED_LAST_MEMBER at round " + i);
    }
    check(guardAborted.get() == 20 && guardCompleted.get() == 0,
        "Case 1 guarded: expected onRunAborted=20, onRunCompleted=0, got aborted="
            + guardAborted.get() + " completed=" + guardCompleted.get());

    // 1D. Verify classifyExitTermination across all 4 exit paths & explicit completion.
    RunSnapshot sampleSnap = guardedSync.beginRunIfAbsent(
        partySnapshot(9250, LootRule.ROUND_ROBIN, List.of(member(ALICE_CHAR_ID, "Alice"))),
        STAGE_DUNGEON, "S1", 2, 0);
    GuardedTermination tStale = guard.classifyExitTermination(sampleSnap, 0, false, null);
    GuardedTermination tRemove = guard.classifyExitTermination(sampleSnap, 0, false, "ALL_MEMBERS_LEFT");
    GuardedTermination tClear = guard.classifyExitTermination(sampleSnap, 0, true, "IGNORED");
    check(tStale != null && tStale.aborted()
        && L085_PartyDungeonLifecycleV2Guard.REASON_ALL_MEMBERS_LEFT.equals(tStale.reason()),
        "Case 1: classifyExitTermination must default to ALL_MEMBERS_LEFT");
    check(tRemove != null && tRemove.aborted(), "Case 1: remove exit must classify aborted=true");
    check(tClear != null && !tClear.aborted(), "Case 1: explicit clear must classify aborted=false");

    // 1E. Verify 2 silent cleanup paths emit exactly 1 onRunAborted each and are idempotent.
    verifySilentAbortPath(guard, 9260, L085_PartyDungeonLifecycleV2Guard.REASON_ENTER_WAITING_EMPTY);
    verifySilentAbortPath(guard, 9261, L085_PartyDungeonLifecycleV2Guard.REASON_EMPTY_PARTY_SNAPSHOT);

    System.out.println("PASS [Case 1]: baselineMisreport=20/20, guardedAborted=20/20, "
        + "guardedCompleted=0, silentAbort=2/2");
  }

  private static void verifySilentAbortPath(
      L085_PartyDungeonLifecycleV2Guard guard, int partySerial, String reason) {
    PartyDungeonSync sync = new PartyDungeonSync();
    sync.beginRunIfAbsent(
        partySnapshot(partySerial, LootRule.ROUND_ROBIN, List.of(member(ALICE_CHAR_ID, "Alice"))),
        STAGE_DUNGEON, "S1", 2, 0);
    AtomicInteger aborted = new AtomicInteger();
    AtomicInteger completed = new AtomicInteger();
    List<String> reasons = new ArrayList<>();
    DungeonEventListener listener = new DungeonEventListener() {
      @Override
      public void onRunCompleted(RunSnapshot run) {
        completed.incrementAndGet();
      }

      @Override
      public void onRunAborted(RunSnapshot run, String r) {
        check(!Thread.holdsLock(sync), "Silent abort listener must execute off-lock");
        aborted.incrementAndGet();
        reasons.add(r);
      }
    };
    RunSnapshot snap = guard.abortSilentCleanupGuarded(sync, partySerial, reason, listener);
    check(snap != null && !sync.hasActiveRun(partySerial), "Silent abort must remove run: " + reason);
    RunSnapshot dup = guard.abortSilentCleanupGuarded(sync, partySerial, reason, listener);
    check(dup == null, "Duplicate silent abort must be idempotent: " + reason);
    check(aborted.get() == 1 && completed.get() == 0,
        "Silent abort must emit onRunAborted=1, onRunCompleted=0 for " + reason);
    check(reasons.equals(List.of(reason)), "Silent abort reason mismatch: " + reasons);
  }

  /**
   * Case 2: 32 threads, 150 rounds (>= 1,200 runs) concurrent cross-run ordering & idempotency.
   */
  private static void runCase2CrossRunOrdering32Threads150Rounds() throws Exception {
    final int partyCount = 8;
    final int roundsPerParty = 150; // 8 * 150 = 1,200 runs
    final int totalExpectedRuns = partyCount * roundsPerParty;
    PartyDungeonSync sync = new PartyDungeonSync();
    L085_PartyDungeonLifecycleV2Guard guard = new L085_PartyDungeonLifecycleV2Guard();
    Map<Integer, List<String>> logsByParty = new ConcurrentHashMap<>();
    AtomicBoolean heldSyncLock = new AtomicBoolean(false);
    AtomicInteger dupRunComplete = new AtomicInteger(0);
    Set<String> completedRunIds = ConcurrentHashMap.newKeySet();

    ExecutorService pool = Executors.newFixedThreadPool(32);
    try {
      CountDownLatch allPartiesDone = new CountDownLatch(partyCount);
      List<Throwable> errors = new CopyOnWriteArrayList<>();

      for (int pIdx = 0; pIdx < partyCount; pIdx++) {
        final int partySerial = 9300 + pIdx;
        final List<String> log = new CopyOnWriteArrayList<>();
        logsByParty.put(partySerial, log);
        final PartySnapshot party = partySnapshot(
            partySerial, LootRule.ROUND_ROBIN,
            List.of(member(ALICE_CHAR_ID + pIdx * 10, "Alice" + pIdx),
                member(BOB_CHAR_ID + pIdx * 10, "Bob" + pIdx)));

        pool.submit(() -> {
          try {
            drivePartyGenerations(
                pool, sync, guard, party, roundsPerParty, log,
                heldSyncLock, completedRunIds, dupRunComplete);
          } catch (Throwable t) {
            errors.add(t);
          } finally {
            allPartiesDone.countDown();
          }
        });
      }

      check(allPartiesDone.await(30, TimeUnit.SECONDS), "Case 2: 32-thread stress timed out");
      check(errors.isEmpty(), "Case 2: unexpected errors: " + errors);
      check(!heldSyncLock.get(), "Case 2: callback must never hold PartyDungeonSync lock");
      check(dupRunComplete.get() == 0, "Case 2: duplicate run completion detected=" + dupRunComplete.get());

      int outOfOrder = 0;
      for (int pIdx = 0; pIdx < partyCount; pIdx++) {
        int partySerial = 9300 + pIdx;
        List<String> actual = logsByParty.get(partySerial);
        outOfOrder += countOrderViolations(actual, roundsPerParty);
        // Verify stale generation rejection after completion.
        boolean staleAccepted = guard.dispatchOrdered(
            partySerial, 1L, EventKind.ABORTED, () -> actual.add("STALE:1"));
        check(!staleAccepted, "Case 2: stale gen=1 event must be rejected for party " + partySerial);
      }
      check(outOfOrder == 0, "Case 2: expected outOfOrder=0, got " + outOfOrder);
      check(completedRunIds.size() == totalExpectedRuns,
          "Case 2: expected unique completed runs=" + totalExpectedRuns
              + ", got " + completedRunIds.size());
      System.out.println("PASS [Case 2]: threads=32, rounds=150, totalRuns="
          + totalExpectedRuns + ", outOfOrder=" + outOfOrder
          + ", dupRunComplete=" + dupRunComplete.get());
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  private static void drivePartyGenerations(
      ExecutorService pool,
      PartyDungeonSync sync,
      L085_PartyDungeonLifecycleV2Guard guard,
      PartySnapshot party,
      int rounds,
      List<String> log,
      AtomicBoolean heldSyncLock,
      Set<String> completedRunIds,
      AtomicInteger dupRunComplete) throws InterruptedException {
    int partySerial = party.partySerial();
    DungeonEventListener listener = new DungeonEventListener() {
      @Override
      public void onRunCompleted(RunSnapshot run) {
        if (Thread.holdsLock(sync)) {
          heldSyncLock.set(true);
        }
        if (!completedRunIds.add(run.runId())) {
          dupRunComplete.incrementAndGet();
        }
        log.add("END:" + run.runId());
      }

      @Override
      public void onRunAborted(RunSnapshot run, String reason) {
        if (Thread.holdsLock(sync)) {
          heldSyncLock.set(true);
        }
        if (!completedRunIds.add(run.runId())) {
          dupRunComplete.incrementAndGet();
        }
        log.add("END:" + run.runId());
      }
    };

    long firstGen = guard.allocateRunGeneration(partySerial);
    RunSnapshot curSnap = sync.beginRunIfAbsent(party, STAGE_DUNGEON, "S1", 2, 0);
    check(firstGen == 1L && curSnap != null, "Case 2: gen=1 start failed");
    final RunSnapshot initialSnap = curSnap;
    guard.dispatchOrdered(partySerial, firstGen, EventKind.STARTED,
        () -> log.add("START:" + initialSnap.runId()));

    for (int g = 1; g < rounds; g++) {
      RunSnapshot ended = sync.completeRun(partySerial);
      check(ended != null && ended.completed(), "Case 2: completeRun failed at gen=" + g);
      RunSnapshot nextSnap = sync.beginRunIfAbsent(party, STAGE_DUNGEON, "S1", 2, 0);
      long nextGen = guard.allocateRunGeneration(partySerial);
      check(nextSnap != null && nextGen == g + 1L, "Case 2: next run start failed at gen=" + (g + 1));

      final long curGen = g;
      final RunSnapshot endedSnap = ended;
      final RunSnapshot startedNextSnap = nextSnap;
      CountDownLatch gate = new CountDownLatch(1);
      CountDownLatch pairDone = new CountDownLatch(3);

      // Submit nextGen STARTED concurrently with curGen termination + duplicate termination replay.
      pool.submit(() -> {
        awaitLatch(gate);
        guard.dispatchOrdered(partySerial, nextGen, EventKind.STARTED, () -> {
          if (Thread.holdsLock(sync)) {
            heldSyncLock.set(true);
          }
          log.add("START:" + startedNextSnap.runId());
        });
        pairDone.countDown();
      });
      pool.submit(() -> {
        awaitLatch(gate);
        GuardedTermination term = guard.classifyExitTermination(endedSnap, 0, true, "");
        guard.deliverTermination(curGen, term, listener);
        pairDone.countDown();
      });
      pool.submit(() -> {
        awaitLatch(gate);
        GuardedTermination dupTerm = guard.classifyExitTermination(endedSnap, 0, true, "");
        guard.deliverTermination(curGen, dupTerm, listener);
        pairDone.countDown();
      });
      gate.countDown();
      check(pairDone.await(5, TimeUnit.SECONDS), "Case 2: pair dispatch timed out at gen=" + curGen);
    }

    RunSnapshot lastEnded = sync.completeRun(partySerial);
    GuardedTermination lastTerm = guard.classifyExitTermination(lastEnded, 0, true, "");
    guard.deliverTermination(rounds, lastTerm, listener);
  }

  private static int countOrderViolations(List<String> actual, int rounds) {
    if (actual.size() != rounds * 2) {
      return Math.abs(actual.size() - rounds * 2) + 1;
    }
    int violations = 0;
    for (int i = 0; i < rounds; i++) {
      String startEntry = actual.get(i * 2);
      String endEntry = actual.get(i * 2 + 1);
      if (!startEntry.startsWith("START:") || !endEntry.startsWith("END:")) {
        violations++;
        continue;
      }
      String startId = startEntry.substring("START:".length());
      String endId = endEntry.substring("END:".length());
      if (!startId.equals(endId)) {
        violations++;
      }
    }
    return violations;
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * Case 3: ABA delayed village return from Run 1 arriving after Run 2 starts.
   */
  private static void runCase3AbaDelayedVillageReturnProtection() {
    int baseSerial = 9401;
    PartySnapshot baseParty = partySnapshot(
        baseSerial, LootRule.ROUND_ROBIN, List.of(member(ALICE_CHAR_ID, "Alice")));

    // 3A. Baseline reproduction: delayed markMemberReturnedToVillage kills Run 2.
    PartyDungeonSync baselineSync = new PartyDungeonSync();
    List<String> baseCompletedIds = new ArrayList<>();
    baselineSync.setListener(new DungeonEventListener() {
      @Override
      public void onRunCompleted(RunSnapshot run) {
        baseCompletedIds.add(run.runId());
      }
    });
    RunSnapshot baseRun1 = baselineSync.beginRunIfAbsent(baseParty, STAGE_DUNGEON, "S1", 2, 0);
    baselineSync.completeRun(baseSerial);
    RunSnapshot baseRun2 = baselineSync.beginRunIfAbsent(baseParty, STAGE_DUNGEON, "S1", 2, 0);
    baselineSync.markMemberReturnedToVillage(baseSerial, ALICE_CHAR_ID);
    check(!baselineSync.hasActiveRun(baseSerial) && baseCompletedIds.contains(baseRun2.runId()),
        "Case 3 baseline: expected ABA kill of Run 2 (run1=" + baseRun1.runId() + ")");

    // 3B. Guarded verification: delayed Run 1 return ignored, Run 2 remains active.
    int guardSerial = 9402;
    PartySnapshot guardParty = partySnapshot(
        guardSerial, LootRule.ROUND_ROBIN, List.of(member(ALICE_CHAR_ID, "Alice")));
    PartyDungeonSync guardedSync = new PartyDungeonSync();
    L085_PartyDungeonLifecycleV2Guard guard = new L085_PartyDungeonLifecycleV2Guard();
    List<String> guardCompletedIds = new ArrayList<>();
    List<String> guardAbortedIds = new ArrayList<>();
    DungeonEventListener listener = new DungeonEventListener() {
      @Override
      public void onRunCompleted(RunSnapshot run) {
        guardCompletedIds.add(run.runId());
      }

      @Override
      public void onRunAborted(RunSnapshot run, String reason) {
        guardAbortedIds.add(run.runId());
      }
    };

    RunSnapshot run1 = guardedSync.beginRunIfAbsent(guardParty, STAGE_DUNGEON, "S1", 2, 0);
    RunSnapshot run1Ended = guardedSync.completeRun(guardSerial);
    guard.deliverTermination(guard.classifyExitTermination(run1Ended, 0, true, ""), listener);
    RunSnapshot run2 = guardedSync.beginRunIfAbsent(guardParty, STAGE_DUNGEON, "S1", 2, 0);

    VillageReturnResult staleRes = guard.markMemberReturnedToVillageGuarded(
        guardedSync, guardSerial, run1.runId(), ALICE_CHAR_ID, listener);
    check(staleRes.outcome() == VillageReturnOutcome.STALE_RUN_IGNORED,
        "Case 3 guarded: delayed Run 1 event must return STALE_RUN_IGNORED");
    VillageReturnResult blankRes = guard.markMemberReturnedToVillageGuarded(
        guardedSync, guardSerial, "", ALICE_CHAR_ID, listener);
    check(blankRes.outcome() == VillageReturnOutcome.STALE_RUN_IGNORED,
        "Case 3 guarded: blank expectedRunId must return STALE_RUN_IGNORED");

    boolean run2StillActive = guardedSync.hasActiveRun(guardSerial)
        && run2.runId().equals(guardedSync.snapshot(guardSerial).runId());
    check(run2StillActive, "Case 3 guarded: Run 2 must remain active after stale Run 1 event");
    check(!guardCompletedIds.contains(run2.runId()) && !guardAbortedIds.contains(run2.runId()),
        "Case 3 guarded: Run 2 must not appear in completed/aborted callbacks");

    System.out.println("PASS [Case 3]: baselineAbaKilledRun2=true, guardedOutcome="
        + staleRes.outcome() + ", run2StillActive=" + run2StillActive);
  }

  /**
   * Case 4: Town reconnect drop isolation baseline vs V2 guard.
   */
  private static void runCase4VillageReconnectDropIsolation() {
    // 4A. Baseline reproduction via PartyRuntimeService + PartyState.purgeExpiredDisconnectedLocked.
    SessionManager sm = new SessionManager();
    AtomicLong clockNs = new AtomicLong(1_000_000_000_000L);
    AtomicLong clockMs = new AtomicLong(1_000_000L);
    PartyRuntimeService parties = new PartyRuntimeService(
        sm, new RoomInviteLobbyService(), st -> true, (peer, pkt) -> {},
        null, Map.of(), null, null, null, 120_000L, clockNs::get, clockMs::get);
    Session alice = makeSession(sm, ALICE_CHAR_ID, 1701, "Alice", STAGE_TOWN, "");
    Session bob = makeSession(sm, BOB_CHAR_ID, 1702, "Bob", STAGE_TOWN, "");
    var created = parties.createParty(alice, "DropTest", STAGE_TOWN, 101, STAGE_DUNGEON, 2, 4, "", false);
    check(created.status() == Status.OK, "Case 4: createParty failed");
    int partySerial = created.party().partySerial();
    check(parties.invite(alice, "Bob").status() == Status.OK, "Case 4: invite failed");
    check(parties.respondInvite(bob, 0).status() == Status.OK, "Case 4: accept failed");
    check(parties.setLootRule(alice, LootRule.ROUND_ROBIN).status() == Status.OK,
        "Case 4: set ROUND_ROBIN failed");
    check(parties.setReady(alice, true).status() == Status.OK, "Case 4: Alice ready");
    check(parties.setReady(bob, true).status() == Status.OK, "Case 4: Bob ready");
    check(parties.startEnterWaiting(alice, 1).status() == Status.OK, "Case 4: launch run");

    RunSnapshot baseRun = parties.dungeonSync().snapshot(partySerial);
    check(baseRun != null && !baseRun.completed(), "Case 4: active run expected");
    alice.currentStage(baseRun.stageId());
    alice.dungeonRunId(baseRun.runId());
    bob.currentStage(baseRun.stageId());
    bob.dungeonRunId(baseRun.runId());

    // Bob disconnects during active run.
    bob.revoke();
    bob.channel().close().syncUninterruptibly();
    sm.remove(bob);
    parties.onDisconnect(bob);
    check(parties.dungeonSync().disconnectedMembers(partySerial).containsKey(BOB_CHAR_ID),
        "Case 4: Bob must be marked disconnected");

    // Bob reconnects staying in TownA with empty dungeonRunId.
    Session bobTown = makeSession(sm, BOB_CHAR_ID, 2702, "Bob", STAGE_TOWN, "");
    // Trigger maintenance (purgeExpiredDisconnectedLocked via getPartyInfo).
    parties.getPartyInfo(partySerial);
    DropAssignment baseDrop1 = parties.dungeonSync().assignDrop(partySerial, "b-d1", "ITEM_A", 1, ALICE_CHAR_ID);
    DropAssignment baseDrop2 = parties.dungeonSync().assignDrop(partySerial, "b-d2", "ITEM_A", 1, ALICE_CHAR_ID);
    boolean baseBobGotDrop = (baseDrop1 != null && baseDrop1.ownerCharId() == BOB_CHAR_ID)
        || (baseDrop2 != null && baseDrop2.ownerCharId() == BOB_CHAR_ID);
    check(baseBobGotDrop, "Case 4 baseline: expected idle town Bob to steal ROUND_ROBIN drop");

    // 4B. V2 Guard verification: shouldRestoreDungeonReconnect=false prevents restoring Bob.
    L085_PartyDungeonLifecycleV2Guard guard = new L085_PartyDungeonLifecycleV2Guard();
    check(!guard.shouldRestoreDungeonReconnect(bobTown, baseRun),
        "Case 4 guarded: town session (dungeonRunId='') must NOT restore dungeon reconnect");
    check(guard.shouldEvictReconnectedVillageMember(bobTown, baseRun),
        "Case 4 guarded: town session should be evicted from active dungeon candidates");
    check(guard.shouldRestoreDungeonReconnect(alice, baseRun),
        "Case 4 guarded: in-dungeon Alice session must satisfy shouldRestoreDungeonReconnect");

    // Simulate guarded maintenance: Bob stays excluded from active run, so 10 ROUND_ROBIN drops go to Alice.
    PartyDungeonSync guardedSync = new PartyDungeonSync();
    int guardedSerial = 9501;
    PartySnapshot twoMembers = partySnapshot(
        guardedSerial, LootRule.ROUND_ROBIN,
        List.of(member(ALICE_CHAR_ID, "Alice"), member(BOB_CHAR_ID, "Bob")));
    RunSnapshot guardedRun = guardedSync.beginRunIfAbsent(twoMembers, STAGE_DUNGEON, "S1", 2, 0);
    if (guard.shouldEvictReconnectedVillageMember(bobTown, guardedRun)) {
      PartySnapshot activeOnly = partySnapshot(
          guardedSerial, LootRule.ROUND_ROBIN, List.of(member(ALICE_CHAR_ID, "Alice")));
      guardedSync.syncPartyState(guardedSerial, activeOnly);
    }
    int aliceDrops = 0;
    int bobDrops = 0;
    for (int i = 0; i < 10; i++) {
      DropAssignment drop = guardedSync.assignDrop(
          guardedSerial, "g-drop-" + i, "ITEM_CORE", 1, ALICE_CHAR_ID);
      check(drop != null, "Case 4 guarded: drop must be assigned");
      if (drop.ownerCharId() == ALICE_CHAR_ID) {
        aliceDrops++;
      } else if (drop.ownerCharId() == BOB_CHAR_ID) {
        bobDrops++;
      }
    }
    boolean bobGotDropInVillage = bobDrops > 0;
    check(aliceDrops == 10 && !bobGotDropInVillage,
        "Case 4 guarded: expected aliceDrops=10, bobDrops=0, got alice=" + aliceDrops + " bob=" + bobDrops);
    System.out.println("PASS [Case 4]: baselineBobStoleDrop=true, shouldRestoreDungeonReconnect=false, "
        + "aliceDrops=" + aliceDrops + ", bobGotDropInVillage=" + bobGotDropInVillage);
  }

  /**
   * Case 5: Adjacent invariant — assignDrop remains strictly idempotent per dropId.
   */
  private static void runCase5DropIdempotencyInvariant() {
    int partySerial = 9601;
    PartyDungeonSync sync = new PartyDungeonSync();
    AtomicInteger dropEventCount = new AtomicInteger();
    sync.setListener(new DungeonEventListener() {
      @Override
      public void onDropAssigned(RunSnapshot run, DropAssignment drop) {
        dropEventCount.incrementAndGet();
      }
    });
    PartySnapshot party = partySnapshot(
        partySerial, LootRule.ROUND_ROBIN,
        List.of(member(ALICE_CHAR_ID, "Alice"), member(BOB_CHAR_ID, "Bob")));
    sync.beginRunIfAbsent(party, STAGE_DUNGEON, "S1", 2, 0);

    DropAssignment first = sync.assignDrop(partySerial, "drop-idem-9601", "ITEM_SHARD", 1, ALICE_CHAR_ID);
    int dupDropIds = 0;
    for (int i = 0; i < 10; i++) {
      DropAssignment replay = sync.assignDrop(partySerial, "drop-idem-9601", "ITEM_SHARD", 1, BOB_CHAR_ID);
      if (replay == null || !replay.equals(first)) {
        dupDropIds++;
      }
    }
    check(first != null && dupDropIds == 0 && dropEventCount.get() == 1,
        "Case 5: assignDrop must be strictly idempotent; dupDropIds=" + dupDropIds
            + " events=" + dropEventCount.get());
    System.out.println("PASS [Case 5]: dupDropIds=" + dupDropIds
        + ", onDropAssignedEvents=" + dropEventCount.get());
  }
}
