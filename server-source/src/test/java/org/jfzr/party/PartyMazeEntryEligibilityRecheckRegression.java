// 【模块职责】验证平行迷宫开本前无锁实时资格复检、DPS 缓存刷新、fail-closed 准入及并发状态变更放弃提交。
// 【上游入口与下游输出】独立 main 入口驱动 PartyRuntimeService、PartyDungeonSync 与 ParallelMazeRules。
// 【线程模型与不变量】使用 CountDownLatch 精确构造锁外资格回调并发窗口，断言无死锁、无误开本与无残留等待态。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 PartyRuntimeService 迷宫入本或等待状态机后须全量回归本用例。

package org.jfzr.party;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyModels.Status;
import org.jfzr.party.PartyRuntimeService.MemberMazeEligibility;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageReferences;

public final class PartyMazeEntryEligibilityRecheckRegression {
  private static final int MAZE_STAGE_HASH = 30001;
  private static final String MAZE_STAGE_ID = "ParallelMaze_Stage";

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAILED: " + msg);
    }
  }

  private static Session makeSession(SessionManager sm, int charId, String name) {
    var ch = new EmbeddedChannel();
    var s = new Session("s-" + charId, ch, Stage.GAME);
    s.account(name);
    s.characterId(charId);
    s.playerSerial(100 + charId);
    s.villageEntry(true);
    s.currentStage("TownA");
    s.combatSector("S1");
    s.identityFrameSent(true);
    s.villageASent(true);
    s.sceneIdentity(new RoleBusinessFrames.Scene(
        100 + charId, 1, 1, "town", 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, charId, false, true));
    sm.add(s);
    return s;
  }

  private static StageReferences.Maze makeMazeConfig() {
    Map<Integer, ParallelMazeRules.Step> levels = new LinkedHashMap<>();
    levels.put(1, new ParallelMazeRules.Step(70, 1000, "Boss1", 1_000L, 0L, Map.of(), Map.of()));
    levels.put(2, new ParallelMazeRules.Step(70, 2000, "Boss2", 1_000L, 0L, Map.of(), Map.of()));
    levels.put(3, new ParallelMazeRules.Step(70, 3000, "Boss3", 1_000L, 0L, Map.of(), Map.of()));
    Map<Integer, ParallelMazeRules.Kind> kinds =
        Map.of(1, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(1, 3), 1));
    Map<String, ParallelMazeRules.Rank> ranks =
        Map.of(
            "Normal",
            new ParallelMazeRules.Rank(
                "Normal",
                10,
                100,
                new ParallelMazeRules.Range(1, 1),
                1.0,
                "BundleA",
                new ParallelMazeRules.Points("BundleA", "PointItem", 10),
                Map.of()));
    ParallelMazeRules rules =
        new ParallelMazeRules(
            levels,
            kinds,
            ranks,
            new ParallelMazeRules.Range(10, 10),
            new ParallelMazeRules.Range(1, 1),
            5.0,
            List.of("Buff_Atk"),
            0.5,
            1,
            0,
            50,
            20,
            500);
    StageReferences.Branch branch =
        new StageReferences.Branch("MazeSourceStage", "BossSector", List.of("S1", "S2"), Set.of());
    return new StageReferences.Maze(
        MAZE_STAGE_ID, 600, 100, List.of(branch), Set.of(1, 2, 3), rules);
  }

  private static PartyRuntimeService makeMazeService(
      SessionManager sm,
      Map<Integer, List<Packet>> rx,
      AtomicLong clockNs,
      AtomicLong clockMs,
      Function<Session, MemberMazeEligibility> eligibilityLookup) {
    return new PartyRuntimeService(
        sm,
        new RoomInviteLobbyService(),
        st -> true,
        (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
        null,
        Map.of(MAZE_STAGE_HASH, MAZE_STAGE_ID),
        makeMazeConfig(),
        null,
        eligibilityLookup,
        PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS,
        clockNs::get,
        clockMs::get,
        null,
        null,
        false);
  }

  private static long memberDps(PartyModels.PartySnapshot snap, int charId) {
    return snap.members().stream()
        .filter(m -> m.characterId() == charId)
        .findFirst()
        .orElseThrow(() -> new AssertionError("missing member " + charId))
        .dps();
  }

  /** 场景 A：等待期间队员战力与解锁层数失效后点击准备，必须在锁外重新校验并拒绝开本、取消等待。 */
  private static void testScenarioA_WaitingWindowDegradationRejectedOnReady() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new ConcurrentHashMap<>();
    AtomicLong clockNs = new AtomicLong(10_000_000_000L);
    AtomicLong clockMs = new AtomicLong(1_000_000L);
    AtomicInteger eligCalls = new AtomicInteger();
    AtomicBoolean lockFreeDuringReadyRecheck = new AtomicBoolean(false);
    Map<Integer, MemberMazeEligibility> liveElig = new ConcurrentHashMap<>();
    liveElig.put(1, new MemberMazeEligibility(20_000L, 3));
    liveElig.put(2, new MemberMazeEligibility(20_000L, 3));

    PartyRuntimeService[] holder = new PartyRuntimeService[1];
    PartyRuntimeService parties =
        makeMazeService(
            sm,
            rx,
            clockNs,
            clockMs,
            session -> {
              int call = eligCalls.incrementAndGet();
              if (call > 2) {
                try {
                  var snap =
                      CompletableFuture.supplyAsync(() -> holder[0].getMyPartyInfo(session.characterId()))
                          .get(2, TimeUnit.SECONDS);
                  check(snap != null, "lock-free read during setReady eligibility recheck");
                  lockFreeDuringReadyRecheck.set(true);
                } catch (Exception ex) {
                  throw new AssertionError("PartyState lock held during setReady recheck", ex);
                }
              }
              return liveElig.get(session.characterId());
            });
    holder[0] = parties;

    Session alice = makeSession(sm, 1, "Alice");
    Session bob = makeSession(sm, 2, "Bob");
    int serial =
        parties
            .createParty(alice, "MazeA", "TownA", MAZE_STAGE_HASH, MAZE_STAGE_ID, 1, 4, "", false)
            .party()
            .partySerial();
    check(parties.invite(alice, "Bob").status() == Status.OK, "invite Bob ok");
    check(parties.respondInvite(bob, 0).status() == Status.OK, "Bob accept ok");
    check(parties.setReady(alice, true).status() == Status.OK, "Alice ready");

    var waiting = parties.startEnterWaiting(alice, 2);
    check(waiting.status() == Status.NOT_READY && waiting.party().enterWaiting(), "entered waiting");
    int callsBeforeReady = eligCalls.get();
    check(callsBeforeReady == 2, "expected 2 eligibility calls before ready, got " + callsBeforeReady);

    // 等待期间 Bob 脱装且失去 2 层资格
    liveElig.put(2, new MemberMazeEligibility(100L, 1));
    rx.values().forEach(List::clear);

    var readyRes = parties.setReady(bob, true);
    check(readyRes.status() == Status.OK, "setReady returns OK");
    check(eligCalls.get() == callsBeforeReady + 2,
        "eligibility lookup must be re-triggered for both members on ready, got " + eligCalls.get());
    check(lockFreeDuringReadyRecheck.get(), "setReady eligibility recheck ran lock-free");
    check(!parties.dungeonSync().hasActiveRun(serial), "launched must be false when eligibility degraded");
    var snap = parties.getPartyInfo(serial);
    check(!snap.enterWaiting(), "enterWaiting must be false after cancellation");
    check(memberDps(snap, 2) == 100L, "Bob cached dps refreshed to 100, got " + memberDps(snap, 2));
    check(
        rx.getOrDefault(1, List.of()).stream()
            .anyMatch(p -> p.opcode() == PartyModels.OP_S2C_CANCEL_ENTER_WAITING),
        "Alice received OP_S2C_CANCEL_ENTER_WAITING");
    check(
        rx.getOrDefault(2, List.of()).stream()
            .anyMatch(p -> p.opcode() == PartyModels.OP_S2C_CANCEL_ENTER_WAITING),
        "Bob received OP_S2C_CANCEL_ENTER_WAITING");
  }

  /** 场景 B：全员缓存 member.dps == 0、已准备且实时资格达标的合法队伍发起 3 层迷宫，必须成功开本。 */
  private static void testScenarioB_ZeroCachedDpsValidReadyPartyLaunchesStep3() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clockNs = new AtomicLong(20_000_000_000L);
    AtomicLong clockMs = new AtomicLong(2_000_000L);
    PartyRuntimeService parties =
        makeMazeService(
            sm,
            rx,
            clockNs,
            clockMs,
            session -> new MemberMazeEligibility(20_000L, 3));

    Session alice = makeSession(sm, 11, "AliceB");
    Session bob = makeSession(sm, 12, "BobB");
    int serial =
        parties
            .createParty(alice, "MazeB", "TownA", MAZE_STAGE_HASH, MAZE_STAGE_ID, 1, 4, "", false)
            .party()
            .partySerial();
    check(parties.invite(alice, "BobB").status() == Status.OK, "invite BobB ok");
    check(parties.respondInvite(bob, 0).status() == Status.OK, "BobB accept ok");
    var beforeSnap = parties.getPartyInfo(serial);
    check(memberDps(beforeSnap, 11) == 0L && memberDps(beforeSnap, 12) == 0L,
        "initial cached member.dps must be 0");

    check(parties.setReady(alice, true).status() == Status.OK, "AliceB ready");
    check(parties.setReady(bob, true).status() == Status.OK, "BobB ready");
    rx.values().forEach(List::clear);

    var started = parties.startEnterWaiting(alice, 3);
    check(started.status() == Status.OK && "STARTED".equals(started.message()),
        "valid ready party must launch step 3 immediately, got: " + started);
    var run = parties.dungeonSync().snapshot(serial);
    check(run != null && run.parallelMazeStep() == 3, "RunSnapshot registered for step 3");
    var afterSnap = parties.getPartyInfo(serial);
    check(!afterSnap.enterWaiting(), "enterWaiting reset after launch");
    check(memberDps(afterSnap, 11) == 20_000L && memberDps(afterSnap, 12) == 20_000L,
        "cached member.dps refreshed to 20000 after real-time lookup");
    check(
        rx.getOrDefault(11, List.of()).stream()
            .anyMatch(p -> p.opcode() == PartyModels.OP_S2C_COMPLETE_ENTER_WAITING),
        "OP_S2C_COMPLETE_ENTER_WAITING broadcast on launch");
  }

  /** 并发场景 C1：锁外采集期间队长取消等待，setReady 必须放弃提交且不启动迷宫。 */
  private static void testConcurrentCancelDuringLockFreeReadyRecheckAbortsLaunch() throws Exception {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new ConcurrentHashMap<>();
    AtomicLong clockNs = new AtomicLong(30_000_000_000L);
    AtomicLong clockMs = new AtomicLong(3_000_000L);
    CountDownLatch enteredRecheck = new CountDownLatch(1);
    CountDownLatch releaseRecheck = new CountDownLatch(1);
    AtomicBoolean pauseNext = new AtomicBoolean(false);

    PartyRuntimeService parties =
        makeMazeService(
            sm,
            rx,
            clockNs,
            clockMs,
            session -> {
              if (pauseNext.compareAndSet(true, false)) {
                enteredRecheck.countDown();
                try {
                  check(releaseRecheck.await(5, TimeUnit.SECONDS), "releaseRecheck timed out");
                } catch (InterruptedException ex) {
                  Thread.currentThread().interrupt();
                  throw new AssertionError(ex);
                }
              }
              return new MemberMazeEligibility(20_000L, 3);
            });

    Session alice = makeSession(sm, 21, "AliceC1");
    Session bob = makeSession(sm, 22, "BobC1");
    int serial =
        parties
            .createParty(alice, "MazeC1", "TownA", MAZE_STAGE_HASH, MAZE_STAGE_ID, 1, 4, "", false)
            .party()
            .partySerial();
    check(parties.invite(alice, "BobC1").status() == Status.OK, "invite BobC1 ok");
    check(parties.respondInvite(bob, 0).status() == Status.OK, "BobC1 accept ok");
    check(parties.setReady(alice, true).status() == Status.OK, "AliceC1 ready");
    check(parties.startEnterWaiting(alice, 2).status() == Status.NOT_READY, "waiting started");

    pauseNext.set(true);
    CompletableFuture<PartyModels.ActionResult> bobReadyFuture =
        CompletableFuture.supplyAsync(() -> parties.setReady(bob, true));
    check(enteredRecheck.await(5, TimeUnit.SECONDS), "Bob setReady entered lock-free lookup");

    // 锁外采集期间队长取消等待（同时证明未持锁）
    var cancelled = parties.cancelEnterWaiting(alice);
    check(cancelled.status() == Status.OK, "cancelEnterWaiting succeeded while lookup in flight");
    releaseRecheck.countDown();

    var readyRes = bobReadyFuture.get(5, TimeUnit.SECONDS);
    check(readyRes.status() == Status.OK, "bobReadyFuture completed cleanly");
    check(!parties.dungeonSync().hasActiveRun(serial), "cancelled waiting must not launch maze");
    check(!parties.getPartyInfo(serial).enterWaiting(), "party must not stay in enterWaiting");
  }

  /** 并发场景 C2：锁外采集期间成员离队且新队伍成员变动，原采集必须放弃提交不误开本。 */
  private static void testConcurrentLeaveDuringLockFreeReadyRecheckAbortsStaleCommit()
      throws Exception {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new ConcurrentHashMap<>();
    AtomicLong clockNs = new AtomicLong(40_000_000_000L);
    AtomicLong clockMs = new AtomicLong(4_000_000L);
    CountDownLatch enteredRecheck = new CountDownLatch(1);
    CountDownLatch releaseRecheck = new CountDownLatch(1);
    AtomicBoolean pauseNext = new AtomicBoolean(false);
    AtomicReference<MemberMazeEligibility> aliceLiveElig =
        new AtomicReference<>(new MemberMazeEligibility(20_000L, 3));

    PartyRuntimeService parties =
        makeMazeService(
            sm,
            rx,
            clockNs,
            clockMs,
            session -> {
              if (pauseNext.compareAndSet(true, false)) {
                enteredRecheck.countDown();
                try {
                  check(releaseRecheck.await(5, TimeUnit.SECONDS), "releaseRecheck timed out");
                } catch (InterruptedException ex) {
                  Thread.currentThread().interrupt();
                  throw new AssertionError(ex);
                }
                return new MemberMazeEligibility(20_000L, 3);
              }
              return session.characterId() == 31
                  ? aliceLiveElig.get()
                  : new MemberMazeEligibility(20_000L, 3);
            });

    Session alice = makeSession(sm, 31, "AliceC2");
    Session bob = makeSession(sm, 32, "BobC2");
    int serial =
        parties
            .createParty(alice, "MazeC2", "TownA", MAZE_STAGE_HASH, MAZE_STAGE_ID, 1, 4, "", false)
            .party()
            .partySerial();
    check(parties.invite(alice, "BobC2").status() == Status.OK, "invite BobC2 ok");
    check(parties.respondInvite(bob, 0).status() == Status.OK, "BobC2 accept ok");
    check(parties.setReady(alice, true).status() == Status.OK, "AliceC2 ready");
    check(parties.startEnterWaiting(alice, 2).status() == Status.NOT_READY, "waiting started");

    pauseNext.set(true);
    CompletableFuture<PartyModels.ActionResult> bobReadyFuture =
        CompletableFuture.supplyAsync(() -> parties.setReady(bob, true));
    check(enteredRecheck.await(5, TimeUnit.SECONDS), "Bob setReady entered lock-free lookup");

    // 锁外采集期间 Alice 战力失效且 Bob 离队；leave 路径会以新成员集合复检并取消等待，旧 setReady 必须放弃提交
    aliceLiveElig.set(new MemberMazeEligibility(100L, 1));
    var left = parties.leave(bob);
    check(left.status() == Status.OK, "Bob leave succeeded while lookup in flight");
    releaseRecheck.countDown();

    var readyRes = bobReadyFuture.get(5, TimeUnit.SECONDS);
    check(readyRes.status() == Status.OK, "stale setReady completed cleanly");
    check(!parties.dungeonSync().hasActiveRun(serial), "stale lookup must not launch maze");
    var snap = parties.getPartyInfo(serial);
    check(snap != null && snap.members().size() == 1 && !snap.enterWaiting(),
        "party remains consistent with only Alice and enterWaiting=false");
  }

  /** 校验 kick 清理未就绪成员后若剩余全员已就绪，同样执行锁外迷宫实时资格复检。 */
  private static void testKickTriggersLockFreeMazeRecheck() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new ConcurrentHashMap<>();
    AtomicLong clockNs = new AtomicLong(45_000_000_000L);
    AtomicLong clockMs = new AtomicLong(4_500_000L);
    AtomicInteger eligCalls = new AtomicInteger();
    Map<Integer, MemberMazeEligibility> liveElig = new ConcurrentHashMap<>();
    liveElig.put(51, new MemberMazeEligibility(20_000L, 3));
    liveElig.put(52, new MemberMazeEligibility(20_000L, 3));
    liveElig.put(53, new MemberMazeEligibility(20_000L, 3));

    PartyRuntimeService parties =
        makeMazeService(
            sm,
            rx,
            clockNs,
            clockMs,
            session -> {
              eligCalls.incrementAndGet();
              return liveElig.get(session.characterId());
            });

    Session alice = makeSession(sm, 51, "AliceKick");
    Session bob = makeSession(sm, 52, "BobKick");
    Session carol = makeSession(sm, 53, "CarolKick");
    int serial =
        parties
            .createParty(alice, "MazeKick", "TownA", MAZE_STAGE_HASH, MAZE_STAGE_ID, 1, 4, "", false)
            .party()
            .partySerial();
    check(parties.invite(alice, "BobKick").status() == Status.OK, "invite BobKick ok");
    check(parties.respondInvite(bob, 0).status() == Status.OK, "BobKick accept ok");
    check(parties.invite(alice, "CarolKick").status() == Status.OK, "invite CarolKick ok");
    check(parties.respondInvite(carol, 0).status() == Status.OK, "CarolKick accept ok");
    check(parties.setReady(alice, true).status() == Status.OK, "AliceKick ready");
    check(parties.setReady(bob, true).status() == Status.OK, "BobKick ready");

    var waiting = parties.startEnterWaiting(alice, 2);
    check(waiting.status() == Status.NOT_READY && waiting.party().enterWaiting(), "waiting started");
    int callsBeforeKick = eligCalls.get();

    // 等待期间 Bob 脱装失效，队长踢出未就绪的 Carol 后应重新采集资格并拒绝开本
    liveElig.put(52, new MemberMazeEligibility(100L, 1));
    var kicked = parties.kick(alice, "CarolKick");
    check(kicked.status() == Status.OK, "kick CarolKick ok");
    check(eligCalls.get() == callsBeforeKick + 2,
        "kick path must re-trigger eligibility lookup for remaining 2 members, got " + eligCalls.get());
    check(!parties.dungeonSync().hasActiveRun(serial), "kick path must not launch ineligible party");
    check(!parties.getPartyInfo(serial).enterWaiting(), "enterWaiting cleared after kick recheck denial");
  }

  /** 校验 fail-closed：已配置回调但返回 null 时，绝不静默退化为 UNLIMITED_STEP。 */
  private static void testNullEligibilityCallbackResultFailsClosed() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clockNs = new AtomicLong(50_000_000_000L);
    AtomicLong clockMs = new AtomicLong(5_000_000L);
    PartyRuntimeService parties = makeMazeService(sm, rx, clockNs, clockMs, session -> null);

    Session alice = makeSession(sm, 41, "AliceNull");
    parties.createParty(alice, "MazeNull", "TownA", MAZE_STAGE_HASH, MAZE_STAGE_ID, 1, 4, "", false);
    check(parties.setReady(alice, true).status() == Status.OK, "AliceNull ready");
    var denied = parties.startEnterWaiting(alice, 3);
    check(
        denied.status() == Status.INVALID_STATE
            && denied.message().startsWith("MAZE_ELIGIBILITY_UNAVAILABLE:"),
        "null eligibility result must fail closed, got: " + denied);
  }

  public static void main(String[] args) throws Exception {
    testScenarioA_WaitingWindowDegradationRejectedOnReady();
    testScenarioB_ZeroCachedDpsValidReadyPartyLaunchesStep3();
    testConcurrentCancelDuringLockFreeReadyRecheckAbortsLaunch();
    testConcurrentLeaveDuringLockFreeReadyRecheckAbortsStaleCommit();
    testKickTriggersLockFreeMazeRecheck();
    testNullEligibilityCallbackResultFailsClosed();
    System.out.println("PASS: PartyMazeEntryEligibilityRecheckRegression (all 6 cases)");
  }
}
