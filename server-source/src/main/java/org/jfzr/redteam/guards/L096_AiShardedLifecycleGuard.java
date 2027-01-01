// 【模块职责】以固定守护分片池（Fixed-Delay）驱动多副本怪物 AI，并在清怪或销毁时同步零残留退役。
// 【上游入口与下游输出】副本房间注册/退役 MonsterAiScheduler；分片周期驱动 tickOnce 并回收死怪与 ACTIVE_SCHEDULERS。
// 【线程模型与不变量】线程数恒 <= shardCount；单房生命周期锁串行化 tick 与 retire；清怪或 retireRoomNow 后残留恒为 0。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改分片或退役逻辑后须运行 L096_AiShardedLifecycleGuardTest 与 PhaseCCombatAiRegression。
package org.jfzr.redteam.guards;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.combat.ai.MonsterAiBrain;
import org.jfzr.combat.ai.MonsterAiScheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Shared fixed-delay sharded AI driver and zero-residue retirement guard for concurrent rooms.
 *
 * <p>Replaces per-room {@link MonsterAiScheduler} executors ({@code scheduleAtFixedRate}) with a
 * bounded daemon shard pool driven by {@code scheduleWithFixedDelay}, pruning dead brains and
 * retiring cleared or empty rooms immediately so neither threads nor {@code ACTIVE_SCHEDULERS}
 * entries leak.
 */
public final class L096_AiShardedLifecycleGuard implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(L096_AiShardedLifecycleGuard.class);
  public static final long DEFAULT_TICK_DELAY_MS = 100L;
  public static final String SHARD_THREAD_PREFIX = "jfzr-ai-shard-";
  private static final long MIN_TICK_DELAY_MS = 10L;
  private static final long SHUTDOWN_TIMEOUT_SECONDS = 2L;

  private final int shardCount;
  private final long tickDelayMs;
  private final long originNanos = System.nanoTime();
  private final ScheduledThreadPoolExecutor executor;
  private final Shard[] shards;
  private final AtomicBoolean closed = new AtomicBoolean(false);
  private final AtomicLong completedTicks = new AtomicLong(0L);
  private final AtomicLong retiredRooms = new AtomicLong(0L);
  private final AtomicLong prunedDeadBrains = new AtomicLong(0L);

  private static final class RoomEntry {
    final String roomId;
    final MonsterAiScheduler scheduler;
    final boolean stopOnRetire;
    boolean retired;

    RoomEntry(String roomId, MonsterAiScheduler scheduler, boolean stopOnRetire) {
      this.roomId = roomId;
      this.scheduler = scheduler;
      this.stopOnRetire = stopOnRetire;
    }
  }

  private static final class Shard {
    final int index;
    final ConcurrentHashMap<String, RoomEntry> rooms = new ConcurrentHashMap<>();
    final Object loopLock = new Object();
    volatile ScheduledFuture<?> loopFuture;

    Shard(int index) {
      this.index = index;
    }
  }

  public L096_AiShardedLifecycleGuard() {
    this(defaultShardCount(), DEFAULT_TICK_DELAY_MS);
  }

  public L096_AiShardedLifecycleGuard(int shardCount, long tickDelayMs) {
    if (shardCount < 1) {
      throw new IllegalArgumentException("shardCount must be >= 1");
    }
    if (tickDelayMs < MIN_TICK_DELAY_MS) {
      throw new IllegalArgumentException("tickDelayMs must be >= " + MIN_TICK_DELAY_MS);
    }
    this.shardCount = shardCount;
    this.tickDelayMs = tickDelayMs;
    this.executor = createExecutor(shardCount);
    this.shards = new Shard[shardCount];
    for (int i = 0; i < shardCount; i++) {
      this.shards[i] = new Shard(i);
    }
  }

  public static int defaultShardCount() {
    return Math.max(2, Runtime.getRuntime().availableProcessors());
  }

  private static ScheduledThreadPoolExecutor createExecutor(int shardCount) {
    AtomicInteger threadSeq = new AtomicInteger(1);
    ThreadFactory factory = runnable -> {
      Thread thread = new Thread(runnable, SHARD_THREAD_PREFIX + threadSeq.getAndIncrement());
      thread.setDaemon(true);
      return thread;
    };
    ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(shardCount, factory);
    pool.setRemoveOnCancelPolicy(true);
    return pool;
  }

  /**
   * Registers a room scheduler into its deterministic fixed-delay shard.
   *
   * <p>If the scheduler already has its own private timer running, it is stopped first so that
   * only the shared shard pool drives {@link MonsterAiScheduler#tickOnce(long)}.
   */
  public int registerRoom(String roomId, MonsterAiScheduler scheduler) {
    validateRoomId(roomId);
    if (scheduler == null) {
      throw new IllegalArgumentException("scheduler must not be null");
    }
    ensureOpen();
    if (scheduler.isRunning()) {
      scheduler.stop();
    }
    int shardIdx = shardIndexFor(roomId);
    Shard shard = shards[shardIdx];
    RoomEntry next = new RoomEntry(roomId, scheduler, true);
    RoomEntry previous = shard.rooms.put(roomId, next);
    if (previous != null && previous.scheduler != scheduler) {
      retireEntry(shard, previous);
    }
    if (closed.get()) {
      retireEntry(shard, next);
      throw new IllegalStateException("L096_AiShardedLifecycleGuard is closed");
    }
    ensureShardLoopStarted(shard);
    return shardIdx;
  }

  /**
   * Attaches a {@link MonsterAiScheduler} that is already running via shared shard delegation
   * without recursively stopping it; auto-retirement notifies {@code onShardAutoRetired()}.
   */
  public int attachRunningRoom(String roomId, MonsterAiScheduler scheduler) {
    validateRoomId(roomId);
    if (scheduler == null) {
      throw new IllegalArgumentException("scheduler must not be null");
    }
    ensureOpen();
    int shardIdx = shardIndexFor(roomId);
    Shard shard = shards[shardIdx];
    RoomEntry next = new RoomEntry(roomId, scheduler, false);
    RoomEntry previous = shard.rooms.put(roomId, next);
    if (previous != null && previous.scheduler != scheduler) {
      retireEntry(shard, previous);
    }
    if (closed.get()) {
      retireEntry(shard, next);
      throw new IllegalStateException("L096_AiShardedLifecycleGuard is closed");
    }
    ensureShardLoopStarted(shard);
    return shardIdx;
  }

  /**
   * Synchronously detaches a delegated room from its shard without recursively invoking
   * {@code clear()} or {@code close()} on the scheduler.
   */
  public boolean detachRoomNow(String roomId) {
    if (roomId == null || roomId.isBlank()) {
      return false;
    }
    Shard shard = shards[shardIndexFor(roomId)];
    RoomEntry entry = shard.rooms.remove(roomId);
    if (entry == null) {
      return false;
    }
    synchronized (entry) {
      if (entry.retired) {
        return false;
      }
      entry.retired = true;
      shard.rooms.remove(entry.roomId, entry);
      retiredRooms.incrementAndGet();
      return true;
    }
  }

  /**
   * Synchronously detaches the room from its shard and closes its scheduler so active tasks,
   * dead brains, and {@code ACTIVE_SCHEDULERS} residue drop to zero before returning.
   */
  public boolean retireRoomNow(String roomId) {
    if (roomId == null || roomId.isBlank()) {
      return false;
    }
    Shard shard = shards[shardIndexFor(roomId)];
    RoomEntry entry = shard.rooms.remove(roomId);
    if (entry == null) {
      return false;
    }
    return retireEntry(shard, entry);
  }

  /**
   * Synchronously retires every currently registered room across all shards.
   */
  public int retireAllRoomsNow() {
    int count = 0;
    for (Shard shard : shards) {
      for (String roomId : new ArrayList<>(shard.rooms.keySet())) {
        RoomEntry entry = shard.rooms.remove(roomId);
        if (entry != null && retireEntry(shard, entry)) {
          count++;
        }
      }
    }
    return count;
  }

  private void ensureShardLoopStarted(Shard shard) {
    if (shard.loopFuture != null || closed.get()) {
      return;
    }
    synchronized (shard.loopLock) {
      if (shard.loopFuture != null || closed.get()) {
        return;
      }
      shard.loopFuture = executor.scheduleWithFixedDelay(
          () -> safeTickShard(shard),
          tickDelayMs,
          tickDelayMs,
          TimeUnit.MILLISECONDS);
    }
  }

  private void safeTickShard(Shard shard) {
    if (closed.get()) {
      return;
    }
    long nowMs = monotonicNowMs();
    for (RoomEntry entry : shard.rooms.values()) {
      if (closed.get()) {
        return;
      }
      safeTickEntry(shard, entry, nowMs);
    }
  }

  private void safeTickEntry(Shard shard, RoomEntry entry, long nowMs) {
    try {
      tickEntry(shard, entry, nowMs);
    } catch (VirtualMachineError fatal) {
      log.error("[l096-ai-guard] Fatal VM error on shard={} room={}", shard.index, entry.roomId, fatal);
      throw fatal;
    } catch (Throwable failure) {
      log.error("[l096-ai-guard] Shard tick failed shard={} room={}", shard.index, entry.roomId, failure);
    }
  }

  private void tickEntry(Shard shard, RoomEntry entry, long nowMs) {
    synchronized (entry) {
      if (entry.retired) {
        return;
      }
      if (!pruneDeadAndCheckLiving(entry.scheduler)) {
        retireEntryLocked(shard, entry);
        return;
      }
      entry.scheduler.tickOnce(nowMs);
      completedTicks.incrementAndGet();
      if (!pruneDeadAndCheckLiving(entry.scheduler)) {
        retireEntryLocked(shard, entry);
      }
    }
  }

  private boolean pruneDeadAndCheckLiving(MonsterAiScheduler scheduler) {
    List<Integer> deadSerials = null;
    boolean hasLiving = false;
    for (MonsterAiBrain brain : scheduler.allBrains()) {
      if (isDeadSnapshot(brain)) {
        if (deadSerials == null) {
          deadSerials = new ArrayList<>();
        }
        deadSerials.add(brain.serial());
      } else {
        hasLiving = true;
      }
    }
    if (deadSerials != null) {
      for (int serial : deadSerials) {
        if (scheduler.unregister(serial) != null) {
          prunedDeadBrains.incrementAndGet();
        }
      }
    }
    return hasLiving;
  }

  private static boolean isDeadSnapshot(MonsterAiBrain brain) {
    synchronized (brain) {
      return brain.isDead();
    }
  }

  private boolean retireEntry(Shard shard, RoomEntry entry) {
    synchronized (entry) {
      return retireEntryLocked(shard, entry);
    }
  }

  private boolean retireEntryLocked(Shard shard, RoomEntry entry) {
    if (entry.retired) {
      return false;
    }
    entry.retired = true;
    shard.rooms.remove(entry.roomId, entry);
    if (entry.stopOnRetire) {
      entry.scheduler.clear();
      entry.scheduler.close();
    } else {
      entry.scheduler.onShardAutoRetired();
    }
    retiredRooms.incrementAndGet();
    return true;
  }

  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    retireAllRoomsNow();
    cancelShardLoops();
    executor.shutdownNow();
    try {
      executor.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      log.warn("[l096-ai-guard] Interrupted while shutting down shared AI shard pool");
    }
  }

  private void cancelShardLoops() {
    for (Shard shard : shards) {
      synchronized (shard.loopLock) {
        if (shard.loopFuture != null) {
          shard.loopFuture.cancel(false);
          shard.loopFuture = null;
        }
      }
    }
  }

  public int shardCount() {
    return shardCount;
  }

  public long tickDelayMs() {
    return tickDelayMs;
  }

  public int shardIndexFor(String roomId) {
    validateRoomId(roomId);
    return Math.floorMod(roomId.hashCode(), shardCount);
  }

  public int activeRoomCount() {
    int total = 0;
    for (Shard shard : shards) {
      total += shard.rooms.size();
    }
    return total;
  }

  public int shardRoomCount(int shardIndex) {
    if (shardIndex < 0 || shardIndex >= shardCount) {
      throw new IndexOutOfBoundsException("Invalid shardIndex: " + shardIndex);
    }
    return shards[shardIndex].rooms.size();
  }

  public boolean isRoomActive(String roomId) {
    if (roomId == null || roomId.isBlank()) {
      return false;
    }
    return shards[shardIndexFor(roomId)].rooms.containsKey(roomId);
  }

  public long completedTicks() {
    return completedTicks.get();
  }

  public long retiredRoomCount() {
    return retiredRooms.get();
  }

  public long prunedDeadBrainCount() {
    return prunedDeadBrains.get();
  }

  public boolean isClosed() {
    return closed.get();
  }

  private long monotonicNowMs() {
    return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - originNanos));
  }

  private void ensureOpen() {
    if (closed.get()) {
      throw new IllegalStateException("L096_AiShardedLifecycleGuard is closed");
    }
  }

  private static void validateRoomId(String roomId) {
    if (roomId == null || roomId.isBlank()) {
      throw new IllegalArgumentException("roomId must not be null or blank");
    }
  }
}
