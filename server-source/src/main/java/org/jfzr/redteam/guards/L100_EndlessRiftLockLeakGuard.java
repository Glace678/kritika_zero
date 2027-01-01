// 【模块职责】提供无尽裂隙断线锁防泄漏胶囊与未通关锁定种子有界/TTL 驱逐组件。
// 【上游入口与下游输出】供 GameHandler.cleanupOnlineModesOnDisconnect 与 EndlessRiftSessionService.handleExitLocked 单行挂载，下游操作 EndlessRiftSessionService 内部并发映射。
// 【线程模型与不变量】无状态工具类配合按对象身份弱引用的侧车时间表；断线先无锁探测再在锁内二次校验后按引用 remove(key, lock)，避免并发重连误删新锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 与 org.jfzr.loadlab.L100_EndlessRiftLockLeakTest。

package org.jfzr.redteam.guards;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.feature.zenith.EndlessRiftSessionService;

/**
 * 零冲突防御胶囊：解决 {@link EndlessRiftSessionService} 的两类内存泄漏问题：
 * 1) {@code disconnectSession} 对从未进入无尽裂隙的玩家 1:1 泄漏 {@code characterLocks}；
 * 2) {@code handleExitLocked} 写入 {@code unclearedExitedSeeds} 后缺少容量上限与 TTL 驱逐。
 */
public final class L100_EndlessRiftLockLeakGuard {
  public static final int DEFAULT_MAX_UNCLEARED_SEEDS = 2048;
  public static final long DEFAULT_UNCLEARED_SEED_TTL_MS = 30L * 60L * 1000L;

  private static final Field FIELD_SESSIONS = resolveField("sessions");
  private static final Field FIELD_CHARACTER_LOCKS = resolveField("characterLocks");
  private static final Field FIELD_UNCLEARED_EXITED_SEEDS = resolveField("unclearedExitedSeeds");

  private static final ReferenceQueue<Map<?, ?>> REAP_QUEUE = new ReferenceQueue<>();
  private static final ConcurrentHashMap<IdentityWeakKey, LinkedHashMap<Object, Long>>
      SEED_TIMESTAMPS = new ConcurrentHashMap<>();

  private L100_EndlessRiftLockLeakGuard() {}

  /**
   * 安全的无尽裂隙断线清理入口（{@code int} 角色 ID 重载，供 {@code GameHandler} 直接单行接入）。
   *
   * @return 实际移除了活跃裂隙会话返回 {@code true}，非裂隙玩家零分配跳过或无活跃会话返回 {@code false}
   */
  public static boolean safeDisconnectSession(EndlessRiftSessionService service, int characterId) {
    return safeDisconnectSession(service, (long) characterId);
  }

  /**
   * 安全的无尽裂隙断线清理入口（{@code long} 角色 ID 重载）。
   * 先无锁探测 {@code sessions} 与 {@code characterLocks}，对从未进入无尽裂隙的玩家直接零锁分配返回；
   * 对存在会话或残留锁的角色在同步块内二次校验后使用 {@code characterLocks.remove(key, lock)} 释放锁条目。
   */
  public static boolean safeDisconnectSession(EndlessRiftSessionService service, long characterId) {
    if (service == null || characterId <= 0L) {
      return false;
    }
    Map<Long, Object> sessions = readSessions(service);
    ConcurrentHashMap<Long, Object> locks = readCharacterLocks(service);
    Long key = Long.valueOf(characterId);
    if (!sessions.containsKey(key) && !locks.containsKey(key)) {
      return false;
    }
    return disconnectLocked(sessions, locks, key);
  }

  private static boolean disconnectLocked(
      Map<Long, Object> sessions, ConcurrentHashMap<Long, Object> locks, Long key) {
    while (true) {
      Object lock = resolveOrCreateLock(sessions, locks, key);
      if (lock == null) {
        return false;
      }
      synchronized (lock) {
        if (locks.get(key) != lock) {
          continue;
        }
        boolean removedSession = sessions.remove(key) != null;
        if (!sessions.containsKey(key)) {
          locks.remove(key, lock);
        }
        return removedSession;
      }
    }
  }

  private static Object resolveOrCreateLock(
      Map<Long, Object> sessions, ConcurrentHashMap<Long, Object> locks, Long key) {
    Object lock = locks.get(key);
    if (lock != null) {
      return lock;
    }
    if (!sessions.containsKey(key)) {
      return null;
    }
    return locks.computeIfAbsent(key, ignored -> new Object());
  }

  /**
   * 对未通关锁定种子表执行 TTL 与容量上限有界驱逐（使用当前系统时间）。
   * 兼容 {@code Map<Integer, ?>} 与 {@code EndlessRiftSessionService} 内部 {@code Map<Long, LockedRunSeed>}。
   *
   * @return 本次实际驱逐的条目数
   */
  public static <K> int evictUnclearedSeeds(
      Map<K, ?> unclearedExitedSeeds, int maxEntries, long ttlMillis) {
    return evictUnclearedSeeds(
        unclearedExitedSeeds, maxEntries, ttlMillis, System.currentTimeMillis());
  }

  /**
   * 对未通关锁定种子表执行 TTL 与容量上限有界驱逐（显式时钟重载，便于确定性单测）。
   */
  public static <K> int evictUnclearedSeeds(
      Map<K, ?> unclearedExitedSeeds, int maxEntries, long ttlMillis, long nowMillis) {
    if (unclearedExitedSeeds == null) {
      return 0;
    }
    LinkedHashMap<Object, Long> tracker = trackerFor(unclearedExitedSeeds);
    synchronized (tracker) {
      syncTrackedKeys(unclearedExitedSeeds, tracker, nowMillis);
      int evicted = evictExpired(unclearedExitedSeeds, tracker, ttlMillis, nowMillis);
      evicted += evictOverflow(unclearedExitedSeeds, tracker, Math.max(0, maxEntries));
      return evicted;
    }
  }

  /**
   * 直接针对 {@link EndlessRiftSessionService} 实例的未通关种子表执行有界驱逐。
   */
  public static int evictUnclearedSeeds(
      EndlessRiftSessionService service, int maxEntries, long ttlMillis) {
    return evictUnclearedSeeds(service, maxEntries, ttlMillis, System.currentTimeMillis());
  }

  /**
   * 直接针对 {@link EndlessRiftSessionService} 实例的未通关种子表执行有界驱逐（显式时钟重载）。
   */
  public static int evictUnclearedSeeds(
      EndlessRiftSessionService service, int maxEntries, long ttlMillis, long nowMillis) {
    if (service == null) {
      return 0;
    }
    return evictUnclearedSeeds(readUnclearedSeeds(service), maxEntries, ttlMillis, nowMillis);
  }

  /**
   * 记录指定角色未通关退场种子的精确时间戳，供需要精确 TTL 控制或单测场景调用。
   */
  public static void recordUnclearedSeedTimestamp(
      EndlessRiftSessionService service, long characterId, long nowMillis) {
    if (service == null || characterId <= 0L) {
      return;
    }
    Map<Long, Object> seeds = readUnclearedSeeds(service);
    LinkedHashMap<Object, Long> tracker = trackerFor(seeds);
    synchronized (tracker) {
      tracker.put(Long.valueOf(characterId), Long.valueOf(nowMillis));
    }
  }

  public static int snapshotCharacterLockCount(EndlessRiftSessionService service) {
    return service == null ? 0 : readCharacterLocks(service).size();
  }

  public static int snapshotSessionCount(EndlessRiftSessionService service) {
    return service == null ? 0 : readSessions(service).size();
  }

  public static int snapshotUnclearedSeedCount(EndlessRiftSessionService service) {
    return service == null ? 0 : readUnclearedSeeds(service).size();
  }

  private static void syncTrackedKeys(
      Map<?, ?> seeds, LinkedHashMap<Object, Long> tracker, long nowMillis) {
    Iterator<Object> trackedIt = tracker.keySet().iterator();
    while (trackedIt.hasNext()) {
      if (!seeds.containsKey(trackedIt.next())) {
        trackedIt.remove();
      }
    }
    for (Object key : seeds.keySet()) {
      tracker.putIfAbsent(key, Long.valueOf(nowMillis));
    }
  }

  private static int evictExpired(
      Map<?, ?> seeds, LinkedHashMap<Object, Long> tracker, long ttlMillis, long nowMillis) {
    if (ttlMillis <= 0L) {
      return 0;
    }
    int evicted = 0;
    Iterator<Map.Entry<Object, Long>> it = tracker.entrySet().iterator();
    while (it.hasNext()) {
      Map.Entry<Object, Long> entry = it.next();
      if (nowMillis - entry.getValue().longValue() >= ttlMillis) {
        it.remove();
        if (seeds.remove(entry.getKey()) != null) {
          evicted++;
        }
      }
    }
    return evicted;
  }

  private static int evictOverflow(
      Map<?, ?> seeds, LinkedHashMap<Object, Long> tracker, int maxEntries) {
    int excess = seeds.size() - maxEntries;
    if (excess <= 0) {
      return 0;
    }
    List<Map.Entry<Object, Long>> ordered = new ArrayList<>(tracker.entrySet());
    ordered.sort(Map.Entry.comparingByValue());
    int evicted = 0;
    for (Map.Entry<Object, Long> entry : ordered) {
      if (evicted >= excess || seeds.size() <= maxEntries) {
        break;
      }
      tracker.remove(entry.getKey());
      if (seeds.remove(entry.getKey()) != null) {
        evicted++;
      }
    }
    return evicted;
  }

  private static LinkedHashMap<Object, Long> trackerFor(Map<?, ?> target) {
    pollReapedTrackers();
    IdentityWeakKey lookup = new IdentityWeakKey(target, null);
    LinkedHashMap<Object, Long> existing = SEED_TIMESTAMPS.get(lookup);
    if (existing != null) {
      return existing;
    }
    IdentityWeakKey registered = new IdentityWeakKey(target, REAP_QUEUE);
    return SEED_TIMESTAMPS.computeIfAbsent(registered, ignored -> new LinkedHashMap<>());
  }

  private static void pollReapedTrackers() {
    Object ref = REAP_QUEUE.poll();
    while (ref != null) {
      SEED_TIMESTAMPS.remove(ref);
      ref = REAP_QUEUE.poll();
    }
  }

  private static Field resolveField(String fieldName) {
    try {
      Field field = EndlessRiftSessionService.class.getDeclaredField(fieldName);
      field.setAccessible(true);
      return field;
    } catch (ReflectiveOperationException failure) {
      throw new IllegalStateException(
          "无法定位 EndlessRiftSessionService 字段: " + fieldName, failure);
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<Long, Object> readSessions(EndlessRiftSessionService service) {
    return (Map<Long, Object>) readFieldValue(FIELD_SESSIONS, service);
  }

  @SuppressWarnings("unchecked")
  private static ConcurrentHashMap<Long, Object> readCharacterLocks(
      EndlessRiftSessionService service) {
    return (ConcurrentHashMap<Long, Object>) readFieldValue(FIELD_CHARACTER_LOCKS, service);
  }

  @SuppressWarnings("unchecked")
  private static Map<Long, Object> readUnclearedSeeds(EndlessRiftSessionService service) {
    return (Map<Long, Object>) readFieldValue(FIELD_UNCLEARED_EXITED_SEEDS, service);
  }

  private static Object readFieldValue(Field field, EndlessRiftSessionService service) {
    try {
      return field.get(service);
    } catch (IllegalAccessException failure) {
      throw new IllegalStateException("读取 EndlessRiftSessionService 字段失败: " + field.getName(), failure);
    }
  }

  private static final class IdentityWeakKey extends WeakReference<Map<?, ?>> {
    private final int identityHash;

    IdentityWeakKey(Map<?, ?> referent, ReferenceQueue<Map<?, ?>> queue) {
      super(referent, queue);
      this.identityHash = System.identityHashCode(referent);
    }

    @Override
    public int hashCode() {
      return identityHash;
    }

    @Override
    public boolean equals(Object obj) {
      if (this == obj) {
        return true;
      }
      if (!(obj instanceof IdentityWeakKey other)) {
        return false;
      }
      Map<?, ?> self = get();
      return self != null && self == other.get();
    }
  }
}
