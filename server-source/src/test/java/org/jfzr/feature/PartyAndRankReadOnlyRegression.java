// 【模块职责】回归验证 PartyAndRankActivity 只读排行查询的无写锁、零空库建表与批处理读池路径。
// 【上游入口与下游输出】在独立临时 SQLite 库中调用 topActivityRanks、queryMyActivityRank 与 addActivityScore 并断言结果与并发行为。
// 【线程模型与不变量】严禁触碰正式库；并发用例通过 CountDownLatch 精确协调写锁与批处理写线程占用窗口。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 PartyAndRankActivity 只读或排序逻辑后编译 server-source 并运行本回归类。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;

public final class PartyAndRankReadOnlyRegression {
  private static int assertions;

  private PartyAndRankReadOnlyRegression() {}

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static long countTables(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM sqlite_master WHERE type='table'")) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static void testEmptyDbDirectModeNoSchemaCreation(Path dir) throws Exception {
    Path dbPath = dir.resolve("empty_direct.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      check(countTables(db) == 0L, "fresh db starts with 0 tables");

      List<PartyAndRankActivity.ActivityRankEntry> top =
          PartyAndRankActivity.topActivityRanks(dao, "EVENT_EMPTY", 10);
      PartyAndRankActivity.ActivityRankEntry mine =
          PartyAndRankActivity.queryMyActivityRank(dao, "EVENT_EMPTY", 101);

      check(top.isEmpty(), "empty db topActivityRanks returns empty list");
      check(mine == null, "empty db queryMyActivityRank returns null");
      check(countTables(db) == 0L, "read-only rank queries must not create tables on empty db");
    }
  }

  private static void testDirectWalWriteLockDoesNotBlockReads(Path dir) throws Exception {
    Path dbPath = dir.resolve("wal_lock.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      PartyAndRankActivity.addActivityScore(dao, "EVENT_WAL", 1, "Alpha", 120);
      PartyAndRankActivity.addActivityScore(dao, "EVENT_WAL", 2, "Beta", 250);

      CountDownLatch lockAcquired = new CountDownLatch(1);
      CountDownLatch releaseLock = new CountDownLatch(1);
      AtomicReference<Throwable> writerFailure = new AtomicReference<>();

      Thread writer =
          Thread.ofPlatform()
              .name("wal-write-lock-holder")
              .start(() -> holdImmediateWriteLock(db, lockAcquired, releaseLock, writerFailure));
      try {
        check(lockAcquired.await(5, TimeUnit.SECONDS), "writer acquired BEGIN IMMEDIATE lock");
        check(writerFailure.get() == null, "writer thread had no setup error: " + writerFailure.get());

        long startNanos = System.nanoTime();
        var top = PartyAndRankActivity.topActivityRanks(dao, "EVENT_WAL", 10);
        var mine = PartyAndRankActivity.queryMyActivityRank(dao, "EVENT_WAL", 1);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        check(elapsedMs < 500L, "direct WAL reads did not block on write lock (" + elapsedMs + "ms)");
        check(top.size() == 2 && top.get(0).characterId() == 2, "WAL topActivityRanks returned committed data");
        check(mine != null && mine.rank() == 2 && mine.score() == 120, "WAL queryMyActivityRank returned committed data");
      } finally {
        releaseLock.countDown();
        writer.join(5000);
      }
      check(writerFailure.get() == null, "writer thread completed cleanly: " + writerFailure.get());
    }
  }

  private static void holdImmediateWriteLock(
      Database db,
      CountDownLatch lockAcquired,
      CountDownLatch releaseLock,
      AtomicReference<Throwable> failure) {
    try (Connection conn = db.open();
        WriteTxn ignored = new WriteTxn(conn)) {
      lockAcquired.countDown();
      releaseLock.await(2, TimeUnit.SECONDS);
    } catch (Throwable err) {
      failure.set(err);
      lockAcquired.countDown();
    }
  }

  private static void testBatchEngineBusyWriterUsesReadPool(Path dir) throws Exception {
    Path dbPath = dir.resolve("batch_pool.db");
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 10, 2)) {
      P12WaveStateDao dao = new P12WaveStateDao(db, engine);
      PartyAndRankActivity.addActivityScore(dao, "EVENT_BATCH", 10, "HeroA", 500);
      PartyAndRankActivity.addActivityScore(dao, "EVENT_BATCH", 20, "HeroB", 300);

      CountDownLatch writerBusy = new CountDownLatch(1);
      CountDownLatch releaseWriter = new CountDownLatch(1);
      CompletableFuture<Void> blockingWrite =
          engine.submit(
              true,
              conn -> {
                writerBusy.countDown();
                releaseWriter.await(2, TimeUnit.SECONDS);
                return null;
              });
      try {
        check(writerBusy.await(5, TimeUnit.SECONDS), "batch writer thread entered blocking job");

        long startNanos = System.nanoTime();
        var top = PartyAndRankActivity.topActivityRanks(dao, "EVENT_BATCH", 10);
        var mine = PartyAndRankActivity.queryMyActivityRank(dao, "EVENT_BATCH", 20);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        check(elapsedMs < 500L, "batch mode reads used read pool without waiting (" + elapsedMs + "ms)");
        check(top.size() == 2 && top.get(0).characterId() == 10, "batch topActivityRanks returned committed data");
        check(mine != null && mine.rank() == 2 && mine.score() == 300, "batch queryMyActivityRank returned committed data");
      } finally {
        releaseWriter.countDown();
        blockingWrite.get(5, TimeUnit.SECONDS);
      }
    }
  }

  private static void testRankingOrderingTiesConsistencyAndLimitCap(Path dir) throws Exception {
    Path dbPath = dir.resolve("ranking_order.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      PartyAndRankActivity.addActivityScore(dao, "EVENT_ORDER", 10, "Base", 1);
      insertExactRow(db, "EVENT_ORDER", 5, "Score300Early", 300, 1000L);
      insertExactRow(db, "EVENT_ORDER", 4, "Score300SameTsLowId", 300, 2000L);
      insertExactRow(db, "EVENT_ORDER", 6, "Score300SameTsHighId", 300, 2000L);
      insertExactRow(db, "EVENT_ORDER", 2, "Score500Top", 500, 3000L);

      var top = PartyAndRankActivity.topActivityRanks(dao, "EVENT_ORDER", 10);
      check(top.size() == 5, "5 ranked entries present");
      check(top.get(0).characterId() == 2 && top.get(0).rank() == 1, "highest score is rank 1");
      check(top.get(1).characterId() == 5 && top.get(1).rank() == 2, "earlier updated_at wins tie");
      check(top.get(2).characterId() == 4 && top.get(2).rank() == 3, "lower character_id wins same-ts tie");
      check(top.get(3).characterId() == 6 && top.get(3).rank() == 4, "higher character_id follows same-ts tie");
      check(top.get(4).characterId() == 10 && top.get(4).rank() == 5, "lowest score is rank 5");

      for (var entry : top) {
        var mine = PartyAndRankActivity.queryMyActivityRank(dao, "EVENT_ORDER", entry.characterId());
        check(mine != null && mine.equals(entry), "queryMyActivityRank matches topActivityRanks for char " + entry.characterId());
      }

      check(PartyAndRankActivity.topActivityRanks(dao, "EVENT_ORDER", 0).isEmpty(), "limit 0 returns empty");
      check(PartyAndRankActivity.topActivityRanks(dao, "EVENT_ORDER", -1).isEmpty(), "negative limit returns empty");
      check(PartyAndRankActivity.topActivityRanks(dao, "EVENT_ORDER", 2).size() == 2, "limit 2 truncates list");
      check(PartyAndRankActivity.queryMyActivityRank(dao, "EVENT_ORDER", 0) == null, "characterId <= 0 returns null");

      for (int i = 1; i <= 205; i++) {
        PartyAndRankActivity.addActivityScore(dao, "EVENT_CAP", i, "Player" + i, i);
      }
      check(PartyAndRankActivity.topActivityRanks(dao, "EVENT_CAP", 300).size() == 200, "limit > 200 capped at 200");
    }
  }

  private static void insertExactRow(
      Database db, String activityId, int characterId, String name, long score, long updatedAt)
      throws Exception {
    String sql =
        "INSERT INTO p12_activity_rank(activity_id,character_id,actor_name,score,updated_at) VALUES(?,?,?,?,?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, activityId);
      ps.setInt(2, characterId);
      ps.setString(3, name);
      ps.setLong(4, score);
      ps.setLong(5, updatedAt);
      ps.executeUpdate();
    }
  }

  private static void testEmptyDbBatchModeNoSchemaCreationAndNoWriteBlock(Path dir)
      throws Exception {
    Path dbPath = dir.resolve("empty_batch.db");
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 10, 2)) {
      P12WaveStateDao dao = new P12WaveStateDao(db, engine);
      check(countTables(db) == 0L, "fresh batch db starts with 0 tables");

      var top = PartyAndRankActivity.topActivityRanks(dao, "EVENT_EMPTY_BATCH", 10);
      var mine = PartyAndRankActivity.queryMyActivityRank(dao, "EVENT_EMPTY_BATCH", 101);
      var runState = SoloRaidDirector.queryRunState(dao, 101L, "Raid_Region_A", "2026-W18");
      boolean locked = SoloRaidDirector.isWeeklyLocked(dao, 101L, "Raid_Region_A", "2026-W18");

      check(top.isEmpty(), "empty batch db topActivityRanks returns empty list");
      check(mine == null, "empty batch db queryMyActivityRank returns null");
      check(runState == null, "empty batch db queryRunState returns null");
      check(!locked, "empty batch db isWeeklyLocked returns false");
      check(countTables(db) == 0L, "batch mode read-only queries must not create tables on empty db");

      CountDownLatch writerBusy = new CountDownLatch(1);
      CountDownLatch releaseWriter = new CountDownLatch(1);
      CompletableFuture<Void> blockingWrite =
          engine.submit(
              true,
              conn -> {
                writerBusy.countDown();
                releaseWriter.await(2, TimeUnit.SECONDS);
                return null;
              });
      try {
        check(writerBusy.await(5, TimeUnit.SECONDS), "batch writer thread entered blocking job (empty db)");

        long startNanos = System.nanoTime();
        var busyTop = PartyAndRankActivity.topActivityRanks(dao, "EVENT_EMPTY_BATCH", 10);
        var busyMine = PartyAndRankActivity.queryMyActivityRank(dao, "EVENT_EMPTY_BATCH", 101);
        var busyRunState = SoloRaidDirector.queryRunState(dao, 101L, "Raid_Region_A", "2026-W18");
        boolean busyLocked = SoloRaidDirector.isWeeklyLocked(dao, 101L, "Raid_Region_A", "2026-W18");
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        check(elapsedMs < 500L, "empty batch db reads did not block on busy writer (" + elapsedMs + "ms)");
        check(busyTop.isEmpty(), "busy writer empty batch db topActivityRanks returns empty list");
        check(busyMine == null, "busy writer empty batch db queryMyActivityRank returns null");
        check(busyRunState == null, "busy writer empty batch db queryRunState returns null");
        check(!busyLocked, "busy writer empty batch db isWeeklyLocked returns false");
        check(countTables(db) == 0L, "busy writer empty batch db read-only queries created 0 tables");
      } finally {
        releaseWriter.countDown();
        blockingWrite.get(5, TimeUnit.SECONDS);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("party-rank-ro-reg-");
    try {
      testEmptyDbDirectModeNoSchemaCreation(tmpDir);
      testDirectWalWriteLockDoesNotBlockReads(tmpDir);
      testBatchEngineBusyWriterUsesReadPool(tmpDir);
      testRankingOrderingTiesConsistencyAndLimitCap(tmpDir);
      testEmptyDbBatchModeNoSchemaCreationAndNoWriteBlock(tmpDir);
      System.out.println("PartyAndRankReadOnlyRegression PASSED (" + assertions + " assertions)");
    } finally {
      try (var walk = Files.walk(tmpDir)) {
        walk.sorted((a, b) -> b.compareTo(a))
            .forEach(
                p -> {
                  try {
                    Files.deleteIfExists(p);
                  } catch (Exception ignored) {
                    // Best-effort temp directory cleanup
                  }
                });
      }
    }
  }
}
