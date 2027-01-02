// 【模块职责】实弹回归测试 L095_VillageStreamSafetyGuard 的空坐标防御、O(1)脏空间追踪、静止切图反例、唤醒冷却与并发安全。
// 【上游入口与下游输出】构造 EmbeddedChannel 与真实 Session 夹具驱动 L095_VillageStreamSafetyGuard，全部断言失败即抛 AssertionError。
// 【线程模型与不变量】覆盖单线程确定性纳秒时钟与多线程并发压测；验证零 NPE、零嵌套锁冗余扫描与零残留引用。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更校验条件、250ms兜底窗口或50ms唤醒冷却契约后必须复跑本测试。
package org.jfzr.loadlab;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.net.aoi.VillageMotionFields;
import org.jfzr.redteam.guards.L095_VillageStreamSafetyGuard;
import org.jfzr.redteam.guards.L095_VillageStreamSafetyGuard.GuardStats;
import org.jfzr.redteam.guards.L095_VillageStreamSafetyGuard.IndexAction;
import org.jfzr.redteam.guards.L095_VillageStreamSafetyGuard.PeerIndexDecision;
import org.jfzr.redteam.guards.L095_VillageStreamSafetyGuard.SpaceSignature;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L095_VillageStreamSafetyGuardTest {
  private static final double SCALE = VillageMotionFields.DEFAULT_UNITS_PER_METRE;
  private static final long MS = 1_000_000L;

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static Session makeSession(
      int id, String town, String sector, float x, float z, boolean village) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session("l095-s-" + id, channel, Stage.GAME);
    session.characterId(id);
    session.playerSerial(20_000 + id);
    session.identityFrameSent(true);
    session.villageEntry(village);
    session.currentStage(town);
    session.combatSector(sector);
    session.scenePosition(new float[] {x, 0f, z});
    session.sceneDirection(new float[] {0f, 0f, 1f});
    return session;
  }

  private static void closeAll(List<Session> sessions) {
    for (Session session : sessions) {
      if (session.channel() instanceof EmbeddedChannel embedded) {
        embedded.finishAndReleaseAll();
      }
    }
  }

  private static void testNullPositionAndMalformedVectorDefense() {
    L095_VillageStreamSafetyGuard guard = new L095_VillageStreamSafetyGuard();
    List<Session> created = new ArrayList<>();
    try {
      Session valid = makeSession(1, "TownA", "Square", 120f, 340f, true);
      Session switching = makeSession(2, "TownA", "Square", 50f, 60f, true);
      Session dungeonPeer = makeSession(3, "Dungeon1", "SecA", 10f, 20f, false);
      created.add(valid);
      created.add(switching);
      created.add(dungeonPeer);

      // 1. Null session -> SKIP_PENDING
      PeerIndexDecision nullSession = guard.evaluatePeerForIndex(null, SCALE);
      require(nullSession.action() == IndexAction.SKIP_PENDING, "null session must SKIP_PENDING");

      // 2. Valid village peer -> INDEX with metric coordinates
      PeerIndexDecision ok = guard.evaluatePeerForIndex(valid, SCALE);
      require(ok.shouldIndex(), "valid peer must INDEX");
      require(Math.abs(ok.mx() - 12.0) < 1e-6 && Math.abs(ok.mz() - 34.0) < 1e-6,
          "metric coords mismatch: " + ok.mx() + "," + ok.mz());
      require(ok.spaceSignature().villageEntry() && ok.spaceSignature().stageRoom() == null,
          "village signature must clear stageRoom");

      // 3. Torn resetForCharacterSwitch window: scenePosition == null && identityFrameSent == true
      switching.scenePosition(null);
      require(switching.scenePosition() == null && switching.identityFrameSent(),
          "precondition failed: torn character-switch state not established");
      PeerIndexDecision torn = guard.evaluatePeerForIndex(switching, SCALE);
      require(torn.shouldRemoveAndPending(), "torn null pos must REMOVE_AND_PENDING");
      require(guard.stats().nullPosBlockedCount() == 1L,
          "nullPosBlockedCount must be 1, got " + guard.stats().nullPosBlockedCount());

      // 4. Malformed vectors: length 2, length 4, NaN, +/-Infinity
      assertInvalidVectorBlocked(guard, valid, new float[] {10f, 20f}, SCALE,
          VillageMotionFields.DEFAULT_MAX_WORLD_COORD, "len=2");
      assertInvalidVectorBlocked(guard, valid, new float[] {10f, 0f, 20f, 30f}, SCALE,
          VillageMotionFields.DEFAULT_MAX_WORLD_COORD, "len=4");
      assertInvalidVectorBlocked(guard, valid, new float[] {Float.NaN, 0f, 10f}, SCALE,
          VillageMotionFields.DEFAULT_MAX_WORLD_COORD, "NaN");
      assertInvalidVectorBlocked(guard, valid, new float[] {Float.POSITIVE_INFINITY, 0f, 10f}, SCALE,
          VillageMotionFields.DEFAULT_MAX_WORLD_COORD, "+Inf");
      assertInvalidVectorBlocked(guard, valid, new float[] {0f, 0f, Float.NEGATIVE_INFINITY}, SCALE,
          VillageMotionFields.DEFAULT_MAX_WORLD_COORD, "-Inf");

      // 5. Out-of-bounds under default maxWorldCoord and custom maxWorldCoord
      float beyondDefault = (float) (VillageMotionFields.DEFAULT_MAX_WORLD_COORD + 10.0);
      assertInvalidVectorBlocked(guard, valid, new float[] {beyondDefault, 0f, 0f}, SCALE,
          VillageMotionFields.DEFAULT_MAX_WORLD_COORD, "default-oob");
      assertInvalidVectorBlocked(guard, valid, new float[] {501f, 0f, 0f}, SCALE, 500.0, "custom-oob");
      PeerIndexDecision customOk = guard.evaluatePeerForIndex(
          valid, new float[] {500f, 0f, -500f}, null, SCALE, 500.0);
      require(customOk.shouldIndex(), "boundary coordinate within custom maxWorldCoord must INDEX");

      // 6. Non-village peer with stageRoom == null must be blocked
      PeerIndexDecision missingRoom = guard.evaluatePeerForIndex(
          dungeonPeer, new float[] {10f, 0f, 20f}, null, SCALE,
          VillageMotionFields.DEFAULT_MAX_WORLD_COORD);
      require(missingRoom.shouldRemoveAndPending(), "non-village stageRoom==null must REMOVE_AND_PENDING");
      PeerIndexDecision dungeonOk = guard.evaluatePeerForIndex(dungeonPeer, SCALE);
      require(dungeonOk.shouldIndex() && dungeonOk.spaceSignature().stageRoom() == dungeonPeer.stageRoom(),
          "non-village peer with valid stageRoom must INDEX");

      System.out.println("PASS: 1) null position & malformed vector defense");
    } finally {
      closeAll(created);
    }
  }

  private static void assertInvalidVectorBlocked(
      L095_VillageStreamSafetyGuard guard,
      Session session,
      float[] badPos,
      double scale,
      double maxWorldCoord,
      String label) {
    PeerIndexDecision decision =
        guard.evaluatePeerForIndex(session, badPos, null, scale, maxWorldCoord);
    require(decision.shouldRemoveAndPending(), "expected REMOVE_AND_PENDING for " + label);
  }

  private static void testDirtySpaceTracker500SessionsScalability() {
    L095_VillageStreamSafetyGuard guard = new L095_VillageStreamSafetyGuard();
    List<Session> sessions = new ArrayList<>(500);
    try {
      for (int i = 0; i < 500; i++) {
        Session s = makeSession(i + 1, "TownA", "Square", (i % 25) * 20f, (i / 25) * 20f, true);
        sessions.add(s);
        PeerIndexDecision dec = guard.evaluatePeerForIndex(s, SCALE);
        require(dec.shouldIndex(), "session " + i + " must index");
        guard.recordIndexedSpace(s, dec.spaceSignature());
      }
      guard.onColdSyncComplete(1_000L * MS);
      require(guard.dirtySpaceTracker().trackedSpaceCount() == 500, "expected 500 tracked spaces");

      // Steady state: 5,000 fast-path cycles with 0 drift -> 0 drained peers, 0 nested locks
      for (int i = 0; i < 5_000; i++) {
        List<Session> drained = guard.drainDirtyPeers();
        require(drained.isEmpty(), "steady state must drain 0 peers at iter " + i);
      }
      GuardStats steadyStats = guard.stats();
      require(steadyStats.dirtyRelocateCount() == 0L, "steady dirtyRelocateCount must be 0");
      require(steadyStats.fullScanAvoidedCount() == 5_000L,
          "expected 5000 avoided full scans, got " + steadyStats.fullScanAvoidedCount());

      // Localized drift: 3 sessions change sector/stage and mark dirty
      Session d0 = sessions.get(10);
      Session d1 = sessions.get(250);
      Session d2 = sessions.get(499);
      d0.combatSector("Market");
      d1.currentStage("TownB");
      d2.villageEntry(false);
      guard.markSpaceDirty(d0);
      guard.markSpaceDirty(d1);
      guard.markSpaceDirty(d2);

      List<Session> drainedOnce = guard.drainDirtyPeers();
      require(drainedOnce.size() == 3, "expected exactly 3 dirty peers, got " + drainedOnce.size());
      Set<Session> drainedSet = new HashSet<>(drainedOnce);
      require(drainedSet.contains(d0) && drainedSet.contains(d1) && drainedSet.contains(d2),
          "drained set must contain exact 3 drifted sessions");
      require(guard.drainDirtyPeers().isEmpty(), "subsequent drain must be empty");

      // Cleanup check via forget()
      for (Session s : sessions) {
        guard.forget(s);
      }
      require(guard.dirtySpaceTracker().trackedSpaceCount() == 0, "tracked spaces must be 0 after forget");
      require(guard.dirtySpaceTracker().pendingDirtyCount() == 0, "dirty set must be 0 after forget");
      System.out.println("PASS: 2) O(1) dirty space tracker & 500-session zero-drift scalability");
    } finally {
      closeAll(sessions);
    }
  }

  private static void testStationaryPeerCrossSpaceAntiMissedBroadcast() {
    L095_VillageStreamSafetyGuard guard = new L095_VillageStreamSafetyGuard();
    List<Session> created = new ArrayList<>();
    try {
      Session moverS = makeSession(101, "TownA", "EastGate", 100f, 100f, true);
      Session stationaryB = makeSession(102, "TownA", "Square", 105f, 100f, true);
      created.add(moverS);
      created.add(stationaryB);

      guard.recordIndexedSpace(moverS, SpaceSignature.fromSession(moverS));
      guard.recordIndexedSpace(stationaryB, SpaceSignature.fromSession(stationaryB));
      long t0 = 10_000L * MS;
      guard.onColdSyncComplete(t0);

      // (a) Stationary player B changes sector without sending any movement packet;
      //     write-side hook calls markSpaceDirty(B) -> immediate drain & reindex.
      stationaryB.combatSector("EastGate");
      guard.markSpaceDirty(stationaryB);
      List<Session> dirty = guard.drainDirtyPeers();
      require(dirty.size() == 1 && dirty.get(0) == stationaryB,
          "stationary peer B must be drained immediately after markSpaceDirty");
      SpaceSignature newSigB = SpaceSignature.fromSession(stationaryB);
      require(guard.dirtySpaceTracker().hasSpaceDrifted(stationaryB, newSigB),
          "tracker must detect space drift for B");
      guard.recordIndexedSpace(stationaryB, newSigB);
      require(newSigB.equals(SpaceSignature.fromSession(moverS)),
          "mover S and stationary B now share the same EastGate space bucket");

      // (b) Simulate missed markSpaceDirty(B) when B leaves dungeon room (still Stage.GAME)
      stationaryB.villageEntry(false);
      stationaryB.leaveStageRoom();
      require(guard.drainDirtyPeers().isEmpty(), "omitted markSpaceDirty leaves dirty set empty");
      require(!guard.shouldRunFallbackDriftSweep(t0 + 249L * MS),
          "fallback sweep must NOT run before 250ms window");
      require(guard.shouldRunFallbackDriftSweep(t0 + 250L * MS),
          "fallback sweep MUST trigger at >= 250ms to catch omitted write hooks");
      require(!guard.shouldRunFallbackDriftSweep(t0 + 400L * MS),
          "fallback sweep must throttle again until next 250ms window");
      require(guard.dirtySpaceTracker().hasSpaceDrifted(
          stationaryB, SpaceSignature.fromSession(stationaryB)),
          "fallback sweep can accurately detect drifted dungeon room for stationary B");
      require(guard.stats().fallbackSweepCount() == 1L, "expected 1 fallback sweep");

      System.out.println("PASS: 3) stationary peer cross-space anti-missed-broadcast & 250ms fallback");
    } finally {
      closeAll(created);
    }
  }

  private static void testWakeCooldownGate() {
    L095_VillageStreamSafetyGuard guard = new L095_VillageStreamSafetyGuard();
    List<Session> created = new ArrayList<>();
    try {
      Session sender = makeSession(201, "TownA", "Square", 0f, 0f, true);
      created.add(sender);

      require(guard.shouldSkipPreFanoutChanged(true),
          "must skip pre-fanout changed() when prepareMovementFanout() follows");
      require(!guard.shouldSkipPreFanoutChanged(false),
          "must keep changed() when prepareMovementFanout() is not called");

      // Simulate 20Hz stream (50ms cooldown): 10 calls at 25ms intervals (0,25,50,75,100,125,150,175,200,225)
      // Expected allowed at: 0, 50, 100, 150, 200 (5 allowed, 5 throttled)
      long base = 1_000L * MS;
      int allowed = 0;
      int throttled = 0;
      for (int i = 0; i < 10; i++) {
        long now = base + i * 25L * MS;
        if (guard.tryAcquireWake(sender, now, 50L * MS)) {
          allowed++;
        } else {
          throttled++;
        }
      }
      require(allowed == 5 && throttled == 5,
          "20Hz under 50ms cooldown must allow 5 and throttle 5, got " + allowed + "/" + throttled);

      // Simulate 10Hz stream (100ms step > 50ms cooldown): all 5 allowed
      int allowed10Hz = 0;
      for (int i = 0; i < 5; i++) {
        long now = base + 300L * MS + i * 100L * MS;
        if (guard.tryAcquireWake(sender, now, 50L * MS)) {
          allowed10Hz++;
        }
      }
      require(allowed10Hz == 5, "10Hz under 50ms cooldown must allow all 5, got " + allowed10Hz);

      // Cooldown <= 0 must pass through unconditionally
      for (int i = 0; i < 4; i++) {
        require(guard.tryAcquireWake(sender, base + 900L * MS, 0L),
            "cooldownNanos <= 0 must always allow wake");
      }

      GuardStats stats = guard.stats();
      require(stats.wakeAllowedCount() == 14L && stats.wakeThrottledCount() == 5L,
          "wake stats mismatch: " + stats);
      guard.forget(sender);
      require(guard.wakeCooldownGate().trackedWakeCount() == 0,
          "forget() must clear wake cooldown entry");
      System.out.println("PASS: 4) wake cooldown gate (50ms window & <=0 pass-through)");
    } finally {
      closeAll(created);
    }
  }

  private static void testConcurrentThreadSafety() throws Exception {
    L095_VillageStreamSafetyGuard guard = new L095_VillageStreamSafetyGuard();
    int sessionCount = 64;
    List<Session> sessions = new ArrayList<>(sessionCount);
    ExecutorService pool = Executors.newFixedThreadPool(8);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    try {
      for (int i = 0; i < sessionCount; i++) {
        sessions.add(makeSession(300 + i, "TownA", "Square", i * 5f, i * 3f, true));
      }
      CountDownLatch start = new CountDownLatch(1);
      CountDownLatch done = new CountDownLatch(8);
      for (int t = 0; t < 8; t++) {
        final int tid = t;
        pool.submit(() -> runConcurrentWorker(guard, sessions, tid, start, done, failure));
      }
      start.countDown();
      require(done.await(15, TimeUnit.SECONDS), "concurrent workers timed out");
      if (failure.get() != null) {
        throw new AssertionError("concurrent worker threw exception", failure.get());
      }
      for (Session s : sessions) {
        guard.forget(s);
      }
      require(guard.dirtySpaceTracker().trackedSpaceCount() == 0, "stale tracked space after concurrency");
      require(guard.dirtySpaceTracker().pendingDirtyCount() == 0, "stale dirty peer after concurrency");
      require(guard.wakeCooldownGate().trackedWakeCount() == 0, "stale wake entry after concurrency");
      System.out.println("PASS: 5) concurrent thread safety & zero stale references");
    } finally {
      pool.shutdownNow();
      closeAll(sessions);
    }
  }

  private static void runConcurrentWorker(
      L095_VillageStreamSafetyGuard guard,
      List<Session> sessions,
      int tid,
      CountDownLatch start,
      CountDownLatch done,
      AtomicReference<Throwable> failure) {
    try {
      start.await();
      int count = sessions.size();
      for (int i = 0; i < 400; i++) {
        Session s = sessions.get((i + tid * 7) % count);
        PeerIndexDecision dec = guard.evaluatePeerForIndex(s, SCALE);
        if (dec.shouldIndex()) {
          guard.recordIndexedSpace(s, dec.spaceSignature());
        }
        guard.markSpaceDirty(s);
        if ((i & 3) == 0) {
          guard.drainDirtyPeers();
        }
        guard.tryAcquireWake(s, (i * 10L + tid) * MS, 50L * MS);
        if ((i & 15) == 0) {
          guard.shouldRunFallbackDriftSweep(i * 30L * MS);
        }
        if ((i & 31) == 0) {
          guard.forget(s);
        }
      }
    } catch (Throwable err) {
      failure.compareAndSet(null, err);
    } finally {
      done.countDown();
    }
  }

  public static void main(String[] args) throws Exception {
    testNullPositionAndMalformedVectorDefense();
    testDirtySpaceTracker500SessionsScalability();
    testStationaryPeerCrossSpaceAntiMissedBroadcast();
    testWakeCooldownGate();
    testConcurrentThreadSafety();
    System.out.println("ALL PASS: L095_VillageStreamSafetyGuardTest");
  }
}
