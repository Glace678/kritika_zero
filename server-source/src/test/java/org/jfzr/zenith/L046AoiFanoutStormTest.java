// 【模块职责】验证 AOI 四重写放大防护：500m 远离退订、百人单 tick 3872 合包上限、1ms 跨包节流与极值/断线零幽灵。
// 【上游入口与下游输出】通过 EmbeddedChannel 与可控纳秒时钟驱动 VillagePositionStream，断言退订状态、合包数与幽灵清理。
// 【线程模型与不变量】单线程确定性时钟 + 并发断线注入；确保最坏单 tick 写放大 O(N*K) 且网格无 NaN 或断线残留。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持四项核心验收判据与边界断言，不放宽 2000/20/500m 阈值。
package org.jfzr.zenith;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.net.aoi.SpatialAoiGrid;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.net.aoi.VillagePositionStream.ActionSync;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.StageLifecycleNativeCodec;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L046AoiFanoutStormTest {
  private static final long MS = 1_000_000L;

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static RoleBusinessFrames.Scene scene(int serial, float x, float y, float z) {
    return new RoleBusinessFrames.Scene(
        serial, 1, 1, "TownA", x, y, z, 0, 0, 1, 1, 1, 1, 4, false, true);
  }

  private static Session makeVillageSession(
      SessionManager registry, int id, float x, float z) {
    EmbeddedChannel channel = new EmbeddedChannel();
    channel.freezeTime();
    Session session = new Session("l046-" + id, channel, Stage.GAME);
    session.characterId(1000 + id);
    session.playerSerial(2000 + id);
    session.sceneIdentity(scene(2000 + id, x, 0f, z));
    session.villageEntry(true);
    session.currentStage("TownA");
    session.combatSector("Square");
    session.identityFrameSent(true);
    session.villageASent(true);
    registry.add(session);
    return session;
  }

  private static void closeAll(List<Session> sessions) {
    for (Session s : sessions) {
      ((EmbeddedChannel) s.channel()).finishAndReleaseAll();
    }
  }

  private static Object gridOf(VillagePositionStream stream) throws Exception {
    Field f = VillagePositionStream.class.getDeclaredField("grid");
    f.setAccessible(true);
    return f.get(stream);
  }

  @SuppressWarnings("unchecked")
  private static SpatialAoiGrid<Session> movementGridOf(VillagePositionStream stream) throws Exception {
    Field f = VillagePositionStream.class.getDeclaredField("movementGrid");
    f.setAccessible(true);
    return (SpatialAoiGrid<Session>) f.get(stream);
  }

  @SuppressWarnings("unchecked")
  private static int slotOf(VillagePositionStream stream, Session session) throws Exception {
    Field activeField = VillagePositionStream.class.getDeclaredField("active");
    activeField.setAccessible(true);
    Map<Session, ?> active = (Map<Session, ?>) activeField.get(stream);
    Object seat = active.get(session);
    if (seat == null) {
      return -1;
    }
    Field slotField = seat.getClass().getDeclaredField("slot");
    slotField.setAccessible(true);
    return slotField.getInt(seat);
  }

  private static boolean gridFollows(Object grid, int viewerSlot, int actorSlot) throws Exception {
    Method m = grid.getClass().getDeclaredMethod("follows", int.class, int.class);
    m.setAccessible(true);
    return (Boolean) m.invoke(grid, viewerSlot, actorSlot);
  }

  private static boolean gridWatching(Object grid, int viewerSlot) throws Exception {
    Method m = grid.getClass().getDeclaredMethod("watching", int.class);
    m.setAccessible(true);
    return (Boolean) m.invoke(grid, viewerSlot);
  }

  private static void introducePair(VillagePositionStream stream, Session viewer, Session peer) {
    stream.introduced(
        viewer, peer, peer.sceneIdentity(), peer.scenePosition(), peer.sceneDirection());
  }

  /**
   * 1. 两玩家拉开至 500m 后，stillFollowsAt500m == false、stillWatchingAt500m == false。
   */
  private static void testEvictAt500m() throws Exception {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> all = new ArrayList<>();
    VillagePositionStream stream =
        new VillagePositionStream(
            sm,
            (target, pkt) -> ((EmbeddedChannel) target.channel()).writeOutbound(pkt),
            clock::get,
            10.0);
    try {
      Session alice = makeVillageSession(sm, 1, 0f, 0f);
      Session bob = makeVillageSession(sm, 2, 100f, 0f); // 10m apart
      all.add(alice);
      all.add(bob);

      introducePair(stream, alice, bob);
      introducePair(stream, bob, alice);

      Object grid = gridOf(stream);
      int aliceSlot = slotOf(stream, alice);
      int bobSlot = slotOf(stream, bob);
      require(gridFollows(grid, aliceSlot, bobSlot), "alice must initially follow bob at 10m");
      require(gridWatching(grid, aliceSlot), "alice must initially be watching at 10m");

      // Move bob to 500m (5000 world units at unitsPerMetre = 10.0)
      stream.syncAuthoritativePosition(bob, new float[] {5000f, 0f, 0f});

      boolean stillFollowsAt500m = gridFollows(grid, aliceSlot, bobSlot);
      boolean stillWatchingAt500m = gridWatching(grid, aliceSlot);
      require(!stillFollowsAt500m, "stillFollowsAt500m must be false");
      require(!stillWatchingAt500m, "stillWatchingAt500m must be false");
      require(!gridFollows(grid, bobSlot, aliceSlot), "reverse link bob->alice must also be evicted");
      require(!gridWatching(grid, bobSlot), "bob must not remain watching after 500m separation");

      System.out.println("PASS: testEvictAt500m (stillFollowsAt500m=false, stillWatchingAt500m=false)");
    } finally {
      closeAll(all);
    }
  }

  /**
   * 2. N=100 玩家同时高频瞬移/移动，单 tick totalDrainedIn1Tick <= 2000 且 maxSingleBatch <= 20。
   */
  private static void test100PlayersBoundedDrainIn1Tick() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(0L);
    List<Session> crowd = new ArrayList<>(100);
    VillagePositionStream stream =
        new VillagePositionStream(
            sm,
            (target, pkt) -> ((EmbeddedChannel) target.channel()).writeOutbound(pkt),
            clock::get,
            10.0);
    try {
      for (int i = 0; i < 100; i++) {
        // Place all 100 players within NEAR range (10x10 grid, 1m spacing = 10 world units)
        float x = (i % 10) * 10f;
        float z = (i / 10) * 10f;
        crowd.add(makeVillageSession(sm, i + 1, x, z));
      }
      // Introduce all pairs (N * (N - 1) = 9900 directed links)
      for (int i = 0; i < crowd.size(); i++) {
        Session viewer = crowd.get(i);
        for (int j = 0; j < crowd.size(); j++) {
          if (i != j) {
            introducePair(stream, viewer, crowd.get(j));
          }
        }
      }
      // Move all 100 players simultaneously
      for (int i = 0; i < crowd.size(); i++) {
        Session mover = crowd.get(i);
        float[] p = mover.scenePosition();
        mover.scenePosition(new float[] {p[0] + 1f, 1f, p[2] + 1f});
        stream.changed(mover);
      }

      // Advance exactly 1 tick (1/60s)
      long oneTickNs = (1_000_000_000L + 59) / 60;
      clock.addAndGet(oneTickNs);
      int totalDrainedIn1Tick = 0;
      int maxSingleBatch = 0;
      Set<Integer> viewer0Tick1Peers = new HashSet<>();

      for (int i = 0; i < crowd.size(); i++) {
        EmbeddedChannel ch = (EmbeddedChannel) crowd.get(i).channel();
        ch.advanceTimeBy(oneTickNs, TimeUnit.NANOSECONDS);
        ch.runScheduledPendingTasks();
        ch.runPendingTasks();
        ch.checkException();
        Packet pkt;
        while ((pkt = ch.readOutbound()) != null) {
          require(pkt.opcode() == 3872, "expected 3872 batch packet");
          Map<String, Object> decoded = StageLifecycleNativeCodec.decode(3872, pkt.body()).values();
          List<?> positions = (List<?>) decoded.get("Positions");
          int batchSize = positions.size();
          totalDrainedIn1Tick += batchSize;
          if (batchSize > maxSingleBatch) {
            maxSingleBatch = batchSize;
          }
          if (i == 0) {
            for (Object item : positions) {
              Map<?, ?> value = (Map<?, ?>) ((Map<?, ?>) item).get("Value");
              viewer0Tick1Peers.add(((Number) value.get("Serial")).intValue());
            }
          }
        }
      }

      require(totalDrainedIn1Tick > 0, "expected non-zero drained entries in tick 1");
      require(
          totalDrainedIn1Tick <= 2000,
          "totalDrainedIn1Tick exceeded 2000: " + totalDrainedIn1Tick);
      require(
          maxSingleBatch <= 20,
          "maxSingleBatch exceeded 20: " + maxSingleBatch);

      // Advance tick 2 without new moves: verify fair round-robin continues draining remaining peers
      clock.addAndGet(oneTickNs);
      EmbeddedChannel ch0 = (EmbeddedChannel) crowd.get(0).channel();
      ch0.advanceTimeBy(oneTickNs, TimeUnit.NANOSECONDS);
      ch0.runScheduledPendingTasks();
      ch0.runPendingTasks();
      Packet pkt2 = ch0.readOutbound();
      require(pkt2 != null, "viewer 0 must continue draining deferred peers on tick 2");
      Map<String, Object> decoded2 = StageLifecycleNativeCodec.decode(3872, pkt2.body()).values();
      List<?> positions2 = (List<?>) decoded2.get("Positions");
      require(positions2.size() <= 20 && !positions2.isEmpty(), "tick 2 batch must be 1..20");
      int overlap = 0;
      for (Object item : positions2) {
        Map<?, ?> value = (Map<?, ?>) ((Map<?, ?>) item).get("Value");
        int serial = ((Number) value.get("Serial")).intValue();
        if (viewer0Tick1Peers.contains(serial)) {
          overlap++;
        }
      }
      require(overlap == 0, "tick 2 round-robin must deliver previously undelivered peers, overlap=" + overlap);

      System.out.println(
          "PASS: test100PlayersBoundedDrainIn1Tick (totalDrainedIn1Tick="
              + totalDrainedIn1Tick
              + ", maxSingleBatch="
              + maxSingleBatch
              + ")");
    } finally {
      closeAll(crowd);
    }
  }

  /**
   * 3. 1ms 内轮发 pos/dir/act 三类包，总扇出严格受限（不再 3 倍放大）。
   */
  private static void test1msInterleavedPosDirActNo3xAmplification() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> all = new ArrayList<>();
    AtomicInteger totalSent = new AtomicInteger();
    VillagePositionStream stream =
        new VillagePositionStream(sm, (peer, pkt) -> totalSent.incrementAndGet(), clock::get, 10.0);
    try {
      Session sender = makeVillageSession(sm, 1, 0f, 0f);
      all.add(sender);
      for (int i = 2; i <= 31; i++) {
        all.add(makeVillageSession(sm, i, i * 5f, 0f));
      }

      // Within 1ms, fire pos, dir, act repeatedly
      int sentIn1ms = 0;
      for (int round = 0; round < 5; round++) {
        clock.addAndGet(100_000L); // +0.1ms
        float x = round * 0.5f + 0.5f;
        Packet pos = VillagePositionStream.encodePositionSync(
            sender.playerSerial(), new float[] {x, 0f, 0f}, 100 + round);
        sentIn1ms += stream.onMovementUplink(sender, pos);

        clock.addAndGet(50_000L); // +0.05ms
        Packet dir = VillagePositionStream.encodeDirectionSync(
            sender.playerSerial(), new float[] {x + 0.1f, 0f, 0f},
            (short) 1, (short) 0, (short) 1, (short) 0);
        sentIn1ms += stream.onMovementUplink(sender, dir);

        clock.addAndGet(50_000L); // +0.05ms
        Packet act = VillagePositionStream.encodeActionSync(
            sender.playerSerial(),
            new ActionSync(
                sender.playerSerial(), 10 + round, 777, Map.of("k", "v"),
                x + 0.2f, 0f, 0f, (short) 1, (short) 0, (short) 0, (short) 1,
                100 + round, 123, 9 + round, 50, false));
        sentIn1ms += stream.onMovementUplink(sender, act);
      }

      require(sentIn1ms == 20, "1ms interleaved pos/dir/act must be capped at 20 (no 3x=60), got " + sentIn1ms);
      require(totalSent.get() == 20, "totalSent must equal 20, got " + totalSent.get());
      // Latest position snapshot must still be updated even for throttled packets
      require(
          Math.abs(sender.scenePosition()[0] - 2.7f) < 1e-3f,
          "throttled packets must still update latest position snapshot, got "
              + Arrays.toString(sender.scenePosition()));

      // After 50ms window elapses, fanout resumes cleanly
      clock.addAndGet(55L * MS);
      Packet resumed = VillagePositionStream.encodePositionSync(
          sender.playerSerial(), new float[] {3.0f, 0f, 0f}, 200);
      int afterWindow = stream.onMovementUplink(sender, resumed);
      require(afterWindow == 20, "fanout must resume to 20 peers after 50ms, got " + afterWindow);

      System.out.println("PASS: test1msInterleavedPosDirActNo3xAmplification (sentIn1ms=" + sentIn1ms + ")");
    } finally {
      closeAll(all);
    }
  }

  /**
   * 4. 注入 NaN/±Infinity/±1e9 坐标与断线并发，验证零异常、零幽灵实体。
   */
  private static void testExtremeCoordsAndConcurrentDisconnectZeroGhosts() throws Exception {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> all = new ArrayList<>();
    VillagePositionStream stream =
        new VillagePositionStream(sm, (peer, pkt) -> {}, clock::get, 10.0);
    try {
      Session anchor = makeVillageSession(sm, 1, 0f, 0f);
      all.add(anchor);
      List<Session> peers = new ArrayList<>();
      for (int i = 2; i <= 25; i++) {
        Session p = makeVillageSession(sm, i, i * 5f, 0f);
        peers.add(p);
        all.add(p);
        introducePair(stream, anchor, p);
        introducePair(stream, p, anchor);
      }

      float[][] extremes = {
          {Float.NaN, 0f, 0f},
          {0f, Float.NaN, 0f},
          {Float.POSITIVE_INFINITY, 0f, 0f},
          {Float.NEGATIVE_INFINITY, 0f, 0f},
          {1e9f, 0f, 0f},
          {-1e9f, 0f, -1e9f},
      };

      // Single-thread extreme coordinate injection via uplink (pos/dir/act), syncAuthoritativePosition, and changed()
      float[] anchorOrigin = anchor.scenePosition().clone();
      int ts = 10;
      for (float[] bad : extremes) {
        Packet pos = VillagePositionStream.encodePositionSync(anchor.playerSerial(), bad, ts);
        require(stream.onMovementUplink(anchor, pos) == 0, "extreme pos must be rejected");
        require(Arrays.equals(anchor.scenePosition(), anchorOrigin), "anchor pos must remain clean after pos");

        Packet dir = VillagePositionStream.encodeDirectionSync(
            anchor.playerSerial(), bad, (short) 1, (short) 0, (short) 1, (short) 0);
        require(stream.onMovementUplink(anchor, dir) == 0, "extreme dir must be rejected");
        require(Arrays.equals(anchor.scenePosition(), anchorOrigin), "anchor pos must remain clean after dir");

        Packet act = VillagePositionStream.encodeActionSync(
            anchor.playerSerial(),
            new ActionSync(
                anchor.playerSerial(), ts, 777, Map.of("k", "v"),
                bad[0], bad[1], bad[2], (short) 1, (short) 0, (short) 0, (short) 1,
                ts, 123, ts - 1, 50, false));
        require(stream.onMovementUplink(anchor, act) == 0, "extreme act must be rejected");
        require(Arrays.equals(anchor.scenePosition(), anchorOrigin), "anchor pos must remain clean after act");

        stream.syncAuthoritativePosition(anchor, bad);
        require(Arrays.equals(anchor.scenePosition(), anchorOrigin), "syncAuthoritativePosition must reject extreme coords");
        ts++;
      }

      // Finite out-of-bounds (±1e9) set directly on session and pushed through changed()
      Session victim = peers.get(0);
      float[] victimPrev = victim.scenePosition().clone();
      try {
        victim.scenePosition(new float[] {1e9f, 0f, -1e9f});
        stream.changed(victim);
      } catch (IllegalArgumentException expected) {
        // Session.scenePosition enforces world bounds directly
      }
      victim.scenePosition(victimPrev);
      stream.changed(victim);

      // Concurrent extreme-coord injection + disconnect (forget) storm
      AtomicReference<Throwable> failure = new AtomicReference<>();
      ExecutorService pool = Executors.newFixedThreadPool(4);
      CountDownLatch start = new CountDownLatch(1);
      CountDownLatch done = new CountDownLatch(4);

      for (int t = 0; t < 4; t++) {
        final int worker = t;
        pool.submit(() -> {
          try {
            start.await();
            for (int i = worker; i < peers.size(); i += 4) {
              Session peer = peers.get(i);
              float[] bad = extremes[i % extremes.length];
              Packet badPos = VillagePositionStream.encodePositionSync(peer.playerSerial(), bad, 100 + i);
              stream.onMovementUplink(peer, badPos);
              stream.syncAuthoritativePosition(peer, bad);
              if (Float.isFinite(bad[0]) && Float.isFinite(bad[1]) && Float.isFinite(bad[2])) {
                try {
                  peer.scenePosition(bad);
                  stream.changed(peer);
                } catch (IllegalArgumentException expected) {
                  // Session.scenePosition enforces world bounds directly
                }
              }
              sm.remove(peer);
              stream.forget(peer);
            }
          } catch (Throwable err) {
            failure.compareAndSet(null, err);
          } finally {
            done.countDown();
          }
        });
      }

      start.countDown();
      require(done.await(10, TimeUnit.SECONDS), "concurrent disconnect workers timed out");
      pool.shutdownNow();
      require(failure.get() == null, "unexpected exception during concurrent storm: " + failure.get());

      // Verify zero ghosts in both TieredInterestGrid and SpatialAoiGrid
      Object grid = gridOf(stream);
      SpatialAoiGrid<Session> mGrid = movementGridOf(stream);
      int anchorSlot = slotOf(stream, anchor);
      require(!gridWatching(grid, anchorSlot), "anchor must have 0 remaining subscriptions after all peers disconnected");
      for (Session peer : peers) {
        require(slotOf(stream, peer) == -1, "disconnected peer must not retain active seat");
        require(!mGrid.contains(peer), "disconnected peer must not remain in movementGrid");
      }

      System.out.println("PASS: testExtremeCoordsAndConcurrentDisconnectZeroGhosts (0 exceptions, 0 ghosts)");
    } finally {
      closeAll(all);
    }
  }

  /**
   * 5. 25 NEAR + 5 MID + 5 FAR 持续移动 60 tick，验证中远距不被近距饥饿且单 tick 总条数 <= 20。
   */
  private static void testMidFarAntiStarvationWith25Near() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(0L);
    List<Session> all = new ArrayList<>();
    VillagePositionStream stream =
        new VillagePositionStream(
            sm,
            (target, pkt) -> ((EmbeddedChannel) target.channel()).writeOutbound(pkt),
            clock::get,
            10.0);
    try {
      Session viewer = makeVillageSession(sm, 1, 0f, 0f);
      all.add(viewer);
      Set<Integer> nearSerials = new HashSet<>();
      Set<Integer> midSerials = new HashSet<>();
      Set<Integer> farSerials = new HashSet<>();
      List<Session> movers = new ArrayList<>();
      int nextId = 2;
      for (int i = 0; i < 25; i++) {
        Session p = makeVillageSession(sm, nextId++, ((i % 5) + 1) * 10f, (i / 5) * 10f);
        all.add(p);
        movers.add(p);
        nearSerials.add(p.playerSerial());
        introducePair(stream, viewer, p);
      }
      for (int i = 0; i < 5; i++) {
        Session p = makeVillageSession(sm, nextId++, 300f, i * 10f);
        all.add(p);
        movers.add(p);
        midSerials.add(p.playerSerial());
        introducePair(stream, viewer, p);
      }
      for (int i = 0; i < 5; i++) {
        Session p = makeVillageSession(sm, nextId++, 700f, i * 10f);
        all.add(p);
        movers.add(p);
        farSerials.add(p.playerSerial());
        introducePair(stream, viewer, p);
      }

      long oneTickNs = (1_000_000_000L + 59) / 60;
      EmbeddedChannel ch = (EmbeddedChannel) viewer.channel();
      int nearDelivered = 0;
      int midDelivered = 0;
      int farDelivered = 0;
      for (int tick = 1; tick <= 60; tick++) {
        float dz = (tick & 1) == 0 ? -0.5f : 0.5f;
        for (Session mover : movers) {
          float[] p = mover.scenePosition();
          mover.scenePosition(new float[] {p[0], p[1], p[2] + dz});
          stream.changed(mover);
        }
        clock.addAndGet(oneTickNs);
        ch.advanceTimeBy(oneTickNs, TimeUnit.NANOSECONDS);
        ch.runScheduledPendingTasks();
        ch.runPendingTasks();
        ch.checkException();
        int tickTotal = 0;
        Packet pkt;
        while ((pkt = ch.readOutbound()) != null) {
          require(pkt.opcode() == 3872, "expected 3872 batch packet");
          Map<String, Object> decoded = StageLifecycleNativeCodec.decode(3872, pkt.body()).values();
          List<?> positions = (List<?>) decoded.get("Positions");
          tickTotal += positions.size();
          for (Object item : positions) {
            Map<?, ?> value = (Map<?, ?>) ((Map<?, ?>) item).get("Value");
            int serial = ((Number) value.get("Serial")).intValue();
            if (nearSerials.contains(serial)) {
              nearDelivered++;
            } else if (midSerials.contains(serial)) {
              midDelivered++;
            } else if (farSerials.contains(serial)) {
              farDelivered++;
            }
          }
        }
        require(tickTotal <= 20, "per-tick delivered entries exceeded 20 at tick " + tick + ": " + tickTotal);
      }

      int midFarDelivered = midDelivered + farDelivered;
      require(nearDelivered > 0, "nearDelivered must be > 0");
      require(midDelivered > 0, "midDelivered must be > 0 (anti-starvation)");
      require(farDelivered > 0, "farDelivered must be > 0 (anti-starvation)");
      require(midFarDelivered > 0, "midFarDelivered must be > 0");
      System.out.println(
          "PASS: testMidFarAntiStarvationWith25Near (near="
              + nearDelivered
              + ", mid="
              + midDelivered
              + ", far="
              + farDelivered
              + ")");
    } finally {
      closeAll(all);
    }
  }

  /**
   * 6. 前置 40 静止 + 两簇各 20 活跃移动 10 tick，验证轮询游标推进公平（差值 <= 20）。
   */
  private static void testRoundRobinCursorFairnessWithLeadingStationary() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(0L);
    List<Session> all = new ArrayList<>();
    VillagePositionStream stream =
        new VillagePositionStream(
            sm,
            (target, pkt) -> ((EmbeddedChannel) target.channel()).writeOutbound(pkt),
            clock::get,
            10.0);
    try {
      Session viewer = makeVillageSession(sm, 1, 0f, 0f);
      all.add(viewer);
      List<Session> active = new ArrayList<>(40);
      Set<Integer> clusterA = new HashSet<>();
      Set<Integer> clusterB = new HashSet<>();
      int nextId = 2;
      for (int i = 0; i < 40; i++) {
        Session idle = makeVillageSession(sm, nextId++, (i % 10) * 10f, (i / 10) * 10f);
        all.add(idle);
        introducePair(stream, viewer, idle);
      }
      for (int i = 0; i < 20; i++) {
        Session a = makeVillageSession(sm, nextId++, (i % 10) * 10f, (4 + i / 10) * 10f);
        all.add(a);
        active.add(a);
        clusterA.add(a.playerSerial());
        introducePair(stream, viewer, a);
      }
      for (int i = 0; i < 20; i++) {
        Session b = makeVillageSession(sm, nextId++, (i % 10) * 10f, (6 + i / 10) * 10f);
        all.add(b);
        active.add(b);
        clusterB.add(b.playerSerial());
        introducePair(stream, viewer, b);
      }

      long oneTickNs = (1_000_000_000L + 59) / 60;
      EmbeddedChannel ch = (EmbeddedChannel) viewer.channel();
      int deliveredA = 0;
      int deliveredB = 0;
      for (int tick = 1; tick <= 10; tick++) {
        float dz = (tick & 1) == 0 ? -0.5f : 0.5f;
        for (Session mover : active) {
          float[] p = mover.scenePosition();
          mover.scenePosition(new float[] {p[0], p[1], p[2] + dz});
          stream.changed(mover);
        }
        clock.addAndGet(oneTickNs);
        ch.advanceTimeBy(oneTickNs, TimeUnit.NANOSECONDS);
        ch.runScheduledPendingTasks();
        ch.runPendingTasks();
        ch.checkException();
        int tickTotal = 0;
        Packet pkt;
        while ((pkt = ch.readOutbound()) != null) {
          require(pkt.opcode() == 3872, "expected 3872 batch packet");
          Map<String, Object> decoded = StageLifecycleNativeCodec.decode(3872, pkt.body()).values();
          List<?> positions = (List<?>) decoded.get("Positions");
          tickTotal += positions.size();
          for (Object item : positions) {
            Map<?, ?> value = (Map<?, ?>) ((Map<?, ?>) item).get("Value");
            int serial = ((Number) value.get("Serial")).intValue();
            if (clusterA.contains(serial)) {
              deliveredA++;
            } else if (clusterB.contains(serial)) {
              deliveredB++;
            }
          }
        }
        require(tickTotal <= 20, "per-tick delivered entries exceeded 20 at tick " + tick + ": " + tickTotal);
      }

      int diff = Math.abs(deliveredA - deliveredB);
      require(deliveredA > 0 && deliveredB > 0, "both active clusters must receive updates");
      require(
          diff <= 20,
          "cluster delivery skew exceeded 20: clusterA=" + deliveredA + ", clusterB=" + deliveredB);
      System.out.println(
          "PASS: testRoundRobinCursorFairnessWithLeadingStationary (clusterA="
              + deliveredA
              + ", clusterB="
              + deliveredB
              + ", diff="
              + diff
              + ")");
    } finally {
      closeAll(all);
    }
  }

  public static void main(String[] args) throws Exception {
    testEvictAt500m();
    test100PlayersBoundedDrainIn1Tick();
    test1msInterleavedPosDirActNo3xAmplification();
    testExtremeCoordsAndConcurrentDisconnectZeroGhosts();
    testMidFarAntiStarvationWith25Near();
    testRoundRobinCursorFairnessWithLeadingStationary();
    System.out.println("PASS: L046AoiFanoutStormTest all 6 scenarios verified");
  }
}
