// 【模块职责】用有界守护线程池周期驱动怪物 AI 并发布状态同步包。
// 【上游入口与下游输出】房间绑定目标提供者与事件/封包回调；调用 P12ConditionalS2cCodec 编码 0x66DC。
// 【线程模型与不变量】start/stop 幂等且可安全 close()；守护线程命名清晰，测试退出绝不泄漏线程。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更调度频率或异常边界后须跑 PhaseCCombatAiRegression 确认无泄漏。
package org.jfzr.combat.ai;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Predicate;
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
  private final ConcurrentSkipListMap<Integer, MonsterAiBrain> brains = new ConcurrentSkipListMap<>();
  private static final int MAX_ATTACKERS = 4;
  private final Set<MonsterAiBrain> attackers = new HashSet<>();
  private final Predicate<MonsterAiBrain> windup = this::reserveWindup;
  private volatile int lastGranted;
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
    running.set(true);
    startWhenPopulated();
  }

  private synchronized void startWhenPopulated() {
    if (!running.get() || executor != null || !hasLivingActor()) {
      return;
    }
    ScheduledExecutorService pool =
        Executors.newScheduledThreadPool(threadCount, this::newDaemonThread);
    this.executor = pool;
    this.task =
        pool.scheduleAtFixedRate(
            () -> safeScheduledTick(pool), tickIntervalMs, tickIntervalMs, TimeUnit.MILLISECONDS);
  }

  public void stop() {
    ScheduledExecutorService pool;
    synchronized (this) {
      running.set(false);
      pool = detachTimer();
    }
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

  // Called only under the scheduler lock. Never wait for a worker while holding it.
  private ScheduledExecutorService detachTimer() {
    if (task != null) {
      task.cancel(false);
      task = null;
    }
    var prior = executor;
    executor = null;
    return prior;
  }

  private boolean hasLivingActor() {
    for (var brain : brains.values()) {
      synchronized (brain) {
        if (!brain.isDead()) {
          return true;
        }
      }
    }
    return false;
  }

  private synchronized void retireInactiveRoom(ScheduledExecutorService owner) {
    if (executor != owner || hasLivingActor()) {
      return;
    }
    detachTimer();
    owner.shutdown(); // The last tick retires itself without interrupting an observer.
    // A registration just before executor was cleared may have seen the old pool.
    startWhenPopulated();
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
    var previous = brains.put(brain.serial(), brain);
    if (previous != null && previous != brain) {
      freeWindup(previous);
    }
    if (running.get() && executor == null) {
      startWhenPopulated();
    }
  }

  public MonsterAiBrain unregister(int serial) {
    var removed = brains.remove(serial);
    freeWindup(removed);
    return removed;
  }

  public MonsterAiBrain brain(int serial) {
    return brains.get(serial);
  }

  public Collection<MonsterAiBrain> allBrains() {
    return List.copyOf(brains.values());
  }

  public void clear() {
    synchronized (attackers) {
      brains.clear();
      attackers.clear();
    }
  }

  public List<MonsterAiBrain.AiEvent> tickOnce(long nowMs) {
    if (!hasLivingActor()) {
      return List.of();
    }
    return tickLivingRoom(nowMs);
  }

  private List<MonsterAiBrain.AiEvent> tickLivingRoom(long nowMs) {
    TargetSnapshot provided = targetSupplier.get();
    TargetSnapshot target = provided == null ? TargetSnapshot.NONE : provided;
    Function<MonsterAiBrain, MonsterAiBrain.AiEvent> tick =
        brain -> brain.tick(nowMs, target.x(), target.z(), target.alive(), windup);
    List<MonsterAiBrain.AiEvent> events = new ArrayList<>();
    int cursor = lastGranted;
    tickGroup(brains.tailMap(cursor, false).values(), nowMs, tick, events);
    tickGroup(brains.headMap(cursor, true).values(), nowMs, tick, events);
    return List.copyOf(events);
  }

  private void tickGroup(Collection<MonsterAiBrain> group, long nowMs,
      Function<MonsterAiBrain, MonsterAiBrain.AiEvent> tick, List<MonsterAiBrain.AiEvent> events) {
    for (MonsterAiBrain brain : group) {
      var event = change(brain, nowMs, tick);
      if (event != null) {
        events.add(event);
      }
    }
  }

  private boolean reserveWindup(MonsterAiBrain brain) {
    synchronized (attackers) {
      if (brains.get(brain.serial()) != brain || attackers.size() >= MAX_ATTACKERS) {
        return false;
      }
      attackers.add(brain);
      lastGranted = brain.serial();
      return true;
    }
  }

  private void freeWindup(MonsterAiBrain brain) {
    synchronized (attackers) {
      attackers.remove(brain);
    }
  }

  private static boolean activeAttack(MonsterAiBrain.State state) {
    return state == MonsterAiBrain.State.TELEGRAPH || state == MonsterAiBrain.State.ATTACK
        || state == MonsterAiBrain.State.COMBO;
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
      if (brains.get(brain.serial()) != brain) {
        return null;
      }
      event = action.apply(brain);
      if ((event != null || brain.isDead()) && !activeAttack(brain.state())) {
        freeWindup(brain);
      }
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

  private void safeScheduledTick(ScheduledExecutorService owner) {
    if (executor != owner) {
      return;
    }
    if (!hasLivingActor()) {
      retireInactiveRoom(owner);
      return;
    }
    try {
      tickLivingRoom(System.currentTimeMillis());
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
