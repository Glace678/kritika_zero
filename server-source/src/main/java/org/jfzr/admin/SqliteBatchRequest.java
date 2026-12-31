// 【职责】维护单条 SQLite 写请求从等候、执行到真实提交回执的边界。
// 【入口】批写线程在保存点里调用 run，提交后再发布结果和通知。
// 【不变量】尚未开始可取消；开始后调用方不能把可能已提交的写入当作取消。
// 【验证】SqliteBatchCloseRegression 覆盖排队取消、执行中中断和失败回滚。
package org.jfzr.admin;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;

final class SqliteBatchRequest<T> extends CompletableFuture<T> {
  private enum Phase { QUEUED, STARTED, CANCELLED }

  private final AtomicReference<Phase> phase = new AtomicReference<>(Phase.QUEUED);
  private final SqliteWriteBatchEngine.Job<T> command;
  private final Consumer<T> onCommit;
  final boolean urgent;
  private T value;
  private Throwable failure;

  SqliteBatchRequest(SqliteWriteBatchEngine.Job<T> command, boolean urgent, Consumer<T> onCommit) {
    this.command = command;
    this.urgent = urgent;
    this.onCommit = onCommit;
  }

  @Override
  public boolean cancel(boolean interruptWorker) {
    if (phase.compareAndSet(Phase.QUEUED, Phase.CANCELLED) || phase.get() == Phase.CANCELLED) {
      return super.cancel(false);
    }
    return false;
  }

  T awaitOutcome() throws Exception {
    boolean interrupted = false;
    try {
      while (true) {
        try {
          return get();
        } catch (InterruptedException stop) {
          if (cancel(false)) {
            throw stop;
          }
          interrupted = true;
        } catch (ExecutionException failed) {
          if (failed.getCause() instanceof Exception cause) {
            throw cause;
          }
          throw failed;
        }
      }
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  void run(Connection connection, Statement transaction, LongAdder sqlErrors) throws Throwable {
    if (!phase.compareAndSet(Phase.QUEUED, Phase.STARTED)) {
      return;
    }
    transaction.execute("SAVEPOINT p9_request");
    try {
      value = command.run(connection);
    } catch (Exception rejected) {
      failure = rejected;
      rollbackSavepoint(transaction, rejected);
      if (rejected instanceof SQLException) {
        sqlErrors.increment();
      }
    } catch (Throwable fatal) {
      rollbackSavepoint(transaction, fatal);
      throw fatal;
    }
    transaction.execute("RELEASE p9_request");
  }

  private static void rollbackSavepoint(Statement transaction, Throwable failure) throws Throwable {
    try {
      transaction.execute("ROLLBACK TO p9_request");
    } catch (SQLException cleanup) {
      // RAISE(ROLLBACK) may already have rolled back the whole transaction.
      failure.addSuppressed(cleanup);
      throw failure;
    }
  }

  void applyOnCommit() {
    if (phase.get() == Phase.STARTED && failure == null && onCommit != null) {
      onCommit.accept(value);
    }
  }

  void abortBatch(Throwable batchFailure) {
    if (failure == null) {
      failure = batchFailure;
    } else if (failure != batchFailure) {
      failure.addSuppressed(batchFailure);
    }
  }

  void failBeforeResult(Throwable cause) {
    phase.compareAndSet(Phase.QUEUED, Phase.STARTED);
    if (phase.get() != Phase.CANCELLED) {
      completeExceptionally(cause);
    }
  }

  void done() {
    if (failure != null) {
      failBeforeResult(failure);
    } else if (phase.get() == Phase.STARTED) {
      complete(value);
    }
  }
}
