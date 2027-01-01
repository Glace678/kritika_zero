/* 【模块职责】管理竞猜轮次自动开盘、毫秒级封盘、权威开奖与显式 VOID 流局全额原路退款闭环。
 * 【上游入口与下游输出】定时调度或业务事件驱动，经 P12WaveStateDao 与 L007BettingLedgerSupport 原子入账并推送 0x00A7。
 * 【线程模型与不变量】所有状态迁移与资金划转在单写事务内幂等执行；强制 closeAt > openAt，流局退款幂等键为 l007:bet:void:<roundId>:<charId>。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更状态机或退款账本逻辑后运行 L007BettingLifecycleTest 与 LoopG11BettingClosureRegression。
 */

package org.jfzr.expansion.l007;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.protocol.Packet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Idempotent betting round lifecycle scheduler supporting {@code OPEN -> CLOSED -> SETTLED} and
 * explicit {@code OPEN/CLOSED -> VOID_REFUNDING -> VOID} original-route full refunds.
 */
public final class L007BettingLifecycleEngine implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(L007BettingLifecycleEngine.class);
  public static final String STATE_OPEN = "OPEN";
  public static final String STATE_CLOSED = "CLOSED";
  public static final String STATE_SETTLED = "SETTLED";
  public static final String STATE_VOID_REFUNDING = "VOID_REFUNDING";
  public static final String STATE_VOID = "VOID";

  private final P12WaveStateDao stateDao;
  private final LongSupplier clock;
  private final BiConsumer<Integer, Packet> pushSink;
  private final AtomicBoolean running = new AtomicBoolean(false);
  private ScheduledExecutorService scheduler;

  public record RoundStateSnapshot(
      int roundId,
      String state,
      int winningOption,
      String winPlayer,
      int feeBps,
      long closeAtMillis,
      long settledTotalPool,
      long settledWinPool) {}

  public record SettlementOutcome(
      int roundId,
      boolean transitioned,
      long totalPool,
      long winPool,
      List<Integer> notifiedCharacters) {}

  public record VoidOutcome(
      int roundId,
      boolean transitioned,
      String finalState,
      long totalRefundPool,
      List<Integer> notifiedCharacters) {}

  public L007BettingLifecycleEngine(
      P12WaveStateDao stateDao, BiConsumer<Integer, Packet> pushSink) {
    this(stateDao, System::currentTimeMillis, pushSink);
  }

  public L007BettingLifecycleEngine(
      P12WaveStateDao stateDao, LongSupplier clock, BiConsumer<Integer, Packet> pushSink) {
    this.stateDao = Objects.requireNonNull(stateDao, "stateDao");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.pushSink = pushSink;
  }

  /** Builds the independent idempotency key for explicit void refunds. */
  public static String voidRefundIdemKey(int roundId, int characterId) {
    return "l007:bet:void:" + roundId + ":" + characterId;
  }

  /** Starts periodic millisecond-precision close sweeps on a daemon scheduler thread. */
  public synchronized void start(long tickIntervalMs) {
    if (tickIntervalMs <= 0L) {
      throw new IllegalArgumentException("tickIntervalMs must be positive: " + tickIntervalMs);
    }
    if (!running.compareAndSet(false, true)) {
      return;
    }
    scheduler =
        Executors.newSingleThreadScheduledExecutor(
            runnable -> {
              Thread thread = new Thread(runnable, "l007-betting-lifecycle");
              thread.setDaemon(true);
              return thread;
            });
    scheduler.scheduleAtFixedRate(
        this::safeTick, tickIntervalMs, tickIntervalMs, TimeUnit.MILLISECONDS);
  }

  @Override
  public synchronized void close() {
    running.set(false);
    if (scheduler != null) {
      scheduler.shutdownNow();
      scheduler = null;
    }
  }

  /** Runs a single deterministic lifecycle tick using {@code nowMillis}. */
  public List<Integer> tick(long nowMillis) {
    return closeDueRounds(nowMillis);
  }

  /** Idempotently opens a betting round; enforces {@code closeAtMillis > openAtMillis}. */
  public boolean openRound(int roundId, long openAtMillis, long closeAtMillis, int feeBps) {
    if (roundId <= 0) {
      throw new BusinessRejectionException("Invalid betting roundId: " + roundId);
    }
    if (openAtMillis < 0L || closeAtMillis <= openAtMillis) {
      throw new BusinessRejectionException(
          "Invalid betting window: closeAt (" + closeAtMillis + ") must exceed openAt ("
              + openAtMillis + ")");
    }
    int safeFee = Math.max(0, Math.min(10000, feeBps));
    L007BettingLedgerSupport.ensureRoundTable(stateDao);
    return stateDao.runAtomic(
        true, conn -> openRoundInTx(conn, roundId, openAtMillis, closeAtMillis, safeFee));
  }

  /** Idempotently closes a single {@code OPEN} round at {@code nowMillis}. */
  public boolean closeRound(int roundId, long nowMillis) {
    if (roundId <= 0) {
      return false;
    }
    L007BettingLedgerSupport.ensureRoundTable(stateDao);
    return stateDao.runAtomic(
        true,
        conn -> {
          try (PreparedStatement ps =
              conn.prepareStatement(
                  "UPDATE p12_betting_round SET state = 'CLOSED', updated_at = ?"
                      + " WHERE round_id = ? AND state = 'OPEN'")) {
            ps.setLong(1, nowMillis);
            ps.setInt(2, roundId);
            return ps.executeUpdate() == 1;
          }
        });
  }

  /** Transitions all {@code OPEN} rounds with {@code close_at <= nowMillis} to {@code CLOSED}. */
  public List<Integer> closeDueRounds(long nowMillis) {
    L007BettingLedgerSupport.ensureRoundTable(stateDao);
    boolean hasDue =
        stateDao.runRead(conn -> L007BettingLedgerSupport.hasDueOpenRoundsInTx(conn, nowMillis));
    if (!hasDue) {
      return List.of();
    }
    return stateDao.runAtomic(true, conn -> closeDueRoundsInTx(conn, nowMillis));
  }

  /** Authoritatively settles a round and pushes {@code 0x00A7(IsAcquireable=true)} to winners. */
  public SettlementOutcome settleRound(
      int roundId, int winningOption, String winPlayer, long nowMillis) {
    if (winningOption < 0) {
      throw new BusinessRejectionException("Invalid winningOption: " + winningOption);
    }
    L007BettingLedgerSupport.ensureRoundTable(stateDao);
    SettlementOutcome outcome =
        stateDao.runAtomic(
            true, conn -> settleRoundInTx(conn, roundId, winningOption, winPlayer, nowMillis));
    if (outcome.transitioned() && !outcome.notifiedCharacters().isEmpty()) {
      L007BettingProtocolHandler.pushRewardStatusToCharacters(
          outcome.notifiedCharacters(), true, pushSink);
    }
    return outcome;
  }

  /** Explicitly voids an {@code OPEN}/{@code CLOSED} round and notifies affected bettors. */
  public VoidOutcome voidRound(int roundId, String reason, long nowMillis) {
    L007BettingLedgerSupport.ensureRoundTable(stateDao);
    VoidOutcome outcome =
        stateDao.runAtomic(true, conn -> voidRoundInTx(conn, roundId, reason, nowMillis));
    if (outcome.transitioned() && !outcome.notifiedCharacters().isEmpty()) {
      L007BettingProtocolHandler.pushRewardStatusToCharacters(
          outcome.notifiedCharacters(), true, pushSink);
    }
    return outcome;
  }

  /** Claims a character's full original-route void refund and pushes updated {@code 0x00A7}. */
  public long claimVoidRefund(int roundId, int characterId, long nowMillis) {
    if (roundId <= 0 || characterId <= 0) {
      return 0L;
    }
    L007BettingLedgerSupport.ensureRoundTable(stateDao);
    long refunded =
        stateDao.runAtomic(
            true, conn -> claimVoidRefundInTx(conn, roundId, characterId, nowMillis));
    if (refunded > 0L && pushSink != null) {
      try {
        L007BettingProtocolHandler.pushRewardStatusAfterClaim(
            stateDao, characterId, packet -> pushSink.accept(characterId, packet));
      } catch (RuntimeException failure) {
        log.warn(
            "L007 void refund post-commit push failed: roundId={}, charId={}, err={}",
            roundId,
            characterId,
            failure.getMessage(),
            failure);
      }
    }
    return refunded;
  }

  /** Sweeps and refunds every pending character in a {@code VOID_REFUNDING} round. */
  public Map<Integer, Long> refundAllVoidTickets(int roundId, long nowMillis) {
    L007BettingLedgerSupport.ensureRoundTable(stateDao);
    List<Integer> characters =
        stateDao.runRead(conn -> L007BettingLedgerSupport.listPendingBettorsInTx(conn, roundId, -1));
    if (characters.isEmpty()) {
      return Map.of();
    }
    LinkedHashMap<Integer, Long> refundedByChar = new LinkedHashMap<>(characters.size());
    for (int charId : characters) {
      try {
        long amount = claimVoidRefund(roundId, charId, nowMillis);
        if (amount > 0L) {
          refundedByChar.put(charId, amount);
        }
      } catch (RuntimeException failure) {
        log.warn(
            "L007 void refund skipped character: roundId={}, charId={}, err={}",
            roundId,
            charId,
            failure.getMessage(),
            failure);
      }
    }
    return Collections.unmodifiableMap(refundedByChar);
  }

  /** Loads the current state snapshot of a betting round, or {@code null} if absent. */
  public RoundStateSnapshot loadRound(int roundId) {
    L007BettingLedgerSupport.ensureRoundTable(stateDao);
    return stateDao.runRead(conn -> L007BettingLedgerSupport.loadRoundInTx(conn, roundId));
  }

  private void safeTick() {
    try {
      tick(clock.getAsLong());
    } catch (RuntimeException failure) {
      log.warn("L007 betting lifecycle tick failed: {}", failure.getMessage(), failure);
    }
  }

  private static boolean openRoundInTx(
      Connection conn, int roundId, long openAtMillis, long closeAtMillis, int safeFee)
      throws SQLException {
    RoundStateSnapshot existing = L007BettingLedgerSupport.loadRoundInTx(conn, roundId);
    if (existing != null) {
      if (STATE_OPEN.equals(existing.state())
          && existing.closeAtMillis() == closeAtMillis
          && existing.feeBps() == safeFee) {
        return false;
      }
      throw new BusinessRejectionException(
          "Betting round already exists in state " + existing.state() + ": " + roundId);
    }
    if (L007BettingLedgerSupport.countRoundTicketsInTx(conn, roundId) > 0) {
      throw new BusinessRejectionException("Betting round already has historical tickets: " + roundId);
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO p12_betting_round"
                + "(round_id,state,winning_option,win_player_name,fee_bps,close_at,updated_at)"
                + " VALUES(?, 'OPEN', -1, '', ?, ?, ?)")) {
      ps.setInt(1, roundId);
      ps.setInt(2, safeFee);
      ps.setLong(3, closeAtMillis);
      ps.setLong(4, openAtMillis);
      return ps.executeUpdate() == 1;
    }
  }

  private static List<Integer> closeDueRoundsInTx(Connection conn, long nowMillis)
      throws SQLException {
    List<Integer> due = new ArrayList<>();
    String selectSql =
        "SELECT round_id FROM p12_betting_round"
            + " WHERE state = 'OPEN' AND close_at > 0 AND close_at <= ?"
            + " ORDER BY round_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
      ps.setLong(1, nowMillis);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          due.add(rs.getInt(1));
        }
      }
    }
    if (due.isEmpty()) {
      return List.of();
    }
    try (PreparedStatement up =
        conn.prepareStatement(
            "UPDATE p12_betting_round SET state = 'CLOSED', updated_at = ?"
                + " WHERE round_id = ? AND state = 'OPEN'")) {
      for (int roundId : due) {
        up.setLong(1, nowMillis);
        up.setInt(2, roundId);
        up.executeUpdate();
      }
    }
    return Collections.unmodifiableList(due);
  }

  private static SettlementOutcome settleRoundInTx(
      Connection conn, int roundId, int winningOption, String winPlayer, long nowMillis)
      throws SQLException {
    if (winningOption < 0) {
      throw new BusinessRejectionException("Invalid winningOption: " + winningOption);
    }
    RoundStateSnapshot round = L007BettingLedgerSupport.loadRoundInTx(conn, roundId);
    if (round == null) {
      throw new BusinessRejectionException("Betting round not found: " + roundId);
    }
    if (STATE_SETTLED.equals(round.state()) && round.winningOption() == winningOption) {
      return new SettlementOutcome(
          roundId, false, round.settledTotalPool(), round.settledWinPool(), List.of());
    }
    if (!STATE_OPEN.equals(round.state()) && !STATE_CLOSED.equals(round.state())) {
      throw new BusinessRejectionException(
          "Cannot settle betting round in state " + round.state() + ": " + roundId);
    }
    long[] pools = L007BettingLedgerSupport.readPendingPoolsInTx(conn, roundId, winningOption);
    verifySettlementConservation(pools[0], pools[1], round.feeBps());
    try (PreparedStatement ps =
        conn.prepareStatement(
            "UPDATE p12_betting_round SET state = 'SETTLED', winning_option = ?,"
                + " win_player_name = ?, settled_total_pool = ?, settled_win_pool = ?,"
                + " updated_at = ? WHERE round_id = ? AND state IN ('OPEN','CLOSED')")) {
      ps.setInt(1, winningOption);
      ps.setString(2, winPlayer == null ? "" : winPlayer);
      ps.setLong(3, pools[0]);
      ps.setLong(4, pools[1]);
      ps.setLong(5, nowMillis);
      ps.setInt(6, roundId);
      if (ps.executeUpdate() != 1) {
        return new SettlementOutcome(roundId, false, pools[0], pools[1], List.of());
      }
    }
    int optionFilter = pools[1] > 0L ? winningOption : -1;
    List<Integer> affected =
        pools[0] > 0L
            ? L007BettingLedgerSupport.listPendingBettorsInTx(conn, roundId, optionFilter)
            : List.of();
    return new SettlementOutcome(roundId, true, pools[0], pools[1], affected);
  }

  private static void verifySettlementConservation(long totalPool, long winPool, int feeBps) {
    long distributable = P12EconomyService.computeDistributablePool(totalPool, feeBps);
    long plannedPayout = winPool == 0L ? totalPool : distributable;
    long feeCollected = winPool == 0L ? 0L : Math.subtractExact(totalPool, distributable);
    if (!P12EconomyService.verifyBettingPoolConservation(totalPool, plannedPayout, feeCollected)) {
      throw new BusinessRejectionException("Betting pool conservation check failed on settlement");
    }
  }

  private static VoidOutcome voidRoundInTx(
      Connection conn, int roundId, String reason, long nowMillis) throws SQLException {
    RoundStateSnapshot round = L007BettingLedgerSupport.loadRoundInTx(conn, roundId);
    if (round == null) {
      throw new BusinessRejectionException("Betting round not found: " + roundId);
    }
    if (STATE_VOID_REFUNDING.equals(round.state()) || STATE_VOID.equals(round.state())) {
      return new VoidOutcome(roundId, false, round.state(), round.settledTotalPool(), List.of());
    }
    if (!STATE_OPEN.equals(round.state()) && !STATE_CLOSED.equals(round.state())) {
      throw new BusinessRejectionException(
          "Cannot void betting round in state " + round.state() + ": " + roundId);
    }
    long totalPool = L007BettingLedgerSupport.readPendingPoolsInTx(conn, roundId, -1)[0];
    List<Integer> affected = L007BettingLedgerSupport.listPendingBettorsInTx(conn, roundId, -1);
    String targetState = affected.isEmpty() ? STATE_VOID : STATE_VOID_REFUNDING;
    try (PreparedStatement ps =
        conn.prepareStatement(
            "UPDATE p12_betting_round SET state = ?, winning_option = -1,"
                + " win_player_name = ?, settled_total_pool = ?, settled_win_pool = 0,"
                + " updated_at = ? WHERE round_id = ? AND state IN ('OPEN','CLOSED')")) {
      ps.setString(1, targetState);
      ps.setString(2, reason == null ? "VOID" : reason);
      ps.setLong(3, totalPool);
      ps.setLong(4, nowMillis);
      ps.setInt(5, roundId);
      if (ps.executeUpdate() != 1) {
        return new VoidOutcome(roundId, false, round.state(), totalPool, List.of());
      }
    }
    return new VoidOutcome(roundId, true, targetState, totalPool, affected);
  }

  private static long claimVoidRefundInTx(
      Connection conn, int roundId, int characterId, long nowMillis) throws SQLException {
    RoundStateSnapshot round = L007BettingLedgerSupport.loadRoundInTx(conn, roundId);
    if (round == null || !STATE_VOID_REFUNDING.equals(round.state())) {
      return 0L;
    }
    long totalRefund =
        L007BettingLedgerSupport.markCharacterTicketsRefundedInTx(
            conn, roundId, characterId, nowMillis);
    if (totalRefund <= 0L) {
      return 0L;
    }
    L007BettingLedgerSupport.disburseVoidRefundInTx(conn, roundId, characterId, totalRefund);
    if (L007BettingLedgerSupport.countPendingTicketsInTx(conn, roundId) == 0) {
      try (PreparedStatement ps =
          conn.prepareStatement(
              "UPDATE p12_betting_round SET state = 'VOID', updated_at = ?"
                  + " WHERE round_id = ? AND state = 'VOID_REFUNDING'")) {
        ps.setLong(1, nowMillis);
        ps.setInt(2, roundId);
        ps.executeUpdate();
      }
    }
    return totalRefund;
  }
}
