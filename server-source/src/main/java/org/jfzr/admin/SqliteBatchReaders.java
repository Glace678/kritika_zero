// 【职责】管理有上限的 SQLite query_only 读连接。
// 【入口】批写引擎委派读回调；回调结束归还连接，坏连接在同一数据库重建。
// 【不变量】嵌套读不能等待自己持有的许可；关闭后等待全部许可再回收连接。
// 【验证】SqliteBatchCloseRegression 验证连接替换、回调嵌套和关闭时序。
package org.jfzr.admin;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class SqliteBatchReaders {
  private static final Logger log = LoggerFactory.getLogger(SqliteBatchReaders.class);
  private final ConcurrentLinkedQueue<Connection> readers = new ConcurrentLinkedQueue<>();
  private final ThreadLocal<Boolean> reading = new ThreadLocal<>();
  private final Database db;
  private final AtomicBoolean stopped;
  private final Semaphore permits;
  private final int count;

  SqliteBatchReaders(Database db, AtomicBoolean stopped, int count) throws SQLException {
    this.db = db;
    this.stopped = stopped;
    this.count = count;
    permits = new Semaphore(count);
    try {
      for (int i = 0; i < count; i++) {
        readers.add(openReader());
      }
    } catch (SQLException failure) {
      throw close(failure);
    }
  }

  boolean inReadCallback() {
    return reading.get() != null;
  }

  <T> T read(SqliteWriteBatchEngine.Job<T> fn) throws Exception {
    requireOpen();
    boolean nested = reading.get() != null;
    acquireReader(nested);
    try {
      requireOpen();
      return runReader(fn, nested);
    } finally {
      permits.release();
    }
  }

  private void requireOpen() {
    if (stopped.get()) {
      throw new IllegalStateException("closed");
    }
  }

  private void acquireReader(boolean nested) throws InterruptedException {
    if (!nested) {
      permits.acquire();
      return;
    }
    // A reader cannot wait for the same lease its own callback still holds.
    if (!permits.tryAcquire()) {
      throw new IllegalStateException("Nested SQLite read needs a free reader");
    }
  }

  private <T> T runReader(SqliteWriteBatchEngine.Job<T> fn, boolean nested) throws Exception {
    Connection connection = borrowReader();
    if (!nested) {
      reading.set(true);
    }
    try {
      return fn.run(connection);
    } finally {
      if (!nested) {
        reading.remove();
      }
      returnReader(connection);
    }
  }

  private Connection borrowReader() throws SQLException {
    Connection connection = readers.poll();
    if (isReaderUsable(connection)) {
      return connection;
    }
    retireReader(connection);
    requireOpen();
    return openReader();
  }

  private void returnReader(Connection connection) {
    if (isReaderUsable(connection)) {
      readers.add(connection);
      return;
    }
    retireReader(connection);
    if (stopped.get()) {
      return;
    }
    try {
      readers.add(openReader());
    } catch (SQLException failure) {
      log.warn("Could not rebuild closed SQLite reader connection immediately", failure);
    }
  }

  private Connection openReader() throws SQLException {
    Connection connection = db.open();
    try (var statement = connection.createStatement()) {
      statement.execute("PRAGMA query_only=ON");
    } catch (SQLException failure) {
      SqliteWriteBatchEngine.closeDiscarded(connection);
      throw failure;
    }
    return connection;
  }

  private static boolean isReaderUsable(Connection connection) {
    if (connection == null) {
      return false;
    }
    try {
      return !connection.isClosed();
    } catch (SQLException failure) {
      log.debug("SQLite reader health check failed; replacing reader connection", failure);
      return false;
    }
  }

  private void retireReader(Connection connection) {
    if (connection == null) {
      return;
    }
    SqliteWriteBatchEngine.closeDiscarded(connection);
  }

  SQLException close(SQLException failure) {
    permits.acquireUninterruptibly(count);
    try {
      Connection reader;
      while ((reader = readers.poll()) != null) {
        failure = SqliteWriteBatchEngine.closeLease(reader, failure);
      }
      return failure;
    } finally {
      permits.release(count);
    }
  }
}
