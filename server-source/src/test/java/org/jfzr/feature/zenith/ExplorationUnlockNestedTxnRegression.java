/* 【模块职责】验证 ExplorationEffectCatalogService.recordUnlockProgress 在嵌套 WriteTxn、外部 JDBC 事务保存点、独立调用与只读库下的事务契约。
 * 【上游入口与下游输出】独立 main() 入口，仅读写临时目录中的隔离 SQLite 库，退出码 0 代表全部断言通过。
 * 【线程模型与不变量】单进程隔离运行，绝不修改线上 jfzr.db 或原版 Resource 文件，测试结束自动清理临时目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 ExplorationEffectCatalogService 事务封装后运行本回归与 LoopG14ZenithPillarsRegression 验证。
 */

package org.jfzr.feature.zenith;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.jfzr.feature.WriteTxn;

public final class ExplorationUnlockNestedTxnRegression {
  private ExplorationUnlockNestedTxnRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("exp_nested_txn_reg_");
    try {
      ExplorationEffectCatalogService catalog =
          ExplorationEffectCatalogService.scan(Files.createDirectories(tempDir.resolve("empty_res")));
      verifyNestedWriteTxnCommitAndRollback(tempDir, catalog);
      verifyNestedWriteTxnInnerFailurePreservesOuter(tempDir, catalog);
      verifyAutoCommitFalseSavepointRollbackAndNoPriorStatement(tempDir, catalog);
      verifyStandalonePersistenceAndReadOnlyZeroDdl(tempDir, catalog);
      System.out.println("EXPLORATION_UNLOCK_NESTED_TXN_REGRESSION_PASSED");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyNestedWriteTxnCommitAndRollback(
      Path dir, ExplorationEffectCatalogService catalog) throws Exception {
    Path dbFile = dir.resolve("nested_write_txn.db");
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();

    // 1. Outer WriteTxn commits: nested recordUnlockProgress must succeed without SQLITE_ERROR and persist.
    try (Connection conn = DriverManager.getConnection(url)) {
      try (WriteTxn outer = WriteTxn.withFiveSecondWait(conn)) {
        var r1 = catalog.recordUnlockProgress(conn, 1001L, "zone:abyss:gate_01", 2, 5, 1000L);
        var r2 = catalog.recordUnlockProgress(conn, 1001L, "zone:abyss:gate_01", 3, 5, 2000L);
        check(r1.progress() == 2 && !r1.unlocked(), "First nested WriteTxn update should record 2/5");
        check(r2.progress() == 5 && r2.unlocked() && r2.unlockedAtMs() == 2000L,
            "Second nested WriteTxn update should reach 5/5 and unlock");
        outer.commit();
      }
    }
    try (Connection reopened = DriverManager.getConnection(url)) {
      var rows = catalog.loadUnlockProgress(reopened, 1001L);
      check(rows.size() == 1 && rows.get(0).unlocked() && rows.get(0).unlockedAtMs() == 2000L
          && catalog.countUnlocked(reopened, 1001L) == 1,
          "Committed outer WriteTxn must persist nested unlock progress across reconnect");
    }

    // 2. Outer WriteTxn explicit rollback: nested recordUnlockProgress must be rolled back with outer txn.
    try (Connection conn = DriverManager.getConnection(url)) {
      try (WriteTxn outer = WriteTxn.withFiveSecondWait(conn)) {
        var r = catalog.recordUnlockProgress(conn, 1001L, "zone:abyss:gate_rollback_explicit", 1, 1, 3000L);
        check(r.unlocked(), "Nested call inside outer WriteTxn should succeed prior to rollback");
        outer.rollback();
      }
    }

    // 3. Outer WriteTxn implicit rollback on close (no commit): nested recordUnlockProgress must be rolled back.
    try (Connection conn = DriverManager.getConnection(url)) {
      try (WriteTxn outer = WriteTxn.withFiveSecondWait(conn)) {
        var r = catalog.recordUnlockProgress(conn, 1001L, "zone:abyss:gate_rollback_implicit", 1, 1, 3500L);
        check(r.unlocked(), "Nested call inside outer WriteTxn should succeed prior to close rollback");
      }
    }

    try (Connection reopened = DriverManager.getConnection(url)) {
      var rows = catalog.loadUnlockProgress(reopened, 1001L);
      check(rows.size() == 1 && "zone:abyss:gate_01".equals(rows.get(0).entryKey())
          && catalog.countUnlocked(reopened, 1001L) == 1,
          "Rolled-back outer WriteTxn must not persist nested records; got " + rows);
    }
    System.out.println("[PASS] Nested WriteTxn commit and explicit/implicit rollback");
  }

  private static void verifyNestedWriteTxnInnerFailurePreservesOuter(
      Path dir, ExplorationEffectCatalogService catalog) throws Exception {
    Path dbFile = dir.resolve("nested_write_txn_inner_fail.db");
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();

    try (Connection conn = DriverManager.getConnection(url);
        var st = conn.createStatement()) {
      catalog.ensureUnlockSchema(conn);
      st.execute("CREATE TABLE outer_reward_log (id INTEGER PRIMARY KEY, label TEXT NOT NULL)");
      st.execute("CREATE TRIGGER trg_abort_poison BEFORE INSERT ON p14_exploration_unlock "
          + "WHEN NEW.entry_key = 'zone:poison:fail' "
          + "BEGIN SELECT RAISE(ABORT, 'simulated_unlock_failure'); END;");

      try (WriteTxn outer = WriteTxn.withFiveSecondWait(conn)) {
        st.execute("INSERT INTO outer_reward_log VALUES (1, 'stage_clear_reward')");
        catalog.recordUnlockProgress(conn, 1002L, "zone:abyss:ok_before", 1, 1, 4000L);
        checkThrows(SQLException.class,
            () -> catalog.recordUnlockProgress(conn, 1002L, "zone:poison:fail", 1, 1, 4100L),
            "Poisoned entry_key must throw SQLException from trigger");
        catalog.recordUnlockProgress(conn, 1002L, "zone:abyss:ok_after", 1, 1, 4200L);
        outer.commit();
      }
    }

    try (Connection reopened = DriverManager.getConnection(url)) {
      var rows = catalog.loadUnlockProgress(reopened, 1002L);
      check(rows.size() == 2 && catalog.countUnlocked(reopened, 1002L) == 2,
          "Outer WriteTxn should persist non-failing writes after savepoint rollback; got " + rows);
      try (var st = reopened.createStatement();
          var rs = st.executeQuery("SELECT COUNT(*) FROM outer_reward_log")) {
        check(rs.next() && rs.getInt(1) == 1, "Outer reward log row must survive inner savepoint rollback");
      }
    }
    System.out.println("[PASS] Nested WriteTxn inner failure rolls back savepoint without polluting outer txn");
  }

  private static void verifyAutoCommitFalseSavepointRollbackAndNoPriorStatement(
      Path dir, ExplorationEffectCatalogService catalog) throws Exception {
    Path dbFile = dir.resolve("autocommit_false_sp.db");
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();

    // 1. autoCommit=false with NO prior SQL statement: direct call followed by outer conn.rollback().
    try (Connection conn = DriverManager.getConnection(url)) {
      conn.setAutoCommit(false);
      var transientRow = catalog.recordUnlockProgress(conn, 2001L, "zone:direct:rollback", 1, 1, 5000L);
      check(transientRow.unlocked(), "Direct call under autoCommit=false should succeed before rollback");
      conn.rollback();
      conn.setAutoCommit(true);
    }
    try (Connection reopened = DriverManager.getConnection(url)) {
      check(catalog.loadUnlockProgress(reopened, 2001L).isEmpty()
          && catalog.countUnlocked(reopened, 2001L) == 0,
          "Outer conn.rollback() after no-prior-statement call must revert unlock record");
    }

    // 2. autoCommit=false local failure: savepoint rollback must not pollute outer transaction.
    try (Connection conn = DriverManager.getConnection(url);
        var st = conn.createStatement()) {
      catalog.ensureUnlockSchema(conn);
      st.execute("CREATE TABLE outer_batch_log (id INTEGER PRIMARY KEY, note TEXT NOT NULL)");
      st.execute("CREATE TRIGGER trg_abort_ext BEFORE INSERT ON p14_exploration_unlock "
          + "WHEN NEW.entry_key = 'zone:ext:fail' "
          + "BEGIN SELECT RAISE(ABORT, 'simulated_ext_failure'); END;");

      conn.setAutoCommit(false);
      st.execute("INSERT INTO outer_batch_log VALUES (10, 'before_fail')");
      catalog.recordUnlockProgress(conn, 2002L, "zone:ext:good_1", 1, 2, 6000L);
      checkThrows(SQLException.class,
          () -> catalog.recordUnlockProgress(conn, 2002L, "zone:ext:fail", 1, 1, 6100L),
          "Triggered failure under autoCommit=false must propagate SQLException");
      st.execute("INSERT INTO outer_batch_log VALUES (20, 'after_fail')");
      conn.commit();
      conn.setAutoCommit(true);
    }

    try (Connection reopened = DriverManager.getConnection(url)) {
      var rows = catalog.loadUnlockProgress(reopened, 2002L);
      check(rows.size() == 1 && "zone:ext:good_1".equals(rows.get(0).entryKey())
          && rows.get(0).progress() == 1 && !rows.get(0).unlocked(),
          "Good entry must persist while failed entry is absent; got " + rows);
      try (var st = reopened.createStatement();
          var rs = st.executeQuery("SELECT COUNT(*) FROM outer_batch_log")) {
        check(rs.next() && rs.getInt(1) == 2,
            "Outer batch rows must commit cleanly after local savepoint rollback");
      }
    }
    System.out.println("[PASS] autoCommit=false local savepoint rollback and no-prior-statement outer rollback");
  }

  private static void verifyStandalonePersistenceAndReadOnlyZeroDdl(
      Path dir, ExplorationEffectCatalogService catalog) throws Exception {
    // 1. Standalone autoCommit=true persistence + saturating addition + monotonic unlock timestamp.
    Path dbFile = dir.resolve("standalone.db");
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url)) {
      check(conn.getAutoCommit(), "Fresh connection should default to autoCommit=true");
      var u1 = catalog.recordUnlockProgress(conn, 3001L, " zone:solo:relic ", 2, 5, 7000L);
      check("zone:solo:relic".equals(u1.entryKey()) && u1.progress() == 2 && !u1.unlocked(),
          "Standalone partial progress persisted with stripped key");
      var u2 = catalog.recordUnlockProgress(conn, 3001L, "zone:solo:relic", Integer.MAX_VALUE, 5, 8000L);
      check(u2.progress() == 5 && u2.unlocked() && u2.unlockedAtMs() == 8000L,
          "Saturating addition must clamp to target and unlock");
      var u3 = catalog.recordUnlockProgress(conn, 3001L, "zone:solo:relic", 1, 10, 9000L);
      check(u3.progress() == 5 && u3.target() == 5 && u3.unlocked()
          && u3.unlockedAtMs() == 8000L && u3.updatedAtMs() == 8000L,
          "Unlocked entry must remain monotonic and immutable");
    }
    try (Connection reopened = DriverManager.getConnection(url)) {
      var rows = catalog.loadUnlockProgress(reopened, 3001L);
      check(rows.size() == 1 && rows.get(0).unlocked() && catalog.countUnlocked(reopened, 3001L) == 1,
          "Standalone record must persist across reconnect");
    }

    // 2. Read-only empty DB must not create table or execute any non-SELECT SQL.
    Path roDb = dir.resolve("empty_ro.db");
    Files.createFile(roDb);
    String roUri = "jdbc:sqlite:file:" + roDb.toAbsolutePath().toString().replace('\\', '/') + "?mode=ro";
    List<String> sqlLog = new ArrayList<>();
    try (Connection raw = DriverManager.getConnection(roUri)) {
      Connection roSpy = spyReadOnlyConnection(raw, sqlLog);
      check(catalog.loadUnlockProgress(roSpy, 3001L).isEmpty(),
          "Read-only empty DB loadUnlockProgress must return empty list");
      check(catalog.countUnlocked(roSpy, 3001L) == 0,
          "Read-only empty DB countUnlocked must return 0");
    }
    check(!sqlLog.isEmpty(), "Expected read-only queries to be recorded");
    for (String sql : sqlLog) {
      String upper = sql.stripLeading().toUpperCase(Locale.ROOT);
      check(upper.startsWith("SELECT "), "Read-only path executed non-SELECT SQL: " + sql);
    }
    System.out.println("[PASS] Standalone persistence and read-only zero-DDL checks");
  }

  private static Connection spyReadOnlyConnection(Connection delegate, List<String> sqlLog) {
    return (Connection) Proxy.newProxyInstance(
        Connection.class.getClassLoader(),
        new Class<?>[] {Connection.class},
        (proxy, method, args) -> {
          if ("prepareStatement".equals(method.getName())
              && args != null && args.length > 0 && args[0] instanceof String s) {
            sqlLog.add(s);
          } else if ("createStatement".equals(method.getName())) {
            throw new AssertionError("Read-only path must not call createStatement()");
          }
          return method.invoke(delegate, args);
        });
  }

  private static void deleteTree(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      List<Path> paths = walk.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void checkThrows(
      Class<? extends Throwable> expected, ThrowingRunnable action, String message) {
    try {
      action.run();
    } catch (Throwable t) {
      if (expected.isInstance(t)) {
        return;
      }
      throw new AssertionError(
          "FAIL (" + message + "): expected " + expected.getSimpleName() + ", got " + t, t);
    }
    throw new AssertionError("FAIL (" + message + "): expected " + expected.getSimpleName() + " but succeeded");
  }
}
