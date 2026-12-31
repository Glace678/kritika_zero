// 【模块职责】定向验证活跃副本顶号移出成员清理、无人留场中止/完成回调、全员断线中止回调及重连会话同步。
// 【上游入口与下游输出】独立 main 入口驱动 PartyRuntimeService 与 PartyDungeonSync；断言状态清理、再次进本与锁外回调。
// 【线程模型与不变量】注入可控时钟；在 DungeonEventListener 回调内跨线程读状态校验未持有 PartyState 锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 PartyDungeonSync.removeMemberFromActiveRun 或 PartyRuntimeService 断线/重连路径后须回归本用例。

package org.jfzr.party;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyModels.MemberSnapshot;
import org.jfzr.party.PartyModels.PartySnapshot;
import org.jfzr.party.PartyModels.Status;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class PartyRunCleanupAbortSyncRegression {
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

  private static PartyRuntimeService newService(
      SessionManager sm, AtomicLong clockNs, AtomicLong clockMs) {
    return new PartyRuntimeService(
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
  }

  private static void verifyLockFreeRead(PartyRuntimeService parties, int serial) {
    try {
      CompletableFuture.supplyAsync(() -> parties.getPartyInfo(serial))
          .get(2, TimeUnit.SECONDS);
    } catch (Exception e) {
      throw new AssertionError("PartyState lock held during DungeonEventListener callback", e);
    }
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

  /**
   * (a) Top-kick removes member from active run; remaining member returns to town ->
   * hasActiveRun == false, onRunCompleted fires once outside lock, and party can immediately
   * startEnterWaiting again.
   */
  private static void testTopKickCleanupAllowsReturnToTownAndImmediateRestart() {
    SessionManager sm = new SessionManager();
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
    AtomicLong clockMs = new AtomicLong(1_000_000L);
    PartyRuntimeService parties = newService(sm, clockNs, clockMs);

    Session alice = makeSession(sm, 1, 101, "Alice", "TownA");
    Session bob = makeSession(sm, 2, 102, "Bob", "TownA");
    var created = parties.createParty(alice, "TopKickA", "TownA", 101, "DungeonA", 1, 4, "", false);
    check(created.status() == Status.OK, "createParty ok");
    int serial = created.party().partySerial();
    check(parties.invite(alice, "Bob").status() == Status.OK, "invite Bob ok");
    check(parties.respondInvite(bob, 0).status() == Status.OK, "Bob accept ok");
    check(parties.setReady(alice, true).status() == Status.OK, "Alice ready");
    check(parties.setReady(bob, true).status() == Status.OK, "Bob ready");
    check(parties.startEnterWaiting(alice, 0).status() == Status.OK, "initial startEnterWaiting ok");

    PartyDungeonSync.RunSnapshot run1 = parties.dungeonSync().snapshot(serial);
    check(run1 != null && parties.dungeonSync().hasActiveRun(serial), "run1 active");
    alice.dungeonRunId(run1.runId());
    alice.villageEntry(false);
    alice.currentStage(run1.stageId());
    bob.dungeonRunId(run1.runId());
    bob.villageEntry(false);
    bob.currentStage(run1.stageId());

    List<String> completedRuns = new CopyOnWriteArrayList<>();
    List<String> abortedReasons = new CopyOnWriteArrayList<>();
    AtomicBoolean lockFree = new AtomicBoolean(false);
    parties.setDungeonEventListener(new PartyDungeonSync.DungeonEventListener() {
      @Override
      public void onRunCompleted(PartyDungeonSync.RunSnapshot run) {
        verifyLockFreeRead(parties, serial);
        lockFree.set(true);
        completedRuns.add(run.runId());
      }

      @Override
      public void onRunAborted(PartyDungeonSync.RunSnapshot run, String reason) {
        abortedReasons.add(reason);
      }
    });

    // Bob is top-kicked with a new session in town (not in active run).
    Session bobReplacement = makeSession(sm, 2, 202, "Bob", "TownA");
    bobReplacement.dungeonRunId(null);
    bobReplacement.villageEntry(true);
    closeSession(sm, bob);
    parties.onDisconnect(bob);

    check(parties.dungeonSync().hasActiveRun(serial), "run1 still active while Alice in dungeon");
    check(parties.dungeonSync().disconnectedMembers(serial).isEmpty(), "disconnectedMembers clean");
    check(completedRuns.isEmpty() && abortedReasons.isEmpty(), "no premature termination");

    // Alice returns to town -> inDungeonCharIds is empty -> run1 finishes cleanly.
    alice.dungeonRunId(null);
    alice.villageEntry(true);
    alice.currentStage("TownA");
    parties.notifyMemberStageChanged(alice, "TownA", true);

    check(!parties.dungeonSync().hasActiveRun(serial), "hasActiveRun false after Alice returns");
    check(completedRuns.size() == 1 && run1.runId().equals(completedRuns.get(0)),
        "onRunCompleted fired once for run1");
    check(abortedReasons.isEmpty(), "onRunAborted not fired for normal completion");
    check(lockFree.get(), "onRunCompleted executed outside PartyState lock");

    // Party must be able to immediately ready up and startEnterWaiting again (not locked out).
    check(parties.setReady(alice, true).status() == Status.OK, "Alice ready for run2");
    check(parties.setReady(bobReplacement, true).status() == Status.OK, "Bob ready for run2");
    var restart = parties.startEnterWaiting(alice, 0);
    check(restart.status() == Status.OK,
        "immediate startEnterWaiting succeeded after cleanup, got " + restart.message());
    check(parties.dungeonSync().hasActiveRun(serial), "run2 started cleanly");
  }

  /**
   * (b) Sole remaining member in active run is top-kicked to town -> memberOrder becomes empty ->
   * onRunAborted fires immediately outside lock with reason ALL_MEMBERS_REMOVED, and repeat
   * removal is idempotent.
   */
  private static void testSoloMemberTopKickAbortsImmediatelyAndIdempotently() {
    SessionManager sm = new SessionManager();
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
    AtomicLong clockMs = new AtomicLong(1_000_000L);
    PartyRuntimeService parties = newService(sm, clockNs, clockMs);

    Session alice = makeSession(sm, 1, 101, "Alice", "TownA");
    var created = parties.createParty(alice, "SoloKick", "TownA", 101, "DungeonA", 1, 4, "", false);
    check(created.status() == Status.OK, "solo createParty ok");
    int serial = created.party().partySerial();
    check(parties.setReady(alice, true).status() == Status.OK, "solo Alice ready");
    check(parties.startEnterWaiting(alice, 0).status() == Status.OK, "solo startEnterWaiting ok");

    PartyDungeonSync.RunSnapshot run = parties.dungeonSync().snapshot(serial);
    check(run != null && parties.dungeonSync().hasActiveRun(serial), "solo run active");
    alice.dungeonRunId(run.runId());
    alice.villageEntry(false);
    alice.currentStage(run.stageId());

    List<String> abortedReasons = new CopyOnWriteArrayList<>();
    List<String> completedRuns = new CopyOnWriteArrayList<>();
    AtomicBoolean lockFree = new AtomicBoolean(false);
    parties.setDungeonEventListener(new PartyDungeonSync.DungeonEventListener() {
      @Override
      public void onRunAborted(PartyDungeonSync.RunSnapshot snap, String reason) {
        verifyLockFreeRead(parties, serial);
        lockFree.set(true);
        abortedReasons.add(reason);
      }

      @Override
      public void onRunCompleted(PartyDungeonSync.RunSnapshot snap) {
        completedRuns.add(snap.runId());
      }
    });

    Session aliceTown = makeSession(sm, 1, 201, "Alice", "TownA");
    aliceTown.dungeonRunId(null);
    aliceTown.villageEntry(true);
    closeSession(sm, alice);
    parties.onDisconnect(alice);

    check(!parties.dungeonSync().hasActiveRun(serial), "solo run terminated immediately");
    check(abortedReasons.size() == 1 && "ALL_MEMBERS_REMOVED".equals(abortedReasons.get(0)),
        "onRunAborted fired once with ALL_MEMBERS_REMOVED, got " + abortedReasons);
    check(completedRuns.isEmpty(), "onRunCompleted not fired when all members removed");
    check(lockFree.get(), "onRunAborted executed outside PartyState lock");

    // Idempotent repeat removal must return null and not fire duplicate callbacks.
    check(parties.dungeonSync().removeMemberFromActiveRun(serial, 1) == null,
        "repeat removeMemberFromActiveRun is idempotent");
    check(abortedReasons.size() == 1, "no duplicate abort callback");

    // Solo party can immediately start a new run.
    check(parties.setReady(aliceTown, true).status() == Status.OK, "Alice ready again");
    var restart = parties.startEnterWaiting(aliceTown, 0);
    check(restart.status() == Status.OK, "solo immediate startEnterWaiting ok");
  }

  /**
   * Edge case: replacement session stays in the same active run -> must NOT call
   * removeMemberFromActiveRun; run stays active and actorSerial is refreshed.
   */
  private static void testTopKickInSameActiveRunPreservesRun() {
    SessionManager sm = new SessionManager();
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
    AtomicLong clockMs = new AtomicLong(1_000_000L);
    PartyRuntimeService parties = newService(sm, clockNs, clockMs);

    Session alice = makeSession(sm, 1, 101, "Alice", "TownA");
    var created = parties.createParty(alice, "SameRun", "TownA", 101, "DungeonA", 1, 4, "", false);
    int serial = created.party().partySerial();
    check(parties.setReady(alice, true).status() == Status.OK, "Alice ready");
    check(parties.startEnterWaiting(alice, 0).status() == Status.OK, "startEnterWaiting ok");

    PartyDungeonSync.RunSnapshot run = parties.dungeonSync().snapshot(serial);
    alice.dungeonRunId(run.runId());
    alice.villageEntry(false);
    alice.currentStage(run.stageId());

    List<String> callbacks = new CopyOnWriteArrayList<>();
    parties.setDungeonEventListener(new PartyDungeonSync.DungeonEventListener() {
      @Override
      public void onRunAborted(PartyDungeonSync.RunSnapshot snap, String reason) {
        callbacks.add("ABORT:" + reason);
      }

      @Override
      public void onRunCompleted(PartyDungeonSync.RunSnapshot snap) {
        callbacks.add("COMPLETE");
      }
    });

    Session aliceReplacement = makeSession(sm, 1, 301, "Alice", run.stageId());
    aliceReplacement.dungeonRunId(run.runId());
    aliceReplacement.villageEntry(false);
    closeSession(sm, alice);
    parties.onDisconnect(alice);

    check(parties.dungeonSync().hasActiveRun(serial), "run stays active when replacement is in run");
    check(callbacks.isEmpty(), "no termination callback when replacement stays in run");
    MemberSnapshot aliceSnap = findMember(parties.getPartyInfo(serial), 1);
    check(aliceSnap != null && aliceSnap.actorSerial() == 301,
        "replacement actorSerial synced to 301");
  }

  /**
   * (c) All members disconnect during active run -> onRunAborted fires exactly once outside lock
   * with reason ALL_MEMBERS_DISCONNECTED.
   */
  private static void testFullDisconnectTriggersSingleAbortCallback() {
    SessionManager sm = new SessionManager();
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
    AtomicLong clockMs = new AtomicLong(1_000_000L);
    PartyRuntimeService parties = newService(sm, clockNs, clockMs);

    Session alice = makeSession(sm, 1, 101, "Alice", "TownA");
    Session bob = makeSession(sm, 2, 102, "Bob", "TownA");
    var created = parties.createParty(alice, "FullDC", "TownA", 101, "DungeonA", 1, 4, "", false);
    int serial = created.party().partySerial();
    check(parties.invite(alice, "Bob").status() == Status.OK, "invite Bob ok");
    check(parties.respondInvite(bob, 0).status() == Status.OK, "Bob accept ok");
    check(parties.setReady(alice, true).status() == Status.OK, "Alice ready");
    check(parties.setReady(bob, true).status() == Status.OK, "Bob ready");
    check(parties.startEnterWaiting(alice, 0).status() == Status.OK, "startEnterWaiting ok");

    List<String> abortedReasons = new CopyOnWriteArrayList<>();
    AtomicBoolean lockFree = new AtomicBoolean(false);
    parties.setDungeonEventListener(new PartyDungeonSync.DungeonEventListener() {
      @Override
      public void onRunAborted(PartyDungeonSync.RunSnapshot snap, String reason) {
        verifyLockFreeRead(parties, serial);
        lockFree.set(true);
        abortedReasons.add(reason);
      }
    });

    closeSession(sm, alice);
    parties.onDisconnect(alice);
    check(abortedReasons.isEmpty(), "first disconnect enters grace without aborting");

    closeSession(sm, bob);
    parties.onDisconnect(bob);
    check(abortedReasons.size() == 1 && "ALL_MEMBERS_DISCONNECTED".equals(abortedReasons.get(0)),
        "onRunAborted fired once with ALL_MEMBERS_DISCONNECTED");
    check(lockFree.get(), "onRunAborted executed outside lock");
    check(!parties.dungeonSync().hasActiveRun(serial), "active run cleared");
  }

  /**
   * (d) Grace-window reconnect via tryRejoinActiveRun syncs actorSerial and villageId from the
   * new session.
   */
  private static void testGraceReconnectSyncsActorSerial() {
    SessionManager sm = new SessionManager();
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
    AtomicLong clockMs = new AtomicLong(1_000_000L);
    PartyRuntimeService parties = newService(sm, clockNs, clockMs);

    Session alice = makeSession(sm, 1, 101, "Alice", "TownA");
    Session bob = makeSession(sm, 2, 102, "Bob", "TownA");
    var created = parties.createParty(alice, "RejoinSync", "TownA", 101, "DungeonA", 1, 4, "", false);
    int serial = created.party().partySerial();
    check(parties.invite(alice, "Bob").status() == Status.OK, "invite Bob ok");
    check(parties.respondInvite(bob, 0).status() == Status.OK, "Bob accept ok");
    check(parties.setReady(alice, true).status() == Status.OK, "Alice ready");
    check(parties.setReady(bob, true).status() == Status.OK, "Bob ready");
    check(parties.startEnterWaiting(alice, 0).status() == Status.OK, "startEnterWaiting ok");

    closeSession(sm, bob);
    parties.onDisconnect(bob);
    check(parties.dungeonSync().disconnectedMembers(serial).containsKey(2), "Bob in grace");

    clockMs.addAndGet(30_000L);
    clockNs.addAndGet(30_000_000_000L);
    Session bobNew = makeSession(sm, 2, 777, "Bob", "DungeonA");
    var rejoin = parties.tryRejoinActiveRun(bobNew);
    check(rejoin.rejoined() && rejoin.party() != null, "Bob rejoined within grace");
    MemberSnapshot bobSnap = findMember(rejoin.party(), 2);
    check(bobSnap != null && bobSnap.actorSerial() == 777,
        "actorSerial synced to new session value 777");
    check("DungeonA".equals(bobSnap.villageId()), "villageId synced to DungeonA");
    check(parties.dungeonSync().disconnectedMembers(serial).isEmpty(),
        "disconnectedMembers cleared after rejoin");
  }

  public static void main(String[] args) {
    testTopKickCleanupAllowsReturnToTownAndImmediateRestart();
    testSoloMemberTopKickAbortsImmediatelyAndIdempotently();
    testTopKickInSameActiveRunPreservesRun();
    testFullDisconnectTriggersSingleAbortCallback();
    testGraceReconnectSyncsActorSerial();
    System.out.println("PASS: PartyRunCleanupAbortSyncRegression (all 5 cases)");
  }
}
