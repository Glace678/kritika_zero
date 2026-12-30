// 【模块职责】验证 INV-07 候选隔离、INV-08 零幽灵滞留、INV-09 阻断死会话复活与多线程并发原子性。
// 【上游入口与下游输出】直接驱动 SpatialAoiGrid.Scenes 与 VillagePositionStream，断言候选集、内部索引与锁外发包。
// 【线程模型与不变量】覆盖单线程确定性场景与多线程并发压测，确保零死锁、零回退泄露、零幽灵条目与锁外发送。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持 INV-07/08/09、spatial 死字段移除及多线程压测五组校验不删减。
package org.jfzr.net.aoi;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class AoiLeakAndGhostCleanupRegressionTest {
  private static final long MS = 1_000_000L;

  private static void require(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static Session makeSession(
      SessionManager sm, int id, boolean village, String stage, String sector, float x, float z) {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session s = new Session("s-" + id, ch, Stage.GAME);
    s.characterId(100 + id);
    s.playerSerial(1000 + id);
    s.villageEntry(village);
    s.currentStage(stage);
    s.combatSector(sector);
    s.identityFrameSent(true);
    s.villageASent(village);
    s.sceneIdentity(new RoleBusinessFrames.Scene(
        1000 + id, 1, 1, stage, x, 0f, z, 0f, 0f, 1f, 1f, 1f, 1f, 100 + id, false, village));
    sm.add(s);
    return s;
  }

  private static void closeAll(List<Session> sessions) {
    for (Session s : sessions) {
      EmbeddedChannel ch = (EmbeddedChannel) s.channel();
      if (ch.isOpen()) {
        ch.finishAndReleaseAll();
      }
    }
  }

  private static Object readField(Object target, String name) throws Exception {
    Field field = target.getClass().getDeclaredField(name);
    field.setAccessible(true);
    return field.get(target);
  }

  @SuppressWarnings("unchecked")
  private static int ghostAndLeakEntries(VillagePositionStream stream, List<Session> deadSessions)
      throws Exception {
    SpatialAoiGrid<Session> grid = (SpatialAoiGrid<Session>) readField(stream, "movementGrid");
    Map<Session, ?> motion = (Map<Session, ?>) readField(stream, "motionStates");
    Map<Session, ?> fanout = (Map<Session, ?>) readField(stream, "fanoutTimestamps");
    Map<Session, ?> active = (Map<Session, ?>) readField(stream, "active");
    int count = 0;
    for (Session dead : deadSessions) {
      if (grid.contains(dead)) {
        count++;
      }
      if (motion.containsKey(dead)) {
        count++;
      }
      if (fanout.containsKey(dead)) {
        count++;
      }
      if (active.containsKey(dead)) {
        count++;
      }
    }
    return count;
  }

  private static VillagePositionStream.ActionSync sampleAction(int serial, float x, float z, int ts) {
    return new VillagePositionStream.ActionSync(
        serial, 10, 777, Map.of("k", "v"), x, 0f, z,
        (short) 1, (short) 0, (short) 0, (short) 1, ts, 123, 9, 50, false);
  }

  private static void testInv07NoGlobalFallbackLeak() {
    SessionManager sm = new SessionManager();
    SpatialAoiGrid.Scenes scenes = new SpatialAoiGrid.Scenes();
    List<Session> all = new ArrayList<>();
    try {
      Session townA1 = makeSession(sm, 1, true, "TownA", "Square", 0f, 0f);
      Session townA2 = makeSession(sm, 2, true, "TownA", "Square", 50f, 0f);
      Session townB = makeSession(sm, 3, true, "TownB", "Square", 0f, 0f);
      Session dungeon = makeSession(sm, 4, false, "Stg_01", "Sec_1", 0f, 0f);
      all.addAll(List.of(townA1, townA2, townB, dungeon));

      scenes.update(townA1);
      scenes.update(townA2);
      scenes.update(townB);
      require(scenes.candidates(townA1, sm).equals(List.of(townA2)), "live village peer recalled");

      // Null session -> empty
      require(scenes.candidates(null, sm).isEmpty(), "null session must return empty");

      // Cross-town transition (scenePosition == null) -> evict self & return empty (no global leak)
      townA1.scenePosition(null);
      Collection<Session> transition = scenes.candidates(townA1, sm);
      require(transition.isEmpty(), "INV-07: null scenePosition must not fallback to byStage(GAME)");
      require(scenes.size() == 2, "INV-07: transitioning session must be evicted from grid");

      // Non-village / dungeon session -> empty (no global leak)
      require(scenes.candidates(dungeon, sm).isEmpty(), "INV-07: dungeon session must return empty");

      // Closed channel or removed from SessionManager -> evict & return empty
      sm.remove(townB);
      require(scenes.candidates(townB, sm).isEmpty(), "INV-07: removed session must return empty");
      require(scenes.size() == 1, "INV-07: removed session must be evicted from grid");
    } finally {
      closeAll(all);
    }
  }

  private static void testInv08LazyAndPeriodicGhostCleanup() throws Exception {
    String prevInterval = System.setProperty("jfzr.p14.aoi.fanout.minIntervalMs", "0");
    try {
      SessionManager sm = new SessionManager();
      AtomicLong clock = new AtomicLong(1_000_000_000L);
      List<Session> all = new ArrayList<>();
      VillagePositionStream stream =
          new VillagePositionStream(sm, (p, pk) -> {}, clock::get, 10.0);
      try {
        Session alice = makeSession(sm, 1, true, "TownA", "Square", 0f, 0f);
        Session nearDead = makeSession(sm, 2, true, "TownA", "Square", 20f, 0f);
        Session farDead = makeSession(sm, 3, true, "TownA", "Square", 5000f, 0f);
        Session otherTownDead = makeSession(sm, 4, true, "TownB", "Square", 0f, 0f);
        all.addAll(List.of(alice, nearDead, farDead, otherTownDead));

        // Populate movementGrid, motionStates, fanoutTimestamps, and active seats
        stream.introduced(alice, nearDead, nearDead.sceneIdentity(), nearDead.scenePosition(),
            nearDead.sceneDirection());
        stream.onMovementUplink(alice, VillagePositionStream.encodePositionSync(
            alice.playerSerial(), new float[] {1f, 0f, 0f}, 1));
        stream.onMovementUplink(nearDead, VillagePositionStream.encodePositionSync(
            nearDead.playerSerial(), new float[] {21f, 0f, 0f}, 1));
        stream.onMovementUplink(farDead, VillagePositionStream.encodePositionSync(
            farDead.playerSerial(), new float[] {5001f, 0f, 0f}, 1));
        stream.onMovementUplink(otherTownDead, VillagePositionStream.encodePositionSync(
            otherTownDead.playerSerial(), new float[] {1f, 0f, 0f}, 1));

        // Kill nearDead without calling forget()
        nearDead.identityFrameSent(false);
        stream.onMovementUplink(alice, VillagePositionStream.encodePositionSync(
            alice.playerSerial(), new float[] {2f, 0f, 0f}, 2));
        require(ghostAndLeakEntries(stream, List.of(nearDead)) == 0,
            "INV-08: nearby dead peer must be lazily purged from all maps");

        // Kill farDead (in-session leave without sm.remove) and otherTownDead (channel close)
        farDead.identityFrameSent(false);
        ((EmbeddedChannel) otherTownDead.channel()).finishAndReleaseAll();

        // Trigger periodic sweep within 64 fanout scans
        for (int step = 3; step <= 70; step++) {
          clock.addAndGet(60L * MS);
          stream.onMovementUplink(alice, VillagePositionStream.encodePositionSync(
              alice.playerSerial(), new float[] {2f + (step % 3), 0f, 0f}, step));
        }
        int ghosts = ghostAndLeakEntries(stream, List.of(nearDead, farDead, otherTownDead));
        require(ghosts == 0, "INV-08: ghost_and_leak_entries must be 0, got " + ghosts);
      } finally {
        closeAll(all);
      }
    } finally {
      if (prevInterval == null) {
        System.clearProperty("jfzr.p14.aoi.fanout.minIntervalMs");
      } else {
        System.setProperty("jfzr.p14.aoi.fanout.minIntervalMs", prevInterval);
      }
    }
  }

  private static void testInv09BlockDeadSessionResurrectionAndNoSpatialField() throws Exception {
    boolean hasSpatial = false;
    for (Field f : VillagePositionStream.class.getDeclaredFields()) {
      if ("spatial".equals(f.getName())) {
        hasSpatial = true;
      }
    }
    require(!hasSpatial, "dead field 'spatial' must be removed from VillagePositionStream");

    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> all = new ArrayList<>();
    VillagePositionStream stream =
        new VillagePositionStream(sm, (p, pk) -> {}, clock::get, 10.0);
    try {
      Session dead = makeSession(sm, 1, true, "TownA", "Square", 10f, 10f);
      Session peer = makeSession(sm, 2, true, "TownA", "Square", 20f, 10f);
      all.addAll(List.of(dead, peer));

      // Establish valid motion anchor
      Packet ok = VillagePositionStream.encodePositionSync(
          dead.playerSerial(), new float[] {12f, 0f, 10f}, 10);
      require(stream.onMovementUplink(dead, ok) == 1, "initial valid uplink accepted");

      // Session disconnects and clears scenePosition
      ((EmbeddedChannel) dead.channel()).finishAndReleaseAll();
      sm.remove(dead);
      dead.scenePosition(null);

      // Direct rollbackToLastAccepted must NOT resurrect scenePosition
      stream.rollbackToLastAccepted(dead);
      require(dead.scenePosition() == null, "INV-09: rollbackToLastAccepted resurrected dead session");
      require(ghostAndLeakEntries(stream, List.of(dead)) == 0,
          "INV-09: rollbackToLastAccepted must purge dead session state");

      // Re-seed another session and test onMovementUplink + broadcast*Sync on closed/unready session
      Session left = makeSession(sm, 3, true, "TownA", "Square", 15f, 10f);
      all.add(left);
      Packet ok2 = VillagePositionStream.encodePositionSync(
          left.playerSerial(), new float[] {16f, 0f, 10f}, 10);
      require(stream.onMovementUplink(left, ok2) == 1, "second session baseline accepted");
      left.identityFrameSent(false);
      left.scenePosition(null);

      require(stream.onMovementUplink(left, ok2) == 0, "dead uplink must return 0");
      require(left.scenePosition() == null, "INV-09: onMovementUplink resurrected dead session");
      require(stream.broadcastDirectionSync(
          left, new float[] {17f, 0f, 10f}, (short) 1, (short) 0, (short) 0, (short) 0) == 0,
          "dead broadcastDirectionSync must return 0");
      require(stream.broadcastActionSync(
          left, sampleAction(left.playerSerial(), 17f, 10f, 20)) == 0,
          "dead broadcastActionSync must return 0");
      require(left.scenePosition() == null, "INV-09: broadcast*Sync resurrected dead session");
      require(ghostAndLeakEntries(stream, List.of(left)) == 0,
          "INV-09: dead session must leave 0 ghost entries");
    } finally {
      closeAll(all);
    }
  }

  private static void testConcurrentUplinkAndDisconnectStress() throws Exception {
    String prevInterval = System.setProperty("jfzr.p14.aoi.fanout.minIntervalMs", "0");
    try {
      SessionManager sm = new SessionManager();
      AtomicLong clock = new AtomicLong(1_000_000_000L);
      AtomicBoolean sendHeldLock = new AtomicBoolean(false);
      VillagePositionStream[] streamRef = new VillagePositionStream[1];
      VillagePositionStream stream = new VillagePositionStream(
          sm,
          (peer, pkt) -> {
            if (Thread.holdsLock(streamRef[0])) {
              sendHeldLock.set(true);
            }
          },
          clock::get,
          10.0);
      streamRef[0] = stream;

      List<Session> survivors = new ArrayList<>();
      List<Session> victims = new ArrayList<>();
      List<Session> all = new ArrayList<>();
      try {
        for (int i = 1; i <= 8; i++) {
          Session s = makeSession(sm, i, true, "TownA", "Square", i * 5f, 0f);
          survivors.add(s);
          all.add(s);
        }
        for (int i = 9; i <= 40; i++) {
          Session s = makeSession(sm, i, true, "TownA", "Square", (i - 8) * 3f, 5f);
          victims.add(s);
          all.add(s);
        }

        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try {
          for (int t = 0; t < 4; t++) {
            int workerId = t;
            futures.add(pool.submit(() -> {
              start.await();
              for (int iter = 1; iter <= 200; iter++) {
                Session s = all.get((workerId + iter) % all.size());
                float x = (iter % 10) * 1.5f;
                Packet pos = VillagePositionStream.encodePositionSync(
                    s.playerSerial(), new float[] {x, 0f, 0f}, iter);
                stream.onMovementUplink(s, pos);
                if ((iter & 3) == 0) {
                  stream.broadcastDirectionSync(
                      s, new float[] {x, 0f, 0.5f}, (short) 1, (short) 0, (short) 0, (short) 0);
                }
              }
              return null;
            }));
          }
          for (int t = 0; t < 4; t++) {
            int startIdx = t * 8;
            futures.add(pool.submit(() -> {
              start.await();
              for (int i = startIdx; i < startIdx + 8; i++) {
                Session v = victims.get(i);
                v.identityFrameSent(false);
                sm.remove(v);
                v.scenePosition(null);
                stream.forget(v);
              }
              return null;
            }));
          }
          start.countDown();
          for (Future<?> f : futures) {
            f.get(15, TimeUnit.SECONDS);
          }
        } finally {
          pool.shutdownNow();
        }

        require(!sendHeldLock.get(), "send.accept must execute strictly outside synchronized lock");

        // Trigger one sweep via survivor uplink to clear any victim that raced before disconnect
        Session anchor = survivors.get(0);
        for (int step = 1; step <= 65; step++) {
          clock.addAndGet(60L * MS);
          stream.onMovementUplink(anchor, VillagePositionStream.encodePositionSync(
              anchor.playerSerial(), new float[] {1f + (step % 2), 0f, 0f}, 1000 + step));
        }

        int ghosts = ghostAndLeakEntries(stream, victims);
        require(ghosts == 0, "concurrent stress must leave 0 ghost entries, got " + ghosts);
        for (Session v : victims) {
          require(v.scenePosition() == null, "disconnected victim must not have scenePosition resurrected");
        }
      } finally {
        closeAll(all);
      }
    } finally {
      if (prevInterval == null) {
        System.clearProperty("jfzr.p14.aoi.fanout.minIntervalMs");
      } else {
        System.setProperty("jfzr.p14.aoi.fanout.minIntervalMs", prevInterval);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    testInv07NoGlobalFallbackLeak();
    testInv08LazyAndPeriodicGhostCleanup();
    testInv09BlockDeadSessionResurrectionAndNoSpatialField();
    testConcurrentUplinkAndDisconnectStress();
    System.out.println("PASS: AoiLeakAndGhostCleanupRegressionTest (INV-07 + INV-08 + INV-09 + concurrency)");
  }
}
