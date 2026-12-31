// 【模块职责】验证 L094 存量 5 秒重连误踢基线、防线胶囊 5 秒归队存活、队长失联超时移交与孤儿房间清零。
// 【上游入口与下游输出】独立 main 与 runAll 入口供单测及 ChaosNetworkPartitionDropTest 调用；驱动真实 PartyRuntimeService。
// 【线程模型与不变量】使用确定性纳秒/毫秒时钟推进宽限与 TTL；并发定时调度测试在退出前关闭后台线程。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L094 胶囊后须全量运行本测试并确保无存量文件变更。

package org.jfzr.loadlab;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyModels;
import org.jfzr.party.PartyModels.PartySnapshot;
import org.jfzr.party.PartyModels.Status;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.redteam.guards.L094_PartyReconnectMaintenanceGuard;
import org.jfzr.redteam.guards.L094_PartyReconnectMaintenanceGuard.MaintenanceTickResult;
import org.jfzr.redteam.guards.L094_PartyReconnectMaintenanceGuard.RejoinOutcome;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L094_PartyReconnectMaintenanceTest {
  private static final long FIVE_SECONDS_MS = 5_000L;
  private static final long FIVE_SECONDS_NS = TimeUnit.SECONDS.toNanos(5);
  private static final long GRACE_MS = PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS;

  private record Fixture(
      SessionManager sessions,
      PartyRuntimeService parties,
      Map<Integer, List<Integer>> rxOps,
      AtomicLong clockNs,
      AtomicLong clockMs,
      Session alice,
      Session bob,
      int partySerial) {}

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("L094 FAILED: " + msg);
    }
  }

  private static Session makeSession(SessionManager sm, int charId, String name, String stage) {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session s = new Session("l094-" + charId + "-" + System.nanoTime(), ch, Stage.GAME);
    s.account(name);
    s.characterId(charId);
    s.playerSerial(100 + charId);
    s.villageEntry(true);
    s.currentStage(stage);
    s.combatSector("S1");
    s.identityFrameSent(true);
    s.villageASent(true);
    s.sceneIdentity(
        new RoleBusinessFrames.Scene(
            100 + charId, 1, 1, "town", 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, charId, false, true));
    sm.add(s);
    return s;
  }

  private static void dropSession(SessionManager sm, Session s) {
    s.channel().close().syncUninterruptibly();
    sm.remove(s);
  }

  private static Fixture makeActiveRunFixture() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Integer>> rxOps = new HashMap<>();
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
    AtomicLong clockMs = new AtomicLong(1_700_000_000_000L);
    PartyRuntimeService parties =
        new PartyRuntimeService(
            sm,
            new RoomInviteLobbyService(),
            stage -> true,
            (peer, pkt) ->
                rxOps.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt.opcode()),
            null,
            Map.of(),
            null,
            null,
            null,
            GRACE_MS,
            clockNs::get,
            clockMs::get);
    Session alice = makeSession(sm, 101, "Alice", "TownA");
    Session bob = makeSession(sm, 102, "Bob", "TownA");
    var created = parties.createParty(alice, "L094Raid", "TownA", 101, "TownA", 2, 4, "", false);
    check(created.status() == Status.OK, "createParty ok");
    check(parties.invite(alice, "Bob").status() == Status.OK, "invite Bob ok");
    check(parties.respondInvite(bob, 0).status() == Status.OK, "Bob accept ok");
    check(parties.setReady(alice, true).status() == Status.OK, "Alice ready");
    check(parties.setReady(bob, true).status() == Status.OK, "Bob ready");
    check(parties.startEnterWaiting(alice, 1).status() == Status.OK, "launch dungeon run ok");
    int partySerial = created.party().partySerial();
    alice.dungeonRunId("l094-run-" + partySerial);
    alice.villageEntry(false);
    bob.dungeonRunId("l094-run-" + partySerial);
    bob.villageEntry(false);
    parties.notifyMemberStageChanged(alice, "DungeonStage1", false);
    parties.notifyMemberStageChanged(bob, "DungeonStage1", false);
    check(parties.dungeonSync().hasActiveRun(partySerial), "active run registered");
    rxOps.values().forEach(List::clear);
    return new Fixture(sm, parties, rxOps, clockNs, clockMs, alice, bob, partySerial);
  }

  private static void advanceClock(Fixture f, long deltaMs) {
    f.clockMs.addAndGet(deltaMs);
    f.clockNs.addAndGet(TimeUnit.MILLISECONDS.toNanos(deltaMs));
  }

  public static void testBaseline5sReconnectFalselyKicked() {
    Fixture f = makeActiveRunFixture();
    dropSession(f.sessions, f.bob);
    f.parties.onDisconnect(f.bob);
    advanceClock(f, FIVE_SECONDS_MS);

    Session bobReconnected = makeSession(f.sessions, 102, "Bob", "DungeonStage1");
    bobReconnected.dungeonRunId("l094-run-" + f.partySerial);
    bobReconnected.villageEntry(false);

    // Baseline: login restore does NOT invoke tryRejoinActiveRun -> stale disconnected marker stays.
    f.parties.completePartyRun(f.partySerial);
    PartySnapshot bobParty = f.parties.getMyPartyInfo(102);
    boolean memberStillInPartyAfter5sReconnectAndRunEnd = bobParty != null;
    boolean reconnectedMemberFalselyKicked = !memberStillInPartyAfter5sReconnectAndRunEnd;
    check(reconnectedMemberFalselyKicked, "baseline must reproduce 5s reconnect false kick");
    check(!memberStillInPartyAfter5sReconnectAndRunEnd, "baseline Bob unexpectedly remained");
  }

  public static void testGuarded5sReconnectMemberSurvivesRunEnd() {
    Fixture f = makeActiveRunFixture();
    try (var guard =
        new L094_PartyReconnectMaintenanceGuard(f.parties, f.sessions, f.clockNs::get, 0L)) {
      guard.trackParty(f.partySerial, 101);

      dropSession(f.sessions, f.bob);
      f.parties.onDisconnect(f.bob);
      advanceClock(f, FIVE_SECONDS_MS);

      Session bobReconnected = makeSession(f.sessions, 102, "Bob", "DungeonStage1");
      bobReconnected.dungeonRunId("l094-run-" + f.partySerial);
      bobReconnected.villageEntry(false);

      RejoinOutcome outcome = guard.rejoinOnLogin(bobReconnected);
      check(outcome.attempted() && outcome.rejoined(), "guard rejoinOnLogin must succeed");
      check(outcome.status() == Status.OK, "rejoin status must be OK");
      check(outcome.partySerial() == f.partySerial, "rejoin partySerial matches");
      check(outcome.run() != null && !outcome.runId().isBlank(), "rejoin run snapshot present");
      check(
          f.rxOps.getOrDefault(102, List.of()).contains(PartyModels.OP_S2C_PARTY_INFO_RESULT),
          "rejoined member receives OP_S2C_PARTY_INFO_RESULT");

      f.parties.completePartyRun(f.partySerial);
      PartySnapshot bobParty = f.parties.getMyPartyInfo(102);
      boolean memberStillInPartyAfter5sReconnectAndRunEnd =
          bobParty != null && bobParty.members().size() == 2;
      boolean reconnectedMemberFalselyKicked = !memberStillInPartyAfter5sReconnectAndRunEnd;
      check(
          memberStillInPartyAfter5sReconnectAndRunEnd,
          "guarded member must stay in party after 5s reconnect and run end");
      check(!reconnectedMemberFalselyKicked, "guarded member must not be falsely kicked");
    }
  }

  public static void testGuarded5sReconnectLeaderSurvivesRunEnd() {
    Fixture f = makeActiveRunFixture();
    try (var guard =
        new L094_PartyReconnectMaintenanceGuard(f.parties, f.sessions, f.clockNs::get, 0L)) {
      guard.trackParty(f.partySerial, 101);

      dropSession(f.sessions, f.alice);
      f.parties.onDisconnect(f.alice);
      advanceClock(f, FIVE_SECONDS_MS);

      Session aliceReconnected = makeSession(f.sessions, 101, "Alice", "DungeonStage1");
      aliceReconnected.dungeonRunId("l094-run-" + f.partySerial);
      aliceReconnected.villageEntry(false);

      RejoinOutcome outcome = guard.rejoinOnLogin(aliceReconnected);
      check(outcome.rejoined(), "leader 5s reconnect succeeds");
      f.parties.completePartyRun(f.partySerial);
      PartySnapshot after = f.parties.getPartyInfo(f.partySerial);
      check(after != null && after.leaderCharId() == 101, "leader retains leadership after run");
      check(after.members().size() == 2, "both members remain after leader 5s reconnect");
    }
  }

  public static void testExpiredLeaderDisconnectTriggersHandover() {
    Fixture f = makeActiveRunFixture();
    try (var guard =
        new L094_PartyReconnectMaintenanceGuard(f.parties, f.sessions, f.clockNs::get, 0L)) {
      guard.trackParty(f.partySerial, 101);

      dropSession(f.sessions, f.alice);
      f.parties.onDisconnect(f.alice);

      advanceClock(f, GRACE_MS / 2);
      MaintenanceTickResult midTick = guard.forceTickOnce();
      check(midTick.executed() && !midTick.failed(), "mid-grace maintenance tick succeeds");
      PartySnapshot midSnap = f.parties.getPartyInfo(f.partySerial);
      check(midSnap != null && midSnap.leaderCharId() == 101, "leader kept during grace window");

      advanceClock(f, (GRACE_MS / 2) + 1_000L);
      MaintenanceTickResult expiredTick = guard.forceTickOnce();
      check(expiredTick.executed() && !expiredTick.failed(), "post-grace tick succeeds");
      check(expiredTick.leaderHandoverCount() == 1, "maintenance tick records 1 leader handover");
      PartySnapshot afterSnap = f.parties.getPartyInfo(f.partySerial);
      check(afterSnap != null && afterSnap.leaderCharId() == 102, "Bob promoted to party leader");
      check(afterSnap.members().size() == 1, "expired disconnected leader removed from party");
      check(
          f.rxOps.getOrDefault(102, List.of()).contains(PartyModels.OP_S2C_SET_LEADER),
          "Bob notified with OP_S2C_SET_LEADER");
    }
  }

  public static void testAllDisconnectedAndStaleRunsLeaveZeroOrphanRooms() {
    Fixture f = makeActiveRunFixture();
    try (var guard =
        new L094_PartyReconnectMaintenanceGuard(f.parties, f.sessions, f.clockNs::get, 0L)) {
      guard.trackParty(f.partySerial, 101);

      // Leader disconnects and expires -> Bob becomes leader; then Bob disconnects -> empty party cleaned.
      dropSession(f.sessions, f.alice);
      f.parties.onDisconnect(f.alice);
      advanceClock(f, GRACE_MS + 1_000L);
      guard.forceTickOnce();
      check(f.parties.getPartyInfo(f.partySerial).leaderCharId() == 102, "Bob took over");

      dropSession(f.sessions, f.bob);
      f.parties.onDisconnect(f.bob);
      MaintenanceTickResult cleanupTick = guard.forceTickOnce();
      check(cleanupTick.expiredPartyCleanupCount() == 1, "empty party untracked & cleaned");
      check(f.parties.getPartyInfo(f.partySerial) == null, "orphan party removed");
      check(!f.parties.dungeonSync().hasActiveRun(f.partySerial), "orphan dungeon run == 0");
      check(guard.metrics().trackedPartyCount() == 0, "tracked party count == 0");
    }

    // Also verify stale idle run timeout (> RUN_MAX_IDLE_TTL_NS) is reclaimed by tickMaintenance.
    Fixture f2 = makeActiveRunFixture();
    try (var guard2 =
        new L094_PartyReconnectMaintenanceGuard(f2.parties, f2.sessions, f2.clockNs::get, 0L)) {
      guard2.trackParty(f2.partySerial, 101);
      long overIdleMs = TimeUnit.NANOSECONDS.toMillis(PartyModels.RUN_MAX_IDLE_TTL_NS) + 1_000L;
      advanceClock(f2, overIdleMs);
      MaintenanceTickResult staleTick = guard2.forceTickOnce();
      check(staleTick.serviceReconciledCount() >= 1, "stale idle run reclaimed by tickMaintenance");
      check(!f2.parties.dungeonSync().hasActiveRun(f2.partySerial), "orphan stale run == 0");
    }
  }

  public static void testReentrancyGuardAndExceptionIsolationAndScheduler() throws Exception {
    Fixture f = makeActiveRunFixture();
    AtomicReference<L094_PartyReconnectMaintenanceGuard> guardRef = new AtomicReference<>();
    AtomicBoolean nestedSkipped = new AtomicBoolean(false);
    AtomicInteger abortCallbacks = new AtomicInteger(0);
    CountDownLatch secondTickLatch = new CountDownLatch(2);

    f.parties.setDungeonEventListener(
        new PartyDungeonSync.DungeonEventListener() {
          @Override
          public void onRunAborted(PartyDungeonSync.RunSnapshot run, String reason) {
            int call = abortCallbacks.incrementAndGet();
            MaintenanceTickResult nested = guardRef.get().forceTickOnce();
            nestedSkipped.set(nested.skippedReentrant());
            if (call == 1) {
              throw new RuntimeException("simulated-l094-listener-fault");
            }
          }
        });

    try (var guard =
        new L094_PartyReconnectMaintenanceGuard(f.parties, f.sessions, f.clockNs::get, 0L)) {
      guardRef.set(guard);
      guard.trackParty(f.partySerial, 101);
      long overIdleMs = TimeUnit.NANOSECONDS.toMillis(PartyModels.RUN_MAX_IDLE_TTL_NS) + 1_000L;
      advanceClock(f, overIdleMs);

      MaintenanceTickResult faultTick = guard.forceTickOnce();
      check(nestedSkipped.get(), "reentrant tick inside listener must be skipped");
      check(faultTick.failed(), "listener RuntimeException must be isolated and reported");
      check(guard.metrics().skippedReentrant() >= 1, "reentrant skip metric incremented");
      check(guard.metrics().maintenanceErrors() >= 1, "maintenance error metric incremented");

      // Verify scheduler continues running healthy ticks after an isolated exception.
      long ticksBefore = guard.metrics().maintenanceTicks();
      check(guard.startScheduler(20L), "scheduler starts cleanly");
      long deadline = System.nanoTime() + FIVE_SECONDS_NS;
      while (System.nanoTime() < deadline) {
        if (guard.metrics().maintenanceTicks() >= ticksBefore + 2) {
          secondTickLatch.countDown();
          secondTickLatch.countDown();
          break;
        }
        Thread.sleep(15L);
      }
      check(
          secondTickLatch.await(100, TimeUnit.MILLISECONDS),
          "periodic scheduler must continue ticking after isolated error");
    }
  }

  public static void runAll() throws Exception {
    testBaseline5sReconnectFalselyKicked();
    testGuarded5sReconnectMemberSurvivesRunEnd();
    testGuarded5sReconnectLeaderSurvivesRunEnd();
    testExpiredLeaderDisconnectTriggersHandover();
    testAllDisconnectedAndStaleRunsLeaveZeroOrphanRooms();
    testReentrancyGuardAndExceptionIsolationAndScheduler();
  }

  public static void main(String[] args) throws Exception {
    runAll();
    System.out.println("L094_PartyReconnectMaintenanceTest PASSED (6/6 scenarios)");
  }
}
