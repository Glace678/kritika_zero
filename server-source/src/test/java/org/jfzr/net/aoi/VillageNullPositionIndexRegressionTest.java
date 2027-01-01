// 【模块职责】回归验证 VillagePositionStream.indexMovementPeer 对空坐标与非法浮点坐标的守卫行为。
// 【上游入口与下游输出】构造同服多会话并驱动 changed 与 onMovementUplink，校验 movementGrid 成员与合法邻居送达数。
// 【线程模型与不变量】单线程确定性推进合成时钟，保证空坐标/非法坐标会话零 NPE、不入网且恢复有效坐标后自动重入索引。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 indexMovementPeer、pendingGameSessions 或 validPoint 守卫后须运行本类与 VillageFanoutTest。
package org.jfzr.net.aoi;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class VillageNullPositionIndexRegressionTest {
  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static RoleBusinessFrames.Scene sceneAt(int serial, String stage, float x, float y, float z) {
    return new RoleBusinessFrames.Scene(
        serial, 1, 1, stage, x, y, z, 0f, 0f, 1f, 1f, 1f, 1f, serial, false, true);
  }

  private static Session makeVillageSession(
      SessionManager sm, int charId, String stage, String sector, float x, float y, float z) {
    EmbeddedChannel channel = new EmbeddedChannel();
    channel.freezeTime();
    Session session = new Session("null-pos-" + charId, channel, Stage.GAME);
    session.characterId(charId);
    session.playerSerial(3000 + charId);
    session.villageEntry(true);
    session.currentStage(stage);
    session.combatSector(sector);
    session.identityFrameSent(true);
    session.villageASent(true);
    session.sceneIdentity(sceneAt(3000 + charId, stage, x, y, z));
    sm.add(session);
    return session;
  }

  private static void closeSessions(Session... sessions) {
    for (Session session : sessions) {
      ((EmbeddedChannel) session.channel()).finishAndReleaseAll();
    }
  }

  @SuppressWarnings("unchecked")
  private static SpatialAoiGrid<Session> movementGridOf(VillagePositionStream stream) throws Exception {
    Field gridField = VillagePositionStream.class.getDeclaredField("movementGrid");
    gridField.setAccessible(true);
    return (SpatialAoiGrid<Session>) gridField.get(stream);
  }

  private static void injectRawScenePosition(Session session, float[] rawPos) throws Exception {
    Field villageField = Session.class.getDeclaredField("village");
    villageField.setAccessible(true);
    Object villagePose = villageField.get(session);
    Field posField = villagePose.getClass().getDeclaredField("scenePosition");
    posField.setAccessible(true);
    posField.set(villagePose, rawPos);
  }

  private static void testNullPositionPeerDoesNotBreakBroadcastAndReindexesOnRecovery() throws Exception {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    VillagePositionStream stream = new VillagePositionStream(
        sm, (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
        clock::get, 10.0);

    Session alice = makeVillageSession(sm, 1, "TownA", "Square", 0f, 0f, 0f);
    Session bob = makeVillageSession(sm, 2, "TownA", "Square", 10f, 0f, 0f);
    Session charlie = makeVillageSession(sm, 3, "TownA", "Square", 15f, 0f, 0f);
    try {
      SpatialAoiGrid<Session> movementGrid = movementGridOf(stream);
      charlie.scenePosition(null);
      stream.changed(charlie);
      check(!movementGrid.contains(charlie), "空坐标会话调用 changed 后必须保持在 movementGrid 外");

      Packet step1 = VillagePositionStream.encodePositionSync(alice.playerSerial(), new float[] {5f, 0f, 0f}, 10);
      int delivered1 = stream.onMovementUplink(alice, step1);
      check(delivered1 == 1, "存在空坐标同伴时正常玩家冷同步必须零 NPE 且向有效邻居投递 1 帧");
      check(rx.getOrDefault(2, List.of()).size() == 1 && !rx.containsKey(3), "仅正常邻居 Bob 应收到首帧广播");

      charlie.scenePosition(new float[] {15f, 0f, 0f});
      clock.addAndGet(60_000_000L);
      Packet step2 = VillagePositionStream.encodePositionSync(alice.playerSerial(), new float[] {10f, 0f, 0f}, 20);
      int delivered2 = stream.onMovementUplink(alice, step2);
      check(delivered2 == 2, "空坐标会话恢复有效坐标后应经 promoteReadyPendingSessions 自动入网并投递 2 帧");
      check(movementGrid.contains(charlie), "恢复有效坐标后 Charlie 应已重新进入 movementGrid");
      check(rx.getOrDefault(2, List.of()).size() == 2 && rx.getOrDefault(3, List.of()).size() == 1,
          "Bob 与恢复后的 Charlie 均应收到后续移动广播");

      charlie.scenePosition(null);
      stream.changed(charlie);
      check(!movementGrid.contains(charlie), "已入网会话切镇置空坐标后应立即移出 movementGrid");
      clock.addAndGet(60_000_000L);
      Packet step3 = VillagePositionStream.encodePositionSync(alice.playerSerial(), new float[] {12f, 0f, 0f}, 30);
      check(stream.onMovementUplink(alice, step3) == 1, "移出后正常玩家广播不得向空坐标旧槽位残留投递");
    } finally {
      closeSessions(alice, bob, charlie);
    }
  }

  private static void testNonFiniteAndOutOfBoundsPositionExcludedFromMovementGrid() throws Exception {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    VillagePositionStream stream = new VillagePositionStream(sm, (peer, pkt) -> {}, clock::get, 10.0);

    Session alice = makeVillageSession(sm, 1, "TownA", "Square", 0f, 0f, 0f);
    Session bob = makeVillageSession(sm, 2, "TownA", "Square", 10f, 0f, 0f);
    Session faulty = makeVillageSession(sm, 3, "TownA", "Square", 12f, 0f, 0f);
    try {
      SpatialAoiGrid<Session> movementGrid = movementGridOf(stream);
      float[][] invalidPoints = {
          {Float.NaN, 0f, 0f},
          {Float.POSITIVE_INFINITY, 0f, 0f},
          {Float.NEGATIVE_INFINITY, 0f, 0f},
          {1e9f, 0f, 0f},
      };
      for (int i = 0; i < invalidPoints.length; i++) {
        injectRawScenePosition(faulty, invalidPoints[i]);
        clock.addAndGet(60_000_000L);
        Packet pkt = VillagePositionStream.encodePositionSync(
            alice.playerSerial(), new float[] {2f + i, 0f, 0f}, 100 + i * 10);
        int delivered = stream.onMovementUplink(alice, pkt);
        check(delivered == 1, "非法坐标同伴不得中断正常玩家广播: idx=" + i);
        check(!movementGrid.contains(faulty), "非法坐标同伴不得进入 movementGrid: idx=" + i);
      }
    } finally {
      closeSessions(alice, bob, faulty);
    }
  }

  public static void main(String[] args) throws Exception {
    testNullPositionPeerDoesNotBreakBroadcastAndReindexesOnRecovery();
    testNonFiniteAndOutOfBoundsPositionExcludedFromMovementGrid();
    System.out.println("PASS: VillageNullPositionIndexRegressionTest");
  }
}
