// 【模块职责】验证后台维护主动清理超期幽灵成员、活跃副本离线队长顺延与宽限重连解耦及等待完成顺延策略。
// 【上游入口与下游输出】独立 main 入口驱动 PartyRuntimeService 与 PartyDungeonSync；断言状态、广播帧与重连资格。
// 【线程模型与不变量】注入确定性纳秒/毫秒时钟推进 TTL；验证 tickMaintenance 锁外广播与重连宽限期不变量。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 tickMaintenance 或 reconcileLeaderIfOfflineLocked 后须同步回归本用例与 PartyReconcileAndLockRegression。

package org.jfzr.hardening;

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
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyModels;
import org.jfzr.party.PartyModels.LootRule;
import org.jfzr.party.PartyModels.MemberSnapshot;
import org.jfzr.party.PartyModels.PartySnapshot;
import org.jfzr.party.PartyModels.Status;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L139OfflineLeaderAndMaintenanceTest {
  private static final long GRACE_MS = 120_000L;

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAILED: " + msg);
    }
  }

  private static Session makeSession(SessionManager sm, int charId, String name, String stage) {
    var ch = new EmbeddedChannel();
    var s = new Session("s-" + charId, ch, Stage.GAME);
    s.account(name);
    s.characterId(charId);
    s.playerSerial(100 + charId);
    s.villageEntry(true);
    s.currentStage(stage);
    s.combatSector("S1");
    s.identityFrameSent(true);
    s.villageASent(true);
    s.sceneIdentity(new RoleBusinessFrames.Scene(
        100 + charId, 1, 1, "town", 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, charId, false, true));
    sm.add(s);
    return s;
  }

  private static void dropSession(SessionManager sm, Session s) {
    s.revoke();
    s.channel().close().syncUninterruptibly();
    sm.remove(s);
  }

  private static List<Integer> memberIdsOf(PartySnapshot snap) {
    return snap.members().stream().map(MemberSnapshot::characterId).toList();
  }

  private record FourPlayerFixture(
      SessionManager sessions,
      PartyRuntimeService parties,
      Map<Integer, List<Integer>> rxOps,
      AtomicLong clockNs,
      AtomicLong clockMs,
      Session alice,
      Session bob,
      Session carol,
      Session dave,
      int partySerial) {
    void advanceMs(long deltaMs) {
      clockMs.addAndGet(deltaMs);
      clockNs.addAndGet(deltaMs * 1_000_000L);
    }
  }

  private static FourPlayerFixture makeFourPlayerActiveRun() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Integer>> rxOps = new HashMap<>();
    AtomicLong clockMs = new AtomicLong(10_000L);
    AtomicLong clockNs = new AtomicLong(10_000_000_000L);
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
        GRACE_MS,
        clockNs::get,
        clockMs::get);
    Session alice = makeSession(sm, 1, "Alice", "TownA");
    Session bob = makeSession(sm, 2, "Bob", "TownA");
    Session carol = makeSession(sm, 3, "Carol", "TownA");
    Session dave = makeSession(sm, 4, "Dave", "TownA");
    int serial = parties.createParty(alice, "Raid4", "TownA", 101, "TownA", 2, 4, "", true)
        .party().partySerial();
    for (Session member : List.of(bob, carol, dave)) {
      check(parties.invite(alice, member.account()).status() == Status.OK, "invite " + member.account());
      check(parties.respondInvite(member, 0).status() == Status.OK, "accept " + member.account());
    }
    for (Session member : List.of(alice, bob, carol, dave)) {
      check(parties.setReady(member, true).status() == Status.OK, "ready " + member.account());
    }
    check(parties.startEnterWaiting(alice, 1).status() == Status.OK, "launch 4-player active run");
    check(parties.dungeonSync().hasActiveRun(serial), "active run registered");
    rxOps.values().forEach(List::clear);
    return new FourPlayerFixture(sm, parties, rxOps, clockNs, clockMs, alice, bob, carol, dave, serial);
  }

  private static void testTickMaintenancePurgesExpiredGhostMember() {
    FourPlayerFixture f = makeFourPlayerActiveRun();

    // Dave disconnects during active run -> enters 120s grace period.
    dropSession(f.sessions, f.dave);
    f.parties.onDisconnect(f.dave);
    f.rxOps.values().forEach(List::clear);

    // Within grace period: tickMaintenance does not purge Dave.
    f.advanceMs(60_000L);
    check(f.parties.tickMaintenance() == 0, "tickMaintenance returns 0 while Dave within grace");
    PartySnapshot duringGrace = f.parties.getPartyInfo(f.partySerial);
    check(memberIdsOf(duringGrace).size() == 4, "Dave slot preserved during grace");

    // Past 120s grace: single tickMaintenance purges Dave and broadcasts OP_S2C_LEAVE.
    f.advanceMs(65_000L);
    int maintained = f.parties.tickMaintenance();
    check(maintained > 0, "single tickMaintenance after grace returns > 0");
    PartySnapshot afterPurge = f.parties.getPartyInfo(f.partySerial);
    check(afterPurge != null && memberIdsOf(afterPurge).equals(List.of(1, 2, 3)),
        "memberIdsOf shrunk to 3 online members after tickMaintenance");
    check(f.parties.dungeonSync().disconnectedMembers(f.partySerial).isEmpty(),
        "PartyDungeonSync disconnectedMembers cleared");
    for (int id : List.of(1, 2, 3)) {
      check(f.rxOps.getOrDefault(id, List.of()).contains(PartyModels.OP_S2C_LEAVE),
          "online member " + id + " received OP_S2C_LEAVE for expired ghost Dave");
    }
    check(f.parties.tickMaintenance() == 0, "subsequent tickMaintenance is idempotent");
  }

  private static void testActiveRunOfflineLeaderHandoverPreservesRejoinGrace() {
    FourPlayerFixture f = makeFourPlayerActiveRun();

    // Leader Alice abruptly disconnects during active run.
    dropSession(f.sessions, f.alice);
    f.parties.onDisconnect(f.alice);
    f.rxOps.values().forEach(List::clear);

    // Online teammate Bob immediately takes over and kicks AFK Dave without waiting 120s.
    var kickRes = f.parties.kick(f.bob, "Dave");
    check(kickRes.status() == Status.OK, "Bob immediately took over leadership and kicked Dave");
    PartySnapshot afterKick = f.parties.getPartyInfo(f.partySerial);
    check(afterKick != null && afterKick.leaderCharId() == 2, "Bob is now party leader");
    check(f.parties.dungeonSync().snapshot(f.partySerial).memberVitals().containsKey(1),
        "PartyDungeonSync preserved Alice in active run memberVitals");
    check(memberIdsOf(afterKick).equals(List.of(1, 2, 3)),
        "Alice slot preserved in members while Dave removed");
    check(f.parties.dungeonSync().disconnectedMembers(f.partySerial).containsKey(1),
        "Alice preserved in disconnectedMembers for grace rejoin");
    check(f.rxOps.getOrDefault(2, List.of()).contains(PartyModels.OP_S2C_SET_LEADER),
        "OP_S2C_SET_LEADER broadcast to online members");

    // Within 120s grace, Alice reconnects and rejoins the active run seamlessly.
    f.advanceMs(45_000L);
    Session aliceReconnected = makeSession(f.sessions, 1, "Alice", "TownA");
    var rejoin = f.parties.tryRejoinActiveRun(aliceReconnected);
    check(rejoin.rejoined() && rejoin.run() != null,
        "original leader Alice rejoined active run within 120s grace");
    check(rejoin.party().leaderCharId() == 2, "Bob remains leader after Alice rejoined");
    check(!f.parties.dungeonSync().disconnectedMembers(f.partySerial).containsKey(1),
        "Alice cleared from disconnectedMembers after rejoin");
  }

  private static void testConfigurableOfflineLeaderHandoverThreshold() {
    FourPlayerFixture f = makeFourPlayerActiveRun();
    f.parties.setOfflineLeaderHandoverMs(15_000L);
    check(f.parties.offlineLeaderHandoverMs() == 15_000L, "configured 15s handover threshold");

    dropSession(f.sessions, f.alice);
    f.parties.onDisconnect(f.alice);
    f.rxOps.values().forEach(List::clear);

    // At 5s (< 15s): leader remains Alice.
    f.advanceMs(5_000L);
    check(f.parties.tickMaintenance() == 0, "no handover before 15s threshold");
    check(f.parties.setLootRule(f.bob, LootRule.ROUND_ROBIN).status() == Status.LEADER_ONLY,
        "Bob rejected with LEADER_ONLY before threshold");

    // At 15s (>= 15s, still well within 120s grace): tickMaintenance hands over to Bob.
    f.advanceMs(10_000L);
    check(f.parties.tickMaintenance() > 0, "tickMaintenance handed over leadership at 15s");
    check(f.parties.getPartyInfo(f.partySerial).leaderCharId() == 2, "Bob promoted at 15s");
    check(f.rxOps.getOrDefault(2, List.of()).contains(PartyModels.OP_S2C_SET_LEADER),
        "OP_S2C_SET_LEADER broadcast by tickMaintenance");
    var lootRes = f.parties.setLootRule(f.bob, LootRule.ROUND_ROBIN);
    check(lootRes.status() == Status.INVALID_STATE && "RUN_IN_PROGRESS".equals(lootRes.message()),
        "setLootRule during active run must pass LEADER_ONLY and hit RUN_IN_PROGRESS lock, got: " + lootRes);
    var transferRes = f.parties.transferLeader(f.bob, "Carol");
    check(transferRes.status() == Status.OK && transferRes.party().leaderCharId() == 3,
        "Bob can execute allowed in-run leader privilege after threshold handover, got: " + transferRes);

    // Alice still rejoins at 40s (within 120s grace).
    f.advanceMs(25_000L);
    Session aliceReconnected = makeSession(f.sessions, 1, "Alice", "TownA");
    check(f.parties.tryRejoinActiveRun(aliceReconnected).rejoined(),
        "Alice still rejoins active run within 120s grace after threshold handover");
  }

  private static void testTickMaintenanceAbortsAllExpiredPartyOutsideLock() {
    FourPlayerFixture f = makeFourPlayerActiveRun();
    AtomicBoolean abortedOutsideLock = new AtomicBoolean(false);
    f.parties.dungeonSync().setListener(new PartyDungeonSync.DungeonEventListener() {
      @Override
      public void onRunAborted(PartyDungeonSync.RunSnapshot run, String reason) {
        try {
          CompletableFuture.supplyAsync(() -> f.parties.getPartyInfo(f.partySerial))
              .get(2, TimeUnit.SECONDS);
          abortedOutsideLock.set(true);
        } catch (Exception e) {
          throw new AssertionError("Lock held during tickMaintenance onRunAborted callback", e);
        }
      }
    });

    // Drop 3 members into grace while Carol stays online, then drop Carol after grace check.
    dropSession(f.sessions, f.dave);
    f.parties.onDisconnect(f.dave);
    dropSession(f.sessions, f.bob);
    f.parties.onDisconnect(f.bob);
    dropSession(f.sessions, f.alice);
    f.parties.onDisconnect(f.alice);
    // Drop Carol's session directly without onDisconnect so she is inactive when tickMaintenance runs.
    dropSession(f.sessions, f.carol);

    f.advanceMs(GRACE_MS + 1_000L);
    int maintained = f.parties.tickMaintenance();
    check(maintained > 0, "tickMaintenance cleaned up empty/expired party");
    check(f.parties.getPartyInfo(f.partySerial) == null, "party dissolved by tickMaintenance");
    check(!f.parties.dungeonSync().hasActiveRun(f.partySerial), "active run aborted");
    check(abortedOutsideLock.get(), "onRunAborted fired outside PartyState lock");
  }

  private static void testTryCompleteEnterWaitingUsesPickNextLeader() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Integer>> rxOps = new HashMap<>();
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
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
        GRACE_MS,
        clockNs::get,
        () -> clockNs.get() / 1_000_000L);
    Session alice = makeSession(sm, 1, "Alice", "TownA");
    Session bob = makeSession(sm, 2, "Bob", "TownA");
    Session carol = makeSession(sm, 3, "Carol", "TownA");
    int serial = parties.createParty(alice, "WaitRoom", "TownA", 101, "TownA", 1, 4, "", true)
        .party().partySerial();
    check(parties.invite(alice, "Bob").status() == Status.OK, "invite Bob");
    check(parties.respondInvite(bob, 0).status() == Status.OK, "Bob accept");
    check(parties.invite(alice, "Carol").status() == Status.OK, "invite Carol");
    check(parties.respondInvite(carol, 0).status() == Status.OK, "Carol accept");
    check(parties.setReady(alice, true).status() == Status.OK, "Alice ready");
    check(parties.startEnterWaiting(alice, 1).status() == Status.NOT_READY, "party enterWaiting");
    rxOps.values().forEach(List::clear);

    // Drop leader Alice while Bob and Carol remain online; Carol sets ready -> triggers tryCompleteEnterWaitingLocked.
    dropSession(sm, alice);
    check(parties.setReady(carol, true).status() == Status.OK, "Carol setReady");
    PartySnapshot snap = parties.getPartyInfo(serial);
    check(snap != null && snap.leaderCharId() == 2,
        "tryCompleteEnterWaitingLocked promoted online member Bob via pickNextLeaderLocked");
    check(rxOps.getOrDefault(2, List.of()).contains(PartyModels.OP_S2C_SET_LEADER),
        "OP_S2C_SET_LEADER broadcast after enter-waiting leader handover");
  }

  public static void main(String[] args) {
    testTickMaintenancePurgesExpiredGhostMember();
    testActiveRunOfflineLeaderHandoverPreservesRejoinGrace();
    testConfigurableOfflineLeaderHandoverThreshold();
    testTickMaintenanceAbortsAllExpiredPartyOutsideLock();
    testTryCompleteEnterWaitingUsesPickNextLeader();
    System.out.println("PASS: L139OfflineLeaderAndMaintenanceTest (all 5 cases)");
  }
}
