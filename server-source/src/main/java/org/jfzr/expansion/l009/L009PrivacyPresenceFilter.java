/* 【模块职责】提供全账号双向好友清理、短TTL黑名单可见性过滤（好友/详情/组队/城镇AOI）与防枚举有界滑动窗口限流脱敏守卫。
 * 【上游入口与下游输出】供 FriendLedger、FriendQueries、FriendPushBridge、P12TownOtherPlayerDetailService、PartyDirectoryOps、TownServiceRouter 与 FriendRequests 挂载调用；只读复用 FriendLedger.isBlockedBetweenAccounts，通过独立 Database 异步队列落盘 l009_enum_rate_audit。
 * 【线程模型与不变量】并发安全（有界 L009BoundedRateLimiter 与有界 blockCache 局部淘汰，无全服 clear()；审计队列上限 4,096 异步落盘，不阻塞事件循环）；AOI 热路径优先读内存缓存，DB 异常安全降级；黑名单与限流拒绝回执统一不可区分。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改过滤或限流逻辑后执行 python3 server-source/build.py 并运行 org.jfzr.expansion.L009PrivacyPresenceFilterTest。
 */

package org.jfzr.expansion.l009;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.function.ToLongFunction;
import org.jfzr.data.Database;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.social.community.FriendLedger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L009PrivacyPresenceFilter {
  private static final Logger log = LoggerFactory.getLogger(L009PrivacyPresenceFilter.class);

  public static final long DEFAULT_CACHE_TTL_MS = 3_000L;
  public static final long DEFAULT_RATE_WINDOW_MS = 60_000L;
  public static final int DEFAULT_SEARCH_ACCOUNT_LIMIT = 10;
  public static final int DEFAULT_ADD_FRIEND_LIMIT = 15;
  public static final int DEFAULT_ADD_BLOCKING_LIMIT = 15;
  public static final int DEFAULT_GENERIC_LIMIT = 20;
  public static final int UNIFORM_REJECT_RESULT = 1;
  public static final String UNIFORM_REJECT_REASON = "rejected";

  public static final int MAX_MAP_ENTRIES = 16_384;
  public static final int MAX_AUDIT_QUEUE_SIZE = 4_096;
  private static final int BLOCK_CACHE_EVICT_BATCH = 256;
  private static final String SQL_CREATE_AUDIT_TABLE =
      "CREATE TABLE IF NOT EXISTS l009_enum_rate_audit ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, actor_account_id INTEGER NOT NULL, "
          + "target_account_id INTEGER NOT NULL, opcode INTEGER NOT NULL, "
          + "occurred_at INTEGER NOT NULL)";
  private static final String SQL_INSERT_AUDIT =
      "INSERT INTO l009_enum_rate_audit("
          + "actor_account_id, target_account_id, opcode, occurred_at) VALUES(?, ?, ?, ?)";
  private static final List<String> REJECTED_STRIP_KEYS = List.of(
      "TargetOidAccount", "OidAccount", "OidPlayer", "ClassName", "Level",
      "TargetAccountId", "TargetPlayerId", "CharacterName");

  private static final L009PrivacyPresenceFilter DEFAULT = new L009PrivacyPresenceFilter(
      System::currentTimeMillis, DEFAULT_CACHE_TTL_MS, DEFAULT_RATE_WINDOW_MS,
      DEFAULT_SEARCH_ACCOUNT_LIMIT, DEFAULT_ADD_FRIEND_LIMIT, DEFAULT_ADD_BLOCKING_LIMIT);

  private static volatile boolean enabled = true;

  public record GuardDecision(boolean allowed, int rejectResultCode, String reason) {
    public static GuardDecision allow() {
      return new GuardDecision(true, 0, "ok");
    }

    public static GuardDecision uniformReject() {
      return new GuardDecision(false, UNIFORM_REJECT_RESULT, UNIFORM_REJECT_REASON);
    }
  }

  private record AccountPair(long low, long high) {
    static AccountPair of(long a, long b) {
      return a <= b ? new AccountPair(a, b) : new AccountPair(b, a);
    }
  }

  private record CacheEntry(boolean blocked, long expiresAtMs) {}

  private record CacheEvictionCandidate(AccountPair pair, CacheEntry entry, long expiresAtMs) {}

  private record RateKey(long accountId, int opcode) {}

  private record AuditEvent(
      Database db, long actorAccountId, long targetAccountId, int opcode, long occurredAtMs) {}

  private final LongSupplier clockMs;
  private final long cacheTtlMs;
  private final long rateWindowMs;
  private final int searchAccountLimit;
  private final int addFriendLimit;
  private final int addBlockingLimit;
  private final ConcurrentHashMap<AccountPair, CacheEntry> blockCache = new ConcurrentHashMap<>();
  private final Object blockCacheEvictLock = new Object();
  private final L009BoundedRateLimiter<RateKey> rateWindows =
      new L009BoundedRateLimiter<>(MAX_MAP_ENTRIES);
  private final ArrayBlockingQueue<AuditEvent> auditQueue =
      new ArrayBlockingQueue<>(MAX_AUDIT_QUEUE_SIZE);
  private final AtomicInteger pendingAudits = new AtomicInteger();
  private final Object auditFlushLock = new Object();
  private final AtomicBoolean auditWorkerStarted = new AtomicBoolean();
  private final Set<Database> initializedAuditDbs =
      Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
  private final Set<Connection> initializedAuditConns =
      Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
  private volatile Database auditDatabase;

  public L009PrivacyPresenceFilter(
      LongSupplier clockMs, long cacheTtlMs, long rateWindowMs,
      int searchAccountLimit, int addFriendLimit, int addBlockingLimit) {
    this.clockMs = clockMs == null ? System::currentTimeMillis : clockMs;
    this.cacheTtlMs = Math.max(0L, cacheTtlMs);
    this.rateWindowMs = Math.max(1_000L, rateWindowMs);
    this.searchAccountLimit = Math.max(1, searchAccountLimit);
    this.addFriendLimit = Math.max(1, addFriendLimit);
    this.addBlockingLimit = Math.max(1, addBlockingLimit);
  }

  public static L009PrivacyPresenceFilter shared() {
    return DEFAULT;
  }

  public static boolean isEnabled() {
    return enabled;
  }

  public static void setEnabled(boolean value) {
    enabled = value;
  }

  public static List<Integer> purgeAccountWideFriendlyRelationsOnBlock(
      Connection conn, long actorAccountId, long targetAccountId) throws SQLException {
    return DEFAULT.purgeFriendlyRelations(conn, actorAccountId, targetAccountId);
  }

  public static void invalidateAccountPair(long accountA, long accountB) {
    DEFAULT.invalidatePair(accountA, accountB);
  }

  public static List<Long> filterVisibleAccountIds(
      Connection conn, long viewerAccountId, Collection<Long> candidateAccountIds) {
    return DEFAULT.filterVisibleAccounts(conn, viewerAccountId, candidateAccountIds);
  }

  public static <T> List<T> filterVisibleItems(
      Connection conn, long viewerAccountId, List<T> items, ToLongFunction<T> accountExtractor) {
    return DEFAULT.filterItems(conn, viewerAccountId, items, accountExtractor);
  }

  public static boolean isOtherPlayerDetailAllowed(
      Connection conn, long viewerAccountId, long targetAccountId) {
    return DEFAULT.checkOtherPlayerDetailAllowed(conn, viewerAccountId, targetAccountId);
  }

  public static boolean isPartyDirectoryEntryVisible(
      Connection conn, long viewerAccountId, Collection<Long> memberAccountIds) {
    return DEFAULT.checkPartyDirectoryVisible(conn, viewerAccountId, memberAccountIds);
  }

  public static boolean isPartyDirectoryEntryVisible(
      Connection conn, long viewerAccountId, long targetAccountId) {
    return DEFAULT.checkPartyDirectoryVisible(conn, viewerAccountId, List.of(targetAccountId));
  }

  public static boolean isTownAoiVisible(
      Connection conn, long viewerAccountId, long otherAccountId) {
    return DEFAULT.checkTownAoiVisible(conn, viewerAccountId, otherAccountId);
  }

  public static boolean isTownAoiVisible(
      Database db, long viewerAccountId, long otherAccountId) {
    return DEFAULT.checkTownAoiVisible(db, viewerAccountId, otherAccountId);
  }

  public static void configureAuditDatabase(Database db) {
    DEFAULT.setAuditDatabase(db);
  }

  public static GuardDecision checkSocialActionGuard(
      Connection conn, long actorAccountId, long targetAccountId, int opcode) {
    return DEFAULT.evaluateSocialActionGuard(conn, actorAccountId, targetAccountId, opcode);
  }

  public static GuardDecision checkSocialActionGuard(
      Connection conn, Database auditDb, long actorAccountId, long targetAccountId, int opcode) {
    return DEFAULT.evaluateSocialActionGuard(conn, auditDb, actorAccountId, targetAccountId, opcode);
  }

  public static void sanitizeLookupReply(Map<String, Object> reply, boolean allowed) {
    if (reply == null || allowed) {
      return;
    }
    for (String key : REJECTED_STRIP_KEYS) {
      reply.remove(key);
    }
    reply.put("Result", UNIFORM_REJECT_RESULT);
  }

  public List<Integer> purgeFriendlyRelations(
      Connection conn, long actorAccountId, long targetAccountId) throws SQLException {
    if (!enabled || conn == null || actorAccountId <= 0L
        || targetAccountId <= 0L || actorAccountId == targetAccountId) {
      return List.of();
    }
    List<Integer> affectedPeers = queryAffectedPeerCharacters(conn, actorAccountId, targetAccountId);
    deleteBidirectionalFriends(conn, actorAccountId, targetAccountId);
    deleteBidirectionalBestFriends(conn, actorAccountId, targetAccountId);
    invalidatePair(actorAccountId, targetAccountId);
    return List.copyOf(affectedPeers);
  }

  public void invalidatePair(long accountA, long accountB) {
    if (accountA > 0L && accountB > 0L) {
      blockCache.remove(AccountPair.of(accountA, accountB));
    }
  }

  public void setAuditDatabase(Database db) {
    this.auditDatabase = db;
  }

  public Database auditDatabase() {
    return auditDatabase;
  }

  public int rateWindowCount() {
    return rateWindows.size();
  }

  public int blockCacheSize() {
    return blockCache.size();
  }

  public boolean flushAuditQueue(long timeoutMillis) {
    long deadline = System.nanoTime() + Math.max(0L, timeoutMillis) * 1_000_000L;
    synchronized (auditFlushLock) {
      while (pendingAudits.get() > 0 || !auditQueue.isEmpty()) {
        long remainingMs = (deadline - System.nanoTime()) / 1_000_000L;
        if (remainingMs <= 0L) {
          return pendingAudits.get() == 0 && auditQueue.isEmpty();
        }
        try {
          auditFlushLock.wait(Math.min(remainingMs, 50L));
        } catch (InterruptedException ex) {
          Thread.currentThread().interrupt();
          return false;
        }
      }
      return true;
    }
  }

  public void clearAllState() {
    blockCache.clear();
    rateWindows.clear();
  }

  public List<Long> filterVisibleAccounts(
      Connection conn, long viewerAccountId, Collection<Long> candidateAccountIds) {
    if (candidateAccountIds == null || candidateAccountIds.isEmpty()) {
      return List.of();
    }
    List<Long> visible = new ArrayList<>(candidateAccountIds.size());
    for (Long candidateId : candidateAccountIds) {
      if (candidateId != null && !isMutuallyBlockedCached(conn, viewerAccountId, candidateId)) {
        visible.add(candidateId);
      }
    }
    return List.copyOf(visible);
  }

  public <T> List<T> filterItems(
      Connection conn, long viewerAccountId, List<T> items, ToLongFunction<T> accountExtractor) {
    if (items == null || items.isEmpty() || accountExtractor == null) {
      return List.of();
    }
    if (!enabled || viewerAccountId <= 0L) {
      return List.copyOf(items);
    }
    List<T> visible = new ArrayList<>(items.size());
    for (T item : items) {
      if (item != null
          && !isMutuallyBlockedCached(conn, viewerAccountId, accountExtractor.applyAsLong(item))) {
        visible.add(item);
      }
    }
    return List.copyOf(visible);
  }

  public boolean checkOtherPlayerDetailAllowed(
      Connection conn, long viewerAccountId, long targetAccountId) {
    return !isMutuallyBlockedCached(conn, viewerAccountId, targetAccountId);
  }

  public boolean checkPartyDirectoryVisible(
      Connection conn, long viewerAccountId, Collection<Long> memberAccountIds) {
    if (!enabled || viewerAccountId <= 0L
        || memberAccountIds == null || memberAccountIds.isEmpty()) {
      return true;
    }
    for (Long memberAccountId : memberAccountIds) {
      if (memberAccountId != null
          && isMutuallyBlockedCached(conn, viewerAccountId, memberAccountId)) {
        return false;
      }
    }
    return true;
  }

  public boolean checkTownAoiVisible(Connection conn, long viewerAccountId, long otherAccountId) {
    return !isMutuallyBlockedCached(conn, viewerAccountId, otherAccountId);
  }

  public boolean checkTownAoiVisible(Database db, long viewerAccountId, long otherAccountId) {
    if (!enabled || viewerAccountId <= 0L || otherAccountId <= 0L
        || viewerAccountId == otherAccountId) {
      return true;
    }
    Boolean cached = readCachedBlock(viewerAccountId, otherAccountId);
    if (cached != null) {
      return !cached;
    }
    if (db == null) {
      return true;
    }
    try (Connection conn = db.open()) {
      return !isMutuallyBlockedCached(conn, viewerAccountId, otherAccountId);
    } catch (SQLException | RuntimeException failure) {
      log.warn("[l009] town AOI block check degraded viewer={} other={}: {}",
          viewerAccountId, otherAccountId, failure.getMessage());
      return true;
    }
  }

  public GuardDecision evaluateSocialActionGuard(
      Connection conn, long actorAccountId, long targetAccountId, int opcode) {
    return evaluateSocialActionGuard(conn, this.auditDatabase, actorAccountId, targetAccountId, opcode);
  }

  public GuardDecision evaluateSocialActionGuard(
      Connection conn, Database auditDb, long actorAccountId, long targetAccountId, int opcode) {
    if (!enabled || actorAccountId <= 0L) {
      return GuardDecision.allow();
    }
    if (!tryConsumeRateQuota(actorAccountId, opcode)) {
      recordRateAudit(conn, auditDb, actorAccountId, targetAccountId, opcode);
      return GuardDecision.uniformReject();
    }
    boolean checkBlock = opcode == P12FriendMentorService.OP_SEARCH_ACCOUNT
        || opcode == P12FriendMentorService.OP_ADD_FRIEND;
    if (checkBlock && isMutuallyBlockedCached(conn, actorAccountId, targetAccountId)) {
      return GuardDecision.uniformReject();
    }
    return GuardDecision.allow();
  }

  public boolean isMutuallyBlockedCached(Connection conn, long accountA, long accountB) {
    if (!enabled || accountA <= 0L || accountB <= 0L || accountA == accountB) {
      return false;
    }
    Boolean cached = readCachedBlock(accountA, accountB);
    if (cached != null) {
      return cached;
    }
    if (conn == null) {
      return false;
    }
    try {
      boolean blocked = FriendLedger.isBlockedBetweenAccounts(conn, accountA, accountB);
      writeCachedBlock(accountA, accountB, blocked);
      return blocked;
    } catch (SQLException | RuntimeException failure) {
      log.warn("[l009] block lookup degraded a={} b={}: {}",
          accountA, accountB, failure.getMessage());
      return false;
    }
  }

  private Boolean readCachedBlock(long accountA, long accountB) {
    if (cacheTtlMs <= 0L) {
      return null;
    }
    AccountPair pair = AccountPair.of(accountA, accountB);
    CacheEntry entry = blockCache.get(pair);
    if (entry == null) {
      return null;
    }
    if (clockMs.getAsLong() < entry.expiresAtMs()) {
      return entry.blocked();
    }
    blockCache.remove(pair, entry);
    return null;
  }

  private void writeCachedBlock(long accountA, long accountB, boolean blocked) {
    if (cacheTtlMs <= 0L) {
      return;
    }
    AccountPair pair = AccountPair.of(accountA, accountB);
    long now = clockMs.getAsLong();
    if (!blockCache.containsKey(pair) && blockCache.size() >= MAX_MAP_ENTRIES) {
      evictBlockCacheCapacity(now);
    }
    blockCache.put(pair, new CacheEntry(blocked, now + cacheTtlMs));
  }

  private void evictBlockCacheCapacity(long now) {
    synchronized (blockCacheEvictLock) {
      if (blockCache.size() < MAX_MAP_ENTRIES) {
        return;
      }
      for (Map.Entry<AccountPair, CacheEntry> entry : blockCache.entrySet()) {
        if (entry.getValue().expiresAtMs() <= now) {
          blockCache.remove(entry.getKey(), entry.getValue());
        }
      }
      if (blockCache.size() < MAX_MAP_ENTRIES) {
        return;
      }
      int overflow = blockCache.size() - MAX_MAP_ENTRIES + 1;
      int toEvict = Math.max(overflow, BLOCK_CACHE_EVICT_BATCH);
      PriorityQueue<CacheEvictionCandidate> earliestHeap =
          new PriorityQueue<>(
              toEvict + 1, (a, b) -> Long.compare(b.expiresAtMs(), a.expiresAtMs()));
      for (Map.Entry<AccountPair, CacheEntry> entry : blockCache.entrySet()) {
        long exp = entry.getValue().expiresAtMs();
        if (earliestHeap.size() < toEvict) {
          earliestHeap.offer(new CacheEvictionCandidate(entry.getKey(), entry.getValue(), exp));
        } else if (exp < earliestHeap.peek().expiresAtMs()) {
          earliestHeap.poll();
          earliestHeap.offer(new CacheEvictionCandidate(entry.getKey(), entry.getValue(), exp));
        }
      }
      for (CacheEvictionCandidate candidate : earliestHeap) {
        blockCache.remove(candidate.pair(), candidate.entry());
      }
    }
  }

  private boolean tryConsumeRateQuota(long actorAccountId, int opcode) {
    long now = clockMs.getAsLong();
    int limit = rateLimitForOpcode(opcode);
    return rateWindows.tryConsume(new RateKey(actorAccountId, opcode), now, limit, rateWindowMs);
  }

  private int rateLimitForOpcode(int opcode) {
    if (opcode == P12FriendMentorService.OP_SEARCH_ACCOUNT) {
      return searchAccountLimit;
    }
    if (opcode == P12FriendMentorService.OP_ADD_FRIEND) {
      return addFriendLimit;
    }
    if (opcode == P12FriendMentorService.OP_ADD_BLOCKING) {
      return addBlockingLimit;
    }
    return DEFAULT_GENERIC_LIMIT;
  }

  private void recordRateAudit(
      Connection conn, Database auditDb, long actorAccountId, long targetAccountId, int opcode) {
    long occurredAt = clockMs.getAsLong();
    Database effectiveDb = auditDb != null ? auditDb : this.auditDatabase;
    if (effectiveDb != null) {
      enqueueAuditEvent(
          new AuditEvent(effectiveDb, actorAccountId, targetAccountId, opcode, occurredAt));
      return;
    }
    if (conn == null) {
      log.warn(
          "[l009] enum rate audit degraded to log (no auditDb/conn) actor={} target={} opcode={} occurredAt={}",
          actorAccountId, targetAccountId, opcode, occurredAt);
      return;
    }
    try {
      if (conn.isClosed() || conn.isReadOnly()) {
        log.warn(
            "[l009] enum rate audit degraded to log (read-only/closed conn) actor={} target={} opcode={} occurredAt={}",
            actorAccountId, targetAccountId, opcode, occurredAt);
        return;
      }
      ensureAuditTableForConnection(conn);
      insertAuditRow(conn, actorAccountId, targetAccountId, opcode, occurredAt);
    } catch (SQLException | RuntimeException failure) {
      log.warn(
          "[l009] enum rate audit degraded to log actor={} target={} opcode={} occurredAt={}: {}",
          actorAccountId, targetAccountId, opcode, occurredAt, failure.getMessage());
    }
  }

  private void enqueueAuditEvent(AuditEvent event) {
    boolean dropped = false;
    while (!auditQueue.offer(event)) {
      if (auditQueue.poll() != null) {
        dropped = true;
        pendingAudits.decrementAndGet();
      }
    }
    pendingAudits.incrementAndGet();
    if (dropped) {
      log.warn(
          "[l009] enum rate audit queue full (capacity={}), dropped oldest event actor={} opcode={}",
          MAX_AUDIT_QUEUE_SIZE, event.actorAccountId(), event.opcode());
    }
    ensureAuditWorkerStarted();
  }

  private void ensureAuditWorkerStarted() {
    if (!auditWorkerStarted.compareAndSet(false, true)) {
      return;
    }
    Thread worker = new Thread(this::runAuditWorkerLoop, "l009-enum-rate-audit");
    worker.setDaemon(true);
    worker.start();
  }

  private void runAuditWorkerLoop() {
    while (true) {
      AuditEvent event;
      try {
        event = auditQueue.take();
      } catch (InterruptedException ex) {
        Thread.currentThread().interrupt();
        return;
      }
      try {
        writeAuditToDatabase(event);
      } catch (Throwable failure) {
        log.warn(
            "[l009] async enum rate audit write failed actor={} target={} opcode={}: {}",
            event.actorAccountId(), event.targetAccountId(), event.opcode(), failure.getMessage());
      } finally {
        if (pendingAudits.decrementAndGet() <= 0) {
          synchronized (auditFlushLock) {
            auditFlushLock.notifyAll();
          }
        }
      }
    }
  }

  private void writeAuditToDatabase(AuditEvent event) {
    Database db = event.db();
    if (db.isReadOnlySnapshot()) {
      log.warn(
          "[l009] enum rate audit degraded to log (read-only snapshot db) actor={} target={} opcode={} occurredAt={}",
          event.actorAccountId(), event.targetAccountId(), event.opcode(), event.occurredAtMs());
      return;
    }
    try (Connection auditConn = db.open()) {
      if (auditConn.isReadOnly()) {
        log.warn(
            "[l009] enum rate audit degraded to log (read-only auditConn) actor={} target={} opcode={} occurredAt={}",
            event.actorAccountId(), event.targetAccountId(), event.opcode(), event.occurredAtMs());
        return;
      }
      ensureAuditTableForDatabase(db, auditConn);
      insertAuditRow(
          auditConn,
          event.actorAccountId(),
          event.targetAccountId(),
          event.opcode(),
          event.occurredAtMs());
    } catch (SQLException | RuntimeException failure) {
      log.warn(
          "[l009] enum rate audit DB write failed actor={} target={} opcode={} occurredAt={}: {}",
          event.actorAccountId(),
          event.targetAccountId(),
          event.opcode(),
          event.occurredAtMs(),
          failure.getMessage());
    }
  }

  private void ensureAuditTableForDatabase(Database db, Connection conn) throws SQLException {
    if (initializedAuditDbs.contains(db)) {
      return;
    }
    try (Statement st = conn.createStatement()) {
      st.execute(SQL_CREATE_AUDIT_TABLE);
    }
    initializedAuditDbs.add(db);
  }

  private void ensureAuditTableForConnection(Connection conn) throws SQLException {
    if (initializedAuditConns.contains(conn)) {
      return;
    }
    try (Statement st = conn.createStatement()) {
      st.execute(SQL_CREATE_AUDIT_TABLE);
    }
    initializedAuditConns.add(conn);
  }

  private static void insertAuditRow(
      Connection conn, long actorAccountId, long targetAccountId, int opcode, long occurredAt)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SQL_INSERT_AUDIT)) {
      ps.setLong(1, actorAccountId);
      ps.setLong(2, targetAccountId);
      ps.setInt(3, opcode);
      ps.setLong(4, occurredAt);
      ps.executeUpdate();
    }
  }

  private static List<Integer> queryAffectedPeerCharacters(
      Connection conn, long actorAccountId, long targetAccountId) throws SQLException {
    String sql = "SELECT DISTINCT peer.id FROM game_character peer "
        + "WHERE peer.account_id = ? AND peer.delete_at IS NULL AND ("
        + "EXISTS (SELECT 1 FROM p12_friend_relation rel "
        + "  JOIN game_character act ON act.name = rel.target_name AND act.account_id = ? AND act.delete_at IS NULL "
        + "  WHERE rel.character_id = peer.id AND rel.relation_type = 'FRIEND') "
        + "OR EXISTS (SELECT 1 FROM p12_friend_relation rel "
        + "  JOIN game_character act ON act.id = rel.character_id AND act.account_id = ? AND act.delete_at IS NULL "
        + "  WHERE rel.target_name = peer.name AND rel.relation_type = 'FRIEND')) "
        + "ORDER BY peer.id ASC";
    List<Integer> peerIds = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, targetAccountId);
      ps.setLong(2, actorAccountId);
      ps.setLong(3, actorAccountId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          peerIds.add(rs.getInt(1));
        }
      }
    }
    return peerIds;
  }

  private static void deleteBidirectionalFriends(
      Connection conn, long actorAccountId, long targetAccountId) throws SQLException {
    String sql = "DELETE FROM p12_friend_relation WHERE relation_type = 'FRIEND' AND ("
        + "(character_id IN (SELECT id FROM game_character WHERE account_id = ? AND delete_at IS NULL) "
        + " AND target_name IN (SELECT name FROM game_character WHERE account_id = ? AND delete_at IS NULL)) OR "
        + "(character_id IN (SELECT id FROM game_character WHERE account_id = ? AND delete_at IS NULL) "
        + " AND target_name IN (SELECT name FROM game_character WHERE account_id = ? AND delete_at IS NULL)))";
    executePairUpdate(conn, sql, actorAccountId, targetAccountId);
  }

  private static void deleteBidirectionalBestFriends(
      Connection conn, long actorAccountId, long targetAccountId) throws SQLException {
    if (!tableExists(conn, "account")) {
      return;
    }
    String legacySql = "DELETE FROM p12_friend_relation WHERE relation_type = 'BEST_FRIEND' AND ("
        + "(character_id IN (SELECT id FROM game_character WHERE account_id = ? AND delete_at IS NULL) "
        + " AND target_name IN (SELECT login FROM account WHERE id = ?)) OR "
        + "(character_id IN (SELECT id FROM game_character WHERE account_id = ? AND delete_at IS NULL) "
        + " AND target_name IN (SELECT login FROM account WHERE id = ?)))";
    executePairUpdate(conn, legacySql, actorAccountId, targetAccountId);
    if (!tableExists(conn, "p12_best_friend_relation")) {
      return;
    }
    String bestSql = "DELETE FROM p12_best_friend_relation WHERE "
        + "(character_id IN (SELECT id FROM game_character WHERE account_id = ? AND delete_at IS NULL) "
        + " AND target_login IN (SELECT login FROM account WHERE id = ?)) OR "
        + "(character_id IN (SELECT id FROM game_character WHERE account_id = ? AND delete_at IS NULL) "
        + " AND target_login IN (SELECT login FROM account WHERE id = ?))";
    executePairUpdate(conn, bestSql, actorAccountId, targetAccountId);
  }

  private static void executePairUpdate(
      Connection conn, String sql, long accountA, long accountB) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountA);
      ps.setLong(2, accountB);
      ps.setLong(3, accountB);
      ps.setLong(4, accountA);
      ps.executeUpdate();
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_schema WHERE type = 'table' AND name = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }
}
