// 【模块职责】验证组队僵尸活跃副本自动对账、四项队长入口离线接管及 createParty 锁外发包契约。
// 【上游入口与下游输出】独立 main 入口驱动 PartyRuntimeService 与 PartyDungeonSync；断言状态与广播帧。
// 【线程模型与不变量】注入确定性时钟推进 TTL；在 sink 回调内跨线程读校验不持有 PartyState 锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改组队对账或锁边界后须同时回归本用例与 PhaseCMultiplayerRegression。

package org.jfzr.party;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyModels.LootRule;
import org.jfzr.party.PartyModels.MemberProfile;
import org.jfzr.party.PartyModels.MemberSnapshot;
import org.jfzr.party.PartyModels.Status;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageReferences;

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

  private static StageReferences.Maze makeSampleMazeConfig() {
    Map<Integer, ParallelMazeRules.Step> levels = new LinkedHashMap<>();
    levels.put(1, new ParallelMazeRules.Step(70, 1000, "Boss_1", 1000L, 0L, Map.of(), Map.of()));
    levels.put(2, new ParallelMazeRules.Step(70, 2000, "Boss_2", 5000L, 0L, Map.of(), Map.of()));
    Map<Integer, ParallelMazeRules.Kind> kinds = new LinkedHashMap<>();
    kinds.put(1, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(1, 2), 101));
    Map<String, ParallelMazeRules.Rank> ranks = new LinkedHashMap<>();
    ranks.put("NORMAL", new ParallelMazeRules.Rank(
        "NORMAL", 10, 100, new ParallelMazeRules.Range(1, 1), 1.0, "Bundle_N", null, Map.of()));
    ParallelMazeRules rules = new ParallelMazeRules(
        levels, kinds, ranks,
        new ParallelMazeRules.Range(20, 30),
        new ParallelMazeRules.Range(1, 2),
        5.0,
        List.of("BUFF_ATK_UP"),
        0.5, 1, 1, 50, 20, 500);
    StageReferences.Branch branch = new StageReferences.Branch(
        "MazeCandidate_A", "BossSector", List.of("Sector_A1"), Set.of());
    return new StageReferences.Maze(
        "ParallelMaze_Stage", 600, 100, List.of(branch), Set.of(1, 2), rules);
  }

  private static void testChangePartyInfoBlockedDuringEnterWaitingAndRecoveredAfterTimeout() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
    Map<Integer, String> stageHashToId = Map.of(
        20001, "NormalDungeon_01",
        30001, "ParallelMaze_Stage");
    PartyRuntimeService parties = new PartyRuntimeService(
        sm,
        new RoomInviteLobbyService(),
        st -> true,
        (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
        null,
        stageHashToId,
        makeSampleMazeConfig(),
        null,
        s -> new PartyRuntimeService.MemberMazeEligibility(1_000L, 1),
        PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS,
        clockNs::get,
        System::currentTimeMillis);

    Session alice = makeSession(sm, 1, "Alice", "TownA");
    Session bob = makeSession(sm, 2, "Bob", "TownA");
    int serial = parties.createParty(alice, "NormalRun", "TownA", 20001, "NormalDungeon_01", 1, 4, "", false)
        .party().partySerial();
    check(parties.invite(alice, "Bob").status() == Status.OK, "invite Bob ok");
    check(parties.respondInvite(bob, 0).status() == Status.OK, "Bob accept ok");
    check(parties.setReady(alice, true).status() == Status.OK, "Alice ready");
    check(parties.startEnterWaiting(alice, 0).status() == Status.NOT_READY, "party enters waiting state");
    rx.clear();

    // Attempt to switch to ParallelMaze_Stage while enterWaiting is active -> must be blocked.
    var blocked = parties.changePartyInfo(alice, serial, "MazeBypass", "TownA", 30001, 2, 4, "", false);
    check(blocked.status() == Status.INVALID_STATE
        && blocked.code() == 9
        && "ENTER_WAITING".equals(blocked.message()),
        "changePartyInfo blocked with ENTER_WAITING(9) during active enterWaiting");
    check(rx.getOrDefault(1, List.of()).stream()
        .anyMatch(p -> p.opcode() == PartyModels.OP_S2C_CHANGE_PARTY_INFO_RESULT),
        "leader received 0x8175 block result on changePartyInfo during enterWaiting");
    var snapDuringWait = parties.getPartyInfo(serial);
    check("NormalDungeon_01".equals(snapDuringWait.stageId()) && snapDuringWait.stageHash() == 20001
        && snapDuringWait.difficulty() == 1 && snapDuringWait.enterWaiting(),
        "party stageId/stageHash/difficulty unchanged while enterWaiting");

    // Advance clock past ENTER_WAITING_TTL_NS -> timeout reconciles and changePartyInfo succeeds.
    rx.clear();
    clockNs.addAndGet(PartyModels.ENTER_WAITING_TTL_NS);
    var updated = parties.changePartyInfo(alice, serial, "MazeAfterTimeout", "TownA", 30001, 2, 4, "", false);
    check(updated.status() == Status.OK, "changePartyInfo succeeds after enterWaiting timeout");
    var snapAfter = parties.getPartyInfo(serial);
    check("ParallelMaze_Stage".equals(snapAfter.stageId()) && snapAfter.stageHash() == 30001
        && !snapAfter.enterWaiting(),
        "stageId updated and enterWaiting cleared after timeout");
    check(rx.getOrDefault(1, List.of()).stream()
        .anyMatch(p -> p.opcode() == PartyModels.OP_S2C_CANCEL_ENTER_WAITING && p.body().length == 0),
        "0x79B2 broadcast on enterWaiting timeout during changePartyInfo");
  }

  private static void testStartEnterWaitingDoesNotHoldLockDuringEligibilityLookup() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    PartyRuntimeService[] holder = new PartyRuntimeService[1];
    AtomicInteger eligibilityChecks = new AtomicInteger(0);
    AtomicBoolean concurrentReadSucceeded = new AtomicBoolean(false);
    AtomicLong alicePower = new AtomicLong(10_000L);

    PartyRuntimeService parties = new PartyRuntimeService(
        sm,
        new RoomInviteLobbyService(),
        st -> true,
        (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
        null,
        Map.of(30001, "ParallelMaze_Stage"),
        makeSampleMazeConfig(),
        null,
        session -> {
          eligibilityChecks.incrementAndGet();
          try {
            var snap = CompletableFuture
                .supplyAsync(() -> holder[0].getMyPartyInfo(session.characterId()))
                .get(2, TimeUnit.SECONDS);
            check(snap != null && "ParallelMaze_Stage".equals(snap.stageId()),
                "concurrent getMyPartyInfo succeeded while memberEligibility running");
            concurrentReadSucceeded.set(true);
          } catch (Exception e) {
            throw new AssertionError("synchronized(state) lock held during memberEligibility lookup", e);
          }
          long power = session.characterId() == 1 ? alicePower.get() : 10_000L;
          return new PartyRuntimeService.MemberMazeEligibility(power, 2);
        },
        PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS,
        System::nanoTime,
        System::currentTimeMillis);
    holder[0] = parties;

    Session alice = makeSession(sm, 1, "Alice", "TownA");
    Session bob = makeSession(sm, 2, "Bob", "TownA");
    int serial = parties.createParty(alice, "MazeLockFree", "TownA", 30001, "ParallelMaze_Stage", 1, 4, "", false)
        .party().partySerial();
    check(parties.invite(alice, "Bob").status() == Status.OK, "invite Bob ok");
    check(parties.respondInvite(bob, 0).status() == Status.OK, "Bob accept ok");
    check(parties.setReady(alice, true).status() == Status.OK, "Alice ready");
    check(parties.setReady(bob, true).status() == Status.OK, "Bob ready");

    // 1) Rejection path: verify lock-free lookup, zero 0xBF48, and 0-byte 0x79B2.
    alicePower.set(1_000L);
    rx.clear();
    var denied = parties.startEnterWaiting(alice, 2);
    check(denied.status() == Status.INVALID_STATE && denied.code() == 9,
        "low power maze entry denied");
    check(concurrentReadSucceeded.get() && eligibilityChecks.get() >= 2,
        "memberEligibility ran lock-free for party members");
    check(rx.getOrDefault(1, List.of()).stream()
        .noneMatch(p -> p.opcode() == PartyModels.OP_S2C_START_ENTER_WAITING),
        "zero 0xBF48 emitted on maze denial");
    check(rx.getOrDefault(1, List.of()).stream()
        .anyMatch(p -> p.opcode() == PartyModels.OP_S2C_CANCEL_ENTER_WAITING && p.body().length == 0),
        "0-byte 0x79B2 unicast to leader on maze denial");
    check(!parties.getPartyInfo(serial).enterWaiting(), "enterWaiting remains false on denial");

    // 2) Success path: raise power and verify lock-free lookup + valid 4-byte 0xBF48 + run launch.
    alicePower.set(10_000L);
    concurrentReadSucceeded.set(false);
    rx.clear();
    var ok = parties.startEnterWaiting(alice, 2);
    check(ok.status() == Status.OK, "eligible maze entry launched run");
    check(concurrentReadSucceeded.get(), "concurrent read succeeded on success path");
    check(rx.getOrDefault(1, List.of()).stream()
        .anyMatch(p -> p.opcode() == PartyModels.OP_S2C_START_ENTER_WAITING && p.body().length == 4),
        "4-byte 0xBF48 emitted on valid maze start");
  }

  private static void testExpiredEnterWaitingReconcilesOnKickLeaveAndRespondInvite() {
    // Subcase A: kick after ENTER_WAITING_TTL_NS reconciles timeout, broadcasts 0x79B2, and does NOT launch run.
    Fixture fKick = makeTwoMemberParty(false);
    check(fKick.parties.setReady(fKick.alice, true).status() == Status.OK, "Alice ready (kick)");
    check(fKick.parties.startEnterWaiting(fKick.alice, 0).status() == Status.NOT_READY, "waiting (kick)");
    fKick.rxOps.values().forEach(List::clear);
    fKick.clockNs.addAndGet(PartyModels.ENTER_WAITING_TTL_NS);
    var kicked = fKick.parties.kick(fKick.alice, "Bob");
    check(kicked.status() == Status.OK, "kick succeeds after timeout");
    check(!fKick.parties.dungeonSync().hasActiveRun(fKick.partySerial),
        "expired enterWaiting must NOT falsely launch run on kick");
    check(!fKick.parties.getPartyInfo(fKick.partySerial).enterWaiting(),
        "enterWaiting cleared after kick timeout reconcile");
    check(fKick.rxOps.getOrDefault(fKick.alice.characterId(), List.of())
        .contains(PartyModels.OP_S2C_CANCEL_ENTER_WAITING),
        "Alice received 0x79B2 on expired kick");
    check(fKick.rxOps.getOrDefault(fKick.bob.characterId(), List.of())
        .contains(PartyModels.OP_S2C_CANCEL_ENTER_WAITING),
        "Bob received 0x79B2 on expired kick");

    // Subcase B: leave after ENTER_WAITING_TTL_NS reconciles timeout, broadcasts 0x79B2, and does NOT launch run.
    Fixture fLeave = makeTwoMemberParty(false);
    check(fLeave.parties.setReady(fLeave.alice, true).status() == Status.OK, "Alice ready (leave)");
    check(fLeave.parties.startEnterWaiting(fLeave.alice, 0).status() == Status.NOT_READY, "waiting (leave)");
    fLeave.rxOps.values().forEach(List::clear);
    fLeave.clockNs.addAndGet(PartyModels.ENTER_WAITING_TTL_NS);
    var left = fLeave.parties.leave(fLeave.bob);
    check(left.status() == Status.OK, "Bob leave succeeds after timeout");
    check(!fLeave.parties.dungeonSync().hasActiveRun(fLeave.partySerial),
        "expired enterWaiting must NOT falsely launch run on leave");
    check(!fLeave.parties.getPartyInfo(fLeave.partySerial).enterWaiting(),
        "enterWaiting cleared after leave timeout reconcile");
    check(fLeave.rxOps.getOrDefault(fLeave.alice.characterId(), List.of())
        .contains(PartyModels.OP_S2C_CANCEL_ENTER_WAITING),
        "Alice received 0x79B2 on expired leave");
    check(fLeave.rxOps.getOrDefault(fLeave.bob.characterId(), List.of())
        .contains(PartyModels.OP_S2C_CANCEL_ENTER_WAITING),
        "Bob received 0x79B2 on expired leave");

    // Subcase C: respondInvite after ENTER_WAITING_TTL_NS reconciles timeout, broadcasts 0x79B2, and accepts Carol.
    Fixture fInvite = makeTwoMemberParty(false);
    check(fInvite.parties.setReady(fInvite.alice, true).status() == Status.OK, "Alice ready (invite)");
    check(fInvite.parties.startEnterWaiting(fInvite.alice, 0).status() == Status.NOT_READY, "waiting (invite)");
    fInvite.clockNs.addAndGet(10_000_000_000L);
    check(fInvite.parties.invite(fInvite.alice, "Carol").status() == Status.OK, "invite Carol during wait");
    fInvite.rxOps.values().forEach(List::clear);
    // Advance remaining 50s: enterWaiting hits 60s TTL while Carol's invite is only 50s old.
    fInvite.clockNs.addAndGet(PartyModels.ENTER_WAITING_TTL_NS - 10_000_000_000L);
    var accepted = fInvite.parties.respondInvite(fInvite.carol, 0);
    check(accepted.status() == Status.OK, "Carol respondInvite succeeds after enterWaiting timeout");
    var invSnap = fInvite.parties.getPartyInfo(fInvite.partySerial);
    check(!invSnap.enterWaiting() && invSnap.members().size() == 3,
        "enterWaiting cleared and Carol joined party");
    check(fInvite.rxOps.getOrDefault(fInvite.alice.characterId(), List.of())
        .contains(PartyModels.OP_S2C_CANCEL_ENTER_WAITING),
        "Alice received 0x79B2 on expired respondInvite");
  }

  private static Session makeSessionWithSerial(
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

  private static void verifyLockFreePartyRead(PartyRuntimeService parties, int serial) {
    try {
      CompletableFuture.supplyAsync(() -> parties.getPartyInfo(serial))
          .get(2, TimeUnit.SECONDS);
    } catch (Exception e) {
      throw new AssertionError("synchronized(state) lock held during run termination callback", e);
    }
  }

  private static Map<String, Integer> decodePartyInfoActorSerials(Packet pkt) {
    check(pkt != null && pkt.opcode() == PartyModels.OP_S2C_PARTY_INFO_RESULT,
        "expected OP_S2C_PARTY_INFO_RESULT packet");
    PacketReader r = new PacketReader(pkt.body());
    check(r.u16() == PartyModels.TAG_PARTY_INFO_FIELD, "party info field tag");
    check(r.u16() == PartyModels.TAG_PARTY_INFO_TYPE, "party info type tag");
    r.u32(); // partySerial
    PartyModels.readWString(r); // title
    PartyModels.readWString(r); // region
    PartyModels.readWString(r); // stageId
    PartyModels.readWString(r); // difficulty
    int count = (int) r.u32();
    r.u32(); // maxCount
    r.u8(); // isMyParty
    check(r.u16() == PartyModels.TAG_PARTY_MEMBERS_FIELD, "party members field tag");
    check(r.u16() == PartyModels.TAG_ARRAY_TYPE, "party members array tag");
    int arrCount = (int) r.u32();
    check(arrCount == count, "member array count matches");
    Map<String, Integer> serials = new LinkedHashMap<>();
    for (int i = 0; i < arrCount; i++) {
      r.u16(); // item_i hash
      check(r.u16() == PartyModels.TAG_PARTY_MEMBER_TYPE, "member element type tag");
      int actorSerial = (int) r.u32();
      String name = PartyModels.readWString(r);
      r.u32(); // classType
      r.u32(); // level
      r.u64(); // hp
      r.u64(); // maxHp
      r.u32(); // mp
      r.u32(); // maxMp
      r.u8(); // isLeader
      r.u8(); // ready
      PartyModels.readWString(r); // villageId
      serials.put(name, actorSerial);
    }
    return serials;
  }

  private static void testRefreshReconnectedCleansInDungeonAndDisconnectedMembers() {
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
    List<String> completedRuns = new ArrayList<>();
    AtomicBoolean lockFreeVerified = new AtomicBoolean(false);
    int[] serialHolder = new int[1];
    parties.setDungeonEventListener(new PartyDungeonSync.DungeonEventListener() {
      @Override
      public void onRunCompleted(PartyDungeonSync.RunSnapshot run) {
        verifyLockFreePartyRead(parties, serialHolder[0]);
        lockFreeVerified.set(true);
        completedRuns.add(run.runId());
      }
    });

    Session alice = makeSessionWithSerial(sm, 1, 101, "Alice", "TownA");
    Session bob = makeSessionWithSerial(sm, 2, 102, "Bob", "TownA");
    int serial = parties.createParty(alice, "Raid", "TownA", 101, "DungeonA", 1, 4, "", false)
        .party().partySerial();
    serialHolder[0] = serial;
    check(parties.invite(alice, "Bob").status() == Status.OK, "invite Bob ok");
    check(parties.respondInvite(bob, 0).status() == Status.OK, "Bob accept ok");
    check(parties.setReady(alice, true).status() == Status.OK, "Alice ready");
    check(parties.setReady(bob, true).status() == Status.OK, "Bob ready");
    check(parties.startEnterWaiting(alice, 0).status() == Status.OK, "launch run ok");
    String runId = parties.dungeonSync().snapshot(serial).runId();
    alice.dungeonRunId(runId);
    alice.villageEntry(false);
    alice.currentStage("DungeonA");
    bob.dungeonRunId(runId);
    bob.villageEntry(false);
    bob.currentStage("DungeonA");

    // Bob disconnects into grace table, then reconnects in town and old session triggers refreshReconnectedMemberLocked.
    dropSession(sm, bob);
    parties.onDisconnect(bob);
    check(parties.dungeonSync().disconnectedMembers(serial).containsKey(2),
        "Bob recorded in run disconnectedMembers");

    Session bobTown = makeSessionWithSerial(sm, 2, 202, "Bob", "TownA");
    bobTown.dungeonRunId(null);
    bobTown.villageEntry(true);
    parties.onDisconnect(bob);

    check(parties.dungeonSync().disconnectedMembers(serial).isEmpty(),
        "refreshReconnectedMemberLocked cleared Bob from run disconnectedMembers");
    check(parties.dungeonSync().hasActiveRun(serial),
        "run remains active while Alice is still in dungeon");
    // Advance past grace TTL: Bob must remain in party (proving p.disconnectedMembers was cleared).
    clockMs.addAndGet(PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS + 5_000L);
    clockNs.addAndGet((PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS + 5_000L) * 1_000_000L);
    var partyAfterGrace = parties.getPartyInfo(serial);
    check(partyAfterGrace != null && partyAfterGrace.members().size() == 2,
        "p.disconnectedMembers cleared so Bob is not purged after grace TTL");

    // Alice returns to village -> inDungeonCharIds becomes empty -> run completes immediately once.
    var afterReturn = parties.dungeonSync().markMemberReturnedToVillage(serial, alice.characterId());
    check(afterReturn != null && afterReturn.completed(),
        "markMemberReturnedToVillage immediately marks run completed");
    check(!parties.dungeonSync().hasActiveRun(serial), "hasActiveRun false after Alice returns");
    check(completedRuns.size() == 1 && runId.equals(completedRuns.get(0)),
        "onRunCompleted fired exactly once");
    check(lockFreeVerified.get(), "onRunCompleted executed outside synchronized(state)");
  }

  private static void testRemoveAllMembersFromActiveRunAbortsOutsideLock() {
    // Subcase A: Solo run where sole member reconnects in town -> memberOrder becomes empty -> onRunAborted outside lock.
    SessionManager smSolo = new SessionManager();
    PartyRuntimeService partiesSolo = new PartyRuntimeService(
        smSolo, new RoomInviteLobbyService(), st -> true, (peer, pkt) -> {});
    List<String> soloAborts = new ArrayList<>();
    AtomicBoolean soloLockFree = new AtomicBoolean(false);
    int[] soloSerial = new int[1];
    partiesSolo.setDungeonEventListener(new PartyDungeonSync.DungeonEventListener() {
      @Override
      public void onRunAborted(PartyDungeonSync.RunSnapshot run, String reason) {
        verifyLockFreePartyRead(partiesSolo, soloSerial[0]);
        soloLockFree.set(true);
        soloAborts.add(reason);
      }
    });
    Session soloAlice = makeSessionWithSerial(smSolo, 1, 101, "Alice", "TownA");
    soloSerial[0] = partiesSolo.createParty(soloAlice, "Solo", "TownA", 101, "DungeonA", 1, 4, "", false)
        .party().partySerial();
    check(partiesSolo.setReady(soloAlice, true).status() == Status.OK, "solo Alice ready");
    check(partiesSolo.startEnterWaiting(soloAlice, 0).status() == Status.OK, "solo launch ok");
    String soloRunId = partiesSolo.dungeonSync().snapshot(soloSerial[0]).runId();
    soloAlice.dungeonRunId(soloRunId);
    soloAlice.villageEntry(false);
    soloAlice.currentStage("DungeonA");

    Session soloAliceTown = makeSessionWithSerial(smSolo, 1, 201, "Alice", "TownA");
    soloAliceTown.dungeonRunId(null);
    soloAliceTown.villageEntry(true);
    dropSession(smSolo, soloAlice);
    partiesSolo.onDisconnect(soloAlice);

    check(!partiesSolo.dungeonSync().hasActiveRun(soloSerial[0]),
        "solo run cleared when memberOrder becomes empty");
    check(soloAborts.size() == 1 && "ALL_MEMBERS_REMOVED".equals(soloAborts.get(0)),
        "onRunAborted fired once with ALL_MEMBERS_REMOVED for solo run");
    check(soloLockFree.get(), "solo onRunAborted executed outside synchronized(state)");

    // Subcase B: 2-member run where both members reconnect in town via refreshReconnectedMemberLocked.
    Fixture f = makeTwoMemberParty(false);
    List<String> duoAborts = new ArrayList<>();
    AtomicBoolean duoLockFree = new AtomicBoolean(false);
    f.parties.setDungeonEventListener(new PartyDungeonSync.DungeonEventListener() {
      @Override
      public void onRunAborted(PartyDungeonSync.RunSnapshot run, String reason) {
        verifyLockFreePartyRead(f.parties, f.partySerial);
        duoLockFree.set(true);
        duoAborts.add(reason);
      }
    });
    launchRun(f);
    String duoRunId = f.parties.dungeonSync().snapshot(f.partySerial).runId();
    f.alice.dungeonRunId(duoRunId);
    f.alice.villageEntry(false);
    f.bob.dungeonRunId(duoRunId);
    f.bob.villageEntry(false);

    makeSessionWithSerial(f.sessions, 2, 202, "Bob", "TownA");
    dropSession(f.sessions, f.bob);
    f.parties.onDisconnect(f.bob);
    check(f.parties.dungeonSync().hasActiveRun(f.partySerial),
        "run still active after first member removed");
    check(duoAborts.isEmpty(), "no abort while Alice remains in memberOrder");

    makeSessionWithSerial(f.sessions, 1, 201, "Alice", "TownA");
    dropSession(f.sessions, f.alice);
    f.parties.onDisconnect(f.alice);
    check(!f.parties.dungeonSync().hasActiveRun(f.partySerial),
        "duo run cleared after all members removed");
    check(duoAborts.size() == 1 && "ALL_MEMBERS_REMOVED".equals(duoAborts.get(0)),
        "onRunAborted fired once with ALL_MEMBERS_REMOVED when memberOrder empties");
    check(duoLockFree.get(), "duo onRunAborted executed outside synchronized(state)");
  }

  private static void testAllMembersDisconnectAbortsOutsideLock() {
    Fixture f = makeTwoMemberParty(false);
    List<String> abortedReasons = new ArrayList<>();
    AtomicBoolean lockFreeVerified = new AtomicBoolean(false);
    f.parties.setDungeonEventListener(new PartyDungeonSync.DungeonEventListener() {
      @Override
      public void onRunAborted(PartyDungeonSync.RunSnapshot run, String reason) {
        verifyLockFreePartyRead(f.parties, f.partySerial);
        lockFreeVerified.set(true);
        abortedReasons.add(reason);
      }
    });

    launchRun(f);
    dropSession(f.sessions, f.alice);
    f.parties.onDisconnect(f.alice);
    check(abortedReasons.isEmpty(), "no abort while Bob is still online");
    check(f.parties.dungeonSync().hasActiveRun(f.partySerial), "run still active during grace");

    dropSession(f.sessions, f.bob);
    f.parties.onDisconnect(f.bob);
    check(!f.parties.dungeonSync().hasActiveRun(f.partySerial),
        "hasActiveRun false after all members disconnect");
    check(f.parties.getPartyInfo(f.partySerial) == null,
        "party removed after all members disconnect");
    check(abortedReasons.size() == 1 && "ALL_MEMBERS_DISCONNECTED".equals(abortedReasons.get(0)),
        "onRunAborted fired once with ALL_MEMBERS_DISCONNECTED");
    check(lockFreeVerified.get(), "onRunAborted executed outside synchronized(state)");
  }

  private static void testTryRejoinSyncsActorSerialAndWirePayloadAndPreservesStage() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rxPackets = new HashMap<>();
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
    AtomicLong clockMs = new AtomicLong(1_000_000L);
    PartyRuntimeService parties = new PartyRuntimeService(
        sm,
        new RoomInviteLobbyService(),
        st -> true,
        (peer, pkt) -> rxPackets.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
        null,
        Map.of(),
        null,
        null,
        null,
        PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS,
        clockNs::get,
        clockMs::get,
        session -> new MemberProfile(
            session.account(),
            session.playerSerial() == 777 ? 7 : 1,
            session.playerSerial() == 777 ? 55 : 10,
            900L, 1000L, 400, 500, 12345L, 0, 0, 0, 0, false));

    Session alice = makeSessionWithSerial(sm, 1, 101, "Alice", "TownA");
    Session bob = makeSessionWithSerial(sm, 2, 102, "Bob", "TownA");
    int serial = parties.createParty(alice, "RejoinTest", "TownA", 101, "DungeonA", 1, 4, "", false)
        .party().partySerial();
    check(parties.invite(alice, "Bob").status() == Status.OK, "invite Bob ok");
    check(parties.respondInvite(bob, 0).status() == Status.OK, "Bob accept ok");
    check(parties.setReady(alice, true).status() == Status.OK, "Alice ready");
    check(parties.setReady(bob, true).status() == Status.OK, "Bob ready");
    check(parties.startEnterWaiting(alice, 0).status() == Status.OK, "launch run ok");

    dropSession(sm, bob);
    parties.onDisconnect(bob);
    rxPackets.values().forEach(List::clear);

    // Reconnect Bob with new actorSerial=777 and blank currentStage="" -> must sync actorSerial & profile and keep non-blank stage.
    clockMs.addAndGet(10_000L);
    clockNs.addAndGet(10_000_000_000L);
    Session bobReconnected = makeSessionWithSerial(sm, 2, 777, "Bob", "");
    var rejoin = parties.tryRejoinActiveRun(bobReconnected);
    check(rejoin.rejoined() && rejoin.party() != null, "Bob rejoined within grace");
    MemberSnapshot bobSnap = rejoin.party().members().stream()
        .filter(m -> m.characterId() == 2)
        .findFirst()
        .orElse(null);
    check(bobSnap != null && bobSnap.actorSerial() == 777,
        "tryRejoinActiveRun synced Bob actorSerial to 777");
    check(bobSnap.classType() == 7 && bobSnap.level() == 55,
        "tryRejoinActiveRun synced Bob classType and level from profileResolver");
    check(bobSnap.villageId() != null && !bobSnap.villageId().isBlank(),
        "tryRejoinActiveRun preserved non-blank villageId when session.currentStage is blank");
    check(parties.dungeonSync().disconnectedMembers(serial).isEmpty(),
        "disconnectedMembers cleared after rejoin");

    Packet aliceInfoPkt = rxPackets.getOrDefault(1, List.of()).stream()
        .filter(p -> p.opcode() == PartyModels.OP_S2C_PARTY_INFO_RESULT)
        .reduce((first, second) -> second)
        .orElse(null);
    Map<String, Integer> aliceDecoded = decodePartyInfoActorSerials(aliceInfoPkt);
    check(Integer.valueOf(777).equals(aliceDecoded.get("Bob")),
        "encoded OP_S2C_PARTY_INFO_RESULT broadcast to Alice contains updated Bob actorSerial 777");

    Packet bobInfoPkt = rxPackets.getOrDefault(2, List.of()).stream()
        .filter(p -> p.opcode() == PartyModels.OP_S2C_PARTY_INFO_RESULT)
        .reduce((first, second) -> second)
        .orElse(null);
    Map<String, Integer> bobDecoded = decodePartyInfoActorSerials(bobInfoPkt);
    check(Integer.valueOf(777).equals(bobDecoded.get("Bob")),
        "encoded OP_S2C_PARTY_INFO_RESULT sent to Bob contains updated actorSerial 777");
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
    testChangePartyInfoBlockedDuringEnterWaitingAndRecoveredAfterTimeout();
    testStartEnterWaitingDoesNotHoldLockDuringEligibilityLookup();
    testExpiredEnterWaitingReconcilesOnKickLeaveAndRespondInvite();
    testRefreshReconnectedCleansInDungeonAndDisconnectedMembers();
    testRemoveAllMembersFromActiveRunAbortsOutsideLock();
    testAllMembersDisconnectAbortsOutsideLock();
    testTryRejoinSyncsActorSerialAndWirePayloadAndPreservesStage();
    System.out.println("PASS: PartyReconcileAndLockRegression (all 15 cases)");
  }
}
