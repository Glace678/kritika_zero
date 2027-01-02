// 【模块职责】验证 0x1379 方向同步尾帧在 50ms 冷却窗与 20 人配额耗尽窗内的单槽延迟唤醒收敛、连发合并、断线取消与写放大守恒。
// 【上游入口与下游输出】通过 EmbeddedChannel 与可控纳秒时钟驱动 VillagePositionStream，解码 0x0F20(3872) 校验最终位姿与任务状态。
// 【线程模型与不变量】单线程确定性时钟步进多个 EmbeddedChannel EventLoop；保证每会话最多 1 个延迟唤醒任务且断线零残留。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持 5 项核心验收场景与 2000/20/100ms 阈值，不放宽任何位姿或写放大断言。
package org.jfzr.zenith;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.net.aoi.VillagePositionStream.ActionSync;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.StageLifecycleNativeCodec;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L046DirectionSyncTailWakeupTest {
  private static final long MS = 1_000_000L;
  private static final int OP_POSITION_BATCH = 3872;

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static RoleBusinessFrames.Scene scene(int serial, float x, float y, float z) {
    return new RoleBusinessFrames.Scene(
        serial, 1, 1, "TownA", x, y, z, 0, 0, 1, 1, 1, 1, 4, false, true);
  }

  private static Session makeVillageSession(
      SessionManager registry, int id, float x, float z) {
    EmbeddedChannel channel = new EmbeddedChannel();
    channel.freezeTime();
    Session session = new Session("l046-tail-" + id, channel, Stage.GAME);
    session.characterId(3000 + id);
    session.playerSerial(4000 + id);
    session.sceneIdentity(scene(4000 + id, x, 0f, z));
    session.villageEntry(true);
    session.currentStage("TownA");
    session.combatSector("Square");
    session.identityFrameSent(true);
    session.villageASent(true);
    registry.add(session);
    return session;
  }

  private static void closeAll(List<Session> sessions) {
    for (Session s : sessions) {
      EmbeddedChannel ch = (EmbeddedChannel) s.channel();
      if (ch.isOpen()) {
        ch.finishAndReleaseAll();
      }
    }
  }

  private static void introducePair(VillagePositionStream stream, Session viewer, Session peer) {
    stream.introduced(
        viewer, peer, peer.sceneIdentity(), peer.scenePosition(), peer.sceneDirection());
  }

  private static void advanceChannels(
      AtomicLong clock, long stepNanos, int steps, Session... sessions) {
    for (int s = 0; s < steps; s++) {
      clock.addAndGet(stepNanos);
      for (Session session : sessions) {
        EmbeddedChannel ch = (EmbeddedChannel) session.channel();
        if (!ch.isOpen()) {
          continue;
        }
        ch.advanceTimeBy(stepNanos, TimeUnit.NANOSECONDS);
        ch.runScheduledPendingTasks();
        ch.runPendingTasks();
        ch.checkException();
      }
    }
  }

  private static void advanceChannels(
      AtomicLong clock, long stepNanos, int steps, List<Session> sessions) {
    for (int s = 0; s < steps; s++) {
      clock.addAndGet(stepNanos);
      for (Session session : sessions) {
        EmbeddedChannel ch = (EmbeddedChannel) session.channel();
        if (!ch.isOpen()) {
          continue;
        }
        ch.advanceTimeBy(stepNanos, TimeUnit.NANOSECONDS);
        ch.runScheduledPendingTasks();
        ch.runPendingTasks();
        ch.checkException();
      }
    }
  }

  private static List<Packet> drainOutbound(Session session) {
    EmbeddedChannel ch = (EmbeddedChannel) session.channel();
    List<Packet> out = new ArrayList<>();
    Packet pkt;
    while ((pkt = ch.readOutbound()) != null) {
      out.add(pkt);
    }
    return out;
  }

  private static int countOpcode(List<Packet> packets, int opcode) {
    int count = 0;
    for (Packet pkt : packets) {
      if (pkt.opcode() == opcode) {
        count++;
      }
    }
    return count;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> findLast3872Entry(List<Packet> packets, int targetSerial) {
    Map<String, Object> found = null;
    for (Packet pkt : packets) {
      if (pkt.opcode() != OP_POSITION_BATCH) {
        continue;
      }
      Map<String, Object> decoded =
          StageLifecycleNativeCodec.decode(OP_POSITION_BATCH, pkt.body()).values();
      List<Map<String, Object>> positions = (List<Map<String, Object>>) decoded.get("Positions");
      for (Map<String, Object> item : positions) {
        Map<String, Object> value = (Map<String, Object>) item.get("Value");
        int serial = ((Number) value.get("Serial")).intValue();
        if (serial == targetSerial) {
          found = value;
        }
      }
    }
    return found;
  }

  @SuppressWarnings("unchecked")
  private static void assertEntryPose(
      Map<String, Object> entry, float ex, float ey, float ez, float edx, float edz) {
    require(entry != null, "expected 3872 entry for actor, got null");
    Map<String, Number> pos = (Map<String, Number>) entry.get("Position");
    Map<String, Number> dir = (Map<String, Number>) entry.get("Direction");
    float ax = pos.get("X").floatValue();
    float ay = pos.get("Y").floatValue();
    float az = pos.get("Z").floatValue();
    float adx = dir.get("X").floatValue();
    float adz = dir.get("Z").floatValue();
    require(
        Math.abs(ax - ex) < 1e-3f && Math.abs(ay - ey) < 1e-3f && Math.abs(az - ez) < 1e-3f,
        "unexpected 3872 position: expected=(" + ex + "," + ey + "," + ez + ") got=("
            + ax + "," + ay + "," + az + ")");
    require(
        Math.abs(adx - edx) < 1e-3f && Math.abs(adz - edz) < 1e-3f,
        "unexpected 3872 direction: expected=(" + edx + "," + edz + ") got=("
            + adx + "," + adz + ")");
  }

  @SuppressWarnings("unchecked")
  private static Object throttleOf(VillagePositionStream stream, Session session) throws Exception {
    Field f = VillagePositionStream.class.getDeclaredField("fanoutThrottles");
    f.setAccessible(true);
    Map<Session, Object> map = (Map<Session, Object>) f.get(stream);
    return map.get(session);
  }

  private static ScheduledFuture<?> pendingWakeTaskOf(Object throttle) throws Exception {
    if (throttle == null) {
      return null;
    }
    Field f = throttle.getClass().getDeclaredField("pendingWakeTask");
    f.setAccessible(true);
    return (ScheduledFuture<?>) f.get(throttle);
  }

  private static boolean wakePendingOf(Object throttle) throws Exception {
    if (throttle == null) {
      return false;
    }
    Field f = throttle.getClass().getDeclaredField("wakePending");
    f.setAccessible(true);
    return f.getBoolean(throttle);
  }

  /**
   * 1. 50ms 冷却窗内停步转向尾帧收敛。
   */
  private static void testCooldownWindowTailConvergence() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(0L);
    List<Session> all = new ArrayList<>();
    VillagePositionStream stream =
        new VillagePositionStream(
            sm,
            (target, pkt) -> ((EmbeddedChannel) target.channel()).writeOutbound(pkt),
            clock::get,
            10.0);
    try {
      Session alice = makeVillageSession(sm, 1, 0f, 0f);
      Session bob = makeVillageSession(sm, 2, 50f, 0f);
      all.add(alice);
      all.add(bob);
      introducePair(stream, alice, bob);
      introducePair(stream, bob, alice);

      // t=0ms: first 0x1379 direction sync
      Packet firstDir = VillagePositionStream.encodeDirectionSync(
          alice.playerSerial(), new float[] {10f, 0f, 0f},
          (short) 1, (short) 0, (short) 1, (short) 0);
      int firstSent = stream.onMovementUplink(alice, firstDir);
      require(firstSent == 1, "first 0x1379 must fanout to Bob, got " + firstSent);

      // Advance to t=20ms: Bob should receive 1x 0x1379 and 1x 0x0F20(3872)
      advanceChannels(clock, 10L * MS, 2, alice, bob);
      List<Packet> initialBob = drainOutbound(bob);
      require(
          countOpcode(initialBob, VillagePositionStream.OP_DIRECTION_SYNC) == 1,
          "Bob must receive 1 initial 0x1379");
      require(
          countOpcode(initialBob, OP_POSITION_BATCH) == 1,
          "Bob must receive 1 initial 0x0F20(3872)");
      assertEntryPose(findLast3872Entry(initialBob, alice.playerSerial()), 10f, 0f, 0f, 1f, 0f);

      // t=20ms: stop/turn 0x1379 within 50ms cooldown window -> immediate return 0
      Packet tailDir = VillagePositionStream.encodeDirectionSync(
          alice.playerSerial(), new float[] {20f, 0f, 0f},
          (short) 0, (short) 1, (short) 0, (short) 0);
      int tailSent = stream.onMovementUplink(alice, tailDir);
      require(tailSent == 0, "throttled 0x1379 at t=20ms must return 0, got " + tailSent);

      // Advance from t=20ms to t=100ms in 10ms steps
      advanceChannels(clock, 10L * MS, 8, alice, bob);
      List<Packet> tailBob = drainOutbound(bob);
      require(
          countOpcode(tailBob, OP_POSITION_BATCH) >= 1,
          "Bob must receive deferred 0x0F20(3872) by t=100ms");
      assertEntryPose(findLast3872Entry(tailBob, alice.playerSerial()), 20f, 0f, 0f, 0f, 1f);

      System.out.println("PASS: testCooldownWindowTailConvergence (pos=(20,0,0), dir=(0,1))");
    } finally {
      closeAll(all);
    }
  }

  /**
   * 2. 20 人聚合配额耗尽窗内尾帧收敛。
   */
  private static void testAggregateQuotaExhaustionTailConvergence() {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(0L);
    List<Session> all = new ArrayList<>();
    VillagePositionStream stream =
        new VillagePositionStream(
            sm,
            (target, pkt) -> ((EmbeddedChannel) target.channel()).writeOutbound(pkt),
            clock::get,
            10.0);
    try {
      Session alice = makeVillageSession(sm, 1, 0f, 0f);
      all.add(alice);
      List<Session> neighbors = new ArrayList<>(25);
      for (int i = 2; i <= 26; i++) {
        Session neighbor = makeVillageSession(sm, i, (i - 1) * 5f, 0f);
        neighbors.add(neighbor);
        all.add(neighbor);
        introducePair(stream, neighbor, alice);
        introducePair(stream, alice, neighbor);
      }

      // t=0ms: 0xA8B2 exhausts the 20-peer aggregate quota
      Packet posPkt = VillagePositionStream.encodePositionSync(
          alice.playerSerial(), new float[] {5f, 0f, 0f}, 100);
      int posSent = stream.onMovementUplink(alice, posPkt);
      require(posSent == 20, "0xA8B2 must exhaust 20-peer quota, got " + posSent);

      // Advance to t=10ms, flush initial packets
      advanceChannels(clock, 10L * MS, 1, all);
      for (Session n : neighbors) {
        drainOutbound(n);
      }

      // t=10ms: send 0x1379 stop/turn while aggregate quota is exhausted -> return 0
      Packet dirPkt = VillagePositionStream.encodeDirectionSync(
          alice.playerSerial(), new float[] {15f, 0f, 5f},
          (short) 0, (short) 1, (short) 0, (short) 0);
      int dirSent = stream.onMovementUplink(alice, dirPkt);
      require(dirSent == 0, "0x1379 under exhausted 20-peer quota must return 0, got " + dirSent);

      // Advance from t=10ms to t=100ms
      advanceChannels(clock, 10L * MS, 9, all);
      int convergedNeighbors = 0;
      for (Session n : neighbors) {
        List<Packet> pkts = drainOutbound(n);
        Map<String, Object> entry = findLast3872Entry(pkts, alice.playerSerial());
        if (entry != null) {
          assertEntryPose(entry, 15f, 0f, 5f, 0f, 1f);
          convergedNeighbors++;
        }
      }
      require(
          convergedNeighbors == neighbors.size(),
          "all 25 introduced neighbors must converge to final 3872 pose, got " + convergedNeighbors);

      System.out.println(
          "PASS: testAggregateQuotaExhaustionTailConvergence (convergedNeighbors="
              + convergedNeighbors
              + "/25)");
    } finally {
      closeAll(all);
    }
  }

  /**
   * 3. 50ms 窗内连发 10 帧合并与零额外放大，反射验证单槽挂起任务最多 1 个。
   */
  private static void testBurstCoalescingAndSingleSlotTimer() throws Exception {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(0L);
    List<Session> all = new ArrayList<>();
    VillagePositionStream stream =
        new VillagePositionStream(
            sm,
            (target, pkt) -> ((EmbeddedChannel) target.channel()).writeOutbound(pkt),
            clock::get,
            10.0);
    try {
      Session alice = makeVillageSession(sm, 1, 0f, 0f);
      Session bob = makeVillageSession(sm, 2, 30f, 0f);
      all.add(alice);
      all.add(bob);
      introducePair(stream, alice, bob);
      introducePair(stream, bob, alice);

      // t=0ms: initial 0x1379 enters cooldown
      Packet init = VillagePositionStream.encodeDirectionSync(
          alice.playerSerial(), new float[] {2f, 0f, 0f},
          (short) 1, (short) 0, (short) 1, (short) 0);
      require(stream.onMovementUplink(alice, init) == 1, "initial 0x1379 must fanout to Bob");

      // Advance to t=20ms so initial 3872 is drained and cleared
      advanceChannels(clock, 10L * MS, 2, alice, bob);
      List<Packet> initPkts = drainOutbound(bob);
      require(countOpcode(initPkts, OP_POSITION_BATCH) == 1, "expected 1 initial 3872");

      // Send 10 consecutive 0x1379 frames between t=21ms and t=39ms (still inside 50ms cooldown)
      ScheduledFuture<?> firstTask = null;
      for (int i = 1; i <= 10; i++) {
        advanceChannels(clock, 2L * MS, 1, alice, bob); // t = 22, 24, ..., 40ms
        short dx = (i == 10) ? (short) 0 : (short) 1;
        short dz = (i == 10) ? (short) 1 : (short) 0;
        Packet burst = VillagePositionStream.encodeDirectionSync(
            alice.playerSerial(), new float[] {2f + i * 1.5f, 0f, i * 0.5f},
            dx, dz, (short) 0, (short) 0);
        int sent = stream.onMovementUplink(alice, burst);
        require(sent == 0, "burst frame " + i + " must be throttled, got " + sent);

        Object throttle = throttleOf(stream, alice);
        require(wakePendingOf(throttle), "wakePending must be true during burst");
        ScheduledFuture<?> task = pendingWakeTaskOf(throttle);
        require(task != null && !task.isDone(), "pendingWakeTask must be active during burst");
        if (firstTask == null) {
          firstTask = task;
        } else {
          require(
              task == firstTask,
              "single-slot coalescing must reuse the same pendingWakeTask, frame=" + i);
        }
      }

      // Before cooldown expires (t=40ms < 50ms): Bob must receive zero extra 3872 packets
      List<Packet> beforeExpiry = drainOutbound(bob);
      require(
          countOpcode(beforeExpiry, OP_POSITION_BATCH) == 0,
          "Bob must not receive extra 3872 before cooldown expires, got "
              + countOpcode(beforeExpiry, OP_POSITION_BATCH));

      // Advance from t=40ms to t=100ms
      advanceChannels(clock, 10L * MS, 6, alice, bob);
      List<Packet> afterExpiry = drainOutbound(bob);
      int count3872 = countOpcode(afterExpiry, OP_POSITION_BATCH);
      require(count3872 == 1, "expected exactly 1 coalesced 3872 wakeup, got " + count3872);
      // 10th frame: x = 2 + 15 = 17, z = 5, dir = (0, 1)
      assertEntryPose(findLast3872Entry(afterExpiry, alice.playerSerial()), 17f, 0f, 5f, 0f, 1f);

      Object throttleAfter = throttleOf(stream, alice);
      require(!wakePendingOf(throttleAfter), "wakePending must be cleared after deferred wakeup");
      require(pendingWakeTaskOf(throttleAfter) == null, "pendingWakeTask must be null after firing");

      System.out.println("PASS: testBurstCoalescingAndSingleSlotTimer (10 frames -> 1 wakeup)");
    } finally {
      closeAll(all);
    }
  }

  /**
   * 4. 冷却内 forget/断线取消与零幽灵。
   */
  private static void testForgetCancelsPendingWakeWithZeroGhosts() throws Exception {
    SessionManager sm = new SessionManager();
    AtomicLong clock = new AtomicLong(0L);
    List<Session> all = new ArrayList<>();
    VillagePositionStream stream =
        new VillagePositionStream(
            sm,
            (target, pkt) -> ((EmbeddedChannel) target.channel()).writeOutbound(pkt),
            clock::get,
            10.0);
    try {
      Session alice = makeVillageSession(sm, 1, 0f, 0f);
      Session bob = makeVillageSession(sm, 2, 30f, 0f);
      all.add(alice);
      all.add(bob);
      introducePair(stream, alice, bob);
      introducePair(stream, bob, alice);

      // t=0ms: initial 0x1379
      Packet init = VillagePositionStream.encodeDirectionSync(
          alice.playerSerial(), new float[] {5f, 0f, 0f},
          (short) 1, (short) 0, (short) 1, (short) 0);
      require(stream.onMovementUplink(alice, init) == 1, "initial 0x1379 must succeed");

      // Advance to t=20ms and clear Bob's initial packets
      advanceChannels(clock, 10L * MS, 2, alice, bob);
      drainOutbound(bob);

      // t=20ms: throttled 0x1379 schedules pending wake
      Packet throttled = VillagePositionStream.encodeDirectionSync(
          alice.playerSerial(), new float[] {12f, 0f, 0f},
          (short) 0, (short) 1, (short) 0, (short) 0);
      require(stream.onMovementUplink(alice, throttled) == 0, "t=20ms 0x1379 must be throttled");

      Object throttle = throttleOf(stream, alice);
      ScheduledFuture<?> pendingTask = pendingWakeTaskOf(throttle);
      require(pendingTask != null && !pendingTask.isDone(), "pendingWakeTask must be scheduled");

      // t=30ms: forget(alice) and disconnect
      advanceChannels(clock, 10L * MS, 1, alice, bob);
      sm.remove(alice);
      stream.forget(alice);
      ((EmbeddedChannel) alice.channel()).finishAndReleaseAll();

      require(pendingTask.isCancelled(), "pendingWakeTask must be cancelled by forget()");
      require(throttleOf(stream, alice) == null, "fanoutThrottle entry must be removed by forget()");

      // Advance from t=30ms to t=120ms and verify zero exceptions and zero stale wakeups
      advanceChannels(clock, 10L * MS, 9, bob);
      List<Packet> afterForget = drainOutbound(bob);
      require(
          countOpcode(afterForget, OP_POSITION_BATCH) == 0,
          "Bob must not receive stale 3872 after Alice forgot/disconnected, got "
              + countOpcode(afterForget, OP_POSITION_BATCH));

      System.out.println("PASS: testForgetCancelsPendingWakeWithZeroGhosts (cancelled=true, stale=0)");
    } finally {
      closeAll(all);
    }
  }

  /**
   * 5. 100 人写放大与 1ms 交错发包守恒。
   */
  private static void test100PlayersBoundedDrainAnd1msInterleavedConservation() {
    // Part A: 100 players dense movement bounded drain in 1 tick
    SessionManager sm1 = new SessionManager();
    AtomicLong clock1 = new AtomicLong(0L);
    List<Session> crowd = new ArrayList<>(100);
    VillagePositionStream stream1 =
        new VillagePositionStream(
            sm1,
            (target, pkt) -> ((EmbeddedChannel) target.channel()).writeOutbound(pkt),
            clock1::get,
            10.0);
    try {
      for (int i = 0; i < 100; i++) {
        float x = (i % 10) * 10f;
        float z = (i / 10) * 10f;
        crowd.add(makeVillageSession(sm1, i + 1, x, z));
      }
      for (int i = 0; i < crowd.size(); i++) {
        Session viewer = crowd.get(i);
        for (int j = 0; j < crowd.size(); j++) {
          if (i != j) {
            introducePair(stream1, viewer, crowd.get(j));
          }
        }
      }
      for (Session mover : crowd) {
        float[] p = mover.scenePosition();
        mover.scenePosition(new float[] {p[0] + 1f, 0f, p[2] + 1f});
        stream1.changed(mover);
      }
      long oneTickNs = (1_000_000_000L + 59) / 60;
      advanceChannels(clock1, oneTickNs, 1, crowd);
      int totalDrainedIn1Tick = 0;
      int maxSingleBatch = 0;
      for (Session viewer : crowd) {
        for (Packet pkt : drainOutbound(viewer)) {
          require(pkt.opcode() == OP_POSITION_BATCH, "expected 3872 packet");
          Map<String, Object> decoded =
              StageLifecycleNativeCodec.decode(OP_POSITION_BATCH, pkt.body()).values();
          int batchSize = ((List<?>) decoded.get("Positions")).size();
          totalDrainedIn1Tick += batchSize;
          if (batchSize > maxSingleBatch) {
            maxSingleBatch = batchSize;
          }
        }
      }
      require(totalDrainedIn1Tick > 0, "expected non-zero drained entries in 1 tick");
      require(
          totalDrainedIn1Tick <= 2000,
          "totalDrainedIn1Tick exceeded 2000: " + totalDrainedIn1Tick);
      require(maxSingleBatch <= 20, "maxSingleBatch exceeded 20: " + maxSingleBatch);

      // Part B: 1ms interleaved pos/dir/act immediate fanout strictly capped at 20
      SessionManager sm2 = new SessionManager();
      AtomicLong clock2 = new AtomicLong(1_000_000_000L);
      List<Session> all2 = new ArrayList<>();
      AtomicInteger totalSent = new AtomicInteger();
      VillagePositionStream stream2 =
          new VillagePositionStream(
              sm2, (peer, pkt) -> totalSent.incrementAndGet(), clock2::get, 10.0);
      try {
        Session sender = makeVillageSession(sm2, 1, 0f, 0f);
        all2.add(sender);
        for (int i = 2; i <= 31; i++) {
          all2.add(makeVillageSession(sm2, i, i * 5f, 0f));
        }
        int sentIn1ms = 0;
        for (int round = 0; round < 5; round++) {
          clock2.addAndGet(100_000L);
          float x = round * 0.5f + 0.5f;
          Packet pos = VillagePositionStream.encodePositionSync(
              sender.playerSerial(), new float[] {x, 0f, 0f}, 100 + round);
          sentIn1ms += stream2.onMovementUplink(sender, pos);

          clock2.addAndGet(50_000L);
          Packet dir = VillagePositionStream.encodeDirectionSync(
              sender.playerSerial(), new float[] {x + 0.1f, 0f, 0f},
              (short) 1, (short) 0, (short) 1, (short) 0);
          sentIn1ms += stream2.onMovementUplink(sender, dir);

          clock2.addAndGet(50_000L);
          Packet act = VillagePositionStream.encodeActionSync(
              sender.playerSerial(),
              new ActionSync(
                  sender.playerSerial(), 10 + round, 777, Map.of("k", "v"),
                  x + 0.2f, 0f, 0f, (short) 1, (short) 0, (short) 0, (short) 1,
                  100 + round, 123, 9 + round, 50, false));
          sentIn1ms += stream2.onMovementUplink(sender, act);
        }
        require(sentIn1ms == 20, "1ms interleaved immediate fanout must equal 20, got " + sentIn1ms);
        require(totalSent.get() == 20, "totalSent must equal 20, got " + totalSent.get());
        require(
            Math.abs(sender.scenePosition()[0] - 2.7f) < 1e-3f,
            "throttled packets must still update position snapshot, got "
                + Arrays.toString(sender.scenePosition()));

        System.out.println(
            "PASS: test100PlayersBoundedDrainAnd1msInterleavedConservation (totalDrainedIn1Tick="
                + totalDrainedIn1Tick
                + ", maxSingleBatch="
                + maxSingleBatch
                + ", sentIn1ms="
                + sentIn1ms
                + ")");
      } finally {
        closeAll(all2);
      }
    } finally {
      closeAll(crowd);
    }
  }

  public static void main(String[] args) throws Exception {
    testCooldownWindowTailConvergence();
    testAggregateQuotaExhaustionTailConvergence();
    testBurstCoalescingAndSingleSlotTimer();
    testForgetCancelsPendingWakeWithZeroGhosts();
    test100PlayersBoundedDrainAnd1msInterleavedConservation();
    System.out.println("PASS: L046DirectionSyncTailWakeupTest all 5 scenarios verified");
  }
}
