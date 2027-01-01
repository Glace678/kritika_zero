// 【模块职责】在 32 线程顶号驱逐、异常断连与按 Path 在线热备混合风暴下，验证 L090_WalFlushWiringAdapterGuard 三路径零陈旧读与单飞行合并。
// 【上游入口与下游输出】在独立临时 SQLite 库与 SaveGuardianService 上驱动 SqliteWriteBatchEngine、P12WaveStateDao 与 L090_WalFlushWiringAdapterGuard。
// 【线程模型与不变量】32 线程同步起跑；对照组稳定复现陈旧读与快照缺写，受保护组三路径陈旧读与快照缺写均为 0 且触发单飞行合并。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L090_WalFlushWiringAdapterGuard 或 L090_SaveFlushBarrierGuard 后运行本类 main 验证。
package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.SaveGuardianService;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L090_SaveFlushBarrierGuard;
import org.jfzr.redteam.guards.L090_WalFlushWiringAdapterGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L090_WalFlushThreePathRaceTest {
  private static final int CONCURRENT_THREADS = 32;
  private static final int EVICTION_THREADS = 12;
  private static final int DISCONNECT_THREADS = 12;
  private static final int CONTROL_ROUNDS = 10;
  private static final int MAX_ENGINE_WINDOW_MS = 15;
  private static final int AUDIT_OPCODE_C2S = 0x1001;
  private static final int AUDIT_OPCODE_S2C = 0x2001;
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private L090_WalFlushThreePathRaceTest() {}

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

  private static int readHitCountFromSnapshot(
      Path manifest, Path tmpDir, int characterId, int opcode) throws Exception {
    Path guardDir = manifest.getParent();
    Path rebuilt = Files.createTempFile(tmpDir, "rebuilt-snap-", ".sqlite");
    try {
      try (var out = Files.newOutputStream(rebuilt)) {
        for (String chunkId : Files.readAllLines(manifest)) {
          out.write(Files.readAllBytes(guardDir.resolve(chunkId + ".blk")));
        }
      }
      String sql =
          "SELECT hit_count FROM p12_wave_audit_log WHERE character_id = ? AND c2s_opcode = ?";
      try (Connection conn =
              DriverManager.getConnection("jdbc:sqlite:" + rebuilt.toUri() + "?mode=ro");
          PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        ps.setInt(2, opcode);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getInt(1) : 0;
        }
      }
    } finally {
      Files.deleteIfExists(rebuilt);
    }
  }

  private static int[] runUnflushedControl(
      Database db, P12WaveStateDao dao, SaveGuardianService guardian, Path tmpDir)
      throws Exception {
    int charId = 4001;
    dao.recordHit(charId, 1, "control", AUDIT_OPCODE_C2S, AUDIT_OPCODE_S2C, 16);
    dao.flush();
    int staleReads = 0;
    int snapshotMisses = 0;
    for (int round = 1; round <= CONTROL_ROUNDS; round++) {
      int expected = round + 1;
      dao.recordHit(charId, 1, "control", AUDIT_OPCODE_C2S, AUDIT_OPCODE_S2C, 16);
      if (readHitCountDirect(db, charId, AUDIT_OPCODE_C2S) < expected) {
        staleReads++;
      }
      if (round == 1) {
        Path manifest = guardian.snapshot();
        if (readHitCountFromSnapshot(manifest, tmpDir, charId, AUDIT_OPCODE_C2S) < expected) {
          snapshotMisses++;
        }
      }
      dao.flush();
    }
    return new int[] {staleReads, snapshotMisses};
  }

  private static void runMixedThreePathStorm(
      Database db, P12WaveStateDao dao, SaveGuardianService guardian, Path dbPath, Path tmpDir)
      throws Exception {
    L090_SaveFlushBarrierGuard.resetMetricsForTest();
    L090_WalFlushWiringAdapterGuard.registerDatabase(dbPath, db);
    for (int i = 0; i < CONCURRENT_THREADS; i++) {
      dao.recordHit(5000 + i, 1, "storm", AUDIT_OPCODE_C2S, AUDIT_OPCODE_S2C, 24);
    }
    dao.flush();

    CyclicBarrier writeDoneBarrier = new CyclicBarrier(CONCURRENT_THREADS);
    AtomicInteger evictionStale = new AtomicInteger();
    AtomicInteger disconnectStale = new AtomicInteger();
    AtomicInteger snapshotMisses = new AtomicInteger();
    AtomicInteger flushErrors = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT_THREADS);
    try {
      List<Future<?>> futures = new ArrayList<>(CONCURRENT_THREADS);
      for (int i = 0; i < CONCURRENT_THREADS; i++) {
        final int idx = i;
        futures.add(
            pool.submit(
                () ->
                    runStormWorker(
                        idx,
                        db,
                        dao,
                        guardian,
                        dbPath,
                        tmpDir,
                        writeDoneBarrier,
                        evictionStale,
                        disconnectStale,
                        snapshotMisses,
                        flushErrors)));
      }
      for (Future<?> future : futures) {
        future.get(15, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }

    check(evictionStale.get() == 0, "eviction path stale reads must be 0, got " + evictionStale);
    check(
        disconnectStale.get() == 0,
        "disconnect path stale reads must be 0, got " + disconnectStale);
    check(
        snapshotMisses.get() == 0,
        "hot backup snapshot missing writes must be 0, got " + snapshotMisses);
    check(flushErrors.get() == 0, "storm flush errors/timeouts must be 0, got " + flushErrors);
    check(
        L090_SaveFlushBarrierGuard.totalRequests() == CONCURRENT_THREADS,
        "totalRequests must equal 32");
    check(
        L090_SaveFlushBarrierGuard.coalescedRequests() > 0,
        "32-thread mixed storm must trigger single-flight coalescing");
    check(
        L090_SaveFlushBarrierGuard.executedFlushes() < CONCURRENT_THREADS,
        "coalescing must execute fewer flushes than 32, executed="
            + L090_SaveFlushBarrierGuard.executedFlushes());
  }

  private static void runStormWorker(
      int idx,
      Database db,
      P12WaveStateDao dao,
      SaveGuardianService guardian,
      Path dbPath,
      Path tmpDir,
      CyclicBarrier writeDoneBarrier,
      AtomicInteger evictionStale,
      AtomicInteger disconnectStale,
      AtomicInteger snapshotMisses,
      AtomicInteger flushErrors) {
    try {
      int charId = 5000 + idx;
      dao.recordHit(charId, 1, "storm", AUDIT_OPCODE_C2S, AUDIT_OPCODE_S2C, 32);
      writeDoneBarrier.await(5, TimeUnit.SECONDS);
      if (idx < EVICTION_THREADS) {
        var res = L090_WalFlushWiringAdapterGuard.flushForEviction(db, dao);
        if (!res.flushed() || res.timedOut() || res.error() != null) {
          flushErrors.incrementAndGet();
        }
        if (readHitCountDirect(db, charId, AUDIT_OPCODE_C2S) != 2) {
          evictionStale.incrementAndGet();
        }
        return;
      }
      if (idx < EVICTION_THREADS + DISCONNECT_THREADS) {
        var res = L090_WalFlushWiringAdapterGuard.flushForDisconnect(db, dao);
        if (!res.flushed() || res.timedOut() || res.error() != null) {
          flushErrors.incrementAndGet();
        }
        if (readHitCountDirect(db, charId, AUDIT_OPCODE_C2S) != 2) {
          disconnectStale.incrementAndGet();
        }
        return;
      }
      var res = L090_WalFlushWiringAdapterGuard.flushBeforeSnapshotByPath(dbPath, dao);
      if (!res.flushed() || res.timedOut() || res.error() != null) {
        flushErrors.incrementAndGet();
      }
      Path manifest = guardian.snapshot();
      if (readHitCountFromSnapshot(manifest, tmpDir, charId, AUDIT_OPCODE_C2S) != 2) {
        snapshotMisses.incrementAndGet();
      }
    } catch (Exception ex) {
      throw new RuntimeException(ex);
    }
  }

  private static void runSharedRouterNormalizationAndGuardrails(Database db, Path dbPath)
      throws Exception {
    L090_WalFlushWiringAdapterGuard.resetForTest();
    L090_SaveFlushBarrierGuard.resetMetricsForTest();

    var miss = L090_WalFlushWiringAdapterGuard.flushBeforeSnapshotByPath(dbPath);
    check(miss.skipped() && !miss.flushed(), "unregistered path must skip cleanly");
    check(
        L090_WalFlushWiringAdapterGuard.unregisteredSnapshotMisses() == 1,
        "unregistered miss counter must increment");

    Path unnormalized = dbPath.getParent().resolve(".").resolve(dbPath.getFileName());
    L090_WalFlushWiringAdapterGuard.registerDatabase(unnormalized, db);
    check(
        L090_WalFlushWiringAdapterGuard.lookupDatabase(dbPath) == db,
        "normalized path lookup must resolve registered Database");
    check(L090_WalFlushWiringAdapterGuard.registeredCount() == 1, "registeredCount must be 1");

    Session session = new Session("l090-adapter-test", null, Stage.GAME);
    session.characterId(6001);
    session.account("L090AdapterHero");
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, session, new Packet(0x841D, new byte[0]), sink::add);

    var evictRes = L090_WalFlushWiringAdapterGuard.flushForEviction(db);
    check(evictRes.flushed() && !evictRes.timedOut(), "shared router eviction flush must succeed");

    var discRes = L090_WalFlushWiringAdapterGuard.flushForDisconnect(db);
    check(discRes.flushed() && !discRes.timedOut(), "shared router disconnect flush must succeed");

    var snapRes = L090_WalFlushWiringAdapterGuard.flushBeforeSnapshotByPath(dbPath);
    check(
        snapRes.flushed() && !snapRes.timedOut(),
        "shared router path-based snapshot flush must succeed");

    verifyRollbackSwitch(db, dbPath);

    L090_WalFlushWiringAdapterGuard.unregisterDatabase(dbPath);
    check(L090_WalFlushWiringAdapterGuard.lookupDatabase(dbPath) == null, "unregister must clear");
    check(L090_WalFlushWiringAdapterGuard.registeredCount() == 0, "registeredCount must be 0");
  }

  private static void verifyRollbackSwitch(Database db, Path dbPath) {
    System.setProperty(L090_SaveFlushBarrierGuard.FLAG_KEY, "false");
    try {
      var evictSkip = L090_WalFlushWiringAdapterGuard.flushForEviction(db);
      var discSkip = L090_WalFlushWiringAdapterGuard.flushForDisconnect(db);
      var snapSkip = L090_WalFlushWiringAdapterGuard.flushBeforeSnapshotByPath(dbPath);
      check(evictSkip.skipped() && !evictSkip.flushed(), "flag=false must skip eviction");
      check(discSkip.skipped() && !discSkip.flushed(), "flag=false must skip disconnect");
      check(snapSkip.skipped() && !snapSkip.flushed(), "flag=false must skip snapshotByPath");
    } finally {
      System.clearProperty(L090_SaveFlushBarrierGuard.FLAG_KEY);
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
    Path tmpDir = Files.createTempDirectory("l090-three-path-race-");
    Path dbPath = tmpDir.resolve("l090_three_path.sqlite");
    Database db = new Database(dbPath.toString());
    SqliteWriteBatchEngine engine = null;
    SaveGuardianService guardian = null;
    try {
      engine = new SqliteWriteBatchEngine(db, MAX_ENGINE_WINDOW_MS, 2);
      P12WaveStateDao dao = new P12WaveStateDao(db, engine);
      guardian = new SaveGuardianService(dbPath, 32);

      int[] control = runUnflushedControl(db, dao, guardian, tmpDir);
      check(
          control[0] > 0,
          "unflushed control group must reproduce stale reads > 0, got " + control[0]);

      runMixedThreePathStorm(db, dao, guardian, dbPath, tmpDir);
      long stormExecuted = L090_SaveFlushBarrierGuard.executedFlushes();
      long stormCoalesced = L090_SaveFlushBarrierGuard.coalescedRequests();

      runSharedRouterNormalizationAndGuardrails(db, dbPath);

      System.out.printf(
          "PASS L090_WalFlushThreePathRaceTest checks=%d controlStaleReads=%d/%d "
              + "controlSnapshotMisses=%d guardedStaleReads=0 guardedSnapshotMisses=0 "
              + "stormExecutedFlushes=%d stormCoalesced=%d%n",
          CHECKS.get(), control[0], CONTROL_ROUNDS, control[1], stormExecuted, stormCoalesced);
    } finally {
      L090_WalFlushWiringAdapterGuard.resetForTest();
      if (guardian != null) {
        guardian.close();
      }
      if (engine != null) {
        engine.close();
      }
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      deleteTree(tmpDir);
    }
  }
}
