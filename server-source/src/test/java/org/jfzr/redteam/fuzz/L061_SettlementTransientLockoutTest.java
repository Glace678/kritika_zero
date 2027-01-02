// 【模块职责】对普通副本结算开局的瞬态数据库锁冲突、不可重试配置异常与正常开局路径执行故障注入回归测试。
// 【上游入口与下游输出】驱动真实 StageCombatState / StageSettlementState 与 L061_SettlementOpenRetryGuard，输出断言结果与退出码。
// 【线程模型与不变量】单线程离线房间状态机测试，零外部数据库或网络依赖，不触碰真实存档与 Astra 禁区。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L061_SettlementOpenRetryGuard 或 StageSettlementState 后必须运行本类确认全部用例通过。

package org.jfzr.redteam.fuzz;

import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.dao.StageSettlementDao;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.redteam.guards.L061_SettlementOpenRetryGuard;
import org.jfzr.redteam.guards.L061_SettlementOpenRetryGuard.ExecutionResult;
import org.jfzr.redteam.guards.L061_SettlementOpenRetryGuard.FailureKind;
import org.jfzr.redteam.guards.L061_SettlementOpenRetryGuard.Outcome;

public final class L061_SettlementTransientLockoutTest {
  private static final int BOSS_SERIAL = 9001;

  private L061_SettlementTransientLockoutTest() {}

  public static void main(String[] args) {
    testCase1TransientSqlExceptionRetriesAndRecovers();
    testCase2RewardConfigurationExceptionDoesNotRetry();
    testCase3NormalSuccessDispatchesOnceAndStaysIdempotent();
    testCase4ClassificationAndClaimedWiringEdgeCases();
    System.out.println("ALL L061_SettlementTransientLockoutTest CHECKS PASSED");
  }

  private static StageCombatState newPublishedBossCombatState() {
    StageCombatState state = new StageCombatState();
    state.setCurrentSectorQuiet(null, "Sector03");
    state.setBossSerial(BOSS_SERIAL);
    boolean cleared = state.onMonsterDeath(null, BOSS_SERIAL);
    check(cleared, "Boss death in Sector03 must publish settlement state");
    check(state.settlementDone(), "settlementDone must be true after boss death");
    return state;
  }

  /**
   * Case 1: Transient IllegalStateException wrapping SQLException ("database is locked").
   * First open fails -> retrySettlement(claim) restores pending=true, questEventCount == 0.
   * Second open succeeds -> questEventCount == 1, duplicate reserve returns -1.
   */
  private static void testCase1TransientSqlExceptionRetriesAndRecovers() {
    StageCombatState state = newPublishedBossCombatState();
    long initialEpoch = state.settlementEpoch();
    AtomicInteger openAttempts = new AtomicInteger();
    AtomicInteger questEvents = new AtomicInteger();

    Runnable flakyOpen =
        () -> {
          if (openAttempts.incrementAndGet() == 1) {
            throw new IllegalStateException(
                "Prepare stage settlement failed", new SQLException("database is locked"));
          }
        };

    ExecutionResult first =
        L061_SettlementOpenRetryGuard.executeStandardSettlement(
            state, initialEpoch, flakyOpen, questEvents::incrementAndGet);

    check(first.outcome() == Outcome.RETRY_SCHEDULED, "First attempt must schedule retry");
    check(first.retryScheduled(), "retryScheduled() must be true");
    check(!first.opened(), "opened() must be false on transient failure");
    check(first.failureKind() == FailureKind.RETRYABLE_STORAGE, "Failure must be RETRYABLE_STORAGE");
    check(!first.questEventDispatched(), "Quest event must not dispatch on failure");
    check(questEvents.get() == 0, "Quest event count must remain 0 after transient failure");
    check(state.settlementDone(), "settlementDone must remain true after retrySettlement");
    check(state.settlementEpoch() == first.claim(), "Epoch must advance to claim and stay aligned");

    // Second attempt using the rolled-back epoch (= first.claim) must succeed.
    ExecutionResult second =
        L061_SettlementOpenRetryGuard.executeStandardSettlement(
            state, state.settlementEpoch(), flakyOpen, questEvents::incrementAndGet);

    check(second.outcome() == Outcome.OPENED, "Second attempt must succeed");
    check(second.opened(), "opened() must be true on recovery");
    check(second.questEventDispatched(), "Quest event must dispatch once open succeeds");
    check(second.claim() == first.claim() + 1, "Second claim must increment epoch monotonically");
    check(questEvents.get() == 1, "Quest event count must be exactly 1 after recovery");
    check(openAttempts.get() == 2, "Open must have been attempted exactly twice");

    // Pending is now false; any further reservation on current epoch must be rejected (-1).
    long duplicateClaim = state.reserveSettlement(state.settlementEpoch());
    check(duplicateClaim == -1L, "Duplicate reservation after successful open must return -1");
    System.out.println(
        "  [OK] Case 1: Transient IllegalStateException(SQLException) rolled back pending=true, "
            + "deferred quest event (0 -> 1), and recovered on retry");
  }

  /**
   * Case 2: Non-retryable StageSettlementDao.RewardConfigurationException.
   * Must NOT invoke retrySettlement(claim), pending stays false, questEventCount == 0.
   */
  private static void testCase2RewardConfigurationExceptionDoesNotRetry() {
    StageCombatState state = newPublishedBossCombatState();
    long initialEpoch = state.settlementEpoch();
    AtomicInteger openAttempts = new AtomicInteger();
    AtomicInteger questEvents = new AtomicInteger();

    Runnable missingConfigOpen =
        () -> {
          openAttempts.incrementAndGet();
          throw new StageSettlementDao.RewardConfigurationException(
              "Missing reward table for stage", new IllegalStateException("no reward row"));
        };

    ExecutionResult first =
        L061_SettlementOpenRetryGuard.executeStandardSettlement(
            state, initialEpoch, missingConfigOpen, questEvents::incrementAndGet);

    check(first.outcome() == Outcome.PERMANENT_FAILURE, "Config error must be PERMANENT_FAILURE");
    check(first.failureKind() == FailureKind.NON_RETRYABLE_CONFIG, "Must classify as NON_RETRYABLE_CONFIG");
    check(!first.retryScheduled(), "Config error must not schedule retry");
    check(!first.questEventDispatched(), "Quest event must not dispatch on config error");
    check(questEvents.get() == 0, "Quest event count must remain 0");
    check(openAttempts.get() == 1, "Open must run once");

    // Verify pending remained false (retrySettlement was NOT called).
    long retryClaim = state.reserveSettlement(state.settlementEpoch());
    check(retryClaim == -1L, "pending must remain false after RewardConfigurationException");

    ExecutionResult second =
        L061_SettlementOpenRetryGuard.executeStandardSettlement(
            state, state.settlementEpoch(), missingConfigOpen, questEvents::incrementAndGet);
    check(
        second.outcome() == Outcome.ALREADY_RESERVED_OR_STALE,
        "Subsequent trigger must not re-run open or spam 3695");
    check(openAttempts.get() == 1, "Open must not be invoked again");
    check(questEvents.get() == 0, "Quest event count must still be 0");
    System.out.println(
        "  [OK] Case 2: Non-retryable RewardConfigurationException kept pending=false, "
            + "did not retry, and kept quest event count at 0");
  }

  /**
   * Case 3: Normal success path.
   * No rollback, questEventCount == 1, duplicate reservation rejected (-1).
   */
  private static void testCase3NormalSuccessDispatchesOnceAndStaysIdempotent() {
    StageCombatState state = newPublishedBossCombatState();
    long initialEpoch = state.settlementEpoch();
    AtomicInteger openAttempts = new AtomicInteger();
    AtomicInteger questEvents = new AtomicInteger();
    StringBuilder order = new StringBuilder();

    ExecutionResult result =
        L061_SettlementOpenRetryGuard.executeStandardSettlement(
            state,
            initialEpoch,
            () -> {
              openAttempts.incrementAndGet();
              order.append("OPEN>");
            },
            () -> {
              questEvents.incrementAndGet();
              order.append("QUEST");
            });

    check(result.outcome() == Outcome.OPENED, "Normal path must return OPENED");
    check(result.opened(), "opened() must be true");
    check(!result.retryScheduled(), "Normal path must not schedule retry");
    check(result.questEventDispatched(), "Quest event must dispatch on normal path");
    check(openAttempts.get() == 1, "Open must run once");
    check(questEvents.get() == 1, "Quest event must run once");
    check("OPEN>QUEST".equals(order.toString()), "Open must execute strictly before quest event");

    long duplicateClaim = state.reserveSettlement(state.settlementEpoch());
    check(duplicateClaim == -1L, "Duplicate reservation must return -1");

    ExecutionResult duplicate =
        L061_SettlementOpenRetryGuard.executeStandardSettlement(
            state, state.settlementEpoch(), openAttempts::incrementAndGet, questEvents::incrementAndGet);
    check(duplicate.outcome() == Outcome.ALREADY_RESERVED_OR_STALE, "Duplicate call must be rejected");
    check(openAttempts.get() == 1, "Duplicate call must not re-run open");
    check(questEvents.get() == 1, "Duplicate call must not re-run quest event");
    System.out.println(
        "  [OK] Case 3: Normal open succeeded with OPEN->QUEST order, quest count=1, "
            + "and duplicate reservation rejected (-1)");
  }

  /**
   * Case 4: Additional classification and 1-line executeClaimedSettlement wiring checks.
   */
  private static void testCase4ClassificationAndClaimedWiringEdgeCases() {
    // Direct and wrapped IllegalArgumentException -> NON_RETRYABLE_CONFIG
    check(
        L061_SettlementOpenRetryGuard.classifyFailure(new IllegalArgumentException("bad runId"))
            == FailureKind.NON_RETRYABLE_CONFIG,
        "Direct IllegalArgumentException must be NON_RETRYABLE_CONFIG");
    check(
        L061_SettlementOpenRetryGuard.classifyFailure(
                new IllegalStateException(
                    "Prepare stage settlement failed",
                    new IllegalArgumentException("Unconfigured cleared difficulty")))
            == FailureKind.NON_RETRYABLE_CONFIG,
        "Wrapped IllegalArgumentException must be NON_RETRYABLE_CONFIG");

    // Deeply nested SQLException -> RETRYABLE_STORAGE
    RuntimeException nestedSql =
        new RuntimeException(
            "outer", new IllegalStateException("middle", new SQLException("SQLITE_BUSY")));
    check(
        L061_SettlementOpenRetryGuard.isRetryableStorageFailure(nestedSql),
        "Nested SQLException must be retryable");
    check(
        !L061_SettlementOpenRetryGuard.isNonRetryableFailure(nestedSql),
        "Nested SQLException must not be non-retryable");

    // Unknown RuntimeException without SQLException -> NON_RETRYABLE_OTHER
    check(
        L061_SettlementOpenRetryGuard.classifyFailure(new IllegalStateException("unexpected bug"))
            == FailureKind.NON_RETRYABLE_OTHER,
        "Plain IllegalStateException without SQLException must be NON_RETRYABLE_OTHER");

    // BooleanSupplier returning false (e.g. open returned false after sending 3695)
    StageCombatState state = newPublishedBossCombatState();
    long claim = state.reserveSettlement(state.settlementEpoch());
    check(claim >= 0, "Initial claim must succeed");
    AtomicLong retriedClaim = new AtomicLong(-1L);
    AtomicInteger questEvents = new AtomicInteger();

    ExecutionResult notOpened =
        L061_SettlementOpenRetryGuard.executeClaimedSettlement(
            claim, () -> false, retriedClaim::set, questEvents::incrementAndGet);
    check(notOpened.outcome() == Outcome.PERMANENT_FAILURE, "open=false must be PERMANENT_FAILURE");
    check(retriedClaim.get() == -1L, "open=false must not invoke retryCallback");
    check(questEvents.get() == 0, "open=false must not dispatch quest event");

    // Direct 1-line delegation with state::retrySettlement
    StageCombatState wiredState = newPublishedBossCombatState();
    long wiredClaim = wiredState.reserveSettlement(wiredState.settlementEpoch());
    ExecutionResult wiredRetry =
        L061_SettlementOpenRetryGuard.executeClaimedSettlement(
            wiredClaim,
            () -> {
              throw new IllegalStateException("Prepare stage settlement failed", new SQLException("busy"));
            },
            wiredState::retrySettlement,
            questEvents::incrementAndGet);
    check(wiredRetry.outcome() == Outcome.RETRY_SCHEDULED, "Wired transient error must schedule retry");
    check(wiredState.reserveSettlement(wiredClaim) == wiredClaim + 1, "wiredState pending must be restored");
    check(questEvents.get() == 0, "Quest event must not fire on wired transient error");
    System.out.println(
        "  [OK] Case 4: Classification edge cases and 1-line executeClaimedSettlement wiring verified");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }
}
