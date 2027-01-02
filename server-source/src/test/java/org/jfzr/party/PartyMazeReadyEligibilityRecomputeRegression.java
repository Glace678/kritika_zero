// 【模块职责】验证组队平行迷宫全员就绪二阶段锁外重算战力与解锁阶层、踢人/离队触发结算及立即进本去重。
// 【上游入口与下游输出】独立 main 入口驱动 PartyRuntimeService；断言副本注册、等待态复位、锁外回调与 S2C 广播顺序。
// 【线程模型与不变量】通过并发读探针与 Thread.holdsLock 验证 memberEligibility 回调严禁持有 PartyState 锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】先运行 server-source/build.py，再编译并运行本类 main 方法验证。

package org.jfzr.party;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyModels.MemberProfile;
import org.jfzr.party.PartyModels.Status;
import org.jfzr.party.PartyRuntimeService.MemberMazeEligibility;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageReferences;

public final class PartyMazeReadyEligibilityRecomputeRegression {
  private static final String MAZE_STAGE = "ParallelMaze_Stage";
  private static final int MAZE_HASH = 30001;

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

  private static StageReferences.Maze makeMaze() {
    Map<Integer, ParallelMazeRules.Step> steps = Map.of(
        1, new ParallelMazeRules.Step(70, 1000, "B1", 50_000L, 0L, Map.of(), Map.of()),
        2, new ParallelMazeRules.Step(70, 2000, "B2", 100_000L, 0L, Map.of(), Map.of()),
        5, new ParallelMazeRules.Step(70, 5000, "B5", 150_000L, 0L, Map.of(), Map.of()));
    Map<Integer, ParallelMazeRules.Kind> kinds = Map.of(
        1, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(1, 5), 1));
    Map<String, ParallelMazeRules.Rank> ranks = Map.of(
        "NORMAL", new ParallelMazeRules.Rank(
            "NORMAL", 1, 5, new ParallelMazeRules.Range(0, 1), 0.0, "Bundle", null, Map.of()));
    ParallelMazeRules rules = new ParallelMazeRules(
        steps, kinds, ranks,
        new ParallelMazeRules.Range(1, 2), new ParallelMazeRules.Range(1, 1),
        5.0, List.of(), 0.5, 1, 1, 5, 5, 100);
    StageReferences.Branch branch = new StageReferences.Branch(
        "MazeSource", "BossSec", List.of("SecA"), Set.of());
    return new StageReferences.Maze(MAZE_STAGE, 180, 100, List.of(branch), Set.of(1, 2, 5), rules);
  }

  private static PartyRuntimeService newService(
      SessionManager sm,
      Map<Integer, List<Packet>> rx,
      Function<Session, MemberMazeEligibility> eligibility,
      Function<Session, MemberProfile> profileResolver) {
    return new PartyRuntimeService(
        sm,
        new RoomInviteLobbyService(),
        st -> true,
        (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
        null,
        Map.of(MAZE_HASH, MAZE_STAGE),
        makeMaze(),
        null,
        eligibility,
        null,
        PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS,
        System::nanoTime,
        System::currentTimeMillis,
        profileResolver,
        null,
        false);
  }

  private static Object readStateLock(PartyRuntimeService svc) throws Exception {
    Field f = PartyRuntimeService.class.getDeclaredField("state");
    f.setAccessible(true);
    return f.get(svc);
  }

  private static void assertLockFree(PartyRuntimeService svc, Object stateLock, int probeCharId) {
    check(!Thread.holdsLock(stateLock), "memberEligibility must not hold synchronized(state)");
    try {
      var snap = CompletableFuture
          .supplyAsync(() -> svc.getMyPartyInfo(probeCharId))
          .get(2, TimeUnit.SECONDS);
      check(snap != null, "concurrent getMyPartyInfo succeeded while memberEligibility ran");
    } catch (Exception e) {
      throw new AssertionError("synchronized(state) blocked concurrent read", e);
    }
  }

  private static boolean hasOpcode(Map<Integer, List<Packet>> rx, int charId, int opcode) {
    return rx.getOrDefault(charId, List.of()).stream().anyMatch(p -> p.opcode() == opcode);
  }

  private static int createTwoPlayerParty(
      PartyRuntimeService svc, Session alice, Session bob) {
    int serial = svc.createParty(alice, "Maze", "TownA", MAZE_HASH, MAZE_STAGE, 1, 4, "", false)
        .party().partySerial();
    check(svc.invite(alice, bob.account()).status() == Status.OK, "invite bob");
    check(svc.respondInvite(bob, 0).status() == Status.OK, "bob accept");
    return serial;
  }

  /** Case 1: Legit party with member.dps == 0 enters waiting then launches on all-ready. */
  private static void testLegitPartyZeroDpsTwoPhaseLaunch() throws Exception {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    PartyRuntimeService[] holder = new PartyRuntimeService[1];
    Object[] lockHolder = new Object[1];
    AtomicInteger calls = new AtomicInteger();

    PartyRuntimeService svc = newService(sm, rx, s -> {
      calls.incrementAndGet();
      assertLockFree(holder[0], lockHolder[0], s.characterId());
      return new MemberMazeEligibility(200_000L, 5);
    }, null);
    holder[0] = svc;
    lockHolder[0] = readStateLock(svc);

    Session alice = makeSession(sm, 1, "Alice", "TownA");
    Session bob = makeSession(sm, 2, "Bob", "TownA");
    int serial = createTwoPlayerParty(svc, alice, bob);
    check(svc.setReady(alice, true).status() == Status.OK, "alice ready");

    var waitRes = svc.startEnterWaiting(alice, 1);
    check(waitRes.status() == Status.NOT_READY && waitRes.party().enterWaiting(),
        "phase1 entered waiting, got: " + waitRes);
    check(waitRes.party().members().stream().allMatch(m -> m.dps() == 0),
        "in-memory member.dps remains 0");
    rx.values().forEach(List::clear);

    var readyRes = svc.setReady(bob, true);
    check(readyRes.status() == Status.OK, "bob setReady ok");
    check(svc.dungeonSync().hasActiveRun(serial), "active run launched after all-ready");
    check(!svc.getPartyInfo(serial).enterWaiting(), "enterWaiting reset after launch");
    check(hasOpcode(rx, 1, PartyModels.OP_S2C_COMPLETE_ENTER_WAITING),
        "Alice received OP_S2C_COMPLETE_ENTER_WAITING");
    check(hasOpcode(rx, 2, PartyModels.OP_S2C_COMPLETE_ENTER_WAITING),
        "Bob received OP_S2C_COMPLETE_ENTER_WAITING");
    check(!hasOpcode(rx, 1, PartyModels.OP_S2C_CANCEL_ENTER_WAITING),
        "Alice must not receive OP_S2C_CANCEL_ENTER_WAITING");
    check(!hasOpcode(rx, 2, PartyModels.OP_S2C_CANCEL_ENTER_WAITING),
        "Bob must not receive OP_S2C_CANCEL_ENTER_WAITING");
    List<Packet> alicePkts = rx.getOrDefault(1, List.of());
    int readyIdx = -1;
    int completeIdx = -1;
    for (int i = 0; i < alicePkts.size(); i++) {
      int op = alicePkts.get(i).opcode();
      if (op == PartyModels.OP_S2C_CHANGE_ENTER_WAITING_STATE && readyIdx < 0) {
        readyIdx = i;
      }
      if (op == PartyModels.OP_S2C_COMPLETE_ENTER_WAITING && completeIdx < 0) {
        completeIdx = i;
      }
    }
    check(readyIdx >= 0 && completeIdx > readyIdx,
        "OP_S2C_READY_STATE must precede OP_S2C_COMPLETE_ENTER_WAITING");
    check(calls.get() == 4, "2 calls in phase1 + 2 calls in phase2, got: " + calls.get());
  }

  /** Case 2: Combat power drop or unlocked step drop during enterWaiting cancels launch. */
  private static void testDriftDuringEnterWaitingCancelsLaunch() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong bobPower = new AtomicLong(200_000L);
    AtomicInteger bobMaxStep = new AtomicInteger(5);
    // Give Bob high in-memory dps so step-lock test proves UNLIMITED_STEP fallback is gone.
    Function<Session, MemberProfile> highDpsProfile =
        s -> new MemberProfile(
            s.account(), 1, 70, 1000L, 1000L, 1000, 1000, 200_000L, 0, 0, 100, 0, false);
    PartyRuntimeService svc = newService(sm, rx, s -> {
      if (s.characterId() == 2) {
        return new MemberMazeEligibility(bobPower.get(), bobMaxStep.get());
      }
      return new MemberMazeEligibility(200_000L, 5);
    }, highDpsProfile);

    Session alice = makeSession(sm, 1, "Alice", "TownA");
    Session bob = makeSession(sm, 2, "Bob", "TownA");
    int serial = createTwoPlayerParty(svc, alice, bob);

    // 2a: Bob unequips gear -> combat power drops below step 1 threshold (50_000).
    check(svc.setReady(alice, true).status() == Status.OK, "alice ready 2a");
    check(svc.startEnterWaiting(alice, 1).status() == Status.NOT_READY, "waiting 2a");
    bobPower.set(1_000L);
    rx.values().forEach(List::clear);

    svc.setReady(bob, true);
    check(!svc.dungeonSync().hasActiveRun(serial), "2a: no run launched on power drop");
    check(!svc.getPartyInfo(serial).enterWaiting(), "2a: enterWaiting reset");
    check(hasOpcode(rx, 1, PartyModels.OP_S2C_CANCEL_ENTER_WAITING), "2a: Alice got cancel");
    check(hasOpcode(rx, 2, PartyModels.OP_S2C_CANCEL_ENTER_WAITING), "2a: Bob got cancel");
    check(!hasOpcode(rx, 1, PartyModels.OP_S2C_COMPLETE_ENTER_WAITING), "2a: no complete sent");

    // 2b: Bob keeps high combat power (and high in-memory dps), but maxUnlockedStep drops to 0.
    bobPower.set(200_000L);
    bobMaxStep.set(5);
    check(svc.setReady(alice, true).status() == Status.OK, "alice ready 2b");
    check(svc.startEnterWaiting(alice, 1).status() == Status.NOT_READY, "waiting 2b");
    bobMaxStep.set(0);
    rx.values().forEach(List::clear);

    svc.setReady(bob, true);
    check(!svc.dungeonSync().hasActiveRun(serial), "2b: no run launched on step lock drift");
    check(!svc.getPartyInfo(serial).enterWaiting(), "2b: enterWaiting reset");
    check(hasOpcode(rx, 1, PartyModels.OP_S2C_CANCEL_ENTER_WAITING), "2b: Alice got cancel");
    check(!hasOpcode(rx, 1, PartyModels.OP_S2C_COMPLETE_ENTER_WAITING), "2b: no complete sent");
  }

  /** Case 3: Kick or leave triggers lock-free recompute for remaining ready members. */
  private static void testKickAndLeaveTriggerLockFreeRecompute(boolean useKick, boolean eligible)
      throws Exception {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    PartyRuntimeService[] holder = new PartyRuntimeService[1];
    Object[] lockHolder = new Object[1];
    AtomicLong bobPower = new AtomicLong(200_000L);
    AtomicBoolean lockFreeVerified = new AtomicBoolean(false);

    PartyRuntimeService svc = newService(sm, rx, s -> {
      assertLockFree(holder[0], lockHolder[0], s.characterId());
      lockFreeVerified.set(true);
      long power = s.characterId() == 2 ? bobPower.get() : 200_000L;
      return new MemberMazeEligibility(power, 5);
    }, null);
    holder[0] = svc;
    lockHolder[0] = readStateLock(svc);

    Session alice = makeSession(sm, 1, "Alice", "TownA");
    Session bob = makeSession(sm, 2, "Bob", "TownA");
    Session carol = makeSession(sm, 3, "Carol", "TownA");
    int serial = createTwoPlayerParty(svc, alice, bob);
    check(svc.invite(alice, "Carol").status() == Status.OK, "invite carol");
    check(svc.respondInvite(carol, 0).status() == Status.OK, "carol accept");

    check(svc.setReady(alice, true).status() == Status.OK, "alice ready");
    check(svc.setReady(bob, true).status() == Status.OK, "bob ready");
    check(svc.startEnterWaiting(alice, 1).status() == Status.NOT_READY, "3p waiting");

    if (!eligible) {
      bobPower.set(1_000L);
    }
    lockFreeVerified.set(false);
    rx.values().forEach(List::clear);

    var res = useKick ? svc.kick(alice, "Carol") : svc.leave(carol);
    check(res.status() == Status.OK, (useKick ? "kick" : "leave") + " ok");
    check(lockFreeVerified.get(), "phase2 eligibility ran lock-free on " + (useKick ? "kick" : "leave"));
    check(!svc.getPartyInfo(serial).enterWaiting(), "enterWaiting cleared");
    if (eligible) {
      check(svc.dungeonSync().hasActiveRun(serial), "eligible remaining party launched");
      check(hasOpcode(rx, 1, PartyModels.OP_S2C_COMPLETE_ENTER_WAITING), "complete broadcast");
      check(!hasOpcode(rx, 1, PartyModels.OP_S2C_CANCEL_ENTER_WAITING), "no cancel broadcast");
    } else {
      check(!svc.dungeonSync().hasActiveRun(serial), "ineligible remaining party blocked");
      check(hasOpcode(rx, 1, PartyModels.OP_S2C_CANCEL_ENTER_WAITING), "cancel broadcast");
      check(!hasOpcode(rx, 1, PartyModels.OP_S2C_COMPLETE_ENTER_WAITING), "no complete broadcast");
    }
  }

  /** Case 4: Immediate launch when all members are already ready calls eligibility once per member. */
  private static void testImmediateLaunchDoesNotDoubleQueryEligibility() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    Map<Integer, AtomicInteger> perMemberCalls = new ConcurrentHashMap<>();
    PartyRuntimeService svc = newService(sm, rx, s -> {
      perMemberCalls.computeIfAbsent(s.characterId(), k -> new AtomicInteger()).incrementAndGet();
      return new MemberMazeEligibility(200_000L, 5);
    }, null);

    Session alice = makeSession(sm, 1, "Alice", "TownA");
    Session bob = makeSession(sm, 2, "Bob", "TownA");
    int serial = createTwoPlayerParty(svc, alice, bob);
    check(svc.setReady(alice, true).status() == Status.OK, "alice ready");
    check(svc.setReady(bob, true).status() == Status.OK, "bob ready");

    var started = svc.startEnterWaiting(alice, 1);
    check(started.status() == Status.OK && "STARTED".equals(started.message()),
        "immediate launch succeeded, got: " + started);
    check(svc.dungeonSync().hasActiveRun(serial), "active run started immediately");
    check(perMemberCalls.get(1).get() == 1 && perMemberCalls.get(2).get() == 1,
        "each member eligibility queried exactly once, got: " + perMemberCalls);
  }

  /** Edge case: concurrent cancelEnterWaiting during phase-2 lock-free recompute exits silently. */
  private static void testConcurrentCancelDuringPhase2Recompute() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    PartyRuntimeService[] holder = new PartyRuntimeService[1];
    Session[] aliceRef = new Session[1];
    AtomicBoolean triggerCancel = new AtomicBoolean(false);

    PartyRuntimeService svc = newService(sm, rx, s -> {
      if (triggerCancel.compareAndSet(true, false)) {
        check(holder[0].cancelEnterWaiting(aliceRef[0]).status() == Status.OK,
            "concurrent cancelEnterWaiting succeeded while lock was released");
      }
      return new MemberMazeEligibility(200_000L, 5);
    }, null);
    holder[0] = svc;

    Session alice = makeSession(sm, 1, "Alice", "TownA");
    Session bob = makeSession(sm, 2, "Bob", "TownA");
    aliceRef[0] = alice;
    int serial = createTwoPlayerParty(svc, alice, bob);
    check(svc.setReady(alice, true).status() == Status.OK, "alice ready");
    check(svc.startEnterWaiting(alice, 1).status() == Status.NOT_READY, "waiting started");

    rx.values().forEach(List::clear);
    triggerCancel.set(true);
    var res = svc.setReady(bob, true);
    check(res.status() == Status.OK, "setReady finished cleanly");
    check(!svc.dungeonSync().hasActiveRun(serial), "no run launched after concurrent cancel");
    check(!svc.getPartyInfo(serial).enterWaiting(), "enterWaiting remains false");
    long cancelCount = rx.getOrDefault(1, List.of()).stream()
        .filter(p -> p.opcode() == PartyModels.OP_S2C_CANCEL_ENTER_WAITING)
        .count();
    check(cancelCount == 1, "exactly one cancel frame sent, got: " + cancelCount);
    check(!hasOpcode(rx, 1, PartyModels.OP_S2C_COMPLETE_ENTER_WAITING), "no complete frame sent");
  }

  public static void main(String[] args) throws Exception {
    testLegitPartyZeroDpsTwoPhaseLaunch();
    testDriftDuringEnterWaitingCancelsLaunch();
    testKickAndLeaveTriggerLockFreeRecompute(true, true);
    testKickAndLeaveTriggerLockFreeRecompute(true, false);
    testKickAndLeaveTriggerLockFreeRecompute(false, true);
    testKickAndLeaveTriggerLockFreeRecompute(false, false);
    testImmediateLaunchDoesNotDoubleQueryEligibility();
    testConcurrentCancelDuringPhase2Recompute();
    System.out.println("PASS: PartyMazeReadyEligibilityRecomputeRegression");
  }
}
