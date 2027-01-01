// 【模块职责】跨账号对敲洗钱抗投毒风控胶囊：截尾中位数参考价、默认开启极端溢价硬拦截与双向账号对同源关联检测。
// 【上游入口与下游输出】供 P12MarketAudit.validateAndRecordDeal / auditAuctionDealPrice 一行接线，输出结构化评估结果与审计载荷。
// 【线程模型与不变量】内部锁保障评估与干净样本写入原子性；任何告警或拦截成交绝不进入基准历史，严禁修改交易税率或资金账本。
// 【安全修改指南】修改阈值或分桶规则后运行 java -ea org.jfzr.loadlab.L092_AuctionSniperBotWarfareTest 验证。

package org.jfzr.redteam.guards;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.jfzr.feature.P12MarketAudit;

public final class L092_WashTradeAntiPoisonGuard {
  public static final String WARN_RATIO_PROP = "jfzr.redteam.l092.warnPriceRatio";
  public static final String HARD_BLOCK_RATIO_PROP = "jfzr.redteam.l092.hardBlockPriceRatio";
  public static final String PAIR_WINDOW_MS_PROP = "jfzr.redteam.l092.pairWindowMs";
  public static final String PAIR_BLOCK_THRESHOLD_PROP = "jfzr.redteam.l092.pairBlockThreshold";

  private static final int DEFAULT_WINDOW_SIZE = 20;
  private static final double DEFAULT_TRIM_FRACTION = 0.10;
  private static final int DEFAULT_MIN_CLEAN_SAMPLES = 3;
  private static final double DEFAULT_CLEAN_BASELINE_MAX_RATIO = 3.0;
  private static final double DEFAULT_WARN_PRICE_RATIO = 5.0;
  private static final double DEFAULT_HARD_BLOCK_PRICE_RATIO = 10.0;
  private static final long DEFAULT_PAIR_WINDOW_MS = 600_000L;
  private static final int DEFAULT_PAIR_BLOCK_THRESHOLD = 3;
  private static final int DEFAULT_SAME_ORIGIN_PAIR_THRESHOLD = 2;
  private static final int MAX_PAIR_EVENTS_RETAINED = 64;
  private static final int MAX_TRACKED_KEYS = 16_384;

  private static final L092_WashTradeAntiPoisonGuard DEFAULT_INSTANCE =
      new L092_WashTradeAntiPoisonGuard(Config.fromSystemProperties(), false);
  private static final L092_WashTradeAntiPoisonGuard HARDENED_INSTANCE =
      new L092_WashTradeAntiPoisonGuard(Config.fromSystemProperties(), true);

  public enum DecisionCode {
    ALLOWED,
    COLD_START_SEED,
    COLD_START_WARN,
    WARN_PRICE_DEVIATION,
    BLOCK_SAME_ACCOUNT,
    BLOCK_EXTREME_PRICE,
    BLOCK_PAIR_WASH_TRADE,
    BLOCK_SAME_ORIGIN_WASH_TRADE
  }

  public record Config(
      int windowSize, double trimFraction, int minCleanSamples, double cleanBaselineMaxRatio,
      double warnPriceRatio, double hardBlockPriceRatio, long pairWindowMs,
      int pairBlockThreshold, int sameOriginPairBlockThreshold) {

    public Config {
      if (windowSize < 1 || minCleanSamples < 1) {
        throw new IllegalArgumentException("windowSize and minCleanSamples must be >= 1");
      }
      if (!Double.isFinite(trimFraction) || trimFraction < 0.0 || trimFraction >= 0.45) {
        throw new IllegalArgumentException("trimFraction must be in [0.0, 0.45)");
      }
      if (cleanBaselineMaxRatio < 1.0 || warnPriceRatio < 1.0 || hardBlockPriceRatio < 1.0) {
        throw new IllegalArgumentException("price ratios must be >= 1.0");
      }
      if (pairWindowMs < 1L || pairBlockThreshold < 2 || sameOriginPairBlockThreshold < 1) {
        throw new IllegalArgumentException("invalid pair window or threshold configuration");
      }
    }

    public static Config defaults() {
      return new Config(
          DEFAULT_WINDOW_SIZE, DEFAULT_TRIM_FRACTION, DEFAULT_MIN_CLEAN_SAMPLES,
          DEFAULT_CLEAN_BASELINE_MAX_RATIO, DEFAULT_WARN_PRICE_RATIO,
          DEFAULT_HARD_BLOCK_PRICE_RATIO, DEFAULT_PAIR_WINDOW_MS,
          DEFAULT_PAIR_BLOCK_THRESHOLD, DEFAULT_SAME_ORIGIN_PAIR_THRESHOLD);
    }

    public static Config fromSystemProperties() {
      double warn = parseDoubleProp(WARN_RATIO_PROP, DEFAULT_WARN_PRICE_RATIO);
      double block = parseDoubleProp(HARD_BLOCK_RATIO_PROP, DEFAULT_HARD_BLOCK_PRICE_RATIO);
      long windowMs = parseLongProp(PAIR_WINDOW_MS_PROP, DEFAULT_PAIR_WINDOW_MS);
      int pairLimit = (int) parseLongProp(PAIR_BLOCK_THRESHOLD_PROP, DEFAULT_PAIR_BLOCK_THRESHOLD);
      return new Config(
          DEFAULT_WINDOW_SIZE, DEFAULT_TRIM_FRACTION, DEFAULT_MIN_CLEAN_SAMPLES,
          DEFAULT_CLEAN_BASELINE_MAX_RATIO, warn, block, windowMs,
          Math.max(2, pairLimit), DEFAULT_SAME_ORIGIN_PAIR_THRESHOLD);
    }
  }

  public record DealRequest(
      String channel, long refId, String itemId, String grade, int enhanceLevel,
      long sellerAccountId, long buyerAccountId, long sellerCharId, long buyerCharId,
      long grossPrice, int quantity, long configuredBasePrice,
      String sellerIp, String buyerIp, String sellerDeviceFp, String buyerDeviceFp,
      long timestampMs) {

    public DealRequest {
      Objects.requireNonNull(channel, "channel");
      Objects.requireNonNull(itemId, "itemId");
      if (itemId.isBlank()) {
        throw new IllegalArgumentException("itemId must not be blank");
      }
      if (grossPrice <= 0L || quantity <= 0) {
        throw new IllegalArgumentException("grossPrice and quantity must be positive");
      }
    }

    public long unitPrice() {
      return Math.max(1L, grossPrice / quantity);
    }

    public String bucketKey() {
      String normGrade = normalizeToken(grade, "COMMON");
      int normEnhance = Math.max(0, enhanceLevel);
      return itemId.trim() + "|" + normGrade + "|+" + normEnhance;
    }
  }

  public record DealEvaluation(
      boolean allowed, DecisionCode decisionCode, long referenceMedianPrice, double priceRatio,
      int pairDealCount, boolean sameOriginDetected, boolean recordedToCleanBaseline,
      Map<String, Object> auditPayload) {}

  private record PairEvent(long timestampMs, long sellerAccountId, long buyerAccountId) {}

  private record PairStats(int dealCount, boolean bidirectional) {}

  private final Config config;
  private final boolean coldStartHardBlock;
  private final Object lock = new Object();
  private final Map<String, Deque<Long>> cleanPriceBuckets = new HashMap<>();
  private final Map<String, Deque<PairEvent>> pairWindows = new HashMap<>();

  public L092_WashTradeAntiPoisonGuard() {
    this(Config.defaults(), false);
  }

  public L092_WashTradeAntiPoisonGuard(Config config) {
    this(config, false);
  }

  public L092_WashTradeAntiPoisonGuard(Config config, boolean coldStartHardBlock) {
    this.config = Objects.requireNonNull(config, "config");
    this.coldStartHardBlock = coldStartHardBlock;
  }

  public static L092_WashTradeAntiPoisonGuard defaultInstance() {
    return DEFAULT_INSTANCE;
  }

  public static L092_WashTradeAntiPoisonGuard hardenedInstance() {
    return HARDENED_INSTANCE;
  }

  public boolean coldStartHardBlockEnabled() {
    return coldStartHardBlock;
  }

  public Config config() {
    return config;
  }

  public DealEvaluation validateAndRecordDeal(DealRequest request) {
    Objects.requireNonNull(request, "request");
    long now = request.timestampMs() > 0L ? request.timestampMs() : System.currentTimeMillis();
    long unitPrice = request.unitPrice();
    String bucketKey = request.bucketKey();
    boolean sameOrigin = isSameOrigin(request);

    synchronized (lock) {
      if (isSameAccount(request)) {
        return buildResult(request, bucketKey, unitPrice, false, DecisionCode.BLOCK_SAME_ACCOUNT,
            0L, 1.0, 0, false, sameOrigin, false, now);
      }

      PairStats pairStats = recordAndInspectPair(request, now);
      Deque<Long> cleanHistory = cleanPriceBuckets.get(bucketKey);
      int cleanCount = cleanHistory == null ? 0 : cleanHistory.size();
      boolean coldStart = cleanCount < config.minCleanSamples();
      long referencePrice = resolveReferencePrice(cleanHistory, coldStart, request.configuredBasePrice());
      double ratio = computePriceRatio(unitPrice, referencePrice);

      DecisionCode decision = decide(coldStart, referencePrice, ratio, pairStats, sameOrigin);
      boolean allowed = isAllowedDecision(decision);
      boolean shouldRecordClean = shouldAppendCleanSample(decision, coldStart, referencePrice, ratio);
      if (shouldRecordClean) {
        appendCleanPrice(bucketKey, unitPrice);
      }
      return buildResult(request, bucketKey, unitPrice, allowed, decision,
          referencePrice, ratio, pairStats.dealCount(), pairStats.bidirectional(),
          sameOrigin, shouldRecordClean, now);
    }
  }

  public DealEvaluation enforceOrThrow(DealRequest request) {
    DealEvaluation eval = validateAndRecordDeal(request);
    if (eval.allowed()) {
      return eval;
    }
    if (eval.decisionCode() == DecisionCode.BLOCK_SAME_ACCOUNT) {
      throw new P12MarketAudit.SameAccountTradeException(
          request.channel(), request.refId(), request.sellerCharId(), request.buyerCharId());
    }
    throw new P12MarketAudit.AbnormalPriceBlockedException(
        request.channel(),
        request.refId(),
        request.sellerCharId(),
        request.buyerCharId(),
        request.itemId(),
        request.unitPrice(),
        eval.referenceMedianPrice(),
        eval.priceRatio());
  }

  public long currentReferenceMedian(String itemId, String grade, int enhanceLevel) {
    String key = itemId.trim() + "|" + normalizeToken(grade, "COMMON") + "|+" + Math.max(0, enhanceLevel);
    synchronized (lock) {
      Deque<Long> samples = cleanPriceBuckets.get(key);
      if (samples == null || samples.isEmpty()) {
        return 0L;
      }
      return computeTrimmedMedian(samples, config.trimFraction());
    }
  }

  public int cleanSampleCount(String itemId, String grade, int enhanceLevel) {
    String key = itemId.trim() + "|" + normalizeToken(grade, "COMMON") + "|+" + Math.max(0, enhanceLevel);
    synchronized (lock) {
      Deque<Long> samples = cleanPriceBuckets.get(key);
      return samples == null ? 0 : samples.size();
    }
  }

  private DecisionCode decide(
      boolean coldStart, long referencePrice, double ratio, PairStats pairStats, boolean sameOrigin) {
    int effectivePairLimit = sameOrigin
        ? config.sameOriginPairBlockThreshold()
        : config.pairBlockThreshold();
    if (pairStats.dealCount() >= effectivePairLimit) {
      return sameOrigin
          ? DecisionCode.BLOCK_SAME_ORIGIN_WASH_TRADE
          : DecisionCode.BLOCK_PAIR_WASH_TRADE;
    }
    if (coldStart) {
      return decideColdStart(referencePrice, ratio, sameOrigin);
    }
    if (ratio >= config.hardBlockPriceRatio()) {
      return DecisionCode.BLOCK_EXTREME_PRICE;
    }
    if (sameOrigin && ratio >= config.warnPriceRatio()) {
      return DecisionCode.BLOCK_SAME_ORIGIN_WASH_TRADE;
    }
    if (ratio >= config.warnPriceRatio()) {
      return DecisionCode.WARN_PRICE_DEVIATION;
    }
    return DecisionCode.ALLOWED;
  }

  private DecisionCode decideColdStart(long referencePrice, double ratio, boolean sameOrigin) {
    if (referencePrice <= 0L) {
      return DecisionCode.COLD_START_SEED;
    }
    if (coldStartHardBlock && ratio >= config.hardBlockPriceRatio()) {
      return DecisionCode.BLOCK_EXTREME_PRICE;
    }
    if (coldStartHardBlock && sameOrigin && ratio >= config.warnPriceRatio()) {
      return DecisionCode.BLOCK_SAME_ORIGIN_WASH_TRADE;
    }
    if (ratio >= config.warnPriceRatio()) {
      return DecisionCode.COLD_START_WARN;
    }
    return DecisionCode.COLD_START_SEED;
  }

  private boolean shouldAppendCleanSample(
      DecisionCode decision, boolean coldStart, long referencePrice, double ratio) {
    if (decision == DecisionCode.ALLOWED) {
      return ratio <= config.cleanBaselineMaxRatio();
    }
    if (decision == DecisionCode.COLD_START_SEED) {
      return referencePrice <= 0L || ratio <= config.cleanBaselineMaxRatio();
    }
    return false;
  }

  private long resolveReferencePrice(
      Deque<Long> cleanHistory, boolean coldStart, long configuredBasePrice) {
    if (!coldStart && cleanHistory != null && !cleanHistory.isEmpty()) {
      return computeTrimmedMedian(cleanHistory, config.trimFraction());
    }
    if (configuredBasePrice > 0L) {
      return configuredBasePrice;
    }
    if (cleanHistory != null && !cleanHistory.isEmpty()) {
      return computeTrimmedMedian(cleanHistory, config.trimFraction());
    }
    return 0L;
  }

  private PairStats recordAndInspectPair(DealRequest request, long now) {
    long sellerEntity = request.sellerAccountId() > 0L ? request.sellerAccountId() : request.sellerCharId();
    long buyerEntity = request.buyerAccountId() > 0L ? request.buyerAccountId() : request.buyerCharId();
    String prefix = (request.sellerAccountId() > 0L && request.buyerAccountId() > 0L) ? "acc:" : "char:";
    String pairKey = prefix + canonicalPairKey(sellerEntity, buyerEntity);
    if (pairWindows.size() >= MAX_TRACKED_KEYS && !pairWindows.containsKey(pairKey)) {
      evictExpiredPairs(now - config.pairWindowMs());
    }
    Deque<PairEvent> events = pairWindows.computeIfAbsent(pairKey, ignored -> new ArrayDeque<>());
    long cutoff = now - config.pairWindowMs();
    while (!events.isEmpty() && events.peekFirst().timestampMs() < cutoff) {
      events.pollFirst();
    }
    events.addLast(new PairEvent(now, sellerEntity, buyerEntity));
    while (events.size() > MAX_PAIR_EVENTS_RETAINED) {
      events.pollFirst();
    }
    boolean hasForward = false;
    boolean hasReverse = false;
    long low = Math.min(sellerEntity, buyerEntity);
    for (PairEvent ev : events) {
      if (ev.sellerAccountId() == low) {
        hasForward = true;
      } else {
        hasReverse = true;
      }
    }
    return new PairStats(events.size(), hasForward && hasReverse);
  }

  private void evictExpiredPairs(long cutoff) {
    pairWindows.entrySet().removeIf(e -> e.getValue().isEmpty() || e.getValue().peekLast().timestampMs() < cutoff);
    if (pairWindows.size() >= MAX_TRACKED_KEYS) {
      var it = pairWindows.keySet().iterator();
      if (it.hasNext()) {
        it.next();
        it.remove();
      }
    }
  }

  private void appendCleanPrice(String bucketKey, long unitPrice) {
    if (cleanPriceBuckets.size() >= MAX_TRACKED_KEYS && !cleanPriceBuckets.containsKey(bucketKey)) {
      var it = cleanPriceBuckets.keySet().iterator();
      if (it.hasNext()) {
        it.next();
        it.remove();
      }
    }
    Deque<Long> window = cleanPriceBuckets.computeIfAbsent(bucketKey, ignored -> new ArrayDeque<>());
    window.addLast(unitPrice);
    while (window.size() > config.windowSize()) {
      window.pollFirst();
    }
  }

  static long computeTrimmedMedian(Deque<Long> samples, double trimFraction) {
    int n = samples.size();
    long[] sorted = new long[n];
    int idx = 0;
    for (Long value : samples) {
      sorted[idx++] = value;
    }
    Arrays.sort(sorted);
    int trim = n >= 5 ? (int) Math.floor(n * trimFraction) : 0;
    int lo = trim;
    int hi = n - trim;
    int len = hi - lo;
    int mid = lo + len / 2;
    if ((len & 1) == 1) {
      return sorted[mid];
    }
    return Math.round((sorted[mid - 1] + (double) sorted[mid]) / 2.0);
  }

  private static double computePriceRatio(long unitPrice, long referencePrice) {
    if (referencePrice <= 0L) {
      return 1.0;
    }
    double up = (double) unitPrice / (double) referencePrice;
    double down = (double) referencePrice / (double) unitPrice;
    return Math.max(up, down);
  }

  private static boolean isSameAccount(DealRequest request) {
    if (request.sellerCharId() > 0L && request.sellerCharId() == request.buyerCharId()) {
      return true;
    }
    return request.sellerAccountId() > 0L && request.sellerAccountId() == request.buyerAccountId();
  }

  private static boolean isSameOrigin(DealRequest request) {
    boolean ipMatch = isNonBlankEqual(request.sellerIp(), request.buyerIp());
    boolean devMatch = isNonBlankEqual(request.sellerDeviceFp(), request.buyerDeviceFp());
    return ipMatch || devMatch;
  }

  private static boolean isNonBlankEqual(String left, String right) {
    if (left == null || right == null) {
      return false;
    }
    String a = left.trim();
    String b = right.trim();
    return !a.isEmpty() && a.equals(b);
  }

  private static String canonicalPairKey(long sellerAccountId, long buyerAccountId) {
    long a = Math.min(sellerAccountId, buyerAccountId);
    long b = Math.max(sellerAccountId, buyerAccountId);
    return a + ":" + b;
  }

  private static boolean isAllowedDecision(DecisionCode code) {
    return code == DecisionCode.ALLOWED
        || code == DecisionCode.COLD_START_SEED
        || code == DecisionCode.COLD_START_WARN
        || code == DecisionCode.WARN_PRICE_DEVIATION;
  }

  private static DealEvaluation buildResult(
      DealRequest req, String bucketKey, long unitPrice, boolean allowed, DecisionCode code,
      long refPrice, double ratio, int pairCount, boolean bidirectional, boolean sameOrigin,
      boolean recordedClean, long now) {
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("eventType", allowed ? "WASH_AUDIT_PASS" : "WASH_TRADE_BLOCK");
    payload.put("decisionCode", code.name());
    payload.put("channel", req.channel());
    payload.put("refId", req.refId());
    payload.put("itemId", req.itemId());
    payload.put("bucketKey", bucketKey);
    payload.put("sellerAccountId", req.sellerAccountId());
    payload.put("buyerAccountId", req.buyerAccountId());
    payload.put("unitPrice", unitPrice);
    payload.put("referenceMedianPrice", refPrice);
    payload.put("priceRatio", ratio);
    payload.put("pairDealCount", pairCount);
    payload.put("bidirectional", bidirectional);
    payload.put("sameOriginDetected", sameOrigin);
    payload.put("recordedToCleanBaseline", recordedClean);
    payload.put("blocked", !allowed);
    payload.put("timestampMs", now);
    return new DealEvaluation(
        allowed, code, refPrice, ratio, pairCount, sameOrigin, recordedClean,
        Collections.unmodifiableMap(payload));
  }

  private static String normalizeToken(String raw, String fallback) {
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    return raw.trim().toUpperCase(Locale.ROOT);
  }

  private static double parseDoubleProp(String key, double fallback) {
    String raw = System.getProperty(key);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      double parsed = Double.parseDouble(raw.trim());
      return Double.isFinite(parsed) && parsed >= 1.0 ? parsed : fallback;
    } catch (NumberFormatException ignored) {
      return fallback;
    }
  }

  private static long parseLongProp(String key, long fallback) {
    String raw = System.getProperty(key);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      long parsed = Long.parseLong(raw.trim());
      return parsed >= 1L ? parsed : fallback;
    } catch (NumberFormatException ignored) {
      return fallback;
    }
  }
}
