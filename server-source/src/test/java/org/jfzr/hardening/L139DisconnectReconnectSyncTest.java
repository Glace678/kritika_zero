// 【模块职责】验证活跃副本全员掉线中止回调、重连回城清理 inDungeonCharIds、重连收敛清掉线表与 actorSerial 同步。
// 【上游入口与下游输出】独立 main 入口驱动 PartyRuntimeService 与 PartyDungeonSync；断言 P07-P10 与千次并发压测不变量。
// 【线程模型与不变量】注入可控时钟推进宽限 TTL；在监听器回调内跨线程读状态校验未持有 PartyState 锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改活跃副本断线/重连原语后须回归本用例与 PartyReconcileAndLockRegression。

package org.jfzr.hardening;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyModels;
import org.jfzr.party.PartyModels.MemberSnapshot;
import org.jfzr.party.PartyModels.PartySnapshot;
import org.jfzr.party.PartyModels.Status;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L139DisconnectReconnectSyncTest {
  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAILED: " + msg);
    }
  }

  private static Session makeSession(
      SessionManager sm, int charId, int playerSerial, String name, String stage) {
    var ch = new EmbeddedChannel();
    var s = new Session("s-" + charId + "-" + playerSerial, ch, Stage.GAME);
    s.account(name);
    s.characterId(charId);
    s.playerSerial(playerSerial);
    s.villageEntry(true);
    s.currentStage(stage);
    s.combatSector("S1");
    s.identityFrameSent(true);
    s.villageASent(true);
    s.sceneIdentity(new RoleBusinessFrames.Scene(
        playerSerial, 1, 1, "town", 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, charId, false, true));
    sm.add(s);
    return s;
  }

  private static void closeSession(SessionManager sm, Session s) {
    s.revoke();
    if (s.channel().isOpen()) {
      s.channel().close().syncUninterruptibly();
    }
    sm.remove(s);
  }

  private record Harness(
      SessionManager sessions,
      PartyRuntimeService parties,
      AtomicLong clockNs,
      AtomicLong clockMs,
      Session alice,
      Session bob,
      int serial,
      String runId) {}

  private static Harness createActiveRunHarness() {
    SessionManager sm = new SessionManager();
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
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
        PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS,
        clockNs::get,
        clockMs::get);
    Session alice = makeSession(sm, 1, 101, "Alice", "TownA");
    Session bob = makeSession(sm, 2, 102, "Bob", "TownA");
    var created = parties.createParty(alice, "L139", "TownA", 101, "DungeonA", 1, 4, "", false);
    check(created.status() == Status.OK, "createParty ok");
    check(parties.invite(alice, "Bob").status() == Status.OK, "invite Bob ok");
    check(parties.respondInvite(bob, 0).status() == Status.OK, "Bob accept ok");
    check(parties.setReady(alice, true).status() == Status.OK, "Alice ready");
    check(parties.setReady(bob, true).status() == Status.OK, "Bob ready");
    check(parties.startEnterWaiting(alice, 0).status() == Status.OK, "startEnterWaiting ok");
    int serial = created.party().partySerial();
    PartyDungeonSync.RunSnapshot snap = parties.dungeonSync().snapshot(serial);
    check(snap != null && parties.dungeonSync().hasActiveRun(serial), "active run started");
    alice.dungeonRunId(snap.runId());
    alice.villageEntry(false);
    alice.currentStage(snap.stageId());
    bob.dungeonRunId(snap.runId());
    bob.villageEntry(false);
    bob.currentStage(snap.stageId());
    return new Harness(sm, parties, clockNs, clockMs, alice, bob, serial, snap.runId());
  }

  private static void verifyLockFreeRead(PartyRuntimeService parties, int serial) {
    try {
      CompletableFuture.supplyAsync(() -> parties.getPartyInfo(serial))
          .get(2, TimeUnit.SECONDS);
    } catch (Exception e) {
      throw new AssertionError("PartyState lock held during DungeonEventListener callback", e);
    }
  }

  /** P07: All members disconnect during active run -> onRunAborted fires once outside lock. */
  private static void testP07AllMembersDisconnectedFiresAbortCallback() {
    Harness h = createActiveRunHarness();
    List<String> abortedReasons = new CopyOnWriteArrayList<>();
    AtomicBoolean lockFreeVerified = new AtomicBoolean(false);
    h.parties.setDungeonEventListener(new PartyDungeonSync.DungeonEventListener() {
      @Override
      public void onRunAborted(PartyDungeonSync.RunSnapshot run, String reason) {
        verifyLockFreeRead(h.parties, h.serial);
        lockFreeVerified.set(true);
        abortedReasons.add(reason);
      }
    });

    closeSession(h.sessions, h.alice);
    h.parties.onDisconnect(h.alice);
    check(abortedReasons.isEmpty(), "single disconnect must not abort run");
    check(h.parties.dungeonSync().hasActiveRun(h.serial), "run still active during grace");

    closeSession(h.sessions, h.bob);
    h.parties.onDisconnect(h.bob);
    check(abortedReasons.size() == 1, "onRunAborted fired exactly once");
    check("ALL_MEMBERS_DISCONNECTED".equals(abortedReasons.get(0)),
        "abort reason must be ALL_MEMBERS_DISCONNECTED");
    check(lockFreeVerified.get(), "onRunAborted executed outside synchronized(state)");
    check(!h.parties.dungeonSync().hasActiveRun(h.serial), "active run cleared after all disconnect");
    check(h.parties.getPartyInfo(h.serial) == null, "party dismantled after all disconnect");
  }

  /** P08: Reconnect to town cleans inDungeonCharIds & disconnectedMembers so run completes cleanly. */
  private static void testP08RemoveMemberFromActiveRunCleansInDungeonAndCompletes() {
    Harness h = createActiveRunHarness();
    List<String> completedRuns = new CopyOnWriteArrayList<>();
    h.parties.setDungeonEventListener(new PartyDungeonSync.DungeonEventListener() {
      @Override
      public void onRunCompleted(PartyDungeonSync.RunSnapshot run) {
        verifyLockFreeRead(h.parties, h.serial);
        completedRuns.add(run.runId());
      }
    });

    // Bob reconnects in town before old session disconnects -> refreshReconnectedMemberLocked -> removeMemberFromActiveRun.
    Session bobTown = makeSession(h.sessions, 2, 202, "Bob", "TownA");
    bobTown.dungeonRunId(null);
    bobTown.villageEntry(true);
    closeSession(h.sessions, h.bob);
    h.parties.onDisconnect(h.bob);

    check(h.parties.dungeonSync().hasActiveRun(h.serial),
        "run remains active while Alice is still in dungeon");
    check(h.parties.dungeonSync().disconnectedMembers(h.serial).isEmpty(),
        "Bob cleared from run disconnectedMembers");
    check(completedRuns.isEmpty(), "run not completed yet while Alice in dungeon");

    // Alice returns to town -> inDungeonCharIds becomes empty -> hasActiveRun immediately false + onRunCompleted.
    h.alice.dungeonRunId(null);
    h.alice.villageEntry(true);
    h.alice.currentStage("TownA");
    h.parties.notifyMemberStageChanged(h.alice, "TownA", true);

    check(!h.parties.dungeonSync().hasActiveRun(h.serial),
        "hasActiveRun immediately false once remaining member returns to town");
    check(completedRuns.size() == 1 && h.runId.equals(completedRuns.get(0)),
        "onRunCompleted fired once after remaining member returns to town");

    // Sub-case: last member in dungeon reconnects to town -> removeMemberFromActiveRun terminates run immediately.
    Harness h2 = createActiveRunHarness();
    List<String> completedRuns2 = new CopyOnWriteArrayList<>();
    h2.parties.setDungeonEventListener(new PartyDungeonSync.DungeonEventListener() {
      @Override
      public void onRunCompleted(PartyDungeonSync.RunSnapshot run) {
        verifyLockFreeRead(h2.parties, h2.serial);
        completedRuns2.add(run.runId());
      }
    });
    h2.bob.dungeonRunId(null);
    h2.bob.villageEntry(true);
    h2.bob.currentStage("TownA");
    h2.parties.notifyMemberStageChanged(h2.bob, "TownA", true);
    check(h2.parties.dungeonSync().hasActiveRun(h2.serial), "still active while Alice in dungeon");

    Session aliceTown = makeSession(h2.sessions, 1, 201, "Alice", "TownA");
    aliceTown.dungeonRunId(null);
    aliceTown.villageEntry(true);
    closeSession(h2.sessions, h2.alice);
    h2.parties.onDisconnect(h2.alice);

    check(!h2.parties.dungeonSync().hasActiveRun(h2.serial),
        "run terminated immediately when last in-dungeon member reconnects in town");
    check(completedRuns2.size() == 1 && h2.runId.equals(completedRuns2.get(0)),
        "onRunCompleted fired outside lock when removeMemberFromActiveRun empties inDungeonCharIds");
  }

  /** P09: refreshReconnectedMemberLocked clears disconnectedMembers so online player is not kicked after grace TTL. */
  private static void testP09RefreshReconnectedClearsDisconnectedMembers() {
    Harness h = createActiveRunHarness();

    // Bob disconnects -> enters disconnectedMembers grace table.
    closeSession(h.sessions, h.bob);
    h.parties.onDisconnect(h.bob);
    check(h.parties.dungeonSync().disconnectedMembers(h.serial).containsKey(2),
        "Bob recorded in disconnectedMembers on initial disconnect");

    // Bob reconnects with new session in dungeon, and stale disconnect triggers refreshReconnectedMemberLocked.
    Session bobReconnected = makeSession(h.sessions, 2, 302, "Bob", "DungeonA");
    bobReconnected.dungeonRunId(h.runId);
    bobReconnected.villageEntry(false);
    h.parties.onDisconnect(h.bob);

    check(h.parties.dungeonSync().disconnectedMembers(h.serial).isEmpty(),
        "refreshReconnectedMemberLocked cleared run disconnectedMembers");

    // Advance clock past grace TTL -> Bob must NOT be kicked and actorSerial must match 302.
    h.clockMs.addAndGet(PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS + 10_000L);
    h.clockNs.addAndGet((PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS + 10_000L) * 1_000_000L);
    PartySnapshot afterGrace = h.parties.getPartyInfo(h.serial);
    check(afterGrace != null && afterGrace.members().size() == 2,
        "reconnected Bob remains in party after grace TTL expires");
    MemberSnapshot bobSnap = findMember(afterGrace, 2);
    check(bobSnap != null && bobSnap.actorSerial() == 302,
        "Bob actorSerial updated to new session value 302");
  }

  /** P10: tryRejoinActiveRun syncs actorSerial from new session and clears disconnectedMembers. */
  private static void testP10TryRejoinSyncsActorSerial() {
    Harness h = createActiveRunHarness();

    closeSession(h.sessions, h.bob);
    h.parties.onDisconnect(h.bob);
    check(h.parties.dungeonSync().disconnectedMembers(h.serial).containsKey(2),
        "Bob in disconnectedMembers before rejoin");

    h.clockMs.addAndGet(30_000L);
    h.clockNs.addAndGet(30_000_000_000L);
    Session bobNew = makeSession(h.sessions, 2, 402, "Bob", "DungeonA");
    bobNew.dungeonRunId(h.runId);
    bobNew.villageEntry(false);

    var rejoin = h.parties.tryRejoinActiveRun(bobNew);
    check(rejoin.rejoined() && rejoin.party() != null, "Bob rejoined active run");
    MemberSnapshot bobAfterRejoin = findMember(rejoin.party(), 2);
    check(bobAfterRejoin != null && bobAfterRejoin.actorSerial() == 402,
        "tryRejoinActiveRun synced actorSerial to 402");
    check(h.parties.dungeonSync().disconnectedMembers(h.serial).isEmpty(),
        "tryRejoinActiveRun cleared disconnectedMembers");

    // Advance past original grace TTL -> Bob remains in party with actorSerial 402.
    h.clockMs.addAndGet(PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS + 10_000L);
    h.clockNs.addAndGet((PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS + 10_000L) * 1_000_000L);
    PartySnapshot afterGrace = h.parties.getPartyInfo(h.serial);
    MemberSnapshot bobLater = findMember(afterGrace, 2);
    check(bobLater != null && bobLater.actorSerial() == 402,
        "rejoined Bob stays in party past grace TTL with actorSerial 402");
  }

  /** 1000 concurrent join/leave/disconnect/reconnect operations -> 0 ghosts, 0 dual-party overlaps. */
  private static void testConcurrent1000OpsZeroGhostsZeroOverlaps() throws Exception {
    SessionManager sm = new SessionManager();
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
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
        5_000L,
        clockNs::get,
        clockMs::get);

    int playerCount = 12;
    Session[] activeSessions = new Session[playerCount];
    AtomicInteger serialGen = new AtomicInteger(1000);
    for (int i = 0; i < playerCount; i++) {
      activeSessions[i] = makeSession(sm, i + 1, serialGen.incrementAndGet(), "P" + (i + 1), "TownA");
    }

    int threads = 8;
    int totalOps = 1000;
    int opsPerThread = totalOps / threads;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch start = new CountDownLatch(1);
    List<Throwable> errors = new CopyOnWriteArrayList<>();

    for (int t = 0; t < threads; t++) {
      pool.submit(() -> {
        try {
          start.await();
          ThreadLocalRandom rng = ThreadLocalRandom.current();
          for (int k = 0; k < opsPerThread; k++) {
            int idx = rng.nextInt(playerCount);
            int peerIdx = rng.nextInt(playerCount);
            Session s = activeSessions[idx];
            Session peer = activeSessions[peerIdx];
            int action = rng.nextInt(8);
            switch (action) {
              case 0 -> parties.createParty(s, "Stress" + idx, "TownA", 1, "DungeonA", 1, 4, "", true);
              case 1 -> parties.requestJoinParty(s, peer.account(), "");
              case 2 -> {
                parties.setReady(s, true);
                parties.startEnterWaiting(s, 0);
              }
              case 3 -> parties.leave(s);
              case 4 -> {
                int charId = idx + 1;
                Session replacement = makeSession(
                    sm, charId, serialGen.incrementAndGet(), "P" + charId, "TownA");
                Session old = activeSessions[idx];
                activeSessions[idx] = replacement;
                closeSession(sm, old);
                parties.onDisconnect(old);
              }
              case 5 -> parties.tryRejoinActiveRun(s);
              case 6 -> {
                clockMs.addAndGet(100L);
                clockNs.addAndGet(100_000_000L);
                parties.getMyPartyInfo(idx + 1);
              }
              default -> parties.disbandParty(s);
            }
          }
        } catch (Throwable ex) {
          errors.add(ex);
        }
      });
    }
    start.countDown();
    pool.shutdown();
    check(pool.awaitTermination(30, TimeUnit.SECONDS), "stress pool terminated cleanly");
    check(errors.isEmpty(), "no uncaught exceptions during 1000 concurrent ops: " + errors);

    // Advance past grace TTL and verify 0 ghost members and 0 dual-party overlaps.
    clockMs.addAndGet(60_000L);
    clockNs.addAndGet(60_000_000_000L);
    Set<Integer> seenChars = new HashSet<>();
    Set<Integer> checkedParties = new HashSet<>();
    int ghostCount = 0;
    int overlapCount = 0;

    for (int charId = 1; charId <= playerCount; charId++) {
      PartySnapshot snap = parties.getMyPartyInfo(charId);
      if (snap == null) {
        continue;
      }
      if (!checkedParties.add(snap.partySerial())) {
        continue;
      }
      for (MemberSnapshot m : snap.members()) {
        if (!seenChars.add(m.characterId())) {
          overlapCount++;
        }
        PartySnapshot reverse = parties.getMyPartyInfo(m.characterId());
        if (reverse == null || reverse.partySerial() != snap.partySerial()) {
          ghostCount++;
        }
      }
    }
    check(ghostCount == 0, "ghost member count must be 0, got " + ghostCount);
    check(overlapCount == 0, "dual-party overlap count must be 0, got " + overlapCount);
  }

  private static MemberSnapshot findMember(PartySnapshot snap, int charId) {
    if (snap == null) {
      return null;
    }
    for (MemberSnapshot m : snap.members()) {
      if (m.characterId() == charId) {
        return m;
      }
    }
    return null;
  }

  /** P16: tickMaintenance between relogin and tryRejoinActiveRun preserves grace reconnect slot. */
  private static void testP16TickMaintenancePreservesGraceReconnectSlot() {
    Harness h = createActiveRunHarness();

    closeSession(h.sessions, h.bob);
    h.parties.onDisconnect(h.bob);
    check(h.parties.dungeonSync().disconnectedMembers(h.serial).containsKey(2),
        "Bob recorded in disconnectedMembers before relogin");

    h.clockMs.addAndGet(5_000L);
    h.clockNs.addAndGet(5_000_000_000L);
    Session bobNew = makeSession(h.sessions, 2, 502, "Bob", "DungeonA");
    bobNew.dungeonRunId(h.runId);
    bobNew.villageEntry(false);

    h.parties.tickMaintenance();

    var rejoin = h.parties.tryRejoinActiveRun(bobNew);
    check(rejoin.rejoined() && rejoin.party() != null,
        "tryRejoinActiveRun must succeed after intervening tickMaintenance within grace period");
    MemberSnapshot bobAfterRejoin = findMember(rejoin.party(), 2);
    check(bobAfterRejoin != null && bobAfterRejoin.actorSerial() == 502,
        "Bob actorSerial must refresh to new session value 502");
    check(h.parties.dungeonSync().disconnectedMembers(h.serial).isEmpty(),
        "disconnectedMembers cleared after successful rejoin");
  }

  /** P17: After run completion, hasWorkForObserver detects remaining disconnected ghost and tickMaintenance purges it. */
  private static void testP17ObserverSchedulesAndPurgesPostRunDisconnectedGhost() {
    Harness h = createActiveRunHarness();

    closeSession(h.sessions, h.bob);
    h.parties.onDisconnect(h.bob);
    check(h.parties.dungeonSync().disconnectedMembers(h.serial).containsKey(2),
        "Bob recorded in disconnectedMembers during active run");

    h.parties.completePartyRun(h.serial);
    check(!h.parties.dungeonSync().hasActiveRun(h.serial),
        "active run cleared after completePartyRun");
    check(h.parties.hasWorkForObserver(),
        "hasWorkForObserver must return true when post-run disconnected ghost remains");

    h.parties.tickMaintenance();
    check(Set.of(1).equals(h.parties.memberIdsOf(1)),
        "tickMaintenance must purge disconnected Bob leaving only Alice [1]");
    check(!h.parties.hasWorkForObserver(),
        "hasWorkForObserver returns false once post-run disconnected ghost is cleared");
  }

  public static void main(String[] args) throws Exception {
    testP07AllMembersDisconnectedFiresAbortCallback();
    testP08RemoveMemberFromActiveRunCleansInDungeonAndCompletes();
    testP09RefreshReconnectedClearsDisconnectedMembers();
    testP10TryRejoinSyncsActorSerial();
    testP16TickMaintenancePreservesGraceReconnectSlot();
    testP17ObserverSchedulesAndPurgesPostRunDisconnectedGhost();
    testConcurrent1000OpsZeroGhostsZeroOverlaps();
    System.out.println("PASS: L139DisconnectReconnectSyncTest (P07-P10, P16-P17 + 1000-op stress)");
  }
}
