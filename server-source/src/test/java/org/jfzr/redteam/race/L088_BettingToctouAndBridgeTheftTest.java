/* 【模块职责】32 线程 CyclicBarrier 竞猜压哨抢跑与遗留桥接负方盗池对比压测套件。
 * 【上游入口与下游输出】独立 main 入口；在隔离临时 SQLite 库中复现 c76e293b7 基线缺陷并验证 L088_BettingPoolAndCloseGuard 防护。
 * 【线程模型与不变量】胶囊防护下封盘后成交 = 0、误扣金币 = 0、负方盗池入账 = 0、赢家足额实收 3800、总池守恒误差 = 0。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 L088_BettingPoolAndCloseGuard 或 L088_BettingStateGuard 后须运行本套件确认全绿。
 */

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12StockSaveBridge.Outcome;
import org.jfzr.feature.P12StockSaveBridge.StockActionResult;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L088_BettingPoolAndCloseGuard;
import org.jfzr.redteam.guards.L088_BettingStateGuard;
import org.jfzr.session.Session;

/** L088 R5 竞猜封盘 TOCTOU 与遗留桥接负方盗池综合压测套件。 */
public final class L088_BettingToctouAndBridgeTheftTest {
  private static final int THREAD_COUNT = 32;
  private static final long INITIAL_GOLD = 10_000L;
  private static final long BUZZER_STAKE = 100L;
  private static final long ALICE_STAKE = 1_000L;
  private static final long BOB_STAKE = 3_000L;
  private static final long TOTAL_POOL = 4_000L;
  private static final long EXPECTED_FEE = 200L;
  private static final long EXPECTED_WINNER_PAYOUT = 3_800L;
  private static final int FEE_BPS = 500;
  private static final long CLOSE_WINDOW_MS = 220L;
  private static final long LOCK_HOLD_PAST_CLOSE_MS = 260L;

  private static int assertions = 0;

  private L088_BettingToctouAndBridgeTheftTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l088-toctou-bridge-test-");
    try {
      verifyScenario1BuzzerBeaterBaselineVsGuarded(tempDir);
      verifyScenario2LoserBridgeTheftBaselineVsGuarded(tempDir);
      verifyScenario3NormalRoundAndGuardedBridgeWinnerClaim(tempDir);
      System.out.println(
          "L088_BettingToctouAndBridgeTheftTest PASSED (" + assertions + " assertions)");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  /** 场景 1：32 线程 CyclicBarrier 压哨对比（未接线基线 32 笔漏注 vs 胶囊防护 0 笔漏注）。 */
  private static void verifyScenario1BuzzerBeaterBaselineVsGuarded(Path tempDir) throws Exception {
    long[] baseline = runBuzzerRace(tempDir.resolve("s1_baseline.sqlite"), 101, false);
    long[] guarded = runBuzzerRace(tempDir.resolve("s1_guarded.sqlite"), 102, true);

    System.out.printf(
        "[Scenario 1] Baseline: committedPastCloseAt=%d, persisted=%d, goldDeducted=%d, pastCloseMs=%d%n",
        baseline[0], baseline[1], baseline[2], baseline[3]);
    System.out.printf(
        "[Scenario 1] Guarded : committedPastCloseAt=%d, persisted=%d, goldDeducted=%d, pastCloseMs=%d%n",
        guarded[0], guarded[1], guarded[2], guarded[3]);

    check(baseline[0] == THREAD_COUNT && baseline[1] == THREAD_COUNT,
        "Scenario 1 baseline must reproduce 32 leaked bets past close_at, got " + baseline[0]);
    check(baseline[3] > 0L, "Scenario 1 baseline lock release must occur past close_at");
    check(guarded[0] == 0L && guarded[1] == 0L,
        "Scenario 1 guarded must commit 0 bets past close_at, got " + guarded[0]);
    check(guarded[2] == 0L,
        "Scenario 1 guarded must deduct 0 gold across all 32 players, got " + guarded[2]);
  }

  private static long[] runBuzzerRace(Path dbPath, int roundId, boolean useGuard) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedSchema(db, THREAD_COUNT);
      P12EconomyService.openBettingRound(dao, roundId, System.currentTimeMillis() + 60_000L, FEE_BPS);
      dispatch(db, makeSession(1, 1L, "WarmProbe"), P12EconomyService.OP_BETTING_INFO, new byte[0]);
      long closeAt = System.currentTimeMillis() + CLOSE_WINDOW_MS;
      exec(db, "UPDATE p12_betting_round SET close_at = " + closeAt + " WHERE round_id = " + roundId);

      CountDownLatch lockHeld = new CountDownLatch(1);
      CountDownLatch bettorsEntered = new CountDownLatch(THREAD_COUNT);
      AtomicLong releasedAtMs = new AtomicLong(0L);
      Thread locker = startWriteLockHolder(dao, closeAt, lockHeld, bettorsEntered, releasedAtMs);
      check(lockHeld.await(5, TimeUnit.SECONDS), "SQLite write lock must be acquired before salvo");

      int committed = execute32ThreadSalvo(db, dao, roundId, useGuard, bettorsEntered);
      locker.join(10_000L);
      check(!locker.isAlive(), "SQLite write lock holder must exit cleanly");

      long persisted = queryLong(db, "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = " + roundId);
      long goldDeducted = (INITIAL_GOLD * THREAD_COUNT) - queryLong(db, "SELECT SUM(gold) FROM game_character");
      P12WaveRouter.shutdownBatchEngine(db);
      return new long[] {committed, persisted, goldDeducted, releasedAtMs.get() - closeAt};
    }
  }

  private static Thread startWriteLockHolder(
      P12WaveStateDao dao, long closeAt, CountDownLatch lockHeld,
      CountDownLatch bettorsEntered, AtomicLong releasedAtMs) {
    Thread locker = new Thread(() -> dao.runAtomic(true, conn -> {
      lockHeld.countDown();
      try {
        bettorsEntered.await(5, TimeUnit.SECONDS);
        long sleepMs = (closeAt + LOCK_HOLD_PAST_CLOSE_MS) - System.currentTimeMillis();
        if (sleepMs > 0L) {
          Thread.sleep(sleepMs);
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("Locker thread interrupted", interrupted);
      }
      releasedAtMs.set(System.currentTimeMillis());
      return null;
    }), "l088-sqlite-lock-holder");
    locker.start();
    return locker;
  }

  private static int execute32ThreadSalvo(
      Database db, P12WaveStateDao dao, int roundId, boolean useGuard, CountDownLatch bettorsEntered)
      throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(THREAD_COUNT);
    ExecutorService pool = Executors.newFixedThreadPool(THREAD_COUNT);
    AtomicInteger committed = new AtomicInteger(0);
    try {
      List<Callable<Void>> tasks = new ArrayList<>(THREAD_COUNT);
      for (int i = 0; i < THREAD_COUNT; i++) {
        int charId = i + 1;
        tasks.add(() -> {
          barrier.await();
          bettorsEntered.countDown();
          boolean ok = useGuard
              ? placeGuardedBet(dao, roundId, charId, 1, BUZZER_STAKE)
              : placeBaselineBet(db, charId, 1, BUZZER_STAKE);
          if (ok) {
            committed.incrementAndGet();
          }
          return null;
        });
      }
      for (Future<Void> f : pool.invokeAll(tasks)) {
        f.get();
      }
      return committed.get();
    } finally {
      pool.shutdownNow();
      P12WaveRouter.shutdownBatchEngine(db);
    }
  }

  private static boolean placeBaselineBet(Database db, int charId, int optionId, long stake) {
    Session actor = makeSession(charId, charId, "Bettor" + charId);
    byte[] body = new PacketWriter().u32(optionId).u32((int) stake).toByteArray();
    return resultCode(dispatch(db, actor, P12EconomyService.OP_BETTING_REQUEST, body)) == 0;
  }

  private static boolean placeGuardedBet(
      P12WaveStateDao dao, int roundId, int charId, int optionId, long stake) {
    try {
      return dao.runAtomic(true, conn -> {
        long txNowMs = L088_BettingPoolAndCloseGuard.assertOpenAndSampleTxNow(conn, roundId);
        long goldBefore = readGoldInTx(conn, charId);
        if (goldBefore < stake) {
          throw new BusinessRejectionException("Insufficient gold");
        }
        long goldAfter = goldBefore - stake;
        updateGoldInTx(conn, charId, goldAfter);
        long ticketId = insertTicketInTx(conn, charId, roundId, optionId, stake, txNowMs);
        recordStakeLedgerInTx(conn, roundId, ticketId, charId, stake, goldAfter);
        return true;
      });
    } catch (BusinessRejectionException rejected) {
      return false;
    }
  }

  /** 场景 2：负方先领盗池致赢家拒付复现 vs 胶囊防护下负方 0 入账、赢家 3,800 全额入账。 */
  private static void verifyScenario2LoserBridgeTheftBaselineVsGuarded(Path tempDir)
      throws Exception {
    String prevFlag = System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
    System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "true");
    try {
      verifyScenario2BaselineTheft(tempDir.resolve("s2_baseline.sqlite"));
      verifyScenario2GuardedBlock(tempDir.resolve("s2_guarded.sqlite"));
    } finally {
      restoreProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, prevFlag);
    }
  }

  private static void verifyScenario2BaselineTheft(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session alice = setupStandardSettledRound(db, dao, 201);

      StockActionResult bobResult = P12StockSaveBridge.claimBettingRewardAtomic(dao, 2);
      long bobGoldAfter = queryLong(db, "SELECT gold FROM game_character WHERE id = 2");
      Map<String, Object> aliceReply =
          dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0]);
      boolean winnerDenied = !Boolean.TRUE.equals(aliceReply.get("IsSucceeded"));
      long aliceGoldAfter = queryLong(db, "SELECT gold FROM game_character WHERE id = 1");

      System.out.printf(
          "[Scenario 2] Baseline: bobOutcome=%s, bobGoldAfter=%d, winnerDenied=%s, aliceGoldAfter=%d%n",
          bobResult.outcome(), bobGoldAfter, winnerDenied, aliceGoldAfter);

      check(bobResult.outcome() == Outcome.COMMITTED,
          "Scenario 2 baseline must reproduce loser legacy bridge COMMITTED");
      check(bobGoldAfter == INITIAL_GOLD,
          "Scenario 2 baseline must reproduce Bob refunding 3,000 to 10,000, got " + bobGoldAfter);
      check(winnerDenied, "Scenario 2 baseline must reproduce winner Alice payout denial");
      check(aliceGoldAfter == INITIAL_GOLD - ALICE_STAKE,
          "Scenario 2 baseline Alice gold must remain 9,000, got " + aliceGoldAfter);
      P12WaveRouter.shutdownBatchEngine(db);
    }
  }

  private static void verifyScenario2GuardedBlock(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session alice = setupStandardSettledRound(db, dao, 202);

      StockActionResult bobGuarded = claimViaGuardedBridge(dao, 2);
      long bobPayout =
          queryLong(db, "SELECT gold FROM game_character WHERE id = 2") - (INITIAL_GOLD - BOB_STAKE);
      Map<String, Object> aliceReply =
          dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0]);
      long alicePayout =
          queryLong(db, "SELECT gold FROM game_character WHERE id = 1") - (INITIAL_GOLD - ALICE_STAKE);
      long conservationError = (alicePayout + bobPayout + EXPECTED_FEE) - TOTAL_POOL;
      long poolRemainder =
          dao.runRead(conn -> L088_BettingStateGuard.queryPoolAccountBalanceInTx(conn, 202));

      System.out.printf(
          "[Scenario 2] Guarded : bobOutcome=%s, bobPayout=%d, alicePayout=%d, poolRemainder=%d, conservationError=%d%n",
          bobGuarded.outcome(), bobPayout, alicePayout, poolRemainder, conservationError);

      check(bobGuarded.outcome() == Outcome.REJECTED,
          "Scenario 2 guarded must block loser Bob legacy bridge claim");
      check(bobPayout == 0L, "Scenario 2 guarded loser payout must be 0, got " + bobPayout);
      check(Boolean.TRUE.equals(aliceReply.get("IsSucceeded")),
          "Scenario 2 guarded winner Alice claim must succeed");
      check(alicePayout == EXPECTED_WINNER_PAYOUT,
          "Scenario 2 guarded winner Alice must receive 3,800, got " + alicePayout);
      check(conservationError == 0L && poolRemainder == EXPECTED_FEE,
          "Scenario 2 guarded pool conservation error must be 0 and retain 200 fee");
      P12WaveRouter.shutdownBatchEngine(db);
    }
  }

  /** 场景 3：正常盘口 OPEN 窗口下注与赢家经防护后遗留桥接足额领奖对照。 */
  private static void verifyScenario3NormalRoundAndGuardedBridgeWinnerClaim(Path tempDir)
      throws Exception {
    try (Database db = new Database(tempDir.resolve("s3_normal.sqlite").toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedSchema(db, 2);
      int roundId = 301;
      P12EconomyService.openBettingRound(dao, roundId, System.currentTimeMillis() + 60_000L, FEE_BPS);

      check(placeGuardedBet(dao, roundId, 1, 1, ALICE_STAKE),
          "Scenario 3: Alice normal OPEN-window bet succeeds");
      check(placeGuardedBet(dao, roundId, 2, 2, BOB_STAKE),
          "Scenario 3: Bob normal OPEN-window bet succeeds");
      P12EconomyService.settleBettingRound(dao, roundId, 1, "Alice");

      check(claimViaGuardedBridge(dao, 2).outcome() == Outcome.REJECTED,
          "Scenario 3: loser Bob rejected on guarded bridge");
      check(claimViaGuardedBridge(dao, 1).outcome() == Outcome.COMMITTED,
          "Scenario 3: winner Alice succeeds on guarded bridge");
      check(claimViaGuardedBridge(dao, 1).outcome() == Outcome.REJECTED,
          "Scenario 3: winner Alice replay on guarded bridge rejected");

      long alicePayout =
          queryLong(db, "SELECT gold FROM game_character WHERE id = 1") - (INITIAL_GOLD - ALICE_STAKE);
      long bobPayout =
          queryLong(db, "SELECT gold FROM game_character WHERE id = 2") - (INITIAL_GOLD - BOB_STAKE);
      long poolRemainder =
          dao.runRead(conn -> L088_BettingStateGuard.queryPoolAccountBalanceInTx(conn, roundId));
      long conservationError = (alicePayout + bobPayout + EXPECTED_FEE) - TOTAL_POOL;

      System.out.printf(
          "[Scenario 3] Normal  : alicePayout=%d, bobPayout=%d, poolRemainder=%d, conservationError=%d%n",
          alicePayout, bobPayout, poolRemainder, conservationError);

      check(alicePayout == EXPECTED_WINNER_PAYOUT,
          "Scenario 3: winner Alice receives exact 3,800 via guarded bridge, got " + alicePayout);
      check(bobPayout == 0L, "Scenario 3: loser Bob receives 0");
      check(conservationError == 0L && poolRemainder == EXPECTED_FEE,
          "Scenario 3: pool conservation exact (4000 = 3800 + 200)");
      P12WaveRouter.shutdownBatchEngine(db);
    }
  }

  private static Session setupStandardSettledRound(Database db, P12WaveStateDao dao, int roundId)
      throws Exception {
    seedSchema(db, 2);
    P12EconomyService.openBettingRound(dao, roundId, System.currentTimeMillis() + 60_000L, FEE_BPS);
    Session alice = makeSession(1, 1L, "Alice");
    Session bob = makeSession(2, 2L, "Bob");
    Map<String, Object> aBet = dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32((int) ALICE_STAKE).toByteArray());
    Map<String, Object> bBet = dispatch(db, bob, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(2).u32((int) BOB_STAKE).toByteArray());
    check(resultCode(aBet) == 0 && resultCode(bBet) == 0,
        "Standard round bets (Alice 1000 + Bob 3000) must succeed");
    P12EconomyService.settleBettingRound(dao, roundId, 1, "Alice");
    return alice;
  }

  private static StockActionResult claimViaGuardedBridge(P12WaveStateDao dao, int characterId) {
    long nowMillis = System.currentTimeMillis();
    try {
      return dao.runAtomic(true, conn -> {
        long[] ticket = L088_BettingPoolAndCloseGuard.claimWinningTicketForBridgeInTx(
            conn, characterId, nowMillis);
        long goldAfter = readGoldInTx(conn, characterId) + ticket[1];
        updateGoldInTx(conn, characterId, goldAfter);
        recordPayoutLedgerInTx(conn, (int) ticket[2], ticket[0], characterId, ticket[1], goldAfter);
        return new StockActionResult(Outcome.COMMITTED, ticket[0], goldAfter);
      });
    } catch (BusinessRejectionException rejected) {
      return new StockActionResult(Outcome.REJECTED, 0L, 0L);
    }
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
    Session session = new Session("l088-toctou-" + charId, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.playerSerial(charId * 10);
    session.account(name);
    return session;
  }

  private static Map<String, Object> dispatch(Database db, Session actor, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, actor, new Packet(opcode, body), sink::add);
    return sink.isEmpty()
        ? Map.of()
        : P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static int resultCode(Map<String, Object> reply) {
    return ((Number) reply.get("Result")).intValue();
  }

  private static long readGoldInTx(Connection conn, int charId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void updateGoldInTx(Connection conn, int charId, long goldAfter) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("UPDATE game_character SET gold = ? WHERE id = ?")) {
      ps.setLong(1, goldAfter);
      ps.setInt(2, charId);
      ps.executeUpdate();
    }
  }

  private static long insertTicketInTx(
      Connection conn, int charId, int roundId, int optionId, long stake, long nowMs) throws SQLException {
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

  private static void recordStakeLedgerInTx(
      Connection conn, int roundId, long ticketId, int charId, long stake, long goldAfter) throws SQLException {
    String poolAccount = L088_BettingStateGuard.bettingPoolAccount(roundId);
    long poolAfter = L088_BettingStateGuard.queryPoolAccountBalanceInTx(conn, roundId) + stake;
    var ledger = new UnifiedGameLedgerRepository(
        conn, P12EconomyService.OP_BETTING_REQUEST, "l088:stake:" + roundId + ":" + ticketId);
    ledger.transfer(
        UnifiedGameLedgerRepository.player(charId), poolAccount, "GOLD", 0L, stake, goldAfter, poolAfter);
  }

  private static void recordPayoutLedgerInTx(
      Connection conn, int roundId, long ticketId, int charId, long payout, long goldAfter) throws SQLException {
    String poolAccount = L088_BettingStateGuard.bettingPoolAccount(roundId);
    long poolAfter = L088_BettingStateGuard.queryPoolAccountBalanceInTx(conn, roundId) - payout;
    var ledger = new UnifiedGameLedgerRepository(
        conn, P12EconomyService.OP_BETTING_REWARD, "bet:payout:ticket:" + ticketId);
    ledger.transfer(
        poolAccount, UnifiedGameLedgerRepository.player(charId), "GOLD", 0L, payout, poolAfter, goldAfter);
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

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
    assertions++;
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
}
