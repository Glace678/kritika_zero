// 【模块职责】复用 L088_RankingArchiveSealGuard 验证 2026W52 现网未接线双冠军复现与 32 线程并发归档封板/领奖核销压测。
// 【上游入口与下游输出】独立 main 入口；驱动 RankingPersistenceService、L088_RankingArchiveSealGuard 与临时 SQLite WAL 库。
// 【线程模型与不变量】32 线程 CyclicBarrier 同步齐射；同赛季仅首次封板写入生效（其余 31 路返回 0 行），第 1 名仅 1 人入账 500,000 金币（误差 0）。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L088_RankingArchiveSealGuard 或 RankingPersistenceService 归档/领奖接线后必须全量重跑本套件。
package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.RankingPersistenceService;
import org.jfzr.redteam.guards.L088_RankingArchiveSealGuard;

public final class L088_RankingArchiveDualChampionTest {
  private static final int THREADS = 32;
  private static final String SEASON_2026W52 = "2026W52";
  private static final String STAGE_KIRENOS = RankingPersistenceService.STAGE_GROUP_KIRENOS;
  private static final long RANK1_GOLD = RankingPersistenceService.KIRENOS_REWARD_GOLD_RANK_1;
  private static final long INIT_GOLD = 10_000L;
  private static final int CHAMP_A_ID = 88101;
  private static final int CHAMP_B_ID = 88102;

  private static int assertions = 0;

  private L088_RankingArchiveDualChampionTest() {}

  public static void main(String[] args) throws Exception {
    runWithTempDb("baseline-control", L088_RankingArchiveDualChampionTest::verifyBaselineControl);
    runWithTempDb("archive-seal-32", L088_RankingArchiveDualChampionTest::verify32ThreadArchiveSeal);
    runWithTempDb("reward-race-32", L088_RankingArchiveDualChampionTest::verify32ThreadRewardRace);
    runWithTempDb("replay-storm-32", L088_RankingArchiveDualChampionTest::verify32ThreadReplayStorm);
    System.out.println(
        "PASS: L088_RankingArchiveDualChampionTest assertions=" + assertions);
  }

  @FunctionalInterface
  private interface DbCase {
    void run(Database db, P12WaveStateDao dao) throws Exception;
  }

  private static void runWithTempDb(String tag, DbCase testCase) throws Exception {
    Path dir = Files.createTempDirectory("l088-r5-" + tag + "-");
    Path dbPath = dir.resolve("l088.db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      initWalletSchema(db);
      testCase.run(db, dao);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir.resolve("l088.db-wal"));
      Files.deleteIfExists(dir.resolve("l088.db-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L088_RankingArchiveDualChampionTest FAILED: " + label);
    }
  }

  /**
   * 场景 1：现网未接线对照断言（复现 c76e293b7 Check 3 双冠军派奖）。
   */
  private static void verifyBaselineControl(Database db, P12WaveStateDao dao) throws Exception {
    seedCharacter(db, CHAMP_A_ID, INIT_GOLD);
    seedCharacter(db, CHAMP_B_ID, INIT_GOLD);
    seedCurrentDps(dao, CHAMP_A_ID, "ChampA", 100_000L, 45_000L, 1_000L);

    int firstArchived = RankingPersistenceService.archiveCurrentSeason(dao, SEASON_2026W52);
    check(firstArchived == 1, "baseline first archive inserts 1 row");

    int ovA = dispatchKirenosReward(dao, CHAMP_A_ID);
    check(ovA == 0, "baseline ChampA claim Result == 0, got " + ovA);

    seedCurrentDps(dao, CHAMP_B_ID, "ChampB", 500_000L, 30_000L, 2_000L);
    int secondArchived = RankingPersistenceService.archiveCurrentSeason(dao, SEASON_2026W52);
    check(secondArchived == 1, "baseline unwired secondArchiveInserted == 1, got " + secondArchived);

    int ovB = dispatchKirenosReward(dao, CHAMP_B_ID);
    check(ovB == 0, "baseline unwired ChampB claim Result == 0, got " + ovB);

    long goldA = queryGold(db, CHAMP_A_ID);
    long goldB = queryGold(db, CHAMP_B_ID);
    int rank1Champions = queryLegacyRank1Champions(db, SEASON_2026W52);
    check(rank1Champions == 2, "baseline rank1ChampionsIn2026W52 == 2, got " + rank1Champions);
    check(
        (goldA - INIT_GOLD) + (goldB - INIT_GOLD) == RANK1_GOLD * 2L,
        "baseline dual champion total payout == 1,000,000 gold");
  }

  /**
   * 场景 2：32 线程 CyclicBarrier 并发首次封板 + 32 线程并发重入归档压测。
   */
  private static void verify32ThreadArchiveSeal(Database db, P12WaveStateDao dao) throws Exception {
    dao.runAtomic(true, conn -> {
      RankingPersistenceService.ensureSchema(conn);
      L088_RankingArchiveSealGuard.ensureSchema(conn);
      upsertCurrentDpsInTx(conn, CHAMP_A_ID, "ChampA", 100_000L, 45_000L, 1_000L);
      return null;
    });

    AtomicInteger initialWinners = new AtomicInteger();
    AtomicInteger initialZeroReturns = new AtomicInteger();
    runBarrier32(tid -> {
      int inserted = dao.runAtomic(true, conn ->
          L088_RankingArchiveSealGuard.archiveCurrentSeasonSealedInTx(
              conn, SEASON_2026W52, 10_000L + tid));
      if (inserted == 1) {
        initialWinners.incrementAndGet();
      } else if (inserted == 0) {
        initialZeroReturns.incrementAndGet();
      }
    });
    check(initialWinners.get() == 1, "initial 32-thread seal strictly 1 winner");
    check(initialZeroReturns.get() == THREADS - 1, "remaining 31 threads return 0 rows");

    AtomicInteger reentrantInsertedTotal = new AtomicInteger();
    runBarrier32(tid -> {
      int challengerId = 90_000 + tid;
      int inserted = dao.runAtomic(true, conn -> {
        upsertCurrentDpsInTx(
            conn, challengerId, "Challenger" + tid, 500_000L + tid, 20_000L, 20_000L + tid);
        return L088_RankingArchiveSealGuard.archiveCurrentSeasonSealedInTx(
            conn, SEASON_2026W52, 20_000L + tid);
      });
      reentrantInsertedTotal.addAndGet(inserted);
    });

    check(reentrantInsertedTotal.get() == 0, "32-thread post-seal reentrant archive inserts 0 rows");
    check(countSeasonRows(db, SEASON_2026W52) == 1, "2026W52 archived snapshot remains immutable");
    check(countSeasonRows(db, "CURRENT") == 1 + THREADS, "new DPS only updates CURRENT season");
  }

  /**
   * 场景 3：32 线程并发重入归档与 ChampA/ChampB 领奖抢跑压测。
   */
  private static void verify32ThreadRewardRace(Database db, P12WaveStateDao dao) throws Exception {
    seedCharacter(db, CHAMP_A_ID, INIT_GOLD);
    seedCharacter(db, CHAMP_B_ID, INIT_GOLD);
    dao.runAtomic(true, conn -> {
      RankingPersistenceService.ensureSchema(conn);
      L088_RankingArchiveSealGuard.ensureSchema(conn);
      upsertCurrentDpsInTx(conn, CHAMP_A_ID, "ChampA", 100_000L, 45_000L, 1_000L);
      int archived = L088_RankingArchiveSealGuard.archiveCurrentSeasonSealedInTx(
          conn, SEASON_2026W52, 10_000L);
      check(archived == 1, "pre-race sealed archive inserts 1 row");
      return null;
    });

    AtomicInteger reentrantRows = new AtomicInteger();
    AtomicInteger successClaims = new AtomicInteger();
    AtomicInteger rejectedClaims = new AtomicInteger();
    runBarrier32(tid -> {
      if (tid % 4 == 0) {
        int rows = dao.runAtomic(true, conn -> {
          upsertCurrentDpsInTx(conn, CHAMP_B_ID, "ChampB", 500_000L + tid, 25_000L, 30_000L + tid);
          return L088_RankingArchiveSealGuard.archiveCurrentSeasonSealedInTx(
              conn, SEASON_2026W52, 30_000L + tid);
        });
        reentrantRows.addAndGet(rows);
      }
      int actorId = (tid % 4 == 0) ? CHAMP_B_ID : CHAMP_A_ID;
      boolean credited = claimSealedRank1AndCreditGold(dao, actorId);
      if (credited) {
        successClaims.incrementAndGet();
      } else {
        rejectedClaims.incrementAndGet();
      }
    });

    assertSingleChampionPayout(db, reentrantRows.get(), successClaims.get(), rejectedClaims.get());
  }

  /**
   * 场景 4：同角色 32 线程领奖重放攻击压测（验证仅首个事务核销入账，其余 31 路全部被拒）。
   */
  private static void verify32ThreadReplayStorm(Database db, P12WaveStateDao dao) throws Exception {
    seedCharacter(db, CHAMP_A_ID, INIT_GOLD);
    dao.runAtomic(true, conn -> {
      RankingPersistenceService.ensureSchema(conn);
      L088_RankingArchiveSealGuard.ensureSchema(conn);
      upsertCurrentDpsInTx(conn, CHAMP_A_ID, "ChampA", 120_000L, 40_000L, 1_000L);
      int archived = L088_RankingArchiveSealGuard.archiveCurrentSeasonSealedInTx(
          conn, SEASON_2026W52, 10_000L);
      check(archived == 1, "replay storm sealed archive inserts 1 row");
      return null;
    });

    AtomicInteger wins = new AtomicInteger();
    AtomicInteger rejects = new AtomicInteger();
    runBarrier32(tid -> {
      if (claimSealedRank1AndCreditGold(dao, CHAMP_A_ID)) {
        wins.incrementAndGet();
      } else {
        rejects.incrementAndGet();
      }
    });

    check(wins.get() == 1, "replay storm strictly 1 claim succeeds, got " + wins.get());
    check(rejects.get() == THREADS - 1, "replay storm strictly 31 claims rejected");
    long disbursed = queryGold(db, CHAMP_A_ID) - INIT_GOLD;
    check(disbursed == RANK1_GOLD, "replay storm exact payout 500,000 gold, got " + disbursed);
    check(countGuardedRank1Claims(db, SEASON_2026W52) == 1, "replay storm single rank1 receipt");
  }

  private static void assertSingleChampionPayout(
      Database db, int reentrantRows, int successClaims, int rejectedClaims) throws SQLException {
    check(reentrantRows == 0, "mixed race reentrant archive inserts 0 rows");
    check(successClaims == 1, "mixed race strictly 1 claim succeeds, got " + successClaims);
    check(rejectedClaims == THREADS - 1, "mixed race strictly 31 claims rejected");

    long deltaA = queryGold(db, CHAMP_A_ID) - INIT_GOLD;
    long deltaB = queryGold(db, CHAMP_B_ID) - INIT_GOLD;
    check(deltaA == RANK1_GOLD, "ChampA receives exact 500,000 gold, got " + deltaA);
    check(deltaB == 0L, "late ChampB receives 0 gold, got " + deltaB);
    check(deltaA + deltaB == RANK1_GOLD, "total disbursed == 500,000 gold (error == 0)");
    check(countGuardedRank1Claims(db, SEASON_2026W52) == 1, "l088_rank_reward_claim rank1 == 1");
    check(countSeasonRows(db, SEASON_2026W52) == 1, "2026W52 snapshot stayed frozen at 1 row");
  }

  private static boolean claimSealedRank1AndCreditGold(P12WaveStateDao dao, int characterId) {
    return dao.runAtomic(true, conn -> {
      String season = L088_RankingArchiveSealGuard.resolveLatestSealedSeasonInTx(conn);
      if (season == null) {
        return false;
      }
      int rank = L088_RankingArchiveSealGuard.queryArchivedRankInStageGroupInTx(
          conn, season, STAGE_KIRENOS, characterId);
      if (rank != 1) {
        return false;
      }
      boolean claimed = L088_RankingArchiveSealGuard.claimArchivedRankOnceInTx(
          conn, season, STAGE_KIRENOS, characterId, rank);
      if (!claimed) {
        return false;
      }
      creditGoldInTx(conn, characterId, RANK1_GOLD);
      return true;
    });
  }

  @FunctionalInterface
  private interface WorkerAction {
    void run(int threadIndex) throws Exception;
  }

  private static void runBarrier32(WorkerAction action) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    try {
      List<Callable<Void>> tasks = new ArrayList<>(THREADS);
      for (int i = 0; i < THREADS; i++) {
        final int tid = i;
        tasks.add(() -> {
          barrier.await();
          action.run(tid);
          return null;
        });
      }
      List<Future<Void>> futures = pool.invokeAll(tasks);
      for (Future<Void> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static int dispatchKirenosReward(P12WaveStateDao dao, int characterId) {
    Map<String, Object> overrides = new HashMap<>();
    Packet packet = new Packet(RankingPersistenceService.OP_KIRENOS_REWARD, new byte[0]);
    RankingPersistenceService.handlePacket(dao, characterId, null, packet, overrides);
    Object result = overrides.get("Result");
    return (result instanceof Number num) ? num.intValue() : -1;
  }

  private static void initWalletSchema(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY, "
              + "gold INTEGER NOT NULL DEFAULT 0, "
              + "delete_at INTEGER DEFAULT NULL)");
    }
  }

  private static void seedCharacter(Database db, int characterId, long gold) throws SQLException {
    String sql = "INSERT OR REPLACE INTO game_character(id, gold, delete_at) VALUES(?, ?, NULL)";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setLong(2, gold);
      ps.executeUpdate();
    }
  }

  private static void seedCurrentDps(
      P12WaveStateDao dao, int charId, String name, long dps, long clearMs, long ts) {
    dao.runAtomic(true, conn -> {
      RankingPersistenceService.ensureSchema(conn);
      upsertCurrentDpsInTx(conn, charId, name, dps, clearMs, ts);
      return null;
    });
  }

  private static void upsertCurrentDpsInTx(
      Connection conn, int charId, String name, long dps, long clearMs, long ts)
      throws SQLException {
    String sql = "INSERT OR REPLACE INTO rank_dps_record("
        + "character_id,player_name,class_type,level,stage_group_id,guild_name,"
        + "dps,clear_time_ms,is_overcome,season_key,updated_at) "
        + "VALUES(?,?,?,?,?,?,?,?,?,'CURRENT',?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setString(2, name);
      ps.setInt(3, 1);
      ps.setInt(4, 70);
      ps.setString(5, STAGE_KIRENOS);
      ps.setString(6, "RedTeam");
      ps.setLong(7, dps);
      ps.setLong(8, clearMs);
      ps.setInt(9, 0);
      ps.setLong(10, ts);
      ps.executeUpdate();
    }
  }

  private static void creditGoldInTx(Connection conn, int characterId, long amount)
      throws SQLException {
    String sql = "UPDATE game_character SET gold = gold + ? "
        + "WHERE id = ? AND delete_at IS NULL AND gold + ? <= 2147483647";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, amount);
      ps.setInt(2, characterId);
      ps.setLong(3, amount);
      if (ps.executeUpdate() != 1) {
        throw new IllegalStateException("Failed to credit gold for character " + characterId);
      }
    }
  }

  private static long queryGold(Database db, int characterId) throws SQLException {
    String sql = "SELECT gold FROM game_character WHERE id = ?";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int queryLegacyRank1Champions(Database db, String seasonKey) throws SQLException {
    String sql = "SELECT COUNT(*) FROM rank_kirenos_reward_claim "
        + "WHERE season_key = ? AND claimed_rank = 1";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, seasonKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countGuardedRank1Claims(Database db, String seasonKey) throws SQLException {
    String sql = "SELECT COUNT(*) FROM l088_rank_reward_claim "
        + "WHERE season_key = ? AND stage_group_id = ? AND claimed_rank = 1";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, seasonKey);
      ps.setString(2, STAGE_KIRENOS);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countSeasonRows(Database db, String seasonKey) throws SQLException {
    String sql = "SELECT COUNT(*) FROM rank_dps_record "
        + "WHERE season_key = ? AND stage_group_id = ?";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, seasonKey);
      ps.setString(2, STAGE_KIRENOS);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }
}
