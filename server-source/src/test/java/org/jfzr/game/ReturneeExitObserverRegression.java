// 【模块职责】在全新 SQLite 夹具验证回归退出观察的边界，不发放任何奖励。
// 【上游入口与下游输出】测试入口提供私有空目录；输出断言及只读统计。
// 【线程模型与不变量】测试数据库和观察线程独立，禁止使用实际玩家库。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留双连接、时序与持久化断言。
package org.jfzr.game;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.function.Predicate;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;

public final class ReturneeExitObserverRegression {
  private static final long T0 = 1700000000000L;
  private static final long DAY = 86400000L;

  private record Observation(String epoch, Long exitAt) {}

  private static final class MutableClock extends Clock {
    private volatile long now = T0;

    @Override
    public Instant instant() {
      return Instant.ofEpochMilli(now);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return Clock.fixed(instant(), zone);
    }
  }

  public static void main(String[] args) throws Exception {
    Path path = Path.of(args[0]);
    boolean readAfterCrash = args.length == 2 && "read-after-crash".equals(args[1]);
    if (Files.exists(path) && !readAfterCrash) {
      throw new IllegalStateException("Regression requires a fresh database");
    }
    if (args.length == 2) {
      crashWitness(path, args[1]);
      return;
    }
    MutableClock clock = new MutableClock();
    long alpha;
    Observation old;
    try (var db = new Database(path.toString())) {
      db.applySchema();
      checkZeroAccounts(db);
      var accounts = new AccountDao(db);
      alpha = accounts.findOrCreate("hot54_fixture_alpha", "").id();
      long beta = accounts.findOrCreate("hot54_fixture_beta", "").id();
      try (var observer = new ReturneeExitObserver(db, clock)) {
        observer.accepted("before-game", "hot54_fixture_alpha");
        await(db, alpha, row -> row != null && row.exitAt() == null);
        observer.disconnected("before-game");
        observer.accepted("failed-game-selection", "hot54_fixture_alpha");
        observer.disconnected("failed-game-selection");
        observer.accepted("barrier-1", "hot54_fixture_beta");
        await(db, beta, row -> row != null);
        assertState(read(db, alpha).exitAt() == null,
            "gateway or game with no owned selection must not mark exit");
        observer.accepted("a", "hot54_fixture_alpha");
        observer.selected("a", alpha);
        observer.accepted("b", "hot54_fixture_alpha");
        observer.selected("b", alpha);
        observer.disconnected("a");
        observer.disconnected("a");
        observer.accepted("barrier-2", "hot54_fixture_beta");
        observer.selected("barrier-2", beta);
        observer.disconnected("barrier-1");
        observer.disconnected("barrier-2");
        await(db, beta, row -> row != null && row.exitAt() != null);
        assertState(read(db, alpha).exitAt() == null, "same account has live socket");
        clock.now += DAY;
        observer.disconnected("b");
        old = await(db, alpha, row -> row != null && Long.valueOf(clock.now).equals(row.exitAt()));
        clock.now += 7 * DAY;
        observer.disconnected("b");
        observer.accepted("new", "hot54_fixture_beta");
        await(db, beta, row -> row != null && row.exitAt() == null);
        assertState(old.equals(read(db, alpha)), "duplicate exit changed timestamp");
      }
    }
    try (var reopened = new Database(path.toString()); var observer = new ReturneeExitObserver(reopened, clock)) {
      assertState(old.equals(read(reopened, alpha)), "old exit is only an audit receipt");
      observer.accepted("returned", "hot54_fixture_alpha");
      observer.selected("returned", alpha);
      await(reopened, alpha, row -> row != null && !old.epoch().equals(row.epoch()) && row.exitAt() == null);
      observer.stopAccepting();
      observer.disconnected("returned");
    }
    try (var reopened = new Database(path.toString())) {
      assertState(read(reopened, alpha).exitAt() == null, "server shutdown forged an exit timestamp");
    }
    System.out.println("returnee observed exit isolation PASS");
  }

  private static void crashWitness(Path path, String option) throws Exception {
    if ("read-after-crash".equals(option)) {
      try (var db = new Database(path.toString())) {
        long owner = new AccountDao(db).findOrCreate("hot54_crash_fixture", "").id();
        assertState(read(db, owner).exitAt() == null, "process kill forged exit time");
      }
      System.out.println("Unclean stop left no observed exit PASS");
      return;
    }
    try (var db = new Database(path.toString())) {
      db.applySchema();
      checkZeroAccounts(db);
      if ("vanilla".equals(option)) {
        assertState(ReturneeExitObserver.create(ServerConfig.load(), db) == null, "vanilla enabled observation");
        System.out.println("Vanilla with explicit flag remains inactive PASS");
        return;
      }
      try (var observer = new ReturneeExitObserver(db, new MutableClock())) {
        long owner = new AccountDao(db).findOrCreate("hot54_crash_fixture", "").id();
        observer.accepted("active", "hot54_crash_fixture");
        observer.selected("active", owner);
        await(db, owner, row -> row != null && row.exitAt() == null);
        System.out.println("ACTIVE DURABLE");
        System.out.flush();
        Thread.sleep(20000);
        throw new AssertionError("parent failed to kill process");
      }
    }
  }

  private static Observation read(Database db, long owner) throws Exception {
    try (var con = db.open();
         var q = con.prepareStatement(
             "SELECT run_id,disconnected_at_ms FROM p14_returnee_exit_observation WHERE account_id=?")) {
      q.setLong(1, owner);
      try (var rows = q.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        long time = rows.getLong(2);
        Long exit = null;
        if (!rows.wasNull()) {
          exit = time;
        }
        return new Observation(rows.getString(1), exit);
      }
    }
  }

  private static void checkZeroAccounts(Database db) throws Exception {
    try (var con = db.open();
        var s = con.createStatement();
        var rows = s.executeQuery("SELECT count(*) FROM account")) {
      assertState(rows.next() && rows.getInt(1) == 0, "nonempty initial account table");
    }
  }

  private static Observation await(Database db, long owner, Predicate<Observation> ok) throws Exception {
    long deadline = System.nanoTime() + 3_000_000_000L;
    do {
      Observation row = read(db, owner);
      if (ok.test(row)) {
        return row;
      }
      Thread.sleep(10);
    } while (System.nanoTime() < deadline);
    throw new AssertionError("observation not delivered");
  }

  private static void assertState(boolean value, String message) {
    if (!value) {
      throw new AssertionError(message);
    }
  }
}
