// 【职责】验证同库待提交命令可取消，不误写已取消交易，也不泄漏连接。
// 【入口】独立 main，只在临时 SQLite 上使用正常 TradeModels.runImmediate。
// 【不变量】持锁方仍可提交，取消后下一个合法写者仍能正常使用数据库。
// 【检查】验证业务查询和最终租约数，不假设线程调度顺序。
package org.jfzr.economy;

import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.data.Database;

public final class EconomyWriterTurnRegression {
  private EconomyWriterTurnRegression() {}

  public static void main(String[] args) throws Exception {
    var file = Files.createTempFile("economy-turn-", ".db");
    try (var db = new Database(file.toString()); var pool = Executors.newSingleThreadExecutor()) {
      CountDownLatch active = new CountDownLatch(1);
      CountDownLatch finish = new CountDownLatch(1);
      var holder = pool.submit(() -> TradeModels.runImmediate(db, connection -> {
        try (var sql = connection.createStatement()) {
          sql.execute("CREATE TABLE receipt(value INTEGER)");
        }
        active.countDown();
        if (!finish.await(12, TimeUnit.SECONDS)) {
          throw new AssertionError("test holder did not release");
        }
        return true;
      }));
      try {
        if (!active.await(4, TimeUnit.SECONDS)) {
          throw new AssertionError("test holder did not enter its transaction");
        }
        verifyCanceledWaiter(db);
      } finally {
        finish.countDown();
      }
      holder.get(4, TimeUnit.SECONDS);
      TradeModels.runImmediate(db, connection -> {
        try (var sql = connection.createStatement()) {
          sql.executeUpdate("INSERT INTO receipt VALUES(1)");
        }
        return null;
      });
      try (var c = db.open(); var q = c.createStatement(); var r = q.executeQuery("SELECT count(*),sum(value) FROM receipt")) {
        if (!r.next() || r.getInt(1) != 1 || r.getInt(2) != 1) {
          throw new AssertionError("completed ledger includes a cancelled command");
        }
      }
      if (db.openLeaseCounts()[0] != 0) {
        throw new AssertionError("finished command retained its connection");
      }
    } finally {
      Files.deleteIfExists(file);
    }
  }

  private static void verifyCanceledWaiter(Database db) throws InterruptedException {
    var stopped = new AtomicReference<Exception>();
    Thread waiter = Thread.ofPlatform().start(() -> {
      try {
        TradeModels.runImmediate(db, c -> {
          try (var q = c.createStatement()) {
            q.executeUpdate("INSERT INTO receipt VALUES(99)");
          }
          return null;
        });
      } catch (Exception failure) {
        stopped.set(failure);
      }
    });
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
    while (db.openLeaseCounts()[0] < 2 && System.nanoTime() < deadline) {
      Thread.sleep(2);
    }
    if (db.openLeaseCounts()[0] != 2) {
      throw new AssertionError("waiter did not acquire its own connection");
    }
    waiter.interrupt();
    waiter.join(3000);
    if (waiter.isAlive() || !(stopped.get() instanceof InterruptedException) || db.openLeaseCounts()[0] != 1) {
      throw new AssertionError("cancelled queue entry retained a lease or ran its command");
    }
  }
}
