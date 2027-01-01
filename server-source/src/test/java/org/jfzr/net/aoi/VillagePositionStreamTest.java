// 【模块职责】验证 VillagePositionStream 首包锚点初始化、前置污染回滚及 refresh 坐标边界校验。
// 【上游入口与下游输出】模拟 GameHandler 先调用 VillageReturnSync.notePosition 再进入 onMovementUplink 的主链路，校验广播数、回滚坐标与 0x0F20 帧缓存。
// 【线程模型与不变量】单线程确定性推进时钟与内嵌通道，确保首包瞬移零广播并回滚至权威出生点，越界或 NaN 坐标不得进入 seat.frame。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整首包锚点回退、回滚策略或 maxWorldCoord 阈值时同步运行本测试与 MovementValidationIsolationTest。
package org.jfzr.net.aoi;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.game.VillageReturnSync;
import org.jfzr.net.aoi.VillagePositionStream.ActionSync;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class VillagePositionStreamTest {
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
    Session session = new Session("vps-" + charId, channel, Stage.GAME);
    session.characterId(charId);
    session.playerSerial(2000 + charId);
    session.villageEntry(true);
    session.currentStage(stage);
    session.combatSector(sector);
    session.identityFrameSent(true);
    session.villageASent(true);
    session.sceneIdentity(sceneAt(2000 + charId, stage, x, y, z));
    sm.add(session);
    return session;
  }

  private static void closeSessions(Session... sessions) {
    for (Session session : sessions) {
      ((EmbeddedChannel) session.channel()).finishAndReleaseAll();
    }
  }

  private static ActionSync sampleAction(int serial, float x, float y, float z, int clientTime) {
    return new ActionSync(
        serial, 1, 901, Map.of("act", "move"), x, y, z,
        (short) 1, (short) 0, (short) 0, (short) 1, clientTime, 7, 0, 10, false);
  }

  private static void testFirstPacketTeleportAfterPreHookPollutionRejectedAndRolledBack() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    VillagePositionStream stream = new VillagePositionStream(
        sm, (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
        clock::get, 10.0);

    Session alice = makeVillageSession(sm, 1, "TownA", "Square", 0f, 0f, 0f);
    Session bob = makeVillageSession(sm, 2, "TownA", "Square", 10f, 0f, 0f);
    try {
      float[] spawn = new float[] {0f, 0f, 0f};
      float[] teleport = new float[] {50_000f, 0f, 0f};

      // CASE-1: 未建立 MotionState 时，前置 VillageReturnSync.notePosition 覆写 scenePosition
      Packet posTeleport = VillagePositionStream.encodePositionSync(alice.playerSerial(), teleport, 100);
      VillageReturnSync.notePosition(alice, posTeleport);
      stream.changed(alice);
      int delivered = stream.onMovementUplink(alice, posTeleport);
      float[] afterPos = alice.scenePosition();
      boolean bypassed = delivered > 0 || !Arrays.equals(afterPos, spawn);

      System.out.printf(
          "Sec04R2BoundaryProbe CASE-1: delivered=%d afterPos=(%.1f,%.1f,%.1f) bypassed=%s%n",
          delivered, afterPos[0], afterPos[1], afterPos[2], bypassed);
      check(delivered == 0, "首包 5000 米瞬移必须零广播");
      check(Arrays.equals(afterPos, spawn), "首包被拒后 scenePosition 必须回滚至权威出生点");
      check(!bypassed, "CASE-1 bypassed 必须为 false");
      check(rx.isEmpty(), "观察者不得收到任何瞬移广播");

      // 同样验证 0x1379 与 0x66DC 首包瞬移被拒并回滚
      Packet dirTeleport = VillagePositionStream.encodeDirectionSync(
          alice.playerSerial(), teleport, (short) 1, (short) 0, (short) 1, (short) 0);
      VillageReturnSync.notePosition(alice, dirTeleport);
      stream.changed(alice);
      check(stream.onMovementUplink(alice, dirTeleport) == 0, "0x1379 首包瞬移必须被拒");
      check(Arrays.equals(alice.scenePosition(), spawn), "0x1379 首包被拒后必须回滚至出生点");

      Packet actTeleport = VillagePositionStream.encodeActionSync(
          alice.playerSerial(), sampleAction(alice.playerSerial(), teleport[0], teleport[1], teleport[2], 120));
      VillageReturnSync.notePosition(alice, actTeleport);
      stream.changed(alice);
      check(stream.onMovementUplink(alice, actTeleport) == 0, "0x66DC 首包瞬移必须被拒");
      check(Arrays.equals(alice.scenePosition(), spawn), "0x66DC 首包被拒后必须回滚至出生点");
      check(rx.isEmpty(), "三类首包瞬移均不得产生任何观察者投递");
    } finally {
      closeSessions(alice, bob);
    }
  }

  private static void testTownSwitchFirstPacketTeleportRejectedAndRolledBack() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    VillagePositionStream stream = new VillagePositionStream(
        sm, (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
        clock::get, 10.0);

    Session alice = makeVillageSession(sm, 1, "TownA", "Square", 0f, 0f, 0f);
    Session bob = makeVillageSession(sm, 2, "TownA", "Square", 10f, 0f, 0f);
    try {
      // 先在 TownA 完成一次合法移动以建立 MotionState
      Packet legitTownA = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {20f, 0f, 10f}, 10);
      VillageReturnSync.notePosition(alice, legitTownA);
      check(stream.onMovementUplink(alice, legitTownA) == 1, "TownA 合法首包应正常广播");
      rx.clear();

      // 切换至 TownB，新出生点为 (10, 0, 20)
      float[] townBSpawn = new float[] {10f, 0f, 20f};
      alice.currentStage("TownB");
      alice.sceneIdentity(sceneAt(alice.playerSerial(), "TownB", 10f, 0f, 20f));
      bob.currentStage("TownB");
      bob.sceneIdentity(sceneAt(bob.playerSerial(), "TownB", 15f, 0f, 20f));
      stream.changed(bob);

      Packet spoofTownB = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {50_000f, 0f, 20f}, 20);
      VillageReturnSync.notePosition(alice, spoofTownB);
      stream.changed(alice);
      check(stream.onMovementUplink(alice, spoofTownB) == 0, "切城后首包瞬移必须被拒");
      check(Arrays.equals(alice.scenePosition(), townBSpawn), "切城后首包被拒必须回滚至新城镇出生点");
      check(rx.isEmpty(), "切城后首包瞬移不得广播");
    } finally {
      closeSessions(alice, bob);
    }
  }

  private static void testLegitimateFirstPacketBroadcastsNormally() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    VillagePositionStream stream = new VillagePositionStream(
        sm, (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
        clock::get, 10.0);

    Session alice = makeVillageSession(sm, 1, "TownA", "Square", 0f, 0f, 0f);
    Session bob = makeVillageSession(sm, 2, "TownA", "Square", 20f, 0f, 0f);
    try {
      float[] firstStep = new float[] {50f, 0f, 20f};
      Packet legitFirst = VillagePositionStream.encodePositionSync(alice.playerSerial(), firstStep, 100);
      VillageReturnSync.notePosition(alice, legitFirst);
      stream.changed(alice);
      int delivered = stream.onMovementUplink(alice, legitFirst);

      check(delivered == 1, "出生点预算内的合法首包移动必须放行并向邻居广播");
      check(Arrays.equals(alice.scenePosition(), firstStep), "合法首包后 scenePosition 应保持新坐标");
      check(rx.containsKey(2) && rx.get(2).size() == 1, "邻居应收到 1 条合法首包广播");

      // 合法首包之后继续步行移动
      clock.addAndGet(100_000_000L);
      float[] secondStep = new float[] {70f, 0f, 20f};
      Packet legitSecond = VillagePositionStream.encodePositionSync(alice.playerSerial(), secondStep, 200);
      VillageReturnSync.notePosition(alice, legitSecond);
      stream.changed(alice);
      check(stream.onMovementUplink(alice, legitSecond) == 1, "合法续步移动必须持续放行");
      check(rx.get(2).size() == 2, "邻居应收到 2 条合法移动广播");
    } finally {
      closeSessions(alice, bob);
    }
  }

  private static void testRefreshRejectsOutOfBoundsAndNanWithoutUpdatingFrame() throws Exception {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(0L);
    List<Packet> sentToViewer = new ArrayList<>();
    VillagePositionStream stream = new VillagePositionStream(
        sm, (peer, pkt) -> sentToViewer.add(pkt), clock::get, 10.0);

    Session viewer = makeVillageSession(sm, 1, "TownA", "Square", 0f, 0f, 0f);
    Session actor = makeVillageSession(sm, 2, "TownA", "Square", 10f, 0f, 0f);
    try {
      stream.introduced(viewer, actor, actor.sceneIdentity(), actor.scenePosition(), actor.sceneDirection());

      Field activeField = VillagePositionStream.class.getDeclaredField("active");
      activeField.setAccessible(true);
      Map<?, ?> activeMap = (Map<?, ?>) activeField.get(stream);
      Object actorSeat = activeMap.get(actor);
      check(actorSeat != null, "introduced 应为 actor 注册 Seat");

      Field frameField = actorSeat.getClass().getDeclaredField("frame");
      frameField.setAccessible(true);
      Object initialFrame = frameField.get(actorSeat);
      check(initialFrame != null, "注册后 seat.frame 应已初始化");

      Method refreshMethod = VillagePositionStream.class.getDeclaredMethod("refresh", actorSeat.getClass());
      refreshMethod.setAccessible(true);

      // 场景 A: y = 1e9f 超出 maxWorldCoord
      actor.scenePosition(new float[] {10f, 1e9f, 0f});
      boolean refreshedOverY = (boolean) refreshMethod.invoke(stream, actorSeat);
      check(!refreshedOverY, "refresh() 对 y=1e9f 必须返回 false");
      check(frameField.get(actorSeat) == initialFrame, "y=1e9f 时不得更新 seat.frame");
      stream.changed(actor);
      check(frameField.get(actorSeat) == initialFrame, "changed() 在 y=1e9f 时不得更新 seat.frame");

      // 场景 B: NaN 坐标（通过反射注入 SessionVillagePose 模拟底层异常状态）
      Field villageField = Session.class.getDeclaredField("village");
      villageField.setAccessible(true);
      Object villagePose = villageField.get(actor);
      Field posField = villagePose.getClass().getDeclaredField("scenePosition");
      posField.setAccessible(true);
      posField.set(villagePose, new float[] {Float.NaN, 0f, 0f});

      boolean refreshedNan = (boolean) refreshMethod.invoke(stream, actorSeat);
      check(!refreshedNan, "refresh() 对 NaN 坐标必须返回 false");
      check(frameField.get(actorSeat) == initialFrame, "NaN 坐标时不得更新 seat.frame");

      // 推进时钟确认观察者未收到任何越界/NaN 0x0F20 帧
      clock.addAndGet(50_000_000L);
      EmbeddedChannel viewerCh = (EmbeddedChannel) viewer.channel();
      viewerCh.advanceTimeBy(50, TimeUnit.MILLISECONDS);
      viewerCh.runScheduledPendingTasks();
      viewerCh.runPendingTasks();
      check(sentToViewer.isEmpty(), "越界与 NaN 坐标不得向观察者推送 0x0F20 帧");
    } finally {
      closeSessions(viewer, actor);
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<Session, ?> readSessionMap(VillagePositionStream stream, String fieldName)
      throws Exception {
    Field field = VillagePositionStream.class.getDeclaredField(fieldName);
    field.setAccessible(true);
    return (Map<Session, ?>) field.get(stream);
  }

  @SuppressWarnings("unchecked")
  private static SpatialAoiGrid<Session> readMovementGrid(VillagePositionStream stream)
      throws Exception {
    Field field = VillagePositionStream.class.getDeclaredField("movementGrid");
    field.setAccessible(true);
    return (SpatialAoiGrid<Session>) field.get(stream);
  }

  private static void sendLegitPosition(VillagePositionStream stream, Session session, float x, int ts) {
    Packet pkt = VillagePositionStream.encodePositionSync(
        session.playerSerial(), new float[] {x, 0f, 0f}, ts);
    VillageReturnSync.notePosition(session, pkt);
    stream.onMovementUplink(session, pkt);
  }

  @SuppressWarnings("unchecked")
  private static void testDetachedSessionsPurgedOnColdSyncPreservingLiveSessions() throws Exception {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    VillagePositionStream stream = new VillagePositionStream(
        sm, (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
        clock::get, 10.0);

    List<Session> all = new ArrayList<>();
    List<Session> stale = new ArrayList<>();
    for (int i = 1; i <= 10; i++) {
      Session s = makeVillageSession(sm, i, "TownA", "Square", i * 2f, 0f, 0f);
      stale.add(s);
      all.add(s);
    }
    Session motionOnlyStale = makeVillageSession(sm, 11, "TownA", "Square", 25f, 0f, 0f);
    Session observerA = makeVillageSession(sm, 101, "TownA", "Square", 0f, 0f, 0f);
    Session observerB = makeVillageSession(sm, 102, "TownA", "Square", 5f, 0f, 0f);
    Session transitioningLive = makeVillageSession(sm, 103, "TownA", "Square", 8f, 0f, 0f);
    all.addAll(List.of(motionOnlyStale, observerA, observerB, transitioningLive));

    try {
      for (int i = 0; i < stale.size(); i++) {
        sendLegitPosition(stream, stale.get(i), i * 2f + 1f, 10 + i);
      }
      sendLegitPosition(stream, transitioningLive, 9f, 30);
      transitioningLive.identityFrameSent(false);
      motionOnlyStale.identityFrameSent(false);
      stream.syncAuthoritativePosition(motionOnlyStale, new float[] {25f, 0f, 0f});
      Map<Session, long[]> timestamps =
          (Map<Session, long[]>) readSessionMap(stream, "fanoutTimestamps");
      timestamps.put(stale.get(0), new long[] {clock.get()});

      for (Session s : stale) {
        sm.remove(s);
      }
      sm.remove(motionOnlyStale);
      rx.clear();
      clock.addAndGet(100_000_000L);

      Packet liveMove = VillagePositionStream.encodePositionSync(
          observerA.playerSerial(), new float[] {1f, 0f, 0f}, 100);
      VillageReturnSync.notePosition(observerA, liveMove);
      int delivered = stream.onMovementUplink(observerA, liveMove);

      SpatialAoiGrid<Session> grid = readMovementGrid(stream);
      Map<Session, ?> motionStates = readSessionMap(stream, "motionStates");
      Map<Session, ?> throttles = readSessionMap(stream, "fanoutThrottles");

      check(delivered == 1, "在线观察者移动应正常向另一在线观察者广播");
      check(rx.containsKey(102) && rx.get(102).size() == 1, "observerB 应收到 1 条广播");
      for (Session s : stale) {
        check(!grid.contains(s), "失活会话不应残留在 movementGrid");
        check(!motionStates.containsKey(s), "失活会话不应残留在 motionStates");
        check(!throttles.containsKey(s), "失活会话不应残留在 fanoutThrottles");
        check(!timestamps.containsKey(s), "失活会话不应残留在 fanoutTimestamps");
      }
      check(!motionStates.containsKey(motionOnlyStale), "仅存在于 motionStates 的失活会话也应被清理");
      check(motionStates.containsKey(observerA), "在线观察者 motionStates 不得被误清");
      check(motionStates.containsKey(transitioningLive), "仍在 SessionManager 中的跨图在线会话 motionStates 不得被误清");
    } finally {
      closeSessions(all.toArray(new Session[0]));
    }
  }

  @SuppressWarnings("unchecked")
  private static void testReconcileStalePeerCallsForgetForDetachedSession() throws Exception {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    VillagePositionStream stream = new VillagePositionStream(
        sm, (peer, pkt) -> {}, clock::get, 10.0);

    Session observer = makeVillageSession(sm, 1, "TownA", "Square", 0f, 0f, 0f);
    Session peer = makeVillageSession(sm, 2, "TownA", "Square", 10f, 0f, 0f);
    try {
      stream.introduced(observer, peer, peer.sceneIdentity(), peer.scenePosition(), peer.sceneDirection());
      sendLegitPosition(stream, peer, 12f, 10);
      Map<Session, long[]> timestamps =
          (Map<Session, long[]>) readSessionMap(stream, "fanoutTimestamps");
      timestamps.put(peer, new long[] {clock.get()});
      sm.remove(peer);

      Method reconcile = VillagePositionStream.class.getDeclaredMethod("reconcileStalePeer", Session.class);
      reconcile.setAccessible(true);
      reconcile.invoke(stream, peer);

      check(!readMovementGrid(stream).contains(peer), "reconcileStalePeer 后 movementGrid 不得残留");
      check(!readSessionMap(stream, "motionStates").containsKey(peer), "reconcileStalePeer 后 motionStates 不得残留");
      check(!readSessionMap(stream, "fanoutThrottles").containsKey(peer), "reconcileStalePeer 后 fanoutThrottles 不得残留");
      check(!timestamps.containsKey(peer), "reconcileStalePeer 后 fanoutTimestamps 不得残留");
      check(!readSessionMap(stream, "active").containsKey(peer), "reconcileStalePeer 后 active 不得残留");
    } finally {
      closeSessions(observer, peer);
    }
  }

  private static void testSec04R4DeepProbe2SingleLiveTenStale() throws Exception {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    VillagePositionStream stream = new VillagePositionStream(
        sm, (peer, pkt) -> {}, clock::get, 10.0);

    List<Session> all = new ArrayList<>();
    List<Session> stale = new ArrayList<>();
    for (int i = 1; i <= 10; i++) {
      Session s = makeVillageSession(sm, i, "TownA", "Square", i * 2f, 0f, 0f);
      stale.add(s);
      all.add(s);
    }
    Session live = makeVillageSession(sm, 100, "TownA", "Square", 0f, 0f, 0f);
    all.add(live);
    try {
      for (int i = 0; i < stale.size(); i++) {
        sendLegitPosition(stream, stale.get(i), i * 2f + 1f, 10 + i);
      }
      for (Session s : stale) {
        sm.remove(s);
      }
      clock.addAndGet(100_000_000L);
      sendLegitPosition(stream, live, 1f, 50);

      int gridSize = readMovementGrid(stream).size();
      int motionSize = readSessionMap(stream, "motionStates").size();
      int throttleSize = readSessionMap(stream, "fanoutThrottles").size();
      int timestampSize = readSessionMap(stream, "fanoutTimestamps").size();
      System.out.printf(
          "Sec04R4DeepProbe PROBE-2: liveSessions=%d movementGrid=%d motionStates=%d fanoutThrottles=%d fanoutTimestamps=%d%n",
          sm.byStage(Stage.GAME).size(), gridSize, motionSize, throttleSize, timestampSize);
      check(gridSize == 1, "PROBE-2 movementGrid 必须为 1，实际=" + gridSize);
      check(motionSize == 1, "PROBE-2 motionStates 必须为 1，实际=" + motionSize);
      check(throttleSize <= 1, "PROBE-2 fanoutThrottles 必须 <= 1，实际=" + throttleSize);
      check(timestampSize == 0, "PROBE-2 fanoutTimestamps 必须为 0，实际=" + timestampSize);
    } finally {
      closeSessions(all.toArray(new Session[0]));
    }
  }

  public static void main(String[] args) throws Exception {
    testFirstPacketTeleportAfterPreHookPollutionRejectedAndRolledBack();
    testTownSwitchFirstPacketTeleportRejectedAndRolledBack();
    testLegitimateFirstPacketBroadcastsNormally();
    testRefreshRejectsOutOfBoundsAndNanWithoutUpdatingFrame();
    testDetachedSessionsPurgedOnColdSyncPreservingLiveSessions();
    testReconcileStalePeerCallsForgetForDetachedSession();
    testSec04R4DeepProbe2SingleLiveTenStale();
    System.out.println("PASS: VillagePositionStreamTest");
  }
}
