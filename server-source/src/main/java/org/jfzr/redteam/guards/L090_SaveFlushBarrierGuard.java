// 【模块职责】提供统一的 SQLite WAL 异步批写刷盘栅栏，覆盖顶号接管、异常断连与在线热备份边界。
// 【上游入口与下游输出】供 GameHandler 顶号/断连清理与 SaveGuardianService 快照调用，底层委托 P12WaveRouter.flushBatchEngine 或显式 DAO 刷盘。
// 【线程模型与不变量】按 Database 粒度执行可线性化的两阶段单飞行合并（Single-Flight Coalescing），保证调用前入队的写操作在返回前已提交且 32 线程风暴不放大写锁竞争。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改合并队列或超时策略后，运行 org.jfzr.redteam.race.L090_WalFlushBarrierRaceTest 验证零陈旧读与无死锁。
package org.jfzr.redteam.guards;

import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Unified WAL flush barrier capsule for session takeover, abnormal disconnect, and online hot
 * snapshots.
 *
 * <p>Rollback switch: {@code -Djfzr.l090.flushBarrier=false} bypasses the barrier cleanly.
 */
public final class L090_SaveFlushBarrierGuard {
  public static final String FLAG_KEY = "jfzr.l090.flushBarrier";
  public static final long DEFAULT_HANDOFF_TIMEOUT_MS = 500L;
  public static final long DEFAULT_SNAPSHOT_TIMEOUT_MS = 2_000L;

  private static final Logger log = LoggerFactory.getLogger(L090_SaveFlushBarrierGuard.class);
  private static final WeakHashMap<Database, Coalescer> COALESCERS = new WeakHashMap<>();
  private static final ThreadPoolExecutor FLUSH_EXECUTOR = createFlushExecutor();

  private static final LongAdder TOTAL_REQUESTS = new LongAdder();
  private static final LongAdder EXECUTED_FLUSHES = new LongAdder();
  private static final LongAdder COALESCED_REQUESTS = new LongAdder();
  private static final LongAdder TIMEOUT_COUNT = new LongAdder();
  private static final LongAdder ERROR_COUNT = new LongAdder();
  private static final LongAdder TOTAL_ELAPSED_NANOS = new LongAdder();
  private static final AtomicLong LAST_ELAPSED_MS = new AtomicLong();

  private L090_SaveFlushBarrierGuard() {}

  /** Structured outcome of a flush barrier invocation. */
  public record FlushResult(
      boolean flushed,
      boolean coalesced,
      boolean timedOut,
      boolean skipped,
      long elapsedMs,
      String reason,
      Throwable error) {
    static FlushResult skipped(String reason) {
      return new FlushResult(false, false, false, true, 0L, reason, null);
    }
  }

  private record WaveTicket(CompletableFuture<Void> future, boolean coalesced) {}

  private static final class FlushWave {
    final CompletableFuture<Void> future = new CompletableFuture<>();
    final Runnable action;

    FlushWave(Runnable action) {
      this.action = action;
    }
  }

  private static final class Coalescer {
    FlushWave accepting;
    boolean running;

    synchronized WaveTicket enqueueOrJoin(Runnable action) {
      if (accepting != null) {
        return new WaveTicket(accepting.future, true);
      }
      FlushWave wave = new FlushWave(action);
      accepting = wave;
      if (!running) {
        running = true;
        FLUSH_EXECUTOR.execute(this::drainLoop);
        return new WaveTicket(wave.future, false);
      }
      return new WaveTicket(wave.future, true);
    }

    private void drainLoop() {
      while (true) {
        FlushWave wave = nextWave();
        if (wave == null) {
          return;
        }
        executeWave(wave);
      }
    }

    private synchronized FlushWave nextWave() {
      if (accepting == null) {
        running = false;
        return null;
      }
      FlushWave wave = accepting;
      accepting = null;
      return wave;
    }

    private void executeWave(FlushWave wave) {
      EXECUTED_FLUSHES.increment();
      try {
        wave.action.run();
        wave.future.complete(null);
      } catch (Throwable failure) {
        wave.future.completeExceptionally(failure);
      }
    }
  }

  public static boolean isEnabled() {
    return Boolean.parseBoolean(System.getProperty(FLAG_KEY, "true"));
  }

  /**
   * Flushes the shared {@link P12WaveRouter} WAL batch engine for {@code db} within a bounded
   * timeout, coalescing concurrent callers targeting the same {@link Database}.
   */
  public static FlushResult flushBeforeHandoff(Database db, String reason, long timeoutMs) {
    return flushWithAction(db, () -> P12WaveRouter.flushBatchEngine(db), reason, timeoutMs);
  }

  /**
   * Flushes an explicit {@link P12WaveStateDao} WAL batch engine for {@code db} within a bounded
   * timeout using the same per-{@link Database} single-flight coalescer.
   */
  public static FlushResult flushBeforeHandoff(
      Database db, P12WaveStateDao dao, String reason, long timeoutMs) {
    if (dao == null) {
      return flushBeforeHandoff(db, reason, timeoutMs);
    }
    return flushWithAction(db, dao::flush, reason, timeoutMs);
  }

  /**
   * Drains the async WAL batch queue before {@code SaveGuardianService.snapshot()} starts an online
   * SQLite backup.
   */
  public static FlushResult flushBeforeSnapshot(Database db) {
    return flushBeforeHandoff(db, "snapshot", DEFAULT_SNAPSHOT_TIMEOUT_MS);
  }

  /**
   * Executes a custom flush action under the per-{@link Database} single-flight barrier and
   * records latency/timeout/error telemetry.
   */
  public static FlushResult flushWithAction(
      Database db, Runnable flushAction, String reason, long timeoutMs) {
    String normalizedReason = (reason == null || reason.isBlank()) ? "unspecified" : reason;
    if (!isEnabled() || db == null || flushAction == null) {
      return FlushResult.skipped(normalizedReason);
    }
    long effectiveTimeoutMs = timeoutMs > 0L ? timeoutMs : DEFAULT_HANDOFF_TIMEOUT_MS;
    TOTAL_REQUESTS.increment();
    long startNanos = System.nanoTime();
    WaveTicket ticket = coalescerFor(db).enqueueOrJoin(flushAction);
    if (ticket.coalesced()) {
      COALESCED_REQUESTS.increment();
    }
    return awaitTicket(ticket, normalizedReason, effectiveTimeoutMs, startNanos);
  }

  private static FlushResult awaitTicket(
      WaveTicket ticket, String reason, long timeoutMs, long startNanos) {
    try {
      ticket.future().get(timeoutMs, TimeUnit.MILLISECONDS);
      long elapsedMs = recordElapsed(startNanos);
      return new FlushResult(true, ticket.coalesced(), false, false, elapsedMs, reason, null);
    } catch (TimeoutException timeout) {
      long elapsedMs = recordElapsed(startNanos);
      TIMEOUT_COUNT.increment();
      log.warn(
          "[l090] WAL flush barrier timed out after {}ms (limit={}ms, reason={})",
          elapsedMs,
          timeoutMs,
          reason);
      return new FlushResult(false, ticket.coalesced(), true, false, elapsedMs, reason, timeout);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      long elapsedMs = recordElapsed(startNanos);
      ERROR_COUNT.increment();
      log.warn("[l090] WAL flush barrier interrupted (reason={})", reason, interrupted);
      return new FlushResult(
          false, ticket.coalesced(), false, false, elapsedMs, reason, interrupted);
    } catch (ExecutionException execution) {
      Throwable cause = execution.getCause() != null ? execution.getCause() : execution;
      long elapsedMs = recordElapsed(startNanos);
      ERROR_COUNT.increment();
      log.warn("[l090] WAL flush barrier failed (reason={}): {}", reason, cause.getMessage(), cause);
      return new FlushResult(false, ticket.coalesced(), false, false, elapsedMs, reason, cause);
    }
  }

  private static Coalescer coalescerFor(Database db) {
    synchronized (COALESCERS) {
      return COALESCERS.computeIfAbsent(db, ignored -> new Coalescer());
    }
  }

  private static long recordElapsed(long startNanos) {
    long elapsedNanos = Math.max(0L, System.nanoTime() - startNanos);
    TOTAL_ELAPSED_NANOS.add(elapsedNanos);
    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(elapsedNanos);
    LAST_ELAPSED_MS.set(elapsedMs);
    return elapsedMs;
  }

  private static ThreadPoolExecutor createFlushExecutor() {
    AtomicInteger threadSeq = new AtomicInteger(1);
    ThreadFactory factory =
        task -> {
          Thread thread = new Thread(task, "l090-flush-barrier-" + threadSeq.getAndIncrement());
          thread.setDaemon(true);
          return thread;
        };
    ThreadPoolExecutor executor =
        new ThreadPoolExecutor(4, 4, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), factory);
    executor.allowCoreThreadTimeOut(true);
    return executor;
  }

  public static long totalRequests() {
    return TOTAL_REQUESTS.sum();
  }

  public static long executedFlushes() {
    return EXECUTED_FLUSHES.sum();
  }

  public static long coalescedRequests() {
    return COALESCED_REQUESTS.sum();
  }

  public static long timeoutCount() {
    return TIMEOUT_COUNT.sum();
  }

  public static long errorCount() {
    return ERROR_COUNT.sum();
  }

  public static long totalElapsedNanos() {
    return TOTAL_ELAPSED_NANOS.sum();
  }

  public static long lastElapsedMs() {
    return LAST_ELAPSED_MS.get();
  }

  public static void resetMetricsForTest() {
    TOTAL_REQUESTS.reset();
    EXECUTED_FLUSHES.reset();
    COALESCED_REQUESTS.reset();
    TIMEOUT_COUNT.reset();
    ERROR_COUNT.reset();
    TOTAL_ELAPSED_NANOS.reset();
    LAST_ELAPSED_MS.set(0L);
  }
}
