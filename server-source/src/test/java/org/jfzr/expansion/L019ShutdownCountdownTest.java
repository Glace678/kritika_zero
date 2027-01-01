/* 【模块职责】独立回归测试 L019 阶梯停服倒计时状态机与 0xAD41/0xFF6D 扩展编码器。
 * 【上游入口与下游输出】无外部测试框架依赖，按仓库 main(String[]) 约定直接运行并校验全部验收判据。
 * 【线程模型与不变量】使用确定性时钟与调度器验证 600s/45s/延期/取消/幽灵定时器拦截，并在并发线程验证冻结态拒撤与落盘超时保护。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅修改本测试文件时保持零外部依赖与 100% 确定性断言。
 */

package org.jfzr.expansion;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.expansion.l019.ShutdownCountdownCoordinator;
import org.jfzr.expansion.l019.ShutdownCountdownCoordinator.Config;
import org.jfzr.expansion.l019.ShutdownCountdownCoordinator.CoordinatorSnapshot;
import org.jfzr.expansion.l019.ShutdownCountdownCoordinator.DelayScheduler;
import org.jfzr.expansion.l019.ShutdownCountdownCoordinator.FlushResult;
import org.jfzr.expansion.l019.ShutdownCountdownCoordinator.OperationResult;
import org.jfzr.expansion.l019.ShutdownCountdownCoordinator.ScheduledTask;
import org.jfzr.expansion.l019.ShutdownCountdownCoordinator.State;
import org.jfzr.expansion.l019.WorldStatusBroadcastEncoder;
import org.jfzr.expansion.l019.WorldStatusBroadcastEncoder.WorldInfoSnapshot;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.WorldStatusPush;

public final class L019ShutdownCountdownTest {
  private L019ShutdownCountdownTest() {}

  public static void main(String[] args) throws Exception {
    testSetShutdownInfoWireParity();
    testWorldInfoWireParityAndDynamicMaintenance();
    testFull600sTieredSchedule();
    testShort45sAndSubLeadWindowSchedules();
    testExtendShutdownAndGhostTimerPrevention();
    testCancelIdempotencyAndRejectAfterFreeze();
    testFlushHookExceptionIsolationTimeoutAndClose();
    testBroadcastExecutesOutsideLock();
    System.out.println("PASS: L019ShutdownCountdownTest (all 8 suites passed)");
  }

  private static void testSetShutdownInfoWireParity() {
    Packet active = WorldStatusBroadcastEncoder.encodeSetShutdownInfo(1, 600);
    assertEquals(WorldStatusBroadcastEncoder.OP_SET_SHUTDOWN_INFO, active.opcode(), "0xAD41 opcode");
    assertEquals(8, active.bodyLength(), "0xAD41 body must be 8 bytes");
    Map<String, Object> decodedActive =
        P12BinaryWireCodec.decodeS2c(WorldStatusBroadcastEncoder.OP_SET_SHUTDOWN_INFO, active.body());
    assertEquals(1L, decodedActive.get("Shutdown"), "decoded Shutdown");
    assertEquals(600L, decodedActive.get("KickTime"), "decoded KickTime");

    Packet cancel = WorldStatusBroadcastEncoder.encodeShutdownCancel();
    assertEquals(8, cancel.bodyLength(), "0xAD41 cancel body must be 8 bytes");
    Map<String, Object> decodedCancel =
        P12BinaryWireCodec.decodeS2c(WorldStatusBroadcastEncoder.OP_SET_SHUTDOWN_INFO, cancel.body());
    assertEquals(0L, decodedCancel.get("Shutdown"), "decoded cancel Shutdown");
    assertEquals(0L, decodedCancel.get("KickTime"), "decoded cancel KickTime");

    boolean threw = false;
    try {
      WorldStatusBroadcastEncoder.encodeSetShutdownInfo(1, -1);
    } catch (IllegalArgumentException expected) {
      threw = true;
    }
    assertTrue(threw, "negative kickTimeSeconds must throw IllegalArgumentException");
  }

  private static void testWorldInfoWireParityAndDynamicMaintenance() {
    WorldStatusBroadcastEncoder.verifyWireParity();

    String worldName = "\u4e00\u533a \u5b8c\u7f8e\u4e16\u754c";
    String gateway = "127.0.0.1:39036";
    String status = "COMFORTABLE";
    byte[] legacy = WorldStatusPush.buildBody(worldName, gateway, status);
    Packet encodedDefault =
        WorldStatusBroadcastEncoder.encodeWorldInfo(
            WorldInfoSnapshot.defaultCompatible(worldName, gateway, status));
    assertTrue(
        Arrays.equals(legacy, encodedDefault.body()),
        "0xFF6D default bytes must match WorldStatusPush.buildBody exactly");

    WorldInfoSnapshot dynamicMaintenance =
        new WorldInfoSnapshot(
            1L,
            "world-1",
            worldName,
            gateway,
            "MAINTENANCE",
            1000L,
            128L,
            true,
            "https://cdn.example/banner.json",
            "https://cdn.example/error");
    Packet dynamicPacket = WorldStatusBroadcastEncoder.encodeWorldInfo(dynamicMaintenance);
    assertEquals(WorldStatusBroadcastEncoder.OP_WORLD_INFO, dynamicPacket.opcode(), "0xFF6D opcode");
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeS2c(WorldStatusBroadcastEncoder.OP_WORLD_INFO, dynamicPacket.body());
    assertEquals(1L, decoded.get("WorldNumber"), "WorldNumber");
    assertEquals("world-1", decoded.get("WorldId"), "WorldId");
    assertEquals(worldName, decoded.get("WorldName"), "WorldName");
    assertEquals(gateway, decoded.get("LoginServerAddress"), "LoginServerAddress");
    assertEquals("MAINTENANCE", decoded.get("WorldStatus"), "WorldStatus");
    assertEquals(1000L, decoded.get("TotalCapacity"), "TotalCapacity");
    assertEquals(128L, decoded.get("TotalPlayerCount"), "TotalPlayerCount");
    assertEquals(Boolean.TRUE, decoded.get("PlayerCreateDisabled"), "PlayerCreateDisabled");
    assertEquals("https://cdn.example/banner.json", decoded.get("BannerListUrl"), "BannerListUrl");
    assertEquals("https://cdn.example/error", decoded.get("ErrorReportUrl"), "ErrorReportUrl");
  }

  private static void testFull600sTieredSchedule() {
    MutableClock clock = new MutableClock(1_700_000_000_000L);
    DeterministicScheduler scheduler = new DeterministicScheduler(clock);
    List<Packet> sent = new ArrayList<>();
    AtomicInteger flushCount = new AtomicInteger();
    AtomicInteger readyCount = new AtomicInteger();

    WorldInfoSnapshot normalWorld =
        new WorldInfoSnapshot(
            1L, "w1", "一区 完美世界", "127.0.0.1:39036", "COMFORTABLE", 1000L, 128L, false, "", "");

    try (ShutdownCountdownCoordinator coordinator =
        new ShutdownCountdownCoordinator(
            Config.defaults(),
            clock,
            () -> normalWorld,
            packet -> {
              sent.add(packet);
              return 128;
            },
            ctx -> {
              flushCount.incrementAndGet();
              assertEquals(1L, ctx.generation(), "flush ctx generation");
              assertEquals("MAINTENANCE", ctx.worldInfo().worldStatus(), "flush ctx maintenance");
              return FlushResult.ok(12L, "flushed_ok");
            },
            readyCount::incrementAndGet,
            scheduler)) {

      OperationResult res = coordinator.scheduleShutdown(600, "计划维护", "superadmin");
      assertTrue(res.accepted() && !res.rejected(), "scheduleShutdown accepted");
      assertEquals(State.COUNTING_DOWN, res.state(), "state after schedule");
      assertEquals(1L, res.generation(), "generation=1");

      // Immediate broadcasts: 0xAD41(1, 600) + 0xFF6D(MAINTENANCE, createDisabled=true)
      assertEquals(2, sent.size(), "initial broadcast count");
      assertShutdownPacket(sent.get(0), 1L, 600L);
      assertWorldInfoPacket(sent.get(1), "MAINTENANCE", 1000L, 128L, true);

      // New WORLD_STATUS connections during countdown also see maintenance state
      Packet onConnectPacket = coordinator.currentWorldInfoPacket();
      assertWorldInfoPacket(onConnectPacket, "MAINTENANCE", 1000L, 128L, true);

      CoordinatorSnapshot snap = coordinator.snapshot();
      assertEquals(State.COUNTING_DOWN, snap.state(), "snapshot state");
      assertEquals(600, snap.remainingSeconds(), "snapshot remainingSeconds");
      assertEquals(300, snap.nextMilestoneSeconds(), "snapshot nextMilestoneSeconds");
      assertEquals("计划维护", snap.reason(), "snapshot reason");
      assertEquals("superadmin", snap.operator(), "snapshot operator");

      // Run through the entire 600s timeline deterministically
      scheduler.advanceTo(clock.millis() + 600_000L);

      List<Long> kickTimes = extractKickTimes(sent);
      assertEquals(
          List.of(600L, 300L, 60L, 30L, 10L),
          kickTimes,
          "600s schedule must emit exact tiered milestones");
      assertEquals(1, flushCount.get(), "PreShutdownFlushHook must run strictly once");
      assertEquals(1, readyCount.get(), "onShutdownReady must run strictly once");
      assertEquals(State.SHUTDOWN_READY, coordinator.snapshot().state(), "final state");
      assertTrue(coordinator.snapshot().lastFlushResult().success(), "flush succeeded");
    }
  }

  private static void testShort45sAndSubLeadWindowSchedules() {
    // Part A: 45s emergency schedule -> only 45, 30, 10
    MutableClock clock = new MutableClock(1_700_000_000_000L);
    DeterministicScheduler scheduler = new DeterministicScheduler(clock);
    List<Packet> sent = new ArrayList<>();
    AtomicInteger flushCount = new AtomicInteger();
    AtomicInteger readyCount = new AtomicInteger();
    WorldInfoSnapshot base =
        WorldInfoSnapshot.defaultCompatible("一区 完美世界", "127.0.0.1:39036", "COMFORTABLE");

    try (ShutdownCountdownCoordinator coordinator =
        new ShutdownCountdownCoordinator(
            Config.defaults(),
            clock,
            () -> base,
            packet -> {
              sent.add(packet);
              return 10;
            },
            ctx -> {
              flushCount.incrementAndGet();
              return FlushResult.ok(1L, "ok");
            },
            readyCount::incrementAndGet,
            scheduler)) {
      OperationResult res = coordinator.scheduleShutdown(45, "紧急热修", "gm01");
      assertTrue(res.accepted(), "45s schedule accepted");

      // Advance 39s: 30s (at t=15s) and 10s (at t=35s) fired, freeze (at t=40s) not yet fired
      scheduler.advanceTo(clock.millis() + 39_000L);
      assertEquals(List.of(45L, 30L, 10L), extractKickTimes(sent), "45s milestones");
      assertEquals(0, flushCount.get(), "freeze must not run before 40s");

      // Advance to 40s: freeze runs
      scheduler.advanceTo(clock.millis() + 1_000L);
      assertEquals(1, flushCount.get(), "freeze runs at 40s");
      assertEquals(1, readyCount.get(), "ready runs after freeze");
      assertEquals(State.SHUTDOWN_READY, coordinator.snapshot().state(), "state SHUTDOWN_READY");
    }

    // Part B: 3s ultra-short schedule (<= freezeLeadSeconds=5) -> freezes at t=3s (0s remaining)
    MutableClock clock2 = new MutableClock(1_700_000_000_000L);
    DeterministicScheduler scheduler2 = new DeterministicScheduler(clock2);
    List<Packet> sent2 = new ArrayList<>();
    AtomicInteger flushCount2 = new AtomicInteger();

    try (ShutdownCountdownCoordinator coordinator2 =
        new ShutdownCountdownCoordinator(
            Config.defaults(),
            clock2,
            () -> base,
            packet -> {
              sent2.add(packet);
              return 5;
            },
            ctx -> {
              flushCount2.incrementAndGet();
              return FlushResult.ok(1L, "ok");
            },
            () -> {},
            scheduler2)) {
      coordinator2.scheduleShutdown(3, "3s急停", "gm01");
      scheduler2.advanceTo(clock2.millis() + 2_000L);
      assertEquals(0, flushCount2.get(), "3s schedule must not freeze at t=2s");
      scheduler2.advanceTo(clock2.millis() + 1_000L);
      assertEquals(1, flushCount2.get(), "3s schedule freezes at t=3s (0s remaining)");
      assertEquals(List.of(3L), extractKickTimes(sent2), "3s emits only initial KickTime=3");
    }
  }

  private static void testExtendShutdownAndGhostTimerPrevention() {
    MutableClock clock = new MutableClock(1_700_000_000_000L);
    DeterministicScheduler scheduler = new DeterministicScheduler(clock);
    List<Packet> sent = new ArrayList<>();
    WorldInfoSnapshot base =
        WorldInfoSnapshot.defaultCompatible("一区 完美世界", "127.0.0.1:39036", "COMFORTABLE");

    try (ShutdownCountdownCoordinator coordinator =
        new ShutdownCountdownCoordinator(
            Config.defaults(),
            clock,
            () -> base,
            packet -> {
              sent.add(packet);
              return 50;
            },
            ctx -> FlushResult.ok(1L, "ok"),
            () -> {},
            scheduler)) {

      coordinator.scheduleShutdown(600, "初始维护", "admin");
      // Capture original scheduled tasks to attempt ghost firing later
      List<Runnable> gen1Runnables = scheduler.snapshotAllRunnables();

      // Advance 500s -> 300s milestone fired at t=300s; remaining is 100s (60/30/10 still pending)
      scheduler.advanceTo(clock.millis() + 500_000L);
      assertEquals(List.of(600L, 300L), extractKickTimes(sent), "before extend");

      sent.clear();
      OperationResult ext = coordinator.extendShutdown(300, "延期5分钟", "admin");
      assertTrue(ext.accepted() && !ext.idempotent(), "extend accepted");
      assertEquals(2L, ext.generation(), "generation incremented to 2");

      // Idempotent duplicate extend at identical timestamp produces zero extra packets
      OperationResult dupExt = coordinator.extendShutdown(300, "延期5分钟", "admin");
      assertTrue(dupExt.accepted() && dupExt.idempotent(), "duplicate extend is idempotent");
      assertEquals(0, dupExt.deliveredPackets(), "duplicate extend sends no packets");

      // Force-invoke all old generation-1 runnables to prove generation guard blocks ghost frames
      for (Runnable ghost : gen1Runnables) {
        ghost.run();
      }
      assertEquals(List.of(300L), extractKickTimes(sent), "zero ghost frames from gen1");

      // Advance full 300s on new schedule -> 300, 60, 30, 10
      scheduler.advanceTo(clock.millis() + 300_000L);
      assertEquals(
          List.of(300L, 60L, 30L, 10L),
          extractKickTimes(sent),
          "extended schedule emits 300, 60, 30, 10");
      assertEquals(State.SHUTDOWN_READY, coordinator.snapshot().state(), "final state after extend");
    }
  }

  private static void testCancelIdempotencyAndRejectAfterFreeze() throws Exception {
    MutableClock clock = new MutableClock(1_700_000_000_000L);
    DeterministicScheduler scheduler = new DeterministicScheduler(clock);
    List<Packet> sent = new ArrayList<>();
    WorldInfoSnapshot base =
        new WorldInfoSnapshot(
            1L, "w1", "一区 完美世界", "127.0.0.1:39036", "COMFORTABLE", 800L, 64L, false, "", "");

    try (ShutdownCountdownCoordinator coordinator =
        new ShutdownCountdownCoordinator(
            Config.defaults(),
            clock,
            () -> base,
            packet -> {
              sent.add(packet);
              return 64;
            },
            ctx -> FlushResult.ok(1L, "ok"),
            () -> {},
            scheduler)) {

      // Cancel while IDLE -> idempotent no-op
      OperationResult idleCancel = coordinator.cancelShutdown("误触", "admin");
      assertTrue(idleCancel.accepted() && idleCancel.idempotent() && idleCancel.alreadyIdle(), "idle cancel");
      assertEquals(0, sent.size(), "idle cancel emits no packets");

      // Schedule then cancel mid-countdown
      coordinator.scheduleShutdown(600, "维护", "admin");
      sent.clear();

      OperationResult cancelled = coordinator.cancelShutdown("取消维护", "admin");
      assertTrue(cancelled.accepted() && !cancelled.idempotent() && !cancelled.rejected(), "cancel accepted");
      assertEquals(State.IDLE, cancelled.state(), "returned to IDLE");
      assertEquals(2, sent.size(), "cancel emits 0xAD41(0,0) + restored 0xFF6D");
      assertShutdownPacket(sent.get(0), 0L, 0L);
      assertWorldInfoPacket(sent.get(1), "COMFORTABLE", 800L, 64L, false);

      // Second cancel is idempotent with zero duplicate broadcasts
      sent.clear();
      OperationResult secondCancel = coordinator.cancelShutdown("重复取消", "admin");
      assertTrue(
          secondCancel.accepted() && secondCancel.idempotent() && secondCancel.alreadyIdle(),
          "second cancel idempotent");
      assertEquals(0, sent.size(), "second cancel emits no packets");

      // Advance past original deadline: no timers fire
      scheduler.advanceTo(clock.millis() + 700_000L);
      assertEquals(0, sent.size(), "no ghost frames after cancel");
      assertEquals(State.IDLE, coordinator.snapshot().state(), "remains IDLE");
    }

    // Verify cancel is rejected both DURING FREEZING_AND_FLUSHING and AFTER SHUTDOWN_READY
    MutableClock clock2 = new MutableClock(1_700_000_000_000L);
    DeterministicScheduler scheduler2 = new DeterministicScheduler(clock2);
    CountDownLatch flushEntered = new CountDownLatch(1);
    CountDownLatch allowFlushFinish = new CountDownLatch(1);
    AtomicReference<OperationResult> midFreezeCancelResult = new AtomicReference<>();

    try (ShutdownCountdownCoordinator coordinator2 =
        new ShutdownCountdownCoordinator(
            Config.defaults(),
            clock2,
            () -> base,
            packet -> 1,
            ctx -> {
              flushEntered.countDown();
              allowFlushFinish.await(5, TimeUnit.SECONDS);
              return FlushResult.ok(5L, "flushed");
            },
            () -> {},
            scheduler2)) {
      coordinator2.scheduleShutdown(10, "急停", "admin");

      Thread triggerThread =
          new Thread(() -> scheduler2.advanceTo(clock2.millis() + 10_000L), "trigger-freeze");
      triggerThread.start();

      assertTrue(flushEntered.await(5, TimeUnit.SECONDS), "flush hook entered");
      assertEquals(
          State.FREEZING_AND_FLUSHING,
          coordinator2.snapshot().state(),
          "state is FREEZING_AND_FLUSHING");

      // Cancel while FREEZING_AND_FLUSHING must immediately be rejected (lock not held by flush!)
      midFreezeCancelResult.set(coordinator2.cancelShutdown("晚了", "admin"));
      assertTrue(midFreezeCancelResult.get().rejected(), "cancel rejected during freezing");
      assertEquals(
          "CANCEL_REJECTED_FREEZING_OR_READY",
          midFreezeCancelResult.get().code(),
          "reject code during freezing");

      allowFlushFinish.countDown();
      triggerThread.join(5000);
      assertEquals(State.SHUTDOWN_READY, coordinator2.snapshot().state(), "state SHUTDOWN_READY");

      OperationResult afterReadyCancel = coordinator2.cancelShutdown("太晚了", "admin");
      assertTrue(afterReadyCancel.rejected(), "cancel rejected in SHUTDOWN_READY");
    }
  }

  private static void testFlushHookExceptionIsolationTimeoutAndClose() {
    WorldInfoSnapshot base =
        WorldInfoSnapshot.defaultCompatible("一区 完美世界", "127.0.0.1:39036", "COMFORTABLE");

    // 1) Throwing PreShutdownFlushHook is caught & recorded, state still reaches SHUTDOWN_READY
    MutableClock clock1 = new MutableClock(1_700_000_000_000L);
    DeterministicScheduler scheduler1 = new DeterministicScheduler(clock1);
    AtomicInteger ready1 = new AtomicInteger();
    try (ShutdownCountdownCoordinator c1 =
        new ShutdownCountdownCoordinator(
            Config.defaults(),
            clock1,
            () -> base,
            packet -> 1,
            ctx -> {
              throw new RuntimeException("simulated_db_flush_failure");
            },
            ready1::incrementAndGet,
            scheduler1)) {
      c1.scheduleShutdown(10, "测试异常隔离", "admin");
      scheduler1.advanceTo(clock1.millis() + 10_000L);
      assertEquals(State.SHUTDOWN_READY, c1.snapshot().state(), "reaches SHUTDOWN_READY on error");
      assertEquals(1, ready1.get(), "onShutdownReady still invoked on flush error");
      FlushResult flushResult = c1.snapshot().lastFlushResult();
      assertTrue(flushResult != null && !flushResult.success(), "flush failure recorded");
      assertTrue(
          flushResult.detail().contains("simulated_db_flush_failure"),
          "flush failure detail preserved");
    }

    // 2) Timeout protection on hanging PreShutdownFlushHook
    MutableClock clock2 = new MutableClock(1_700_000_000_000L);
    DeterministicScheduler scheduler2 = new DeterministicScheduler(clock2);
    AtomicInteger ready2 = new AtomicInteger();
    Config shortTimeoutConfig =
        new Config(ShutdownCountdownCoordinator.DEFAULT_MILESTONES_SEC, 5, 100L, 1, "MAINTENANCE");
    try (ShutdownCountdownCoordinator c2 =
        new ShutdownCountdownCoordinator(
            shortTimeoutConfig,
            clock2,
            () -> base,
            packet -> 1,
            ctx -> {
              Thread.sleep(5_000L);
              return FlushResult.ok(5000L, "never");
            },
            ready2::incrementAndGet,
            scheduler2)) {
      c2.scheduleShutdown(10, "测试超时保护", "admin");
      scheduler2.advanceTo(clock2.millis() + 10_000L);
      assertEquals(State.SHUTDOWN_READY, c2.snapshot().state(), "reaches SHUTDOWN_READY on timeout");
      assertEquals(1, ready2.get(), "onShutdownReady still invoked on flush timeout");
      FlushResult flushResult = c2.snapshot().lastFlushResult();
      assertTrue(
          flushResult != null && !flushResult.success() && flushResult.detail().contains("timeout"),
          "flush timeout recorded");
    }

    // 3) close() does not shut down an externally injected ScheduledExecutorService
    ScheduledExecutorService externalExec = Executors.newSingleThreadScheduledExecutor();
    try {
      ShutdownCountdownCoordinator c3 =
          new ShutdownCountdownCoordinator(
              Config.defaults(),
              Clock.systemUTC(),
              () -> base,
              packet -> 1,
              ctx -> FlushResult.ok(0L, "ok"),
              () -> {},
              externalExec);
      c3.scheduleShutdown(600, "外部调度器测试", "admin");
      c3.close();
      assertTrue(!externalExec.isShutdown(), "close() must not shut down external executor");
      OperationResult afterClose = c3.scheduleShutdown(60, "关闭后调用", "admin");
      assertTrue(afterClose.rejected(), "operations after close() must be rejected");
    } finally {
      externalExec.shutdownNow();
    }
  }

  private static void testBroadcastExecutesOutsideLock() throws Exception {
    MutableClock clock = new MutableClock(1_700_000_000_000L);
    DeterministicScheduler scheduler = new DeterministicScheduler(clock);
    WorldInfoSnapshot base =
        WorldInfoSnapshot.defaultCompatible("一区 完美世界", "127.0.0.1:39036", "COMFORTABLE");
    AtomicReference<ShutdownCountdownCoordinator> coordRef = new AtomicReference<>();
    AtomicInteger broadcastChecks = new AtomicInteger();

    try (ShutdownCountdownCoordinator coordinator =
        new ShutdownCountdownCoordinator(
            Config.defaults(),
            clock,
            () -> base,
            packet -> {
              // If lock were held during broadcast, another thread calling snapshot() would block.
              ShutdownCountdownCoordinator current = coordRef.get();
              AtomicBoolean snapshotCompleted = new AtomicBoolean(false);
              CountDownLatch done = new CountDownLatch(1);
              Thread probe =
                  new Thread(
                      () -> {
                        current.snapshot();
                        snapshotCompleted.set(true);
                        done.countDown();
                      },
                      "l019-lock-probe");
              probe.start();
              try {
                assertTrue(
                    done.await(2, TimeUnit.SECONDS) && snapshotCompleted.get(),
                    "snapshot() from another thread must not block during broadcast");
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted during lock probe", interrupted);
              }
              broadcastChecks.incrementAndGet();
              return 1;
            },
            ctx -> FlushResult.ok(0L, "ok"),
            () -> {},
            scheduler)) {
      coordRef.set(coordinator);
      // 1) scheduleShutdown (2 packets)
      coordinator.scheduleShutdown(600, "lock-check", "admin");
      // 2) onMilestoneTick at 300s (1 packet)
      scheduler.advanceTo(clock.millis() + 300_000L);
      // 3) extendShutdown (1 packet)
      coordinator.extendShutdown(400, "lock-check-extend", "admin");
      // 4) cancelShutdown (2 packets)
      coordinator.cancelShutdown("lock-check-cancel", "admin");
      assertEquals(6, broadcastChecks.get(), "all 6 broadcasts verified lock-free");
    }
  }

  private static List<Long> extractKickTimes(List<Packet> packets) {
    List<Long> kickTimes = new ArrayList<>();
    for (Packet packet : packets) {
      if (packet.opcode() == WorldStatusBroadcastEncoder.OP_SET_SHUTDOWN_INFO) {
        Map<String, Object> decoded =
            P12BinaryWireCodec.decodeS2c(
                WorldStatusBroadcastEncoder.OP_SET_SHUTDOWN_INFO, packet.body());
        kickTimes.add((Long) decoded.get("KickTime"));
      }
    }
    return kickTimes;
  }

  private static void assertShutdownPacket(Packet packet, long expectedFlag, long expectedKickTime) {
    assertEquals(WorldStatusBroadcastEncoder.OP_SET_SHUTDOWN_INFO, packet.opcode(), "opcode 0xAD41");
    assertEquals(8, packet.bodyLength(), "0xAD41 body len");
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeS2c(
            WorldStatusBroadcastEncoder.OP_SET_SHUTDOWN_INFO, packet.body());
    assertEquals(expectedFlag, decoded.get("Shutdown"), "0xAD41 Shutdown");
    assertEquals(expectedKickTime, decoded.get("KickTime"), "0xAD41 KickTime");
  }

  private static void assertWorldInfoPacket(
      Packet packet,
      String expectedStatus,
      long expectedCapacity,
      long expectedPlayers,
      boolean expectedCreateDisabled) {
    assertEquals(WorldStatusBroadcastEncoder.OP_WORLD_INFO, packet.opcode(), "opcode 0xFF6D");
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeS2c(WorldStatusBroadcastEncoder.OP_WORLD_INFO, packet.body());
    assertEquals(expectedStatus, decoded.get("WorldStatus"), "0xFF6D WorldStatus");
    assertEquals(expectedCapacity, decoded.get("TotalCapacity"), "0xFF6D TotalCapacity");
    assertEquals(expectedPlayers, decoded.get("TotalPlayerCount"), "0xFF6D TotalPlayerCount");
    assertEquals(
        expectedCreateDisabled,
        decoded.get("PlayerCreateDisabled"),
        "0xFF6D PlayerCreateDisabled");
  }

  private static void assertEquals(Object expected, Object actual, String message) {
    if (!java.util.Objects.equals(expected, actual)) {
      throw new AssertionError(message + " | expected=" + expected + " actual=" + actual);
    }
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }

  private static final class MutableClock extends Clock {
    private long epochMillis;

    MutableClock(long initialEpochMillis) {
      this.epochMillis = initialEpochMillis;
    }

    void setMillis(long newEpochMillis) {
      this.epochMillis = newEpochMillis;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochMilli(epochMillis);
    }

    @Override
    public long millis() {
      return epochMillis;
    }
  }

  private static final class DeterministicScheduler implements DelayScheduler {
    private final MutableClock clock;
    private long sequence = 0L;
    private final PriorityQueue<Entry> queue =
        new PriorityQueue<>(
            Comparator.comparingLong((Entry e) -> e.runAtMillis)
                .thenComparingLong(e -> e.seq));

    DeterministicScheduler(MutableClock clock) {
      this.clock = clock;
    }

    @Override
    public ScheduledTask schedule(long delayMillis, Runnable task) {
      Entry entry = new Entry(clock.millis() + Math.max(0L, delayMillis), ++sequence, task);
      queue.add(entry);
      return entry;
    }

    List<Runnable> snapshotAllRunnables() {
      List<Runnable> list = new ArrayList<>();
      for (Entry entry : queue) {
        list.add(entry.task);
      }
      return list;
    }

    void advanceTo(long targetEpochMillis) {
      while (!queue.isEmpty() && queue.peek().runAtMillis <= targetEpochMillis) {
        Entry next = queue.poll();
        if (next.cancelled.get()) {
          continue;
        }
        clock.setMillis(next.runAtMillis);
        next.task.run();
      }
      if (clock.millis() < targetEpochMillis) {
        clock.setMillis(targetEpochMillis);
      }
    }

    private static final class Entry implements ScheduledTask {
      final long runAtMillis;
      final long seq;
      final Runnable task;
      final AtomicBoolean cancelled = new AtomicBoolean(false);

      Entry(long runAtMillis, long seq, Runnable task) {
        this.runAtMillis = runAtMillis;
        this.seq = seq;
        this.task = task;
      }

      @Override
      public void cancel() {
        cancelled.set(true);
      }

      @Override
      public boolean isCancelled() {
        return cancelled.get();
      }
    }
  }
}
