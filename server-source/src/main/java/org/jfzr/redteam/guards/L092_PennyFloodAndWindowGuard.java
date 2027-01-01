// 【职责】提供拍卖行账号级配额、低价刷屏上下架冷却、先过滤后分页检索适配器与历史清理建议。
// 【上下游】被 Phase9Auction/AuctionMarket 1行接线调用，读取 game_character/auction_listings/p9_trades。
// 【线程/不变量】线程安全；不修改既有税率与筛选语义，不禁止合法低价交易，仅节流高频刷屏并消除128窗遮蔽。
// 【验证入口】运行 server-source/src/test/java/org/jfzr/loadlab/L092_AuctionSniperBotWarfareTest.java 实弹复现测试。
package org.jfzr.redteam.guards;

import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.redteam.guards.L092_AuctionSearchShieldGuard.PageSlice;
import org.jfzr.redteam.guards.L092_AuctionSearchShieldGuard.ProductSnapshot;
import org.jfzr.redteam.guards.L092_AuctionSearchShieldGuard.SearchFilter;
import org.jfzr.redteam.guards.L092_AuctionSearchShieldGuard.SearchView;

/**
 * L092 guard capsule: enforces account-wide listing quotas, throttles 1-gold list/cancel floods,
 * reports CANCELLED/EXPIRED table bloat, and delegates unoccluded search to
 * {@link L092_AuctionSearchShieldGuard} as a compatibility facade.
 */
public final class L092_PennyFloodAndWindowGuard {
  public static final long FULL_LISTING_OFFSET = L092_AuctionSearchShieldGuard.FULL_LISTING_OFFSET;

  public record Policy(
      int maxActiveListingsPerAccount, long pennyThreshold, long pennyListCooldownSec,
      long pennyCancelCooldownSec, long windowSec, int pennyMaxOpsPerWindow,
      int normalListMaxOpsPerWindow, int normalCancelMaxOpsPerWindow,
      long cancelledRetentionSec, long cancelledWarnThreshold) {
    public Policy {
      if (maxActiveListingsPerAccount <= 0 || pennyThreshold < 1L || windowSec <= 0L
          || pennyListCooldownSec < 0L || pennyCancelCooldownSec < 0L
          || pennyMaxOpsPerWindow <= 0 || normalListMaxOpsPerWindow <= 0
          || normalCancelMaxOpsPerWindow <= 0 || cancelledRetentionSec <= 0L
          || cancelledWarnThreshold <= 0L) {
        throw new IllegalArgumentException("Invalid L092 guard policy");
      }
    }

    public static Policy defaults() {
      return new Policy(32, 100L, 10L, 10L, 60L, 4, 24, 12, 7L * 86_400L, 5_000L);
    }
  }

  public record Decision(
      boolean allowed, String reasonCode, long retryAfterSec, long activeListings, long accountId) {
    static Decision allow(long activeListings, long accountId) {
      return new Decision(true, "OK", 0L, activeListings, accountId);
    }

    static Decision deny(String reason, long retryAfterSec, long activeListings, long accountId) {
      return new Decision(false, reason, Math.max(0L, retryAfterSec), activeListings, accountId);
    }
  }

  public record SearchQuery(
      int pageSize, int pageNumber, String categoryPrefix, int grade, int minLevel, int maxLevel,
      int minEnhance, String keyword, int sortMode, Map<String, Float> optionList,
      boolean containsMatch) {
    public SearchQuery {
      if (pageSize < 1 || pageSize > 24 || pageNumber < 1 || pageNumber > 4096
          || sortMode < 0 || sortMode > 3) {
        throw new IllegalArgumentException("Invalid auction search pagination or sort");
      }
      categoryPrefix = categoryPrefix == null ? "" : categoryPrefix;
      keyword = keyword == null ? "" : keyword.trim();
      optionList = optionList == null ? Map.of() : Map.copyOf(optionList);
    }

    public static SearchQuery fromRequest(Phase9Wire.Request request) {
      Objects.requireNonNull(request, "request");
      return new SearchQuery(
          request.i(0), request.i(1), request.text(2), request.i(3), request.i(4),
          request.i(5), request.i(6), request.text(8), request.i(9),
          request.map(10), request.i(11) != 0);
    }
  }

  public record MarketItem(
      long id, String seller, String category, String item, int level, int grade, long price,
      int stock, long expires, int enhanceLevel, double durability, String optionChoice,
      Map<Integer, String> enchants) {
    public MarketItem {
      optionChoice = optionChoice == null ? "" : optionChoice;
      enchants = enchants == null ? Map.of() : Map.copyOf(enchants);
    }
  }

  public record PageResult(
      List<MarketItem> rows, int totalPages, int totalMatched, int scannedCandidates) {}

  public record HistoryStats(
      long activeCount, long cancelledCount, long expiredCount, long soldCount,
      long stalePurgeableCount, boolean purgeRecommended, String recommendation) {}

  public record GuardTelemetry(
      long listAllowed, long listQuotaDenied, long listCooldownDenied, long cancelAllowed,
      long cancelCooldownDenied, long searchesExecuted, long unoccludedMatches) {}

  private static final class AccountWindow {
    final Deque<Long> pennyOps = new ArrayDeque<>();
    final Deque<Long> normalListOps = new ArrayDeque<>();
    final Deque<Long> normalCancelOps = new ArrayDeque<>();
    long lastPennyListSec = Long.MIN_VALUE;
    long lastPennyCancelSec = Long.MIN_VALUE;
  }

  private final Policy policy;
  private final ConcurrentHashMap<Long, AccountWindow> windows = new ConcurrentHashMap<>();
  private final AtomicLong listAllowed = new AtomicLong();
  private final AtomicLong listQuotaDenied = new AtomicLong();
  private final AtomicLong listCooldownDenied = new AtomicLong();
  private final AtomicLong cancelAllowed = new AtomicLong();
  private final AtomicLong cancelCooldownDenied = new AtomicLong();
  private final AtomicLong searchesExecuted = new AtomicLong();
  private final AtomicLong unoccludedMatches = new AtomicLong();

  public L092_PennyFloodAndWindowGuard() {
    this(Policy.defaults());
  }

  public L092_PennyFloodAndWindowGuard(Policy policy) {
    this.policy = Objects.requireNonNull(policy, "policy");
  }

  public Policy policy() {
    return policy;
  }

  public static long resolveAccountId(Connection conn, long characterId) throws SQLException {
    if (characterId <= 0L) {
      throw new IllegalArgumentException("Invalid characterId: " + characterId);
    }
    try (PreparedStatement stmt =
        conn.prepareStatement("SELECT account_id FROM game_character WHERE id=? LIMIT 1")) {
      stmt.setLong(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown characterId: " + characterId);
        }
        return rows.getLong(1);
      }
    }
  }

  public static long countAccountActiveListings(Connection conn, long accountId, long nowSec)
      throws SQLException {
    long total = 0L;
    if (TradeModels.tableExists(conn, "auction_listings")) {
      total += queryLong(conn,
          "SELECT count(*) FROM auction_listings a JOIN game_character g ON g.id=a.seller_id "
              + "WHERE g.account_id=? AND a.status='ACTIVE' AND a.expires_at>?",
          accountId, nowSec);
    }
    if (TradeModels.tableExists(conn, "p9_trades")) {
      total += queryLong(conn,
          "SELECT count(*) FROM p9_trades t JOIN game_character g ON g.id=t.owner "
              + "WHERE g.account_id=? AND t.qty>0 AND t.expires>?",
          accountId, nowSec);
    }
    return total;
  }

  public Decision checkAndRecordList(
      Connection conn, long characterId, long price, long nowSec) throws SQLException {
    long accountId = resolveAccountId(conn, characterId);
    return checkAndRecordList(accountId, countAccountActiveListings(conn, accountId, nowSec), price, nowSec);
  }

  public Decision checkAndRecordList(long accountId, long activeListings, long price, long nowSec) {
    if (price < 1L) {
      return Decision.deny("INVALID_PRICE", 0L, activeListings, accountId);
    }
    if (activeListings >= policy.maxActiveListingsPerAccount()) {
      listQuotaDenied.incrementAndGet();
      return Decision.deny("ACCOUNT_QUOTA_EXCEEDED", 0L, activeListings, accountId);
    }
    AccountWindow win = windows.computeIfAbsent(accountId, ignored -> new AccountWindow());
    synchronized (win) {
      return evaluateListWindow(win, accountId, activeListings, price, nowSec);
    }
  }

  private Decision evaluateListWindow(
      AccountWindow win, long accountId, long activeListings, long price, long nowSec) {
    if (price <= policy.pennyThreshold()) {
      return evaluatePennyOp(win, accountId, activeListings, nowSec, true);
    }
    return evaluateNormalOp(
        win.normalListOps, policy.normalListMaxOpsPerWindow(), "LIST_RATE_LIMIT",
        listAllowed, listCooldownDenied, accountId, activeListings, nowSec);
  }

  public Decision checkAndRecordCancel(
      Connection conn, long characterId, long listingPrice, long nowSec) throws SQLException {
    return checkAndRecordCancel(resolveAccountId(conn, characterId), listingPrice, nowSec);
  }

  public Decision checkAndRecordCancel(long accountId, long listingPrice, long nowSec) {
    AccountWindow win = windows.computeIfAbsent(accountId, ignored -> new AccountWindow());
    synchronized (win) {
      if (listingPrice <= policy.pennyThreshold()) {
        return evaluatePennyOp(win, accountId, 0L, nowSec, false);
      }
      return evaluateNormalOp(
          win.normalCancelOps, policy.normalCancelMaxOpsPerWindow(), "CANCEL_RATE_LIMIT",
          cancelAllowed, cancelCooldownDenied, accountId, 0L, nowSec);
    }
  }

  private Decision evaluateNormalOp(
      Deque<Long> ops, int maxOps, String limitCode, AtomicLong allowCounter,
      AtomicLong denyCounter, long accountId, long activeListings, long nowSec) {
    pruneExpired(ops, nowSec);
    if (ops.size() >= maxOps) {
      denyCounter.incrementAndGet();
      return Decision.deny(limitCode, retryAfterWindow(ops, nowSec), activeListings, accountId);
    }
    ops.addLast(nowSec);
    allowCounter.incrementAndGet();
    return Decision.allow(activeListings, accountId);
  }

  private Decision evaluatePennyOp(
      AccountWindow win, long accountId, long activeListings, long nowSec, boolean isList) {
    long lastSec = isList ? win.lastPennyListSec : win.lastPennyCancelSec;
    long cooldownSec = isList ? policy.pennyListCooldownSec() : policy.pennyCancelCooldownSec();
    long wait = remainingCooldown(lastSec, cooldownSec, nowSec);
    if (wait > 0L) {
      (isList ? listCooldownDenied : cancelCooldownDenied).incrementAndGet();
      String code = isList ? "PENNY_LIST_COOLDOWN" : "PENNY_CANCEL_COOLDOWN";
      return Decision.deny(code, wait, activeListings, accountId);
    }
    pruneExpired(win.pennyOps, nowSec);
    if (win.pennyOps.size() >= policy.pennyMaxOpsPerWindow()) {
      (isList ? listCooldownDenied : cancelCooldownDenied).incrementAndGet();
      return Decision.deny("PENNY_RATE_LIMIT", retryAfterWindow(win.pennyOps, nowSec), activeListings, accountId);
    }
    if (isList) {
      win.lastPennyListSec = nowSec;
      listAllowed.incrementAndGet();
    } else {
      win.lastPennyCancelSec = nowSec;
      cancelAllowed.incrementAndGet();
    }
    win.pennyOps.addLast(nowSec);
    return Decision.allow(activeListings, accountId);
  }

  public void assertListAllowed(Connection conn, long characterId, long price, long nowSec)
      throws SQLException {
    requireAllowed("list", checkAndRecordList(conn, characterId, price, nowSec));
  }

  public void assertCancelAllowed(Connection conn, long characterId, long listingPrice, long nowSec)
      throws SQLException {
    requireAllowed("cancel", checkAndRecordCancel(conn, characterId, listingPrice, nowSec));
  }

  private static void requireAllowed(String action, Decision d) {
    if (!d.allowed()) {
      throw new IllegalArgumentException(
          "Auction " + action + " blocked: " + d.reasonCode() + " retryAfterSec=" + d.retryAfterSec());
    }
  }

  /**
   * Compatibility facade delegating unoccluded full-listing search to
   * {@link L092_AuctionSearchShieldGuard#queryFullListingsUnoccluded}, eliminating duplicate SQL
   * and per-row enchant N+1 queries.
   */
  public PageResult queryUnoccludedFullListings(
      Connection conn, boolean mine, long ownerId, long nowSec, SearchQuery query)
      throws SQLException {
    Objects.requireNonNull(query, "query");
    searchesExecuted.incrementAndGet();
    PageSlice slice = L092_AuctionSearchShieldGuard.queryFullListingsUnoccluded(
        conn, mine, ownerId, nowSec, toSearchFilter(query));
    List<MarketItem> rows = new ArrayList<>(slice.rows().size());
    for (ProductSnapshot p : slice.rows()) {
      rows.add(toMarketItem(p));
    }
    unoccludedMatches.addAndGet(slice.totalMatched());
    return new PageResult(
        List.copyOf(rows), slice.totalPages(), slice.totalMatched(), slice.scannedCandidates());
  }

  public PageResult filterAndPaginate(List<MarketItem> candidates, SearchQuery query) {
    Objects.requireNonNull(candidates, "candidates");
    Objects.requireNonNull(query, "query");
    List<ProductSnapshot> snapshots = new ArrayList<>(candidates.size());
    int totalMatched = 0;
    SearchFilter filter = toSearchFilter(query);
    for (MarketItem item : candidates) {
      ProductSnapshot snap = toProductSnapshot(item);
      snapshots.add(snap);
      if (L092_AuctionSearchShieldGuard.isVisible(snap, filter)) {
        totalMatched++;
      }
    }
    SearchView view = L092_AuctionSearchShieldGuard.filterSortAndPage(snapshots, filter);
    List<MarketItem> rows = new ArrayList<>(view.rows().size());
    for (ProductSnapshot p : view.rows()) {
      rows.add(toMarketItem(p));
    }
    return new PageResult(List.copyOf(rows), view.pages(), totalMatched, candidates.size());
  }

  public static boolean matches(MarketItem item, SearchQuery q) {
    Objects.requireNonNull(item, "item");
    Objects.requireNonNull(q, "q");
    return L092_AuctionSearchShieldGuard.isVisible(toProductSnapshot(item), toSearchFilter(q));
  }

  private static SearchFilter toSearchFilter(SearchQuery q) {
    return new SearchFilter(
        q.pageSize(), q.pageNumber(), q.categoryPrefix(), q.grade(), q.minLevel(), q.maxLevel(),
        q.minEnhance(), q.keyword(), q.containsMatch(), q.sortMode(), q.optionList());
  }

  private static MarketItem toMarketItem(ProductSnapshot p) {
    return new MarketItem(
        p.id(), p.seller(), p.category(), p.item(), p.level(), p.grade(), p.price(), p.stock(),
        p.expires(), p.enhanceLevel(), p.durability(), p.optionChoice(), p.enchants());
  }

  private static ProductSnapshot toProductSnapshot(MarketItem item) {
    return new ProductSnapshot(
        item.id(), item.seller(), item.category(), item.item(), item.level(), item.grade(),
        item.price(), item.stock(), item.expires(), item.enhanceLevel(), item.durability(),
        item.optionChoice(), item.enchants());
  }

  public HistoryStats inspectHistory(Connection conn, long nowSec) throws SQLException {
    if (!TradeModels.tableExists(conn, "auction_listings")) {
      return new HistoryStats(0L, 0L, 0L, 0L, 0L, false, "auction_listings table absent");
    }
    long active = queryLong(conn, "SELECT count(*) FROM auction_listings WHERE status=?", "ACTIVE");
    long cancelled = queryLong(conn, "SELECT count(*) FROM auction_listings WHERE status=?", "CANCELLED");
    long expired = queryLong(conn, "SELECT count(*) FROM auction_listings WHERE status=?", "EXPIRED");
    long sold = queryLong(conn, "SELECT count(*) FROM auction_listings WHERE status=?", "SOLD");
    long cutoff = Math.max(0L, nowSec - policy.cancelledRetentionSec());
    long stale = queryLong(conn,
        "SELECT count(*) FROM auction_listings WHERE status IN ('CANCELLED','EXPIRED') AND created_at<=?",
        cutoff);
    boolean recommend = stale > 0L || cancelled >= policy.cancelledWarnThreshold();
    String note = recommend
        ? "Purge CANCELLED/EXPIRED rows older than " + policy.cancelledRetentionSec() + "s in batches"
        : "History volume within healthy threshold";
    return new HistoryStats(active, cancelled, expired, sold, stale, recommend, note);
  }

  public GuardTelemetry telemetry() {
    return new GuardTelemetry(
        listAllowed.get(), listQuotaDenied.get(), listCooldownDenied.get(),
        cancelAllowed.get(), cancelCooldownDenied.get(),
        searchesExecuted.get(), unoccludedMatches.get());
  }

  public void resetState() {
    windows.clear();
  }

  private void pruneExpired(Deque<Long> timestamps, long nowSec) {
    long cutoff = nowSec - policy.windowSec();
    while (!timestamps.isEmpty() && timestamps.peekFirst() <= cutoff) {
      timestamps.removeFirst();
    }
  }

  private long retryAfterWindow(Deque<Long> timestamps, long nowSec) {
    Long oldest = timestamps.peekFirst();
    return oldest == null ? 1L : Math.max(1L, (oldest + policy.windowSec()) - nowSec);
  }

  private static long remainingCooldown(long lastSec, long cooldownSec, long nowSec) {
    if (lastSec == Long.MIN_VALUE || cooldownSec <= 0L) {
      return 0L;
    }
    long elapsed = nowSec - lastSec;
    return elapsed < cooldownSec ? (cooldownSec - Math.max(0L, elapsed)) : 0L;
  }

  private static long queryLong(Connection conn, String sql, Object... params) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        stmt.setObject(i + 1, params[i]);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }
}
