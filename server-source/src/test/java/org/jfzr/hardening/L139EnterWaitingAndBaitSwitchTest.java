// 【模块职责】验证组队改图自动复位非队长就绪态、改标题不误复位、等进本重入互斥与异步迷宫异常/超时安全清理。
// 【上游入口与下游输出】独立 main 入口驱动 PartyRuntimeService；断言状态码、快照、并发互斥与 S2C 广播帧。
// 【线程模型与不变量】包含单线程确定性回归与 CountDownLatch 并发重入验证，无外部资产或数据库副作用。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后以 javac 编译本文件并执行 java org.jfzr.hardening.L139EnterWaitingAndBaitSwitchTest。

package org.jfzr.hardening;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyModels;
import org.jfzr.party.PartyModels.ActionResult;
import org.jfzr.party.PartyModels.MemberSnapshot;
import org.jfzr.party.PartyModels.PartySnapshot;
import org.jfzr.party.PartyModels.Status;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.party.PartyRuntimeService.MemberMazeEligibility;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageReferences;

public final class L139EnterWaitingAndBaitSwitchTest {
  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static Session makeSession(SessionManager sm, int charId, String name, String stage) {
    var ch = new EmbeddedChannel();
    var s = new Session("s-" + charId, ch, Stage.GAME);
    s.account(name);
    s.characterId(charId);
    s.playerSerial(1000 + charId);
    s.villageEntry(true);
    s.currentStage(stage);
    s.combatSector("S1");
    s.identityFrameSent(true);
    s.villageASent(true);
    s.sceneIdentity(new RoleBusinessFrames.Scene(
        1000 + charId, 1, 1, "town", 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, charId, false, true));
    sm.add(s);
    return s;
  }

  private static StageReferences.Maze makeSampleMaze() {
    Map<Integer, ParallelMazeRules.Step> steps = Map.of(
        1, new ParallelMazeRules.Step(70, 1000, "B1", 1000L, 0L, Map.of(), Map.of()),
        2, new ParallelMazeRules.Step(70, 2000, "B2", 5000L, 0L, Map.of(), Map.of()),
        10, new ParallelMazeRules.Step(70, 5000, "B10", 50_000L, 0L, Map.of(), Map.of()));
    Map<Integer, ParallelMazeRules.Kind> kinds = Map.of(
        1, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(1, 10), 1));
    Map<String, ParallelMazeRules.Rank> ranks = Map.of(
        "NORMAL", new ParallelMazeRules.Rank(
            "NORMAL", 1, 10, new ParallelMazeRules.Range(0, 1), 0.0, "Bundle", null, Map.of()));
    ParallelMazeRules rules = new ParallelMazeRules(
        steps, kinds, ranks,
        new ParallelMazeRules.Range(1, 2), new ParallelMazeRules.Range(1, 1),
        5.0, List.of(), 0.5, 1, 1, 10, 5, 100);
    StageReferences.Branch branch = new StageReferences.Branch(
        "MazeSource", "BossSec", List.of("SecA", "SecB"), Set.of());
    return new StageReferences.Maze(
        "ParallelMaze_Stage", 180, 100, List.of(branch), Set.of(1, 2, 10), rules);
  }

  private static PartyRuntimeService newService(
      SessionManager sm,
      Map<Integer, List<Packet>> rx,
      Map<Integer, String> stageMap,
      StageReferences.Maze maze,
      Function<Session, MemberMazeEligibility> eligibility,
      AtomicLong clockNs) {
    return new PartyRuntimeService(
        sm,
        new RoomInviteLobbyService(),
        st -> true,
        (peer, pkt) -> {
          synchronized (rx) {
            rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt);
          }
        },
        null,
        stageMap,
        maze,
        null,
        eligibility,
        null,
        PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS,
        clockNs::get,
        () -> clockNs.get() / 1_000_000L,
        null,
        null,
        false);
  }

  private static boolean isMemberReady(PartySnapshot snap, int charId) {
    for (MemberSnapshot m : snap.members()) {
      if (m.characterId() == charId) {
        return m.ready();
      }
    }
    throw new AssertionError("Member not found: " + charId);
  }

  private static boolean hasReadyResetPacket(List<Packet> pkts, int actorSerial) {
    for (Packet p : pkts) {
      if (p.opcode() == PartyModels.OP_S2C_CHANGE_ENTER_WAITING_STATE) {
        PacketReader r = new PacketReader(p.body());
        if ((int) r.u32() == actorSerial && r.u8() == 0) {
          return true;
        }
      }
    }
    return false;
  }

  private static void testStageDifficultyRegionChangeResetsNonLeaderReady() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
    Map<Integer, String> stageMap = Map.of(1001, "NoviceStage", 9999, "EndgameMaze");
    PartyRuntimeService parties = newService(sm, rx, stageMap, null, null, clockNs);

    Session alice = makeSession(sm, 1, "Alice", "TownA");
    Session bob = makeSession(sm, 2, "Bob", "TownA");
    int serial = parties.createParty(alice, "Novice", "TownA", 1001, "NoviceStage", 1, 4, "", false)
        .party().partySerial();
    check(parties.invite(alice, "Bob").status() == Status.OK, "invite Bob ok");
    check(parties.respondInvite(bob, 0).status() == Status.OK, "Bob joined");

    // 探针 P22：Bob 在低难副本就绪后，队长偷换 stageHash -> Bob ready 必须自动复位。
    check(parties.setReady(alice, true).status() == Status.OK, "Alice ready");
    check(parties.setReady(bob, true).status() == Status.OK, "Bob ready");
    rx.values().forEach(List::clear);

    ActionResult swapStage = parties.changePartyInfo(
        alice, serial, "TrapMaze", "TownA", 9999, 1, 4, "", false);
    check(swapStage.status() == Status.OK, "swap stageHash ok: " + swapStage);
    boolean bobStillReadyAfterSwap = isMemberReady(swapStage.party(), 2);
    check(!bobStillReadyAfterSwap, "P22: bobStillReadyAfterSwap must be false after stageHash swap");
    check(isMemberReady(swapStage.party(), 1), "leader ready flag preserved");
    check(hasReadyResetPacket(rx.getOrDefault(2, List.of()), bob.playerSerial()),
        "Bob must receive ready=false update event after stageHash swap");

    // 队长试图立即拉本 -> 因 Bob 已复位未准备，不得直接开本。
    ActionResult launchAttempt = parties.startEnterWaiting(alice, 0);
    check(launchAttempt.status() == Status.NOT_READY && launchAttempt.party().enterWaiting(),
        "leader cannot force-launch before Bob re-readies, got: " + launchAttempt);
    check(!parties.dungeonSync().hasActiveRun(serial), "no dungeon run launched after bait-switch");
    check(parties.cancelEnterWaiting(alice).status() == Status.OK, "cancel waiting ok");

    // 仅修改 difficulty -> Bob ready 复位。
    check(parties.setReady(bob, true).status() == Status.OK, "Bob re-ready for difficulty test");
    rx.values().forEach(List::clear);
    ActionResult swapDiff = parties.changePartyInfo(
        alice, serial, "TrapMaze", "TownA", 9999, 4, 4, "", false);
    check(swapDiff.status() == Status.OK && !isMemberReady(swapDiff.party(), 2),
        "difficulty change must reset Bob ready flag");
    check(hasReadyResetPacket(rx.getOrDefault(2, List.of()), bob.playerSerial()),
        "Bob must receive ready=false update on difficulty change");

    // 仅修改 region -> Bob ready 复位。
    check(parties.setReady(bob, true).status() == Status.OK, "Bob re-ready for region test");
    rx.values().forEach(List::clear);
    ActionResult swapRegion = parties.changePartyInfo(
        alice, serial, "TrapMaze", "TownB", 9999, 4, 4, "", false);
    check(swapRegion.status() == Status.OK && !isMemberReady(swapRegion.party(), 2),
        "region change must reset Bob ready flag");
    check(hasReadyResetPacket(rx.getOrDefault(2, List.of()), bob.playerSerial()),
        "Bob must receive ready=false update on region change");
  }

  private static void testMetadataOnlyChangePreservesReady() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
    Map<Integer, String> stageMap = Map.of(1001, "NoviceStage");
    PartyRuntimeService parties = newService(sm, rx, stageMap, null, null, clockNs);

    Session alice = makeSession(sm, 10, "Alice", "TownA");
    Session bob = makeSession(sm, 11, "Bob", "TownA");
    int serial = parties.createParty(alice, "OldTitle", "TownA", 1001, "NoviceStage", 1, 4, "", false)
        .party().partySerial();
    parties.invite(alice, "Bob");
    parties.respondInvite(bob, 0);
    parties.setReady(alice, true);
    parties.setReady(bob, true);
    rx.values().forEach(List::clear);

    // 仅修改标题、密码、自动通过、人数上限 -> 不清空已就绪队员状态。
    ActionResult metaChange = parties.changePartyInfo(
        alice, serial, "NewTitle", "TownA", 1001, 1, 3, "secret", true);
    check(metaChange.status() == Status.OK, "metadata-only change ok");
    check(isMemberReady(metaChange.party(), 11), "Bob ready must be preserved on title/password change");
    check(isMemberReady(metaChange.party(), 10), "Alice ready must be preserved");
    check(!hasReadyResetPacket(rx.getOrDefault(11, List.of()), bob.playerSerial()),
        "no ready-reset packet emitted for metadata-only change");

    ActionResult start = parties.startEnterWaiting(alice, 0);
    check(start.status() == Status.OK && parties.dungeonSync().hasActiveRun(serial),
        "party launches normally after metadata-only change");
  }

  private static void testReentrantStartEnterWaitingBlocked() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
    PartyRuntimeService parties = newService(
        sm, rx, Map.of(1001, "NoviceStage"), null, null, clockNs);

    Session alice = makeSession(sm, 20, "Alice", "TownA");
    Session bob = makeSession(sm, 21, "Bob", "TownA");
    int serial = parties.createParty(alice, "Sync", "TownA", 1001, "NoviceStage", 1, 4, "", false)
        .party().partySerial();
    parties.invite(alice, "Bob");
    parties.respondInvite(bob, 0);
    parties.setReady(alice, true);

    ActionResult first = parties.startEnterWaiting(alice, 2);
    check(first.status() == Status.NOT_READY && first.party().enterWaiting()
        && first.party().parallelMazeStep() == 2,
        "first startEnterWaiting enters waiting with step=2");
    rx.values().forEach(List::clear);

    // 重入 startEnterWaiting 必须被原子拒绝，不覆盖 step，不发重复 0xBF48，也不误发 0x79B2。
    ActionResult second = parties.startEnterWaiting(alice, 5);
    check(second.status() == Status.INVALID_STATE
        && second.code() == 9
        && "ENTER_WAITING".equals(second.message()),
        "reentrant startEnterWaiting must be rejected with ENTER_WAITING, got: " + second);
    PartySnapshot snap = parties.getPartyInfo(serial);
    check(snap.enterWaiting() && snap.parallelMazeStep() == 2,
        "first enterWaiting context and parallelMazeStep=2 must remain intact");
    check(rx.getOrDefault(20, List.of()).isEmpty() && rx.getOrDefault(21, List.of()).isEmpty(),
        "rejected reentrant startEnterWaiting must not broadcast duplicate or cancel packets");
  }

  private static void testConcurrentMazeStartEnterWaitingAndSwapBlocked() throws Exception {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
    CountDownLatch enteredLookup = new CountDownLatch(1);
    CountDownLatch releaseLookup = new CountDownLatch(1);
    StageReferences.Maze maze = makeSampleMaze();

    PartyRuntimeService parties = newService(
        sm,
        rx,
        Map.of(3001, "ParallelMaze_Stage", 1001, "NoviceStage"),
        maze,
        session -> {
          enteredLookup.countDown();
          try {
            check(releaseLookup.await(5, TimeUnit.SECONDS), "releaseLookup timeout");
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
          }
          return new MemberMazeEligibility(60_000L, 10);
        },
        clockNs);

    Session alice = makeSession(sm, 30, "Alice", "TownA");
    Session bob = makeSession(sm, 31, "Bob", "TownA");
    int serial = parties.createParty(
        alice, "MazeRace", "TownA", 3001, "ParallelMaze_Stage", 1, 4, "", false)
        .party().partySerial();
    parties.invite(alice, "Bob");
    parties.respondInvite(bob, 0);
    parties.setReady(alice, true);

    ExecutorService exec = Executors.newSingleThreadExecutor();
    try {
      Future<ActionResult> firstFuture = exec.submit(() -> parties.startEnterWaiting(alice, 2));
      check(enteredLookup.await(5, TimeUnit.SECONDS), "first call entered lock-free eligibility lookup");

      // 在首个迷宫校验进行中，重入 startEnterWaiting 与改图均须被原子拒绝。
      ActionResult concurrentReenter = parties.startEnterWaiting(alice, 10);
      check(concurrentReenter.status() == Status.INVALID_STATE
          && "ENTER_WAITING".equals(concurrentReenter.message()),
          "concurrent startEnterWaiting during maze lookup must be rejected, got: " + concurrentReenter);

      ActionResult concurrentSwap = parties.changePartyInfo(
          alice, serial, "Swapped", "TownA", 1001, 1, 4, "", false);
      check(concurrentSwap.status() == Status.INVALID_STATE
          && "ENTER_WAITING".equals(concurrentSwap.message()),
          "changePartyInfo during pending maze lookup must be rejected, got: " + concurrentSwap);

      releaseLookup.countDown();
      ActionResult firstRes = firstFuture.get(5, TimeUnit.SECONDS);
      check(firstRes.status() == Status.NOT_READY
          && firstRes.party().enterWaiting()
          && firstRes.party().parallelMazeStep() == 2,
          "first maze startEnterWaiting completes cleanly with step=2, got: " + firstRes);
    } finally {
      releaseLookup.countDown();
      exec.shutdownNow();
    }
  }

  private static void testChangePartyInfoBlockedDuringEnterWaitingAndActiveRun() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
    PartyRuntimeService parties = newService(
        sm, rx, Map.of(1001, "NoviceStage", 9999, "EndgameMaze"), null, null, clockNs);

    Session alice = makeSession(sm, 40, "Alice", "TownA");
    Session bob = makeSession(sm, 41, "Bob", "TownA");
    int serial = parties.createParty(alice, "Lock", "TownA", 1001, "NoviceStage", 1, 4, "", false)
        .party().partySerial();
    parties.invite(alice, "Bob");
    parties.respondInvite(bob, 0);
    parties.setReady(alice, true);

    check(parties.startEnterWaiting(alice, 0).status() == Status.NOT_READY, "enterWaiting active");
    ActionResult blockedWaiting = parties.changePartyInfo(
        alice, serial, "Swap", "TownA", 9999, 4, 4, "", false);
    check(blockedWaiting.status() == Status.INVALID_STATE
        && "ENTER_WAITING".equals(blockedWaiting.message()),
        "changePartyInfo blocked during enterWaiting");

    check(parties.setReady(bob, true).status() == Status.OK, "Bob ready launches run");
    check(parties.dungeonSync().hasActiveRun(serial), "active dungeon run present");
    ActionResult blockedInDungeon = parties.changePartyInfo(
        alice, serial, "SwapInRun", "TownA", 9999, 4, 4, "", false);
    check(blockedInDungeon.status() == Status.INVALID_STATE
        && "RUN_IN_PROGRESS".equals(blockedInDungeon.message()),
        "changePartyInfo blocked during active dungeon run, got: " + blockedInDungeon);
  }

  private static void testAsyncMazeFailureExceptionAndTimeoutCleanup() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
    AtomicBoolean throwOnLookup = new AtomicBoolean(false);
    AtomicBoolean advanceClockPastTtl = new AtomicBoolean(false);
    AtomicLong power = new AtomicLong(100L);
    StageReferences.Maze maze = makeSampleMaze();

    PartyRuntimeService parties = newService(
        sm,
        rx,
        Map.of(3001, "ParallelMaze_Stage"),
        maze,
        session -> {
          if (throwOnLookup.get()) {
            throw new IllegalStateException("simulated db error");
          }
          if (advanceClockPastTtl.get()) {
            clockNs.addAndGet(PartyModels.ENTER_WAITING_TTL_NS + 1L);
          }
          return new MemberMazeEligibility(power.get(), 10);
        },
        clockNs);

    Session alice = makeSession(sm, 50, "Alice", "TownA");
    Session bob = makeSession(sm, 51, "Bob", "TownA");
    int serial = parties.createParty(
        alice, "Cleanup", "TownA", 3001, "ParallelMaze_Stage", 1, 4, "", false)
        .party().partySerial();
    parties.invite(alice, "Bob");
    parties.respondInvite(bob, 0);
    parties.setReady(alice, true);

    // 1) 迷宫校验抛出异常 -> 挂起状态必须被 finally 安全清理，不卡死队伍。
    throwOnLookup.set(true);
    boolean threw = false;
    try {
      parties.startEnterWaiting(alice, 2);
    } catch (IllegalStateException expected) {
      threw = true;
    }
    check(threw, "simulated exception propagated");
    throwOnLookup.set(false);
    check(!parties.getPartyInfo(serial).enterWaiting(), "enterWaiting false after lookup exception");
    check(parties.changePartyInfo(
        alice, serial, "AfterEx", "TownA", 3001, 1, 4, "", false).status() == Status.OK,
        "changePartyInfo works after lookup exception cleanup");

    // 2) 迷宫战力校验失败 -> 清理挂起状态，后续可恢复。
    power.set(100L);
    ActionResult denied = parties.startEnterWaiting(alice, 2);
    check(denied.status() == Status.INVALID_STATE, "low power denied");
    check(!parties.getPartyInfo(serial).enterWaiting(), "enterWaiting false after validation denial");

    // 3) 迷宫校验超时 -> 返回 ENTER_WAITING_TIMEOUT 并清理挂起状态，不卡死队伍。
    power.set(60_000L);
    advanceClockPastTtl.set(true);
    ActionResult timedOut = parties.startEnterWaiting(alice, 2);
    check(timedOut.status() == Status.INVALID_STATE
        && "ENTER_WAITING_TIMEOUT".equals(timedOut.message()),
        "expired pending maze lookup rejected with ENTER_WAITING_TIMEOUT, got: " + timedOut);
    advanceClockPastTtl.set(false);
    check(!parties.getPartyInfo(serial).enterWaiting(), "enterWaiting false after timeout");

    // 4) 恢复正常后可顺利进入等进本。
    ActionResult recovered = parties.startEnterWaiting(alice, 2);
    check(recovered.status() == Status.NOT_READY && recovered.party().enterWaiting(),
        "party recovers cleanly and enters waiting after failures/timeout, got: " + recovered);
  }

  public static void main(String[] args) throws Exception {
    testStageDifficultyRegionChangeResetsNonLeaderReady();
    testMetadataOnlyChangePreservesReady();
    testReentrantStartEnterWaitingBlocked();
    testConcurrentMazeStartEnterWaitingAndSwapBlocked();
    testChangePartyInfoBlockedDuringEnterWaitingAndActiveRun();
    testAsyncMazeFailureExceptionAndTimeoutCleanup();
    System.out.println("PASS: L139EnterWaitingAndBaitSwitchTest (all 6 suites)");
  }
}
