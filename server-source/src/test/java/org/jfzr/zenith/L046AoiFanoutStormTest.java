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
    return sceneIn("TownA", serial, x, y, z);
  }

  private static RoleBusinessFrames.Scene sceneIn(
      String town, int serial, float x, float y, float z) {
    return new RoleBusinessFrames.Scene(
        serial, 1, 1, town, x, y, z, 0, 0, 1, 1, 1, 1, 4, false, true);
  }

  private static Session makeVillageSession(
      SessionManager registry, int id, float x, float z) {
    return makeVillageSessionIn(registry, "TownA", id, x, z);
  }

  private static Session makeVillageSessionIn(
      SessionManager registry, String town, int id, float x, float z) {
    EmbeddedChannel channel = new EmbeddedChannel();
    channel.freezeTime();
    Session session = new Session("l046-" + id, channel, Stage.GAME);
    session.characterId(1000 + id);
    session.playerSerial(2000 + id);
    session.sceneIdentity(sceneIn(town, 2000 + id, x, 0f, z));
    session.villageEntry(true);
    session.currentStage(town);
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

      // Move bob to 500m (5000 world units at unitsPerMetre = 10.0) authoritatively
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
      } catch (IllegalArgumentException expectedBySessionGuard) {
        // SessionVillagePose also rejects coordinates exceeding MAX_SCENE_COORD
      }
      stream.changed(victim);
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
                } catch (IllegalArgumentException expectedBySessionGuard) {
                  // SessionVillagePose rejects out-of-bounds coordinates
                }
                stream.changed(peer);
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

  @SuppressWarnings("unchecked")
  private static Map<Session, ?> internalMapOf(VillagePositionStream stream, String fieldName)
      throws Exception {
    Field f = VillagePositionStream.class.getDeclaredField(fieldName);
    f.setAccessible(true);
    return (Map<Session, ?>) f.get(stream);
  }

  private static int coldSyncCountOf(VillagePositionStream stream) throws Exception {
    Field f = VillagePositionStream.class.getDeclaredField("coldSyncCount");
    f.setAccessible(true);
    return f.getInt(stream);
  }

  /**
   * 5. 同服存在 scenePosition == null 的 Stage.GAME 会话时，fanoutMovement / ensureMovementGridSynced / changed
   * 零 NPE，正常邻居正常收到移动包，空坐标会话自动从 movementGrid 剔除。
   */
  private static void testNullPositionPeerNoNpeAndEvictedFromGrid() throws Exception {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> all = new ArrayList<>();
    List<Session> recipients = new ArrayList<>();
    VillagePositionStream stream =
        new VillagePositionStream(sm, (peer, pkt) -> recipients.add(peer), clock::get, 10.0);
    try {
      Session alice = makeVillageSession(sm, 1, 0f, 0f);
      Session bob = makeVillageSession(sm, 2, 20f, 0f);
      Session nullPosPeer = makeVillageSession(sm, 3, 10f, 0f);
      all.add(alice);
      all.add(bob);
      all.add(nullPosPeer);

      // First index nullPosPeer normally, then clear its scenePosition to null
      Packet initPkt = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {5f, 0f, 0f}, 10);
      require(stream.onMovementUplink(alice, initPkt) == 2, "both bob and peer3 should initially receive movement");
      SpatialAoiGrid<Session> mGrid = movementGridOf(stream);
      require(mGrid.contains(nullPosPeer), "nullPosPeer must be indexed before position becomes null");

      nullPosPeer.scenePosition(null);
      stream.changed(nullPosPeer);

      // Trigger cold resync with a newly added null-position Stage.GAME peer as well
      Session freshNullPeer = makeVillageSession(sm, 4, 15f, 0f);
      freshNullPeer.scenePosition(null);
      all.add(freshNullPeer);

      clock.addAndGet(60L * MS);
      recipients.clear();
      Packet movePkt = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {10f, 0f, 0f}, 20);
      int delivered = stream.onMovementUplink(alice, movePkt);
      require(delivered == 1, "bob must still receive alice movement without NPE, delivered=" + delivered);
      require(recipients.size() == 1 && recipients.get(0) == bob, "recipient must be bob");
      require(!mGrid.contains(freshNullPeer), "fresh null-pos peer must not be in movementGrid");

      // Re-indexing previously indexed nullPosPeer must evict it cleanly without NPE
      Method indexPeer = VillagePositionStream.class.getDeclaredMethod(
          "indexMovementPeer", Session.class, boolean.class);
      indexPeer.setAccessible(true);
      indexPeer.invoke(stream, nullPosPeer, true);
      require(!mGrid.contains(nullPosPeer), "null-pos peer must be evicted from movementGrid");

      System.out.println("PASS: testNullPositionPeerNoNpeAndEvictedFromGrid");
    } finally {
      closeAll(all);
    }
  }

  /**
   * 6. 玩家从 TownA 切至 TownB 并调用 syncAuthoritativePosition(session, (5000,0,0)) 后，
   * 旧 Seat 仅被 evictSeatOnly 清理，不抹除新场景锚点与 movementGrid，首步移动至 (5010,0,0) 正常放行不拉回。
   */
  private static void testSceneSwitchPreservesAuthoritativeAnchor() throws Exception {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> all = new ArrayList<>();
    List<Session> deliveredTo = new ArrayList<>();
    VillagePositionStream stream =
        new VillagePositionStream(sm, (peer, pkt) -> deliveredTo.add(peer), clock::get, 10.0);
    try {
      Session alice = makeVillageSessionIn(sm, "TownA", 1, 0f, 0f);
      Session townAPeer = makeVillageSessionIn(sm, "TownA", 2, 10f, 0f);
      Session townBPeer = makeVillageSessionIn(sm, "TownB", 3, 5000f, 0f);
      all.add(alice);
      all.add(townAPeer);
      all.add(townBPeer);

      // Establish active Seat for alice in TownA
      introducePair(stream, townAPeer, alice);
      require(slotOf(stream, alice) >= 0, "alice must hold an active Seat in TownA");

      // Switch alice to TownB whose Scene spawn is (0,0,0), then sync authoritative pos (5000,0,0)
      alice.currentStage("TownB");
      alice.sceneIdentity(sceneIn("TownB", alice.playerSerial(), 0f, 0f, 0f));
      stream.syncAuthoritativePosition(alice, new float[] {5000f, 0f, 0f});

      SpatialAoiGrid<Session> mGrid = movementGridOf(stream);
      Map<Session, ?> motionStates = internalMapOf(stream, "motionStates");
      require(slotOf(stream, alice) == -1, "stale TownA Seat must be evicted by evictSeatOnly");
      require(motionStates.containsKey(alice), "TownB authoritative MotionState anchor must be preserved");
      require(mGrid.contains(alice), "TownB movementGrid entry must be preserved");

      // First step in TownB from (5000,0,0) to (5010,0,0) must succeed and broadcast to townBPeer
      clock.addAndGet(60L * MS);
      deliveredTo.clear();
      Packet step = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {5010f, 0f, 0f}, 100);
      int delivered = stream.onMovementUplink(alice, step);
      require(delivered == 1, "first move in TownB must be accepted and delivered, got " + delivered);
      require(deliveredTo.size() == 1 && deliveredTo.get(0) == townBPeer, "townBPeer must receive movement");
      float[] finalPos = alice.scenePosition();
      require(
          finalPos != null && finalPos[0] == 5010f && finalPos[1] == 0f && finalPos[2] == 0f,
          "alice final position must be (5010,0,0) without rollback, got " + Arrays.toString(finalPos));

      System.out.println("PASS: testSceneSwitchPreservesAuthoritativeAnchor");
    } finally {
      closeAll(all);
    }
  }

  /**
   * 7. 会话从 SessionManager 移除后再次调用 syncAuthoritativePosition / broadcastPositionSync / onMovementUplink，
   * 确认 motionStates、fanoutThrottles 与 movementGrid 中零残留。
   */
  private static void testOfflineSessionZeroGhostResidue() throws Exception {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> all = new ArrayList<>();
    VillagePositionStream stream =
        new VillagePositionStream(sm, (peer, pkt) -> {}, clock::get, 10.0);
    try {
      Session alice = makeVillageSession(sm, 1, 0f, 0f);
      Session bob = makeVillageSession(sm, 2, 10f, 0f);
      all.add(alice);
      all.add(bob);

      // Populate internal maps while online
      stream.syncAuthoritativePosition(alice, new float[] {5f, 0f, 0f});
      Packet onlinePkt = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {10f, 0f, 0f}, 10);
      require(stream.onMovementUplink(alice, onlinePkt) == 1, "online movement must fanout");

      // Unregister from SessionManager and forget
      sm.remove(alice);
      stream.forget(alice);

      // Attempt late writes after disconnect
      clock.addAndGet(100L * MS);
      stream.syncAuthoritativePosition(alice, new float[] {15f, 0f, 0f});
      require(
          stream.broadcastPositionSync(alice, new float[] {18f, 0f, 0f}, 20) == 0,
          "offline broadcastPositionSync must return 0");
      Packet latePkt = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {20f, 0f, 0f}, 30);
      require(stream.onMovementUplink(alice, latePkt) == 0, "offline onMovementUplink must return 0");

      SpatialAoiGrid<Session> mGrid = movementGridOf(stream);
      Map<Session, ?> motionStates = internalMapOf(stream, "motionStates");
      Map<Session, ?> fanoutThrottles = internalMapOf(stream, "fanoutThrottles");
      require(!motionStates.containsKey(alice), "offline session must not re-enter motionStates");
      require(!fanoutThrottles.containsKey(alice), "offline session must not re-enter fanoutThrottles");
      require(!mGrid.contains(alice), "offline session must not re-enter movementGrid");

      System.out.println("PASS: testOfflineSessionZeroGhostResidue");
    } finally {
      closeAll(all);
    }
  }

  /**
   * 8. 零邻居孤立玩家高频发包时，首次扫描后即记录冷却时间戳，50ms 内 1ms 间隔发包被节流不再重复触发全局锁扫描，
   * 超过 50ms 冷却后恢复正常扫描与投递。
   */
  private static void testZeroNeighborScanCooldownThrottled() throws Exception {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> all = new ArrayList<>();
    AtomicInteger deliveredCount = new AtomicInteger();
    VillagePositionStream stream =
        new VillagePositionStream(sm, (peer, pkt) -> deliveredCount.incrementAndGet(), clock::get, 10.0);
    try {
      Session solo = makeVillageSession(sm, 1, 0f, 0f);
      all.add(solo);

      // First packet with 0 neighbors triggers initial scan and records cooldown
      Packet first = VillagePositionStream.encodePositionSync(
          solo.playerSerial(), new float[] {2f, 0f, 0f}, 10);
      require(stream.onMovementUplink(solo, first) == 0, "solo player has 0 neighbors");
      Map<Session, ?> throttles = internalMapOf(stream, "fanoutThrottles");
      require(throttles.containsKey(solo), "zero-neighbor scan must record FanoutThrottle cooldown");
      int coldSyncAfterFirst = coldSyncCountOf(stream);
      require(coldSyncAfterFirst == 1, "first scan should perform 1 cold sync, got " + coldSyncAfterFirst);

      // Add a new neighbor; within 50ms cooldown, 1ms rapid packets must NOT trigger ensureMovementGridSynced
      Session lateNeighbor = makeVillageSession(sm, 2, 10f, 0f);
      all.add(lateNeighbor);
      for (int i = 1; i <= 10; i++) {
        clock.addAndGet(1L * MS);
        Packet rapid = VillagePositionStream.encodePositionSync(
            solo.playerSerial(), new float[] {2f + i * 0.2f, 0f, 0f}, 10 + i);
        require(stream.onMovementUplink(solo, rapid) == 0, "rapid packet within cooldown must be throttled");
      }
      require(
          coldSyncCountOf(stream) == coldSyncAfterFirst,
          "cooldown must prevent repeated ensureMovementGridSynced calls under global lock");
      require(deliveredCount.get() == 0, "no fanout should occur during zero-neighbor cooldown");

      // After 55ms cooldown expires, fanout scan resumes and delivers to lateNeighbor
      clock.addAndGet(55L * MS);
      Packet afterCooldown = VillagePositionStream.encodePositionSync(
          solo.playerSerial(), new float[] {5f, 0f, 0f}, 100);
      int delivered = stream.onMovementUplink(solo, afterCooldown);
      require(delivered == 1, "fanout must resume after cooldown expires, got " + delivered);
      require(deliveredCount.get() == 1, "lateNeighbor must receive packet after cooldown");

      System.out.println("PASS: testZeroNeighborScanCooldownThrottled");
    } finally {
      closeAll(all);
    }
  }

  public static void main(String[] args) throws Exception {
    testEvictAt500m();
    test100PlayersBoundedDrainIn1Tick();
    test1msInterleavedPosDirActNo3xAmplification();
    testExtremeCoordsAndConcurrentDisconnectZeroGhosts();
    testNullPositionPeerNoNpeAndEvictedFromGrid();
    testSceneSwitchPreservesAuthoritativeAnchor();
    testOfflineSessionZeroGhostResidue();
    testZeroNeighborScanCooldownThrottled();
    System.out.println("PASS: L046AoiFanoutStormTest all 8 scenarios verified");
  }
}
