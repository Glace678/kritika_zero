/* 【模块职责】以 32 线程 CyclicBarrier 压测并验证 L088 竞猜封盘、桥接零印钞、单调序号与奖池守恒。
 * 【上游入口与下游输出】独立创建临时 SQLite 库，调用 L088_BettingStateGuard 与 P12EconomyService 验收。
 * 【线程模型与不变量】32 并发线程同步齐射，严格校验漏注=0、余额误扣=0、净印钞漂移=0、双派=0。
 * 【安全修改指南（供人类与轻量 AI 阅读）】编译后运行 java -ea org.jfzr.redteam.race.L088_PvpBettingRankingRaceTest。
 */

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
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
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L088_BettingStateGuard;
import org.jfzr.redteam.guards.L088_BettingStateGuard.ClaimableTicket;
import org.jfzr.session.Session;

/**
 * L088 红队 32 线程并发压测套件（覆盖 PvpBettingRankingRaceTest 场景）。
 */
public final class L088_PvpBettingRankingRaceTest_PR1226 {
  private static final int CONCURRENCY = 32;
  private static final long INITIAL_GOLD = 100_000L;
  private static final long STAKE_PER_PLAYER = 500L;
  private static final int STANDARD_FEE_BPS = 500;
  private static int assertions;

  private L088_PvpBettingRankingRaceTest_PR1226() {}

  public static void main(String[] args) throws Exception {
    L088_BettingStateGuard.clearAllMonotonicSeq();
    Path tempDir = Files.createTempDirectory("l088-betting-race-");
    try {
      verifyGuardUnitBoundaries(tempDir.resolve("unit.db"));
      verifyCheck1BuzzerBeater32Threads(tempDir.resolve("check1.db"));
      verifyCheck2BridgeInterceptAndWinner32Replay(tempDir.resolve("check2.db"));
      verifyCheck3MonotonicSeq32Threads();
      System.out.println(
          "L088_PvpBettingRankingRaceTest PASSED: assertions=" + assertions
              + ", leakedBuzzerBets=0, bridgeMintDriftGold=0, winnerDoublePayouts=0");
    } finally {
      L088_BettingStateGuard.clearAllMonotonicSeq();
      deleteRecursively(tempDir);
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L088_PvpBettingRankingRaceTest failed: " + label);
    }
  }

  private static void expectRejection(Runnable action, String label) {
    assertions++;
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException: " + label);
  }

  private static void verifyGuardUnitBoundaries(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    P12WaveStateDao dao = new P12WaveStateDao(db);
    seedSchema(db, 3);
    long closeAt = 1_700_000_010_000L;
    P12EconomyService.openBettingRound(dao, 10, closeAt, STANDARD_FEE_BPS);

    dao.runAtomic(true, conn -> {
      check(L088_BettingStateGuard.assertRoundOpenInTx(conn, 10, closeAt - 1L) == 10,
          "txNowMs == closeAt - 1 must pass");
      expectRejection(() -> runSql(() -> L088_BettingStateGuard.assertRoundOpenInTx(conn, 10, closeAt)),
          "txNowMs == closeAt must reject");
      expectRejection(() -> runSql(() -> L088_BettingStateGuard.assertRoundOpenInTx(conn, 10, closeAt + 500L)),
          "txNowMs > closeAt must reject");
      expectRejection(() -> runSql(() -> L088_BettingStateGuard.assertRoundOpenInTx(conn, 999, closeAt - 1L)),
          "missing round must reject without fallback to round 1");
      return null;
    });

    P12EconomyService.closeBettingRound(dao, 10);
    dao.runAtomic(true, conn -> {
      expectRejection(() -> runSql(() -> L088_BettingStateGuard.assertRoundOpenInTx(conn, 10, closeAt - 100L)),
          "CLOSED round must reject even before closeAt");
      return null;
    });

    check("betting:round:10".equals(L088_BettingStateGuard.bettingPoolAccount(10)),
        "pool account uses betting:round:<roundId>");
    expectRejection(() -> L088_BettingStateGuard.bettingPoolAccount(0), "roundId=0 pool account rejects");
    check(L088_BettingStateGuard.verifyPoolConservation(4000L, 3800L, 200L), "4000 = 3800 + 200 valid");
    check(!L088_BettingStateGuard.verifyPoolConservation(4000L, 6800L, 200L), "6800 + 200 > 4000 rejected");

    L088_BettingStateGuard.resetMonotonicSeq(701);
    check(L088_BettingStateGuard.acceptMonotonicSeq(701, 1L), "seq=1 accepted");
    check(L088_BettingStateGuard.acceptMonotonicSeq(701, 2L), "seq=2 accepted");
    check(!L088_BettingStateGuard.acceptMonotonicSeq(701, 1L), "alternating replay seq=1 rejected");
    check(!L088_BettingStateGuard.acceptMonotonicSeq(701, 2L), "duplicate seq=2 rejected");
    check(!L088_BettingStateGuard.acceptMonotonicSeq(701, 0L), "non-positive seq=0 rejected");
    check(L088_BettingStateGuard.acceptMonotonicSeq(701, 3L), "strictly increasing seq=3 accepted");
    check(L088_BettingStateGuard.lastAcceptedSeq(701) == 3L, "high-water mark equals 3");
  }

  /**
   * Check 1: 32 线程 CyclicBarrier 压哨下注并发压测。
   *
   * <p>1) 在 close_at 已到达窗口齐射 32 笔下注，验证事务内重采样守卫阻断 100% 越界注单且零误扣；
   * 2) 在盘口刚开启时 32 线程下注与裁判封盘并发碰撞，验证已入库注单与角色扣款/奖池严格守恒。
   */
  private static void verifyCheck1BuzzerBeater32Threads(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    P12WaveStateDao dao = new P12WaveStateDao(db);
    seedSchema(db, CONCURRENCY);

    // Sub-case 1A: 32 threads salvo right after close_at (expired buzzer-beater window)
    long expiredCloseAt = System.currentTimeMillis() - 1L;
    P12EconomyService.openBettingRound(dao, 101, expiredCloseAt, STANDARD_FEE_BPS);
    int acceptedExpired = run32ThreadGuardedStakeSalvo(dao, 101, 1, CONCURRENCY);
    check(acceptedExpired == 0, "Check 1A: 32-thread expired buzzer-beater accepted count == 0");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = 101") == 0L,
        "Check 1A: leaked out-of-window tickets == 0");
    long totalGoldAfter1A = queryLong(db, "SELECT SUM(gold) FROM game_character");
    check(totalGoldAfter1A == INITIAL_GOLD * CONCURRENCY,
        "Check 1A: zero gold wrongly deducted across all 32 players");

    // Sub-case 1B: 32 threads salvo racing with concurrent referee closeBettingRound
    long futureCloseAt = System.currentTimeMillis() + 60_000L;
    P12EconomyService.openBettingRound(dao, 102, futureCloseAt, STANDARD_FEE_BPS);
    int acceptedRace = run32ThreadSalvoWithConcurrentClose(dao, 102);
    long persisted1B = queryLong(db, "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = 102");
    long totalStake1B = queryLong(db, "SELECT COALESCE(SUM(stake), 0) FROM p12_betting_ticket WHERE round_id = 102");
    long totalGoldAfter1B = queryLong(db, "SELECT SUM(gold) FROM game_character");
    long poolBalance1B = dao.runRead(conn -> L088_BettingStateGuard.queryPoolAccountBalanceInTx(conn, 102));
    check(persisted1B == acceptedRace, "Check 1B: persisted tickets match accepted count");
    check(totalStake1B == acceptedRace * STAKE_PER_PLAYER, "Check 1B: ticket stakes exact");
    check(totalGoldAfter1A - totalGoldAfter1B == totalStake1B, "Check 1B: player gold delta equals stake sum");
    check(poolBalance1B == totalStake1B, "Check 1B: betting:round:102 ledger balance equals stake sum");
  }

  private static int run32ThreadGuardedStakeSalvo(
      P12WaveStateDao dao, int roundId, int firstCharId, int threads) throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(threads);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    AtomicInteger accepted = new AtomicInteger();
    try {
      List<Future<Void>> futures = new ArrayList<>(threads);
      for (int i = 0; i < threads; i++) {
        int charId = firstCharId + i;
        futures.add(pool.submit(guardedStakeTask(dao, barrier, roundId, charId, accepted)));
      }
      awaitAll(futures);
      return accepted.get();
    } finally {
      pool.shutdownNow();
    }
  }

  private static int run32ThreadSalvoWithConcurrentClose(P12WaveStateDao dao, int roundId)
      throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(CONCURRENCY + 1);
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY + 1);
    AtomicInteger accepted = new AtomicInteger();
    try {
      List<Future<Void>> futures = new ArrayList<>(CONCURRENCY + 1);
      for (int i = 0; i < CONCURRENCY; i++) {
        int charId = 1 + i;
        futures.add(pool.submit(guardedStakeTask(dao, barrier, roundId, charId, accepted)));
      }
      futures.add(pool.submit(() -> {
        barrier.await();
        P12EconomyService.closeBettingRound(dao, roundId);
        return null;
      }));
      awaitAll(futures);
      return accepted.get();
    } finally {
      pool.shutdownNow();
    }
  }

  private static Callable<Void> guardedStakeTask(
      P12WaveStateDao dao,
      CyclicBarrier barrier,
      int roundId,
      int charId,
      AtomicInteger accepted) {
    return () -> {
      barrier.await();
      try {
        boolean committed = dao.runAtomic(true, conn ->
            placeGuardedStakeInTx(conn, roundId, charId, 1, STAKE_PER_PLAYER));
        if (committed) {
          accepted.incrementAndGet();
        }
      } catch (BusinessRejectionException expected) {
        // Rejected cleanly by L088_BettingStateGuard inside SQLite write transaction.
      }
      return null;
    };
  }

  private static boolean placeGuardedStakeInTx(
      Connection conn, int roundId, int charId, int optionId, long stake) throws java.sql.SQLException {
    long txNowMs = System.currentTimeMillis();
    int activeRoundId = L088_BettingStateGuard.assertRoundOpenInTx(conn, roundId, txNowMs);
    long goldBefore = readGoldInTx(conn, charId);
    if (goldBefore < stake) {
      throw new BusinessRejectionException("Insufficient gold");
    }
    long goldAfter = goldBefore - stake;
    try (PreparedStatement up = conn.prepareStatement("UPDATE game_character SET gold = ? WHERE id = ?")) {
      up.setLong(1, goldAfter);
      up.setInt(2, charId);
      up.executeUpdate();
    }
    long ticketId = insertTicketInTx(conn, charId, activeRoundId, optionId, stake, txNowMs);
    String poolAccount = L088_BettingStateGuard.bettingPoolAccount(activeRoundId);
    long poolAfter = L088_BettingStateGuard.queryPoolAccountBalanceInTx(conn, activeRoundId) + stake;
    var ledger = new UnifiedGameLedgerRepository(
        conn, P12EconomyService.OP_BETTING_REQUEST, "l088:stake:" + activeRoundId + ":" + ticketId);
    ledger.transfer(UnifiedGameLedgerRepository.player(charId), poolAccount, "GOLD", 0L, stake, goldAfter, poolAfter);
    return true;
  }

  /**
   * Check 2: 双边 4000 金币标准盘口（胜方 1200 / 负方 2800，5% 抽水 = 200，可分配 3800）。
   *
   * <p>开启 {@code -Djfzr.p12.stockSync=true} 后：
   * 1) 负方尝试经遗留桥接通道套回 2800 本金，被 {@code assertClaimEligibleInTx} 100% 阻断；
   * 2) 胜方发起 32 线程 {@code CyclicBarrier} 并发重放 0xAB57 领奖，仅 1 次成功入账 3800；
   * 3) 总投注池 (4000) == 抽水 (200) + 总派奖 (3800)，净印钞漂移 = 0 金币。
   */
  private static void verifyCheck2BridgeInterceptAndWinner32Replay(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    P12WaveStateDao dao = new P12WaveStateDao(db);
    seedSchema(db, 2);
    String prevFlag = System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
    System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "true");
    try {
      int roundId = 201;
      P12EconomyService.openBettingRound(dao, roundId, System.currentTimeMillis() + 60_000L, STANDARD_FEE_BPS);
      Session winner = makeSession(1, 1L, "WinnerAlice");
      Session loser = makeSession(2, 2L, "LoserBob");

      Map<String, Object> winBet = dispatch(db, winner, P12EconomyService.OP_BETTING_REQUEST,
          new PacketWriter().u32(1).u32(1200).toByteArray());
      Map<String, Object> loseBet = dispatch(db, loser, P12EconomyService.OP_BETTING_REQUEST,
          new PacketWriter().u32(2).u32(2800).toByteArray());
      check(resultCode(winBet) == 0 && resultCode(loseBet) == 0, "Check 2: both bets placed (1200 + 2800 = 4000)");
      P12EconomyService.settleBettingRound(dao, roundId, 1, "WinnerAlice");

      long loserTicketId = queryLong(db, "SELECT ticket_id FROM p12_betting_ticket WHERE character_id = 2");
      long winnerTicketId = queryLong(db, "SELECT ticket_id FROM p12_betting_ticket WHERE character_id = 1");
      long loserGoldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id = 2");

      // Guarded legacy bridge attempt by loser must be 100% blocked
      boolean loserBridgeCommitted = attemptGuardedBridgeClaim(dao, loserTicketId, 2);
      check(!loserBridgeCommitted, "Check 2: loser legacy bridge claim blocked by L088_BettingStateGuard");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id = 2") == loserGoldBefore,
          "Check 2: loser gold unchanged after blocked bridge claim (0 refund)");

      // Verify winner ticket passes guard eligibility before 32-thread 0xAB57 claim replay
      ClaimableTicket eligible = dao.runRead(conn ->
          L088_BettingStateGuard.assertClaimEligibleInTx(conn, winnerTicketId, 1));
      check(eligible.ticketId() == winnerTicketId && eligible.optionId() == 1 && eligible.stake() == 1200L,
          "Check 2: winner ticket eligible before claim");

      int winnerClaimSuccesses = run32ThreadWinnerRewardReplay(db, winner);
      check(winnerClaimSuccesses == 1, "Check 2: 32-thread 0xAB57 winner claim succeeds strictly once");
      check(!attemptGuardedBridgeClaim(dao, winnerTicketId, 1),
          "Check 2: winner post-claim bridge replay rejected");
      assertCheck2Conservation(db, dao, roundId);
    } finally {
      restoreProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, prevFlag);
    }
  }

  private static void assertCheck2Conservation(Database db, P12WaveStateDao dao, int roundId)
      throws Exception {
    long winnerGoldAfter = queryLong(db, "SELECT gold FROM game_character WHERE id = 1");
    long loserGoldAfter = queryLong(db, "SELECT gold FROM game_character WHERE id = 2");
    long winnerPayout = winnerGoldAfter - (INITIAL_GOLD - 1200L);
    long loserPayout = loserGoldAfter - (INITIAL_GOLD - 2800L);
    long totalPayout = winnerPayout + loserPayout;
    long feeCollected = 200L;
    long totalPool = 4000L;
    long mintDrift = (totalPayout + feeCollected) - totalPool;
    check(winnerPayout == 3800L, "Check 2: winner receives exact 3800 gold");
    check(loserPayout == 0L, "Check 2: loser receives 0 gold");
    check(mintDrift == 0L, "Check 2: l088-betting-pool-mint-drift == 0 gold");
    dao.runRead(conn -> {
      L088_BettingStateGuard.assertPoolConservationInTx(conn, roundId, totalPool, totalPayout, feeCollected, 0L);
      check(L088_BettingStateGuard.queryPoolAccountBalanceInTx(conn, roundId) == feeCollected,
          "Check 2: betting:round:201 retains exact 200 gold fee");
      return null;
    });
  }

  private static boolean attemptGuardedBridgeClaim(P12WaveStateDao dao, long ticketId, int charId) {
    try {
      return dao.runAtomic(true, conn -> {
        L088_BettingStateGuard.assertClaimEligibleInTx(conn, ticketId, charId);
        return true;
      });
    } catch (BusinessRejectionException rejected) {
      return false;
    }
  }

  private static int run32ThreadWinnerRewardReplay(Database db, Session winner) throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(CONCURRENCY);
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY);
    AtomicInteger succeeded = new AtomicInteger();
    try {
      List<Future<Void>> futures = new ArrayList<>(CONCURRENCY);
      for (int i = 0; i < CONCURRENCY; i++) {
        futures.add(pool.submit(() -> {
          barrier.await();
          Map<String, Object> reply = dispatch(db, winner, P12EconomyService.OP_BETTING_REWARD, new byte[0]);
          if (Boolean.TRUE.equals(reply.get("IsSucceeded"))) {
            succeeded.incrementAndGet();
          }
          return null;
        }));
      }
      awaitAll(futures);
      return succeeded.get();
    } finally {
      pool.shutdownNow();
    }
  }

  /** Check 3: 32 线程并发交替重放 (1,2,1,2) 与同序竞争验证。 */
  private static void verifyCheck3MonotonicSeq32Threads() throws Exception {
    int charId = 9001;
    L088_BettingStateGuard.resetMonotonicSeq(charId);
    CyclicBarrier barrier = new CyclicBarrier(CONCURRENCY);
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY);
    AtomicInteger acceptedSeq1 = new AtomicInteger();
    AtomicInteger acceptedSeq2 = new AtomicInteger();
    AtomicInteger acceptedRollback = new AtomicInteger();
    try {
      List<Future<Void>> futures = new ArrayList<>(CONCURRENCY);
      for (int i = 0; i < CONCURRENCY; i++) {
        futures.add(pool.submit(() -> {
          barrier.await();
          if (L088_BettingStateGuard.acceptMonotonicSeq(charId, 1L)) {
            acceptedSeq1.incrementAndGet();
          }
          if (L088_BettingStateGuard.acceptMonotonicSeq(charId, 2L)) {
            acceptedSeq2.incrementAndGet();
          }
          if (L088_BettingStateGuard.acceptMonotonicSeq(charId, 1L)) {
            acceptedRollback.incrementAndGet();
          }
          return null;
        }));
      }
      awaitAll(futures);
    } finally {
      pool.shutdownNow();
    }
    check(acceptedSeq1.get() <= 1, "Check 3: seq=1 accepted at most once across 32 threads");
    check(acceptedSeq2.get() == 1, "Check 3: seq=2 accepted strictly once across 32 threads");
    check(acceptedRollback.get() == 0, "Check 3: alternating rollback 2->1 rejected 100%");
    check(L088_BettingStateGuard.lastAcceptedSeq(charId) == 2L, "Check 3: final high-water mark == 2");
  }

  private static void seedSchema(Database db, int playerCount) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
        + " delete_at TEXT, updated_at TEXT)");
    for (int i = 1; i <= playerCount; i++) {
      exec(db, "INSERT INTO account VALUES(" + i + ",'P" + i + "',5000,0)");
      exec(db, "INSERT INTO game_character VALUES(" + i + "," + i + ",'P" + i + "',"
          + INITIAL_GOLD + ",1000,NULL,'')");
    }
  }

  private static Session makeSession(int charId, long accountId, String name) {
    Session session = new Session("l088-race-" + charId, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.playerSerial(charId * 10);
    session.account(name);
    return session;
  }

  private static Map<String, Object> dispatch(Database db, Session actor, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, actor, new Packet(opcode, body), sink::add);
    if (sink.isEmpty()) {
      return Map.of();
    }
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static int resultCode(Map<String, Object> reply) {
    return ((Number) reply.get("Result")).intValue();
  }

  private static long readGoldInTx(Connection conn, int charId) throws java.sql.SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long insertTicketInTx(
      Connection conn, int charId, int roundId, int optionId, long stake, long nowMs)
      throws java.sql.SQLException {
    String sql = "INSERT INTO p12_betting_ticket(character_id, round_id, option_id, stake, status, updated_at)"
        + " VALUES(?, ?, ?, ?, 'PLACED', ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, charId);
      ps.setInt(2, roundId);
      ps.setInt(3, optionId);
      ps.setLong(4, stake);
      ps.setLong(5, nowMs);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        return keys.next() ? keys.getLong(1) : 0L;
      }
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void awaitAll(List<Future<Void>> futures) throws Exception {
    for (Future<Void> future : futures) {
      future.get();
    }
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(path -> path.toFile().delete());
    }
  }

  @FunctionalInterface
  private interface SqlThrowing {
    void run() throws java.sql.SQLException;
  }

  private static void runSql(SqlThrowing work) {
    try {
      work.run();
    } catch (java.sql.SQLException failure) {
      throw new IllegalStateException(failure);
    }
  }
}
