// 【模块职责】提供跨模块静态映射表的统一断线反注册胶囊、有界裁剪与零侵入残余巡检能力。
// 【上游入口与下游输出】供 GameHandler.cleanupOnlineModesOnDisconnect 单行挂载及浸泡测试调用，清理五类静态/全局表。
// 【线程模型与不变量】无状态工具类；并发重连不误清活跃新会话，同账号多角色切换保留账号缓存，异常按模块隔离且幂等。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 python3 server-source/build.py、L100_StaticCharacterMapLeakTest 与 LongRunHeapThreadFdLeakSoakTest。

package org.jfzr.redteam.guards;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.PartyAndRankActivity;
import org.jfzr.feature.StageLobbyStateStore;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L100_StaticCharacterMapLeakGuard {
  private static final Logger log = LoggerFactory.getLogger(L100_StaticCharacterMapLeakGuard.class);

  private static final Field F_TRACKED_HOST_SESSIONS =
      resolveField(StageLobbyStateStore.class, "TRACKED_HOST_SESSIONS");
  private static final Field F_VILLAGE_DPS_WARN_AT =
      resolveField(StageLobbyStateStore.class, "VILLAGE_DPS_WARN_AT");
  private static final Field F_SPECTATOR_SESSIONS =
      resolveField(StageLobbyStateStore.class, "SPECTATOR_SESSIONS");
  private static final Field F_SPECTATOR_ROOM =
      resolveField(StageLobbyStateStore.class, "SPECTATOR_ROOM");
  private static final Field F_ROOM_SPECTATORS =
      resolveField(StageLobbyStateStore.class, "ROOM_SPECTATORS");
  private static final Field F_RECHALLENGE_LOCKS =
      resolveField(StageLobbyStateStore.class, "RECHALLENGE_LOCKS");
  private static final Field F_SESSION_HEARTBEATS =
      resolveField(P12EventSessionService.class, "SESSION_HEARTBEATS");
  private static final Field F_PARTY_ROSTERS =
      resolveField(PartyAndRankActivity.class, "PARTY_ROSTERS");
  private static final Field F_DUNGEON_RUNS = resolveField(PartyDungeonSync.class, "runs");

  private static final Class<?> COLLECTION_CACHE_CLASS =
      resolveClass("org.jfzr.feature.CollectionPassiveCache");
  private static final Field F_COLLECTION_CACHE = resolveField(COLLECTION_CACHE_CLASS, "CACHE");
  private static final Field F_COLLECTION_EPOCHS =
      resolveField(COLLECTION_CACHE_CLASS, "ACCOUNT_EPOCHS");
  private static final Method M_CACHE_KEY_ACCOUNT_ID = resolveCacheKeyAccountId();
  private static final Field F_MUTABLE_RUN_COMPLETED = resolveMutableRunCompletedField();

  private L100_StaticCharacterMapLeakGuard() {}

  public record CleanupReport(
      int characterId,
      long accountId,
      boolean skippedDueToReconnect,
      boolean accountCachePreserved,
      boolean stageLobbyCleaned,
      boolean rechallengeLockCleaned,
      boolean heartbeatCleaned,
      boolean collectionCacheCleaned,
      boolean partyRosterCleaned,
      int dungeonRunsPruned,
      List<String> errors) {
    public boolean hasErrors() {
      return !errors.isEmpty();
    }
  }

  public record ResidualSnapshot(
      int trackedHostSessions,
      int villageDpsWarnAt,
      int spectatorSessions,
      int spectatorRoom,
      int roomSpectators,
      int rechallengeLocks,
      int sessionHeartbeats,
      int collectionCache,
      int collectionAccountEpochs,
      int partyRosters,
      int dungeonRuns) {
    public int total() {
      return trackedHostSessions
          + villageDpsWarnAt
          + spectatorSessions
          + spectatorRoom
          + roomSpectators
          + rechallengeLocks
          + sessionHeartbeats
          + collectionCache
          + collectionAccountEpochs
          + partyRosters
          + dungeonRuns;
    }
  }

  public static CleanupReport onSessionDisconnect(Session session) {
    return onSessionDisconnect(session, null, null);
  }

  public static CleanupReport onSessionDisconnect(Session session, PartyDungeonSync dungeonSync) {
    return onSessionDisconnect(session, null, dungeonSync);
  }

  public static CleanupReport onSessionDisconnect(
      Session session, SessionManager sessions, PartyDungeonSync dungeonSync) {
    if (session == null) {
      return new CleanupReport(0, 0L, false, false, false, false, false, false, false, 0, List.of());
    }
    int characterId = session.characterId();
    long accountId = session.accountId();
    Session activeOwner = resolveActiveAccountOwner(session, sessions);
    boolean accountStillOnline = isOtherLiveSession(activeOwner, session);
    boolean sameCharReconnected =
        (accountStillOnline && activeOwner.characterId() == characterId && characterId > 0)
            || isReplacedInHostTracker(characterId, session);
    if (sameCharReconnected) {
      int pruned = pruneCompletedDungeonRuns(dungeonSync, 0);
      return new CleanupReport(
          characterId, accountId, true, true, false, false, false, false, false, pruned, List.of());
    }
    return executeDisconnectCleanup(characterId, accountId, !accountStillOnline, dungeonSync);
  }

  public static CleanupReport onCharacterDisconnect(
      int characterId, long accountId, boolean evictAccountCache, PartyDungeonSync dungeonSync) {
    return executeDisconnectCleanup(characterId, accountId, evictAccountCache, dungeonSync);
  }

  public static boolean onAccountDisconnect(long accountId) {
    if (accountId <= 0L) {
      return false;
    }
    return cleanCollectionPassiveCache(accountId, new ArrayList<>());
  }

  public static int pruneCompletedDungeonRuns(
      PartyDungeonSync dungeonSync, int maxCompletedRetained) {
    if (dungeonSync == null) {
      return 0;
    }
    return pruneCompletedDungeonRunsInternal(
        dungeonSync, Math.max(0, maxCompletedRetained), new ArrayList<>());
  }

  public static int trimBounded(int maxEntriesPerMap, PartyDungeonSync dungeonSync) {
    int cap = Math.max(0, maxEntriesPerMap);
    int removed = 0;
    removed += trimMapToCap(readMap(F_TRACKED_HOST_SESSIONS, null), cap);
    removed += trimMapToCap(readMap(F_VILLAGE_DPS_WARN_AT, null), cap);
    removed += trimRechallengeLocksToCap(cap);
    removed += trimMapToCap(readMap(F_SESSION_HEARTBEATS, null), cap);
    removed += trimMapToCap(readMap(F_COLLECTION_CACHE, null), cap);
    removed += trimMapToCap(readMap(F_COLLECTION_EPOCHS, null), cap);
    removed += trimMapToCap(readMap(F_PARTY_ROSTERS, null), cap);
    removed += pruneCompletedDungeonRuns(dungeonSync, cap);
    return removed;
  }

  public static ResidualSnapshot snapshotResiduals(PartyDungeonSync dungeonSync) {
    return new ResidualSnapshot(
        readMap(F_TRACKED_HOST_SESSIONS, null).size(),
        readMap(F_VILLAGE_DPS_WARN_AT, null).size(),
        readMap(F_SPECTATOR_SESSIONS, null).size(),
        readMap(F_SPECTATOR_ROOM, null).size(),
        readMap(F_ROOM_SPECTATORS, null).size(),
        readMap(F_RECHALLENGE_LOCKS, null).size(),
        readMap(F_SESSION_HEARTBEATS, null).size(),
        readMap(F_COLLECTION_CACHE, null).size(),
        readMap(F_COLLECTION_EPOCHS, null).size(),
        readMap(F_PARTY_ROSTERS, null).size(),
        readDungeonRunCount(dungeonSync));
  }

  private static CleanupReport executeDisconnectCleanup(
      int characterId, long accountId, boolean evictAccountCache, PartyDungeonSync dungeonSync) {
    List<String> errors = new ArrayList<>();
    boolean lobbyCleaned = cleanStageLobby(characterId, errors);
    boolean lockCleaned = cleanRechallengeLock(characterId, errors);
    boolean heartbeatCleaned = removeCharKey(F_SESSION_HEARTBEATS, "session_heartbeats", characterId, errors);
    boolean collectionCleaned = evictAccountCache && cleanCollectionPassiveCache(accountId, errors);
    boolean rosterCleaned = removeCharKey(F_PARTY_ROSTERS, "party_rosters", characterId, errors);
    int prunedRuns = pruneCompletedDungeonRunsInternal(dungeonSync, 0, errors);
    return new CleanupReport(
        characterId,
        accountId,
        false,
        !evictAccountCache && accountId > 0L,
        lobbyCleaned,
        lockCleaned,
        heartbeatCleaned,
        collectionCleaned,
        rosterCleaned,
        prunedRuns,
        List.copyOf(errors));
  }

  private static Session resolveActiveAccountOwner(Session session, SessionManager sessions) {
    if (sessions == null || session.account() == null || session.account().isBlank()) {
      return null;
    }
    return sessions.activeAccountOwner(session.account());
  }

  private static boolean isOtherLiveSession(Session candidate, Session disconnecting) {
    return candidate != null && candidate != disconnecting && !candidate.isRevoked();
  }

  private static boolean isReplacedInHostTracker(int characterId, Session disconnecting) {
    if (characterId <= 0) {
      return false;
    }
    Object current = readMap(F_TRACKED_HOST_SESSIONS, null).get(characterId);
    return current instanceof Session tracked && isOtherLiveSession(tracked, disconnecting);
  }

  private static boolean cleanStageLobby(int characterId, List<String> errors) {
    if (characterId <= 0) {
      return false;
    }
    try {
      StageLobbyStateStore.forgetSession(characterId);
      return true;
    } catch (RuntimeException failure) {
      recordError("stage_lobby", characterId, failure, errors);
      return false;
    }
  }

  @SuppressWarnings("unchecked")
  private static boolean cleanRechallengeLock(int characterId, List<String> errors) {
    if (characterId <= 0) {
      return false;
    }
    try {
      Map<Integer, ReentrantLock> locks =
          (Map<Integer, ReentrantLock>) readMap(F_RECHALLENGE_LOCKS, null);
      boolean[] removed = {false};
      locks.computeIfPresent(
          characterId,
          (id, lock) -> {
            if (!lock.isLocked() && !lock.hasQueuedThreads()) {
              removed[0] = true;
              return null;
            }
            return lock;
          });
      return removed[0];
    } catch (RuntimeException failure) {
      recordError("rechallenge_locks", characterId, failure, errors);
      return false;
    }
  }

  private static boolean removeCharKey(
      Field mapField, String module, int characterId, List<String> errors) {
    if (characterId <= 0) {
      return false;
    }
    try {
      return readMap(mapField, null).remove(characterId) != null;
    } catch (RuntimeException failure) {
      recordError(module, characterId, failure, errors);
      return false;
    }
  }

  private static boolean cleanCollectionPassiveCache(long accountId, List<String> errors) {
    if (accountId <= 0L) {
      return false;
    }
    try {
      Map<?, ?> cache = readMap(F_COLLECTION_CACHE, null);
      boolean removedCache =
          cache.keySet().removeIf(key -> extractCacheKeyAccountId(key) == accountId);
      boolean removedEpoch = readMap(F_COLLECTION_EPOCHS, null).remove(accountId) != null;
      return removedCache || removedEpoch;
    } catch (RuntimeException failure) {
      recordError("collection_passive_cache", accountId, failure, errors);
      return false;
    }
  }

  private static int pruneCompletedDungeonRunsInternal(
      PartyDungeonSync dungeonSync, int keepCompleted, List<String> errors) {
    if (dungeonSync == null) {
      return 0;
    }
    try {
      synchronized (dungeonSync) {
        Map<?, ?> runs = readMap(F_DUNGEON_RUNS, dungeonSync);
        List<Object> completedKeys = collectCompletedRunKeys(runs);
        int toRemove = completedKeys.size() - keepCompleted;
        if (toRemove <= 0) {
          return 0;
        }
        int removed = 0;
        for (int i = 0; i < toRemove; i++) {
          if (runs.remove(completedKeys.get(i)) != null) {
            removed++;
          }
        }
        return removed;
      }
    } catch (RuntimeException failure) {
      recordError("party_dungeon_runs", 0L, failure, errors);
      return 0;
    }
  }

  private static List<Object> collectCompletedRunKeys(Map<?, ?> runs) {
    List<Object> keys = new ArrayList<>();
    for (Map.Entry<?, ?> entry : runs.entrySet()) {
      if (isRunCompleted(entry.getValue())) {
        keys.add(entry.getKey());
      }
    }
    return keys;
  }

  private static boolean isRunCompleted(Object mutableRun) {
    if (mutableRun == null) {
      return false;
    }
    try {
      return F_MUTABLE_RUN_COMPLETED.getBoolean(mutableRun);
    } catch (IllegalAccessException failure) {
      throw new IllegalStateException("读取 MutableRun.completed 失败", failure);
    }
  }

  private static int readDungeonRunCount(PartyDungeonSync dungeonSync) {
    if (dungeonSync == null) {
      return 0;
    }
    synchronized (dungeonSync) {
      return readMap(F_DUNGEON_RUNS, dungeonSync).size();
    }
  }

  private static int trimMapToCap(Map<?, ?> map, int cap) {
    int excess = map.size() - cap;
    if (excess <= 0) {
      return 0;
    }
    int removed = 0;
    Iterator<?> it = map.keySet().iterator();
    while (removed < excess && it.hasNext()) {
      it.next();
      it.remove();
      removed++;
    }
    return removed;
  }

  @SuppressWarnings("unchecked")
  private static int trimRechallengeLocksToCap(int cap) {
    Map<Integer, ReentrantLock> locks =
        (Map<Integer, ReentrantLock>) readMap(F_RECHALLENGE_LOCKS, null);
    int excess = locks.size() - cap;
    if (excess <= 0) {
      return 0;
    }
    int removed = 0;
    for (Integer key : List.copyOf(locks.keySet())) {
      if (removed >= excess) {
        break;
      }
      boolean[] evicted = {false};
      locks.computeIfPresent(
          key,
          (id, lock) -> {
            if (!lock.isLocked() && !lock.hasQueuedThreads()) {
              evicted[0] = true;
              return null;
            }
            return lock;
          });
      if (evicted[0]) {
        removed++;
      }
    }
    return removed;
  }

  private static long extractCacheKeyAccountId(Object cacheKey) {
    if (cacheKey == null) {
      return -1L;
    }
    try {
      return (Long) M_CACHE_KEY_ACCOUNT_ID.invoke(cacheKey);
    } catch (ReflectiveOperationException failure) {
      throw new IllegalStateException("读取 CollectionPassiveCache.CacheKey.accountId 失败", failure);
    }
  }

  private static Map<?, ?> readMap(Field field, Object target) {
    try {
      Object value = field.get(target);
      if (value instanceof Map<?, ?> map) {
        return map;
      }
      throw new IllegalStateException("字段不是 Map 类型: " + field.getName());
    } catch (IllegalAccessException failure) {
      throw new IllegalStateException("访问映射字段失败: " + field.getName(), failure);
    }
  }

  private static Class<?> resolveClass(String name) {
    try {
      return Class.forName(name);
    } catch (ClassNotFoundException failure) {
      throw new IllegalStateException("无法加载目标类: " + name, failure);
    }
  }

  private static Field resolveField(Class<?> owner, String fieldName) {
    try {
      Field field = owner.getDeclaredField(fieldName);
      field.setAccessible(true);
      return field;
    } catch (ReflectiveOperationException failure) {
      throw new IllegalStateException("无法定位字段: " + owner.getName() + "." + fieldName, failure);
    }
  }

  private static Method resolveCacheKeyAccountId() {
    try {
      Method method =
          Class.forName("org.jfzr.feature.CollectionPassiveCache$CacheKey")
              .getDeclaredMethod("accountId");
      method.setAccessible(true);
      return method;
    } catch (ReflectiveOperationException failure) {
      throw new IllegalStateException("无法定位 CacheKey.accountId 方法", failure);
    }
  }

  private static Field resolveMutableRunCompletedField() {
    return resolveField(resolveClass("org.jfzr.party.PartyDungeonSync$MutableRun"), "completed");
  }

  private static void recordError(
      String module, long key, RuntimeException failure, List<String> errors) {
    errors.add(module + "(" + key + "): " + failure.getClass().getSimpleName() + ": " + failure.getMessage());
    log.warn("[L100StaticMapGuard] cleanup failed module={} key={} error={}", module, key, failure.getMessage());
  }
}
