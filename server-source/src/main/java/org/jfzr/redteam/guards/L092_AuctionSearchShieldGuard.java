// 【职责】提供拍卖检索统一只读引擎：SQL 条件与分页下推、单次批量附魔预载、有界 LRU 快照缓存与写锁规避门面。
// 【上下游】由 AuctionMarket.lookup 与 Phase9GameplayRouter 唯一接线调用；L092_PennyFloodAndWindowGuard 检索门面亦委托至此。
// 【线程模型与不变量】32 路分段单飞锁 + 有界 LRU 缓存锁（严格顺序防死锁）；只读路径永不触发 BEGIN IMMEDIATE，筛选/排序/分页与原版 100% 一致。
// 【修改后的验证入口】编译 server-source/build.py 并运行 L092_AuctionSniperBotWarfareTest_PR1260 与 L092_AuctionSniperBotWarfareTest_PR1252。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.protocol.Phase9Wire.Request;

/**
 * Unified L092 read-only auction search shield: SQL WHERE/ORDER/LIMIT pushdown (zero 128/256
 * occlusion), single-query batched enchant loading for matched rows, and bounded LRU snapshot cache.
 */
public final class L092_AuctionSearchShieldGuard {
  public static final String TTL_MILLIS_PROP = "jfzr.l092.searchSnapshotTtlMs";
  public static final String MAX_CACHE_ENTRIES_PROP = "jfzr.l092.searchCacheMaxEntries";
  public static final long DEFAULT_TTL_MILLIS = 500L;
  public static final long MAX_TTL_MILLIS = 10_000L;
  public static final int DEFAULT_MAX_CACHE_ENTRIES = 1024;
  public static final long FULL_LISTING_OFFSET = 1_000_000_000L;
  private static final int ENCHANT_BATCH_CHUNK_SIZE = 256;
  private static final int LOCK_STRIPES = 32;
  private static final List<String> GRADES =
      List.of("LOW", "MIDDLE", "HIGH", "RARE", "LEGENDARY", "MYTH");
  private static final Set<Integer> READ_ONLY_AUCTION_OPCODES =
      Set.of(0x4498, 0x3894, 0xB1CA, 0x5D37);
  private static final List<String> ENCHANT_TABLES =
      List.of("character_item_enchants", "economy_escrow_enchants", "market_item_enchants");

  public record ProductSnapshot(
      long id, String seller, String category, String item, int level, int grade,
      long price, int stock, long expires, int enhanceLevel, double durability,
      String optionChoice, Map<Integer, String> enchants) {
    public ProductSnapshot {
      seller = seller == null ? "" : seller;
      category = category == null ? "" : category;
      item = item == null ? "" : item;
      optionChoice = optionChoice == null ? "" : optionChoice;
      enchants = enchants == null ? Map.of() : Map.copyOf(enchants);
    }
  }

  public record SearchView(
      List<ProductSnapshot> rows, int pages, long id, int contracts,
      long price, int quantity, double mean, long minimum) {
    public static SearchView none() {
      return new SearchView(List.of(), 0, 0L, 0, 0L, 0, 0.0, 0L);
    }
  }

  public record PageSlice(
      List<ProductSnapshot> rows, int totalPages, int totalMatched, int scannedCandidates) {
    public static PageSlice empty() {
      return new PageSlice(List.of(), 0, 0, 0);
    }
  }

  public record SearchFilter(
      int pageSize, int pageNumber, String categoryPrefix, int grade, int minLevel,
      int maxLevel, int minEnhance, String term, boolean substringMatch, int sortMode,
      Map<String, Float> options) {
    public SearchFilter {
      categoryPrefix = categoryPrefix == null ? "" : categoryPrefix;
      term = term == null ? "" : term;
      options = options == null ? Map.of() : Map.copyOf(options);
    }

    public static SearchFilter fromRequest(Request request) {
      Objects.requireNonNull(request, "request");
      return new SearchFilter(
          request.i(0), request.i(1), request.text(2), request.i(3), request.i(4),
          request.i(5), request.i(6), request.text(8), request.i(11) != 0,
          request.i(9), request.map(10));
    }
  }

  public record Metrics(
      long cacheHits, long cacheMisses, long batchEnchantQueries,
      long writeLocksAvoided, long invalidations) {}

  private record CacheKey(
      long epochBucket, boolean auctionEnabled, int pageSize, int pageNumber,
      String categoryPrefix, int grade, int minLevel, int maxLevel, int minEnhance,
      String normalizedTerm, boolean substringMatch, int sortMode, Map<String, Float> options) {
    static CacheKey of(long epochBucket, boolean auctionEnabled, SearchFilter f) {
      return new CacheKey(
          epochBucket, auctionEnabled, f.pageSize(), f.pageNumber(), f.categoryPrefix(),
          f.grade(), f.minLevel(), f.maxLevel(), f.minEnhance(),
          f.term().trim().toLowerCase(Locale.ROOT), f.substringMatch(), f.sortMode(), f.options());
    }
  }

  private record CachedSearchView(long expiresAtNanos, SearchView view) {}

  private record RawListing(
      long id, String seller, String category, String item, int level, int grade,
      long price, int stock, long expires, int enhanceLevel, double durability,
      String optionChoice) {}

  private record TargetListing(String item, long price, int stock) {}

  @FunctionalInterface
  public interface ReadAction<T> {
    T apply(Connection conn) throws Exception;
  }

  private final long ttlNanos;
  private final int maxCacheEntries;
  private final ReentrantLock cacheLock = new ReentrantLock();
  private final LinkedHashMap<CacheKey, CachedSearchView> cache;
  private final ReentrantLock[] stripes = new ReentrantLock[LOCK_STRIPES];
  private final AtomicLong invalidationSeq = new AtomicLong();
  private final LongAdder cacheHits = new LongAdder();
  private final LongAdder cacheMisses = new LongAdder();
  private final LongAdder batchEnchantQueries = new LongAdder();
  private final LongAdder writeLocksAvoided = new LongAdder();
  private final LongAdder invalidations = new LongAdder();
  private volatile long rotatedEpoch = -1L;

  public L092_AuctionSearchShieldGuard() {
    this(configuredTtlMillis(), configuredMaxCacheEntries());
  }

  public L092_AuctionSearchShieldGuard(long ttlMillis) {
    this(ttlMillis, configuredMaxCacheEntries());
  }

  public L092_AuctionSearchShieldGuard(long ttlMillis, int maxCacheEntries) {
    long clampedTtl = Math.max(0L, Math.min(MAX_TTL_MILLIS, ttlMillis));
    this.ttlNanos = clampedTtl * 1_000_000L;
    this.maxCacheEntries = Math.max(1, maxCacheEntries);
    this.cache = new LinkedHashMap<>(64, 0.75f, true) {
      @Override
      protected boolean removeEldestEntry(Map.Entry<CacheKey, CachedSearchView> eldest) {
        return size() > L092_AuctionSearchShieldGuard.this.maxCacheEntries;
      }
    };
    for (int i = 0; i < LOCK_STRIPES; i++) {
      stripes[i] = new ReentrantLock();
    }
  }

  public static long configuredTtlMillis() {
    long raw = Long.getLong(TTL_MILLIS_PROP, DEFAULT_TTL_MILLIS);
    return Math.max(0L, Math.min(MAX_TTL_MILLIS, raw));
  }

  public static int configuredMaxCacheEntries() {
    int raw = Integer.getInteger(MAX_CACHE_ENTRIES_PROP, DEFAULT_MAX_CACHE_ENTRIES);
    return Math.max(1, raw);
  }

  public static boolean isReadOnlyAuctionOpcode(int opcode) {
    return READ_ONLY_AUCTION_OPCODES.contains(opcode);
  }

  public static boolean shouldSkipObserveWrite(int opcode) {
    return READ_ONLY_AUCTION_OPCODES.contains(opcode);
  }

  public Metrics metrics() {
    return new Metrics(
        cacheHits.sum(), cacheMisses.sum(), batchEnchantQueries.sum(),
        writeLocksAvoided.sum(), invalidations.sum());
  }

  public int cacheSize() {
    cacheLock.lock();
    try {
      return cache.size();
    } finally {
      cacheLock.unlock();
    }
  }

  public int maxCacheEntries() {
    return maxCacheEntries;
  }

  public void invalidateCategory(String category) {
    invalidationSeq.incrementAndGet();
    invalidations.increment();
    String target = category == null ? "" : category.trim();
    cacheLock.lock();
    try {
      if (target.isEmpty()) {
        cache.clear();
      } else {
        cache.keySet().removeIf(k -> matchesCategoryRelation(k.categoryPrefix(), target));
      }
    } finally {
      cacheLock.unlock();
    }
  }

  public void invalidateAll() {
    invalidationSeq.incrementAndGet();
    invalidations.increment();
    cacheLock.lock();
    try {
      cache.clear();
    } finally {
      cacheLock.unlock();
    }
  }

  private static boolean matchesCategoryRelation(String cachedPrefix, String targetCategory) {
    return cachedPrefix.isEmpty()
        || cachedPrefix.startsWith(targetCategory)
        || targetCategory.startsWith(cachedPrefix);
  }

  public SearchView searchReadOnly(
      Database db, SqliteWriteBatchEngine lane, long nowSec, Request request) throws Exception {
    Objects.requireNonNull(request, "request");
    return searchReadOnly(db, lane, nowSec, SearchFilter.fromRequest(request));
  }

  public SearchView searchReadOnly(
      Database db, SqliteWriteBatchEngine lane, long nowSec, SearchFilter filter) throws Exception {
    Objects.requireNonNull(db, "db");
    Objects.requireNonNull(filter, "filter");
    validateFilter(filter);
    writeLocksAvoided.add(2L);
    long epochBucket = Math.max(0L, nowSec) / 1800L;
    boolean auctionEnabled = Phase9Auction.isEnabled();
    CacheKey key = CacheKey.of(epochBucket, auctionEnabled, filter);

    SearchView hit = getFreshCached(key, System.nanoTime());
    if (hit != null) {
      cacheHits.increment();
      return hit;
    }
    ReentrantLock stripe = stripes[Math.floorMod(key.hashCode(), LOCK_STRIPES)];
    stripe.lock();
    try {
      hit = getFreshCached(key, System.nanoTime());
      if (hit != null) {
        cacheHits.increment();
        return hit;
      }
      cacheMisses.increment();
      long seqBefore = invalidationSeq.get();
      SearchView loaded = runReadOnly(
          db, lane, conn -> queryUnifiedPage(conn, nowSec, auctionEnabled, filter));
      if (ttlNanos > 0L && invalidationSeq.get() == seqBefore) {
        putCached(key, new CachedSearchView(System.nanoTime() + ttlNanos, loaded));
      }
      return loaded;
    } finally {
      stripe.unlock();
    }
  }

  private SearchView getFreshCached(CacheKey key, long nowNanos) {
    if (ttlNanos <= 0L) {
      return null;
    }
    cacheLock.lock();
    try {
      CachedSearchView entry = cache.get(key);
      if (entry == null || nowNanos >= entry.expiresAtNanos()) {
        if (entry != null) {
          cache.remove(key);
        }
        return null;
      }
      return entry.view();
    } finally {
      cacheLock.unlock();
    }
  }

  private void putCached(CacheKey key, CachedSearchView entry) {
    cacheLock.lock();
    try {
      cache.put(key, entry);
    } finally {
      cacheLock.unlock();
    }
  }

  public SearchView statsByProductIdReadOnly(
      Database db, SqliteWriteBatchEngine lane, long nowSec, long productId) throws Exception {
    Objects.requireNonNull(db, "db");
    writeLocksAvoided.add(2L);
    boolean auctionEnabled = Phase9Auction.isEnabled();
    return runReadOnly(db, lane, conn -> queryStatsByProductId(conn, nowSec, auctionEnabled, productId));
  }

  public boolean isMarketEpochReadyReadOnly(
      Database db, SqliteWriteBatchEngine lane, long nowSec) throws Exception {
    long epoch = Math.max(0L, nowSec) / 1800L;
    if (rotatedEpoch == epoch) {
      return true;
    }
    boolean ready = runReadOnly(db, lane, conn -> hasMarketRowsForEpoch(conn, epoch));
    if (ready) {
      rotatedEpoch = epoch;
    }
    return ready;
  }

  public static <T> T runReadOnly(Database db, SqliteWriteBatchEngine lane, ReadAction<T> action)
      throws Exception {
    if (lane != null) {
      return lane.read(action::apply);
    }
    try (Connection conn = db.open()) {
      return action.apply(conn);
    }
  }

  private static boolean hasMarketRowsForEpoch(Connection conn, long epoch) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement("SELECT 1 FROM p9_market WHERE epoch=? LIMIT 1")) {
      stmt.setLong(1, epoch);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next();
      }
    }
  }

  /**
   * Unified unoccluded full-listing query entry (SQL WHERE/ORDER/LIMIT pushdown + single-query
   * batch enchant loading). Shared by L092_PennyFloodAndWindowGuard compatibility facade.
   */
  public static PageSlice queryFullListingsUnoccluded(
      Connection conn, boolean mine, long ownerId, long nowSec, SearchFilter filter)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    Objects.requireNonNull(filter, "filter");
    validateFilter(filter);
    if (!TradeModels.tableExists(conn, "auction_listings") || filter.grade() >= GRADES.size()) {
      return PageSlice.empty();
    }
    List<Object> baseParams = new ArrayList<>();
    StringBuilder cte = new StringBuilder("WITH unified AS (");
    appendFullAuctionBranch(cte, baseParams, mine, ownerId, nowSec);
    cte.append(") ");
    return executePagedQuery(conn, cte.toString(), baseParams, filter, null);
  }

  private SearchView queryUnifiedPage(
      Connection conn, long nowSec, boolean auctionEnabled, SearchFilter filter)
      throws SQLException {
    if (filter.grade() >= GRADES.size()) {
      return SearchView.none();
    }
    boolean includeBase = filter.minEnhance() <= 0;
    boolean hasAuction = auctionEnabled && TradeModels.tableExists(conn, "auction_listings");
    if (!includeBase && !hasAuction) {
      return SearchView.none();
    }
    List<Object> baseParams = new ArrayList<>();
    String cte = buildUnifiedCte(nowSec, auctionEnabled, includeBase, hasAuction, baseParams);
    PageSlice slice = executePagedQuery(conn, cte, baseParams, filter, batchEnchantQueries);
    return new SearchView(slice.rows(), slice.totalPages(), 0L, 0, 0L, 0, 0.0, 0L);
  }

  private static String buildUnifiedCte(
      long nowSec, boolean auctionEnabled, boolean includeBase, boolean hasAuction,
      List<Object> params) {
    long epoch = Math.max(0L, nowSec) / 1800L;
    StringBuilder cte = new StringBuilder("WITH unified AS (");
    boolean needUnion = false;
    if (includeBase) {
      cte.append("SELECT o.oid AS id,'P9' AS seller,coalesce(i.MarketCategory,'') AS category,")
          .append("o.item AS item,coalesce(i.ItemLevel,0) AS level,coalesce(i.Grade,'LOW') AS grade,")
          .append("o.price AS price,o.stock AS stock,(o.epoch+1)*1800 AS expires,")
          .append("0 AS enhance_level,0.0 AS durability,'' AS option_choice ")
          .append("FROM p9_market o ")
          .append("JOIN ItemInfo i ON i.rowid=(SELECT min(rowid) FROM ItemInfo WHERE Id=o.item) ")
          .append("WHERE o.epoch=? AND o.stock>0");
      params.add(epoch);
      needUnion = true;
      if (auctionEnabled) {
        cte.append(" UNION ALL ")
            .append("SELECT -t.oid AS id,g.name AS seller,coalesce(i.MarketCategory,'') AS category,")
            .append("t.item AS item,coalesce(i.ItemLevel,0) AS level,coalesce(i.Grade,'LOW') AS grade,")
            .append("t.price AS price,t.qty AS stock,t.expires AS expires,")
            .append("0 AS enhance_level,0.0 AS durability,'' AS option_choice ")
            .append("FROM p9_trades t JOIN game_character g ON t.owner=g.id ")
            .append("JOIN ItemInfo i ON i.rowid=(SELECT min(rowid) FROM ItemInfo WHERE Id=t.item) ")
            .append("WHERE t.expires>? AND t.qty>0");
        params.add(nowSec);
      }
    }
    if (hasAuction) {
      if (needUnion) {
        cte.append(" UNION ALL ");
      }
      appendFullAuctionBranch(cte, params, false, 0L, nowSec);
    }
    return cte.append(") ").toString();
  }

  private static void appendFullAuctionBranch(
      StringBuilder sql, List<Object> params, boolean mine, long ownerId, long nowSec) {
    sql.append("SELECT -").append(FULL_LISTING_OFFSET).append(" - a.listing_id AS id,")
        .append("COALESCE(g.name,'') AS seller,a.category AS category,a.item_id AS item,")
        .append("a.item_level AS level,COALESCE(a.grade,'LOW') AS grade,")
        .append("CASE WHEN a.buyout_price>0 THEN a.buyout_price ELSE a.start_bid END AS price,")
        .append("a.stack_count AS stock,a.expires_at AS expires,")
        .append("COALESCE(a.enhance_level,0) AS enhance_level,")
        .append("COALESCE(a.durability,0) AS durability,")
        .append("COALESCE(a.option_choice,'') AS option_choice ")
        .append("FROM auction_listings a JOIN game_character g ON g.id=a.seller_id ")
        .append("WHERE a.status='ACTIVE' AND ");
    if (mine) {
      sql.append("a.seller_id=?");
      params.add(ownerId);
    } else {
      sql.append("a.expires_at>?");
      params.add(nowSec);
    }
  }

  private static PageSlice executePagedQuery(
      Connection conn, String cte, List<Object> baseParams, SearchFilter filter,
      LongAdder enchantCounter) throws SQLException {
    StringBuilder where = new StringBuilder(" WHERE 1=1");
    List<Object> whereParams = new ArrayList<>();
    appendFilterPredicates(where, whereParams, filter);
    String orderBy = orderByClause(filter.sortMode());

    if (!hasEffectiveOptions(filter.options())) {
      return executeSqlPaged(conn, cte, baseParams, where.toString(), whereParams, orderBy, filter, enchantCounter);
    }
    return executeOptionFiltered(conn, cte, baseParams, where.toString(), whereParams, orderBy, filter, enchantCounter);
  }

  private static PageSlice executeSqlPaged(
      Connection conn, String cte, List<Object> baseParams, String where, List<Object> whereParams,
      String orderBy, SearchFilter filter, LongAdder enchantCounter) throws SQLException {
    int limit = filter.pageSize();
    int offset = limit * (filter.pageNumber() - 1);
    String sql = cte
        + "SELECT id,seller,category,item,level,grade,price,stock,expires,"
        + "enhance_level,durability,option_choice,COUNT(*) OVER() AS total_count "
        + "FROM unified" + where + orderBy + " LIMIT ? OFFSET ?";
    List<Object> params = new ArrayList<>(baseParams.size() + whereParams.size() + 2);
    params.addAll(baseParams);
    params.addAll(whereParams);
    params.add(limit);
    params.add(offset);

    List<RawListing> raw = new ArrayList<>();
    int totalMatched = 0;
    try (PreparedStatement stmt = prepare(conn, sql, params);
        ResultSet rs = stmt.executeQuery()) {
      while (rs.next()) {
        raw.add(readRawListing(rs));
        totalMatched = rs.getInt(13);
      }
    }
    if (raw.isEmpty() && offset > 0) {
      totalMatched = countTotalMatches(conn, cte, baseParams, where, whereParams);
    }
    List<ProductSnapshot> pageRows = hydrateEnchants(conn, raw, enchantCounter);
    int totalPages = (totalMatched + limit - 1) / limit;
    return new PageSlice(pageRows, totalPages, totalMatched, raw.size());
  }

  private static PageSlice executeOptionFiltered(
      Connection conn, String cte, List<Object> baseParams, String where, List<Object> whereParams,
      String orderBy, SearchFilter filter, LongAdder enchantCounter) throws SQLException {
    String sql = cte
        + "SELECT id,seller,category,item,level,grade,price,stock,expires,"
        + "enhance_level,durability,option_choice FROM unified" + where + orderBy;
    List<Object> params = new ArrayList<>(baseParams.size() + whereParams.size());
    params.addAll(baseParams);
    params.addAll(whereParams);

    List<RawListing> raw = new ArrayList<>();
    try (PreparedStatement stmt = prepare(conn, sql, params);
        ResultSet rs = stmt.executeQuery()) {
      while (rs.next()) {
        raw.add(readRawListing(rs));
      }
    }
    List<ProductSnapshot> hydrated = hydrateEnchants(conn, raw, enchantCounter);
    List<ProductSnapshot> matched = new ArrayList<>();
    for (ProductSnapshot p : hydrated) {
      if (matchesOptionList(p, filter.options())) {
        matched.add(p);
      }
    }
    int size = filter.pageSize();
    int totalMatched = matched.size();
    int totalPages = (totalMatched + size - 1) / size;
    int start = Math.min(totalMatched, size * (filter.pageNumber() - 1));
    int end = Math.min(totalMatched, start + size);
    return new PageSlice(List.copyOf(matched.subList(start, end)), totalPages, totalMatched, raw.size());
  }

  private static int countTotalMatches(
      Connection conn, String cte, List<Object> baseParams, String where, List<Object> whereParams)
      throws SQLException {
    String sql = cte + "SELECT COUNT(*) FROM unified" + where;
    List<Object> params = new ArrayList<>(baseParams.size() + whereParams.size());
    params.addAll(baseParams);
    params.addAll(whereParams);
    try (PreparedStatement stmt = prepare(conn, sql, params);
        ResultSet rs = stmt.executeQuery()) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static void appendFilterPredicates(
      StringBuilder where, List<Object> params, SearchFilter f) {
    if (!f.categoryPrefix().isEmpty()) {
      where.append(" AND substr(category,1,?)=?");
      params.add(f.categoryPrefix().length());
      params.add(f.categoryPrefix());
    }
    if (f.grade() > 0) {
      where.append(" AND grade=?");
      params.add(GRADES.get(f.grade()));
    }
    if (f.minLevel() > 0) {
      where.append(" AND level>=?");
      params.add(f.minLevel());
    }
    if (f.maxLevel() > 0) {
      where.append(" AND level<=?");
      params.add(f.maxLevel());
    }
    if (f.minEnhance() > 0) {
      where.append(" AND enhance_level>=?");
      params.add(f.minEnhance());
    }
    String term = f.term().trim().toLowerCase(Locale.ROOT);
    if (!term.isEmpty()) {
      where.append(f.substringMatch() ? " AND instr(LOWER(item),?)>0" : " AND LOWER(item)=?");
      params.add(term);
    }
  }

  private static String orderByClause(int sortMode) {
    return switch (sortMode) {
      case 0 -> " ORDER BY price ASC, id ASC";
      case 1 -> " ORDER BY price DESC, id ASC";
      case 2 -> " ORDER BY level ASC, id ASC";
      default -> " ORDER BY level DESC, id ASC";
    };
  }

  private static RawListing readRawListing(ResultSet rs) throws SQLException {
    return new RawListing(
        rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
        rs.getInt(5), parseGrade(rs.getString(6)), rs.getLong(7), rs.getInt(8),
        rs.getLong(9), rs.getInt(10), rs.getDouble(11), rs.getString(12));
  }

  private static List<ProductSnapshot> hydrateEnchants(
      Connection conn, List<RawListing> raw, LongAdder enchantCounter) throws SQLException {
    if (raw.isEmpty()) {
      return List.of();
    }
    List<Long> fullIds = new ArrayList<>();
    for (RawListing r : raw) {
      if (r.id() < -FULL_LISTING_OFFSET) {
        fullIds.add(r.id());
      }
    }
    Map<Long, Map<Integer, String>> enchants = Map.of();
    if (!fullIds.isEmpty()) {
      enchants = batchLoadMarketEnchantIds(conn, fullIds);
      if (enchantCounter != null) {
        enchantCounter.increment();
      }
    }
    List<ProductSnapshot> out = new ArrayList<>(raw.size());
    for (RawListing r : raw) {
      out.add(new ProductSnapshot(
          r.id(), r.seller(), r.category(), r.item(), r.level(), r.grade(), r.price(),
          r.stock(), r.expires(), r.enhanceLevel(), r.durability(), r.optionChoice(),
          enchants.getOrDefault(r.id(), Map.of())));
    }
    return List.copyOf(out);
  }

  private static SearchView queryStatsByProductId(
      Connection conn, long nowSec, boolean auctionEnabled, long productId) throws SQLException {
    boolean hasAuction = auctionEnabled && TradeModels.tableExists(conn, "auction_listings");
    TargetListing target = findTargetListing(conn, nowSec, auctionEnabled, hasAuction, productId);
    if (target == null) {
      throw new IllegalArgumentException("expired product");
    }
    List<Object> params = new ArrayList<>();
    String cte = buildUnifiedCte(nowSec, auctionEnabled, true, hasAuction, params);
    String sql = cte + "SELECT COUNT(*), COALESCE(AVG(price),0.0), COALESCE(MIN(price),0) FROM unified WHERE item=?";
    params.add(target.item());
    try (PreparedStatement stmt = prepare(conn, sql, params);
        ResultSet rs = stmt.executeQuery()) {
      if (!rs.next()) {
        return new SearchView(List.of(), 0, productId, 0, target.price(), target.stock(), 0.0, 0L);
      }
      int count = rs.getInt(1);
      double mean = count > 0 ? rs.getDouble(2) : 0.0;
      long min = count > 0 ? rs.getLong(3) : 0L;
      return new SearchView(List.of(), 0, productId, count, target.price(), target.stock(), mean, min);
    }
  }

  private static TargetListing findTargetListing(
      Connection conn, long nowSec, boolean auctionEnabled, boolean hasAuction, long productId)
      throws SQLException {
    if (productId < -FULL_LISTING_OFFSET) {
      if (!hasAuction) {
        return null;
      }
      String sql = "SELECT item_id, CASE WHEN buyout_price>0 THEN buyout_price ELSE start_bid END, stack_count "
          + "FROM auction_listings WHERE listing_id=? AND status='ACTIVE' AND expires_at>? LIMIT 1";
      return queryTarget(conn, sql, List.of(-productId - FULL_LISTING_OFFSET, nowSec));
    }
    if (productId < 0L) {
      if (!auctionEnabled) {
        return null;
      }
      return queryTarget(
          conn, "SELECT item, price, qty FROM p9_trades WHERE oid=? AND expires>? AND qty>0 LIMIT 1",
          List.of(-productId, nowSec));
    }
    long epoch = Math.max(0L, nowSec) / 1800L;
    return queryTarget(
        conn, "SELECT item, price, stock FROM p9_market WHERE oid=? AND epoch=? AND stock>0 LIMIT 1",
        List.of(productId, epoch));
  }

  private static TargetListing queryTarget(Connection conn, String sql, List<Object> params)
      throws SQLException {
    try (PreparedStatement stmt = prepare(conn, sql, params);
        ResultSet rs = stmt.executeQuery()) {
      return rs.next() ? new TargetListing(rs.getString(1), rs.getLong(2), rs.getInt(3)) : null;
    }
  }

  private static PreparedStatement prepare(Connection conn, String sql, List<Object> params)
      throws SQLException {
    PreparedStatement stmt = conn.prepareStatement(sql);
    for (int i = 0; i < params.size(); i++) {
      stmt.setObject(i + 1, params.get(i));
    }
    return stmt;
  }

  /**
   * Batch-loads market enchant IDs for all requested product IDs in a single unified IN (...) query
   * per chunk across existing enchant tables, preserving exact slot override precedence.
   */
  public static Map<Long, Map<Integer, String>> batchLoadMarketEnchantIds(
      Connection conn, Collection<Long> marketProductIds) throws SQLException {
    if (conn == null || marketProductIds == null || marketProductIds.isEmpty()) {
      return Map.of();
    }
    List<Long> validIds = collectValidIds(marketProductIds);
    if (validIds.isEmpty()) {
      return Map.of();
    }
    Map<Long, Map<Integer, String>> grouped = new LinkedHashMap<>(validIds.size());
    for (Long id : validIds) {
      grouped.put(id, new LinkedHashMap<>());
    }
    List<String> existingTables = new ArrayList<>(ENCHANT_TABLES.size());
    for (String table : ENCHANT_TABLES) {
      if (TradeModels.tableExists(conn, table)) {
        existingTables.add(table);
      }
    }
    if (!existingTables.isEmpty()) {
      readEnchantTablesUnified(conn, existingTables, validIds, grouped);
    }
    Map<Long, Map<Integer, String>> frozen = new LinkedHashMap<>(grouped.size());
    for (Map.Entry<Long, Map<Integer, String>> entry : grouped.entrySet()) {
      frozen.put(entry.getKey(), Map.copyOf(entry.getValue()));
    }
    return Collections.unmodifiableMap(frozen);
  }

  private static List<Long> collectValidIds(Collection<Long> ids) {
    Set<Long> dedup = new LinkedHashSet<>();
    for (Long id : ids) {
      if (id != null && id != 0L) {
        dedup.add(id);
      }
    }
    return List.copyOf(dedup);
  }

  private static void readEnchantTablesUnified(
      Connection conn, List<String> tables, List<Long> validIds,
      Map<Long, Map<Integer, String>> grouped) throws SQLException {
    for (int offset = 0; offset < validIds.size(); offset += ENCHANT_BATCH_CHUNK_SIZE) {
      List<Long> chunk = validIds.subList(offset, Math.min(validIds.size(), offset + ENCHANT_BATCH_CHUNK_SIZE));
      String placeholders = String.join(",", Collections.nCopies(chunk.size(), "?"));
      StringBuilder sql = new StringBuilder();
      for (int t = 0; t < tables.size(); t++) {
        if (t > 0) {
          sql.append(" UNION ALL ");
        }
        sql.append("SELECT ").append(t).append(" AS ord, market_product_id, slot_index, enchant_id FROM ")
            .append(tables.get(t)).append(" WHERE market_product_id IN (").append(placeholders).append(")");
      }
      sql.append(" ORDER BY ord, market_product_id, slot_index");
      try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
        int paramIdx = 1;
        for (int t = 0; t < tables.size(); t++) {
          for (Long id : chunk) {
            ps.setLong(paramIdx++, id);
          }
        }
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            Map<Integer, String> slotMap = grouped.get(rs.getLong(2));
            if (slotMap != null) {
              slotMap.put(rs.getInt(3), rs.getString(4));
            }
          }
        }
      }
    }
  }

  private static int parseGrade(String raw) {
    return Math.max(0, GRADES.indexOf(Objects.toString(raw, "LOW")));
  }

  private static void validateFilter(SearchFilter filter) {
    boolean valid = filter.pageSize() >= 1 && filter.pageSize() <= 24
        && filter.pageNumber() >= 1 && filter.pageNumber() <= 4096
        && filter.sortMode() >= 0 && filter.sortMode() <= 3;
    if (!valid) {
      throw new IllegalArgumentException("Invalid or out-of-order endgame action");
    }
  }

  public static SearchView filterSortAndPage(List<ProductSnapshot> all, SearchFilter filter) {
    validateFilter(filter);
    List<ProductSnapshot> matched = new ArrayList<>();
    for (ProductSnapshot product : all) {
      if (isVisible(product, filter)) {
        matched.add(product);
      }
    }
    Comparator<ProductSnapshot> base = filter.sortMode() < 2
        ? Comparator.comparingLong(ProductSnapshot::price)
        : Comparator.comparingInt(ProductSnapshot::level);
    Comparator<ProductSnapshot> ordered = filter.sortMode() % 2 == 1 ? base.reversed() : base;
    matched.sort(ordered.thenComparingLong(ProductSnapshot::id));
    int pages = (matched.size() + filter.pageSize() - 1) / filter.pageSize();
    int start = Math.min(matched.size(), filter.pageSize() * (filter.pageNumber() - 1));
    int end = Math.min(matched.size(), start + filter.pageSize());
    return new SearchView(List.copyOf(matched.subList(start, end)), pages, 0L, 0, 0L, 0, 0.0, 0L);
  }

  public static boolean isVisible(ProductSnapshot product, SearchFilter filter) {
    String term = filter.term().trim().toLowerCase(Locale.ROOT);
    String key = product.item().toLowerCase(Locale.ROOT);
    boolean termOk = term.isEmpty() || (filter.substringMatch() ? key.contains(term) : term.equals(key));
    return (filter.categoryPrefix().isEmpty() || product.category().startsWith(filter.categoryPrefix()))
        && (filter.grade() <= 0 || product.grade() == filter.grade())
        && (filter.minLevel() <= 0 || product.level() >= filter.minLevel())
        && (filter.maxLevel() <= 0 || product.level() <= filter.maxLevel())
        && (filter.minEnhance() <= 0 || product.enhanceLevel() >= filter.minEnhance())
        && matchesOptionList(product, filter.options())
        && termOk;
  }

  private static boolean hasEffectiveOptions(Map<String, Float> options) {
    if (options.isEmpty()) {
      return false;
    }
    for (String key : options.keySet()) {
      if (key != null && !key.trim().isEmpty()) {
        return true;
      }
    }
    return false;
  }

  private static boolean matchesOptionList(ProductSnapshot product, Map<String, Float> options) {
    if (options.isEmpty()) {
      return true;
    }
    List<String> tokens = parseOptionTokens(product.optionChoice());
    for (Map.Entry<String, Float> entry : options.entrySet()) {
      String needle = entry.getKey() == null ? "" : entry.getKey().trim();
      if (needle.isEmpty()) {
        continue;
      }
      float minVal = entry.getValue() == null ? 0f : entry.getValue();
      if (!matchesOptionCriterion(tokens, product.enchants(), needle, minVal)) {
        return false;
      }
    }
    return true;
  }

  private static boolean matchesOptionCriterion(
      List<String> tokens, Map<Integer, String> enchants, String needle, float minVal) {
    for (String token : tokens) {
      if (matchesOptionToken(token, needle, minVal)) {
        return true;
      }
    }
    for (String enchantId : enchants.values()) {
      if (enchantId != null && enchantId.trim().equalsIgnoreCase(needle)) {
        return true;
      }
    }
    return false;
  }

  private static boolean matchesOptionToken(String token, String needle, float minVal) {
    if (token.equalsIgnoreCase(needle)) {
      return true;
    }
    int sep = Math.max(token.indexOf('='), token.indexOf(':'));
    if (sep <= 0 || sep >= token.length() - 1) {
      return false;
    }
    if (!token.substring(0, sep).trim().equalsIgnoreCase(needle)) {
      return false;
    }
    try {
      float parsed = Float.parseFloat(token.substring(sep + 1).trim());
      return Float.isFinite(parsed) && parsed >= minVal;
    } catch (NumberFormatException ignored) {
      return minVal <= 0f;
    }
  }

  private static List<String> parseOptionTokens(String raw) {
    if (raw == null || raw.isBlank()) {
      return List.of();
    }
    String[] parts = raw.split("[|,;]");
    List<String> tokens = new ArrayList<>(parts.length);
    for (String part : parts) {
      String trimmed = part.trim();
      if (!trimmed.isEmpty()) {
        tokens.add(trimmed);
      }
    }
    return tokens;
  }
}
