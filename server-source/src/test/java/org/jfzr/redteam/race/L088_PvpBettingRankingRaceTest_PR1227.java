// 【模块职责】验证 L088_RankingArchiveSealGuard 持久赛季封板、Check 3 二次归档阻断与 32 线程并发归档+领奖齐射不变量。
// 【上游入口与下游输出】独立调用 L088_RankingArchiveSealGuard 与 P12WaveStateDao，使用临时 SQLite WAL 库并在退出时清理。
// 【线程模型与不变量】32 线程通过 CountDownLatch 同步齐射；验证 second_archive_inserted_rows == 0 且每赛季每分组第 1 名核销数严格恒等于 1。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L088_RankingArchiveSealGuard 或 SQLite 写事务逻辑后重新运行本测试。
package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.pvp.RankingPersistenceService;
import org.jfzr.redteam.guards.L088_RankingArchiveSealGuard;

public final class L088_PvpBettingRankingRaceTest_PR1227 {
  private static final int CONCURRENCY_THREADS = 32;
  private static final String SEASON_2026W52 = "2026W52";
  private static final String STAGE_KIRENOS = RankingPersistenceService.STAGE_GROUP_KIRENOS;
  private static final String STAGE_GLOBAL = RankingPersistenceService.STAGE_GROUP_GLOBAL;
  private static int assertions;

  private L088_PvpBettingRankingRaceTest_PR1227() {}

  public static void main(String[] args) throws Exception {
    runWithTempDb("empty-and-unit", L088_PvpBettingRankingRaceTest_PR1227::verifyEmptyDbAndUnitGuards);
    runWithTempDb("check3-repro", L088_PvpBettingRankingRaceTest_PR1227::verifyCheck3ReproBlocked);
    runWithTempDb("race-32-threads", L088_PvpBettingRankingRaceTest_PR1227::verify32ThreadConcurrentSalvo);
    runWithTempDb("initial-seal-32", L088_PvpBettingRankingRaceTest_PR1227::verify32ThreadInitialSealRace);
    System.out.println("PASS: L088_PvpBettingRankingRaceTest assertions=" + assertions);
  }

  @FunctionalInterface
  private interface DbCase {
    void run(Database db, P12WaveStateDao dao) throws Exception;
  }

  private static void runWithTempDb(String label, DbCase testCase) throws Exception {
    Path dir = Files.createTempDirectory("l088-" + label + "-");
    Path dbPath = dir.resolve("l088.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      testCase.run(db, dao);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir.resolve("l088.db-wal"));
      Files.deleteIfExists(dir.resolve("l088.db-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L088_PvpBettingRankingRaceTest failed: " + message);
    }
  }

  private static void verifyEmptyDbAndUnitGuards(Database db, P12WaveStateDao dao) throws Exception {
    try (Connection conn = db.open()) {
      check(L088_RankingArchiveSealGuard.resolveLatestSealedSeasonInTx(conn) == null,
          "empty db returns null latest sealed season");
      check(!L088_RankingArchiveSealGuard.isSeasonSealedInTx(conn, SEASON_2026W52),
          "empty db reports season unsealed");
      check(!tableExists(conn, L088_RankingArchiveSealGuard.TABLE_SEASON_SEAL),
          "read-only check does not create seal table");
    }

    dao.runAtomic(true, conn -> {
      check(!L088_RankingArchiveSealGuard.sealSeasonOnceInTx(conn, null, 1000L), "null season rejected");
      check(!L088_RankingArchiveSealGuard.sealSeasonOnceInTx(conn, "CURRENT", 1000L), "CURRENT rejected");
      check(!L088_RankingArchiveSealGuard.sealSeasonOnceInTx(conn, "bad season!", 1000L), "bad chars rejected");
      check(!L088_RankingArchiveSealGuard.claimArchivedRankOnceInTx(conn, SEASON_2026W52, STAGE_KIRENOS, 101, 1),
          "unsealed season claim rejected");

      check(L088_RankingArchiveSealGuard.sealSeasonOnceInTx(conn, "2026W51", 1_000L), "seal 2026W51 first");
      check(!L088_RankingArchiveSealGuard.sealSeasonOnceInTx(conn, "2026W51", 2_000L), "seal 2026W51 second denied");
      check(L088_RankingArchiveSealGuard.sealSeasonOnceInTx(conn, SEASON_2026W52, 3_000L), "seal 2026W52 first");
      check(SEASON_2026W52.equals(L088_RankingArchiveSealGuard.resolveLatestSealedSeasonInTx(conn)),
          "latest sealed season resolves to 2026W52");

      check(!L088_RankingArchiveSealGuard.claimArchivedRankOnceInTx(conn, SEASON_2026W52, "", 101, 1),
          "blank stage group rejected");
      check(!L088_RankingArchiveSealGuard.claimArchivedRankOnceInTx(conn, SEASON_2026W52, STAGE_KIRENOS, 0, 1),
          "zero characterId rejected");
      check(!L088_RankingArchiveSealGuard.claimArchivedRankOnceInTx(conn, SEASON_2026W52, STAGE_KIRENOS, 101, 0),
          "zero rank rejected");

      check(L088_RankingArchiveSealGuard.claimArchivedRankOnceInTx(conn, SEASON_2026W52, STAGE_KIRENOS, 101, 1),
          "first rank1 claim succeeds");
      check(!L088_RankingArchiveSealGuard.claimArchivedRankOnceInTx(conn, SEASON_2026W52, STAGE_KIRENOS, 102, 1),
          "second char same rank rejected");
      check(!L088_RankingArchiveSealGuard.claimArchivedRankOnceInTx(conn, SEASON_2026W52, STAGE_KIRENOS, 101, 2),
          "same char different rank rejected");
      check(L088_RankingArchiveSealGuard.claimArchivedRankOnceInTx(conn, SEASON_2026W52, STAGE_GLOBAL, 102, 1),
          "independent stage group rank1 allowed");
      return null;
    });
  }

  private static void verifyCheck3ReproBlocked(Database db, P12WaveStateDao dao) throws Exception {
    dao.runAtomic(true, conn -> {
      RankingPersistenceService.ensureSchema(conn);
      upsertCurrentDps(conn, 1001, "ChampionA", STAGE_KIRENOS, 100_000L, 45_000L, 1_000L);
      return null;
    });

    int firstArchiveInserted = dao.runAtomic(
        true, conn -> L088_RankingArchiveSealGuard.archiveCurrentSeasonSealedInTx(conn, SEASON_2026W52, 10_000L));
    check(firstArchiveInserted == 1, "first archive inserted 1 row");

    dao.runAtomic(true, conn -> {
      upsertCurrentDps(conn, 1002, "LateChallengerB", STAGE_KIRENOS, 500_000L, 30_000L, 20_000L);
      return null;
    });

    int secondArchiveInserted = dao.runAtomic(
        true, conn -> L088_RankingArchiveSealGuard.archiveCurrentSeasonSealedInTx(conn, SEASON_2026W52, 20_000L));
    check(secondArchiveInserted == 0, "second_archive_inserted_rows == 0");

    boolean claimA = atomicClaimLatest(dao, STAGE_KIRENOS, 1001);
    boolean claimB = atomicClaimLatest(dao, STAGE_KIRENOS, 1002);
    check(claimA, "original champion A claims rank 1");
    check(!claimB, "late challenger B cannot claim rank 1");

    try (Connection conn = db.open()) {
      check(countArchivedRows(conn, SEASON_2026W52, STAGE_KIRENOS) == 1, "2026W52 snapshot immutable");
      check(countClaimedRank1(conn, SEASON_2026W52, STAGE_KIRENOS) == 1,
          "rank1_champions_same_season == 1");
    }
  }

  private static void verify32ThreadConcurrentSalvo(Database db, P12WaveStateDao dao) throws Exception {
    dao.runAtomic(true, conn -> {
      RankingPersistenceService.ensureSchema(conn);
      L088_RankingArchiveSealGuard.ensureSchema(conn);
      upsertCurrentDps(conn, 2001, "KirenosChamp", STAGE_KIRENOS, 250_000L, 40_000L, 1_000L);
      upsertCurrentDps(conn, 2002, "KirenosRunner", STAGE_KIRENOS, 200_000L, 42_000L, 1_000L);
      upsertCurrentDps(conn, 3001, "GlobalChamp", STAGE_GLOBAL, 999_000L, 25_000L, 1_000L);
      return null;
    });

    int initialArchived = dao.runAtomic(
        true, conn -> L088_RankingArchiveSealGuard.archiveCurrentSeasonSealedInTx(conn, SEASON_2026W52, 50_000L));
    check(initialArchived == 3, "initial sealed archive captures 3 rows");

    CountDownLatch ready = new CountDownLatch(CONCURRENCY_THREADS);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger secondArchiveInsertedTotal = new AtomicInteger();
    AtomicInteger kirenosRank1Wins = new AtomicInteger();
    AtomicInteger globalRank1Wins = new AtomicInteger();
    AtomicReference<Throwable> firstError = new AtomicReference<>();

    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY_THREADS);
    try {
      for (int i = 0; i < CONCURRENCY_THREADS; i++) {
        final int workerId = i;
        pool.submit(() -> runRaceWorker(
            dao, workerId, ready, start, secondArchiveInsertedTotal,
            kirenosRank1Wins, globalRank1Wins, firstError));
      }
      check(ready.await(10, TimeUnit.SECONDS), "all 32 threads ready");
      start.countDown();
      pool.shutdown();
      check(pool.awaitTermination(30, TimeUnit.SECONDS), "all 32 threads terminated cleanly");
    } finally {
      pool.shutdownNow();
    }

    if (firstError.get() != null) {
      throw new AssertionError("Concurrent 32-thread salvo encountered error", firstError.get());
    }
    check(secondArchiveInsertedTotal.get() == 0, "concurrent second_archive_inserted_rows == 0");
    check(kirenosRank1Wins.get() == 1, "concurrent KIRENOS rank1 wins == 1");
    check(globalRank1Wins.get() == 1, "concurrent GLOBAL rank1 wins == 1");

    try (Connection conn = db.open()) {
      check(countArchivedRows(conn, SEASON_2026W52, STAGE_KIRENOS) == 2,
          "KIRENOS archived snapshot stayed frozen at 2 rows");
      check(countArchivedRows(conn, SEASON_2026W52, STAGE_GLOBAL) == 1,
          "GLOBAL archived snapshot stayed frozen at 1 row");
      check(countClaimedRank1(conn, SEASON_2026W52, STAGE_KIRENOS) == 1,
          "KIRENOS rank1_champions_same_season == 1");
      check(countClaimedRank1(conn, SEASON_2026W52, STAGE_GLOBAL) == 1,
          "GLOBAL rank1_champions_same_season == 1");
      check(countDuplicateClaims(conn) == 0, "zero duplicate rank or character claims");
    }
  }

  private static void verify32ThreadInitialSealRace(Database db, P12WaveStateDao dao) throws Exception {
    dao.runAtomic(true, conn -> {
      RankingPersistenceService.ensureSchema(conn);
      L088_RankingArchiveSealGuard.ensureSchema(conn);
      upsertCurrentDps(conn, 5001, "InitChamp", STAGE_KIRENOS, 300_000L, 35_000L, 1_000L);
      return null;
    });

    CountDownLatch ready = new CountDownLatch(CONCURRENCY_THREADS);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger sealWinners = new AtomicInteger();
    AtomicInteger totalClaimWins = new AtomicInteger();
    AtomicReference<Throwable> firstError = new AtomicReference<>();

    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY_THREADS);
    try {
      for (int i = 0; i < CONCURRENCY_THREADS; i++) {
        final int workerId = i;
        pool.submit(() -> runInitialSealWorker(
            dao, workerId, ready, start, sealWinners, totalClaimWins, firstError));
      }
      check(ready.await(10, TimeUnit.SECONDS), "all 32 initial-seal threads ready");
      start.countDown();
      pool.shutdown();
      check(pool.awaitTermination(30, TimeUnit.SECONDS), "initial-seal 32 threads terminated");
    } finally {
      pool.shutdownNow();
    }

    if (firstError.get() != null) {
      throw new AssertionError("Initial-seal 32-thread race failed", firstError.get());
    }
    check(sealWinners.get() == 1, "exactly 1 thread wins initial 2026W52 seal");
    if (totalClaimWins.get() == 0) {
      check(atomicClaimLatest(dao, STAGE_KIRENOS, 5001), "post-seal claim succeeds once");
      totalClaimWins.incrementAndGet();
    }
    check(totalClaimWins.get() == 1, "initial-seal race produces exactly 1 rank1 winner");

    try (Connection conn = db.open()) {
      check(countClaimedRank1(conn, SEASON_2026W52, STAGE_KIRENOS) == 1,
          "initial-seal KIRENOS rank1_champions_same_season == 1");
      check(countDuplicateClaims(conn) == 0, "initial-seal zero duplicate claims");
    }
  }

  private static void runInitialSealWorker(
      P12WaveStateDao dao,
      int workerId,
      CountDownLatch ready,
      CountDownLatch start,
      AtomicInteger sealWinners,
      AtomicInteger totalClaimWins,
      AtomicReference<Throwable> firstError) {
    try {
      ready.countDown();
      start.await();
      if (workerId < CONCURRENCY_THREADS / 2) {
        int inserted = dao.runAtomic(
            true, conn -> L088_RankingArchiveSealGuard.archiveCurrentSeasonSealedInTx(
                conn, SEASON_2026W52, 70_000L + workerId));
        if (inserted > 0) {
          sealWinners.incrementAndGet();
        }
        return;
      }
      if (atomicClaimLatest(dao, STAGE_KIRENOS, 5001)) {
        totalClaimWins.incrementAndGet();
      }
    } catch (Throwable failure) {
      firstError.compareAndSet(null, failure);
    }
  }

  private static void runRaceWorker(
      P12WaveStateDao dao,
      int workerId,
      CountDownLatch ready,
      CountDownLatch start,
      AtomicInteger secondArchiveInsertedTotal,
      AtomicInteger kirenosRank1Wins,
      AtomicInteger globalRank1Wins,
      AtomicReference<Throwable> firstError) {
    try {
      ready.countDown();
      start.await();
      if (workerId % 4 == 0) {
        int appended = attemptIntruderSecondArchive(dao, workerId);
        secondArchiveInsertedTotal.addAndGet(appended);
      }
      executeWorkerClaim(dao, workerId, kirenosRank1Wins, globalRank1Wins);
    } catch (Throwable failure) {
      firstError.compareAndSet(null, failure);
    }
  }

  private static int attemptIntruderSecondArchive(P12WaveStateDao dao, int workerId) {
    int challengerId = 4000 + workerId;
    return dao.runAtomic(true, conn -> {
      upsertCurrentDps(conn, challengerId, "Intruder" + workerId, STAGE_KIRENOS,
          900_000L + workerId, 10_000L, 60_000L);
      return L088_RankingArchiveSealGuard.archiveCurrentSeasonSealedInTx(
          conn, SEASON_2026W52, 60_000L + workerId);
    });
  }

  private static void executeWorkerClaim(
      P12WaveStateDao dao, int workerId,
      AtomicInteger kirenosRank1Wins, AtomicInteger globalRank1Wins) {
    if (workerId % 2 == 0) {
      int charId = (workerId % 8 == 0) ? 2002 : 2001;
      if (atomicClaimLatest(dao, STAGE_KIRENOS, charId) && charId == 2001) {
        kirenosRank1Wins.incrementAndGet();
      }
      return;
    }
    int charId = (workerId % 3 == 0) ? 3001 : 2001;
    String stage = (charId == 3001) ? STAGE_GLOBAL : STAGE_KIRENOS;
    if (!atomicClaimLatest(dao, stage, charId)) {
      return;
    }
    if (STAGE_GLOBAL.equals(stage)) {
      globalRank1Wins.incrementAndGet();
    } else {
      kirenosRank1Wins.incrementAndGet();
    }
  }

  private static boolean atomicClaimLatest(P12WaveStateDao dao, String stageGroupId, int characterId) {
    return dao.runAtomic(true, conn -> {
      String latestSeason = L088_RankingArchiveSealGuard.resolveLatestSealedSeasonInTx(conn);
      if (latestSeason == null) {
        return false;
      }
      int rank = L088_RankingArchiveSealGuard.queryArchivedRankInStageGroupInTx(
          conn, latestSeason, stageGroupId, characterId);
      if (rank <= 0) {
        return false;
      }
      return L088_RankingArchiveSealGuard.claimArchivedRankOnceInTx(
          conn, latestSeason, stageGroupId, characterId, rank);
    });
  }

  private static void upsertCurrentDps(
      Connection conn, int charId, String playerName, String stageGroupId,
      long dps, long clearTimeMs, long updatedAt) throws SQLException {
    String sql = "INSERT OR REPLACE INTO rank_dps_record("
        + "character_id,player_name,class_type,level,stage_group_id,guild_name,"
        + "dps,clear_time_ms,is_overcome,season_key,updated_at) "
        + "VALUES(?,?,?,?,?,?,?,?,?,'CURRENT',?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setString(2, playerName);
      ps.setInt(3, 1);
      ps.setInt(4, 70);
      ps.setString(5, stageGroupId);
      ps.setString(6, "Guild");
      ps.setLong(7, dps);
      ps.setLong(8, clearTimeMs);
      ps.setInt(9, 0);
      ps.setLong(10, updatedAt);
      ps.executeUpdate();
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) > 0;
      }
    }
  }

  private static int countArchivedRows(Connection conn, String seasonKey, String stageGroupId)
      throws SQLException {
    String sql = "SELECT COUNT(*) FROM rank_dps_record WHERE season_key=? AND stage_group_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, seasonKey);
      ps.setString(2, stageGroupId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countClaimedRank1(Connection conn, String seasonKey, String stageGroupId)
      throws SQLException {
    String sql = "SELECT COUNT(*) FROM l088_rank_reward_claim "
        + "WHERE season_key=? AND stage_group_id=? AND claimed_rank=1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, seasonKey);
      ps.setString(2, stageGroupId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countDuplicateClaims(Connection conn) throws SQLException {
    List<String> queries = List.of(
        "SELECT COUNT(*) FROM ("
            + "SELECT season_key, stage_group_id, claimed_rank FROM l088_rank_reward_claim "
            + "GROUP BY season_key, stage_group_id, claimed_rank HAVING COUNT(*) > 1)",
        "SELECT COUNT(*) FROM ("
            + "SELECT season_key, stage_group_id, character_id FROM l088_rank_reward_claim "
            + "GROUP BY season_key, stage_group_id, character_id HAVING COUNT(*) > 1)");
    int duplicates = 0;
    for (String sql : queries) {
      try (PreparedStatement ps = conn.prepareStatement(sql);
          ResultSet rs = ps.executeQuery()) {
        duplicates += rs.next() ? rs.getInt(1) : 0;
      }
    }
    return duplicates;
  }
}
