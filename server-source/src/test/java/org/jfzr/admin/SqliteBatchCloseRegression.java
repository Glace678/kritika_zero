/* 【模块职责】中断关闭调用者时仍排空已接收写入，归还每个自有 SQLite 连接。
 * 【上游入口与下游输出】由 Phase D 注册入口在临时库运行，不接触玩家记录或外部服务。
 * 【线程模型与不变量】关闭结束后调用者中断标记不丢，已接收事务只提交一次。
 * 【安全修改指南】只回收当前用例实际创建且持有的连接。
 */
package org.jfzr.admin;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.data.Database;

public final class SqliteBatchCloseRegression {
  private SqliteBatchCloseRegression() {}

  public static void check(Path folder) throws Exception {
    Path file = folder.resolve("batch-owner-shutdown.db");
    try (Database db = new Database(file.toString())) {
      checkResources(db);
    } finally {
      Files.deleteIfExists(file);
    }
    System.out.println("BATCH_CLOSE inflight commit once, both leases closed, interrupt preserved");
  }

  private static void checkResources(Database db) throws Exception {
    SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 1);
    Connection writer = engine.write(true, link -> {
      try (var sql = link.createStatement()) {
        sql.execute("CREATE TABLE awarded(value INTEGER)");
      }
      return link;
    });
    Connection reader = engine.read(link -> link);
    try {
      checkInterrupt(engine, writer, reader);
      verifyAward(db);
    } finally {
      engine.close();
      if (!writer.isClosed()) {
        writer.close();
      }
      if (!reader.isClosed()) {
        reader.close();
      }
    }
  }

  private static void verifyAward(Database db) throws Exception {
    try (var fresh = db.open();
        var sql = fresh.createStatement();
        var row = sql.executeQuery("SELECT count(*),sum(value) FROM awarded")) {
      if (!row.next() || row.getInt(1) != 1 || row.getInt(2) != 19) {
        throw new AssertionError("accepted work must commit exactly once");
      }
    }
  }

  private static void checkInterrupt(SqliteWriteBatchEngine engine, Connection writer, Connection reader)
      throws Exception {
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var accepted = engine.submit(true, link -> {
      started.countDown();
      if (!release.await(8, TimeUnit.SECONDS)) {
        throw new AssertionError("writer was not released");
      }
      try (var sql = link.createStatement()) {
        return sql.executeUpdate("INSERT INTO awarded VALUES(19)");
      }
    });
    if (!started.await(5, TimeUnit.SECONDS)) {
      throw new AssertionError("private writer never started");
    }
    var problem = new AtomicReference<Exception>();
    var interrupted = new AtomicBoolean();
    Thread closer = Thread.ofPlatform().name("private-test-batch-close").start(() -> {
      Thread.currentThread().interrupt();
      try {
        engine.close();
      } catch (Exception failure) {
        problem.set(failure);
      }
      interrupted.set(Thread.currentThread().isInterrupted());
    });
    try {
      long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
      while (closer.isAlive() && closer.getState() != Thread.State.WAITING && System.nanoTime() < until) {
        Thread.sleep(1);
      }
    } finally {
      release.countDown();
    }
    closer.join(5000);
    if (closer.isAlive() || accepted.get(5, TimeUnit.SECONDS) != 1 || problem.get() != null
        || !interrupted.get() || !writer.isClosed() || !reader.isClosed()) {
      throw new AssertionError("interrupted close did not drain and release its owned connections",
          problem.get());
    }
  }
}
