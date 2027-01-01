// 【模块职责】回归验证 PartyAndRankActivity.loadMyActivityRank 单条原子 CTE 查询的并发快照一致性与排序契约。
// 【上游入口与下游输出】在独立临时 SQLite 库中并发调用 addActivityScore 与 queryMyActivityRank，覆盖直连与批处理模式。
// 【线程模型与不变量】严禁触碰正式库；单人榜并发加分期间禁止出现 rank > 1 幻影名次，多人榜名次始终落在 [1, N]。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 PartyAndRankActivity 排名查询后构建 server.jar 并运行本回归类。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;

public final class PartyAndRankConcurrentRankRegression {
  private static final int SINGLE_PLAYER_WRITES = 600;
  private static final int MULTI_PLAYER_COUNT = 5;
  private static final int MULTI_PLAYER_WRITES_EACH = 120;
  private static int assertions;

  private PartyAndRankConcurrentRankRegression() {}

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static void testSinglePlayerConcurrentDirectMode(Path dir) throws Exception {
    Path dbPath = dir.resolve("concurrent_single_direct.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      runSinglePlayerConcurrentProbe(dao, "EVENT_SINGLE_DIRECT", "direct");
    }
  }

  private static void testSinglePlayerConcurrentBatchMode(Path dir) throws Exception {
    Path dbPath = dir.resolve("concurrent_single_batch.db");
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 10, 2)) {
      P12WaveStateDao dao = new P12WaveStateDao(db, engine);
      runSinglePlayerConcurrentProbe(dao, "EVENT_SINGLE_BATCH", "batch");
    }
  }

  private static void runSinglePlayerConcurrentProbe(
      P12WaveStateDao dao, String activityId, String modeLabel) throws Exception {
    var seed = PartyAndRankActivity.addActivityScore(dao, activityId, 1, "SoloHero", 10);
    check(seed != null && seed.rank() == 1 && seed.score() == 10, modeLabel + " seed rank=1");

    CountDownLatch startGate = new CountDownLatch(1);
    AtomicBoolean writerDone = new AtomicBoolean(false);
    AtomicInteger totalReads = new AtomicInteger();
    AtomicInteger phantomRankGt1Hits = new AtomicInteger();
    AtomicInteger unexpectedNulls = new AtomicInteger();
    AtomicReference<Throwable> threadError = new AtomicReference<>();

    Thread writer =
        Thread.ofPlatform()
            .name("rank-writer-" + modeLabel)
            .start(
                () ->
                    runSingleWriter(
                        dao, activityId, startGate, writerDone, threadError));
    Thread reader =
        Thread.ofPlatform()
            .name("rank-reader-" + modeLabel)
            .start(
                () ->
                    runSingleReader(
                        dao,
                        activityId,
                        startGate,
                        writerDone,
                        totalReads,
                        phantomRankGt1Hits,
                        unexpectedNulls,
                        threadError));

    startGate.countDown();
    writer.join(30_000);
    reader.join(30_000);

    check(!writer.isAlive() && !reader.isAlive(), modeLabel + " threads finished within timeout");
    check(threadError.get() == null, modeLabel + " no thread error: " + threadError.get());
    check(totalReads.get() > 0, modeLabel + " executed concurrent reads (" + totalReads.get() + ")");
    check(
        unexpectedNulls.get() == 0,
        modeLabel + " had zero null reads (got " + unexpectedNulls.get() + ")");
    check(
        phantomRankGt1Hits.get() == 0,
        modeLabel + " phantomRankGt1Hits == 0 (got " + phantomRankGt1Hits.get() + ")");

    long expectedFinalScore = 10L + SINGLE_PLAYER_WRITES * 5L;
    var finalEntry = PartyAndRankActivity.queryMyActivityRank(dao, activityId, 1);
    check(
        finalEntry != null
            && finalEntry.rank() == 1
            && finalEntry.score() == expectedFinalScore,
        modeLabel + " final rank=1 and score=" + expectedFinalScore);
    System.out.println(
        "  [" + modeLabel + "] reads=" + totalReads.get()
            + " phantomRankGt1Hits=" + phantomRankGt1Hits.get());
  }

  private static void runSingleWriter(
      P12WaveStateDao dao,
      String activityId,
      CountDownLatch startGate,
      AtomicBoolean writerDone,
      AtomicReference<Throwable> threadError) {
    try {
      startGate.await(5, TimeUnit.SECONDS);
      for (int i = 0; i < SINGLE_PLAYER_WRITES; i++) {
        var updated = PartyAndRankActivity.addActivityScore(dao, activityId, 1, "SoloHero", 5);
        if (updated == null || updated.rank() != 1) {
          throw new AssertionError("addActivityScore returned invalid single-player rank: " + updated);
        }
      }
    } catch (Throwable err) {
      threadError.compareAndSet(null, err);
    } finally {
      writerDone.set(true);
    }
  }

  private static void runSingleReader(
      P12WaveStateDao dao,
      String activityId,
      CountDownLatch startGate,
      AtomicBoolean writerDone,
      AtomicInteger totalReads,
      AtomicInteger phantomRankGt1Hits,
      AtomicInteger unexpectedNulls,
      AtomicReference<Throwable> threadError) {
    try {
      startGate.await(5, TimeUnit.SECONDS);
      while (!writerDone.get()) {
        var entry = PartyAndRankActivity.queryMyActivityRank(dao, activityId, 1);
        totalReads.incrementAndGet();
        if (entry == null) {
          unexpectedNulls.incrementAndGet();
        } else if (entry.rank() > 1) {
          phantomRankGt1Hits.incrementAndGet();
        }
      }
    } catch (Throwable err) {
      threadError.compareAndSet(null, err);
    }
  }

  private static void testMultiPlayerConcurrentBounds(Path dir) throws Exception {
    Path dbPath = dir.resolve("concurrent_multi_batch.db");
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 10, 2)) {
      P12WaveStateDao dao = new P12WaveStateDao(db, engine);
      String activityId = "EVENT_MULTI";
      for (int cid = 1; cid <= MULTI_PLAYER_COUNT; cid++) {
        PartyAndRankActivity.addActivityScore(dao, activityId, cid, "Hero" + cid, 10);
      }

      CountDownLatch startGate = new CountDownLatch(1);
      AtomicBoolean writersDone = new AtomicBoolean(false);
      AtomicInteger readCount = new AtomicInteger();
      AtomicInteger outOfBounds = new AtomicInteger();
      AtomicReference<Throwable> error = new AtomicReference<>();

      List<Thread> writers = new ArrayList<>();
      for (int cid = 1; cid <= MULTI_PLAYER_COUNT; cid++) {
        int playerId = cid;
        writers.add(
            Thread.ofPlatform()
                .name("multi-writer-" + playerId)
                .start(() -> runMultiWriter(dao, activityId, playerId, startGate, error)));
      }
      Thread reader =
          Thread.ofPlatform()
              .name("multi-reader")
              .start(
                  () ->
                      runMultiReader(
                          dao, activityId, startGate, writersDone, readCount, outOfBounds, error));

      startGate.countDown();
      for (Thread w : writers) {
        w.join(30_000);
      }
      writersDone.set(true);
      reader.join(30_000);

      check(error.get() == null, "multi-player concurrent test had no errors: " + error.get());
      check(readCount.get() > 0, "multi-player reader executed reads (" + readCount.get() + ")");
      check(outOfBounds.get() == 0, "multi-player ranks always within [1, " + MULTI_PLAYER_COUNT + "]");

      var top = PartyAndRankActivity.topActivityRanks(dao, activityId, 10);
      check(top.size() == MULTI_PLAYER_COUNT, "all multi-player entries present");
      for (var entry : top) {
        var mine = PartyAndRankActivity.queryMyActivityRank(dao, activityId, entry.characterId());
        check(mine != null && mine.equals(entry), "post-concurrency rank matches topActivityRanks");
      }
    }
  }

  private static void runMultiWriter(
      P12WaveStateDao dao,
      String activityId,
      int characterId,
      CountDownLatch startGate,
      AtomicReference<Throwable> error) {
    try {
      startGate.await(5, TimeUnit.SECONDS);
      for (int i = 0; i < MULTI_PLAYER_WRITES_EACH; i++) {
        var res =
            PartyAndRankActivity.addActivityScore(
                dao, activityId, characterId, "Hero" + characterId, (i % 7) + 1);
        if (res == null || res.rank() < 1 || res.rank() > MULTI_PLAYER_COUNT) {
          throw new AssertionError("write returned out-of-bounds rank: " + res);
        }
      }
    } catch (Throwable err) {
      error.compareAndSet(null, err);
    }
  }

  private static void runMultiReader(
      P12WaveStateDao dao,
      String activityId,
      CountDownLatch startGate,
      AtomicBoolean writersDone,
      AtomicInteger readCount,
      AtomicInteger outOfBounds,
      AtomicReference<Throwable> error) {
    try {
      startGate.await(5, TimeUnit.SECONDS);
      int idx = 0;
      while (!writersDone.get()) {
        int cid = (idx++ % MULTI_PLAYER_COUNT) + 1;
        var entry = PartyAndRankActivity.queryMyActivityRank(dao, activityId, cid);
        readCount.incrementAndGet();
        if (entry == null || entry.rank() < 1 || entry.rank() > MULTI_PLAYER_COUNT) {
          outOfBounds.incrementAndGet();
        }
      }
    } catch (Throwable err) {
      error.compareAndSet(null, err);
    }
  }

  private static void testEmptyAndUnrankedReturnsNull(Path dir) throws Exception {
    Path dbPath = dir.resolve("empty_unranked.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      check(
          PartyAndRankActivity.queryMyActivityRank(dao, "EVENT_EMPTY", 1) == null,
          "empty leaderboard returns null");
      PartyAndRankActivity.addActivityScore(dao, "EVENT_A", 10, "RankedPlayer", 100);
      check(
          PartyAndRankActivity.queryMyActivityRank(dao, "EVENT_A", 99) == null,
          "unranked character in populated activity returns null");
      check(
          PartyAndRankActivity.queryMyActivityRank(dao, "EVENT_B", 10) == null,
          "character ranked only in another activity returns null");
    }
  }

  private static void testTieBreakingAndTopConsistency(Path dir) throws Exception {
    Path dbPath = dir.resolve("tie_breaking.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      PartyAndRankActivity.addActivityScore(dao, "EVENT_TIE", 10, "Lowest", 50);
      insertExactRow(db, "EVENT_TIE", 2, "TopScore", 500, 3000L);
      insertExactRow(db, "EVENT_TIE", 5, "TieEarlierTs", 300, 1000L);
      insertExactRow(db, "EVENT_TIE", 4, "TieSameTsLowId", 300, 2000L);
      insertExactRow(db, "EVENT_TIE", 6, "TieSameTsHighId", 300, 2000L);

      var top = PartyAndRankActivity.topActivityRanks(dao, "EVENT_TIE", 10);
      check(top.size() == 5, "5 tie-test rows present");
      check(top.get(0).characterId() == 2 && top.get(0).rank() == 1, "rank 1 highest score");
      check(top.get(1).characterId() == 5 && top.get(1).rank() == 2, "rank 2 earlier updated_at");
      check(top.get(2).characterId() == 4 && top.get(2).rank() == 3, "rank 3 lower character_id");
      check(top.get(3).characterId() == 6 && top.get(3).rank() == 4, "rank 4 higher character_id");
      check(top.get(4).characterId() == 10 && top.get(4).rank() == 5, "rank 5 lowest score");

      for (var entry : top) {
        var mine = PartyAndRankActivity.queryMyActivityRank(dao, "EVENT_TIE", entry.characterId());
        check(
            mine != null && mine.equals(entry),
            "queryMyActivityRank matches topActivityRanks for char " + entry.characterId());
      }
    }
  }

  private static void testAddActivityScoreWriteTxnRankAccuracy(Path dir) throws Exception {
    Path dbPath = dir.resolve("write_txn_rank.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      var r1 = PartyAndRankActivity.addActivityScore(dao, "EVENT_TXN", 1, "Alpha", 100);
      check(r1.rank() == 1 && r1.score() == 100, "first insert returns rank 1");

      var r2 = PartyAndRankActivity.addActivityScore(dao, "EVENT_TXN", 2, "Beta", 250);
      check(r2.rank() == 1 && r2.score() == 250, "higher score overtakes to rank 1");

      var r3 = PartyAndRankActivity.addActivityScore(dao, "EVENT_TXN", 3, "Gamma", 150);
      check(r3.rank() == 2 && r3.score() == 150, "middle score returns rank 2");

      var r1Boost = PartyAndRankActivity.addActivityScore(dao, "EVENT_TXN", 1, "Alpha", 200);
      check(r1Boost.rank() == 1 && r1Boost.score() == 300, "accumulated overtake returns rank 1");

      var top = PartyAndRankActivity.topActivityRanks(dao, "EVENT_TXN", 10);
      check(
          top.size() == 3
              && top.get(0).characterId() == 1
              && top.get(1).characterId() == 2
              && top.get(2).characterId() == 3,
          "write transaction ranks match final leaderboard order");
    }
  }

  private static void insertExactRow(
      Database db, String activityId, int characterId, String name, long score, long updatedAt)
      throws Exception {
    String sql =
        "INSERT INTO p12_activity_rank(activity_id,character_id,actor_name,score,updated_at) "
            + "VALUES(?,?,?,?,?)";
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

  private static void deleteTree(Path root) throws Exception {
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a))
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (Exception err) {
                  System.err.println("Warning: failed to delete temp path " + p + ": " + err);
                }
              });
    }
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("party-rank-concurrent-reg-");
    try {
      testSinglePlayerConcurrentDirectMode(tmpDir);
      testSinglePlayerConcurrentBatchMode(tmpDir);
      testMultiPlayerConcurrentBounds(tmpDir);
      testEmptyAndUnrankedReturnsNull(tmpDir);
      testTieBreakingAndTopConsistency(tmpDir);
      testAddActivityScoreWriteTxnRankAccuracy(tmpDir);
      System.out.println(
          "PartyAndRankConcurrentRankRegression PASSED (" + assertions + " assertions)");
    } finally {
      deleteTree(tmpDir);
    }
  }
}
