/* 【模块职责】实现竞猜开盘、下注、零误差结算与流局退款的复式记账引擎。
 * 【上游入口与下游输出】L007 扩展入口调用；经 L007BettingLedgerStore 写入 p12_betting_*、l007_betting_* 与复式账本。
 * 【线程模型与不变量】所有变更在 P12WaveStateDao.runAtomic 事务内原子提交；沿用 betting:round:<id> 命名兼容邮件回退。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改抽水、粉尘或封顶储备划转后，运行 L007BettingConservationTest 验证总账零误差。
 */

package org.jfzr.expansion.l007;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.expansion.l007.L007BettingLedgerStore.PlannedTicket;
import org.jfzr.expansion.l007.L007BettingLedgerStore.RoundSettleRow;
import org.jfzr.expansion.l007.L007BettingLedgerStore.TicketRow;
import org.jfzr.expansion.l007.L007BettingOddsAndOptionGuard.CappedPayoutQuote;
import org.jfzr.feature.P12EconomyService;

public final class L007BettingConservationEngine {
  public static final String SYSTEM_BETTING_FEE_ACCOUNT = "system:betting_fee";
  public static final String SYSTEM_BETTING_DUST_ACCOUNT = "system:betting_dust";
  public static final String SYSTEM_BETTING_RESERVE_ACCOUNT = "system:betting_reserve";
  public static final String VALID_TICKET_STATUS_SQL = "('PLACED','CLAIMED','LOST','REFUNDED')";
  private static final int MAX_TICKETS_PER_ROUND = 10;

  public record SettlementSnapshot(
      int roundId,
      String mode,
      int winningOption,
      int feeBps,
      long maxOddsBps,
      long totalPool,
      long winningPool,
      long distributablePool,
      long feeCollected,
      long plannedTotalPayout,
      long plannedTotalRefund,
      long roundingDust,
      long oddsCapReserve) {
    public long totalResidual() {
      return Math.addExact(roundingDust, oddsCapReserve);
    }
  }

  public record ClaimOutcome(
      int roundId, int characterId, int ticketsProcessed, long paidGold, boolean usedMailFallback) {}

  private L007BettingConservationEngine() {}

  public static String bettingPoolAccount(int roundId) {
    if (roundId <= 0) {
      throw new BusinessRejectionException("Invalid betting roundId: " + roundId);
    }
    return "betting:round:" + roundId;
  }

  public static void ensureSchema(P12WaveStateDao stateDao) {
    if (stateDao == null) {
      throw new BusinessRejectionException("Missing P12WaveStateDao");
    }
    stateDao.runAtomic(
        true,
        conn -> {
          L007BettingLedgerStore.ensureSchemaInTx(conn);
          return null;
        });
  }

  public static void openRound(
      P12WaveStateDao stateDao,
      int roundId,
      long closeAtMillis,
      int feeBps,
      long maxOddsBps,
      Collection<Integer> allowedOptions) {
    openRound(stateDao, roundId, -1L, closeAtMillis, feeBps, maxOddsBps, allowedOptions);
  }

  public static void openRound(
      P12WaveStateDao stateDao,
      int roundId,
      long openAtMillis,
      long closeAtMillis,
      int feeBps,
      long maxOddsBps,
      Collection<Integer> allowedOptions) {
    if (stateDao == null || roundId <= 0 || closeAtMillis <= 0L) {
      throw new BusinessRejectionException("Invalid betting round open parameters");
    }
    int safeFee = Math.max(0, Math.min(L007BettingOddsAndOptionGuard.MAX_FEE_BPS, feeBps));
    L007BettingOddsAndOptionGuard.normalizeMaxOddsBps(maxOddsBps);
    stateDao.runAtomic(
        true,
        conn -> {
          long effectiveOpenAt = openAtMillis >= 0L ? openAtMillis : System.currentTimeMillis();
          if (closeAtMillis <= effectiveOpenAt) {
            throw new BusinessRejectionException("closeAt must be strictly greater than openAt");
          }
          L007BettingLedgerStore.ensureSchemaInTx(conn);
          L007BettingOddsAndOptionGuard.registerRoundOptionsInTx(conn, roundId, allowedOptions);
          L007BettingLedgerStore.insertOpenRound(conn, roundId, safeFee, closeAtMillis, effectiveOpenAt);
          return null;
        });
  }

  public static long placeBet(
      P12WaveStateDao stateDao, int characterId, int roundId, int optionId, long stake) {
    if (stateDao == null || characterId <= 0 || roundId <= 0 || stake <= 0L || stake > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("Invalid betting placement parameters");
    }
    long now = System.currentTimeMillis();
    return stateDao.runAtomic(
        true, conn -> placeBetInTx(conn, characterId, roundId, optionId, stake, now));
  }

  public static SettlementSnapshot settleRound(
      P12WaveStateDao stateDao, int roundId, int winningOption, String winPlayer, long maxOddsBps) {
    return settleRound(
        stateDao, roundId, winningOption, winPlayer, maxOddsBps, System.currentTimeMillis());
  }

  public static SettlementSnapshot settleRound(
      P12WaveStateDao stateDao,
      int roundId,
      int winningOption,
      String winPlayer,
      long maxOddsBps,
      long nowMillis) {
    long safeMaxOdds = L007BettingOddsAndOptionGuard.normalizeMaxOddsBps(maxOddsBps);
    return stateDao.runAtomic(
        true,
        conn -> settleRoundInTx(conn, roundId, winningOption, winPlayer, safeMaxOdds, nowMillis));
  }

  public static SettlementSnapshot voidRound(P12WaveStateDao stateDao, int roundId) {
    long now = System.currentTimeMillis();
    return stateDao.runAtomic(true, conn -> voidRoundInTx(conn, roundId, now));
  }

  public static ClaimOutcome claimRoundOutcome(
      P12WaveStateDao stateDao, int roundId, int characterId) {
    if (stateDao == null || roundId <= 0 || characterId <= 0) {
      throw new BusinessRejectionException("Invalid betting claim parameters");
    }
    long now = System.currentTimeMillis();
    return stateDao.runAtomic(true, conn -> claimRoundOutcomeInTx(conn, roundId, characterId, now));
  }

  public static long queryPoolAccountBalance(Connection conn, int roundId) throws SQLException {
    return L007BettingLedgerStore.queryAccountBalance(conn, bettingPoolAccount(roundId));
  }

  static long queryAccountBalance(Connection conn, String account) throws SQLException {
    return L007BettingLedgerStore.queryAccountBalance(conn, account);
  }

  private static long placeBetInTx(
      Connection conn, int characterId, int roundId, int optionId, long stake, long now)
      throws SQLException {
    L007BettingLedgerStore.ensureSchemaInTx(conn);
    L007BettingOddsAndOptionGuard.requireAllowedOption(conn, roundId, optionId);
    L007BettingLedgerStore.assertRoundOpenForBet(conn, roundId, now);
    if (L007BettingLedgerStore.countCharacterValidTickets(conn, characterId, roundId)
        >= MAX_TICKETS_PER_ROUND) {
      throw new BusinessRejectionException("Betting ticket quota exceeded for round " + roundId);
    }
    long nextGold = L007BettingLedgerStore.adjustCharacterGold(conn, characterId, -stake);
    long ticketId =
        L007BettingLedgerStore.insertTicket(conn, characterId, roundId, optionId, stake, now);
    String poolAccount = bettingPoolAccount(roundId);
    var ledger =
        new UnifiedGameLedgerRepository(
            conn, P12EconomyService.OP_BETTING_REQUEST, "l007:bet:stake:" + roundId + ":" + ticketId);
    long poolAfter =
        Math.addExact(L007BettingLedgerStore.queryAccountBalance(conn, poolAccount), stake);
    ledger.transfer(
        UnifiedGameLedgerRepository.player(characterId),
        poolAccount,
        "GOLD",
        0L,
        stake,
        nextGold,
        poolAfter);
    return ticketId;
  }

  private static SettlementSnapshot settleRoundInTx(
      Connection conn, int roundId, int winningOption, String winPlayer, long maxOddsBps, long now)
      throws SQLException {
    L007BettingLedgerStore.ensureSchemaInTx(conn);
    L007BettingOddsAndOptionGuard.requireAllowedOption(conn, roundId, winningOption);
    RoundSettleRow round = L007BettingLedgerStore.loadRoundForSettle(conn, roundId);
    if (round.closeAt() <= 0L || now < round.closeAt()) {
      throw new BusinessRejectionException("Cannot settle betting round before close_at: " + roundId);
    }
    if ("OPEN".equals(round.state())) {
      L007BettingLedgerStore.closeOpenRoundIfDue(conn, roundId, now);
    } else if (!"CLOSED".equals(round.state())) {
      throw new BusinessRejectionException("Round already finalized: " + roundId);
    }
    return settleClosedRoundInTx(
        conn, roundId, winningOption, winPlayer, round.feeBps(), maxOddsBps, now);
  }

  static SettlementSnapshot settleClosedRoundInTx(
      Connection conn,
      int roundId,
      int winningOption,
      String winPlayer,
      int feeBps,
      long maxOddsBps,
      long now)
      throws SQLException {
    L007BettingLedgerStore.ensureSchemaInTx(conn);
    long safeMaxOdds = L007BettingOddsAndOptionGuard.normalizeMaxOddsBps(maxOddsBps);
    List<TicketRow> tickets = L007BettingLedgerStore.loadPlacedTickets(conn, roundId);
    long totalPool = 0L;
    long winningPool = 0L;
    for (TicketRow t : tickets) {
      totalPool = Math.addExact(totalPool, t.stake());
      if (t.optionId() == winningOption) {
        winningPool = Math.addExact(winningPool, t.stake());
      }
    }
    if (winningPool == 0L) {
      return persistRefundSettlement(
          conn, roundId, "SETTLED", winningOption, winPlayer, feeBps, safeMaxOdds, tickets, totalPool, now);
    }
    return persistWinningSettlement(
        conn, roundId, winningOption, winPlayer, feeBps, safeMaxOdds, tickets, totalPool, winningPool, now);
  }

  private static SettlementSnapshot voidRoundInTx(Connection conn, int roundId, long now)
      throws SQLException {
    L007BettingLedgerStore.ensureSchemaInTx(conn);
    int feeBps = L007BettingLedgerStore.loadOpenOrClosedFeeBps(conn, roundId);
    List<TicketRow> tickets = L007BettingLedgerStore.loadPlacedTickets(conn, roundId);
    long totalPool = 0L;
    for (TicketRow t : tickets) {
      totalPool = Math.addExact(totalPool, t.stake());
    }
    return persistRefundSettlement(
        conn,
        roundId,
        "VOID",
        -1,
        "",
        feeBps,
        L007BettingOddsAndOptionGuard.DEFAULT_MAX_ODDS_BPS,
        tickets,
        totalPool,
        now);
  }

  private static SettlementSnapshot persistWinningSettlement(
      Connection conn,
      int roundId,
      int winningOption,
      String winPlayer,
      int feeBps,
      long maxOddsBps,
      List<TicketRow> tickets,
      long totalPool,
      long winningPool,
      long now)
      throws SQLException {
    long distributable = L007BettingOddsAndOptionGuard.computeDistributablePool(totalPool, feeBps);
    long feeCollected = Math.subtractExact(totalPool, distributable);
    long uncappedTotal = 0L;
    long plannedTotalPayout = 0L;
    List<PlannedTicket> plan = new ArrayList<>(tickets.size());
    for (TicketRow t : tickets) {
      if (t.optionId() == winningOption) {
        CappedPayoutQuote q =
            L007BettingOddsAndOptionGuard.computeCappedTicketPayout(
                t.stake(), distributable, winningPool, maxOddsBps);
        uncappedTotal = Math.addExact(uncappedTotal, q.uncappedPayout());
        plannedTotalPayout = Math.addExact(plannedTotalPayout, q.cappedPayout());
        plan.add(new PlannedTicket(t.ticketId(), t.characterId(), q.cappedPayout(), 0L));
      } else {
        plan.add(new PlannedTicket(t.ticketId(), t.characterId(), 0L, 0L));
      }
    }
    long roundingDust = Math.subtractExact(distributable, uncappedTotal);
    long oddsCapReserve = Math.subtractExact(uncappedTotal, plannedTotalPayout);
    verifyExactEquation(totalPool, feeCollected, plannedTotalPayout, 0L, roundingDust, oddsCapReserve);
    SettlementSnapshot snapshot =
        new SettlementSnapshot(
            roundId, "SETTLED", winningOption, feeBps, maxOddsBps, totalPool, winningPool,
            distributable, feeCollected, plannedTotalPayout, 0L, roundingDust, oddsCapReserve);
    L007BettingLedgerStore.writeSettlementRecords(conn, snapshot, winPlayer, plan, now);
    postSettlementSystemTransfers(conn, snapshot);
    return snapshot;
  }

  private static SettlementSnapshot persistRefundSettlement(
      Connection conn,
      int roundId,
      String state,
      int winningOption,
      String winPlayer,
      int feeBps,
      long maxOddsBps,
      List<TicketRow> tickets,
      long totalPool,
      long now)
      throws SQLException {
    List<PlannedTicket> plan = new ArrayList<>(tickets.size());
    for (TicketRow t : tickets) {
      plan.add(new PlannedTicket(t.ticketId(), t.characterId(), 0L, t.stake()));
    }
    verifyExactEquation(totalPool, 0L, 0L, totalPool, 0L, 0L);
    SettlementSnapshot snapshot =
        new SettlementSnapshot(
            roundId, state, winningOption, feeBps, maxOddsBps, totalPool, 0L, totalPool,
            0L, 0L, totalPool, 0L, 0L);
    L007BettingLedgerStore.writeSettlementRecords(conn, snapshot, winPlayer, plan, now);
    return snapshot;
  }

  private static void postSettlementSystemTransfers(Connection conn, SettlementSnapshot snapshot)
      throws SQLException {
    if (snapshot.feeCollected() == 0L
        && snapshot.roundingDust() == 0L
        && snapshot.oddsCapReserve() == 0L) {
      return;
    }
    String poolAccount = bettingPoolAccount(snapshot.roundId());
    var ledger =
        new UnifiedGameLedgerRepository(
            conn, P12EconomyService.OP_BETTING_REWARD, "l007:bet:settle:" + snapshot.roundId());
    long poolBalance = L007BettingLedgerStore.queryAccountBalance(conn, poolAccount);
    poolBalance =
        L007BettingLedgerSupport.transferPoolToSystem(
            conn, ledger, poolAccount, SYSTEM_BETTING_FEE_ACCOUNT, snapshot.feeCollected(), poolBalance);
    poolBalance =
        L007BettingLedgerSupport.transferPoolToSystem(
            conn, ledger, poolAccount, SYSTEM_BETTING_DUST_ACCOUNT, snapshot.roundingDust(), poolBalance);
    L007BettingLedgerSupport.transferPoolToSystem(
        conn, ledger, poolAccount, SYSTEM_BETTING_RESERVE_ACCOUNT, snapshot.oddsCapReserve(), poolBalance);
  }

  private static ClaimOutcome claimRoundOutcomeInTx(
      Connection conn, int roundId, int characterId, long now) throws SQLException {
    String state = L007BettingLedgerStore.loadRoundState(conn, roundId);
    boolean isVoid = "VOID".equals(state) || "VOID_REFUNDING".equals(state);
    if (!"SETTLED".equals(state) && !isVoid) {
      throw new BusinessRejectionException(
          "Round is not claimable: roundId=" + roundId + ", state=" + state);
    }
    List<PlannedTicket> pending =
        L007BettingLedgerStore.loadPendingCharacterPlans(conn, roundId, characterId, isVoid);
    if (pending.isEmpty()) {
      return new ClaimOutcome(roundId, characterId, 0, 0L, false);
    }
    long totalDisburse = 0L;
    for (PlannedTicket item : pending) {
      String nextStatus = resolveClaimedTicketStatus(state, item);
      L007BettingLedgerStore.markTicketStatus(conn, item.ticketId(), nextStatus, now);
      totalDisburse = Math.addExact(totalDisburse, Math.addExact(item.payout(), item.refund()));
    }
    boolean usedMail = false;
    if (totalDisburse > 0L) {
      usedMail = disburseToCharacterOrMail(conn, roundId, characterId, totalDisburse);
    }
    if ("VOID_REFUNDING".equals(state)) {
      L007BettingLedgerStore.finalizeVoidRefundingIfEmpty(conn, roundId, now);
    }
    return new ClaimOutcome(roundId, characterId, pending.size(), totalDisburse, usedMail);
  }

  private static boolean disburseToCharacterOrMail(
      Connection conn, int roundId, int characterId, long amount) throws SQLException {
    String poolAccount = bettingPoolAccount(roundId);
    long poolBalance = L007BettingLedgerStore.queryAccountBalance(conn, poolAccount);
    if (poolBalance < amount) {
      throw new BusinessRejectionException(
          "Betting pool balance insufficient on claim: " + poolBalance + " < " + amount);
    }
    var ledger =
        new UnifiedGameLedgerRepository(
            conn, P12EconomyService.OP_BETTING_REWARD, "l007:bet:payout:" + roundId + ":" + characterId);
    long currentGold = L007BettingLedgerStore.readCharacterGold(conn, characterId);
    if (amount <= (long) Integer.MAX_VALUE - currentGold) {
      long nextGold = L007BettingLedgerStore.adjustCharacterGold(conn, characterId, amount);
      long poolAfter = Math.subtractExact(poolBalance, amount);
      ledger.transfer(
          poolAccount,
          UnifiedGameLedgerRepository.player(characterId),
          "GOLD",
          0L,
          amount,
          poolAfter,
          nextGold);
      return false;
    }
    return L007BettingLedgerSupport.disbursePayoutViaMailFallback(
        conn, ledger, poolAccount, roundId, characterId, amount, poolBalance);
  }

  private static void verifyExactEquation(
      long totalPool,
      long feeCollected,
      long plannedPayout,
      long plannedRefund,
      long roundingDust,
      long oddsCapReserve) {
    if (totalPool < 0L
        || feeCollected < 0L
        || plannedPayout < 0L
        || plannedRefund < 0L
        || roundingDust < 0L
        || oddsCapReserve < 0L) {
      throw new BusinessRejectionException("Negative conservation component detected");
    }
    long lhs =
        Math.addExact(
            Math.addExact(feeCollected, plannedPayout),
            Math.addExact(plannedRefund, Math.addExact(roundingDust, oddsCapReserve)));
    if (lhs != totalPool) {
      throw new BusinessRejectionException(
          "Zero-error conservation violated: totalPool=" + totalPool + ", accounted=" + lhs);
    }
  }

  private static String resolveClaimedTicketStatus(String roundState, PlannedTicket item) {
    if ("VOID".equals(roundState) || "VOID_REFUNDING".equals(roundState) || item.refund() > 0L) {
      return "REFUNDED";
    }
    return item.payout() > 0L ? "CLAIMED" : "LOST";
  }
}
