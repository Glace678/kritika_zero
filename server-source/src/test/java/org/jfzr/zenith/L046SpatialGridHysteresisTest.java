// 【模块职责】验证 SpatialAoiGrid 边界滞回带、查询半径上界钳制与 VillagePositionStream 512 槽溢出可观测治理。
// 【上游入口与下游输出】直接驱动内存网格与 EmbeddedChannel 村庄会话流，断言零抖动跨格、亚毫秒大半径查询与溢出计数回收。
// 【线程模型与不变量】纯内存单线程顺序验证，使用可控时钟推进事件循环，测试结束释放所有内嵌通道并恢复系统属性。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留 30m 网格 1000 次边界抖动、500 半径 <1ms 钳制、512 槽溢出计数与失活回收断言。
package org.jfzr.zenith;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.net.aoi.SpatialAoiGrid;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.StageLifecycleNativeCodec;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L046SpatialGridHysteresisTest {
  private static final int CAPACITY = 512;
  private static final double CELL_WIDTH = 30.0;

  private static void require(boolean condition, String message) {
    if (!condition) {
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
    Session session = new Session("l046-" + serial, channel, Stage.GAME);
    session.characterId(2000 + serial);
    session.playerSerial(serial);
    session.sceneIdentity(scene(serial, x, y, z));
    session.villageEntry(true);
    session.currentStage("TownL046");
    session.combatSector("Square");
    session.identityFrameSent(true);
    session.villageASent(true);
    registry.add(session);
    return session;
  }

  private static void closeChannels(List<Session> sessions) {
    for (Session session : sessions) {
      ((EmbeddedChannel) session.channel()).finishAndReleaseAll();
    }
  }

  private static boolean introducePair(
      VillagePositionStream stream, Session viewer, Session peer) {
    return stream.introduced(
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
      require(packet.opcode() == 3872, "期望 3872 位置广播包，实际 opcode=" + packet.opcode());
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

  private static void verifyHysteresisDeadbandAndInvalidCoordClamp() {
    SpatialAoiGrid<String> grid = new SpatialAoiGrid<>(CELL_WIDTH);
    require(
        Math.abs(grid.hysteresisMargin() - 2.0) < 1e-9,
        "30m 网格默认滞回边距应为 2.0m，实际=" + grid.hysteresisMargin());

    grid.put("playerA", "Town", "Square", 29.99, 10.0);
    require(grid.cellChanges() == 0, "首次入格不应计为跨格迁移");

    for (int i = 0; i < 1000; i++) {
      double jitterX = (i % 2 == 0) ? 30.01 : 29.99;
      grid.put("playerA", "Town", "Square", jitterX, 10.0);
    }
    require(
        grid.cellChanges() == 0,
        "x=30.0m 附近 1000 次 ±0.01m 抖动应保持 cellChanges==0，实际=" + grid.cellChanges());

    grid.put("playerA", "Town", "Square", 32.1, 10.0);
    require(
        grid.cellChanges() == 1,
        "跨越 32.1m 滞回边界后应触发 1 次跨格迁移，实际=" + grid.cellChanges());

    grid.put("playerA", "Town", "Square", Double.NaN, 10.0);
    require(!grid.contains("playerA"), "NaN 坐标必须移除实体");

    grid.put("playerA", "Town", "Square", 10.0, 10.0);
    require(grid.contains("playerA"), "合法坐标应重新入格");

    grid.put("playerA", "Town", "Square", Double.POSITIVE_INFINITY, 10.0);
    require(!grid.contains("playerA"), "Infinity 坐标必须移除实体");

    grid.put("playerA", "Town", "Square", 2e7, 10.0);
    require(!grid.contains("playerA"), "超过 1e7 极端坐标必须移除实体");
  }

  private static void verifyNearbyRadiusClampedAndFast() {
    SpatialAoiGrid<String> grid = new SpatialAoiGrid<>(CELL_WIDTH);
    grid.put("playerA", "Town", "Square", 5.0, 5.0);
    grid.put("sameCell", "Town", "Square", 10.0, 10.0);
    grid.put("edgeInRange", "Town", "Square", SpatialAoiGrid.MAX_CELL_RADIUS * CELL_WIDTH + 1.0, 5.0);
    grid.put(
        "outOfRange",
        "Town",
        "Square",
        (SpatialAoiGrid.MAX_CELL_RADIUS + 1) * CELL_WIDTH + 1.0,
        5.0);

    List<String> zeroRadius = grid.nearby("playerA", 0);
    require(
        zeroRadius.size() == 1 && zeroRadius.contains("sameCell"),
        "cellRadius=0 应仅返回同格实体，实际=" + zeroRadius);

    List<String> negativeRadius = grid.nearby("playerA", -5);
    require(
        negativeRadius.size() == 1 && negativeRadius.contains("sameCell"),
        "负半径应钳制为 0 并仅返回同格实体，实际=" + negativeRadius);

    // 预热 JIT 后校验异常大半径 500 的延迟与钳制结果
    for (int i = 0; i < 10; i++) {
      grid.nearby("playerA", 500);
    }
    long startNs = System.nanoTime();
    List<String> clamped = grid.nearby("playerA", 500);
    long elapsedNs = System.nanoTime() - startNs;

    require(clamped.contains("sameCell"), "半径 500 钳制结果应包含同格实体");
    require(clamped.contains("edgeInRange"), "半径 500 钳制结果应包含第 16 格实体");
    require(!clamped.contains("outOfRange"), "半径 500 钳制后不应扫描超过 MAX_CELL_RADIUS(16) 的第 17 格实体");
    require(
        elapsedNs < TimeUnit.MILLISECONDS.toNanos(1),
        "nearby(\"playerA\", 500) 应在 <1ms 内返回，实际耗时=" + (elapsedNs / 1_000_000.0) + "ms");
  }

  private static VillagePositionStream newStream(SessionManager registry, AtomicLong clock) {
    return new VillagePositionStream(
        registry,
        (target, packet) -> ((EmbeddedChannel) target.channel()).writeOutbound(packet),
        clock::get,
        10.0);
  }

  private static void verifySeatOverflowGovernanceAndReclaim() {
    SessionManager registry = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> all = new ArrayList<>();
    VillagePositionStream stream = newStream(registry, clock);
    try {
      require(stream.seatCapacity() == CAPACITY, "默认槽位容量应为 512");
      for (int i = 1; i <= CAPACITY; i++) {
        all.add(villageSession(registry, i, 10f, 2f, 0f));
      }
      Session viewer0 = all.get(0);
      for (int i = 1; i < CAPACITY; i++) {
        require(introducePair(stream, viewer0, all.get(i)), "前 512 名活跃玩家应全部入座成功: " + i);
      }
      require(stream.activeSeatCount() == CAPACITY, "活跃槽位应已满载 512");
      require(stream.seatOverflowDrops() == 0, "未溢出前 seatOverflowDrops 应为 0");

      Session player513 = villageSession(registry, 513, 15f, 2f, 0f);
      all.add(player513);
      require(!introducePair(stream, viewer0, player513), "512 活跃槽满载后第 513 名玩家应明确返回 false");
      require(stream.seatOverflowDrops() == 1, "首次溢出后 seatOverflowDrops 应为 1");
      require(!introducePair(stream, viewer0, player513), "满载状态下重复入座应返回 false");
      require(stream.seatOverflowDrops() == 2, "重复溢出后 seatOverflowDrops 应为 2");

      Session stale = all.get(CAPACITY - 1);
      stale.villageEntry(false);
      stale.identityFrameSent(false);
      require(introducePair(stream, viewer0, player513), "回收失效槽位后第 513 名玩家应可正常入座");
      require(stream.seatOverflowDrops() == 2, "成功回收并入座不应增加 seatOverflowDrops");

      player513.scenePosition(new float[] {64f, 5f, 12f});
      stream.changed(player513);
      Map<Integer, float[]> received = drainLatest3872(viewer0, clock, 50);
      float[] pos = received.get(player513.playerSerial());
      require(pos != null && pos[0] == 64f && pos[1] == 5f && pos[2] == 12f, "第 513 名玩家回收槽位入座后坐标推送不匹配");
    } finally {
      closeChannels(all);
    }
  }

  private static void verifyMaxVillageSeatsPropertyClamp() {
    String prop = "jfzr.aoi.maxVillageSeats";
    String previous = System.getProperty(prop);
    SessionManager registry = new SessionManager();
    AtomicLong clock = new AtomicLong();
    try {
      System.setProperty(prop, "9999");
      require(newStream(registry, clock).seatCapacity() == CAPACITY, "超大配置应安全钳制在 512");
      System.setProperty(prop, "1");
      require(newStream(registry, clock).seatCapacity() == 2, "过小配置应安全钳制在 2");
    } finally {
      if (previous == null) {
        System.clearProperty(prop);
      } else {
        System.setProperty(prop, previous);
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static SpatialAoiGrid<Session> movementGridOf(VillagePositionStream stream)
      throws Exception {
    Field f = VillagePositionStream.class.getDeclaredField("movementGrid");
    f.setAccessible(true);
    return (SpatialAoiGrid<Session>) f.get(stream);
  }

  private static void verifyHysteresisBoundaryMutualFanoutAt86_6m() throws Exception {
    SessionManager registry = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> all = new ArrayList<>();
    Map<Session, List<Packet>> received = new HashMap<>();
    VillagePositionStream stream =
        new VillagePositionStream(
            registry,
            (target, packet) -> received.computeIfAbsent(target, ignored -> new ArrayList<>()).add(packet),
            clock::get,
            10.0);
    try {
      // playerA starts in cell 0 (29.0m), playerB starts in cell 4 (121.0m), playerFar in cell 4 (123.0m)
      Session playerA = villageSession(registry, 701, 290f, 0f, 0f);
      Session playerB = villageSession(registry, 702, 1210f, 0f, 0f);
      Session playerFar = villageSession(registry, 703, 1230f, 0f, 0f);
      all.add(playerA);
      all.add(playerB);
      all.add(playerFar);

      stream.changed(playerA);
      stream.changed(playerB);
      stream.changed(playerFar);

      SpatialAoiGrid<Session> mGrid = movementGridOf(stream);
      require(mGrid.cellChanges() == 0, "初始入格不应触发跨格迁移");

      // Move A to 31.7m (cell 0 hysteresis band < 32.0m) and B to 118.3m (cell 4 hysteresis band >= 118.0m)
      // Actual distance = 118.3m - 31.7m = 86.6m <= 90.0m, while cell distance = |4 - 0| = 4
      clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
      stream.onMovementUplink(
          playerA,
          VillagePositionStream.encodePositionSync(
              playerA.playerSerial(), new float[] {317f, 0f, 0f}, 10));
      stream.onMovementUplink(
          playerB,
          VillagePositionStream.encodePositionSync(
              playerB.playerSerial(), new float[] {1183f, 0f, 0f}, 10));
      require(mGrid.cellChanges() == 0, "进入双侧滞回带后应保持 0 次跨格抖动，实际=" + mGrid.cellChanges());

      received.clear();
      clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(100));
      int fanoutFromA =
          stream.onMovementUplink(
              playerA,
              VillagePositionStream.encodePositionSync(
                  playerA.playerSerial(), new float[] {317f, 0f, 0.5f}, 20));
      boolean foundBFromA = !received.getOrDefault(playerB, List.of()).isEmpty();
      boolean farExcluded = received.getOrDefault(playerFar, List.of()).isEmpty();
      require(fanoutFromA == 1 && foundBFromA, "86.6m 双侧滞回带玩家 B 必须命中 A 的邻域扇出");
      require(farExcluded, "91.3m 超距玩家不得因跨度增至 4 而被误扇出");

      received.clear();
      clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(100));
      int fanoutFromB =
          stream.onMovementUplink(
              playerB,
              VillagePositionStream.encodePositionSync(
                  playerB.playerSerial(), new float[] {1183f, 0f, 0.5f}, 20));
      boolean foundAFromB = !received.getOrDefault(playerA, List.of()).isEmpty();
      require(fanoutFromB >= 1 && foundAFromB, "86.6m 双侧滞回带玩家 A 必须命中 B 的邻域扇出");
      require(mGrid.cellChanges() == 0, "双向扇出验证全程应保持 0% 边界抖动率");
    } finally {
      closeChannels(all);
    }
  }

  public static void main(String[] args) throws Exception {
    verifyHysteresisDeadbandAndInvalidCoordClamp();
    verifyNearbyRadiusClampedAndFast();
    verifySeatOverflowGovernanceAndReclaim();
    verifyMaxVillageSeatsPropertyClamp();
    verifyHysteresisBoundaryMutualFanoutAt86_6m();
    System.out.println("PASS: L046SpatialGridHysteresisTest");
  }
}
