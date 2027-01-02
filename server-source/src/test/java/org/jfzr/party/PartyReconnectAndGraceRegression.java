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
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.feature.room.RoomInviteLobbyService;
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
    dropSession(f.sessions, f.bob);
    f.parties.onDisconnect(f.bob);
    check(f.parties.dungeonSync().disconnectedMembers(f.partySerial).containsKey(2),
        "Bob recorded in disconnectedMembers");

    // t=30s: Bob reconnects with new session (playerSerial=202) WITHOUT calling tryRejoinActiveRun.
    advanceSeconds(f, 30);
    makeSession(f.sessions, 2, 202, "Bob", "Dungeon_Stage_B");

    // t=125s (>120s grace): getPartyInfo & getMyPartyInfo self-heal Bob instead of kicking him.
    advanceSeconds(f, 95);
    var partyInfo = f.parties.getPartyInfo(f.partySerial);
    check(partyInfo != null && partyInfo.members().size() == 2,
        "online reconnected Bob kept in party past 120s");
    MemberSnapshot bobSnap = findMember(partyInfo, 2);
    check(bobSnap != null && bobSnap.actorSerial() == 202,
        "Bob actorSerial updated to 202 via self-healing");
    check("Dungeon_Stage_B".equals(bobSnap.villageId()),
        "Bob villageId updated to Dungeon_Stage_B");
    check(f.parties.dungeonSync().disconnectedMembers(f.partySerial).isEmpty(),
        "PartyDungeonSync disconnectedMembers cleared after self-heal");

    var myParty = f.parties.getMyPartyInfo(2);
    check(myParty != null && myParty.members().size() == 2,
        "getMyPartyInfo returns intact 2-member party for Bob");
  }

  private static void testTryRejoinRefreshesActorSerialAndRejectsExpired() {
    Fixture f = makeActiveTwoMemberRun();
    dropSession(f.sessions, f.bob);
    f.parties.onDisconnect(f.bob);

    // Within grace period: tryRejoinActiveRun succeeds and refreshes actorSerial to 999.
    advanceSeconds(f, 30);
    Session bobReconnected = makeSession(f.sessions, 2, 999, "Bob", "Dungeon_Stage_C");
    var rejoin = f.parties.tryRejoinActiveRun(bobReconnected);
    check(rejoin.rejoined() && rejoin.party() != null, "Bob rejoined within grace");
    MemberSnapshot bobSnap = findMember(rejoin.party(), 2);
    check(bobSnap != null && bobSnap.actorSerial() == 999,
        "tryRejoinActiveRun refreshed Bob actorSerial to 999");
    check("Dungeon_Stage_C".equals(bobSnap.villageId()),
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
    dropSession(f.sessions, f.bob);
    f.parties.onDisconnect(f.bob);
    f.rxOps.values().forEach(List::clear);

    advanceSeconds(f, 30);
    Session bobNew = makeSession(f.sessions, 2, 303, "Bob", "Dungeon_Stage_D");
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

  private static void testProfileReadDoesNotCrossReformedParty() {
    SessionManager sessions = new SessionManager();
    Session alice = makeSession(sessions, 1, 101, "Alice", "TownA");
    AtomicInteger level = new AtomicInteger(14);
    AtomicBoolean holdNext = new AtomicBoolean();
    CompletableFuture<Void> entered = new CompletableFuture<>();
    CompletableFuture<Void> release = new CompletableFuture<>();
    try (var parties = new PartyRuntimeService(sessions, new RoomInviteLobbyService(), stage -> true,
        (peer, packet) -> {}, session -> {
          int atRead = level.get();
          if (holdNext.compareAndSet(true, false)) {
            entered.complete(null);
            release.orTimeout(6, TimeUnit.SECONDS).join();
          }
          return new PartyModels.MemberProfile("Alice", 1, atRead, 100, 100, 50, 50, 0, 0, 0, 0, 0, false);
        })) {
      var first = parties.createParty(alice, "First", "TownA", 101, "TownA", 2, 4, "", false);
      check(first.status() == Status.OK && first.party().members().getFirst().level() == 14, "initial party profile");
      holdNext.set(true);
      var pending = CompletableFuture.supplyAsync(() -> parties.getMyPartyInfo(alice.characterId()));
      try {
        entered.orTimeout(6, TimeUnit.SECONDS).join();
        check(parties.disbandParty(alice).status() == Status.OK, "old party removed during lookup");
        level.set(84);
        var next = parties.createParty(alice, "Second", "TownA", 101, "TownA", 2, 4, "", false);
        check(next.status() == Status.OK && next.party().members().getFirst().level() == 84, "replacement profile");
        release.complete(null);
        var read = pending.orTimeout(6, TimeUnit.SECONDS).join();
        check(read.partySerial() == next.party().partySerial(), "returns the current party");
        check(read.members().getFirst().level() == 84, "a stale profile cannot overwrite the reformed party");
        check(parties.getPartyInfo(first.party().partySerial()) == null, "removed serial stays absent");
      } finally {
        release.complete(null);
      }
    } finally {
      dropSession(sessions, alice);
    }
  }

  private static void testPublishedDungeonSnapshotsStayFrozen() {
    Fixture group = makeActiveTwoMemberRun();
    PartyDungeonSync runs = group.parties.dungeonSync();
    var wave = runs.advanceWave(group.partySerial, 2, Map.of(701, 80L, 702, 150L));
    var first = runs.assignDrop(group.partySerial, "chest-1", "OldItem", 1, group.alice.characterId());
    var dropped = runs.snapshot(group.partySerial);
    runs.applyMonsterDamage(group.partySerial, 701, 20, group.alice.characterId());
    var wounded = runs.snapshot(group.partySerial);
    runs.syncMemberVitals(group.partySerial, group.bob.characterId(), 20, 500, 5, 50);
    var newVitals = runs.snapshot(group.partySerial);
    runs.removeMemberFromActiveRun(group.partySerial, group.bob.characterId());
    runs.advanceWave(group.partySerial, 3, Map.of(703, 91L));
    var repeated = runs.assignDrop(group.partySerial, "chest-1", "OtherItem", 99, group.alice.characterId());
    var current = runs.snapshot(group.partySerial);
    check(wave.monsters().get(701).hp() == 80 && wave.drops().isEmpty(), "published wave retained");
    check(dropped.monsters().get(701).hp() == 80 && dropped.drops().equals(List.of(first)),
        "old drops and monster HP survive later updates");
    check(wounded.monsters().get(701).hp() == 60 && wounded.memberVitals().get(2).maxHp() != 500,
        "previous vitals unchanged after a new observation");
    check(newVitals.memberVitals().get(2).maxHp() == 500 && newVitals.memberVitals().size() == 2,
        "departing member remains visible only in old snapshots");
    check(current.memberVitals().size() == 1 && current.monsters().keySet().equals(Set.of(703)),
        "current wave and active membership visible");
    check(repeated.equals(first) && current.drops().equals(List.of(first)), "repeat does not republish a drop");
  }

  public static void main(String[] args) {
    testPublishedDungeonSnapshotsStayFrozen();
    testProfileReadDoesNotCrossReformedParty();
    testOnlineReconnectSurvivesPastGracePeriod();
    testTryRejoinRefreshesActorSerialAndRejectsExpired();
    testUpstreamPacketAutoRejoinsActiveRun();
    testLastOnlineMemberLeaveDisbandsAllDisconnectedParty();
    testAllMembersDisconnectTriggersOnRunAbortedOutsideLock();
    testOfflineLeaderReconcileDisbandsAllDisconnectedParty();
    System.out.println("PASS: PartyReconnectAndGraceRegression (all 8 cases)");
  }
}
