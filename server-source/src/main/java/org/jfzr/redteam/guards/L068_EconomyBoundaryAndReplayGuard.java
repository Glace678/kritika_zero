// 【模块职责】集中提供零冲突经济边界校验、DAO 影响行数断言、拍卖过期守卫、货币增量审计适配器与部分吃单写信封防重放胶囊。
// 【上游入口与下游输出】供 WaveMarketOrders、AuctionEscrow、P12CashExchange 及经济写入口接线调用，输出明确异常或防重放/审计判定结果。
// 【线程模型与不变量】所有静态校验无状态且线程安全；PartialFillReplayGuard 基于 ConcurrentHashMap 原子判重与容量封顶，无阻塞 I/O 或跨服依赖。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁放宽 Integer.MAX_VALUE 上界或白名单集合；修改后构建 server.jar 并复跑 L068_EconomyBoundaryGuardTest。

package org.jfzr.redteam.guards;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.session.Session;

/**
 * Self-contained defense-in-depth capsule for economy DAO boundaries, auction expiry bounds,
 * FairPlay currency-delta audit bridging, and write-envelope partial-fill replay deduplication.
 */
public final class L068_EconomyBoundaryAndReplayGuard {
  public static final long MAX_CURRENCY_AMOUNT = Integer.MAX_VALUE;
  public static final long MAX_AUCTION_CONSIGNMENT_SECONDS = 259_200L;
  public static final int MAX_AUCTION_UNITS = 12;
  public static final long MAX_AUCTION_UNIT_PRICE = 1_000_000L;
  public static final long DEFAULT_REPLAY_TTL_MS = 300_000L;
  public static final int DEFAULT_REPLAY_MAX_ENTRIES = 16_384;
  private static final int CURRENCY_VIOLATION_WEIGHT = 85;
  private static final int MAX_ENVELOPE_ID_LENGTH = 128;

  public static final Set<String> CASH_EXCHANGE_STATUSES =
      Set.of("LISTED", "PARTIAL", "MATCHED", "SETTLED", "CANCELLED", "EXPIRED");

  public static final Set<String> TRADE_ESCROW_STATES =
      Set.of("PENDING", "ESCROW", "LOCKED", "COMMITTED", "ROLLED_BACK", "CONSERVATION_ERROR");

  private static final PartialFillReplayGuard SHARED_REPLAY_GUARD =
      new PartialFillReplayGuard(DEFAULT_REPLAY_TTL_MS, DEFAULT_REPLAY_MAX_ENTRIES);

  private L068_EconomyBoundaryAndReplayGuard() {}

  public record CurrencyAuditDecision(Signal signal, boolean blocked, String reason) {}

  public record ReplayVerdict(boolean accepted, boolean duplicate, String idempotencyKey) {
    public static ReplayVerdict accepted(String key) {
      return new ReplayVerdict(true, false, key);
    }

    public static ReplayVerdict duplicate(String key) {
      return new ReplayVerdict(false, true, key);
    }
  }

  public static PartialFillReplayGuard sharedReplayGuard() {
    return SHARED_REPLAY_GUARD;
  }

  public static void requirePositiveCurrencyAmount(long amount, String fieldName) {
    String label = fieldLabel(fieldName, "amount");
    if (amount < 1L || amount > MAX_CURRENCY_AMOUNT) {
      throw new IllegalArgumentException(
          label + " must be in [1, " + MAX_CURRENCY_AMOUNT + "], actual=" + amount);
    }
  }

  public static void requireNonNegativeCurrencyAmount(long amount, String fieldName) {
    String label = fieldLabel(fieldName, "amount");
    if (amount < 0L || amount > MAX_CURRENCY_AMOUNT) {
      throw new IllegalArgumentException(
          label + " must be in [0, " + MAX_CURRENCY_AMOUNT + "], actual=" + amount);
    }
  }

  public static void validateCashExchangeStatus(String status) {
    if (status == null || !CASH_EXCHANGE_STATUSES.contains(status)) {
      throw new IllegalArgumentException("Illegal cash exchange status: " + status);
    }
  }

  public static void validateTradeEscrowState(String state) {
    if (state == null || !TRADE_ESCROW_STATES.contains(state)) {
      throw new IllegalArgumentException("Illegal trade escrow state: " + state);
    }
  }

  public static void validateCashExchangeOrderInsert(
      int characterId, long goldAmount, float rate, String status) {
    if (characterId <= 0) {
      throw new IllegalArgumentException("characterId must be positive: " + characterId);
    }
    requirePositiveCurrencyAmount(goldAmount, "goldAmount");
    if (!Float.isFinite(rate) || rate <= 0f) {
      throw new IllegalArgumentException("exchange rate must be finite and positive: " + rate);
    }
    validateCashExchangeStatus(status);
  }

  public static void validateCashExchangeOrderStatusUpdate(
      long orderId, int characterId, String newStatus) {
    if (orderId <= 0L || characterId <= 0) {
      throw new IllegalArgumentException(
          "orderId and characterId must be positive: orderId="
              + orderId
              + ", characterId="
              + characterId);
    }
    validateCashExchangeStatus(newStatus);
  }

  public static void validateTradeEscrowUpsert(
      String tradeId,
      int initiatorId,
      int partnerId,
      long goldA,
      long goldB,
      long diaA,
      long diaB,
      String state) {
    if (tradeId == null || tradeId.isBlank()) {
      throw new IllegalArgumentException("tradeId must not be blank");
    }
    if (initiatorId <= 0 || partnerId <= 0) {
      throw new IllegalArgumentException(
          "Escrow character IDs must be positive: initiatorId="
              + initiatorId
              + ", partnerId="
              + partnerId);
    }
    if (initiatorId == partnerId) {
      throw new IllegalArgumentException(
          "Bilateral trade escrow roles must be distinct: characterId=" + initiatorId);
    }
    requireNonNegativeCurrencyAmount(goldA, "goldA");
    requireNonNegativeCurrencyAmount(goldB, "goldB");
    requireNonNegativeCurrencyAmount(diaA, "diaA");
    requireNonNegativeCurrencyAmount(diaB, "diaB");
    validateTradeEscrowState(state);
  }

  public static void assertRowsUpdated(int affected) {
    assertRowsUpdated(affected, "dao_write");
  }

  public static void assertRowsUpdated(int affected, String operation) {
    if (affected <= 0) {
      String label = fieldLabel(operation, "dao_write");
      throw new IllegalStateException(
          "Expected executeUpdate() > 0 for " + label + ", actual affected=" + affected);
    }
  }

  public static void validateAuctionExpiry(long expiresAtEpochSec, long nowEpochSec) {
    if (nowEpochSec < 0L) {
      throw new IllegalArgumentException("nowEpochSec must be non-negative: " + nowEpochSec);
    }
    if (expiresAtEpochSec <= nowEpochSec) {
      throw new IllegalArgumentException(
          "Auction expiresAtEpochSec must be strictly greater than nowEpochSec: expires="
              + expiresAtEpochSec
              + ", now="
              + nowEpochSec);
    }
    long durationSec = expiresAtEpochSec - nowEpochSec;
    if (durationSec > MAX_AUCTION_CONSIGNMENT_SECONDS) {
      throw new IllegalArgumentException(
          "Auction consignment duration exceeds 72h limit ("
              + MAX_AUCTION_CONSIGNMENT_SECONDS
              + "s): actual="
              + durationSec);
    }
  }

  public static void validateAuctionRegisterBoundary(
      long ownerId, int units, long price, long expiresAtEpochSec, long nowEpochSec) {
    if (ownerId <= 0L) {
      throw new IllegalArgumentException("ownerId must be positive: " + ownerId);
    }
    if (units < 1 || units > MAX_AUCTION_UNITS) {
      throw new IllegalArgumentException(
          "Auction units must be in [1, " + MAX_AUCTION_UNITS + "], actual=" + units);
    }
    if (price < 1L || price > MAX_AUCTION_UNIT_PRICE) {
      throw new IllegalArgumentException(
          "Auction price must be in [1, " + MAX_AUCTION_UNIT_PRICE + "], actual=" + price);
    }
    validateAuctionExpiry(expiresAtEpochSec, nowEpochSec);
  }

  public static CurrencyAuditDecision auditCurrencyDelta(
      Database db,
      Session session,
      long atMs,
      EconomyAndProtocolValidator.Source source,
      long before,
      long delta,
      long after,
      boolean enforceBlock) {
    Signal bridgeSignal = evaluateBridgeSignal(db, session, atMs, source, before, delta, after);
    if (!bridgeSignal.allowedEvent()) {
      return new CurrencyAuditDecision(bridgeSignal, enforceBlock, "fairplay_currency_signal");
    }
    if (isCurrencyOutOfBound(before, delta, after)) {
      double observed = Math.max(Math.abs((double) delta), Math.abs((double) after));
      Signal boundSignal =
          new Signal(
              Signal.Kind.CURRENCY,
              CURRENCY_VIOLATION_WEIGHT,
              observed,
              MAX_CURRENCY_AMOUNT,
              false);
      return new CurrencyAuditDecision(boundSignal, enforceBlock, "currency_bound_exceeded");
    }
    return new CurrencyAuditDecision(Signal.OK, false, "ok");
  }

  public static CurrencyAuditDecision auditCurrencyDeltaOrThrow(
      Database db,
      Session session,
      long atMs,
      EconomyAndProtocolValidator.Source source,
      long before,
      long delta,
      long after) {
    CurrencyAuditDecision decision =
        auditCurrencyDelta(db, session, atMs, source, before, delta, after, true);
    if (decision.blocked()) {
      throw new IllegalStateException(
          "Currency delta blocked by FairPlay guard: reason="
              + decision.reason()
              + ", signal="
              + decision.signal());
    }
    return decision;
  }

  public static String buildPartialFillIdempotencyKey(
      long orderId, int buyerId, long requestSeq, String envelopeId) {
    if (orderId <= 0L) {
      throw new IllegalArgumentException("orderId must be positive: " + orderId);
    }
    if (buyerId <= 0) {
      throw new IllegalArgumentException("buyerId must be positive: " + buyerId);
    }
    if (requestSeq < 0L) {
      throw new IllegalArgumentException("requestSeq must be non-negative: " + requestSeq);
    }
    validateEnvelopeId(envelopeId);
    return "partial:exchange:"
        + orderId
        + ":"
        + buyerId
        + ":seq:"
        + requestSeq
        + ":env:"
        + envelopeId;
  }

  private static Signal evaluateBridgeSignal(
      Database db,
      Session session,
      long atMs,
      EconomyAndProtocolValidator.Source source,
      long before,
      long delta,
      long after) {
    if (session != null) {
      return FairPlayReportBridge.auditCurrencyDelta(db, session, atMs, source, before, delta, after);
    }
    EconomyAndProtocolValidator standalone = new EconomyAndProtocolValidator();
    return standalone.currency(atMs, source, before, delta, after);
  }

  private static boolean isCurrencyOutOfBound(long before, long delta, long after) {
    return before < 0L
        || before > MAX_CURRENCY_AMOUNT
        || after < 0L
        || after > MAX_CURRENCY_AMOUNT
        || delta < -MAX_CURRENCY_AMOUNT
        || delta > MAX_CURRENCY_AMOUNT;
  }

  private static void validateEnvelopeId(String envelopeId) {
    if (envelopeId == null || envelopeId.isBlank()) {
      throw new IllegalArgumentException("envelopeId must not be blank");
    }
    if (envelopeId.length() > MAX_ENVELOPE_ID_LENGTH) {
      throw new IllegalArgumentException(
          "envelopeId exceeds max length " + MAX_ENVELOPE_ID_LENGTH);
    }
    for (int i = 0; i < envelopeId.length(); i++) {
      char ch = envelopeId.charAt(i);
      if (ch == ':' || Character.isWhitespace(ch) || Character.isISOControl(ch)) {
        throw new IllegalArgumentException("envelopeId contains forbidden delimiter/control char");
      }
    }
  }

  private static String fieldLabel(String candidate, String fallback) {
    return (candidate == null || candidate.isBlank()) ? fallback : candidate;
  }

  /**
   * Low-overhead, non-blocking in-memory replay guard for cash exchange partial-fill write
   * envelopes. Keys are bound to (orderId, buyerId, requestSeq, envelopeId) instead of mutable
   * remaining gold balances.
   */
  public static final class PartialFillReplayGuard {
    private final long ttlMillis;
    private final int maxEntries;
    private final ConcurrentHashMap<String, Long> seenKeys = new ConcurrentHashMap<>();

    public PartialFillReplayGuard(long ttlMillis, int maxEntries) {
      if (ttlMillis <= 0L) {
        throw new IllegalArgumentException("ttlMillis must be positive: " + ttlMillis);
      }
      if (maxEntries <= 0) {
        throw new IllegalArgumentException("maxEntries must be positive: " + maxEntries);
      }
      this.ttlMillis = ttlMillis;
      this.maxEntries = maxEntries;
    }

    public ReplayVerdict tryAcquire(
        long orderId, int buyerId, long requestSeq, String envelopeId, long nowMillis) {
      if (nowMillis < 0L) {
        throw new IllegalArgumentException("nowMillis must be non-negative: " + nowMillis);
      }
      String key = buildPartialFillIdempotencyKey(orderId, buyerId, requestSeq, envelopeId);
      if (seenKeys.size() >= maxEntries) {
        evictIfNeeded(nowMillis);
      }
      boolean[] isDuplicate = new boolean[1];
      seenKeys.compute(
          key,
          (ignored, previousTimestamp) -> {
            if (previousTimestamp != null && nowMillis - previousTimestamp < ttlMillis) {
              isDuplicate[0] = true;
              return previousTimestamp;
            }
            return nowMillis;
          });
      return isDuplicate[0] ? ReplayVerdict.duplicate(key) : ReplayVerdict.accepted(key);
    }

    public String verifyOrThrow(
        long orderId, int buyerId, long requestSeq, String envelopeId, long nowMillis) {
      ReplayVerdict verdict = tryAcquire(orderId, buyerId, requestSeq, envelopeId, nowMillis);
      if (verdict.duplicate()) {
        throw new IllegalStateException(
            "Duplicate partial-fill write envelope rejected: " + verdict.idempotencyKey());
      }
      return verdict.idempotencyKey();
    }

    public void release(String idempotencyKey) {
      if (idempotencyKey != null && !idempotencyKey.isBlank()) {
        seenKeys.remove(idempotencyKey);
      }
    }

    public int size() {
      return seenKeys.size();
    }

    public void clear() {
      seenKeys.clear();
    }

    private void evictIfNeeded(long nowMillis) {
      seenKeys.entrySet().removeIf(entry -> nowMillis - entry.getValue() >= ttlMillis);
      if (seenKeys.size() < maxEntries) {
        return;
      }
      String oldestKey = null;
      long oldestTs = Long.MAX_VALUE;
      for (var entry : seenKeys.entrySet()) {
        if (entry.getValue() < oldestTs) {
          oldestTs = entry.getValue();
          oldestKey = entry.getKey();
        }
      }
      if (oldestKey != null) {
        seenKeys.remove(oldestKey, oldestTs);
      }
    }
  }
}
