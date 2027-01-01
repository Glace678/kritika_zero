// 【职责】提供拍卖检索只读快照缓存、附魔批量预加载与写锁规避门面，阻断扫货洪峰拖垮正常查询。
// 【上下游】由 AuctionMarket.lookup 与 Phase9GameplayRouter 接线调用，依赖 Database/SqliteWriteBatchEngine 只读通道。
// 【线程模型与不变量】并发安全单飞加载与按类目失效；只读路径永不触发 BEGIN IMMEDIATE，筛选/排序/分页与原版 100% 一致。
// 【修改后的验证入口】编译 server-source/build.py 并运行 org.jfzr.loadlab.L092_AuctionSniperBotWarfareTest。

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
import java.util.LongSummaryStatistics;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.protocol.Phase9Wire.Request;

/**
 * Self-contained L092 defensive capsule isolating read-only auction search from SQLite write locks
 * and eliminating double N+1 enchant queries via chunked batch loading and short-TTL snapshots.
 */
public final class L092_AuctionSearchShieldGuard {
  public static final String TTL_MILLIS_PROP = "jfzr.l092.searchSnapshotTtlMs";
  public static final long DEFAULT_TTL_MILLIS = 500L;
  public static final long MAX_TTL_MILLIS = 10_000L;
  public static final long FULL_LISTING_OFFSET = 1_000_000_000L;
  private static final int ENCHANT_BATCH_CHUNK_SIZE = 256;
  private static final int LOCK_STRIPES = 32;
  private static final String ALL_CATEGORIES = "";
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

  private record RawFullListing(
      long displayedId, String seller, String category, String item, int level, int grade,
      long price, int stock, long expires, int enhanceLevel, double durability,
      String optionChoice) {}

  private record CachedSnapshot(
      long epochBucket, boolean auctionEnabled, long expiresAtNanos,
      List<ProductSnapshot> products) {}

  @FunctionalInterface
  public interface ReadAction<T> {
    T apply(Connection conn) throws Exception;
  }

  private final long ttlNanos;
  private final ConcurrentHashMap<String, CachedSnapshot> cache = new ConcurrentHashMap<>();
  private final ReentrantLock[] stripes = new ReentrantLock[LOCK_STRIPES];
  private final AtomicLong invalidationSeq = new AtomicLong();
  private final LongAdder cacheHits = new LongAdder();
  private final LongAdder cacheMisses = new LongAdder();
  private final LongAdder batchEnchantQueries = new LongAdder();
  private final LongAdder writeLocksAvoided = new LongAdder();
  private final LongAdder invalidations = new LongAdder();
  private volatile long rotatedEpoch = -1L;

  public L092_AuctionSearchShieldGuard() {
    this(configuredTtlMillis());
  }

  public L092_AuctionSearchShieldGuard(long ttlMillis) {
    long clamped = Math.max(0L, Math.min(MAX_TTL_MILLIS, ttlMillis));
    this.ttlNanos = clamped * 1_000_000L;
    for (int i = 0; i < LOCK_STRIPES; i++) {
      stripes[i] = new ReentrantLock();
    }
  }

  public static long configuredTtlMillis() {
    long raw = Long.getLong(TTL_MILLIS_PROP, DEFAULT_TTL_MILLIS);
    return Math.max(0L, Math.min(MAX_TTL_MILLIS, raw));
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

  public void invalidateCategory(String category) {
    invalidationSeq.incrementAndGet();
    invalidations.increment();
    String target = category == null ? "" : category.trim();
    if (target.isEmpty()) {
      cache.clear();
      return;
    }
    cache.keySet().removeIf(key -> matchesCategoryRelation(key, target));
  }

  public void invalidateAll() {
    invalidationSeq.incrementAndGet();
    invalidations.increment();
    cache.clear();
  }

  private static boolean matchesCategoryRelation(String cachedKey, String targetCategory) {
    return cachedKey.isEmpty()
        || cachedKey.startsWith(targetCategory)
        || targetCategory.startsWith(cachedKey);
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
    List<ProductSnapshot> snapshot =
        loadOrGetSnapshot(
            db, lane, nowSec, epochBucket, Phase9Auction.isEnabled(), filter.categoryPrefix());
    return filterSortAndPage(snapshot, filter);
  }

  public SearchView statsByProductIdReadOnly(
      Database db, SqliteWriteBatchEngine lane, long nowSec, long productId) throws Exception {
    Objects.requireNonNull(db, "db");
    writeLocksAvoided.add(2L);
    long epochBucket = Math.max(0L, nowSec) / 1800L;
    List<ProductSnapshot> all =
        loadOrGetSnapshot(db, lane, nowSec, epochBucket, Phase9Auction.isEnabled(), ALL_CATEGORIES);
    for (ProductSnapshot product : all) {
      if (product.id() == productId) {
        return computeStats(all, product.item(), product.id(), product.price(), product.stock());
      }
    }
    throw new IllegalArgumentException("expired product");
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

  private List<ProductSnapshot> loadOrGetSnapshot(
      Database db, SqliteWriteBatchEngine lane, long nowSec,
      long epochBucket, boolean auctionEnabled, String cacheKey) throws Exception {
    CachedSnapshot hit = freshEntry(cacheKey, epochBucket, auctionEnabled, System.nanoTime());
    if (hit != null) {
      cacheHits.increment();
      return hit.products();
    }
    ReentrantLock lock = stripes[Math.floorMod(cacheKey.hashCode(), LOCK_STRIPES)];
    lock.lock();
    try {
      hit = freshEntry(cacheKey, epochBucket, auctionEnabled, System.nanoTime());
      if (hit != null) {
        cacheHits.increment();
        return hit.products();
      }
      cacheMisses.increment();
      long seqBefore = invalidationSeq.get();
      List<ProductSnapshot> loaded =
          runReadOnly(db, lane, conn -> querySnapshotProducts(conn, nowSec, auctionEnabled, cacheKey));
      if (ttlNanos > 0L && invalidationSeq.get() == seqBefore) {
        cache.put(
            cacheKey,
            new CachedSnapshot(epochBucket, auctionEnabled, System.nanoTime() + ttlNanos, loaded));
      }
      return loaded;
    } finally {
      lock.unlock();
    }
  }

  private CachedSnapshot freshEntry(
      String key, long epochBucket, boolean auctionEnabled, long nowNanos) {
    if (ttlNanos <= 0L) {
      return null;
    }
    CachedSnapshot entry = cache.get(key);
    if (entry == null
        || entry.epochBucket() != epochBucket
        || entry.auctionEnabled() != auctionEnabled
        || nowNanos >= entry.expiresAtNanos()) {
      return null;
    }
    return entry;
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

  private List<ProductSnapshot> querySnapshotProducts(
      Connection conn, long nowSec, boolean auctionEnabled, String categoryPrefix)
      throws SQLException {
    List<ProductSnapshot> out = new ArrayList<>();
    loadBaseMarketProducts(conn, nowSec, auctionEnabled, out);
    if (auctionEnabled) {
      appendFullAuctionProductsBatch(conn, nowSec, categoryPrefix, out);
    }
    if (!categoryPrefix.isEmpty()) {
      out.removeIf(p -> !p.category().startsWith(categoryPrefix));
    }
    return List.copyOf(out);
  }

  private static void loadBaseMarketProducts(
      Connection conn, long nowSec, boolean auctionEnabled, List<ProductSnapshot> out)
      throws SQLException {
    String sql =
        auctionEnabled
            ? "WITH offers AS (SELECT -t.oid AS id,g.name AS seller,t.item,t.price,t.qty AS stock,"
                + "t.expires FROM p9_trades t JOIN game_character g ON t.owner=g.id WHERE t.expires>?"
                + " UNION ALL SELECT oid,'P9',item,price,stock,(epoch+1)*1800 FROM p9_market"
                + " WHERE epoch=?) SELECT o.id,o.seller,o.item,o.price,o.stock,o.expires,"
                + "coalesce(i.MarketCategory,''),coalesce(i.ItemLevel,0),i.Grade FROM offers o"
                + " JOIN ItemInfo i ON i.rowid=(SELECT min(rowid) FROM ItemInfo WHERE Id=o.item)"
                + " WHERE o.stock>0 ORDER BY o.id LIMIT 256"
            : "SELECT o.oid,'P9',o.item,o.price,o.stock,(o.epoch+1)*1800,"
                + "coalesce(i.MarketCategory,''),coalesce(i.ItemLevel,0),i.Grade FROM p9_market o"
                + " JOIN ItemInfo i ON i.rowid=(SELECT min(rowid) FROM ItemInfo WHERE Id=o.item)"
                + " WHERE o.epoch=? AND o.stock>0 ORDER BY o.oid LIMIT 256";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      long epoch = Math.max(0L, nowSec) / 1800L;
      if (auctionEnabled) {
        stmt.setLong(1, nowSec);
        stmt.setLong(2, epoch);
      } else {
        stmt.setLong(1, epoch);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          out.add(new ProductSnapshot(
              rows.getLong(1), rows.getString(2), rows.getString(7), rows.getString(3),
              rows.getInt(8), parseGrade(rows.getString(9)), rows.getLong(4), rows.getInt(5),
              rows.getLong(6), 0, 0.0, "", Map.of()));
        }
      }
    }
  }

  private void appendFullAuctionProductsBatch(
      Connection conn, long nowSec, String categoryPrefix, List<ProductSnapshot> out)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "auction_listings")) {
      return;
    }
    boolean hasCategory = categoryPrefix != null && !categoryPrefix.isEmpty();
    String categoryClause = hasCategory ? " AND a.category LIKE ? ESCAPE '\\'" : "";
    String sql =
        "SELECT -" + FULL_LISTING_OFFSET + " - a.listing_id, COALESCE(g.name,''), a.category,"
            + " a.item_id, a.item_level, a.grade,"
            + " CASE WHEN a.buyout_price>0 THEN a.buyout_price ELSE a.start_bid END,"
            + " a.stack_count, a.expires_at, COALESCE(a.enhance_level,0),"
            + " COALESCE(a.durability,0), COALESCE(a.option_choice,'')"
            + " FROM auction_listings a JOIN game_character g ON g.id=a.seller_id"
            + " WHERE a.status='ACTIVE' AND a.expires_at>?" + categoryClause
            + " ORDER BY a.listing_id";
    List<RawFullListing> raw = new ArrayList<>();
    List<Long> productIds = new ArrayList<>();
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, nowSec);
      if (hasCategory) {
        stmt.setString(2, escapeLike(categoryPrefix) + "%");
      }
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          long displayedId = rows.getLong(1);
          productIds.add(displayedId);
          raw.add(new RawFullListing(
              displayedId, rows.getString(2), rows.getString(3), rows.getString(4),
              rows.getInt(5), parseGrade(rows.getString(6)), rows.getLong(7), rows.getInt(8),
              rows.getLong(9), rows.getInt(10), rows.getDouble(11), rows.getString(12)));
        }
      }
    }
    if (raw.isEmpty()) {
      return;
    }
    Map<Long, Map<Integer, String>> enchantsByProduct = batchLoadMarketEnchantIds(conn, productIds);
    batchEnchantQueries.increment();
    for (RawFullListing r : raw) {
      out.add(new ProductSnapshot(
          r.displayedId(), r.seller(), r.category(), r.item(), r.level(), r.grade(), r.price(),
          r.stock(), r.expires(), r.enhanceLevel(), r.durability(), r.optionChoice(),
          enchantsByProduct.getOrDefault(r.displayedId(), Map.of())));
    }
  }

  private static String escapeLike(String value) {
    return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
  }

  /**
   * Batch-loads market enchant IDs for all requested product IDs in chunked IN (...) queries,
   * preserving exact slot precedence of EnchantWireQueries.queryMarketEnchantIds.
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
    for (String table : ENCHANT_TABLES) {
      if (TradeModels.tableExists(conn, table)) {
        readEnchantTableBatched(conn, table, validIds, grouped);
      }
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

  private static void readEnchantTableBatched(
      Connection conn, String table, List<Long> validIds,
      Map<Long, Map<Integer, String>> grouped) throws SQLException {
    for (int offset = 0; offset < validIds.size(); offset += ENCHANT_BATCH_CHUNK_SIZE) {
      List<Long> chunk = validIds.subList(offset, Math.min(validIds.size(), offset + ENCHANT_BATCH_CHUNK_SIZE));
      String placeholders = String.join(",", Collections.nCopies(chunk.size(), "?"));
      String sql = "SELECT market_product_id, slot_index, enchant_id FROM " + table
          + " WHERE market_product_id IN (" + placeholders + ") ORDER BY market_product_id, slot_index";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        for (int i = 0; i < chunk.size(); i++) {
          ps.setLong(i + 1, chunk.get(i));
        }
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            Map<Integer, String> slotMap = grouped.get(rs.getLong(1));
            if (slotMap != null) {
              slotMap.put(rs.getInt(2), rs.getString(3));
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

  private static SearchView computeStats(
      List<ProductSnapshot> all, String item, long id, long asking, int qty) {
    LongSummaryStatistics prices = all.stream()
        .filter(p -> item.equals(p.item()))
        .mapToLong(ProductSnapshot::price)
        .summaryStatistics();
    long minPrice = prices.getCount() > 0 ? prices.getMin() : 0L;
    return new SearchView(
        List.of(), 0, id, (int) prices.getCount(), asking, qty, prices.getAverage(), minPrice);
  }

  private static boolean isVisible(ProductSnapshot product, SearchFilter filter) {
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
