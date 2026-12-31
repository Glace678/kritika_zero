// 【模块职责】验证 L068 经济边界守卫、DAO 影响行数断言、拍卖过期时间守卫、货币增量审计桥接及部分吃单写信封防重放胶囊。
// 【上游入口与下游输出】独立 Java 主函数运行全量边界与重放用例，断言失败即抛 AssertionError 非零退出。
// 【线程模型与不变量】单进程纯内存运行，测试结束时清理 FairPlayReportBridge 会话状态，不写库、不修改存量文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅在独占路径扩展测试断言；运行前需先通过 server-source/build.py 生成 server.jar。

package org.jfzr.redteam.fuzz;

import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.redteam.guards.L068_EconomyBoundaryAndReplayGuard;
import org.jfzr.redteam.guards.L068_EconomyBoundaryAndReplayGuard.CurrencyAuditDecision;
import org.jfzr.redteam.guards.L068_EconomyBoundaryAndReplayGuard.PartialFillReplayGuard;
import org.jfzr.redteam.guards.L068_EconomyBoundaryAndReplayGuard.ReplayVerdict;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L068_EconomyBoundaryGuardTest {
  private static int assertions;

  private L068_EconomyBoundaryGuardTest() {}

  public static void main(String[] args) {
    testCashExchangeOrderBounds();
    testTradeEscrowBoundsAndRoleDistinctness();
    testAssertRowsUpdated();
    testAuctionExpiryGuard();
    testFairPlayCurrencyAuditBridge();
    testPartialFillReplayDeduplication();
    testPartialFillReplayFuzzAndEviction();
    System.out.println("PASS L068_EconomyBoundaryGuardTest assertions=" + assertions);
  }

  private static void testCashExchangeOrderBounds() {
    L068_EconomyBoundaryAndReplayGuard.validateCashExchangeOrderInsert(101, 1L, 1.0f, "LISTED");
    L068_EconomyBoundaryAndReplayGuard.validateCashExchangeOrderInsert(
        101, Integer.MAX_VALUE, 2.5f, "SETTLED");
    for (String valid : L068_EconomyBoundaryAndReplayGuard.CASH_EXCHANGE_STATUSES) {
      L068_EconomyBoundaryAndReplayGuard.validateCashExchangeOrderStatusUpdate(1L, 101, valid);
    }
    assertions += 2 + L068_EconomyBoundaryAndReplayGuard.CASH_EXCHANGE_STATUSES.size();

    expectThrows(
        IllegalArgumentException.class,
        "goldAmount=0 must be rejected",
        () ->
            L068_EconomyBoundaryAndReplayGuard.validateCashExchangeOrderInsert(
                101, 0L, 1.0f, "LISTED"));
    expectThrows(
        IllegalArgumentException.class,
        "negative goldAmount must be rejected",
        () ->
            L068_EconomyBoundaryAndReplayGuard.validateCashExchangeOrderInsert(
                101, -50L, 1.0f, "LISTED"));
    expectThrows(
        IllegalArgumentException.class,
        "goldAmount > Integer.MAX_VALUE must be rejected",
        () ->
            L068_EconomyBoundaryAndReplayGuard.validateCashExchangeOrderInsert(
                101, (long) Integer.MAX_VALUE + 1L, 1.0f, "LISTED"));
    expectThrows(
        IllegalArgumentException.class,
        "illegal status must be rejected",
        () ->
            L068_EconomyBoundaryAndReplayGuard.validateCashExchangeOrderInsert(
                101, 100L, 1.0f, "FORGED_STATUS"));
    expectThrows(
        IllegalArgumentException.class,
        "lowercase status must be rejected",
        () ->
            L068_EconomyBoundaryAndReplayGuard.validateCashExchangeOrderStatusUpdate(
                1L, 101, "listed"));
    expectThrows(
        IllegalArgumentException.class,
        "non-finite rate must be rejected",
        () ->
            L068_EconomyBoundaryAndReplayGuard.validateCashExchangeOrderInsert(
                101, 100L, Float.NaN, "LISTED"));
    expectThrows(
        IllegalArgumentException.class,
        "non-positive diaAmount must be rejected",
        () ->
            L068_EconomyBoundaryAndReplayGuard.requirePositiveCurrencyAmount(
                (long) Integer.MAX_VALUE + 1L, "diaAmount"));
  }

  private static void testTradeEscrowBoundsAndRoleDistinctness() {
    L068_EconomyBoundaryAndReplayGuard.validateTradeEscrowUpsert(
        "trade-1", 10, 20, 0L, Integer.MAX_VALUE, 500L, 0L, "ESCROW");
    L068_EconomyBoundaryAndReplayGuard.validateTradeEscrowUpsert(
        "trade-2", 10, 20, 100L, 200L, 1L, 2L, "COMMITTED");
    assertions += 2;

    expectThrows(
        IllegalArgumentException.class,
        "self-trade initiator==partner must be rejected",
        () ->
            L068_EconomyBoundaryAndReplayGuard.validateTradeEscrowUpsert(
                "trade-self", 10, 10, 100L, 0L, 0L, 0L, "PENDING"));
    expectThrows(
        IllegalArgumentException.class,
        "non-positive partnerId must be rejected",
        () ->
            L068_EconomyBoundaryAndReplayGuard.validateTradeEscrowUpsert(
                "trade-zero", 10, 0, 100L, 0L, 0L, 0L, "PENDING"));
    expectThrows(
        IllegalArgumentException.class,
        "goldA > Integer.MAX_VALUE must be rejected",
        () ->
            L068_EconomyBoundaryAndReplayGuard.validateTradeEscrowUpsert(
                "trade-overflow-gold",
                10,
                20,
                (long) Integer.MAX_VALUE + 1L,
                0L,
                0L,
                0L,
                "LOCKED"));
    expectThrows(
        IllegalArgumentException.class,
        "diaB > Integer.MAX_VALUE must be rejected",
        () ->
            L068_EconomyBoundaryAndReplayGuard.validateTradeEscrowUpsert(
                "trade-overflow-dia",
                10,
                20,
                0L,
                0L,
                0L,
                (long) Integer.MAX_VALUE + 10L,
                "LOCKED"));
    expectThrows(
        IllegalArgumentException.class,
        "negative diaA must be rejected",
        () ->
            L068_EconomyBoundaryAndReplayGuard.validateTradeEscrowUpsert(
                "trade-neg-dia", 10, 20, 0L, 0L, -1L, 0L, "ESCROW"));
    expectThrows(
        IllegalArgumentException.class,
        "illegal escrow state must be rejected",
        () ->
            L068_EconomyBoundaryAndReplayGuard.validateTradeEscrowUpsert(
                "trade-bad-state", 10, 20, 10L, 10L, 0L, 0L, "INJECTED"));
  }

  private static void testAssertRowsUpdated() {
    L068_EconomyBoundaryAndReplayGuard.assertRowsUpdated(1);
    L068_EconomyBoundaryAndReplayGuard.assertRowsUpdated(2, "upsertTradeEscrow");
    assertions += 2;

    expectThrows(
        IllegalStateException.class,
        "affected == 0 must throw explicit exception",
        () -> L068_EconomyBoundaryAndReplayGuard.assertRowsUpdated(0));
    expectThrows(
        IllegalStateException.class,
        "affected < 0 must throw explicit exception",
        () -> L068_EconomyBoundaryAndReplayGuard.assertRowsUpdated(-1, "insertCashExchangeOrder"));
  }

  private static void testAuctionExpiryGuard() {
    long now = 1_750_000_000L;
    L068_EconomyBoundaryAndReplayGuard.validateAuctionExpiry(now + 1L, now);
    L068_EconomyBoundaryAndReplayGuard.validateAuctionExpiry(now + 86_400L, now);
    L068_EconomyBoundaryAndReplayGuard.validateAuctionExpiry(
        now + L068_EconomyBoundaryAndReplayGuard.MAX_AUCTION_CONSIGNMENT_SECONDS, now);
    L068_EconomyBoundaryAndReplayGuard.validateAuctionRegisterBoundary(
        77L, 12, 1_000_000L, now + 86_400L, now);
    assertions += 4;

    expectThrows(
        IllegalArgumentException.class,
        "expires == now must be rejected",
        () -> L068_EconomyBoundaryAndReplayGuard.validateAuctionExpiry(now, now));
    expectThrows(
        IllegalArgumentException.class,
        "expires < now must be rejected",
        () -> L068_EconomyBoundaryAndReplayGuard.validateAuctionExpiry(now - 60L, now));
    expectThrows(
        IllegalArgumentException.class,
        "expires exceeding 72h limit must be rejected",
        () ->
            L068_EconomyBoundaryAndReplayGuard.validateAuctionExpiry(
                now + L068_EconomyBoundaryAndReplayGuard.MAX_AUCTION_CONSIGNMENT_SECONDS + 1L,
                now));
    expectThrows(
        IllegalArgumentException.class,
        "Long.MAX_VALUE expires must be rejected",
        () -> L068_EconomyBoundaryAndReplayGuard.validateAuctionExpiry(Long.MAX_VALUE, now));
  }

  private static void testFairPlayCurrencyAuditBridge() {
    Session session = new Session("l068-audit-session", null, Stage.GAME);
    try {
      CurrencyAuditDecision ok =
          L068_EconomyBoundaryAndReplayGuard.auditCurrencyDeltaOrThrow(
              null,
              session,
              1_000L,
              EconomyAndProtocolValidator.Source.MARKET,
              10_000L,
              -2_500L,
              7_500L);
      check(ok.signal().allowedEvent() && !ok.blocked(), "valid currency delta must pass");

      CurrencyAuditDecision mismatch =
          L068_EconomyBoundaryAndReplayGuard.auditCurrencyDelta(
              null,
              session,
              2_000L,
              EconomyAndProtocolValidator.Source.MARKET,
              10_000L,
              -2_500L,
              9_999L,
              true);
      check(!mismatch.signal().allowedEvent(), "tampered after balance must trigger signal");
      check(mismatch.signal().kind() == Signal.Kind.CURRENCY, "signal kind must be CURRENCY");
      check(mismatch.blocked(), "enforced mode must block tampered delta");
      check(
          FairPlayReportBridge.isHighRisk(session),
          "FairPlayReportBridge must mark session high risk");

      expectThrows(
          IllegalStateException.class,
          "excess currency delta beyond Integer.MAX_VALUE must be blocked",
          () ->
              L068_EconomyBoundaryAndReplayGuard.auditCurrencyDeltaOrThrow(
                  null,
                  session,
                  3_000L,
                  EconomyAndProtocolValidator.Source.MARKET,
                  0L,
                  (long) Integer.MAX_VALUE + 500L,
                  (long) Integer.MAX_VALUE + 500L));

      CurrencyAuditDecision headlessViolation =
          L068_EconomyBoundaryAndReplayGuard.auditCurrencyDelta(
              null,
              null,
              4_000L,
              EconomyAndProtocolValidator.Source.UNSPECIFIED,
              100L,
              50L,
              150L,
              true);
      check(
          !headlessViolation.signal().allowedEvent() && headlessViolation.blocked(),
          "UNSPECIFIED source must be blocked even without Session");
    } finally {
      FairPlayReportBridge.clear(session);
    }
  }

  private static void testPartialFillReplayDeduplication() {
    PartialFillReplayGuard guard = new PartialFillReplayGuard(60_000L, 128);
    long orderId = 88_001L;
    int buyerId = 5001;
    long requestSeq = 42L;
    String envelopeId = "env-pkt-42";

    long buyerDiaBalance = 1_000L;
    long escrowRemGold = 10_000L;
    long buyGold = 2_000L;
    long buyDia = 200L;

    ReplayVerdict first = guard.tryAcquire(orderId, buyerId, requestSeq, envelopeId, 10_000L);
    check(first.accepted() && !first.duplicate(), "first partial fill must be accepted");
    escrowRemGold -= buyGold;
    buyerDiaBalance -= buyDia;

    // Simulate replay after remGold has decreased from 10_000 to 8_000.
    String replayedKey =
        L068_EconomyBoundaryAndReplayGuard.buildPartialFillIdempotencyKey(
            orderId, buyerId, requestSeq, envelopeId);
    check(
        first.idempotencyKey().equals(replayedKey),
        "idempotency key must stay invariant across remGold mutations");
    ReplayVerdict replay = guard.tryAcquire(orderId, buyerId, requestSeq, envelopeId, 10_050L);
    check(!replay.accepted() && replay.duplicate(), "same-seq replay must be deduplicated");
    if (replay.accepted()) {
      escrowRemGold -= buyGold;
      buyerDiaBalance -= buyDia;
    }
    check(buyerDiaBalance == 800L, "replayed request must not deduct dia twice");
    check(escrowRemGold == 8_000L, "replayed request must not reduce escrow gold twice");

    expectThrows(
        IllegalStateException.class,
        "verifyOrThrow must block replayed partial fill",
        () -> guard.verifyOrThrow(orderId, buyerId, requestSeq, envelopeId, 10_100L));

    ReplayVerdict nextSeq = guard.tryAcquire(orderId, buyerId, requestSeq + 1L, "env-pkt-43", 10_200L);
    check(nextSeq.accepted(), "new requestSeq must be accepted");

    guard.release(nextSeq.idempotencyKey());
    ReplayVerdict retriedAfterRollback =
        guard.tryAcquire(orderId, buyerId, requestSeq + 1L, "env-pkt-43", 10_300L);
    check(retriedAfterRollback.accepted(), "released key after tx rollback must allow retry");
  }

  private static void testPartialFillReplayFuzzAndEviction() {
    PartialFillReplayGuard guard = new PartialFillReplayGuard(5_000L, 64);
    int duplicateHits = 0;
    long now = 50_000L;
    String firstKey = guard.verifyOrThrow(9001L, 3001, 7L, "env-fuzz-7", now);
    for (int i = 0; i < 100; i++) {
      ReplayVerdict verdict = guard.tryAcquire(9001L, 3001, 7L, "env-fuzz-7", now + i * 10L);
      if (verdict.duplicate() && firstKey.equals(verdict.idempotencyKey())) {
        duplicateHits++;
      }
    }
    check(duplicateHits == 100, "100% of same-seq replays must be deduplicated");

    // Verify TTL expiry allows reuse after window elapses.
    ReplayVerdict afterTtl = guard.tryAcquire(9001L, 3001, 7L, "env-fuzz-7", now + 6_000L);
    check(afterTtl.accepted(), "key must expire after TTL window");

    // Verify envelope delimiter injection is rejected.
    expectThrows(
        IllegalArgumentException.class,
        "colon in envelopeId must be rejected",
        () ->
            L068_EconomyBoundaryAndReplayGuard.buildPartialFillIdempotencyKey(
                9001L, 3001, 8L, "bad:env"));
    expectThrows(
        IllegalArgumentException.class,
        "blank envelopeId must be rejected",
        () ->
            L068_EconomyBoundaryAndReplayGuard.buildPartialFillIdempotencyKey(
                9001L, 3001, 8L, "   "));
  }

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + label);
    }
    assertions++;
  }

  private static void expectThrows(
      Class<? extends Throwable> expectedType, String label, Runnable action) {
    try {
      action.run();
    } catch (Throwable caught) {
      if (expectedType.isInstance(caught)) {
        assertions++;
        return;
      }
      throw new AssertionError(
          label + ": expected " + expectedType.getSimpleName() + ", got " + caught, caught);
    }
    throw new AssertionError(label + ": expected " + expectedType.getSimpleName() + " to be thrown");
  }
}
