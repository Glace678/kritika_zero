// 【模块职责】用真实 SQLite 写锁测量回归观察的入队和落库，区分网络线程与专属工作线程。
// 【上游入口与下游输出】只接收全新临时库路径；输出调用入队与解锁后读见的实测耗时。
// 【线程模型与不变量】测试线程持有写锁，观察线程独立执行 SQL；等待可见结果设有上限。
// 【安全修改指南（供人类与轻量 AI 阅读）】不使用玩家库，不把该时延当作完整网络往返或回归奖励证明。
package org.jfzr.game;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;

public final class ReturneeSqlThreadWitness {
  public static void main(String[] args) throws Exception {
    Path file = Path.of(args[0]);
    if (Files.exists(file)) {
      throw new IllegalStateException("Use only a new test fixture");
    }
    try (var db = new Database(file.toString())) {
      db.applySchema();
      long owner = new AccountDao(db).findOrCreate("fixture_threadcheck", "").id();
      try (var observer = new ReturneeExitObserver(db, Clock.systemUTC())) {
        verify(db, observer, owner);
      }
    }
  }

  private static void verify(Database db, ReturneeExitObserver observer, long owner) throws Exception {
    try (var writer = db.open(); var lock = writer.createStatement()) {
      lock.execute("BEGIN IMMEDIATE");
      var callback = new AtomicLong(-1);
      Thread ingress = new Thread(() -> {
        long begin = System.nanoTime();
        observer.accepted("fixture", "fixture_threadcheck");
        observer.selected("fixture", owner);
        callback.set(System.nanoTime() - begin);
      }, "fixture-network-caller");
      ingress.start();
      ingress.join(200);
      require(!ingress.isAlive() && callback.get() >= 0, "caller blocked by SQLite writer");
      long until = System.nanoTime() + 1_000_000_000L;
      while (!witnessWorkerInSql()) {
        require(System.nanoTime() < until, "missing observer SQL on worker");
        Thread.sleep(2);
      }
      long unlockAt = System.nanoTime();
      lock.execute("ROLLBACK");
      require(awaitRow(db), "observer did not persist after writer release");
      System.out.printf("worker=returnee-exit-observer callback_ms=%.3f sql_visible_after_unlock_ms=%.3f%n",
          callback.get() / 1e6, (System.nanoTime() - unlockAt) / 1e6);
    }
  }

  private static boolean witnessWorkerInSql() {
    for (var stack : Thread.getAllStackTraces().entrySet()) {
      if (!"returnee-exit-observer".equals(stack.getKey().getName())) {
        continue;
      }
      for (var frame : stack.getValue()) {
        if ("store".equals(frame.getMethodName()) && frame.getClassName().endsWith(".ReturneeExitObserver")) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean awaitRow(Database db) throws Exception {
    long until = System.nanoTime() + 2_000_000_000L;
    do {
      try (var connection = db.open();
           var query = connection.createStatement();
           var row = query.executeQuery("SELECT count(*) FROM p14_returnee_exit_observation")) {
        if (row.next() && row.getInt(1) == 1) {
          return true;
        }
      }
      Thread.sleep(2);
    } while (System.nanoTime() < until);
    return false;
  }

  private static void require(boolean value, String message) {
    if (!value) {
      throw new AssertionError(message);
    }
  }
}
