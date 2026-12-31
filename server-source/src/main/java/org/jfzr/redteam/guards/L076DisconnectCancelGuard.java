// 【模块职责】提供断线交易阻断栅栏与有界退避补偿队列，防止写锁吞错及 LIMIT 1 漏清引发离线强行成交。
// 【上游入口与下游输出】供 P12SocialService.onCharacterDisconnect、TradeTransactionService.secondConfirmInternal 与重连入口挂载；输出阻断异常与补偿回滚结果。
// 【线程模型与不变量】所有状态均线程安全；断线必先立栅栏，仅在全部活跃/PENDING 交易清空且代数匹配时解除；队列有界防 OOM。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改栅栏或退避策略后运行 TradeDoubleSpendRaceTest 与 TradeFullBagMailUidCollisionRegression。

package org.jfzr.redteam.guards;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels.TradeSession;
import org.jfzr.economy.TradeTransactionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * L076 断线阻断栅栏与有界补偿队列防御胶囊。
 *
 * <p>核心不变量：
 * <ol>
 *   <li>断线入口立即登记 {@code DISCONNECT_FENCED_CHARS} 栅栏（附时间戳与单调代数）。</li>
 *   <li>取消动作循环排空该角色全部活跃/PENDING 交易，避免 {@code LIMIT 1} 漏清。</li>
 *   <li>首次取消遇 SQLite 写锁等异常时不吞错丢弃，入队有界退避队列直至取消成功或进入终态。</li>
 *   <li>{@code requireBothParticipantsOnline} 拦截任意处于栅栏内参与方的二次确认并异步唤醒补偿。</li>
 *   <li>{@code onReconnectClearFence} 在清除栅栏前先同步排空或等待旧断线补偿任务完成。</li>
 * </ol>
 */
public final class L076DisconnectCancelGuard {
  private static final Logger log = LoggerFactory.getLogger(L076DisconnectCancelGuard.class);

  public static final int DEFAULT_MAX_QUEUE_CAPACITY = 4096;
  private static final int MAX_DRAIN_ROUNDS = 32;
  private static final int MAX_RETRY_ATTEMPTS = 20;
  private static final long INITIAL_BACKOFF_MS = 25L;
  private static final long MAX_BACKOFF_MS = 1000L;

  private static final ConcurrentHashMap<Long, FenceEntry> DISCONNECT_FENCED_CHARS =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Long, CompensationTask> PENDING_TASKS =
      new ConcurrentHashMap<>();
  private static final Object QUEUE_GATE = new Object();
  private static final AtomicLong FENCE_GEN = new AtomicLong(0L);
  private static final AtomicLong OVERFLOW_REJECTED = new AtomicLong(0L);
  private static final AtomicInteger MAX_QUEUE_CAPACITY =
      new AtomicInteger(DEFAULT_MAX_QUEUE_CAPACITY);

  private static final ScheduledExecutorService SCHEDULER =
      Executors.newSingleThreadScheduledExecutor(
          runnable -> {
            Thread thread = new Thread(runnable, "l076-disconnect-cancel-compensator");
            thread.setDaemon(true);
            return thread;
          });

  private L076DisconnectCancelGuard() {}

  /** 断线取消单笔活跃交易的回调契约，返回 {@code null} 表示已无剩余活跃或 PENDING 交易。 */
  @FunctionalInterface
  public interface CancelAction {
    TradeSession cancel(Database db, long characterId) throws Exception;
  }

  private record FenceEntry(long generation, long fencedAtMillis) {}

  private static final class CompensationTask {
    final Database db;
    final long characterId;
    final CancelAction action;
    final long generation;
    int attempts;
    boolean completed;
    ScheduledFuture<?> scheduledFuture;

    CompensationTask(Database db, long characterId, CancelAction action, long generation) {
      this.db = db;
      this.characterId = characterId;
      this.action = action;
      this.generation = generation;
    }
  }

  /** 使用默认 {@link TradeTransactionService#cancelActiveTradeForCharacter(long)} 执行带栅栏的断线补偿取消。 */
  public static boolean onDisconnectWithCompensation(Database db, long characterId) {
    return onDisconnectWithCompensation(
        db,
        characterId,
        (database, cid) -> new TradeTransactionService(database).cancelActiveTradeForCharacter(cid));
  }

  /**
   * 断线入口防御：先立阻断栅栏，再循环排空该角色全部活跃/PENDING 交易；失败时入队有界退避重试队列。
   *
   * @return {@code true} 表示首次即排空成功且栅栏已解除；{@code false} 表示首次失败、栅栏保持生效并已转入补偿
   */
  public static boolean onDisconnectWithCompensation(
      Database db, long characterId, CancelAction action) {
    if (characterId <= 0L) {
      return true;
    }
    if (action == null) {
      throw new IllegalArgumentException("CancelAction must not be null");
    }
    long gen = FENCE_GEN.incrementAndGet();
    DISCONNECT_FENCED_CHARS.put(characterId, new FenceEntry(gen, System.currentTimeMillis()));
    if (db == null) {
      clearFenceIfMatching(characterId, gen);
      return true;
    }
    try {
      int cancelled = drainAllActiveTrades(db, characterId, action);
      cancelExistingTask(characterId);
      clearFenceIfMatching(characterId, gen);
      if (cancelled > 0) {
        log.info("[L076] disconnect drained {} trade(s) char={}", cancelled, characterId);
      }
      return true;
    } catch (Exception failure) {
      log.warn(
          "[L076] initial disconnect cancel failed char={} gen={}: {}; fencing & queueing retry",
          characterId,
          gen,
          failure.getMessage());
      enqueueCompensation(db, characterId, action, gen);
      return false;
    }
  }

  /**
   * 结算前/事务内在线校验：只要交易双方任一方处于断线栅栏内，立即拒绝结算并异步触发补偿取消。
   *
   * @throws IllegalStateException 任一参与方处于断线阻断栅栏时抛出
   */
  public static void requireBothParticipantsOnline(long initiatorId, long partnerId) {
    boolean initiatorFenced = initiatorId > 0L && DISCONNECT_FENCED_CHARS.containsKey(initiatorId);
    boolean partnerFenced = partnerId > 0L && DISCONNECT_FENCED_CHARS.containsKey(partnerId);
    if (!initiatorFenced && !partnerFenced) {
      return;
    }
    if (initiatorFenced) {
      triggerImmediateCompensation(initiatorId);
    }
    if (partnerFenced) {
      triggerImmediateCompensation(partnerId);
    }
    long blockedId = initiatorFenced ? initiatorId : partnerId;
    throw new IllegalStateException(
        "Trade settlement blocked by L076 disconnect fence: characterId="
            + blockedId
            + " (initiator="
            + initiatorId
            + ", partner="
            + partnerId
            + ")");
  }

  /**
   * 角色重连完成后的栅栏清理入口：先等待/排空该角色遗留的断线补偿任务，确认清理完成后再解除栅栏。
   *
   * @return {@code true} 表示无遗留断线取消任务且栅栏已解除；{@code false} 表示补偿仍失败、栅栏继续保持
   */
  public static boolean onReconnectClearFence(long characterId) {
    if (characterId <= 0L) {
      return true;
    }
    FenceEntry entry = DISCONNECT_FENCED_CHARS.get(characterId);
    if (entry == null) {
      return true;
    }
    CompensationTask pending = PENDING_TASKS.get(characterId);
    if (pending == null) {
      clearFenceIfMatching(characterId, entry.generation());
      return !DISCONNECT_FENCED_CHARS.containsKey(characterId);
    }
    boolean drained = executeTask(pending);
    if (!drained) {
      return false;
    }
    clearFenceIfMatching(characterId, entry.generation());
    return !DISCONNECT_FENCED_CHARS.containsKey(characterId);
  }

  public static boolean isFenced(long characterId) {
    return characterId > 0L && DISCONNECT_FENCED_CHARS.containsKey(characterId);
  }

  public static long fencedTimestampMillis(long characterId) {
    FenceEntry entry = characterId > 0L ? DISCONNECT_FENCED_CHARS.get(characterId) : null;
    return entry == null ? -1L : entry.fencedAtMillis();
  }

  public static int pendingCompensationCount() {
    return PENDING_TASKS.size();
  }

  public static long overflowRejectedCount() {
    return OVERFLOW_REJECTED.get();
  }

  public static void setQueueCapacityForTesting(int capacity) {
    if (capacity <= 0) {
      throw new IllegalArgumentException("Queue capacity must be positive");
    }
    MAX_QUEUE_CAPACITY.set(capacity);
  }

  public static void resetForTesting() {
    synchronized (QUEUE_GATE) {
      for (CompensationTask task : PENDING_TASKS.values()) {
        cancelTaskFuture(task);
      }
      PENDING_TASKS.clear();
    }
    DISCONNECT_FENCED_CHARS.clear();
    OVERFLOW_REJECTED.set(0L);
    MAX_QUEUE_CAPACITY.set(DEFAULT_MAX_QUEUE_CAPACITY);
  }

  private static int drainAllActiveTrades(Database db, long characterId, CancelAction action)
      throws Exception {
    Set<String> seenTradeIds = new HashSet<>();
    int cancelledCount = 0;
    for (int round = 0; round < MAX_DRAIN_ROUNDS; round++) {
      TradeSession cancelled = action.cancel(db, characterId);
      if (cancelled == null) {
        return cancelledCount;
      }
      if (!seenTradeIds.add(cancelled.tradeId())) {
        throw new IllegalStateException(
            "Disconnect cancel loop repeated tradeId=" + cancelled.tradeId());
      }
      cancelledCount++;
    }
    throw new IllegalStateException(
        "Disconnect cancel exceeded max drain rounds for characterId=" + characterId);
  }

  private static void enqueueCompensation(
      Database db, long characterId, CancelAction action, long generation) {
    CompensationTask task = new CompensationTask(db, characterId, action, generation);
    boolean accepted;
    CompensationTask replaced = null;
    synchronized (QUEUE_GATE) {
      boolean exists = PENDING_TASKS.containsKey(characterId);
      if (!exists && PENDING_TASKS.size() >= MAX_QUEUE_CAPACITY.get()) {
        accepted = false;
      } else {
        replaced = PENDING_TASKS.put(characterId, task);
        accepted = true;
      }
    }
    if (replaced != null) {
      cancelTaskFuture(replaced);
    }
    if (!accepted) {
      OVERFLOW_REJECTED.incrementAndGet();
      log.error(
          "[L076] compensation queue full (cap={}); keeping fence active for char={}",
          MAX_QUEUE_CAPACITY.get(),
          characterId);
      return;
    }
    scheduleRetry(task, INITIAL_BACKOFF_MS);
  }

  private static void triggerImmediateCompensation(long characterId) {
    CompensationTask task = PENDING_TASKS.get(characterId);
    if (task == null) {
      return;
    }
    SCHEDULER.execute(() -> executeTask(task));
  }

  private static void scheduleRetry(CompensationTask task, long delayMs) {
    synchronized (task) {
      if (task.completed) {
        return;
      }
      if (task.scheduledFuture != null && !task.scheduledFuture.isDone()) {
        task.scheduledFuture.cancel(false);
      }
      task.scheduledFuture =
          SCHEDULER.schedule(() -> executeTask(task), delayMs, TimeUnit.MILLISECONDS);
    }
  }

  private static boolean executeTask(CompensationTask task) {
    synchronized (task) {
      if (task.completed) {
        return true;
      }
      if (PENDING_TASKS.get(task.characterId) != task) {
        task.completed = true;
        return true;
      }
      return runCompensationAttempt(task);
    }
  }

  private static boolean runCompensationAttempt(CompensationTask task) {
    try {
      int cancelled = drainAllActiveTrades(task.db, task.characterId, task.action);
      task.completed = true;
      PENDING_TASKS.remove(task.characterId, task);
      clearFenceIfMatching(task.characterId, task.generation);
      log.info(
          "[L076] compensation succeeded char={} attempts={} drained={}",
          task.characterId,
          task.attempts + 1,
          cancelled);
      return true;
    } catch (Exception failure) {
      return handleCompensationFailure(task, failure);
    }
  }

  private static boolean handleCompensationFailure(CompensationTask task, Exception failure) {
    task.attempts++;
    if (isTerminalDatabaseError(failure)) {
      task.completed = true;
      PENDING_TASKS.remove(task.characterId, task);
      clearFenceIfMatching(task.characterId, task.generation);
      log.warn(
          "[L076] compensation stopped on closed/terminal db char={}: {}",
          task.characterId,
          failure.getMessage());
      return true;
    }
    if (task.attempts >= MAX_RETRY_ATTEMPTS) {
      task.completed = true;
      PENDING_TASKS.remove(task.characterId, task);
      log.error(
          "[L076] compensation exhausted {} attempts char={}; fence retained: {}",
          task.attempts,
          task.characterId,
          failure.getMessage());
      return false;
    }
    long backoffMs = computeBackoffMs(task.attempts);
    log.warn(
        "[L076] compensation retry {}/{} failed char={}: {}; next in {}ms",
        task.attempts,
        MAX_RETRY_ATTEMPTS,
        task.characterId,
        failure.getMessage(),
        backoffMs);
    scheduleRetry(task, backoffMs);
    return false;
  }

  private static long computeBackoffMs(int attempts) {
    int shift = Math.min(Math.max(attempts - 1, 0), 10);
    long candidate = INITIAL_BACKOFF_MS << shift;
    return Math.min(candidate, MAX_BACKOFF_MS);
  }

  private static boolean isTerminalDatabaseError(Exception failure) {
    String msg = failure.getMessage();
    return msg != null && msg.contains("Database is closed");
  }

  private static void cancelExistingTask(long characterId) {
    CompensationTask existing = PENDING_TASKS.remove(characterId);
    if (existing != null) {
      cancelTaskFuture(existing);
    }
  }

  private static void cancelTaskFuture(CompensationTask task) {
    synchronized (task) {
      task.completed = true;
      if (task.scheduledFuture != null) {
        task.scheduledFuture.cancel(false);
        task.scheduledFuture = null;
      }
    }
  }

  private static void clearFenceIfMatching(long characterId, long generation) {
    DISCONNECT_FENCED_CHARS.computeIfPresent(
        characterId, (id, current) -> current.generation() == generation ? null : current);
  }
}
