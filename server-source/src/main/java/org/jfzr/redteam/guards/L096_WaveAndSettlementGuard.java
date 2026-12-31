/* 【模块职责】提供 L096 非 TIME 挂起波次事件重评估队列与普通副本结算瞬态故障幂等重试门控。
 * 【上游入口与下游输出】供 StageWaveRuntime/CombatActionRouter/StageSettlementSync 最小接线调用，输出去重重评估键与重试调度动作。
 * 【线程模型与不变量】按 roomId 与 settlementKey 分桶隔离并加局部锁；重入防风暴、不越界缓存，且永不重试 RewardConfigurationException。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更退避参数、可重试原因或重入护栏后运行 L096_WaveAndSettlementGuardTest 验证。
 */

package org.jfzr.redteam.guards;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import org.jfzr.data.dao.StageSettlementDao;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageWaveEngine;

public final class L096_WaveAndSettlementGuard {
  public static final int DEFAULT_MAX_PENDING_KEYS_PER_ROOM = 64;
  public static final int DEFAULT_MAX_DRAIN_BATCH_PER_CYCLE = 16;
  public static final long DEFAULT_BASE_BACKOFF_MILLIS = 40L;
  public static final long DEFAULT_MAX_BACKOFF_MILLIS = 400L;
  public static final long DEFAULT_JITTER_MILLIS = 25L;

  private static final Set<StageWaveEngine.Reason> EVENT_RETRYABLE_REASONS =
      EnumSet.of(
          StageWaveEngine.Reason.NO_CAPACITY,
          StageWaveEngine.Reason.ABOVE_THRESHOLD,
          StageWaveEngine.Reason.KILLS,
          StageWaveEngine.Reason.DESTROYED,
          StageWaveEngine.Reason.EVENT);

  public enum SettlementOutcome {
    SUCCEEDED,
    RETRY_SCHEDULED,
    EXHAUSTED,
    NON_RETRYABLE_CONFIG_ERROR
  }

  private static final class RoomWaveQueue {
    private final LinkedHashSet<StageGraph.Key> keys = new LinkedHashSet<>();
    private boolean draining;
  }

  private final int maxPendingKeysPerRoom;
  private final int maxDrainBatchPerCycle;
  private final long baseBackoffMillis;
  private final long maxBackoffMillis;
  private final long jitterMillis;
  private final LongSupplier jitterSource;
  private final ConcurrentHashMap<String, RoomWaveQueue> deferredWaves = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Integer> settlementRetries = new ConcurrentHashMap<>();

  public L096_WaveAndSettlementGuard() {
    this(
        DEFAULT_MAX_PENDING_KEYS_PER_ROOM,
        DEFAULT_MAX_DRAIN_BATCH_PER_CYCLE,
        DEFAULT_BASE_BACKOFF_MILLIS,
        DEFAULT_MAX_BACKOFF_MILLIS,
        DEFAULT_JITTER_MILLIS,
        () -> ThreadLocalRandom.current().nextLong(DEFAULT_JITTER_MILLIS + 1L));
  }

  public L096_WaveAndSettlementGuard(
      int maxPendingKeysPerRoom,
      int maxDrainBatchPerCycle,
      long baseBackoffMillis,
      long maxBackoffMillis,
      long jitterMillis,
      LongSupplier jitterSource) {
    if (maxPendingKeysPerRoom <= 0 || maxDrainBatchPerCycle <= 0) {
      throw new IllegalArgumentException("Wave queue limits must be positive");
    }
    if (baseBackoffMillis <= 0 || maxBackoffMillis < baseBackoffMillis || jitterMillis < 0) {
      throw new IllegalArgumentException("Invalid settlement retry backoff parameters");
    }
    this.maxPendingKeysPerRoom = maxPendingKeysPerRoom;
    this.maxDrainBatchPerCycle = maxDrainBatchPerCycle;
    this.baseBackoffMillis = baseBackoffMillis;
    this.maxBackoffMillis = maxBackoffMillis;
    this.jitterMillis = jitterMillis;
    this.jitterSource = Objects.requireNonNull(jitterSource, "jitterSource");
  }

  public static boolean isEventRetryableReason(StageWaveEngine.Reason reason) {
    return reason != null && EVENT_RETRYABLE_REASONS.contains(reason);
  }

  public boolean recordDeferredWave(
      String roomId, StageGraph.Key key, StageWaveEngine.Reason reason) {
    if (roomId == null || roomId.isBlank() || key == null || !isEventRetryableReason(reason)) {
      return false;
    }
    RoomWaveQueue queue = deferredWaves.computeIfAbsent(roomId, ignored -> new RoomWaveQueue());
    synchronized (queue) {
      if (queue.keys.contains(key) || queue.keys.size() >= maxPendingKeysPerRoom) {
        return false;
      }
      return queue.keys.add(key);
    }
  }

  public List<StageGraph.Key> drainRetryKeys(String roomId) {
    if (roomId == null || roomId.isBlank()) {
      return List.of();
    }
    RoomWaveQueue queue = deferredWaves.get(roomId);
    if (queue == null) {
      return List.of();
    }
    List<StageGraph.Key> batch = drainBatchLocked(roomId, queue, false);
    return batch.isEmpty() ? List.of() : List.copyOf(batch);
  }

  public int reevaluateDeferredWaves(String roomId, Consumer<StageGraph.Key> evaluator) {
    Objects.requireNonNull(evaluator, "evaluator");
    if (roomId == null || roomId.isBlank()) {
      return 0;
    }
    RoomWaveQueue queue = deferredWaves.get(roomId);
    if (queue == null) {
      return 0;
    }
    List<StageGraph.Key> batch = drainBatchLocked(roomId, queue, true);
    if (batch.isEmpty()) {
      return 0;
    }
    try {
      for (StageGraph.Key key : batch) {
        evaluator.accept(key);
      }
      return batch.size();
    } finally {
      finishDrainLocked(roomId, queue);
    }
  }

  public int pendingCount(String roomId) {
    if (roomId == null || roomId.isBlank()) {
      return 0;
    }
    RoomWaveQueue queue = deferredWaves.get(roomId);
    if (queue == null) {
      return 0;
    }
    synchronized (queue) {
      return queue.keys.size();
    }
  }

  public void clearRoom(String roomId) {
    if (roomId == null || roomId.isBlank()) {
      return;
    }
    RoomWaveQueue removed = deferredWaves.remove(roomId);
    if (removed == null) {
      return;
    }
    synchronized (removed) {
      removed.keys.clear();
      removed.draining = false;
    }
  }

  public SettlementOutcome executeSettlementWithRetry(
      BooleanSupplier openAttempt,
      Runnable releaseClaim,
      Runnable scheduleRetry,
      int maxRetries) {
    Objects.requireNonNull(openAttempt, "openAttempt");
    Objects.requireNonNull(releaseClaim, "releaseClaim");
    Objects.requireNonNull(scheduleRetry, "scheduleRetry");
    if (maxRetries < 0) {
      throw new IllegalArgumentException("maxRetries must be non-negative");
    }
    return evaluateSingleAttempt(openAttempt, releaseClaim, ignored -> scheduleRetry.run(), null, maxRetries);
  }

  public SettlementOutcome executeSettlementWithRetry(
      String settlementKey,
      BooleanSupplier openAttempt,
      Runnable releaseClaim,
      LongConsumer scheduleRetryWithDelayMillis,
      int maxRetries) {
    Objects.requireNonNull(openAttempt, "openAttempt");
    Objects.requireNonNull(releaseClaim, "releaseClaim");
    Objects.requireNonNull(scheduleRetryWithDelayMillis, "scheduleRetryWithDelayMillis");
    if (settlementKey == null || settlementKey.isBlank()) {
      throw new IllegalArgumentException("settlementKey must not be blank");
    }
    if (maxRetries < 0) {
      throw new IllegalArgumentException("maxRetries must be non-negative");
    }
    return evaluateSingleAttempt(
        openAttempt, releaseClaim, scheduleRetryWithDelayMillis, settlementKey, maxRetries);
  }

  public void clearSettlement(String settlementKey) {
    if (settlementKey != null && !settlementKey.isBlank()) {
      settlementRetries.remove(settlementKey);
    }
  }

  public int settlementRetryCount(String settlementKey) {
    if (settlementKey == null || settlementKey.isBlank()) {
      return 0;
    }
    return settlementRetries.getOrDefault(settlementKey, 0);
  }

  public long computeBackoffMillis(int retryAttempt) {
    int shift = Math.max(0, Math.min(retryAttempt - 1, 6));
    long scaled = baseBackoffMillis << shift;
    long capped = Math.min(maxBackoffMillis, scaled);
    long jitter = jitterMillis == 0 ? 0L : Math.floorMod(jitterSource.getAsLong(), jitterMillis + 1L);
    return capped + jitter;
  }

  public static boolean isRewardConfigurationError(Throwable failure) {
    Throwable cursor = failure;
    int depth = 0;
    while (cursor != null && depth < 16) {
      if (cursor instanceof StageSettlementDao.RewardConfigurationException) {
        return true;
      }
      cursor = cursor.getCause();
      depth++;
    }
    return false;
  }

  public static boolean isTransientDatabaseFailure(Throwable failure) {
    Throwable cursor = failure;
    int depth = 0;
    while (cursor != null && depth < 16) {
      if (cursor instanceof StageSettlementDao.RewardConfigurationException) {
        return false;
      }
      if (matchesSqliteBusyOrLock(cursor)) {
        return true;
      }
      cursor = cursor.getCause();
      depth++;
    }
    return false;
  }

  private SettlementOutcome evaluateSingleAttempt(
      BooleanSupplier openAttempt,
      Runnable releaseClaim,
      LongConsumer scheduleRetryWithDelayMillis,
      String settlementKey,
      int maxRetries) {
    boolean opened;
    try {
      opened = openAttempt.getAsBoolean();
    } catch (RuntimeException failure) {
      if (isRewardConfigurationError(failure)) {
        clearSettlement(settlementKey);
        return SettlementOutcome.NON_RETRYABLE_CONFIG_ERROR;
      }
      if (!isTransientDatabaseFailure(failure)) {
        clearSettlement(settlementKey);
        throw failure;
      }
      opened = false;
    }
    if (opened) {
      clearSettlement(settlementKey);
      return SettlementOutcome.SUCCEEDED;
    }
    return handleRetryDecision(settlementKey, releaseClaim, scheduleRetryWithDelayMillis, maxRetries);
  }

  private SettlementOutcome handleRetryDecision(
      String settlementKey,
      Runnable releaseClaim,
      LongConsumer scheduleRetryWithDelayMillis,
      int maxRetries) {
    int attempt = nextRetryAttempt(settlementKey);
    if (attempt > maxRetries) {
      clearSettlement(settlementKey);
      return SettlementOutcome.EXHAUSTED;
    }
    long delayMillis = computeBackoffMillis(attempt);
    releaseClaim.run();
    scheduleRetryWithDelayMillis.accept(delayMillis);
    return SettlementOutcome.RETRY_SCHEDULED;
  }

  private int nextRetryAttempt(String settlementKey) {
    if (settlementKey == null) {
      return 1;
    }
    return settlementRetries.merge(settlementKey, 1, Math::addExact);
  }

  private List<StageGraph.Key> drainBatchLocked(
      String roomId, RoomWaveQueue queue, boolean markDraining) {
    synchronized (queue) {
      if (queue.draining || queue.keys.isEmpty()) {
        return List.of();
      }
      int limit = Math.min(maxDrainBatchPerCycle, queue.keys.size());
      List<StageGraph.Key> drained = new ArrayList<>(limit);
      var iterator = queue.keys.iterator();
      while (iterator.hasNext() && drained.size() < limit) {
        drained.add(iterator.next());
        iterator.remove();
      }
      if (markDraining) {
        queue.draining = true;
      } else if (queue.keys.isEmpty()) {
        deferredWaves.remove(roomId, queue);
      }
      return drained;
    }
  }

  private void finishDrainLocked(String roomId, RoomWaveQueue queue) {
    synchronized (queue) {
      queue.draining = false;
      if (queue.keys.isEmpty()) {
        deferredWaves.remove(roomId, queue);
      }
    }
  }

  private static boolean matchesSqliteBusyOrLock(Throwable error) {
    String message = error.getMessage();
    if (message != null) {
      String lower = message.toLowerCase(Locale.ROOT);
      if (lower.contains("sqlite_busy")
          || lower.contains("sqlite_locked")
          || lower.contains("database is locked")
          || lower.contains("database table is locked")) {
        return true;
      }
    }
    if (error instanceof SQLException sqlEx) {
      int code = sqlEx.getErrorCode();
      return code == 5 || code == 6;
    }
    return false;
  }
}
