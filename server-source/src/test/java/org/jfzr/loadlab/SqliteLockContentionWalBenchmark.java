// 【模块职责】执行 64 线程 SQLite WAL 双负载（模式 A/B）叠加周期 Checkpoint 的全维锁争用实弹压测。
// 【上游入口与下游输出】通过 main() 在临时库运行，打印写锁等待分位、WAL 峰值页、Checkpoint 尖刺与账本校验和。
// 【线程模型与不变量】64 工作线程与 1 Checkpoint 线程并发施压；胶囊模式 finalDropped==0 且磁盘账本校验和 100% 匹配。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 server-source/build.py，传入 --compare-baseline 可同时测三引擎基线。
package org.jfzr.loadlab;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.redteam.guards.L099_SqliteBatchBackpressureGuard;
import org.jfzr.redteam.guards.L099_SqliteRetryTxGuard;
import org.jfzr.redteam.guards.L099_WalCheckpointWatchdogGuard;

public final class SqliteLockContentionWalBenchmark {
  private static final int THREADS = 64;
  private static final int WRITES_PER_THREAD = 320; // 64 * 320 = 20,480 writes (>= 20,000)
  private static final int READS_PER_THREAD = 1280; // 64 * 1280 = 81,920 reads (>= 80,000)
  private static final int ACCOUNT_COUNT = 256;
  private static final long INITIAL_BALANCE = 1_000_000L;

  public enum WorkloadMode {
    MODE_A, // 80% character/inventory/ranking reads + 20% ledger/save writes
    MODE_B  // 50/50 burst trade settlement + batch write flood + concurrent verification reads
  }

  public record BenchmarkReport(
      String engineLabel,
      WorkloadMode mode,
      int threads,
      long writesCompleted,
      long readsCompleted,
      long elapsedMs,
      double writeP50Ms,
      double writeP95Ms,
      double writeP99Ms,
      double writeMaxMs,
      long walPeakPages,
      long checkpointCount,
      double checkpointP99Ms,
      double checkpointMaxMs,
      long rawBusyHits,
      double rawBusyRate,
      long batchSplits,
      long backpressureWaits,
      long finalDropped,
      long expectedLedgerSum,
      long actualLedgerSum,
      boolean match) {
    void print() {
      System.out.printf(
          Locale.ROOT,
          "[L099-Bench][%s][%s] threads=%d writes=%d reads=%d elapsedMs=%d%n"
              + "  writeWaitMs: p50=%.2f p95=%.2f p99=%.2f max=%.2f%n"
              + "  walPeakPages=%d checkpoints=%d ckptP99Ms=%.2f ckptMaxMs=%.2f%n"
              + "  rawBusyHits=%d rawBusyRate=%.4f%% batchSplits=%d backpressureWaits=%d%n"
              + "  finalDropped=%d expectedLedgerSum=%d actualLedgerSum=%d match=%s%n",
          engineLabel,
          mode,
          threads,
          writesCompleted,
          readsCompleted,
          elapsedMs,
          writeP50Ms,
          writeP95Ms,
          writeP99Ms,
          writeMaxMs,
          walPeakPages,
          checkpointCount,
          checkpointP99Ms,
          checkpointMaxMs,
          rawBusyHits,
          rawBusyRate * 100.0,
          batchSplits,
          backpressureWaits,
          finalDropped,
          expectedLedgerSum,
          actualLedgerSum,
          match);
    }
  }

  private SqliteLockContentionWalBenchmark() {}

  public static void main(String[] args) throws Exception {
    boolean compareBaseline = Arrays.asList(args).contains("--compare-baseline");
    boolean productionMix = Arrays.asList(args).contains("--production-mix");
    Path workDir = Files.createTempDirectory("l099-wal-bench-");
    try {
      if (compareBaseline) {
        BenchmarkReport baseA = runBaselineThreeEngines(workDir, WorkloadMode.MODE_A);
        baseA.print();
        BenchmarkReport baseB = runBaselineThreeEngines(workDir, WorkloadMode.MODE_B);
        baseB.print();
      }

      BenchmarkReport capA = runCapsuleBenchmark(workDir, WorkloadMode.MODE_A);
      capA.print();
      verifyCapsuleInvariants(capA);

      BenchmarkReport capB = runCapsuleBenchmark(workDir, WorkloadMode.MODE_B);
      capB.print();
      verifyCapsuleInvariants(capB);

      if (productionMix) {
        BenchmarkReport prodA = runProductionMixBenchmark(workDir, WorkloadMode.MODE_A);
        prodA.print();
        verifyCapsuleInvariants(prodA);

        BenchmarkReport prodB = runProductionMixBenchmark(workDir, WorkloadMode.MODE_B);
        prodB.print();
        verifyCapsuleInvariants(prodB);
      }

      System.out.println("L099_WAL_BENCHMARK_PASS");
    } finally {
      deleteTree(workDir);
    }
  }

  private static void verifyCapsuleInvariants(BenchmarkReport r) {
    if (r.writesCompleted() < 20_000L || r.readsCompleted() < 80_000L) {
      throw new AssertionError(
          "Insufficient ops in " + r.mode() + ": writes=" + r.writesCompleted()
              + ", reads=" + r.readsCompleted());
    }
    if (r.finalDropped() != 0L) {
      throw new AssertionError("Capsule dropped writes in " + r.mode() + ": " + r.finalDropped());
    }
    if (!r.match()) {
      throw new AssertionError(
          "Ledger checksum mismatch in " + r.mode() + ": expected=" + r.expectedLedgerSum()
              + ", actual=" + r.actualLedgerSum());
    }
  }

  private static BenchmarkReport runCapsuleBenchmark(Path workDir, WorkloadMode mode)
      throws Exception {
    Path dbPath = workDir.resolve("capsule-" + mode.name().toLowerCase(Locale.ROOT) + ".db");
    L099_SqliteBatchBackpressureGuard.Config cfg =
        new L099_SqliteBatchBackpressureGuard.Config(2048, 5, 6, 128, 15_000L, 12, 10L, 300L);
    try (Database db = new Database(dbPath.toString());
        L099_SqliteBatchBackpressureGuard guard =
            L099_SqliteBatchBackpressureGuard.open(db, cfg)) {
      guard.write(true, SqliteLockContentionWalBenchmark::initBenchmarkSchema);
      return executeWorkload(
          "CAPSULE",
          mode,
          db,
          dbPath,
          (threadId, job) -> guard.write(false, job),
          (threadId, job) -> guard.read(job),
          guard::busyRetries,
          guard::batchSplits,
          guard::backpressureWaits);
    }
  }

  private static BenchmarkReport runProductionMixBenchmark(Path workDir, WorkloadMode mode)
      throws Exception {
    Path dbPath = workDir.resolve("prodmix-" + mode.name().toLowerCase(Locale.ROOT) + ".db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      ensureCharacterInventoryTable(db);
      SqliteWriteBatchEngine shared = L099_SqliteBatchBackpressureGuard.sharedEngineFor(db, 5, 4);
      L099_WalCheckpointWatchdogGuard watchdog =
          L099_WalCheckpointWatchdogGuard.startDefaultIfEnabled(db);
      try {
        shared.write(true, SqliteLockContentionWalBenchmark::initBenchmarkSchema);
        AccountDao accountDao = new AccountDao(db);
        CharacterDao charDao = new CharacterDao(db);
        InventoryDao invDao = new InventoryDao(db);
        long[] charIds = seedProductionAccountsAndChars(accountDao, charDao);
        AtomicLong seq = new AtomicLong();
        return executeWorkload(
            "PROD_MIX",
            mode,
            db,
            dbPath,
            (threadId, job) -> runProdMixWrite(db, shared, charDao, invDao, charIds, seq, job),
            (threadId, job) -> shared.read(job),
            shared::errors,
            () -> 0L,
            () -> 0L);
      } finally {
        if (watchdog != null) {
          watchdog.close();
        }
        L099_SqliteBatchBackpressureGuard.releaseSharedEngine(db);
      }
    }
  }

  private static void ensureCharacterInventoryTable(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,"
              + "slot_key INTEGER NOT NULL,"
              + "slot_index INTEGER NOT NULL,"
              + "item_serial INTEGER NOT NULL,"
              + "item_serial_hi INTEGER DEFAULT 0,"
              + "item_id TEXT NOT NULL,"
              + "item_row_id INTEGER DEFAULT 0,"
              + "grade TEXT DEFAULT 'LOW',"
              + "durability REAL DEFAULT 100,"
              + "stack_count INTEGER DEFAULT 1,"
              + "equipped INTEGER DEFAULT 0,"
              + "enhance_level INTEGER NOT NULL DEFAULT 0,"
              + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,"
              + "option_choice TEXT,"
              + "expire_time TEXT,"
              + "tab INTEGER NOT NULL DEFAULT 0)");
    }
  }

  private static long[] seedProductionAccountsAndChars(
      AccountDao accountDao, CharacterDao charDao) {
    long[] charIds = new long[THREADS];
    for (int i = 0; i < THREADS; i++) {
      long accId = accountDao.findOrCreate("bench_prod_acc_" + i, "").id();
      CharacterDao.Character ch = charDao.create(accId, 0, "BenchHero_" + i, 1);
      charIds[i] = ch.id();
    }
    return charIds;
  }

  private static Long runProdMixWrite(
      Database db,
      SqliteWriteBatchEngine shared,
      CharacterDao charDao,
      InventoryDao invDao,
      long[] charIds,
      AtomicLong seq,
      SqliteWriteBatchEngine.Job<Long> job)
      throws Exception {
    long n = seq.getAndIncrement();
    if (n % 20 == 0) {
      long charId = charIds[(int) (n % charIds.length)];
      invDao.put(charId, 0, n + 1L, 0L, "BenchBlade_" + n, 100L, "EPIC", 100.0, 1);
      return L099_SqliteRetryTxGuard.runWriteWithRetry(
          db,
          conn -> {
            try {
              return job.run(conn);
            } catch (SQLException sqlEx) {
              throw sqlEx;
            } catch (Exception ex) {
              throw new SQLException(ex);
            }
          });
    }
    if (n % 20 == 1) {
      long charId = charIds[(int) (n % charIds.length)];
      charDao.updateGender(charId, (int) (n % 2));
      return shared.write(false, job);
    }
    return shared.write(false, job);
  }

  private static BenchmarkReport runBaselineThreeEngines(Path workDir, WorkloadMode mode)
      throws Exception {
    Path dbPath = workDir.resolve("baseline3-" + mode.name().toLowerCase(Locale.ROOT) + ".db");
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine laneEngine = new SqliteWriteBatchEngine(db, 5, 2);
        SqliteWriteBatchEngine adminEngine = new SqliteWriteBatchEngine(db, 8, 3);
        SqliteWriteBatchEngine p12Engine = new SqliteWriteBatchEngine(db, 5, 2)) {
      SqliteWriteBatchEngine[] engines = {laneEngine, adminEngine, p12Engine};
      laneEngine.write(true, SqliteLockContentionWalBenchmark::initBenchmarkSchema);
      return executeWorkload(
          "BASELINE_3ENGINES",
          mode,
          db,
          dbPath,
          (threadId, job) -> engines[threadId % engines.length].write(false, job),
          (threadId, job) -> engines[threadId % engines.length].read(job),
          () -> laneEngine.errors() + adminEngine.errors() + p12Engine.errors(),
          () -> 0L,
          () -> 0L);
    }
  }

  @FunctionalInterface
  private interface RoutedExec {
    Long run(int threadId, SqliteWriteBatchEngine.Job<Long> job) throws Exception;
  }

  @FunctionalInterface
  private interface LongMetric {
    long get();
  }

  private static BenchmarkReport executeWorkload(
      String engineLabel,
      WorkloadMode mode,
      Database db,
      Path dbPath,
      RoutedExec writer,
      RoutedExec reader,
      LongMetric busyMetric,
      LongMetric splitMetric,
      LongMetric backpressureMetric)
      throws Exception {
    int totalExpectedWrites = THREADS * WRITES_PER_THREAD;
    long[] writeLatenciesNs = new long[totalExpectedWrites];
    LongAdder writesDone = new LongAdder();
    LongAdder readsDone = new LongAdder();
    LongAdder dropped = new LongAdder();
    LongAdder expectedDelta = new LongAdder();
    LongAdder directBusy = new LongAdder();

    AtomicBoolean running = new AtomicBoolean(true);
    CheckpointStats ckpt = startCheckpointThread(db, dbPath, running);

    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CountDownLatch startGate = new CountDownLatch(1);
    CountDownLatch doneGate = new CountDownLatch(THREADS);

    long startNs = System.nanoTime();
    for (int t = 0; t < THREADS; t++) {
      final int threadId = t;
      pool.submit(
          () -> {
            try {
              startGate.await();
              runWorker(
                  threadId,
                  mode,
                  writer,
                  reader,
                  writeLatenciesNs,
                  writesDone,
                  readsDone,
                  dropped,
                  expectedDelta,
                  directBusy);
            } catch (Exception ignored) {
              dropped.increment();
            } finally {
              doneGate.countDown();
            }
          });
    }
    startGate.countDown();
    doneGate.await(180, TimeUnit.SECONDS);
    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);

    running.set(false);
    ckpt.thread.join(5000L);
    pool.shutdown();
    pool.awaitTermination(10, TimeUnit.SECONDS);

    long actualSum = readActualLedgerSum(db);
    long expectedSum = ACCOUNT_COUNT * INITIAL_BALANCE + expectedDelta.sum();
    long rawBusyHits = busyMetric.get() + directBusy.sum();
    double rawBusyRate =
        totalExpectedWrites == 0 ? 0.0 : (double) rawBusyHits / (double) totalExpectedWrites;

    Arrays.sort(writeLatenciesNs);
    long[] ckptSamples = ckpt.snapshotLatenciesNs();

    return new BenchmarkReport(
        engineLabel,
        mode,
        THREADS,
        writesDone.sum(),
        readsDone.sum(),
        elapsedMs,
        percentileMs(writeLatenciesNs, 0.50),
        percentileMs(writeLatenciesNs, 0.95),
        percentileMs(writeLatenciesNs, 0.99),
        percentileMs(writeLatenciesNs, 1.00),
        ckpt.walPeakPages.get(),
        ckptSamples.length,
        percentileMs(ckptSamples, 0.99),
        percentileMs(ckptSamples, 1.00),
        rawBusyHits,
        rawBusyRate,
        splitMetric.get(),
        backpressureMetric.get(),
        dropped.sum(),
        expectedSum,
        actualSum,
        expectedSum == actualSum);
  }

  private static void runWorker(
      int threadId,
      WorkloadMode mode,
      RoutedExec writer,
      RoutedExec reader,
      long[] writeLatenciesNs,
      LongAdder writesDone,
      LongAdder readsDone,
      LongAdder dropped,
      LongAdder expectedDelta,
      LongAdder directBusy) {
    ThreadLocalRandom rng = ThreadLocalRandom.current();
    int baseIndex = threadId * WRITES_PER_THREAD;

    if (mode == WorkloadMode.MODE_A) {
      // 80% read / 20% write interleaved (4 reads per 1 write).
      for (int w = 0; w < WRITES_PER_THREAD; w++) {
        for (int r = 0; r < 4; r++) {
          executeRead(threadId, reader, rng, readsDone);
        }
        executeWrite(
            threadId, w, false, writer, rng, writeLatenciesNs, baseIndex + w,
            writesDone, dropped, expectedDelta, directBusy);
      }
      return;
    }

    // MODE_B: 50/50 burst trade settlement + batch write flood, followed by verification reads.
    for (int w = 0; w < WRITES_PER_THREAD; w++) {
      boolean isTrade = (w & 1) == 0;
      executeWrite(
          threadId, w, isTrade, writer, rng, writeLatenciesNs, baseIndex + w,
          writesDone, dropped, expectedDelta, directBusy);
      executeRead(threadId, reader, rng, readsDone);
    }
    int remainingReads = READS_PER_THREAD - WRITES_PER_THREAD;
    for (int r = 0; r < remainingReads; r++) {
      executeRead(threadId, reader, rng, readsDone);
    }
  }

  private static void executeWrite(
      int threadId,
      int seq,
      boolean tradeSettlement,
      RoutedExec writer,
      ThreadLocalRandom rng,
      long[] latenciesNs,
      int slot,
      LongAdder writesDone,
      LongAdder dropped,
      LongAdder expectedDelta,
      LongAdder directBusy) {
    int fromId = (threadId * 3 + seq) % ACCOUNT_COUNT + 1;
    int toId = (fromId % ACCOUNT_COUNT) + 1;
    long delta = rng.nextInt(1, 50);
    long t0 = System.nanoTime();
    try {
      writer.run(
          threadId,
          conn -> {
            if (tradeSettlement) {
              applyTradeSettlement(conn, fromId, toId, delta);
            } else {
              applyLedgerDeposit(conn, fromId, delta);
            }
            return 0L;
          });
      latenciesNs[slot] = System.nanoTime() - t0;
      writesDone.increment();
      expectedDelta.add(delta);
    } catch (Exception failure) {
      latenciesNs[slot] = System.nanoTime() - t0;
      dropped.increment();
      if (L099_SqliteBatchBackpressureGuard.isBusyOrLocked(failure)) {
        directBusy.increment();
      }
    }
  }

  private static void executeRead(
      int threadId, RoutedExec reader, ThreadLocalRandom rng, LongAdder readsDone) {
    int kind = rng.nextInt(3);
    int charId = rng.nextInt(1, ACCOUNT_COUNT + 1);
    try {
      reader.run(
          threadId,
          conn -> {
            if (kind == 0) {
              try (PreparedStatement ps =
                  conn.prepareStatement("SELECT gold, level FROM bench_character WHERE id=?")) {
                ps.setInt(1, charId);
                try (ResultSet rs = ps.executeQuery()) {
                  return rs.next() ? rs.getLong(1) : 0L;
                }
              }
            } else if (kind == 1) {
              try (PreparedStatement ps =
                  conn.prepareStatement(
                      "SELECT COALESCE(SUM(qty), 0) FROM bench_inventory WHERE char_id=?")) {
                ps.setInt(1, charId);
                try (ResultSet rs = ps.executeQuery()) {
                  return rs.next() ? rs.getLong(1) : 0L;
                }
              }
            } else {
              try (Statement st = conn.createStatement();
                  ResultSet rs =
                      st.executeQuery(
                          "SELECT id, gold FROM bench_character ORDER BY gold DESC LIMIT 5")) {
                long top = 0L;
                while (rs.next()) {
                  top += rs.getLong(2);
                }
                return top;
              }
            }
          });
      readsDone.increment();
    } catch (Exception ignored) {
      // Read errors are reflected by lower readsCompleted.
    }
  }

  private static void applyTradeSettlement(Connection conn, int fromId, int toId, long bonus)
      throws SQLException {
    try (PreparedStatement debit =
            conn.prepareStatement("UPDATE bench_character SET gold = gold - 10 WHERE id=?");
        PreparedStatement credit =
            conn.prepareStatement("UPDATE bench_character SET gold = gold + 10 + ? WHERE id=?");
        PreparedStatement logRow =
            conn.prepareStatement(
                "INSERT INTO bench_ledger(char_id, delta, kind) VALUES(?, ?, 'TRADE')")) {
      debit.setInt(1, fromId);
      debit.executeUpdate();
      credit.setLong(1, bonus);
      credit.setInt(2, toId);
      credit.executeUpdate();
      logRow.setInt(1, toId);
      logRow.setLong(2, bonus);
      logRow.executeUpdate();
    }
  }

  private static void applyLedgerDeposit(Connection conn, int charId, long delta)
      throws SQLException {
    try (PreparedStatement update =
            conn.prepareStatement("UPDATE bench_character SET gold = gold + ? WHERE id=?");
        PreparedStatement logRow =
            conn.prepareStatement(
                "INSERT INTO bench_ledger(char_id, delta, kind) VALUES(?, ?, 'SAVE')")) {
      update.setLong(1, delta);
      update.setInt(2, charId);
      update.executeUpdate();
      logRow.setInt(1, charId);
      logRow.setLong(2, delta);
      logRow.executeUpdate();
    }
  }

  private static Integer initBenchmarkSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS bench_character("
              + "id INTEGER PRIMARY KEY, level INTEGER NOT NULL, gold INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS bench_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, char_id INTEGER NOT NULL, qty INTEGER NOT NULL)");
      st.execute(
          "CREATE INDEX IF NOT EXISTS idx_bench_inv_char ON bench_inventory(char_id)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS bench_ledger("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, char_id INTEGER NOT NULL, "
              + "delta INTEGER NOT NULL, kind TEXT NOT NULL)");
    }
    try (PreparedStatement insChar =
            conn.prepareStatement("INSERT INTO bench_character(id, level, gold) VALUES(?, ?, ?)");
        PreparedStatement insInv =
            conn.prepareStatement("INSERT INTO bench_inventory(char_id, qty) VALUES(?, ?)")) {
      for (int i = 1; i <= ACCOUNT_COUNT; i++) {
        insChar.setInt(1, i);
        insChar.setInt(2, 60 + (i % 10));
        insChar.setLong(3, INITIAL_BALANCE);
        insChar.addBatch();
        insInv.setInt(1, i);
        insInv.setInt(2, 5 + (i % 7));
        insInv.addBatch();
      }
      insChar.executeBatch();
      insInv.executeBatch();
    }
    return ACCOUNT_COUNT;
  }

  private static long readActualLedgerSum(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT COALESCE(SUM(gold), 0) FROM bench_character")) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static final class CheckpointStats {
    final AtomicLong walPeakPages = new AtomicLong();
    final long[] samplesNs = new long[4096];
    int count;
    Thread thread;

    synchronized void record(long latencyNs, long walPages) {
      walPeakPages.accumulateAndGet(walPages, Math::max);
      if (count < samplesNs.length) {
        samplesNs[count++] = latencyNs;
      }
    }

    synchronized long[] snapshotLatenciesNs() {
      long[] copy = Arrays.copyOf(samplesNs, count);
      Arrays.sort(copy);
      return copy;
    }
  }

  private static CheckpointStats startCheckpointThread(
      Database db, Path dbPath, AtomicBoolean running) {
    CheckpointStats stats = new CheckpointStats();
    Path walPath = Path.of(dbPath.toString() + "-wal");
    stats.thread =
        Thread.ofPlatform()
            .name("l099-wal-checkpointer")
            .daemon(true)
            .start(
                () -> {
                  int cycle = 0;
                  try (Connection conn = db.open();
                      Statement st = conn.createStatement()) {
                    st.execute("PRAGMA busy_timeout=50");
                    while (running.get()) {
                      Thread.sleep(120L);
                      cycle++;
                      String mode = (cycle % 4 == 0) ? "RESTART" : "PASSIVE";
                      long t0 = System.nanoTime();
                      long logPages = 0L;
                      try (ResultSet rs = st.executeQuery("PRAGMA wal_checkpoint(" + mode + ")")) {
                        if (rs.next()) {
                          logPages = rs.getLong(2);
                        }
                      } catch (SQLException ignored) {
                        // Checkpoint contention is expected under heavy write load.
                      }
                      long elapsedNs = System.nanoTime() - t0;
                      long filePages =
                          Files.exists(walPath) ? Math.max(0L, Files.size(walPath) / 4096L) : 0L;
                      stats.record(elapsedNs, Math.max(logPages, filePages));
                    }
                  } catch (Exception ignored) {
                    // Best-effort background checkpointer shutdown.
                  }
                });
    return stats;
  }

  private static double percentileMs(long[] sortedNs, double quantile) {
    if (sortedNs.length == 0) {
      return 0.0;
    }
    int idx = (int) Math.ceil(quantile * sortedNs.length) - 1;
    idx = Math.max(0, Math.min(idx, sortedNs.length - 1));
    return sortedNs[idx] / 1_000_000.0;
  }

  private static void deleteTree(Path dir) {
    try (var walk = Files.walk(dir)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    } catch (Exception ignored) {
      // Temp directory cleanup best-effort.
    }
  }
}
