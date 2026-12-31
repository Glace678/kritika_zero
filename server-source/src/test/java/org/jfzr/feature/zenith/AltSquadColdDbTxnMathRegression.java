/* 【模块职责】AltSquadCompanionService 冷库归属前置校验、写事务内统一建表忙等与溢出饱和/有限数防护专项回归测试。
 * 【上游入口与下游输出】独立 main() 入口，仅操作临时 SQLite 文件，退出码 0 代表全部断言通过。
 * 【线程模型与不变量】并发写锁测试使用双独立 SQLite 连接与门闩同步，绝不修改线上 jfzr.db。
 * 【安全修改指南（供人类与轻量 AI 阅读）】先运行 python3 server-source/build.py，再编译执行本类与 LoopG14ZenithPillarsRegression。
 */

package org.jfzr.feature.zenith;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.feature.zenith.AltSquadCompanionService.ActionDecision;
import org.jfzr.feature.zenith.AltSquadCompanionService.AssistTriggerResult;
import org.jfzr.feature.zenith.AltSquadCompanionService.LootDrop;
import org.jfzr.feature.zenith.AltSquadCompanionService.MagnetResult;
import org.jfzr.feature.zenith.AltSquadCompanionService.TacticalRole;

public final class AltSquadColdDbTxnMathRegression {
  private AltSquadColdDbTxnMathRegression() {}

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void checkThrows(
      Class<? extends Throwable> expected, ThrowingRunnable action, String msg) {
    try {
      action.run();
    } catch (Throwable t) {
      if (expected.isInstance(t)) {
        return;
      }
      throw new AssertionError(
          "FAIL (" + msg + "): expected " + expected.getSimpleName() + ", got " + t, t);
    }
    throw new AssertionError(
        "FAIL (" + msg + "): expected " + expected.getSimpleName() + " but succeeded");
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("alt_squad_cold_txn_math_");
    try {
      var svc = new AltSquadCompanionService();
      verifyColdDbLoadSquadOwnershipAndReadOnly(tempDir, svc);
      verifyColdDbLockedSaveClearAndTriggerWait(tempDir, svc);
      verifySaveSquadConcurrentSoftDeleteAtomicity(tempDir, svc);
      verifyMagnetLootOverflowSaturation(svc);
      verifyMountLeanFiniteValidation(svc);
      System.out.println("ALT_SQUAD_COLD_DB_TXN_MATH_REGRESSION_PASSED");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void seedColdCharacterTable(Connection conn) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute("PRAGMA journal_mode=WAL");
      st.execute(
          "CREATE TABLE game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, "
              + "level INTEGER NOT NULL, class_id INTEGER NOT NULL, delete_at TEXT)");
      st.execute(
          "INSERT INTO game_character VALUES "
              + "(101, 10, 'MainHero', 70, 1, NULL),"
              + "(102, 10, 'AltBlade', 70, 2, NULL),"
              + "(103, 10, 'DeletedMain', 70, 3, '2026-12-30T00:00:00Z'),"
              + "(201, 20, 'ForeignHero', 70, 1, NULL)");
    }
  }

  private static void verifyColdDbLoadSquadOwnershipAndReadOnly(
      Path dir, AltSquadCompanionService svc) throws Exception {
    Path db = dir.resolve("cold_load_ro.db");
    try (Connection init = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath())) {
      seedColdCharacterTable(init);
    }

    List<String> executedSql = new ArrayList<>();
    try (Connection raw = DriverManager.getConnection("jdbc:sqlite:file:" + db.toAbsolutePath() + "?mode=ro")) {
      Connection roConn = spyReadOnlyConnection(raw, executedSql);
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.loadSquad(roConn, 20L, 101L),
          "冷库下错误 accountId 调用 loadSquad 必须抛出归属异常");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.loadSquad(roConn, 10L, 103L),
          "冷库下已软删主号调用 loadSquad 必须抛出归属异常");
      check(
          svc.loadSquad(roConn, 10L, 101L).isEmpty(),
          "冷库下合法主号在 ?mode=ro 连接调用 loadSquad 应返回空列表");
    }

    check(!executedSql.isEmpty(), "应记录到只读查询 SQL");
    for (String sql : executedSql) {
      String upper = sql.stripLeading().toUpperCase(Locale.ROOT);
      check(upper.startsWith("SELECT "), "只读冷库路径严禁执行非 SELECT 语句: " + sql);
    }
    System.out.println("[PASS] 冷库 loadSquad 归属前置校验与只读零 DDL");
  }

  private static void verifyColdDbLockedSaveClearAndTriggerWait(
      Path dir, AltSquadCompanionService svc) throws Exception {
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      verifyLockedColdOp(dir.resolve("locked_save.db"), pool, conn -> {
        var saved = svc.saveSquad(
            conn, 10L, 101L, List.of(102L), List.of(TacticalRole.ROLE_ATTACKER_NEAR));
        check(saved.size() == 1 && saved.get(0).characterId() == 102L, "持锁冷库 saveSquad 应等待并成功");
      });

      verifyLockedColdOp(dir.resolve("locked_clear.db"), pool, conn ->
          svc.clearSquad(conn, 10L, 101L));

      verifyLockedColdTriggerAssist(dir.resolve("locked_trigger.db"), pool, svc);
    } finally {
      pool.shutdownNow();
    }
    System.out.println("[PASS] 持锁冷库 saveSquad/clearSquad/triggerAssist 5秒忙等不提前 SQLITE_BUSY");
  }

  @FunctionalInterface
  private interface ConnOp {
    void run(Connection conn) throws Exception;
  }

  private static void verifyLockedColdOp(Path db, ExecutorService pool, ConnOp op) throws Exception {
    String url = "jdbc:sqlite:" + db.toAbsolutePath();
    try (Connection init = DriverManager.getConnection(url)) {
      seedColdCharacterTable(init);
    }
    CountDownLatch lockHeld = new CountDownLatch(1);
    try (Connection holder = DriverManager.getConnection(url);
        Connection worker = DriverManager.getConnection(url)) {
      Future<?> holdFuture = pool.submit(() -> holdWriteLockBriefly(holder, lockHeld, null));
      lockHeld.await();
      op.run(worker);
      holdFuture.get();
    }
  }

  private static void verifyLockedColdTriggerAssist(
      Path db, ExecutorService pool, AltSquadCompanionService svc) throws Exception {
    String url = "jdbc:sqlite:" + db.toAbsolutePath();
    try (Connection init = DriverManager.getConnection(url);
        Statement st = init.createStatement()) {
      seedColdCharacterTable(init);
      // 仅预置 preset 表，cooldown 与 assist_ledger 仍为冷库状态，验证 triggerAssist 在事务内建表且等待写锁
      st.execute(
          "CREATE TABLE p14_alt_squad_preset ("
              + "leader_character_id INTEGER NOT NULL, slot INTEGER NOT NULL, "
              + "companion_character_id INTEGER NOT NULL, tactical_role TEXT NOT NULL, "
              + "PRIMARY KEY(leader_character_id, slot), "
              + "UNIQUE(leader_character_id, companion_character_id))");
      st.execute("INSERT INTO p14_alt_squad_preset VALUES (101, 0, 102, 'ROLE_ATTACKER_NEAR')");
    }

    CountDownLatch lockHeld = new CountDownLatch(1);
    try (Connection holder = DriverManager.getConnection(url);
        Connection worker = DriverManager.getConnection(url)) {
      Future<?> holdFuture = pool.submit(() -> holdWriteLockBriefly(holder, lockHeld, null));
      lockHeld.await();
      AssistTriggerResult res = svc.triggerAssist(
          worker, 10L, 101L, 102L, ActionDecision.SYNERGY_BURST, 10_000L, 5_000L, "cold-lock-req-1");
      check(res.nextReadyAtMs() == 15_000L, "持锁冷库 triggerAssist 应等待并成功写入冷却与账本");
      holdFuture.get();
    }
  }

  private static void verifySaveSquadConcurrentSoftDeleteAtomicity(
      Path dir, AltSquadCompanionService svc) throws Exception {
    Path db = dir.resolve("save_toctou.db");
    String url = "jdbc:sqlite:" + db.toAbsolutePath();
    try (Connection init = DriverManager.getConnection(url)) {
      seedColdCharacterTable(init);
    }

    ExecutorService pool = Executors.newSingleThreadExecutor();
    CountDownLatch lockHeld = new CountDownLatch(1);
    try (Connection holder = DriverManager.getConnection(url);
        Connection worker = DriverManager.getConnection(url)) {
      Future<?> holdFuture = pool.submit(() -> holdWriteLockBriefly(
          holder, lockHeld,
          "UPDATE game_character SET delete_at = '2026-12-30T01:00:00Z' WHERE id = 102"));
      lockHeld.await();
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.saveSquad(
              worker, 10L, 101L, List.of(102L), List.of(TacticalRole.ROLE_ATTACKER_NEAR)),
          "并发软删小号后，同一写事务内的 saveSquad 归属核验必须拒绝写入");
      holdFuture.get();
      check(svc.loadSquad(worker, 10L, 101L).isEmpty(), "被拒绝的 saveSquad 不得留下脏编队");
    } finally {
      pool.shutdownNow();
    }
    System.out.println("[PASS] saveSquad 写事务内归属校验消除并发软删 TOCTOU");
  }

  private static Void holdWriteLockBriefly(
      Connection holder, CountDownLatch lockHeld, String mutationSql) throws Exception {
    try (Statement st = holder.createStatement()) {
      st.execute("BEGIN IMMEDIATE");
      if (mutationSql != null) {
        st.execute(mutationSql);
      }
      lockHeld.countDown();
      Thread.sleep(350L);
      st.execute("COMMIT");
    }
    return null;
  }

  private static void verifyMagnetLootOverflowSaturation(AltSquadCompanionService svc) {
    List<LootDrop> drops = List.of(
        new LootDrop(1L, 0.0, 0.0, Integer.MAX_VALUE),
        new LootDrop(2L, 0.0, 0.0, Integer.MAX_VALUE),
        new LootDrop(3L, 0.0, 0.0, 42));
    MagnetResult result = svc.collectMagnetLoot(0.0, 0.0, 5.0, drops);
    check(
        result.totalItems() == Integer.MAX_VALUE && result.totalItems() > 0,
        "大额掉落累加必须饱和钳位至 Integer.MAX_VALUE 且永不变负，实际=" + result.totalItems());
    check(result.collectedDropIds().equals(List.of(1L, 2L, 3L)), "命中掉落 ID 列表应完整");
    System.out.println("[PASS] collectMagnetLoot 溢出饱和至 Integer.MAX_VALUE");
  }

  private static void verifyMountLeanFiniteValidation(AltSquadCompanionService svc) {
    double[] nonFinite = {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY};
    for (double bad : nonFinite) {
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.computeMountLeanRadians(bad, 0.05, 9.80665),
          "非有限 speedMps=" + bad + " 必须抛出 IllegalArgumentException");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.computeMountLeanRadians(12.0, bad, 9.80665),
          "非有限 curvatureInvM=" + bad + " 必须抛出 IllegalArgumentException");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.computeMountLeanRadians(12.0, 0.05, bad),
          "非有限 gravityMps2=" + bad + " 必须抛出 IllegalArgumentException");
    }

    double zeroCurvatureExtreme = svc.computeMountLeanRadians(1e200, 0.0, 9.80665);
    check(
        Double.isFinite(zeroCurvatureExtreme) && zeroCurvatureExtreme == 0.0,
        "极大有限速度与 0 曲率组合不得返回 NaN，实际=" + zeroCurvatureExtreme);
    double normal = svc.computeMountLeanRadians(12.0, 0.06, 9.80665);
    check(Double.isFinite(normal) && normal > 0.3 && normal <= Math.toRadians(38.0),
        "正常有限参数应返回有效倾角，实际=" + normal);
    System.out.println("[PASS] computeMountLeanRadians 非有限数拒绝与永不返回 NaN");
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
            throw new AssertionError("只读路径严禁调用 createStatement()");
          }
          return method.invoke(delegate, args);
        });
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
