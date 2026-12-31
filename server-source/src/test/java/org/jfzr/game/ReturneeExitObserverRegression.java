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
        observer.disconnected("before-game");
        observer.accepted("failed-game-selection", "hot54_fixture_alpha");
        observer.disconnected("failed-game-selection");
        observer.accepted("barrier-1", "hot54_fixture_beta");
        observer.selected("barrier-1", beta);
        await(db, beta, row -> row != null && row.exitAt() == null);
        Observation alphaBeforeSelect = read(db, alpha);
        assertState(alphaBeforeSelect == null || alphaBeforeSelect.exitAt() == null,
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
        observer.selected("new", beta);
        await(db, beta, row -> row != null && row.exitAt() == null);
        assertState(old.equals(read(db, alpha)), "duplicate exit changed timestamp");
      }
      verifyFaultIsolation(db, accounts, clock);
      verifyBackpressureIsolation(db, accounts, clock);
      verifySelectedDisconnectBeforeUnselected(db, accounts, clock);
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

  private static void verifyFaultIsolation(Database db, AccountDao accounts, MutableClock clock)
      throws Exception {
    long bad = accounts.findOrCreate("hot54_fault_bad", "").id();
    long good = accounts.findOrCreate("hot54_fault_good", "").id();
    try (var observer = new ReturneeExitObserver(db, clock)) {
      try (var con = db.open(); var stmt = con.createStatement()) {
        stmt.execute("CREATE TRIGGER fail_returnee_bad_insert BEFORE INSERT ON "
            + "p14_returnee_exit_observation WHEN NEW.account_id = " + bad
            + " BEGIN SELECT RAISE(ABORT, 'injected_sql_failure'); END");
      }
      try {
        observer.accepted("unknown-session", "hot54_no_such_login");
        observer.accepted("bad-session", "hot54_fault_bad");
        observer.selected("bad-session", bad);
        observer.accepted("good-session", "hot54_fault_good");
        observer.selected("good-session", good);
        await(db, good, row -> row != null && row.exitAt() == null);
        clock.now += DAY;
        observer.disconnected("good-session");
        await(db, good, row -> row != null && Long.valueOf(clock.now).equals(row.exitAt()));
        assertState(read(db, bad) == null, "sql-failing account unexpectedly persisted");
      } finally {
        try (var con = db.open(); var stmt = con.createStatement()) {
          stmt.execute("DROP TRIGGER IF EXISTS fail_returnee_bad_insert");
        }
      }
    }
  }

  private static void verifyBackpressureIsolation(
      Database db, AccountDao accounts, MutableClock clock) throws Exception {
    long holder = accounts.findOrCreate("hot54_bp_holder", "").id();
    long healthy = accounts.findOrCreate("hot54_bp_healthy", "").id();
    try (var observer = new ReturneeExitObserver(db, clock, 4)) {
      try (var writer = db.open(); var lock = writer.createStatement()) {
        lock.execute("BEGIN IMMEDIATE");
        observer.accepted("bp-hold", "hot54_bp_holder");
        observer.selected("bp-hold", holder);
        awaitWorkerInStore();
        for (int i = 0; i < 24; i++) {
          observer.accepted("bp-flood-" + i, "hot54_bp_holder");
        }
        assertState(observer.queuedCount() == 4, "backpressure test did not saturate queue");
        lock.execute("ROLLBACK");
      }
      await(db, holder, row -> row != null && row.exitAt() == null);
      awaitQueueDrained(observer);
      observer.accepted("bp-good", "hot54_bp_healthy");
      observer.selected("bp-good", healthy);
      await(db, healthy, row -> row != null && row.exitAt() == null);
      clock.now += DAY;
      observer.disconnected("bp-good");
      await(db, healthy, row -> row != null && Long.valueOf(clock.now).equals(row.exitAt()));
    }
  }

  private static void verifySelectedDisconnectBeforeUnselected(
      Database db, AccountDao accounts, MutableClock clock) throws Exception {
    long target = accounts.findOrCreate("hot54_split_target", "").id();
    long barrier = accounts.findOrCreate("hot54_split_barrier", "").id();
    try (var observer = new ReturneeExitObserver(db, clock)) {
      observer.accepted("split-sel", "hot54_split_target");
      observer.selected("split-sel", target);
      await(db, target, row -> row != null && row.exitAt() == null);
      observer.accepted("split-unsel", "hot54_split_target");
      clock.now += DAY;
      long selectedClosedAt = clock.now;
      observer.disconnected("split-sel");
      await(db, target, row -> row != null && Long.valueOf(selectedClosedAt).equals(row.exitAt()));
      clock.now += 2 * DAY;
      observer.disconnected("split-unsel");
      observer.accepted("split-login-only", "hot54_split_target");
      observer.disconnected("split-login-only");
      observer.accepted("split-b1", "hot54_split_barrier");
      observer.selected("split-b1", barrier);
      await(db, barrier, row -> row != null && row.exitAt() == null);
      Observation persisted = read(db, target);
      assertState(persisted != null && Long.valueOf(selectedClosedAt).equals(persisted.exitAt()),
          "unselected connection delayed or overwrote selected session exit timestamp");
    }
  }

  private static void awaitQueueDrained(ReturneeExitObserver observer) throws Exception {
    long deadline = System.nanoTime() + 2_000_000_000L;
    while (System.nanoTime() < deadline) {
      if (observer.queuedCount() == 0) {
        return;
      }
      Thread.sleep(2);
    }
    throw new AssertionError("observer queue did not drain");
  }

  private static void awaitWorkerInStore() throws Exception {
    long deadline = System.nanoTime() + 2_000_000_000L;
    while (System.nanoTime() < deadline) {
      if (isWorkerInStore()) {
        return;
      }
      Thread.sleep(2);
    }
    throw new AssertionError("observer worker did not block in store");
  }

  private static boolean isWorkerInStore() {
    for (var entry : Thread.getAllStackTraces().entrySet()) {
      if (!"returnee-exit-observer".equals(entry.getKey().getName())) {
        continue;
      }
      for (var frame : entry.getValue()) {
        if ("store".equals(frame.getMethodName())
            && frame.getClassName().endsWith(".ReturneeExitObserver")) {
          return true;
        }
      }
    }
    return false;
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
