// 【模块职责】并发复现 WAL 异步批写未刷盘导致的顶号陈旧读，并验证 L090_SaveFlushBarrierGuard 32 线程并发零陈旧读与单飞行合并。
// 【上游入口与下游输出】独立临时 SQLite 库上驱动 SqliteWriteBatchEngine、P12WaveStateDao 与 L090_SaveFlushBarrierGuard，不触碰真实存档。
// 【线程模型与不变量】32 并发线程同步起跑；对照组必须复现陈旧读，受保护组必须 0 陈旧读、0 超时、0 死锁且触发单飞行合并。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L090_SaveFlushBarrierGuard 或 SqliteWriteBatchEngine 批写窗口后运行本类 main。
package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L090_SaveFlushBarrierGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L090_WalFlushBarrierRaceTest {
  private static final int CONCURRENT_THREADS = 32;
  private static final int CONTROL_ROUNDS = 10;
  // SqliteWriteBatchEngine enforces batch window in [5, 15]ms; use max 15ms window.
  private static final int MAX_ENGINE_WINDOW_MS = 15;
  private static final int AUDIT_OPCODE_C2S = 0x1001;
  private static final int AUDIT_OPCODE_S2C = 0x2001;
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private L090_WalFlushBarrierRaceTest() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    CHECKS.incrementAndGet();
  }

  private static int readHitCountDirect(Database db, int characterId, int opcode) throws Exception {
    String sql =
        "SELECT hit_count FROM p12_wave_audit_log WHERE character_id = ? AND c2s_opcode = ?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, opcode);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int runUnflushedControlGroup(Database db, P12WaveStateDao dao) throws Exception {
    int charId = 1001;
    dao.recordHit(charId, 1, "control", AUDIT_OPCODE_C2S, AUDIT_OPCODE_S2C, 16);
    dao.flush();
    int baseline = readHitCountDirect(db, charId, AUDIT_OPCODE_C2S);
    check(baseline == 1, "control baseline hit_count must be 1, got " + baseline);

    int staleReads = 0;
    for (int round = 1; round <= CONTROL_ROUNDS; round++) {
      int expected = round + 1;
      dao.recordHit(charId, 1, "control", AUDIT_OPCODE_C2S, AUDIT_OPCODE_S2C, 16);
      int observed = readHitCountDirect(db, charId, AUDIT_OPCODE_C2S);
      if (observed < expected) {
        staleReads++;
      }
      dao.flush();
      int afterFlush = readHitCountDirect(db, charId, AUDIT_OPCODE_C2S);
      check(afterFlush == expected, "after flush hit_count must be " + expected);
    }
    return staleReads;
  }

  private static void runGuardedTakeoverStorm(Database db, P12WaveStateDao dao) throws Exception {
    L090_SaveFlushBarrierGuard.resetMetricsForTest();
    for (int i = 0; i < CONCURRENT_THREADS; i++) {
      dao.recordHit(2000 + i, 1, "storm", AUDIT_OPCODE_C2S, AUDIT_OPCODE_S2C, 24);
    }
    dao.flush();

    CyclicBarrier writeDoneBarrier = new CyclicBarrier(CONCURRENT_THREADS);
    AtomicInteger staleReads = new AtomicInteger();
    AtomicInteger timedOutCount = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT_THREADS);
    try {
      List<Future<?>> futures = new ArrayList<>(CONCURRENT_THREADS);
      for (int i = 0; i < CONCURRENT_THREADS; i++) {
        final int charId = 2000 + i;
        futures.add(
            pool.submit(
                () -> {
                  try {
                    dao.recordHit(charId, 1, "storm", AUDIT_OPCODE_C2S, AUDIT_OPCODE_S2C, 32);
                    writeDoneBarrier.await(5, TimeUnit.SECONDS);
                    var result =
                        L090_SaveFlushBarrierGuard.flushBeforeHandoff(
                            db, dao, "takeover", 2_000L);
                    if (result.timedOut() || !result.flushed() || result.error() != null) {
                      timedOutCount.incrementAndGet();
                    }
                    int observed = readHitCountDirect(db, charId, AUDIT_OPCODE_C2S);
                    if (observed != 2) {
                      staleReads.incrementAndGet();
                    }
                  } catch (Exception ex) {
                    throw new RuntimeException(ex);
                  }
                }));
      }
      for (Future<?> future : futures) {
        future.get(10, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }

    check(staleReads.get() == 0, "guarded 32-thread takeover must have 0 stale reads, got " + staleReads.get());
    check(timedOutCount.get() == 0, "guarded 32-thread takeover must have 0 timeouts/errors");
    check(
        L090_SaveFlushBarrierGuard.totalRequests() == CONCURRENT_THREADS,
        "totalRequests must equal 32");
    check(
        L090_SaveFlushBarrierGuard.coalescedRequests() > 0,
        "32-thread simultaneous flush storm must coalesce concurrent requests");
    check(
        L090_SaveFlushBarrierGuard.executedFlushes() < CONCURRENT_THREADS,
        "single-flight coalescing must execute fewer flushes than 32, executed="
            + L090_SaveFlushBarrierGuard.executedFlushes());
  }

  private static void runSharedRouterAndRollbackCheck(Database db) throws Exception {
    L090_SaveFlushBarrierGuard.resetMetricsForTest();
    Session session = new Session("l090-shared-test", null, Stage.GAME);
    session.characterId(3001);
    session.account("L090Hero");
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, session, new Packet(0x841D, new byte[0]), sink::add);

    var handoff = L090_SaveFlushBarrierGuard.flushBeforeHandoff(db, "disconnect", 1_000L);
    check(handoff.flushed() && !handoff.timedOut(), "shared router handoff flush must succeed");

    var snapshot = L090_SaveFlushBarrierGuard.flushBeforeSnapshot(db);
    check(snapshot.flushed() && !snapshot.timedOut(), "flushBeforeSnapshot must succeed");

    System.setProperty(L090_SaveFlushBarrierGuard.FLAG_KEY, "false");
    try {
      var skipped = L090_SaveFlushBarrierGuard.flushBeforeHandoff(db, "takeover", 500L);
      check(skipped.skipped() && !skipped.flushed(), "rollback flag=false must skip flush");
    } finally {
      System.clearProperty(L090_SaveFlushBarrierGuard.FLAG_KEY);
    }

    CountDownLatch blockLatch = new CountDownLatch(1);
    try {
      var timedOut =
          L090_SaveFlushBarrierGuard.flushWithAction(
              db,
              () -> {
                try {
                  blockLatch.await(2, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                }
              },
              "timeout-probe",
              25L);
      check(timedOut.timedOut() && !timedOut.flushed(), "bounded timeout must trigger cleanly");
      check(L090_SaveFlushBarrierGuard.timeoutCount() >= 1, "timeoutCount must increment");
    } finally {
      blockLatch.countDown();
    }
  }

  private static void deleteTree(Path dir) {
    try (var stream = Files.walk(dir)) {
      stream
          .sorted((a, b) -> b.compareTo(a))
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ex) {
                  System.err.println("Temp cleanup skipped " + path + ": " + ex.getMessage());
                }
              });
    } catch (Exception ex) {
      System.err.println("Temp cleanup walk skipped " + dir + ": " + ex.getMessage());
    }
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l090-wal-flush-race-");
    Path dbPath = tmpDir.resolve("l090_race.sqlite");
    Database db = new Database(dbPath.toString());
    SqliteWriteBatchEngine engine = null;
    try {
      engine = new SqliteWriteBatchEngine(db, MAX_ENGINE_WINDOW_MS, 2);
      P12WaveStateDao dao = new P12WaveStateDao(db, engine);

      int controlStaleReads = runUnflushedControlGroup(db, dao);
      check(
          controlStaleReads > 0,
          "unflushed control group must reproduce stale reads > 0, got " + controlStaleReads);

      runGuardedTakeoverStorm(db, dao);
      long stormExecuted = L090_SaveFlushBarrierGuard.executedFlushes();
      long stormCoalesced = L090_SaveFlushBarrierGuard.coalescedRequests();

      runSharedRouterAndRollbackCheck(db);

      System.out.printf(
          "PASS L090_WalFlushBarrierRaceTest checks=%d controlStaleReads=%d/%d "
              + "guardedStaleReads=0 stormExecutedFlushes=%d stormCoalesced=%d%n",
          CHECKS.get(), controlStaleReads, CONTROL_ROUNDS, stormExecuted, stormCoalesced);
    } finally {
      if (engine != null) {
        engine.close();
      }
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      deleteTree(tmpDir);
    }
  }
}
