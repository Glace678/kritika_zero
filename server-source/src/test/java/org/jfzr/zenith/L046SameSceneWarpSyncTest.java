// 【模块职责】验证同场景权威传送（syncAuthoritativePosition）的三轴爆发预算重置、观察者唤醒与防重放契约。
// 【上游入口与下游输出】通过 EmbeddedChannel 与可控纳秒时钟驱动 VillagePositionStream，断言 0x0F20 推送、预算恢复、超距驱逐与时间戳拦截。
// 【线程模型与不变量】纯内存单线程确定性时钟验证；测试结束释放所有内嵌通道并恢复系统属性。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留 40m 同城唤醒、疾跑耗尽后 10ms 迈步放行、500m 驱逐、同坐标幂等与旧时间戳回退拦截断言。
package org.jfzr.zenith;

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
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.StageLifecycleNativeCodec;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L046SameSceneWarpSyncTest {
  private static final long MS = 1_000_000L;

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static RoleBusinessFrames.Scene scene(int serial, float x, float y, float z) {
    return new RoleBusinessFrames.Scene(
        serial, 1, 1, "TownWarp", x, y, z, 0, 0, 1, 1, 1, 1, 4, false, true);
  }

  private static Session makeVillageSession(
      SessionManager registry, int id, float x, float y, float z) {
    EmbeddedChannel channel = new EmbeddedChannel();
    channel.freezeTime();
    Session session = new Session("warp-" + id, channel, Stage.GAME);
    session.characterId(3000 + id);
    session.playerSerial(4000 + id);
    session.sceneIdentity(scene(4000 + id, x, y, z));
    session.villageEntry(true);
    session.currentStage("TownWarp");
    session.combatSector("Plaza");
    session.identityFrameSent(true);
    session.villageASent(true);
    registry.add(session);
    return session;
  }

  private static VillagePositionStream newStream(SessionManager registry, AtomicLong clock) {
    return new VillagePositionStream(
        registry,
        (target, packet) -> ((EmbeddedChannel) target.channel()).writeOutbound(packet),
        clock::get,
        10.0);
  }

  private static void introducePair(VillagePositionStream stream, Session viewer, Session peer) {
    boolean ok = stream.introduced(
        viewer, peer, peer.sceneIdentity(), peer.scenePosition(), peer.sceneDirection());
    require(ok, "introduced failed for viewer=" + viewer.playerSerial() + " peer=" + peer.playerSerial());
  }

  private static void closeAll(List<Session> sessions) {
    for (Session session : sessions) {
      ((EmbeddedChannel) session.channel()).finishAndReleaseAll();
    }
  }

  private static List<Packet> drainOutbound(Session session) {
    EmbeddedChannel channel = (EmbeddedChannel) session.channel();
    List<Packet> out = new ArrayList<>();
    Packet pkt;
    while ((pkt = channel.readOutbound()) != null) {
      out.add(pkt);
    }
    return out;
  }

  private static Map<Integer, float[]> drainLatest3872(
      Session viewer, AtomicLong clock, long advanceMs) {
    long deltaNs = advanceMs * MS;
    clock.addAndGet(deltaNs);
    EmbeddedChannel channel = (EmbeddedChannel) viewer.channel();
    channel.advanceTimeBy(deltaNs, TimeUnit.NANOSECONDS);
    channel.runScheduledPendingTasks();
    channel.runPendingTasks();
    channel.checkException();
    Map<Integer, float[]> latest = new HashMap<>();
    for (Packet pkt : drainOutbound(viewer)) {
      if (pkt.opcode() != 3872) {
        continue;
      }
      extract3872Positions(pkt, latest);
    }
    return latest;
  }

  private static void extract3872Positions(Packet pkt, Map<Integer, float[]> latest) {
    Map<String, Object> decoded = StageLifecycleNativeCodec.decode(3872, pkt.body()).values();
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

  @SuppressWarnings("unchecked")
  private static boolean gridFollows(
      VillagePositionStream stream, Session viewer, Session actor) throws Exception {
    Field gridField = VillagePositionStream.class.getDeclaredField("grid");
    gridField.setAccessible(true);
    Object grid = gridField.get(stream);
    Field activeField = VillagePositionStream.class.getDeclaredField("active");
    activeField.setAccessible(true);
    Map<Session, ?> active = (Map<Session, ?>) activeField.get(stream);
    Object viewerSeat = active.get(viewer);
    Object actorSeat = active.get(actor);
    if (viewerSeat == null || actorSeat == null) {
      return false;
    }
    Field slotField = viewerSeat.getClass().getDeclaredField("slot");
    slotField.setAccessible(true);
    Method follows = grid.getClass().getDeclaredMethod("follows", int.class, int.class);
    follows.setAccessible(true);
    return (Boolean) follows.invoke(grid, slotField.getInt(viewerSeat), slotField.getInt(actorSeat));
  }

  private static void verifySameSceneWarp40mWakesSubscribedNeighbor() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> all = new ArrayList<>();
    VillagePositionStream stream = newStream(sm, clock);
    try {
      Session alice = makeVillageSession(sm, 1, 0f, 0f, 0f);
      Session bob = makeVillageSession(sm, 2, 100f, 0f, 0f);
      all.add(alice);
      all.add(bob);
      introducePair(stream, bob, alice);
      introducePair(stream, alice, bob);

      stream.syncAuthoritativePosition(alice, new float[] {400f, 2f, 30f});
      Map<Integer, float[]> received = drainLatest3872(bob, clock, 100);
      float[] pos = received.get(alice.playerSerial());
      require(
          pos != null && pos[0] == 400f && pos[1] == 2f && pos[2] == 30f,
          "40m 同城权威传送后邻居应收到含新坐标的 0x0F20 帧，实际=" + Arrays.toString(pos));
    } finally {
      closeAll(all);
    }
  }

  private static void verifySameSceneWarpResetsBurstBudgetAndKeepsAntiTeleport() {
    String prevInterval = System.setProperty("jfzr.p14.aoi.fanout.minIntervalMs", "0");
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> all = new ArrayList<>();
    VillagePositionStream stream = newStream(sm, clock);
    try {
      Session alice = makeVillageSession(sm, 1, 0f, 0f, 0f);
      Session bob = makeVillageSession(sm, 2, 20f, 0f, 0f);
      all.add(alice);
      all.add(bob);
      introducePair(stream, bob, alice);

      // 疾跑 15.3m（153 units）几乎耗尽默认 15m horizBudget
      clock.addAndGet(10 * MS);
      Packet sprint = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {153f, 0f, 0f}, 100);
      require(stream.onMovementUplink(alice, sprint) == 1, "传送前疾跑应在初始爆发预算内放行");
      drainOutbound(alice);

      // 同城同分线权威传送后仅过 10ms 正常迈步 1m（10 units）
      stream.syncAuthoritativePosition(alice, new float[] {500f, 0f, 0f});
      clock.addAndGet(10 * MS);
      Packet normalStep = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {510f, 0f, 0f}, 200);
      require(stream.onMovementUplink(alice, normalStep) == 1, "同城权威传送后 10ms 迈步 1m 必须放行");
      require(drainOutbound(alice).isEmpty(), "同城权威传送后正常迈步不应触发任何拉回包");
      require(
          Arrays.equals(alice.scenePosition(), new float[] {510f, 0f, 0f}),
          "放行后坐标应更新为 (510, 0, 0)");

      // 落地后立即恶意瞬移 +300m（3000 units）仍必须被拒收并拉回
      clock.addAndGet(10 * MS);
      Packet cheatTeleport = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {3510f, 0f, 0f}, 300);
      require(stream.onMovementUplink(alice, cheatTeleport) == 0, "落地后恶意瞬移必须被拒收");
      List<Packet> pullbacks = drainOutbound(alice);
      require(
          pullbacks.size() == 1 && pullbacks.get(0).opcode() == VillagePositionStream.OP_POSITION_SYNC,
          "恶意瞬移应触发 1 次位置拉回包，实际数量=" + pullbacks.size());
      require(
          Arrays.equals(alice.scenePosition(), new float[] {510f, 0f, 0f}),
          "拉回后坐标应保持在 (510, 0, 0)");
    } finally {
      closeAll(all);
      restoreProperty("jfzr.p14.aoi.fanout.minIntervalMs", prevInterval);
    }
  }

  private static void verifyFarWarpEvictsWithoutStaleWakeAndIdempotentWarpSkipsWake()
      throws Exception {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> all = new ArrayList<>();
    VillagePositionStream stream = newStream(sm, clock);
    try {
      Session alice = makeVillageSession(sm, 1, 0f, 0f, 0f);
      Session bob = makeVillageSession(sm, 2, 100f, 0f, 0f);
      all.add(alice);
      all.add(bob);
      introducePair(stream, bob, alice);
      introducePair(stream, alice, bob);
      require(gridFollows(stream, bob, alice), "初始 10m 内 bob 必须跟踪 alice");

      // 同坐标幂等重锚不触发冗余 0x0F20 唤醒
      stream.syncAuthoritativePosition(alice, new float[] {0f, 0f, 0f});
      Map<Integer, float[]> idempotentRx = drainLatest3872(bob, clock, 100);
      require(idempotentRx.isEmpty(), "同坐标幂等调用不应触发冗余 0x0F20 推送");

      // 同城传送至 500m（>120m 驱逐阈值）：先驱逐后唤醒，远端观察者不得收到过期包
      stream.syncAuthoritativePosition(alice, new float[] {5000f, 0f, 0f});
      require(!gridFollows(stream, bob, alice), "500m 权威传送后必须先驱逐超距观察者订阅");
      Map<Integer, float[]> farRx = drainLatest3872(bob, clock, 100);
      require(farRx.isEmpty(), "超距驱逐后观察者不应收到过期 0x0F20 唤醒包");
    } finally {
      closeAll(all);
    }
  }

  private static void verifySameSceneWarpPreservesTimestampReplayGuard() {
    String prevInterval = System.setProperty("jfzr.p14.aoi.fanout.minIntervalMs", "0");
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    List<Session> all = new ArrayList<>();
    VillagePositionStream stream = newStream(sm, clock);
    try {
      Session alice = makeVillageSession(sm, 1, 0f, 0f, 0f);
      Session bob = makeVillageSession(sm, 2, 20f, 0f, 0f);
      all.add(alice);
      all.add(bob);
      introducePair(stream, bob, alice);

      clock.addAndGet(50 * MS);
      Packet first = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {10f, 0f, 0f}, 500);
      require(stream.onMovementUplink(alice, first) == 1, "初始位置上行应放行");
      drainOutbound(alice);

      stream.syncAuthoritativePosition(alice, new float[] {200f, 0f, 0f});
      clock.addAndGet(50 * MS);
      Packet replay = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {205f, 0f, 0f}, 499);
      require(stream.onMovementUplink(alice, replay) == 0, "同城传送后旧位置时间戳回退必须被拦截");
      require(drainOutbound(alice).size() == 1, "旧时间戳被拦截后应下发拉回包");
      require(
          Arrays.equals(alice.scenePosition(), new float[] {200f, 0f, 0f}),
          "旧时间戳被拦截后坐标应保持权威落点 (200, 0, 0)");

      clock.addAndGet(50 * MS);
      Packet fresh = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {205f, 0f, 0f}, 501);
      require(stream.onMovementUplink(alice, fresh) == 1, "同城传送后递增时间戳应正常放行");
      require(
          Arrays.equals(alice.scenePosition(), new float[] {205f, 0f, 0f}),
          "递增时间戳放行后坐标应更新为 (205, 0, 0)");
    } finally {
      closeAll(all);
      restoreProperty("jfzr.p14.aoi.fanout.minIntervalMs", prevInterval);
    }
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  public static void main(String[] args) throws Exception {
    verifySameSceneWarp40mWakesSubscribedNeighbor();
    verifySameSceneWarpResetsBurstBudgetAndKeepsAntiTeleport();
    verifyFarWarpEvictsWithoutStaleWakeAndIdempotentWarpSkipsWake();
    verifySameSceneWarpPreservesTimestampReplayGuard();
    System.out.println("PASS: L046SameSceneWarpSyncTest");
  }
}
