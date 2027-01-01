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

  private static Session makeTransitionalVillageSession(
      SessionManager sm, int charId, String stage, String sector) {
    EmbeddedChannel channel = new EmbeddedChannel();
    channel.freezeTime();
    Session session = new Session("vps-trans-" + charId, channel, Stage.GAME);
    session.characterId(charId);
    session.playerSerial(2000 + charId);
    session.villageEntry(true);
    session.currentStage(stage);
    session.combatSector(sector);
    session.identityFrameSent(true);
    session.villageASent(true);
    sm.add(session);
    return session;
  }

  private static void injectRawScenePosition(Session session, float[] rawPos) throws Exception {
    Field villageField = Session.class.getDeclaredField("village");
    villageField.setAccessible(true);
    Object villagePose = villageField.get(session);
    Field posField = villagePose.getClass().getDeclaredField("scenePosition");
    posField.setAccessible(true);
    posField.set(villagePose, rawPos);
  }

  private static void testTransitionalNullAndNanPeerDoesNotBreakBroadcastAndPromotes()
      throws Exception {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    VillagePositionStream stream = new VillagePositionStream(
        sm, (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
        clock::get, 10.0);

    Session alice = makeVillageSession(sm, 1, "TownA", "Square", 0f, 0f, 0f);
    Session bob = makeVillageSession(sm, 2, "TownA", "Square", 10f, 0f, 0f);
    Session joiningNull = makeTransitionalVillageSession(sm, 3, "TownA", "Square");
    Session corruptedNan = makeTransitionalVillageSession(sm, 4, "TownA", "Square");
    injectRawScenePosition(corruptedNan, new float[] {Float.NaN, 0f, 0f});
    try {
      check(joiningNull.scenePosition() == null, "过渡态会话初始 scenePosition 应为 null");

      Packet step1 = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {20f, 0f, 0f}, 100);
      VillageReturnSync.notePosition(alice, step1);
      int delivered1 = stream.onMovementUplink(alice, step1);
      check(delivered1 == 1, "存在空坐标与 NaN 过渡态会话时，正常玩家移动应仅向正常观察者广播 1 次");
      check(rx.containsKey(2) && rx.get(2).size() == 1, "正常观察者 bob 应收到 1 条移动广播");
      check(!rx.containsKey(3) && !rx.containsKey(4), "未就绪过渡态会话不应收到移动广播");

      // 过渡态会话写入合法坐标后应自动提升入网格并参与双向广播
      rx.clear();
      clock.addAndGet(100_000_000L);
      joiningNull.sceneIdentity(sceneAt(joiningNull.playerSerial(), "TownA", 15f, 0f, 0f));
      Packet step2 = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {35f, 0f, 0f}, 200);
      VillageReturnSync.notePosition(alice, step2);
      check(stream.onMovementUplink(alice, step2) == 2, "过渡态会话补齐合法坐标后应自动提升并收到广播");
      check(rx.containsKey(2) && rx.containsKey(3), "bob 与就绪后的 joiningNull 均应收到广播");

      rx.clear();
      clock.addAndGet(100_000_000L);
      Packet joiningStep = VillagePositionStream.encodePositionSync(
          joiningNull.playerSerial(), new float[] {25f, 0f, 0f}, 250);
      VillageReturnSync.notePosition(joiningNull, joiningStep);
      check(stream.onMovementUplink(joiningNull, joiningStep) == 2, "就绪后的 joiningNull 移动应向同村玩家广播");
      check(rx.containsKey(1) && rx.containsKey(2), "alice 与 bob 均应收到 joiningNull 的移动广播");
    } finally {
      closeSessions(alice, bob, joiningNull, corruptedNan);
    }
  }

  private static void testIndexedPeerDegradingToNullPositionIsEvictedSafely() throws Exception {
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
      Packet step1 = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {20f, 0f, 0f}, 100);
      VillageReturnSync.notePosition(alice, step1);
      check(stream.onMovementUplink(alice, step1) == 2, "初始三名正常玩家时应广播给 bob 与 charlie");

      // 已入网会话异常退化为空坐标后，应被安全摘除且不影响同村正常广播
      rx.clear();
      clock.addAndGet(100_000_000L);
      injectRawScenePosition(charlie, null);
      stream.changed(charlie);
      Packet step2 = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {35f, 0f, 0f}, 200);
      VillageReturnSync.notePosition(alice, step2);
      check(stream.onMovementUplink(alice, step2) == 1, "退化为空坐标的会话摘除后应仅向 bob 广播");
      check(rx.containsKey(2) && !rx.containsKey(3), "bob 应收到广播且退化会话不应再收到广播");
    } finally {
      closeSessions(alice, bob, charlie);
    }
  }

  public static void main(String[] args) throws Exception {
    testFirstPacketTeleportAfterPreHookPollutionRejectedAndRolledBack();
    testTownSwitchFirstPacketTeleportRejectedAndRolledBack();
    testLegitimateFirstPacketBroadcastsNormally();
    testRefreshRejectsOutOfBoundsAndNanWithoutUpdatingFrame();
    testTransitionalNullAndNanPeerDoesNotBreakBroadcastAndPromotes();
    testIndexedPeerDegradingToNullPositionIsEvictedSafely();
    System.out.println("PASS: VillagePositionStreamTest");
  }
}
