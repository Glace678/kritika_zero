// 【模块职责】验证 MonsterAiOutbox 在异常打断后的 clear/stop 联动清空、满载淘汰策略与千怪零堆积。
// 【上游入口与下游输出】直接驱动 MonsterAiScheduler 公开接口，校验事件投递、积压水位与淘汰计数。
// 【线程模型与不变量】覆盖单线程重入异常打断与多线程并发 clear；独立内存调度器，不访问数据库或网络。
// 【安全修改指南】修改 MonsterAiOutbox 或 MonsterAiScheduler 清理与水位逻辑后须执行本回归测试。
package org.jfzr.zenith;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.combat.ai.MonsterAiBrain;
import org.jfzr.combat.ai.MonsterAiScheduler;

public final class L043OutboxZeroBacklogTest {
  private static final int MAX_PENDING = 4096;
  private static final int INTERRUPT_BACKLOG = 20;
  private static final int THOUSAND_MONSTERS = 1000;
  private static int assertions;

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L043OutboxZeroBacklogTest 断言失败: " + message);
    }
  }

  public static void main(String[] args) throws Exception {
    verifyClearAfterInterruptedDrain();
    verifyStopAfterInterruptedDrain(false);
    verifyStopAfterInterruptedDrain(true);
    verifyOverflowEvictsNonDeadAndPreservesDead();
    verifyThousandMonsterDispatchZeroBacklog();
    verifyConcurrentClearDuringDrain();
    verifyConcurrentClearAndCapturePreservesSingleDrainer();
    System.out.println("PASS L043OutboxZeroBacklogTest assertions=" + assertions);
  }

  private static void verifyClearAfterInterruptedDrain() {
    var schedulerRef = new AtomicReference<MonsterAiScheduler>();
    var injected = new AtomicBoolean(false);
    var delivered = new AtomicInteger(0);
    try (var scheduler = new MonsterAiScheduler(
        () -> new MonsterAiScheduler.TargetSnapshot(1, 80, 0, true),
        event -> {
          if (injected.compareAndSet(false, true)) {
            enqueuePendingDamage(schedulerRef.get(), 2, INTERRUPT_BACKLOG, 1010L);
            throw new AssertionError("模拟 drain 中途异常打断");
          }
          delivered.incrementAndGet();
        },
        null)) {
      schedulerRef.set(scheduler);
      registerNormalMonsters(scheduler, 1, INTERRUPT_BACKLOG + 1);
      boolean caught = triggerInterruptedDrain(scheduler);
      check(caught, "应当捕获 observer 抛出的模拟异常");
      check(scheduler.outboxPendingCount() == INTERRUPT_BACKLOG,
          "异常打断后待投递积压应为 20，实际=" + scheduler.outboxPendingCount());

      scheduler.clear();
      check(scheduler.outboxPendingCount() == 0,
          "clear() 后队列应归零，实际=" + scheduler.outboxPendingCount());

      // 验证 clear() 复位 draining 后仍可正常派发后续事件
      scheduler.register(new MonsterAiBrain(9001, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0L));
      scheduler.tickOnce(2000L);
      check(delivered.get() == 1, "clear() 后新注册怪物事件应正常投递，实际=" + delivered.get());
      check(scheduler.outboxPendingCount() == 0,
          "clear() 后正常投递完毕应零积压，实际=" + scheduler.outboxPendingCount());
    }
  }

  private static void verifyStopAfterInterruptedDrain(boolean startPool) {
    var schedulerRef = new AtomicReference<MonsterAiScheduler>();
    var injected = new AtomicBoolean(false);
    try (var scheduler = new MonsterAiScheduler(
        50L,
        1,
        () -> new MonsterAiScheduler.TargetSnapshot(1, 80, 0, true),
        event -> {
          if (injected.compareAndSet(false, true)) {
            enqueuePendingDamage(schedulerRef.get(), 2, INTERRUPT_BACKLOG, 1010L);
            throw new AssertionError("模拟 stop 前 drain 异常打断");
          }
        },
        null)) {
      schedulerRef.set(scheduler);
      registerNormalMonsters(scheduler, 1, INTERRUPT_BACKLOG + 1);
      if (startPool) {
        scheduler.start();
      }
      boolean caught = triggerInterruptedDrain(scheduler);
      check(caught, "应当捕获 observer 抛出的模拟异常(startPool=" + startPool + ")");
      check(scheduler.outboxPendingCount() == INTERRUPT_BACKLOG,
          "stop() 前待投递积压应为 20，实际=" + scheduler.outboxPendingCount());

      scheduler.stop();
      check(scheduler.outboxPendingCount() == 0,
          "stop() 后队列应归零(startPool=" + startPool + ")，实际=" + scheduler.outboxPendingCount());
    }
  }

  private static void verifyOverflowEvictsNonDeadAndPreservesDead() {
    int totalBurst = MAX_PENDING + 64;
    int deadCount = 32;
    int nonDeadCount = totalBurst - deadCount;
    var schedulerRef = new AtomicReference<MonsterAiScheduler>();
    var burstInjected = new AtomicBoolean(false);
    var peakPending = new AtomicInteger(0);
    List<MonsterAiBrain.AiEvent> received = new ArrayList<>();

    try (var scheduler = new MonsterAiScheduler(
        100L, 1, totalBurst + 1, 0L,
        () -> new MonsterAiScheduler.TargetSnapshot(1, 80, 0, true),
        event -> {
          received.add(event);
          if (burstInjected.compareAndSet(false, true)) {
            var room = schedulerRef.get();
            for (int i = 0; i < deadCount; i++) {
              room.applyDamage(100 + i, 9999.0, 1005L);
            }
            for (int i = 0; i < nonDeadCount; i++) {
              room.applyDamage(1000 + i, 10.0, 1006L);
            }
            peakPending.set(room.outboxPendingCount());
          }
        },
        null)) {
      schedulerRef.set(scheduler);
      scheduler.register(new MonsterAiBrain(1, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0L));
      registerNormalMonsters(scheduler, 100, deadCount);
      registerNormalMonsters(scheduler, 1000, nonDeadCount);

      scheduler.applyDamage(1, 10.0, 1000L);

      long expectedDropped = totalBurst - MAX_PENDING;
      check(peakPending.get() == MAX_PENDING,
          "满载峰值积压应钳制在 4096，实际=" + peakPending.get());
      check(scheduler.outboxDroppedCount() == expectedDropped,
          "累计淘汰数应等于超额事件数 " + expectedDropped + "，实际=" + scheduler.outboxDroppedCount());
      check(scheduler.outboxPendingCount() == 0,
          "排空完成后队列应归零，实际=" + scheduler.outboxPendingCount());

      long deliveredDead = received.stream()
          .filter(ev -> ev.toState() == MonsterAiBrain.State.DEAD)
          .count();
      check(deliveredDead == deadCount,
          "所有 DEAD 事件均应保留并投递，期望=" + deadCount + "，实际=" + deliveredDead);
      check(received.size() == 1 + MAX_PENDING,
          "总投递事件数应为 1 + 4096，实际=" + received.size());
    }
  }

  private static void verifyThousandMonsterDispatchZeroBacklog() {
    var delivered = new AtomicInteger(0);
    try (var scheduler = new MonsterAiScheduler(
        100L, 1, THOUSAND_MONSTERS, 0L,
        () -> new MonsterAiScheduler.TargetSnapshot(7, 80, 0, true),
        event -> delivered.incrementAndGet(),
        null)) {
      registerNormalMonsters(scheduler, 1, THOUSAND_MONSTERS);
      var events = scheduler.tickOnce(1000L);
      check(events.size() == THOUSAND_MONSTERS,
          "千怪单帧 tick 应产生 1000 个事件，实际=" + events.size());
      check(delivered.get() == THOUSAND_MONSTERS,
          "千怪事件应全部投递，实际=" + delivered.get());
      check(scheduler.outboxPendingCount() == 0,
          "千怪派发完成后队列应归零，实际=" + scheduler.outboxPendingCount());
      check(scheduler.outboxDroppedCount() == 0,
          "正常千怪派发不应发生淘汰，实际=" + scheduler.outboxDroppedCount());
    }
  }

  private static void verifyConcurrentClearDuringDrain() throws Exception {
    var schedulerRef = new AtomicReference<MonsterAiScheduler>();
    var enteredDrain = new CountDownLatch(1);
    var allowResume = new CountDownLatch(1);
    var firstCallback = new AtomicBoolean(false);
    var drainError = new AtomicReference<Throwable>();

    try (var scheduler = new MonsterAiScheduler(
        () -> new MonsterAiScheduler.TargetSnapshot(7, 80, 0, true),
        event -> {
          if (firstCallback.compareAndSet(false, true)) {
            enqueuePendingDamage(schedulerRef.get(), 2, 50, 1005L);
            enteredDrain.countDown();
            awaitQuietly(allowResume);
          }
        },
        null)) {
      schedulerRef.set(scheduler);
      registerNormalMonsters(scheduler, 1, 51);

      Thread worker = new Thread(() -> {
        try {
          scheduler.applyDamage(1, 10.0, 1000L);
        } catch (Throwable failure) {
          drainError.set(failure);
        }
      }, "l043-concurrent-drain-worker");
      worker.start();

      check(enteredDrain.await(3L, TimeUnit.SECONDS), "工作线程应在限时内进入 drain");
      scheduler.clear();
      check(scheduler.outboxPendingCount() == 0,
          "并发 clear() 后队列应立即归零，实际=" + scheduler.outboxPendingCount());
      allowResume.countDown();
      worker.join(3000L);

      check(!worker.isAlive(), "工作线程应在并发 clear() 后正常退出");
      check(drainError.get() == null, "并发 clear() 不应引发异常: " + drainError.get());
      check(scheduler.outboxPendingCount() == 0,
          "并发退出后队列应保持归零，实际=" + scheduler.outboxPendingCount());
    }
  }

  private static void verifyConcurrentClearAndCapturePreservesSingleDrainer() throws Exception {
    var schedulerRef = new AtomicReference<MonsterAiScheduler>();
    var enteredDrain = new CountDownLatch(1);
    var allowResume = new CountDownLatch(1);
    var firstCallback = new AtomicBoolean(false);
    var activeDrainers = new AtomicInteger(0);
    var maxConcurrentDrainers = new AtomicInteger(0);
    var postClearSerials = new CopyOnWriteArrayList<Integer>();
    var drainError = new AtomicReference<Throwable>();

    try (var scheduler = new MonsterAiScheduler(
        () -> new MonsterAiScheduler.TargetSnapshot(7, 80, 0, true),
        event -> observeConcurrentDrain(
            event, schedulerRef, firstCallback, enteredDrain, allowResume,
            activeDrainers, maxConcurrentDrainers, postClearSerials),
        null)) {
      schedulerRef.set(scheduler);
      registerNormalMonsters(scheduler, 1, 21);

      Thread worker = startDamageWorker(scheduler, 1, 1000L, drainError);
      check(enteredDrain.await(3L, TimeUnit.SECONDS), "工作线程应在限时内进入 drain");

      scheduler.clear();
      check(scheduler.outboxPendingCount() == 0,
          "并发 clear() 后队列应立即归零，实际=" + scheduler.outboxPendingCount());

      registerNormalMonsters(scheduler, 2001, 3);
      enqueuePendingDamage(scheduler, 2001, 3, 1010L);
      allowResume.countDown();
      worker.join(3000L);

      check(!worker.isAlive(), "工作线程应在并发 clear+capture 后正常退出");
      check(drainError.get() == null, "并发 clear+capture 不应引发异常: " + drainError.get());
      check(maxConcurrentDrainers.get() == 1,
          "并发 clear+capture 期间最大在途 drain 线程数应保持为 1，实际=" + maxConcurrentDrainers.get());
      check(postClearSerials.equals(List.of(2001, 2002, 2003)),
          "clear() 后新事件应按 FIFO 完整投递无丢失，实际=" + postClearSerials);
      check(scheduler.outboxPendingCount() == 0,
          "并发 clear+capture 排空后队列应归零，实际=" + scheduler.outboxPendingCount());

      scheduler.register(new MonsterAiBrain(2004, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0L));
      scheduler.applyDamage(2004, 10.0, 1020L);
      check(postClearSerials.equals(List.of(2001, 2002, 2003, 2004)),
          "drain 退出复位后后续事件应正常投递，实际=" + postClearSerials);
      check(scheduler.outboxPendingCount() == 0,
          "后续事件投递完成后队列应归零，实际=" + scheduler.outboxPendingCount());
    }
  }

  private static void observeConcurrentDrain(
      MonsterAiBrain.AiEvent event,
      AtomicReference<MonsterAiScheduler> schedulerRef,
      AtomicBoolean firstCallback,
      CountDownLatch enteredDrain,
      CountDownLatch allowResume,
      AtomicInteger activeDrainers,
      AtomicInteger maxConcurrentDrainers,
      List<Integer> postClearSerials) {
    int active = activeDrainers.incrementAndGet();
    maxConcurrentDrainers.accumulateAndGet(active, Math::max);
    try {
      if (firstCallback.compareAndSet(false, true)) {
        enqueuePendingDamage(schedulerRef.get(), 2, 20, 1005L);
        enteredDrain.countDown();
        awaitQuietly(allowResume);
      } else {
        postClearSerials.add(event.serial());
      }
    } finally {
      activeDrainers.decrementAndGet();
    }
  }

  private static Thread startDamageWorker(
      MonsterAiScheduler scheduler, int serial, long nowMs, AtomicReference<Throwable> drainError) {
    Thread worker = new Thread(() -> {
      try {
        scheduler.applyDamage(serial, 10.0, nowMs);
      } catch (Throwable failure) {
        drainError.set(failure);
      }
    }, "l043-concurrent-single-drainer-worker");
    worker.start();
    return worker;
  }

  private static void registerNormalMonsters(
      MonsterAiScheduler scheduler, int startSerial, int count) {
    for (int i = 0; i < count; i++) {
      scheduler.register(
          new MonsterAiBrain(startSerial + i, MonsterAiBrain.Tier.NORMAL, 0, 0, 500, 0L));
    }
  }

  private static void enqueuePendingDamage(
      MonsterAiScheduler scheduler, int startSerial, int count, long nowMs) {
    for (int i = 0; i < count; i++) {
      scheduler.applyDamage(startSerial + i, 10.0, nowMs);
    }
  }

  private static boolean triggerInterruptedDrain(MonsterAiScheduler scheduler) {
    try {
      scheduler.applyDamage(1, 10.0, 1000L);
      return false;
    } catch (AssertionError expected) {
      return true;
    }
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      if (!latch.await(3L, TimeUnit.SECONDS)) {
        throw new IllegalStateException("等待并发唤醒超时");
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("等待并发唤醒被中断", interrupted);
    }
  }
}
