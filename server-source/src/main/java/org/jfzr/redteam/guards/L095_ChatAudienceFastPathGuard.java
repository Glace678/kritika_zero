// 【模块职责】提供聊天热路径 FairPlay 单消息去重、O(1) 在线角色名索引、账号级黑名单短缓存与覆盖索引辅助胶囊。
// 【上游入口与下游输出】供 ChatSync/ChatAudience/社交黑名单写入及改名同步 1 行接入；输出去重信号、受众过滤结果与密聊目标会话。
// 【线程模型与不变量】并发安全无全局锁；黑名单按账号级建键并保持 fail-closed，离线小号变更回退全量失效不污染缓存。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后执行 build.py 与 org.jfzr.loadlab.L095_ChatAudienceFastPathGuardTest，勿改协议与禁区类。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.jfzr.data.Database;
import org.jfzr.economy.ChatSync;
import org.jfzr.fairplay.EconomyAndProtocolValidator.Scene;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L095_ChatAudienceFastPathGuard {
  private static final Logger log = LoggerFactory.getLogger(L095_ChatAudienceFastPathGuard.class);

  public static final Duration DEFAULT_TTL = Duration.ofSeconds(5);
  public static final Duration MIN_TTL = Duration.ofSeconds(1);
  public static final Duration MAX_TTL = Duration.ofSeconds(60);
  public static final int DEFAULT_MAX_ENTRIES = 8192;
  public static final String FRIEND_RELATION_TABLE = "p12_friend_relation";
  public static final String BLOCKLIST_INDEX_NAME = "idx_p12_friend_relation_target_type";

  private static final String CREATE_BLOCKLIST_INDEX_SQL =
      "CREATE INDEX IF NOT EXISTS " + BLOCKLIST_INDEX_NAME + " ON " + FRIEND_RELATION_TABLE
          + " (target_name, relation_type, character_id)";

  private static final String LOAD_BLOCKED_TARGETS_SQL =
      "SELECT DISTINCT peer_ch.id, peer_ch.account_id FROM p12_friend_relation rel "
          + "JOIN game_character sender_ch ON sender_ch.id = ? "
          + "JOIN game_character sibling ON sibling.account_id = sender_ch.account_id "
          + "JOIN game_character blocker ON blocker.id = rel.character_id "
          + "JOIN game_character peer_ch ON peer_ch.account_id = blocker.account_id "
          + "WHERE rel.relation_type = 'BLOCKED' AND rel.target_name = sibling.name";

  private static final L095_ChatAudienceFastPathGuard SHARED = new L095_ChatAudienceFastPathGuard();

  private final OnlineCharacterNameIndex nameIndex;
  private final BlockedTargetsCache blockedCache;
  private final AtomicLong offlineFallbackInvalidations = new AtomicLong(0L);

  public L095_ChatAudienceFastPathGuard() {
    this(DEFAULT_TTL, DEFAULT_MAX_ENTRIES, System::nanoTime);
  }

  public L095_ChatAudienceFastPathGuard(Duration ttl, int maxEntries, LongSupplier nanoClock) {
    this(new OnlineCharacterNameIndex(), new BlockedTargetsCache(ttl, maxEntries, nanoClock));
  }

  public L095_ChatAudienceFastPathGuard(
      OnlineCharacterNameIndex nameIndex, BlockedTargetsCache blockedCache) {
    this.nameIndex = Objects.requireNonNull(nameIndex, "nameIndex");
    this.blockedCache = Objects.requireNonNull(blockedCache, "blockedCache");
  }

  public static L095_ChatAudienceFastPathGuard shared() { return SHARED; }
  public static MessageProtocolScope newProtocolScope() { return new MessageProtocolScope(); }
  public static String blocklistQuerySql() { return LOAD_BLOCKED_TARGETS_SQL; }

  public static Signal observeChatProtocolOnce(
      Database db, Session sender, int rawLength, int sanitizedLength) {
    if (sender == null) {
      return Signal.OK;
    }
    int effectiveLength = Math.max(Math.max(0, rawLength), Math.max(0, sanitizedLength));
    return FairPlayReportBridge.checkProtocolMessage(
        db, sender, resolveChatScene(sender), Scene.ANY, effectiveLength, ChatSync.MAX_RAW_LENGTH);
  }

  public static Signal observeChatProtocolOnce(
      MessageProtocolScope scope, Database db, Session sender, int rawLength, int sanitizedLength) {
    if (scope == null) {
      return observeChatProtocolOnce(db, sender, rawLength, sanitizedLength);
    }
    return scope.observeOnce(db, sender, rawLength, sanitizedLength);
  }

  public static Scene resolveChatScene(Session sender) {
    if (sender != null && !sender.villageEntry() && sender.stageRoom() != null) {
      return Scene.STAGE;
    }
    return Scene.TOWN;
  }

  public static boolean ensureBlocklistIndex(Connection conn) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (!tableExists(conn, FRIEND_RELATION_TABLE)) {
      return false;
    }
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(CREATE_BLOCKLIST_INDEX_SQL);
    }
    return true;
  }

  public void onCharacterEnter(int characterId, long accountId, String characterName, Session session) {
    nameIndex.register(characterId, accountId, characterName, session);
  }

  public void onCharacterLeave(int characterId, Session session) {
    nameIndex.unregister(characterId, session);
  }

  public void onCharacterRename(int characterId, String oldName, String newName) {
    OnlineEntry prior = nameIndex.lookupByCharacterId(characterId);
    nameIndex.rename(characterId, oldName, newName);
    if (prior != null) {
      invalidateEntry(prior);
      return;
    }
    invalidateByTargetName(oldName);
  }

  public Session resolveWhisperTarget(String targetName, Predicate<Session> activeCheck) {
    return nameIndex.resolveActiveTarget(targetName, activeCheck);
  }

  public List<Session> filterBlockedRecipients(
      Database db, Session sender, int ownerCharId, List<Session> recipients) {
    if (db == null || ownerCharId <= 0 || recipients == null || !hasOtherPeer(recipients, sender)) {
      return recipients;
    }
    long accountId = sender == null ? -1L : sender.accountId();
    BlockedTargets blocked;
    try {
      blocked = blockedCache.getOrLoad(db, accountId, ownerCharId);
    } catch (SQLException ex) {
      log.warn("[L095] Blocklist cache load failed for sender={}: {}", ownerCharId, ex.getMessage());
      return retainOnlySender(recipients, sender);
    }
    if (blocked == null || blocked.isEmpty()) {
      return recipients;
    }
    List<Session> filtered = new ArrayList<>(recipients.size());
    for (Session peer : recipients) {
      if (peer == sender || !blocked.matches(peer)) {
        filtered.add(peer);
      }
    }
    return filtered;
  }

  public boolean isWhisperBlocked(Database db, Session sender, int ownerCharId, Session recipient) {
    if (db == null || ownerCharId <= 0 || recipient == null || recipient == sender) {
      return false;
    }
    long accountId = sender == null ? -1L : sender.accountId();
    try {
      return blockedCache.getOrLoad(db, accountId, ownerCharId).matches(recipient);
    } catch (SQLException ex) {
      log.warn(
          "[L095] Whisper blocklist check failed for sender={}, recipient={}: {}",
          ownerCharId, recipient.characterId(), ex.getMessage());
      return true;
    }
  }

  public void invalidateAccount(long accountId) { blockedCache.invalidateAccount(accountId); }
  public void invalidateSender(int ownerCharId) { blockedCache.invalidateSender(ownerCharId); }
  public void invalidateAll() { blockedCache.invalidateAll(); }
  public OnlineCharacterNameIndex nameIndex() { return nameIndex; }
  public BlockedTargetsCache blockedCache() { return blockedCache; }
  public long offlineFallbackInvalidations() { return offlineFallbackInvalidations.get(); }

  public void invalidateByTargetName(String targetName) {
    OnlineEntry entry = nameIndex.lookup(targetName);
    if (entry != null) {
      invalidateEntry(entry);
      return;
    }
    offlineFallbackInvalidations.incrementAndGet();
    blockedCache.invalidateAll();
  }

  private void invalidateEntry(OnlineEntry entry) {
    if (entry.accountId() > 0L) {
      blockedCache.invalidateAccount(entry.accountId());
    }
    blockedCache.invalidateSender(entry.characterId());
  }

  private static boolean hasOtherPeer(List<Session> recipients, Session sender) {
    for (Session peer : recipients) {
      if (peer != sender) {
        return true;
      }
    }
    return false;
  }

  private static List<Session> retainOnlySender(List<Session> recipients, Session sender) {
    List<Session> retained = new ArrayList<>(1);
    for (Session peer : recipients) {
      if (peer == sender) {
        retained.add(peer);
      }
    }
    return retained;
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_schema WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  public static final class MessageProtocolScope {
    private final AtomicBoolean observed = new AtomicBoolean(false);
    private volatile Signal lastSignal = Signal.OK;

    public Signal observeOnce(Database db, Session sender, int rawLength, int sanitizedLength) {
      if (observed.compareAndSet(false, true)) {
        lastSignal = observeChatProtocolOnce(db, sender, rawLength, sanitizedLength);
      }
      return lastSignal;
    }

    public boolean wasObserved() { return observed.get(); }
  }

  public record OnlineEntry(int characterId, long accountId, String characterName, Session session) {}

  public static final class OnlineCharacterNameIndex {
    private final ConcurrentHashMap<String, OnlineEntry> byName = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, String> nameByCharId = new ConcurrentHashMap<>();

    public void register(int characterId, long accountId, String characterName, Session session) {
      String normalized = normalizeName(characterName);
      if (characterId <= 0 || normalized == null || session == null) {
        return;
      }
      String oldName = nameByCharId.put(characterId, normalized);
      if (oldName != null && !oldName.equals(normalized)) {
        removeIfOwned(oldName, characterId);
      }
      OnlineEntry replaced =
          byName.put(normalized, new OnlineEntry(characterId, accountId, normalized, session));
      if (replaced != null && replaced.characterId() != characterId) {
        nameByCharId.remove(replaced.characterId(), normalized);
      }
    }

    public void unregister(int characterId, Session session) {
      String currentName = characterId <= 0 ? null : nameByCharId.get(characterId);
      OnlineEntry entry = currentName == null ? null : byName.get(currentName);
      if (entry != null && entry.characterId() == characterId
          && (session == null || entry.session() == session)) {
        byName.remove(currentName, entry);
        nameByCharId.remove(characterId, currentName);
      }
    }

    public void rename(int characterId, String oldName, String newName) {
      if (characterId <= 0 || normalizeName(newName) == null) {
        return;
      }
      String trackedName = nameByCharId.get(characterId);
      String priorName = trackedName != null ? trackedName : normalizeName(oldName);
      OnlineEntry prior = priorName == null ? null : byName.get(priorName);
      if (priorName != null) {
        removeIfOwned(priorName, characterId);
      }
      if (prior != null && prior.characterId() == characterId) {
        register(characterId, prior.accountId(), newName, prior.session());
      }
    }

    public OnlineEntry lookup(String targetName) {
      String key = normalizeName(targetName);
      return key == null ? null : byName.get(key);
    }

    public OnlineEntry lookupByCharacterId(int characterId) {
      String name = nameByCharId.get(characterId);
      return name == null ? null : byName.get(name);
    }

    public Session resolveActiveTarget(String targetName, Predicate<Session> activeCheck) {
      String key = normalizeName(targetName);
      OnlineEntry entry = key == null ? null : byName.get(key);
      if (entry == null) {
        return null;
      }
      Session session = entry.session();
      boolean active = session != null && session.characterId() == entry.characterId()
          && (activeCheck == null || activeCheck.test(session));
      if (!active) {
        byName.remove(key, entry);
        nameByCharId.remove(entry.characterId(), key);
        return null;
      }
      return session;
    }

    public int size() { return byName.size(); }
    public void clear() { byName.clear(); nameByCharId.clear(); }

    private void removeIfOwned(String name, int characterId) {
      byName.computeIfPresent(
          name, (k, existing) -> existing.characterId() == characterId ? null : existing);
    }

    private static String normalizeName(String raw) {
      return raw == null || raw.isBlank() ? null : raw.strip();
    }
  }

  public record BlockedTargets(Set<Integer> charIds, Set<Long> accountIds) {
    public static final BlockedTargets EMPTY = new BlockedTargets(Set.of(), Set.of());

    public BlockedTargets {
      charIds = charIds == null || charIds.isEmpty() ? Set.of() : Set.copyOf(charIds);
      accountIds = accountIds == null || accountIds.isEmpty() ? Set.of() : Set.copyOf(accountIds);
    }

    public boolean isEmpty() { return charIds.isEmpty() && accountIds.isEmpty(); }

    public boolean matches(Session peer) {
      if (peer == null) {
        return false;
      }
      if (charIds.contains(peer.characterId())) {
        return true;
      }
      return peer.accountId() > 0L && accountIds.contains(peer.accountId());
    }
  }

  @FunctionalInterface
  public interface BlockedTargetsLoader {
    BlockedTargets load(int ownerCharId) throws SQLException;
  }

  public static final class BlockedTargetsCache {
    private final long ttlNanos;
    private final int maxEntries;
    private final LongSupplier nanoClock;
    private final AtomicLong insertSeq = new AtomicLong(0L);
    private final AtomicLong loadCount = new AtomicLong(0L);
    private final AtomicLong hitCount = new AtomicLong(0L);
    private final ConcurrentHashMap<CacheKey, CacheEntry> entries = new ConcurrentHashMap<>();
    private final Map<Database, Boolean> tableExistsCache =
        Collections.synchronizedMap(new WeakHashMap<>());

    public BlockedTargetsCache(Duration ttl, int maxEntries, LongSupplier nanoClock) {
      Objects.requireNonNull(ttl, "ttl");
      if (ttl.compareTo(MIN_TTL) < 0 || ttl.compareTo(MAX_TTL) > 0) {
        throw new IllegalArgumentException("Cache TTL must be within [1s, 60s]");
      }
      if (maxEntries <= 0) {
        throw new IllegalArgumentException("maxEntries must be > 0");
      }
      this.ttlNanos = ttl.toNanos();
      this.maxEntries = maxEntries;
      this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
    }

    public BlockedTargets getOrLoad(Database db, long accountId, int ownerCharId) throws SQLException {
      Objects.requireNonNull(db, "db");
      return getOrLoad(accountId, ownerCharId, charId -> loadFromDatabase(db, charId));
    }

    public BlockedTargets getOrLoad(
        long accountId, int ownerCharId, BlockedTargetsLoader loader) throws SQLException {
      Objects.requireNonNull(loader, "loader");
      CacheKey key = CacheKey.of(accountId, ownerCharId);
      long now = nanoClock.getAsLong();
      CacheEntry cached = entries.get(key);
      if (cached != null && now < cached.expiresAtNanos()) {
        hitCount.incrementAndGet();
        return cached.targets();
      }
      BlockedTargets fresh = loader.load(ownerCharId);
      BlockedTargets safe = fresh == null ? BlockedTargets.EMPTY : fresh;
      loadCount.incrementAndGet();
      evictIfNeeded(now);
      entries.put(key, new CacheEntry(safe, now + ttlNanos, insertSeq.incrementAndGet()));
      return safe;
    }

    public void invalidateAccount(long accountId) {
      if (accountId > 0L) {
        entries.remove(new CacheKey(true, accountId));
      }
    }

    public void invalidateSender(int ownerCharId) {
      if (ownerCharId > 0) {
        entries.remove(new CacheKey(false, ownerCharId));
      }
    }

    public void invalidateAll() { entries.clear(); tableExistsCache.clear(); }
    public int size() { return entries.size(); }
    public long loadCount() { return loadCount.get(); }
    public long hitCount() { return hitCount.get(); }

    private BlockedTargets loadFromDatabase(Database db, int ownerCharId) throws SQLException {
      Boolean cachedTableExists = tableExistsCache.get(db);
      if (Boolean.FALSE.equals(cachedTableExists)) {
        return BlockedTargets.EMPTY;
      }
      try (Connection conn = db.open()) {
        if (cachedTableExists == null) {
          boolean exists = tableExists(conn, FRIEND_RELATION_TABLE);
          tableExistsCache.put(db, exists);
          if (!exists) {
            return BlockedTargets.EMPTY;
          }
        }
        return queryBlockedTargets(conn, ownerCharId);
      }
    }

    private static BlockedTargets queryBlockedTargets(Connection conn, int ownerCharId)
        throws SQLException {
      Set<Integer> charIds = new HashSet<>();
      Set<Long> accountIds = new HashSet<>();
      try (PreparedStatement ps = conn.prepareStatement(LOAD_BLOCKED_TARGETS_SQL)) {
        ps.setInt(1, ownerCharId);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            charIds.add(rs.getInt(1));
            accountIds.add(rs.getLong(2));
          }
        }
      }
      return charIds.isEmpty() && accountIds.isEmpty()
          ? BlockedTargets.EMPTY
          : new BlockedTargets(charIds, accountIds);
    }

    private void evictIfNeeded(long now) {
      if (entries.size() < maxEntries) {
        return;
      }
      entries.entrySet().removeIf(entry -> now >= entry.getValue().expiresAtNanos());
      if (entries.size() < maxEntries) {
        return;
      }
      entries.entrySet().stream()
          .min(Comparator.comparingLong(entry -> entry.getValue().insertOrder()))
          .ifPresent(oldest -> entries.remove(oldest.getKey()));
    }

    private record CacheKey(boolean byAccount, long id) {
      static CacheKey of(long accountId, int ownerCharId) {
        return accountId > 0L ? new CacheKey(true, accountId) : new CacheKey(false, ownerCharId);
      }
    }

    private record CacheEntry(BlockedTargets targets, long expiresAtNanos, long insertOrder) {}
  }
}
