/* 【模块职责】验证 L088 Check 6 每日奖励账本与钱包一致性、32 线程并发重领幂等、多人房投降守卫与攻城战积分边界。
 * 【上游入口与下游输出】使用隔离临时 SQLite 库验证 PvpMatchService 基线缺陷与 L088_PvpDailyAndProtocolGuard 守卫行为。
 * 【线程模型与不变量】32 线程并发竞争同一 (dayKey, characterId) 仅放行 1 次 1500 金币入账；事务回滚同时撤销账本与钱包。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L088_PvpDailyAndProtocolGuard 或每日奖励/投降/攻城规则后运行本测试。
 */
package org.jfzr.redteam;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.redteam.guards.L088_PvpDailyAndProtocolGuard;

public final class L088_PvpBettingRankingRaceTest {
  private static final long INITIAL_WALLET_GOLD = 1000L;
  private static final long EXPECTED_DAILY_WIN_GOLD =
      PvpMatchService.DAILY_PARTICIPATION_GOLD + PvpMatchService.DAILY_FIRST_WIN_GOLD;
  private static final int CONCURRENCY_THREADS = 32;

  private L088_PvpBettingRankingRaceTest() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void initCharacterTable(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, "
          + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO game_character(id, account_id, gold, dia) VALUES "
          + "(101, 1001, 1000, 0), "
          + "(102, 1002, 1000, 0), "
          + "(103, 1003, 1000, 0), "
          + "(104, 1004, 1000, 0)");
    }
  }

  /**
   * Check 6 regression:
   * 1. Confirms stock PvpMatchService.settleMatch records reward_gold=1500 while wallet stays 1000
   *    and claimDailyPvpReward returns 0.
   * 2. Verifies L088_PvpDailyAndProtocolGuard.creditDailyRewardAtomicallyInTx credits the exact
   *    1500 gold in-tx (1000 -> 2500, delta = 0 discrepancy) and blocks replays.
   */
  private static void verifyCheck6DailyRewardWalletParity(Path dir) throws Exception {
    Path dbFile = dir.resolve("l088_check6_daily_parity.sqlite");
    try (Database db = new Database(dbFile.toString())) {
      initCharacterTable(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long day1Ms = Instant.parse("2026-12-30T10:00:00Z").toEpochMilli();
      String day1Key = PvpMatchService.dayKey(day1Ms);

      var q1 = PvpMatchService.enqueue(dao, 101, "Winner101", "RANKED_1V1");
      var q2 = PvpMatchService.enqueue(dao, 102, "Loser102", "RANKED_1V1");
      check(!q1.matched() && q2.matched(), "ranked match paired");
      PvpMatchService.settleMatch(dao, q2.roomSerial(), 101, 102, false, day1Ms);

      var ledger = PvpMatchService.dailyPvpProgress(dao, 101, day1Ms);
      check(ledger.totalRewardGold() == EXPECTED_DAILY_WIN_GOLD,
          "baseline ledger reward_gold should be 1500, got " + ledger.totalRewardGold());
      long baselineWallet = queryLong(db, "SELECT gold FROM game_character WHERE id=101");
      check(baselineWallet == INITIAL_WALLET_GOLD,
          "baseline Check 6 defect reproduced: wallet stays 1000 before guard, got " + baselineWallet);
      var stockClaim = PvpMatchService.claimDailyPvpReward(dao, 101, day1Ms);
      check(!stockClaim.claimed() && stockClaim.grantedGold() == 0L,
          "baseline claimDailyPvpReward returns 0 when already flagged");

      // Wired 1-line guard credits wallet atomically in tx and matches ledger reward_gold exactly
      long creditedWinner = dao.runAtomic(true, conn ->
          L088_PvpDailyAndProtocolGuard.creditDailyRewardAtomicallyInTx(
              conn, 101, day1Key, EXPECTED_DAILY_WIN_GOLD));
      check(creditedWinner == EXPECTED_DAILY_WIN_GOLD,
          "guard should credit 1500 gold, got " + creditedWinner);
      long afterWallet = queryLong(db, "SELECT gold FROM game_character WHERE id=101");
      check(afterWallet == INITIAL_WALLET_GOLD + EXPECTED_DAILY_WIN_GOLD,
          "winner wallet should advance 1000 -> 2500, got " + afterWallet);
      check((afterWallet - INITIAL_WALLET_GOLD) == ledger.totalRewardGold(),
          "wallet delta must equal ledger reward_gold with 0 error");

      // Replay must be strictly idempotent (0 additional gold)
      long replay = dao.runAtomic(true, conn ->
          L088_PvpDailyAndProtocolGuard.creditDailyRewardAtomicallyInTx(
              conn, 101, day1Key, EXPECTED_DAILY_WIN_GOLD));
      check(replay == 0L, "replay credit must return 0, got " + replay);
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == 2500L,
          "wallet must stay 2500 after replay");

      // Incremental loser path: 500 on loss, then 1000 on first win = 1500 total
      long loserFirst = dao.runAtomic(true, conn ->
          L088_PvpDailyAndProtocolGuard.creditDailyRewardAtomicallyInTx(
              conn, 102, day1Key, PvpMatchService.DAILY_PARTICIPATION_GOLD));
      check(loserFirst == PvpMatchService.DAILY_PARTICIPATION_GOLD,
          "loser participation grant should be 500, got " + loserFirst);
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=102") == 1500L,
          "loser wallet should be 1500 after participation");

      int room2 = pairAndSettle(dao, 102, "Loser102", 101, "Winner101", day1Ms + 60_000L);
      check(room2 > 0, "second match settled");
      long loserWin = dao.runAtomic(true, conn ->
          L088_PvpDailyAndProtocolGuard.creditDailyRewardAtomicallyInTx(
              conn, 102, day1Key, PvpMatchService.DAILY_FIRST_WIN_GOLD));
      check(loserWin == PvpMatchService.DAILY_FIRST_WIN_GOLD,
          "loser first-win grant should be 1000, got " + loserWin);
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=102") == 2500L,
          "loser wallet should reach 2500 after first win");

      // Next UTC calendar day grants cleanly again
      String day2Key = PvpMatchService.dayKey(day1Ms + 86_400_000L);
      long day2Credit = dao.runAtomic(true, conn ->
          L088_PvpDailyAndProtocolGuard.creditDailyRewardAtomicallyInTx(
              conn, 101, day2Key, EXPECTED_DAILY_WIN_GOLD));
      check(day2Credit == EXPECTED_DAILY_WIN_GOLD, "next day should grant 1500 again");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == 4000L,
          "day2 wallet should reach 4000");
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  /** Verifies 32-thread concurrent replay for the same (dayKey, characterId) never double-grants. */
  private static void verify32ThreadConcurrentDailyReplay(Path dir) throws Exception {
    Path dbFile = dir.resolve("l088_32thread_race.sqlite");
    try (Database db = new Database(dbFile.toString())) {
      initCharacterTable(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      String dayKey = "2026-12-30";
      dao.runAtomic(true, conn -> {
        PvpMatchService.ensureSchema(conn);
        L088_PvpDailyAndProtocolGuard.ensureSchema(conn);
        return null;
      });

      ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY_THREADS);
      CountDownLatch ready = new CountDownLatch(CONCURRENCY_THREADS);
      CountDownLatch start = new CountDownLatch(1);
      AtomicInteger grantCount = new AtomicInteger(0);
      AtomicLong totalGranted = new AtomicLong(0L);
      List<Future<Long>> futures = new ArrayList<>(CONCURRENCY_THREADS);
      try {
        for (int i = 0; i < CONCURRENCY_THREADS; i++) {
          futures.add(pool.submit(() -> {
            ready.countDown();
            start.await();
            long granted = dao.runAtomic(true, conn ->
                L088_PvpDailyAndProtocolGuard.creditDailyRewardAtomicallyInTx(
                    conn, 103, dayKey, EXPECTED_DAILY_WIN_GOLD));
            if (granted > 0L) {
              grantCount.incrementAndGet();
              totalGranted.addAndGet(granted);
            }
            return granted;
          }));
        }
        ready.await();
        start.countDown();
        for (Future<Long> future : futures) {
          future.get();
        }
      } finally {
        pool.shutdownNow();
      }

      check(grantCount.get() == 1,
          "exactly 1 of 32 threads must win the daily grant, got " + grantCount.get());
      check(totalGranted.get() == EXPECTED_DAILY_WIN_GOLD,
          "total granted across 32 threads must be 1500, got " + totalGranted.get());
      long finalWallet = queryLong(db, "SELECT gold FROM game_character WHERE id=103");
      check(finalWallet == INITIAL_WALLET_GOLD + EXPECTED_DAILY_WIN_GOLD,
          "32-thread race wallet must be 2500 (zero double grant), got " + finalWallet);
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  /** Verifies rollback atomicity and fail-closed behavior on missing character or invalid args. */
  private static void verifyTransactionRollbackAndFailClosed(Path dir) throws Exception {
    Path dbFile = dir.resolve("l088_tx_rollback.sqlite");
    try (Database db = new Database(dbFile.toString())) {
      initCharacterTable(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      String dayKey = "2026-12-30";
      dao.runAtomic(true, conn -> {
        L088_PvpDailyAndProtocolGuard.ensureSchema(conn);
        return null;
      });

      boolean rolledBack = false;
      try {
        dao.runAtomic(true, conn -> {
          long granted = L088_PvpDailyAndProtocolGuard.creditDailyRewardAtomicallyInTx(
              conn, 104, dayKey, EXPECTED_DAILY_WIN_GOLD);
          check(granted == EXPECTED_DAILY_WIN_GOLD, "in-tx grant should succeed before rollback");
          throw new P12WaveStateDao.BusinessRejectionException("simulated tx failure");
        });
      } catch (P12WaveStateDao.BusinessRejectionException expected) {
        rolledBack = true;
      }
      check(rolledBack, "simulated rejection must trigger rollback");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=104") == INITIAL_WALLET_GOLD,
          "wallet must roll back to 1000");
      check(queryLong(db,
          "SELECT COALESCE(SUM(credited_gold), 0) FROM l088_pvp_daily_wallet_ledger "
              + "WHERE day_key=? AND character_id=104", dayKey) == 0L,
          "ledger must roll back to 0");

      // After rollback, a clean retry must succeed once
      long retryGrant = dao.runAtomic(true, conn ->
          L088_PvpDailyAndProtocolGuard.creditDailyRewardAtomicallyInTx(
              conn, 104, dayKey, EXPECTED_DAILY_WIN_GOLD));
      check(retryGrant == EXPECTED_DAILY_WIN_GOLD, "clean retry after rollback must credit 1500");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=104") == 2500L,
          "wallet must reach 2500 after clean retry");

      // Missing character and invalid inputs must fail closed (0 credited)
      long missingChar = dao.runAtomic(true, conn ->
          L088_PvpDailyAndProtocolGuard.creditDailyRewardAtomicallyInTx(
              conn, 99999, dayKey, EXPECTED_DAILY_WIN_GOLD));
      check(missingChar == 0L, "missing character must credit 0");
      long invalidDelta = dao.runAtomic(true, conn ->
          L088_PvpDailyAndProtocolGuard.creditDailyRewardAtomicallyInTx(conn, 104, dayKey, -500L));
      check(invalidDelta == 0L, "negative deltaGold must credit 0");
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  /** Verifies multiplayer forfeit settlement guard blocks premature room settlement. */
  private static void verifyForfeitAuthorityGuard() {
    // 2v2 / 3v3: surviving teammates remain -> MUST NOT settle
    check(!L088_PvpDailyAndProtocolGuard.shouldSettleOnForfeit(1, 2),
        "2v2 single forfeit with 1 teammate left must NOT settle");
    check(!L088_PvpDailyAndProtocolGuard.shouldSettleOnForfeit(2, 2),
        "3v3 single forfeit with 2 teammates left must NOT settle");
    check(!L088_PvpDailyAndProtocolGuard.shouldSettleOnForfeit(1, 1),
        "surviving teammates must always block settlement even if teams=1");

    // Multi-team mode: team wiped out but >= 2 other teams remain -> MUST NOT settle
    check(!L088_PvpDailyAndProtocolGuard.shouldSettleOnForfeit(0, 2),
        "multi-team mode with 2 active teams remaining must NOT settle");
    check(!L088_PvpDailyAndProtocolGuard.shouldSettleOnForfeit(0, 3),
        "multi-team mode with 3 active teams remaining must NOT settle");

    // 1v1 or last member of losing team in 2-team room -> MUST settle
    check(L088_PvpDailyAndProtocolGuard.shouldSettleOnForfeit(0, 1),
        "last member forfeit leaving 1 active team must settle");
    check(L088_PvpDailyAndProtocolGuard.shouldSettleOnForfeit(0, 0),
        "0 teammates and 0 active teams must settle");

    // Corrupted negative counts fail closed
    check(!L088_PvpDailyAndProtocolGuard.shouldSettleOnForfeit(-1, 1),
        "negative remaining teammates must fail closed");
    check(!L088_PvpDailyAndProtocolGuard.shouldSettleOnForfeit(0, -1),
        "negative active teams must fail closed");
  }

  /** Verifies siege score/step guard rejects negative, oversized, and step-override payloads. */
  private static void verifySiegeScoreDeltaGuard() {
    int maxDelta = L088_PvpDailyAndProtocolGuard.DEFAULT_MAX_SIEGE_STEP_DELTA;
    check(L088_PvpDailyAndProtocolGuard.validateSiegeScoreDelta(0, 0, maxDelta),
        "zero-delta heartbeat without stepOverride should pass");
    check(L088_PvpDailyAndProtocolGuard.validateSiegeScoreDelta(25, 0, maxDelta),
        "valid delta within cap should pass");
    check(L088_PvpDailyAndProtocolGuard.validateSiegeScoreDelta(maxDelta, 0, maxDelta),
        "exact maxStepDelta boundary should pass");

    // Illegal payloads must be 100% rejected
    check(!L088_PvpDailyAndProtocolGuard.validateSiegeScoreDelta(-1, 0, maxDelta),
        "negative scoreDelta must be rejected");
    check(!L088_PvpDailyAndProtocolGuard.validateSiegeScoreDelta(Integer.MIN_VALUE, 0, maxDelta),
        "MIN_VALUE scoreDelta must be rejected");
    check(!L088_PvpDailyAndProtocolGuard.validateSiegeScoreDelta(maxDelta + 1, 0, maxDelta),
        "scoreDelta above maxStepDelta must be rejected");
    check(!L088_PvpDailyAndProtocolGuard.validateSiegeScoreDelta(999_999, 0, maxDelta),
        "huge forged scoreDelta must be rejected");
    check(!L088_PvpDailyAndProtocolGuard.validateSiegeScoreDelta(10, 1, maxDelta),
        "positive stepOverride must be rejected");
    check(!L088_PvpDailyAndProtocolGuard.validateSiegeScoreDelta(10, -1, maxDelta),
        "negative stepOverride must be rejected");
    check(!L088_PvpDailyAndProtocolGuard.validateSiegeScoreDelta(0, 5, maxDelta),
        "stepOverride with zero scoreDelta must be rejected");
    check(!L088_PvpDailyAndProtocolGuard.validateSiegeScoreDelta(1, 0, 0),
        "non-positive maxStepDelta must fail closed");
    check(!L088_PvpDailyAndProtocolGuard.validateSiegeScoreDelta(1, 0, -10),
        "negative maxStepDelta must fail closed");
  }

  private static int pairAndSettle(
      P12WaveStateDao dao, int winnerId, String winnerName, int loserId, String loserName, long now) {
    var q1 = PvpMatchService.enqueue(dao, winnerId, winnerName, "RANKED_1V1");
    var q2 = PvpMatchService.enqueue(dao, loserId, loserName, "RANKED_1V1");
    check(!q1.matched() && q2.matched(), "match paired");
    PvpMatchService.settleMatch(dao, q2.roomSerial(), winnerId, loserId, false, now);
    return q2.roomSerial();
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l088-pvp-guard-test-");
    try {
      verifyCheck6DailyRewardWalletParity(dir);
      verify32ThreadConcurrentDailyReplay(dir);
      verifyTransactionRollbackAndFailClosed(dir);
      verifyForfeitAuthorityGuard();
      verifySiegeScoreDeltaGuard();
      System.out.println("PASS: L088_PvpBettingRankingRaceTest "
          + "(Check 6 wallet=2500, 32-thread race idempotency, rollback, forfeit & siege guards)");
    } finally {
      Files.deleteIfExists(dir);
    }
  }
}
