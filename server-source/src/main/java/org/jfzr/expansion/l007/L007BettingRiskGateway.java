/* 【模块职责】实现 L007 事务内毫秒级封盘铁闸、严格单向轮次状态机与防双花派彩/退款网关。
 * 【上游入口与下游输出】承接 0x30A2 下注与 0xAB57 领奖/退款路由及运维开封盘指令；经 P12WaveStateDao.runAtomic 写库并记账。
 * 【线程模型与不变量】所有封盘时间戳均在 runAtomic(true) 写锁临界区内采样；状态机仅许 OPEN->CLOSED->SETTLED 或 OPEN/CLOSED->VOID。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改封盘判定、状态跃迁或派彩逻辑后，必须运行 L007BettingCloseLockSecurityTest 全量断言。
 */

package org.jfzr.expansion.l007;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.expansion.l007.L007BettingStore.BettingRoundRow;
import org.jfzr.expansion.l007.L007BettingStore.PlacedTicketRow;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;

/** In-transaction millisecond close-lock and anti-replay risk gateway for L007 betting. */
public final class L007BettingRiskGateway {
  public static final int OP_BETTING_REQUEST = P12EconomyService.OP_BETTING_REQUEST;
  public static final int OP_BETTING_REWARD = P12EconomyService.OP_BETTING_REWARD;
  public static final int MAX_BET_TICKETS_PER_ROUND = 10;
  public static final long MAX_BET_STAKE = 10_000_000L;
  private static final int MAX_BETTING_PAYLOAD_BYTES = 4096;
  private static final L007BettingRiskGateway DEFAULT =
      new L007BettingRiskGateway(System::currentTimeMillis, new L007ReplayGuard());

  private final LongSupplier wallClockMs;
  private final L007ReplayGuard replayGuard;

  public record BetPlacementResult(
      boolean accepted, long ticketId, int roundId, long goldAfter, String rejectReason) {
    static BetPlacementResult rejected(String reason) {
      return new BetPlacementResult(false, 0L, 0, 0L, reason);
    }
  }

  public record PayoutClaimResult(
      boolean claimed, int roundId, long payoutGold, long goldAfter, String rejectReason) {
    static PayoutClaimResult rejected(String reason) {
      return new PayoutClaimResult(false, 0, 0L, 0L, reason);
    }
  }

  public L007BettingRiskGateway() {
    this(System::currentTimeMillis, new L007ReplayGuard());
  }

  public L007BettingRiskGateway(LongSupplier wallClockMs) {
    this(wallClockMs, new L007ReplayGuard(wallClockMs));
  }

  public L007BettingRiskGateway(LongSupplier wallClockMs, L007ReplayGuard replayGuard) {
    this.wallClockMs = Objects.requireNonNull(wallClockMs, "wallClockMs");
    this.replayGuard = Objects.requireNonNull(replayGuard, "replayGuard");
  }

  public static L007BettingRiskGateway defaultGateway() {
    return DEFAULT;
  }

  public L007ReplayGuard replayGuard() {
    return replayGuard;
  }

  /** Static routing hook for 0x30A2 BettingRequest. */
  public static boolean routeBettingRequest(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    return DEFAULT.handleBettingRequest(stateDao, characterId, clientSession, packet, overrides);
  }

  /** Static routing hook for 0xAB57 BettingReward. */
  public static boolean routeBettingReward(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    return DEFAULT.handleBettingReward(stateDao, characterId, clientSession, packet, overrides);
  }

  /** Opens a new round strictly requiring closeAt > openAt (sampled inside write lock). */
  public void openBettingRound(
      P12WaveStateDao stateDao, int roundId, long closeAtMillis, int feeBps) {
    if (stateDao == null || roundId <= 0 || closeAtMillis <= 0L || feeBps < 0 || feeBps > 10000) {
      throw new BusinessRejectionException("Invalid betting round open parameters");
    }
    ensureSchemas(stateDao);
    stateDao.runAtomic(
        true,
        conn -> {
          long openAt = wallClockMs.getAsLong();
          if (closeAtMillis <= openAt) {
            throw new BusinessRejectionException("closeAt must be strictly greater than openAt");
          }
          if (L007BettingStore.loadRoundById(conn, roundId) != null) {
            throw new BusinessRejectionException("Betting round already exists: " + roundId);
          }
          if (L007BettingStore.countRoundTickets(conn, roundId) > 0) {
            throw new BusinessRejectionException("Betting round has historical tickets: " + roundId);
          }
          L007BettingStore.insertOpenRoundInTx(conn, roundId, feeBps, closeAtMillis, openAt);
          replayGuard.purgeExpiredNoncesInTx(conn, openAt, L007ReplayGuard.DEFAULT_PURGE_BATCH_LIMIT);
          return null;
        });
  }

  /** Transitions a round strictly OPEN -> CLOSED inside the write lock. */
  public boolean closeBettingRound(P12WaveStateDao stateDao, int roundId) {
    if (stateDao == null || roundId <= 0) {
      return false;
    }
    ensureSchemas(stateDao);
    return stateDao.runAtomic(true, conn -> {
      long txNow = wallClockMs.getAsLong();
      boolean closed = L007BettingStore.closeOpenRoundInTx(conn, roundId, txNow);
      replayGuard.purgeExpiredNoncesInTx(conn, txNow, L007ReplayGuard.DEFAULT_PURGE_BATCH_LIMIT);
      return closed;
    });
  }

  /** Settles a round strictly from CLOSED and only when close_at <= txNow. */
  public void settleBettingRound(
      P12WaveStateDao stateDao, int roundId, int winningOption, String winPlayer) {
    if (stateDao == null || roundId <= 0 || winningOption < 0) {
      throw new BusinessRejectionException("Invalid settlement parameters");
    }
    ensureSchemas(stateDao);
    stateDao.runAtomic(true, conn -> {
      long txNow = wallClockMs.getAsLong();
      BettingRoundRow round = L007BettingStore.loadRoundById(conn, roundId);
      if (round == null || !"CLOSED".equals(round.state())) {
        throw new BusinessRejectionException("Round must be CLOSED before settlement: " + roundId);
      }
      if (round.closeAt() <= 0L || txNow < round.closeAt()) {
        throw new BusinessRejectionException("Cannot settle before close_at: " + roundId);
      }
      long[] pools = L007BettingStore.readPendingRoundPools(conn, roundId, winningOption);
      verifySettlementConservation(pools[0], pools[1], round.feeBps());
      L007BettingStore.settleClosedRoundInTx(
          conn, roundId, winningOption, winPlayer, pools[0], pools[1], txNow);
      replayGuard.purgeExpiredNoncesInTx(conn, txNow, L007ReplayGuard.DEFAULT_PURGE_BATCH_LIMIT);
      return null;
    });
  }

  /** Voids a round strictly from OPEN/CLOSED -> VOID and freezes the refund pool snapshot. */
  public void voidBettingRound(P12WaveStateDao stateDao, int roundId, String reason) {
    if (stateDao == null || roundId <= 0) {
      throw new BusinessRejectionException("Invalid void round parameters");
    }
    ensureSchemas(stateDao);
    stateDao.runAtomic(true, conn -> {
      long txNow = wallClockMs.getAsLong();
      long[] pools = L007BettingStore.readPendingRoundPools(conn, roundId, -1);
      L007BettingStore.voidRoundInTx(conn, roundId, reason, pools[0], txNow);
      replayGuard.purgeExpiredNoncesInTx(conn, txNow, L007ReplayGuard.DEFAULT_PURGE_BATCH_LIMIT);
      return null;
    });
  }

  /** Places a bet with in-tx clock sampling, dual-layer replay guard, and double-entry ledger. */
  public BetPlacementResult placeBet(
      P12WaveStateDao stateDao,
      int characterId,
      Session session,
      int optionId,
      long stake,
      long seq,
      String clientNonce) {
    if (stateDao == null
        || characterId <= 0
        || stake <= 0L
        || stake > MAX_BET_STAKE
        || clientNonce == null
        || clientNonce.isBlank()) {
      return BetPlacementResult.rejected("INVALID_REQUEST");
    }
    if (session != null && !replayGuard.acceptSessionSeq(session, seq)) {
      return BetPlacementResult.rejected("SESSION_REPLAY");
    }
    ensureSchemas(stateDao);
    try {
      return stateDao.runAtomic(
          true, conn -> placeBetInTx(conn, characterId, optionId, stake, seq, clientNonce));
    } catch (BusinessRejectionException rejected) {
      return BetPlacementResult.rejected(rejected.getMessage());
    }
  }

  /** Claims settled payout or void refund atomically with dual-layer replay protection. */
  public PayoutClaimResult claimPayoutOrRefund(
      P12WaveStateDao stateDao,
      int characterId,
      Session session,
      int targetRoundId,
      long seq,
      String clientNonce) {
    if (stateDao == null || characterId <= 0 || clientNonce == null || clientNonce.isBlank()) {
      return PayoutClaimResult.rejected("INVALID_REQUEST");
    }
    if (session != null && !replayGuard.acceptSessionSeq(session, seq)) {
      return PayoutClaimResult.rejected("SESSION_REPLAY");
    }
    ensureSchemas(stateDao);
    try {
      return stateDao.runAtomic(
          true, conn -> claimPayoutInTx(conn, characterId, targetRoundId, seq, clientNonce));
    } catch (BusinessRejectionException rejected) {
      return PayoutClaimResult.rejected(rejected.getMessage());
    }
  }

  /** Protocol entrypoint for 0x30A2 BettingRequest. */
  public boolean handleBettingRequest(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (!P12StockSaveBridge.isEnabled()) {
      overrides.put("Result", 1);
      return true;
    }
    byte[] body =
        replayGuard.verifyEnvelopeWithWindow(clientSession, packet, 8, MAX_BETTING_PAYLOAD_BYTES);
    if (body == null || body.length < 8) {
      overrides.put("Result", 1);
      return true;
    }
    int optionId = (int) new PacketReader(body).u32();
    long stake = L007ReplayGuard.readBettingStake(body, MAX_BET_STAKE);
    int seq = Math.max(0, L007ReplayGuard.extractEnvelopeSeq(clientSession, packet));
    String nonce =
        replayGuard.buildTimeBucketPacketNonce(OP_BETTING_REQUEST, seq, body, wallClockMs.getAsLong());
    BetPlacementResult result = placeBet(stateDao, characterId, null, optionId, stake, seq, nonce);
    if (!result.accepted()) {
      overrides.put("Result", 1);
      return true;
    }
    overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    overrides.put("Result", 0);
    return true;
  }

  /** Protocol entrypoint for 0xAB57 BettingReward (settled payout or void refund). */
  public boolean handleBettingReward(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (!P12StockSaveBridge.isEnabled()) {
      overrides.put("IsSucceeded", false);
      overrides.put("Result", 1);
      return true;
    }
    byte[] body = replayGuard.verifyEnvelopeWithWindow(clientSession, packet, 0, 0);
    if (body == null) {
      overrides.put("IsSucceeded", false);
      overrides.put("Result", 1);
      return true;
    }
    int seq = Math.max(0, L007ReplayGuard.extractEnvelopeSeq(clientSession, packet));
    String nonce =
        replayGuard.buildTimeBucketPacketNonce(OP_BETTING_REWARD, seq, body, wallClockMs.getAsLong());
    PayoutClaimResult result = claimPayoutOrRefund(stateDao, characterId, null, 0, seq, nonce);
    if (!result.claimed() || result.payoutGold() <= 0L) {
      overrides.put("IsSucceeded", false);
      overrides.put("Result", 1);
      return true;
    }
    overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    overrides.put("IsSucceeded", true);
    stateDao.putPreference(characterId, "betting_last_reward", "CLAIMED");
    return true;
  }

  private void ensureSchemas(P12WaveStateDao stateDao) {
    L007BettingStore.ensureRoundSchema(stateDao);
    replayGuard.ensureSchema(stateDao);
  }

  private BetPlacementResult placeBetInTx(
      Connection conn, int characterId, int optionId, long stake, long seq, String clientNonce)
      throws SQLException {
    long txNow = wallClockMs.getAsLong();
    BettingRoundRow active = L007BettingStore.loadLatestRound(conn);
    if (active == null || !"OPEN".equals(active.state())) {
      throw new BusinessRejectionException("ROUND_NOT_OPEN");
    }
    if (active.closeAt() <= 0L) {
      throw new BusinessRejectionException("INVALID_CLOSE_AT");
    }
    if (txNow >= active.closeAt()) {
      throw new BusinessRejectionException("ROUND_CLOSED_BY_CLOCK");
    }
    int roundId = active.roundId();
    if (!replayGuard.claimPersistentNonceInTx(
        conn, characterId, OP_BETTING_REQUEST, roundId, clientNonce, seq, txNow)) {
      throw new BusinessRejectionException("PERSISTENT_REPLAY");
    }
    if (L007BettingStore.countCharacterRoundTickets(conn, characterId, roundId)
        >= MAX_BET_TICKETS_PER_ROUND) {
      throw new BusinessRejectionException("TICKET_QUOTA_EXCEEDED");
    }
    long nextGold = L007BettingStore.debitGoldInTx(conn, characterId, stake);
    long ticketId =
        L007BettingStore.insertTicketInTx(conn, characterId, roundId, optionId, stake, txNow);
    String poolAccount = L007BettingStore.bettingPoolAccount(roundId);
    long poolAfter = Math.addExact(L007BettingStore.queryBettingPoolBalance(conn, poolAccount), stake);
    var ledger = new UnifiedGameLedgerRepository(
        conn, OP_BETTING_REQUEST, "bet:stake:" + roundId + ":" + ticketId);
    ledger.transfer(
        UnifiedGameLedgerRepository.player(characterId), poolAccount, "GOLD", 0L, stake, nextGold, poolAfter);
    return new BetPlacementResult(true, ticketId, roundId, nextGold, "");
  }

  private PayoutClaimResult claimPayoutInTx(
      Connection conn, int characterId, int targetRoundId, long seq, String clientNonce)
      throws SQLException {
    long txNow = wallClockMs.getAsLong();
    int roundId =
        targetRoundId > 0 ? targetRoundId : L007BettingStore.findClaimableRoundId(conn, characterId);
    if (roundId <= 0) {
      return PayoutClaimResult.rejected("NO_CLAIMABLE_ROUND");
    }
    BettingRoundRow round = L007BettingStore.loadRoundById(conn, roundId);
    if (round == null || (!"SETTLED".equals(round.state()) && !"VOID".equals(round.state()))) {
      return PayoutClaimResult.rejected("ROUND_NOT_CLAIMABLE");
    }
    if (!replayGuard.claimPersistentNonceInTx(
        conn, characterId, OP_BETTING_REWARD, roundId, clientNonce, seq, txNow)) {
      throw new BusinessRejectionException("PERSISTENT_REPLAY");
    }
    boolean isVoid = "VOID".equals(round.state());
    long totalPool = Math.max(0L, round.settledTotalPool());
    long winPool = isVoid ? 0L : Math.max(0L, round.settledWinPool());
    boolean refundAll = isVoid || (winPool == 0L && totalPool > 0L);
    long distributable =
        refundAll ? totalPool : P12EconomyService.computeDistributablePool(totalPool, round.feeBps());
    long payout =
        settleTicketsInTx(
            conn, characterId, roundId, round.winningOption(), refundAll, distributable, winPool, txNow);
    if (payout <= 0L) {
      return PayoutClaimResult.rejected("NO_PAYOUT");
    }
    long nextGold = disbursePayoutInTx(conn, roundId, characterId, totalPool, distributable, winPool, payout);
    return new PayoutClaimResult(true, roundId, payout, nextGold, "");
  }

  private long settleTicketsInTx(
      Connection conn,
      int characterId,
      int roundId,
      int winOption,
      boolean refundAll,
      long distributable,
      long winPool,
      long txNow)
      throws SQLException {
    List<PlacedTicketRow> tickets = L007BettingStore.loadPlacedTickets(conn, characterId, roundId);
    long totalPayout = 0L;
    for (PlacedTicketRow ticket : tickets) {
      boolean won = !refundAll && ticket.optionId() == winOption && winPool > 0L;
      String nextStatus = "LOST";
      if (refundAll) {
        nextStatus = "REFUNDED";
      } else if (won) {
        nextStatus = "CLAIMED";
      }
      if (!L007BettingStore.transitionPlacedTicket(conn, ticket.ticketId(), nextStatus, txNow)) {
        continue;
      }
      long ticketPayout = computeSingleTicketPayout(ticket.stake(), refundAll, won, distributable, winPool);
      totalPayout = Math.addExact(totalPayout, ticketPayout);
    }
    return totalPayout;
  }

  private long disbursePayoutInTx(
      Connection conn,
      int roundId,
      int characterId,
      long totalPool,
      long distributable,
      long winPool,
      long payout)
      throws SQLException {
    long feeCollected = winPool == 0L ? 0L : Math.subtractExact(totalPool, distributable);
    long priorPayout = L007BettingStore.queryRoundJournalPayout(conn, roundId);
    long cumulativePayout = Math.addExact(priorPayout, payout);
    if (!P12EconomyService.verifyBettingPoolConservation(totalPool, cumulativePayout, feeCollected)) {
      throw new BusinessRejectionException("POOL_CONSERVATION_VIOLATION");
    }
    String poolAccount = L007BettingStore.bettingPoolAccount(roundId);
    long poolBalance = L007BettingStore.queryBettingPoolBalance(conn, poolAccount);
    if (poolBalance < payout) {
      throw new BusinessRejectionException("POOL_BALANCE_INSUFFICIENT");
    }
    long nextGold = L007BettingStore.creditGoldInTx(conn, characterId, payout);
    var ledger =
        new UnifiedGameLedgerRepository(
            conn, OP_BETTING_REWARD, "bet:payout:" + roundId + ":" + characterId);
    ledger.transfer(
        poolAccount,
        UnifiedGameLedgerRepository.player(characterId),
        "GOLD",
        0L,
        payout,
        poolBalance - payout,
        nextGold);
    return nextGold;
  }

  private static void verifySettlementConservation(long totalPool, long winPool, int feeBps) {
    long distributable = P12EconomyService.computeDistributablePool(totalPool, feeBps);
    long plannedPayout = winPool == 0L ? totalPool : distributable;
    long feeCollected = winPool == 0L ? 0L : Math.subtractExact(totalPool, distributable);
    if (!P12EconomyService.verifyBettingPoolConservation(totalPool, plannedPayout, feeCollected)) {
      throw new BusinessRejectionException("Betting pool conservation check failed");
    }
  }

  private static long computeSingleTicketPayout(
      long stake, boolean refundAll, boolean won, long distributable, long winPool) {
    if (refundAll) {
      return stake;
    }
    if (!won) {
      return 0L;
    }
    return P12EconomyService.computeTicketPayout(stake, distributable, winPool);
  }
}
