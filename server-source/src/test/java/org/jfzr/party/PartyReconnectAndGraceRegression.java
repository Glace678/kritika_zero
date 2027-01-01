// 【模块职责】验证活跃副本断线自愈重连、actorSerial 同步、上行帧接回与全员断线解散闭环。
// 【上游入口与下游输出】独立 main 入口驱动 PartyRuntimeService 与 PartyDungeonSync；断言状态、快照、广播帧与锁外回调。
// 【线程模型与不变量】注入确定性纳秒/毫秒时钟推进 120s 宽限期；在 onRunAborted 内跨线程读校验不持有 PartyState 锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 PartyState 或 PartyRuntimeService 断线/重连逻辑后须回归本用例与既有组队测试。

package org.jfzr.party;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyModels.LootRule;
import org.jfzr.party.PartyModels.MemberSnapshot;
import org.jfzr.party.PartyModels.Status;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class PartyReconnectAndGraceRegression {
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

  private static Session makeDungeonSession(
      SessionManager sm, int charId, int playerSerial, String name, String stage, String runId) {
    Session s = makeSession(sm, charId, playerSerial, name, stage);
    s.dungeonRunId(runId);
    s.villageEntry(false);
    return s;
  }

  private static void dropSession(SessionManager sm, Session s) {
    s.revoke();
    s.channel().close().syncUninterruptibly();
    sm.remove(s);
  }

  private record Fixture(
      SessionManager sessions,
      PartyRuntimeService parties,
      Map<Integer, List<Integer>> rxOps,
      AtomicLong clockNs,
      AtomicLong clockMs,
      Session alice,
      Session bob,
      int partySerial) {}

  private static Fixture makeActiveTwoMemberRun() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Integer>> rxOps = new HashMap<>();
    AtomicLong clockNs = new AtomicLong(1_000_000_000_000L);
    AtomicLong clockMs = new AtomicLong(1_000_000L);
    PartyRuntimeService parties = new PartyRuntimeService(
        sm,
        new RoomInviteLobbyService(),
        st -> true,
        (peer, pkt) -> rxOps.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt.opcode()),
        null,
        Map.of(),
        null,
        null,
        null,
        120_000L,
        clockNs::get,
        clockMs::get);
    Session alice = makeSession(sm, 1, 101, "Alice", "TownA");
    Session bob = makeSession(sm, 2, 102, "Bob", "TownA");
    var created = parties.createParty(alice, "Raid", "TownA", 101, "TownA", 2, 4, "", false);
    check(created.status() == Status.OK, "create party ok");
    check(parties.invite(alice, "Bob").status() == Status.OK, "invite Bob ok");
    check(parties.respondInvite(bob, 0).status() == Status.OK, "Bob accept ok");
    check(parties.setReady(alice, true).status() == Status.OK, "Alice ready");
    check(parties.setReady(bob, true).status() == Status.OK, "Bob ready");
    check(parties.startEnterWaiting(alice, 1).status() == Status.OK, "launch active run");
    int serial = created.party().partySerial();
    check(parties.dungeonSync().hasActiveRun(serial), "active run started");
    rxOps.values().forEach(List::clear);
    return new Fixture(sm, parties, rxOps, clockNs, clockMs, alice, bob, serial);
  }

  private static void advanceSeconds(Fixture f, long seconds) {
    f.clockMs.addAndGet(seconds * 1_000L);
    f.clockNs.addAndGet(seconds * 1_000_000_000L);
  }

  private static MemberSnapshot findMember(PartyModels.PartySnapshot snap, int charId) {
    for (MemberSnapshot m : snap.members()) {
      if (m.characterId() == charId) {
        return m;
      }
    }
    return null;
  }

  private static void testOnlineReconnectSurvivesPastGracePeriod() {
    Fixture f = makeActiveTwoMemberRun();
    var runSnap = f.parties.dungeonSync().snapshot(f.partySerial);
    dropSession(f.sessions, f.bob);
    f.parties.onDisconnect(f.bob);
    check(f.parties.dungeonSync().disconnectedMembers(f.partySerial).containsKey(2),
        "Bob recorded in disconnectedMembers");

    // t=30s: Bob reconnects inside the active dungeon run (playerSerial=202) WITHOUT calling tryRejoinActiveRun.
    advanceSeconds(f, 30);
    makeDungeonSession(f.sessions, 2, 202, "Bob", runSnap.stageId(), runSnap.runId());

    // t=125s (>120s grace): getPartyInfo & getMyPartyInfo self-heal Bob instead of kicking him.
    advanceSeconds(f, 95);
    var partyInfo = f.parties.getPartyInfo(f.partySerial);
    check(partyInfo != null && partyInfo.members().size() == 2,
        "online reconnected Bob kept in party past 120s");
    MemberSnapshot bobSnap = findMember(partyInfo, 2);
    check(bobSnap != null && bobSnap.actorSerial() == 202,
        "Bob actorSerial updated to 202 via self-healing");
    check(runSnap.stageId().equals(bobSnap.villageId()),
        "Bob villageId updated to active run stageId");
    check(f.parties.dungeonSync().disconnectedMembers(f.partySerial).isEmpty(),
        "PartyDungeonSync disconnectedMembers cleared after self-heal");

    var myParty = f.parties.getMyPartyInfo(2);
    check(myParty != null && myParty.members().size() == 2,
        "getMyPartyInfo returns intact 2-member party for Bob");
  }

  private static void testTryRejoinRefreshesActorSerialAndRejectsExpired() {
    Fixture f = makeActiveTwoMemberRun();
    var runSnap = f.parties.dungeonSync().snapshot(f.partySerial);
    dropSession(f.sessions, f.bob);
    f.parties.onDisconnect(f.bob);

    // Within grace period: genuine in-dungeon tryRejoinActiveRun succeeds and refreshes actorSerial to 999.
    advanceSeconds(f, 30);
    Session bobReconnected = makeDungeonSession(
        f.sessions, 2, 999, "Bob", runSnap.stageId(), runSnap.runId());
    var rejoin = f.parties.tryRejoinActiveRun(bobReconnected);
    check(rejoin.rejoined() && rejoin.party() != null && rejoin.run() != null,
        "Bob rejoined active run within grace");
    MemberSnapshot bobSnap = findMember(rejoin.party(), 2);
    check(bobSnap != null && bobSnap.actorSerial() == 999,
        "tryRejoinActiveRun refreshed Bob actorSerial to 999");
    check(runSnap.stageId().equals(bobSnap.villageId()),
        "tryRejoinActiveRun refreshed Bob villageId");
    check(f.parties.dungeonSync().disconnectedMembers(f.partySerial).isEmpty(),
        "disconnectedMembers cleared after tryRejoinActiveRun");

    // Expired late reconnect: Alice disconnects, >120s passes without prior query, then calls tryRejoin.
    dropSession(f.sessions, f.alice);
    f.parties.onDisconnect(f.alice);
    advanceSeconds(f, 125);
    Session aliceLate = makeSession(f.sessions, 1, 888, "Alice", "TownA");
    var lateResult = f.parties.tryRejoinActiveRun(aliceLate);
    check(!lateResult.rejoined() && "REJOIN_EXPIRED_OR_UNAVAILABLE".equals(lateResult.message()),
        "late reconnect past 120s rejected with REJOIN_EXPIRED_OR_UNAVAILABLE");
    check(!f.parties.dungeonSync().disconnectedMembers(f.partySerial).containsKey(1),
        "expired disconnected entry cleaned up on late tryRejoinActiveRun");
  }

  private static void testUpstreamPacketAutoRejoinsActiveRun() {
    Fixture f = makeActiveTwoMemberRun();
    var runSnap = f.parties.dungeonSync().snapshot(f.partySerial);
    dropSession(f.sessions, f.bob);
    f.parties.onDisconnect(f.bob);
    f.rxOps.values().forEach(List::clear);

    advanceSeconds(f, 30);
    Session bobNew = makeDungeonSession(
        f.sessions, 2, 303, "Bob", runSnap.stageId(), runSnap.runId());
    Packet myInfoPkt = new Packet(PartyModels.OP_C2S_REQUEST_MY_PARTY_INFO, new byte[0]);
    boolean handled = f.parties.handle(bobNew, myInfoPkt);
    check(handled, "handle processed OP_C2S_REQUEST_MY_PARTY_INFO");
    check(f.parties.dungeonSync().disconnectedMembers(f.partySerial).isEmpty(),
        "upstream packet cleared disconnectedMembers");
    check(f.rxOps.getOrDefault(2, List.of()).contains(PartyModels.OP_S2C_PARTY_INFO_RESULT),
        "Bob received OP_S2C_PARTY_INFO_RESULT");
    var partyInfo = f.parties.getPartyInfo(f.partySerial);
    MemberSnapshot bobSnap = findMember(partyInfo, 2);
    check(bobSnap != null && bobSnap.actorSerial() == 303,
        "upstream packet auto-rejoin updated Bob actorSerial to 303");
  }

  private static void testLastOnlineMemberLeaveDisbandsAllDisconnectedParty() {
    Fixture f = makeActiveTwoMemberRun();
    List<String> abortedReasons = new ArrayList<>();
    f.parties.setDungeonEventListener(new PartyDungeonSync.DungeonEventListener() {
      @Override
      public void onRunAborted(PartyDungeonSync.RunSnapshot run, String reason) {
        abortedReasons.add(reason);
      }
    });

    dropSession(f.sessions, f.bob);
    f.parties.onDisconnect(f.bob);
    f.rxOps.values().forEach(List::clear);

    var leaveRes = f.parties.leave(f.alice);
    check(leaveRes.status() == Status.OK, "Alice leave returned OK");
    check(f.parties.getPartyInfo(f.partySerial) == null,
        "party disbanded when last online member left with only disconnected members remaining");
    check(f.parties.getMyPartyInfo(2) == null, "Bob removed from byMember");
    check(!f.parties.dungeonSync().hasActiveRun(f.partySerial), "active run aborted");
    check(abortedReasons.size() == 1 && "ALL_MEMBERS_DISCONNECTED".equals(abortedReasons.get(0)),
        "onRunAborted fired once with ALL_MEMBERS_DISCONNECTED");
    check(!f.rxOps.getOrDefault(1, List.of()).contains(PartyModels.OP_S2C_SET_LEADER),
        "no offline leader promoted");
  }

  private static void testAllMembersDisconnectTriggersOnRunAbortedOutsideLock() {
    Fixture f = makeActiveTwoMemberRun();
    List<String> abortedReasons = new ArrayList<>();
    AtomicBoolean lockFreeVerified = new AtomicBoolean(false);
    f.parties.setDungeonEventListener(new PartyDungeonSync.DungeonEventListener() {
      @Override
      public void onRunAborted(PartyDungeonSync.RunSnapshot run, String reason) {
        abortedReasons.add(reason);
        try {
          var snap = CompletableFuture
              .supplyAsync(() -> f.parties.getPartyInfo(f.partySerial))
              .get(2, TimeUnit.SECONDS);
          check(snap == null, "party already removed during onRunAborted");
          lockFreeVerified.set(true);
        } catch (Exception e) {
          throw new AssertionError("PartyState lock held during onRunAborted callback", e);
        }
      }
    });

    dropSession(f.sessions, f.bob);
    f.parties.onDisconnect(f.bob);
    check(abortedReasons.isEmpty(), "run still active while Alice online");

    dropSession(f.sessions, f.alice);
    f.parties.onDisconnect(f.alice);
    check(f.parties.getPartyInfo(f.partySerial) == null, "party disbanded after all disconnect");
    check(!f.parties.dungeonSync().hasActiveRun(f.partySerial), "active run aborted");
    check(abortedReasons.size() == 1 && "ALL_MEMBERS_DISCONNECTED".equals(abortedReasons.get(0)),
        "onRunAborted fired once with ALL_MEMBERS_DISCONNECTED");
    check(lockFreeVerified.get(), "cross-thread read inside onRunAborted proved lock-free");
  }

  private static void testOfflineLeaderReconcileDisbandsAllDisconnectedParty() {
    Fixture f = makeActiveTwoMemberRun();
    List<String> abortedReasons = new ArrayList<>();
    f.parties.setDungeonEventListener(new PartyDungeonSync.DungeonEventListener() {
      @Override
      public void onRunAborted(PartyDungeonSync.RunSnapshot run, String reason) {
        abortedReasons.add(reason);
      }
    });

    // Bob disconnects into grace table; Alice drops silently without onDisconnect.
    dropSession(f.sessions, f.bob);
    f.parties.onDisconnect(f.bob);
    dropSession(f.sessions, f.alice);

    // Calling transferLeader with stale leader triggers reconcileLeaderIfOfflineLocked.
    f.parties.transferLeader(f.alice, "Bob");
    check(f.parties.getPartyInfo(f.partySerial) == null,
        "party disbanded by reconcileLeaderIfOfflineLocked when only disconnected members remain");
    check(f.parties.getMyPartyInfo(2) == null, "Bob removed from byMember on leader reconcile");
    check(!f.parties.dungeonSync().hasActiveRun(f.partySerial), "active run aborted");
    check(abortedReasons.size() == 1 && "ALL_MEMBERS_DISCONNECTED".equals(abortedReasons.get(0)),
        "onRunAborted fired once with ALL_MEMBERS_DISCONNECTED on leader reconcile");
  }

  private static void testTownReconnectViaTryRejoinRemovesFromActiveRunAndUnlocksNextRun() {
    Fixture f = makeActiveTwoMemberRun();
    var runSnap = f.parties.dungeonSync().snapshot(f.partySerial);
    f.alice.dungeonRunId(runSnap.runId());
    f.alice.villageEntry(false);

    dropSession(f.sessions, f.bob);
    f.parties.onDisconnect(f.bob);
    check(f.parties.dungeonSync().disconnectedMembers(f.partySerial).containsKey(2),
        "Bob recorded in disconnectedMembers");

    // Within grace period: Bob reconnects in town (no dungeonRunId) and triggers tryRejoinActiveRun.
    advanceSeconds(f, 30);
    Session bobTown = makeSession(f.sessions, 2, 404, "Bob", "TownA");
    var rejoin = f.parties.tryRejoinActiveRun(bobTown);
    check(!rejoin.rejoined() && "RECONNECTED_IN_TOWN".equals(rejoin.message()),
        "town reconnect must not report rejoined active run");
    check(rejoin.run() == null && rejoin.party() != null && rejoin.party().members().size() == 2,
        "Bob stays in party but receives null run snapshot");
    MemberSnapshot bobSnap = findMember(rejoin.party(), 2);
    check(bobSnap != null && bobSnap.actorSerial() == 404 && !bobSnap.ready() && !bobSnap.inWarpGate(),
        "Bob actorSerial updated and ready/inWarpGate reset on town reconnect");
    check(f.parties.dungeonSync().disconnectedMembers(f.partySerial).isEmpty(),
        "disconnectedMembers cleared after town convergence");
    check(f.parties.dungeonSync().hasActiveRun(f.partySerial),
        "active run still running while Alice remains in dungeon");

    // Alice finishes and returns to town -> active run ends immediately, next run can start right away.
    f.alice.dungeonRunId(null);
    f.alice.villageEntry(true);
    f.parties.dungeonSync().markMemberReturnedToVillage(f.partySerial, 1);
    check(!f.parties.dungeonSync().hasActiveRun(f.partySerial),
        "hasActiveRun immediately becomes false once Alice returns to town");
    check(f.parties.setReady(f.alice, true).status() == Status.OK, "Alice ready for next run");
    check(f.parties.setReady(bobTown, true).status() == Status.OK, "Bob ready for next run");
    check(f.parties.startEnterWaiting(f.alice, 1).status() == Status.OK,
        "party can immediately start next run without RUN_IN_PROGRESS lock");
    check(f.parties.dungeonSync().hasActiveRun(f.partySerial), "next active run started");
  }

  private static void testTownReconnectViaTickMaintenanceCompletesLastMemberOutsideLock() {
    Fixture f = makeActiveTwoMemberRun();
    List<String> completedRuns = new ArrayList<>();
    AtomicBoolean lockFreeVerified = new AtomicBoolean(false);
    f.parties.setDungeonEventListener(new PartyDungeonSync.DungeonEventListener() {
      @Override
      public void onRunCompleted(PartyDungeonSync.RunSnapshot run) {
        completedRuns.add(run.runId());
        try {
          var snap = CompletableFuture
              .supplyAsync(() -> f.parties.getPartyInfo(f.partySerial))
              .get(2, TimeUnit.SECONDS);
          check(snap != null && snap.members().size() == 2,
              "party intact and readable cross-thread during onRunCompleted");
          lockFreeVerified.set(true);
        } catch (Exception e) {
          throw new AssertionError("PartyState lock held during onRunCompleted callback", e);
        }
      }
    });

    // Bob disconnects during run; Alice clears and returns to town while Bob is in grace period.
    dropSession(f.sessions, f.bob);
    f.parties.onDisconnect(f.bob);
    f.alice.dungeonRunId(null);
    f.alice.villageEntry(true);
    f.parties.dungeonSync().markMemberReturnedToVillage(f.partySerial, 1);
    check(f.parties.dungeonSync().hasActiveRun(f.partySerial),
        "run still active while disconnected Bob is in grace period");

    // Bob reconnects in town silently (no party packet), then tickMaintenance converges him out.
    advanceSeconds(f, 30);
    makeSession(f.sessions, 2, 505, "Bob", "TownA");
    f.parties.tickMaintenance();

    check(!f.parties.dungeonSync().hasActiveRun(f.partySerial),
        "tickMaintenance removed town-reconnected Bob and ended active run");
    check(completedRuns.size() == 1, "onRunCompleted fired once");
    check(lockFreeVerified.get(), "cross-thread read inside onRunCompleted proved lock-free");
    var partyInfo = f.parties.getPartyInfo(f.partySerial);
    check(partyInfo != null && partyInfo.members().size() == 2,
        "Bob remains in party after tickMaintenance convergence");
    MemberSnapshot bobSnap = findMember(partyInfo, 2);
    check(bobSnap != null && bobSnap.actorSerial() == 505 && !bobSnap.ready() && !bobSnap.inWarpGate(),
        "Bob actorSerial updated and ready/inWarpGate reset by tickMaintenance");
    check(f.parties.dungeonSync().disconnectedMembers(f.partySerial).isEmpty(),
        "disconnectedMembers empty after tickMaintenance");
  }

  private static void testResolveDropOwnerExcludesTownMembers() {
    // 1) Bob returns to village normally while Alice stays in dungeon (Bob still in memberOrder).
    Fixture f1 = makeActiveTwoMemberRun();
    f1.parties.dungeonSync().endRun(f1.partySerial);
    check(f1.parties.setLootRule(f1.alice, LootRule.ROUND_ROBIN).status() == Status.OK,
        "set ROUND_ROBIN loot rule");
    check(f1.parties.setReady(f1.alice, true).status() == Status.OK, "Alice ready");
    check(f1.parties.setReady(f1.bob, true).status() == Status.OK, "Bob ready");
    check(f1.parties.startEnterWaiting(f1.alice, 1).status() == Status.OK, "start ROUND_ROBIN run");
    f1.parties.dungeonSync().markMemberReturnedToVillage(f1.partySerial, 2);
    for (int i = 0; i < 4; i++) {
      var drop = f1.parties.dungeonSync().assignDrop(f1.partySerial, "drop-v-" + i, "item_1", 1, 1);
      check(drop != null && drop.ownerCharId() == 1,
          "drop must go to Alice in dungeon, never to Bob who returned to town");
    }

    // 2) Bob disconnects and reconnects in town via tryRejoinActiveRun -> never receives drops.
    Fixture f2 = makeActiveTwoMemberRun();
    f2.parties.dungeonSync().endRun(f2.partySerial);
    check(f2.parties.setLootRule(f2.alice, LootRule.ROUND_ROBIN).status() == Status.OK,
        "set ROUND_ROBIN loot rule for reconnect case");
    check(f2.parties.setReady(f2.alice, true).status() == Status.OK, "Alice ready");
    check(f2.parties.setReady(f2.bob, true).status() == Status.OK, "Bob ready");
    check(f2.parties.startEnterWaiting(f2.alice, 1).status() == Status.OK, "start ROUND_ROBIN run");
    dropSession(f2.sessions, f2.bob);
    f2.parties.onDisconnect(f2.bob);
    advanceSeconds(f2, 15);
    Session bobTown = makeSession(f2.sessions, 2, 606, "Bob", "TownA");
    f2.parties.tryRejoinActiveRun(bobTown);
    for (int i = 0; i < 4; i++) {
      var drop = f2.parties.dungeonSync().assignDrop(f2.partySerial, "drop-r-" + i, "item_2", 1, 1);
      check(drop != null && drop.ownerCharId() == 1,
          "drop must go to Alice in dungeon, never to town-reconnected Bob");
    }
  }

  public static void main(String[] args) {
    testOnlineReconnectSurvivesPastGracePeriod();
    testTryRejoinRefreshesActorSerialAndRejectsExpired();
    testUpstreamPacketAutoRejoinsActiveRun();
    testLastOnlineMemberLeaveDisbandsAllDisconnectedParty();
    testAllMembersDisconnectTriggersOnRunAbortedOutsideLock();
    testOfflineLeaderReconcileDisbandsAllDisconnectedParty();
    testTownReconnectViaTryRejoinRemovesFromActiveRunAndUnlocksNextRun();
    testTownReconnectViaTickMaintenanceCompletesLastMemberOutsideLock();
    testResolveDropOwnerExcludesTownMembers();
    System.out.println("PASS: PartyReconnectAndGraceRegression (all 9 cases)");
  }
}
