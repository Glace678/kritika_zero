// 【模块职责】拍卖行反洗金防御胶囊：抗投毒中位数参考价、冷启动目录/品质锚点、跨账号集中度识别与 FairPlay 风险回报。
// 【上下游】次日由 P12MarketAudit.auditAuctionDealPrice 与 AuctionMarket.settleLegacyBuy 1 行挂载；输出 Signal 至 FairPlayRiskRegistry。
// 【线程模型与不变量】所有状态均受锁保护且有界淘汰；被拦截成交绝不写入历史价格窗口，默认开启硬拦截。
// 【安全修改指南】改后运行 server-source/build.py、P12MarketAuditAntiWashRegression 与 GoldFarmStudioSimulationTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.fairplay.Signal;
import org.jfzr.feature.P12MarketAudit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L091_AuctionWashTradeGuard {
  private static final Logger LOG = LoggerFactory.getLogger(L091_AuctionWashTradeGuard.class);

  public static final String WARN_PRICE_RATIO_PROP = "jfzr.l091.warnPriceRatio";
  public static final String HARD_BLOCK_PRICE_RATIO_PROP = "jfzr.l091.hardBlockPriceRatio";
  public static final String MIN_WASH_BLOCK_GOLD_PROP = "jfzr.l091.minWashBlockGold";
  public static final double DEFAULT_WARN_PRICE_RATIO = 5.0;
  public static final double DEFAULT_HARD_BLOCK_PRICE_RATIO = 15.0;
  public static final long DEFAULT_MIN_WASH_BLOCK_GOLD = 5_000L;
  public static final int MEDIAN_WINDOW_SIZE = 20;

  private static final long CONCENTRATION_WINDOW_MS = 10L * 60L * 1000L;
  private static final int MAX_TRACKED_EVENTS = 4096;
  private static final int CONCENTRATION_ESCALATE_HITS = 3;
  private static final int WARN_SIGNAL_WEIGHT = 35;
  private static final int HARD_BLOCK_SIGNAL_WEIGHT = 100;
  private static final int SYNC_AUDIT_BUSY_TIMEOUT_MS = 50;
  private static final int FLUSH_AUDIT_BUSY_TIMEOUT_MS = 300;
  private static final int MAX_PENDING_AUDITS = 1024;
  private static final int MAX_AUDIT_RETRIES = 25;
  private static final long AUDIT_RETRY_DELAY_MS = 20L;

  public enum Verdict { ALLOW, WARN, HARD_BLOCK }

  public record ItemAnchorHint(String grade, int enhanceLevel, long catalogBasePrice) {
    public static final ItemAnchorHint NONE = new ItemAnchorHint("", 0, 0L);
  }

  public record CollusionContext(
      String sellerIp, String buyerIp, String sellerDeviceId, String buyerDeviceId,
      String sellerStudioTag, String buyerStudioTag, long listingToBuyMs) {
    public static final CollusionContext NONE = new CollusionContext("", "", "", "", "", "", -1L);

    public boolean hasCollusionSignal() {
      boolean linked = sameNonBlank(sellerIp, buyerIp)
          || sameNonBlank(sellerDeviceId, buyerDeviceId)
          || sameNonBlank(sellerStudioTag, buyerStudioTag);
      return linked && (listingToBuyMs < 0L || listingToBuyMs <= 10_000L);
    }

    private static boolean sameNonBlank(String a, String b) {
      return a != null && b != null && !a.isBlank() && a.trim().equalsIgnoreCase(b.trim());
    }
  }

  public record BlockedAuditRecord(
      String channel, long refId, long sellerId, long buyerId, String itemId,
      long unitPrice, long referencePrice, double deviationRatio, String reason, long settledAt) {}

  private record PendingAudit(String jdbcUrl, BlockedAuditRecord record, int attempts) {}

  public record Evaluation(
      Verdict verdict, long unitPrice, long referencePrice, double deviationRatio,
      double concentrationScore, String reason, Signal sellerSignal, Signal buyerSignal) {
    public boolean blocked() {
      return verdict == Verdict.HARD_BLOCK;
    }
  }

  public record FairPlayOutcome(
      FairPlayEnforcementEngine.Decision sellerDecision,
      FairPlayEnforcementEngine.Decision buyerDecision) {}

  private record SuspiciousEvent(
      long timestampMs, long sellerId, long buyerId, String itemId, double ratio) {}

  private static final Object TRACKER_LOCK = new Object();
  private static final Deque<SuspiciousEvent> SUSPICIOUS_WINDOW = new ArrayDeque<>();
  private static final Object AUDIT_QUEUE_LOCK = new Object();
  private static final Object AUDIT_FLUSH_LOCK = new Object();
  private static final Deque<PendingAudit> PENDING_AUDITS = new ArrayDeque<>();
  private static volatile Consumer<BlockedAuditRecord> blockedAuditCallback;
  private static final ScheduledExecutorService AUDIT_FLUSHER =
      Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "l091-audit-flusher");
        t.setDaemon(true);
        return t;
      });

  private L091_AuctionWashTradeGuard() {}

  public static void clearConcentrationState() {
    synchronized (TRACKER_LOCK) {
      SUSPICIOUS_WINDOW.clear();
    }
  }

  public static void setBlockedAuditCallback(Consumer<BlockedAuditRecord> callback) {
    blockedAuditCallback = callback;
  }

  public static long minWashBlockGold() {
    String raw = System.getProperty(MIN_WASH_BLOCK_GOLD_PROP);
    if (raw == null || raw.isBlank()) {
      return DEFAULT_MIN_WASH_BLOCK_GOLD;
    }
    try {
      long parsed = Long.parseLong(raw.trim());
      return parsed >= 0L ? parsed : DEFAULT_MIN_WASH_BLOCK_GOLD;
    } catch (NumberFormatException ignored) {
      return DEFAULT_MIN_WASH_BLOCK_GOLD;
    }
  }

  public static double warnPriceRatio() {
    return parsePositiveDouble(WARN_PRICE_RATIO_PROP, DEFAULT_WARN_PRICE_RATIO);
  }

  public static double hardBlockPriceRatio() {
    return parsePositiveDouble(HARD_BLOCK_PRICE_RATIO_PROP, DEFAULT_HARD_BLOCK_PRICE_RATIO);
  }

  private static double parsePositiveDouble(String prop, double fallback) {
    String raw = System.getProperty(prop);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      double parsed = Double.parseDouble(raw.trim());
      return Double.isFinite(parsed) && parsed > 0.0 ? parsed : fallback;
    } catch (NumberFormatException ignored) {
      return fallback;
    }
  }

  /** 次日 1 行接入 P12MarketAudit.auditAuctionDealPrice 的即插即用入口。 */
  public static Evaluation guardAuctionDeal(
      Connection conn, String channel, long refId, long sellerId, long buyerId,
      String itemId, long grossPrice, int quantity, long settledAt, boolean allowHardBlock)
      throws SQLException {
    return guardAuctionDeal(
        conn, channel, refId, sellerId, buyerId, itemId, grossPrice, quantity,
        settledAt, allowHardBlock, ItemAnchorHint.NONE);
  }

  public static Evaluation guardAuctionDeal(
      Connection conn, String channel, long refId, long sellerId, long buyerId,
      String itemId, long grossPrice, int quantity, long settledAt, boolean allowHardBlock,
      ItemAnchorHint hint) throws SQLException {
    return guardAuctionDeal(
        conn, channel, refId, sellerId, buyerId, itemId, grossPrice, quantity,
        settledAt, allowHardBlock, hint, CollusionContext.NONE);
  }

  public static Evaluation guardAuctionDeal(
      Connection conn, String channel, long refId, long sellerId, long buyerId,
      String itemId, long grossPrice, int quantity, long settledAt, boolean allowHardBlock,
      ItemAnchorHint hint, CollusionContext collusion) throws SQLException {
    if (conn == null || itemId == null || itemId.isBlank() || grossPrice <= 0L) {
      return new Evaluation(Verdict.ALLOW, 0L, 0L, 1.0, 0.0, "skipped", Signal.OK, Signal.OK);
    }
    int safeQty = Math.max(1, quantity);
    long unitPrice = Math.max(1L, grossPrice / safeQty);
    Evaluation eval = evaluate(
        conn, channel, refId, sellerId, buyerId, itemId, unitPrice, settledAt,
        allowHardBlock, hint, collusion);
    if (eval.blocked()) {
      handleBlockedDeal(conn, channel, refId, sellerId, buyerId, itemId, settledAt, eval);
      throw new P12MarketAudit.AbnormalPriceBlockedException(
          channel, refId, sellerId, buyerId, itemId,
          eval.unitPrice(), eval.referencePrice(), eval.deviationRatio());
    }
    if (eval.verdict() == Verdict.WARN) {
      LOG.warn("[l091-guard] event=ABNORMAL_PRICE_WARN channel={} refId={} item={} unit={} ref={} ratio={}",
          channel, refId, itemId, eval.unitPrice(), eval.referencePrice(), eval.deviationRatio());
      P12MarketAudit.recordAuditEventInTx(
          conn, "ABNORMAL_PRICE", channel, refId, sellerId, buyerId, itemId,
          eval.unitPrice(), eval.referencePrice(), eval.deviationRatio(), false, eval.reason(), settledAt);
    } else if (computeDownwardRatio(unitPrice, eval.referencePrice()) < warnPriceRatio()) {
      P12MarketAudit.ensureAuditSchema(conn);
      recordAcceptedDealHistory(conn, channel, refId, itemId, unitPrice, safeQty, sellerId, buyerId, settledAt);
    } else {
      LOG.info("[l091-guard] event=LOW_PRICE_FIRESALE_ALLOW channel={} refId={} item={} unit={} ref={}",
          channel, refId, itemId, eval.unitPrice(), eval.referencePrice());
    }
    return eval;
  }

  /** 次日 1 行接入 AuctionMarket.settleLegacyBuy 的即插即用入口，同步封堵同账号与溢价洗金。 */
  public static Evaluation guardLegacyTrade(
      Connection conn, long oid, long sellerId, long buyerId,
      String itemId, long unitPrice, int quantity, long settledAt) throws SQLException {
    if (conn != null && P12MarketAudit.isSameAccount(conn, sellerId, buyerId)) {
      P12MarketAudit.logSameAccountBlocked(conn, "AUCTION_LEGACY", sellerId, buyerId, oid);
      throw new P12MarketAudit.SameAccountTradeException("AUCTION_LEGACY", oid, sellerId, buyerId);
    }
    int safeQty = Math.max(1, quantity);
    long grossPrice = Math.multiplyExact(Math.max(1L, unitPrice), (long) safeQty);
    return guardAuctionDeal(
        conn, "AUCTION_LEGACY", oid, sellerId, buyerId, itemId, grossPrice, safeQty,
        settledAt, true, ItemAnchorHint.NONE);
  }

  public static Evaluation evaluate(
      Connection conn, String channel, long refId, long sellerId, long buyerId,
      String itemId, long unitPrice, long settledAt, boolean allowHardBlock, ItemAnchorHint hint)
      throws SQLException {
    return evaluate(
        conn, channel, refId, sellerId, buyerId, itemId, unitPrice, settledAt,
        allowHardBlock, hint, CollusionContext.NONE);
  }

  public static Evaluation evaluate(
      Connection conn, String channel, long refId, long sellerId, long buyerId,
      String itemId, long unitPrice, long settledAt, boolean allowHardBlock, ItemAnchorHint hint,
      CollusionContext collusion) throws SQLException {
    ItemAnchorHint resolvedHint = resolveItemHint(conn, refId, itemId, hint);
    long referencePrice = resolveReferencePrice(conn, itemId, resolvedHint);
    double upwardRatio = computeUpwardRatio(unitPrice, referencePrice);
    double downwardRatio = computeDownwardRatio(unitPrice, referencePrice);
    double warnRatio = warnPriceRatio();
    double blockRatio = hardBlockPriceRatio();
    double concentration = 0.0;
    if (upwardRatio >= warnRatio) {
      concentration = recordAndScoreConcentration(
          normalizeEpochMs(settledAt), sellerId, buyerId, itemId, upwardRatio);
    }
    return buildEvaluation(
        unitPrice, referencePrice, upwardRatio, downwardRatio, concentration,
        warnRatio, blockRatio, allowHardBlock, collusion);
  }

  private static Evaluation buildEvaluation(
      long unitPrice, long referencePrice, double upwardRatio, double downwardRatio,
      double concentration, double warnRatio, double blockRatio, boolean allowHardBlock,
      CollusionContext collusion) {
    long minGold = minWashBlockGold();
    if (allowHardBlock && upwardRatio >= blockRatio && unitPrice >= minGold) {
      Signal sig = new Signal(
          Signal.Kind.CURRENCY, HARD_BLOCK_SIGNAL_WEIGHT, unitPrice, referencePrice * blockRatio, true);
      return new Evaluation(
          Verdict.HARD_BLOCK, unitPrice, referencePrice, upwardRatio, concentration,
          "hard-blocked by L091 upward median/catalog price ceiling", sig, sig);
    }
    if (allowHardBlock && upwardRatio >= warnRatio && concentration >= 1.0 && unitPrice >= minGold) {
      Signal sig = new Signal(
          Signal.Kind.CURRENCY, HARD_BLOCK_SIGNAL_WEIGHT, unitPrice, referencePrice * warnRatio, true);
      return new Evaluation(
          Verdict.HARD_BLOCK, unitPrice, referencePrice, upwardRatio, concentration,
          "hard-blocked by L091 cross-account wash-trade concentration", sig, sig);
    }
    if (upwardRatio >= warnRatio) {
      Signal sig = new Signal(
          Signal.Kind.CURRENCY, WARN_SIGNAL_WEIGHT, unitPrice, referencePrice * warnRatio, false);
      return new Evaluation(
          Verdict.WARN, unitPrice, referencePrice, upwardRatio, concentration,
          "upward price deviation exceeded L091 warning threshold", sig, sig);
    }
    if (downwardRatio >= blockRatio && collusion != null && collusion.hasCollusionSignal()) {
      Signal sig = new Signal(
          Signal.Kind.CURRENCY, WARN_SIGNAL_WEIGHT, downwardRatio, blockRatio, false);
      return new Evaluation(
          Verdict.WARN, unitPrice, referencePrice, upwardRatio, concentration,
          "low-price dump snipe collusion alert", sig, sig);
    }
    return new Evaluation(
        Verdict.ALLOW, unitPrice, referencePrice, upwardRatio, concentration,
        "within normal price corridor", Signal.OK, Signal.OK);
  }

  /** 将防御胶囊产出的 Signal 回报至 FairPlayRiskRegistry，供执法引擎累计买卖双方风险分。 */
  public static FairPlayOutcome reportToFairPlay(
      Database db, Evaluation evaluation, long sellerId, String sellerAccount,
      long buyerId, String buyerAccount, long nowMs) {
    if (db == null || evaluation == null) {
      return new FairPlayOutcome(null, null);
    }
    long ts = normalizeEpochMs(nowMs);
    FairPlayEnforcementEngine.Policy policy = FairPlayEnforcementEngine.Policy.standard();
    FairPlayEnforcementEngine.Decision sellerDecision = null;
    FairPlayEnforcementEngine.Decision buyerDecision = null;
    if (sellerId > 0L) {
      sellerDecision = FairPlayRiskRegistry.engineFor(db, sellerAccount, sellerId, policy)
          .assessMonotonic(sellerId, ts, evaluation.sellerSignal());
    }
    if (buyerId > 0L) {
      buyerDecision = FairPlayRiskRegistry.engineFor(db, buyerAccount, buyerId, policy)
          .assessMonotonic(buyerId, ts, evaluation.buyerSignal());
    }
    return new FairPlayOutcome(sellerDecision, buyerDecision);
  }

  private static void handleBlockedDeal(
      Connection conn, String channel, long refId, long sellerId, long buyerId,
      String itemId, long settledAt, Evaluation eval) throws SQLException {
    LOG.warn(
        "[l091-guard] event=WASH_TRADE_BLOCK channel={} refId={} seller={} buyer={} item={} unit={} ref={} ratio={} conc={}",
        channel, refId, sellerId, buyerId, itemId,
        eval.unitPrice(), eval.referencePrice(), eval.deviationRatio(), eval.concentrationScore());
    BlockedAuditRecord record = new BlockedAuditRecord(
        channel, refId, sellerId, buyerId, itemId, eval.unitPrice(),
        eval.referencePrice(), eval.deviationRatio(), eval.reason(), settledAt);
    notifyAuditCallback(record);
    if (conn.getAutoCommit()) {
      P12MarketAudit.recordAuditEventInTx(
          conn, "ABNORMAL_PRICE", channel, refId, sellerId, buyerId, itemId,
          eval.unitPrice(), eval.referencePrice(), eval.deviationRatio(), true, eval.reason(), settledAt);
      return;
    }
    persistBlockedAuditOutOfTx(conn, record);
  }

  private static void notifyAuditCallback(BlockedAuditRecord record) {
    Consumer<BlockedAuditRecord> callback = blockedAuditCallback;
    if (callback == null) {
      return;
    }
    try {
      callback.accept(record);
    } catch (RuntimeException failure) {
      LOG.warn("[l091-guard] blocked audit callback failed refId={}: {}", record.refId(), failure.getMessage());
    }
  }

  private static void persistBlockedAuditOutOfTx(Connection conn, BlockedAuditRecord record) {
    String url = extractFileSqliteUrl(conn);
    if (url == null) {
      logAuditFallback("non-file-sqlite", record);
      return;
    }
    if (writeAuditOnIndependentConn(url, record, SYNC_AUDIT_BUSY_TIMEOUT_MS)) {
      return;
    }
    enqueueDeferredAudit(url, record);
  }

  private static String extractFileSqliteUrl(Connection conn) {
    try {
      String url = conn.getMetaData().getURL();
      if (url == null || !url.startsWith("jdbc:sqlite:") || url.contains(":memory:")) {
        return null;
      }
      return url;
    } catch (SQLException failure) {
      LOG.warn("[l091-guard] failed to inspect jdbc url for out-of-tx audit: {}", failure.getMessage());
      return null;
    }
  }

  private static boolean writeAuditOnIndependentConn(String url, BlockedAuditRecord r, int timeoutMs) {
    Properties props = new Properties();
    props.setProperty("busy_timeout", Integer.toString(timeoutMs));
    try (Connection auditConn = DriverManager.getConnection(url, props)) {
      auditConn.setAutoCommit(true);
      P12MarketAudit.recordAuditEventInTx(
          auditConn, "ABNORMAL_PRICE", r.channel(), r.refId(), r.sellerId(), r.buyerId(),
          r.itemId(), r.unitPrice(), r.referencePrice(), r.deviationRatio(), true, r.reason(), r.settledAt());
      return true;
    } catch (SQLException failure) {
      LOG.debug("[l091-guard] out-of-tx audit write deferred refId={}: {}", r.refId(), failure.getMessage());
      return false;
    }
  }

  private static void enqueueDeferredAudit(String url, BlockedAuditRecord record) {
    synchronized (AUDIT_QUEUE_LOCK) {
      if (PENDING_AUDITS.size() >= MAX_PENDING_AUDITS) {
        PendingAudit dropped = PENDING_AUDITS.removeFirst();
        logAuditFallback("queue-overflow", dropped.record());
      }
      PENDING_AUDITS.addLast(new PendingAudit(url, record, 1));
    }
    AUDIT_FLUSHER.schedule(L091_AuctionWashTradeGuard::flushPendingAudits, AUDIT_RETRY_DELAY_MS, TimeUnit.MILLISECONDS);
  }

  public static int flushPendingAudits() {
    synchronized (AUDIT_FLUSH_LOCK) {
      List<PendingAudit> batch = drainPendingQueue();
      if (batch.isEmpty()) {
        return 0;
      }
      int flushed = 0;
      List<PendingAudit> retry = new ArrayList<>();
      for (PendingAudit item : batch) {
        if (writeAuditOnIndependentConn(item.jdbcUrl(), item.record(), FLUSH_AUDIT_BUSY_TIMEOUT_MS)) {
          flushed++;
        } else if (item.attempts() < MAX_AUDIT_RETRIES) {
          retry.add(new PendingAudit(item.jdbcUrl(), item.record(), item.attempts() + 1));
        } else {
          logAuditFallback("max-retries-exceeded", item.record());
        }
      }
      requeueRetries(retry);
      return flushed;
    }
  }

  private static List<PendingAudit> drainPendingQueue() {
    synchronized (AUDIT_QUEUE_LOCK) {
      if (PENDING_AUDITS.isEmpty()) {
        return List.of();
      }
      List<PendingAudit> batch = new ArrayList<>(PENDING_AUDITS);
      PENDING_AUDITS.clear();
      return batch;
    }
  }

  private static void requeueRetries(List<PendingAudit> retry) {
    if (retry.isEmpty()) {
      return;
    }
    synchronized (AUDIT_QUEUE_LOCK) {
      for (PendingAudit item : retry) {
        if (PENDING_AUDITS.size() < MAX_PENDING_AUDITS) {
          PENDING_AUDITS.addLast(item);
        }
      }
    }
    AUDIT_FLUSHER.schedule(L091_AuctionWashTradeGuard::flushPendingAudits, AUDIT_RETRY_DELAY_MS, TimeUnit.MILLISECONDS);
  }

  private static void logAuditFallback(String cause, BlockedAuditRecord r) {
    LOG.error(
        "[l091-guard] event=AUDIT_PERSIST_FALLBACK cause={} channel={} refId={} seller={} buyer={} item={} unit={} ref={} ratio={}",
        cause, r.channel(), r.refId(), r.sellerId(), r.buyerId(),
        r.itemId(), r.unitPrice(), r.referencePrice(), r.deviationRatio());
  }

  public static long queryMedianDealPrice(Connection conn, String itemId) throws SQLException {
    if (conn == null || itemId == null || itemId.isBlank()
        || !TradeModels.tableExists(conn, "p12_market_deal_history")) {
      return 0L;
    }
    String sql = "SELECT unit_price FROM p12_market_deal_history WHERE item_id = ?"
        + " ORDER BY deal_id DESC LIMIT " + MEDIAN_WINDOW_SIZE;
    List<Long> samples = new ArrayList<>(MEDIAN_WINDOW_SIZE);
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          long price = rs.getLong(1);
          if (price > 0L) {
            samples.add(price);
          }
        }
      }
    }
    return computeMedian(samples);
  }

  public static long computeMedian(List<Long> values) {
    if (values == null || values.isEmpty()) {
      return 0L;
    }
    List<Long> sorted = new ArrayList<>(values);
    Collections.sort(sorted);
    int size = sorted.size();
    int mid = size / 2;
    if ((size & 1) == 1) {
      return sorted.get(mid);
    }
    long low = sorted.get(mid - 1);
    return low + (sorted.get(mid) - low) / 2L;
  }

  private static long resolveReferencePrice(
      Connection conn, String itemId, ItemAnchorHint hint) throws SQLException {
    long median = queryMedianDealPrice(conn, itemId);
    long catalogBase = hint.catalogBasePrice() > 0L
        ? hint.catalogBasePrice()
        : queryCatalogBasePrice(conn, itemId, hint.grade());
    long enhancedAnchor = Math.max(1L, Math.round(catalogBase * enhanceMultiplier(hint.enhanceLevel())));
    return median > 0L ? Math.max(median, enhancedAnchor) : enhancedAnchor;
  }

  private static ItemAnchorHint resolveItemHint(
      Connection conn, long refId, String itemId, ItemAnchorHint explicit) throws SQLException {
    ItemAnchorHint base = explicit == null ? ItemAnchorHint.NONE : explicit;
    String grade = base.grade() == null ? "" : base.grade().trim();
    int enhance = Math.max(0, base.enhanceLevel());
    if (conn != null && refId > 0L && (grade.isEmpty() || enhance == 0)
        && TradeModels.tableExists(conn, "auction_listings")) {
      ItemAnchorHint listed = queryListingHint(conn, refId);
      if (grade.isEmpty()) {
        grade = listed.grade();
      }
      if (enhance == 0) {
        enhance = listed.enhanceLevel();
      }
    }
    if (conn != null && grade.isEmpty() && TradeModels.tableExists(conn, "ItemInfo")) {
      grade = queryItemInfoGrade(conn, itemId);
    }
    return new ItemAnchorHint(grade, enhance, base.catalogBasePrice());
  }

  private static ItemAnchorHint queryListingHint(Connection conn, long refId) throws SQLException {
    String sql = "SELECT COALESCE(grade,''), COALESCE(enhance_level,0) FROM auction_listings WHERE listing_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, refId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next()
            ? new ItemAnchorHint(rs.getString(1), Math.max(0, rs.getInt(2)), 0L)
            : ItemAnchorHint.NONE;
      }
    }
  }

  private static String queryItemInfoGrade(Connection conn, String itemId) throws SQLException {
    String sql = "SELECT COALESCE(Grade,'') FROM ItemInfo WHERE Id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static long queryCatalogBasePrice(
      Connection conn, String itemId, String gradeHint) throws SQLException {
    long dbPrice = queryItemPriceTable(conn, itemId);
    if (dbPrice > 0L) {
      return dbPrice;
    }
    long shopPrice = queryShopItemTable(conn, itemId);
    return shopPrice > 0L ? shopPrice : defaultGradeAnchor(gradeHint);
  }

  private static long queryItemPriceTable(Connection conn, String itemId) throws SQLException {
    if (conn == null || !TradeModels.tableExists(conn, "p12_content_item_price")) {
      return 0L;
    }
    String sql = "SELECT buy_price, sell_price FROM p12_content_item_price WHERE item_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return 0L;
        }
        return Math.max(rs.getLong(1), rs.getLong(2) * 2L);
      }
    }
  }

  private static long queryShopItemTable(Connection conn, String itemId) throws SQLException {
    if (conn == null || !TradeModels.tableExists(conn, "p12_content_shop_item")) {
      return 0L;
    }
    String sql = "SELECT MIN(price / CASE WHEN stack_count > 0 THEN stack_count ELSE 1 END)"
        + " FROM p12_content_shop_item WHERE output_item_id = ? AND price > 0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.max(0L, rs.getLong(1)) : 0L;
      }
    }
  }

  public static long defaultGradeAnchor(String grade) {
    if (grade == null || grade.isBlank()) {
      return 1_000L;
    }
    return switch (grade.trim().toUpperCase(Locale.ROOT)) {
      case "LOW", "COMMON", "WHITE" -> 1_000L;
      case "MIDDLE", "UNCOMMON", "MAGIC" -> 3_000L;
      case "HIGH", "SUPERIOR" -> 10_000L;
      case "RARE" -> 50_000L;
      case "EPIC", "LEGENDARY" -> 250_000L;
      case "MYTH", "MYTHIC" -> 1_000_000L;
      default -> 1_000L;
    };
  }

  public static double enhanceMultiplier(int enhanceLevel) {
    if (enhanceLevel <= 0) {
      return 1.0;
    }
    if (enhanceLevel <= 7) {
      return 1.0 + enhanceLevel * 0.25;
    }
    int overSeven = Math.min(enhanceLevel - 7, 12);
    return Math.min(100.0, 2.75 * Math.pow(1.5, overSeven));
  }

  private static double computeUpwardRatio(long unitPrice, long referencePrice) {
    return (double) Math.max(1L, unitPrice) / (double) Math.max(1L, referencePrice);
  }

  private static double computeDownwardRatio(long unitPrice, long referencePrice) {
    return (double) Math.max(1L, referencePrice) / (double) Math.max(1L, unitPrice);
  }

  private static double recordAndScoreConcentration(
      long nowMs, long sellerId, long buyerId, String itemId, double ratio) {
    synchronized (TRACKER_LOCK) {
      pruneExpiredEvents(nowMs);
      SUSPICIOUS_WINDOW.addLast(new SuspiciousEvent(nowMs, sellerId, buyerId, itemId, ratio));
      while (SUSPICIOUS_WINDOW.size() > MAX_TRACKED_EVENTS) {
        SUSPICIOUS_WINDOW.removeFirst();
      }
      int pairHits = 0;
      int buyerHits = 0;
      int sellerHits = 0;
      for (SuspiciousEvent event : SUSPICIOUS_WINDOW) {
        if (event.sellerId() == sellerId && event.buyerId() == buyerId) {
          pairHits++;
        }
        if (event.buyerId() == buyerId) {
          buyerHits++;
        }
        if (event.sellerId() == sellerId) {
          sellerHits++;
        }
      }
      int peak = Math.max(pairHits, Math.max(buyerHits, sellerHits));
      return (double) peak / (double) CONCENTRATION_ESCALATE_HITS;
    }
  }

  private static void pruneExpiredEvents(long nowMs) {
    while (!SUSPICIOUS_WINDOW.isEmpty()
        && nowMs - SUSPICIOUS_WINDOW.peekFirst().timestampMs() > CONCENTRATION_WINDOW_MS) {
      SUSPICIOUS_WINDOW.removeFirst();
    }
  }

  private static long normalizeEpochMs(long timestamp) {
    if (timestamp <= 0L) {
      return System.currentTimeMillis();
    }
    return timestamp < 10_000_000_000L ? timestamp * 1000L : timestamp;
  }

  private static void recordAcceptedDealHistory(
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
}
