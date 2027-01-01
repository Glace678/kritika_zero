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
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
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

  private static Object readField(Object target, String name) {
    try {
      Field field = target.getClass().getDeclaredField(name);
      field.setAccessible(true);
      return field.get(target);
    } catch (ReflectiveOperationException e) {
      throw new AssertionError("failed to read field " + name, e);
    }
  }

  private static void invokeReconcileStalePeer(VillagePositionStream stream, Session peer) {
    try {
      Method method = VillagePositionStream.class.getDeclaredMethod("reconcileStalePeer", Session.class);
      method.setAccessible(true);
      method.invoke(stream, peer);
    } catch (ReflectiveOperationException e) {
      throw new AssertionError("failed to invoke reconcileStalePeer", e);
    }
  }

  @SuppressWarnings("unchecked")
  private static void assertGhostAbsentFromAllTables(
      VillagePositionStream stream, Session ghost, String context) {
    SpatialAoiGrid<Session> mg = (SpatialAoiGrid<Session>) readField(stream, "movementGrid");
    Map<?, ?> ms = (Map<?, ?>) readField(stream, "motionStates");
    Map<?, ?> ft = (Map<?, ?>) readField(stream, "fanoutThrottles");
    Map<?, ?> active = (Map<?, ?>) readField(stream, "active");
    boolean inMg = mg.contains(ghost);
    boolean inMs = ms.containsKey(ghost);
    boolean inFt = ft.containsKey(ghost);
    boolean inActive = active.containsKey(ghost);
    require(
        !inMg && !inMs && !inFt && !inActive,
        context
            + ": stale ghost leaked handles ghostInMg="
            + inMg
            + " ghostInMs="
            + inMs
            + " ghostInFt="
            + inFt
            + " ghostInActive="
            + inActive);
  }

  @SuppressWarnings("unchecked")
  private static void disconnectedWithoutForgetLeavesZeroStaleHandles() {
    SessionManager registry = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> all = new ArrayList<>();
    VillagePositionStream stream =
        new VillagePositionStream(
            registry,
            (target, packet) -> ((EmbeddedChannel) target.channel()).writeOutbound(packet),
            clock::get,
            10.0);
    try {
      Session mover = villageSession(registry, 1, 10f, 2f, 10f);
      Session nearGhost = villageSession(registry, 2, 15f, 2f, 10f);
      Session farGhost = villageSession(registry, 3, 2000f, 2f, 2000f);
      Session farObserver = villageSession(registry, 4, 2010f, 2f, 2000f);
      Session directGhost = villageSession(registry, 5, 18f, 2f, 10f);
      all.add(mover);
      all.add(nearGhost);
      all.add(farGhost);
      all.add(farObserver);
      all.add(directGhost);

      introducePair(stream, mover, nearGhost);
      introducePair(stream, farObserver, farGhost);
      introducePair(stream, mover, directGhost);

      clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(100));
      require(
          stream.onMovementUplink(
                  nearGhost,
                  VillagePositionStream.encodePositionSync(
                      nearGhost.playerSerial(), new float[] {16f, 2f, 10f}, 1))
              > 0,
          "nearGhost initial uplink must deliver");
      require(
          stream.onMovementUplink(
                  farGhost,
                  VillagePositionStream.encodePositionSync(
                      farGhost.playerSerial(), new float[] {2001f, 2f, 2000f}, 1))
              > 0,
          "farGhost initial uplink must deliver");
      require(
          stream.onMovementUplink(
                  directGhost,
                  VillagePositionStream.encodePositionSync(
                      directGhost.playerSerial(), new float[] {19f, 2f, 10f}, 1))
              > 0,
          "directGhost initial uplink must deliver");

      Map<?, ?> ms = (Map<?, ?>) readField(stream, "motionStates");
      Map<?, ?> ft = (Map<?, ?>) readField(stream, "fanoutThrottles");
      require(
          ms.containsKey(nearGhost) && ft.containsKey(nearGhost),
          "nearGhost should populate motionStates and fanoutThrottles before disconnect");
      require(
          ms.containsKey(farGhost) && ft.containsKey(farGhost),
          "farGhost should populate motionStates and fanoutThrottles before disconnect");
      require(
          ms.containsKey(directGhost) && ft.containsKey(directGhost),
          "directGhost should populate motionStates and fanoutThrottles before disconnect");

      // Path A: reconcileStalePeer directly on disconnected peer without calling forget()
      registry.remove(directGhost);
      ((EmbeddedChannel) directGhost.channel()).finishAndReleaseAll();
      invokeReconcileStalePeer(stream, directGhost);
      assertGhostAbsentFromAllTables(stream, directGhost, "reconcileStalePeer");

      // Path B: ensureMovementGridSynced cleans both nearby and far disconnected peers
      registry.remove(nearGhost);
      ((EmbeddedChannel) nearGhost.channel()).finishAndReleaseAll();
      registry.remove(farGhost);
      ((EmbeddedChannel) farGhost.channel()).finishAndReleaseAll();

      clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(100));
      stream.onMovementUplink(
          mover,
          VillagePositionStream.encodePositionSync(
              mover.playerSerial(), new float[] {11f, 2f, 10f}, 2));

      assertGhostAbsentFromAllTables(stream, nearGhost, "ensureMovementGridSynced-near");
      assertGhostAbsentFromAllTables(stream, farGhost, "ensureMovementGridSynced-far");
    } finally {
      closeChannels(all);
    }
  }

  private static void concurrentForgetAndMovementUplinkLeavesZeroGhosts() {
    SessionManager registry = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> all = new ArrayList<>();
    VillagePositionStream stream =
        new VillagePositionStream(registry, (target, packet) -> {}, clock::get, 10.0);
    try {
      Session observer = villageSession(registry, 1, 10f, 2f, 10f);
      all.add(observer);
      AtomicReference<Throwable> failure = new AtomicReference<>();

      for (int round = 0; round < 120; round++) {
        int serial = 100 + round;
        Session mover = villageSession(registry, serial, 12f, 2f, 10f);
        all.add(mover);
        introducePair(stream, observer, mover);
        clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(100));
        Packet warmup =
            VillagePositionStream.encodePositionSync(serial, new float[] {12.5f, 2f, 10f}, 1);
        require(stream.onMovementUplink(mover, warmup) == 1, "warmup uplink must deliver");

        Packet posPkt =
            VillagePositionStream.encodePositionSync(serial, new float[] {13.0f, 2f, 10f}, 2);
        Packet dirPkt =
            VillagePositionStream.encodeDirectionSync(
                serial, new float[] {13.2f, 2f, 10f}, (short) 100, (short) 0, (short) 10, (short) 0);
        Packet actPkt =
            VillagePositionStream.encodeActionSync(
                serial,
                new VillagePositionStream.ActionSync(
                    serial, 1, 100, Map.of(), 13.4f, 2f, 10f,
                    (short) 100, (short) 0, (short) 0, (short) 0,
                    Float.floatToRawIntBits(1.0f), 1, 0, Float.floatToRawIntBits(0.0f), false));

        CyclicBarrier barrier = new CyclicBarrier(2);
        Thread uplinkThread =
            new Thread(
                () -> {
                  try {
                    barrier.await(5, TimeUnit.SECONDS);
                    clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(60));
                    stream.onMovementUplink(mover, posPkt);
                    clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(60));
                    stream.onMovementUplink(mover, dirPkt);
                    clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(60));
                    stream.onMovementUplink(mover, actPkt);
                  } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                  }
                },
                "uplink-race-" + round);

        Thread forgetThread =
            new Thread(
                () -> {
                  try {
                    barrier.await(5, TimeUnit.SECONDS);
                    registry.remove(mover);
                    ((EmbeddedChannel) mover.channel()).finishAndReleaseAll();
                    stream.forget(mover);
                  } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                  }
                },
                "forget-race-" + round);

        uplinkThread.start();
        forgetThread.start();
        try {
          uplinkThread.join(5000);
          forgetThread.join(5000);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new AssertionError("interrupted during concurrent forget test", e);
        }
        require(!uplinkThread.isAlive() && !forgetThread.isAlive(), "race threads did not finish");
        if (failure.get() != null) {
          throw new AssertionError("concurrent forget/uplink threw exception", failure.get());
        }
        assertGhostAbsentFromAllTables(stream, mover, "concurrent-round-" + round);
      }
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
    disconnectedWithoutForgetLeavesZeroStaleHandles();
    concurrentForgetAndMovementUplinkLeavesZeroGhosts();
    System.out.println("PASS: AoiStaleCleanupRegression (512 reclaim + 3x256 churn + 512 active guard + Scenes sweep + cross-town eviction + stale handle zero-leak + concurrent forget race)");
  }
}
