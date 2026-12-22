// 【模块职责】周期调度服务端增益持续时间、DoT/HoT 跳数、叠加过期及地板效果。
// 【上游入口与下游输出】接收技能与 P12CombatReports 的 Buff/Floor 变更；经回调发布 0x7E42 与 HP 增量。
// 【线程模型与不变量】并发表与方法同步保障一致性；守护线程池支持 start/stop/close，不泄漏测试线程。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更叠加、到期或 0x7E42 编码后须重跑 PhaseCCombatAiRegression。
package org.jfzr.combat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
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
      statDeltas = statDeltas == null ? Map.of() : Map.copyOf(statDeltas);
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
      this.endTimeMs = spec.durationMs() > 0L ? nowMs + spec.durationMs() : Long.MAX_VALUE;
      this.nextTickMs = spec.tickIntervalMs() > 0L ? nowMs + spec.tickIntervalMs() : Long.MAX_VALUE;
    }

    BuffSnapshot snapshot(long nowMs) {
      float rem =
          endTimeMs == Long.MAX_VALUE ? 0.0F : Math.max(0.0F, (endTimeMs - nowMs) / 1000.0F);
      return new BuffSnapshot(
          actorSerial, buffSerial, spec.buffId(), spec.category(), spec.level(), stacks, endTimeMs, rem);
    }

    P12ConditionalS2cCodec.BuffDurationEntry wireEntry(long nowMs, boolean removed) {
      float dur = spec.durationMs() > 0L ? spec.durationMs() / 1000.0F : 0.0F;
      float rem =
          removed || endTimeMs == Long.MAX_VALUE
              ? 0.0F
              : Math.max(0.0F, (endTimeMs - nowMs) / 1000.0F);
      return new P12ConditionalS2cCodec.BuffDurationEntry(
          buffSerial, (int) OpcodeHash.hash(spec.buffId()), removed ? 0 : stacks, rem, dur);
    }
  }

  private record ActorHp(double hp, double maxHp) {}

  private record FloorKey(int ownerSerial, int floorSerial) {}

  private final long tickIntervalMs;
  private final Consumer<Packet> packetEmitter;
  private final Consumer<TickEffect> hpDeltaListener;
  private final ConcurrentHashMap<Integer, Map<Integer, ActiveBuff>> actorBuffs =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Integer, ActorHp> actorHps = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<FloorKey, FloorEffect> floors = new ConcurrentHashMap<>();
  private final AtomicInteger nextBuffSerial = new AtomicInteger(1000);
  private final AtomicInteger threadSeq = new AtomicInteger(1);
  private final AtomicBoolean running = new AtomicBoolean(false);
  private volatile ScheduledExecutorService executor;
  private volatile ScheduledFuture<?> task;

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

  public void setActorHp(int actorSerial, double hp, double maxHp) {
    if (!Double.isFinite(maxHp) || maxHp <= 0.0) {
      return;
    }
    double clamped = Math.clamp(Double.isFinite(hp) ? hp : 0.0, 0.0, maxHp);
    actorHps.put(actorSerial, new ActorHp(clamped, maxHp));
  }

  public double actorHp(int actorSerial) {
    ActorHp entry = actorHps.get(actorSerial);
    return entry == null ? -1.0 : entry.hp();
  }

  public synchronized BuffSnapshot applyBuff(
      int actorSerial, int casterSerial, BuffSpec spec, long nowMs) {
    if (spec == null || spec.buffId() == null || spec.buffId().isBlank()) {
      throw new IllegalArgumentException("BuffSpec and buffId must not be null or blank");
    }
    Map<Integer, ActiveBuff> map =
        actorBuffs.computeIfAbsent(actorSerial, ignored -> new LinkedHashMap<>());
    ActiveBuff existing = findById(map, spec.buffId());
    ActiveBuff target;
    if (existing != null) {
      existing.stacks = Math.min(existing.spec.maxStacks(), existing.stacks + 1);
      if (existing.spec.refreshOnStack() && spec.durationMs() > 0L) {
        existing.endTimeMs = nowMs + spec.durationMs();
      }
      target = existing;
    } else {
      int serial = nextBuffSerial.getAndIncrement();
      target = new ActiveBuff(actorSerial, serial, casterSerial, spec, nowMs);
      map.put(serial, target);
    }
    emitBuffChanges(actorSerial, List.of(target.wireEntry(nowMs, false)));
    return target.snapshot(nowMs);
  }

  public synchronized int detachAll(int actorSerial, boolean includeGlobal, long nowMs) {
    Map<Integer, ActiveBuff> map = actorBuffs.get(actorSerial);
    if (map == null || map.isEmpty()) {
      return 0;
    }
    List<P12ConditionalS2cCodec.BuffDurationEntry> changes = new ArrayList<>();
    var it = map.values().iterator();
    while (it.hasNext()) {
      ActiveBuff buff = it.next();
      if (!includeGlobal && buff.spec.global()) {
        continue;
      }
      changes.add(buff.wireEntry(nowMs, true));
      it.remove();
    }
    if (!changes.isEmpty()) {
      emitBuffChanges(actorSerial, changes);
    }
    return changes.size();
  }

  public synchronized int detachById(int actorSerial, String buffId, int count, long nowMs) {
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
    int removedStacks = Math.min(buff.stacks, count);
    buff.stacks -= removedStacks;
    if (buff.stacks <= 0) {
      map.remove(buff.buffSerial);
      emitBuffChanges(actorSerial, List.of(buff.wireEntry(nowMs, true)));
    } else {
      emitBuffChanges(actorSerial, List.of(buff.wireEntry(nowMs, false)));
    }
    return removedStacks;
  }

  public synchronized boolean detachBySerial(int actorSerial, int buffSerial, long nowMs) {
    Map<Integer, ActiveBuff> map = actorBuffs.get(actorSerial);
    if (map == null) {
      return false;
    }
    ActiveBuff removed = map.remove(buffSerial);
    if (removed == null) {
      return false;
    }
    emitBuffChanges(actorSerial, List.of(removed.wireEntry(nowMs, true)));
    return true;
  }

  public synchronized int detachByCategory(int actorSerial, String category, long nowMs) {
    if (category == null || category.isBlank()) {
      return 0;
    }
    Map<Integer, ActiveBuff> map = actorBuffs.get(actorSerial);
    if (map == null || map.isEmpty()) {
      return 0;
    }
    List<P12ConditionalS2cCodec.BuffDurationEntry> changes = new ArrayList<>();
    var it = map.values().iterator();
    while (it.hasNext()) {
      ActiveBuff buff = it.next();
      if (!category.equalsIgnoreCase(buff.spec.category())) {
        continue;
      }
      changes.add(buff.wireEntry(nowMs, true));
      it.remove();
    }
    if (!changes.isEmpty()) {
      emitBuffChanges(actorSerial, changes);
    }
    return changes.size();
  }

  public void addFloor(FloorEffect floor) {
    if (floor == null) {
      return;
    }
    floors.put(new FloorKey(floor.ownerSerial(), floor.floorSerial()), floor);
  }

  public boolean removeFloor(int ownerSerial, int floorSerial) {
    return floors.remove(new FloorKey(ownerSerial, floorSerial)) != null;
  }

  public boolean updateFloor(
      int ownerSerial, int floorSerial,
      float posX, float posY, float posZ,
      float dirX, float dirY, float dirZ) {
    FloorKey key = new FloorKey(ownerSerial, floorSerial);
    return floors.computeIfPresent(
            key,
            (ignored, old) ->
                new FloorEffect(
                    old.ownerSerial(), old.floorSerial(), old.floorId(),
                    posX, posY, posZ, dirX, dirY, dirZ, old.endTimeMs(), old.enabled()))
        != null;
  }

  public List<FloorEffect> activeFloors(long nowMs) {
    floors.values().removeIf(floor -> floor.endTimeMs() > 0L && nowMs >= floor.endTimeMs());
    return List.copyOf(floors.values());
  }

  public synchronized List<BuffSnapshot> activeBuffs(int actorSerial, long nowMs) {
    Map<Integer, ActiveBuff> map = actorBuffs.get(actorSerial);
    if (map == null || map.isEmpty()) {
      return List.of();
    }
    List<BuffSnapshot> out = new ArrayList<>(map.size());
    for (ActiveBuff buff : map.values()) {
      out.add(buff.snapshot(nowMs));
    }
    return List.copyOf(out);
  }

  public synchronized Map<String, Double> activeStatDeltas(int actorSerial) {
    Map<Integer, ActiveBuff> map = actorBuffs.get(actorSerial);
    if (map == null || map.isEmpty()) {
      return Map.of();
    }
    Map<String, Double> totals = new HashMap<>();
    for (ActiveBuff buff : map.values()) {
      int stacks = buff.stacks;
      buff.spec.statDeltas().forEach((k, v) -> totals.merge(k, v * stacks, Double::sum));
    }
    return Map.copyOf(totals);
  }

  public synchronized List<TickEffect> tickOnce(long nowMs) {
    floors.values().removeIf(floor -> floor.endTimeMs() > 0L && nowMs >= floor.endTimeMs());
    List<TickEffect> effects = new ArrayList<>();
    for (Map.Entry<Integer, Map<Integer, ActiveBuff>> entry : actorBuffs.entrySet()) {
      tickActor(entry.getKey(), entry.getValue(), nowMs, effects);
    }
    return List.copyOf(effects);
  }

  private void tickActor(
      int actorSerial, Map<Integer, ActiveBuff> map, long nowMs, List<TickEffect> effects) {
    List<P12ConditionalS2cCodec.BuffDurationEntry> wireUpdates = new ArrayList<>();
    var it = map.values().iterator();
    while (it.hasNext()) {
      ActiveBuff buff = it.next();
      double delta = computePeriodicDelta(buff, nowMs);
      boolean expired = nowMs >= buff.endTimeMs;
      double newHp = delta == 0.0 ? actorHp(actorSerial) : applyActorHpDelta(actorSerial, delta);
      if (delta != 0.0 || expired) {
        TickEffect effect =
            new TickEffect(
                actorSerial, buff.buffSerial, buff.spec.buffId(),
                delta, newHp, expired, expired ? 0 : buff.stacks);
        effects.add(effect);
        if (hpDeltaListener != null) {
          hpDeltaListener.accept(effect);
        }
      }
      if (expired) {
        wireUpdates.add(buff.wireEntry(nowMs, true));
        it.remove();
      } else if (delta != 0.0) {
        wireUpdates.add(buff.wireEntry(nowMs, false));
      }
    }
    if (!wireUpdates.isEmpty()) {
      emitBuffChanges(actorSerial, wireUpdates);
    }
  }

  private double computePeriodicDelta(ActiveBuff buff, long nowMs) {
    if (buff.spec.tickIntervalMs() <= 0L || nowMs < buff.nextTickMs) {
      return 0.0;
    }
    buff.nextTickMs = nowMs + buff.spec.tickIntervalMs();
    return (buff.spec.hotPerStack() - buff.spec.dotPerStack()) * buff.stacks;
  }

  private double applyActorHpDelta(int actorSerial, double delta) {
    ActorHp current = actorHps.get(actorSerial);
    if (current == null || current.hp() <= 0.0) {
      return current == null ? -1.0 : current.hp();
    }
    double updated = Math.clamp(current.hp() + delta, 0.0, current.maxHp());
    actorHps.put(actorSerial, new ActorHp(updated, current.maxHp()));
    return updated;
  }

  private void safeScheduledTick() {
    try {
      tickOnce(System.currentTimeMillis());
    } catch (RuntimeException failure) {
      log.warn("[buff] Tick failed: {}", failure.getMessage());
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
    packetEmitter.accept(packet);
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
