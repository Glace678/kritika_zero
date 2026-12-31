/* 【模块职责】验证 L099_WalCheckpointWatchdogGuard 分级 Checkpoint、读游标钉死检测、自动恢复与 64 线程并发协作。
 * 【上游入口与下游输出】独立 main 入口；驱动临时 SQLite Database 与 L099_WalCheckpointWatchdogGuard。
 * 【线程模型与不变量】使用临时目录隔离；验证零 SQLITE_BUSY 丢单、钉死告警准确、释放后 WAL 归零与低尖刺耗时。
 * 【安全修改指南】仅使用临时测试库；保留分级推进、D5 钉死检测与恢复、备份预刷及 64 线程压测四组断言。
 */

package org.jfzr.loadlab;

import io.netty.util.concurrent.DefaultEventExecutor;
import io.netty.util.concurrent.EventExecutor;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.redteam.guards.L099_WalCheckpointWatchdogGuard;
import org.jfzr.redteam.guards.L099_WalCheckpointWatchdogGuard.CheckpointMetrics;
import org.jfzr.redteam.guards.L099_WalCheckpointWatchdogGuard.CheckpointMode;
import org.jfzr.redteam.guards.L099_WalCheckpointWatchdogGuard.Config;
import org.jfzr.redteam.guards.L099_WalCheckpointWatchdogGuard.PinAlert;
import org.jfzr.redteam.guards.L099_WalCheckpointWatchdogGuard.PinnedLeaseInfo;

public final class L099_WalCheckpointWatchdogGuardTest {
  private static final double TRUNCATE_SPIKE_BASELINE_MS = 876.72;
  private static final String PAYLOAD_2KB = "X".repeat(2048);

  private L099_WalCheckpointWatchdogGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("l099-wal-watchdog-");
    try {
      testTieredCheckpointProgression(tempRoot.resolve("tiered.db"));
      testPinnedReadCursorDetectionAndRecovery(tempRoot.resolve("pinned-d5.db"));
      testPrepareForBackup(tempRoot.resolve("backup.db"));
      testConcurrent64ThreadsWithWatchdog(tempRoot.resolve("stress-64t.db"));
      System.out.println("L099_WalCheckpointWatchdogGuardTest PASSED");
    } finally {
      deleteTree(tempRoot);
    }
  }

  private static void testTieredCheckpointProgression(Path dbPath) throws Exception {
    var config = new Config(8, 80, 5_000L, 250, 5_000, 4096);
    EventExecutor loop = new DefaultEventExecutor();
    try (Database db = new Database(dbPath.toString());
        var guard = new L099_WalCheckpointWatchdogGuard(config, null)) {
      initTable(db);
      warmIdleReader(loop, db);
      disableAutoCheckpoint(db);
      // Below low watermark: must SKIP
      CheckpointMetrics initial = guard.checkpointStep(db);
      expect(
          initial.mode() == CheckpointMode.SKIPPED,
          "expected SKIPPED below low watermark, got " + initial);

      // Medium watermark (between 8 and 80 pages): must run PASSIVE
      writeBatch(db, 30);
      CheckpointMetrics medium = guard.checkpointStep(db);
      expect(
          medium.mode() == CheckpointMode.PASSIVE,
          "expected PASSIVE at medium watermark, got " + medium);
      expect(medium.busy() == 0, "expected busy=0 on medium PASSIVE, got " + medium);
      expect(medium.checkpointedPages() > 0, "expected checkpointedPages > 0, got " + medium);

      // High watermark (>= 80 pages, idle): must escalate to RESTART and reclaim to 0 pages
      writeBatch(db, 200);
      CheckpointMetrics high = guard.checkpointStep(db);
      expect(
          high.mode() == CheckpointMode.RESTART || high.mode() == CheckpointMode.TRUNCATE_IDLE,
          "expected RESTART or TRUNCATE_IDLE at high watermark, got " + high);
      expect(high.busy() == 0, "expected busy=0 at high watermark, got " + high);
      expect(high.logPages() == 0, "expected WAL reclaimed to 0 pages, got " + high);
      expect(high.walBytesAfter() == 0L, "expected 0 walBytesAfter, got " + high);
      System.out.println("[PASS] testTieredCheckpointProgression: " + high);
    } finally {
      loop.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
    }
  }

  private static void testPinnedReadCursorDetectionAndRecovery(Path dbPath) throws Exception {
    var alerts = new CopyOnWriteArrayList<PinAlert>();
    var config = new Config(8, 80, 5_000L, 100, 5_000, 4096);
    EventExecutor loop = new DefaultEventExecutor();
    try (Database db = new Database(dbPath.toString());
        var guard = new L099_WalCheckpointWatchdogGuard(config, alerts::add)) {
      initTable(db);
      warmIdleReader(loop, db);
      disableAutoCheckpoint(db);
      writeBatch(db, 10);

      // D5 scenario: open tracked read lease and leave cursor unclosed
      Connection leakedConn = guard.openTrackedReadLease(db, "D5_LEAKED_READ_CURSOR");
      Statement leakedStmt = leakedConn.createStatement();
      ResultSet leakedRs = leakedStmt.executeQuery("SELECT id, payload FROM wal_items");
      expect(leakedRs.next(), "expected at least one row in leaked cursor");

      // Grow WAL past high watermark while cursor remains open
      writeBatch(db, 220);

      expect(db.openLeaseCounts()[0] >= 1, "expected openLeaseCounts()[0] >= 1 while pinned");
      Thread.sleep(15L);
      List<PinnedLeaseInfo> detected = guard.detectPinnedLeases(10L);
      expect(detected.size() == 1, "expected 1 pinned lease, got " + detected);
      expect(
          "D5_LEAKED_READ_CURSOR".equals(detected.getFirst().callerTag()),
          "expected callerTag D5_LEAKED_READ_CURSOR, got " + detected);

      // First checkpointStep at high watermark hits busy=1 and fires PinAlert without killing reader
      CheckpointMetrics whilePinned = guard.checkpointStep(db);
      expect(whilePinned.busy() == 1, "expected busy=1 while cursor pinned, got " + whilePinned);
      expect(
          whilePinned.logPages() > config.lowWatermarkPages(),
          "expected logPages > lowWatermark while pinned, got " + whilePinned);
      expect(
          whilePinned.checkpointedPages() < whilePinned.logPages(),
          "expected uncheckpointed WAL pages while pinned, got " + whilePinned);
      expect(alerts.size() == 1, "expected 1 PinAlert on first busy checkpoint, got " + alerts);
      expect(
          alerts.getFirst().pinnedLeases().stream()
              .anyMatch(item -> "D5_LEAKED_READ_CURSOR".equals(item.callerTag())),
          "expected PinAlert to contain D5_LEAKED_READ_CURSOR, got " + alerts.getFirst());

      // Second checkpointStep while still pinned must degrade to PASSIVE and keep cursor alive
      CheckpointMetrics degraded = guard.checkpointStep(db);
      expect(
          degraded.mode() == CheckpointMode.PASSIVE && degraded.isPinned(),
          "expected degraded PASSIVE with pinned WAL, got " + degraded);
      expect(alerts.size() == 2, "expected PinAlert on degraded PASSIVE pin, got " + alerts.size());
      expect(!leakedConn.isClosed(), "watchdog must not forcibly close active JDBC connection");

      // Release leaked cursor and verify automatic recovery to 0 pages
      leakedRs.close();
      leakedStmt.close();
      leakedConn.close();
      expect(guard.detectPinnedLeases(0L).isEmpty(), "expected 0 tracked leases after close");
      expect(db.openLeaseCounts()[0] == 0, "expected openLeaseCounts()[0] == 0 after close");

      CheckpointMetrics afterClose = guard.checkpointStep(db);
      expect(afterClose.busy() == 0, "expected busy=0 after cursor close, got " + afterClose);
      expect(afterClose.logPages() == 0, "expected WAL reclaimed to 0 pages, got " + afterClose);
      expect(afterClose.walBytesAfter() == 0L, "expected walBytesAfter=0, got " + afterClose);
      expect(guard.consecutiveBusyCount() == 0, "expected consecutiveBusy reset to 0");
      System.out.println(
          "[PASS] testPinnedReadCursorDetectionAndRecovery: pinned=" + whilePinned
              + " degraded=" + degraded
              + " recovered=" + afterClose);
    } finally {
      loop.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
    }
  }

  private static void testPrepareForBackup(Path dbPath) throws Exception {
    EventExecutor loop = new DefaultEventExecutor();
    try (Database db = new Database(dbPath.toString());
        var guard = new L099_WalCheckpointWatchdogGuard()) {
      initTable(db);
      warmIdleReader(loop, db);
      disableAutoCheckpoint(db);
      writeBatch(db, 40);
      CheckpointMetrics metrics = guard.prepareForBackup(db);
      expect(metrics.mode() == CheckpointMode.PASSIVE, "backup prep must use PASSIVE");
      expect(metrics.busy() == 0, "expected busy=0 in prepareForBackup, got " + metrics);
      expect(metrics.logPages() > 0, "expected non-empty WAL before backup, got " + metrics);
      expect(
          metrics.checkpointedPages() == metrics.logPages(),
          "expected all WAL pages flushed before backup, got " + metrics);
      System.out.println("[PASS] testPrepareForBackup: " + metrics);
    } finally {
      loop.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
    }
  }

  private static void testConcurrent64ThreadsWithWatchdog(Path dbPath) throws Exception {
    var config = new Config(16, 256, 5_000L, 250, 5_000, 4096);
    try (Database db = new Database(dbPath.toString());
        var guard = new L099_WalCheckpointWatchdogGuard(config, null)) {
      initTable(db);
      writeBatch(db, 20);
      runConcurrentStress(db, guard);
    }
  }

  private static void runConcurrentStress(
      Database db, L099_WalCheckpointWatchdogGuard guard) throws Exception {
    int threads = 64;
    int opsPerThread = 25;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    var startGate = new CountDownLatch(1);
    var stopWatchdog = new AtomicBoolean(false);
    var busyErrors = new AtomicInteger(0);
    var completedOps = new AtomicInteger(0);
    var checkpointLatencies = Collections.synchronizedList(new ArrayList<Long>());

    Thread watchdogThread = new Thread(
        () -> runWatchdogLoop(db, guard, stopWatchdog, checkpointLatencies),
        "test-l099-watchdog");
    watchdogThread.start();

    List<Future<?>> futures = new ArrayList<>();
    for (int t = 0; t < threads; t++) {
      final int workerId = t;
      futures.add(pool.submit(
          () -> runWorker(db, guard, workerId, opsPerThread, startGate, busyErrors, completedOps)));
    }
    startGate.countDown();
    for (Future<?> future : futures) {
      future.get(60, TimeUnit.SECONDS);
    }
    stopWatchdog.set(true);
    watchdogThread.join(5_000L);
    pool.shutdownNow();

    expect(busyErrors.get() == 0, "expected 0 SQLITE_BUSY errors, got " + busyErrors.get());
    expect(
        completedOps.get() == threads * opsPerThread,
        "expected all ops completed, got " + completedOps.get());
    expect(!checkpointLatencies.isEmpty(), "expected watchdog to run checkpoint steps");

    long[] sorted = checkpointLatencies.stream().mapToLong(Long::longValue).sorted().toArray();
    long maxMs = sorted[sorted.length - 1];
    long p99Ms = sorted[Math.min(sorted.length - 1, (int) Math.floor(sorted.length * 0.99))];
    expect(
        maxMs < TRUNCATE_SPIKE_BASELINE_MS,
        "max checkpoint latency " + maxMs + "ms exceeded baseline " + TRUNCATE_SPIKE_BASELINE_MS);
    System.out.println(
        "[PASS] testConcurrent64ThreadsWithWatchdog: ops=" + completedOps.get()
            + " busyErrors=" + busyErrors.get()
            + " checkpoints=" + sorted.length
            + " p99Ms=" + p99Ms
            + " maxMs=" + maxMs
            + " (baseline=" + TRUNCATE_SPIKE_BASELINE_MS + "ms)");
  }

  private static void runWatchdogLoop(
      Database db,
      L099_WalCheckpointWatchdogGuard guard,
      AtomicBoolean stop,
      List<Long> latencies) {
    while (!stop.get()) {
      try {
        CheckpointMetrics metrics = guard.checkpointStep(db);
        if (metrics.mode() != CheckpointMode.SKIPPED) {
          latencies.add(metrics.elapsedMs());
        }
        Thread.sleep(15L);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return;
      } catch (SQLException failure) {
        throw new RuntimeException("Watchdog checkpointStep failed", failure);
      }
    }
  }

  private static void runWorker(
      Database db,
      L099_WalCheckpointWatchdogGuard guard,
      int workerId,
      int ops,
      CountDownLatch gate,
      AtomicInteger busyErrors,
      AtomicInteger completedOps) {
    try {
      gate.await();
      boolean writer = (workerId % 4 == 0);
      for (int i = 0; i < ops; i++) {
        if (writer) {
          insertOneRow(db, workerId * 1000 + i);
        } else {
          readOneRow(db, guard, "worker-" + workerId);
        }
        completedOps.incrementAndGet();
      }
    } catch (SQLException ex) {
      if (isSqliteBusy(ex)) {
        busyErrors.incrementAndGet();
      }
      throw new RuntimeException("Worker " + workerId + " SQL error", ex);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static void warmIdleReader(EventExecutor loop, Database db) throws Exception {
    loop.submit(
            () -> {
              try (Connection conn = db.open();
                  PreparedStatement ps = conn.prepareStatement("SELECT 1");
                  ResultSet rs = ps.executeQuery()) {
                expect(rs.next(), "warm idle reader SELECT 1");
              }
              return null;
            })
        .get(5, TimeUnit.SECONDS);
  }

  private static void initTable(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS wal_items (id INTEGER PRIMARY KEY AUTOINCREMENT, payload TEXT)");
    }
  }

  private static void disableAutoCheckpoint(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute("PRAGMA wal_autocheckpoint=0");
    }
  }

  private static void writeBatch(Database db, int rows) throws SQLException {
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      try (Statement pragma = conn.createStatement()) {
        pragma.execute("PRAGMA wal_autocheckpoint=0");
      }
      try (PreparedStatement ps =
          conn.prepareStatement("INSERT INTO wal_items(payload) VALUES (?)")) {
        for (int i = 0; i < rows; i++) {
          ps.setString(1, PAYLOAD_2KB);
          ps.executeUpdate();
        }
      }
      conn.commit();
    }
  }

  private static void insertOneRow(Database db, int seq) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("INSERT INTO wal_items(payload) VALUES (?)")) {
      ps.setString(1, "row-" + seq + "-" + PAYLOAD_2KB);
      ps.executeUpdate();
    }
  }

  private static void readOneRow(
      Database db, L099_WalCheckpointWatchdogGuard guard, String tag) throws SQLException {
    try (Connection conn = guard.openTrackedReadLease(db, tag);
        PreparedStatement ps =
            conn.prepareStatement("SELECT count(*) FROM wal_items");
        ResultSet rs = ps.executeQuery()) {
      expect(rs.next() && rs.getInt(1) >= 0, "expected valid row count");
    }
  }

  private static boolean isSqliteBusy(SQLException ex) {
    int code = ex.getErrorCode() & 255;
    String msg = ex.getMessage();
    return code == 5 || code == 6 || (msg != null && msg.contains("SQLITE_BUSY"));
  }

  private static void expect(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTree(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      List<Path> paths = stream.sorted(Collections.reverseOrder()).toList();
      for (Path path : paths) {
        Files.deleteIfExists(path);
      }
    }
  }
}
