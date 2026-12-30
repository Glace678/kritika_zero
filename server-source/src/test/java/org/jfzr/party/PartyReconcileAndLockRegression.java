// 【模块职责】验证组队僵尸活跃副本自动对账、四项队长入口离线接管及 createParty 锁外发包契约。
// 【上游入口与下游输出】独立 main 入口驱动 PartyRuntimeService 与 PartyDungeonSync；断言状态与广播帧。
// 【线程模型与不变量】注入确定性时钟推进 TTL；在 sink 回调内跨线程读校验不持有 PartyState 锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改组队对账或锁边界后须同时回归本用例与 PhaseCMultiplayerRegression。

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
import org.jfzr.party.PartyModels.Status;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class PartyReconcileAndLockRegression {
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
    s.channel().close().syncUninterruptibly();
    sm.remove(s);
  }

  private record Fixture(
      SessionManager sessions,
      PartyRuntimeService parties,
      Map<Integer, List<Integer>> rxOps,
      AtomicLong clockNs,
      Session alice,
      Session bob,
      Session carol,
      int partySerial) {}

  private static Fixture makeTwoMemberParty(boolean autoAccept) {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Integer>> rxOps = new HashMap<>();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    PartyRuntimeService parties = new PartyRuntimeService(
        sm,
        new RoomInviteLobbyService(),
        st -> true,
        (peer, pkt) -> rxOps.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt.opcode()),
        clock::get);
    Session alice = makeSession(sm, 1, "Alice", "TownA");
    Session bob = makeSession(sm, 2, "Bob", "TownA");
    Session carol = makeSession(sm, 3, "Carol", "TownA");
    var created = parties.createParty(alice, "Raid", "TownA", 101, "TownA", 2, 4, "", autoAccept);
    check(created.status() == Status.OK, "create party ok");
    check(parties.invite(alice, "Bob").status() == Status.OK, "invite Bob ok");
    check(parties.respondInvite(bob, 0).status() == Status.OK, "Bob accept ok");
    rxOps.values().forEach(List::clear);
    return new Fixture(sm, parties, rxOps, clock, alice, bob, carol, created.party().partySerial());
  }

  private static void launchRun(Fixture f) {
    check(f.parties.setReady(f.alice, true).status() == Status.OK, "Alice ready");
    check(f.parties.setReady(f.bob, true).status() == Status.OK, "Bob ready");
    check(f.parties.startEnterWaiting(f.alice, 1).status() == Status.OK, "launch run ok");
    check(f.parties.dungeonSync().hasActiveRun(f.partySerial), "active run registered");
  }

  private static void testReturnToTownReconcilesActiveRun() {
    Fixture f = makeTwoMemberParty(false);
    List<String> completedRuns = new ArrayList<>();
    f.parties.dungeonSync().setListener(new PartyDungeonSync.DungeonEventListener() {
      @Override
      public void onRunCompleted(PartyDungeonSync.RunSnapshot run) {
        completedRuns.add(run.runId());
      }
    });

    // 1) Launch run, enter dungeon, verify RUN_IN_PROGRESS guard holds while inside.
    launchRun(f);
    String firstRunId = f.parties.dungeonSync().snapshot(f.partySerial).runId();
    f.alice.dungeonRunId("dng-run-1");
    f.alice.villageEntry(false);
    f.bob.dungeonRunId("dng-run-1");
    f.bob.villageEntry(false);

    check(f.parties.invite(f.alice, "Carol").status() == Status.INVALID_STATE,
        "invite blocked while in dungeon");
    check(f.parties.changePartyInfo(f.alice, f.partySerial, "NewTitle", "TownA", 101, 2, 4, "", false)
        .status() == Status.INVALID_STATE, "changePartyInfo blocked while in dungeon");
    check(f.parties.startEnterWaiting(f.alice, 1).status() == Status.INVALID_STATE,
        "startEnterWaiting blocked while in dungeon");
    check(completedRuns.isEmpty(), "run not completed while members in dungeon");

    // 2) Return all members to town -> invite auto-reconciles and succeeds.
    f.alice.dungeonRunId(null);
    f.alice.villageEntry(true);
    f.bob.dungeonRunId(null);
    f.bob.villageEntry(true);

    check(f.parties.invite(f.alice, "Carol").status() == Status.OK,
        "invite auto-reconciles zombie run after return to town");
    check(completedRuns.size() == 1 && firstRunId.equals(completedRuns.get(0)),
        "onRunCompleted fired once for first run");
    check(!f.parties.dungeonSync().hasActiveRun(f.partySerial), "first run marked completed");

    // 3) Re-launch, enter dungeon, return to town -> changePartyInfo & startEnterWaiting succeed.
    launchRun(f);
    f.alice.dungeonRunId("dng-run-2");
    f.alice.villageEntry(false);
    f.parties.syncMemberInfo(f.alice, 900, 1000, 400, 500, 10, 1);
    check(f.parties.dungeonSync().hasActiveRun(f.partySerial), "second run active while Alice in dungeon");

    f.alice.dungeonRunId(null);
    f.alice.villageEntry(true);
    check(f.parties.changePartyInfo(f.alice, f.partySerial, "Updated", "TownA", 101, 3, 4, "", false)
        .status() == Status.OK, "changePartyInfo auto-reconciles after return to town");
    check(completedRuns.size() == 2, "onRunCompleted fired for second run");

    check(f.parties.setReady(f.alice, true).status() == Status.OK, "Alice ready for 3rd run");
    check(f.parties.setReady(f.bob, true).status() == Status.OK, "Bob ready for 3rd run");
    check(f.parties.startEnterWaiting(f.alice, 2).status() == Status.OK,
        "startEnterWaiting succeeds after auto-reconcile");
    check(f.parties.dungeonSync().hasActiveRun(f.partySerial), "3rd run active");

    // 4) Non-dungeonRunId stage departure + return via syncMemberInfo also reconciles.
    f.alice.villageEntry(false);
    f.alice.currentStage("Dungeon_Stage_1");
    f.parties.syncMemberInfo(f.alice, 800, 1000, 350, 500, 10, 1);
    check(f.parties.dungeonSync().hasActiveRun(f.partySerial), "3rd run active after stage departure");

    f.alice.villageEntry(true);
    f.alice.currentStage("TownA");
    f.parties.syncMemberInfo(f.alice, 1000, 1000, 500, 500, 10, 1);
    check(!f.parties.dungeonSync().hasActiveRun(f.partySerial), "3rd run closed on return via syncMemberInfo");
    check(completedRuns.size() == 3, "onRunCompleted fired for 3rd run");
  }

  private static void testJoinAndRespondInviteReconcileActiveRun() {
    Fixture f = makeTwoMemberParty(false);
    launchRun(f);
    check(f.parties.requestJoinParty(f.carol, "Alice", "").status() == Status.INVALID_STATE,
        "requestJoinParty blocked while fresh run active");
    f.clockNs.addAndGet(PartyModels.STALE_RUN_TTL_NS);
    check(f.parties.requestJoinParty(f.carol, "Alice", "").status() == Status.OK,
        "requestJoinParty auto-reconciles stale run");
    check(!f.parties.dungeonSync().hasActiveRun(f.partySerial), "run closed by requestJoinParty");

    // Re-launch, enter dungeon & return to town within JOIN_REQUEST_TTL_NS -> acceptJoinParty reconciles.
    launchRun(f);
    f.alice.dungeonRunId("dng-run-join");
    f.alice.villageEntry(false);
    f.parties.syncMemberInfo(f.alice, 900, 1000, 400, 500, 10, 1);
    f.alice.dungeonRunId(null);
    f.alice.villageEntry(true);
    check(f.parties.acceptJoinParty(f.alice, "Carol", true).status() == Status.OK,
        "acceptJoinParty auto-reconciles run after return to town");
    check(!f.parties.dungeonSync().hasActiveRun(f.partySerial), "run closed by acceptJoinParty");
    check(f.parties.getPartyInfo(f.partySerial).members().size() == 3, "Carol joined via acceptJoinParty");

    // Verify respondInvite also auto-reconciles run after return to town within INVITE_TTL_NS.
    Fixture f3 = makeTwoMemberParty(false);
    check(f3.parties.invite(f3.alice, "Carol").status() == Status.OK, "invite Carol in f3");
    launchRun(f3);
    f3.alice.dungeonRunId("dng-run-f3");
    f3.alice.villageEntry(false);
    f3.parties.syncMemberInfo(f3.alice, 900, 1000, 400, 500, 10, 1);
    f3.alice.dungeonRunId(null);
    f3.alice.villageEntry(true);
    check(f3.parties.respondInvite(f3.carol, 0).status() == Status.OK,
        "respondInvite auto-reconciles run after return to town");
    check(!f3.parties.dungeonSync().hasActiveRun(f3.partySerial), "run closed by respondInvite");
  }

  private static void testStaleRunTtlAutoReconcile() {
    Fixture f = makeTwoMemberParty(false);
    List<String> completedRuns = new ArrayList<>();
    f.parties.dungeonSync().setListener(new PartyDungeonSync.DungeonEventListener() {
      @Override
      public void onRunCompleted(PartyDungeonSync.RunSnapshot run) {
        completedRuns.add(run.runId());
      }
    });

    launchRun(f);
    String runId = f.parties.dungeonSync().snapshot(f.partySerial).runId();

    // Advance half TTL and bump activity via advanceWave -> still guarded.
    f.clockNs.addAndGet(PartyModels.STALE_RUN_TTL_NS / 2);
    check(f.parties.dungeonSync().advanceWave(f.partySerial, 2, Map.of(9001, 500L)) != null,
        "advanceWave refreshes lastActivityNs");
    f.clockNs.addAndGet(PartyModels.STALE_RUN_TTL_NS - 1L);
    check(f.parties.startEnterWaiting(f.alice, 1).status() == Status.INVALID_STATE,
        "run still active just before STALE_RUN_TTL_NS");
    check(completedRuns.isEmpty(), "no premature completion before TTL");

    // Cross STALE_RUN_TTL_NS with no active dungeon sessions -> auto-reconciles & fires onRunCompleted.
    f.clockNs.addAndGet(1L);
    check(f.parties.setReady(f.alice, true).status() == Status.OK, "Alice ready after TTL");
    check(f.parties.setReady(f.bob, true).status() == Status.OK, "Bob ready after TTL");
    check(f.parties.startEnterWaiting(f.alice, 2).status() == Status.OK,
        "startEnterWaiting auto-reconciles stale zombie run after TTL");
    check(completedRuns.size() == 1 && runId.equals(completedRuns.get(0)),
        "onRunCompleted fired for stale zombie run");
    String newRunId = f.parties.dungeonSync().snapshot(f.partySerial).runId();
    check(!runId.equals(newRunId), "fresh run created after stale run auto-closed");
  }

  private static void testOfflineLeaderTakeoverCancelEnterWaiting() {
    Fixture f = makeTwoMemberParty(false);
    check(f.parties.setReady(f.alice, true).status() == Status.OK, "Alice ready");
    check(f.parties.startEnterWaiting(f.alice, 1).status() == Status.NOT_READY, "party enterWaiting");
    f.rxOps.values().forEach(List::clear);

    dropSession(f.sessions, f.alice);
    var res = f.parties.cancelEnterWaiting(f.bob);
    check(res.status() == Status.OK, "Bob took over and cancelled enterWaiting");
    check(f.parties.getPartyInfo(f.partySerial).leaderCharId() == f.bob.characterId(),
        "Bob is now leader after cancelEnterWaiting");
    check(f.rxOps.getOrDefault(f.bob.characterId(), List.of()).contains(PartyModels.OP_S2C_SET_LEADER),
        "OP_S2C_SET_LEADER broadcast on cancelEnterWaiting takeover");
    check(f.rxOps.getOrDefault(f.bob.characterId(), List.of()).contains(PartyModels.OP_S2C_CANCEL_ENTER_WAITING),
        "OP_S2C_CANCEL_ENTER_WAITING broadcast");

    // Also verify NOT_WAITING still broadcasts leader takeover when leader is offline.
    Fixture f2 = makeTwoMemberParty(false);
    dropSession(f2.sessions, f2.alice);
    var notWaiting = f2.parties.cancelEnterWaiting(f2.bob);
    check(notWaiting.status() == Status.INVALID_STATE && "NOT_WAITING".equals(notWaiting.message()),
        "Bob receives NOT_WAITING after takeover when not waiting");
    check(f2.rxOps.getOrDefault(f2.bob.characterId(), List.of()).contains(PartyModels.OP_S2C_SET_LEADER),
        "OP_S2C_SET_LEADER still broadcast even on NOT_WAITING");
  }

  private static void testOfflineLeaderTakeoverAcceptJoin() {
    Fixture f = makeTwoMemberParty(false);
    check(f.parties.requestJoinParty(f.carol, "Alice", "").status() == Status.OK,
        "Carol requested join");
    f.rxOps.values().forEach(List::clear);

    dropSession(f.sessions, f.alice);
    var res = f.parties.acceptJoinParty(f.bob, "Carol", true);
    check(res.status() == Status.OK && res.code() == 0, "Bob took over and accepted Carol");
    var snap = f.parties.getPartyInfo(f.partySerial);
    check(snap.leaderCharId() == f.bob.characterId(), "Bob is leader after acceptJoinParty");
    check(snap.members().stream().anyMatch(m -> m.characterId() == f.carol.characterId()),
        "Carol joined party");
    check(f.rxOps.getOrDefault(f.bob.characterId(), List.of()).contains(PartyModels.OP_S2C_SET_LEADER),
        "OP_S2C_SET_LEADER broadcast on acceptJoinParty takeover");
  }

  private static void testOfflineLeaderTakeoverSetLootRule() {
    Fixture f = makeTwoMemberParty(false);
    dropSession(f.sessions, f.alice);

    var res = f.parties.setLootRule(f.bob, LootRule.ROUND_ROBIN);
    check(res.status() == Status.OK, "Bob took over and updated loot rule");
    var snap = f.parties.getPartyInfo(f.partySerial);
    check(snap.leaderCharId() == f.bob.characterId() && snap.lootRule() == LootRule.ROUND_ROBIN,
        "Bob is leader and loot rule is ROUND_ROBIN");
    check(f.rxOps.getOrDefault(f.bob.characterId(), List.of()).contains(PartyModels.OP_S2C_SET_LEADER),
        "OP_S2C_SET_LEADER broadcast on setLootRule takeover");
  }

  private static void testOfflineLeaderTakeoverDisbandParty() {
    Fixture f = makeTwoMemberParty(false);
    dropSession(f.sessions, f.alice);

    var res = f.parties.disbandParty(f.bob);
    check(res.status() == Status.OK, "Bob took over and disbanded party");
    check(f.parties.getPartyInfo(f.partySerial) == null, "party removed after disband");
    check(f.rxOps.getOrDefault(f.bob.characterId(), List.of()).contains(PartyModels.OP_S2C_SET_LEADER),
        "OP_S2C_SET_LEADER broadcast on disbandParty takeover");
    check(f.rxOps.getOrDefault(f.bob.characterId(), List.of()).contains(PartyModels.OP_S2C_LEAVE),
        "OP_S2C_LEAVE broadcast on disbandParty");
  }

  private static void testCreatePartyDoesNotHoldLockDuringEmitBlock() {
    SessionManager sm = new SessionManager();
    Session alice = makeSession(sm, 1, "Alice", "TownA");
    PartyRuntimeService[] holder = new PartyRuntimeService[1];
    AtomicBoolean duplicateCallbackChecked = new AtomicBoolean(false);
    AtomicBoolean checkAlreadyInParty = new AtomicBoolean(false);

    PartyRuntimeService parties = new PartyRuntimeService(
        sm,
        new RoomInviteLobbyService(),
        st -> true,
        (peer, pkt) -> {
          if (checkAlreadyInParty.get() && pkt.opcode() == PartyModels.OP_S2C_CREATE_PARTY_RESULT) {
            try {
              var snap = CompletableFuture
                  .supplyAsync(() -> holder[0].getMyPartyInfo(alice.characterId()))
                  .get(2, TimeUnit.SECONDS);
              check(snap != null && snap.leaderCharId() == alice.characterId(),
                  "concurrent state read succeeded during ALREADY_IN_PARTY emitBlock");
              duplicateCallbackChecked.set(true);
            } catch (Exception e) {
              throw new AssertionError("Lock held during createParty emitBlock (deadlock/timeout)", e);
            }
          }
        });
    holder[0] = parties;

    check(parties.createParty(alice, "P1", "TownA", 1, "TownA", 1, 4, "", false).status() == Status.OK,
        "first createParty ok");
    checkAlreadyInParty.set(true);
    var dup = parties.createParty(alice, "P2", "TownA", 1, "TownA", 1, 4, "", false);
    check(dup.status() == Status.ALREADY_IN_PARTY && dup.code() == 1,
        "duplicate createParty returned ALREADY_IN_PARTY");
    check(duplicateCallbackChecked.get(), "sink callback verified lock-free execution");
  }

  public static void main(String[] args) {
    testReturnToTownReconcilesActiveRun();
    testJoinAndRespondInviteReconcileActiveRun();
    testStaleRunTtlAutoReconcile();
    testOfflineLeaderTakeoverCancelEnterWaiting();
    testOfflineLeaderTakeoverAcceptJoin();
    testOfflineLeaderTakeoverSetLootRule();
    testOfflineLeaderTakeoverDisbandParty();
    testCreatePartyDoesNotHoldLockDuringEmitBlock();
    System.out.println("PASS: PartyReconcileAndLockRegression (all 8 cases)");
  }
}
