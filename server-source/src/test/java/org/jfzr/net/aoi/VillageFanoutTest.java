// 【模块职责】验证米制空间网格邻域查询、200 人聚集距离优先上限及同类包节流契约。
// 【上游入口与下游输出】直接驱动 SpatialAoiGrid 与 VillagePositionStream，以可控时钟与内嵌通道校验投递结果。
// 【线程模型与不变量】单线程确定性推进时钟，验证稳态零全服扫描、近身公平性与节流恢复。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整默认上限或节流间隔时同步核对四项量化验收判据。
package org.jfzr.net.aoi;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class VillageFanoutTest {
  private static final long MS = 1_000_000L;

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static Session makeSession(
      SessionManager manager,
      int id,
      String town,
      String sector,
      float x,
      float z,
      boolean village) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session("s-" + id, channel, Stage.GAME);
    session.characterId(id);
    session.playerSerial(1000 + id);
    session.identityFrameSent(true);
    session.villageEntry(village);
    session.currentStage(town);
    session.combatSector(sector);
    session.scenePosition(new float[] {x, 0f, z});
    session.sceneDirection(new float[] {0f, 0f, 1f});
    manager.add(session);
    return session;
  }

  private static void closeAll(List<Session> sessions) {
    for (Session session : sessions) {
      ((EmbeddedChannel) session.channel()).finishAndReleaseAll();
    }
  }

  private static void testSpatialGridRadiusAndContains() {
    SpatialAoiGrid<Integer> grid = new SpatialAoiGrid<>(30.0);
    grid.put(1, "TownA", "V:Square", 0.0, 0.0);
    grid.put(2, "TownA", "V:Square", 85.0, 0.0);
    grid.put(3, "TownA", "V:Square", 150.0, 0.0);
    grid.put(4, "TownA", "D:Square", 5.0, 0.0);

    require(grid.contains(1) && grid.contains(2), "contains must report indexed peers");
    require(!grid.contains(999), "contains must be false for unknown peer");
    require(grid.nearby(1).isEmpty(), "default 3x3 nearby should not reach 85m at 30m cell width");
    List<Integer> span3 = grid.nearby(1, 3);
    require(span3.contains(2) && !span3.contains(3) && !span3.contains(4),
        "nearby(id, 3) must include 85m peer and isolate other rooms/far cells");

    grid.remove(2);
    require(!grid.contains(2), "contains must be false after remove");
  }

  private static void test200CrowdFanoutCap() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(0L);
    List<Session> crowd = new ArrayList<>(200);
    int[] totalSent = new int[1];
    VillagePositionStream stream =
        new VillagePositionStream(sm, (peer, pkt) -> totalSent[0]++, clock::get, 10.0);
    try {
      for (int i = 0; i < 200; i++) {
        float x = (i % 20) * 30f;
        float z = (i / 20) * 30f;
        crowd.add(makeSession(sm, i + 1, "TownA", "Square", x, z, true));
      }
      int maxSingle = 0;
      for (int i = 0; i < crowd.size(); i++) {
        Session sender = crowd.get(i);
        float[] p = sender.scenePosition();
        Packet pkt = VillagePositionStream.encodePositionSync(
            sender.playerSerial(), new float[] {p[0] + 1f, 0f, p[2]}, i + 1);
        int sent = stream.onMovementUplink(sender, pkt);
        if (sent > maxSingle) {
          maxSingle = sent;
        }
      }
      require(totalSent[0] <= 4000, "200-crowd totalSent exceeded 4000: " + totalSent[0]);
      require(maxSingle <= 20, "single uplink delivered > 20 peers: " + maxSingle);
      require(totalSent[0] == 4000, "expected 200 * 20 = 4000 deliveries, got " + totalSent[0]);
      System.out.println("PASS: 200-crowd cap totalSent=" + totalSent[0] + " maxSingle=" + maxSingle);
    } finally {
      closeAll(crowd);
    }
  }

  private static void testDistancePriorityFairness() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(0L);
    List<Session> all = new ArrayList<>();
    Set<Integer> received = new HashSet<>();
    VillagePositionStream stream =
        new VillagePositionStream(sm, (peer, pkt) -> received.add(peer.characterId()), clock::get, 10.0);
    try {
      Set<Integer> farIds = new HashSet<>();
      for (int i = 0; i < 30; i++) {
        int id = 100 + i;
        farIds.add(id);
        all.add(makeSession(sm, id, "TownA", "Square", 600f + i * 6f, 0f, true));
      }
      Set<Integer> nearIds = new HashSet<>();
      for (int i = 0; i < 20; i++) {
        int id = 10 + i;
        nearIds.add(id);
        all.add(makeSession(sm, id, "TownA", "Square", 5f + i * 2f, 0f, true));
      }
      Session sender = makeSession(sm, 1, "TownA", "Square", 0f, 0f, true);
      all.add(sender);

      Packet pkt = VillagePositionStream.encodePositionSync(
          sender.playerSerial(), new float[] {0f, 0f, 0f}, 1);
      int delivered = stream.onMovementUplink(sender, pkt);
      require(delivered == 20, "expected 20 nearest peers delivered, got " + delivered);
      require(received.equals(nearIds), "received set must equal exact 20 near peers");
      for (int farId : farIds) {
        require(!received.contains(farId), "far peer should not displace near peer: " + farId);
      }
      System.out.println("PASS: distance-priority fairness exact 20 near peers");
    } finally {
      closeAll(all);
    }
  }

  private static void testSteadyStateZeroFullScanAndMetricHit() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(0L);
    List<Session> all = new ArrayList<>();
    Map<Integer, Integer> rxCounts = new HashMap<>();
    VillagePositionStream stream =
        new VillagePositionStream(
            sm,
            (peer, pkt) -> rxCounts.merge(peer.characterId(), 1, Integer::sum),
            clock::get,
            10.0);
    try {
      Session sender = makeSession(sm, 1, "TownA", "Square", 0f, 0f, true);
      all.add(sender);
      Session near10m = makeSession(sm, 2, "TownA", "Square", 100f, 0f, true);
      all.add(near10m);
      for (int i = 3; i <= 200; i++) {
        all.add(makeSession(sm, i, "TownA", "Square", 200f + (i % 50) * 10f, 100f, true));
      }
      Set<Integer> isolatedIds = new HashSet<>();
      for (int i = 201; i <= 600; i++) {
        isolatedIds.add(i);
        all.add(makeSession(sm, i, "TownB", "Square", 10f, 0f, true));
      }
      for (int i = 601; i <= 1000; i++) {
        isolatedIds.add(i);
        all.add(makeSession(sm, i, "TownA", "Square", 1200f + (i - 600), 0f, true));
      }

      Packet warmup = VillagePositionStream.encodePositionSync(
          sender.playerSerial(), new float[] {0f, 0f, 0f}, 1);
      int warmSent = stream.onMovementUplink(sender, warmup);
      require(warmSent > 0 && warmSent <= 20, "warmup uplink must deliver within cap");
      require(rxCounts.getOrDefault(2, 0) == 1, "10m (100 world units) peer must be hit");

      int syncBeforeSteady = stream.coldSyncCount();
      for (int step = 1; step <= 1000; step++) {
        clock.addAndGet(60L * MS);
        Packet pkt = VillagePositionStream.encodePositionSync(
            sender.playerSerial(), new float[] {step % 5, 0f, 0f}, step + 1);
        int sent = stream.onMovementUplink(sender, pkt);
        require(sent > 0 && sent <= 20, "steady uplink must deliver within cap at step " + step);
      }
      int syncDelta = stream.coldSyncCount() - syncBeforeSteady;
      require(syncDelta == 0, "steady-state uplinks must trigger 0 byStage scans, got " + syncDelta);
      require(rxCounts.getOrDefault(2, 0) == 1001, "10m peer must receive all 1001 uplinks");
      for (int isolatedId : isolatedIds) {
        require(rxCounts.getOrDefault(isolatedId, 0) == 0,
            "other-town or >90m peer must receive 0 packets: " + isolatedId);
      }
      System.out.println("PASS: 1000-session steady state coldSyncDelta=" + syncDelta + " near10mRx=1001");
    } finally {
      closeAll(all);
    }
  }

  private static void testSameOpcodeThrottleAndCrossOpcodeIsolation() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(0L);
    List<Session> all = new ArrayList<>();
    List<Integer> rxOpcodes = new ArrayList<>();
    VillagePositionStream stream =
        new VillagePositionStream(sm, (peer, pkt) -> rxOpcodes.add(pkt.opcode()), clock::get, 10.0);
    try {
      Session alice = makeSession(sm, 1, "TownA", "Square", 0f, 0f, true);
      Session bob = makeSession(sm, 2, "TownA", "Square", 20f, 0f, true);
      all.add(alice);
      all.add(bob);

      Packet pos0 = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {5f, 1f, 6f}, 1);
      Packet dir0 = VillagePositionStream.encodeDirectionSync(
          alice.playerSerial(), new float[] {6f, 1f, 7f}, (short) 1, (short) 0, (short) 1, (short) 0);
      Packet act0 = VillagePositionStream.encodeActionSync(
          alice.playerSerial(),
          new VillagePositionStream.ActionSync(
              alice.playerSerial(), 9, 777, Map.of("k", "v"), 7f, 1f, 8f,
              (short) 1, (short) 0, (short) 0, (short) 1, 100, 123, 8, 50, false));

      require(stream.onMovementUplink(alice, pos0) == 1, "t=0ms 0xA8B2 must fanout");
      require(stream.onMovementUplink(alice, dir0) == 1, "t=0ms 0x1379 must not be blocked by 0xA8B2");
      require(stream.onMovementUplink(alice, act0) == 1, "t=0ms 0x66DC must not be blocked");

      clock.set(10L * MS);
      Packet pos10 = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {15f, 2f, 16f}, 2);
      require(stream.onMovementUplink(alice, pos10) == 0, "t=10ms duplicate 0xA8B2 must be throttled");
      require(alice.scenePosition()[0] == 15f && alice.scenePosition()[2] == 16f,
          "throttled 0xA8B2 must still update sender.scenePosition");

      clock.set(60L * MS);
      Packet pos60 = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {25f, 3f, 26f}, 3);
      require(stream.onMovementUplink(alice, pos60) == 1, "t=60ms 0xA8B2 must resume fanout");
      require(rxOpcodes.size() == 4, "expected 4 total received packets, got " + rxOpcodes.size());

      stream.forget(alice);
      clock.set(65L * MS);
      Packet pos65 = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {26f, 3f, 26f}, 4);
      require(stream.onMovementUplink(alice, pos65) == 1, "forget must clear throttle timestamp");
      System.out.println("PASS: same-opcode throttle & cross-opcode isolation verified");
    } finally {
      closeAll(all);
    }
  }

  private static void testPropertyOverrides() {
    String prevMax = System.getProperty("jfzr.p14.aoi.fanout.maxPeers");
    String prevInterval = System.getProperty("jfzr.p14.aoi.fanout.minIntervalMs");
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(0L);
    List<Session> all = new ArrayList<>();
    try {
      System.setProperty("jfzr.p14.aoi.fanout.maxPeers", "5");
      System.setProperty("jfzr.p14.aoi.fanout.minIntervalMs", "0");
      VillagePositionStream stream =
          new VillagePositionStream(sm, (peer, pkt) -> {}, clock::get, 10.0);
      Session sender = makeSession(sm, 1, "TownA", "Square", 0f, 0f, true);
      all.add(sender);
      for (int i = 2; i <= 15; i++) {
        all.add(makeSession(sm, i, "TownA", "Square", i * 5f, 0f, true));
      }
      Packet pkt = VillagePositionStream.encodePositionSync(
          sender.playerSerial(), new float[] {1f, 0f, 1f}, 1);
      require(stream.onMovementUplink(sender, pkt) == 5, "maxPeers=5 override must cap at 5");
      require(stream.onMovementUplink(sender, pkt) == 5, "minIntervalMs=0 override must disable throttle");
      System.out.println("PASS: property overrides verified");
    } finally {
      closeAll(all);
      if (prevMax == null) {
        System.clearProperty("jfzr.p14.aoi.fanout.maxPeers");
      } else {
        System.setProperty("jfzr.p14.aoi.fanout.maxPeers", prevMax);
      }
      if (prevInterval == null) {
        System.clearProperty("jfzr.p14.aoi.fanout.minIntervalMs");
      } else {
        System.setProperty("jfzr.p14.aoi.fanout.minIntervalMs", prevInterval);
      }
    }
  }

  private static void testUnreadySessionsDoNotThrashColdSyncAndPromoteWhenReady() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(0L);
    List<Session> all = new ArrayList<>();
    Map<Integer, Integer> rxCounts = new HashMap<>();
    VillagePositionStream stream =
        new VillagePositionStream(
            sm,
            (peer, pkt) -> rxCounts.merge(peer.characterId(), 1, Integer::sum),
            clock::get,
            10.0);
    try {
      Session alice = makeSession(sm, 1, "TownA", "Square", 0f, 0f, true);
      Session bob = makeSession(sm, 2, "TownA", "Square", 20f, 0f, true);
      all.add(alice);
      all.add(bob);

      Session charSelect = new Session("s-charselect", new EmbeddedChannel(), Stage.GAME);
      charSelect.characterId(-1);
      sm.add(charSelect);
      all.add(charSelect);

      for (int i = 0; i < 50; i++) {
        Session empty = new Session("s-empty-" + i, new EmbeddedChannel(), Stage.GAME);
        sm.add(empty);
        all.add(empty);
      }

      for (int step = 1; step <= 100; step++) {
        clock.addAndGet(60L * MS);
        Packet pkt = VillagePositionStream.encodePositionSync(
            alice.playerSerial(), new float[] {step % 5, 0f, 0f}, step);
        int sent = stream.onMovementUplink(alice, pkt);
        require(sent == 1, "expected 1 ready peer delivered at step " + step + ", got " + sent);
      }
      require(stream.coldSyncCount() == 1,
          "expected exactly 1 initial cold sync with 0 steady-state delta, got " + stream.coldSyncCount());
      require(rxCounts.getOrDefault(2, 0) == 100,
          "ready peer bob must receive all 100 uplinks, got " + rxCounts.getOrDefault(2, 0));

      charSelect.characterId(3);
      charSelect.playerSerial(1003);
      charSelect.identityFrameSent(true);
      charSelect.villageEntry(true);
      charSelect.currentStage("TownA");
      charSelect.combatSector("Square");
      charSelect.scenePosition(new float[] {30f, 0f, 0f});
      charSelect.sceneDirection(new float[] {0f, 0f, 1f});

      clock.addAndGet(300L * MS);
      Packet promotePkt = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {2f, 0f, 0f}, 101);
      int deliveredAfterReady = stream.onMovementUplink(alice, promotePkt);
      require(deliveredAfterReady == 2,
          "newly ready pending session must be promoted into movementGrid, got " + deliveredAfterReady);
      require(rxCounts.getOrDefault(3, 0) == 1,
          "promoted session must receive broadcast without reconnecting, got " + rxCounts.getOrDefault(3, 0));
      require(stream.coldSyncCount() == 1,
          "promotion must not trigger a full cold sync, got " + stream.coldSyncCount());
      System.out.println("PASS: unready sessions isolated without cold-sync thrashing & promoted when ready");
    } finally {
      closeAll(all);
    }
  }

  private static void testGatewayDisconnectOffsetByNewGameSession() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(0L);
    List<Session> all = new ArrayList<>();
    Map<Integer, Integer> rxCounts = new HashMap<>();
    VillagePositionStream stream =
        new VillagePositionStream(
            sm,
            (peer, pkt) -> rxCounts.merge(peer.characterId(), 1, Integer::sum),
            clock::get,
            10.0);
    try {
      Session alice = makeSession(sm, 1, "V01", "Square", 0f, 0f, true);
      Session gateway = new Session("gw-1", new EmbeddedChannel(), Stage.GATEWAY);
      sm.add(gateway);
      all.add(alice);
      all.add(gateway);

      Packet warmup = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {1f, 0f, 0f}, 1);
      require(stream.onMovementUplink(alice, warmup) == 0, "warmup with only gateway peer delivers 0");
      require(sm.size() == 2, "expected total session count 2 before churn");

      // CASE-2A: GATEWAY disconnects and stationary GAME viewer connects (total sm.size() stays 2)
      sm.remove(gateway);
      Session viewer = makeSession(sm, 2, "V01", "Square", 20f, 0f, true);
      all.add(viewer);
      require(sm.size() == 2, "total session count must remain 2 after GATEWAY/GAME offset");

      clock.addAndGet(60L * MS);
      Packet move = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {2f, 0f, 0f}, 2);
      int delivered = stream.onMovementUplink(alice, move);
      int viewerReceived = rxCounts.getOrDefault(2, 0);
      require(
          delivered == 1 && viewerReceived == 1,
          "CASE-2A failed: delivered=" + delivered + " viewerReceived=" + viewerReceived);
      System.out.println("PASS: CASE-2A GATEWAY disconnect + new GAME connect delivered=1 viewerReceived=1");
    } finally {
      closeAll(all);
    }
  }

  private static void testTownSwitchWithoutMoveReindexesMovementGrid() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(0L);
    List<Session> all = new ArrayList<>();
    Map<Integer, Integer> rxCounts = new HashMap<>();
    VillagePositionStream stream =
        new VillagePositionStream(
            sm,
            (peer, pkt) -> rxCounts.merge(peer.characterId(), 1, Integer::sum),
            clock::get,
            10.0);
    try {
      Session v01Mover = makeSession(sm, 1, "V01", "Square", 0f, 0f, true);
      Session viewer = makeSession(sm, 2, "V01", "Square", 15f, 0f, true);
      Session v02Mover = makeSession(sm, 3, "V02", "Square", 10f, 0f, true);
      all.add(v01Mover);
      all.add(viewer);
      all.add(v02Mover);

      // Warm up movementGrid so all three sessions are indexed in their initial towns
      Packet v01Warm = VillagePositionStream.encodePositionSync(
          v01Mover.playerSerial(), new float[] {1f, 0f, 0f}, 1);
      require(stream.onMovementUplink(v01Mover, v01Warm) == 1, "initial V01 move must reach viewer");
      require(rxCounts.getOrDefault(2, 0) == 1, "viewer must receive initial V01 move");
      rxCounts.clear();

      // CASE-2C: viewer switches from V01 to V02 without moving or calling changed/forget
      viewer.currentStage("V02");

      clock.addAndGet(60L * MS);
      Packet v02Move = VillagePositionStream.encodePositionSync(
          v02Mover.playerSerial(), new float[] {11f, 0f, 0f}, 1);
      int deliveredV02 = stream.onMovementUplink(v02Mover, v02Move);
      int viewerReceived = rxCounts.getOrDefault(2, 0);
      require(
          deliveredV02 == 1 && viewerReceived == 1,
          "CASE-2C failed: delivered=" + deliveredV02 + " viewerReceived=" + viewerReceived);

      Packet v01After = VillagePositionStream.encodePositionSync(
          v01Mover.playerSerial(), new float[] {2f, 0f, 0f}, 2);
      int deliveredV01 = stream.onMovementUplink(v01Mover, v01After);
      require(deliveredV01 == 0, "old town V01 mover must no longer reach switched viewer, got " + deliveredV01);
      System.out.println("PASS: CASE-2C V01->V02 switch without move delivered=1 viewerReceived=1");
    } finally {
      closeAll(all);
    }
  }

  public static void main(String[] args) throws Exception {
    testSpatialGridRadiusAndContains();
    test200CrowdFanoutCap();
    testDistancePriorityFairness();
    testSteadyStateZeroFullScanAndMetricHit();
    testSameOpcodeThrottleAndCrossOpcodeIsolation();
    testPropertyOverrides();
    testUnreadySessionsDoNotThrashColdSyncAndPromoteWhenReady();
    testZeroIntervalActionSyncBurstThrottle();
    testCrossTownStationaryPeerAndLazyCleanup();
    testGatewayCloseAndNewGameSessionSameTotalCount();
    testGatewayDisconnectOffsetByNewGameSession();
    testTownSwitchWithoutMoveReindexesMovementGrid();
    testPositionAndActionSyncWakeThrottleWithin1msAndResumeAt50ms();
    testChangedEvictsFarSubscriptionAt500mWithoutFrameOrPushAndPreservesLegitMove();
    System.out.println("PASS: VillageFanoutTest all assertions verified");
  }

  private static void testCrossTownStationaryPeerAndLazyCleanup() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(0L);
    List<Session> all = new ArrayList<>();
    Map<Integer, Integer> rxCounts = new HashMap<>();
    VillagePositionStream stream =
        new VillagePositionStream(
            sm,
            (peer, pkt) -> rxCounts.merge(peer.characterId(), 1, Integer::sum),
            clock::get,
            10.0);
    try {
      Session alice = makeSession(sm, 1, "TownA", "Square", 0f, 0f, true);
      Session bob = makeSession(sm, 2, "TownA", "Square", 20f, 0f, true);
      Session carol = makeSession(sm, 3, "TownA", "Square", 40f, 0f, true);
      Session dave = makeSession(sm, 4, "TownA", "Square", 60f, 0f, true);
      all.add(alice);
      all.add(bob);
      all.add(carol);
      all.add(dave);

      Packet warm = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {1f, 0f, 0f}, 1);
      require(stream.onMovementUplink(alice, warm) == 3, "initial TownA move must reach bob, carol, dave");

      // Both alice and bob move to TownB without calling forget(); bob stays stationary.
      alice.currentStage("TownB");
      bob.currentStage("TownB");
      clock.addAndGet(60L * MS);
      Packet townBMove1 = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {2f, 0f, 0f}, 2);
      int sentTownB = stream.onMovementUplink(alice, townBMove1);
      require(sentTownB == 1, "stationary bob in TownB must immediately receive alice's move, got " + sentTownB);
      require(rxCounts.getOrDefault(2, 0) == 2, "bob must have received TownA + TownB moves");
      require(rxCounts.getOrDefault(3, 0) == 1, "carol in TownA must not receive TownB move");

      // Steady-state moves in TownB must not trigger additional cold syncs.
      int syncAfterTownB = stream.coldSyncCount();
      for (int step = 3; step <= 12; step++) {
        clock.addAndGet(60L * MS);
        Packet pkt = VillagePositionStream.encodePositionSync(
            alice.playerSerial(), new float[] {2f + (step % 3), 0f, 0f}, step);
        require(stream.onMovementUplink(alice, pkt) == 1, "steady TownB move must reach bob");
      }
      require(stream.coldSyncCount() == syncAfterTownB, "steady TownB moves must trigger 0 cold syncs");
      require(rxCounts.getOrDefault(2, 0) == 12, "stationary bob must receive 100% of TownB fanout");

      // Lazy cleanup: dave switches from TownA to TownB without forget(); carol moves in TownA.
      dave.currentStage("TownB");
      clock.addAndGet(60L * MS);
      Packet carolMove = VillagePositionStream.encodePositionSync(
          carol.playerSerial(), new float[] {41f, 0f, 0f}, 1);
      require(stream.onMovementUplink(carol, carolMove) == 0,
          "carol alone in TownA must deliver 0 and lazily migrate dave to TownB");

      clock.addAndGet(60L * MS);
      Packet townBMove2 = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {3f, 0f, 0f}, 13);
      int afterLazy = stream.onMovementUplink(alice, townBMove2);
      require(afterLazy == 2, "lazily migrated dave + bob in TownB must both receive alice's move, got " + afterLazy);
      require(rxCounts.getOrDefault(4, 0) == 2, "dave must receive TownB move after lazy migration");
      System.out.println("PASS: cross-town stationary fanout & lazy neighbor migration verified");
    } finally {
      closeAll(all);
    }
  }

  private static void testGatewayCloseAndNewGameSessionSameTotalCount() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(0L);
    List<Session> all = new ArrayList<>();
    Map<Integer, Integer> rxCounts = new HashMap<>();
    VillagePositionStream stream =
        new VillagePositionStream(
            sm,
            (peer, pkt) -> rxCounts.merge(peer.characterId(), 1, Integer::sum),
            clock::get,
            10.0);
    try {
      Session alice = makeSession(sm, 1, "TownA", "Square", 0f, 0f, true);
      Session bob = makeSession(sm, 2, "TownA", "Square", 20f, 0f, true);
      Session gateway = new Session("s-gw-1", new EmbeddedChannel(), Stage.GATEWAY);
      sm.add(gateway);
      all.add(alice);
      all.add(bob);
      all.add(gateway);

      Packet warm = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {1f, 0f, 0f}, 1);
      require(stream.onMovementUplink(alice, warm) == 1, "initial move must reach bob");
      int syncAfterWarm = stream.coldSyncCount();

      clock.addAndGet(60L * MS);
      Packet steady = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {2f, 0f, 0f}, 2);
      require(stream.onMovementUplink(alice, steady) == 1, "steady move with gateway present must reach bob");
      require(stream.coldSyncCount() == syncAfterWarm, "steady move with unchanged gateway must not rescan");

      // Close GATEWAY session and add a new GAME session so total sm.size() stays 3.
      sm.remove(gateway);
      Session charlie = makeSession(sm, 3, "TownA", "Square", 30f, 0f, true);
      all.add(charlie);
      require(sm.size() == 3, "total session count must remain unchanged at 3");

      clock.addAndGet(60L * MS);
      Packet afterSwap = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {3f, 0f, 0f}, 3);
      int delivered = stream.onMovementUplink(alice, afterSwap);
      require(delivered == 2,
          "new GAME session charlie must be indexed on first move after GATEWAY close, got " + delivered);
      require(rxCounts.getOrDefault(3, 0) == 1, "charlie must receive first fanout immediately");

      int syncAfterSwap = stream.coldSyncCount();
      clock.addAndGet(60L * MS);
      Packet steadyAfterSwap = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {4f, 0f, 0f}, 4);
      require(stream.onMovementUplink(alice, steadyAfterSwap) == 2, "steady move after swap must reach bob & charlie");
      require(stream.coldSyncCount() == syncAfterSwap, "steady move after swap must return to O(1) fast path");
      System.out.println("PASS: GATEWAY close + new GAME session (same total count) immediate index verified");
    } finally {
      closeAll(all);
    }
  }

  private static void testZeroIntervalActionSyncBurstThrottle() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> all = new ArrayList<>();
    int[] totalFrames = new int[1];
    VillagePositionStream stream =
        new VillagePositionStream(sm, (peer, pkt) -> totalFrames[0]++, clock::get, 10.0);
    try {
      Session sender = makeSession(sm, 1, "TownA", "Square", 0f, 0f, true);
      all.add(sender);
      for (int i = 2; i <= 21; i++) {
        all.add(makeSession(sm, i, "TownA", "Square", i * 5f, 0f, true));
      }

      for (int i = 0; i < 50; i++) {
        float x = i * 0.5f;
        Packet act = VillagePositionStream.encodeActionSync(
            sender.playerSerial(),
            new VillagePositionStream.ActionSync(
                sender.playerSerial(), 100 + i, 777, Map.of("k", "v"), x, 0f, 0f,
                (short) 1, (short) 0, (short) 0, (short) 1, 100 + i, 123, 99 + i, 50, false));
        int delivered = stream.onMovementUplink(sender, act);
        if (i == 0) {
          require(delivered == 20, "first 0x66DC must fanout to 20 peers, got " + delivered);
        } else {
          require(delivered == 0, "0ms burst 0x66DC #" + i + " must be throttled, got " + delivered);
        }
      }
      require(totalFrames[0] == 20, "expected 20 total frames for 50x 0ms burst, got " + totalFrames[0]);
      require(sender.scenePosition()[0] == 24.5f,
          "throttled valid 0x66DC must still update sender.scenePosition");

      clock.addAndGet(50L * MS);
      Packet resumed = VillagePositionStream.encodeActionSync(
          sender.playerSerial(),
          new VillagePositionStream.ActionSync(
              sender.playerSerial(), 200, 777, Map.of("k", "v"), 25f, 0f, 0f,
              (short) 1, (short) 0, (short) 0, (short) 1, 200, 123, 199, 50, false));
      int afterWindow = stream.onMovementUplink(sender, resumed);
      require(afterWindow == 20, "0x66DC after 50ms must resume fanout to 20 peers, got " + afterWindow);
      require(totalFrames[0] == 40, "expected 40 total frames after 50ms resume, got " + totalFrames[0]);
      System.out.println("PASS: 0x66DC 0ms burst throttle verified (20/1000 frames, resumed at +50ms)");
    } finally {
      closeAll(all);
    }
  }

  private static Session makeIntroducedVillageSession(
      SessionManager sm, int id, String town, String sector, float x, float z) {
    EmbeddedChannel channel = new EmbeddedChannel();
    channel.freezeTime();
    Session session = new Session("vf-v-" + id, channel, Stage.GAME);
    session.characterId(id);
    session.playerSerial(2000 + id);
    session.identityFrameSent(true);
    session.villageEntry(true);
    session.villageASent(true);
    session.currentStage(town);
    session.combatSector(sector);
    session.sceneIdentity(new RoleBusinessFrames.Scene(
        2000 + id, 1, 1, town, x, 0f, z, 0f, 0f, 1f, 1f, 1f, 1f, 2000 + id, false, true));
    sm.add(session);
    return session;
  }

  private static Object seatOf(VillagePositionStream stream, Session session) throws Exception {
    Field activeField = VillagePositionStream.class.getDeclaredField("active");
    activeField.setAccessible(true);
    return ((Map<?, ?>) activeField.get(stream)).get(session);
  }

  private static boolean seatScheduled(Object seat) throws Exception {
    Field field = seat.getClass().getDeclaredField("scheduled");
    field.setAccessible(true);
    return field.getBoolean(seat);
  }

  private static long lastWakeNanosOf(VillagePositionStream stream, Session session) throws Exception {
    Field mapField = VillagePositionStream.class.getDeclaredField("fanoutThrottles");
    mapField.setAccessible(true);
    Object throttle = ((Map<?, ?>) mapField.get(stream)).get(session);
    if (throttle == null) {
      return Long.MIN_VALUE;
    }
    Field wakeField = throttle.getClass().getDeclaredField("lastWakeNanos");
    wakeField.setAccessible(true);
    return wakeField.getLong(throttle);
  }

  private static TieredInterestGrid gridOf(VillagePositionStream stream) throws Exception {
    Field gridField = VillagePositionStream.class.getDeclaredField("grid");
    gridField.setAccessible(true);
    return (TieredInterestGrid) gridField.get(stream);
  }

  private static int seatSlot(Object seat) throws Exception {
    Field slotField = seat.getClass().getDeclaredField("slot");
    slotField.setAccessible(true);
    return slotField.getInt(seat);
  }

  private static void forceRawScenePosition(Session session, float[] pos) throws Exception {
    Field villageField = Session.class.getDeclaredField("village");
    villageField.setAccessible(true);
    Object villagePose = villageField.get(session);
    Field posField = villagePose.getClass().getDeclaredField("scenePosition");
    posField.setAccessible(true);
    posField.set(villagePose, pos);
  }

  private static Packet movementPacket(boolean actionSync, int serial, float x, int timeStamp) {
    if (actionSync) {
      return VillagePositionStream.encodeActionSync(
          serial,
          new VillagePositionStream.ActionSync(
              serial, 1, 901, Map.of("act", "move"), x, 0f, 0f,
              (short) 1, (short) 0, (short) 0, (short) 1, timeStamp, 7, 0, 10, false));
    }
    return VillagePositionStream.encodePositionSync(serial, new float[] {x, 0f, 0f}, timeStamp);
  }

  private static void verifyOpcodeWakeThrottle(boolean actionSync) throws Exception {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(0L);
    List<Session> all = new ArrayList<>();
    VillagePositionStream stream =
        new VillagePositionStream(sm, (peer, pkt) -> {}, clock::get, 10.0);
    try {
      Session alice = makeIntroducedVillageSession(sm, 1, "TownA", "Square", 0f, 0f);
      Session bob = makeIntroducedVillageSession(sm, 2, "TownA", "Square", 100f, 0f);
      all.add(alice);
      all.add(bob);
      require(
          stream.introduced(bob, alice, alice.sceneIdentity(), alice.scenePosition(), alice.sceneDirection()),
          "introduced(bob, alice) 必须成功");
      Object bobSeat = seatOf(stream, bob);
      EmbeddedChannel bobCh = (EmbeddedChannel) bob.channel();
      String tag = actionSync ? "0x66DC" : "0xA8B2";

      clock.set(20L * MS);
      require(stream.onMovementUplink(alice, movementPacket(actionSync, alice.playerSerial(), 10f, 20)) == 1,
          tag + " 首包必须放行");
      require(lastWakeNanosOf(stream, alice) == 20L * MS, tag + " 首包放行后 lastWakeNanos 必须置位");
      require(seatScheduled(bobSeat), tag + " 首包放行后应调度观察者");

      bobCh.advanceTimeBy(20, TimeUnit.MILLISECONDS);
      bobCh.runScheduledPendingTasks();
      bobCh.runPendingTasks();
      require(!seatScheduled(bobSeat), tag + " 首包派发完成后观察者 scheduled 应复位");

      clock.set(21L * MS);
      require(stream.onMovementUplink(alice, movementPacket(actionSync, alice.playerSerial(), 12f, 21)) == 0,
          tag + " 1ms 内第 2 包必须被限流");
      require(!seatScheduled(bobSeat), tag + " 被限流时不得重复调度观察者");
      require(lastWakeNanosOf(stream, alice) == 20L * MS, tag + " 被限流时 lastWakeNanos 不得变更");

      clock.set(70L * MS);
      require(stream.onMovementUplink(alice, movementPacket(actionSync, alice.playerSerial(), 14f, 70)) == 1,
          tag + " 满 50ms 后必须恢复放行");
      require(seatScheduled(bobSeat), tag + " 满 50ms 后必须恢复唤醒观察者");
      require(lastWakeNanosOf(stream, alice) == 70L * MS, tag + " 满 50ms 后 lastWakeNanos 应刷新");
    } finally {
      closeAll(all);
    }
  }

  private static void testPositionAndActionSyncWakeThrottleWithin1msAndResumeAt50ms() throws Exception {
    verifyOpcodeWakeThrottle(false);
    verifyOpcodeWakeThrottle(true);
    System.out.println("PASS: 0xA8B2/0x66DC 1ms wake throttle & 50ms resume verified");
  }

  private static void testChangedEvictsFarSubscriptionAt500mWithoutFrameOrPushAndPreservesLegitMove()
      throws Exception {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> all = new ArrayList<>();
    List<Packet> sent = new ArrayList<>();
    VillagePositionStream stream =
        new VillagePositionStream(sm, (peer, pkt) -> sent.add(pkt), clock::get, 10.0);
    try {
      Session alice = makeIntroducedVillageSession(sm, 1, "TownA", "Square", 0f, 0f);
      Session bob = makeIntroducedVillageSession(sm, 2, "TownA", "Square", 100f, 0f);
      Session carol = makeIntroducedVillageSession(sm, 3, "TownA", "Square", 50f, 0f);
      all.add(alice);
      all.add(bob);
      all.add(carol);

      require(stream.introduced(alice, bob, bob.sceneIdentity(), bob.scenePosition(), bob.sceneDirection()),
          "introduced(alice, bob) 必须成功");
      require(stream.introduced(bob, alice, alice.sceneIdentity(), alice.scenePosition(), alice.sceneDirection()),
          "introduced(bob, alice) 必须成功");

      TieredInterestGrid grid = gridOf(stream);
      int aliceSlot = seatSlot(seatOf(stream, alice));
      int bobSlot = seatSlot(seatOf(stream, bob));
      Object bobSeat = seatOf(stream, bob);
      Field frameField = bobSeat.getClass().getDeclaredField("frame");
      frameField.setAccessible(true);
      Object initialBobFrame = frameField.get(bobSeat);

      // 越界(150_000f)与 NaN 坐标不得刷新 seat.frame，也不得误退订既有订阅
      forceRawScenePosition(bob, new float[] {150_000f, 0f, 0f});
      stream.changed(bob);
      require(grid.follows(aliceSlot, bobSlot) && grid.follows(bobSlot, aliceSlot),
          "越界坐标 150_000f 不得误退订");
      require(frameField.get(bobSeat) == initialBobFrame, "越界坐标不得刷新 seat.frame");

      forceRawScenePosition(bob, new float[] {Float.NaN, 0f, 0f});
      stream.changed(bob);
      require(grid.follows(aliceSlot, bobSlot) && grid.follows(bobSlot, aliceSlot),
          "NaN 坐标不得误退订");
      require(frameField.get(bobSeat) == initialBobFrame, "NaN 坐标不得刷新 seat.frame");

      // Bob 直接置位至 500m (5000f) 并调用 changed：双向退订、不刷新 seat.frame、零 3872 推送
      bob.scenePosition(new float[] {5000f, 0f, 0f});
      stream.changed(bob);
      require(!grid.follows(aliceSlot, bobSlot), "500m changed 后 alice->bob 必须退订");
      require(!grid.follows(bobSlot, aliceSlot), "500m changed 后 bob->alice 必须退订");
      require(!grid.watching(aliceSlot), "500m changed 后 alice 不应残留 watching");
      require(!grid.watching(bobSlot), "500m changed 后 bob 不应残留 watching");
      require(frameField.get(bobSeat) == initialBobFrame, "500m 未验证位移不得刷新 seat.frame");

      clock.addAndGet(50L * MS);
      EmbeddedChannel aliceCh = (EmbeddedChannel) alice.channel();
      aliceCh.advanceTimeBy(50, TimeUnit.MILLISECONDS);
      aliceCh.runScheduledPendingTasks();
      aliceCh.runPendingTasks();
      require(sent.isEmpty(), "500m 远距退订及非法坐标期间不得推送 3872 帧");

      // 正常 1.5m (15f) 合法移动零误杀，仍正常刷新 seat.frame 并推送 3872
      require(stream.introduced(alice, carol, carol.sceneIdentity(), carol.scenePosition(), carol.sceneDirection()),
          "introduced(alice, carol) 必须成功");
      carol.scenePosition(new float[] {65f, 0f, 0f});
      stream.changed(carol);
      clock.addAndGet(50L * MS);
      aliceCh.advanceTimeBy(50, TimeUnit.MILLISECONDS);
      aliceCh.runScheduledPendingTasks();
      aliceCh.runPendingTasks();
      require(sent.size() == 1 && sent.get(0).opcode() == 3872,
          "正常 1.5m 合法位移零误杀，应向观察者推送 3872");
      System.out.println("PASS: 500m changed eviction, OOB/NaN guard & 1.5m legit 3872 push verified");
    } finally {
      closeAll(all);
    }
  }
}
