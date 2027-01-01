// 【模块职责】32 线程实弹回归套件，验证活跃副本残血禁踢/延迟踢出、队长闪断 0ms 抢权反踢拦截与 40 轮混沌压测不变量。
// 【上游入口与下游输出】零 JUnit 依赖独立 main 入口，驱动真实 PartyRuntimeService、PartyDungeonSync 与 L085_PartyActiveKickAndHandoverGuard。
// 【线程模型与不变量】32 线程 CyclicBarrier 并发验证 activeKickSuccesses=0、zeroMsHijacks=0、exceptions=0、ghostPartyRefs=0 与零死锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿放宽断言或修改存量生产测试；基线对照与守卫对照必须同时实弹通过。

package org.jfzr.redteam.race;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyDungeonSync.DropAssignment;
import org.jfzr.party.PartyDungeonSync.MonsterHpSnapshot;
import org.jfzr.party.PartyModels.ActionResult;
import org.jfzr.party.PartyModels.LootRule;
import org.jfzr.party.PartyModels.PartySnapshot;
import org.jfzr.party.PartyModels.Status;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.redteam.guards.L085_PartyActiveKickAndHandoverGuard;
import org.jfzr.redteam.guards.L085_PartyActiveKickAndHandoverGuard.HandoverDecision;
import org.jfzr.redteam.guards.L085_PartyActiveKickAndHandoverGuard.KickGateDecision;
import org.jfzr.redteam.guards.L085_PartyActiveKickAndHandoverGuard.KickPolicy;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

/** Standalone 32-thread live concurrency & regression suite for L085 party kick/handover guard. */
public final class L085_PartyActiveKickAndHandoverRaceTest {
  private static final int THREADS = 32;
  private static final int CHAOS_ROUNDS = 40;
  private static final int ALICE_ID = 1001;
  private static final int BOB_ID = 1002;
  private static final int BOSS_SERIAL = 90001;
  private static final long BOSS_MAX_HP = 100_000L;
  private static final long GRACE_MS = PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS;

  private record Fixture(
      SessionManager sessions,
      PartyRuntimeService parties,
      AtomicLong clockNs,
      AtomicLong clockMs,
      Session alice,
      Session bob,
      int partySerial) {}

  public static void main(String[] args) throws Exception {
    runCase1ActiveKickLootMonopolizationControl();
    runCase2ZeroMsLeaderHijackAndCounterKickControl();
    runCase3ChaosStress32Threads40Rounds();
    System.out.println("PASS: L085_PartyActiveKickAndHandoverRaceTest (Case 1/2/3 all passed)");
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("L085 ASSERTION FAILED: " + msg);
    }
  }

  private static Session makeSession(
      SessionManager sm, int charId, int actorSerial, String name, String stage) {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session s = new Session("l085-" + charId + "-" + actorSerial, ch, Stage.GAME);
    s.account(name);
    s.characterId(charId);
    s.playerSerial(actorSerial);
    s.villageEntry(true);
    s.currentStage(stage);
    s.combatSector("S1");
    s.identityFrameSent(true);
    s.villageASent(true);
    s.sceneIdentity(new RoleBusinessFrames.Scene(
        actorSerial, 1, 1, "town", 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, charId, false, true));
    sm.add(s);
    return s;
  }

  private static void dropSession(SessionManager sm, Session s) {
    s.revoke();
    s.channel().close().syncUninterruptibly();
    sm.remove(s);
  }

  private static Fixture makeActiveRunFixture() {
    SessionManager sm = new SessionManager();
    AtomicLong clockNs = new AtomicLong(1_000_000_000_000L);
    AtomicLong clockMs = new AtomicLong(1_000_000L);
    PartyRuntimeService parties = new PartyRuntimeService(
        sm,
        new RoomInviteLobbyService(),
        st -> true,
        (peer, pkt) -> {},
        null,
        Map.of(),
        null,
        null,
        null,
        GRACE_MS,
        clockNs::get,
        clockMs::get);
    Session alice = makeSession(sm, ALICE_ID, 2001, "Alice", "TownA");
    Session bob = makeSession(sm, BOB_ID, 2002, "Bob", "TownA");
    ActionResult created =
        parties.createParty(alice, "BossRaid", "TownA", 101, "TownA", 2, 4, "", false);
    check(created.status() == Status.OK, "createParty ok");
    check(parties.setLootRule(alice, LootRule.ROUND_ROBIN).status() == Status.OK, "setLootRule ok");
    check(parties.invite(alice, "Bob").status() == Status.OK, "invite Bob ok");
    check(parties.respondInvite(bob, 0).status() == Status.OK, "Bob accept ok");
    check(parties.setReady(alice, true).status() == Status.OK, "Alice ready");
    check(parties.setReady(bob, true).status() == Status.OK, "Bob ready");
    check(parties.startEnterWaiting(alice, 1).status() == Status.OK, "launch active run");
    int serial = created.party().partySerial();
    check(parties.dungeonSync().hasActiveRun(serial), "active run started");
    parties.dungeonSync().advanceWave(serial, 1, Map.of(BOSS_SERIAL, BOSS_MAX_HP));
    return new Fixture(sm, parties, clockNs, clockMs, alice, bob, serial);
  }

  private static void runCase1ActiveKickLootMonopolizationControl() throws Exception {
    // 1A: Baseline reproduction on production PartyRuntimeService.kick.
    Fixture base = makeActiveRunFixture();
    PartyDungeonSync baseSync = base.parties.dungeonSync();
    MonsterHpSnapshot baseDmg =
        baseSync.applyMonsterDamage(base.partySerial, BOSS_SERIAL, 99_000L, BOB_ID);
    check(baseDmg != null && baseDmg.hp() == 1_000L, "Case1 baseline: Bob dealt 99,000 dmg");

    ActionResult baseKick = base.parties.kick(base.alice, "Bob");
    check(baseKick.status() == Status.OK && "KICKED".equals(baseKick.message()),
        "Case1 baseline: production kick succeeds during active run");
    check(baseSync.applyMonsterDamage(base.partySerial, BOSS_SERIAL, 1_000L, BOB_ID) == null,
        "Case1 baseline: kicked Bob damage returns null");
    check(baseSync.assignDrop(base.partySerial, "b-bob", "CORE", 1, BOB_ID) == null,
        "Case1 baseline: kicked Bob drop assignment returns null");

    baseSync.applyMonsterDamage(base.partySerial, BOSS_SERIAL, 1_000L, ALICE_ID);
    int[] baseCounts = assignTenDrops(baseSync, base.partySerial, "base-drop-", ALICE_ID);
    check(baseCounts[0] == 10 && baseCounts[1] == 0,
        "Case1 baseline: Alice monopolizes 10/10 drops, Bob gets 0/10");

    // 1B: Guarded control under 32 concurrent kick threads + deferred kick verification.
    verifyCase1Guarded32ThreadsAndDefer();
    System.out.println(
        "Case 1 PASS [baseline=Alice:10/Bob:0, guardedActiveKicks=0/32, guardedDrops=Alice:5/Bob:5]");
  }

  private static void verifyCase1Guarded32ThreadsAndDefer() throws Exception {
    Fixture f = makeActiveRunFixture();
    PartyDungeonSync sync = f.parties.dungeonSync();
    L085_PartyActiveKickAndHandoverGuard guard = new L085_PartyActiveKickAndHandoverGuard();

    MonsterHpSnapshot dmg1 = sync.applyMonsterDamage(f.partySerial, BOSS_SERIAL, 99_000L, BOB_ID);
    check(dmg1 != null && dmg1.hp() == 1_000L, "Case1 guarded: Bob dealt 99,000 dmg");

    int allowedCount = fireConcurrentKickGate(guard, sync, f.partySerial, ALICE_ID, BOB_ID);
    check(allowedCount == 0, "Case1 guarded: 0/32 concurrent kicks allowed during active run");

    MonsterHpSnapshot kill = sync.applyMonsterDamage(f.partySerial, BOSS_SERIAL, 1_000L, BOB_ID);
    check(kill != null && kill.dead(), "Case1 guarded: Bob finishing blow succeeds");
    int[] counts = assignTenDrops(sync, f.partySerial, "guard-drop-", BOB_ID);
    check(counts[0] == 5 && counts[1] == 5, "Case1 guarded: 10 ROUND_ROBIN drops split 5/5");

    KickGateDecision deferred = guard.evaluateKickGate(
        sync, f.partySerial, ALICE_ID, BOB_ID, KickPolicy.DEFER_UNTIL_RUN_END);
    check(!deferred.allowed() && deferred.deferred(), "Case1 defer: kick queued during run");
    check(guard.peekDeferredKicks(f.partySerial).equals(List.of(BOB_ID)), "Case1 defer: Bob queued");

    f.parties.completePartyRun(f.partySerial);
    check(!sync.hasActiveRun(f.partySerial), "Case1 defer: run completed");
    List<Integer> flushed = new ArrayList<>();
    int executed = guard.flushDeferredKicks(f.partySerial, flushed::add);
    check(executed == 1 && flushed.equals(List.of(BOB_ID)), "Case1 defer: flushed Bob after end");
    check(guard.peekDeferredKicks(f.partySerial).isEmpty(), "Case1 defer: queue empty after flush");
  }

  private static int fireConcurrentKickGate(
      L085_PartyActiveKickAndHandoverGuard guard,
      PartyDungeonSync sync,
      int partySerial,
      int actorId,
      int targetId) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    AtomicInteger allowed = new AtomicInteger();
    AtomicInteger errors = new AtomicInteger();
    CountDownLatch done = new CountDownLatch(THREADS);
    for (int i = 0; i < THREADS; i++) {
      pool.submit(() -> {
        try {
          barrier.await(5, TimeUnit.SECONDS);
          KickGateDecision dec = guard.evaluateKickGate(
              sync, partySerial, actorId, targetId, KickPolicy.FORBID_DURING_ACTIVE_RUN);
          if (dec.allowed()) {
            allowed.incrementAndGet();
          } else if (!L085_PartyActiveKickAndHandoverGuard.REASON_KICK_FORBIDDEN.equals(
              dec.reason())) {
            errors.incrementAndGet();
          }
        } catch (Throwable t) {
          errors.incrementAndGet();
        } finally {
          done.countDown();
        }
      });
    }
    check(done.await(10, TimeUnit.SECONDS), "Case1 barrier threads finished without deadlock");
    pool.shutdownNow();
    check(errors.get() == 0, "Case1 concurrent kick gate had 0 errors");
    return allowed.get();
  }

  private static int[] assignTenDrops(
      PartyDungeonSync sync, int partySerial, String prefix, int killerId) {
    int aliceDrops = 0;
    int bobDrops = 0;
    for (int i = 0; i < 10; i++) {
      DropAssignment drop = sync.assignDrop(partySerial, prefix + i, "BOSS_CORE", 1, killerId);
      check(drop != null, "drop assignment must succeed for " + prefix + i);
      if (drop.ownerCharId() == ALICE_ID) {
        aliceDrops++;
      } else if (drop.ownerCharId() == BOB_ID) {
        bobDrops++;
      }
    }
    return new int[] {aliceDrops, bobDrops};
  }

  private static void runCase2ZeroMsLeaderHijackAndCounterKickControl() {
    // 2A: Baseline reproduction with DEFAULT_OFFLINE_LEADER_HANDOVER_MS = 0L.
    check(PartyRuntimeService.DEFAULT_OFFLINE_LEADER_HANDOVER_MS == 0L,
        "Case2 baseline: DEFAULT_OFFLINE_LEADER_HANDOVER_MS is 0L");
    Fixture base = makeActiveRunFixture();
    dropSession(base.sessions, base.alice);
    base.parties.onDisconnect(base.alice);
    check(base.parties.dungeonSync().disconnectedMembers(base.partySerial).containsKey(ALICE_ID),
        "Case2 baseline: Alice entered 120s disconnect grace");

    ActionResult hijackKick = base.parties.kick(base.bob, "Alice");
    check(hijackKick.status() == Status.OK && "KICKED".equals(hijackKick.message()),
        "Case2 baseline: Bob hijacked leader at 0ms and counter-kicked Alice");
    check(base.parties.getMyPartyInfo(ALICE_ID) == null,
        "Case2 baseline: Alice stripped from party at 0ms");

    // 2B: Guarded control across 0ms, 60_000ms, 119_999ms, reconnect, and >= 120_000ms.
    verifyCase2GuardedHandoverThresholds();
    System.out.println(
        "Case 2 PASS [baseline=0msHijackKICKED, guarded0to119999ms=BLOCKED, t120000ms=ALLOWED]");
  }

  private static void verifyCase2GuardedHandoverThresholds() {
    Fixture f = makeActiveRunFixture();
    long t0 = f.clockMs.get();
    dropSession(f.sessions, f.alice);
    f.parties.onDisconnect(f.alice);

    long[] blockedOffsets = {0L, 60_000L, 119_999L};
    for (long offset : blockedOffsets) {
      long nowMs = t0 + offset;
      HandoverDecision kickPath = L085_PartyActiveKickAndHandoverGuard.evaluateGraceLeaderHandover(
          t0, nowMs, 0L, GRACE_MS, true, true);
      HandoverDecision generalPath =
          L085_PartyActiveKickAndHandoverGuard.evaluateGraceLeaderHandover(
              t0, nowMs, 0L, GRACE_MS, true, false);
      check(!kickPath.handoverAllowed(), "Case2 guarded: kickPath blocked at +" + offset + "ms");
      check(!generalPath.handoverAllowed(),
          "Case2 guarded: generalPath blocked at +" + offset + "ms");
      check(generalPath.effectiveThresholdMs() == GRACE_MS,
          "Case2 guarded: active threshold must equal 120_000ms");
    }

    // Alice reconnects at t=60s and retains membership & leadership.
    f.clockMs.set(t0 + 60_000L);
    f.clockNs.addAndGet(60_000_000_000L);
    Session aliceReconnected = makeSession(f.sessions, ALICE_ID, 3001, "Alice", "Dungeon_Boss");
    var rejoin = f.parties.tryRejoinActiveRun(aliceReconnected);
    check(rejoin.rejoined() && rejoin.party() != null, "Case2 guarded: Alice rejoined in grace");
    check(rejoin.party().leaderCharId() == ALICE_ID, "Case2 guarded: Alice remains leader");

    // At t >= 120_000ms, non-kick path allows handover; active-run kick path stays blocked.
    HandoverDecision expiredGeneral =
        L085_PartyActiveKickAndHandoverGuard.evaluateGraceLeaderHandover(
            t0, t0 + GRACE_MS, 0L, GRACE_MS, true, false);
    HandoverDecision expiredKick =
        L085_PartyActiveKickAndHandoverGuard.evaluateGraceLeaderHandover(
            t0, t0 + GRACE_MS, 0L, GRACE_MS, true, true);
    check(expiredGeneral.handoverAllowed(), "Case2 guarded: handover allowed at >= 120_000ms");
    check(!expiredKick.handoverAllowed(), "Case2 guarded: active-run kick handover stays blocked");

    // Non-active run with configuredHandoverMs=0L uses safe positive fallback (30_000ms).
    long idleThreshold =
        L085_PartyActiveKickAndHandoverGuard.resolveEffectiveHandoverThresholdMs(0L, GRACE_MS, false);
    check(idleThreshold == 30_000L, "Case2 idle fallback threshold must be 30_000ms");
    check(!L085_PartyActiveKickAndHandoverGuard.evaluateGraceLeaderHandover(
        t0, t0 + 29_999L, 0L, GRACE_MS, false, false).handoverAllowed(),
        "Case2 idle: blocked at 29_999ms");
    check(L085_PartyActiveKickAndHandoverGuard.evaluateGraceLeaderHandover(
        t0, t0 + 30_000L, 0L, GRACE_MS, false, false).handoverAllowed(),
        "Case2 idle: allowed at 30_000ms");
  }

  private static void runCase3ChaosStress32Threads40Rounds() throws Exception {
    Fixture f = makeActiveRunFixture();
    PartyDungeonSync sync = f.parties.dungeonSync();
    L085_PartyActiveKickAndHandoverGuard guard = new L085_PartyActiveKickAndHandoverGuard();
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    AtomicInteger exceptions = new AtomicInteger();
    AtomicInteger activeKickSuccesses = new AtomicInteger();
    AtomicInteger zeroMsHijacks = new AtomicInteger();
    AtomicInteger ghostPartyRefs = new AtomicInteger();
    AtomicInteger actorSeq = new AtomicInteger(4000);
    AtomicReference<Session> aliceRef = new AtomicReference<>(f.alice);
    Object lifecycleLock = new Object();

    for (int round = 0; round < CHAOS_ROUNDS; round++) {
      final int r = round;
      sync.advanceWave(f.partySerial, r + 2, Map.of(BOSS_SERIAL + r, BOSS_MAX_HP));
      CyclicBarrier barrier = new CyclicBarrier(THREADS);
      CountDownLatch done = new CountDownLatch(THREADS);
      long tDisconnect = f.clockMs.get();
      for (int tid = 0; tid < THREADS; tid++) {
        final int lane = tid % 4;
        final int threadId = tid;
        pool.submit(() -> {
          try {
            barrier.await(5, TimeUnit.SECONDS);
            executeChaosLane(
                lane, r, threadId, tDisconnect, f, guard, lifecycleLock, aliceRef, actorSeq,
                activeKickSuccesses, zeroMsHijacks, ghostPartyRefs);
          } catch (Throwable t) {
            exceptions.incrementAndGet();
          } finally {
            done.countDown();
          }
        });
      }
      check(done.await(15, TimeUnit.SECONDS), "Case3 round " + r + " completed without deadlock");
      verifyNoGhostRefs(f, ghostPartyRefs);
    }

    pool.shutdown();
    check(pool.awaitTermination(10, TimeUnit.SECONDS), "Case3 pool terminated cleanly");
    f.parties.completePartyRun(f.partySerial);
    check(!sync.hasActiveRun(f.partySerial), "Case3 active run cleanly terminated");
    check(exceptions.get() == 0, "Case3 exceptions must be 0, got " + exceptions.get());
    check(activeKickSuccesses.get() == 0, "Case3 activeKickSuccesses must be 0");
    check(zeroMsHijacks.get() == 0, "Case3 zeroMsHijacks must be 0");
    check(ghostPartyRefs.get() == 0, "Case3 ghostPartyRefs must be 0");
    System.out.println(
        "Case 3 PASS [threads=32, rounds=40, exceptions=0, ghostPartyRefs=0,"
            + " activeKickSuccesses=0, zeroMsHijacks=0]");
  }

  private static void executeChaosLane(
      int lane,
      int round,
      int threadId,
      long tDisconnect,
      Fixture f,
      L085_PartyActiveKickAndHandoverGuard guard,
      Object lifecycleLock,
      AtomicReference<Session> aliceRef,
      AtomicInteger actorSeq,
      AtomicInteger activeKickSuccesses,
      AtomicInteger zeroMsHijacks,
      AtomicInteger ghostPartyRefs) {
    PartyDungeonSync sync = f.parties.dungeonSync();
    if (lane == 0) {
      KickGateDecision dec = guard.evaluateKickGate(
          sync, f.partySerial, ALICE_ID, BOB_ID, KickPolicy.FORBID_DURING_ACTIVE_RUN);
      if (dec.allowed()) {
        activeKickSuccesses.incrementAndGet();
      }
    } else if (lane == 1) {
      long probeMs = tDisconnect + ((long) (round * 2_500 + threadId * 100) % 119_999L);
      HandoverDecision dec = L085_PartyActiveKickAndHandoverGuard.evaluateGraceLeaderHandover(
          tDisconnect, probeMs, 0L, GRACE_MS, true, (threadId & 1) == 0);
      if (dec.handoverAllowed()) {
        zeroMsHijacks.incrementAndGet();
      }
    } else if (lane == 2) {
      synchronized (lifecycleLock) {
        Session currentAlice = aliceRef.get();
        if (currentAlice != null) {
          dropSession(f.sessions, currentAlice);
          f.parties.onDisconnect(currentAlice);
        }
        Session freshAlice = makeSession(
            f.sessions, ALICE_ID, actorSeq.incrementAndGet(), "Alice", "Dungeon_Chaos");
        aliceRef.set(freshAlice);
        f.parties.tryRejoinActiveRun(freshAlice);
      }
    } else {
      sync.applyMonsterDamage(f.partySerial, BOSS_SERIAL + round, 500L, BOB_ID);
      sync.assignDrop(f.partySerial, "chaos-" + round + "-" + threadId, "SHARD", 1, BOB_ID);
      verifyNoGhostRefs(f, ghostPartyRefs);
    }
  }

  private static void verifyNoGhostRefs(Fixture f, AtomicInteger ghostPartyRefs) {
    PartySnapshot bySerial = f.parties.getPartyInfo(f.partySerial);
    PartySnapshot byAlice = f.parties.getMyPartyInfo(ALICE_ID);
    PartySnapshot byBob = f.parties.getMyPartyInfo(BOB_ID);
    if (bySerial == null || byAlice == null || byBob == null) {
      ghostPartyRefs.incrementAndGet();
      return;
    }
    if (bySerial.members().size() != 2
        || byAlice.partySerial() != f.partySerial
        || byBob.partySerial() != f.partySerial
        || bySerial.leaderCharId() != ALICE_ID) {
      ghostPartyRefs.incrementAndGet();
    }
  }
}
