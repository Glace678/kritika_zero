// 【模块职责】用有界守护线程池周期驱动怪物 AI 并发布状态同步包。
// 【上游入口与下游输出】房间绑定目标提供者与事件/封包回调；调用 P12ConditionalS2cCodec 编码 0x66DC。
// 【线程模型与不变量】start/stop 幂等且可安全 close()；守护线程命名清晰，测试退出绝不泄漏线程。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更调度频率或异常边界后须跑 PhaseCCombatAiRegression 确认无泄漏。
package org.jfzr.combat.ai;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.HashSet;
import java.util.Set;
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
  private static final long WALL_CLOCK_THRESHOLD_MS = 1_000_000_000_000L;
  private static final long MAX_EXTERNAL_FORWARD_SKEW_MS = 60_000L;

  public record TargetSnapshot(int serial, double x, double z, boolean alive) {
    public static final TargetSnapshot NONE = new TargetSnapshot(0, 0.0, 0.0, false);

    public boolean isValid() {
      return alive && serial > 0 && Double.isFinite(x) && Double.isFinite(z);
    }

    public static boolean isValid(TargetSnapshot target) {
      return target != null && target.isValid();
    }
  }

  public record AttackWindowSnapshot(
      int targetSerial, long hitWindowCount, long firstWindowMs, long lastWindowMs) {
    public static final AttackWindowSnapshot EMPTY = new AttackWindowSnapshot(0, 0L, 0L, 0L);
  }

  private static final int MAX_TRACKED_TARGETS = 64;
  private static final Object ACTIVE_LOCK = new Object();
  private static final Set<MonsterAiScheduler> ACTIVE_SCHEDULERS =
      Collections.newSetFromMap(new WeakHashMap<>());

  private final Object attackWindowLock = new Object();
  private final LinkedHashMap<Integer, AttackWindowSnapshot> attackWindows =
      new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Integer, AttackWindowSnapshot> eldest) {
          return size() > MAX_TRACKED_TARGETS;
        }
      };

  private final long tickIntervalMs;
  private final int threadCount;
  private volatile Supplier<List<TargetSnapshot>> targetsSupplier;
  private final MonsterAiOutbox outbox;
  private final long originNanos = System.nanoTime();
  private final Object clockLock = new Object();
  private long externalClockOriginMs = Long.MIN_VALUE;
  private long externalClockAnchorMs;
  private long scheduledClockOffsetMs;
  private long lastMonotonicMs = Long.MIN_VALUE;
  private static final class Registration {
    final MonsterAiBrain brain;

    Registration(MonsterAiBrain brain) {
      this.brain = brain;
    }
  }

  private final ConcurrentSkipListMap<Integer, Registration> brains = new ConcurrentSkipListMap<>();
  private static final int MAX_ATTACKERS = 4;
  private final Set<Registration> attackers = new HashSet<>();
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
    this.targetsSupplier = wrapSingleTargetSupplier(targetSupplier);
    this.outbox = new MonsterAiOutbox(eventListener, packetEmitter);
  }

  public static MonsterAiScheduler withMultiTargets(
      Supplier<List<TargetSnapshot>> targetsSupplier,
      Consumer<MonsterAiBrain.AiEvent> eventListener,
      Consumer<Packet> packetEmitter) {
    return withMultiTargets(DEFAULT_TICK_MS, 1, targetsSupplier, eventListener, packetEmitter);
  }

  public static MonsterAiScheduler withMultiTargets(
      long tickIntervalMs,
      int threadCount,
      Supplier<List<TargetSnapshot>> targetsSupplier,
      Consumer<MonsterAiBrain.AiEvent> eventListener,
      Consumer<Packet> packetEmitter) {
    MonsterAiScheduler scheduler =
        new MonsterAiScheduler(tickIntervalMs, threadCount, null, eventListener, packetEmitter);
    return scheduler.setTargetsSupplier(targetsSupplier);
  }

  public MonsterAiScheduler setTargetsSupplier(Supplier<List<TargetSnapshot>> targetsSupplier) {
    this.targetsSupplier = targetsSupplier != null ? targetsSupplier : List::of;
    return this;
  }

  private static Supplier<List<TargetSnapshot>> wrapSingleTargetSupplier(
      Supplier<TargetSnapshot> singleSupplier) {
    if (singleSupplier == null) {
      return List::of;
    }
    return () -> {
      TargetSnapshot provided = singleSupplier.get();
      return TargetSnapshot.isValid(provided) ? List.of(provided) : List.of();
    };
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
    clearAttackWindows();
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
    for (var registration : brains.values()) {
      var brain = registration.brain;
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
    synchronized (brain) {
      long enteredMs = brain.stateEnteredMs();
      long rebasedMs = normalizeExternalNowMs(enteredMs, true);
      if (rebasedMs != enteredMs) {
        brain.rebaseClock(rebasedMs);
      }
    }
    synchronized (attackers) {
      var previous = brains.get(brain.serial());
      if (previous == null || previous.brain != brain) {
        brains.put(brain.serial(), new Registration(brain));
        attackers.remove(previous);
      }
    }
    if (running.get() && executor == null) {
      startWhenPopulated();
    }
  }

  public MonsterAiBrain unregister(int serial) {
    synchronized (attackers) {
      var removed = brains.remove(serial);
      attackers.remove(removed);
      return removed == null ? null : removed.brain;
    }
  }

  public MonsterAiBrain brain(int serial) {
    var registration = brains.get(serial);
    return registration == null ? null : registration.brain;
  }

  public Collection<MonsterAiBrain> allBrains() {
    return brains.values().stream().map(registration -> registration.brain).toList();
  }

  public void clear() {
    synchronized (attackers) {
      brains.clear();
      attackers.clear();
    }
    clearAttackWindows();
  }

  public AttackWindowSnapshot attackWindowSnapshot(int targetSerial) {
    if (targetSerial <= 0) {
      return AttackWindowSnapshot.EMPTY;
    }
    synchronized (attackWindowLock) {
      return attackWindows.getOrDefault(targetSerial, AttackWindowSnapshot.EMPTY);
    }
  }

  public static AttackWindowSnapshot latestAttackWindowSnapshot(int targetSerial) {
    if (targetSerial <= 0) {
      return AttackWindowSnapshot.EMPTY;
    }
    List<MonsterAiScheduler> snapshot;
    synchronized (ACTIVE_LOCK) {
      if (ACTIVE_SCHEDULERS.isEmpty()) {
        return AttackWindowSnapshot.EMPTY;
      }
      snapshot = new ArrayList<>(ACTIVE_SCHEDULERS);
    }
    AttackWindowSnapshot best = AttackWindowSnapshot.EMPTY;
    for (MonsterAiScheduler scheduler : snapshot) {
      AttackWindowSnapshot candidate = scheduler.attackWindowSnapshot(targetSerial);
      if (isNewerWindow(candidate, best)) {
        best = candidate;
      }
    }
    return best;
  }

  private static boolean isNewerWindow(
      AttackWindowSnapshot candidate, AttackWindowSnapshot current) {
    if (candidate.hitWindowCount() != current.hitWindowCount()) {
      return candidate.hitWindowCount() > current.hitWindowCount();
    }
    return candidate.lastWindowMs() > current.lastWindowMs();
  }

  private void recordAttackWindow(int targetSerial, long nowMs) {
    synchronized (attackWindowLock) {
      AttackWindowSnapshot prev = attackWindows.get(targetSerial);
      long firstMs = prev == null ? nowMs : Math.min(prev.firstWindowMs(), nowMs);
      long lastMs = prev == null ? nowMs : Math.max(prev.lastWindowMs(), nowMs);
      long count = prev == null ? 1L : prev.hitWindowCount() + 1L;
      attackWindows.put(
          targetSerial, new AttackWindowSnapshot(targetSerial, count, firstMs, lastMs));
    }
    synchronized (ACTIVE_LOCK) {
      ACTIVE_SCHEDULERS.add(this);
    }
  }

  private void clearAttackWindows() {
    synchronized (attackWindowLock) {
      attackWindows.clear();
    }
    synchronized (ACTIVE_LOCK) {
      ACTIVE_SCHEDULERS.remove(this);
    }
  }

  public List<MonsterAiBrain.AiEvent> tickOnce(long nowMs) {
    if (!hasLivingActor()) {
      return List.of();
    }
    return tickLivingRoom(normalizeTickNowMs(nowMs));
  }

  private List<MonsterAiBrain.AiEvent> tickLivingRoom(long nowMs) {
    recordMonotonicNowMs(nowMs);
    List<TargetSnapshot> candidates = filterValidTargets(targetsSupplier.get());
    List<MonsterAiBrain.AiEvent> events = new ArrayList<>();
    int cursor = lastGranted;
    tickGroup(brains.tailMap(cursor, false).values(), nowMs, candidates, events);
    tickGroup(brains.headMap(cursor, true).values(), nowMs, candidates, events);
    return List.copyOf(events);
  }

  private static List<TargetSnapshot> filterValidTargets(List<TargetSnapshot> provided) {
    if (provided == null || provided.isEmpty()) {
      return List.of();
    }
    List<TargetSnapshot> valid = new ArrayList<>(provided.size());
    for (TargetSnapshot candidate : provided) {
      if (TargetSnapshot.isValid(candidate)) {
        valid.add(candidate);
      }
    }
    return valid;
  }

  private void tickGroup(Collection<Registration> group, long nowMs,
      List<TargetSnapshot> candidates, List<MonsterAiBrain.AiEvent> events) {
    for (var registration : group) {
      var event = change(registration, true, brain -> brain.tick(
          nowMs, candidates, ignored -> reserveWindup(registration)));
      if (event != null) {
        events.add(event);
      }
    }
  }

  private boolean current(Registration registration) {
    return brains.get(registration.brain.serial()) == registration;
  }

  private boolean reserveWindup(Registration registration) {
    synchronized (attackers) {
      if (!current(registration) || attackers.size() >= MAX_ATTACKERS) {
        return false;
      }
      attackers.add(registration);
      lastGranted = registration.brain.serial();
      return true;
    }
  }

  private void freeWindup(Registration registration) {
    synchronized (attackers) {
      attackers.remove(registration);
    }
  }

  private static boolean activeAttack(MonsterAiBrain.State state) {
    return state == MonsterAiBrain.State.TELEGRAPH || state == MonsterAiBrain.State.ATTACK
        || state == MonsterAiBrain.State.COMBO;
  }

  public MonsterAiBrain.AiEvent applyDamage(int serial, double amount, long nowMs) {
    var registration = brains.get(serial);
    if (registration == null) {
      return null;
    }
    long normalizedNowMs = normalizeExternalNowMs(nowMs, false);
    recordMonotonicNowMs(normalizedNowMs);
    return change(registration, false, brain -> brain.applyDamage(amount, normalizedNowMs));
  }

  public MonsterAiBrain.AiEvent applyDamage(
      int serial, int attackerSerial, double amount, long nowMs) {
    var registration = brains.get(serial);
    if (registration == null) {
      return null;
    }
    long normalizedNowMs = normalizeExternalNowMs(nowMs, false);
    recordMonotonicNowMs(normalizedNowMs);
    return change(
        registration,
        false,
        brain -> brain.applyDamage(attackerSerial, amount, normalizedNowMs));
  }

  public MonsterAiBrain.AiEvent tryInterrupt(int serial, long nowMs) {
    var registration = brains.get(serial);
    if (registration == null) {
      return null;
    }
    long normalizedNowMs = normalizeExternalNowMs(nowMs, false);
    recordMonotonicNowMs(normalizedNowMs);
    return change(registration, false, brain -> brain.tryInterrupt(normalizedNowMs));
  }

  private MonsterAiBrain.AiEvent change(Registration registration,
      boolean trackAttackWindow, Function<MonsterAiBrain, MonsterAiBrain.AiEvent> action) {
    var brain = registration.brain;
    MonsterAiBrain.AiEvent event;
    boolean deliver;
    int hitTargetSerial = 0;
    synchronized (brain) {
      if (!current(registration)) {
        return null;
      }
      event = action.apply(brain);
      if ((event != null || brain.isDead()) && !activeAttack(brain.state())) {
        freeWindup(registration);
      }
      if (event == null || !current(registration)) {
        return null;
      }
      if (trackAttackWindow
          && event.toState() == MonsterAiBrain.State.ATTACK
          && brain.isLastAttackInHitWindow()) {
        hitTargetSerial = brain.currentTargetSerial();
      }
      deliver = outbox.capture(brain, event, event.timestampMs(), () -> current(registration));
    }
    if (hitTargetSerial > 0) {
      recordAttackWindow(hitTargetSerial, event.timestampMs());
    }
    if (deliver) {
      outbox.drain();
    }
    return event;
  }

  private long normalizeTickNowMs(long rawNowMs) {
    if (rawNowMs < WALL_CLOCK_THRESHOLD_MS) {
      return rawNowMs;
    }
    synchronized (clockLock) {
      return running.get() ? nextScheduledNowMsLocked() : mapExternalClockLocked(rawNowMs);
    }
  }

  private long normalizeExternalNowMs(long rawNowMs, boolean preserveOlderWhenRunning) {
    synchronized (clockLock) {
      if (running.get()) {
        long scheduledNowMs = nextScheduledNowMsLocked();
        return preserveOlderWhenRunning && rawNowMs <= scheduledNowMs ? rawNowMs : scheduledNowMs;
      }
      long floor = lastMonotonicMs == Long.MIN_VALUE ? 0L : lastMonotonicMs;
      boolean external = rawNowMs >= WALL_CLOCK_THRESHOLD_MS
          || (rawNowMs > floor && rawNowMs - floor > MAX_EXTERNAL_FORWARD_SKEW_MS);
      return external ? mapExternalClockLocked(rawNowMs) : rawNowMs;
    }
  }

  private long mapExternalClockLocked(long rawNowMs) {
    long floor = lastMonotonicMs == Long.MIN_VALUE ? 0L : lastMonotonicMs;
    if (externalClockOriginMs != Long.MIN_VALUE && rawNowMs >= externalClockOriginMs) {
      long delta = rawNowMs - externalClockOriginMs;
      if (delta <= Long.MAX_VALUE - externalClockAnchorMs
          && externalClockAnchorMs + delta - floor <= MAX_EXTERNAL_FORWARD_SKEW_MS) {
        return Math.max(floor, externalClockAnchorMs + delta);
      }
    } else if (externalClockOriginMs != Long.MIN_VALUE) {
      return Math.max(floor, externalClockAnchorMs);
    }
    externalClockOriginMs = rawNowMs;
    externalClockAnchorMs = floor;
    return floor;
  }

  private long nextScheduledNowMs() {
    synchronized (clockLock) {
      return nextScheduledNowMsLocked();
    }
  }

  private long nextScheduledNowMsLocked() {
    long base = monotonicNowMs();
    long candidate = base + scheduledClockOffsetMs;
    if (lastMonotonicMs != Long.MIN_VALUE && candidate < lastMonotonicMs) {
      scheduledClockOffsetMs = lastMonotonicMs - base;
      candidate = lastMonotonicMs;
    }
    lastMonotonicMs = Math.max(lastMonotonicMs, candidate);
    return candidate;
  }

  private void recordMonotonicNowMs(long nowMs) {
    synchronized (clockLock) {
      if (nowMs > lastMonotonicMs) {
        lastMonotonicMs = nowMs;
      }
    }
  }

  private long monotonicNowMs() {
    return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - originNanos));
  }

  private void safeScheduledTick(ScheduledExecutorService owner) {
    if (executor != owner) {
      return;
    }
    try {
      if (!hasLivingActor()) {
        retireInactiveRoom(owner);
        return;
      }
      tickLivingRoom(nextScheduledNowMs());
    } catch (VirtualMachineError fatal) {
      log.error("[ai] Fatal VM error during scheduled tick", fatal);
      throw fatal;
    } catch (Throwable failure) {
      log.error("[ai] Scheduled tick failed", failure);
    }
  }

  private Thread newDaemonThread(Runnable runnable) {
    Thread thread = new Thread(runnable, "jfzr-monster-ai-" + threadSeq.getAndIncrement());
    thread.setDaemon(true);
    return thread;
  }
}
