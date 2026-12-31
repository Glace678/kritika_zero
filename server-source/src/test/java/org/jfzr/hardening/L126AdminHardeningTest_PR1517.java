// 【模块职责】验证批写事务内 ServerTuning 实时快照读取、阈值序校验与多键并发不丢写。
// 【上游入口与下游输出】独立在临时 SQLite 库运行，覆盖 updateRate 与 applyRateRollback 同批提交路径。
// 【线程模型与不变量】通过占位写入与停机排空确定性构造同批事务；断言库内与内存快照始终一致且 observe < correct。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增用例沿用临时库并及时关闭 LiveGmOperator 与 SqliteWriteBatchEngine。
package org.jfzr.hardening;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.jfzr.admin.AdminSupport;
import org.jfzr.admin.LiveGmOperator;
import org.jfzr.admin.ServerTuning;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.session.SessionManager;

public final class L126AdminHardeningTest_PR1517 {
  private static int assertions;

  private record Outcome(Map<String, Object> result, Throwable error) {
    boolean ok() {
      return error == null;
    }
  }

  private record BatchRun(Outcome first, Outcome second, long commitsDelta) {}

  private L126AdminHardeningTest_PR1517() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l126-admin-hardening-");
    try {
      testInvertedThresholdsRejectedInSameBatch(dir);
      testIndependentRatesPreservedInSameBatch(dir);
      testRollbackThresholdConflictRejectedInSameBatch(dir);
      testRollbackAndIndependentRatePreservedInSameBatch(dir);
    } finally {
      deleteTree(dir);
    }
    System.out.println("L126AdminHardeningTest PASS assertions=" + assertions);
  }

  private static void testInvertedThresholdsRejectedInSameBatch(Path dir) throws Exception {
    Path dbFile = dir.resolve("inverted-thresholds.db");
    try (Database db = new Database(dbFile.toString())) {
      var engine = new SqliteWriteBatchEngine(db, 15, 1);
      var gm = new LiveGmOperator(db, new SessionManager(), engine);
      try {
        BatchRun run =
            runTwoInSameBatch(
                engine,
                gm,
                Map.of("action", "rates", "key", "observe", "value", "55"),
                Map.of("action", "rates", "key", "correct", "value", "50"));
        check(run.commitsDelta() == 2, "expected single drained batch commit, delta=" + run.commitsDelta());
        check(run.first().ok() != run.second().ok(), "exactly one inverted threshold write must succeed");
        Throwable rejected = run.first().ok() ? run.second().error() : run.first().error();
        check(
            rejected instanceof IllegalArgumentException
                && "threshold_order".equals(rejected.getMessage()),
            "expected IllegalArgumentException(threshold_order), got " + rejected);

        Map<String, Double> dbConfig = readConfigFromDb(db);
        double dbObserve = dbConfig.getOrDefault("observe", 30.0);
        double dbCorrect = dbConfig.getOrDefault("correct", 60.0);
        check(dbObserve < dbCorrect, "DB must preserve observe < correct: " + dbObserve + " vs " + dbCorrect);
        checkClose(ServerTuning.factor(db, "observe"), dbObserve, "memory observe matches DB");
        checkClose(ServerTuning.factor(db, "correct"), dbCorrect, "memory correct matches DB");
      } finally {
        gm.close();
        engine.close();
      }
    }
  }

  private static void testIndependentRatesPreservedInSameBatch(Path dir) throws Exception {
    Path dbFile = dir.resolve("independent-rates.db");
    try (Database db = new Database(dbFile.toString())) {
      var engine = new SqliteWriteBatchEngine(db, 15, 1);
      var gm = new LiveGmOperator(db, new SessionManager(), engine);
      try {
        BatchRun run =
            runTwoInSameBatch(
                engine,
                gm,
                Map.of("action", "rates", "key", "experience", "value", "2.0"),
                Map.of("action", "rates", "key", "gold", "value", "2.0"));
        check(run.commitsDelta() == 2, "expected single drained batch commit, delta=" + run.commitsDelta());
        check(run.first().ok(), "experience update succeeded: " + run.first().error());
        check(run.second().ok(), "gold update succeeded: " + run.second().error());

        Map<String, Double> dbConfig = readConfigFromDb(db);
        checkClose(dbConfig.getOrDefault("experience", 1.0), 2.0, "DB experience=2.0");
        checkClose(dbConfig.getOrDefault("gold", 1.0), 2.0, "DB gold=2.0");
        checkClose(ServerTuning.factor(db, "experience"), 2.0, "memory experience=2.0");
        checkClose(ServerTuning.factor(db, "gold"), 2.0, "memory gold=2.0");
      } finally {
        gm.close();
        engine.close();
      }
    }
  }

  private static void testRollbackThresholdConflictRejectedInSameBatch(Path dir) throws Exception {
    Path dbFile = dir.resolve("rollback-threshold-conflict.db");
    try (Database db = new Database(dbFile.toString())) {
      var engine = new SqliteWriteBatchEngine(db, 15, 1);
      var gm = new LiveGmOperator(db, new SessionManager(), engine);
      try {
        Map<String, Object> raiseCorrect =
            executeGm(gm, Map.of("action", "rates", "key", "correct", "value", "80"));
        String rbCorrect = String.valueOf(raiseCorrect.get("rollbackToken"));
        executeGm(gm, Map.of("action", "rates", "key", "observe", "value", "50"));

        BatchRun run =
            runTwoInSameBatch(
                engine,
                gm,
                Map.of("action", "rates", "key", "observe", "value", "70"),
                Map.of("action", "rollback", "token", rbCorrect));
        check(run.commitsDelta() == 2, "expected single drained batch commit, delta=" + run.commitsDelta());
        check(run.first().ok() != run.second().ok(), "exactly one conflicting rate/rollback must succeed");
        Throwable rejected = run.first().ok() ? run.second().error() : run.first().error();
        check(
            rejected instanceof IllegalArgumentException
                && "threshold_order".equals(rejected.getMessage()),
            "expected IllegalArgumentException(threshold_order), got " + rejected);

        Map<String, Double> dbConfig = readConfigFromDb(db);
        double dbObserve = dbConfig.getOrDefault("observe", 30.0);
        double dbCorrect = dbConfig.getOrDefault("correct", 60.0);
        check(dbObserve < dbCorrect, "DB must preserve observe < correct after rollback conflict");
        checkClose(ServerTuning.factor(db, "observe"), dbObserve, "memory observe matches DB");
        checkClose(ServerTuning.factor(db, "correct"), dbCorrect, "memory correct matches DB");
      } finally {
        gm.close();
        engine.close();
      }
    }
  }

  private static void testRollbackAndIndependentRatePreservedInSameBatch(Path dir)
      throws Exception {
    Path dbFile = dir.resolve("rollback-independent.db");
    try (Database db = new Database(dbFile.toString())) {
      var engine = new SqliteWriteBatchEngine(db, 15, 1);
      var gm = new LiveGmOperator(db, new SessionManager(), engine);
      try {
        Map<String, Object> raiseExp =
            executeGm(gm, Map.of("action", "rates", "key", "experience", "value", "3.0"));
        String rbExp = String.valueOf(raiseExp.get("rollbackToken"));

        BatchRun run =
            runTwoInSameBatch(
                engine,
                gm,
                Map.of("action", "rollback", "token", rbExp),
                Map.of("action", "rates", "key", "gold", "value", "2.5"));
        check(run.commitsDelta() == 2, "expected single drained batch commit, delta=" + run.commitsDelta());
        check(run.first().ok(), "experience rollback succeeded: " + run.first().error());
        check(run.second().ok(), "gold update succeeded: " + run.second().error());

        Map<String, Double> dbConfig = readConfigFromDb(db);
        checkClose(dbConfig.getOrDefault("experience", 0.0), 1.0, "DB experience rolled back to 1.0");
        checkClose(dbConfig.getOrDefault("gold", 0.0), 2.5, "DB gold updated to 2.5");
        checkClose(ServerTuning.factor(db, "experience"), 1.0, "memory experience=1.0");
        checkClose(ServerTuning.factor(db, "gold"), 2.5, "memory gold=2.5");
      } finally {
        gm.close();
        engine.close();
      }
    }
  }

  private static BatchRun runTwoInSameBatch(
      SqliteWriteBatchEngine engine,
      LiveGmOperator gm,
      Map<String, String> firstArgs,
      Map<String, String> secondArgs)
      throws Exception {
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    long commitsBefore = engine.commits();
    var holding =
        engine.submit(
            true,
            conn -> {
              started.countDown();
              if (!release.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("holding timeout");
              }
              return 0;
            });
    check(started.await(5, TimeUnit.SECONDS), "holding write started");

    CompletableFuture<Outcome> firstFuture = CompletableFuture.supplyAsync(() -> tryExecuteGm(gm, firstArgs));
    CompletableFuture<Outcome> secondFuture = CompletableFuture.supplyAsync(() -> tryExecuteGm(gm, secondArgs));
    waitForQueued(engine, 2);

    CompletableFuture<Void> closeFuture =
        CompletableFuture.runAsync(
            () -> {
              try {
                engine.close();
              } catch (Exception ex) {
                throw new RuntimeException(ex);
              }
            });
    waitForQueued(engine, 3);

    release.countDown();
    holding.get(5, TimeUnit.SECONDS);
    Outcome first = firstFuture.get(5, TimeUnit.SECONDS);
    Outcome second = secondFuture.get(5, TimeUnit.SECONDS);
    closeFuture.get(5, TimeUnit.SECONDS);
    return new BatchRun(first, second, engine.commits() - commitsBefore);
  }

  private static void waitForQueued(SqliteWriteBatchEngine engine, int expected) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (engine.queued() < expected) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timed out waiting for queued=" + expected + ", actual=" + engine.queued());
      }
      Thread.sleep(2);
    }
  }

  private static Outcome tryExecuteGm(LiveGmOperator gm, Map<String, String> args) {
    try {
      return new Outcome(executeGm(gm, args), null);
    } catch (Throwable error) {
      return new Outcome(null, error);
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> executeGm(LiveGmOperator gm, Map<String, String> args)
      throws Exception {
    Class<?> authClass = Class.forName("org.jfzr.admin.AdminAuth");
    Class<?> roleClass = Class.forName("org.jfzr.admin.AdminAuth$Role");
    Class<?> loginClass = Class.forName("org.jfzr.admin.AdminAuth$Login");
    Object superAdmin = Enum.valueOf((Class<? extends Enum>) roleClass, "SUPER_ADMIN");
    Constructor<?> loginCtor =
        loginClass.getDeclaredConstructor(String.class, roleClass, String.class, long.class, String.class);
    loginCtor.setAccessible(true);
    Object login =
        loginCtor.newInstance("admin", superAdmin, "csrf-token", System.currentTimeMillis() + 60_000L, "127.0.0.1");
    Method execute = LiveGmOperator.class.getDeclaredMethod("execute", loginClass, Map.class);
    execute.setAccessible(true);
    try {
      return (Map<String, Object>) execute.invoke(gm, login, args);
    } catch (InvocationTargetException wrapped) {
      Throwable cause = wrapped.getCause();
      if (cause instanceof Exception ex) {
        throw ex;
      }
      if (cause instanceof Error err) {
        throw err;
      }
      throw new RuntimeException(cause);
    }
  }

  private static Map<String, Double> readConfigFromDb(Database db) throws Exception {
    Map<String, Double> out = new LinkedHashMap<>();
    try (Connection conn = db.open()) {
      for (var row : AdminSupport.rows(conn, "SELECT key,value FROM p9_server_live_config")) {
        out.put(String.valueOf(row.get("key")), ((Number) row.get("value")).doubleValue());
      }
    }
    return out;
  }

  private static void check(boolean cond, String message) {
    if (!cond) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  private static void checkClose(double actual, double expected, String message) {
    check(Math.abs(actual - expected) < 1e-6, message + " expected=" + expected + " actual=" + actual);
  }

  private static void deleteTree(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      for (Path path : stream.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
