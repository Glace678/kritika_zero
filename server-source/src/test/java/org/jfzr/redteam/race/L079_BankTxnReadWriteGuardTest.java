// 【模块职责】复现 Probe C（5.3s 写锁下 BankService.pageItems 触发 SQLITE_BUSY）并验证 L079 防线胶囊。
// 【上游入口与下游输出】独立临时 SQLite WAL 库；驱动原生 BankService 与 L079_BankTxnReadWriteGuard。
// 【线程模型与不变量】后台写锁线程持锁 5.3s；WAL 读须 < 50ms 返回，写重试 0 泄漏，非 BUSY 异常立即抛出。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整防线胶囊或银行读写事务后运行本测试并核对耗时与重试计数。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.economy.BankService;
import org.jfzr.economy.BankService.BankItem;
import org.jfzr.economy.BankService.BankState;
import org.jfzr.redteam.guards.L079_BankTxnReadWriteGuard;

public final class L079_BankTxnReadWriteGuardTest {
  private static final long CHAR_ID = 9001L;
  private static final long ACCOUNT_ID = 900L;
  private static final int CATEGORY = 0;
  private static final long WRITE_LOCK_HOLD_MS = 5300L;
  private static final long WAL_READ_BUDGET_MS = 50L;

  private L079_BankTxnReadWriteGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l079-bank-guard-test-");
    try {
      verifyProbeCAndGuardUnderLongWriteLock(work.resolve("probe-c.db"));
      verifyOnceSchemaGuardAndDefaultEmptyRead(work.resolve("schema-guard.db"));
      verifyNonBusyExceptionsFailFast(work.resolve("non-busy.db"));
      System.out.println("PASS: L079_BankTxnReadWriteGuardTest (Probe C + WAL <50ms + BUSY retry=0 leak)");
    } finally {
      deleteTree(work);
    }
  }

  private static void verifyProbeCAndGuardUnderLongWriteLock(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      L079_BankTxnReadWriteGuard.resetSchemaCache(db);
      seedProbeFixture(db);
      var bank = new BankService(db);
      bank.initialize(CHAR_ID, CATEGORY);
      insertBankItem(db, CHAR_ID, CATEGORY, 0, 0, 7560L, "EQ_ProbeSword", 1);

      var lockHeld = new CountDownLatch(1);
      var writerDone = new CountDownLatch(1);
      var leakedBusyCount = new AtomicInteger(0);
      var retryAttempts = new AtomicInteger(0);

      ExecutorService pool = Executors.newFixedThreadPool(3);
      try {
        Future<Void> holder = pool.submit(() -> holdWriteLock(db, lockHeld, writerDone));
        require(lockHeld.await(5, TimeUnit.SECONDS), "写锁线程未能在预期时间内持有 BEGIN IMMEDIATE");

        // 1. WAL 只读快照在 5.3s 写锁窗口内必须 < 50ms 返回
        long readStartNs = System.nanoTime();
        List<BankItem> snapshotItems =
            L079_BankTxnReadWriteGuard.readPageSnapshot(db, CHAR_ID, CATEGORY, 0);
        BankState snapshotState =
            L079_BankTxnReadWriteGuard.readBankStateSnapshot(db, CHAR_ID, CATEGORY);
        long walReadMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - readStartNs);
        require(snapshotItems.size() == 1, "WAL 快照应读到 1 件预设物品");
        require("EQ_ProbeSword".equals(snapshotItems.getFirst().itemId()), "WAL 快照物品 ID 匹配");
        require(snapshotState.capacity() == BankService.DEFAULT_CAPACITY, "WAL 快照容量应为 48");
        require(
            walReadMs < WAL_READ_BUDGET_MS,
            "WAL 只读快照耗时超标: " + walReadMs + "ms (预算 < " + WAL_READ_BUDGET_MS + "ms)");

        // 2. 并发复现 Probe C（原生 BankService.pageItems）与防线胶囊写重试（runImmediateWithRetry）
        Future<Long> probeCFuture = pool.submit(() -> runNativeProbeC(bank));
        long writeStartNs = System.nanoTime();
        Future<Long> guardedWriteFuture =
            pool.submit(() -> runGuardedWrite(db, retryAttempts, leakedBusyCount));

        long probeCElapsedMs = probeCFuture.get(20, TimeUnit.SECONDS);
        long finalGold = guardedWriteFuture.get(20, TimeUnit.SECONDS);
        long guardedWriteElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - writeStartNs);
        holder.get(20, TimeUnit.SECONDS);
        require(writerDone.await(5, TimeUnit.SECONDS), "写锁线程未完成提交");

        require(probeCElapsedMs >= 4500L, "原生 pageItems 应阻塞至 busy_timeout 后抛 SQLITE_BUSY");
        require(guardedWriteElapsedMs >= 5000L, "写重试应跨过 5000ms busy_timeout 并在写锁释放后提交");
        require(leakedBusyCount.get() == 0, "经防线胶囊的写事务不应泄漏 SQLITE_BUSY");
        require(finalGold == 101L, "写锁释放后重试写入结果应为 101，实际=" + finalGold);
        System.out.printf(
            "PASS [1/3]: Probe C 复现(原生 pageItems 阻塞 %dms 抛 SQLITE_BUSY), "
                + "WAL readSnapshot=%dms (<50ms), runImmediateWithRetry 写重试成功(elapsed=%dms, work_exec=%d, busy_leak=%d, gold=%d)%n",
            probeCElapsedMs, walReadMs, guardedWriteElapsedMs, retryAttempts.get(),
            leakedBusyCount.get(), finalGold);
      } finally {
        pool.shutdownNow();
      }
    }
  }

  private static Void holdWriteLock(
      Database db, CountDownLatch lockHeld, CountDownLatch writerDone) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("BEGIN IMMEDIATE");
      try {
        try (PreparedStatement upd =
            conn.prepareStatement(
                "UPDATE p8_bank_account SET gold = gold + 1 WHERE owner_id=? AND category=?")) {
          upd.setLong(1, CHAR_ID);
          upd.setInt(2, CATEGORY);
          upd.executeUpdate();
        }
        lockHeld.countDown();
        Thread.sleep(WRITE_LOCK_HOLD_MS);
        st.execute("COMMIT");
      } catch (Exception | Error failure) {
        st.execute("ROLLBACK");
        throw failure;
      } finally {
        writerDone.countDown();
      }
    }
    return null;
  }

  private static long runNativeProbeC(BankService bank) throws Exception {
    long startNs = System.nanoTime();
    try {
      bank.pageItems(CHAR_ID, CATEGORY, 0);
      throw new AssertionError("Probe C 失败：原生 BankService.pageItems 在 5.3s 写锁下未抛出 SQLITE_BUSY");
    } catch (SQLException expected) {
      require(
          L079_BankTxnReadWriteGuard.isBusy(expected),
          "原生 pageItems 抛出的非 BUSY 异常: " + expected);
      return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
    }
  }

  private static long runGuardedWrite(
      Database db, AtomicInteger attempts, AtomicInteger leakedBusy) throws Exception {
    try {
      return L079_BankTxnReadWriteGuard.runImmediateWithRetry(
          db,
          conn -> {
            attempts.incrementAndGet();
            try (PreparedStatement upd =
                conn.prepareStatement(
                    "UPDATE p8_bank_account SET gold = gold + 100 WHERE owner_id=? AND category=?")) {
              upd.setLong(1, CHAR_ID);
              upd.setInt(2, CATEGORY);
              upd.executeUpdate();
            }
            return queryGold(conn, CHAR_ID, CATEGORY);
          });
    } catch (SQLException ex) {
      if (L079_BankTxnReadWriteGuard.isBusy(ex)) {
        leakedBusy.incrementAndGet();
      }
      throw ex;
    }
  }

  private static void verifyOnceSchemaGuardAndDefaultEmptyRead(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      L079_BankTxnReadWriteGuard.resetSchemaCache(db);
      seedProbeFixture(db);

      // 建表前只读快照应返回默认空态（capacity=48, gold=0）且不创建表
      BankState emptyState = L079_BankTxnReadWriteGuard.readBankStateSnapshot(db, CHAR_ID, CATEGORY);
      require(emptyState.capacity() == 48 && emptyState.gold() == 0 && emptyState.totalItems() == 0,
          "未建表前只读快照应返回默认空态");
      List<BankItem> emptyPage = L079_BankTxnReadWriteGuard.readPageSnapshot(db, CHAR_ID, CATEGORY, 0);
      require(emptyPage.isEmpty(), "未建表前只读分页应返回空列表");

      require(!L079_BankTxnReadWriteGuard.isSchemaInitialized(db), "首次建表前缓存应为未初始化");
      boolean firstInit = L079_BankTxnReadWriteGuard.ensureBankSchemaOnce(db);
      require(firstInit, "首次 ensureBankSchemaOnce 应执行 DDL 并返回 true");
      require(L079_BankTxnReadWriteGuard.isSchemaInitialized(db), "建表后缓存应命中");

      // 在持有写锁期间二次调用 ensureBankSchemaOnce 必须直接命中缓存、零写锁、<5ms 返回 false
      try (Connection lockConn = db.open();
          Statement lockSt = lockConn.createStatement()) {
        lockSt.execute("BEGIN IMMEDIATE");
        try {
          long t0 = System.nanoTime();
          boolean secondInit = L079_BankTxnReadWriteGuard.ensureBankSchemaOnce(db);
          long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
          require(!secondInit, "二次 ensureBankSchemaOnce 应命中缓存返回 false");
          require(elapsedMs < 20L, "缓存命中路径不应阻塞在写锁上: " + elapsedMs + "ms");
        } finally {
          lockSt.execute("ROLLBACK");
        }
      }

      // initializeOnce 首次建行，二次纯只读返回
      BankState init1 = L079_BankTxnReadWriteGuard.initializeOnce(db, CHAR_ID, CATEGORY);
      BankState init2 = L079_BankTxnReadWriteGuard.initializeOnce(db, CHAR_ID, CATEGORY);
      require(init1.equals(init2) && init2.capacity() == 48, "initializeOnce 结果应幂等一致");
      System.out.println("PASS [2/3]: 一次性 Schema 守卫与默认空态 WAL 只读快照验证通过");
    }
  }

  private static void verifyNonBusyExceptionsFailFast(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      L079_BankTxnReadWriteGuard.resetSchemaCache(db);
      L079_BankTxnReadWriteGuard.ensureBankSchemaOnce(db);

      var argAttempts = new AtomicInteger(0);
      boolean caughtArg = false;
      try {
        L079_BankTxnReadWriteGuard.runImmediateWithRetry(
            db,
            conn -> {
              argAttempts.incrementAndGet();
              throw new IllegalArgumentException("business-reject");
            });
      } catch (IllegalArgumentException expected) {
        caughtArg = "business-reject".equals(expected.getMessage());
      }
      require(caughtArg && argAttempts.get() == 1, "业务异常必须第 1 次立即抛出不重试");

      var sqlAttempts = new AtomicInteger(0);
      boolean caughtConstraint = false;
      try {
        L079_BankTxnReadWriteGuard.runImmediateWithRetry(
            db,
            conn -> {
              sqlAttempts.incrementAndGet();
              try (Statement st = conn.createStatement()) {
                st.execute(
                    "INSERT INTO p8_bank_account(owner_id,category,gold,capacity) VALUES(1,0,-5,48)");
              }
              return null;
            });
      } catch (SQLException expected) {
        caughtConstraint = !L079_BankTxnReadWriteGuard.isBusy(expected);
      }
      require(caughtConstraint && sqlAttempts.get() == 1, "SQLITE_CONSTRAINT 必须第 1 次立即抛出不吞错");
      System.out.println("PASS [3/3]: 非 BUSY 异常立即抛出不吞错验证通过 (attempts=1)");
    }
  }

  private static void seedProbeFixture(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS game_character (
              id INTEGER PRIMARY KEY,
              account_id INTEGER NOT NULL,
              name TEXT NOT NULL,
              gold INTEGER NOT NULL DEFAULT 0,
              delete_at TEXT
          )
          """);
      st.execute(
          "INSERT INTO game_character(id,account_id,name,gold,delete_at) VALUES("
              + CHAR_ID + "," + ACCOUNT_ID + ",'ProbeHero',50000,NULL)");
    }
  }

  private static void insertBankItem(
      Database db, long ownerId, int category, int page, int slot,
      long itemRowId, String itemId, int stackCount) throws SQLException {
    String sql =
        "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
            + "enhance_level,grade,durability,option_choice) VALUES(?,?,?,?,?,?,?,0,'RARE',100,'')";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, ownerId);
      ps.setInt(2, category);
      ps.setInt(3, page);
      ps.setInt(4, slot);
      ps.setLong(5, itemRowId);
      ps.setString(6, itemId);
      ps.setInt(7, stackCount);
      ps.executeUpdate();
    }
  }

  private static long queryGold(Connection conn, long ownerId, int category) throws SQLException {
    String sql = "SELECT gold FROM p8_bank_account WHERE owner_id=? AND category=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, ownerId);
      ps.setInt(2, category);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "p8_bank_account 行缺失");
        return rs.getLong(1);
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTree(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // 清理临时测试目录
        }
      });
    } catch (Exception ignored) {
      // 清理临时测试目录
    }
  }
}
