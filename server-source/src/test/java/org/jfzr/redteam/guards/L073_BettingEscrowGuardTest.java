/* 【模块职责】验证 L073_BettingEscrowGuard 对非法押注选项、封盘窗口、邮件操作码错配、终态转换与资金池守恒的拦截能力。
 * 【上游入口与下游输出】独立 JDK 21 入口直接调用 L073_BettingEscrowGuard 静态守卫方法并输出断言计数。
 * 【线程模型与不变量】无外部数据库或网络依赖，纯内存确定性单测，断言 100% 拦截负值哨兵与 0xAB57 错配。
 * 【安全修改指南】以 java -ea org.jfzr.redteam.guards.L073_BettingEscrowGuardTest 运行验证。
 */

package org.jfzr.redteam.guards;

import java.util.Set;

public final class L073_BettingEscrowGuardTest {
  private static int assertions;

  private L073_BettingEscrowGuardTest() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L073_BettingEscrowGuardTest failed: " + label);
    }
  }

  private static void expectThrows(Class<? extends Throwable> expectedType, Runnable action, String label) {
    assertions++;
    try {
      action.run();
    } catch (Throwable thrown) {
      if (expectedType.isInstance(thrown)) {
        return;
      }
      throw new AssertionError(label + " threw unexpected " + thrown.getClass().getName(), thrown);
    }
    throw new AssertionError(label + " did not throw " + expectedType.getSimpleName());
  }

  private static void verifyBetOptionAndRequestGuard() {
    Set<Integer> validOptions = Set.of(1, 2, 3);
    long now = 1_700_000_000_000L;
    long closeAt = now + 60_000L;

    L073_BettingEscrowGuard.validateBetOption(1);
    L073_BettingEscrowGuard.validateBetOption(2, validOptions);
    L073_BettingEscrowGuard.validateBetRequest("OPEN", now, closeAt, 1, 5000L, validOptions);
    check(L073_BettingEscrowGuard.isValidBetRequest("OPEN", now, closeAt, 3, 1L, validOptions),
        "valid OPEN request accepted");

    int[] badOptions = {-1, 0, Integer.MIN_VALUE, -999, 4, 99};
    for (int optionId : badOptions) {
      expectThrows(IllegalArgumentException.class,
          () -> L073_BettingEscrowGuard.validateBetRequest("OPEN", now, closeAt, optionId, 5L, validOptions),
          "reject invalid optionId=" + optionId);
      check(!L073_BettingEscrowGuard.isValidBetRequest("OPEN", now, closeAt, optionId, 5L, validOptions),
          "isValidBetRequest false for optionId=" + optionId);
    }

    expectThrows(IllegalArgumentException.class,
        () -> L073_BettingEscrowGuard.validateBetRequest("CLOSED", now, closeAt, 1, 100L, validOptions),
        "reject CLOSED round");
    expectThrows(IllegalArgumentException.class,
        () -> L073_BettingEscrowGuard.validateBetRequest("SETTLED", now, closeAt, 1, 100L, validOptions),
        "reject SETTLED round");
    expectThrows(IllegalArgumentException.class,
        () -> L073_BettingEscrowGuard.validateBetRequest("VOIDED", now, closeAt, 1, 100L, validOptions),
        "reject VOIDED round");
    expectThrows(IllegalArgumentException.class,
        () -> L073_BettingEscrowGuard.validateBetRequest("OPEN", closeAt, closeAt, 1, 100L, validOptions),
        "reject bet at exact closeAt boundary");
    expectThrows(IllegalArgumentException.class,
        () -> L073_BettingEscrowGuard.validateBetRequest("OPEN", closeAt + 1L, closeAt, 1, 100L, validOptions),
        "reject bet after closeAt");
    expectThrows(IllegalArgumentException.class,
        () -> L073_BettingEscrowGuard.validateBetRequest("OPEN", now, closeAt, 1, 0L, validOptions),
        "reject zero stake");
    expectThrows(IllegalArgumentException.class,
        () -> L073_BettingEscrowGuard.validateBetRequest("OPEN", now, closeAt, 1, -50L, validOptions),
        "reject negative stake");
    expectThrows(IllegalArgumentException.class,
        () -> L073_BettingEscrowGuard.validateBetRequest(
            "OPEN", now, closeAt, 1, L073_BettingEscrowGuard.MAX_BET_STAKE + 1L, validOptions),
        "reject stake above MAX_BET_STAKE");
  }

  private static void verifyVoidRefundBranching() {
    check(L073_BettingEscrowGuard.isVoidRefundOnly("VOIDED", -1),
        "VOIDED with -1 sentinel is void-refund-only");
    check(L073_BettingEscrowGuard.isVoidRefundOnly("VOIDED", 1),
        "VOIDED with positive optionId still forces void-refund-only");
    check(L073_BettingEscrowGuard.isVoidRefundOnly("CANCELLED", 2),
        "CANCELLED forces void-refund-only");
    check(L073_BettingEscrowGuard.isVoidRefundOnly("SETTLED", -1),
        "SETTLED with -1 sentinel forces void-refund-only");
    check(L073_BettingEscrowGuard.isVoidRefundOnly("SETTLED", 0),
        "SETTLED with 0 option forces void-refund-only");
    check(L073_BettingEscrowGuard.isVoidRefundOnly("SETTLED", Integer.MIN_VALUE),
        "SETTLED with MIN_VALUE option forces void-refund-only");
    check(!L073_BettingEscrowGuard.isVoidRefundOnly("SETTLED", 1),
        "SETTLED with positive winnerOptionId uses normal winner payout");
  }

  private static void verifyOrdinaryMailOpcodeAlignment() {
    check(L073_BettingEscrowGuard.isOrdinaryMailOpcodeAligned(0xA89C),
        "0xA89C is aligned with OrdinaryMailJournal");
    check(!L073_BettingEscrowGuard.isOrdinaryMailOpcodeAligned(0xAB57),
        "0xAB57 mismatch is detected");
    check(L073_BettingEscrowGuard.resolveOrdinaryMailSettlementOpcode(0xA89C) == 0xA89C,
        "0xA89C resolves to 0xA89C");
    check(L073_BettingEscrowGuard.resolveOrdinaryMailSettlementOpcode(0xAB57) == 0xA89C,
        "0xAB57 remaps to 0xA89C");
    expectThrows(IllegalArgumentException.class,
        () -> L073_BettingEscrowGuard.resolveOrdinaryMailSettlementOpcode(0x0000),
        "reject zero opcode");
    expectThrows(IllegalArgumentException.class,
        () -> L073_BettingEscrowGuard.resolveOrdinaryMailSettlementOpcode(0x1234),
        "reject unknown opcode");
  }

  private static void verifyPoolConservationAndLifecycle() {
    L073_BettingEscrowGuard.verifyPoolConservation(150_000L, 0L, 150_000L);
    L073_BettingEscrowGuard.verifyPoolConservation(150_000L, 150_000L, 0L);
    L073_BettingEscrowGuard.verifyPoolConservation(150_000L, 142_500L, 0L, 7_500L);

    expectThrows(IllegalStateException.class,
        () -> L073_BettingEscrowGuard.verifyPoolConservation(150_000L, 149_995L, 0L),
        "detect 5-gold conservation drift");
    expectThrows(IllegalStateException.class,
        () -> L073_BettingEscrowGuard.verifyPoolConservation(150_000L, 0L, 300_000L),
        "detect double-refund overdraw");
    expectThrows(IllegalStateException.class,
        () -> L073_BettingEscrowGuard.verifyPoolConservation(150_000L, -1L, 150_001L),
        "reject negative payout");
    expectThrows(IllegalStateException.class,
        () -> L073_BettingEscrowGuard.verifyPoolConservation(Long.MAX_VALUE, Long.MAX_VALUE, 1L),
        "detect 64-bit overflow");

    L073_BettingEscrowGuard.validateRoundTransition("OPEN", "CLOSED");
    L073_BettingEscrowGuard.validateRoundTransition("CLOSED", "SETTLED");
    L073_BettingEscrowGuard.validateRoundTransition("CLOSED", "VOIDED");
    L073_BettingEscrowGuard.validateRoundTransition("OPEN", "VOIDED");
    expectThrows(IllegalStateException.class,
        () -> L073_BettingEscrowGuard.validateRoundTransition("SETTLED", "VOIDED"),
        "reject terminal SETTLED -> VOIDED");
    expectThrows(IllegalStateException.class,
        () -> L073_BettingEscrowGuard.validateRoundTransition("VOIDED", "SETTLED"),
        "reject terminal VOIDED -> SETTLED");
    expectThrows(IllegalStateException.class,
        () -> L073_BettingEscrowGuard.validateRoundTransition("CLOSED", "OPEN"),
        "reject CLOSED -> OPEN reopen");
  }

  public static void main(String[] args) {
    verifyBetOptionAndRequestGuard();
    verifyVoidRefundBranching();
    verifyOrdinaryMailOpcodeAlignment();
    verifyPoolConservationAndLifecycle();
    System.out.println("L073_BETTING_ESCROW_GUARD_TEST PASS assertions=" + assertions);
  }
}
