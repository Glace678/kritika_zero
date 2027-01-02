/* 【模块职责】实弹压测 L096 200 并发副本掉落+结算写入对照、SAVEPOINT 单条故障隔离、幂等键防重、Schema/DAO 复用与优雅停机零残留。
 * 【上游入口与下游输出】独立运行 main 入口，使用真实 SQLite WAL 数据库文件对比 8 线程同步 WriteTxn 基线与 L096_LootSettlementAsyncWriteGuard 异步微批防线。
 * 【线程模型与不变量】仅使用临时目录 SQLite 库并在结束时清理，不触碰生产存档与既有源码；验证 EventLoop 入队 p99 <= 1ms、200/200 落库一致与停机残留=0。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整压测规模或故障注入时保持真实 WriteTxn 事务对照与完整落库核对。
 */

package org.jfzr.loadlab;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.MonsterLootDao;
import org.jfzr.feature.WriteTxn;
import org.jfzr.redteam.guards.L096_LootSettlementAsyncWriteGuard;
import org.jfzr.redteam.guards.L096_LootSettlementAsyncWriteGuard.IdempotencyKey;
import org.jfzr.redteam.guards.L096_LootSettlementAsyncWriteGuard.OpType;

public final class L096_LootSettlementAsyncWriteGuardTest {
  private static final int ROOM_COUNT = 200;
  private static final int EVENT_LOOP_THREADS = 8;
  private static final int FAULT_COUNT = 5;

  private L096_LootSettlementAsyncWriteGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l096-loot-async-guard-");
    try {
      verify200RoomConcurrentWriteBaselineVsGuard(tempDir);
      verifySavepointFailureIsolation(tempDir);
      verifyIdempotencyAndFifoOrdering(tempDir);
      verifySchemaMetadataCacheAndSharedLootDao(tempDir);
      verifyGracefulShutdownZeroResidue(tempDir);
      System.out.println("PASS L096_LootSettlementAsyncWriteGuardTest all scenarios passed");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verify200RoomConcurrentWriteBaselineVsGuard(Path tempDir) throws Exception {
    // 1. 基线：8 线程同步 WriteTxn + 每次 PRAGMA table_info 200 房间并发写
    Path baselineDbPath = tempDir.resolve("baseline_200.db");
    long[] baselineLatenciesNs = new long[ROOM_COUNT];
    long baselineWallMs;
    try (Database baselineDb = new Database(baselineDbPath.toString())) {
      initLootAndSettlementSchema(baselineDb, true, true);
      ExecutorService eventLoops = Executors.newFixedThreadPool(EVENT_LOOP_THREADS);
      CountDownLatch startGate = new CountDownLatch(1);
      CountDownLatch doneGate = new CountDownLatch(ROOM_COUNT);
      AtomicInteger baselineErrors = new AtomicInteger();
      try {
        for (int i = 0; i < ROOM_COUNT; i++) {
          final int roomIndex = i;
          eventLoops.submit(
              () -> {
                awaitQuietly(startGate);
                long t0 = System.nanoTime();
                try (Connection conn = baselineDb.open();
                    WriteTxn txn = WriteTxn.withFiveSecondWait(conn)) {
                  // 模拟原版 GroundLootPersistence 事务内重复 PRAGMA table_info
                  probeColumnUncached(conn, "monster_ground_loot", "run_serial");
                  probeColumnUncached(conn, "monster_ground_status", "source");
                  writeRoomLootAndSettlement(conn, roomIndex + 1L, "run-" + roomIndex, 1000 + roomIndex);
                  txn.commit();
                } catch (Throwable err) {
                  baselineErrors.incrementAndGet();
                } finally {
                  baselineLatenciesNs[roomIndex] = System.nanoTime() - t0;
                  doneGate.countDown();
                }
              });
        }
        long wallStart = System.nanoTime();
        startGate.countDown();
        require(doneGate.await(30, TimeUnit.SECONDS), "baseline 200-room write timed out");
        baselineWallMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - wallStart);
      } finally {
        shutdownExecutor(eventLoops);
      }
      require(baselineErrors.get() == 0, "baseline had errors: " + baselineErrors.get());
      require(countRows(baselineDb, "monster_ground_loot") == ROOM_COUNT, "baseline loot rows mismatch");
      require(countRows(baselineDb, "stage_settlement_probe") == ROOM_COUNT, "baseline settlement rows mismatch");
    }

    // 2. 防线胶囊：8 线程提交到单写者微批队列，完成后回投模拟 EventLoop
    Path guardDbPath = tempDir.resolve("guard_200.db");
    long[] enqueueLatenciesNs = new long[ROOM_COUNT];
    long guardWallMs;
    long totalBatches;
    try (Database guardDb = new Database(guardDbPath.toString());
        L096_LootSettlementAsyncWriteGuard guard =
            new L096_LootSettlementAsyncWriteGuard(guardDb, 32, 2L)) {
      initLootAndSettlementSchema(guardDb, true, true);
      ExecutorService eventLoops = Executors.newFixedThreadPool(EVENT_LOOP_THREADS);
      ExecutorService callbackLoop = Executors.newSingleThreadExecutor();
      CountDownLatch startGate = new CountDownLatch(1);
      CountDownLatch commitDoneGate = new CountDownLatch(ROOM_COUNT);
      AtomicInteger successCallbacks = new AtomicInteger();
      AtomicInteger errorCallbacks = new AtomicInteger();
      AtomicBoolean sawUncommittedInCallback = new AtomicBoolean(false);
      try {
        // 预热 8 条模拟 EventLoop 线程与同一 submitRoomWrite 调用点，消除首次 invokedynamic 链接与 JIT 抖动
        CountDownLatch warmupDone = new CountDownLatch(EVENT_LOOP_THREADS * 2);
        for (int t = 0; t < EVENT_LOOP_THREADS; t++) {
          final int threadId = t;
          eventLoops.submit(
              () -> {
                for (int w = 0; w < 2; w++) {
                  int warmupIdx = threadId * 2 + w;
                  submitRoomWrite(
                      guard,
                      guardDb,
                      callbackLoop,
                      99_000L + warmupIdx,
                      "warmup-" + warmupIdx,
                      90_000 + warmupIdx,
                      false,
                      sawUncommittedInCallback,
                      new AtomicInteger(),
                      new AtomicInteger(),
                      warmupDone);
                }
              });
        }
        require(warmupDone.await(5, TimeUnit.SECONDS), "warmup timed out");

        CountDownLatch workersReady = new CountDownLatch(EVENT_LOOP_THREADS);
        int roomsPerThread = ROOM_COUNT / EVENT_LOOP_THREADS;
        for (int t = 0; t < EVENT_LOOP_THREADS; t++) {
          final int threadId = t;
          eventLoops.submit(
              () -> {
                workersReady.countDown();
                awaitQuietly(startGate);
                int startRoom = threadId * roomsPerThread;
                int endRoom =
                    (threadId == EVENT_LOOP_THREADS - 1) ? ROOM_COUNT : startRoom + roomsPerThread;
                for (int roomIndex = startRoom; roomIndex < endRoom; roomIndex++) {
                  long t0 = System.nanoTime();
                  submitRoomWrite(
                      guard,
                      guardDb,
                      callbackLoop,
                      roomIndex + 1L,
                      "run-" + roomIndex,
                      1000 + roomIndex,
                      true,
                      sawUncommittedInCallback,
                      successCallbacks,
                      errorCallbacks,
                      commitDoneGate);
                  enqueueLatenciesNs[roomIndex] = System.nanoTime() - t0;
                }
              });
        }
        require(workersReady.await(5, TimeUnit.SECONDS), "event loop workers did not start");
        long wallStart = System.nanoTime();
        startGate.countDown();
        require(commitDoneGate.await(30, TimeUnit.SECONDS), "guarded 200-room commit timed out");
        guardWallMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - wallStart);
      } finally {
        shutdownExecutor(eventLoops);
        shutdownExecutor(callbackLoop);
      }

      totalBatches = guard.totalBatches();
      require(errorCallbacks.get() == 0, "guard had SQLITE_BUSY/write errors: " + errorCallbacks.get());
      require(successCallbacks.get() == ROOM_COUNT, "expected 200 success callbacks, got " + successCallbacks.get());
      require(!sawUncommittedInCallback.get(), "callback observed uncommitted data");
      require(countRows(guardDb, "monster_loot_death") == ROOM_COUNT, "expected 200 death receipts");
      require(countRows(guardDb, "monster_ground_loot") == ROOM_COUNT, "expected 200 ground loot rows");
      require(countRows(guardDb, "monster_ground_status") == ROOM_COUNT, "expected 200 ground status rows");
      require(countRows(guardDb, "stage_settlement_probe") == ROOM_COUNT, "expected 200 settlement rows");
      require(totalBatches < ROOM_COUNT, "micro-batching should coalesce 200 rooms into fewer batches: " + totalBatches);
      require(
          L096_LootSettlementAsyncWriteGuard.schemaProbeCount(guardDb) == 2,
          "PRAGMA table_info must only run once per table per Database (2 total), got "
              + L096_LootSettlementAsyncWriteGuard.schemaProbeCount(guardDb));
    }

    double baseP50 = percentileMs(baselineLatenciesNs, 0.50);
    double baseP99 = percentileMs(baselineLatenciesNs, 0.99);
    double baseMax = percentileMs(baselineLatenciesNs, 1.00);
    double guardP50 = percentileMs(enqueueLatenciesNs, 0.50);
    double guardP99 = percentileMs(enqueueLatenciesNs, 0.99);
    double guardMax = percentileMs(enqueueLatenciesNs, 1.00);

    System.out.printf(
        "[L096-BENCH] baseline(8-thread sync): p50=%.3fms p99=%.3fms max=%.3fms wall=%dms | "
            + "guard(async micro-batch): enqueue_p50=%.3fms enqueue_p99=%.3fms enqueue_max=%.3fms wall=%dms batches=%d%n",
        baseP50, baseP99, baseMax, baselineWallMs, guardP50, guardP99, guardMax, guardWallMs, totalBatches);

    require(guardP99 <= 1.0, String.format("EventLoop enqueue p99 must be <= 1.0ms, got %.3fms", guardP99));
    require(
        guardWallMs < baselineWallMs,
        String.format("Guard total wall (%dms) must be lower than 8-thread sync baseline (%dms)", guardWallMs, baselineWallMs));
  }

  private static void verifySavepointFailureIsolation(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("savepoint_isolation.db");
    try (Database db = new Database(dbPath.toString());
        L096_LootSettlementAsyncWriteGuard guard =
            new L096_LootSettlementAsyncWriteGuard(db, 32, 3L)) {
      initLootAndSettlementSchema(db, true, true);
      CountDownLatch done = new CountDownLatch(ROOM_COUNT);
      AtomicInteger succeeded = new AtomicInteger();
      AtomicInteger failed = new AtomicInteger();

      for (int i = 0; i < ROOM_COUNT; i++) {
        final int idx = i;
        final boolean injectFault = (idx % 40 == 0); // 0, 40, 80, 120, 160 -> 共 5 条故障
        guard.submit(
            new IdempotencyKey(idx + 1L, "sp-run-" + idx, OpType.SETTLEMENT_OPEN, 1L),
            conn -> {
              // 先插入合法的 death 记录，再在故障任务中触发约束冲突，验证 SAVEPOINT 连带回滚本任务的前置插入
              insertDeathReceipt(conn, idx + 1L, "sp-run-" + idx, 5000 + idx);
              if (injectFault) {
                // 重复插入同一主键触发 SQLITE_CONSTRAINT_PRIMARYKEY
                insertDeathReceipt(conn, idx + 1L, "sp-run-" + idx, 5000 + idx);
              }
              insertGroundLootAndStatus(conn, idx + 1L, "sp-run-" + idx, 5000 + idx);
              return idx;
            },
            null,
            ignored -> {
              succeeded.incrementAndGet();
              done.countDown();
            },
            err -> {
              failed.incrementAndGet();
              done.countDown();
            });
      }

      require(done.await(15, TimeUnit.SECONDS), "savepoint isolation test timed out");
      int expectedSuccess = ROOM_COUNT - FAULT_COUNT;
      require(succeeded.get() == expectedSuccess, "expected 195 successes, got " + succeeded.get());
      require(failed.get() == FAULT_COUNT, "expected 5 failures, got " + failed.get());
      require(guard.totalSavepointRollbacks() == FAULT_COUNT, "expected 5 savepoint rollbacks");
      require(countRows(db, "monster_loot_death") == expectedSuccess, "failed tasks must not leave partial death rows");
      require(countRows(db, "monster_ground_loot") == expectedSuccess, "expected 195 ground loot rows");
      require(countRows(db, "monster_ground_status") == expectedSuccess, "expected 195 ground status rows");
      System.out.printf(
          "[L096-SAVEPOINT] total=%d committed=%d isolated_failures=%d rollbacks=%d%n",
          ROOM_COUNT, succeeded.get(), failed.get(), guard.totalSavepointRollbacks());
    }
  }

  private static void verifyIdempotencyAndFifoOrdering(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("idempotency_fifo.db");
    try (Database db = new Database(dbPath.toString());
        L096_LootSettlementAsyncWriteGuard guard =
            new L096_LootSettlementAsyncWriteGuard(db, 16, 2L)) {
      initLootAndSettlementSchema(db, true, true);

      // 1. 幂等键防重
      IdempotencyKey dupKey = new IdempotencyKey(77L, "run-idem", OpType.SETTLEMENT_CLAIM, 1L);
      AtomicInteger execCount = new AtomicInteger();
      var first =
          guard.submit(
              dupKey,
              conn -> {
                execCount.incrementAndGet();
                writeRoomLootAndSettlement(conn, 77L, "run-idem", 7701);
                return "ok";
              },
              null,
              null,
              null);
      var duplicate =
          guard.submit(
              dupKey,
              conn -> {
                execCount.incrementAndGet();
                return "dup";
              },
              null,
              null,
              null);
      require(!first.deduplicated(), "first submission must not be deduplicated");
      require(duplicate.deduplicated(), "second submission with same key must be deduplicated");
      require("ok".equals(first.future().get(5, TimeUnit.SECONDS)), "first task must succeed");
      require(execCount.get() == 1, "duplicate key must execute SQL exactly once");
      require(guard.totalDeduplicated() == 1L, "totalDeduplicated must be 1");

      // 2. 失败任务释放幂等键，允许配合 L096_WaveAndSettlementGuard 重试成功
      IdempotencyKey retryKey = new IdempotencyKey(88L, "run-retry", OpType.SETTLEMENT_OPEN, 1L);
      var failedAttempt =
          guard.submit(
              retryKey,
              conn -> {
                throw new IllegalStateException("simulated transient failure");
              },
              null,
              null,
              null);
      boolean threw = false;
      try {
        failedAttempt.future().get(5, TimeUnit.SECONDS);
      } catch (Exception expected) {
        threw = true;
      }
      require(threw, "failed attempt must complete exceptionally");

      var retryAttempt =
          guard.submit(
              retryKey,
              conn -> {
                writeRoomLootAndSettlement(conn, 88L, "run-retry", 8801);
                return "recovered";
              },
              null,
              null,
              null);
      require(!retryAttempt.deduplicated(), "failed idempotency key must be released for retry");
      require("recovered".equals(retryAttempt.future().get(5, TimeUnit.SECONDS)), "retry must succeed");

      // 3. 同一 (characterId, runId) 顺序保序
      List<Integer> observedOrder = Collections.synchronizedList(new ArrayList<>());
      List<CompletableFuture<Integer>> futures = new ArrayList<>();
      for (int seq = 1; seq <= 20; seq++) {
        final int currentSeq = seq;
        futures.add(
            guard
                .submit(
                    new IdempotencyKey(99L, "run-fifo", OpType.LOOT_PICKUP, currentSeq),
                    conn -> {
                      observedOrder.add(currentSeq);
                      return currentSeq;
                    },
                    null,
                    null,
                    null)
                .future());
      }
      CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).get(5, TimeUnit.SECONDS);
      require(observedOrder.size() == 20, "expected 20 ordered ops");
      for (int i = 0; i < 20; i++) {
        require(observedOrder.get(i) == i + 1, "FIFO order violated at index " + i);
      }
    }
  }

  private static void verifySchemaMetadataCacheAndSharedLootDao(Path tempDir) throws Exception {
    // 完整 Schema 库
    Path fullDbPath = tempDir.resolve("schema_full.db");
    try (Database fullDb = new Database(fullDbPath.toString())) {
      initLootAndSettlementSchema(fullDb, true, true);
      try (Connection conn = fullDb.open()) {
        for (int i = 0; i < 200; i++) {
          require(
              L096_LootSettlementAsyncWriteGuard.hasRunSerialColumn(fullDb, conn),
              "full schema must report hasRunSerialColumn=true");
          require(
              L096_LootSettlementAsyncWriteGuard.hasStatusSourceColumn(fullDb, conn),
              "full schema must report hasStatusSourceColumn=true");
        }
      }
      require(
          L096_LootSettlementAsyncWriteGuard.schemaProbeCount(fullDb) == 2,
          "expected exactly 2 PRAGMA probes across 400 lookups");

      MonsterLootDao dao1 = L096_LootSettlementAsyncWriteGuard.sharedLootDao(fullDb);
      MonsterLootDao dao2 = L096_LootSettlementAsyncWriteGuard.sharedLootDao(fullDb);
      require(dao1 == dao2, "sharedLootDao must reuse the same MonsterLootDao instance per Database");
    }

    // 旧版缺列 Schema 库
    Path legacyDbPath = tempDir.resolve("schema_legacy.db");
    try (Database legacyDb = new Database(legacyDbPath.toString())) {
      initLootAndSettlementSchema(legacyDb, false, false);
      try (Connection conn = legacyDb.open()) {
        require(
            !L096_LootSettlementAsyncWriteGuard.hasRunSerialColumn(legacyDb, conn),
            "legacy schema must report hasRunSerialColumn=false");
        require(
            !L096_LootSettlementAsyncWriteGuard.hasStatusSourceColumn(legacyDb, conn),
            "legacy schema must report hasStatusSourceColumn=false");
      }
      require(
          L096_LootSettlementAsyncWriteGuard.schemaProbeCount(legacyDb) == 2,
          "legacy schema must probe each table once");
    }
  }

  private static void verifyGracefulShutdownZeroResidue(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("shutdown_zero_residue.db");
    try (Database db = new Database(dbPath.toString())) {
      initLootAndSettlementSchema(db, true, true);
      L096_LootSettlementAsyncWriteGuard guard =
          new L096_LootSettlementAsyncWriteGuard(db, 16, 2L);
      require(guard.activeWorkerCount() == 1, "activeWorkerCount must be 1 while running");

      int burst = 64;
      AtomicInteger committed = new AtomicInteger();
      for (int i = 0; i < burst; i++) {
        final int idx = i;
        guard.submit(
            new IdempotencyKey(idx + 1L, "shutdown-run-" + idx, OpType.LOOT_DRAIN, 1L),
            conn -> {
              writeRoomLootAndSettlement(conn, idx + 1L, "shutdown-run-" + idx, 9000 + idx);
              return idx;
            },
            null,
            ignored -> committed.incrementAndGet(),
            err -> {
              throw new AssertionError("unexpected shutdown drain error", err);
            });
      }

      guard.close();
      require(guard.isClosed(), "guard must be marked closed");
      require(guard.pendingCount() == 0, "pendingCount must be 0 after close(), got " + guard.pendingCount());
      require(
          guard.activeWorkerCount() == 0,
          "activeWorkerCount must be 0 after close(), got " + guard.activeWorkerCount());
      require(committed.get() == burst, "close() must drain all accepted tasks before stopping");
      require(countRows(db, "monster_ground_loot") == burst, "all 64 drained tasks must be persisted");

      boolean rejectedAfterClose = false;
      try {
        guard.submit(conn -> null, null, null, null);
      } catch (RejectedExecutionException expected) {
        rejectedAfterClose = true;
      }
      require(rejectedAfterClose, "submissions after close() must be rejected");
      System.out.printf(
          "[L096-SHUTDOWN] drained=%d pendingCount=%d activeWorkerCount=%d%n",
          committed.get(), guard.pendingCount(), guard.activeWorkerCount());
    }
  }

  private static void initLootAndSettlementSchema(
      Database db, boolean includeRunSerial, boolean includeStatusSource) throws SQLException {
    try (Connection conn = db.open();
        WriteTxn txn = WriteTxn.withFiveSecondWait(conn);
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS monster_loot_death("
              + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, sector_id TEXT NOT NULL,"
              + " npc_serial INTEGER NOT NULL, npc_id TEXT NOT NULL,"
              + " PRIMARY KEY(character_id, run_id, sector_id, npc_serial))");
      String runSerialCol = includeRunSerial ? "run_serial INTEGER," : "";
      st.execute(
          "CREATE TABLE IF NOT EXISTS monster_ground_loot("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " run_id TEXT NOT NULL, sector_id TEXT NOT NULL, npc_serial INTEGER NOT NULL,"
              + " ordinal INTEGER NOT NULL, "
              + runSerialCol
              + " item_id TEXT NOT NULL, quantity INTEGER NOT NULL, gold INTEGER NOT NULL,"
              + " grade TEXT NOT NULL, status_xml TEXT NOT NULL, x REAL NOT NULL, y REAL NOT NULL,"
              + " z REAL NOT NULL, npc_rank INTEGER NOT NULL, enhance_level INTEGER NOT NULL DEFAULT 0,"
              + " state TEXT NOT NULL DEFAULT 'GROUND')");
      String sourceCol =
          includeStatusSource ? ", source TEXT NOT NULL DEFAULT 'monster-loot'" : "";
      st.execute(
          "CREATE TABLE IF NOT EXISTS monster_ground_status("
              + "loot_id INTEGER NOT NULL REFERENCES monster_ground_loot(id) ON DELETE CASCADE,"
              + " status_key TEXT NOT NULL, value REAL NOT NULL"
              + sourceCol
              + ", PRIMARY KEY(loot_id, status_key))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_settlement_probe("
              + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, rank TEXT NOT NULL,"
              + " PRIMARY KEY(character_id, run_id))");
      txn.commit();
    }
  }

  private static void writeRoomLootAndSettlement(
      Connection conn, long characterId, String runId, int npcSerial) throws SQLException {
    insertDeathReceipt(conn, characterId, runId, npcSerial);
    insertGroundLootAndStatus(conn, characterId, runId, npcSerial);
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO stage_settlement_probe(character_id,run_id,rank) VALUES(?,?,?)")) {
      ps.setLong(1, characterId);
      ps.setString(2, runId);
      ps.setString(3, "S");
      ps.executeUpdate();
    }
  }

  private static void insertDeathReceipt(
      Connection conn, long characterId, String runId, int npcSerial) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("INSERT INTO monster_loot_death VALUES(?,?,?,?,?)")) {
      ps.setLong(1, characterId);
      ps.setString(2, runId);
      ps.setString(3, "SectorBoss");
      ps.setInt(4, npcSerial);
      ps.setString(5, "BossNpc");
      ps.executeUpdate();
    }
  }

  private static void insertGroundLootAndStatus(
      Connection conn, long characterId, String runId, int npcSerial) throws SQLException {
    long lootId;
    String sql =
        "INSERT INTO monster_ground_loot(character_id,run_id,sector_id,npc_serial,ordinal,"
            + "run_serial,item_id,quantity,gold,grade,status_xml,x,y,z,npc_rank,enhance_level)"
            + " VALUES(?,?,?,?,?,?,?,?,?,?,'',?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setLong(1, characterId);
      ps.setString(2, runId);
      ps.setString(3, "SectorBoss");
      ps.setInt(4, npcSerial);
      ps.setInt(5, 0);
      ps.setInt(6, 1);
      ps.setString(7, "Equip_L096_Sword");
      ps.setInt(8, 1);
      ps.setLong(9, 0L);
      ps.setString(10, "RARE");
      ps.setFloat(11, 10.0f);
      ps.setFloat(12, 0.0f);
      ps.setFloat(13, 20.0f);
      ps.setInt(14, 3);
      ps.setInt(15, 0);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        require(keys.next(), "missing generated loot id");
        lootId = keys.getLong(1);
      }
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO monster_ground_status(loot_id,status_key,value,source) VALUES(?,?,?,?)")) {
      ps.setLong(1, lootId);
      ps.setString(2, "AttackPower");
      ps.setDouble(3, 125.0);
      ps.setString(4, "monster-loot");
      ps.executeUpdate();
    }
  }

  private static boolean probeColumnUncached(Connection conn, String table, String column)
      throws SQLException {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static void submitRoomWrite(
      L096_LootSettlementAsyncWriteGuard guard,
      Database guardDb,
      ExecutorService callbackLoop,
      long charId,
      String runId,
      int npcSerial,
      boolean persistRows,
      AtomicBoolean sawUncommittedInCallback,
      AtomicInteger successCallbacks,
      AtomicInteger errorCallbacks,
      CountDownLatch doneGate) {
    guard.submit(
        new IdempotencyKey(charId, runId, OpType.LOOT_DRAIN, 1L),
        conn -> {
          L096_LootSettlementAsyncWriteGuard.hasRunSerialColumn(guardDb, conn);
          L096_LootSettlementAsyncWriteGuard.hasStatusSourceColumn(guardDb, conn);
          if (persistRows) {
            writeRoomLootAndSettlement(conn, charId, runId, npcSerial);
          }
          return npcSerial;
        },
        callbackLoop,
        ignored -> {
          if (persistRows && (charId % 25L == 0L) && !settlementRowVisible(guardDb, charId, runId)) {
            sawUncommittedInCallback.set(true);
          }
          successCallbacks.incrementAndGet();
          doneGate.countDown();
        },
        err -> {
          errorCallbacks.incrementAndGet();
          doneGate.countDown();
        });
  }

  private static boolean settlementRowVisible(Database db, long characterId, String runId) {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT 1 FROM stage_settlement_probe WHERE character_id=? AND run_id=?")) {
      ps.setLong(1, characterId);
      ps.setString(2, runId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    } catch (SQLException err) {
      return false;
    }
  }

  private static int countRows(Database db, String table) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static double percentileMs(long[] samplesNs, double quantile) {
    long[] copy = Arrays.copyOf(samplesNs, samplesNs.length);
    Arrays.sort(copy);
    int idx = Math.min(copy.length - 1, Math.max(0, (int) Math.ceil(quantile * copy.length) - 1));
    return copy[idx] / 1_000_000.0;
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static void shutdownExecutor(ExecutorService pool) {
    pool.shutdownNow();
    try {
      pool.awaitTermination(5, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L096_LootSettlementAsyncWriteGuardTest failed: " + message);
    }
  }
}
