// 【模块职责】静态商品换汇价格图、套利检查与物品守恒。
// 【上游入口与下游输出】P12EconomyService 分派，保持原公开签名、货币类型、写入顺序和事务。
// 【线程模型与不变量】不创建额外线程或连接；沿用进场状态、消费校验与回滚策略。
// 【安全修改指南】使用隔离虚拟角色的既有商店和守恒回归，不改经济数值或正式数据。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12ContentCatalogDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12EconomyService.ArbitrageAuditResult;
import org.jfzr.feature.P12EconomyService.PriceEdge;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class P12MarketAudit {
  private static final Logger LOG = LoggerFactory.getLogger(P12MarketAudit.class);
  public static final String ARBITRAGE_CACHE_TTL_MS_PROP =
      "jfzr.p12.marketAudit.arbitrageCacheTtlMs";
  public static final String ABNORMAL_PRICE_RATIO_PROP =
      "jfzr.p12.marketAudit.abnormalPriceRatio";
  public static final String HARD_BLOCK_PRICE_RATIO_PROP =
      "jfzr.p12.marketAudit.hardBlockPriceRatio";
  public static final String CONSERVATION_PATROL_INTERVAL_MS_PROP =
      "jfzr.p12.marketAudit.conservationPatrolIntervalMs";
  private static final long DEFAULT_ARBITRAGE_CACHE_TTL_MS = 60_000L;
  private static final long DEFAULT_CONSERVATION_PATROL_INTERVAL_MS = 10L * 60_000L;
  private static final double DEFAULT_ABNORMAL_PRICE_RATIO = 5.0;
  private static final int PRICE_HISTORY_WINDOW = 20;

  private static final String CACHE_TTL_PROP = "jfzr.arbitrage.cache.ttl.ms";

  private record CachedArbitrageAudit(
      ArbitrageAuditResult result, String fingerprint, long expiresAtMillis) {}

  public record ConservationPatrolReport(
      boolean passed, int cashOrdersChecked, int bettingRoundsChecked, int violations) {}

  public static final class SameAccountTradeException extends IllegalArgumentException {
    private final String channel;
    private final long refId;
    private final long sellerId;
    private final long buyerId;

    public SameAccountTradeException(
        String channel, long refId, long sellerId, long buyerId) {
      super("Same-account trade blocked on " + channel + " (ref=" + refId + ")");
      this.channel = channel;
      this.refId = refId;
      this.sellerId = sellerId;
      this.buyerId = buyerId;
    }

    public String channel() { return channel; }
    public long refId() { return refId; }
    public long sellerId() { return sellerId; }
    public long buyerId() { return buyerId; }
  }

  public static final class AbnormalPriceBlockedException extends IllegalArgumentException {
    private final String channel;
    private final long refId;
    private final long sellerId;
    private final long buyerId;
    private final String itemId;
    private final long unitPrice;
    private final long referencePrice;
    private final double deviationRatio;

    public AbnormalPriceBlockedException(
        String channel, long refId, long sellerId, long buyerId, String itemId,
        long unitPrice, long referencePrice, double deviationRatio) {
      super("Abnormal auction price blocked on " + channel + " (ref=" + refId + ")");
      this.channel = channel;
      this.refId = refId;
      this.sellerId = sellerId;
      this.buyerId = buyerId;
      this.itemId = itemId;
      this.unitPrice = unitPrice;
      this.referencePrice = referencePrice;
      this.deviationRatio = deviationRatio;
    }

    public String channel() { return channel; }
    public long refId() { return refId; }
    public long sellerId() { return sellerId; }
    public long buyerId() { return buyerId; }
    public String itemId() { return itemId; }
    public long unitPrice() { return unitPrice; }
    public long referencePrice() { return referencePrice; }
    public double deviationRatio() { return deviationRatio; }
  }

  private P12MarketAudit() {}

  private static final Map<Database, CachedArbitrageAudit> ARBITRAGE_CACHE =
      Collections.synchronizedMap(new WeakHashMap<>());
  private static final Map<Database, Long> LAST_CONSERVATION_PATROL_MS = new WeakHashMap<>();

  private record PatrolViolation(
      String channel, long refId, long sellerId, long unitPrice, long referencePrice, String detail) {}

  public static void clearArbitrageCache(Database database) {
    if (database != null) {
      ARBITRAGE_CACHE.remove(database);
    }
  }

  public static void clearAllArbitrageCache() {
    ARBITRAGE_CACHE.clear();
  }

  static long arbitrageCacheTtlMs() {
    String raw = System.getProperty(ARBITRAGE_CACHE_TTL_MS_PROP);
    if (raw == null || raw.isBlank()) {
      raw = System.getProperty(CACHE_TTL_PROP);
    }
    if (raw == null || raw.isBlank()) {
      return DEFAULT_ARBITRAGE_CACHE_TTL_MS;
    }
    try {
      return Math.max(0L, Long.parseLong(raw.trim()));
    } catch (NumberFormatException ignored) {
      return DEFAULT_ARBITRAGE_CACHE_TTL_MS;
    }
  }

  static double abnormalPriceRatio() {
    return parsePositiveDouble(ABNORMAL_PRICE_RATIO_PROP, DEFAULT_ABNORMAL_PRICE_RATIO);
  }

  static double hardBlockPriceRatio() {
    return parsePositiveDouble(HARD_BLOCK_PRICE_RATIO_PROP, 0.0);
  }

  private static double parsePositiveDouble(String prop, double fallback) {
    String raw = System.getProperty(prop);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      double parsed = Double.parseDouble(raw.trim());
      return Double.isFinite(parsed) && parsed >= 0.0 ? parsed : fallback;
    } catch (NumberFormatException ignored) {
      return fallback;
    }
  }

  public static boolean enforceRuntimeArbitrageGuard(P12WaveStateDao stateDao) {
    return enforceRuntimeArbitrageGuard(stateDao, System.currentTimeMillis());
  }

  static boolean enforceRuntimeArbitrageGuard(P12WaveStateDao stateDao, long nowMillis) {
    if (stateDao == null || stateDao.database() == null) {
      LOG.warn("[market-audit] Fail-closed: stateDao or database is null");
      return false;
    }
    Database database = stateDao.database();
    try {
      P12ContentCatalogDao catalogDao = new P12ContentCatalogDao(database);
      String fingerprint = catalogDao.computeShopCatalogFingerprint();
      CachedArbitrageAudit cached = ARBITRAGE_CACHE.get(database);
      if (cached != null
          && cached.fingerprint().equals(fingerprint)
          && nowMillis < cached.expiresAtMillis()) {
        return !cached.result().arbitrageDetected();
      }
      ArbitrageAuditResult fresh = auditRuntimeShopArbitrage(catalogDao);
      long ttlMs = arbitrageCacheTtlMs();
      ARBITRAGE_CACHE.put(database, new CachedArbitrageAudit(fresh, fingerprint, nowMillis + ttlMs));
      return !fresh.arbitrageDetected();
    } catch (RuntimeException failure) {
      ARBITRAGE_CACHE.remove(database);
      LOG.warn("[market-audit] Fail-closed: arbitrage audit storage error: {}",
          failure.getMessage(), failure);
      return false;
    }
  }

  public static boolean isSameAccount(Connection conn, long sellerCharId, long buyerCharId)
      throws SQLException {
    if (sellerCharId > 0L && sellerCharId == buyerCharId) {
      return true;
    }
    if (conn == null || sellerCharId <= 0L || buyerCharId <= 0L) {
      return false;
    }
    if (!TradeModels.tableExists(conn, "game_character")
        || !TradeModels.columnExists(conn, "game_character", "account_id")) {
      return false;
    }
    Long sellerAcc = null;
    Long buyerAcc = null;
    String sql = "SELECT id, account_id FROM game_character WHERE id IN (?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, sellerCharId);
      ps.setLong(2, buyerCharId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          long id = rs.getLong(1);
          Object rawAcc = rs.getObject(2);
          Long acc = rawAcc == null ? null : ((Number) rawAcc).longValue();
          if (id == sellerCharId) {
            sellerAcc = acc;
          }
          if (id == buyerCharId) {
            buyerAcc = acc;
          }
        }
      }
    }
    return sellerAcc != null && buyerAcc != null && sellerAcc.equals(buyerAcc);
  }

  public static void ensureAuditSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_market_audit_log ("
              + "audit_id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "event_type TEXT NOT NULL, channel TEXT NOT NULL,"
              + "ref_id INTEGER NOT NULL DEFAULT 0, seller_id INTEGER NOT NULL DEFAULT 0,"
              + "buyer_id INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL DEFAULT '',"
              + "unit_price INTEGER NOT NULL DEFAULT 0, reference_price INTEGER NOT NULL DEFAULT 0,"
              + "deviation_ratio REAL NOT NULL DEFAULT 0.0, blocked INTEGER NOT NULL DEFAULT 0,"
              + "detail TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_market_deal_history ("
              + "deal_id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "channel TEXT NOT NULL, ref_id INTEGER NOT NULL, item_id TEXT NOT NULL,"
              + "unit_price INTEGER NOT NULL, quantity INTEGER NOT NULL,"
              + "seller_id INTEGER NOT NULL, buyer_id INTEGER NOT NULL, settled_at INTEGER NOT NULL)");
      st.execute(
          "CREATE INDEX IF NOT EXISTS ix_p12_market_deal_item "
              + "ON p12_market_deal_history(item_id, deal_id DESC)");
    }
  }

  public static void recordAuditEvent(
      Database db, String eventType, String channel, long refId, long sellerId, long buyerId,
      String itemId, long unitPrice, long referencePrice, double deviationRatio,
      boolean blocked, String detail) {
    if (db == null) {
      return;
    }
    try {
      TradeModels.runImmediate(
          db,
          conn -> {
            recordAuditEventInTx(
                conn, eventType, channel, refId, sellerId, buyerId, itemId,
                unitPrice, referencePrice, deviationRatio, blocked, detail,
                System.currentTimeMillis());
            return null;
          });
    } catch (Exception failure) {
      LOG.warn("[market-audit] Failed to persist audit event {}: {}", eventType, failure.getMessage());
    }
  }

  public static void recordAuditEventInTx(
      Connection conn, String eventType, String channel, long refId, long sellerId, long buyerId,
      String itemId, long unitPrice, long referencePrice, double deviationRatio,
      boolean blocked, String detail, long createdAt) throws SQLException {
    ensureAuditSchema(conn);
    String sql =
        "INSERT INTO p12_market_audit_log(event_type,channel,ref_id,seller_id,buyer_id,item_id,"
            + "unit_price,reference_price,deviation_ratio,blocked,detail,created_at)"
            + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, eventType);
      ps.setString(2, channel);
      ps.setLong(3, refId);
      ps.setLong(4, sellerId);
      ps.setLong(5, buyerId);
      ps.setString(6, itemId == null ? "" : itemId);
      ps.setLong(7, unitPrice);
      ps.setLong(8, referencePrice);
      ps.setDouble(9, deviationRatio);
      ps.setInt(10, blocked ? 1 : 0);
      ps.setString(11, detail == null ? "" : detail);
      ps.setLong(12, createdAt);
      ps.executeUpdate();
    }
  }

  public static void logSameAccountBlocked(
      Connection conn, String channel, long sellerId, long buyerId, long refId) throws SQLException {
    LOG.warn("[market-audit] event=SAME_ACCOUNT_BLOCK channel={} refId={} sellerId={} buyerId={}",
        channel, refId, sellerId, buyerId);
    if (conn != null && conn.getAutoCommit()) {
      recordAuditEventInTx(
          conn, "SAME_ACCOUNT_BLOCK", channel, refId, sellerId, buyerId, "",
          0L, 0L, 0.0, true, "same account wash-trade blocked", System.currentTimeMillis());
    }
  }

  public static void auditAuctionDealPrice(
      Connection conn, String channel, long refId, long sellerId, long buyerId,
      String itemId, long grossPrice, int quantity, long settledAt, boolean allowHardBlock)
      throws SQLException {
    if (conn == null || itemId == null || itemId.isBlank() || grossPrice <= 0L) {
      return;
    }
    ensureAuditSchema(conn);
    int safeQty = Math.max(1, quantity);
    long unitPrice = Math.max(1L, grossPrice / safeQty);
    long referencePrice = queryReferenceUnitPrice(conn, itemId);
    if (referencePrice > 0L) {
      double ratio = Math.max(
          (double) unitPrice / (double) referencePrice,
          (double) referencePrice / (double) unitPrice);
      double warnThreshold = abnormalPriceRatio();
      double blockThreshold = hardBlockPriceRatio();
      if (allowHardBlock && blockThreshold > 0.0 && ratio >= blockThreshold) {
        LOG.warn(
            "[market-audit] event=ABNORMAL_PRICE_BLOCK channel={} refId={} item={} unit={} ref={} ratio={}",
            channel, refId, itemId, unitPrice, referencePrice, ratio);
        if (conn.getAutoCommit()) {
          recordAuditEventInTx(
              conn, "ABNORMAL_PRICE", channel, refId, sellerId, buyerId, itemId,
              unitPrice, referencePrice, ratio, true, "hard-blocked by price deviation threshold",
              settledAt);
        }
        throw new AbnormalPriceBlockedException(
            channel, refId, sellerId, buyerId, itemId, unitPrice, referencePrice, ratio);
      }
      if (warnThreshold > 0.0 && ratio >= warnThreshold) {
        LOG.warn(
            "[market-audit] event=ABNORMAL_PRICE channel={} refId={} item={} unit={} ref={} ratio={}",
            channel, refId, itemId, unitPrice, referencePrice, ratio);
        recordAuditEventInTx(
            conn, "ABNORMAL_PRICE", channel, refId, sellerId, buyerId, itemId,
            unitPrice, referencePrice, ratio, false, "price deviation exceeded warning threshold",
            settledAt);
      }
    }
    recordDealHistoryInTx(conn, channel, refId, itemId, unitPrice, safeQty, sellerId, buyerId, settledAt);
  }

  private static long queryReferenceUnitPrice(Connection conn, String itemId) throws SQLException {
    String sql =
        "SELECT AVG(unit_price) FROM ("
            + "SELECT unit_price FROM p12_market_deal_history WHERE item_id = ?"
            + " ORDER BY deal_id DESC LIMIT " + PRICE_HISTORY_WINDOW + ")";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next() || rs.getObject(1) == null) {
          return 0L;
        }
        return Math.max(0L, Math.round(rs.getDouble(1)));
      }
    }
  }

  private static void recordDealHistoryInTx(
      Connection conn, String channel, long refId, String itemId, long unitPrice,
      int quantity, long sellerId, long buyerId, long settledAt) throws SQLException {
    String sql =
        "INSERT INTO p12_market_deal_history(channel,ref_id,item_id,unit_price,quantity,"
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

  static long conservationPatrolIntervalMs() {
    String raw = System.getProperty(CONSERVATION_PATROL_INTERVAL_MS_PROP);
    if (raw == null || raw.isBlank()) {
      return DEFAULT_CONSERVATION_PATROL_INTERVAL_MS;
    }
    try {
      return Math.max(0L, Long.parseLong(raw.trim()));
    } catch (NumberFormatException ignored) {
      return DEFAULT_CONSERVATION_PATROL_INTERVAL_MS;
    }
  }

  static void resetConservationPatrolSchedule(Database database) {
    if (database == null) {
      return;
    }
    synchronized (LAST_CONSERVATION_PATROL_MS) {
      LAST_CONSERVATION_PATROL_MS.remove(database);
    }
  }

  public static ConservationPatrolReport runConservationPatrolIfDue(Database db, long nowMillis) {
    if (db == null || !tryAcquireConservationPatrolSlot(db, nowMillis) || !hasConservationTables(db)) {
      return null;
    }
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    return runConservationPatrol(dao);
  }

  private static boolean tryAcquireConservationPatrolSlot(Database db, long nowMillis) {
    long intervalMs = conservationPatrolIntervalMs();
    synchronized (LAST_CONSERVATION_PATROL_MS) {
      Long last = LAST_CONSERVATION_PATROL_MS.get(db);
      if (last != null && nowMillis >= last && nowMillis - last < intervalMs) {
        return false;
      }
      LAST_CONSERVATION_PATROL_MS.put(db, nowMillis);
      return true;
    }
  }

  private static boolean hasConservationTables(Database db) {
    try (Connection conn = db.open()) {
      boolean hasCash =
          TradeModels.tableExists(conn, "p12_cash_exchange_order")
              && TradeModels.tableExists(conn, "economy_cash_escrow");
      boolean hasBetting =
          TradeModels.tableExists(conn, "p12_betting_round")
              && TradeModels.tableExists(conn, "p12_betting_ticket");
      return hasCash || hasBetting;
    } catch (SQLException failure) {
      LOG.warn("[market-audit] Conservation patrol schema check failed: {}", failure.getMessage(), failure);
      return false;
    }
  }

  public static ConservationPatrolReport runConservationPatrol(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      LOG.warn("[market-audit] Conservation patrol fail-closed: stateDao or database is null");
      return new ConservationPatrolReport(false, 0, 0, 1);
    }
    try {
      return stateDao.runAtomic(false, P12MarketAudit::inspectConservationInTx);
    } catch (RuntimeException failure) {
      LOG.warn("[market-audit] Conservation patrol failed: {}", failure.getMessage(), failure);
      return new ConservationPatrolReport(false, 0, 0, 1);
    }
  }

  private static ConservationPatrolReport inspectConservationInTx(Connection conn)
      throws SQLException {
    int cashChecked = 0;
    int bettingChecked = 0;
    int violations = 0;
    if (TradeModels.tableExists(conn, "p12_cash_exchange_order")
        && TradeModels.tableExists(conn, "economy_cash_escrow")) {
      int[] cashStats = inspectCashExchangeConservation(conn);
      cashChecked = cashStats[0];
      violations += cashStats[1];
    }
    if (TradeModels.tableExists(conn, "p12_betting_round")
        && TradeModels.tableExists(conn, "p12_betting_ticket")) {
      int[] betStats = inspectBettingConservation(conn);
      bettingChecked = betStats[0];
      violations += betStats[1];
    }
    return new ConservationPatrolReport(violations == 0, cashChecked, bettingChecked, violations);
  }

  private static int[] inspectCashExchangeConservation(Connection conn) throws SQLException {
    int checked = 0;
    List<PatrolViolation> violations = new ArrayList<>();
    String sql =
        "SELECT o.order_id, o.gold_amount, COALESCE(e.gold, 0)"
            + " FROM p12_cash_exchange_order o"
            + " LEFT JOIN economy_cash_escrow e ON e.order_id = o.order_id"
            + " WHERE o.status = 'LISTED'";
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        checked++;
        long orderId = rs.getLong(1);
        long listedGold = rs.getLong(2);
        long escrowedGold = rs.getLong(3);
        if (!verifyCashExchangeConservation(listedGold, 0L, 0L, 0L, 0L, 0L, 0L, 0L, escrowedGold, 0L)) {
          LOG.warn("[market-audit] Cash exchange conservation mismatch: orderId={} listed={} escrow={}",
              orderId, listedGold, escrowedGold);
          violations.add(new PatrolViolation(
              "CASH_EXCHANGE_ESCROW", orderId, 0L, escrowedGold, listedGold,
              "cash exchange listed gold does not match escrow"));
        }
      }
    }
    checked += inspectOrphanCashEscrows(conn, violations);
    recordPatrolViolations(conn, violations);
    return new int[] {checked, violations.size()};
  }

  private static int inspectOrphanCashEscrows(Connection conn, List<PatrolViolation> violations)
      throws SQLException {
    int orphanCount = 0;
    String sql = buildOrphanCashEscrowSql(conn);
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        orphanCount++;
        long orderId = rs.getLong(1);
        long sellerId = rs.getLong(2);
        long escrowGold = rs.getLong(3);
        String orderStatus = rs.getObject(4) == null ? "MISSING" : rs.getString(5);
        LOG.warn(
            "[market-audit] Orphan locked cash escrow detected: orderId={} sellerId={} gold={} orderStatus={}",
            orderId, sellerId, escrowGold, orderStatus);
        violations.add(new PatrolViolation(
            "CASH_EXCHANGE_ORPHAN_ESCROW", orderId, sellerId, escrowGold, 0L,
            "orphan LOCKED cash escrow with orderStatus=" + orderStatus));
      }
    }
    return orphanCount;
  }

  private static String buildOrphanCashEscrowSql(Connection conn) throws SQLException {
    boolean hasStatus = TradeModels.columnExists(conn, "economy_cash_escrow", "status");
    boolean hasSeller = TradeModels.columnExists(conn, "economy_cash_escrow", "seller");
    boolean hasDia = TradeModels.columnExists(conn, "economy_cash_escrow", "dia");
    String sellerCol = hasSeller ? "e.seller" : "0";
    String escrowFilter = "e.gold > 0";
    if (hasStatus) {
      escrowFilter = "e.status = 'LOCKED'";
    } else if (hasDia) {
      escrowFilter = "(e.gold > 0 OR e.dia > 0)";
    }
    return "SELECT e.order_id, " + sellerCol + ", e.gold, o.order_id, o.status"
        + " FROM economy_cash_escrow e"
        + " LEFT JOIN p12_cash_exchange_order o ON o.order_id = e.order_id"
        + " WHERE " + escrowFilter
        + " AND (o.order_id IS NULL OR o.status <> 'LISTED')";
  }

  private static int[] inspectBettingConservation(Connection conn) throws SQLException {
    int checked = 0;
    List<PatrolViolation> violations = new ArrayList<>();
    boolean hasJournal = TradeModels.tableExists(conn, "economy_double_entry_journal");
    String sql = "SELECT round_id, winning_option, fee_bps FROM p12_betting_round WHERE state = 'SETTLED'";
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        checked++;
        int roundId = rs.getInt(1);
        int winOpt = rs.getInt(2);
        int feeBps = rs.getInt(3);
        long[] pools = queryRoundPools(conn, roundId, winOpt);
        long totalPool = pools[0];
        long winPool = pools[1];
        long distributable = P12EconomyService.computeDistributablePool(totalPool, feeBps);
        long feeCollected = winPool == 0L ? 0L : Math.subtractExact(totalPool, distributable);
        if (!hasJournal) {
          LOG.warn(
              "[market-audit] event=JOURNAL_MISSING betting conservation skipped payout check: roundId={} pool={} fee={}",
              roundId, totalPool, feeCollected);
          violations.add(new PatrolViolation(
              "BETTING_JOURNAL_MISSING", roundId, 0L, totalPool, feeCollected,
              "JOURNAL_MISSING: economy_double_entry_journal missing for settled betting round"));
          continue;
        }
        long actualPayout = queryRoundJournalPayout(conn, roundId);
        if (!verifyBettingPoolConservation(totalPool, actualPayout, feeCollected)) {
          LOG.warn("[market-audit] Betting pool conservation mismatch: roundId={} pool={} payout={} fee={}",
              roundId, totalPool, actualPayout, feeCollected);
          violations.add(new PatrolViolation(
              "BETTING_POOL", roundId, 0L, actualPayout, totalPool,
              "betting pool conservation mismatch (fee=" + feeCollected + ")"));
        }
      }
    }
    recordPatrolViolations(conn, violations);
    return new int[] {checked, violations.size()};
  }

  private static void recordPatrolViolations(Connection conn, List<PatrolViolation> violations)
      throws SQLException {
    if (violations.isEmpty()) {
      return;
    }
    long now = System.currentTimeMillis();
    for (PatrolViolation v : violations) {
      recordAuditEventInTx(
          conn, "CONSERVATION_VIOLATION", v.channel(), v.refId(), v.sellerId(), 0L, "GOLD",
          v.unitPrice(), v.referencePrice(), 0.0, false, v.detail(), now);
    }
  }

  private static long[] queryRoundPools(Connection conn, int roundId, int winOpt) throws SQLException {
    String sql =
        "SELECT COALESCE(SUM(stake),0), COALESCE(SUM(CASE WHEN option_id=? THEN stake ELSE 0 END),0)"
            + " FROM p12_betting_ticket WHERE round_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, winOpt);
      ps.setInt(2, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new long[] {rs.getLong(1), rs.getLong(2)} : new long[] {0L, 0L};
      }
    }
  }

  static long queryRoundJournalPayout(Connection conn, int roundId) throws SQLException {
    if (!TradeModels.tableExists(conn, "economy_double_entry_journal")) {
      return 0L;
    }
    String sql =
        "SELECT COALESCE(SUM(-delta_amount), 0) FROM economy_double_entry_journal"
            + " WHERE source_account = ? AND side = -1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, "betting:round:" + roundId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  static List<PriceEdge> buildRuntimeShopPriceEdges(P12ContentCatalogDao catalogDao) {
    return buildRuntimeShopPriceEdges(catalogDao.loadRuntimeNpcShopOffers());
  }

  static List<PriceEdge> buildRuntimeShopPriceEdges(
      List<P12ContentCatalogDao.ShopOfferPrice> offers) {
    if (offers == null || offers.isEmpty()) {
      return List.of();
    }
    List<PriceEdge> edges = new ArrayList<>(offers.size() * 2);
    for (P12ContentCatalogDao.ShopOfferPrice offer : offers) {
      if (!offer.canSell() || offer.buyGold() <= 0L || offer.unitSellPrice() <= 0L) {
        continue;
      }
      String assetNode = "ITEM:" + offer.itemId();
      double buyRate = (double) Math.max(1, offer.stackCount()) / (double) offer.buyGold();
      double sellRate = (double) offer.unitSellPrice();
      edges.add(new PriceEdge("GOLD", assetNode, buyRate));
      edges.add(new PriceEdge(assetNode, "GOLD", sellRate));
    }
    return List.copyOf(edges);
  }

  static ArbitrageAuditResult auditRuntimeShopArbitrage(P12ContentCatalogDao catalogDao) {
    List<P12ContentCatalogDao.ShopOfferPrice> offers = catalogDao.loadRuntimeNpcShopOffers();
    return auditShopSnapshot(offers);
  }

  static ArbitrageAuditResult auditShopSnapshot(List<P12ContentCatalogDao.ShopOfferPrice> offers) {
    if (offers == null || offers.isEmpty()) {
      return new ArbitrageAuditResult(0, false);
    }
    List<PriceEdge> edges = buildRuntimeShopPriceEdges(offers);
    boolean hasCycle = !edges.isEmpty() && hasNegativeWeightArbitrageCycle(edges);
    Map<String, Long> highestSell = new HashMap<>();
    Map<String, Long> lowestUnitBuy = new HashMap<>();
    for (var offer : offers) {
      if (offer.canSell() && offer.unitSellPrice() > 0L) {
        highestSell.merge(offer.itemId(), offer.unitSellPrice(), Math::max);
      }
      if (offer.buyGold() > 0L && offer.stackCount() > 0) {
        lowestUnitBuy.merge(offer.itemId(), offer.buyGold() / offer.stackCount(), Math::min);
      }
    }
    for (var entry : highestSell.entrySet()) {
      Long minBuy = lowestUnitBuy.get(entry.getKey());
      if (minBuy != null && entry.getValue() > minBuy) {
        hasCycle = true;
        break;
      }
    }
    return new ArbitrageAuditResult(offers.size(), hasCycle);
  }

  static boolean verifyUidConservation(
      Set<Long> beforePartyA,
      Set<Long> beforePartyB,
      Set<Long> afterPartyA,
      Set<Long> afterPartyB) {
    if (beforePartyA == null || beforePartyB == null || afterPartyA == null || afterPartyB == null) {
      return false;
    }
    for (Long uid : beforePartyA) {
      if (beforePartyB.contains(uid)) {
        return false;
      }
    }
    for (Long uid : afterPartyA) {
      if (afterPartyB.contains(uid)) {
        return false;
      }
    }
    Set<Long> unionBefore = new HashSet<>(beforePartyA);
    unionBefore.addAll(beforePartyB);
    Set<Long> unionAfter = new HashSet<>(afterPartyA);
    unionAfter.addAll(afterPartyB);
    return unionBefore.equals(unionAfter);
  }

  static boolean verifyCashExchangeConservation(
      long sellerGoldBefore,
      long sellerDiaBefore,
      long buyerGoldBefore,
      long buyerDiaBefore,
      long sellerGoldAfter,
      long sellerDiaAfter,
      long buyerGoldAfter,
      long buyerDiaAfter,
      long escrowedGoldDelta,
      long feeDia) {
    if (sellerGoldBefore < 0L || sellerDiaBefore < 0L || buyerGoldBefore < 0L || buyerDiaBefore < 0L
        || sellerGoldAfter < 0L || sellerDiaAfter < 0L || buyerGoldAfter < 0L || buyerDiaAfter < 0L
        || feeDia < 0L) {
      return false;
    }
    try {
      long goldBefore = Math.addExact(sellerGoldBefore, buyerGoldBefore);
      long goldAfter = Math.addExact(Math.addExact(sellerGoldAfter, buyerGoldAfter), escrowedGoldDelta);
      long diaBefore = Math.addExact(sellerDiaBefore, buyerDiaBefore);
      long diaAfter = Math.addExact(Math.addExact(sellerDiaAfter, buyerDiaAfter), feeDia);
      return goldBefore == goldAfter && diaBefore == diaAfter;
    } catch (ArithmeticException overflow) {
      return false;
    }
  }

  static boolean verifyBettingPoolConservation(
      long totalPoolStake, long totalPayout, long feeCollected) {
    if (totalPoolStake < 0L || totalPayout < 0L || feeCollected < 0L) {
      return false;
    }
    try {
      return Math.addExact(totalPayout, feeCollected) <= totalPoolStake;
    } catch (ArithmeticException overflow) {
      return false;
    }
  }

  static boolean hasNegativeWeightArbitrageCycle(List<PriceEdge> edges) {
    if (edges == null || edges.isEmpty()) {
      return false;
    }
    Set<String> assets = new HashSet<>();
    for (PriceEdge edge : edges) {
      if (edge.rate() <= 0.0 || !Double.isFinite(edge.rate())) {
        throw new IllegalArgumentException("Exchange/shop rate must be strictly positive");
      }
      assets.add(edge.fromAsset());
      assets.add(edge.toAsset());
    }
    Map<String, Double> distance = new HashMap<>();
    for (String asset : assets) {
      distance.put(asset, 0.0);
    }
    int vertexCount = assets.size();
    for (int step = 0; step < vertexCount - 1; step++) {
      if (!relaxAllEdges(edges, distance)) {
        return false;
      }
    }
    return relaxAllEdges(edges, distance);
  }

  private static boolean relaxAllEdges(List<PriceEdge> edges, Map<String, Double> distance) {
    boolean improved = false;
    for (PriceEdge edge : edges) {
      double weight = -Math.log(edge.rate());
      double candidate = distance.get(edge.fromAsset()) + weight;
      if (candidate < distance.get(edge.toAsset()) - 1e-9) {
        distance.put(edge.toAsset(), candidate);
        improved = true;
      }
    }
    return improved;
  }
}
