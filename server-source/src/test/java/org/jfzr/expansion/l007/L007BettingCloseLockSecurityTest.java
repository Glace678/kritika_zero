/* 【模块职责】验证 L007 事务内毫秒级封盘锁、单向状态机与双层防重放网关的 5 组红队确定性安全断言。
 * 【上游入口与下游输出】独立 main 测试入口；针对临时 SQLite 库执行并发写锁争用、状态机跃迁、重放与 16 线程双花测试。
 * 【线程模型与不变量】所有测试均使用独立临时库并显式清理；通过可注入时钟与 CountDownLatch 精确复现 1ms 卡边界竞争。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅增加或收紧安全断言，禁止放宽封盘边界、重放拦截或资金守恒校验。
 */

package org.jfzr.expansion.l007;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.expansion.l007.L007BettingRiskGateway.BetPlacementResult;
import org.jfzr.expansion.l007.L007BettingRiskGateway.PayoutClaimResult;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

/** Deterministic red-team security suite for L007 betting close-lock and anti-replay gateway. */
public final class L007BettingCloseLockSecurityTest {
  private L007BettingCloseLockSecurityTest() {}

  public static void main(String[] args) throws Exception {
    System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "true");
    test1WriteLockContentionCrossingCloseBoundary();
    test2ZeroAndInvalidCloseAtRejected();
    test3StrictUnidirectionalStateMachine();
    test4AlternatingSeqWrapAndReconnectReplayRejected();
    test5SixteenThreadConcurrentPayoutAndVoidRefundZeroDoubleSpend();
    test6FullWalletAndOversizedPayoutMailFallback();
    test7NativeArrayDecodeOptionWhitelistAndInvalidOptionRejected();
    test8OfflineConsecutiveIdenticalBetsAndSoftDeleteRejected();
    System.out.println("L007BettingCloseLockSecurityTest: ALL 8 RED-TEAM ASSERTION GROUPS PASSED");
  }

  /**
   * 断言 1：模拟 SQLite 写锁阻塞跨越 close_at - 1ms -> close_at / close_at + 1ms，
   * 事务内采样权威时钟必须 100% 拒注且不扣金币、不插票据。
   */
  private static void test1WriteLockContentionCrossingCloseBoundary() throws Exception {
    Path dbPath = Files.createTempFile("l007-test1-", ".db");
    try (Database db = new Database(dbPath.toString())) {
      initMinimalCharacterTable(db);
      seedCharacter(db, 101, 10_000L);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      AtomicLong clock = new AtomicLong(9_000L);
      long closeAt = 10_000L;
      L007BettingRiskGateway gateway = new L007BettingRiskGateway(clock::get);
      gateway.openBettingRound(dao, 1, closeAt, 500);

      // Baseline: close_at - 1ms without lock overrun succeeds.
      clock.set(closeAt - 1L);
      Session okSession = new Session("ok-sess", null, null);
      BetPlacementResult okBet = gateway.placeBet(dao, 101, okSession, 1, 500L, 1L, "ok-nonce-1");
      assertTrue(okBet.accepted(), "Bet at close_at - 1ms should succeed");
      assertEquals(9_500L, queryGold(db, 101), "Gold should be deducted by 500 after valid bet");

      // Red-team TOCTOU: enter placeBet at close_at - 1ms while writer lock is held;
      // advance clock to close_at (exact ms) and close_at + 1ms before releasing lock.
      assertBlockedBetRejectedAcrossBoundary(db, dao, gateway, clock, closeAt, closeAt, "exact-close");
      assertBlockedBetRejectedAcrossBoundary(
          db, dao, gateway, clock, closeAt, closeAt + 1L, "after-close-1ms");

      assertEquals(9_500L, queryGold(db, 101), "Rejected close-boundary bets must not deduct gold");
      assertEquals(1, queryTicketCount(db, 1), "Only the pre-close bet ticket should exist");
    } finally {
      cleanupDbFiles(dbPath);
    }
  }

  private static void assertBlockedBetRejectedAcrossBoundary(
      Database db,
      P12WaveStateDao dao,
      L007BettingRiskGateway gateway,
      AtomicLong clock,
      long closeAt,
      long postLockTime,
      String nonce)
      throws Exception {
    clock.set(closeAt - 1L);
    CountDownLatch lockHeld = new CountDownLatch(1);
    CountDownLatch releaseLock = new CountDownLatch(1);

    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<?> locker =
          pool.submit(
              () -> {
                try (Connection c = db.open();
                    Statement st = c.createStatement()) {
                  st.execute("BEGIN IMMEDIATE");
                  lockHeld.countDown();
                  releaseLock.await(5, TimeUnit.SECONDS);
                  st.execute("ROLLBACK");
                } catch (Exception e) {
                  throw new RuntimeException(e);
                }
              });
      assertTrue(lockHeld.await(5, TimeUnit.SECONDS), "Lock holder must acquire BEGIN IMMEDIATE");

      Session attackSession = new Session("atk-" + nonce, null, null);
      Future<BetPlacementResult> betFuture =
          pool.submit(
              () -> gateway.placeBet(dao, 101, attackSession, 2, 1_000L, 1L, nonce));

      // Wait briefly so bettor thread blocks on SQLite writer lock at close_at - 1ms,
      // then advance authoritative clock past close_at before releasing the lock.
      Thread.sleep(60L);
      clock.set(postLockTime);
      releaseLock.countDown();

      locker.get(5, TimeUnit.SECONDS);
      BetPlacementResult res = betFuture.get(5, TimeUnit.SECONDS);
      assertTrue(!res.accepted(), "Bet crossing close_at must be rejected (" + nonce + ")");
      assertEquals("ROUND_CLOSED_BY_CLOCK", res.rejectReason(), "Reject reason must be clock close");
    } finally {
      pool.shutdownNow();
    }
  }

  /**
   * 断言 2：close_at == 0 / close_at <= open_at 开盘必须被拒，
   * 且存量脏数据 close_at == 0 时下注也必须被拒。
   */
  private static void test2ZeroAndInvalidCloseAtRejected() throws Exception {
    Path dbPath = Files.createTempFile("l007-test2-", ".db");
    try (Database db = new Database(dbPath.toString())) {
      initMinimalCharacterTable(db);
      seedCharacter(db, 102, 10_000L);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      AtomicLong clock = new AtomicLong(50_000L);
      L007BettingRiskGateway gateway = new L007BettingRiskGateway(clock::get);

      assertThrowsBusinessRejection(
          () -> gateway.openBettingRound(dao, 1, 0L, 500), "close_at == 0 must be rejected");
      assertThrowsBusinessRejection(
          () -> gateway.openBettingRound(dao, 1, -10L, 500), "negative close_at must be rejected");
      assertThrowsBusinessRejection(
          () -> gateway.openBettingRound(dao, 1, 50_000L, 500),
          "close_at == open_at must be rejected");
      assertThrowsBusinessRejection(
          () -> gateway.openBettingRound(dao, 1, 49_999L, 500),
          "close_at < open_at must be rejected");

      // Simulate legacy dirty row with close_at = 0 in DB and verify placeBet rejects it.
      gateway.openBettingRound(dao, 2, 60_000L, 500);
      try (Connection c = db.open();
          Statement st = c.createStatement()) {
        st.execute("UPDATE p12_betting_round SET close_at = 0 WHERE round_id = 2");
      }
      BetPlacementResult res =
          gateway.placeBet(dao, 102, new Session("s2", null, null), 1, 500L, 1L, "dirty-close-0");
      assertTrue(!res.accepted(), "Bet against close_at == 0 row must be rejected");
      assertEquals("INVALID_CLOSE_AT", res.rejectReason(), "Must reject INVALID_CLOSE_AT");
      assertEquals(10_000L, queryGold(db, 102), "Gold must remain untouched");
    } finally {
      cleanupDbFiles(dbPath);
    }
  }

  /**
   * 断言 3：严格单向状态机：禁止从 OPEN 直接开奖、禁止在 close_at 前开奖、
   * 允许 OPEN -> CLOSED -> SETTLED，禁止 SETTLED 后流局 VOID。
   */
  private static void test3StrictUnidirectionalStateMachine() throws Exception {
    Path dbPath = Files.createTempFile("l007-test3-", ".db");
    try (Database db = new Database(dbPath.toString())) {
      initMinimalCharacterTable(db);
      seedCharacter(db, 103, 10_000L);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      AtomicLong clock = new AtomicLong(20_000L);
      long closeAt = 25_000L;
      L007BettingRiskGateway gateway = new L007BettingRiskGateway(clock::get);
      gateway.openBettingRound(dao, 3, closeAt, 500);

      BetPlacementResult bet =
          gateway.placeBet(dao, 103, new Session("s3", null, null), 1, 1_000L, 1L, "r3-bet-1");
      assertTrue(bet.accepted(), "Initial bet in OPEN round must succeed");

      // Attempt to skip CLOSED directly from OPEN (even after close_at) -> MUST FAIL.
      clock.set(closeAt + 100L);
      assertThrowsBusinessRejection(
          () -> gateway.settleBettingRound(dao, 3, 1, "WinnerA"),
          "Direct OPEN -> SETTLED must be rejected");
      assertEquals("OPEN", queryRoundState(db, 3), "Round must remain OPEN after rejected settle");

      // Transition OPEN -> CLOSED.
      assertTrue(gateway.closeBettingRound(dao, 3), "OPEN -> CLOSED must succeed");
      assertTrue(!gateway.closeBettingRound(dao, 3), "Second close on CLOSED must return false");

      // Attempt to settle before close_at -> MUST FAIL.
      clock.set(closeAt - 1L);
      assertThrowsBusinessRejection(
          () -> gateway.settleBettingRound(dao, 3, 1, "WinnerA"),
          "Settling CLOSED round before close_at must be rejected");
      assertEquals("CLOSED", queryRoundState(db, 3), "Round must remain CLOSED");

      // Settle at close_at -> MUST SUCCEED.
      clock.set(closeAt);
      gateway.settleBettingRound(dao, 3, 1, "WinnerA");
      assertEquals("SETTLED", queryRoundState(db, 3), "Round must transition to SETTLED");

      // Attempt to void after SETTLED -> MUST FAIL.
      assertThrowsBusinessRejection(
          () -> gateway.voidBettingRound(dao, 3, "LATE_VOID"),
          "SETTLED -> VOID must be rejected");
    } finally {
      cleanupDbFiles(dbPath);
    }
  }

  /**
   * 断言 4：双层防重放：交替 seq=1,2,1,2、8位环回重放与断线重连同 nonce 重放均 100% 被拒。
   */
  private static void test4AlternatingSeqWrapAndReconnectReplayRejected() throws Exception {
    Path dbPath = Files.createTempFile("l007-test4-", ".db");
    try (Database db = new Database(dbPath.toString())) {
      initMinimalCharacterTable(db);
      seedCharacter(db, 104, 20_000L);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      AtomicLong clock = new AtomicLong(30_000L);
      L007ReplayGuard guard = new L007ReplayGuard();
      L007BettingRiskGateway gateway = new L007BettingRiskGateway(clock::get, guard);
      gateway.openBettingRound(dao, 4, 40_000L, 500);

      // Layer 1a: alternating seq=1, 2, 1, 2 on same session.
      Session session1 = new Session("sess-alt", null, null);
      assertTrue(
          gateway.placeBet(dao, 104, session1, 1, 100L, 1L, "nonce-seq-1").accepted(),
          "seq=1 must pass");
      assertTrue(
          gateway.placeBet(dao, 104, session1, 1, 100L, 2L, "nonce-seq-2").accepted(),
          "seq=2 must pass");
      BetPlacementResult alt1 = gateway.placeBet(dao, 104, session1, 1, 100L, 1L, "nonce-seq-1b");
      assertTrue(!alt1.accepted(), "Alternating replay seq=1 must be rejected");
      assertEquals("SESSION_REPLAY", alt1.rejectReason(), "Must reject with SESSION_REPLAY");
      BetPlacementResult alt2 = gateway.placeBet(dao, 104, session1, 1, 100L, 2L, "nonce-seq-2b");
      assertTrue(!alt2.accepted(), "Alternating replay seq=2 must be rejected");
      assertEquals("SESSION_REPLAY", alt2.rejectReason(), "Must reject with SESSION_REPLAY");

      // Layer 1b: 8-bit wrap-around sequence 254 -> 255 -> 0 -> 1 then replay 255 & 0.
      Session wrapSession = new Session("sess-wrap", null, null);
      assertTrue(guard.acceptEnvelopeByteSeq(wrapSession, 254), "wrap 254");
      assertTrue(guard.acceptEnvelopeByteSeq(wrapSession, 255), "wrap 255");
      assertTrue(guard.acceptEnvelopeByteSeq(wrapSession, 0), "wrap 0");
      assertTrue(guard.acceptEnvelopeByteSeq(wrapSession, 1), "wrap 1");
      assertTrue(!guard.acceptEnvelopeByteSeq(wrapSession, 255), "replay wrapped 255 must fail");
      assertTrue(!guard.acceptEnvelopeByteSeq(wrapSession, 0), "replay wrapped 0 must fail");

      // Layer 2: disconnect & reconnect with brand-new Session replaying same client_nonce.
      Session reconnectedSession = new Session("sess-reconnected", null, null);
      BetPlacementResult reconnectReplay =
          gateway.placeBet(dao, 104, reconnectedSession, 1, 100L, 1L, "nonce-seq-1");
      assertTrue(!reconnectReplay.accepted(), "Reconnect replay with same nonce must be rejected");
      assertEquals(
          "PERSISTENT_REPLAY",
          reconnectReplay.rejectReason(),
          "Must reject with PERSISTENT_REPLAY");

      assertEquals(19_800L, queryGold(db, 104), "Only 2 legitimate bets (200 gold) should be deducted");
      assertEquals(2, queryTicketCount(db, 4), "Only 2 tickets should be persisted");
    } finally {
      cleanupDbFiles(dbPath);
    }
  }

  /**
   * 断言 5：16 线程并发双发领奖包（SETTLED）与流局退款包（VOID），总派彩严格等于单次应得金额，零双花。
   */
  private static void test5SixteenThreadConcurrentPayoutAndVoidRefundZeroDoubleSpend()
      throws Exception {
    Path dbPath = Files.createTempFile("l007-test5-", ".db");
    try (Database db = new Database(dbPath.toString())) {
      initMinimalCharacterTable(db);
      seedCharacter(db, 201, 10_000L);
      seedCharacter(db, 202, 10_000L);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      AtomicLong clock = new AtomicLong(100_000L);
      L007BettingRiskGateway gateway = new L007BettingRiskGateway(clock::get);

      // 5a: Settled payout concurrency (16 threads).
      // Pool = 1000 (char 201, opt 1) + 1000 (char 202, opt 2) = 2000; fee = 5% (500 bps) -> 1900.
      gateway.openBettingRound(dao, 50, 110_000L, 500);
      assertTrue(
          gateway.placeBet(dao, 201, new Session("p201-a", null, null), 1, 1_000L, 1L, "r50-201")
              .accepted(),
          "Player 201 bet on round 50");
      assertTrue(
          gateway.placeBet(dao, 202, new Session("p202-a", null, null), 2, 1_000L, 1L, "r50-202")
              .accepted(),
          "Player 202 bet on round 50");
      assertTrue(gateway.closeBettingRound(dao, 50), "Close round 50");
      clock.set(110_000L);
      gateway.settleBettingRound(dao, 50, 1, "Hero201");

      long goldBeforeClaim = queryGold(db, 201);
      long totalSettledPayout = runConcurrentClaims(gateway, dao, 201, 50, 16, "claim-r50-");
      assertEquals(1_900L, totalSettledPayout, "16 concurrent settled claims must pay exactly 1900");
      assertEquals(
          goldBeforeClaim + 1_900L,
          queryGold(db, 201),
          "Player 201 DB gold must increase by exactly 1900");

      // 5b: Void refund concurrency (16 threads).
      // Round 51: char 201 bets 1500, char 202 bets 500 -> void -> char 201 refund strictly 1500.
      clock.set(120_000L);
      gateway.openBettingRound(dao, 51, 130_000L, 500);
      assertTrue(
          gateway.placeBet(dao, 201, new Session("p201-b", null, null), 1, 1_500L, 1L, "r51-201")
              .accepted(),
          "Player 201 bet on round 51");
      assertTrue(
          gateway.placeBet(dao, 202, new Session("p202-b", null, null), 2, 500L, 1L, "r51-202")
              .accepted(),
          "Player 202 bet on round 51");
      gateway.voidBettingRound(dao, 51, "MATCH_CANCELLED");
      assertEquals("VOID", queryRoundState(db, 51), "Round 51 must be VOID");

      long goldBeforeRefund = queryGold(db, 201);
      long totalVoidRefund = runConcurrentClaims(gateway, dao, 201, 51, 16, "refund-r51-");
      assertEquals(1_500L, totalVoidRefund, "16 concurrent void refunds must pay exactly 1500");
      assertEquals(
          goldBeforeRefund + 1_500L,
          queryGold(db, 201),
          "Player 201 DB gold must increase by exactly 1500 after void refund");
    } finally {
      cleanupDbFiles(dbPath);
    }
  }

  /**
   * 断言 6：满钱包（接近 Integer.MAX_VALUE）与超大派彩（> Integer.MAX_VALUE）自动回退邮件分片发放。
   */
  private static void test6FullWalletAndOversizedPayoutMailFallback() throws Exception {
    Path dbPath = Files.createTempFile("l007-test6-", ".db");
    try (Database db = new Database(dbPath.toString())) {
      initMinimalCharacterTable(db);
      initMailTables(db);
      long nearCap = (long) Integer.MAX_VALUE - 100L;
      seedCharacter(db, 601, nearCap);
      seedCharacter(db, 602, 10_000L);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      AtomicLong clock = new AtomicLong(200_000L);
      L007BettingRiskGateway gateway = new L007BettingRiskGateway(clock::get);

      // 6a: Full wallet fallback (wallet = MAX_INT - 100, bet 500 -> MAX_INT - 600, win 1000 -> overflow!)
      gateway.openBettingRound(dao, 60, 210_000L, 0);
      assertTrue(
          gateway.placeBet(dao, 601, new Session("p601", null, null), 1, 500L, 1L, "r60-601").accepted(),
          "near-cap player places 500");
      assertTrue(
          gateway.placeBet(dao, 602, new Session("p602", null, null), 2, 500L, 1L, "r60-602").accepted(),
          "opponent places 500");
      assertTrue(gateway.closeBettingRound(dao, 60), "close round 60");
      clock.set(210_000L);
      gateway.settleBettingRound(dao, 60, 1, "RichWinner");

      long goldBeforeClaim = queryGold(db, 601);
      PayoutClaimResult fullWalletClaim =
          gateway.claimPayoutOrRefund(dao, 601, null, 60, 1L, "r60-claim-601");
      assertTrue(fullWalletClaim.claimed(), "full-wallet payout must succeed via mail fallback");
      assertEquals(1_000L, fullWalletClaim.payoutGold(), "payout is 1000");
      assertEquals(goldBeforeClaim, queryGold(db, 601), "wallet gold unchanged when routed to mail");
      assertEquals(1_000L, queryMailGoldSum(db, 601), "mail table holds exact 1000 gold");
      assertEquals(1, queryMailCount(db, 601), "1 mail chunk delivered for 1000 gold");

      // 6b: Oversized payout > Integer.MAX_VALUE split into 2 mail chunks
      long oversizedPayout = (long) Integer.MAX_VALUE + 1_000L;
      seedCharacter(db, 603, 1_000L);
      dao.runAtomic(
          true,
          conn -> {
            L007BettingStore.insertOpenRoundInTx(conn, 61, 0, 220_000L, 215_000L);
            L007BettingStore.insertTicketInTx(conn, 603, 61, 1, 1_000L, 216_000L);
            L007BettingStore.closeOpenRoundInTx(conn, 61, 219_000L);
            L007BettingStore.settleClosedRoundInTx(
                conn, 61, 1, "Whale", oversizedPayout, 1_000L, 220_000L);
            var ledger =
                new UnifiedGameLedgerRepository(conn, L007BettingRiskGateway.OP_BETTING_REQUEST, "seed:r61:pool");
            String pool = L007BettingStore.bettingPoolAccount(61);
            ledger.transfer("system:seed", pool, "GOLD", 0L, Integer.MAX_VALUE, 0L, Integer.MAX_VALUE);
            ledger.transfer("system:seed", pool, "GOLD", 0L, 1_000L, 0L, oversizedPayout);
            return null;
          });
      PayoutClaimResult bigClaim =
          gateway.claimPayoutOrRefund(dao, 603, null, 61, 1L, "r61-claim-603");
      assertTrue(bigClaim.claimed(), "oversized > int32 payout must succeed via chunked mail");
      assertEquals(oversizedPayout, bigClaim.payoutGold(), "exact oversized payout recorded");
      assertEquals(oversizedPayout, queryMailGoldSum(db, 603), "mail chunks sum to exact oversized payout");
      assertEquals(2, queryMailCount(db, 603), "oversized payout split into 2 mail chunks");
    } finally {
      cleanupDbFiles(dbPath);
    }
  }

  /**
   * 断言 7：原生 type16 == 14652 数组包正确解码入账，optionId = 0xFFFFFFFF (-1) 与非白名单选项 100% 拒绝。
   */
  private static void test7NativeArrayDecodeOptionWhitelistAndInvalidOptionRejected() throws Exception {
    Path dbPath = Files.createTempFile("l007-test7-", ".db");
    try (Database db = new Database(dbPath.toString())) {
      initMinimalCharacterTable(db);
      seedCharacter(db, 701, 50_000L);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      AtomicLong clock = new AtomicLong(300_000L);
      L007BettingRiskGateway gateway = new L007BettingRiskGateway(clock::get);
      gateway.openBettingRound(dao, 70, 360_000L, 500);
      L007BettingOddsAndOptionGuard.registerRoundOptions(dao, 70, List.of(1, 2));

      Session offline = new Session("offline-701", null, null);
      offline.characterId(701);

      // 12B native array header (type16 == 14652, count = 5 -> stake = 500)
      byte[] arr12 = new PacketWriter().u32(1).u16(7).u16(14652).u32(5).toByteArray();
      Map<String, Object> ov1 = new LinkedHashMap<>();
      gateway.handleBettingRequest(
          dao, 701, offline, new Packet(L007BettingRiskGateway.OP_BETTING_REQUEST, arr12), ov1);
      assertEquals(0L, ((Number) ov1.get("Result")).longValue(), "12B native array bet must succeed");

      // Variable-length native u32 array (type16 == 14652, count = 3 -> stake = 300)
      byte[] arrVar =
          new PacketWriter().u32(2).u16(9).u16(14652).u32(3).u32(11).u32(22).u32(33).toByteArray();
      Map<String, Object> ov2 = new LinkedHashMap<>();
      gateway.handleBettingRequest(
          dao, 701, offline, new Packet(L007BettingRiskGateway.OP_BETTING_REQUEST, arrVar), ov2);
      assertEquals(0L, ((Number) ov2.get("Result")).longValue(), "var-len native array bet must succeed");
      assertEquals(49_200L, queryGold(db, 701), "native array bets deducted 500 + 300 = 800");

      // optionId = 0xFFFFFFFF (-1) rejected
      byte[] negOpt = new PacketWriter().u32(0xFFFFFFFF).u32(500).toByteArray();
      Map<String, Object> ovNeg = new LinkedHashMap<>();
      gateway.handleBettingRequest(
          dao, 701, offline, new Packet(L007BettingRiskGateway.OP_BETTING_REQUEST, negOpt), ovNeg);
      assertEquals(1L, ((Number) ovNeg.get("Result")).longValue(), "optionId=0xFFFFFFFF must be rejected");

      // Non-whitelisted optionId = 99 rejected
      byte[] nonWhitelist = new PacketWriter().u32(99).u32(500).toByteArray();
      Map<String, Object> ovBad = new LinkedHashMap<>();
      gateway.handleBettingRequest(
          dao, 701, offline, new Packet(L007BettingRiskGateway.OP_BETTING_REQUEST, nonWhitelist), ovBad);
      assertEquals(1L, ((Number) ovBad.get("Result")).longValue(), "non-whitelisted optionId=99 must be rejected");
      assertEquals(49_200L, queryGold(db, 701), "rejected bets must not deduct gold");
      assertEquals(2, queryTicketCount(db, 70), "only 2 valid tickets persisted");
    } finally {
      cleanupDbFiles(dbPath);
    }
  }

  /**
   * 断言 8：离线会话连下两笔同金额同选项注单均成功；显式 clientNonce 仍去重；软删除角色下注与领奖均被拒。
   */
  private static void test8OfflineConsecutiveIdenticalBetsAndSoftDeleteRejected() throws Exception {
    Path dbPath = Files.createTempFile("l007-test8-", ".db");
    try (Database db = new Database(dbPath.toString())) {
      initMinimalCharacterTable(db);
      seedCharacter(db, 801, 20_000L);
      seedCharacter(db, 802, 20_000L);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      AtomicLong clock = new AtomicLong(400_000L);
      L007BettingRiskGateway gateway = new L007BettingRiskGateway(clock::get);
      gateway.openBettingRound(dao, 80, 460_000L, 0);

      Session offline = new Session("offline-801", null, null);
      offline.characterId(801);
      byte[] sameBody = new PacketWriter().u32(1).u32(500).toByteArray();

      Map<String, Object> ov1 = new LinkedHashMap<>();
      gateway.handleBettingRequest(
          dao, 801, offline, new Packet(L007BettingRiskGateway.OP_BETTING_REQUEST, sameBody), ov1);
      assertEquals(0L, ((Number) ov1.get("Result")).longValue(), "1st offline bet succeeds");

      Map<String, Object> ov2 = new LinkedHashMap<>();
      gateway.handleBettingRequest(
          dao, 801, offline, new Packet(L007BettingRiskGateway.OP_BETTING_REQUEST, sameBody), ov2);
      assertEquals(0L, ((Number) ov2.get("Result")).longValue(), "2nd identical offline bet must NOT be killed");
      assertEquals(19_000L, queryGold(db, 801), "both offline bets deducted 500 + 500 = 1000");
      assertEquals(2, queryTicketCount(db, 80), "2 tickets persisted for consecutive offline bets");

      // Explicit clientNonce in overrides still deduplicates
      Map<String, Object> ovExp1 = new LinkedHashMap<>();
      ovExp1.put("clientNonce", "explicit-idem-801");
      gateway.handleBettingRequest(
          dao, 801, offline, new Packet(L007BettingRiskGateway.OP_BETTING_REQUEST, sameBody), ovExp1);
      assertEquals(0L, ((Number) ovExp1.get("Result")).longValue(), "1st explicit-nonce bet succeeds");

      Map<String, Object> ovExp2 = new LinkedHashMap<>();
      ovExp2.put("clientNonce", "explicit-idem-801");
      gateway.handleBettingRequest(
          dao, 801, offline, new Packet(L007BettingRiskGateway.OP_BETTING_REQUEST, sameBody), ovExp2);
      assertEquals(1L, ((Number) ovExp2.get("Result")).longValue(), "duplicate explicit-nonce bet rejected");

      // Soft-deleted character 802 rejected on placeBet
      try (Connection c = db.open(); Statement st = c.createStatement()) {
        st.execute("UPDATE game_character SET delete_at = datetime('now') WHERE id = 802");
      }
      BetPlacementResult delBet =
          gateway.placeBet(dao, 802, new Session("del-802", null, null), 1, 500L, 1L, "del-bet-802");
      assertTrue(!delBet.accepted(), "soft-deleted character must be rejected on placeBet");
    } finally {
      cleanupDbFiles(dbPath);
    }
  }

  private static long runConcurrentClaims(
      L007BettingRiskGateway gateway,
      P12WaveStateDao dao,
      int characterId,
      int roundId,
      int threads,
      String noncePrefix)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    try {
      List<Future<PayoutClaimResult>> futures = new ArrayList<>(threads);
      for (int i = 0; i < threads; i++) {
        final int idx = i;
        // Mix duplicate nonces (even threads) and unique nonces (odd threads) to attack both layers.
        final String nonce = (idx % 2 == 0) ? (noncePrefix + "dup") : (noncePrefix + idx);
        Callable<PayoutClaimResult> task =
            () -> {
              ready.countDown();
              start.await(5, TimeUnit.SECONDS);
              return gateway.claimPayoutOrRefund(dao, characterId, null, roundId, idx + 1L, nonce);
            };
        futures.add(pool.submit(task));
      }
      assertTrue(ready.await(5, TimeUnit.SECONDS), "All 16 claim threads must be ready");
      start.countDown();

      long sumPayout = 0L;
      int successCount = 0;
      for (Future<PayoutClaimResult> future : futures) {
        PayoutClaimResult res = future.get(10, TimeUnit.SECONDS);
        if (res.claimed()) {
          successCount++;
          sumPayout += res.payoutGold();
        } else {
          assertEquals(0L, res.payoutGold(), "Rejected concurrent claim must return 0 payout");
        }
      }
      assertEquals(1, successCount, "Exactly 1 of 16 concurrent claims must succeed");
      return sumPayout;
    } finally {
      pool.shutdownNow();
    }
  }

  private static void initMinimalCharacterTable(Database db) throws Exception {
    try (Connection c = db.open();
        Statement st = c.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY,"
              + "gold INTEGER NOT NULL DEFAULT 0,"
              + "dia INTEGER NOT NULL DEFAULT 0,"
              + "delete_at TEXT,"
              + "updated_at TEXT NOT NULL DEFAULT (datetime('now')))");
    }
  }

  private static void initMailTables(Database db) throws Exception {
    try (Connection c = db.open();
        Statement st = c.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS track2_mail ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
              + " milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,"
              + " sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),"
              + " item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),"
              + " is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,"
              + " deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_mail_delivery ("
              + "owner INTEGER NOT NULL, source_key TEXT NOT NULL,"
              + " mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
    }
  }

  private static long queryMailGoldSum(Database db, int owner) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps =
            c.prepareStatement("SELECT COALESCE(SUM(gold), 0) FROM track2_mail WHERE owner = ?")) {
      ps.setInt(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static int queryMailCount(Database db, int owner) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps =
            c.prepareStatement("SELECT COUNT(*) FROM track2_mail WHERE owner = ?")) {
      ps.setInt(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void seedCharacter(Database db, int id, long gold) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps =
            c.prepareStatement("INSERT INTO game_character(id, gold, dia) VALUES(?, ?, 0)")) {
      ps.setInt(1, id);
      ps.setLong(2, gold);
      ps.executeUpdate();
    }
  }

  private static long queryGold(Database db, int id) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps = c.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, id);
      try (ResultSet rs = ps.executeQuery()) {
        assertTrue(rs.next(), "Character row must exist");
        return rs.getLong(1);
      }
    }
  }

  private static int queryTicketCount(Database db, int roundId) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps =
            c.prepareStatement("SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = ?")) {
      ps.setInt(1, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static String queryRoundState(Database db, int roundId) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps =
            c.prepareStatement("SELECT state FROM p12_betting_round WHERE round_id = ?")) {
      ps.setInt(1, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        assertTrue(rs.next(), "Round row must exist");
        return rs.getString(1);
      }
    }
  }

  private static void cleanupDbFiles(Path dbPath) {
    for (String suffix : new String[] {"", "-wal", "-shm"}) {
      try {
        Files.deleteIfExists(Path.of(dbPath.toString() + suffix));
      } catch (Exception ignored) {
        // Best-effort temp cleanup.
      }
    }
  }

  private static void assertThrowsBusinessRejection(Runnable action, String message) {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException: " + message);
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void assertEquals(long expected, long actual, String message) {
    if (expected != actual) {
      throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }

  private static void assertEquals(String expected, String actual, String message) {
    if (!java.util.Objects.equals(expected, actual)) {
      throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }
}
