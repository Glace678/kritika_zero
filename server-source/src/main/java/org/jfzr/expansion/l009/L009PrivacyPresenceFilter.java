/* 【模块职责】提供全账号双向好友/师徒清理、代际版本号防 TOCTOU 短TTL黑名单过滤（好友/详情/组队/城镇AOI）与防枚举滑动窗口限流脱敏守卫。
 * 【上游入口与下游输出】供 FriendLedger、FriendQueries、FriendPushBridge、P12TownOtherPlayerDetailService、PartyDirectoryOps、TownServiceRouter 与 FriendRequests 挂载调用；只读复用 FriendLedger.isBlockedBetweenAccounts，自举 l009_enum_rate_audit。
 * 【线程模型与不变量】并发安全（ConcurrentHashMap 缓存 + 单调递增 epoch 防事务前陈旧回填）；空连接与 DB 异常一律 Fail-Closed 隐藏目标；黑名单与限流拒绝回执统一不可区分。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改过滤或限流逻辑后执行 python3 server-source/build.py 并运行 org.jfzr.expansion.L009PrivacyPresenceFilterTest。
 */

package org.jfzr.expansion.l009;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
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

  private static final int MAX_MAP_ENTRIES = 16_384;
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

  private record CacheEntry(boolean blocked, long expiresAtMs, long epoch) {}

  private record RateKey(long accountId, int opcode) {}

  private final LongSupplier clockMs;
  private final long cacheTtlMs;
  private final long rateWindowMs;
  private final int searchAccountLimit;
  private final int addFriendLimit;
  private final int addBlockingLimit;
  private final AtomicLong epochSequence = new AtomicLong(0L);
  private final AtomicLong globalResetEpoch = new AtomicLong(0L);
  private final ConcurrentHashMap<AccountPair, Long> pairEpochs = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<AccountPair, CacheEntry> blockCache = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<RateKey, Deque<Long>> rateWindows = new ConcurrentHashMap<>();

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

  public static void invalidateAccountPairAfterCommit(long accountA, long accountB) {
    DEFAULT.invalidatePairAfterCommit(accountA, accountB);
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

  public static GuardDecision checkSocialActionGuard(
      Connection conn, long actorAccountId, long targetAccountId, int opcode) {
    return DEFAULT.evaluateSocialActionGuard(conn, actorAccountId, targetAccountId, opcode);
  }

  public static void sanitizeLookupReply(Map<String, Object> reply, boolean allowed) {
    if (reply == null) {
      return;
    }
    if (!allowed) {
      for (String key : REJECTED_STRIP_KEYS) {
        reply.remove(key);
      }
      reply.put("Result", UNIFORM_REJECT_RESULT);
      return;
    }
    reply.remove("TargetOidAccount");
    reply.remove("OidAccount");
  }

  public List<Integer> purgeFriendlyRelations(
      Connection conn, long actorAccountId, long targetAccountId) throws SQLException {
    if (!enabled || conn == null || actorAccountId <= 0L
        || targetAccountId <= 0L || actorAccountId == targetAccountId) {
      return List.of();
    }
    // 事务提交前先递增代际版本号，阻断并发读线程将旧未拉黑结果回填进缓存。
    bumpPairEpoch(AccountPair.of(actorAccountId, targetAccountId));
    List<Integer> affectedPeers = queryAffectedPeerCharacters(conn, actorAccountId, targetAccountId);
    deleteBidirectionalFriends(conn, actorAccountId, targetAccountId);
    deleteBidirectionalBestFriends(conn, actorAccountId, targetAccountId);
    purgeBidirectionalMentorBindings(conn, actorAccountId, targetAccountId);
    return List.copyOf(affectedPeers);
  }

  public void invalidatePair(long accountA, long accountB) {
    if (accountA > 0L && accountB > 0L) {
      bumpPairEpoch(AccountPair.of(accountA, accountB));
    }
  }

  public void invalidatePairAfterCommit(long accountA, long accountB) {
    if (accountA > 0L && accountB > 0L) {
      bumpPairEpoch(AccountPair.of(accountA, accountB));
    }
  }

  public long currentPairEpoch(long accountA, long accountB) {
    if (accountA <= 0L || accountB <= 0L) {
      return globalResetEpoch.get();
    }
    return currentEpoch(AccountPair.of(accountA, accountB));
  }

  public void clearAllState() {
    globalResetEpoch.set(epochSequence.incrementAndGet());
    pairEpochs.clear();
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
    Boolean cached = readCachedBlock(AccountPair.of(viewerAccountId, otherAccountId));
    if (cached != null) {
      return !cached;
    }
    if (db == null) {
      return false;
    }
    try (Connection conn = db.open()) {
      return !isMutuallyBlockedCached(conn, viewerAccountId, otherAccountId);
    } catch (SQLException | RuntimeException failure) {
      log.warn("[l009] town AOI block check failed (fail-closed) viewer={} other={}: {}",
          viewerAccountId, otherAccountId, failure.getMessage());
      return false;
    }
  }

  public GuardDecision evaluateSocialActionGuard(
      Connection conn, long actorAccountId, long targetAccountId, int opcode) {
    if (!enabled || actorAccountId <= 0L) {
      return GuardDecision.allow();
    }
    if (!tryConsumeRateQuota(actorAccountId, opcode)) {
      recordRateAudit(conn, actorAccountId, targetAccountId, opcode);
      return GuardDecision.uniformReject();
    }
    if (requiresBlockCheck(opcode) && isMutuallyBlockedCached(conn, actorAccountId, targetAccountId)) {
      return GuardDecision.uniformReject();
    }
    return GuardDecision.allow();
  }

  public boolean isBlockedInDb(Connection conn, long accountA, long accountB) {
    if (!enabled || accountA <= 0L || accountB <= 0L || accountA == accountB) {
      return false;
    }
    if (conn == null) {
      return true;
    }
    try {
      return FriendLedger.isBlockedBetweenAccounts(conn, accountA, accountB);
    } catch (SQLException | RuntimeException failure) {
      log.warn("[l009] block lookup failed (fail-closed) a={} b={}: {}",
          accountA, accountB, failure.getMessage());
      return true;
    }
  }

  public boolean isMutuallyBlockedCached(Connection conn, long accountA, long accountB) {
    if (!enabled || accountA <= 0L || accountB <= 0L || accountA == accountB) {
      return false;
    }
    AccountPair pair = AccountPair.of(accountA, accountB);
    Boolean cached = readCachedBlock(pair);
    if (cached != null) {
      return cached;
    }
    if (conn == null) {
      return true;
    }
    long epochSnapshot = currentEpoch(pair);
    try {
      boolean blocked = FriendLedger.isBlockedBetweenAccounts(conn, accountA, accountB);
      writeCachedBlock(pair, blocked, epochSnapshot);
      return blocked;
    } catch (SQLException | RuntimeException failure) {
      log.warn("[l009] block lookup failed (fail-closed) a={} b={}: {}",
          accountA, accountB, failure.getMessage());
      return true;
    }
  }

  private static boolean requiresBlockCheck(int opcode) {
    return opcode == P12FriendMentorService.OP_SEARCH_ACCOUNT
        || opcode == P12FriendMentorService.OP_ADD_FRIEND
        || opcode == P12FriendMentorService.OP_ADD_BEST_FRIEND
        || opcode == P12FriendMentorService.OP_RESPONSE_ADD_FRIEND
        || opcode == P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND
        || opcode == P12FriendMentorService.OP_APPLY_MENTOR
        || opcode == P12FriendMentorService.OP_REPLY_MENTOR;
  }

  private long currentEpoch(AccountPair pair) {
    Long pairEpoch = pairEpochs.get(pair);
    long base = globalResetEpoch.get();
    if (pairEpoch == null) {
      return base;
    }
    return Math.max(base, pairEpoch);
  }

  private long bumpPairEpoch(AccountPair pair) {
    if (pairEpochs.size() >= MAX_MAP_ENTRIES) {
      globalResetEpoch.set(epochSequence.incrementAndGet());
      pairEpochs.clear();
    }
    long nextEpoch = epochSequence.incrementAndGet();
    blockCache.compute(pair, (key, existing) -> {
      pairEpochs.put(key, nextEpoch);
      return null;
    });
    return nextEpoch;
  }

  private Boolean readCachedBlock(AccountPair pair) {
    if (cacheTtlMs <= 0L) {
      return null;
    }
    CacheEntry entry = blockCache.get(pair);
    if (entry == null) {
      return null;
    }
    if (entry.epoch() == currentEpoch(pair) && clockMs.getAsLong() < entry.expiresAtMs()) {
      return entry.blocked();
    }
    blockCache.remove(pair, entry);
    return null;
  }

  private void writeCachedBlock(AccountPair pair, boolean blocked, long epochSnapshot) {
    if (cacheTtlMs <= 0L) {
      return;
    }
    if (blockCache.size() >= MAX_MAP_ENTRIES) {
      blockCache.clear();
    }
    long expiresAt = clockMs.getAsLong() + cacheTtlMs;
    blockCache.compute(pair, (key, existing) -> {
      if (currentEpoch(key) != epochSnapshot) {
        return existing;
      }
      return new CacheEntry(blocked, expiresAt, epochSnapshot);
    });
  }

  private boolean tryConsumeRateQuota(long actorAccountId, int opcode) {
    if (rateWindows.size() >= MAX_MAP_ENTRIES) {
      rateWindows.clear();
    }
    Deque<Long> window = rateWindows.computeIfAbsent(
        new RateKey(actorAccountId, opcode), ignored -> new ArrayDeque<>());
    long now = clockMs.getAsLong();
    long cutoff = now - rateWindowMs;
    int limit = rateLimitForOpcode(opcode);
    synchronized (window) {
      while (!window.isEmpty() && window.peekFirst() <= cutoff) {
        window.removeFirst();
      }
      if (window.size() >= limit) {
        return false;
      }
      window.addLast(now);
      return true;
    }
  }

  private int rateLimitForOpcode(int opcode) {
    if (opcode == P12FriendMentorService.OP_SEARCH_ACCOUNT) {
      return searchAccountLimit;
    }
    if (opcode == P12FriendMentorService.OP_ADD_FRIEND
        || opcode == P12FriendMentorService.OP_ADD_BEST_FRIEND) {
      return addFriendLimit;
    }
    if (opcode == P12FriendMentorService.OP_ADD_BLOCKING) {
      return addBlockingLimit;
    }
    return DEFAULT_GENERIC_LIMIT;
  }

  private void recordRateAudit(
      Connection conn, long actorAccountId, long targetAccountId, int opcode) {
    if (conn == null) {
      return;
    }
    try (Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS l009_enum_rate_audit ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, actor_account_id INTEGER NOT NULL, "
          + "target_account_id INTEGER NOT NULL, opcode INTEGER NOT NULL, "
          + "occurred_at INTEGER NOT NULL)");
      String sql = "INSERT INTO l009_enum_rate_audit("
          + "actor_account_id, target_account_id, opcode, occurred_at) VALUES(?, ?, ?, ?)";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, actorAccountId);
        ps.setLong(2, targetAccountId);
        ps.setInt(3, opcode);
        ps.setLong(4, clockMs.getAsLong());
        ps.executeUpdate();
      }
    } catch (SQLException | RuntimeException failure) {
      log.warn("[l009] enum rate audit skipped actor={} opcode={}: {}",
          actorAccountId, opcode, failure.getMessage());
    }
  }

  private static List<Integer> queryAffectedPeerCharacters(
      Connection conn, long actorAccountId, long targetAccountId) throws SQLException {
    String sql = "SELECT DISTINCT peer.id FROM game_character peer WHERE peer.account_id = ? AND ("
        + "EXISTS (SELECT 1 FROM p12_friend_relation rel "
        + "  JOIN game_character act ON act.name = rel.target_name AND act.account_id = ? "
        + "  WHERE rel.character_id = peer.id AND rel.relation_type = 'FRIEND') "
        + "OR EXISTS (SELECT 1 FROM p12_friend_relation rel "
        + "  JOIN game_character act ON act.id = rel.character_id AND act.account_id = ? "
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
        + "(character_id IN (SELECT id FROM game_character WHERE account_id = ?) "
        + " AND target_name IN (SELECT name FROM game_character WHERE account_id = ?)) OR "
        + "(character_id IN (SELECT id FROM game_character WHERE account_id = ?) "
        + " AND target_name IN (SELECT name FROM game_character WHERE account_id = ?)))";
    executePairUpdate(conn, sql, actorAccountId, targetAccountId);
  }

  private static void deleteBidirectionalBestFriends(
      Connection conn, long actorAccountId, long targetAccountId) throws SQLException {
    if (!tableExists(conn, "account")) {
      return;
    }
    String legacySql = "DELETE FROM p12_friend_relation WHERE relation_type = 'BEST_FRIEND' AND ("
        + "(character_id IN (SELECT id FROM game_character WHERE account_id = ?) "
        + " AND target_name IN (SELECT login FROM account WHERE id = ?)) OR "
        + "(character_id IN (SELECT id FROM game_character WHERE account_id = ?) "
        + " AND target_name IN (SELECT login FROM account WHERE id = ?)))";
    executePairUpdate(conn, legacySql, actorAccountId, targetAccountId);
    if (!tableExists(conn, "p12_best_friend_relation")) {
      return;
    }
    String bestSql = "DELETE FROM p12_best_friend_relation WHERE "
        + "(character_id IN (SELECT id FROM game_character WHERE account_id = ?) "
        + " AND target_login IN (SELECT login FROM account WHERE id = ?)) OR "
        + "(character_id IN (SELECT id FROM game_character WHERE account_id = ?) "
        + " AND target_login IN (SELECT login FROM account WHERE id = ?))";
    executePairUpdate(conn, bestSql, actorAccountId, targetAccountId);
  }

  private void purgeBidirectionalMentorBindings(
      Connection conn, long actorAccountId, long targetAccountId) throws SQLException {
    if (!tableExists(conn, "p12_mentor_binding")) {
      return;
    }
    String pairFilter =
        "((mentor_id IN (SELECT id FROM game_character WHERE account_id = ?) "
            + " AND apprentice_id IN (SELECT id FROM game_character WHERE account_id = ?)) OR "
            + "(mentor_id IN (SELECT id FROM game_character WHERE account_id = ?) "
            + " AND apprentice_id IN (SELECT id FROM game_character WHERE account_id = ?)))";
    if (tableExists(conn, "l009_mentor_break_deny_cooldown")) {
      String deleteCooldownSql =
          "DELETE FROM l009_mentor_break_deny_cooldown WHERE binding_id IN ("
              + "SELECT id FROM p12_mentor_binding WHERE " + pairFilter + ")";
      executePairUpdate(conn, deleteCooldownSql, actorAccountId, targetAccountId);
    }
    if (!columnExists(conn, "p12_mentor_binding", "break_requester_id")) {
      String minimalSql = "UPDATE p12_mentor_binding SET status = 'BROKEN' "
          + "WHERE status IN ('ACTIVE', 'PENDING') AND " + pairFilter;
      executePairUpdate(conn, minimalSql, actorAccountId, targetAccountId);
      return;
    }
    String sql = "UPDATE p12_mentor_binding "
        + "SET status = CASE WHEN status IN ('ACTIVE', 'PENDING') THEN 'BROKEN' ELSE status END, "
        + "break_requester_id = 0, break_requested_at = 0, break_expires_at = 0, updated_at = ? "
        + "WHERE (status IN ('ACTIVE', 'PENDING') OR break_requester_id <> 0) AND " + pairFilter;
    long nowSec = clockMs.getAsLong() / 1_000L;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowSec);
      ps.setLong(2, actorAccountId);
      ps.setLong(3, targetAccountId);
      ps.setLong(4, targetAccountId);
      ps.setLong(5, actorAccountId);
      ps.executeUpdate();
    }
  }

  private static boolean columnExists(Connection conn, String tableName, String columnName)
      throws SQLException {
    String sql = "PRAGMA table_info(" + tableName + ")";
    try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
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
