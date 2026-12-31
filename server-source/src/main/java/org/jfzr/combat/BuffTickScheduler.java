// 【模块职责】周期调度服务端增益持续时间、DoT/HoT 跳数、叠加过期及地板效果。
// 【上游入口与下游输出】接收技能与 P12CombatReports 的 Buff/Floor 变更；经回调发布 0x7E42 与 HP 增量。
// 【线程模型与不变量】并发表与方法同步保障一致性；守护线程池支持 start/stop/close，不泄漏测试线程。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更叠加、到期或 0x7E42 编码后须重跑 PhaseCCombatAiRegression。
package org.jfzr.combat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.Packet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Authoritative server-side Buff duration, stack, DoT/HoT, expiry, and floor-effect scheduler.
 * Emits {@code 0x7E42 ChangeBuffDuration} updates via a pluggable packet emitter callback.
 */
public final class BuffTickScheduler implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(BuffTickScheduler.class);
  private static final long DEFAULT_TICK_MS = 200L;
  private static final int MAX_FLOORS = 4096;
  private static final int MAX_FLOORS_PER_OWNER = 64;
  private static final long MAX_FLOOR_DURATION_MS = 600_000L;
  private static final long WALL_CLOCK_THRESHOLD_MS = 1_000_000_000_000L;

  public record BuffSpec(
      String buffId,
      String category,
      int level,
      int maxStacks,
      long durationMs,
      long tickIntervalMs,
      double dotPerStack,
      double hotPerStack,
      Map<String, Double> statDeltas,
      boolean refreshOnStack,
      boolean global) {
    public BuffSpec {
      if (!Double.isFinite(dotPerStack) || !Double.isFinite(hotPerStack)
          || dotPerStack < 0.0 || hotPerStack < 0.0) {
        throw new IllegalArgumentException("dotPerStack and hotPerStack must be finite and >= 0");
      }
      if (durationMs < 0L || tickIntervalMs < 0L) {
        throw new IllegalArgumentException("durationMs and tickIntervalMs must be >= 0");
      }
      statDeltas = statDeltas == null ? Map.of() : Map.copyOf(statDeltas);
      for (double delta : statDeltas.values()) {
        if (!Double.isFinite(delta)) {
          throw new IllegalArgumentException("statDeltas values must be finite");
        }
      }
      category = category == null ? "" : category;
      maxStacks = Math.max(1, maxStacks);
      level = Math.max(1, level);
    }
  }

  public record BuffSnapshot(
      int actorSerial, int buffSerial, String buffId, String category,
      int level, int stacks, long endTimeMs, float remainingSec) {}

  public record FloorEffect(
      int ownerSerial, int floorSerial, String floorId,
      float posX, float posY, float posZ, float dirX, float dirY, float dirZ,
      long endTimeMs, boolean enabled) {}

  public record TickEffect(
      int actorSerial, int buffSerial, String buffId,
      double deltaHp, double newHp, boolean expired, int remainingStacks) {}

  private static final class ActiveBuff {
    final int actorSerial;
    final int buffSerial;
    final int casterSerial;
    final BuffSpec spec;
    int stacks;
    long endTimeMs;
    long nextTickMs;

    ActiveBuff(int actorSerial, int buffSerial, int casterSerial, BuffSpec spec, long nowMs) {
      this.actorSerial = actorSerial;
      this.buffSerial = buffSerial;
      this.casterSerial = casterSerial;
      this.spec = spec;
      this.stacks = 1;
      this.endTimeMs =
          spec.durationMs() > 0L ? saturatingAdd(nowMs, spec.durationMs()) : Long.MAX_VALUE;
      this.nextTickMs =
          spec.tickIntervalMs() > 0L ? saturatingAdd(nowMs, spec.tickIntervalMs()) : Long.MAX_VALUE;
    }

    boolean isPermanent() {
      return spec.durationMs() == 0L;
    }

    boolean isExpired(long nowMs) {
      return !isPermanent() && nowMs >= endTimeMs;
    }

    private float remainingSeconds(long nowMs) {
      return isPermanent() || endTimeMs == Long.MAX_VALUE
          ? 0.0F
          : Math.max(0.0F, (endTimeMs - nowMs) / 1000.0F);
    }

    BuffSnapshot snapshot(long nowMs) {
      float rem = remainingSeconds(nowMs);
      return new BuffSnapshot(
          actorSerial, buffSerial, spec.buffId(), spec.category(), spec.level(), stacks, endTimeMs, rem);
    }

    P12ConditionalS2cCodec.BuffDurationEntry wireEntry(long nowMs, boolean removed) {
      float dur = spec.durationMs() > 0L ? spec.durationMs() / 1000.0F : 0.0F;
      float rem = removed ? 0.0F : remainingSeconds(nowMs);
      return new P12ConditionalS2cCodec.BuffDurationEntry(
          buffSerial, (int) OpcodeHash.hash(spec.buffId()), removed ? 0 : stacks, rem, dur);
    }
  }

  private record ActorHp(double hp, double maxHp) {}

  private record FloorKey(int ownerSerial, int floorSerial) {}

  private record OwnerFloorActivity(long lastWriteMs, long lastWriteSeq) {}

  private static final OwnerFloorActivity UNKNOWN_FLOOR_ACTIVITY =
      new OwnerFloorActivity(Long.MIN_VALUE, Long.MIN_VALUE);

  private record PendingActorDispatch(
      int actorSerial,
      List<TickEffect> effects,
      List<P12ConditionalS2cCodec.BuffDurationEntry> wireUpdates) {}

  private record DispatchItem(
      long expectedEpoch,
      List<TickEffect> effects,
      List<P12ConditionalS2cCodec.BuffDurationEntry> wireUpdates) {}

  private static final class ActorDispatchChannel {
    final ConcurrentLinkedQueue<DispatchItem> queue = new ConcurrentLinkedQueue<>();
    final AtomicBoolean draining = new AtomicBoolean(false);
  }

  private record DispatchTarget(int actorSerial, ActorDispatchChannel channel) {}

  private final long tickIntervalMs;
  private final long wallOriginMs = System.currentTimeMillis();
  private final long nanoOrigin = System.nanoTime();
  private final Consumer<Packet> packetEmitter;
  private final Consumer<TickEffect> hpDeltaListener;
  private final ConcurrentHashMap<Integer, Map<Integer, ActiveBuff>> actorBuffs =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Integer, ActorHp> actorHps = new ConcurrentHashMap<>();
  private final LinkedHashMap<FloorKey, FloorEffect> floors = new LinkedHashMap<>();
  private final Map<Integer, OwnerFloorActivity> floorOwnerActivity = new HashMap<>();
  private long floorWriteSeq = 0L;
  private final ConcurrentHashMap<Integer, Long> actorEpochs = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Integer, ActorDispatchChannel> dispatchChannels =
      new ConcurrentHashMap<>();
  private final AtomicInteger nextBuffSerial = new AtomicInteger(1000);
  private final AtomicLong epochSeq = new AtomicLong(1L);
  private final AtomicInteger threadSeq = new AtomicInteger(1);
  private final AtomicBoolean running = new AtomicBoolean(false);
  private volatile ScheduledExecutorService executor;
  private volatile ScheduledFuture<?> task;
  private long lastObservedNowMs = Long.MIN_VALUE;

  public BuffTickScheduler(Consumer<Packet> packetEmitter, Consumer<TickEffect> hpDeltaListener) {
    this(DEFAULT_TICK_MS, packetEmitter, hpDeltaListener);
  }

  public BuffTickScheduler(
      long tickIntervalMs, Consumer<Packet> packetEmitter, Consumer<TickEffect> hpDeltaListener) {
    if (tickIntervalMs < 10L) {
      throw new IllegalArgumentException("tickIntervalMs must be >= 10");
    }
    this.tickIntervalMs = tickIntervalMs;
    this.packetEmitter = packetEmitter;
    this.hpDeltaListener = hpDeltaListener;
  }

  public synchronized void start() {
    if (!running.compareAndSet(false, true)) {
      return;
    }
    ScheduledExecutorService pool =
        Executors.newSingleThreadScheduledExecutor(this::newDaemonThread);
    this.executor = pool;
    this.task =
        pool.scheduleAtFixedRate(
            () -> safeScheduledTick(pool), tickIntervalMs, tickIntervalMs, TimeUnit.MILLISECONDS);
  }

  public void stop() {
    ScheduledFuture<?> currentTask;
    ScheduledExecutorService pool;
    synchronized (this) {
      if (!running.compareAndSet(true, false)) {
        return;
      }
      currentTask = this.task;
      this.task = null;
      pool = this.executor;
      this.executor = null;
    }
    if (currentTask != null) {
      currentTask.cancel(false);
    }
    if (pool == null) {
      return;
    }
    pool.shutdownNow();
    try {
      pool.awaitTermination(2L, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      log.warn("[buff] Interrupted while stopping BuffTickScheduler");
    }
  }

  @Override
  public void close() {
    stop();
  }

  public boolean isRunning() {
    return running.get();
  }

  public synchronized void setActorHp(int actorSerial, double hp, double maxHp) {
    if (!Double.isFinite(maxHp) || maxHp <= 0.0) {
      return;
    }
    double clamped = Math.clamp(Double.isFinite(hp) ? hp : 0.0, 0.0, maxHp);
    actorHps.put(actorSerial, new ActorHp(clamped, maxHp));
    if (clamped <= 0.0) {
      bumpActorEpoch(actorSerial);
    } else {
      ensureActorEpoch(actorSerial);
    }
  }

  public double actorHp(int actorSerial) {
    ActorHp entry = actorHps.get(actorSerial);
    return entry == null ? -1.0 : entry.hp();
  }

  public BuffSnapshot applyBuff(
      int actorSerial, int casterSerial, BuffSpec spec, long nowMs) {
    if (spec == null || spec.buffId() == null || spec.buffId().isBlank()) {
      throw new IllegalArgumentException("BuffSpec and buffId must not be null or blank");
    }
    ActorDispatchChannel channel;
    BuffSnapshot snapshot;
    synchronized (this) {
      observeNow(nowMs);
      long epoch = ensureActorEpoch(actorSerial);
      Map<Integer, ActiveBuff> map =
          actorBuffs.computeIfAbsent(actorSerial, ignored -> new LinkedHashMap<>());
      ActiveBuff existing = findById(map, spec.buffId());
      List<P12ConditionalS2cCodec.BuffDurationEntry> wireEntries = new ArrayList<>(2);
      if (existing != null && existing.isExpired(nowMs)) {
        wireEntries.add(existing.wireEntry(nowMs, true));
        map.remove(existing.buffSerial);
        existing = null;
      }
      ActiveBuff target = upsertActiveBuff(actorSerial, casterSerial, spec, nowMs, map, existing);
      wireEntries.add(target.wireEntry(nowMs, false));
      snapshot = target.snapshot(nowMs);
      channel = enqueueDispatch(actorSerial, epoch, List.of(), List.copyOf(wireEntries));
    }
    drainActorChannel(actorSerial, channel);
    return snapshot;
  }

  private ActiveBuff upsertActiveBuff(
      int actorSerial,
      int casterSerial,
      BuffSpec spec,
      long nowMs,
      Map<Integer, ActiveBuff> map,
      ActiveBuff existing) {
    if (existing != null) {
      if (existing.stacks < existing.spec.maxStacks()) {
        existing.stacks++;
      }
      if (existing.spec.refreshOnStack() && spec.durationMs() > 0L) {
        existing.endTimeMs = saturatingAdd(nowMs, spec.durationMs());
      }
      return existing;
    }
    int serial = nextBuffSerial.getAndIncrement();
    ActiveBuff created = new ActiveBuff(actorSerial, serial, casterSerial, spec, nowMs);
    map.put(serial, created);
    return created;
  }

  public int detachAll(int actorSerial, boolean includeGlobal, long nowMs) {
    return detachMatching(actorSerial, buff -> includeGlobal || !buff.spec.global(), nowMs, true);
  }

  public int detachById(int actorSerial, String buffId, int count, long nowMs) {
    int removedStacks;
    ActorDispatchChannel channel;
    synchronized (this) {
      observeNow(nowMs);
      if (buffId == null || buffId.isBlank() || count <= 0) {
        return 0;
      }
      Map<Integer, ActiveBuff> map = actorBuffs.get(actorSerial);
      if (map == null) {
        return 0;
      }
      ActiveBuff buff = findById(map, buffId);
      if (buff == null) {
        return 0;
      }
      long epoch = ensureActorEpoch(actorSerial);
      removedStacks = Math.min(buff.stacks, count);
      buff.stacks -= removedStacks;
      P12ConditionalS2cCodec.BuffDurationEntry wireEntry;
      if (buff.stacks <= 0) {
        map.remove(buff.buffSerial);
        pruneEmptyActor(actorSerial, map);
        wireEntry = buff.wireEntry(nowMs, true);
      } else {
        wireEntry = buff.wireEntry(nowMs, false);
      }
      channel = enqueueDispatch(actorSerial, epoch, List.of(), List.of(wireEntry));
    }
    drainActorChannel(actorSerial, channel);
    return removedStacks;
  }

  public boolean detachBySerial(int actorSerial, int buffSerial, long nowMs) {
    ActorDispatchChannel channel;
    synchronized (this) {
      observeNow(nowMs);
      Map<Integer, ActiveBuff> map = actorBuffs.get(actorSerial);
      if (map == null) {
        return false;
      }
      ActiveBuff removed = map.remove(buffSerial);
      if (removed == null) {
        return false;
      }
      long epoch = ensureActorEpoch(actorSerial);
      pruneEmptyActor(actorSerial, map);
      channel =
          enqueueDispatch(actorSerial, epoch, List.of(), List.of(removed.wireEntry(nowMs, true)));
    }
    drainActorChannel(actorSerial, channel);
    return true;
  }

  public int detachByCategory(int actorSerial, String category, long nowMs) {
    if (category == null || category.isBlank()) {
      synchronized (this) {
        observeNow(nowMs);
      }
      return 0;
    }
    return detachMatching(
        actorSerial, buff -> category.equalsIgnoreCase(buff.spec.category()), nowMs, false);
  }

  private int detachMatching(
      int actorSerial, Predicate<ActiveBuff> matcher, long nowMs, boolean bumpEpoch) {
    int removedCount = 0;
    ActorDispatchChannel channel;
    synchronized (this) {
      observeNow(nowMs);
      long epoch = bumpEpoch ? bumpActorEpoch(actorSerial) : ensureActorEpoch(actorSerial);
      Map<Integer, ActiveBuff> map = actorBuffs.get(actorSerial);
      List<P12ConditionalS2cCodec.BuffDurationEntry> changes = new ArrayList<>();
      if (map == null || map.isEmpty()) {
        pruneEmptyActor(actorSerial, map);
      } else {
        var it = map.values().iterator();
        while (it.hasNext()) {
          ActiveBuff buff = it.next();
          if (!matcher.test(buff)) {
            continue;
          }
          changes.add(buff.wireEntry(nowMs, true));
          it.remove();
        }
        pruneEmptyActor(actorSerial, map);
      }
      removedCount = changes.size();
      channel =
          removedCount > 0
              ? enqueueDispatch(actorSerial, epoch, List.of(), List.copyOf(changes))
              : dispatchChannels.get(actorSerial);
    }
    drainActorChannel(actorSerial, channel);
    return removedCount;
  }

  public void removeActor(int actorSerial) {
    ActorDispatchChannel channel;
    synchronized (this) {
      actorBuffs.remove(actorSerial);
      actorHps.remove(actorSerial);
      floors.keySet().removeIf(key -> key.ownerSerial() == actorSerial);
      floorOwnerActivity.remove(actorSerial);
      actorEpochs.remove(actorSerial);
      channel = dispatchChannels.get(actorSerial);
    }
    drainActorChannel(actorSerial, channel);
  }

  public synchronized void addFloor(FloorEffect floor) {
    if (floor == null || !hasFiniteCoords(floor)) {
      return;
    }
    FloorKey key = new FloorKey(floor.ownerSerial(), floor.floorSerial());
    if (floor.endTimeMs() <= 0L) {
      removeFloorKey(key);
      return;
    }
    long nowMs = effectiveNowMs();
    if (floor.endTimeMs() == Long.MAX_VALUE
        || floor.endTimeMs() > saturatingAdd(nowMs, MAX_FLOOR_DURATION_MS)) {
      log.warn("[buff] Floor {} for owner {} rejected due to excessive endTimeMs {} (now={})",
          floor.floorId(), floor.ownerSerial(), floor.endTimeMs(), nowMs);
      return;
    }
    if (!floors.containsKey(key)) {
      pruneExpiredFloors(nowMs);
      if (countOwnerFloors(floor.ownerSerial()) >= MAX_FLOORS_PER_OWNER) {
        log.warn("[buff] Owner {} floor quota {} reached; dropping floor {}",
            floor.ownerSerial(), MAX_FLOORS_PER_OWNER, floor.floorId());
        return;
      }
      if (floors.size() >= MAX_FLOORS && !evictFloorForFairness(floor.ownerSerial())) {
        log.warn("[buff] Floor capacity {} reached; dropping floor {}", MAX_FLOORS, floor.floorId());
        return;
      }
    }
    floors.put(key, floor);
    recordFloorOwnerActivity(floor.ownerSerial(), nowMs);
  }

  public synchronized boolean removeFloor(int ownerSerial, int floorSerial) {
    return removeFloorKey(new FloorKey(ownerSerial, floorSerial));
  }

  public synchronized boolean updateFloor(
      int ownerSerial, int floorSerial,
      float posX, float posY, float posZ,
      float dirX, float dirY, float dirZ) {
    if (!hasFiniteCoords(posX, posY, posZ, dirX, dirY, dirZ)) {
      return false;
    }
    FloorKey key = new FloorKey(ownerSerial, floorSerial);
    FloorEffect updated =
        floors.computeIfPresent(
            key,
            (ignored, old) ->
                new FloorEffect(
                    old.ownerSerial(), old.floorSerial(), old.floorId(),
                    posX, posY, posZ, dirX, dirY, dirZ, old.endTimeMs(), old.enabled()));
    if (updated == null) {
      return false;
    }
    recordFloorOwnerActivity(ownerSerial, effectiveNowMs());
    return true;
  }

  public synchronized List<FloorEffect> activeFloors(long nowMs) {
    pruneExpiredFloors(nowMs);
    return List.copyOf(floors.values());
  }

  public synchronized List<BuffSnapshot> activeBuffs(int actorSerial, long nowMs) {
    observeNow(nowMs);
    Map<Integer, ActiveBuff> map = actorBuffs.get(actorSerial);
    if (map == null || map.isEmpty()) {
      pruneEmptyActor(actorSerial, map);
      return List.of();
    }
    List<BuffSnapshot> out = new ArrayList<>(map.size());
    for (ActiveBuff buff : map.values()) {
      if (!buff.isExpired(nowMs)) {
        out.add(buff.snapshot(nowMs));
      }
    }
    return List.copyOf(out);
  }

  public synchronized Map<String, Double> activeStatDeltas(int actorSerial) {
    return activeStatDeltas(actorSerial, effectiveNowMs());
  }

  public synchronized Map<String, Double> activeStatDeltas(int actorSerial, long nowMs) {
    observeNow(nowMs);
    Map<Integer, ActiveBuff> map = actorBuffs.get(actorSerial);
    if (map == null || map.isEmpty()) {
      pruneEmptyActor(actorSerial, map);
      return Map.of();
    }
    Map<String, Double> totals = new HashMap<>();
    for (ActiveBuff buff : map.values()) {
      if (buff.isExpired(nowMs)) {
        continue;
      }
      int stacks = buff.stacks;
      for (Map.Entry<String, Double> stat : buff.spec.statDeltas().entrySet()) {
        double raw = stat.getValue() * stacks;
        if (Double.isNaN(raw)) {
          continue;
        }
        totals.merge(stat.getKey(), clampFinite(raw), BuffTickScheduler::saturatingDoubleAdd);
      }
    }
    return Map.copyOf(totals);
  }

  public List<TickEffect> tickOnce(long nowMs) {
    return tickOnceInternal(nowMs, null);
  }

  private List<TickEffect> tickOnceInternal(long nowMs, ScheduledExecutorService scheduledPool) {
    List<TickEffect> effects = new ArrayList<>();
    List<DispatchTarget> targets = new ArrayList<>();
    synchronized (this) {
      if (isStoppedScheduledTick(scheduledPool)) {
        return List.of();
      }
      long effectiveNow = observeAndClampNow(nowMs);
      pruneExpiredFloors(effectiveNow);
      for (Map.Entry<Integer, Map<Integer, ActiveBuff>> entry : actorBuffs.entrySet()) {
        DispatchTarget target = tickActor(entry.getKey(), entry.getValue(), effectiveNow, effects);
        if (target != null) {
          targets.add(target);
        }
      }
    }
    if (isStoppedScheduledTick(scheduledPool)) {
      return List.of();
    }
    for (DispatchTarget target : targets) {
      drainActorChannel(target.actorSerial(), target.channel());
    }
    return List.copyOf(effects);
  }

  private boolean isStoppedScheduledTick(ScheduledExecutorService scheduledPool) {
    return scheduledPool != null && (!running.get() || this.executor != scheduledPool);
  }

  private void dispatchPendingEffects(List<PendingActorDispatch> dispatches) {
    for (PendingActorDispatch dispatch : dispatches) {
      for (TickEffect effect : dispatch.effects()) {
        notifyHpDelta(effect);
      }
      if (!dispatch.wireUpdates().isEmpty()) {
        emitBuffChanges(dispatch.actorSerial(), dispatch.wireUpdates());
      }
    }
  }

  private DispatchTarget tickActor(
      int actorSerial, Map<Integer, ActiveBuff> map, long nowMs, List<TickEffect> effects) {
    List<P12ConditionalS2cCodec.BuffDurationEntry> wireUpdates = new ArrayList<>();
    List<TickEffect> actorEffects = new ArrayList<>();
    var it = map.values().iterator();
    while (it.hasNext()) {
      ActiveBuff buff = it.next();
      long periodicNowMs = Math.min(nowMs, buff.endTimeMs);
      double delta = effectivePeriodicDelta(actorSerial, buff, periodicNowMs);
      boolean expired = buff.isExpired(nowMs);
      double newHp = delta == 0.0 ? actorHp(actorSerial) : applyActorHpDelta(actorSerial, delta);
      if (expired) {
        wireUpdates.add(buff.wireEntry(nowMs, true));
        it.remove();
      } else if (delta != 0.0) {
        wireUpdates.add(buff.wireEntry(nowMs, false));
      }
      if (delta != 0.0 || expired) {
        TickEffect effect =
            new TickEffect(
                actorSerial, buff.buffSerial, buff.spec.buffId(),
                delta, newHp, expired, expired ? 0 : buff.stacks);
        effects.add(effect);
        actorEffects.add(effect);
      }
    }
    pruneEmptyActor(actorSerial, map);
    if (actorEffects.isEmpty() && wireUpdates.isEmpty()) {
      return null;
    }
    long epoch = ensureActorEpoch(actorSerial);
    ActorDispatchChannel channel =
        enqueueDispatch(actorSerial, epoch, List.copyOf(actorEffects), List.copyOf(wireUpdates));
    return new DispatchTarget(actorSerial, channel);
  }

  private double effectivePeriodicDelta(int actorSerial, ActiveBuff buff, long nowMs) {
    double delta = computePeriodicDelta(buff, nowMs);
    if (!Double.isFinite(delta) || delta == 0.0 || isActorDead(actorSerial)) {
      return 0.0;
    }
    return delta;
  }

  private double computePeriodicDelta(ActiveBuff buff, long nowMs) {
    if (buff.spec.tickIntervalMs() <= 0L || nowMs < buff.nextTickMs) {
      return 0.0;
    }
    advanceNextTickMs(buff, nowMs);
    double raw = (buff.spec.hotPerStack() - buff.spec.dotPerStack()) * buff.stacks;
    if (Double.isNaN(raw)) {
      return 0.0;
    }
    return clampFinite(raw);
  }

  private void advanceNextTickMs(ActiveBuff buff, long nowMs) {
    long interval = buff.spec.tickIntervalMs();
    long candidate = saturatingAdd(buff.nextTickMs, interval);
    if (candidate > nowMs) {
      buff.nextTickMs = candidate;
      return;
    }
    long elapsed = nowMs - buff.nextTickMs;
    if (elapsed < 0L) {
      buff.nextTickMs = Long.MAX_VALUE;
      return;
    }
    long missedSteps = saturatingAdd(elapsed / interval, 1L);
    buff.nextTickMs = saturatingAdd(buff.nextTickMs, saturatingMultiply(missedSteps, interval));
  }

  private double applyActorHpDelta(int actorSerial, double delta) {
    ActorHp current = actorHps.get(actorSerial);
    if (!Double.isFinite(delta) || current == null || current.hp() <= 0.0) {
      return current == null ? -1.0 : current.hp();
    }
    double updated = Math.clamp(current.hp() + delta, 0.0, current.maxHp());
    actorHps.put(actorSerial, new ActorHp(updated, current.maxHp()));
    return updated;
  }

  private void safeScheduledTick(ScheduledExecutorService scheduledPool) {
    if (isStoppedScheduledTick(scheduledPool)) {
      return;
    }
    try {
      tickOnceInternal(monotonicCurrentTimeMs(), scheduledPool);
    } catch (RuntimeException failure) {
      log.warn("[buff] Tick failed: {}", failure.getMessage());
    }
  }

  private long ensureActorEpoch(int actorSerial) {
    return actorEpochs.computeIfAbsent(actorSerial, ignored -> epochSeq.incrementAndGet());
  }

  private long bumpActorEpoch(int actorSerial) {
    long next = epochSeq.incrementAndGet();
    actorEpochs.put(actorSerial, next);
    return next;
  }

  private boolean isEpochCurrent(int actorSerial, long expectedEpoch) {
    Long current = actorEpochs.get(actorSerial);
    return current != null && current == expectedEpoch;
  }

  private ActorDispatchChannel enqueueDispatch(
      int actorSerial,
      long expectedEpoch,
      List<TickEffect> effects,
      List<P12ConditionalS2cCodec.BuffDurationEntry> wireUpdates) {
    ActorDispatchChannel channel =
        dispatchChannels.computeIfAbsent(actorSerial, ignored -> new ActorDispatchChannel());
    channel.queue.offer(new DispatchItem(expectedEpoch, effects, wireUpdates));
    return channel;
  }

  private void drainActorChannel(int actorSerial, ActorDispatchChannel channel) {
    if (channel == null) {
      return;
    }
    while (true) {
      if (!channel.draining.compareAndSet(false, true)) {
        return;
      }
      try {
        DispatchItem item;
        while ((item = channel.queue.poll()) != null) {
          dispatchItem(actorSerial, item);
        }
      } finally {
        channel.draining.set(false);
      }
      if (!channel.queue.isEmpty()) {
        continue;
      }
      tryRecycleChannel(actorSerial, channel);
      if (channel.queue.isEmpty()) {
        return;
      }
    }
  }

  private void dispatchItem(int actorSerial, DispatchItem item) {
    for (TickEffect effect : item.effects()) {
      if (!isEpochCurrent(actorSerial, item.expectedEpoch())) {
        break;
      }
      notifyHpDelta(effect);
    }
    if (item.wireUpdates().isEmpty()) {
      return;
    }
    List<P12ConditionalS2cCodec.BuffDurationEntry> toEmit =
        isEpochCurrent(actorSerial, item.expectedEpoch())
            ? item.wireUpdates()
            : filterRemovalWireEntries(item.wireUpdates());
    if (!toEmit.isEmpty()) {
      emitBuffChanges(actorSerial, toEmit);
    }
  }

  private static List<P12ConditionalS2cCodec.BuffDurationEntry> filterRemovalWireEntries(
      List<P12ConditionalS2cCodec.BuffDurationEntry> entries) {
    List<P12ConditionalS2cCodec.BuffDurationEntry> removals = null;
    for (P12ConditionalS2cCodec.BuffDurationEntry entry : entries) {
      if (entry.stacks() > 0) {
        continue;
      }
      if (removals == null) {
        removals = new ArrayList<>(entries.size());
      }
      removals.add(entry);
    }
    return removals == null ? List.of() : removals;
  }

  private synchronized void tryRecycleChannel(int actorSerial, ActorDispatchChannel channel) {
    if (!actorEpochs.containsKey(actorSerial)
        && !actorBuffs.containsKey(actorSerial)
        && !actorHps.containsKey(actorSerial)
        && channel.queue.isEmpty()
        && !channel.draining.get()) {
      dispatchChannels.remove(actorSerial, channel);
    }
  }

  private void notifyHpDelta(TickEffect effect) {
    if (hpDeltaListener == null) {
      return;
    }
    try {
      hpDeltaListener.accept(effect);
    } catch (RuntimeException failure) {
      log.warn("[buff] HP delta listener failed for actor {}: {}",
          effect.actorSerial(), failure.getMessage());
    }
  }

  private void emitBuffChanges(
      int actorSerial, List<P12ConditionalS2cCodec.BuffDurationEntry> entries) {
    if (packetEmitter == null || entries.isEmpty()) {
      return;
    }
    Packet packet =
        P12ConditionalS2cCodec.encodeChangeBuffDuration(
            new P12ConditionalS2cCodec.ChangeBuffDurationData(actorSerial, entries));
    try {
      packetEmitter.accept(packet);
    } catch (RuntimeException failure) {
      log.warn("[buff] Packet emitter failed for actor {}: {}", actorSerial, failure.getMessage());
    }
  }

  private void pruneEmptyActor(int actorSerial, Map<Integer, ActiveBuff> map) {
    if (map != null && map.isEmpty()) {
      actorBuffs.remove(actorSerial, map);
    }
  }

  private void pruneExpiredFloors(long nowMs) {
    long pruneNowMs = sanitizeFloorPruneNowMs(nowMs);
    boolean removed =
        floors.values().removeIf(floor -> floor.endTimeMs() <= 0L || pruneNowMs >= floor.endTimeMs());
    if (removed) {
      pruneInactiveFloorOwners();
    }
  }

  private void recordFloorOwnerActivity(int ownerSerial, long nowMs) {
    floorOwnerActivity.put(ownerSerial, new OwnerFloorActivity(nowMs, ++floorWriteSeq));
  }

  private boolean removeFloorKey(FloorKey key) {
    if (floors.remove(key) == null) {
      return false;
    }
    if (countOwnerFloors(key.ownerSerial()) == 0) {
      floorOwnerActivity.remove(key.ownerSerial());
    }
    return true;
  }

  private void pruneInactiveFloorOwners() {
    if (floors.isEmpty()) {
      floorOwnerActivity.clear();
      return;
    }
    Set<Integer> activeOwners = new HashSet<>();
    for (FloorKey key : floors.keySet()) {
      activeOwners.add(key.ownerSerial());
    }
    floorOwnerActivity.keySet().retainAll(activeOwners);
  }

  private boolean evictFloorForFairness(int incomingOwnerSerial) {
    FloorKey victimKey = null;
    FloorEffect victimFloor = null;
    OwnerFloorActivity victimActivity = null;
    for (Map.Entry<FloorKey, FloorEffect> entry : floors.entrySet()) {
      FloorKey candidateKey = entry.getKey();
      if (candidateKey.ownerSerial() == incomingOwnerSerial) {
        continue;
      }
      OwnerFloorActivity candidateActivity =
          floorOwnerActivity.getOrDefault(candidateKey.ownerSerial(), UNKNOWN_FLOOR_ACTIVITY);
      FloorEffect candidateFloor = entry.getValue();
      if (victimKey == null
          || isEarlierEvictionCandidate(
              candidateActivity, candidateFloor.endTimeMs(), victimActivity, victimFloor.endTimeMs())) {
        victimKey = candidateKey;
        victimFloor = candidateFloor;
        victimActivity = candidateActivity;
      }
    }
    if (victimKey == null) {
      return false;
    }
    removeFloorKey(victimKey);
    log.warn(
        "[buff] Floor capacity {} reached; evicted floor {} of owner {} for owner {}",
        MAX_FLOORS, victimFloor.floorId(), victimKey.ownerSerial(), incomingOwnerSerial);
    return true;
  }

  private static boolean isEarlierEvictionCandidate(
      OwnerFloorActivity candidateActivity,
      long candidateEndTimeMs,
      OwnerFloorActivity victimActivity,
      long victimEndTimeMs) {
    if (candidateActivity.lastWriteMs() != victimActivity.lastWriteMs()) {
      return candidateActivity.lastWriteMs() < victimActivity.lastWriteMs();
    }
    if (candidateActivity.lastWriteSeq() != victimActivity.lastWriteSeq()) {
      return candidateActivity.lastWriteSeq() < victimActivity.lastWriteSeq();
    }
    return candidateEndTimeMs < victimEndTimeMs;
  }

  private long sanitizeFloorPruneNowMs(long nowMs) {
    if (nowMs >= Long.MAX_VALUE - MAX_FLOOR_DURATION_MS) {
      return effectiveNowMs();
    }
    return nowMs;
  }

  private int countOwnerFloors(int ownerSerial) {
    int count = 0;
    for (FloorKey existingKey : floors.keySet()) {
      if (existingKey.ownerSerial() == ownerSerial) {
        count++;
      }
    }
    return count;
  }

  private boolean isActorDead(int actorSerial) {
    ActorHp current = actorHps.get(actorSerial);
    return current != null && current.hp() <= 0.0;
  }

  private void observeNow(long nowMs) {
    if (nowMs >= Long.MAX_VALUE - MAX_FLOOR_DURATION_MS) {
      return;
    }
    if (nowMs > lastObservedNowMs) {
      lastObservedNowMs = nowMs;
    }
  }

  private long observeAndClampNow(long nowMs) {
    if (lastObservedNowMs != Long.MIN_VALUE && nowMs < lastObservedNowMs) {
      return lastObservedNowMs;
    }
    lastObservedNowMs = nowMs;
    return nowMs;
  }

  private long monotonicCurrentTimeMs() {
    long elapsedMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - nanoOrigin));
    return saturatingAdd(wallOriginMs, elapsedMs);
  }

  private long effectiveNowMs() {
    if (lastObservedNowMs == Long.MIN_VALUE) {
      return monotonicCurrentTimeMs();
    }
    if (lastObservedNowMs >= WALL_CLOCK_THRESHOLD_MS) {
      return Math.max(lastObservedNowMs, monotonicCurrentTimeMs());
    }
    return lastObservedNowMs;
  }

  private static double clampFinite(double value) {
    if (Double.isFinite(value)) {
      return value;
    }
    if (value > 0.0) {
      return Double.MAX_VALUE;
    }
    return -Double.MAX_VALUE;
  }

  private static double saturatingDoubleAdd(double left, double right) {
    double sum = left + right;
    if (Double.isNaN(sum)) {
      return left;
    }
    return clampFinite(sum);
  }

  private static long saturatingAdd(long base, long delta) {
    long sum = base + delta;
    if (((base ^ sum) & (delta ^ sum)) < 0L) {
      return delta >= 0L ? Long.MAX_VALUE : Long.MIN_VALUE;
    }
    return sum;
  }

  private static long saturatingMultiply(long a, long b) {
    if (a <= 0L || b <= 0L) {
      return 0L;
    }
    if (a > Long.MAX_VALUE / b) {
      return Long.MAX_VALUE;
    }
    return a * b;
  }

  private static boolean hasFiniteCoords(FloorEffect floor) {
    return hasFiniteCoords(
        floor.posX(), floor.posY(), floor.posZ(), floor.dirX(), floor.dirY(), floor.dirZ());
  }

  private static boolean hasFiniteCoords(
      float px, float py, float pz, float dx, float dy, float dz) {
    return Float.isFinite(px) && Float.isFinite(py) && Float.isFinite(pz)
        && Float.isFinite(dx) && Float.isFinite(dy) && Float.isFinite(dz);
  }

  private ActiveBuff findById(Map<Integer, ActiveBuff> map, String buffId) {
    for (ActiveBuff buff : map.values()) {
      if (buffId.equals(buff.spec.buffId())) {
        return buff;
      }
    }
    return null;
  }

  private Thread newDaemonThread(Runnable runnable) {
    Thread thread = new Thread(runnable, "jfzr-buff-tick-" + threadSeq.getAndIncrement());
    thread.setDaemon(true);
    return thread;
  }
}
