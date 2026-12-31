// 【模块职责】验证 BuffTickScheduler 的 setActorHp 互斥、实体代数校验、无锁有序派发与过期替换移除包。
// 【上游入口与下游输出】独立并发与协议一致性回归测试，直接驱动 BuffTickScheduler 与 0x7E42 编解码。
// 【线程模型与不变量】多线程竞态与 10,000 次压测下，死亡实体永不复活、移除后零幽灵回调、无死锁无槽位泄漏。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 BuffTickScheduler 锁/派发/过期逻辑后须重跑本测试与 PhaseCCombatAiRegression。
package org.jfzr.hardening;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.Packet;

public final class L129BuffTickConcurrencyTest {
  private static int assertions;

  public static void main(String[] args) throws Exception {
    testExpiredBuffReplacementEmitsOldRemoval();
    testProbe2NoGhostHpOrLivePacketAfterDetachAndRemove();
    testProbe2QueuedTickDroppedAfterDetachAndRemove();
    testReentrantCallbacksNoDeadlockAndFifoOrder();
    testKillingDotTickStillNotifiesListener();
    testTenThousandDeathResurrectionRace();
    testTenThousandMultiThreadLifecycleStress();
    System.out.println("PASS L129BuffTickConcurrencyTest (" + assertions + " assertions)");
  }

  private static void testExpiredBuffReplacementEmitsOldRemoval() {
    List<Packet> emitted = new ArrayList<>();
    try (BuffTickScheduler buffs = new BuffTickScheduler(50L, emitted::add, null)) {
      BuffTickScheduler.BuffSpec spec =
          new BuffTickScheduler.BuffSpec(
              "Replace_Expired", "STAT", 1, 3, 500L, 0L, 0.0, 0.0, Map.of("Atk", 10.0), false, false);
      BuffTickScheduler.BuffSnapshot first = buffs.applyBuff(101, 1, spec, 0L);
      emitted.clear();

      BuffTickScheduler.BuffSnapshot second = buffs.applyBuff(101, 1, spec, 600L);
      check(second.buffSerial() != first.buffSerial(), "expired replacement allocates new buffSerial");
      check(emitted.size() == 1, "expired replacement emits one 0x7E42 packet");

      P12ConditionalS2cCodec.ChangeBuffDurationData data =
          P12ConditionalS2cCodec.decodeChangeBuffDuration(emitted.get(0).body());
      check(data.actorSerial() == 101 && data.entries().size() == 2,
          "expired replacement wire packet contains old removal and new active entry");
      P12ConditionalS2cCodec.BuffDurationEntry removedEntry = data.entries().get(0);
      P12ConditionalS2cCodec.BuffDurationEntry addedEntry = data.entries().get(1);
      check(removedEntry.buffSerial() == first.buffSerial()
          && removedEntry.stacks() == 0
          && removedEntry.remainingSec() == 0.0F,
          "first wire entry removes expired old buffSerial");
      check(addedEntry.buffSerial() == second.buffSerial()
          && addedEntry.stacks() == 1
          && addedEntry.remainingSec() > 0.0F,
          "second wire entry activates replacement buffSerial");
    }
  }

  private static void testProbe2NoGhostHpOrLivePacketAfterDetachAndRemove() throws Exception {
    int actor = 9001;
    CountDownLatch inFirstHpCallback = new CountDownLatch(1);
    CountDownLatch detachAndRemoveDone = new CountDownLatch(1);
    AtomicBoolean afterCleanup = new AtomicBoolean(false);
    AtomicInteger ghostHpAfterCleanup = new AtomicInteger(0);
    AtomicInteger ghostLivePacketAfterCleanup = new AtomicInteger(0);
    AtomicInteger removalEntriesAfterCleanup = new AtomicInteger(0);
    AtomicInteger hpCallbackIndex = new AtomicInteger(0);

    try (BuffTickScheduler buffs =
        new BuffTickScheduler(
            50L,
            packet -> {
              P12ConditionalS2cCodec.ChangeBuffDurationData data =
                  P12ConditionalS2cCodec.decodeChangeBuffDuration(packet.body());
              if (data.actorSerial() != actor || !afterCleanup.get()) {
                return;
              }
              for (P12ConditionalS2cCodec.BuffDurationEntry entry : data.entries()) {
                if (entry.stacks() > 0) {
                  ghostLivePacketAfterCleanup.incrementAndGet();
                } else {
                  removalEntriesAfterCleanup.incrementAndGet();
                }
              }
            },
            effect -> {
              if (effect.actorSerial() != actor) {
                return;
              }
              if (afterCleanup.get()) {
                ghostHpAfterCleanup.incrementAndGet();
              }
              if (hpCallbackIndex.incrementAndGet() == 1) {
                inFirstHpCallback.countDown();
                awaitLatch(detachAndRemoveDone, "detachAndRemoveDone");
              }
            })) {
      buffs.setActorHp(actor, 500.0, 1000.0);
      BuffTickScheduler.BuffSpec dotA =
          new BuffTickScheduler.BuffSpec(
              "Probe2_DotA", "DOT", 1, 1, 5000L, 100L, 10.0, 0.0, Map.of(), true, false);
      BuffTickScheduler.BuffSpec dotB =
          new BuffTickScheduler.BuffSpec(
              "Probe2_DotB", "DOT", 1, 1, 5000L, 100L, 15.0, 0.0, Map.of(), true, false);
      buffs.applyBuff(actor, 1, dotA, 0L);
      buffs.applyBuff(actor, 1, dotB, 0L);

      ExecutorService pool = Executors.newSingleThreadExecutor();
      try {
        Future<List<BuffTickScheduler.TickEffect>> tickFuture = pool.submit(() -> buffs.tickOnce(200L));
        check(inFirstHpCallback.await(5L, TimeUnit.SECONDS), "tickOnce entered first hpDeltaListener");

        buffs.detachAll(actor, true, 210L);
        buffs.removeActor(actor);
        afterCleanup.set(true);
        detachAndRemoveDone.countDown();

        tickFuture.get(5L, TimeUnit.SECONDS);
      } finally {
        pool.shutdownNow();
      }

      check(ghostHpAfterCleanup.get() == 0,
          "PROBE_2: zero ghost HP_DELTA after detachAll + removeActor");
      check(ghostLivePacketAfterCleanup.get() == 0,
          "PROBE_2: zero out-of-order live 0x7E42 after detachAll + removeActor");
      check(removalEntriesAfterCleanup.get() == 2,
          "PROBE_2: detachAll removal entries still delivered cleanly");
      check(internalMapSize(buffs, "actorEpochs") == 0,
          "PROBE_2: actorEpochs cleaned after removeActor");
      check(internalMapSize(buffs, "dispatchChannels") == 0,
          "PROBE_2: dispatchChannels recycled after removeActor");
    }
  }

  private static void testProbe2QueuedTickDroppedAfterDetachAndRemove() throws Exception {
    int actor = 9002;
    CountDownLatch inApplyCallback = new CountDownLatch(1);
    CountDownLatch tickAndCleanupDone = new CountDownLatch(1);
    AtomicBoolean holdApply = new AtomicBoolean(true);
    AtomicInteger ghostHp = new AtomicInteger(0);
    AtomicInteger ghostLiveAfterCleanup = new AtomicInteger(0);
    AtomicBoolean cleanupFinished = new AtomicBoolean(false);

    try (BuffTickScheduler buffs =
        new BuffTickScheduler(
            50L,
            packet -> {
              P12ConditionalS2cCodec.ChangeBuffDurationData data =
                  P12ConditionalS2cCodec.decodeChangeBuffDuration(packet.body());
              if (data.actorSerial() != actor) {
                return;
              }
              if (holdApply.compareAndSet(true, false)) {
                inApplyCallback.countDown();
                awaitLatch(tickAndCleanupDone, "tickAndCleanupDone");
                return;
              }
              if (cleanupFinished.get()) {
                for (P12ConditionalS2cCodec.BuffDurationEntry entry : data.entries()) {
                  if (entry.stacks() > 0) {
                    ghostLiveAfterCleanup.incrementAndGet();
                  }
                }
              }
            },
            effect -> {
              if (effect.actorSerial() == actor) {
                ghostHp.incrementAndGet();
              }
            })) {
      buffs.setActorHp(actor, 500.0, 1000.0);
      BuffTickScheduler.BuffSpec dot =
          new BuffTickScheduler.BuffSpec(
              "Queued_Dot", "DOT", 1, 1, 5000L, 100L, 20.0, 0.0, Map.of(), true, false);

      ExecutorService pool = Executors.newSingleThreadExecutor();
      try {
        Future<?> applyFuture = pool.submit(() -> buffs.applyBuff(actor, 1, dot, 0L));
        check(inApplyCallback.await(5L, TimeUnit.SECONDS), "applyBuff entered packetEmitter");

        // tickOnce enqueues its DispatchItem behind applyBuff while channel is draining
        buffs.tickOnce(200L);
        buffs.detachAll(actor, true, 210L);
        buffs.removeActor(actor);
        cleanupFinished.set(true);
        tickAndCleanupDone.countDown();

        applyFuture.get(5L, TimeUnit.SECONDS);
      } finally {
        pool.shutdownNow();
      }

      check(ghostHp.get() == 0, "queued tick HP_DELTA dropped completely after detachAll + removeActor");
      check(ghostLiveAfterCleanup.get() == 0,
          "queued tick live 0x7E42 dropped completely after detachAll + removeActor");
      check(internalMapSize(buffs, "dispatchChannels") == 0,
          "queued channel recycled after drain completes");
    }
  }

  private static void testReentrantCallbacksNoDeadlockAndFifoOrder() throws Exception {
    int actor = 9003;
    AtomicReference<BuffTickScheduler> ref = new AtomicReference<>();
    AtomicBoolean allLockFree = new AtomicBoolean(true);
    AtomicBoolean triggeredReentry = new AtomicBoolean(false);
    CopyOnWriteArrayList<String> wireOrder = new CopyOnWriteArrayList<>();

    BuffTickScheduler.BuffSpec secondSpec =
        new BuffTickScheduler.BuffSpec(
            "Reentrant_Followup", "STAT", 1, 1, 2000L, 0L, 0.0, 0.0, Map.of("Atk", 5.0), true, false);

    try (BuffTickScheduler buffs =
        new BuffTickScheduler(
            50L,
            packet -> {
              BuffTickScheduler s = ref.get();
              if (s != null && Thread.holdsLock(s)) {
                allLockFree.set(false);
              }
              P12ConditionalS2cCodec.ChangeBuffDurationData data =
                  P12ConditionalS2cCodec.decodeChangeBuffDuration(packet.body());
              for (P12ConditionalS2cCodec.BuffDurationEntry e : data.entries()) {
                wireOrder.add(e.buffSerial() + ":" + e.stacks());
              }
            },
            effect -> {
              BuffTickScheduler s = ref.get();
              if (s != null && Thread.holdsLock(s)) {
                allLockFree.set(false);
              }
              if (s != null && triggeredReentry.compareAndSet(false, true)) {
                s.activeBuffs(actor, 250L);
                BuffTickScheduler.BuffSnapshot added = s.applyBuff(actor, 1, secondSpec, 250L);
                s.detachBySerial(actor, added.buffSerial(), 260L);
              }
            })) {
      ref.set(buffs);
      buffs.setActorHp(actor, 500.0, 1000.0);
      BuffTickScheduler.BuffSpec dot =
          new BuffTickScheduler.BuffSpec(
              "Reentrant_Dot", "DOT", 1, 1, 2000L, 100L, 10.0, 0.0, Map.of(), true, false);
      BuffTickScheduler.BuffSnapshot first = buffs.applyBuff(actor, 1, dot, 0L);

      ExecutorService pool = Executors.newSingleThreadExecutor();
      try {
        pool.submit(() -> buffs.tickOnce(200L)).get(5L, TimeUnit.SECONDS);
      } finally {
        pool.shutdownNow();
      }

      check(allLockFree.get(), "reentrant callbacks never hold BuffTickScheduler monitor");
      check(triggeredReentry.get(), "reentrant callback executed");
      // Expected FIFO: [apply(first:1), tick(first:1), reentrantApply(second:1), reentrantDetach(second:0)]
      check(wireOrder.size() == 4, "reentrant trampoline drained all 4 wire updates in FIFO order");
      check(wireOrder.get(0).equals(first.buffSerial() + ":1")
          && wireOrder.get(1).equals(first.buffSerial() + ":1")
          && wireOrder.get(2).endsWith(":1")
          && wireOrder.get(3).endsWith(":0")
          && wireOrder.get(2).split(":")[0].equals(wireOrder.get(3).split(":")[0]),
          "wire updates preserved strict FIFO ordering across reentrant apply + detach");
    }
  }

  private static void testKillingDotTickStillNotifiesListener() {
    int actor = 9004;
    List<BuffTickScheduler.TickEffect> received = new ArrayList<>();
    try (BuffTickScheduler buffs = new BuffTickScheduler(50L, null, received::add)) {
      buffs.setActorHp(actor, 10.0, 100.0);
      BuffTickScheduler.BuffSpec dot =
          new BuffTickScheduler.BuffSpec(
              "Lethal_Dot", "DOT", 1, 1, 5000L, 100L, 10.0, 0.0, Map.of(), true, false);
      buffs.applyBuff(actor, 1, dot, 0L);
      buffs.tickOnce(200L);
      check(buffs.actorHp(actor) == 0.0, "lethal DoT reduces actor HP to 0");
      check(received.size() == 1 && received.get(0).deltaHp() == -10.0 && received.get(0).newHp() == 0.0,
          "lethal DoT tick still delivers final HP_DELTA notification");
      buffs.tickOnce(400L);
      check(received.size() == 1 && buffs.actorHp(actor) == 0.0,
          "subsequent tick on dead actor emits no further HP_DELTA");
    }
  }

  private static void testTenThousandDeathResurrectionRace() throws Exception {
    int actor = 9100;
    int rounds = 10_000;
    ExecutorService pool = Executors.newFixedThreadPool(2);
    BuffTickScheduler.BuffSpec hot =
        new BuffTickScheduler.BuffSpec(
            "Race_Hot", "HOT", 1, 1, 10_000_000L, 1L, 0.0, 50.0, Map.of(), true, false);
    try (BuffTickScheduler buffs = new BuffTickScheduler(50L, null, null)) {
      for (int i = 0; i < rounds; i++) {
        long baseTime = (long) i * 10L;
        buffs.setActorHp(actor, 500.0, 1000.0);
        buffs.applyBuff(actor, 1, hot, baseTime);

        CountDownLatch start = new CountDownLatch(1);
        long tickTime = baseTime + 5L;
        Future<?> killer = pool.submit(() -> {
          awaitLatch(start, "deathRaceStart");
          buffs.setActorHp(actor, 0.0, 1000.0);
        });
        Future<?> ticker = pool.submit(() -> {
          awaitLatch(start, "deathRaceStart");
          buffs.tickOnce(tickTime);
        });
        start.countDown();
        killer.get(5L, TimeUnit.SECONDS);
        ticker.get(5L, TimeUnit.SECONDS);

        double hpAfter = buffs.actorHp(actor);
        if (hpAfter != 0.0) {
          throw new AssertionError("Dead actor resurrected at round " + i + ": hp=" + hpAfter);
        }
      }
      buffs.detachAll(actor, true, rounds * 10L + 100L);
      buffs.removeActor(actor);
      check(buffs.actorHp(actor) == -1.0, "10,000 death-vs-HoT races: zero resurrections");
    } finally {
      pool.shutdownNow();
    }
  }

  private static void testTenThousandMultiThreadLifecycleStress() throws Exception {
    int actorCount = 16;
    int workerCount = 4;
    int opsPerWorker = 2_500; // 10,000 total concurrent lifecycle operations
    AtomicBoolean postCleanupPhase = new AtomicBoolean(false);
    AtomicInteger ghostHpAfterFinalCleanup = new AtomicInteger(0);
    AtomicInteger ghostLiveWireAfterFinalCleanup = new AtomicInteger(0);
    AtomicLong clock = new AtomicLong(1000L);

    BuffTickScheduler.BuffSpec hotDot =
        new BuffTickScheduler.BuffSpec(
            "Stress_Hot", "HOT", 1, 3, 200L, 10L, 0.0, 25.0, Map.of("Atk", 3.0), true, false);
    BuffTickScheduler.BuffSpec dot =
        new BuffTickScheduler.BuffSpec(
            "Stress_Dot", "DOT", 1, 2, 150L, 10L, 20.0, 0.0, Map.of(), false, false);

    try (BuffTickScheduler buffs =
        new BuffTickScheduler(
            50L,
            packet -> {
              if (!postCleanupPhase.get()) {
                return;
              }
              P12ConditionalS2cCodec.ChangeBuffDurationData data =
                  P12ConditionalS2cCodec.decodeChangeBuffDuration(packet.body());
              for (P12ConditionalS2cCodec.BuffDurationEntry e : data.entries()) {
                if (e.stacks() > 0) {
                  ghostLiveWireAfterFinalCleanup.incrementAndGet();
                }
              }
            },
            effect -> {
              if (postCleanupPhase.get()) {
                ghostHpAfterFinalCleanup.incrementAndGet();
              }
            })) {
      ExecutorService pool = Executors.newFixedThreadPool(workerCount);
      try {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (int w = 0; w < workerCount; w++) {
          futures.add(pool.submit(() -> {
            awaitLatch(start, "stressStart");
            ThreadLocalRandom rnd = ThreadLocalRandom.current();
            for (int op = 0; op < opsPerWorker; op++) {
              int actor = 9200 + rnd.nextInt(actorCount);
              long now = clock.addAndGet(5L);
              int action = rnd.nextInt(6);
              if (action == 0) {
                buffs.setActorHp(actor, 300.0, 1000.0);
                buffs.applyBuff(actor, 1, hotDot, now);
              } else if (action == 1) {
                buffs.applyBuff(actor, 1, dot, now);
              } else if (action == 2) {
                buffs.setActorHp(actor, 0.0, 1000.0);
              } else if (action == 3) {
                buffs.tickOnce(now);
              } else if (action == 4) {
                buffs.detachAll(actor, true, now);
              } else {
                buffs.removeActor(actor);
              }
            }
          }));
        }
        start.countDown();
        for (Future<?> f : futures) {
          f.get(30L, TimeUnit.SECONDS);
        }
      } finally {
        pool.shutdownNow();
      }

      long finalNow = clock.addAndGet(1000L);
      for (int a = 0; a < actorCount; a++) {
        int actor = 9200 + a;
        buffs.detachAll(actor, true, finalNow);
        buffs.removeActor(actor);
      }
      postCleanupPhase.set(true);
      buffs.tickOnce(finalNow + 500L);

      for (int a = 0; a < actorCount; a++) {
        int actor = 9200 + a;
        check(buffs.activeBuffs(actor, finalNow + 500L).isEmpty(),
            "stress actor " + actor + " has zero active buffs after cleanup");
        check(buffs.actorHp(actor) == -1.0,
            "stress actor " + actor + " HP cleared after cleanup");
      }
      check(ghostHpAfterFinalCleanup.get() == 0,
          "10,000-op stress: zero ghost HP_DELTA after cleanup");
      check(ghostLiveWireAfterFinalCleanup.get() == 0,
          "10,000-op stress: zero live 0x7E42 after cleanup");
      check(internalMapSize(buffs, "actorEpochs") == 0,
          "10,000-op stress: actorEpochs completely reclaimed");
      check(internalMapSize(buffs, "dispatchChannels") == 0,
          "10,000-op stress: dispatchChannels completely reclaimed");
    }
  }

  private static int internalMapSize(BuffTickScheduler scheduler, String fieldName) throws Exception {
    Field f = BuffTickScheduler.class.getDeclaredField(fieldName);
    f.setAccessible(true);
    return ((Map<?, ?>) f.get(scheduler)).size();
  }

  private static void awaitLatch(CountDownLatch latch, String name) {
    try {
      if (!latch.await(10L, TimeUnit.SECONDS)) {
        throw new AssertionError("Timed out waiting for latch: " + name);
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted waiting for latch: " + name, interrupted);
    }
  }

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
    assertions++;
  }
}
