// 【模块职责】为 0x12A6 图鉴收藏提供静态目录校验、单账号上限封顶、滑动窗口频控与分类隔离存储。
// 【上下游】上游接入 0x12A6 收藏请求；下游读写 p9_book 表并编码 0x16D2 回复帧。
// 【线程模型与不变量】频控窗口按账号加锁，写库走 BEGIN IMMEDIATE 事务；超限或虚构 ID 绝不落盘。
// 【修改后的验证入口】编译 server-source/build.py 后运行 org.jfzr.expansion.L013BookmarkAndSyncTest。

package org.jfzr.expansion.l013;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.QuestCodec;

public final class L013BookmarkGuardHandler {
  public static final int OP_MARKING_ITEM_COLLECTION_C2S = 0x12A6;
  public static final int OP_MARKING_ITEM_COLLECTION_S2C = 0x16D2;
  public static final int DEFAULT_MAX_BOOKMARKS = 50;
  public static final int DEFAULT_RATE_LIMIT_MAX_REQUESTS = 30;
  public static final long DEFAULT_RATE_LIMIT_WINDOW_MS = 1000L;
  public static final int RATE_WINDOW_PRUNE_THRESHOLD = 4096;

  public enum RejectReason {
    NONE,
    INVALID_INPUT,
    RATE_LIMITED,
    UNKNOWN_COLLECTION_ID,
    AMBIGUOUS_COLLECTION_ID,
    BOOKMARK_LIMIT_EXCEEDED
  }

  public record Outcome(
      boolean accepted,
      RejectReason reason,
      String storageKey,
      String collectionId,
      boolean bookmarked,
      int activeCount) {
    public int statusCode() {
      return accepted ? 0 : 1;
    }
  }

  private final int maxBookmarks;
  private final int rateLimitMaxRequests;
  private final long rateLimitWindowMs;
  private final Clock clock;
  private final ConcurrentHashMap<Long, ArrayDeque<Long>> rateWindows = new ConcurrentHashMap<>();
  private final AtomicLong lastPruneMs = new AtomicLong(Long.MIN_VALUE);

  public L013BookmarkGuardHandler() {
    this(
        DEFAULT_MAX_BOOKMARKS,
        DEFAULT_RATE_LIMIT_MAX_REQUESTS,
        DEFAULT_RATE_LIMIT_WINDOW_MS,
        Clock.systemUTC());
  }

  public L013BookmarkGuardHandler(
      int maxBookmarks, int rateLimitMaxRequests, long rateLimitWindowMs, Clock clock) {
    if (maxBookmarks <= 0) {
      throw new IllegalArgumentException("maxBookmarks must be positive");
    }
    if (rateLimitMaxRequests <= 0) {
      throw new IllegalArgumentException("rateLimitMaxRequests must be positive");
    }
    if (rateLimitWindowMs <= 0L) {
      throw new IllegalArgumentException("rateLimitWindowMs must be positive");
    }
    this.maxBookmarks = maxBookmarks;
    this.rateLimitMaxRequests = rateLimitMaxRequests;
    this.rateLimitWindowMs = rateLimitWindowMs;
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  public int maxBookmarks() {
    return maxBookmarks;
  }

  public int rateLimitMaxRequests() {
    return rateLimitMaxRequests;
  }

  public long rateLimitWindowMs() {
    return rateLimitWindowMs;
  }

  public void clearRateLimit(long accountId) {
    rateWindows.remove(accountId);
  }

  public int trackedRateWindowCount() {
    return rateWindows.size();
  }

  public static String storageKey(CollectionPassiveService.Category category, String id) {
    Objects.requireNonNull(category, "category");
    if (id == null || id.isBlank()) {
      throw new IllegalArgumentException("Collection id must not be blank");
    }
    return category.name() + ":" + id.trim();
  }

  public Outcome mark(
      Database db, long accountId, String resourceRoot, String rawId, boolean bookmarked)
      throws SQLException {
    return markInternal(db, accountId, resourceRoot, null, rawId, bookmarked);
  }

  public Outcome mark(
      Database db,
      long accountId,
      String resourceRoot,
      CollectionPassiveService.Category category,
      String rawId,
      boolean bookmarked)
      throws SQLException {
    Objects.requireNonNull(category, "category");
    return markInternal(db, accountId, resourceRoot, category, rawId, bookmarked);
  }

  public Outcome markByCharacter(
      Database db, long characterId, String resourceRoot, String rawId, boolean bookmarked)
      throws SQLException {
    Objects.requireNonNull(db, "db");
    if (characterId <= 0L) {
      return rejected(RejectReason.INVALID_INPUT, "", rawId, bookmarked, 0);
    }
    long accountId = resolveAccountId(db, characterId);
    if (accountId <= 0L) {
      return rejected(RejectReason.INVALID_INPUT, "", rawId, bookmarked, 0);
    }
    return markInternal(db, accountId, resourceRoot, null, rawId, bookmarked);
  }

  public Packet handlePacket(
      Database db, long accountId, String resourceRoot, byte[] c2sPayload) throws SQLException {
    PacketReader reader = new PacketReader(c2sPayload);
    String rawId;
    int flag;
    try {
      rawId = QuestCodec.readString(reader);
      flag = reader.u8();
    } catch (IllegalArgumentException | IndexOutOfBoundsException malformed) {
      return encodeReply(1, false, "");
    }
    if (reader.remaining() != 0 || flag > 1) {
      return encodeReply(1, flag != 0, rawId);
    }
    boolean bookmarked = flag != 0;
    Outcome outcome = mark(db, accountId, resourceRoot, rawId, bookmarked);
    return encodeReply(outcome.statusCode(), bookmarked, outcome.collectionId());
  }

  public static Packet encodeReply(int status, boolean bookmarked, String collectionId) {
    String safeId = collectionId == null ? "" : collectionId;
    byte[] body =
        new PacketWriter()
            .u32(status)
            .u8(bookmarked ? 1 : 0)
            .u32(OpcodeHash.hash(safeId))
            .toByteArray();
    return new Packet(OP_MARKING_ITEM_COLLECTION_S2C, body);
  }

  public static List<String> listBookmarks(Database db, long accountId) throws SQLException {
    Objects.requireNonNull(db, "db");
    if (accountId <= 0L) {
      return List.of();
    }
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, "p9_book")) {
        return List.of();
      }
      List<String> out = new ArrayList<>();
      try (PreparedStatement ps =
          conn.prepareStatement("SELECT k FROM p9_book WHERE account=? ORDER BY k")) {
        ps.setLong(1, accountId);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            out.add(rs.getString(1));
          }
        }
      }
      return List.copyOf(out);
    }
  }

  private Outcome markInternal(
      Database db,
      long accountId,
      String resourceRoot,
      CollectionPassiveService.Category explicitCategory,
      String rawId,
      boolean bookmarked)
      throws SQLException {
    Objects.requireNonNull(db, "db");
    if (accountId <= 0L || rawId == null || rawId.isBlank()) {
      return rejected(RejectReason.INVALID_INPUT, "", rawId, bookmarked, 0);
    }
    if (!allowRate(accountId)) {
      return rejected(RejectReason.RATE_LIMITED, "", rawId.trim(), bookmarked, 0);
    }
    Resolution resolved = resolveEntry(resourceRoot, explicitCategory, rawId.trim());
    if (resolved.entry == null) {
      return rejected(resolved.reason, "", rawId.trim(), bookmarked, 0);
    }
    String key = storageKey(resolved.entry.category(), resolved.entry.id());
    String legacyKey = resolved.uniqueRawId ? resolved.entry.id() : null;
    return applyInTransaction(db, accountId, key, legacyKey, resolved.entry.id(), bookmarked);
  }

  private boolean allowRate(long accountId) {
    long now = clock.millis();
    long cutoff = now - rateLimitWindowMs;
    pruneExpiredWindowsIfNeeded(now, cutoff);
    boolean[] allowed = new boolean[1];
    rateWindows.compute(
        accountId,
        (ignored, existing) -> {
          ArrayDeque<Long> window = existing == null ? new ArrayDeque<>() : existing;
          pruneExpired(window, cutoff);
          if (window.size() >= rateLimitMaxRequests) {
            return window.isEmpty() ? null : window;
          }
          window.addLast(now);
          allowed[0] = true;
          return window;
        });
    return allowed[0];
  }

  private void pruneExpiredWindowsIfNeeded(long now, long cutoff) {
    if (rateWindows.size() < RATE_WINDOW_PRUNE_THRESHOLD) {
      return;
    }
    long prev = lastPruneMs.get();
    long cooldown = Math.max(1L, rateLimitWindowMs / 2L);
    if (prev != Long.MIN_VALUE && now >= prev && now - prev < cooldown) {
      return;
    }
    if (!lastPruneMs.compareAndSet(prev, now)) {
      return;
    }
    for (Long key : rateWindows.keySet()) {
      rateWindows.computeIfPresent(
          key,
          (ignored, window) -> {
            pruneExpired(window, cutoff);
            return window.isEmpty() ? null : window;
          });
    }
  }

  private static void pruneExpired(ArrayDeque<Long> window, long cutoff) {
    while (!window.isEmpty() && window.peekFirst() <= cutoff) {
      window.pollFirst();
    }
  }

  private record Resolution(
      CollectionPassiveService.Entry entry, RejectReason reason, boolean uniqueRawId) {}

  private static Resolution resolveEntry(
      String resourceRoot, CollectionPassiveService.Category explicitCategory, String trimmedId) {
    Map<String, CollectionPassiveService.Entry> catalog =
        CollectionPassiveService.catalog(resourceRoot);
    if (catalog.isEmpty()) {
      return new Resolution(null, RejectReason.UNKNOWN_COLLECTION_ID, false);
    }
    if (explicitCategory != null) {
      CollectionPassiveService.Entry direct = catalog.get(explicitCategory.name() + ":" + trimmedId);
      if (direct == null) {
        return new Resolution(null, RejectReason.UNKNOWN_COLLECTION_ID, false);
      }
      return new Resolution(direct, RejectReason.NONE, countById(catalog, direct.id()) == 1);
    }
    CollectionPassiveService.Entry qualified = catalog.get(trimmedId);
    if (qualified != null) {
      return new Resolution(qualified, RejectReason.NONE, countById(catalog, qualified.id()) == 1);
    }
    return resolveUnqualified(catalog, trimmedId);
  }

  private static Resolution resolveUnqualified(
      Map<String, CollectionPassiveService.Entry> catalog, String rawId) {
    CollectionPassiveService.Entry match = null;
    for (CollectionPassiveService.Entry candidate : catalog.values()) {
      if (!candidate.id().equals(rawId)) {
        continue;
      }
      if (match != null) {
        return new Resolution(null, RejectReason.AMBIGUOUS_COLLECTION_ID, false);
      }
      match = candidate;
    }
    if (match == null) {
      return new Resolution(null, RejectReason.UNKNOWN_COLLECTION_ID, false);
    }
    return new Resolution(match, RejectReason.NONE, true);
  }

  private static int countById(Map<String, CollectionPassiveService.Entry> catalog, String id) {
    int matches = 0;
    for (CollectionPassiveService.Entry entry : catalog.values()) {
      if (entry.id().equals(id)) {
        matches++;
      }
    }
    return matches;
  }

  private Outcome applyInTransaction(
      Database db,
      long accountId,
      String key,
      String legacyKey,
      String collectionId,
      boolean bookmarked)
      throws SQLException {
    try (Connection conn = db.open();
        WriteTxn txn = WriteTxn.withFiveSecondWait(conn)) {
      ensureBookmarkTable(conn);
      Outcome outcome =
          bookmarked
              ? insertIfWithinCap(conn, accountId, key, legacyKey, collectionId)
              : deleteIdempotent(conn, accountId, key, legacyKey, collectionId);
      txn.commit();
      return outcome;
    }
  }

  private Outcome insertIfWithinCap(
      Connection conn, long accountId, String key, String legacyKey, String collectionId)
      throws SQLException {
    if (legacyKey != null && existsKey(conn, accountId, legacyKey)) {
      deleteKey(conn, accountId, legacyKey);
      insertKey(conn, accountId, key);
      return new Outcome(true, RejectReason.NONE, key, collectionId, true, countKeys(conn, accountId));
    }
    if (existsKey(conn, accountId, key)) {
      return new Outcome(true, RejectReason.NONE, key, collectionId, true, countKeys(conn, accountId));
    }
    int current = countKeys(conn, accountId);
    if (current >= maxBookmarks) {
      return rejected(RejectReason.BOOKMARK_LIMIT_EXCEEDED, key, collectionId, true, current);
    }
    insertKey(conn, accountId, key);
    return new Outcome(true, RejectReason.NONE, key, collectionId, true, current + 1);
  }

  private Outcome deleteIdempotent(
      Connection conn, long accountId, String key, String legacyKey, String collectionId)
      throws SQLException {
    deleteKey(conn, accountId, key);
    if (legacyKey != null) {
      deleteKey(conn, accountId, legacyKey);
    }
    int remaining = countKeys(conn, accountId);
    return new Outcome(true, RejectReason.NONE, key, collectionId, false, remaining);
  }

  private static void ensureBookmarkTable(Connection conn) throws SQLException {
    try (var st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p9_book(account INTEGER,k TEXT,PRIMARY KEY(account,k))");
    }
  }

  private static boolean existsKey(Connection conn, long accountId, String key) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT 1 FROM p9_book WHERE account=? AND k=?")) {
      ps.setLong(1, accountId);
      ps.setString(2, key);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static int countKeys(Connection conn, long accountId) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT count(*) FROM p9_book WHERE account=?")) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void insertKey(Connection conn, long accountId, String key) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("INSERT OR IGNORE INTO p9_book(account,k) VALUES(?,?)")) {
      ps.setLong(1, accountId);
      ps.setString(2, key);
      ps.executeUpdate();
    }
  }

  private static void deleteKey(Connection conn, long accountId, String key) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("DELETE FROM p9_book WHERE account=? AND k=?")) {
      ps.setLong(1, accountId);
      ps.setString(2, key);
      ps.executeUpdate();
    }
  }

  private static long resolveAccountId(Database db, long characterId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT account_id FROM game_character WHERE id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static Outcome rejected(
      RejectReason reason, String key, String collectionId, boolean bookmarked, int count) {
    String safeId = collectionId == null ? "" : collectionId;
    return new Outcome(false, reason, key, safeId, bookmarked, count);
  }
}
