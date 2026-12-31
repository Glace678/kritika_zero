// 【模块职责】复现 L096 全局 BuffTickScheduler 触顶丢弃与 O(N²) 广播风暴，并验证 L096_BuffPartitionGuard 零残留与低延迟。
// 【上游入口与下游输出】独立可执行压测单测；直接驱动 BuffTickScheduler 与 L096_BuffPartitionGuard 并输出结构化实测指标。
// 【线程模型与不变量】覆盖单线程确定性基线复现与 200 并发副本多线程压测；所有断言在退出前强制回收资源，不泄漏后台线程。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建后通过 java -cp ... org.jfzr.loadlab.L096_BuffPartitionGuardTest 运行全部场景。
package org.jfzr.loadlab;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.LongAdder;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L096_BuffPartitionGuard;

/**
 * Live reproduction and verification test suite for L096 Buff Partition Guard.
 */
public final class L096_BuffPartitionGuardTest {
  private static final int DUNGEONS = 200;
  private static final int PROBE_B3_ROUNDS = 10;
  private static final int FLOORS_PER_DUNGEON = 3;
  private static final int BASELINE_MAX_FLOORS = 4096;
  private static final int EXPECTED_BASELINE_DROPS =
      (PROBE_B3_ROUNDS * DUNGEONS * FLOORS_PER_DUNGEON) - BASELINE_MAX_FLOORS; // 1904
  private static final int TICK_COUNT = 120;
  private static final long TICK_STEP_MS = 200L;
  private static final long EXPECTED_BASELINE_BROADCAST_PACKETS = 960_000L;
  private static final long EXPECTED_PARTITIONED_PACKETS = 4_800L;
  private static final double BASELINE_P99_THRESHOLD_MS = 5.21D;

  private static final BuffTickScheduler.BuffSpec DOT_BUFF =
      new BuffTickScheduler.BuffSpec(
          "buff_l096_bleed", "bleed", 1, 5, 24_000L, 1_000L, 15.0, 0.0,
          Map.of("Atk", 10.0), true, false);

  public static void main(String[] args) throws Exception {
    testBaselineSingletonOverflowAndBroadcastStorm();
    testPartitionGuardZeroResidueAndDirectedDelivery();
    testConcurrent200DungeonP99Latency();
    testBuffSemanticsPreserved();
    testIdempotentDestroyAndClose();
    System.out.println("ALL L096_BuffPartitionGuardTest CHECKS PASSED");
  }

  private static void testBaselineSingletonOverflowAndBroadcastStorm() {
    LongAdder deliveredPackets = new LongAdder();
    try (BuffTickScheduler baseline =
        new BuffTickScheduler(pkt -> deliveredPackets.add(DUNGEONS), null)) {
      long baseNow = 10_000L;
      // Establish synthetic clock via tickOnce so floor 600s cap aligns with baseNow.
      baseline.tickOnce(baseNow);

      // Probe B3: 10 rounds x 200 dungeons x 3 floors = 6,000 floors without removeActor.
      int totalSubmitted = 0;
      for (int round = 0; round < PROBE_B3_ROUNDS; round++) {
        for (int room = 0; room < DUNGEONS; room++) {
          int ownerSerial = (round * 1000) + room + 1;
          for (int f = 0; f < FLOORS_PER_DUNGEON; f++) {
            totalSubmitted++;
            baseline.addFloor(
                new BuffTickScheduler.FloorEffect(
                    ownerSerial, f + 1, "floor_fire_" + f,
                    1.0F, 0.0F, 1.0F, 0.0F, 0.0F, 1.0F,
                    baseNow + 300_000L, true));
          }
        }
      }
      int residualFloors = baseline.activeFloors(baseNow + 1_000L).size();
      int silentlyDropped = totalSubmitted - residualFloors;
      assertEquals(6_000, totalSubmitted, "baseline submitted floors");
      assertEquals(BASELINE_MAX_FLOORS, residualFloors, "baseline Probe B3 residualFloors");
      assertEquals(EXPECTED_BASELINE_DROPS, silentlyDropped, "baseline Probe B3 silentlyDroppedFloors");

      // Broadcast fan-out storm: 200 dungeons x 120 ticks (1s DoT interval -> 24 emissions/room).
      deliveredPackets.reset();
      for (int room = 0; room < DUNGEONS; room++) {
        int actor = 50_000 + room;
        baseline.setActorHp(actor, 10_000.0, 10_000.0);
        baseline.applyBuff(actor, actor, DOT_BUFF, baseNow);
      }
      // Reset counter after initial applyBuff so we measure the 120-tick steady-state broadcast.
      deliveredPackets.reset();
      for (int tick = 1; tick <= TICK_COUNT; tick++) {
        baseline.tickOnce(baseNow + (tick * TICK_STEP_MS));
      }
      assertEquals(
          EXPECTED_BASELINE_BROADCAST_PACKETS,
          deliveredPackets.sum(),
          "baseline 120-tick O(N^2) broadcast packets");
      System.out.printf(
          "[BASELINE] probeB3 residualFloors=%d silentlyDroppedFloors=%d broadcastPackets120Ticks=%d%n",
          residualFloors, silentlyDropped, deliveredPackets.sum());
    }
  }

  private static void testPartitionGuardZeroResidueAndDirectedDelivery() {
    try (L096_BuffPartitionGuard guard = new L096_BuffPartitionGuard()) {
      long baseNow = 10_000L;

      // Probe B3 with L096_BuffPartitionGuard: 10 rounds x 200 dungeons x 3 floors, destroyed each round.
      int totalAccepted = 0;
      for (int round = 0; round < PROBE_B3_ROUNDS; round++) {
        for (int room = 0; room < DUNGEONS; room++) {
          String roomId = "round-" + round + "-dungeon-" + room;
          int ownerSerial = (round * 1000) + room + 1;
          BuffTickScheduler sched = guard.partitionFor(roomId, pkt -> {});
          sched.tickOnce(baseNow);
          for (int f = 0; f < FLOORS_PER_DUNGEON; f++) {
            boolean ok =
                guard.addFloorGuarded(
                    roomId,
                    pkt -> {},
                    new BuffTickScheduler.FloorEffect(
                        ownerSerial, f + 1, "floor_fire_" + f,
                        1.0F, 0.0F, 1.0F, 0.0F, 0.0F, 1.0F,
                        baseNow + 300_000L, true),
                    baseNow);
            if (ok) {
              totalAccepted++;
            }
          }
        }
        // Destroy all 200 dungeons at end of round.
        for (int room = 0; room < DUNGEONS; room++) {
          String roomId = "round-" + round + "-dungeon-" + room;
          int ownerSerial = (round * 1000) + room + 1;
          L096_BuffPartitionGuard.DestroyReceipt receipt =
              guard.onRoomDestroyed(roomId, L096_BuffPartitionGuard.IntIterable.of(ownerSerial));
          assertTrue(receipt.existed(), "room partition should exist before destroy");
          assertEquals(FLOORS_PER_DUNGEON, receipt.clearedFloors(), "cleared floors per room");
        }
      }

      L096_BuffPartitionGuard.ResidueAudit probeAudit = guard.auditResidue(baseNow + 1_000L);
      assertEquals(6_000, totalAccepted, "partitioned accepted floors");
      assertEquals(0L, probeAudit.silentlyDroppedFloors(), "partitioned silentlyDroppedFloors");
      assertEquals(0, probeAudit.activePartitions(), "partitioned activePartitions after destroy");
      assertEquals(0, probeAudit.activeActors(), "partitioned residualActors after destroy");
      assertEquals(0, probeAudit.activeFloors(), "partitioned residualFloors after destroy");

      // 120-tick directed delivery: each room only emits to its own room owner.
      LongAdder totalDirectedDelivered = new LongAdder();
      LongAdder[] perRoomPackets = new LongAdder[DUNGEONS];
      for (int room = 0; room < DUNGEONS; room++) {
        perRoomPackets[room] = new LongAdder();
        int roomIdx = room;
        String roomId = "tick-dungeon-" + room;
        int actor = 60_000 + room;
        java.util.function.Consumer<Packet> ownerEmitter =
            pkt -> {
              perRoomPackets[roomIdx].increment();
              totalDirectedDelivered.increment();
            };
        guard.setActorHp(roomId, ownerEmitter, actor, 10_000.0, 10_000.0);
        guard.applyBuff(roomId, ownerEmitter, actor, actor, DOT_BUFF, baseNow);
      }

      // Reset counters after initial applyBuff to match 120-tick steady-state measurement.
      totalDirectedDelivered.reset();
      for (LongAdder counter : perRoomPackets) {
        counter.reset();
      }

      for (int tick = 1; tick <= TICK_COUNT; tick++) {
        guard.tickAll(baseNow + (tick * TICK_STEP_MS));
      }

      assertEquals(
          EXPECTED_PARTITIONED_PACKETS,
          totalDirectedDelivered.sum(),
          "partitioned 120-tick O(N) directed packets");
      for (int room = 0; room < DUNGEONS; room++) {
        assertEquals(24L, perRoomPackets[room].sum(), "each room owner receives exactly 24 packets");
        guard.onRoomDestroyed("tick-dungeon-" + room, 60_000 + room);
      }

      L096_BuffPartitionGuard.ResidueAudit finalAudit = guard.auditResidue(baseNow + 30_000L);
      assertEquals(0, finalAudit.activePartitions(), "final activePartitions");
      assertEquals(0, finalAudit.activeActors(), "final activeActors");
      assertEquals(0, finalAudit.activeFloors(), "final activeFloors");
      System.out.printf(
          "[GUARD] probeB3 accepted=%d droppedFloors=%d residualFloors=%d residualActors=%d directedPackets120Ticks=%d%n",
          totalAccepted,
          probeAudit.silentlyDroppedFloors(),
          finalAudit.activeFloors(),
          finalAudit.activeActors(),
          totalDirectedDelivered.sum());
    }
  }

  private static void testConcurrent200DungeonP99Latency() throws Exception {
    int opsPerDungeon = 40;
    double baselineP99Ms = measureBaselineConcurrentP99(opsPerDungeon);
    double guardP99Ms = measureGuardConcurrentP99(opsPerDungeon);
    System.out.printf(
        "[PERF] 200-dungeon concurrent BUFF_SCHEDULER_MS p99: baseline=%.3fms guard=%.3fms (threshold < %.2fms)%n",
        baselineP99Ms, guardP99Ms, BASELINE_P99_THRESHOLD_MS);
    assertTrue(
        guardP99Ms < BASELINE_P99_THRESHOLD_MS,
        "guard p99 latency must stay below baseline 5.21ms, got " + guardP99Ms + "ms");
  }

  private static double measureBaselineConcurrentP99(int opsPerDungeon) throws Exception {
    try (BuffTickScheduler baseline = new BuffTickScheduler(pkt -> {}, null);
        ExecutorService pool = Executors.newFixedThreadPool(32)) {
      long now = System.currentTimeMillis();
      baseline.tickOnce(now);
      CountDownLatch start = new CountDownLatch(1);
      List<Callable<long[]>> tasks = new ArrayList<>(DUNGEONS);
      for (int room = 0; room < DUNGEONS; room++) {
        int actor = 80_000 + room;
        tasks.add(
            () -> {
              start.await();
              long[] samples = new long[opsPerDungeon];
              for (int i = 0; i < opsPerDungeon; i++) {
                long t0 = System.nanoTime();
                baseline.applyBuff(actor, actor, DOT_BUFF, now + (i * 200L));
                baseline.addFloor(
                    new BuffTickScheduler.FloorEffect(
                        actor, (i % 3) + 1, "floor_c",
                        0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 1.0F,
                        now + 60_000L, true));
                samples[i] = System.nanoTime() - t0;
              }
              return samples;
            });
      }
      return executeAndComputeP99Ms(pool, start, tasks);
    }
  }

  private static double measureGuardConcurrentP99(int opsPerDungeon) throws Exception {
    try (L096_BuffPartitionGuard guard = new L096_BuffPartitionGuard();
        ExecutorService pool = Executors.newFixedThreadPool(32)) {
      long now = System.currentTimeMillis();
      CountDownLatch start = new CountDownLatch(1);
      List<Callable<long[]>> tasks = new ArrayList<>(DUNGEONS);
      for (int room = 0; room < DUNGEONS; room++) {
        String roomId = "conc-room-" + room;
        int actor = 90_000 + room;
        tasks.add(
            () -> {
              start.await();
              long[] samples = new long[opsPerDungeon];
              for (int i = 0; i < opsPerDungeon; i++) {
                long t0 = System.nanoTime();
                guard.applyBuff(roomId, pkt -> {}, actor, actor, DOT_BUFF, now + (i * 200L));
                guard.addFloorGuarded(
                    roomId,
                    pkt -> {},
                    new BuffTickScheduler.FloorEffect(
                        actor, (i % 3) + 1, "floor_c",
                        0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 1.0F,
                        now + 60_000L, true),
                    now + (i * 200L));
                samples[i] = System.nanoTime() - t0;
              }
              guard.onRoomDestroyed(roomId, actor);
              return samples;
            });
      }
      double p99 = executeAndComputeP99Ms(pool, start, tasks);
      L096_BuffPartitionGuard.ResidueAudit audit = guard.auditResidue(now + 10_000L);
      assertEquals(0, audit.activePartitions(), "concurrent test activePartitions");
      assertEquals(0, audit.activeActors(), "concurrent test activeActors");
      assertEquals(0, audit.activeFloors(), "concurrent test activeFloors");
      assertEquals(0L, audit.silentlyDroppedFloors(), "concurrent test silentlyDroppedFloors");
      return p99;
    }
  }

  private static double executeAndComputeP99Ms(
      ExecutorService pool, CountDownLatch start, List<Callable<long[]>> tasks) throws Exception {
    List<Future<long[]>> futures = new ArrayList<>(tasks.size());
    for (Callable<long[]> task : tasks) {
      futures.add(pool.submit(task));
    }
    start.countDown();
    long[] all = new long[tasks.size() * futures.get(0).get().length];
    int offset = 0;
    for (Future<long[]> f : futures) {
      long[] chunk = f.get();
      System.arraycopy(chunk, 0, all, offset, chunk.length);
      offset += chunk.length;
    }
    Arrays.sort(all);
    int idx = Math.min(all.length - 1, (int) Math.ceil(all.length * 0.99D) - 1);
    return all[idx] / 1_000_000.0D;
  }

  private static void testBuffSemanticsPreserved() {
    List<Packet> emitted = new ArrayList<>();
    try (L096_BuffPartitionGuard guard = new L096_BuffPartitionGuard()) {
      String roomId = "semantics-room";
      int actor = 777;
      long t0 = 5_000L;
      guard.setActorHp(roomId, emitted::add, actor, 1_000.0, 1_000.0);
      BuffTickScheduler.BuffSnapshot s1 =
          guard.applyBuff(roomId, emitted::add, actor, actor, DOT_BUFF, t0);
      BuffTickScheduler.BuffSnapshot s2 =
          guard.applyBuff(roomId, emitted::add, actor, actor, DOT_BUFF, t0 + 500L);
      assertEquals(1, s1.stacks(), "initial stacks");
      assertEquals(2, s2.stacks(), "stacked buff count");
      assertEquals(t0 + 500L + 24_000L, s2.endTimeMs(), "refresh-on-stack endTimeMs");
      assertTrue(!emitted.isEmpty(), "0x7E42 wire packets emitted");
      assertEquals(
          P12ConditionalS2cCodec.OP_CHANGE_BUFF_DURATION,
          emitted.get(0).opcode(),
          "0x7E42 wire opcode preserved");

      // Tick once at t0 + 1000ms -> 2 stacks * 15 DoT = -30 HP.
      guard.tickRoom(roomId, t0 + 1_000L);
      BuffTickScheduler sched = guard.existingPartition(roomId);
      assertEquals(970.0, sched.actorHp(actor), "DoT HP delta preserved");

      // Excessive floor > 600s should be rejected and recorded as dropped.
      boolean excessiveAccepted =
          guard.addFloorGuarded(
              roomId,
              emitted::add,
              new BuffTickScheduler.FloorEffect(
                  actor, 99, "bad_floor", 0, 0, 0, 0, 0, 1, t0 + 1_000L + 700_000L, true),
              t0 + 1_000L);
      assertTrue(!excessiveAccepted, "floor > 600s cap rejected");
      assertEquals(1L, guard.silentlyDroppedFloors(), "rejected floor counted");

      // Expiry after duration.
      guard.tickRoom(roomId, t0 + 30_000L);
      assertTrue(sched.activeBuffs(actor, t0 + 30_000L).isEmpty(), "buff expired cleanly");
    }
  }

  private static void testIdempotentDestroyAndClose() {
    L096_BuffPartitionGuard guard = new L096_BuffPartitionGuard();
    guard.applyBuff("room-a", pkt -> {}, 101, 101, DOT_BUFF, 1_000L);
    guard.applyBuff("room-b", pkt -> {}, 102, 102, DOT_BUFF, 1_000L);

    L096_BuffPartitionGuard.DestroyReceipt first = guard.onRoomDestroyed("room-a", 101);
    L096_BuffPartitionGuard.DestroyReceipt second = guard.onRoomDestroyed("room-a", 101);
    assertTrue(first.existed(), "first destroy finds partition");
    assertTrue(!second.existed(), "second destroy is idempotent");
    assertEquals(1, guard.auditResidue(1_000L).activePartitions(), "only room-b remains");

    guard.close();
    L096_BuffPartitionGuard.ResidueAudit afterClose = guard.auditResidue(1_000L);
    assertEquals(0, afterClose.activePartitions(), "close clears all partitions");
    assertEquals(0, afterClose.activeActors(), "close clears all actors");
    assertEquals(0, afterClose.activeFloors(), "close clears all floors");
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }

  private static void assertEquals(long expected, long actual, String message) {
    if (expected != actual) {
      throw new AssertionError(
          "Assertion failed (" + message + "): expected=" + expected + " actual=" + actual);
    }
  }

  private static void assertEquals(double expected, double actual, String message) {
    if (Math.abs(expected - actual) > 1e-6) {
      throw new AssertionError(
          "Assertion failed (" + message + "): expected=" + expected + " actual=" + actual);
    }
  }
}
