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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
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

  private static PartyRuntimeService makeServiceWithEntryValidator(
      SessionManager sm,
      Map<Integer, List<Packet>> rx,
      Map<Integer, String> stageHashToId,
      PartyRuntimeService.MemberEntryValidator validator) {
    return new PartyRuntimeService(
        sm,
        new RoomInviteLobbyService(),
        st -> true,
        (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
        null,
        stageHashToId,
        null,
        null,
        null,
        validator,
        PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS,
        System::nanoTime,
        System::currentTimeMillis,
        null,
        null,
        false);
  }

  private static void testStartEnterWaitingDoesNotHoldLockDuringEntryPrereqValidation() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    PartyRuntimeService[] holder = new PartyRuntimeService[1];
    AtomicInteger validatorCalls = new AtomicInteger(0);
    AtomicBoolean probeOtherParty = new AtomicBoolean(false);
    AtomicBoolean concurrentReadCompletedWhileBlocked = new AtomicBoolean(false);
    AtomicInteger otherPartySerialRef = new AtomicInteger(0);

    PartyRuntimeService parties = makeServiceWithEntryValidator(
        sm,
        rx,
        Map.of(20001, "NormalDungeon_01"),
        (session, stageId, stageHash, difficulty, parallelMazeStep) -> {
          int callNum = validatorCalls.incrementAndGet();
          if (probeOtherParty.get() && callNum == 1) {
            CountDownLatch gate = new CountDownLatch(1);
            try {
              CompletableFuture<PartyModels.PartySnapshot> reader = CompletableFuture.supplyAsync(() -> {
                var otherSnap = holder[0].getPartyInfo(otherPartySerialRef.get());
                var mySnap = holder[0].getMyPartyInfo(session.characterId());
                check(mySnap != null && "NormalDungeon_01".equals(mySnap.stageId()),
                    "concurrent getMyPartyInfo succeeded while validator running");
                gate.countDown();
                return otherSnap;
              });
              check(gate.await(2, TimeUnit.SECONDS),
                  "unrelated getPartyInfo completed before validator returned");
              var otherSnap = reader.get(2, TimeUnit.SECONDS);
              check(otherSnap != null && otherSnap.partySerial() == otherPartySerialRef.get(),
                  "unrelated party snapshot readable lock-free");
              concurrentReadCompletedWhileBlocked.set(true);
            } catch (Exception e) {
              throw new AssertionError("synchronized(state) lock held during MemberEntryValidator.validate", e);
            }
          }
          return PartyRuntimeService.EntryPrereqResult.OK;
        });
    holder[0] = parties;

    Session alice = makeSession(sm, 1, "Alice", "TownA");
    Session bob = makeSession(sm, 2, "Bob", "TownA");
    Session carol = makeSession(sm, 3, "Carol", "TownA");
    int partyA = parties.createParty(alice, "PartyA", "TownA", 20001, "NormalDungeon_01", 1, 4, "", false)
        .party().partySerial();
    check(parties.invite(alice, "Bob").status() == Status.OK, "invite Bob ok");
    check(parties.respondInvite(bob, 0).status() == Status.OK, "Bob accept ok");
    int partyB = parties.createParty(carol, "PartyB", "TownA", 20001, "NormalDungeon_01", 1, 4, "", false)
        .party().partySerial();
    otherPartySerialRef.set(partyB);

    // 1) All-ready instant launch via startEnterWaiting: lock-free + zero extra calls in phase 2.
    check(parties.setReady(alice, true).status() == Status.OK, "Alice ready");
    check(parties.setReady(bob, true).status() == Status.OK, "Bob ready");
    probeOtherParty.set(true);
    var instant = parties.startEnterWaiting(alice, 0);
    check(instant.status() == Status.OK, "instant startEnterWaiting launched run");
    check(concurrentReadCompletedWhileBlocked.get(),
        "unrelated getPartyInfo succeeded while validator blocked");
    check(validatorCalls.get() == 2,
        "validator invoked exactly once per member outside lock (expected 2, got " + validatorCalls.get() + ")");
    check(parties.dungeonSync().hasActiveRun(partyA), "partyA run active");

    // Return to town so we can test deferred completion via setReady.
    alice.dungeonRunId("run-1");
    alice.villageEntry(false);
    parties.syncMemberInfo(alice, 900, 1000, 400, 500, 10, 1);
    alice.dungeonRunId(null);
    alice.villageEntry(true);

    // 2) Deferred launch via setReady: zero validator calls inside tryCompleteEnterWaitingLocked.
    validatorCalls.set(0);
    probeOtherParty.set(false);
    check(parties.setReady(alice, true).status() == Status.OK, "Alice ready for setReady path");
    check(parties.startEnterWaiting(alice, 0).status() == Status.NOT_READY, "partyA enters waiting");
    check(validatorCalls.get() == 2, "phase-1 validated 2 members");
    check(parties.setReady(bob, true).status() == Status.OK, "Bob setReady completes waiting");
    check(parties.dungeonSync().hasActiveRun(partyA), "partyA run launched via setReady");
    check(validatorCalls.get() == 2,
        "setReady must NOT call validator inside lock (got " + validatorCalls.get() + ")");

    // 3) Deferred launch via kick: zero validator calls inside tryCompleteEnterWaitingLocked.
    Session dave = makeSession(sm, 4, "Dave", "TownA");
    Session erin = makeSession(sm, 5, "Erin", "TownA");
    int partyKick = parties.createParty(dave, "KickParty", "TownA", 20001, "NormalDungeon_01", 1, 4, "", false)
        .party().partySerial();
    check(parties.invite(dave, "Erin").status() == Status.OK, "invite Erin ok");
    check(parties.respondInvite(erin, 0).status() == Status.OK, "Erin accept ok");
    validatorCalls.set(0);
    check(parties.setReady(dave, true).status() == Status.OK, "Dave ready");
    check(parties.startEnterWaiting(dave, 0).status() == Status.NOT_READY, "kick party waiting");
    check(validatorCalls.get() == 2, "kick party phase-1 validated 2 members");
    check(parties.kick(dave, "Erin").status() == Status.OK, "kick Erin succeeds");
    check(parties.dungeonSync().hasActiveRun(partyKick), "kick launched waiting run");
    check(validatorCalls.get() == 2,
        "kick must NOT call validator inside lock (got " + validatorCalls.get() + ")");

    // 4) Deferred launch via leave: zero validator calls inside tryCompleteEnterWaitingLocked.
    Session frank = makeSession(sm, 6, "Frank", "TownA");
    Session grace = makeSession(sm, 7, "Grace", "TownA");
    int partyLeave = parties.createParty(frank, "LeaveParty", "TownA", 20001, "NormalDungeon_01", 1, 4, "", false)
        .party().partySerial();
    check(parties.invite(frank, "Grace").status() == Status.OK, "invite Grace ok");
    check(parties.respondInvite(grace, 0).status() == Status.OK, "Grace accept ok");
    validatorCalls.set(0);
    check(parties.setReady(frank, true).status() == Status.OK, "Frank ready");
    check(parties.startEnterWaiting(frank, 0).status() == Status.NOT_READY, "leave party waiting");
    check(validatorCalls.get() == 2, "leave party phase-1 validated 2 members");
    check(parties.leave(grace).status() == Status.OK, "Grace leave succeeds");
    check(parties.dungeonSync().hasActiveRun(partyLeave), "leave launched waiting run");
    check(validatorCalls.get() == 2,
        "leave must NOT call validator inside lock (got " + validatorCalls.get() + ")");
  }

  private static void testEntryPrereqDenialAndConcurrentStateChange() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    PartyRuntimeService[] holder = new PartyRuntimeService[1];
    AtomicReference<Runnable> hookOnFirstValidate = new AtomicReference<>(null);
    AtomicBoolean denyBobFatigue = new AtomicBoolean(false);
    AtomicInteger calls = new AtomicInteger(0);

    PartyRuntimeService parties = makeServiceWithEntryValidator(
        sm,
        rx,
        Map.of(20001, "NormalDungeon_01", 20002, "NormalDungeon_02"),
        (session, stageId, stageHash, difficulty, parallelMazeStep) -> {
          int n = calls.incrementAndGet();
          Runnable hook = n == 1 ? hookOnFirstValidate.getAndSet(null) : null;
          if (hook != null) {
            try {
              CompletableFuture.runAsync(hook).get(2, TimeUnit.SECONDS);
            } catch (Exception e) {
              throw new AssertionError("Concurrent mutation during lock-free precheck failed", e);
            }
          }
          if (denyBobFatigue.get() && session.characterId() == 2) {
            return PartyRuntimeService.EntryPrereqResult.deny("INSUFFICIENT_FATIGUE:0<5");
          }
          return PartyRuntimeService.EntryPrereqResult.OK;
        });
    holder[0] = parties;

    Session alice = makeSession(sm, 1, "Alice", "TownA");
    Session bob = makeSession(sm, 2, "Bob", "TownA");
    Session carol = makeSession(sm, 3, "Carol", "TownA");
    int serial = parties.createParty(alice, "PrereqTest", "TownA", 20001, "NormalDungeon_01", 1, 4, "", false)
        .party().partySerial();
    check(parties.invite(alice, "Bob").status() == Status.OK, "invite Bob ok");
    check(parties.respondInvite(bob, 0).status() == Status.OK, "Bob accept ok");
    check(parties.setReady(alice, true).status() == Status.OK, "Alice ready");
    check(parties.setReady(bob, true).status() == Status.OK, "Bob ready");

    // 1) Failure semantics: INSUFFICIENT_FATIGUE -> INVALID_STATE + ENTRY_PREREQ_DENIED + unicast 0x79B2.
    denyBobFatigue.set(true);
    calls.set(0);
    rx.clear();
    var denied = parties.startEnterWaiting(alice, 0);
    check(denied.status() == Status.INVALID_STATE && denied.code() == 9,
        "fatigue denial returns INVALID_STATE(9)");
    check("ENTRY_PREREQ_DENIED:Bob:INSUFFICIENT_FATIGUE:0<5".equals(denied.message()),
        "denial message preserved: " + denied.message());
    check(rx.getOrDefault(1, List.of()).stream()
        .anyMatch(p -> p.opcode() == PartyModels.OP_S2C_CANCEL_ENTER_WAITING && p.body().length == 0),
        "0-byte 0x79B2 unicast to leader on entry prereq denial");
    check(rx.getOrDefault(1, List.of()).stream()
        .noneMatch(p -> p.opcode() == PartyModels.OP_S2C_START_ENTER_WAITING),
        "zero 0xBF48 emitted on entry prereq denial");
    check(!parties.getPartyInfo(serial).enterWaiting(), "enterWaiting remains false on denial");

    // 2) Concurrent stageId/stageHash change during lock-free precheck -> PARTY_STATE_CHANGED.
    denyBobFatigue.set(false);
    calls.set(0);
    hookOnFirstValidate.set(() -> {
      var changed = holder[0].changePartyInfo(alice, serial, "StageChanged", "TownA", 20002, 1, 4, "", false);
      check(changed.status() == Status.OK, "concurrent stage changePartyInfo succeeded");
    });
    var stageChanged = parties.startEnterWaiting(alice, 0);
    check(stageChanged.status() == Status.INVALID_STATE && "PARTY_STATE_CHANGED".equals(stageChanged.message()),
        "stage change during precheck returns PARTY_STATE_CHANGED, got: " + stageChanged.message());
    check(!parties.getPartyInfo(serial).enterWaiting(), "enterWaiting false after stage change");

    // 3) Concurrent difficulty change during lock-free precheck -> PARTY_STATE_CHANGED.
    calls.set(0);
    hookOnFirstValidate.set(() -> {
      var changed = holder[0].changePartyInfo(alice, serial, "DiffChanged", "TownA", 20002, 3, 4, "", false);
      check(changed.status() == Status.OK, "concurrent difficulty changePartyInfo succeeded");
    });
    var diffChanged = parties.startEnterWaiting(alice, 0);
    check(diffChanged.status() == Status.INVALID_STATE && "PARTY_STATE_CHANGED".equals(diffChanged.message()),
        "difficulty change during precheck returns PARTY_STATE_CHANGED, got: " + diffChanged.message());
    check(!parties.getPartyInfo(serial).enterWaiting(), "enterWaiting false after difficulty change");

    // 4) Concurrent new member join during lock-free precheck -> bounded retry evaluates Carol and enters waiting.
    check(parties.invite(alice, "Carol").status() == Status.OK, "invite Carol ok");
    calls.set(0);
    hookOnFirstValidate.set(() -> {
      var joined = holder[0].respondInvite(carol, 0);
      check(joined.status() == Status.OK, "Carol joined during lock-free precheck");
    });
    var withRetry = parties.startEnterWaiting(alice, 0);
    check(withRetry.status() == Status.NOT_READY,
        "bounded retry evaluates new member Carol and enters waiting, got: " + withRetry.status());
    check(calls.get() == 3, "validator evaluated all 3 members across bounded retry (got " + calls.get() + ")");
    check(parties.cancelEnterWaiting(alice).status() == Status.OK, "cancelEnterWaiting ok");

    // 5) Offline member -> MEMBER_OFFLINE denial semantics preserved.
    dropSession(sm, carol);
    calls.set(0);
    rx.clear();
    var offline = parties.startEnterWaiting(alice, 0);
    check(offline.status() == Status.INVALID_STATE
        && "ENTRY_PREREQ_DENIED:Carol:MEMBER_OFFLINE".equals(offline.message()),
        "offline member returns MEMBER_OFFLINE, got: " + offline.message());
    check(rx.getOrDefault(1, List.of()).stream()
        .anyMatch(p -> p.opcode() == PartyModels.OP_S2C_CANCEL_ENTER_WAITING && p.body().length == 0),
        "0-byte 0x79B2 unicast on offline member denial");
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
    testStartEnterWaitingDoesNotHoldLockDuringEntryPrereqValidation();
    testEntryPrereqDenialAndConcurrentStateChange();
    System.out.println("PASS: PartyReconcileAndLockRegression (all 13 cases)");
  }
}
