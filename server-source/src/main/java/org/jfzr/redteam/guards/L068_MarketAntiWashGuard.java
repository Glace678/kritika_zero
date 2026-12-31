// 【模块职责】零冲突反洗黑金异常价硬拦截、抗冷启动投毒截尾中位数参考价与点券汇率护栏胶囊。
// 【上游入口与下游输出】供 P12MarketAudit 与 P12CashExchange 单行接线调用，产出结构化审计记录并复用 p12_market_audit_log 落盘。
// 【线程模型与不变量】纯内存与单事务轻量计算，无后台线程或外部依赖；默认开启硬拦截且禁止静默回退为 0.0。
// 【安全修改指南】通过 python server-source/build.py 编译并运行 java -ea org.jfzr.redteam.fuzz.L068_AuctionMarketExploitFuzzTest 验证。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12MarketAudit;
import org.jfzr.feature.P12MarketAudit.AbnormalPriceBlockedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L068_MarketAntiWashGuard {
  private static final Logger LOG = LoggerFactory.getLogger(L068_MarketAntiWashGuard.class);

  public static final String WARN_PRICE_RATIO_PROP = P12MarketAudit.ABNORMAL_PRICE_RATIO_PROP;
  public static final String HARD_BLOCK_PRICE_RATIO_PROP = P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP;
  public static final String ALLOW_UNSAFE_DISABLE_PROP =
      "jfzr.p12.marketAudit.allowUnsafeDisableHardBlock";
  public static final String MIN_DISTINCT_BUYERS_PROP = "jfzr.p12.marketAudit.minDistinctBuyers";
  public static final String TRIM_FRACTION_PROP = "jfzr.p12.marketAudit.trimFraction";
  public static final String COLD_START_SOFT_CAP_PROP = "jfzr.p12.marketAudit.coldStartSoftUnitCap";
  public static final String COLD_START_HARD_CAP_PROP = "jfzr.p12.marketAudit.coldStartHardUnitCap";
  public static final String EXCHANGE_MIN_RATE_PROP = "jfzr.p12.cashExchange.minGoldPerDia";
  public static final String EXCHANGE_MAX_RATE_PROP = "jfzr.p12.cashExchange.maxGoldPerDia";
  public static final String EXCHANGE_WARN_DEV_PROP = "jfzr.p12.cashExchange.warnRateDeviationRatio";
  public static final String EXCHANGE_MAX_DEV_PROP = "jfzr.p12.cashExchange.maxRateDeviationRatio";

  public static final double DEFAULT_WARN_PRICE_RATIO = 5.0;
  public static final double DEFAULT_HARD_BLOCK_RATIO = 10.0;
  public static final int DEFAULT_MIN_DISTINCT_BUYERS = 3;
  public static final double DEFAULT_TRIM_FRACTION = 0.15;
  public static final long DEFAULT_COLD_START_SOFT_CAP = 100_000L;
  public static final long DEFAULT_COLD_START_HARD_CAP = 500_000L;
  public static final double DEFAULT_EXCHANGE_MIN_RATE = 10.0;
  public static final double DEFAULT_EXCHANGE_MAX_RATE = 100_000.0;
  public static final double DEFAULT_EXCHANGE_WARN_DEV = 2.0;
  public static final double DEFAULT_EXCHANGE_MAX_DEV = 3.0;
  public static final int HISTORY_WINDOW = 20;

  public enum Decision {
    ALLOW,
    WARN,
    BLOCK
  }

  public record GuardPolicy(
      double warnPriceRatio, double hardBlockPriceRatio, int minDistinctBuyers,
      double trimFraction, long coldStartSoftUnitCap, long coldStartHardUnitCap,
      double exchangeMinGoldPerDia, double exchangeMaxGoldPerDia,
      double exchangeWarnDeviationRatio, double exchangeMaxDeviationRatio) {

    public static GuardPolicy fromSystemProperties() {
      return new GuardPolicy(
          parseDoubleProp(WARN_PRICE_RATIO_PROP, DEFAULT_WARN_PRICE_RATIO, 1.0),
          effectiveHardBlockRatio(),
          (int) Math.min(20L, Math.max(1L, parseLongProp(MIN_DISTINCT_BUYERS_PROP, DEFAULT_MIN_DISTINCT_BUYERS))),
          Math.min(0.4, parseDoubleProp(TRIM_FRACTION_PROP, DEFAULT_TRIM_FRACTION, 0.0)),
          parseLongProp(COLD_START_SOFT_CAP_PROP, DEFAULT_COLD_START_SOFT_CAP),
          parseLongProp(COLD_START_HARD_CAP_PROP, DEFAULT_COLD_START_HARD_CAP),
          parseDoubleProp(EXCHANGE_MIN_RATE_PROP, DEFAULT_EXCHANGE_MIN_RATE, 0.0001),
          parseDoubleProp(EXCHANGE_MAX_RATE_PROP, DEFAULT_EXCHANGE_MAX_RATE, 1.0),
          parseDoubleProp(EXCHANGE_WARN_DEV_PROP, DEFAULT_EXCHANGE_WARN_DEV, 1.0),
          parseDoubleProp(EXCHANGE_MAX_DEV_PROP, DEFAULT_EXCHANGE_MAX_DEV, 1.0));
    }
  }

  public record DealSample(long unitPrice, long sellerId, long buyerId, long settledAt) {}

  public record ReferencePriceSnapshot(
      long referenceUnitPrice, long rawTrimmedMedian,
      int validSampleCount, int distinctBuyers, boolean coldStart) {}

  public record AuditRecord(
      String eventType, String channel, long refId, long sellerId, long buyerId,
      String itemId, long unitPrice, long referencePrice, double deviationRatio,
      boolean blocked, String detail, long createdAt) {

    public void persist(Connection conn) throws SQLException {
      if (conn == null) {
        return;
      }
      P12MarketAudit.recordAuditEventInTx(
          conn, eventType, channel, refId, sellerId, buyerId, itemId,
          unitPrice, referencePrice, deviationRatio, blocked, detail, createdAt);
    }
  }

  public record PriceVerdict(
      Decision decision, String reason, long unitPrice,
      ReferencePriceSnapshot reference, double deviationRatio, AuditRecord auditRecord) {}

  public record ExchangeRateVerdict(
      Decision decision, String reason, double rateGoldPerDia,
      double referenceRate, double deviationRatio, AuditRecord auditRecord) {}

  private L068_MarketAntiWashGuard() {}

  public static double effectiveHardBlockRatio() {
    String raw = System.getProperty(HARD_BLOCK_PRICE_RATIO_PROP);
    if (raw == null || raw.isBlank()) {
      return DEFAULT_HARD_BLOCK_RATIO;
    }
    try {
      double parsed = Double.parseDouble(raw.trim());
      if (!Double.isFinite(parsed)) {
        LOG.warn("[L068-guard] Non-finite hardBlockPriceRatio '{}', using {}", raw, DEFAULT_HARD_BLOCK_RATIO);
        return DEFAULT_HARD_BLOCK_RATIO;
      }
      if (parsed == 0.0) {
        if (Boolean.parseBoolean(System.getProperty(ALLOW_UNSAFE_DISABLE_PROP))) {
          return 0.0;
        }
        LOG.warn("[L068-guard] Ignoring unsafe hardBlockPriceRatio=0.0 without {}=true",
            ALLOW_UNSAFE_DISABLE_PROP);
        return DEFAULT_HARD_BLOCK_RATIO;
      }
      return parsed > 1.0 ? parsed : DEFAULT_HARD_BLOCK_RATIO;
    } catch (NumberFormatException ex) {
      LOG.warn("[L068-guard] Invalid hardBlockPriceRatio '{}', using {}", raw, DEFAULT_HARD_BLOCK_RATIO);
      return DEFAULT_HARD_BLOCK_RATIO;
    }
  }

  public static ReferencePriceSnapshot computeReferencePrice(
      List<DealSample> history, GuardPolicy policy) {
    if (history == null || history.isEmpty()) {
      return new ReferencePriceSnapshot(0L, 0L, 0, 0, true);
    }
    long[] validPrices = new long[history.size()];
    int count = 0;
    Set<Long> buyers = new HashSet<>();
    for (DealSample sample : history) {
      if (sample == null || sample.unitPrice() <= 0L) {
        continue;
      }
      validPrices[count++] = sample.unitPrice();
      if (sample.buyerId() > 0L && sample.buyerId() != sample.sellerId()) {
        buyers.add(sample.buyerId());
      }
    }
    if (count == 0) {
      return new ReferencePriceSnapshot(0L, 0L, 0, 0, true);
    }
    long[] trimmedInput = Arrays.copyOf(validPrices, count);
    long median = trimmedMedianLong(trimmedInput, policy.trimFraction());
    boolean coldStart = buyers.size() < policy.minDistinctBuyers();
    long trustedRef = coldStart ? 0L : median;
    return new ReferencePriceSnapshot(trustedRef, median, count, buyers.size(), coldStart);
  }

  public static PriceVerdict evaluateAuctionPrice(
      String channel, long refId, long sellerId, long buyerId, String itemId,
      long grossPrice, int quantity, long settledAt, boolean allowHardBlock,
      List<DealSample> history, GuardPolicy policy) {
    int safeQty = Math.max(1, quantity);
    long unitPrice = Math.max(1L, grossPrice / safeQty);
    ReferencePriceSnapshot ref = computeReferencePrice(history, policy);
    if (ref.coldStart()) {
      return evaluateColdStart(channel, refId, sellerId, buyerId, itemId, unitPrice, settledAt,
          allowHardBlock, ref, policy);
    }
    long refPrice = ref.referenceUnitPrice();
    double ratio = symmetricRatio(unitPrice, refPrice);
    if (allowHardBlock && policy.hardBlockPriceRatio() > 0.0 && ratio >= policy.hardBlockPriceRatio()) {
      String detail = "hard-blocked abnormal price ratio=" + round2(ratio) + " median=" + refPrice;
      AuditRecord rec = new AuditRecord("ABNORMAL_PRICE", channel, refId, sellerId, buyerId, itemId,
          unitPrice, refPrice, ratio, true, detail, settledAt);
      return new PriceVerdict(Decision.BLOCK, "ABNORMAL_PRICE_HARD_BLOCK", unitPrice, ref, ratio, rec);
    }
    if (policy.warnPriceRatio() > 0.0 && ratio >= policy.warnPriceRatio()) {
      String detail = "abnormal price warning ratio=" + round2(ratio) + " median=" + refPrice;
      AuditRecord rec = new AuditRecord("ABNORMAL_PRICE", channel, refId, sellerId, buyerId, itemId,
          unitPrice, refPrice, ratio, false, detail, settledAt);
      return new PriceVerdict(Decision.WARN, "ABNORMAL_PRICE_WARN", unitPrice, ref, ratio, rec);
    }
    return new PriceVerdict(Decision.ALLOW, "OK", unitPrice, ref, ratio, null);
  }

  private static PriceVerdict evaluateColdStart(
      String channel, long refId, long sellerId, long buyerId, String itemId,
      long unitPrice, long settledAt, boolean allowHardBlock,
      ReferencePriceSnapshot ref, GuardPolicy policy) {
    long hardCap = Math.max(policy.coldStartSoftUnitCap(), policy.coldStartHardUnitCap());
    double hardRatio = (double) unitPrice / Math.max(1L, hardCap);
    if (allowHardBlock && policy.hardBlockPriceRatio() > 0.0 && unitPrice >= hardCap) {
      String detail = "cold-start hard unit cap exceeded: unit=" + unitPrice + " cap=" + hardCap
          + " distinctBuyers=" + ref.distinctBuyers();
      AuditRecord rec = new AuditRecord("COLD_START_PRICE_CAP", channel, refId, sellerId, buyerId,
          itemId, unitPrice, hardCap, hardRatio, true, detail, settledAt);
      return new PriceVerdict(Decision.BLOCK, "COLD_START_HARD_CAP", unitPrice, ref, hardRatio, rec);
    }
    if (unitPrice >= policy.coldStartSoftUnitCap()) {
      double softRatio = (double) unitPrice / Math.max(1L, policy.coldStartSoftUnitCap());
      String detail = "cold-start soft unit cap exceeded: unit=" + unitPrice + " softCap="
          + policy.coldStartSoftUnitCap() + " distinctBuyers=" + ref.distinctBuyers();
      AuditRecord rec = new AuditRecord("COLD_START_PRICE_CAP", channel, refId, sellerId, buyerId,
          itemId, unitPrice, policy.coldStartSoftUnitCap(), softRatio, false, detail, settledAt);
      return new PriceVerdict(Decision.WARN, "COLD_START_SOFT_CAP", unitPrice, ref, softRatio, rec);
    }
    return new PriceVerdict(Decision.ALLOW, "COLD_START_OK", unitPrice, ref, 1.0, null);
  }

  public static ExchangeRateVerdict evaluateCashExchangeRate(
      String channel, long orderId, long sellerId, long buyerId, long goldAmount, long diaAmount,
      List<Double> recentRates, long nowMillis, GuardPolicy policy) {
    if (goldAmount <= 0L || diaAmount <= 0L) {
      AuditRecord rec = new AuditRecord("ABNORMAL_EXCHANGE_RATE", channel, orderId, sellerId, buyerId,
          "GOLD_DIA_EXCHANGE", 0L, 0L, 0.0, true, "non-positive gold or dia amount", nowMillis);
      return new ExchangeRateVerdict(Decision.BLOCK, "INVALID_AMOUNT", 0.0, 0.0, 0.0, rec);
    }
    double rate = (double) goldAmount / (double) diaAmount;
    long scaledRate = Math.round(rate * 1000.0);
    if (!Double.isFinite(rate)
        || rate < policy.exchangeMinGoldPerDia()
        || rate > policy.exchangeMaxGoldPerDia()) {
      double bound = rate < policy.exchangeMinGoldPerDia()
          ? policy.exchangeMinGoldPerDia() : policy.exchangeMaxGoldPerDia();
      double dev = symmetricRatio(rate, bound);
      String detail = "exchange rate out of safe band: rate=" + round2(rate)
          + " band=[" + policy.exchangeMinGoldPerDia() + "," + policy.exchangeMaxGoldPerDia() + "]";
      AuditRecord rec = new AuditRecord("ABNORMAL_EXCHANGE_RATE", channel, orderId, sellerId, buyerId,
          "GOLD_DIA_EXCHANGE", scaledRate, Math.round(bound * 1000.0), dev, true, detail, nowMillis);
      return new ExchangeRateVerdict(Decision.BLOCK, "EXCHANGE_RATE_OUT_OF_BAND", rate, bound, dev, rec);
    }
    double refRate = computeMedianExchangeRate(recentRates, policy);
    if (refRate <= 0.0) {
      return new ExchangeRateVerdict(Decision.ALLOW, "EXCHANGE_BAND_OK", rate, 0.0, 1.0, null);
    }
    return evaluateExchangeDeviation(channel, orderId, sellerId, buyerId, rate, refRate, nowMillis, policy);
  }

  private static ExchangeRateVerdict evaluateExchangeDeviation(
      String channel, long orderId, long sellerId, long buyerId,
      double rate, double refRate, long nowMillis, GuardPolicy policy) {
    double dev = symmetricRatio(rate, refRate);
    long scaledRate = Math.round(rate * 1000.0);
    long scaledRef = Math.round(refRate * 1000.0);
    if (dev >= policy.exchangeMaxDeviationRatio()) {
      String detail = "exchange rate deviation blocked: rate=" + round2(rate)
          + " ref=" + round2(refRate) + " ratio=" + round2(dev);
      AuditRecord rec = new AuditRecord("ABNORMAL_EXCHANGE_RATE", channel, orderId, sellerId, buyerId,
          "GOLD_DIA_EXCHANGE", scaledRate, scaledRef, dev, true, detail, nowMillis);
      return new ExchangeRateVerdict(Decision.BLOCK, "EXCHANGE_RATE_DEVIATION_BLOCK", rate, refRate, dev, rec);
    }
    if (dev >= policy.exchangeWarnDeviationRatio()) {
      String detail = "exchange rate deviation warning: rate=" + round2(rate)
          + " ref=" + round2(refRate) + " ratio=" + round2(dev);
      AuditRecord rec = new AuditRecord("ABNORMAL_EXCHANGE_RATE", channel, orderId, sellerId, buyerId,
          "GOLD_DIA_EXCHANGE", scaledRate, scaledRef, dev, false, detail, nowMillis);
      return new ExchangeRateVerdict(Decision.WARN, "EXCHANGE_RATE_DEVIATION_WARN", rate, refRate, dev, rec);
    }
    return new ExchangeRateVerdict(Decision.ALLOW, "EXCHANGE_OK", rate, refRate, dev, null);
  }

  public static double computeMedianExchangeRate(List<Double> recentRates, GuardPolicy policy) {
    if (recentRates == null || recentRates.size() < policy.minDistinctBuyers()) {
      return 0.0;
    }
    double[] valid = new double[recentRates.size()];
    int count = 0;
    for (Double rate : recentRates) {
      if (rate != null && Double.isFinite(rate) && rate > 0.0) {
        valid[count++] = rate;
      }
    }
    if (count < policy.minDistinctBuyers()) {
      return 0.0;
    }
    return trimmedMedianDouble(Arrays.copyOf(valid, count), policy.trimFraction());
  }

  public static void enforceAuctionDealPrice(
      Connection conn, String channel, long refId, long sellerId, long buyerId,
      String itemId, long grossPrice, int quantity, long settledAt, boolean allowHardBlock)
      throws SQLException {
    if (conn == null || itemId == null || itemId.isBlank() || grossPrice <= 0L) {
      return;
    }
    P12MarketAudit.ensureAuditSchema(conn);
    List<DealSample> history = queryRecentDeals(conn, itemId);
    GuardPolicy policy = GuardPolicy.fromSystemProperties();
    PriceVerdict verdict = evaluateAuctionPrice(
        channel, refId, sellerId, buyerId, itemId, grossPrice, quantity,
        settledAt, allowHardBlock, history, policy);
    if (verdict.decision() == Decision.BLOCK) {
      LOG.warn("[L068-guard] event={} channel={} refId={} item={} unit={} ratio={}",
          verdict.reason(), channel, refId, itemId, verdict.unitPrice(), verdict.deviationRatio());
      if (conn.getAutoCommit() && verdict.auditRecord() != null) {
        verdict.auditRecord().persist(conn);
      }
      throw new AbnormalPriceBlockedException(
          channel, refId, sellerId, buyerId, itemId, verdict.unitPrice(),
          verdict.reference().referenceUnitPrice(), verdict.deviationRatio());
    }
    if (verdict.decision() == Decision.WARN && verdict.auditRecord() != null) {
      verdict.auditRecord().persist(conn);
    }
    insertDealHistory(conn, channel, refId, itemId, verdict.unitPrice(),
        Math.max(1, quantity), sellerId, buyerId, settledAt);
  }

  public static ExchangeRateVerdict enforceCashExchangeRate(
      Connection conn, String channel, long orderId, long sellerId, long buyerId,
      long goldAmount, long diaAmount, long nowMillis) throws SQLException {
    List<Double> recentRates = conn == null ? List.of() : queryRecentExchangeRates(conn);
    GuardPolicy policy = GuardPolicy.fromSystemProperties();
    ExchangeRateVerdict verdict = evaluateCashExchangeRate(
        channel, orderId, sellerId, buyerId, goldAmount, diaAmount, recentRates, nowMillis, policy);
    if (verdict.decision() == Decision.BLOCK) {
      LOG.warn("[L068-guard] event={} channel={} orderId={} rate={} ratio={}",
          verdict.reason(), channel, orderId, verdict.rateGoldPerDia(), verdict.deviationRatio());
      if (conn != null && conn.getAutoCommit() && verdict.auditRecord() != null) {
        verdict.auditRecord().persist(conn);
      }
      throw new BusinessRejectionException("Abnormal cash exchange rate blocked: " + verdict.reason());
    }
    if (conn != null && verdict.decision() == Decision.WARN && verdict.auditRecord() != null) {
      verdict.auditRecord().persist(conn);
    }
    return verdict;
  }

  private static List<DealSample> queryRecentDeals(Connection conn, String itemId) throws SQLException {
    String sql = "SELECT unit_price, seller_id, buyer_id, settled_at FROM p12_market_deal_history"
        + " WHERE item_id = ? ORDER BY deal_id DESC LIMIT " + HISTORY_WINDOW;
    List<DealSample> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(new DealSample(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)));
        }
      }
    }
    return rows;
  }

  private static List<Double> queryRecentExchangeRates(Connection conn) throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_cash_exchange_order")) {
      return List.of();
    }
    String sql = "SELECT exchange_rate FROM p12_cash_exchange_order"
        + " WHERE status = 'MATCHED' AND exchange_rate > 0 ORDER BY order_id DESC LIMIT " + HISTORY_WINDOW;
    List<Double> rates = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        rates.add(rs.getDouble(1));
      }
    }
    return rates;
  }

  private static void insertDealHistory(
      Connection conn, String channel, long refId, String itemId, long unitPrice,
      int quantity, long sellerId, long buyerId, long settledAt) throws SQLException {
    String sql = "INSERT INTO p12_market_deal_history(channel,ref_id,item_id,unit_price,quantity,"
        + "seller_id,buyer_id,settled_at) VALUES(?,?,?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, channel);
      ps.setLong(2, refId);
      ps.setString(3, itemId);
      ps.setLong(4, unitPrice);
      ps.setInt(5, quantity);
      ps.setLong(6, sellerId);
      ps.setLong(7, buyerId);
      ps.setLong(8, settledAt);
      ps.executeUpdate();
    }
  }

  private static long trimmedMedianLong(long[] values, double trimFraction) {
    Arrays.sort(values);
    int n = values.length;
    int trim = computeTrimCount(n, trimFraction);
    int len = n - 2 * trim;
    int mid = trim + len / 2;
    if ((len & 1) == 1) {
      return values[mid];
    }
    long a = values[mid - 1];
    long b = values[mid];
    return (a / 2L) + (b / 2L) + (((a % 2L) + (b % 2L)) / 2L);
  }

  private static double trimmedMedianDouble(double[] values, double trimFraction) {
    Arrays.sort(values);
    int n = values.length;
    int trim = computeTrimCount(n, trimFraction);
    int len = n - 2 * trim;
    int mid = trim + len / 2;
    if ((len & 1) == 1) {
      return values[mid];
    }
    return (values[mid - 1] + values[mid]) * 0.5;
  }

  private static int computeTrimCount(int n, double trimFraction) {
    if (n < 3) {
      return 0;
    }
    double clamped = Math.max(0.0, Math.min(0.4, trimFraction));
    int trim = Math.max(1, (int) Math.floor(n * clamped));
    return trim * 2 >= n ? (n - 1) / 2 : trim;
  }

  private static double symmetricRatio(double a, double b) {
    if (a <= 0.0 || b <= 0.0) {
      return 0.0;
    }
    return Math.max(a / b, b / a);
  }

  private static double round2(double value) {
    return Math.round(value * 100.0) / 100.0;
  }

  private static double parseDoubleProp(String prop, double fallback, double minExclusive) {
    String raw = System.getProperty(prop);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      double parsed = Double.parseDouble(raw.trim());
      return Double.isFinite(parsed) && parsed > minExclusive ? parsed : fallback;
    } catch (NumberFormatException ex) {
      LOG.warn("[L068-guard] Invalid property {}='{}', using {}", prop, raw, fallback);
      return fallback;
    }
  }

  private static long parseLongProp(String prop, long fallback) {
    String raw = System.getProperty(prop);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      long parsed = Long.parseLong(raw.trim());
      return parsed > 0L ? parsed : fallback;
    } catch (NumberFormatException ex) {
      LOG.warn("[L068-guard] Invalid property {}='{}', using {}", prop, raw, fallback);
      return fallback;
    }
  }
}
