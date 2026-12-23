// 【模块职责】用有界守护线程池周期驱动怪物 AI 并发布状态同步包。
// 【上游入口与下游输出】房间绑定目标提供者与事件/封包回调；调用 P12ConditionalS2cCodec 编码 0x66DC。
// 【线程模型与不变量】start/stop 幂等且可安全 close()；守护线程命名清晰，测试退出绝不泄漏线程。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更调度频率或异常边界后须跑 PhaseCCombatAiRegression 确认无泄漏。
package org.jfzr.combat.ai;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.jfzr.protocol.Packet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Bounded daemon scheduler that ticks registered {@link MonsterAiBrain} instances and emits
 * {@code 0x66DC ActionSyncPacket} frames through {@link P12ConditionalS2cCodec} on transitions.
 */
public final class MonsterAiScheduler implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(MonsterAiScheduler.class);
  private static final long DEFAULT_TICK_MS = 100L;
  private static final int MAX_THREADS = 4;

  public record TargetSnapshot(int serial, double x, double z, boolean alive) {
    public static final TargetSnapshot NONE = new TargetSnapshot(0, 0.0, 0.0, false);
  }

  private final long tickIntervalMs;
  private final int threadCount;
  private final Supplier<TargetSnapshot> targetSupplier;
  private final MonsterAiOutbox outbox;
  private final ConcurrentHashMap<Integer, MonsterAiBrain> brains = new ConcurrentHashMap<>();
  private final AtomicInteger threadSeq = new AtomicInteger(1);
  private final AtomicBoolean running = new AtomicBoolean(false);
  private volatile ScheduledExecutorService executor;
  private volatile ScheduledFuture<?> task;

  public MonsterAiScheduler(
      Supplier<TargetSnapshot> targetSupplier,
      Consumer<MonsterAiBrain.AiEvent> eventListener,
      Consumer<Packet> packetEmitter) {
    this(DEFAULT_TICK_MS, 1, targetSupplier, eventListener, packetEmitter);
  }

  public MonsterAiScheduler(
      long tickIntervalMs,
      int threadCount,
      Supplier<TargetSnapshot> targetSupplier,
      Consumer<MonsterAiBrain.AiEvent> eventListener,
      Consumer<Packet> packetEmitter) {
    if (tickIntervalMs < 10L) {
      throw new IllegalArgumentException("tickIntervalMs must be >= 10");
    }
    this.tickIntervalMs = tickIntervalMs;
    this.threadCount = Math.clamp(threadCount, 1, MAX_THREADS);
    this.targetSupplier = targetSupplier != null ? targetSupplier : () -> TargetSnapshot.NONE;
    this.outbox = new MonsterAiOutbox(eventListener, packetEmitter);
  }

  public synchronized void start() {
    if (!running.compareAndSet(false, true)) {
      return;
    }
    ScheduledExecutorService pool =
        Executors.newScheduledThreadPool(threadCount, this::newDaemonThread);
    this.executor = pool;
    this.task =
        pool.scheduleAtFixedRate(
            this::safeScheduledTick, tickIntervalMs, tickIntervalMs, TimeUnit.MILLISECONDS);
  }

  public synchronized void stop() {
    if (!running.compareAndSet(true, false)) {
      return;
    }
    ScheduledFuture<?> currentTask = this.task;
    this.task = null;
    if (currentTask != null) {
      currentTask.cancel(false);
    }
    ScheduledExecutorService pool = this.executor;
    this.executor = null;
    if (pool == null) {
      return;
    }
    pool.shutdownNow();
    try {
      pool.awaitTermination(2L, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      log.warn("[ai] Interrupted while stopping MonsterAiScheduler");
    }
  }

  @Override
  public void close() {
    stop();
  }

  public boolean isRunning() {
    return running.get();
  }

  public void register(MonsterAiBrain brain) {
    if (brain == null) {
      return;
    }
    brains.put(brain.serial(), brain);
  }

  public MonsterAiBrain unregister(int serial) {
    return brains.remove(serial);
  }

  public MonsterAiBrain brain(int serial) {
    return brains.get(serial);
  }

  public Collection<MonsterAiBrain> allBrains() {
    return List.copyOf(brains.values());
  }

  public void clear() {
    brains.clear();
  }

  public List<MonsterAiBrain.AiEvent> tickOnce(long nowMs) {
    if (brains.isEmpty()) {
      return List.of();
    }
    TargetSnapshot provided = targetSupplier.get();
    TargetSnapshot target = provided == null ? TargetSnapshot.NONE : provided;
    Function<MonsterAiBrain, MonsterAiBrain.AiEvent> tick =
        brain -> brain.tick(nowMs, target.x(), target.z(), target.alive());
    List<MonsterAiBrain.AiEvent> events = new ArrayList<>();
    for (MonsterAiBrain brain : brains.values()) {
      var event = change(brain, nowMs, tick);
      if (event != null) {
        events.add(event);
      }
    }
    return List.copyOf(events);
  }

  public MonsterAiBrain.AiEvent applyDamage(int serial, double amount, long nowMs) {
    var brain = brains.get(serial);
    return brain == null ? null : change(brain, nowMs, current -> current.applyDamage(amount, nowMs));
  }

  public MonsterAiBrain.AiEvent tryInterrupt(int serial, long nowMs) {
    var brain = brains.get(serial);
    return brain == null ? null : change(brain, nowMs, current -> current.tryInterrupt(nowMs));
  }

  private MonsterAiBrain.AiEvent change(MonsterAiBrain brain, long nowMs,
      Function<MonsterAiBrain, MonsterAiBrain.AiEvent> action) {
    MonsterAiBrain.AiEvent event;
    boolean deliver;
    synchronized (brain) {
      event = action.apply(brain);
      if (event == null) {
        return null;
      }
      deliver = outbox.capture(brain, event, nowMs);
    }
    if (deliver) {
      outbox.drain();
    }
    return event;
  }

  private void safeScheduledTick() {
    try {
      tickOnce(System.currentTimeMillis());
    } catch (RuntimeException failure) {
      log.warn("[ai] Tick failed: {}", failure.getMessage());
    }
  }

  private Thread newDaemonThread(Runnable runnable) {
    Thread thread = new Thread(runnable, "jfzr-monster-ai-" + threadSeq.getAndIncrement());
    thread.setDaemon(true);
    return thread;
  }
}
