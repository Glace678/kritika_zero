// 【模块职责】32 线程实弹并发回归套件，验证活跃副本禁踢防黑掉落、队长闪断防 0ms 抢权反踢与 40 轮混沌压测不变量。
// 【上游入口与下游输出】独立 main 入口（零 JUnit 依赖）驱动 PartyRuntimeService、PartyDungeonSync 与 L085_PartyActiveKickAndHandoverGuard，全量断言通过后返回退出码 0。
// 【线程模型与不变量】32 线程经 CyclicBarrier 齐射门禁与混沌压测，断言 activeKickSuccesses=0、zeroMsHijacks=0、exceptions=0、ghostPartyRefs=0。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿弱化基线对照或并发断言；修改门禁契约后须重新编译并全量跑通本套件。

package org.jfzr.redteam.race;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyDungeonSync.DropAssignment;
import org.jfzr.party.PartyDungeonSync.MonsterHpSnapshot;
import org.jfzr.party.PartyModels.LootRule;
import org.jfzr.party.PartyModels.MemberSnapshot;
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

/** 32-thread live concurrency regression suite for L085_PartyActiveKickAndHandoverGuard. */
public final class L085_PartyActiveKickAndHandoverRaceTest {
  private static final int THREADS = 32;
  private static final int CHAOS_ROUNDS = 40;
  private static final int BOSS_SERIAL = 99001;
  private static final long BOSS_MAX_HP = 100_000L;
  private static final long GRACE_MS = PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS;

  private record PartyFixture(
      SessionManager sessions,
      PartyRuntimeService parties,
      AtomicLong clockNs,
      AtomicLong clockMs,
      Session alice,
      Session bob,
      int partySerial) {}

  public static void main(String[] args) throws Exception {
    runCase1ActiveKickLootProtection();
    runCase2ZeroMsLeaderHijackProtection();
    runCase3ThirtyTwoThreadChaosStress();
    System.out.println("PASS: L085_PartyActiveKickAndHandoverRaceTest (Case 1/2/3 all passed)");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L085 ASSERTION FAILED: " + message);
    }
  }

  private static Session makeSession(
      SessionManager sm, int charId, int playerSerial, String name, String stage) {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session s = new Session("s-" + charId + "-" + playerSerial, ch, Stage.GAME);
    s.account(name);
    s.characterId(charId);
    s.playerSerial(playerSerial);
    s.villageEntry(true);
    s.currentStage(stage);
    s.combatSector("S1");
    s.identityFrameSent(true);
    s.villageASent(true);
    s.sceneIdentity(
        new RoleBusinessFrames.Scene(
            playerSerial, 1, 1, "town", 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, charId, false, true));
    sm.add(s);
    return s;
  }

  private static void dropSession(SessionManager sm, Session s) {
    s.revoke();
    s.channel().close().syncUninterruptibly();
    sm.remove(s);
  }

  private static PartyFixture createActiveTwoMemberRun(int charIdBase, LootRule lootRule) {
    SessionManager sm = new SessionManager();
    AtomicLong clockNs = new AtomicLong(1_000_000_000_000L);
    AtomicLong clockMs = new AtomicLong(1_000_000L);
    PartyRuntimeService parties =
        new PartyRuntimeService(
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
    Session alice = makeSession(sm, charIdBase + 1, 5000 + charIdBase + 1, "Alice", "TownA");
    Session bob = makeSession(sm, charIdBase + 2, 5000 + charIdBase + 2, "Bob", "TownA");
    var created = parties.createParty(alice, "RaidBoss", "TownA", 101, "TownA", 2, 4, "", false);
    check(created.status() == Status.OK, "createParty must succeed");
    check(parties.setLootRule(alice, lootRule).status() == Status.OK, "setLootRule must succeed");
    check(parties.invite(alice, "Bob").status() == Status.OK, "invite Bob must succeed");
    check(parties.respondInvite(bob, 0).status() == Status.OK, "Bob accept must succeed");
    check(parties.setReady(alice, true).status() == Status.OK, "Alice ready");
    check(parties.setReady(bob, true).status() == Status.OK, "Bob ready");
    check(parties.startEnterWaiting(alice, 1).status() == Status.OK, "launch active run");
    int serial = created.party().partySerial();
    check(parties.dungeonSync().hasActiveRun(serial), "active run must be registered");
    return new PartyFixture(sm, parties, clockNs, clockMs, alice, bob, serial);
  }

  private static int[] distributeTenDrops(PartyFixture f, String prefix, int killerCharId) {
    int aliceDrops = 0;
    int bobDrops = 0;
    for (int i = 0; i < 10; i++) {
      DropAssignment drop =
          f.parties.dungeonSync().assignDrop(
              f.partySerial, prefix + "-" + i, "ITEM_BOSS_RELIC", 1, killerCharId);
      check(drop != null, "drop assignment must not be null for " + prefix + "-" + i);
      if (drop.ownerCharId() == f.alice.characterId()) {
        aliceDrops++;
      } else if (drop.ownerCharId() == f.bob.characterId()) {
        bobDrops++;
      }
    }
    return new int[] {aliceDrops, bobDrops};
  }

  /** Case 1: Baseline 99,000 dmg kick loot theft vs guarded 32-thread concurrent kick & defer. */
  private static void runCase1ActiveKickLootProtection() throws Exception {
    // 1A: Baseline reproduction on production PartyRuntimeService.kick
    PartyFixture baseline = createActiveTwoMemberRun(100, LootRule.ROUND_ROBIN);
    baseline.parties.dungeonSync().advanceWave(baseline.partySerial, 1, Map.of(BOSS_SERIAL, BOSS_MAX_HP));
    MonsterHpSnapshot bobDmg =
        baseline.parties.dungeonSync().applyMonsterDamage(
            baseline.partySerial, BOSS_SERIAL, 99_000L, baseline.bob.characterId());
    check(bobDmg != null && bobDmg.hp() == 1_000L, "Case 1A: Bob deals 99,000/100,000");

    var baselineKick = baseline.parties.kick(baseline.alice, "Bob");
    check(baselineKick.status() == Status.OK, "Case 1A: baseline unguarded kick succeeds");
    MonsterHpSnapshot bobAfterKick =
        baseline.parties.dungeonSync().applyMonsterDamage(
            baseline.partySerial, BOSS_SERIAL, 1_000L, baseline.bob.characterId());
    check(bobAfterKick == null, "Case 1A: kicked Bob damage returns null");
    MonsterHpSnapshot aliceFinish =
        baseline.parties.dungeonSync().applyMonsterDamage(
            baseline.partySerial, BOSS_SERIAL, 1_000L, baseline.alice.characterId());
    check(aliceFinish != null && aliceFinish.dead(), "Case 1A: Alice finishes boss");
    int[] baselineLoot = distributeTenDrops(baseline, "base-drop", baseline.alice.characterId());
    check(
        baselineLoot[0] == 10 && baselineLoot[1] == 0,
        "Case 1A: baseline Alice monopolizes 10/10 drops, got "
            + baselineLoot[0] + "/" + baselineLoot[1]);

    // 1B: Guarded 32-thread concurrent kick during active run
    PartyFixture guarded = createActiveTwoMemberRun(200, LootRule.ROUND_ROBIN);
    L085_PartyActiveKickAndHandoverGuard guard = new L085_PartyActiveKickAndHandoverGuard();
    guarded.parties.dungeonSync().advanceWave(guarded.partySerial, 1, Map.of(BOSS_SERIAL, BOSS_MAX_HP));
    MonsterHpSnapshot gBobDmg =
        guarded.parties.dungeonSync().applyMonsterDamage(
            guarded.partySerial, BOSS_SERIAL, 99_000L, guarded.bob.characterId());
    check(gBobDmg != null && gBobDmg.hp() == 1_000L, "Case 1B: Bob deals 99,000/100,000");

    int activeKickSuccesses = runConcurrentKickBurst(guarded, guard, KickPolicy.FORBID_DURING_ACTIVE_RUN);
    check(activeKickSuccesses == 0, "Case 1B: activeKickSuccesses must be 0/32");

    MonsterHpSnapshot gBobFinish =
        guarded.parties.dungeonSync().applyMonsterDamage(
            guarded.partySerial, BOSS_SERIAL, 1_000L, guarded.bob.characterId());
    check(gBobFinish != null && gBobFinish.dead(), "Case 1B: Bob retains damage eligibility");
    int[] guardedLoot = distributeTenDrops(guarded, "guard-drop", guarded.bob.characterId());
    check(
        guardedLoot[0] == 5 && guardedLoot[1] == 5,
        "Case 1B: guarded ROUND_ROBIN loot must split 5/5, got "
            + guardedLoot[0] + "/" + guardedLoot[1]);

    // 1C: DEFER_UNTIL_RUN_END policy queues during active run and flushes cleanly after completion
    verifyDeferredKickPolicy(guarded, guard);
    System.out.println(
        "Case 1 PASS [baselineLoot=10/0, activeKickSuccesses=0/32, guardedLoot=5/5, deferredFlush=1]");
  }

  private static int runConcurrentKickBurst(
      PartyFixture fixture, L085_PartyActiveKickAndHandoverGuard guard, KickPolicy policy)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    AtomicInteger allowedCount = new AtomicInteger();
    AtomicInteger forbiddenReasonCount = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>(THREADS);
    try {
      for (int t = 0; t < THREADS; t++) {
        futures.add(
            pool.submit(
                () -> {
                  try {
                    barrier.await(10, TimeUnit.SECONDS);
                    KickGateDecision decision =
                        guard.evaluateKickGate(
                            fixture.parties.dungeonSync(),
                            fixture.partySerial,
                            fixture.alice.characterId(),
                            fixture.bob.characterId(),
                            policy);
                    if (decision.allowed()) {
                      allowedCount.incrementAndGet();
                      fixture.parties.kick(fixture.alice, "Bob");
                    } else if (L085_PartyActiveKickAndHandoverGuard
                        .REASON_ACTIVE_DUNGEON_KICK_FORBIDDEN
                        .equals(decision.reason())) {
                      forbiddenReasonCount.incrementAndGet();
                    }
                  } catch (Exception ex) {
                    throw new RuntimeException(ex);
                  }
                }));
      }
      for (Future<?> f : futures) {
        f.get(15, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
    if (policy == KickPolicy.FORBID_DURING_ACTIVE_RUN) {
      check(
          forbiddenReasonCount.get() == THREADS,
          "all 32 threads must observe ACTIVE_DUNGEON_KICK_FORBIDDEN");
    }
    return allowedCount.get();
  }

  private static void verifyDeferredKickPolicy(
      PartyFixture fixture, L085_PartyActiveKickAndHandoverGuard guard) {
    KickGateDecision deferred =
        guard.evaluateKickGate(
            fixture.parties.dungeonSync(),
            fixture.partySerial,
            fixture.alice.characterId(),
            fixture.bob.characterId(),
            KickPolicy.DEFER_UNTIL_RUN_END);
    check(!deferred.allowed() && deferred.deferred(), "Case 1C: kick must be deferred");
    check(
        L085_PartyActiveKickAndHandoverGuard.REASON_ACTIVE_DUNGEON_KICK_DEFERRED.equals(
            deferred.reason()),
        "Case 1C: reason must be ACTIVE_DUNGEON_KICK_DEFERRED");
    int premature =
        guard.flushDeferredKicks(
            fixture.parties.dungeonSync(),
            fixture.partySerial,
            req -> fixture.parties.kick(fixture.alice, "Bob"));
    check(premature == 0, "Case 1C: deferred kick must not flush while run is active");

    fixture.parties.dungeonSync().completeRun(fixture.partySerial);
    AtomicInteger executed = new AtomicInteger();
    int flushed =
        guard.flushDeferredKicks(
            fixture.parties.dungeonSync(),
            fixture.partySerial,
            req -> {
              executed.incrementAndGet();
              check(
                  fixture.parties.kick(fixture.alice, "Bob").status() == Status.OK,
                  "Case 1C: deferred kick succeeds post-run");
            });
    check(flushed == 1 && executed.get() == 1, "Case 1C: deferred kick must flush once post-run");
    check(guard.peekDeferredKicks(fixture.partySerial).isEmpty(), "Case 1C: queue empty after flush");
  }

  /** Case 2: Baseline 0ms leader hijack & counter-kick vs guarded grace handover protection. */
  private static void runCase2ZeroMsLeaderHijackProtection() throws Exception {
    // 2A: Baseline reproduction with DEFAULT_OFFLINE_LEADER_HANDOVER_MS = 0L
    PartyFixture baseline = createActiveTwoMemberRun(300, LootRule.ROUND_ROBIN);
    check(
        baseline.parties.offlineLeaderHandoverMs() == 0L,
        "Case 2A: baseline default offlineLeaderHandoverMs is 0L");
    dropSession(baseline.sessions, baseline.alice);
    baseline.parties.onDisconnect(baseline.alice);
    check(
        baseline.parties.dungeonSync().disconnectedMembers(baseline.partySerial)
            .containsKey(baseline.alice.characterId()),
        "Case 2A: Alice enters 120s grace period");

    var hijackKick = baseline.parties.kick(baseline.bob, "Alice");
    check(hijackKick.status() == Status.OK, "Case 2A: baseline Bob 0ms hijacks & kicks Alice");
    check(
        baseline.parties.getMyPartyInfo(baseline.alice.characterId()) == null,
        "Case 2A: baseline Alice evicted at 0ms");

    // 2B: Guarded handover gate across 0ms..119,999ms, reconnect preservation, and >=120,000ms
    PartyFixture guarded = createActiveTwoMemberRun(400, LootRule.ROUND_ROBIN);
    long disconnectedAtMs = guarded.clockMs.get();
    dropSession(guarded.sessions, guarded.alice);
    guarded.parties.onDisconnect(guarded.alice);

    check(
        L085_PartyActiveKickAndHandoverGuard.resolveEffectiveHandoverThresholdMs(
                0L, GRACE_MS, true)
            == GRACE_MS,
        "Case 2B: active run threshold must be 120,000ms even when configured=0L");
    check(
        L085_PartyActiveKickAndHandoverGuard.resolveEffectiveHandoverThresholdMs(
                0L, GRACE_MS, false)
            == L085_PartyActiveKickAndHandoverGuard.DEFAULT_IDLE_HANDOVER_CAP_MS,
        "Case 2B: non-active run must fallback to positive 30,000ms threshold");

    long[] protectedOffsets = {0L, 1L, 60_000L, 119_999L};
    for (long offset : protectedOffsets) {
      HandoverDecision kickPath =
          L085_PartyActiveKickAndHandoverGuard.evaluateGraceLeaderHandover(
              disconnectedAtMs, disconnectedAtMs + offset, 0L, GRACE_MS, true, true);
      check(!kickPath.handoverAllowed(), "Case 2B: kick-path handover blocked at offset=" + offset);
      check(
          L085_PartyActiveKickAndHandoverGuard.REASON_ACTIVE_RUN_KICK_HANDOVER_BLOCKED.equals(
              kickPath.reason()),
          "Case 2B: kick-path reason mismatch at offset=" + offset);

      HandoverDecision nonKickPath =
          L085_PartyActiveKickAndHandoverGuard.evaluateGraceLeaderHandover(
              disconnectedAtMs, disconnectedAtMs + offset, 0L, GRACE_MS, true, false);
      check(!nonKickPath.handoverAllowed(), "Case 2B: grace handover blocked at offset=" + offset);
      check(
          L085_PartyActiveKickAndHandoverGuard.REASON_GRACE_WINDOW_PROTECTED.equals(
              nonKickPath.reason()),
          "Case 2B: grace reason mismatch at offset=" + offset);
    }

    int zeroMsHijacks = runConcurrentHandoverProbe(disconnectedAtMs);
    check(zeroMsHijacks == 0, "Case 2B: 32-thread concurrent hijack probe must observe 0 hijacks");

    // Alice reconnects at t=60,000ms and retains party membership & leader role
    guarded.clockMs.addAndGet(60_000L);
    guarded.clockNs.addAndGet(60_000L * 1_000_000L);
    Session aliceReconnected =
        makeSession(guarded.sessions, guarded.alice.characterId(), 9401, "Alice", "Dungeon_Boss");
    var rejoin = guarded.parties.tryRejoinActiveRun(aliceReconnected);
    check(rejoin.rejoined() && rejoin.party() != null, "Case 2B: Alice rejoins within grace");
    check(
        rejoin.party().leaderCharId() == guarded.alice.characterId(),
        "Case 2B: Alice retains leader role after reconnect");

    // At t >= 120,000ms (non-kick path), handover is allowed; kick-path in active run stays blocked
    HandoverDecision expiredAllowed =
        L085_PartyActiveKickAndHandoverGuard.evaluateGraceLeaderHandover(
            disconnectedAtMs, disconnectedAtMs + GRACE_MS, 0L, GRACE_MS, true, false);
    check(expiredAllowed.handoverAllowed(), "Case 2B: handover allowed at t=120,000ms");
    HandoverDecision idleBefore =
        L085_PartyActiveKickAndHandoverGuard.evaluateGraceLeaderHandover(
            disconnectedAtMs, disconnectedAtMs + 29_999L, 0L, GRACE_MS, false, false);
    HandoverDecision idleAt =
        L085_PartyActiveKickAndHandoverGuard.evaluateGraceLeaderHandover(
            disconnectedAtMs, disconnectedAtMs + 30_000L, 0L, GRACE_MS, false, false);
    check(!idleBefore.handoverAllowed() && idleAt.handoverAllowed(), "Case 2B: idle positive gate");

    System.out.println(
        "Case 2 PASS [baselineZeroMsHijack=OK, zeroMsHijacks=0/32, reconnectLeaderPreserved=true, expiredHandover=true]");
  }

  private static int runConcurrentHandoverProbe(long disconnectedAtMs) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    AtomicInteger hijacks = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>(THREADS);
    try {
      for (int t = 0; t < THREADS; t++) {
        final int idx = t;
        futures.add(
            pool.submit(
                () -> {
                  try {
                    barrier.await(10, TimeUnit.SECONDS);
                    long offset = (idx * 3_700L) % GRACE_MS;
                    boolean inKick = (idx & 1) == 0;
                    HandoverDecision decision =
                        L085_PartyActiveKickAndHandoverGuard.evaluateGraceLeaderHandover(
                            disconnectedAtMs,
                            disconnectedAtMs + offset,
                            0L,
                            GRACE_MS,
                            true,
                            inKick);
                    if (decision.handoverAllowed()) {
                      hijacks.incrementAndGet();
                    }
                  } catch (Exception ex) {
                    throw new RuntimeException(ex);
                  }
                }));
      }
      for (Future<?> f : futures) {
        f.get(15, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
    return hijacks.get();
  }

  /** Case 3: 32-thread x 40-round mixed chaos stress test. */
  private static void runCase3ThirtyTwoThreadChaosStress() throws Exception {
    PartyFixture chaos = createActiveTwoMemberRun(600, LootRule.ROUND_ROBIN);
    L085_PartyActiveKickAndHandoverGuard guard = new L085_PartyActiveKickAndHandoverGuard();
    chaos.parties.dungeonSync().advanceWave(chaos.partySerial, 1, Map.of(BOSS_SERIAL, 10_000_000L));

    AtomicInteger exceptions = new AtomicInteger();
    AtomicInteger activeKickSuccesses = new AtomicInteger();
    AtomicInteger zeroMsHijacks = new AtomicInteger();
    AtomicInteger ghostPartyRefs = new AtomicInteger();
    AtomicReference<Session> currentAlice = new AtomicReference<>(chaos.alice);

    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    try {
      for (int round = 0; round < CHAOS_ROUNDS; round++) {
        final int r = round;
        CyclicBarrier barrier = new CyclicBarrier(THREADS);
        List<Future<?>> futures = new ArrayList<>(THREADS);
        long baseMs = chaos.clockMs.get();
        for (int t = 0; t < THREADS; t++) {
          final int tid = t;
          futures.add(
              pool.submit(
                  () -> {
                    try {
                      barrier.await(10, TimeUnit.SECONDS);
                      if (tid == 0) {
                        runLeaderFlashReconnect(chaos, currentAlice, r, baseMs, zeroMsHijacks);
                      } else {
                        runChaosOp(
                            chaos,
                            guard,
                            r,
                            tid,
                            baseMs,
                            activeKickSuccesses,
                            zeroMsHijacks,
                            ghostPartyRefs);
                      }
                    } catch (Throwable ex) {
                      exceptions.incrementAndGet();
                    }
                  }));
        }
        for (Future<?> f : futures) {
          f.get(15, TimeUnit.SECONDS);
        }
      }
    } finally {
      pool.shutdownNow();
    }

    PartySnapshot finalSnap = chaos.parties.getPartyInfo(chaos.partySerial);
    check(finalSnap != null && finalSnap.members().size() == 2, "Case 3: both members remain");
    check(
        finalSnap.leaderCharId() == chaos.alice.characterId(),
        "Case 3: Alice remains leader after 40 disconnect/reconnect rounds");
    for (MemberSnapshot m : finalSnap.members()) {
      PartySnapshot byMember = chaos.parties.getMyPartyInfo(m.characterId());
      if (byMember == null || byMember.partySerial() != chaos.partySerial) {
        ghostPartyRefs.incrementAndGet();
      }
    }
    chaos.parties.dungeonSync().completeRun(chaos.partySerial);
    guard.clearDeferredKicks(chaos.partySerial);

    check(exceptions.get() == 0, "Case 3: exceptions must be 0, got " + exceptions.get());
    check(
        ghostPartyRefs.get() == 0,
        "Case 3: ghostPartyRefs must be 0, got " + ghostPartyRefs.get());
    check(
        activeKickSuccesses.get() == 0,
        "Case 3: activeKickSuccesses must be 0, got " + activeKickSuccesses.get());
    check(
        zeroMsHijacks.get() == 0,
        "Case 3: zeroMsHijacks must be 0, got " + zeroMsHijacks.get());
    System.out.println(
        "Case 3 PASS [threads=32, rounds=40, exceptions=0, ghostPartyRefs=0, activeKickSuccesses=0, zeroMsHijacks=0]");
  }

  private static void runLeaderFlashReconnect(
      PartyFixture chaos,
      AtomicReference<Session> currentAlice,
      int round,
      long baseMs,
      AtomicInteger zeroMsHijacks) {
    Session prev = currentAlice.get();
    dropSession(chaos.sessions, prev);
    chaos.parties.onDisconnect(prev);
    HandoverDecision hd =
        L085_PartyActiveKickAndHandoverGuard.evaluateGraceLeaderHandover(
            baseMs, baseMs, 0L, GRACE_MS, true, true);
    if (hd.handoverAllowed()) {
      zeroMsHijacks.incrementAndGet();
    }
    Session reconnected =
        makeSession(
            chaos.sessions,
            chaos.alice.characterId(),
            7000 + round,
            "Alice",
            "Dungeon_Chaos");
    currentAlice.set(reconnected);
    var rejoin = chaos.parties.tryRejoinActiveRun(reconnected);
    boolean activeAfterReconnect =
        rejoin.rejoined()
            || !chaos.parties.dungeonSync()
                .disconnectedMembers(chaos.partySerial)
                .containsKey(chaos.alice.characterId());
    check(activeAfterReconnect, "Case 3: Alice must rejoin or self-heal in round=" + round);
  }

  private static void runChaosOp(
      PartyFixture chaos,
      L085_PartyActiveKickAndHandoverGuard guard,
      int round,
      int tid,
      long baseMs,
      AtomicInteger activeKickSuccesses,
      AtomicInteger zeroMsHijacks,
      AtomicInteger ghostPartyRefs) {
    int op = (round + tid) % 4;
    if (op == 0) {
      KickPolicy policy =
          (tid & 1) == 0 ? KickPolicy.FORBID_DURING_ACTIVE_RUN : KickPolicy.DEFER_UNTIL_RUN_END;
      KickGateDecision decision =
          guard.evaluateKickGate(
              chaos.parties.dungeonSync(),
              chaos.partySerial,
              chaos.alice.characterId(),
              chaos.bob.characterId(),
              policy);
      if (decision.allowed()) {
        activeKickSuccesses.incrementAndGet();
      }
    } else if (op == 1) {
      long offset = ((long) round * 2_500L + tid * 31L) % GRACE_MS;
      HandoverDecision hd =
          L085_PartyActiveKickAndHandoverGuard.evaluateGraceLeaderHandover(
              baseMs, baseMs + offset, 0L, GRACE_MS, true, (tid & 1) == 0);
      if (hd.handoverAllowed()) {
        zeroMsHijacks.incrementAndGet();
      }
    } else if (op == 2) {
      int attacker = (tid & 1) == 0 ? chaos.alice.characterId() : chaos.bob.characterId();
      chaos.parties.dungeonSync().applyMonsterDamage(chaos.partySerial, BOSS_SERIAL, 50L, attacker);
      chaos.parties.dungeonSync().assignDrop(
          chaos.partySerial, "chaos-" + round + "-" + tid, "ITEM_CHAOS", 1, attacker);
    } else {
      PartySnapshot snap = chaos.parties.getPartyInfo(chaos.partySerial);
      PartySnapshot aliceParty = chaos.parties.getMyPartyInfo(chaos.alice.characterId());
      PartySnapshot bobParty = chaos.parties.getMyPartyInfo(chaos.bob.characterId());
      if (snap == null
          || aliceParty == null
          || bobParty == null
          || aliceParty.partySerial() != chaos.partySerial
          || bobParty.partySerial() != chaos.partySerial) {
        ghostPartyRefs.incrementAndGet();
      }
    }
  }
}
