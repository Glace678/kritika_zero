/* 【模块职责】提供观战竞猜押注选项校验、取消场次退款分流、普通邮件托管操作码对齐与单场资金池守恒断言。
 * 【上游入口与下游输出】供 P12EconomyService/活动入口与 L073 红队回归单测调用，输出确定性校验结果或对齐后的 0xA89C 操作码。
 * 【线程模型与不变量】无状态纯函数工具类，线程安全；严禁 optionId <= 0 哨兵进入奖池，严禁 0xAB57 错配写入普通邮件托管账本。
 * 【安全修改指南】修改后运行 python3 server-source/build.py 与 L073_BettingEscrowGuardTest、PvpArenaBettingFuzzTest。
 */

package org.jfzr.redteam.guards;

import java.util.Locale;
import java.util.Set;

/** Fail-closed guard capsule for betting option validation, void refunds, mail escrow opcodes, and pool conservation. */
public final class L073_BettingEscrowGuard {
  public static final int ORDINARY_MAIL_BETTING_SETTLEMENT_OPCODE = 0xA89C;
  public static final int LEGACY_BETTING_REWARD_WIRE_OPCODE = 0xAB57;
  public static final int VOID_SENTINEL_OPTION_ID = -1;
  public static final long MAX_BET_STAKE = 10_000_000L;

  private static final String STATUS_OPEN = "OPEN";
  private static final String STATUS_CLOSED = "CLOSED";
  private static final String STATUS_SETTLED = "SETTLED";
  private static final String STATUS_VOIDED = "VOIDED";
  private static final String STATUS_CANCELLED = "CANCELLED";

  private L073_BettingEscrowGuard() {}

  /** Rejects non-positive option IDs including -1 sentinel, 0, and Integer.MIN_VALUE. */
  public static void validateBetOption(int optionId) {
    if (optionId <= 0) {
      throw new IllegalArgumentException(
          "Betting optionId must be strictly positive (rejected sentinel/non-positive optionId=" + optionId + ")");
    }
  }

  /** Rejects non-positive option IDs and any option outside the round's registered option set. */
  public static void validateBetOption(int optionId, Set<Integer> validOptions) {
    validateBetOption(optionId);
    if (validOptions == null || validOptions.isEmpty() || !validOptions.contains(optionId)) {
      throw new IllegalArgumentException(
          "Betting optionId is not registered in validOptions: optionId=" + optionId);
    }
  }

  /** Enforces OPEN round status, pre-close window, strictly positive registered optionId, and bounded positive stake. */
  public static void validateBetRequest(
      String roundStatus,
      long nowMs,
      long closeAtMs,
      int optionId,
      long stake,
      Set<Integer> validOptions) {
    if (!STATUS_OPEN.equals(normalizeStatus(roundStatus))) {
      throw new IllegalArgumentException("Betting round is not OPEN: status=" + roundStatus);
    }
    if (nowMs < 0L || closeAtMs <= 0L || nowMs >= closeAtMs) {
      throw new IllegalArgumentException(
          "Betting window closed or invalid: nowMs=" + nowMs + ", closeAtMs=" + closeAtMs);
    }
    validateBetOption(optionId, validOptions);
    if (stake <= 0L || stake > MAX_BET_STAKE) {
      throw new IllegalArgumentException(
          "Betting stake must be within [1, " + MAX_BET_STAKE + "]: stake=" + stake);
    }
  }

  /** Non-throwing predicate wrapper around validateBetRequest for call sites that prefer boolean branching. */
  public static boolean isValidBetRequest(
      String roundStatus,
      long nowMs,
      long closeAtMs,
      int optionId,
      long stake,
      Set<Integer> validOptions) {
    try {
      validateBetRequest(roundStatus, nowMs, closeAtMs, optionId, stake, validOptions);
      return true;
    } catch (IllegalArgumentException rejected) {
      return false;
    }
  }

  /** Returns true when a round must execute full-refund-only settlement instead of winner payout matching. */
  public static boolean isVoidRefundOnly(String roundStatus, int winnerOptionId) {
    String normalized = normalizeStatus(roundStatus);
    if (STATUS_VOIDED.equals(normalized) || STATUS_CANCELLED.equals(normalized)) {
      return true;
    }
    return winnerOptionId <= 0;
  }

  /** Returns true only if the requested ledger opcode already matches OrdinaryMailJournal's 0xA89C constant. */
  public static boolean isOrdinaryMailOpcodeAligned(int requestedOpcode) {
    return requestedOpcode == ORDINARY_MAIL_BETTING_SETTLEMENT_OPCODE;
  }

  /** Aligns betting overflow mail escrow booking opcode with OrdinaryMailJournal (0xA89C), rejecting unknown opcodes. */
  public static int resolveOrdinaryMailSettlementOpcode(int requestedOpcode) {
    if (requestedOpcode == ORDINARY_MAIL_BETTING_SETTLEMENT_OPCODE) {
      return ORDINARY_MAIL_BETTING_SETTLEMENT_OPCODE;
    }
    if (requestedOpcode == LEGACY_BETTING_REWARD_WIRE_OPCODE) {
      return ORDINARY_MAIL_BETTING_SETTLEMENT_OPCODE;
    }
    throw new IllegalArgumentException(
        "Unsupported ordinary mail betting settlement opcode: 0x"
            + Integer.toHexString(requestedOpcode).toUpperCase(Locale.ROOT));
  }

  /** Asserts exact zero-error pool conservation: totalPayouts + totalRefunds == totalStaked. */
  public static void verifyPoolConservation(long totalStaked, long totalPayouts, long totalRefunds) {
    verifyPoolConservation(totalStaked, totalPayouts, totalRefunds, 0L);
  }

  /** Asserts exact zero-error pool conservation including collected fee: totalPayouts + totalRefunds + feeCollected == totalStaked. */
  public static void verifyPoolConservation(
      long totalStaked, long totalPayouts, long totalRefunds, long feeCollected) {
    if (totalStaked < 0L || totalPayouts < 0L || totalRefunds < 0L || feeCollected < 0L) {
      throw new IllegalStateException(
          "Negative pool conservation input: staked=" + totalStaked
              + ", payouts=" + totalPayouts + ", refunds=" + totalRefunds + ", fee=" + feeCollected);
    }
    long accounted;
    try {
      accounted = Math.addExact(Math.addExact(totalPayouts, totalRefunds), feeCollected);
    } catch (ArithmeticException overflow) {
      throw new IllegalStateException("Betting pool conservation sum overflowed 64-bit range", overflow);
    }
    if (accounted != totalStaked) {
      long delta = accounted - totalStaked;
      throw new IllegalStateException(
          "Betting pool conservation violated: staked=" + totalStaked
              + ", accounted=" + accounted + ", delta=" + delta);
    }
  }

  /** Enforces single-terminal-state lifecycle transitions (OPEN -> CLOSED -> SETTLED/VOIDED, no terminal re-entry). */
  public static void validateRoundTransition(String currentStatus, String targetStatus) {
    String current = normalizeStatus(currentStatus);
    String target = normalizeStatus(targetStatus);
    if (STATUS_OPEN.equals(current)) {
      if (STATUS_CLOSED.equals(target) || STATUS_SETTLED.equals(target) || STATUS_VOIDED.equals(target)) {
        return;
      }
    }
    if (STATUS_CLOSED.equals(current)) {
      if (STATUS_SETTLED.equals(target) || STATUS_VOIDED.equals(target)) {
        return;
      }
    }
    throw new IllegalStateException(
        "Illegal betting round state transition: " + currentStatus + " -> " + targetStatus);
  }

  private static String normalizeStatus(String status) {
    if (status == null) {
      return "";
    }
    return status.trim().toUpperCase(Locale.ROOT);
  }
}
