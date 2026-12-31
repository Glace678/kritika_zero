// 【模块职责】静态商品换汇价格图、套利检查与物品守恒。
// 【上游入口与下游输出】P12EconomyService 分派，保持原公开签名、货币类型、写入顺序和事务。
// 【线程模型与不变量】主事务内不直接写回滚拦截审计，改由受界单线程守护落库器在锁释放后去重落盘。
// 【安全修改指南】使用隔离虚拟角色的既有商店和守恒回归，不改经济数值或正式数据。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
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
import java.util.Properties;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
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
  private static final long DEFAULT_ARBITRAGE_CACHE_TTL_MS = 60_000L;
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
    private final long auditEventId;

    public SameAccountTradeException(
        String channel, long refId, long sellerId, long buyerId) {
      this(channel, refId, sellerId, buyerId, 0L);
    }

    public SameAccountTradeException(
        String channel, long refId, long sellerId, long buyerId, long auditEventId) {
      super("Same-account trade blocked on " + channel + " (ref=" + refId + ")");
      this.channel = channel;
      this.refId = refId;
      this.sellerId = sellerId;
      this.buyerId = buyerId;
      this.auditEventId = auditEventId;
    }

    public String channel() { return channel; }
    public long refId() { return refId; }
    public long sellerId() { return sellerId; }
    public long buyerId() { return buyerId; }
    public long auditEventId() { return auditEventId; }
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
    private final long auditEventId;

    public AbnormalPriceBlockedException(
        String channel, long refId, long sellerId, long buyerId, String itemId,
        long unitPrice, long referencePrice, double deviationRatio) {
      this(channel, refId, sellerId, buyerId, itemId, unitPrice, referencePrice, deviationRatio, 0L);
    }

    public AbnormalPriceBlockedException(
        String channel, long refId, long sellerId, long buyerId, String itemId,
        long unitPrice, long referencePrice, double deviationRatio, long auditEventId) {
      super("Abnormal auction price blocked on " + channel + " (ref=" + refId + ")");
      this.channel = channel;
      this.refId = refId;
      this.sellerId = sellerId;
      this.buyerId = buyerId;
      this.itemId = itemId;
      this.unitPrice = unitPrice;
      this.referencePrice = referencePrice;
      this.deviationRatio = deviationRatio;
      this.auditEventId = auditEventId;
    }

    public String channel() { return channel; }
    public long refId() { return refId; }
    public long sellerId() { return sellerId; }
    public long buyerId() { return buyerId; }
    public String itemId() { return itemId; }
    public long unitPrice() { return unitPrice; }
    public long referencePrice() { return referencePrice; }
    public double deviationRatio() { return deviationRatio; }
    public long auditEventId() { return auditEventId; }
  }

  private P12MarketAudit() {}

  private static final Map<Database, CachedArbitrageAudit> ARBITRAGE_CACHE =
      Collections.synchronizedMap(new WeakHashMap<>());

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

  private static final int MAX_PENDING_AUDIT_EVENTS = 1024;
  private static final long DEDUP_TTL_MS = 10_000L;
  private static final int ASYNC_BUSY_RETRY_LIMIT = 40;
  private static final long ASYNC_BUSY_BASE_MS = 10L;
  private static final AtomicLong NEXT_AUDIT_EVENT_ID = new AtomicLong(0L);
  private static final ConcurrentHashMap<Long, PendingAuditEvent> PENDING_BY_ID =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<AuditDedupKey, ConcurrentLinkedDeque<PendingAuditEvent>>
      PENDING_BY_KEY = new ConcurrentHashMap<>();
  private static final LinkedBlockingQueue<PendingAuditEvent> ASYNC_QUEUE =
      new LinkedBlockingQueue<>(MAX_PENDING_AUDIT_EVENTS);
  private static final Set<PendingAuditEvent> IN_FLIGHT_EVENTS = ConcurrentHashMap.newKeySet();
  private static final AtomicReference<Thread> ASYNC_WORKER = new AtomicReference<>();

  private record AuditDedupKey(
      String dbKey,
      String eventType,
      String channel,
      long refId,
      long sellerId,
      long buyerId,
      String itemId,
      long unitPrice,
      boolean blocked) {}

  private static final class PendingAuditEvent {
    final long eventId;
    final String dbKey;
    final String jdbcUrl;
    final AuditDedupKey dedupKey;
    final String eventType;
    final String channel;
    final long refId;
    final long sellerId;
    final long buyerId;
    final String itemId;
    final long unitPrice;
    final long referencePrice;
    final double deviationRatio;
    final boolean blocked;
    final String detail;
    final long createdAt;
    final long enqueuedAtMillis;
    final AtomicBoolean claimed = new AtomicBoolean(false);
    final CompletableFuture<Void> done = new CompletableFuture<>();

    PendingAuditEvent(
        long eventId, String dbKey, AuditDedupKey dedupKey, String eventType, String channel,
        long refId, long sellerId, long buyerId, String itemId, long unitPrice,
        long referencePrice, double deviationRatio, boolean blocked, String detail,
        long createdAt, long enqueuedAtMillis) {
      this.eventId = eventId;
      this.dbKey = dbKey;
      this.jdbcUrl = "jdbc:sqlite:" + dbKey;
      this.dedupKey = dedupKey;
      this.eventType = eventType;
      this.channel = channel;
      this.refId = refId;
      this.sellerId = sellerId;
      this.buyerId = buyerId;
      this.itemId = itemId;
      this.unitPrice = unitPrice;
      this.referencePrice = referencePrice;
      this.deviationRatio = deviationRatio;
      this.blocked = blocked;
      this.detail = detail;
      this.createdAt = createdAt;
      this.enqueuedAtMillis = enqueuedAtMillis;
    }

    boolean tryClaim() {
      return claimed.compareAndSet(false, true);
    }
  }

  public static void flushPendingAuditEventsForTest() {
    for (int round = 0; round < 3; round++) {
      List<PendingAuditEvent> snapshot = List.copyOf(IN_FLIGHT_EVENTS);
      if (snapshot.isEmpty()) {
        return;
      }
      for (PendingAuditEvent event : snapshot) {
        awaitPendingCompletion(event);
      }
    }
  }

  private static void awaitPendingCompletion(PendingAuditEvent event) {
    try {
      event.done.get(15L, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while flushing pending market audit events", interrupted);
    } catch (Exception failure) {
      LOG.warn("[market-audit] Waiting for async audit event {} failed: {}",
          event.eventId, failure.getMessage());
    }
  }

  private static String resolveDbKey(Database db) {
    if (db == null || db.isReadOnlySnapshot() || db.file() == null) {
      return null;
    }
    return db.file().toAbsolutePath().normalize().toString();
  }

  private static String resolveDbKey(Connection conn) {
    if (conn == null) {
      return null;
    }
    try {
      String url = conn.getMetaData().getURL();
      if (url == null || !url.startsWith("jdbc:sqlite:")) {
        return null;
      }
      String tail = url.substring("jdbc:sqlite:".length());
      int q = tail.indexOf('?');
      if (q >= 0) {
        String query = tail.substring(q + 1);
        if (query.contains("mode=ro") || query.contains("mode=memory")) {
          return null;
        }
        tail = tail.substring(0, q);
      }
      if (tail.isBlank() || ":memory:".equals(tail) || tail.startsWith("file::memory:")) {
        return null;
      }
      return Path.of(tail).toAbsolutePath().normalize().toString();
    } catch (Exception failure) {
      LOG.warn("[market-audit] Unable to resolve SQLite path from connection: {}", failure.getMessage());
      return null;
    }
  }

  private static AuditDedupKey dedupKey(
      String dbKey, String eventType, String channel, long refId, long sellerId, long buyerId,
      String itemId, long unitPrice, boolean blocked) {
    return new AuditDedupKey(
        dbKey,
        eventType == null ? "" : eventType,
        channel == null ? "" : channel,
        refId,
        sellerId,
        buyerId,
        itemId == null ? "" : itemId,
        unitPrice,
        blocked);
  }

  private static long enqueueOutOfTxAuditEvent(
      Connection conn, String eventType, String channel, long refId, long sellerId, long buyerId,
      String itemId, long unitPrice, long referencePrice, double deviationRatio,
      boolean blocked, String detail, long createdAt) {
    String dbKey = resolveDbKey(conn);
    if (dbKey == null) {
      return 0L;
    }
    long nowMs = System.currentTimeMillis();
    pruneExpiredDedupEntries(nowMs);
    String safeItem = itemId == null ? "" : itemId;
    String safeDetail = detail == null ? "" : detail;
    long eventId = NEXT_AUDIT_EVENT_ID.incrementAndGet();
    AuditDedupKey key = dedupKey(
        dbKey, eventType, channel, refId, sellerId, buyerId, safeItem, unitPrice, blocked);
    PendingAuditEvent event = new PendingAuditEvent(
        eventId, dbKey, key, eventType, channel, refId, sellerId, buyerId, safeItem,
        unitPrice, referencePrice, deviationRatio, blocked, safeDetail, createdAt, nowMs);
    PENDING_BY_ID.put(eventId, event);
    PENDING_BY_KEY.computeIfAbsent(key, unused -> new ConcurrentLinkedDeque<>()).addLast(event);
    IN_FLIGHT_EVENTS.add(event);
    event.done.whenComplete((unused, err) -> IN_FLIGHT_EVENTS.remove(event));
    if (!ASYNC_QUEUE.offer(event)) {
      rollbackUnqueuedEvent(event);
      LOG.warn("[market-audit] Async audit queue full; dropped event={} channel={} refId={}",
          eventType, channel, refId);
      return 0L;
    }
    ensureAsyncWorkerStarted();
    return eventId;
  }

  private static void rollbackUnqueuedEvent(PendingAuditEvent event) {
    PENDING_BY_ID.remove(event.eventId, event);
    removeFromKeyQueue(event);
    event.done.complete(null);
  }

  private static void removeFromKeyQueue(PendingAuditEvent event) {
    ConcurrentLinkedDeque<PendingAuditEvent> deque = PENDING_BY_KEY.get(event.dedupKey);
    if (deque != null) {
      deque.removeFirstOccurrence(event);
      if (deque.isEmpty()) {
        PENDING_BY_KEY.remove(event.dedupKey, deque);
      }
    }
  }

  private static void pruneExpiredDedupEntries(long nowMs) {
    if (PENDING_BY_ID.size() < 64) {
      return;
    }
    for (PendingAuditEvent candidate : PENDING_BY_ID.values()) {
      if (nowMs - candidate.enqueuedAtMillis > DEDUP_TTL_MS && candidate.done.isDone()) {
        PENDING_BY_ID.remove(candidate.eventId, candidate);
        removeFromKeyQueue(candidate);
      }
    }
  }

  private static PendingAuditEvent consumePendingEvent(
      String dbKey, long auditEventId, AuditDedupKey key) {
    if (auditEventId > 0L) {
      PendingAuditEvent byId = PENDING_BY_ID.remove(auditEventId);
      if (byId != null) {
        removeFromKeyQueue(byId);
        return byId;
      }
    }
    if (dbKey == null || key == null) {
      return null;
    }
    ConcurrentLinkedDeque<PendingAuditEvent> deque = PENDING_BY_KEY.get(key);
    if (deque == null) {
      return null;
    }
    long nowMs = System.currentTimeMillis();
    while (true) {
      PendingAuditEvent head = deque.pollFirst();
      if (head == null) {
        PENDING_BY_KEY.remove(key, deque);
        return null;
      }
      PENDING_BY_ID.remove(head.eventId, head);
      if (nowMs - head.enqueuedAtMillis <= DEDUP_TTL_MS) {
        return head;
      }
    }
  }

  private static void ensureAsyncWorkerStarted() {
    if (ASYNC_WORKER.get() != null) {
      return;
    }
    Thread worker = new Thread(P12MarketAudit::runAsyncWorkerLoop, "p12-market-audit-writer");
    worker.setDaemon(true);
    if (ASYNC_WORKER.compareAndSet(null, worker)) {
      worker.start();
    }
  }

  private static void runAsyncWorkerLoop() {
    while (true) {
      try {
        PendingAuditEvent event = ASYNC_QUEUE.take();
        persistPendingEventAsync(event);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return;
      } catch (Throwable failure) {
        LOG.warn("[market-audit] Unexpected error in async audit worker: {}", failure.getMessage(), failure);
      }
    }
  }

  private static void persistPendingEventAsync(PendingAuditEvent event) {
    if (event.claimed.get()) {
      event.done.complete(null);
      return;
    }
    try {
      if (!Files.exists(Path.of(event.dbKey))) {
        return;
      }
      writeAuditRowWithBusyRetry(event);
    } catch (Exception failure) {
      LOG.warn("[market-audit] Async audit persist failed for {} (ref={}): {}",
          event.eventType, event.refId, failure.getMessage());
    } finally {
      event.done.complete(null);
    }
  }

  private static void writeAuditRowWithBusyRetry(PendingAuditEvent event) throws SQLException {
    Properties props = asyncWriteProps();
    for (int attempt = 1; ; attempt++) {
      if (event.claimed.get()) {
        return;
      }
      try {
        writeAuditRowOnce(event, props);
        return;
      } catch (SQLException error) {
        if (!isSqliteBusy(error) || attempt >= ASYNC_BUSY_RETRY_LIMIT) {
          throw error;
        }
        sleepBusyBackoff(attempt);
      }
    }
  }

  private static void writeAuditRowOnce(PendingAuditEvent event, Properties props) throws SQLException {
    try (Connection conn = DriverManager.getConnection(event.jdbcUrl, props)) {
      boolean txStarted = false;
      try (Statement st = conn.createStatement()) {
        st.execute("BEGIN IMMEDIATE");
        txStarted = true;
      }
      try {
        if (!event.tryClaim()) {
          return;
        }
        insertAuditRow(
            conn, event.eventType, event.channel, event.refId, event.sellerId, event.buyerId,
            event.itemId, event.unitPrice, event.referencePrice, event.deviationRatio,
            event.blocked, event.detail, event.createdAt);
        try (Statement st = conn.createStatement()) {
          st.execute("COMMIT");
          txStarted = false;
        }
      } finally {
        if (txStarted) {
          rollbackQuietly(conn);
        }
      }
    }
  }

  private static void rollbackQuietly(Connection conn) {
    try (Statement st = conn.createStatement()) {
      st.execute("ROLLBACK");
    } catch (SQLException rollbackError) {
      LOG.warn("[market-audit] Async audit rollback failed: {}", rollbackError.getMessage());
    }
  }

  private static Properties asyncWriteProps() {
    Properties props = new Properties();
    props.setProperty("foreign_keys", "true");
    props.setProperty("busy_timeout", "5000");
    props.setProperty("synchronous", "NORMAL");
    props.setProperty("temp_store", "MEMORY");
    return props;
  }

  private static boolean isSqliteBusy(SQLException error) {
    int code = error.getErrorCode();
    if (code == 5 || code == 6) {
      return true;
    }
    String msg = error.getMessage();
    return msg != null && (msg.contains("SQLITE_BUSY") || msg.contains("database is locked"));
  }

  private static void sleepBusyBackoff(int attempt) throws SQLException {
    try {
      Thread.sleep(ASYNC_BUSY_BASE_MS * Math.min(attempt, 5));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new SQLException("Interrupted while waiting for SQLite write lock", interrupted);
    }
  }

  public static void recordAuditEvent(
      Database db, String eventType, String channel, long refId, long sellerId, long buyerId,
      String itemId, long unitPrice, long referencePrice, double deviationRatio,
      boolean blocked, String detail) {
    recordAuditEvent(
        db, 0L, eventType, channel, refId, sellerId, buyerId, itemId,
        unitPrice, referencePrice, deviationRatio, blocked, detail);
  }

  public static void recordAuditEvent(
      Database db, long auditEventId, String eventType, String channel, long refId,
      long sellerId, long buyerId, String itemId, long unitPrice, long referencePrice,
      double deviationRatio, boolean blocked, String detail) {
    if (db == null) {
      return;
    }
    PendingAuditEvent pending = null;
    if (blocked) {
      String dbKey = resolveDbKey(db);
      AuditDedupKey key = dbKey == null ? null : dedupKey(
          dbKey, eventType, channel, refId, sellerId, buyerId, itemId, unitPrice, true);
      pending = consumePendingEvent(dbKey, auditEventId, key);
      if (pending != null && pending.claimed.get()) {
        awaitPendingCompletion(pending);
        return;
      }
    }
    PendingAuditEvent claimedCandidate = pending;
    try {
      TradeModels.runImmediate(
          db,
          conn -> {
            if (claimedCandidate != null && !claimedCandidate.tryClaim()) {
              return null;
            }
            insertAuditRow(
                conn, eventType, channel, refId, sellerId, buyerId, itemId,
                unitPrice, referencePrice, deviationRatio, blocked, detail,
                System.currentTimeMillis());
            return null;
          });
    } catch (Exception failure) {
      LOG.warn("[market-audit] Failed to persist audit event {}: {}", eventType, failure.getMessage());
    } finally {
      if (claimedCandidate != null) {
        claimedCandidate.done.complete(null);
      }
    }
  }

  public static void recordAuditEventInTx(
      Connection conn, String eventType, String channel, long refId, long sellerId, long buyerId,
      String itemId, long unitPrice, long referencePrice, double deviationRatio,
      boolean blocked, String detail, long createdAt) throws SQLException {
    PendingAuditEvent pending = null;
    if (blocked) {
      String dbKey = resolveDbKey(conn);
      AuditDedupKey key = dbKey == null ? null : dedupKey(
          dbKey, eventType, channel, refId, sellerId, buyerId, itemId, unitPrice, true);
      pending = consumePendingEvent(dbKey, 0L, key);
      if (pending != null && !pending.tryClaim()) {
        return;
      }
    }
    try {
      insertAuditRow(
          conn, eventType, channel, refId, sellerId, buyerId, itemId,
          unitPrice, referencePrice, deviationRatio, blocked, detail, createdAt);
    } finally {
      if (pending != null) {
        pending.done.complete(null);
      }
    }
  }

  private static void insertAuditRow(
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
    logSameAccountBlockedWithId(conn, channel, sellerId, buyerId, refId);
  }

  static long logSameAccountBlockedWithId(
      Connection conn, String channel, long sellerId, long buyerId, long refId) throws SQLException {
    LOG.warn("[market-audit] event=SAME_ACCOUNT_BLOCK channel={} refId={} sellerId={} buyerId={}",
        channel, refId, sellerId, buyerId);
    return enqueueOutOfTxAuditEvent(
        conn, "SAME_ACCOUNT_BLOCK", channel, refId, sellerId, buyerId, "",
        0L, 0L, 0.0, true, "same account wash-trade blocked", System.currentTimeMillis());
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
        long eventId = enqueueOutOfTxAuditEvent(
            conn, "ABNORMAL_PRICE", channel, refId, sellerId, buyerId, itemId,
            unitPrice, referencePrice, ratio, true, "hard-blocked by price deviation threshold",
            settledAt);
        throw new AbnormalPriceBlockedException(
            channel, refId, sellerId, buyerId, itemId, unitPrice, referencePrice, ratio, eventId);
      }
      if (warnThreshold > 0.0 && ratio >= warnThreshold) {
        LOG.warn(
            "[market-audit] event=ABNORMAL_PRICE channel={} refId={} item={} unit={} ref={} ratio={}",
            channel, refId, itemId, unitPrice, referencePrice, ratio);
        insertAuditRow(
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
    int violations = 0;
    String sql =
        "SELECT o.order_id, o.gold_amount, COALESCE(e.gold, 0)"
            + " FROM p12_cash_exchange_order o"
            + " LEFT JOIN economy_cash_escrow e ON e.order_id = o.order_id"
            + " WHERE o.status = 'LISTED'";
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        checked++;
        long listedGold = rs.getLong(2);
        long escrowedGold = rs.getLong(3);
        if (!verifyCashExchangeConservation(listedGold, 0L, 0L, 0L, 0L, 0L, 0L, 0L, escrowedGold, 0L)) {
          violations++;
          LOG.warn("[market-audit] Cash exchange conservation mismatch: orderId={} listed={} escrow={}",
              rs.getLong(1), listedGold, escrowedGold);
        }
      }
    }
    return new int[] {checked, violations};
  }

  private static int[] inspectBettingConservation(Connection conn) throws SQLException {
    int checked = 0;
    int violations = 0;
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
        long actualPayout = hasJournal ? queryRoundJournalPayout(conn, roundId) : 0L;
        if (!verifyBettingPoolConservation(totalPool, actualPayout, feeCollected)) {
          violations++;
          LOG.warn("[market-audit] Betting pool conservation mismatch: roundId={} pool={} payout={} fee={}",
              roundId, totalPool, actualPayout, feeCollected);
        }
      }
    }
    return new int[] {checked, violations};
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
