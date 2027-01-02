// 【模块职责】提供 L096 怪物掉落防瞬移会话索引的无锁弱键防线胶囊，消除全局 synchronized WeakHashMap 尾延迟尖峰。
// 【上游入口与下游输出】供 MonsterLootSync.guardFor 与离房/断线清理入口 1 行接线调用；维护会话到防瞬移状态的弱键并发映射。
// 【线程模型与不变量】稳态读路径无全局锁且不触碰 ReferenceQueue；按对象身份哈希与引用相等索引，写路径/离房惰性排空 GC 弱引用。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 L096_LootGuardLockFreeIndexGuardTest 验证尾延迟、状态切换语义、evict 与 GC 回收。
package org.jfzr.redteam.guards;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.jfzr.session.Session;

/**
 * Lock-free weak-identity-key session guard index (L096) replacing {@code
 * Collections.synchronizedMap(new WeakHashMap<>())} in {@code MonsterLootSync.GUARDS}.
 */
public final class L096_LootGuardLockFreeIndexGuard<T> {
  public static final double DEFAULT_MAX_PLAYER_BURST_HORIZONTAL = 450.0;
  public static final double DEFAULT_MAX_PLAYER_BURST_VERTICAL = 300.0;
  private static final int DEFAULT_INITIAL_CAPACITY = 256;
  private static final int MAX_EXPUNGE_PER_CALL = 32;

  private static final L096_LootGuardLockFreeIndexGuard<Object> DEFAULT_INSTANCE =
      new L096_LootGuardLockFreeIndexGuard<>(DEFAULT_INITIAL_CAPACITY);
  private static final ThreadLocal<LookupKey> THREAD_LOOKUP_KEY =
      ThreadLocal.withInitial(LookupKey::new);

  private final ConcurrentHashMap<IdentityKey, T> entries;
  private final ReferenceQueue<Session> staleQueue = new ReferenceQueue<>();

  public L096_LootGuardLockFreeIndexGuard() {
    this(DEFAULT_INITIAL_CAPACITY);
  }

  public L096_LootGuardLockFreeIndexGuard(int initialCapacity) {
    int capacity = Math.max(16, initialCapacity);
    this.entries = new ConcurrentHashMap<>(capacity);
  }

  public static <T> L096_LootGuardLockFreeIndexGuard<T> create() {
    return new L096_LootGuardLockFreeIndexGuard<>(DEFAULT_INITIAL_CAPACITY);
  }

  public static <T> L096_LootGuardLockFreeIndexGuard<T> create(int initialCapacity) {
    return new L096_LootGuardLockFreeIndexGuard<>(initialCapacity);
  }

  public static L096_LootGuardLockFreeIndexGuard<Object> defaultInstance() {
    return DEFAULT_INSTANCE;
  }

  @SuppressWarnings("unchecked")
  public static <T> T getOrCreateDefault(Session session, Function<Session, T> factory) {
    if (session == null) {
      return null;
    }
    Objects.requireNonNull(factory, "factory");
    return (T) DEFAULT_INSTANCE.getOrCreate(session, factory::apply);
  }

  public static boolean evictDefault(Session session) {
    return DEFAULT_INSTANCE.evict(session);
  }

  public static int expungeDefaultStaleEntries() {
    return DEFAULT_INSTANCE.expungeStaleEntries();
  }

  public static void clearDefault() {
    DEFAULT_INSTANCE.clear();
  }

  /**
   * Lock-free steady-state lookup: hits return directly from {@link ConcurrentHashMap#get} without
   * touching {@link ReferenceQueue} or allocating a {@link WeakReference}. Stale references are
   * lazily drained on cache misses only.
   */
  public T getOrCreate(Session session, Function<Session, T> factory) {
    if (session == null) {
      return null;
    }
    Objects.requireNonNull(factory, "factory");
    try {
      T existing = lookupEntry(session);
      if (existing != null) {
        return existing;
      }
      expungeStaleEntries();
      WeakIdentityKey weakKey = new WeakIdentityKey(session, staleQueue);
      return entries.computeIfAbsent(weakKey, ignored -> factory.apply(session));
    } finally {
      Reference.reachabilityFence(session);
    }
  }

  /** Lock-free read-only lookup without allocating a weak reference or draining the queue. */
  public T get(Session session) {
    if (session == null) {
      return null;
    }
    try {
      return lookupEntry(session);
    } finally {
      Reference.reachabilityFence(session);
    }
  }

  /** Explicitly removes the guard entry on room leave or session disconnect. */
  public boolean evict(Session session) {
    if (session == null) {
      return false;
    }
    try {
      expungeStaleEntries();
      LookupKey key = THREAD_LOOKUP_KEY.get();
      key.bind(session);
      try {
        return entries.remove(key) != null;
      } finally {
        key.unbind();
      }
    } finally {
      Reference.reachabilityFence(session);
    }
  }

  private T lookupEntry(Session session) {
    LookupKey key = THREAD_LOOKUP_KEY.get();
    key.bind(session);
    try {
      return entries.get(key);
    } finally {
      key.unbind();
    }
  }

  /** Lazily drains up to {@value #MAX_EXPUNGE_PER_CALL} GC-enqueued stale session keys. */
  public int expungeStaleEntries() {
    return expungeStaleEntries(MAX_EXPUNGE_PER_CALL);
  }

  /** Drains up to {@code maxEntries} GC-enqueued stale session keys. */
  public int expungeStaleEntries(int maxEntries) {
    if (maxEntries <= 0) {
      return 0;
    }
    int removed = 0;
    for (int i = 0; i < maxEntries; i++) {
      Reference<? extends Session> stale = staleQueue.poll();
      if (stale == null) {
        break;
      }
      if (entries.remove(stale) != null) {
        removed++;
      }
    }
    return removed;
  }

  /** Drains all currently GC-enqueued stale session keys (for periodic maintenance or tests). */
  public int expungeAllStaleEntries() {
    int removed = 0;
    Reference<? extends Session> stale;
    while ((stale = staleQueue.poll()) != null) {
      if (entries.remove(stale) != null) {
        removed++;
      }
    }
    return removed;
  }

  public void clear() {
    entries.clear();
    while (staleQueue.poll() != null) {
      // Discard cleared weak keys after explicit reset.
    }
  }

  public int size() {
    return entries.size();
  }

  /** Drains enqueued stale keys first and returns the live tracked session count. */
  public int trackedCount() {
    expungeAllStaleEntries();
    return entries.size();
  }

  /**
   * Synchronizes per-session anti-teleport scope state using the exact {@code MonsterLootSync}
   * transition contract: whenever {@code characterId}, {@code dungeonRunId}, or {@code
   * combatSector} changes, spawn anchors and movement budgets reset atomically under the
   * per-session monitor.
   */
  public static boolean syncSessionScope(Session session, LootGuardState guard) {
    if (session == null || guard == null) {
      return false;
    }
    return guard.syncScope(session.characterId(), session.dungeonRunId(), session.combatSector());
  }

  /**
   * Per-session anti-teleport state mirroring {@code MonsterLootSync.SessionGuard} so callers and
   * regression tests can validate scope-reset semantics directly.
   */
  public static final class LootGuardState {
    private int characterId;
    private String runId;
    private String sectorId;
    private final Map<Integer, float[]> spawnAnchors = new HashMap<>();
    private float[] lastPlayerPos;
    private long lastPlayerMs;
    private double horizontalBudget = DEFAULT_MAX_PLAYER_BURST_HORIZONTAL;
    private double verticalBudget = DEFAULT_MAX_PLAYER_BURST_VERTICAL;

    public synchronized boolean syncScope(
        int nextCharacterId, String nextRunId, String nextSectorId) {
      if (characterId == nextCharacterId
          && Objects.equals(runId, nextRunId)
          && Objects.equals(sectorId, nextSectorId)) {
        return false;
      }
      characterId = nextCharacterId;
      runId = nextRunId;
      sectorId = nextSectorId;
      spawnAnchors.clear();
      lastPlayerPos = null;
      lastPlayerMs = 0L;
      horizontalBudget = DEFAULT_MAX_PLAYER_BURST_HORIZONTAL;
      verticalBudget = DEFAULT_MAX_PLAYER_BURST_VERTICAL;
      return true;
    }

    public synchronized void recordAnchor(int serial, float[] position) {
      spawnAnchors.put(serial, position.clone());
    }

    public synchronized float[] anchor(int serial) {
      float[] found = spawnAnchors.get(serial);
      return found == null ? null : found.clone();
    }

    public synchronized int anchorCount() {
      return spawnAnchors.size();
    }

    public synchronized void updatePlayerMotion(
        float[] position, long timestampMs, double nextHorizontalBudget, double nextVerticalBudget) {
      lastPlayerPos = position == null ? null : position.clone();
      lastPlayerMs = timestampMs;
      horizontalBudget = nextHorizontalBudget;
      verticalBudget = nextVerticalBudget;
    }

    public synchronized int characterId() {
      return characterId;
    }

    public synchronized String runId() {
      return runId;
    }

    public synchronized String sectorId() {
      return sectorId;
    }

    public synchronized float[] lastPlayerPos() {
      return lastPlayerPos == null ? null : lastPlayerPos.clone();
    }

    public synchronized long lastPlayerMs() {
      return lastPlayerMs;
    }

    public synchronized double horizontalBudget() {
      return horizontalBudget;
    }

    public synchronized double verticalBudget() {
      return verticalBudget;
    }
  }

  private sealed interface IdentityKey permits LookupKey, WeakIdentityKey {
    int identityHash();

    Session referent();
  }

  private static final class LookupKey implements IdentityKey {
    private Session ref;
    private int hash;

    void bind(Session session) {
      this.ref = session;
      this.hash = System.identityHashCode(session);
    }

    void unbind() {
      this.ref = null;
      this.hash = 0;
    }

    @Override
    public int identityHash() {
      return hash;
    }

    @Override
    public Session referent() {
      return ref;
    }

    @Override
    public int hashCode() {
      return hash;
    }

    @Override
    public boolean equals(Object other) {
      if (this == other) {
        return true;
      }
      if (!(other instanceof IdentityKey key)) {
        return false;
      }
      return hash == key.identityHash() && ref == key.referent();
    }
  }

  private static final class WeakIdentityKey extends WeakReference<Session> implements IdentityKey {
    private final int hash;

    WeakIdentityKey(Session referent, ReferenceQueue<Session> queue) {
      super(referent, queue);
      this.hash = System.identityHashCode(referent);
    }

    @Override
    public int identityHash() {
      return hash;
    }

    @Override
    public Session referent() {
      return get();
    }

    @Override
    public int hashCode() {
      return hash;
    }

    @Override
    public boolean equals(Object other) {
      if (this == other) {
        return true;
      }
      if (!(other instanceof IdentityKey key)) {
        return false;
      }
      if (hash != key.identityHash()) {
        return false;
      }
      Session current = get();
      return current != null && current == key.referent();
    }
  }
}
