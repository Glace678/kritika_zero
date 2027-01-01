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
import org.jfzr.party.PartyModels.Status;
import org.jfzr.protocol.Packet;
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

  private record MazeFixture(
      PartyRuntimeService parties,
      Map<Integer, List<Packet>> rx,
      AtomicLong clockNs,
      AtomicInteger eligibilityChecks,
      Session alice,
      Session bob,
      int partySerial) {}

  private static MazeFixture makeMazeTwoMemberParty(
      java.util.function.Function<Session, PartyRuntimeService.MemberMazeEligibility> eligibility) {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clockNs = new AtomicLong(10_000_000_000L);
    AtomicInteger eligibilityChecks = new AtomicInteger(0);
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
          return eligibility.apply(session);
        },
        PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS,
        clockNs::get,
        System::currentTimeMillis);
    Session alice = makeSession(sm, 1, "Alice", "TownA");
    Session bob = makeSession(sm, 2, "Bob", "TownA");
    int serial = parties
        .createParty(alice, "MazeWait", "TownA", 30001, "ParallelMaze_Stage", 1, 4, "", false)
        .party().partySerial();
    check(parties.invite(alice, "Bob").status() == Status.OK, "invite Bob ok");
    check(parties.respondInvite(bob, 0).status() == Status.OK, "Bob accept ok");
    rx.clear();
    return new MazeFixture(parties, rx, clockNs, eligibilityChecks, alice, bob, serial);
  }

  private static PartyState.MutableParty inspectMutableParty(PartyRuntimeService parties, int serial) {
    try {
      var field = PartyRuntimeService.class.getDeclaredField("state");
      field.setAccessible(true);
      PartyState state = (PartyState) field.get(parties);
      return state.parties.get(serial);
    } catch (ReflectiveOperationException e) {
      throw new AssertionError("无法读取 PartyState.parties", e);
    }
  }

  private static void assertMazeLaunchedCleanly(MazeFixture f, String label) {
    check(f.parties.dungeonSync().hasActiveRun(f.partySerial), label + ": 副本已启动");
    check(!f.parties.getPartyInfo(f.partySerial).enterWaiting(), label + ": enterWaiting 已清空");
    check(inspectMutableParty(f.parties, f.partySerial).enterWaitingEligibility.isEmpty(),
        label + ": 开本后资格快照已清空");
    check(f.eligibilityChecks.get() == 0, label + ": 二阶段复验不触发锁内外部资格查询");
    var aliceOps = f.rx.getOrDefault(1, List.of());
    check(aliceOps.stream().anyMatch(p -> p.opcode() == PartyModels.OP_S2C_COMPLETE_ENTER_WAITING),
        label + ": 收到 OP_S2C_COMPLETE_ENTER_WAITING");
    check(aliceOps.stream().noneMatch(p -> p.opcode() == PartyModels.OP_S2C_CANCEL_ENTER_WAITING),
        label + ": 未误发 OP_S2C_CANCEL_ENTER_WAITING");
  }

  /** 验证 requiredDps > 0 迷宫下，setReady / leave / kick 三条延迟开本路径复用首阶段快照且无锁内查询。 */
  private static void testMazeEnterWaitingDeferredReadyKickAndLeaveLaunchWithSnapshot() {
    var eligible = new PartyRuntimeService.MemberMazeEligibility(10_000L, 2);
    // 1) 队员后置 setReady(true) 触发二次复验开本
    MazeFixture fReady = makeMazeTwoMemberParty(s -> eligible);
    check(fReady.parties.setReady(fReady.alice, true).status() == Status.OK, "Alice ready");
    check(fReady.parties.startEnterWaiting(fReady.alice, 2).status() == Status.NOT_READY, "进入等待态");
    check(inspectMutableParty(fReady.parties, fReady.partySerial).enterWaitingEligibility.size() == 2,
        "首阶段资格快照缓存全员");
    fReady.rx.clear();
    fReady.eligibilityChecks.set(0);
    check(fReady.parties.setReady(fReady.bob, true).status() == Status.OK, "Bob ready 触发开本");
    assertMazeLaunchedCleanly(fReady, "deferred-setReady");

    // 2) 未就绪队员 leave 触发剩余合格队员开本
    MazeFixture fLeave = makeMazeTwoMemberParty(s -> eligible);
    check(fLeave.parties.setReady(fLeave.alice, true).status() == Status.OK, "Alice ready");
    check(fLeave.parties.startEnterWaiting(fLeave.alice, 2).status() == Status.NOT_READY, "进入等待态");
    fLeave.rx.clear();
    fLeave.eligibilityChecks.set(0);
    check(fLeave.parties.leave(fLeave.bob).status() == Status.OK, "Bob leave 触发开本");
    assertMazeLaunchedCleanly(fLeave, "deferred-leave");

    // 3) 未就绪队员被 kick 触发剩余合格队员开本
    MazeFixture fKick = makeMazeTwoMemberParty(s -> eligible);
    check(fKick.parties.setReady(fKick.alice, true).status() == Status.OK, "Alice ready");
    check(fKick.parties.startEnterWaiting(fKick.alice, 2).status() == Status.NOT_READY, "进入等待态");
    fKick.rx.clear();
    fKick.eligibilityChecks.set(0);
    check(fKick.parties.kick(fKick.alice, "Bob").status() == Status.OK, "kick Bob 触发开本");
    assertMazeLaunchedCleanly(fKick, "deferred-kick");
  }

  /** 验证 cancelEnterWaiting 与 60 秒超时后资格快照被清空，新一轮 startEnterWaiting 重新计算资格。 */
  private static void testMazeEligibilitySnapshotClearedOnCancelTimeoutAndRecomputed() {
    AtomicLong bobPower = new AtomicLong(10_000L);
    AtomicInteger bobMaxStep = new AtomicInteger(2);
    MazeFixture f = makeMazeTwoMemberParty(s -> s.characterId() == 1
        ? new PartyRuntimeService.MemberMazeEligibility(10_000L, 2)
        : new PartyRuntimeService.MemberMazeEligibility(bobPower.get(), bobMaxStep.get()));

    // 1) cancelEnterWaiting 清空快照，战力下降后新一轮 startEnterWaiting 被 MAZE_ENTRY_DENIED 拦截
    check(f.parties.setReady(f.alice, true).status() == Status.OK, "Alice ready");
    check(f.parties.startEnterWaiting(f.alice, 2).status() == Status.NOT_READY, "进入等待态");
    check(f.parties.cancelEnterWaiting(f.alice).status() == Status.OK, "取消等待成功");
    check(inspectMutableParty(f.parties, f.partySerial).enterWaitingEligibility.isEmpty(),
        "cancelEnterWaiting 后快照清空");

    bobPower.set(1_000L);
    f.eligibilityChecks.set(0);
    var lowPower = f.parties.startEnterWaiting(f.alice, 2);
    check(lowPower.status() == Status.INVALID_STATE && lowPower.message().startsWith("MAZE_ENTRY_DENIED:"),
        "取消后重算拒绝战力不足: " + lowPower.message());
    check(f.eligibilityChecks.get() >= 2 && !f.parties.getPartyInfo(f.partySerial).enterWaiting(),
        "重新查询资格且 enterWaiting 保持 false");

    // 2) 60 秒超时清空快照，阶数降级后新一轮 startEnterWaiting 被 MAZE_STEP_LOCKED 拦截
    bobPower.set(10_000L);
    check(f.parties.setReady(f.alice, true).status() == Status.OK, "Alice ready");
    check(f.parties.startEnterWaiting(f.alice, 2).status() == Status.NOT_READY, "再次进入等待态");
    f.clockNs.addAndGet(PartyModels.ENTER_WAITING_TTL_NS);
    check(f.parties.tickMaintenance() >= 1, "60 秒超时回收触发");
    check(inspectMutableParty(f.parties, f.partySerial).enterWaitingEligibility.isEmpty(),
        "超时后快照清空");

    bobMaxStep.set(1);
    f.eligibilityChecks.set(0);
    var lockedStep = f.parties.startEnterWaiting(f.alice, 2);
    check(lockedStep.status() == Status.INVALID_STATE && lockedStep.message().startsWith("MAZE_STEP_LOCKED:"),
        "超时后重算拒绝未解锁阶数: " + lockedStep.message());
    check(f.eligibilityChecks.get() >= 2 && !f.parties.getPartyInfo(f.partySerial).enterWaiting(),
        "超时后重新查询资格且 enterWaiting 保持 false");
  }

  /** 验证配置 memberEligibility 时缺失预计算资格保持 fail-closed，不回退到 UNLIMITED_STEP。 */
  private static void testMazeEligibilityFailClosedWhenSnapshotMissingOrNull() {
    // 1) 首阶段 memberEligibility 返回 null 必须直接拒绝而非放行
    MazeFixture fNull = makeMazeTwoMemberParty(s -> null);
    check(fNull.parties.setReady(fNull.alice, true).status() == Status.OK, "Alice ready");
    var denied = fNull.parties.startEnterWaiting(fNull.alice, 2);
    check(denied.status() == Status.INVALID_STATE && denied.message().startsWith("MAZE_ELIGIBILITY_UNAVAILABLE:"),
        "null 资格应 fail-closed: " + denied.message());
    check(!fNull.parties.getPartyInfo(fNull.partySerial).enterWaiting(), "enterWaiting 保持 false");

    // 2) 二阶段异常边界缺失快照时必须取消等待而非回退到 UNLIMITED_STEP
    MazeFixture fMissing = makeMazeTwoMemberParty(
        s -> new PartyRuntimeService.MemberMazeEligibility(10_000L, 2));
    check(fMissing.parties.setReady(fMissing.alice, true).status() == Status.OK, "Alice ready");
    check(fMissing.parties.startEnterWaiting(fMissing.alice, 2).status() == Status.NOT_READY, "进入等待态");
    inspectMutableParty(fMissing.parties, fMissing.partySerial).enterWaitingEligibility = Map.of();
    fMissing.rx.clear();
    check(fMissing.parties.setReady(fMissing.bob, true).status() == Status.OK, "Bob ready");
    check(!fMissing.parties.dungeonSync().hasActiveRun(fMissing.partySerial),
        "缺失快照时不得启动副本");
    check(!fMissing.parties.getPartyInfo(fMissing.partySerial).enterWaiting(),
        "缺失快照时应退出等待态");
    check(fMissing.rx.getOrDefault(1, List.of()).stream()
        .anyMatch(p -> p.opcode() == PartyModels.OP_S2C_CANCEL_ENTER_WAITING),
        "缺失快照时广播 OP_S2C_CANCEL_ENTER_WAITING");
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
    testMazeEnterWaitingDeferredReadyKickAndLeaveLaunchWithSnapshot();
    testMazeEligibilitySnapshotClearedOnCancelTimeoutAndRecomputed();
    testMazeEligibilityFailClosedWhenSnapshotMissingOrNull();
    System.out.println("PASS: PartyReconcileAndLockRegression (all 14 cases)");
  }
}
