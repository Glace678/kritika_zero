// 【模块职责】按 item_id 计算全服确定性中位数与 MAD 离群倍数，并叠加买卖共图证据输出离线只读异常拍卖评分。
// 【上游入口与下游输出】接收离线成交记录或只读 SQLite 历史与 L116AuctionCoGraphIndex，输出可解释异常拍卖报告。
// 【线程模型与不变量】无状态只读算子，不拦截在线拍卖且不写入 p12_market_deal_history；仅使用 JDK 21 原生数组排序。
// 【安全修改指南】修改 MAD 阈值、退化分母或冷启动回退规则后，必须通过 build.py 与 L116AuctionMadScorerTest 复测。

package org.jfzr.forensics;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.forensics.L116AuctionCoGraphIndex.CoGraphEvidence;
import org.jfzr.forensics.L116AuctionCoGraphIndex.CoGraphRelation;
import org.jfzr.forensics.L116AuctionStatsSupport.DirectionalCounter;
import org.jfzr.forensics.L116AuctionStatsSupport.PriceBucket;

public final class L116AuctionMadScorer {
  public static final double MODIFIED_Z_CONSISTENCY = 0.6744897501960817;
  private static final String UNKNOWN_TAG = "UNKNOWN";

  public enum BaselineSource {
    ITEM_DIRECT,
    CATEGORY_GRADE_FALLBACK,
    LOW_CONFIDENCE
  }

  public record Config(
      double modifiedZThreshold,
      double minPremiumRatio,
      double degenerateFloorRatio,
      int minItemSamples,
      int minFallbackSamples,
      int minRepeatedDirectionalDeals) {
    public static Config defaults() {
      return new Config(3.5, 3.0, 0.10, 5, 5, 3);
    }

    public Config {
      if (!Double.isFinite(modifiedZThreshold) || modifiedZThreshold <= 0.0) {
        throw new IllegalArgumentException("modifiedZThreshold must be finite and > 0");
      }
      if (!Double.isFinite(minPremiumRatio) || minPremiumRatio < 1.0) {
        throw new IllegalArgumentException("minPremiumRatio must be finite and >= 1.0");
      }
      if (!Double.isFinite(degenerateFloorRatio) || degenerateFloorRatio <= 0.0) {
        throw new IllegalArgumentException("degenerateFloorRatio must be finite and > 0");
      }
      if (minItemSamples < 1 || minFallbackSamples < 1 || minRepeatedDirectionalDeals < 2) {
        throw new IllegalArgumentException("sample/repeat thresholds out of valid range");
      }
    }
  }

  public record AuctionDeal(
      long dealId,
      String channel,
      long refId,
      String itemId,
      String itemCategory,
      String itemGrade,
      long unitPrice,
      int quantity,
      long sellerId,
      long buyerId,
      long settledAt) {}

  public record ItemBaseline(
      String baselineKey,
      int sampleCount,
      double median,
      double mad,
      double effectiveScale,
      boolean madDegenerate,
      BaselineSource source) {}

  public record ScoredAuctionAnomaly(
      long dealId,
      String channel,
      long refId,
      String itemId,
      long sellerId,
      long buyerId,
      long unitPrice,
      int quantity,
      long settledAt,
      double median,
      double mad,
      double effectiveScale,
      double madMultiple,
      double modifiedZScore,
      double priceToMedianRatio,
      boolean madDegenerate,
      BaselineSource baselineSource,
      Set<CoGraphRelation> coGraphRelations,
      long sharedAnchorAccountId,
      double riskScore) {}

  public record ScoringReport(
      int totalDealsEvaluated,
      int itemBaselinesComputed,
      int degenerateMadItems,
      int coldStartFallbackDeals,
      int lowConfidenceSkippedDeals,
      int priceOutlierCandidates,
      int normalHighPriceFilteredCount,
      List<ScoredAuctionAnomaly> anomalies,
      Map<String, ItemBaseline> itemBaselines,
      long elapsedNanos) {}

  private final Config config;

  public L116AuctionMadScorer() {
    this(Config.defaults());
  }

  public L116AuctionMadScorer(Config config) {
    this.config = config == null ? Config.defaults() : config;
  }

  public Config config() {
    return config;
  }

  public ScoringReport score(List<AuctionDeal> deals, L116AuctionCoGraphIndex coGraph) {
    long startNanos = System.nanoTime();
    if (deals == null || deals.isEmpty()) {
      return new ScoringReport(0, 0, 0, 0, 0, 0, 0, List.of(), Map.of(), System.nanoTime() - startNanos);
    }
    L116AuctionCoGraphIndex graph = coGraph == null ? L116AuctionCoGraphIndex.empty() : coGraph;
    Map<String, PriceBucket> itemBuckets = new HashMap<>();
    Map<String, PriceBucket> fallbackBuckets = new HashMap<>();
    DirectionalCounter pairCounter = new DirectionalCounter(Math.max(16, deals.size()));
    int validDeals = collectBucketsAndPairs(deals, itemBuckets, fallbackBuckets, pairCounter);

    Map<String, ItemBaseline> fallbackBaselines = new HashMap<>();
    Map<String, ItemBaseline> itemBaselines = new HashMap<>(itemBuckets.size() * 2);
    int degenerateItems = computeItemBaselines(itemBuckets, itemBaselines);

    ScoreAccumulator acc = new ScoreAccumulator();
    for (AuctionDeal deal : deals) {
      if (!isValidDeal(deal)) {
        continue;
      }
      evaluateSingleDeal(deal, itemBaselines, fallbackBuckets, fallbackBaselines, pairCounter, graph, acc);
    }
    acc.anomalies.sort(
        Comparator.comparingDouble(ScoredAuctionAnomaly::riskScore).reversed()
            .thenComparingLong(ScoredAuctionAnomaly::dealId));
    long elapsed = System.nanoTime() - startNanos;
    return new ScoringReport(
        validDeals,
        itemBaselines.size(),
        degenerateItems,
        acc.coldStartFallbackDeals,
        acc.lowConfidenceSkippedDeals,
        acc.priceOutlierCandidates,
        acc.normalHighPriceFilteredCount,
        Collections.unmodifiableList(acc.anomalies),
        Collections.unmodifiableMap(itemBaselines),
        elapsed);
  }

  public static List<AuctionDeal> loadDealsReadOnly(Connection conn, long sinceSettledAt)
      throws SQLException {
    if (conn == null) {
      return List.of();
    }
    L116LedgerReadOnlyAdapter.assertReadOnly(conn);
    if (!tableExistsReadOnly(conn, "p12_market_deal_history")) {
      return List.of();
    }
    String sql =
        "SELECT deal_id, channel, ref_id, item_id, unit_price, quantity, seller_id, buyer_id, settled_at"
            + " FROM p12_market_deal_history WHERE settled_at >= ? ORDER BY deal_id ASC";
    List<AuctionDeal> result = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, sinceSettledAt);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          result.add(
              new AuctionDeal(
                  rs.getLong(1),
                  rs.getString(2),
                  rs.getLong(3),
                  rs.getString(4),
                  UNKNOWN_TAG,
                  UNKNOWN_TAG,
                  rs.getLong(5),
                  rs.getInt(6),
                  rs.getLong(7),
                  rs.getLong(8),
                  rs.getLong(9)));
        }
      }
    }
    return result;
  }

  public static double computeDeterministicMedian(long[] sortedPrices, int length) {
    if (length <= 0) {
      return 0.0;
    }
    int mid = length >>> 1;
    if ((length & 1) == 1) {
      return sortedPrices[mid];
    }
    return sortedPrices[mid - 1] + (sortedPrices[mid] - sortedPrices[mid - 1]) / 2.0;
  }

  public static double computeDeterministicMedian(double[] sortedValues, int length) {
    if (length <= 0) {
      return 0.0;
    }
    int mid = length >>> 1;
    if ((length & 1) == 1) {
      return sortedValues[mid];
    }
    return sortedValues[mid - 1] + (sortedValues[mid] - sortedValues[mid - 1]) / 2.0;
  }

  private int collectBucketsAndPairs(
      List<AuctionDeal> deals,
      Map<String, PriceBucket> itemBuckets,
      Map<String, PriceBucket> fallbackBuckets,
      DirectionalCounter pairCounter) {
    int validDeals = 0;
    for (AuctionDeal deal : deals) {
      if (!isValidDeal(deal)) {
        continue;
      }
      validDeals++;
      PriceBucket itemBucket = itemBuckets.computeIfAbsent(deal.itemId(), k -> new PriceBucket());
      itemBucket.add(deal.unitPrice());
      addToFallbackBucket(deal, itemBucket, fallbackBuckets);
      if (deal.sellerId() > 0L && deal.buyerId() > 0L) {
        pairCounter.increment(deal.sellerId(), deal.buyerId());
      }
    }
    return validDeals;
  }

  private static void addToFallbackBucket(
      AuctionDeal deal, PriceBucket itemBucket, Map<String, PriceBucket> fallbackBuckets) {
    String rawGrade = deal.itemGrade();
    String rawCategory = deal.itemCategory();
    if (itemBucket.fallbackCached
        && rawGrade == itemBucket.lastRawGrade
        && rawCategory == itemBucket.lastRawCategory) {
      if (itemBucket.lastFallbackBucket != null) {
        itemBucket.lastFallbackBucket.add(deal.unitPrice());
      }
      return;
    }
    String fallbackKey = fallbackGroupKey(rawGrade, rawCategory);
    PriceBucket fb = fallbackKey == null
        ? null
        : fallbackBuckets.computeIfAbsent(fallbackKey, k -> new PriceBucket());
    itemBucket.lastRawGrade = rawGrade;
    itemBucket.lastRawCategory = rawCategory;
    itemBucket.lastFallbackBucket = fb;
    itemBucket.fallbackCached = true;
    if (fb != null) {
      fb.add(deal.unitPrice());
    }
  }

  private ItemBaseline getOrComputeFallbackBaseline(
      String fallbackKey,
      Map<String, PriceBucket> fallbackBuckets,
      Map<String, ItemBaseline> fallbackBaselines) {
    if (fallbackBaselines.containsKey(fallbackKey)) {
      return fallbackBaselines.get(fallbackKey);
    }
    PriceBucket bucket = fallbackBuckets.get(fallbackKey);
    ItemBaseline computed = (bucket != null && bucket.size >= config.minFallbackSamples())
        ? buildBaseline(fallbackKey, bucket, BaselineSource.CATEGORY_GRADE_FALLBACK)
        : null;
    fallbackBaselines.put(fallbackKey, computed);
    return computed;
  }

  private int computeItemBaselines(
      Map<String, PriceBucket> itemBuckets, Map<String, ItemBaseline> itemBaselines) {
    int degenerateCount = 0;
    for (Map.Entry<String, PriceBucket> entry : itemBuckets.entrySet()) {
      PriceBucket bucket = entry.getValue();
      BaselineSource source = bucket.size >= config.minItemSamples()
          ? BaselineSource.ITEM_DIRECT
          : BaselineSource.LOW_CONFIDENCE;
      ItemBaseline baseline = buildBaseline(entry.getKey(), bucket, source);
      itemBaselines.put(entry.getKey(), baseline);
      if (baseline.madDegenerate()) {
        degenerateCount++;
      }
    }
    return degenerateCount;
  }

  private ItemBaseline buildBaseline(String key, PriceBucket bucket, BaselineSource source) {
    long[] sorted = bucket.sortedCopy();
    int n = sorted.length;
    double median = computeDeterministicMedian(sorted, n);
    double[] absDeviations = new double[n];
    for (int i = 0; i < n; i++) {
      absDeviations[i] = Math.abs(sorted[i] - median);
    }
    Arrays.sort(absDeviations);
    double mad = computeDeterministicMedian(absDeviations, n);
    double floorScale = Math.max(median * config.degenerateFloorRatio(), 1.0);
    boolean degenerate = mad == 0.0;
    double effectiveScale = degenerate ? floorScale : Math.max(mad, floorScale);
    return new ItemBaseline(key, n, median, mad, effectiveScale, degenerate, source);
  }

  private void evaluateSingleDeal(
      AuctionDeal deal,
      Map<String, ItemBaseline> itemBaselines,
      Map<String, PriceBucket> fallbackBuckets,
      Map<String, ItemBaseline> fallbackBaselines,
      DirectionalCounter pairCounter,
      L116AuctionCoGraphIndex graph,
      ScoreAccumulator acc) {
    ItemBaseline baseline = resolveBaseline(deal, itemBaselines, fallbackBuckets, fallbackBaselines);
    if (baseline.source() == BaselineSource.LOW_CONFIDENCE) {
      acc.lowConfidenceSkippedDeals++;
      return;
    }
    if (baseline.source() == BaselineSource.CATEGORY_GRADE_FALLBACK) {
      acc.coldStartFallbackDeals++;
    }
    double priceDelta = deal.unitPrice() - baseline.median();
    if (priceDelta <= 0.0) {
      return;
    }
    double priceRatio = deal.unitPrice() / Math.max(baseline.median(), 1.0);
    double madMultiple = priceDelta / baseline.effectiveScale();
    double modifiedZ = MODIFIED_Z_CONSISTENCY * madMultiple;
    if (priceRatio < config.minPremiumRatio() || modifiedZ < config.modifiedZThreshold()) {
      return;
    }
    acc.priceOutlierCandidates++;
    int directionalCount = pairCounter.get(deal.sellerId(), deal.buyerId());
    CoGraphEvidence evidence = graph.verify(
        deal.sellerId(), deal.buyerId(), directionalCount, config.minRepeatedDirectionalDeals());
    if (!evidence.linked()) {
      acc.normalHighPriceFilteredCount++;
      return;
    }
    double riskScore = computeRiskScore(modifiedZ, priceRatio, evidence.relations().size());
    acc.anomalies.add(
        new ScoredAuctionAnomaly(
            deal.dealId(),
            deal.channel() == null ? "" : deal.channel(),
            deal.refId(),
            deal.itemId(),
            deal.sellerId(),
            deal.buyerId(),
            deal.unitPrice(),
            Math.max(1, deal.quantity()),
            deal.settledAt(),
            baseline.median(),
            baseline.mad(),
            baseline.effectiveScale(),
            madMultiple,
            modifiedZ,
            priceRatio,
            baseline.madDegenerate(),
            baseline.source(),
            evidence.relations(),
            evidence.anchorAccountId(),
            riskScore));
  }

  private ItemBaseline resolveBaseline(
      AuctionDeal deal,
      Map<String, ItemBaseline> itemBaselines,
      Map<String, PriceBucket> fallbackBuckets,
      Map<String, ItemBaseline> fallbackBaselines) {
    ItemBaseline direct = itemBaselines.get(deal.itemId());
    if (direct != null && direct.source() == BaselineSource.ITEM_DIRECT) {
      return direct;
    }
    String fallbackKey = fallbackGroupKey(deal.itemGrade(), deal.itemCategory());
    if (fallbackKey != null) {
      ItemBaseline fallback = getOrComputeFallbackBaseline(fallbackKey, fallbackBuckets, fallbackBaselines);
      if (fallback != null) {
        return fallback;
      }
    }
    return direct;
  }

  private static double computeRiskScore(
      double modifiedZ, double priceRatio, int relationCount) {
    double zTerm = Math.min(modifiedZ, 200.0);
    double ratioTerm = Math.min(priceRatio, 100.0) * 1.5;
    double graphTerm = relationCount * 25.0;
    return zTerm + ratioTerm + graphTerm;
  }

  private static boolean isValidDeal(AuctionDeal deal) {
    return deal != null
        && deal.itemId() != null
        && !deal.itemId().isBlank()
        && deal.unitPrice() > 0L;
  }

  private static String fallbackGroupKey(String itemGrade, String itemCategory) {
    String grade = normalizeTag(itemGrade);
    String category = normalizeTag(itemCategory);
    if (grade.isEmpty() && category.isEmpty()) {
      return null;
    }
    return grade + "|" + category;
  }

  private static String normalizeTag(String raw) {
    if (raw == null) {
      return "";
    }
    String trimmed = raw.trim();
    if (trimmed.isEmpty() || UNKNOWN_TAG.equalsIgnoreCase(trimmed)) {
      return "";
    }
    return trimmed.toUpperCase(java.util.Locale.ROOT);
  }

  private static boolean tableExistsReadOnly(Connection conn, String tableName)
      throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static final class ScoreAccumulator {
    private final List<ScoredAuctionAnomaly> anomalies = new ArrayList<>();
    private int coldStartFallbackDeals;
    private int lowConfidenceSkippedDeals;
    private int priceOutlierCandidates;
    private int normalHighPriceFilteredCount;
  }
}
