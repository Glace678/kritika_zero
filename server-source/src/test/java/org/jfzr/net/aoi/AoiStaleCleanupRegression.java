// 【模块职责】验证 VillagePositionStream 满槽僵尸回收、真满载保护与 SpatialAoiGrid.Scenes 幽灵会话清理。
// 【上游入口与下游输出】直接驱动内嵌事件循环、可控时钟与原生 3872 编解码，验证不调用 forget 离村后的自愈闭环。
// 【线程模型与不变量】单线程推进可控时钟与 EmbeddedChannel；确保不驱逐合法活跃会话且底层网格无幽灵滞留。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持 512 容量满载、多轮 768 离村、活跃满槽保护与 64 次周期清扫四组对照。
package org.jfzr.net.aoi;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.StageLifecycleNativeCodec;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class AoiStaleCleanupRegression {
  private static final int CAPACITY = 512;

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }

  private static RoleBusinessFrames.Scene scene(int serial, float x, float y, float z) {
    return new RoleBusinessFrames.Scene(
        serial, 1, 1, "town", x, y, z, 0, 0, 1, 1, 1, 1, 4, false, true);
  }

  private static Session villageSession(
      SessionManager registry, int serial, float x, float y, float z) {
    EmbeddedChannel channel = new EmbeddedChannel();
    channel.freezeTime();
    Session session = new Session("s-" + serial, channel, Stage.GAME);
    session.characterId(1000 + serial);
    session.playerSerial(serial);
    session.sceneIdentity(scene(serial, x, y, z));
    session.villageEntry(true);
    session.currentStage("TownA");
    session.combatSector("Square");
    session.identityFrameSent(true);
    session.villageASent(true);
    registry.add(session);
    return session;
  }

  private static void leaveVillageWithoutForget(Session session) {
    session.villageEntry(false);
    session.currentStage("Stg_01_01");
    session.identityFrameSent(false);
  }

  private static void closeChannels(List<Session> sessions) {
    for (Session session : sessions) {
      ((EmbeddedChannel) session.channel()).finishAndReleaseAll();
    }
  }

  private static void introducePair(VillagePositionStream stream, Session viewer, Session peer) {
    stream.introduced(
        viewer, peer, peer.sceneIdentity(), peer.scenePosition(), peer.sceneDirection());
  }

  private static Map<Integer, float[]> drainLatest3872(
      Session viewer, AtomicLong clock, long advanceMs) {
    long deltaNs = TimeUnit.MILLISECONDS.toNanos(advanceMs);
    clock.addAndGet(deltaNs);
    EmbeddedChannel channel = (EmbeddedChannel) viewer.channel();
    channel.advanceTimeBy(deltaNs, TimeUnit.NANOSECONDS);
    channel.runScheduledPendingTasks();
    channel.runPendingTasks();
    channel.checkException();
    Map<Integer, float[]> latest = new HashMap<>();
    Packet packet;
    while ((packet = channel.readOutbound()) != null) {
      require(packet.opcode() == 3872, "unexpected opcode: " + packet.opcode());
      Map<String, Object> decoded = StageLifecycleNativeCodec.decode(3872, packet.body()).values();
      for (Object item : (List<?>) decoded.get("Positions")) {
        Map<?, ?> value = (Map<?, ?>) ((Map<?, ?>) item).get("Value");
        int serial = ((Number) value.get("Serial")).intValue();
        Map<?, ?> pos = (Map<?, ?>) value.get("Position");
        latest.put(
            serial,
            new float[] {
              ((Number) pos.get("X")).floatValue(),
              ((Number) pos.get("Y")).floatValue(),
              ((Number) pos.get("Z")).floatValue()
            });
      }
    }
    return latest;
  }

  private static void verifyMoveDelivered(
      VillagePositionStream stream,
      AtomicLong clock,
      Session viewer,
      Session mover,
      float targetX,
      float targetY,
      float targetZ,
      String context) {
    mover.scenePosition(new float[] {targetX, targetY, targetZ});
    stream.changed(mover);
    Map<Integer, float[]> received = drainLatest3872(viewer, clock, 50);
    float[] pos = received.get(mover.playerSerial());
    require(pos != null, context + ": viewer did not receive 3872 update for " + mover.playerSerial());
    require(
        pos[0] == targetX && pos[1] == targetY && pos[2] == targetZ,
        context + ": coordinate mismatch");
  }

  private static void reclaimAfter512StaleLeave() {
    SessionManager registry = new SessionManager();
    AtomicLong clock = new AtomicLong();
    List<Session> all = new ArrayList<>();
    VillagePositionStream stream =
        new VillagePositionStream(
            registry,
            (target, packet) -> ((EmbeddedChannel) target.channel()).writeOutbound(packet),
            clock::get,
            10.0);
    try {
      for (int i = 1; i <= CAPACITY; i++) {
        all.add(villageSession(registry, i, 10f, 2f, 0f));
      }
      for (int i = 1; i < CAPACITY; i++) {
        introducePair(stream, all.get(0), all.get(i));
      }
      for (Session stale : all) {
        leaveVillageWithoutForget(stale);
      }

      Session fresh1 = villageSession(registry, 1001, 20f, 2f, 0f);
      Session fresh2 = villageSession(registry, 1002, 30f, 2f, 0f);
      all.add(fresh1);
      all.add(fresh2);
      introducePair(stream, fresh1, fresh2);
      verifyMoveDelivered(stream, clock, fresh1, fresh2, 42f, 7f, 15f, "reclaimAfter512StaleLeave");
    } finally {
      closeChannels(all);
    }
  }

  private static void multiRoundStaleChurn() {
    SessionManager registry = new SessionManager();
    AtomicLong clock = new AtomicLong();
    List<Session> all = new ArrayList<>();
    VillagePositionStream stream =
        new VillagePositionStream(
            registry,
            (target, packet) -> ((EmbeddedChannel) target.channel()).writeOutbound(packet),
            clock::get,
            10.0);
    try {
      int nextSerial = 1;
      for (int round = 1; round <= 3; round++) {
        List<Session> batch = new ArrayList<>(256);
        for (int i = 0; i < 256; i++) {
          Session s = villageSession(registry, nextSerial++, 10f, 2f, 0f);
          batch.add(s);
          all.add(s);
        }
        Session anchor = batch.get(0);
        for (int i = 1; i < batch.size(); i++) {
          introducePair(stream, anchor, batch.get(i));
        }
        verifyMoveDelivered(
            stream, clock, anchor, batch.get(255), 50f + round, 3f, 9f, "round-" + round + "-pre");
        for (Session stale : batch) {
          leaveVillageWithoutForget(stale);
        }
      }
      Session finalViewer = villageSession(registry, nextSerial++, 12f, 2f, 0f);
      Session finalMover = villageSession(registry, nextSerial, 18f, 2f, 0f);
      all.add(finalViewer);
      all.add(finalMover);
      introducePair(stream, finalViewer, finalMover);
      verifyMoveDelivered(
          stream, clock, finalViewer, finalMover, 88f, 5f, 11f, "multiRoundStaleChurn-final");
    } finally {
      closeChannels(all);
    }
  }

  private static void active512CapacityProtection() {
    SessionManager registry = new SessionManager();
    AtomicLong clock = new AtomicLong();
    List<Session> all = new ArrayList<>();
    VillagePositionStream stream =
        new VillagePositionStream(
            registry,
            (target, packet) -> ((EmbeddedChannel) target.channel()).writeOutbound(packet),
            clock::get,
            10.0);
    try {
      for (int i = 1; i <= CAPACITY; i++) {
        all.add(villageSession(registry, i, 10f, 2f, 0f));
      }
      Session viewer0 = all.get(0);
      for (int i = 1; i < CAPACITY; i++) {
        introducePair(stream, viewer0, all.get(i));
      }
      Session overflow = villageSession(registry, 513, 15f, 2f, 0f);
      all.add(overflow);
      introducePair(stream, overflow, viewer0);
      introducePair(stream, viewer0, overflow);

      overflow.scenePosition(new float[] {77f, 4f, 6f});
      stream.changed(overflow);
      require(
          drainLatest3872(viewer0, clock, 50).isEmpty(),
          "overflow player 513 should be safely skipped when 512 active seats are full");

      verifyMoveDelivered(
          stream, clock, viewer0, all.get(1), 66f, 9f, 3f, "active512CapacityProtection");
    } finally {
      closeChannels(all);
    }
  }

  private static void spatialScenesReadAndPeriodicSweep() {
    SessionManager registry = new SessionManager();
    SpatialAoiGrid.Scenes scenes = new SpatialAoiGrid.Scenes();
    List<Session> all = new ArrayList<>();
    try {
      List<Session> sameCell = new ArrayList<>(20);
      List<Session> farCell = new ArrayList<>(20);
      for (int i = 1; i <= 20; i++) {
        Session s = villageSession(registry, i, 10f, 2f, 10f);
        sameCell.add(s);
        all.add(s);
        scenes.update(s);
      }
      for (int i = 21; i <= 40; i++) {
        Session s = villageSession(registry, i, 1000f, 2f, 1000f);
        farCell.add(s);
        all.add(s);
        scenes.update(s);
      }
      require(scenes.size() == 40, "expected initial grid size 40, got " + scenes.size());

      for (int i = 5; i < 20; i++) {
        sameCell.get(i).villageEntry(false);
      }
      for (Session far : farCell) {
        far.villageEntry(false);
      }

      Session activeViewer = sameCell.get(0);
      Collection<Session> first = scenes.candidates(activeViewer, registry);
      require(first.size() == 4, "expected 4 live peers on first candidates, got " + first.size());
      for (Session peer : first) {
        require(peer.villageEntry(), "candidates returned stale peer");
      }
      require(
          scenes.size() == 25,
          "expected 15 same-cell stale sessions removed immediately (size=25), got " + scenes.size());

      for (int call = 2; call <= 64; call++) {
        Collection<Session> peers = scenes.candidates(activeViewer, registry);
        require(peers.size() == 4, "expected 4 live peers on call " + call + ", got " + peers.size());
      }
      require(
          scenes.size() == 5,
          "expected periodic sweep to remove all 20 far-cell stale sessions (size=5), got "
              + scenes.size());
    } finally {
      closeChannels(all);
    }
  }

  private static void spatialScenesCrossTownEviction() {
    SessionManager registry = new SessionManager();
    SpatialAoiGrid.Scenes scenes = new SpatialAoiGrid.Scenes();
    List<Session> all = new ArrayList<>();
    try {
      Session viewer = villageSession(registry, 1, 10f, 2f, 10f);
      Session stayPeer = villageSession(registry, 2, 20f, 2f, 10f);
      Session townSwitcher = villageSession(registry, 3, 30f, 2f, 10f);
      Session sectorSwitcher = villageSession(registry, 4, 40f, 2f, 10f);
      Session farTownSwitcher = villageSession(registry, 5, 1000f, 2f, 1000f);
      all.add(viewer);
      all.add(stayPeer);
      all.add(townSwitcher);
      all.add(sectorSwitcher);
      all.add(farTownSwitcher);
      for (Session s : all) {
        scenes.update(s);
      }
      require(scenes.size() == 5, "expected initial grid size 5, got " + scenes.size());

      townSwitcher.currentStage("TownB");
      sectorSwitcher.combatSector("Market");
      farTownSwitcher.currentStage("TownB");

      Collection<Session> first = scenes.candidates(viewer, registry);
      require(
          first.size() == 1 && first.contains(stayPeer),
          "candidates must exclude peers whose town or combatSector changed, got " + first.size());
      require(
          scenes.size() == 3,
          "same-cell cross-town and cross-sector peers must be evicted immediately (size=3), got "
              + scenes.size());

      for (int call = 2; call <= 64; call++) {
        Collection<Session> peers = scenes.candidates(viewer, registry);
        require(peers.size() == 1 && peers.contains(stayPeer), "expected only stayPeer on call " + call);
      }
      require(
          scenes.size() == 2,
          "periodic sweep must evict far-cell cross-town peer (size=2), got " + scenes.size());
    } finally {
      closeChannels(all);
    }
  }

  @SuppressWarnings("unchecked")
  private static SpatialAoiGrid<Session> movementGridOf(VillagePositionStream stream) {
    try {
      Field field = VillagePositionStream.class.getDeclaredField("movementGrid");
      field.setAccessible(true);
      return (SpatialAoiGrid<Session>) field.get(stream);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError("failed to access movementGrid", failure);
    }
  }

  @SuppressWarnings("unchecked")
  private static IdentityHashMap<Session, ?> identityMapOf(
      VillagePositionStream stream, String fieldName) {
    try {
      Field field = VillagePositionStream.class.getDeclaredField(fieldName);
      field.setAccessible(true);
      return (IdentityHashMap<Session, ?>) field.get(stream);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError("failed to access " + fieldName, failure);
    }
  }

  @SuppressWarnings("unchecked")
  private static void seedFanoutTimestamp(VillagePositionStream stream, Session session) {
    IdentityHashMap<Session, long[]> timestamps =
        (IdentityHashMap<Session, long[]>) identityMapOf(stream, "fanoutTimestamps");
    timestamps.put(session, new long[] {1L});
  }

  private static void invokeReconcileStalePeer(VillagePositionStream stream, Session peer) {
    try {
      Method method = VillagePositionStream.class.getDeclaredMethod("reconcileStalePeer", Session.class);
      method.setAccessible(true);
      method.invoke(stream, peer);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError("failed to invoke reconcileStalePeer", failure);
    }
  }

  private static void assertStaleContainersState(
      VillagePositionStream stream,
      Session session,
      boolean expectedInGrid,
      boolean expectedInMaps,
      String context) {
    require(
        movementGridOf(stream).contains(session) == expectedInGrid,
        context + ": unexpected movementGrid presence=" + movementGridOf(stream).contains(session));
    require(
        identityMapOf(stream, "motionStates").containsKey(session) == expectedInMaps,
        context + ": unexpected motionStates presence");
    require(
        identityMapOf(stream, "fanoutThrottles").containsKey(session) == expectedInMaps,
        context + ": unexpected fanoutThrottles presence");
    require(
        identityMapOf(stream, "fanoutTimestamps").containsKey(session) == expectedInMaps,
        context + ": unexpected fanoutTimestamps presence");
  }

  private static void coldSyncClearsStaleMotionAndThrottleState() {
    SessionManager registry = new SessionManager();
    AtomicLong clock = new AtomicLong();
    List<Session> all = new ArrayList<>();
    VillagePositionStream stream =
        new VillagePositionStream(registry, (target, packet) -> {}, clock::get, 10.0);
    try {
      Session activeMover = villageSession(registry, 1, 10f, 0f, 10f);
      Session activePeer = villageSession(registry, 2, 20f, 0f, 10f);
      Session staleUnseated = villageSession(registry, 3, 15f, 0f, 10f);
      Session staleOutOfGrid = villageSession(registry, 4, 25f, 0f, 10f);
      all.addAll(List.of(activeMover, activePeer, staleUnseated, staleOutOfGrid));

      Packet p1 = VillagePositionStream.encodePositionSync(
          staleUnseated.playerSerial(), new float[] {16f, 0f, 10f}, 1);
      Packet p2 = VillagePositionStream.encodePositionSync(
          staleOutOfGrid.playerSerial(), new float[] {26f, 0f, 10f}, 1);
      require(stream.onMovementUplink(staleUnseated, p1) > 0, "staleUnseated must fanout");
      require(stream.onMovementUplink(staleOutOfGrid, p2) > 0, "staleOutOfGrid must fanout");
      seedFanoutTimestamp(stream, staleUnseated);
      seedFanoutTimestamp(stream, staleOutOfGrid);

      assertStaleContainersState(stream, staleUnseated, true, true, "pre-disconnect staleUnseated");
      assertStaleContainersState(stream, staleOutOfGrid, true, true, "pre-disconnect staleOutOfGrid");

      // Simulate staleOutOfGrid leaving movementGrid via indexMovementPeer before disconnecting.
      staleOutOfGrid.identityFrameSent(false);
      stream.changed(staleOutOfGrid);
      assertStaleContainersState(stream, staleOutOfGrid, false, true, "out-of-grid pre-disconnect");

      // Disconnect both without calling stream.forget(session).
      registry.remove(staleUnseated);
      ((EmbeddedChannel) staleUnseated.channel()).finishAndReleaseAll();
      registry.remove(staleOutOfGrid);
      ((EmbeddedChannel) staleOutOfGrid.channel()).finishAndReleaseAll();

      clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(60));
      Packet triggerColdSync = VillagePositionStream.encodePositionSync(
          activeMover.playerSerial(), new float[] {11f, 0f, 10f}, 2);
      require(stream.onMovementUplink(activeMover, triggerColdSync) == 1,
          "activeMover should deliver to activePeer after cold sync");

      assertStaleContainersState(stream, staleUnseated, false, false, "post-cold-sync staleUnseated");
      assertStaleContainersState(stream, staleOutOfGrid, false, false, "post-cold-sync staleOutOfGrid");
      require(movementGridOf(stream).contains(activeMover), "activeMover must remain in movementGrid");
      require(identityMapOf(stream, "motionStates").containsKey(activeMover),
          "activeMover must retain motionStates");
      require(identityMapOf(stream, "fanoutThrottles").containsKey(activeMover),
          "activeMover must retain fanoutThrottles");
    } finally {
      closeChannels(all);
    }
  }

  private static void reconcileStalePeerClearsMotionAndThrottleState() {
    SessionManager registry = new SessionManager();
    AtomicLong clock = new AtomicLong();
    List<Session> all = new ArrayList<>();
    VillagePositionStream stream =
        new VillagePositionStream(registry, (target, packet) -> {}, clock::get, 10.0);
    try {
      Session activePeer = villageSession(registry, 1, 10f, 0f, 10f);
      Session disconnectedPeer = villageSession(registry, 2, 15f, 0f, 10f);
      all.addAll(List.of(activePeer, disconnectedPeer));

      Packet p = VillagePositionStream.encodePositionSync(
          disconnectedPeer.playerSerial(), new float[] {16f, 0f, 10f}, 1);
      require(stream.onMovementUplink(disconnectedPeer, p) == 1, "disconnectedPeer must fanout");
      seedFanoutTimestamp(stream, disconnectedPeer);
      assertStaleContainersState(stream, disconnectedPeer, true, true, "pre-reconcile disconnected");

      registry.remove(disconnectedPeer);
      ((EmbeddedChannel) disconnectedPeer.channel()).finishAndReleaseAll();

      invokeReconcileStalePeer(stream, disconnectedPeer);
      assertStaleContainersState(stream, disconnectedPeer, false, false, "post-reconcile disconnected");

      // Null inputs must remain safe and never throw.
      invokeReconcileStalePeer(stream, null);
      stream.forget(null);
    } finally {
      closeChannels(all);
    }
  }

  private static void onlinePlayerMoveAndTownSwitchNotEvicted() {
    SessionManager registry = new SessionManager();
    AtomicLong clock = new AtomicLong();
    List<Session> all = new ArrayList<>();
    List<Integer> receivedBy = new ArrayList<>();
    VillagePositionStream stream =
        new VillagePositionStream(
            registry, (target, packet) -> receivedBy.add(target.playerSerial()), clock::get, 10.0);
    try {
      Session townAPeer = villageSession(registry, 1, 10f, 0f, 10f);
      Session mover = villageSession(registry, 2, 15f, 0f, 10f);
      Session townBPeer = villageSession(registry, 3, 15f, 0f, 10f);
      townBPeer.currentStage("TownB");
      townBPeer.combatSector("Market");
      Session leaver = villageSession(registry, 4, 12f, 0f, 10f);
      all.addAll(List.of(townAPeer, mover, townBPeer, leaver));

      Packet moveInTownA = VillagePositionStream.encodePositionSync(
          mover.playerSerial(), new float[] {16f, 0f, 10f}, 1);
      require(stream.onMovementUplink(mover, moveInTownA) == 2,
          "mover in TownA must deliver to townAPeer and leaver");
      require(identityMapOf(stream, "motionStates").containsKey(mover),
          "mover must have motionStates after TownA uplink");
      require(identityMapOf(stream, "fanoutThrottles").containsKey(mover),
          "mover must have fanoutThrottles after TownA uplink");

      // Online player switches town/sector while remaining Stage.GAME and registered.
      mover.currentStage("TownB");
      mover.combatSector("Market");
      invokeReconcileStalePeer(stream, mover);
      require(identityMapOf(stream, "motionStates").containsKey(mover),
          "reconcileStalePeer must not evict online town-switching player motionStates");
      require(identityMapOf(stream, "fanoutThrottles").containsKey(mover),
          "reconcileStalePeer must not evict online town-switching player fanoutThrottles");

      // Trigger cold sync by removing leaver without forget.
      registry.remove(leaver);
      ((EmbeddedChannel) leaver.channel()).finishAndReleaseAll();
      clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(60));
      Packet townAUplink = VillagePositionStream.encodePositionSync(
          townAPeer.playerSerial(), new float[] {11f, 0f, 10f}, 2);
      stream.onMovementUplink(townAPeer, townAUplink);

      require(identityMapOf(stream, "motionStates").containsKey(mover),
          "cold sync must not evict online player motionStates");
      require(identityMapOf(stream, "fanoutThrottles").containsKey(mover),
          "cold sync must not evict online player fanoutThrottles");

      receivedBy.clear();
      clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(60));
      Packet moveInTownB = VillagePositionStream.encodePositionSync(
          mover.playerSerial(), new float[] {17f, 0f, 10f}, 3);
      int delivered = stream.onMovementUplink(mover, moveInTownB);
      require(delivered == 1 && receivedBy.equals(List.of(townBPeer.playerSerial())),
          "online player must continue normal fanout in TownB after town switch, got " + receivedBy);
    } finally {
      closeChannels(all);
    }
  }

  public static void main(String[] args) {
    reclaimAfter512StaleLeave();
    multiRoundStaleChurn();
    active512CapacityProtection();
    spatialScenesReadAndPeriodicSweep();
    spatialScenesCrossTownEviction();
    coldSyncClearsStaleMotionAndThrottleState();
    reconcileStalePeerClearsMotionAndThrottleState();
    onlinePlayerMoveAndTownSwitchNotEvicted();
    System.out.println("PASS: AoiStaleCleanupRegression (512 reclaim + 3x256 churn + 512 active guard + Scenes sweep + cross-town eviction + cold-sync/reconcile stale state cleanup)");
  }
}
