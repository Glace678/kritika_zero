// 【职责】提供拍卖行账号级配额、低价刷屏上下架冷却、先过滤后分页检索适配器与历史清理建议。
// 【上下游】被 Phase9Auction/AuctionMarket 1行接线调用，读取 game_character/auction_listings/p9_trades。
// 【线程/不变量】线程安全；不修改既有税率与筛选语义，不禁止合法低价交易，仅节流高频刷屏并消除128窗遮蔽。
// 【验证入口】运行 server-source/src/test/java/org/jfzr/loadlab/L092_AuctionSniperBotWarfareTest.java 实弹复现测试。
package org.jfzr.redteam.guards;

import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.economy.EnchantService;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.Phase9Wire;

/**
 * L092 guard capsule: enforces account-wide listing quotas, throttles 1-gold list/cancel floods,
 * eliminates pre-filter LIMIT 128 search occlusion, and reports CANCELLED/EXPIRED table bloat.
 */
public final class L092_PennyFloodAndWindowGuard {
  public static final long FULL_LISTING_OFFSET = 1_000_000_000L;
  private static final int DEFAULT_MAX_ACCOUNT_WINDOWS = 8192;
  private static final long CLEANUP_INTERVAL_SEC = 60L;
  private static final long CLEANUP_WRITE_STRIDE = 256L;
  private static final List<String> GRADES =
      List.of("LOW", "MIDDLE", "HIGH", "RARE", "LEGENDARY", "MYTH");

  public record Policy(
      int maxActiveListingsPerAccount, long pennyThreshold, long pennyListCooldownSec,
      long pennyCancelCooldownSec, long windowSec, int pennyMaxOpsPerWindow,
      int normalListMaxOpsPerWindow, int normalCancelMaxOpsPerWindow,
      long cancelledRetentionSec, long cancelledWarnThreshold,
      int maxAccountWindows) {
    public Policy {
      if (maxActiveListingsPerAccount <= 0 || pennyThreshold < 1L || windowSec <= 0L
          || pennyListCooldownSec < 0L || pennyCancelCooldownSec < 0L
          || pennyMaxOpsPerWindow <= 0 || normalListMaxOpsPerWindow <= 0
          || normalCancelMaxOpsPerWindow <= 0 || cancelledRetentionSec <= 0L
          || cancelledWarnThreshold <= 0L || maxAccountWindows <= 0) {
        throw new IllegalArgumentException("Invalid L092 guard policy");
      }
    }

    public Policy(
        int maxActiveListingsPerAccount, long pennyThreshold, long pennyListCooldownSec,
        long pennyCancelCooldownSec, long windowSec, int pennyMaxOpsPerWindow,
        int normalListMaxOpsPerWindow, int normalCancelMaxOpsPerWindow,
        long cancelledRetentionSec, long cancelledWarnThreshold) {
      this(maxActiveListingsPerAccount, pennyThreshold, pennyListCooldownSec,
          pennyCancelCooldownSec, windowSec, pennyMaxOpsPerWindow,
          normalListMaxOpsPerWindow, normalCancelMaxOpsPerWindow,
          cancelledRetentionSec, cancelledWarnThreshold, DEFAULT_MAX_ACCOUNT_WINDOWS);
    }

    public static Policy defaults() {
      return new Policy(
          32, 100L, 10L, 10L, 60L, 4, 24, 12, 7L * 86_400L, 5_000L,
          DEFAULT_MAX_ACCOUNT_WINDOWS);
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
    volatile long lastActiveSec;

    AccountWindow(long nowSec) {
      this.lastActiveSec = nowSec;
    }
  }

  private record WindowSnapshot(long accountId, AccountWindow window, long lastActiveSec) {}

  private final Policy policy;
  private final ConcurrentHashMap<Long, AccountWindow> windows = new ConcurrentHashMap<>();
  private final Object cleanupLock = new Object();
  private final AtomicLong writeCounter = new AtomicLong();
  private final AtomicLong lastCleanupSec = new AtomicLong(Long.MIN_VALUE);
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
    maybeCleanupWindows(nowSec, false);
    AccountWindow win = windows.computeIfAbsent(accountId, ignored -> new AccountWindow(nowSec));
    if (windows.size() > policy.maxAccountWindows()) {
      maybeCleanupWindows(nowSec, true);
    }
    synchronized (win) {
      win.lastActiveSec = Math.max(win.lastActiveSec, nowSec);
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
    maybeCleanupWindows(nowSec, false);
    AccountWindow win = windows.computeIfAbsent(accountId, ignored -> new AccountWindow(nowSec));
    if (windows.size() > policy.maxAccountWindows()) {
      maybeCleanupWindows(nowSec, true);
    }
    synchronized (win) {
      win.lastActiveSec = Math.max(win.lastActiveSec, nowSec);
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

  public PageResult queryUnoccludedFullListings(
      Connection conn, boolean mine, long ownerId, long nowSec, SearchQuery query)
      throws SQLException {
    Objects.requireNonNull(query, "query");
    searchesExecuted.incrementAndGet();
    if (!TradeModels.tableExists(conn, "auction_listings") || query.grade() >= GRADES.size()) {
      return new PageResult(List.of(), 0, 0, 0);
    }
    List<Object> params = new ArrayList<>();
    String sql = buildFilteredSql(mine, ownerId, nowSec, query, params);
    PageResult result = filterAndPaginate(loadMatchingRows(conn, sql, params), query);
    unoccludedMatches.addAndGet(result.totalMatched());
    return result;
  }

  private static String buildFilteredSql(
      boolean mine, long ownerId, long nowSec, SearchQuery q, List<Object> params) {
    var sql = new StringBuilder(
        "SELECT -" + FULL_LISTING_OFFSET + " - a.listing_id, COALESCE(g.name,''), a.category,"
            + " a.item_id, a.item_level, a.grade,"
            + " CASE WHEN a.buyout_price>0 THEN a.buyout_price ELSE a.start_bid END,"
            + " a.stack_count, a.expires_at, COALESCE(a.enhance_level,0),"
            + " COALESCE(a.durability,0), COALESCE(a.option_choice,'')"
            + " FROM auction_listings a JOIN game_character g ON g.id=a.seller_id"
            + " WHERE a.status='ACTIVE' AND ");
    sql.append(mine ? "a.seller_id=?" : "a.expires_at>?");
    params.add(mine ? ownerId : nowSec);
    if (!q.categoryPrefix().isEmpty()) {
      appendFilter(sql, params, " AND a.category LIKE ? ESCAPE '\\'", escapeLike(q.categoryPrefix()) + "%");
    }
    if (q.grade() > 0) {
      appendFilter(sql, params, " AND a.grade=?", GRADES.get(q.grade()));
    }
    if (q.minLevel() > 0) {
      appendFilter(sql, params, " AND a.item_level>=?", q.minLevel());
    }
    if (q.maxLevel() > 0) {
      appendFilter(sql, params, " AND a.item_level<=?", q.maxLevel());
    }
    if (q.minEnhance() > 0) {
      appendFilter(sql, params, " AND COALESCE(a.enhance_level,0)>=?", q.minEnhance());
    }
    if (!q.keyword().isEmpty()) {
      String lower = q.keyword().toLowerCase(Locale.ROOT);
      String clause = q.containsMatch() ? " AND LOWER(a.item_id) LIKE ? ESCAPE '\\'" : " AND LOWER(a.item_id)=?";
      appendFilter(sql, params, clause, q.containsMatch() ? "%" + escapeLike(lower) + "%" : lower);
    }
    return sql.append(" ORDER BY a.listing_id").toString();
  }

  private static void appendFilter(StringBuilder sql, List<Object> params, String clause, Object val) {
    sql.append(clause);
    params.add(val);
  }

  private static List<MarketItem> loadMatchingRows(
      Connection conn, String sql, List<Object> params) throws SQLException {
    var out = new ArrayList<MarketItem>();
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.size(); i++) {
        stmt.setObject(i + 1, params.get(i));
      }
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          long displayedId = rows.getLong(1);
          int grade = Math.max(0, GRADES.indexOf(Objects.toString(rows.getString(6), "LOW")));
          Map<Integer, String> enchants = EnchantService.loadMarketEnchantIds(conn, displayedId);
          out.add(new MarketItem(
              displayedId, rows.getString(2), rows.getString(3), rows.getString(4),
              rows.getInt(5), grade, rows.getLong(7), rows.getInt(8), rows.getLong(9),
              rows.getInt(10), rows.getDouble(11), rows.getString(12), enchants));
        }
      }
    }
    return out;
  }

  public PageResult filterAndPaginate(List<MarketItem> candidates, SearchQuery query) {
    Objects.requireNonNull(candidates, "candidates");
    Objects.requireNonNull(query, "query");
    var filtered = new ArrayList<MarketItem>();
    for (MarketItem item : candidates) {
      if (matches(item, query)) {
        filtered.add(item);
      }
    }
    Comparator<MarketItem> base = query.sortMode() < 2
        ? Comparator.comparingLong(MarketItem::price)
        : Comparator.comparingInt(MarketItem::level);
    Comparator<MarketItem> ordered = (query.sortMode() % 2 == 1 ? base.reversed() : base)
        .thenComparingLong(MarketItem::id);
    filtered.sort(ordered);
    int size = query.pageSize();
    int totalMatched = filtered.size();
    int totalPages = (totalMatched + size - 1) / size;
    int start = Math.min(totalMatched, size * (query.pageNumber() - 1));
    int end = Math.min(totalMatched, start + size);
    return new PageResult(List.copyOf(filtered.subList(start, end)), totalPages, totalMatched, candidates.size());
  }

  public static boolean matches(MarketItem item, SearchQuery q) {
    String term = q.keyword().toLowerCase(Locale.ROOT);
    String key = item.item().toLowerCase(Locale.ROOT);
    boolean termOk = term.isEmpty() || (q.containsMatch() ? key.contains(term) : term.equals(key));
    return termOk
        && (q.categoryPrefix().isEmpty() || item.category().startsWith(q.categoryPrefix()))
        && (q.grade() <= 0 || item.grade() == q.grade())
        && (q.minLevel() <= 0 || item.level() >= q.minLevel())
        && (q.maxLevel() <= 0 || item.level() <= q.maxLevel())
        && (q.minEnhance() <= 0 || item.enhanceLevel() >= q.minEnhance())
        && matchesOptions(item, q.optionList());
  }

  private static boolean matchesOptions(MarketItem item, Map<String, Float> options) {
    if (options.isEmpty()) {
      return true;
    }
    String[] tokens = item.optionChoice().isBlank() ? new String[0] : item.optionChoice().split("[|,;]");
    for (Map.Entry<String, Float> entry : options.entrySet()) {
      String needle = entry.getKey() == null ? "" : entry.getKey().trim();
      if (needle.isEmpty()) {
        continue;
      }
      float minVal = entry.getValue() == null ? 0f : entry.getValue();
      if (!matchesOptionEntry(tokens, item.enchants(), needle, minVal)) {
        return false;
      }
    }
    return true;
  }

  private static boolean matchesOptionEntry(
      String[] rawTokens, Map<Integer, String> enchants, String needle, float minVal) {
    for (String raw : rawTokens) {
      if (matchesToken(raw.trim(), needle, minVal)) {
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

  private static boolean matchesToken(String token, String needle, float minVal) {
    if (token.isEmpty()) {
      return false;
    }
    if (token.equalsIgnoreCase(needle)) {
      return true;
    }
    int sep = Math.max(token.indexOf('='), token.indexOf(':'));
    if (sep <= 0 || sep >= token.length() - 1
        || !token.substring(0, sep).trim().equalsIgnoreCase(needle)) {
      return false;
    }
    try {
      float parsed = Float.parseFloat(token.substring(sep + 1).trim());
      return Float.isFinite(parsed) && parsed >= minVal;
    } catch (NumberFormatException ignored) {
      return minVal <= 0f;
    }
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

  public int trackedAccountWindowCount() {
    return windows.size();
  }

  public void resetState() {
    windows.clear();
    writeCounter.set(0L);
    lastCleanupSec.set(Long.MIN_VALUE);
  }

  private void maybeCleanupWindows(long nowSec, boolean forceCapacityCheck) {
    long writes = writeCounter.incrementAndGet();
    long prevCleanup = lastCleanupSec.get();
    boolean intervalElapsed = prevCleanup == Long.MIN_VALUE
        || nowSec < prevCleanup
        || (nowSec - prevCleanup) >= CLEANUP_INTERVAL_SEC;
    if (!forceCapacityCheck && !intervalElapsed && (writes % CLEANUP_WRITE_STRIDE) != 0L) {
      return;
    }
    synchronized (cleanupLock) {
      pruneExpiredWindows(nowSec);
      if (windows.size() > policy.maxAccountWindows()) {
        evictOldestWindows(windows.size() - policy.maxAccountWindows());
      }
      lastCleanupSec.set(nowSec);
    }
  }

  private void pruneExpiredWindows(long nowSec) {
    long ttlSec = Math.max(
        policy.windowSec(),
        Math.max(policy.pennyListCooldownSec(), policy.pennyCancelCooldownSec()));
    for (Map.Entry<Long, AccountWindow> entry : windows.entrySet()) {
      AccountWindow win = entry.getValue();
      if ((nowSec - win.lastActiveSec) < ttlSec) {
        continue;
      }
      synchronized (win) {
        if ((nowSec - win.lastActiveSec) >= ttlSec) {
          windows.remove(entry.getKey(), win);
        }
      }
    }
  }

  private void evictOldestWindows(int toRemove) {
    if (toRemove <= 1) {
      evictSingleOldestWindow();
      return;
    }
    List<WindowSnapshot> snapshots = new ArrayList<>(windows.size());
    for (Map.Entry<Long, AccountWindow> entry : windows.entrySet()) {
      AccountWindow win = entry.getValue();
      snapshots.add(new WindowSnapshot(entry.getKey(), win, win.lastActiveSec));
    }
    snapshots.sort(Comparator.comparingLong(WindowSnapshot::lastActiveSec));
    int removed = 0;
    for (WindowSnapshot snap : snapshots) {
      if (removed >= toRemove) {
        break;
      }
      if (windows.remove(snap.accountId(), snap.window())) {
        removed++;
      }
    }
  }

  private void evictSingleOldestWindow() {
    Long oldestKey = null;
    AccountWindow oldestWin = null;
    long oldestSec = Long.MAX_VALUE;
    for (Map.Entry<Long, AccountWindow> entry : windows.entrySet()) {
      long activeSec = entry.getValue().lastActiveSec;
      if (activeSec < oldestSec) {
        oldestSec = activeSec;
        oldestKey = entry.getKey();
        oldestWin = entry.getValue();
      }
    }
    if (oldestKey != null) {
      windows.remove(oldestKey, oldestWin);
    }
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

  private static String escapeLike(String value) {
    return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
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
