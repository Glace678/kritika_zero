/* 【模块职责】验证 L021 隐藏波次 6 项 S2C 逐字节回环编解码、提前 3 秒预警时序与多段命中幂等防重入。
 * 【上游入口与下游输出】独立运行于 JVM 命令行，直接调用 StageDynamicEventPushCodec_PR861、HiddenWaveWarningScheduler 与 P12BinaryWireCodec。
 * 【线程模型与不变量】使用可控虚拟单调时钟与 10 线程并发压测，不写数据库、不触碰存量共享模块。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行前先用 server-source/build.py 编译主包，再用 javac/java 执行本类 main。
 */

package org.jfzr.expansion;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.expansion.l021.HiddenWaveWarningScheduler;
import org.jfzr.expansion.l021.HiddenWaveWarningScheduler.CancelHandle;
import org.jfzr.expansion.l021.HiddenWaveWarningScheduler.ScheduleResult;
import org.jfzr.expansion.l021.HiddenWaveWarningScheduler.WaveSlotKey;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec_PR861;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec_PR861.CompressedPopStageInfos;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec_PR861.CreateNpcSpec;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec_PR861.IntrusionNotice;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec_PR861.MonsterWaveInfo;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec_PR861.PopStageSchedule;
import org.jfzr.expansion.l021.StageDynamicEventPushCodec_PR861.SummonNpcByItem;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;

public final class L021HiddenWavePushTest {
  private static final long SEC = 1_000_000_000L;

  private L021HiddenWavePushTest() {}

  public static void main(String[] args) throws Exception {
    verifyAllSixS2cCodecs();
    verifyNonEmptyContainerRoundTrips();
    verifyThreeSecondAdvanceWarning();
    verifyShortDelayImmediateWarning();
    verifyZeroDelayWarningBeforeSpawn();
    verifyTenHitSingleFrameIdempotency();
    verifyRoomIsolationAndCancellation();
    verifyRoomRetirementGatePendingWarningAndBoundedEviction();
    System.out.println("L021HiddenWavePushTest: ALL PASS (8 suites)");
  }

  private static void verifyAllSixS2cCodecs() {
    verifyWaveAndPopCodecs();
    verifySummonIntrusionAndNpcCodecs();
  }

  private static void verifyWaveAndPopCodecs() {
    Packet wavePacket =
        StageDynamicEventPushCodec_PR861.encodeSyncMonsterWaveInfo(
            new MonsterWaveInfo(9800L, 4200L, 133800000000000000L));
    assertEq(StageDynamicEventPushCodec_PR861.OP_SYNC_MONSTER_WAVE_INFO, wavePacket.opcode(), "0x08F3 op");
    Map<String, Object> waveDecoded =
        P12BinaryWireCodec.decodeS2c(wavePacket.opcode(), wavePacket.body());
    assertEq(9800L, waveDecoded.get("TopPoint"), "0x08F3 TopPoint");
    assertEq(4200L, waveDecoded.get("LastPoint"), "0x08F3 LastPoint");
    assertEq(133800000000000000L, waveDecoded.get("LastPlayedDate"), "0x08F3 LastPlayedDate");

    Packet schedulePacket =
        StageDynamicEventPushCodec_PR861.encodePopStageSchedule(PopStageSchedule.empty());
    assertEq(StageDynamicEventPushCodec_PR861.OP_POP_STAGE_SCHEDULE, schedulePacket.opcode(), "0x761C op");
    Map<String, Object> scheduleDecoded =
        P12BinaryWireCodec.decodeS2c(schedulePacket.opcode(), schedulePacket.body());
    assertEq(0L, scheduleDecoded.get("StartPopStageList"), "0x761C StartPopStageList");
    assertEq(0L, scheduleDecoded.get("EndPopStageList"), "0x761C EndPopStageList");

    byte[] props = new byte[] {0x5D, 0x00, 0x40, 0x00, 0x00};
    Packet popInfosPacket =
        StageDynamicEventPushCodec_PR861.encodeSetPopStageInfos(
            new CompressedPopStageInfos(new byte[0], 0, 128, props));
    assertEq(StageDynamicEventPushCodec_PR861.OP_SET_POP_STAGE_INFOS, popInfosPacket.opcode(), "0x7EAE op");
    Map<String, Object> popDecoded =
        P12BinaryWireCodec.decodeS2c(popInfosPacket.opcode(), popInfosPacket.body());
    assertEq("53112:39913", popDecoded.get("CompressedSetPopStageInfos"), "0x7EAE struct_hdr");
    assertEq(0L, popDecoded.get("Buffer"), "0x7EAE Buffer");
    assertEq(0L, popDecoded.get("CompressSize"), "0x7EAE CompressSize");
    assertEq(128L, popDecoded.get("UncompressSize"), "0x7EAE UncompressSize");
    assertEq(0x5D, popDecoded.get("Propertices0"), "0x7EAE Propertices0");
    assertEq(0x40, popDecoded.get("Propertices2"), "0x7EAE Propertices2");
  }

  private static void verifySummonIntrusionAndNpcCodecs() {
    Packet summonPacket =
        StageDynamicEventPushCodec_PR861.encodeSummonNpcByItem(
            new SummonNpcByItem(0, 3L, 2L, "HeroAlice", "HiddenBoss_L021"));
    assertEq(StageDynamicEventPushCodec_PR861.OP_SUMMON_NPC_BY_ITEM, summonPacket.opcode(), "0xD66C op");
    Map<String, Object> summonDecoded =
        P12BinaryWireCodec.decodeS2c(summonPacket.opcode(), summonPacket.body());
    assertEq(0L, summonDecoded.get("Result"), "0xD66C Result");
    assertEq(3L, summonDecoded.get("RemainingChallengeCount"), "0xD66C RemainingChallengeCount");
    assertEq(2L, summonDecoded.get("NpcSummonStageReviveLimitCount"), "0xD66C ReviveLimit");
    assertEq("HeroAlice", summonDecoded.get("PlayerId"), "0xD66C PlayerId");
    assertEq("HiddenBoss_L021", summonDecoded.get("NpcId"), "0xD66C NpcId");

    Packet intrusionPacket =
        StageDynamicEventPushCodec_PR861.encodeNotifyIntrusion(new IntrusionNotice(0x20260417));
    assertEq(StageDynamicEventPushCodec_PR861.OP_NOTIFY_INTRUSION, intrusionPacket.opcode(), "0x1DFB op");
    Map<String, Object> intrusionDecoded =
        P12BinaryWireCodec.decodeS2c(intrusionPacket.opcode(), intrusionPacket.body());
    assertEq(0x20260417L, intrusionDecoded.get("IntrusionIdHash"), "0x1DFB IntrusionIdHash");

    Packet npcPacket =
        StageDynamicEventPushCodec_PR861.encodeCreateNpc(
            new CreateNpcSpec(
                "HiddenBoss_L021", "TEAM_MONSTER", "Idle", "LOC_HIDDEN_01",
                7001, 1001, 50000L, 50000L, 65, 12.5F, -8.25F, true));
    assertEq(StageDynamicEventPushCodec_PR861.OP_CREATE_NPC, npcPacket.opcode(), "0x6D54 op");
    Map<String, Object> npcDecoded =
        P12BinaryWireCodec.decodeS2c(npcPacket.opcode(), npcPacket.body());
    assertEq("HiddenBoss_L021", npcDecoded.get("NpcId"), "0x6D54 NpcId");
    assertEq(7001L, npcDecoded.get("Serial"), "0x6D54 Serial");
    assertEq(50000L, npcDecoded.get("Hp"), "0x6D54 Hp");
    assertEq(Boolean.TRUE, npcDecoded.get("IsIntrusionNpcDropItem"), "0x6D54 IntrusionDrop");
  }

  private static void verifyNonEmptyContainerRoundTrips() {
    List<Map.Entry<byte[], byte[]>> starts =
        List.of(Map.entry(new byte[] {1, 0, 0, 0}, new byte[] {10, 0, 0, 0}));
    List<Map.Entry<byte[], byte[]>> ends =
        List.of(Map.entry(new byte[] {2, 0, 0, 0}, new byte[] {20, 0, 0, 0}));
    Packet schedulePacket =
        StageDynamicEventPushCodec_PR861.encodePopStageSchedule(
            new PopStageSchedule(
                ContainerPayload.mapOf(starts), ContainerPayload.mapOf(ends)));
    PopStageSchedule decodedSchedule =
        StageDynamicEventPushCodec_PR861.decodePopStageSchedule(
            schedulePacket.body(), 4, 4, false, false);
    assertEq(1, decodedSchedule.startPopStageList().mapEntries().size(), "0x761C start size");
    assertTrue(
        Arrays.equals(
            new byte[] {10, 0, 0, 0},
            decodedSchedule.startPopStageList().mapEntries().get(0).getValue()),
        "0x761C start value bytes");
    assertEq(1, decodedSchedule.endPopStageList().mapEntries().size(), "0x761C end size");

    byte[] compressed = new byte[] {0x00, 0x1A, (byte) 0xFE, 0x7F, 0x42};
    byte[] props = new byte[] {0x5D, 0x00, 0x40, 0x00, 0x01};
    Packet popPacket =
        StageDynamicEventPushCodec_PR861.encodeSetPopStageInfos(
            new CompressedPopStageInfos(compressed, compressed.length, 512, props));
    CompressedPopStageInfos decodedPop =
        StageDynamicEventPushCodec_PR861.decodeSetPopStageInfos(popPacket.body());
    assertTrue(Arrays.equals(compressed, decodedPop.buffer()), "0x7EAE buffer bytes");
    assertEq(compressed.length, decodedPop.compressSize(), "0x7EAE compressSize");
    assertEq(512, decodedPop.uncompressSize(), "0x7EAE uncompressSize");
    assertTrue(Arrays.equals(props, decodedPop.properties()), "0x7EAE properties bytes");
  }

  private static void verifyThreeSecondAdvanceWarning() {
    VirtualClockScheduler clock = new VirtualClockScheduler(10_000L * SEC);
    HiddenWaveWarningScheduler scheduler =
        new HiddenWaveWarningScheduler(clock, clock::nowNanos);
    List<String> timeline = new ArrayList<>();
    WaveSlotKey slot = new WaveSlotKey("room-101", 1L, "hidden_wave_A");

    ScheduleResult result =
        scheduler.scheduleHiddenWave(
            slot,
            5L * SEC,
            () -> timeline.add("WARN@" + clock.nowNanos() + ":0x08F3"),
            () -> timeline.add("SPAWN@" + clock.nowNanos() + ":0x6D54"));

    assertTrue(result.accepted(), "5s delayed wave should be accepted");
    assertEq(10_002L * SEC, result.handle().warningAtNanos(), "warningAt = spawnAt - 3s");
    assertEq(10_005L * SEC, result.handle().spawnAtNanos(), "spawnAt = now + 5s");

    clock.advanceTo(10_001L * SEC + 999_999_999L);
    assertEq(0, timeline.size(), "no frame before T-3s");

    clock.advanceTo(10_002L * SEC);
    assertEq(1, timeline.size(), "warning frame pushed at T-3s");
    assertEq("WARN@" + (10_002L * SEC) + ":0x08F3", timeline.get(0), "warning event");

    clock.advanceTo(10_004L * SEC + 999_999_999L);
    assertEq(1, timeline.size(), "no spawn before T");

    clock.advanceTo(10_005L * SEC);
    assertEq(2, timeline.size(), "spawn frame pushed at T");
    assertEq("SPAWN@" + (10_005L * SEC) + ":0x6D54", timeline.get(1), "spawn event");
    assertEq(0, scheduler.activeTaskCount("room-101"), "active task cleaned up after spawn");
  }

  private static void verifyShortDelayImmediateWarning() {
    VirtualClockScheduler clock = new VirtualClockScheduler(20_000L * SEC);
    HiddenWaveWarningScheduler scheduler =
        new HiddenWaveWarningScheduler(clock, clock::nowNanos);
    List<Integer> emittedOpcodes = new ArrayList<>();
    WaveSlotKey slot = new WaveSlotKey("room-202", 2L, "intrusion_fast");

    ScheduleResult result =
        scheduler.scheduleHiddenWave(
            slot,
            1_200_000_000L,
            () -> emittedOpcodes.add(StageDynamicEventPushCodec_PR861.OP_NOTIFY_INTRUSION),
            () -> emittedOpcodes.add(StageDynamicEventPushCodec_PR861.OP_CREATE_NPC));

    assertTrue(result.accepted(), "short-delay wave accepted");
    assertEq(20_000L * SEC, result.handle().warningAtNanos(), "delay < 3s warns immediately");
    assertEq(1, emittedOpcodes.size(), "immediate warning emitted at t=0");
    assertEq(StageDynamicEventPushCodec_PR861.OP_NOTIFY_INTRUSION, emittedOpcodes.get(0), "warn opcode");

    clock.advanceTo(20_001L * SEC + 200_000_000L);
    assertEq(2, emittedOpcodes.size(), "spawn emitted after 1.2s");
    assertEq(StageDynamicEventPushCodec_PR861.OP_CREATE_NPC, emittedOpcodes.get(1), "spawn opcode");
  }

  private static void verifyZeroDelayWarningBeforeSpawn() {
    VirtualClockScheduler clock = new VirtualClockScheduler(30_000L * SEC);
    HiddenWaveWarningScheduler scheduler =
        new HiddenWaveWarningScheduler(clock, clock::nowNanos);
    List<Integer> order = new ArrayList<>();

    ScheduleResult result =
        scheduler.scheduleHiddenWave(
            new WaveSlotKey("room-303", 1L, "zero_delay_slot"),
            0L,
            () -> order.add(StageDynamicEventPushCodec_PR861.OP_POP_STAGE_SCHEDULE),
            () -> order.add(StageDynamicEventPushCodec_PR861.OP_CREATE_NPC));

    assertTrue(result.accepted(), "zero-delay wave accepted");
    assertEq(
        List.of(
            StageDynamicEventPushCodec_PR861.OP_POP_STAGE_SCHEDULE,
            StageDynamicEventPushCodec_PR861.OP_CREATE_NPC),
        order,
        "warning strictly precedes 0x6D54 even at delay=0");
  }

  private static void verifyTenHitSingleFrameIdempotency() throws Exception {
    VirtualClockScheduler clock = new VirtualClockScheduler(40_000L * SEC);
    HiddenWaveWarningScheduler scheduler =
        new HiddenWaveWarningScheduler(clock, clock::nowNanos);
    WaveSlotKey slot = new WaveSlotKey("room-burst", 7L, "hidden_boss_slot");
    AtomicInteger warningCount = new AtomicInteger();
    AtomicInteger spawnCount = new AtomicInteger();
    AtomicInteger acceptedCount = new AtomicInteger();

    int burstHits = 10;
    CountDownLatch startGate = new CountDownLatch(1);
    CountDownLatch doneGate = new CountDownLatch(burstHits);
    ExecutorService pool = Executors.newFixedThreadPool(burstHits);
    List<Throwable> errors = new CopyOnWriteArrayList<>();

    for (int index = 0; index < burstHits; index++) {
      pool.submit(
          () -> {
            try {
              startGate.await();
              ScheduleResult res =
                  scheduler.scheduleHiddenWave(
                      slot,
                      4L * SEC,
                      warningCount::incrementAndGet,
                      spawnCount::incrementAndGet);
              if (res.accepted()) {
                acceptedCount.incrementAndGet();
              }
            } catch (Throwable failure) {
              errors.add(failure);
            } finally {
              doneGate.countDown();
            }
          });
    }
    startGate.countDown();
    assertTrue(doneGate.await(5, TimeUnit.SECONDS), "10-hit burst completed within 5s");
    pool.shutdownNow();
    assertEq(0, errors.size(), "no concurrency errors during 10-hit burst");
    assertEq(1, acceptedCount.get(), "exactly 1 of 10 concurrent hits claims the slot");

    clock.advanceTo(40_001L * SEC);
    assertEq(1, warningCount.get(), "exactly 1 warning emitted for 10-hit burst");
    assertEq(0, spawnCount.get(), "no spawn before 4s");

    clock.advanceTo(40_004L * SEC);
    assertEq(1, warningCount.get(), "still 1 warning (0 duplicates)");
    assertEq(1, spawnCount.get(), "exactly 1 spawn (0 duplicates)");
  }

  private static void verifyRoomIsolationAndCancellation() {
    VirtualClockScheduler clock = new VirtualClockScheduler(50_000L * SEC);
    HiddenWaveWarningScheduler scheduler =
        new HiddenWaveWarningScheduler(clock, clock::nowNanos);
    AtomicInteger room1Events = new AtomicInteger();
    AtomicInteger room2Events = new AtomicInteger();

    ScheduleResult r1 =
        scheduler.scheduleHiddenWave(
            new WaveSlotKey("room-A", 1L, "slot-1"),
            5L * SEC,
            room1Events::incrementAndGet,
            room1Events::incrementAndGet);
    ScheduleResult r1NextEpoch =
        scheduler.scheduleHiddenWave(
            new WaveSlotKey("room-A", 2L, "slot-1"),
            5L * SEC,
            room1Events::incrementAndGet,
            room1Events::incrementAndGet);
    ScheduleResult r2 =
        scheduler.scheduleHiddenWave(
            new WaveSlotKey("room-B", 1L, "slot-1"),
            5L * SEC,
            room2Events::incrementAndGet,
            room2Events::incrementAndGet);

    assertTrue(r1.accepted() && r1NextEpoch.accepted() && r2.accepted(), "isolated slots accepted");
    assertEq(2, scheduler.cancelRoom("room-A"), "cancelRoom cancels all pending tasks for room-A");

    clock.advanceTo(50_010L * SEC);
    assertEq(0, room1Events.get(), "cancelled room-A emits neither warning nor spawn");
    assertEq(2, room2Events.get(), "uncancelled room-B emits warning and spawn");

    scheduler.clearRoom("room-A");
    assertTrue(!scheduler.isSlotClaimed(r1.handle().slotKey()), "clearRoom releases claimed slots");
  }

  private static void verifyRoomRetirementGatePendingWarningAndBoundedEviction() {
    VirtualClockScheduler clock = new VirtualClockScheduler(60_000L * SEC);
    HiddenWaveWarningScheduler scheduler =
        new HiddenWaveWarningScheduler(clock, clock::nowNanos, 4);
    AtomicInteger retiredEvents = new AtomicInteger();

    WaveSlotKey slot = new WaveSlotKey("room-retire", 3L, "hidden_slot");
    ScheduleResult initial =
        scheduler.scheduleHiddenWave(
            slot,
            5L * SEC,
            retiredEvents::incrementAndGet,
            retiredEvents::incrementAndGet);
    assertTrue(initial.accepted(), "initial wave before retirement must be accepted");

    HiddenWaveWarningScheduler.PendingWarning pending = scheduler.pendingWarning("room-retire");
    assertTrue(pending != null, "pendingWarning must be recorded while wave is pending");
    assertEq(3L, pending.waveIndex(), "pendingWarning waveIndex");
    assertEq(60_005L * SEC, pending.spawnAtNanos(), "pendingWarning spawnAtNanos");

    assertEq(1, scheduler.retireRoom("room-retire"), "retireRoom cancels pending task");
    assertTrue(scheduler.isRoomRetired("room-retire"), "room-retire must be marked retired");
    assertTrue(!scheduler.isSlotClaimed(slot), "retireRoom must release claimedSlots");
    assertTrue(scheduler.pendingWarning("room-retire") == null, "retireRoom must clear pendingWarning");

    WaveSlotKey lateSlot = new WaveSlotKey("room-retire", 4L, "late_hit_slot");
    ScheduleResult late =
        scheduler.scheduleHiddenWave(
            lateSlot,
            4L * SEC,
            retiredEvents::incrementAndGet,
            retiredEvents::incrementAndGet);
    assertTrue(!late.accepted(), "late scheduleHiddenWave after retireRoom must be rejected");
    assertTrue(late.handle() == null, "rejected schedule must return null handle");
    assertTrue(!scheduler.isSlotClaimed(lateSlot), "rejected late slot must not be claimed");

    clock.advanceTo(60_020L * SEC);
    assertEq(0, retiredEvents.get(), "retired room must execute zero callbacks");

    // Verify pendingWarning clears automatically after normal spawn.
    WaveSlotKey normalSlot = new WaveSlotKey("room-live", 2L, "live_slot");
    ScheduleResult liveRes =
        scheduler.scheduleHiddenWave(normalSlot, 4L * SEC, () -> {}, () -> {});
    assertTrue(liveRes.accepted(), "live room wave accepted");
    assertTrue(scheduler.pendingWarning("room-live") != null, "live pendingWarning present");
    clock.advanceTo(60_025L * SEC);
    assertTrue(scheduler.pendingWarning("room-live") == null, "pendingWarning cleared on spawn");

    // Verify bounded retired room eviction (maxRetiredRooms = 4).
    for (int i = 1; i <= 6; i++) {
      scheduler.retireRoom("evict-" + i);
    }
    assertEq(4, scheduler.retiredRoomCount(), "retiredRooms must stay bounded at maxRetiredRooms");
    assertTrue(scheduler.isRoomRetired("evict-6"), "most recent retired room must remain tracked");
    assertTrue(!scheduler.isRoomRetired("evict-1"), "oldest retired room must be evicted");
  }

  private static void assertEq(Object expected, Object actual, String message) {
    if (!java.util.Objects.equals(expected, actual)) {
      throw new AssertionError(message + " expected=" + expected + " actual=" + actual);
    }
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }

  private static final class VirtualClockScheduler
      implements HiddenWaveWarningScheduler.DelayScheduler {
    private record ScheduledEntry(long runAtNanos, long seq, Runnable task, AtomicBoolean cancelled) {}

    private long nowNanos;
    private long seq;
    private final PriorityQueue<ScheduledEntry> queue =
        new PriorityQueue<>(
            Comparator.comparingLong(ScheduledEntry::runAtNanos)
                .thenComparingLong(ScheduledEntry::seq));

    VirtualClockScheduler(long initialNanos) {
      this.nowNanos = initialNanos;
    }

    long nowNanos() {
      return nowNanos;
    }

    @Override
    public synchronized CancelHandle schedule(Runnable task, long delayNanos) {
      AtomicBoolean cancelled = new AtomicBoolean(false);
      queue.add(new ScheduledEntry(nowNanos + delayNanos, seq++, task, cancelled));
      return () -> cancelled.set(true);
    }

    void advanceTo(long targetNanos) {
      while (true) {
        ScheduledEntry next;
        synchronized (this) {
          next = queue.peek();
          if (next == null || next.runAtNanos() > targetNanos) {
            nowNanos = Math.max(nowNanos, targetNanos);
            return;
          }
          queue.poll();
          nowNanos = next.runAtNanos();
        }
        if (!next.cancelled().get()) {
          next.task().run();
        }
      }
    }
  }
}
