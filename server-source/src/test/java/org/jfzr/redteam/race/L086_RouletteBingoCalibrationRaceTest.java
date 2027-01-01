/* 【模块职责】在隔离临时 SQLite 库上实弹验证 L086_RouletteBingoCalibrationGuard 的轮盘 fail-closed、多活动进度键隔离、拼图前缀归一化、宾果事务内单调读钟及 32 线程 CyclicBarrier 并发守恒。
 * 【上游入口与下游输出】独立 main 入口驱动真实 SQLite/P12WaveStateDao/RewardInventory 与守卫胶囊，输出断言汇总 JSON 并以退出码 0 验收。
 * 【线程模型与不变量】每组用例独占临时 SQLite 库并在 finally 清理 WAL/SHM；严格推进单调时钟以避免高水位干扰；零修改既有源码与存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建后执行 java -ea org.jfzr.redteam.race.L086_RouletteBingoCalibrationRaceTest 验证全量契约与 32 线程守恒。
 */

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.P12AttendanceRouletteService;
import org.jfzr.feature.P12BingoEventService;
import org.jfzr.feature.P12PuzzleEventService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.redteam.guards.L086_RouletteBingoCalibrationGuard;
import org.jfzr.redteam.guards.L086_RouletteBingoCalibrationGuard.TxClockSnapshot;

/**
 * Live SQLite and 32-thread {@link CyclicBarrier} verification suite for {@link
 * L086_RouletteBingoCalibrationGuard}.
 */
public final class L086_RouletteBingoCalibrationRaceTest {
  private static final int CONCURRENCY_THREADS = 32;
  private static final String ROULETTE_ITEM_ID = "Event_Bind_EnhanceStone";
  private static final String PUZZLE_ITEM_ID = P12PuzzleEventService.ATTENDANCE_REWARD_ITEM_ID;
  private static final String BINGO_ITEM_ID = "P12_Bingo_Line_Reward_0";
  private static final AtomicLong MONOTONIC_BASE_MS =
      new AtomicLong(Math.max(System.currentTimeMillis() + 60_000L, 1_800_000_000_000L));
  private static int assertions;

  private L086_RouletteBingoCalibrationRaceTest() {}

  private static final class AtomicClock extends Clock {
    private final AtomicLong millis;
    private final ZoneId zone;

    private AtomicClock(long initialMillis, ZoneId zone) {
      this.millis = new AtomicLong(initialMillis);
      this.zone = zone;
    }

    private long getMillis() {
      return millis.get();
    }

    private void setMillis(long nextMillis) {
      millis.set(nextMillis);
    }

    @Override
    public ZoneId getZone() {
      return zone;
    }

    @Override
    public Clock withZone(ZoneId nextZone) {
      return new AtomicClock(millis.get(), nextZone);
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochMilli(millis.get());
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l086-calibration-");
    try {
      verifyRouletteStockFailClosedAndSyncKey(tempDir);
      verifyContinuousAttendMultiEventIsolation(tempDir);
      verifyPuzzlePrefixNormalizationAndStrictInTxWindow(tempDir);
      verifyBingoInTxMonotonicSamplingAndToctou(tempDir);
      verify32ThreadCyclicBarrierRouletteConservation(tempDir);
      verify32ThreadCyclicBarrierPuzzleConservation(tempDir);
      verify32ThreadCyclicBarrierBingoExpiryBoundary(tempDir);
      System.out.println(
          "{\"l086CalibrationRaceAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      Files.deleteIfExists(tempDir);
    }
  }

  private static void verifyRouletteStockFailClosedAndSyncKey(Path tempDir) throws Exception {
    Path noStockDb = tempDir.resolve("roulette-no-stock.db");
    Path missingItemDb = tempDir.resolve("roulette-missing-item.db");
    Path fullStockDb = tempDir.resolve("roulette-full-stock.db");
    int actorId = 8601;
    long nowMs = nextBaseMillis(10_000L);

    try (Database db = new Database(noStockDb.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12AttendanceRouletteService.ensureSchema(dao);
      boolean rejected = false;
      try {
        dao.runAtomic(
            true,
            conn -> {
              insertRouletteStateAndLog(conn, actorId, "DEFAULT", "2027-01-15", nowMs);
              L086_RouletteBingoCalibrationGuard.requireRouletteStockSchemaInTx(
                  conn, actorId, ROULETTE_ITEM_ID);
              return Boolean.TRUE;
            });
      } catch (BusinessRejectionException expected) {
        rejected = true;
      }
      check(rejected, "missing stock tables fails closed with BusinessRejectionException");
      check(
          scalarInt(db, "SELECT COUNT(*) FROM p12_attendance_roulette") == 0,
          "missing stock tables rolls back p12_attendance_roulette");
      check(
          scalarInt(db, "SELECT COUNT(*) FROM p12_attendance_roulette_reward_log") == 0,
          "missing stock tables rolls back reward log (no LEDGER_ONLY row)");
    } finally {
      deleteDbFiles(noStockDb);
    }

    try (Database db = new Database(missingItemDb.toString())) {
      seedStockTables(db, actorId, 1000L);
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("DELETE FROM ItemInfo WHERE Id = '" + ROULETTE_ITEM_ID + "'");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12AttendanceRouletteService.ensureSchema(dao);
      boolean rejected = false;
      try {
        dao.runAtomic(
            true,
            conn -> {
              try (PreparedStatement goldStmt =
                  conn.prepareStatement("UPDATE game_character SET gold = gold + 500 WHERE id = ?")) {
                goldStmt.setInt(1, actorId);
                goldStmt.executeUpdate();
              }
              insertRouletteStateAndLog(conn, actorId, "DEFAULT", "2027-01-15", nowMs);
              L086_RouletteBingoCalibrationGuard.requireRouletteStockSchemaInTx(
                  conn, actorId, ROULETTE_ITEM_ID);
              return Boolean.TRUE;
            });
      } catch (BusinessRejectionException expected) {
        rejected = true;
      }
      check(rejected, "missing ItemInfo catalog row fails closed with BusinessRejectionException");
      check(
          scalarLong(db, "SELECT gold FROM game_character WHERE id = " + actorId) == 1000L,
          "missing ItemInfo rolls back gold update");
      check(
          scalarInt(db, "SELECT COUNT(*) FROM p12_attendance_roulette_reward_log") == 0,
          "missing ItemInfo rolls back reward log");
    } finally {
      deleteDbFiles(missingItemDb);
    }

    try (Database db = new Database(fullStockDb.toString())) {
      seedStockTables(db, actorId, 1000L);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12AttendanceRouletteService.ensureSchema(dao);
      List<InventorySlotSync> syncedSlots =
          dao.runAtomic(
              true,
              conn -> {
                L086_RouletteBingoCalibrationGuard.requireRouletteStockSchemaInTx(
                    conn, actorId, ROULETTE_ITEM_ID);
                List<FeatureDb.InventoryChange> changes =
                    giveItemInTx(conn, actorId, ROULETTE_ITEM_ID, 2);
                return L086_RouletteBingoCalibrationGuard.toInventorySlotSyncs(changes);
              });
      Map<String, Object> overrides = new LinkedHashMap<>();
      L086_RouletteBingoCalibrationGuard.applyStockSyncOverrides(overrides, syncedSlots, true);
      check(
          overrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
          "unified sync populates STOCK_INVENTORY_SYNC_KEY");
      check(
          Boolean.TRUE.equals(overrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
          "unified sync populates STOCK_GOLD_SYNC_KEY");
      check(
          !overrides.containsKey(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY),
          "unified sync never writes deprecated STOCK_ITEMS_SYNC_KEY");
      check(
          itemCount(db, actorId, ROULETTE_ITEM_ID) == 2,
          "full stock roulette grant commits 2 items");
    } finally {
      deleteDbFiles(fullStockDb);
    }
  }

  private static void verifyContinuousAttendMultiEventIsolation(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("roulette-progress-isolation.db");
    int actorId = 8602;
    long nowMs = nextBaseMillis(10_000L);

    check(
        "continuous_attend:DEFAULT"
            .equals(L086_RouletteBingoCalibrationGuard.continuousAttendProgressKey(null)),
        "null eventId normalizes to continuous_attend:DEFAULT");
    check(
        "continuous_attend:DEFAULT"
            .equals(L086_RouletteBingoCalibrationGuard.continuousAttendProgressKey("  ")),
        "blank eventId normalizes to continuous_attend:DEFAULT");
    check(
        "continuous_attend:REGULAR_ATTENDANCE"
            .equals(
                L086_RouletteBingoCalibrationGuard.continuousAttendProgressKey(
                    P12AttendanceRouletteService.REGULAR_EVENT_ID)),
        "REGULAR_ATTENDANCE maps to continuous_attend:REGULAR_ATTENDANCE");
    check(
        "continuous_attend:SUMMER_2026"
            .equals(L086_RouletteBingoCalibrationGuard.continuousAttendProgressKey(" SUMMER_2026 ")),
        "custom eventId trims and maps to continuous_attend:SUMMER_2026");

    try (Database db = new Database(dbPath.toString())) {
      seedEventProgressTable(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      dao.runAtomic(
          true,
          conn -> {
            check(
                L086_RouletteBingoCalibrationGuard.syncContinuousAttendProgressInTx(
                    conn, actorId, "DEFAULT", 3, nowMs),
                "writes DEFAULT continuous progress");
            check(
                L086_RouletteBingoCalibrationGuard.syncContinuousAttendProgressInTx(
                    conn, actorId, "REGULAR_ATTENDANCE", 1, nowMs + 10L),
                "writes REGULAR_ATTENDANCE continuous progress");
            check(
                L086_RouletteBingoCalibrationGuard.syncContinuousAttendProgressInTx(
                    conn, actorId, "SUMMER_2026", 5, nowMs + 20L),
                "writes SUMMER_2026 continuous progress");
            return Boolean.TRUE;
          });
      check(
          readProgress(db, actorId, "continuous_attend:DEFAULT") == 3,
          "DEFAULT progress remains 3 without overwrite");
      check(
          readProgress(db, actorId, "continuous_attend:REGULAR_ATTENDANCE") == 1,
          "REGULAR_ATTENDANCE progress remains 1 independently");
      check(
          readProgress(db, actorId, "continuous_attend:SUMMER_2026") == 5,
          "SUMMER_2026 progress remains 5 independently");
      check(
          scalarInt(db, "SELECT COUNT(*) FROM p12_event_progress WHERE character_id = " + actorId)
              == 3,
          "three distinct events produce three isolated progress rows");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyPuzzlePrefixNormalizationAndStrictInTxWindow(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("puzzle-calibration.db");
    long startMs = nextBaseMillis(10_000L);
    long endMs = startMs + 5_000L;
    AtomicClock clock = new AtomicClock(startMs + 1_000L, ZoneOffset.UTC);

    check(
        "puzzle:PZ1".equals(L086_RouletteBingoCalibrationGuard.normalizePuzzleConfigKey("PZ1")),
        "bare puzzle eventId adds puzzle: prefix");
    check(
        "puzzle:PZ1"
            .equals(L086_RouletteBingoCalibrationGuard.normalizePuzzleConfigKey("puzzle:PZ1")),
        "already-prefixed puzzle eventId is idempotent");
    assertRejects(
        () -> L086_RouletteBingoCalibrationGuard.normalizePuzzleConfigKey(""),
        "blank puzzle eventId rejected");
    assertRejects(
        () -> L086_RouletteBingoCalibrationGuard.normalizePuzzleConfigKey("puzzle:  "),
        "empty puzzle suffix rejected");

    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      assertRejects(
          () ->
              dao.runAtomic(
                  true,
                  conn ->
                      L086_RouletteBingoCalibrationGuard.requirePuzzleAttendanceActiveInTx(
                          conn, "PZ1", clock)),
          "missing p12_event_config fails closed (zero default-allow fallback)");

      P12PuzzleEventService.configureEventWindow(dao, "PZ1", true, startMs, endMs);
      TxClockSnapshot activeSnap =
          dao.runAtomic(
              true,
              conn ->
                  L086_RouletteBingoCalibrationGuard.requirePuzzleAttendanceActiveInTx(
                      conn, "PZ1", clock));
      check(
          activeSnap.monotonicNowMillis() >= startMs && activeSnap.monotonicNowMillis() <= endMs,
          "active puzzle window passes in-tx check with monotonic snapshot");

      clock.setMillis(endMs + 100L);
      assertRejects(
          () ->
              dao.runAtomic(
                  true,
                  conn ->
                      L086_RouletteBingoCalibrationGuard.requirePuzzleAttendanceActiveInTx(
                          conn, "PZ1", clock)),
          "expired puzzle window rejected inside write transaction");

      P12PuzzleEventService.configureEventWindow(dao, "PZ1", false, startMs, endMs + 10_000L);
      assertRejects(
          () ->
              dao.runAtomic(
                  true,
                  conn ->
                      L086_RouletteBingoCalibrationGuard.requirePuzzleAttendanceActiveInTx(
                          conn, "PZ1", clock)),
          "disabled puzzle event rejected inside write transaction");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verifyBingoInTxMonotonicSamplingAndToctou(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("bingo-toctou.db");
    long startMs = nextBaseMillis(20_000L);
    long endMs = startMs + 2_000L;
    AtomicLong clockMs = new AtomicLong(endMs - 100L);

    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12BingoEventService.ensureSchema(db);
      P12BingoEventService.registerEventWindow(dao, "BINGO_TOCTOU", true, startMs, endMs);

      long preTxSampledNow = clockMs.get();
      check(preTxSampledNow <= endMs, "pre-tx sampled timestamp is still within window");

      long activeTxNow =
          dao.runAtomic(
              true,
              conn ->
                  L086_RouletteBingoCalibrationGuard.requireBingoEventActiveInTx(
                      conn, "BINGO_TOCTOU", clockMs::get));
      check(
          activeTxNow >= startMs && activeTxNow <= endMs,
          "bingo in-tx monotonic check passes before expiry");

      clockMs.set(endMs + 500L);
      assertRejects(
          () ->
              dao.runAtomic(
                  true,
                  conn -> {
                    L086_RouletteBingoCalibrationGuard.requireBingoEventActiveInTx(
                        conn, "BINGO_TOCTOU", clockMs::get);
                    return Boolean.TRUE;
                  }),
          "bingo in-tx re-sampling intercepts expiry-boundary TOCTOU despite stale pre-tx sample");

      clockMs.set(endMs - 200L);
      assertRejects(
          () ->
              dao.runAtomic(
                  true,
                  conn -> {
                    L086_RouletteBingoCalibrationGuard.requireBingoEventActiveInTx(
                        conn, "BINGO_TOCTOU", clockMs::get);
                    return Boolean.TRUE;
                  }),
          "monotonic high-water mark prevents clock rollback from resurrecting expired bingo event");
      check(
          scalarInt(db, "SELECT COUNT(*) FROM p12_bingo_board") == 0,
          "rejected TOCTOU bingo requests leave p12_bingo_board untouched");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verify32ThreadCyclicBarrierRouletteConservation(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("race-32t-roulette.db");
    int actorId = 8610;
    long startMs = nextBaseMillis(30_000L);
    long endMs = startMs + 60_000L;
    AtomicClock clock = new AtomicClock(startMs + 1_000L, ZoneOffset.UTC);

    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, actorId, 1000L);
      seedEventProgressTable(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12AttendanceRouletteService.ensureSchema(dao);
      P12AttendanceRouletteService.configureEventWindow(dao, "RACE_EVT", true, startMs, endMs);

      CyclicBarrier barrier = new CyclicBarrier(CONCURRENCY_THREADS);
      ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY_THREADS);
      AtomicInteger granted = new AtomicInteger();
      AtomicInteger rejected = new AtomicInteger();
      List<Map<String, Object>> winnerOverrides = new ArrayList<>();
      try {
        List<Future<Void>> futures = new ArrayList<>(CONCURRENCY_THREADS);
        for (int i = 0; i < CONCURRENCY_THREADS; i++) {
          futures.add(
              pool.submit(
                  () -> {
                    barrier.await();
                    try {
                      Map<String, Object> overrides =
                          dao.runAtomic(
                              true,
                              conn -> {
                                TxClockSnapshot snap =
                                    L086_RouletteBingoCalibrationGuard.captureClockSnapshotInTx(
                                        clock);
                                L086_RouletteBingoCalibrationGuard.requireEventActiveStrictInTx(
                                    conn,
                                    P12AttendanceRouletteService.eventKey("RACE_EVT"),
                                    snap.monotonicNowMillis(),
                                    "inactive roulette race event");
                                L086_RouletteBingoCalibrationGuard.requireRouletteStockSchemaInTx(
                                    conn, actorId, ROULETTE_ITEM_ID);
                                if (!claimRouletteDayInTx(
                                    conn, actorId, "RACE_EVT", snap.businessDayKey(),
                                    snap.monotonicNowMillis())) {
                                  throw new BusinessRejectionException("already claimed today");
                                }
                                L086_RouletteBingoCalibrationGuard.syncContinuousAttendProgressInTx(
                                    conn, actorId, "RACE_EVT", 1, snap.monotonicNowMillis());
                                List<FeatureDb.InventoryChange> changes =
                                    giveItemInTx(conn, actorId, ROULETTE_ITEM_ID, 1);
                                Map<String, Object> out = new LinkedHashMap<>();
                                L086_RouletteBingoCalibrationGuard.applyStockSyncOverrides(
                                    out,
                                    L086_RouletteBingoCalibrationGuard.toInventorySlotSyncs(changes),
                                    true);
                                return out;
                              });
                      granted.incrementAndGet();
                      synchronized (winnerOverrides) {
                        winnerOverrides.add(overrides);
                      }
                    } catch (BusinessRejectionException expected) {
                      rejected.incrementAndGet();
                    }
                    return null;
                  }));
        }
        for (Future<Void> future : futures) {
          future.get();
        }
      } finally {
        pool.shutdownNow();
      }

      check(granted.get() == 1, "32-thread roulette race grants exactly 1 winner");
      check(rejected.get() == CONCURRENCY_THREADS - 1, "32-thread roulette race rejects 31 threads");
      check(
          itemCount(db, actorId, ROULETTE_ITEM_ID) == 1,
          "32-thread roulette race conserves inventory delta == 1");
      check(
          readProgress(db, actorId, "continuous_attend:RACE_EVT") == 1,
          "32-thread roulette race writes isolated continuous_attend:RACE_EVT == 1");
      check(
          winnerOverrides.size() == 1
              && winnerOverrides.get(0).containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY)
              && !winnerOverrides.get(0).containsKey(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY),
          "32-thread roulette winner uses STOCK_INVENTORY_SYNC_KEY exclusively");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verify32ThreadCyclicBarrierPuzzleConservation(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("race-32t-puzzle.db");
    int actorId = 8611;
    long startMs = nextBaseMillis(90_000L);
    long endMs = startMs + 60_000L;
    AtomicClock clock = new AtomicClock(startMs + 1_000L, ZoneOffset.UTC);

    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, actorId, 1000L);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12PuzzleEventService.ensureSchema(dao);
      P12PuzzleEventService.configureEventWindow(dao, "PZ_RACE", true, startMs, endMs);

      CyclicBarrier barrier = new CyclicBarrier(CONCURRENCY_THREADS);
      ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY_THREADS);
      AtomicInteger granted = new AtomicInteger();
      AtomicInteger rejected = new AtomicInteger();
      try {
        List<Future<Void>> futures = new ArrayList<>(CONCURRENCY_THREADS);
        for (int i = 0; i < CONCURRENCY_THREADS; i++) {
          futures.add(
              pool.submit(
                  () -> {
                    barrier.await();
                    try {
                      dao.runAtomic(
                          true,
                          conn -> {
                            TxClockSnapshot snap =
                                L086_RouletteBingoCalibrationGuard
                                    .requirePuzzleAttendanceActiveInTx(conn, "PZ_RACE", clock);
                            String sql =
                                "INSERT OR IGNORE INTO p12_puzzle_attendance "
                                    + "(character_id, event_id, business_day, reward_item_id, "
                                    + "reward_count, claimed_at) VALUES (?, ?, ?, ?, 1, ?)";
                            try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                              stmt.setInt(1, actorId);
                              stmt.setString(2, "PZ_RACE");
                              stmt.setString(3, snap.businessDayKey());
                              stmt.setString(4, PUZZLE_ITEM_ID);
                              stmt.setLong(5, snap.monotonicNowMillis());
                              if (stmt.executeUpdate() != 1) {
                                throw new BusinessRejectionException("duplicate puzzle attendance");
                              }
                            }
                            giveItemInTx(conn, actorId, PUZZLE_ITEM_ID, 1);
                            return Boolean.TRUE;
                          });
                      granted.incrementAndGet();
                    } catch (BusinessRejectionException expected) {
                      rejected.incrementAndGet();
                    }
                    return null;
                  }));
        }
        for (Future<Void> future : futures) {
          future.get();
        }
      } finally {
        pool.shutdownNow();
      }

      check(granted.get() == 1, "32-thread puzzle 0xA5C7 race grants exactly 1 winner");
      check(rejected.get() == CONCURRENCY_THREADS - 1, "32-thread puzzle race rejects 31 threads");
      check(
          scalarInt(db, "SELECT COUNT(*) FROM p12_puzzle_attendance") == 1,
          "32-thread puzzle race persists exactly 1 attendance row");
      check(
          itemCount(db, actorId, PUZZLE_ITEM_ID) == 1,
          "32-thread puzzle race conserves Event_Puzzle_Piece delta == 1");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static void verify32ThreadCyclicBarrierBingoExpiryBoundary(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("race-32t-bingo-expiry.db");
    int actorId = 8612;
    long startMs = nextBaseMillis(150_000L);
    long endMs = startMs + 10L;
    AtomicLong clockMs = new AtomicLong(startMs + 5L);

    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db, actorId, 1000L);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12BingoEventService.ensureSchema(db);
      P12BingoEventService.registerEventWindow(dao, "BINGO_RACE", true, startMs, endMs);

      CyclicBarrier barrier = new CyclicBarrier(CONCURRENCY_THREADS);
      ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY_THREADS);
      AtomicInteger granted = new AtomicInteger();
      AtomicInteger rejected = new AtomicInteger();
      try {
        List<Future<Void>> futures = new ArrayList<>(CONCURRENCY_THREADS);
        for (int i = 0; i < CONCURRENCY_THREADS; i++) {
          final int threadIdx = i;
          futures.add(
              pool.submit(
                  () -> {
                    barrier.await();
                    try {
                      dao.runAtomic(
                          true,
                          conn -> {
                            long txNow =
                                L086_RouletteBingoCalibrationGuard.requireBingoEventActiveInTx(
                                    conn, "BINGO_RACE", () -> clockMs.incrementAndGet());
                            String sql =
                                "INSERT INTO p12_bingo_reward_ledger "
                                    + "(character_id, event_id, board_number, reward_key, "
                                    + "reward_item_id, quantity, created_at) "
                                    + "VALUES (?, ?, 1, ?, ?, 1, ?)";
                            try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                              stmt.setInt(1, actorId);
                              stmt.setString(2, "BINGO_RACE");
                              stmt.setString(3, "cell:" + threadIdx);
                              stmt.setString(4, BINGO_ITEM_ID);
                              stmt.setLong(5, txNow);
                              stmt.executeUpdate();
                            }
                            giveItemInTx(conn, actorId, BINGO_ITEM_ID, 1);
                            return Boolean.TRUE;
                          });
                      granted.incrementAndGet();
                    } catch (BusinessRejectionException expected) {
                      rejected.incrementAndGet();
                    }
                    return null;
                  }));
        }
        for (Future<Void> future : futures) {
          future.get();
        }
      } finally {
        pool.shutdownNow();
      }

      check(
          granted.get() + rejected.get() == CONCURRENCY_THREADS,
          "32-thread bingo expiry race accounts for all 32 threads");
      check(
          granted.get() == 5 && rejected.get() == CONCURRENCY_THREADS - 5,
          "32-thread bingo expiry race grants exactly 5 in-window ticks and rejects 27 expired");
      check(
          scalarInt(
                  db,
                  "SELECT COUNT(*) FROM p12_bingo_reward_ledger WHERE created_at > " + endMs)
              == 0,
          "zero bingo ledger rows written after end_at");
      check(
          scalarInt(db, "SELECT COUNT(*) FROM p12_bingo_reward_ledger") == granted.get(),
          "bingo ledger rows match granted count exactly");
      check(
          itemCount(db, actorId, BINGO_ITEM_ID) == granted.get(),
          "bingo inventory delta matches granted count exactly");
    } finally {
      deleteDbFiles(dbPath);
    }
  }

  private static List<FeatureDb.InventoryChange> giveItemInTx(
      Connection conn, int actorId, String itemId, int qty) throws SQLException {
    try {
      return RewardInventory.give(conn, actorId, itemId, qty);
    } catch (SQLException sqlFailure) {
      throw sqlFailure;
    } catch (Exception failure) {
      throw new BusinessRejectionException("reward grant failed: " + failure.getMessage());
    }
  }

  private static boolean claimRouletteDayInTx(
      Connection conn, int actorId, String eventId, String dayKey, long nowMs)
      throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO p12_attendance_roulette "
            + "(character_id, event_id, last_attend_date, continuous_days, total_days, "
            + "roulette_position, updated_at) VALUES (?, ?, ?, 1, 1, 1, ?)";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, actorId);
      stmt.setString(2, eventId);
      stmt.setString(3, dayKey);
      stmt.setLong(4, nowMs);
      return stmt.executeUpdate() == 1;
    }
  }

  private static void insertRouletteStateAndLog(
      Connection conn, int actorId, String eventId, String dayKey, long nowMs)
      throws SQLException {
    claimRouletteDayInTx(conn, actorId, eventId, dayKey, nowMs);
    String logSql =
        "INSERT INTO p12_attendance_roulette_reward_log "
            + "(character_id, event_id, attend_date, roulette_position, item_id, item_count, "
            + "gold_granted, delivery_mode, granted_at) "
            + "VALUES (?, ?, ?, 1, ?, 1, 500, 'LEDGER_ONLY', ?)";
    try (PreparedStatement stmt = conn.prepareStatement(logSql)) {
      stmt.setInt(1, actorId);
      stmt.setString(2, eventId);
      stmt.setString(3, dayKey);
      stmt.setString(4, ROULETTE_ITEM_ID);
      stmt.setLong(5, nowMs);
      stmt.executeUpdate();
    }
  }

  private static void seedEventProgressTable(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_event_progress ("
              + "character_id INTEGER NOT NULL,"
              + "event_key TEXT NOT NULL,"
              + "progress_value INTEGER NOT NULL DEFAULT 0,"
              + "updated_at INTEGER NOT NULL,"
              + "PRIMARY KEY (character_id, event_key))");
    }
  }

  private static void seedStockTables(Database db, int actorId, long gold) throws Exception {
    db.applySchema();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion ("
              + "character_id INT, paid_expand_level INT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, "
              + "slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, "
              + "item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, "
              + "tab INT, enhance_level INT DEFAULT 0, option_choice TEXT, "
              + "UNIQUE(character_id, tab, slot_index))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map ("
              + "code TEXT, tab_value INT, scope TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo ("
              + "ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo ("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INT, "
              + "MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL, "
              + "EquipInfo_EquipPart TEXT, ItemLevel TEXT, UsableInfo_UseEffect TEXT, "
              + "EquipInfo_InitialEnhanceLevel TEXT, EnhanceInfo_InitialEnhanceLevel TEXT)");

      st.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES ('MATERIAL_TAB', 3, 'ROLE')");
      st.execute(
          "INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES (1, 32, 0, 'GeneralInfo_CN.xml')");
      st.execute(
          "INSERT OR IGNORE INTO ItemInfo VALUES ("
              + "1, '"
              + ROULETTE_ITEM_ID
              + "', 'MATERIAL_TAB', 999, 999, 'NORMAL', 0, '', '1', '', '', '')");
      st.execute(
          "INSERT OR IGNORE INTO ItemInfo VALUES ("
              + "2, '"
              + PUZZLE_ITEM_ID
              + "', 'MATERIAL_TAB', 999, 999, 'NORMAL', 0, '', '1', '', '', '')");
      st.execute(
          "INSERT OR IGNORE INTO ItemInfo VALUES ("
              + "3, '"
              + BINGO_ITEM_ID
              + "', 'MATERIAL_TAB', 999, 999, 'NORMAL', 0, '', '1', '', '', '')");
      st.execute(
          "INSERT OR IGNORE INTO account(id, login, cash_point) VALUES ("
              + actorId
              + ", 'l086_cal_"
              + actorId
              + "', 0)");
      st.execute(
          "INSERT OR REPLACE INTO game_character(id, account_id, slot_index, name, level, gold) "
              + "VALUES ("
              + actorId
              + ", "
              + actorId
              + ", 0, 'CalibrationHero"
              + actorId
              + "', 50, "
              + gold
              + ")");
    }
  }

  private static long nextBaseMillis(long stepMs) {
    return MONOTONIC_BASE_MS.addAndGet(stepMs);
  }

  private static int readProgress(Database db, int actorId, String eventKey) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT progress_value FROM p12_event_progress "
                    + "WHERE character_id = ? AND event_key = ?")) {
      ps.setInt(1, actorId);
      ps.setString(2, eventKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static int itemCount(Database db, int actorId, String itemId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                    + "WHERE character_id = ? AND item_id = ?")) {
      ps.setInt(1, actorId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int scalarInt(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static long scalarLong(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  private static void assertRejects(Runnable action, String message) {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException: " + message);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    assertions++;
  }
}
