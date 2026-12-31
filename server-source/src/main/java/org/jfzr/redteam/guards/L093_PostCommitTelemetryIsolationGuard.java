// 【模块职责】隔离主业务事务提交后的外围统计与审计写入异常，防止回包与同步帧丢失。
// 【上游入口与下游输出】供 Phase9GameplayRouter 与 P12WaveRouter 接入，输出原子失败计数与降级告警。
// 【线程模型与不变量】无锁原子计数与引用更新支持多线程并发；绝不吞掉业务拒单异常或 Error。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 L093_PostCommitSplitTxRecoveryTest 验证隔离与透传契约。

package org.jfzr.redteam.guards;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import org.jfzr.data.dao.P12WaveStateDao;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Plug-and-play post-commit telemetry isolation guard capsule (L093).
 *
 * <p>Wraps peripheral statistics/audit writes executed after a primary gameplay/economy transaction
 * has already committed (such as {@code Phase9Expansion.observe} and {@code
 * P12WaveStateDao.recordHit}). Isolates SQL/runtime persistence failures so committed S2C replies
 * and {@code plantAccountSync} frames are never dropped, while preserving observability via an
 * atomic failure counter, last-failure summary, SLF4J warning log, and optional callback.
 *
 * <p>Business rejection exceptions ({@link IllegalArgumentException}, {@link ArithmeticException},
 * {@link P12WaveStateDao.BusinessRejectionException}) and JVM {@link Error}s are always rethrown
 * untouched.
 */
public final class L093_PostCommitTelemetryIsolationGuard {
  private static final Logger LOG =
      LoggerFactory.getLogger(L093_PostCommitTelemetryIsolationGuard.class);
  private static final String DEFAULT_CHANNEL = "post-commit-telemetry";
  private static final int MAX_CAUSE_DEPTH = 16;

  private static final Scope SHARED = new Scope(null);

  @FunctionalInterface
  public interface ThrowingRunnable {
    void run() throws Exception;
  }

  @FunctionalInterface
  public interface ThrowingSupplier<R> {
    R get() throws Exception;
  }

  /** Immutable snapshot of a degraded post-commit telemetry write failure. */
  public record FailureRecord(
      String channelTag, String exceptionType, String message, long timestampMillis) {
    public String summary() {
      return "[" + channelTag + "] " + exceptionType + ": " + message;
    }
  }

  /** Isolated counter and callback scope for independent test or subsystem instrumentation. */
  public static final class Scope {
    private final AtomicLong failedWrites = new AtomicLong();
    private final AtomicReference<FailureRecord> lastFailure = new AtomicReference<>();
    private final AtomicReference<BiConsumer<FailureRecord, Throwable>> warningCallback =
        new AtomicReference<>();

    public Scope(BiConsumer<FailureRecord, Throwable> initialCallback) {
      this.warningCallback.set(initialCallback);
    }

    public boolean runBestEffort(String channelTag, ThrowingRunnable telemetryWrite) {
      Objects.requireNonNull(telemetryWrite, "telemetryWrite");
      String tag = normalizeTag(channelTag);
      try {
        telemetryWrite.run();
        return true;
      } catch (Error fatal) {
        throw fatal;
      } catch (Throwable failure) {
        rethrowIfBusinessRejection(failure);
        recordDegradedFailure(tag, failure);
        return false;
      }
    }

    public <R> R guardPostCommit(
        String channelTag, ThrowingSupplier<R> replyBuilder, ThrowingRunnable telemetryWrite)
        throws Exception {
      Objects.requireNonNull(replyBuilder, "replyBuilder");
      Objects.requireNonNull(telemetryWrite, "telemetryWrite");
      runBestEffort(channelTag, telemetryWrite);
      return replyBuilder.get();
    }

    public <R> R guardPostCommitUnchecked(
        String channelTag, Supplier<R> replyBuilder, ThrowingRunnable telemetryWrite) {
      Objects.requireNonNull(replyBuilder, "replyBuilder");
      Objects.requireNonNull(telemetryWrite, "telemetryWrite");
      runBestEffort(channelTag, telemetryWrite);
      return replyBuilder.get();
    }

    public long failedTelemetryWrites() {
      return failedWrites.get();
    }

    public FailureRecord lastFailure() {
      return lastFailure.get();
    }

    public String lastFailureSummary() {
      FailureRecord record = lastFailure.get();
      return record == null ? "" : record.summary();
    }

    public void setWarningCallback(BiConsumer<FailureRecord, Throwable> callback) {
      warningCallback.set(callback);
    }

    public void resetForTest() {
      failedWrites.set(0L);
      lastFailure.set(null);
      warningCallback.set(null);
    }

    private void recordDegradedFailure(String tag, Throwable failure) {
      long count = failedWrites.incrementAndGet();
      String message = formatFailureMessage(failure);
      FailureRecord record =
          new FailureRecord(tag, failure.getClass().getName(), message, System.currentTimeMillis());
      lastFailure.set(record);
      LOG.warn(
          "L093 telemetry write degraded [channel={}, failures={}, type={}]: {}",
          tag,
          count,
          record.exceptionType(),
          message,
          failure);
      invokeWarningCallback(record, failure);
    }

    private void invokeWarningCallback(FailureRecord record, Throwable failure) {
      BiConsumer<FailureRecord, Throwable> callback = warningCallback.get();
      if (callback == null) {
        return;
      }
      try {
        callback.accept(record, failure);
      } catch (RuntimeException callbackFailure) {
        LOG.error(
            "L093 warning callback failed for channel={}", record.channelTag(), callbackFailure);
      }
    }
  }

  private L093_PostCommitTelemetryIsolationGuard() {}

  public static Scope newScope(BiConsumer<FailureRecord, Throwable> warningCallback) {
    return new Scope(warningCallback);
  }

  public static boolean runBestEffort(String channelTag, ThrowingRunnable telemetryWrite) {
    return SHARED.runBestEffort(channelTag, telemetryWrite);
  }

  public static <R> R guardPostCommit(
      ThrowingSupplier<R> replyBuilder, ThrowingRunnable telemetryWrite) throws Exception {
    return SHARED.guardPostCommit(DEFAULT_CHANNEL, replyBuilder, telemetryWrite);
  }

  public static <R> R guardPostCommit(
      String channelTag, ThrowingSupplier<R> replyBuilder, ThrowingRunnable telemetryWrite)
      throws Exception {
    return SHARED.guardPostCommit(channelTag, replyBuilder, telemetryWrite);
  }

  public static <R> R guardPostCommitUnchecked(
      String channelTag, Supplier<R> replyBuilder, ThrowingRunnable telemetryWrite) {
    return SHARED.guardPostCommitUnchecked(channelTag, replyBuilder, telemetryWrite);
  }

  public static long failedTelemetryWrites() {
    return SHARED.failedTelemetryWrites();
  }

  public static FailureRecord lastFailure() {
    return SHARED.lastFailure();
  }

  public static String lastFailureSummary() {
    return SHARED.lastFailureSummary();
  }

  public static void setWarningCallback(BiConsumer<FailureRecord, Throwable> callback) {
    SHARED.setWarningCallback(callback);
  }

  public static void resetForTest() {
    SHARED.resetForTest();
  }

  private static String formatFailureMessage(Throwable failure) {
    String top = failure.getMessage() == null ? "(no message)" : failure.getMessage();
    Throwable root = failure;
    int depth = 0;
    while (root.getCause() != null && root.getCause() != root && depth < MAX_CAUSE_DEPTH) {
      root = root.getCause();
      depth++;
    }
    if (root == failure || root.getMessage() == null || top.contains(root.getMessage())) {
      return top;
    }
    return top + " [root=" + root.getClass().getSimpleName() + ": " + root.getMessage() + "]";
  }

  private static String normalizeTag(String channelTag) {
    if (channelTag == null || channelTag.isBlank()) {
      return DEFAULT_CHANNEL;
    }
    return channelTag.trim();
  }

  private static void rethrowIfBusinessRejection(Throwable failure) {
    RuntimeException businessRejection = findBusinessRejection(failure);
    if (businessRejection != null) {
      throw businessRejection;
    }
  }

  private static RuntimeException findBusinessRejection(Throwable root) {
    Throwable current = root;
    int depth = 0;
    while (current != null && depth < MAX_CAUSE_DEPTH) {
      if (current instanceof P12WaveStateDao.BusinessRejectionException
          || current instanceof IllegalArgumentException
          || current instanceof ArithmeticException) {
        return (RuntimeException) current;
      }
      current = current.getCause();
      depth++;
    }
    return null;
  }
}
