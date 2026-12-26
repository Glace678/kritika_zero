// 【模块职责】把写任务聚合到专用 SQLite 写入线程并记录提交状态。
// 【上游入口与下游输出】调用方提交任务，工作线程完成事务后通过 Future 返还结果。
// 【线程模型与不变量】写线程独占批次；异步完成必须与事务结束次序匹配。
// 【安全修改指南（供人类与轻量 AI 阅读）】改提交策略要在新建库对照成功回执和关闭排空。
package org.jfzr.admin;

import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;

/** One writer, bounded backlog, separate query-only WAL readers. No result before COMMIT. */
public final class SqliteWriteBatchEngine implements AutoCloseable {
  @FunctionalInterface
  public interface Job<T> {
    T run(Connection connection) throws Exception;
  }

  private static final class Work<T> {
    final Job<T> fn;
    final boolean urgent;
    final CompletableFuture<T> future = new CompletableFuture<>();
    T value;
    Throwable failure;

    Work(Job<T> fn, boolean urgent) {
      this.fn = fn;
      this.urgent = urgent;
    }

    void run(Connection connection) throws Exception {
      value = fn.run(connection);
    }

    void done() {
      if (failure == null) {
        future.complete(value);
      } else {
        future.completeExceptionally(failure);
      }
    }
  }

  private final Work<Void> shutdown = new Work<>(connection -> null, true);
  private final BlockingQueue<Work<?>> queue = new ArrayBlockingQueue<>(2048);
  private final ConcurrentLinkedQueue<Connection> readers = new ConcurrentLinkedQueue<>();
  private final Semaphore permits;
  private final List<Connection> leases = new ArrayList<>();
  private final Thread worker;
  private final Connection writer;
  private final AtomicBoolean stopped = new AtomicBoolean();
  private final LongAdder commits = new LongAdder(), bad = new LongAdder();
  private final int window;

  public SqliteWriteBatchEngine(Database db, int milliseconds, int readerCount)
      throws SQLException {
    if (milliseconds < 5 || milliseconds > 15 || readerCount < 1 || readerCount > 16) {
      throw new IllegalArgumentException();
    }

    permits = new Semaphore(readerCount);
    window = milliseconds;
    writer = db.open();
    try {
      for (int i = 0; i < readerCount; i++) {
        Connection connection = db.open();
        leases.add(connection);
        try (var statement = connection.createStatement()) {
          statement.execute("PRAGMA query_only=ON");
        }
        readers.add(connection);
      }
    } catch (SQLException failure) {
      throw closeConnections(failure);
    }
    worker = Thread.ofPlatform().name("p9-WAL-writer").daemon(true).start(this::loop);
  }

  public int queued() {
    return queue.size();
  }

  public long commits() {
    return commits.sum();
  }

  public long errors() {
    return bad.sum();
  }

  public synchronized <T> CompletableFuture<T> submit(boolean immediate, Job<T> fn) {
    var work = new Work<>(fn, immediate);
    if (stopped.get() || !queue.offer(work)) {
      work.future.completeExceptionally(new RejectedExecutionException("WAL queue full"));
    }

    return work.future;
  }

  public <T> T write(boolean immediate, Job<T> job) throws Exception {
    if (Thread.currentThread() == worker) {
      throw new IllegalStateException("recursive submission");
    }

    try {
      return submit(immediate, job).get();
    } catch (ExecutionException executionException) {
      if (executionException.getCause() instanceof Exception ex) {
        throw ex;
      }
      throw executionException;
    }
  }

  public <T> T read(Job<T> fn) throws Exception {
    if (stopped.get()) {
      throw new IllegalStateException("closed");
    }

    permits.acquire();
    try {
      if (stopped.get()) {
        throw new IllegalStateException("closed");
      }

      Connection connection = readers.remove();
      try {
        return fn.run(connection);
      } finally {
        readers.add(connection);
      }
    } finally {
      permits.release();
    }
  }

  private void loop() {
    var batch = new ArrayList<Work<?>>(128);
    while (!stopped.get() || !queue.isEmpty()) {
      try {
        Work<?> work = queue.take();
        if (work == shutdown) {
          return;
        }

        batch.add(work);
        long until = System.nanoTime() + window * 1_000_000L;
        while (batch.size() < 128 && !work.urgent && !stopped.get()) {
          long remaining = until - System.nanoTime();
          if (remaining <= 0) {
            break;
          }

          work = queue.poll(remaining, TimeUnit.NANOSECONDS);
          if (work == null || work == shutdown) {
            break;
          }

          batch.add(work);
        }
        apply(batch);
      } catch (InterruptedException interruptedException) {
        if (!batch.isEmpty()) {
          apply(batch);
        }

      } finally {
        batch.clear();
      }
    }
  }

  // Business rejections are not WAL errors. Count only failures reported by JDBC.
  private void recordSqlFailure(Exception failure) {
    if (failure instanceof SQLException) {
      bad.increment();
    }
  }

  private void apply(List<Work<?>> items) {
    try (var tx = new WriteTxn(writer);
        var statement = writer.createStatement()) {
      for (var job : items) {
        statement.execute("SAVEPOINT p9_request");
        try {
          job.run(writer);
        } catch (Exception failure) {
          statement.execute("ROLLBACK TO p9_request");
          job.failure = failure;
          recordSqlFailure(failure);
        }
        statement.execute("RELEASE p9_request");
      }
      tx.commit();
      commits.increment();
    } catch (Throwable problem) {
      bad.increment();
      for (var job : items) {
        job.failure = problem;
      }
    }
    for (var job : items) {
      job.done();
    }
  }

  private SQLException closeConnections(SQLException failure) {
    for (int index = 0; index <= leases.size(); index++) {
      Connection connection = index == leases.size() ? writer : leases.get(index);
      try {
        connection.close();
      } catch (SQLException closing) {
        if (failure == null) {
          failure = closing;
        } else {
          failure.addSuppressed(closing);
        }
      }
    }
    return failure;
  }

  private void awaitWriter() {
    boolean interrupted = false;
    while (worker.isAlive()) {
      try {
        worker.join();
      } catch (InterruptedException duringDrain) {
        interrupted = true;
      }
    }
    if (interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  @Override
  public void close() throws SQLException {
    synchronized (this) {
      if (!stopped.compareAndSet(false, true)) {
        return;
      }

      // Never interrupt an in-flight commit. A full queue already guarantees a wake-up.
      queue.offer(shutdown);
    }
    awaitWriter();
    permits.acquireUninterruptibly(leases.size());
    try {
      SQLException failure = closeConnections(null);
      if (failure != null) {
        throw failure;
      }
    } finally {
      permits.release(leases.size());
    }
  }
}
