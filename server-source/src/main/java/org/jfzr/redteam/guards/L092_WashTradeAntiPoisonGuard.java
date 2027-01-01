// 【模块职责】跨账号对敲洗钱抗投毒风控胶囊：截尾中位数参考价、默认开启极端溢价硬拦截与双向账号对同源关联检测。
// 【上游入口与下游输出】供 P12MarketAudit.validateAndRecordDeal / auditAuctionDealPrice 一行接线，输出结构化评估结果与审计载荷。
// 【线程模型与不变量】内部锁保障评估与干净样本写入原子性；任何告警或拦截成交绝不进入基准历史，严禁修改交易税率或资金账本。
// 【安全修改指南】修改阈值或分桶规则后运行 java -ea org.jfzr.loadlab.L092_AuctionSniperBotWarfareTest 验证。

package org.jfzr.redteam.guards;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.Iterator;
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
  public static final String PAIR_ANOMALY_RATIO_PROP = "jfzr.redteam.l092.pairAnomalyRatio";
  public static final String COLD_START_MAX_UNIT_PRICE_PROP =
      "jfzr.redteam.l092.coldStartMaxUnitPrice";
  public static final String BUCKET_TTL_MS_PROP = "jfzr.redteam.l092.bucketTtlMs";
  public static final String MAX_BUCKETS_PROP = "jfzr.redteam.l092.maxBuckets";
  public static final String MAX_PAIR_WINDOWS_PROP = "jfzr.redteam.l092.maxPairWindows";

  private static final int DEFAULT_WINDOW_SIZE = 20;
  private static final double DEFAULT_TRIM_FRACTION = 0.10;
  private static final int DEFAULT_MIN_CLEAN_SAMPLES = 3;
  private static final double DEFAULT_CLEAN_BASELINE_MAX_RATIO = 3.0;
  private static final double DEFAULT_WARN_PRICE_RATIO = 5.0;
  private static final double DEFAULT_HARD_BLOCK_PRICE_RATIO = 10.0;
  private static final long DEFAULT_PAIR_WINDOW_MS = 600_000L;
  private static final int DEFAULT_PAIR_BLOCK_THRESHOLD = 3;
  private static final int DEFAULT_SAME_ORIGIN_PAIR_THRESHOLD = 2;
  private static final double DEFAULT_PAIR_ANOMALY_RATIO = 3.0;
  private static final long DEFAULT_COLD_START_MAX_UNIT_PRICE = 10_000_000L;
  private static final long DEFAULT_BUCKET_TTL_MS = 12L * 3_600_000L;
  private static final int DEFAULT_MAX_BUCKETS = 4096;
  private static final int DEFAULT_MAX_PAIR_WINDOWS = 8192;
  private static final long CLEANUP_INTERVAL_MS = 60_000L;
  private static final int CLEANUP_WRITE_STRIDE = 256;
  private static final int MAX_PAIR_EVENTS_RETAINED = 64;

  private static final L092_WashTradeAntiPoisonGuard DEFAULT_INSTANCE =
      new L092_WashTradeAntiPoisonGuard(Config.fromSystemProperties());

  public enum DecisionCode {
    ALLOWED,
    COLD_START_SEED,
    COLD_START_WARN,
    WARN_PRICE_DEVIATION,
    BLOCK_SAME_ACCOUNT,
    BLOCK_EXTREME_PRICE,
    BLOCK_COLD_START_EXTREME_PRICE,
    BLOCK_PAIR_WASH_TRADE,
    BLOCK_SAME_ORIGIN_WASH_TRADE
  }

  public record Config(
      int windowSize, double trimFraction, int minCleanSamples, double cleanBaselineMaxRatio,
      double warnPriceRatio, double hardBlockPriceRatio, long pairWindowMs,
      int pairBlockThreshold, int sameOriginPairBlockThreshold,
      double pairAnomalyRatio, long coldStartMaxUnitPrice,
      long bucketTtlMs, int maxBuckets, int maxPairWindows) {

    public Config {
      if (windowSize < 1 || minCleanSamples < 1) {
        throw new IllegalArgumentException("windowSize and minCleanSamples must be >= 1");
      }
      if (!Double.isFinite(trimFraction) || trimFraction < 0.0 || trimFraction >= 0.45) {
        throw new IllegalArgumentException("trimFraction must be in [0.0, 0.45)");
      }
      if (cleanBaselineMaxRatio < 1.0 || warnPriceRatio < 1.0
          || hardBlockPriceRatio < 1.0 || pairAnomalyRatio < 1.0) {
        throw new IllegalArgumentException("price ratios must be >= 1.0");
      }
      if (pairWindowMs < 1L || pairBlockThreshold < 2 || sameOriginPairBlockThreshold < 1) {
        throw new IllegalArgumentException("invalid pair window or threshold configuration");
      }
      if (coldStartMaxUnitPrice < 1L || bucketTtlMs < 1L || maxBuckets < 1 || maxPairWindows < 1) {
        throw new IllegalArgumentException("invalid cold-start ceiling, TTL, or capacity limits");
      }
    }

    public Config(
        int windowSize, double trimFraction, int minCleanSamples, double cleanBaselineMaxRatio,
        double warnPriceRatio, double hardBlockPriceRatio, long pairWindowMs,
        int pairBlockThreshold, int sameOriginPairBlockThreshold) {
      this(windowSize, trimFraction, minCleanSamples, cleanBaselineMaxRatio, warnPriceRatio,
          hardBlockPriceRatio, pairWindowMs, pairBlockThreshold, sameOriginPairBlockThreshold,
          DEFAULT_PAIR_ANOMALY_RATIO, DEFAULT_COLD_START_MAX_UNIT_PRICE,
          DEFAULT_BUCKET_TTL_MS, DEFAULT_MAX_BUCKETS, DEFAULT_MAX_PAIR_WINDOWS);
    }

    public static Config defaults() {
      return new Config(
          DEFAULT_WINDOW_SIZE, DEFAULT_TRIM_FRACTION, DEFAULT_MIN_CLEAN_SAMPLES,
          DEFAULT_CLEAN_BASELINE_MAX_RATIO, DEFAULT_WARN_PRICE_RATIO,
          DEFAULT_HARD_BLOCK_PRICE_RATIO, DEFAULT_PAIR_WINDOW_MS,
          DEFAULT_PAIR_BLOCK_THRESHOLD, DEFAULT_SAME_ORIGIN_PAIR_THRESHOLD,
          DEFAULT_PAIR_ANOMALY_RATIO, DEFAULT_COLD_START_MAX_UNIT_PRICE,
          DEFAULT_BUCKET_TTL_MS, DEFAULT_MAX_BUCKETS, DEFAULT_MAX_PAIR_WINDOWS);
    }

    public static Config fromSystemProperties() {
      double warn = parseDoubleProp(WARN_RATIO_PROP, DEFAULT_WARN_PRICE_RATIO);
      double block = parseDoubleProp(HARD_BLOCK_RATIO_PROP, DEFAULT_HARD_BLOCK_PRICE_RATIO);
      long windowMs = parseLongProp(PAIR_WINDOW_MS_PROP, DEFAULT_PAIR_WINDOW_MS);
      int pairLimit = (int) parseLongProp(PAIR_BLOCK_THRESHOLD_PROP, DEFAULT_PAIR_BLOCK_THRESHOLD);
      double pairRatio = parseDoubleProp(PAIR_ANOMALY_RATIO_PROP, DEFAULT_PAIR_ANOMALY_RATIO);
      long coldCeiling = parseLongProp(
          COLD_START_MAX_UNIT_PRICE_PROP, DEFAULT_COLD_START_MAX_UNIT_PRICE);
      long bucketTtl = parseLongProp(BUCKET_TTL_MS_PROP, DEFAULT_BUCKET_TTL_MS);
      int maxBuckets = (int) parseLongProp(MAX_BUCKETS_PROP, DEFAULT_MAX_BUCKETS);
      int maxPairs = (int) parseLongProp(MAX_PAIR_WINDOWS_PROP, DEFAULT_MAX_PAIR_WINDOWS);
      return new Config(
          DEFAULT_WINDOW_SIZE, DEFAULT_TRIM_FRACTION, DEFAULT_MIN_CLEAN_SAMPLES,
          DEFAULT_CLEAN_BASELINE_MAX_RATIO, warn, block, windowMs,
          Math.max(2, pairLimit), DEFAULT_SAME_ORIGIN_PAIR_THRESHOLD,
          pairRatio, coldCeiling, bucketTtl, Math.max(1, maxBuckets), Math.max(1, maxPairs));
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

  private static final class PriceBucket {
    final Deque<Long> samples = new ArrayDeque<>();
    long lastUpdatedMs;

    PriceBucket(long nowMs) {
      this.lastUpdatedMs = nowMs;
    }
  }

  private final Config config;
  private final Object lock = new Object();
  private final LinkedHashMap<String, PriceBucket> cleanPriceBuckets =
      new LinkedHashMap<>(16, 0.75f, true);
  private final LinkedHashMap<String, Deque<PairEvent>> pairWindows =
      new LinkedHashMap<>(16, 0.75f, true);
  private long lastCleanupMs = Long.MIN_VALUE;
  private int writesSinceCleanup;

  public L092_WashTradeAntiPoisonGuard() {
    this(Config.defaults());
  }

  public L092_WashTradeAntiPoisonGuard(Config config) {
    this.config = Objects.requireNonNull(config, "config");
  }

  public static L092_WashTradeAntiPoisonGuard defaultInstance() {
    return DEFAULT_INSTANCE;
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
      maybeEvictExpired(now);
      if (isSameAccount(request)) {
        return buildResult(request, bucketKey, unitPrice, false, DecisionCode.BLOCK_SAME_ACCOUNT,
            0L, 1.0, 0, false, sameOrigin, false, now);
      }

      PairStats pairStats = recordAndInspectPair(request, now);
      PriceBucket bucket = getActiveBucket(bucketKey, now);
      Deque<Long> cleanHistory = bucket == null ? null : bucket.samples;
      int cleanCount = cleanHistory == null ? 0 : cleanHistory.size();
      boolean coldStart = cleanCount < config.minCleanSamples();
      long referencePrice = resolveReferencePrice(cleanHistory, request.configuredBasePrice());
      double ratio = computePriceRatio(unitPrice, referencePrice);

      DecisionCode decision = decide(
          coldStart, unitPrice, referencePrice, ratio, pairStats, sameOrigin);
      long reportedRef = referencePrice;
      double reportedRatio = ratio;
      if (decision == DecisionCode.BLOCK_COLD_START_EXTREME_PRICE && referencePrice <= 0L) {
        reportedRef = config.coldStartMaxUnitPrice();
        reportedRatio = (double) unitPrice / (double) reportedRef;
      }
      boolean allowed = isAllowedDecision(decision);
      boolean shouldRecordClean = shouldAppendCleanSample(decision, referencePrice, ratio);
      if (shouldRecordClean) {
        appendCleanPrice(bucketKey, unitPrice, now);
      }
      return buildResult(request, bucketKey, unitPrice, allowed, decision,
          reportedRef, reportedRatio, pairStats.dealCount(), pairStats.bidirectional(),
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
      PriceBucket bucket = cleanPriceBuckets.get(key);
      if (bucket == null || bucket.samples.isEmpty()) {
        return 0L;
      }
      return computeTrimmedMedian(bucket.samples, config.trimFraction());
    }
  }

  public int cleanSampleCount(String itemId, String grade, int enhanceLevel) {
    String key = itemId.trim() + "|" + normalizeToken(grade, "COMMON") + "|+" + Math.max(0, enhanceLevel);
    synchronized (lock) {
      PriceBucket bucket = cleanPriceBuckets.get(key);
      return bucket == null ? 0 : bucket.samples.size();
    }
  }

  public int cleanBucketCount() {
    synchronized (lock) {
      return cleanPriceBuckets.size();
    }
  }

  public int pairWindowCount() {
    synchronized (lock) {
      return pairWindows.size();
    }
  }

  private DecisionCode decide(
      boolean coldStart, long unitPrice, long referencePrice, double ratio,
      PairStats pairStats, boolean sameOrigin) {
    if (sameOrigin && pairStats.dealCount() >= config.sameOriginPairBlockThreshold()) {
      return DecisionCode.BLOCK_SAME_ORIGIN_WASH_TRADE;
    }
    if (!sameOrigin && pairStats.dealCount() >= config.pairBlockThreshold()
        && isHighRiskPair(pairStats, referencePrice, ratio)) {
      return DecisionCode.BLOCK_PAIR_WASH_TRADE;
    }
    if (coldStart) {
      return decideColdStart(unitPrice, referencePrice, ratio, sameOrigin);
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

  private boolean isHighRiskPair(PairStats pairStats, long referencePrice, double ratio) {
    if (pairStats.bidirectional()) {
      return true;
    }
    return referencePrice > 0L && ratio >= config.pairAnomalyRatio();
  }

  private DecisionCode decideColdStart(
      long unitPrice, long referencePrice, double ratio, boolean sameOrigin) {
    if (referencePrice <= 0L) {
      if (unitPrice >= config.coldStartMaxUnitPrice()) {
        return DecisionCode.BLOCK_COLD_START_EXTREME_PRICE;
      }
      return DecisionCode.COLD_START_SEED;
    }
    if (ratio >= config.hardBlockPriceRatio()) {
      return DecisionCode.BLOCK_COLD_START_EXTREME_PRICE;
    }
    if (sameOrigin && ratio >= config.warnPriceRatio()) {
      return DecisionCode.BLOCK_SAME_ORIGIN_WASH_TRADE;
    }
    if (ratio >= config.warnPriceRatio()) {
      return DecisionCode.COLD_START_WARN;
    }
    return DecisionCode.COLD_START_SEED;
  }

  private boolean shouldAppendCleanSample(
      DecisionCode decision, long referencePrice, double ratio) {
    if (decision == DecisionCode.ALLOWED) {
      return ratio <= config.cleanBaselineMaxRatio();
    }
    if (decision == DecisionCode.COLD_START_SEED) {
      return referencePrice <= 0L || ratio <= config.cleanBaselineMaxRatio();
    }
    return false;
  }

  private long resolveReferencePrice(Deque<Long> cleanHistory, long configuredBasePrice) {
    if (cleanHistory != null && !cleanHistory.isEmpty()) {
      return computeTrimmedMedian(cleanHistory, config.trimFraction());
    }
    if (configuredBasePrice > 0L) {
      return configuredBasePrice;
    }
    return 0L;
  }

  private PriceBucket getActiveBucket(String bucketKey, long now) {
    PriceBucket bucket = cleanPriceBuckets.get(bucketKey);
    if (bucket != null && isBucketExpired(bucket, now)) {
      cleanPriceBuckets.remove(bucketKey);
      return null;
    }
    return bucket;
  }

  private boolean isBucketExpired(PriceBucket bucket, long now) {
    return bucket.samples.isEmpty() || (now - bucket.lastUpdatedMs) >= config.bucketTtlMs();
  }

  private PairStats recordAndInspectPair(DealRequest request, long now) {
    String pairKey = canonicalPairKey(request.sellerAccountId(), request.buyerAccountId());
    Deque<PairEvent> events = pairWindows.get(pairKey);
    if (events == null) {
      ensurePairCapacity(now);
      events = new ArrayDeque<>();
      pairWindows.put(pairKey, events);
    }
    long cutoff = now - config.pairWindowMs();
    while (!events.isEmpty() && events.peekFirst().timestampMs() <= cutoff) {
      events.pollFirst();
    }
    events.addLast(new PairEvent(now, request.sellerAccountId(), request.buyerAccountId()));
    while (events.size() > MAX_PAIR_EVENTS_RETAINED) {
      events.pollFirst();
    }
    boolean hasForward = false;
    boolean hasReverse = false;
    long low = Math.min(request.sellerAccountId(), request.buyerAccountId());
    for (PairEvent ev : events) {
      if (ev.sellerAccountId() == low) {
        hasForward = true;
      } else {
        hasReverse = true;
      }
    }
    return new PairStats(events.size(), hasForward && hasReverse);
  }

  private void appendCleanPrice(String bucketKey, long unitPrice, long now) {
    PriceBucket bucket = cleanPriceBuckets.get(bucketKey);
    if (bucket == null) {
      ensureBucketCapacity(now);
      bucket = new PriceBucket(now);
      cleanPriceBuckets.put(bucketKey, bucket);
    }
    bucket.samples.addLast(unitPrice);
    bucket.lastUpdatedMs = now;
    while (bucket.samples.size() > config.windowSize()) {
      bucket.samples.pollFirst();
    }
  }

  private void maybeEvictExpired(long now) {
    writesSinceCleanup++;
    boolean intervalElapsed = lastCleanupMs == Long.MIN_VALUE
        || now < lastCleanupMs
        || (now - lastCleanupMs) >= CLEANUP_INTERVAL_MS;
    if (!intervalElapsed && writesSinceCleanup < CLEANUP_WRITE_STRIDE) {
      return;
    }
    pruneExpiredBuckets(now);
    pruneExpiredPairs(now);
    lastCleanupMs = now;
    writesSinceCleanup = 0;
  }

  private void pruneExpiredBuckets(long now) {
    Iterator<Map.Entry<String, PriceBucket>> it = cleanPriceBuckets.entrySet().iterator();
    while (it.hasNext()) {
      if (isBucketExpired(it.next().getValue(), now)) {
        it.remove();
      }
    }
  }

  private void pruneExpiredPairs(long now) {
    long cutoff = now - config.pairWindowMs();
    Iterator<Map.Entry<String, Deque<PairEvent>>> it = pairWindows.entrySet().iterator();
    while (it.hasNext()) {
      Deque<PairEvent> events = it.next().getValue();
      if (events.isEmpty() || events.peekLast().timestampMs() <= cutoff) {
        it.remove();
      }
    }
  }

  private void ensureBucketCapacity(long now) {
    if (cleanPriceBuckets.size() < config.maxBuckets()) {
      return;
    }
    pruneExpiredBuckets(now);
    evictEldest(cleanPriceBuckets, config.maxBuckets() - 1);
  }

  private void ensurePairCapacity(long now) {
    if (pairWindows.size() < config.maxPairWindows()) {
      return;
    }
    pruneExpiredPairs(now);
    evictEldest(pairWindows, config.maxPairWindows() - 1);
  }

  private static <K, V> void evictEldest(LinkedHashMap<K, V> map, int targetSize) {
    Iterator<Map.Entry<K, V>> it = map.entrySet().iterator();
    while (map.size() > targetSize && it.hasNext()) {
      it.next();
      it.remove();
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
