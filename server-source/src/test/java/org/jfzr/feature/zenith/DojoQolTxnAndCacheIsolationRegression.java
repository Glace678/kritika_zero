/* 【模块职责】回归验证 DojoAndQolService 外部事务复用、持锁并发锁内建表、多库与内存缓存隔离及只读零 DDL 契约。
 * 【上游入口与下游输出】独立 main() 运行，仅在临时目录创建隔离 SQLite 文件，调用 DojoAndQolService 持久化与纯内存接口。
 * 【线程模型与不变量】并发写锁用例采用双连接多线程竞争，其余场景单线程顺序校验；结束时清理全部临时数据库文件。
 * 【验证入口】先执行 python3 server-source/build.py，再编译运行 org.jfzr.feature.zenith.DojoQolTxnAndCacheIsolationRegression。
 */

package org.jfzr.feature.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public final class DojoQolTxnAndCacheIsolationRegression {
  private DojoQolTxnAndCacheIsolationRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("dojo-qol-txn-cache-");
    try {
      verifyExternalTxnCommitAndRollback(tempDir);
      verifyColdDbConcurrentWriteLockWait(tempDir);
      verifyCrossDatabaseAndMemoryCacheIsolation(tempDir);
      verifyReadOnlyZeroDdlAndNoCachePollution(tempDir);
      System.out.println("DOJO_QOL_TXN_AND_CACHE_ISOLATION_REGRESSION_PASSED");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyExternalTxnCommitAndRollback(Path tempDir) throws Exception {
    Path dbFile = tempDir.resolve("external_txn.db");
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    var dojo = new DojoAndQolService();

    // 1. 冷库在 autoCommit=false 下写入并回滚：不抛嵌套异常，回滚后数据库与内存均无残留
    try (Connection conn = DriverManager.getConnection(url)) {
      conn.setAutoCommit(false);
      var staged = dojo.savePreset(conn, 1001L, 0, "StagedCold", List.of(11L), List.of(101), 1000L);
      check("StagedCold".equals(staged.name()), "外部事务内 savePreset 应返回校验后的预设");
      conn.rollback();
      conn.setAutoCommit(true);
    }
    checkThrows(IllegalArgumentException.class,
        () -> dojo.swapPreset(1001L, 0),
        "外部事务回滚后纯内存缓存不得残留脏预设");
    try (Connection verify = DriverManager.getConnection(url)) {
      check(dojo.listPresets(verify, 1001L).isEmpty(), "冷库外部事务回滚后数据库不得残留预设");
    }

    // 2. 外部事务提交，随后在同一表上更新并回滚：应保持上次提交值且不污染内存
    try (Connection conn = DriverManager.getConnection(url)) {
      conn.setAutoCommit(false);
      dojo.savePreset(conn, 1001L, 0, "CommittedV1", List.of(21L, 22L), List.of(201), 2000L);
      conn.commit();

      dojo.savePreset(conn, 1001L, 0, "RolledBackV2", List.of(99L), List.of(999), 3000L);
      conn.rollback();
      conn.setAutoCommit(true);
    }
    checkThrows(IllegalArgumentException.class,
        () -> dojo.swapPreset(1001L, 0),
        "带连接提交与回滚均不得写入纯内存缓存");
    try (Connection verify = DriverManager.getConnection(url)) {
      var loaded = dojo.swapPreset(verify, 1001L, 0);
      check("CommittedV1".equals(loaded.name())
              && loaded.equippedItemUids().equals(List.of(21L, 22L))
              && loaded.skillIds().equals(List.of(201)),
          "更新回滚后数据库应保留已提交的 CommittedV1");
    }
  }

  private static void verifyColdDbConcurrentWriteLockWait(Path tempDir) throws Exception {
    Path dbFile = tempDir.resolve("cold_busy_wait.db");
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    // 初始化空数据库文件（尚未创建 p14_dojo_loadout_preset 表）
    try (Connection init = DriverManager.getConnection(url);
        var st = init.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS lock_holder (id INTEGER PRIMARY KEY)");
    }

    var dojo = new DojoAndQolService();
    CountDownLatch lockAcquired = new CountDownLatch(1);
    CountDownLatch writerStarted = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<Void> holder = pool.submit(() -> {
        try (Connection c1 = DriverManager.getConnection(url);
            var st = c1.createStatement()) {
          st.execute("BEGIN IMMEDIATE");
          st.execute("INSERT OR REPLACE INTO lock_holder(id) VALUES (1)");
          lockAcquired.countDown();
          writerStarted.await(2, TimeUnit.SECONDS);
          Thread.sleep(350L);
          st.execute("COMMIT");
        }
        return null;
      });

      Future<DojoAndQolService.LoadoutPreset> writer = pool.submit(() -> {
        check(lockAcquired.await(3, TimeUnit.SECONDS), "持锁线程必须先获得写锁");
        try (Connection c2 = DriverManager.getConnection(url)) {
          writerStarted.countDown();
          return dojo.savePreset(c2, 2001L, 1, "WaitedColdSave", List.of(501L), List.of(51), 4000L);
        }
      });

      holder.get(10, TimeUnit.SECONDS);
      var saved = writer.get(10, TimeUnit.SECONDS);
      check("WaitedColdSave".equals(saved.name()), "冷库并发持锁下 savePreset 应在 5 秒忙等后成功");
    } finally {
      pool.shutdownNow();
    }

    try (Connection verify = DriverManager.getConnection(url)) {
      var loaded = dojo.swapPreset(verify, 2001L, 1);
      check("WaitedColdSave".equals(loaded.name())
              && loaded.equippedItemUids().equals(List.of(501L))
              && loaded.skillIds().equals(List.of(51)),
          "冷库并发等待写入后应可在独立连接完整读回");
    }
  }

  private static void verifyCrossDatabaseAndMemoryCacheIsolation(Path tempDir) throws Exception {
    String urlA = "jdbc:sqlite:" + tempDir.resolve("db_a.db").toAbsolutePath();
    String urlB = "jdbc:sqlite:" + tempDir.resolve("db_b.db").toAbsolutePath();
    var dojo = new DojoAndQolService();
    long sharedCharId = 3001L;

    // 同一服务实例：纯内存、DB A、DB B 分别写入相同 characterId 与槽位
    dojo.savePreset(sharedCharId, 0, "MemoryOnly", List.of(1L), List.of(10));
    try (Connection connA = DriverManager.getConnection(urlA);
        Connection connB = DriverManager.getConnection(urlB)) {
      dojo.savePreset(connA, sharedCharId, 0, "DbA_Build", List.of(100L), List.of(11), 1000L);
      dojo.savePreset(connB, sharedCharId, 0, "DbB_Build", List.of(200L), List.of(22), 2000L);

      var fromA = dojo.swapPreset(connA, sharedCharId, 0);
      var fromB = dojo.swapPreset(connB, sharedCharId, 0);
      var fromMem = dojo.swapPreset(sharedCharId, 0);

      check("DbA_Build".equals(fromA.name()) && fromA.equippedItemUids().equals(List.of(100L)),
          "读取 DB A 必须返回 DB A 的持久化记录");
      check("DbB_Build".equals(fromB.name()) && fromB.equippedItemUids().equals(List.of(200L)),
          "读取 DB B 必须返回 DB B 的持久化记录");
      check("MemoryOnly".equals(fromMem.name()) && fromMem.equippedItemUids().equals(List.of(1L)),
          "跨库读写不得覆盖纯内存重载的预设");

      // 驱逐纯内存角色后，数据库读取仍以数据库为单一真源
      dojo.evictCharacter(sharedCharId);
      checkThrows(IllegalArgumentException.class,
          () -> dojo.swapPreset(sharedCharId, 0),
          "evictCharacter 后纯内存槽位应被清空");
      check("DbA_Build".equals(dojo.swapPreset(connA, sharedCharId, 0).name()),
          "evictCharacter 不得影响 DB A 持久化读取");
      check("DbB_Build".equals(dojo.swapPreset(connB, sharedCharId, 0).name()),
          "evictCharacter 不得影响 DB B 持久化读取");
    }
  }

  private static void verifyReadOnlyZeroDdlAndNoCachePollution(Path tempDir) throws Exception {
    Path emptyRoDb = tempDir.resolve("empty_ro.db");
    Files.createFile(emptyRoDb);
    var dojo = new DojoAndQolService();
    try (Connection roConn = DriverManager.getConnection("jdbc:sqlite:file:" + emptyRoDb.toAbsolutePath() + "?mode=ro")) {
      check(dojo.listPresets(roConn, 4001L).isEmpty(), "空只读库 listPresets 应返回空列表且零 DDL");
      checkThrows(IllegalArgumentException.class,
          () -> dojo.swapPreset(roConn, 4001L, 0),
          "空只读库 swapPreset 应抛出 IllegalArgumentException 而非只读写错误");
    }

    Path populatedDb = tempDir.resolve("populated_ro.db");
    try (Connection rwConn = DriverManager.getConnection("jdbc:sqlite:" + populatedDb.toAbsolutePath())) {
      dojo.savePreset(rwConn, 4002L, 2, "ReadOnlyBuild", List.of(77L), List.of(7), 5000L);
    }
    try (Connection roConn = DriverManager.getConnection("jdbc:sqlite:file:" + populatedDb.toAbsolutePath() + "?mode=ro")) {
      var loaded = dojo.swapPreset(roConn, 4002L, 2);
      var listed = dojo.listPresets(roConn, 4002L);
      check("ReadOnlyBuild".equals(loaded.name()) && listed.size() == 1,
          "有数据的只读库应正常完成 swapPreset 与 listPresets");
    }
    checkThrows(IllegalArgumentException.class,
        () -> dojo.swapPreset(4002L, 2),
        "只读库 swapPreset 不得将记录回写到共享内存缓存");
  }

  private static void deleteRecursively(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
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
          "Expected " + expected.getSimpleName() + " for [" + message + "] but got " + t, t);
    }
    throw new AssertionError("Expected " + expected.getSimpleName() + " for [" + message + "]");
  }
}
