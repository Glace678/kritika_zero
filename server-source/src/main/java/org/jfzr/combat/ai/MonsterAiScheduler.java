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
import java.util.concurrent.atomic.AtomicLong;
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
  public static final int DEFAULT_MAX_ACTORS = 512;
  public static final long DEFAULT_TICK_BUDGET_NS = TimeUnit.MILLISECONDS.toNanos(10L);
  private static final long WARN_INTERVAL_NS = TimeUnit.SECONDS.toNanos(5L);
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

  private record TrackedWindow(AttackWindowSnapshot snapshot, long seq) {
    static final TrackedWindow EMPTY = new TrackedWindow(AttackWindowSnapshot.EMPTY, 0L);
  }

  private static final int MAX_TRACKED_TARGETS = 64;
  private static final AtomicLong ATTACK_WINDOW_SEQ = new AtomicLong();
  private static final Object ACTIVE_LOCK = new Object();
  private static final Set<MonsterAiScheduler> ACTIVE_SCHEDULERS =
      Collections.newSetFromMap(new WeakHashMap<>());

  private final Object attackWindowLock = new Object();
  private final LinkedHashMap<Integer, TrackedWindow> attackWindows =
      new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Integer, TrackedWindow> eldest) {
          return size() > MAX_TRACKED_TARGETS;
        }
      };

  private final long tickIntervalMs;
  private final int threadCount;
  private final int maxActors;
  private final long tickBudgetNanos;
  private final Supplier<TargetSnapshot> targetSupplier;
  private volatile Supplier<List<TargetSnapshot>> targetsSupplier;
  private final MonsterAiOutbox outbox;
  private final AtomicLong lastSupplierWarnNanos = new AtomicLong(Long.MIN_VALUE);
  private final AtomicLong lastActorWarnNanos = new AtomicLong(Long.MIN_VALUE);
  private final AtomicLong lastCapWarnNanos = new AtomicLong(Long.MIN_VALUE);
  private final long originNanos = System.nanoTime();
  private final Object clockLock = new Object();
  private long externalClockOriginMs = Long.MIN_VALUE;
  private long externalClockAnchorMs;
  private long scheduledClockOffsetMs;
  private long lastMonotonicMs = Long.MIN_VALUE;
  private static final class Registration {
    final MonsterAiBrain brain;
    private volatile long deadSeq;

    Registration(MonsterAiBrain brain, long deadSeq) {
      this.brain = brain;
      this.deadSeq = deadSeq;
    }

    boolean isDead() {
      return deadSeq > 0L;
    }

    long deadSeq() {
      return deadSeq;
    }

    void markDead(long seq) {
      if (this.deadSeq == 0L) {
        this.deadSeq = seq;
      }
    }
  }

  private final ConcurrentSkipListMap<Integer, Registration> brains = new ConcurrentSkipListMap<>();
  private final AtomicLong deathSeq = new AtomicLong();
  private static final int MAX_ATTACKERS = 4;
  private final Set<Registration> attackers = new HashSet<>();
  private volatile int lastGranted;
  private volatile int tickCursor;
  private volatile boolean resumeFromCursor;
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
    this(
        tickIntervalMs,
        threadCount,
        DEFAULT_MAX_ACTORS,
        DEFAULT_TICK_BUDGET_NS,
        targetSupplier,
        eventListener,
        packetEmitter);
  }

  public MonsterAiScheduler(
      long tickIntervalMs,
      int threadCount,
      int maxActors,
      long tickBudgetNanos,
      Supplier<TargetSnapshot> targetSupplier,
      Consumer<MonsterAiBrain.AiEvent> eventListener,
      Consumer<Packet> packetEmitter) {
    if (tickIntervalMs < 10L) {
      throw new IllegalArgumentException("tickIntervalMs must be >= 10");
    }
    if (maxActors < 1) {
      throw new IllegalArgumentException("maxActors must be >= 1");
    }
    if (tickBudgetNanos < 0L) {
      throw new IllegalArgumentException("tickBudgetNanos must be >= 0");
    }
    this.tickIntervalMs = tickIntervalMs;
    this.threadCount = Math.clamp(threadCount, 1, MAX_THREADS);
    this.maxActors = maxActors;
    this.tickBudgetNanos = tickBudgetNanos;
    this.targetSupplier = targetSupplier != null ? targetSupplier : () -> TargetSnapshot.NONE;
    this.targetsSupplier = wrapSingleTargetSupplier(targetSupplier);
    this.outbox = new MonsterAiOutbox(eventListener, packetEmitter);
  }

  public int maxActors() {
    return maxActors;
  }

  public long tickBudgetNanos() {
    return tickBudgetNanos;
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
    if (pool != null) {
      pool.shutdownNow();
      try {
        pool.awaitTermination(2L, TimeUnit.SECONDS);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        log.warn("[ai] Interrupted while stopping MonsterAiScheduler");
      }
    }
    outbox.clear();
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

  private boolean isRegistrationDead(Registration registration) {
    if (registration.isDead()) {
      return true;
    }
    var brain = registration.brain;
    synchronized (brain) {
      if (!brain.isDead()) {
        return false;
      }
    }
    registration.markDead(deathSeq.incrementAndGet());
    return true;
  }

  private int countLivingAndSyncDead() {
    int living = 0;
    for (var registration : brains.values()) {
      if (!isRegistrationDead(registration)) {
        living++;
      }
    }
    return living;
  }

  private boolean evictOldestDeadLocked() {
    Registration oldestDead = null;
    for (var registration : brains.values()) {
      if (!registration.isDead()) {
        continue;
      }
      if (oldestDead == null || registration.deadSeq() < oldestDead.deadSeq()) {
        oldestDead = registration;
      }
    }
    if (oldestDead == null) {
      return false;
    }
    brains.remove(oldestDead.brain.serial(), oldestDead);
    attackers.remove(oldestDead);
    return true;
  }

  private boolean hasLivingActor() {
    for (var registration : brains.values()) {
      if (!isRegistrationDead(registration)) {
        return true;
      }
    }
    return false;
  }

  private synchronized void retireInactiveRoom(ScheduledExecutorService owner) {
    if (executor != owner || hasLivingActor()) {
      return;
    }
    detachTimer();
    detachActiveScheduler();
    owner.shutdown(); // The last tick retires itself without interrupting an observer.
    // A registration just before executor was cleared may have seen the old pool.
    startWhenPopulated();
    if (hasLivingActor()) {
      attachActiveSchedulerIfTracked();
    }
  }

  @Override
  public void close() {
    stop();
  }

  public boolean isRunning() {
    return running.get();
  }

  public boolean register(MonsterAiBrain brain) {
    if (brain == null) {
      return false;
    }
    if (brains.get(brain.serial()) == null
        && brains.size() >= maxActors
        && countLivingAndSyncDead() >= maxActors) {
      warnCapacityReached(brain.serial());
      return false;
    }
    boolean alive;
    synchronized (brain) {
      long enteredMs = brain.stateEnteredMs();
      long rebasedMs = normalizeExternalNowMs(enteredMs, true);
      if (rebasedMs != enteredMs) {
        brain.rebaseClock(rebasedMs);
      }
      alive = !brain.isDead();
    }
    if (!insertRegistration(brain, alive)) {
      warnCapacityReached(brain.serial());
      return false;
    }
    if (alive) {
      attachActiveSchedulerIfTracked();
    }
    if (running.get() && executor == null) {
      startWhenPopulated();
    }
    return true;
  }

  private boolean insertRegistration(MonsterAiBrain brain, boolean alive) {
    synchronized (attackers) {
      var previous = brains.get(brain.serial());
      if (previous == null) {
        if (brains.size() >= maxActors && !evictOldestDeadLocked()) {
          return false;
        }
        long initialDeadSeq = alive ? 0L : deathSeq.incrementAndGet();
        brains.put(brain.serial(), new Registration(brain, initialDeadSeq));
        return true;
      }
      if (previous.brain != brain) {
        long initialDeadSeq = alive ? 0L : deathSeq.incrementAndGet();
        brains.put(brain.serial(), new Registration(brain, initialDeadSeq));
        attackers.remove(previous);
      } else if (!alive) {
        previous.markDead(deathSeq.incrementAndGet());
      }
      return true;
    }
  }

  private void warnCapacityReached(int serial) {
    if (shouldWarn(lastCapWarnNanos)) {
      log.warn("[ai] MonsterAiScheduler capacity reached (maxActors={}), rejecting serial {}",
          maxActors, serial);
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
    tickCursor = 0;
    resumeFromCursor = false;
    clearAttackWindows();
    outbox.clear();
  }

  public int outboxPendingCount() {
    return outbox.pendingSize();
  }

  public long outboxDroppedCount() {
    return outbox.droppedCount();
  }

  public AttackWindowSnapshot attackWindowSnapshot(int targetSerial) {
    return trackedAttackWindow(targetSerial).snapshot();
  }

  private TrackedWindow trackedAttackWindow(int targetSerial) {
    if (targetSerial <= 0) {
      return TrackedWindow.EMPTY;
    }
    synchronized (attackWindowLock) {
      return attackWindows.getOrDefault(targetSerial, TrackedWindow.EMPTY);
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
    TrackedWindow best = TrackedWindow.EMPTY;
    boolean bestLiving = false;
    for (MonsterAiScheduler scheduler : snapshot) {
      TrackedWindow candidate = scheduler.trackedAttackWindow(targetSerial);
      if (candidate.snapshot().hitWindowCount() <= 0L) {
        continue;
      }
      boolean living = scheduler.hasLivingActor();
      if (isPreferredWindow(candidate, living, best, bestLiving)) {
        best = candidate;
        bestLiving = living;
      }
    }
    return best.snapshot();
  }

  private static boolean isPreferredWindow(
      TrackedWindow candidate, boolean candidateLiving, TrackedWindow current, boolean currentLiving) {
    if (current.snapshot().hitWindowCount() <= 0L) {
      return true;
    }
    if (candidateLiving != currentLiving) {
      return candidateLiving;
    }
    if (candidate.seq() != current.seq()) {
      return candidate.seq() > current.seq();
    }
    return candidate.snapshot().lastWindowMs() > current.snapshot().lastWindowMs();
  }

  private void recordAttackWindow(int targetSerial, long nowMs) {
    long seq = ATTACK_WINDOW_SEQ.incrementAndGet();
    synchronized (attackWindowLock) {
      TrackedWindow prevTracked = attackWindows.get(targetSerial);
      AttackWindowSnapshot prev = prevTracked == null ? null : prevTracked.snapshot();
      long firstMs = prev == null ? nowMs : Math.min(prev.firstWindowMs(), nowMs);
      long lastMs = prev == null ? nowMs : Math.max(prev.lastWindowMs(), nowMs);
      long count = prev == null ? 1L : prev.hitWindowCount() + 1L;
      attackWindows.put(
          targetSerial, new TrackedWindow(new AttackWindowSnapshot(targetSerial, count, firstMs, lastMs), seq));
    }
    synchronized (ACTIVE_LOCK) {
      ACTIVE_SCHEDULERS.add(this);
    }
  }

  private void attachActiveSchedulerIfTracked() {
    boolean tracked;
    synchronized (attackWindowLock) {
      tracked = !attackWindows.isEmpty();
    }
    if (tracked) {
      synchronized (ACTIVE_LOCK) {
        ACTIVE_SCHEDULERS.add(this);
      }
    }
  }

  private void detachActiveScheduler() {
    synchronized (ACTIVE_LOCK) {
      ACTIVE_SCHEDULERS.remove(this);
    }
  }

  private void clearAttackWindows() {
    synchronized (attackWindowLock) {
      attackWindows.clear();
    }
    detachActiveScheduler();
  }

  public List<MonsterAiBrain.AiEvent> tickOnce(long nowMs) {
    if (!hasLivingActor()) {
      return List.of();
    }
    return tickLivingRoom(normalizeTickNowMs(nowMs));
  }

  private static final class TickFrame {
    final long startNanos = System.nanoTime();
    int processed;
    int lastSerial;
    boolean budgetExceeded;
    Error deferredError;
  }

  private List<MonsterAiBrain.AiEvent> tickLivingRoom(long nowMs) {
    recordMonotonicNowMs(nowMs);
    List<TargetSnapshot> candidates = resolveTargetSnapshots();
    List<MonsterAiBrain.AiEvent> events = new ArrayList<>();
    int cursor = resumeFromCursor ? tickCursor : lastGranted;
    TickFrame frame = new TickFrame();
    tickGroup(brains.tailMap(cursor, false).values(), nowMs, candidates, events, frame);
    if (!frame.budgetExceeded) {
      tickGroup(brains.headMap(cursor, true).values(), nowMs, candidates, events, frame);
    }
    if (frame.budgetExceeded) {
      tickCursor = frame.lastSerial;
      resumeFromCursor = true;
    } else {
      resumeFromCursor = false;
    }
    if (frame.deferredError != null) {
      throw frame.deferredError;
    }
    return List.copyOf(events);
  }

  private static List<TargetSnapshot> filterValidTargets(List<TargetSnapshot> provided) {
    if (provided == null || provided.isEmpty()) { return List.of(); }
    List<TargetSnapshot> valid = new ArrayList<>(provided.size());
    for (TargetSnapshot c : provided) { if (TargetSnapshot.isValid(c)) { valid.add(c); } }
    return valid;
  }

  private List<TargetSnapshot> resolveTargetSnapshots() {
    try {
      return filterValidTargets(targetsSupplier.get());
    } catch (RuntimeException failure) {
      if (shouldWarn(lastSupplierWarnNanos)) {
        log.warn("[ai] Target supplier failed; degrading to TargetSnapshot.NONE", failure);
      }
      return List.of();
    }
  }

  private void tickGroup(Collection<Registration> group, long nowMs,
      List<TargetSnapshot> candidates, List<MonsterAiBrain.AiEvent> events, TickFrame frame) {
    for (var registration : group) {
      if (isRegistrationDead(registration)) {
        continue;
      }
      tickSingleActor(registration, nowMs, candidates, events, frame);
      frame.processed++;
      frame.lastSerial = registration.brain.serial();
      if (isBudgetExceeded(frame)) {
        frame.budgetExceeded = true;
        return;
      }
    }
  }

  private void tickSingleActor(Registration registration, long nowMs,
      List<TargetSnapshot> candidates, List<MonsterAiBrain.AiEvent> events, TickFrame frame) {
    try {
      var event = change(registration, true, brain -> brain.tick(
          nowMs, candidates, ignored -> reserveWindup(registration)));
      if (event != null) {
        events.add(event);
      }
    } catch (RuntimeException failure) {
      if (shouldWarn(lastActorWarnNanos)) {
        log.warn("[ai] Monster tick failed for serial {}", registration.brain.serial(), failure);
      }
    } catch (VirtualMachineError fatal) {
      throw fatal;
    } catch (Error error) {
      if (frame.deferredError == null) {
        frame.deferredError = error;
      } else {
        frame.deferredError.addSuppressed(error);
      }
    }
  }

  private boolean isBudgetExceeded(TickFrame frame) {
    return frame.processed > 0
        && tickBudgetNanos > 0L
        && System.nanoTime() - frame.startNanos >= tickBudgetNanos;
  }

  private static boolean shouldWarn(AtomicLong lastWarnNanos) {
    long now = System.nanoTime();
    long prev = lastWarnNanos.get();
    return (prev == Long.MIN_VALUE || now - prev >= WARN_INTERVAL_NS)
        && lastWarnNanos.compareAndSet(prev, now);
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
    boolean deadAfterAction;
    int hitTargetSerial = 0;
    synchronized (brain) {
      if (!current(registration)) {
        return null;
      }
      event = action.apply(brain);
      deadAfterAction = brain.isDead();
      if ((event != null || deadAfterAction) && !activeAttack(brain.state())) {
        freeWindup(registration);
      }
      if (event == null || !current(registration)) {
        if (deadAfterAction) {
          registration.markDead(deathSeq.incrementAndGet());
        }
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
    try {
      if (deliver) {
        outbox.drain();
      }
    } finally {
      if (deadAfterAction) {
        registration.markDead(deathSeq.incrementAndGet());
      }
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
