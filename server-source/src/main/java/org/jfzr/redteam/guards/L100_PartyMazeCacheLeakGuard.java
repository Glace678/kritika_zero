// 【模块职责】提供 PartyMazeProgressStore 离线角色缓存驱逐、容量上限裁切与快照巡检的零冲突防御胶囊。
// 【上游入口与下游输出】供 PartyRuntimeService.onCharacterUnbind 挂载与 L100 压测巡检调用，下游无侵入访问 PartyMazeProgressStore.cache。
// 【线程模型与不变量】全部入口幂等、线程安全且异常隔离；基于 ConcurrentHashMap 弱一致迭代器安全驱逐，不持有 PartyState 锁且不执行 SQL。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 python3 server-source/build.py 与 org.jfzr.loadlab.L100_PartyMazeCacheLeakTest。

package org.jfzr.redteam.guards;

import java.lang.reflect.Field;
import java.util.Iterator;
import java.util.Map;
import org.jfzr.party.PartyMazeProgressStore;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 零冲突防御胶囊：清理 {@link PartyMazeProgressStore} 中已下线角色的迷宫阶层缓存，
 * 并提供缓存容量上限兜底与条目数快照巡检能力。
 */
public final class L100_PartyMazeCacheLeakGuard {
  public static final int DEFAULT_MAX_ENTRIES = 4096;

  private static final Logger log = LoggerFactory.getLogger(L100_PartyMazeCacheLeakGuard.class);
  private static final Field FIELD_STORE_CACHE =
      resolveField(PartyMazeProgressStore.class, "cache");
  private static final Field FIELD_SERVICE_MAZE_STORE =
      resolveField(PartyRuntimeService.class, "mazeProgressStore");

  private L100_PartyMazeCacheLeakGuard() {}

  /**
   * 幂等驱逐指定角色的迷宫阶层内存缓存；角色再次上线时由 SQLite 透明回源。
   *
   * @return 缓存中存在该角色且成功移除时返回 {@code true}，其余情况返回 {@code false}
   */
  public static boolean evictCharacter(PartyMazeProgressStore store, int characterId) {
    if (store == null || characterId <= 0) {
      return false;
    }
    try {
      Map<?, ?> cache = readCacheMap(store);
      if (cache == null) {
        return false;
      }
      return cache.remove(characterId) != null;
    } catch (RuntimeException ex) {
      log.warn("[L100-party-maze] evictCharacter failed char={}: {}", characterId, ex.getMessage());
      return false;
    }
  }

  /**
   * 会话解绑/断线幂等清理入口：按 {@code session.characterId()} 驱逐对应迷宫缓存。
   */
  public static void onSessionDetach(PartyRuntimeService partyService, Session session) {
    if (partyService == null || session == null) {
      return;
    }
    int characterId = session.characterId();
    if (characterId <= 0) {
      return;
    }
    try {
      PartyMazeProgressStore store = resolveProgressStore(partyService);
      if (store != null) {
        evictCharacter(store, characterId);
      }
    } catch (RuntimeException ex) {
      log.warn("[L100-party-maze] onSessionDetach failed char={}: {}", characterId, ex.getMessage());
    }
  }

  /**
   * 按默认上限（{@value #DEFAULT_MAX_ENTRIES}）裁切超出容量的迷宫缓存条目。
   */
  public static int enforceCacheCap(PartyMazeProgressStore store) {
    return enforceCacheCap(store, DEFAULT_MAX_ENTRIES);
  }

  /**
   * 当缓存条目数超过 {@code maxEntries} 时按上限裁切多余条目，防止无界增长。
   *
   * @return 本次实际驱逐的条目数
   */
  public static int enforceCacheCap(PartyMazeProgressStore store, int maxEntries) {
    if (store == null || maxEntries < 0) {
      return 0;
    }
    try {
      Map<?, ?> cache = readCacheMap(store);
      if (cache == null) {
        return 0;
      }
      return trimOverflowEntries(cache, maxEntries);
    } catch (RuntimeException ex) {
      log.warn("[L100-party-maze] enforceCacheCap failed cap={}: {}", maxEntries, ex.getMessage());
      return 0;
    }
  }

  /**
   * 采集 {@link PartyMazeProgressStore} 当前内存缓存条目数，供浸泡测试与线上巡检使用。
   */
  public static int snapshotCacheSize(PartyMazeProgressStore store) {
    if (store == null) {
      return 0;
    }
    try {
      Map<?, ?> cache = readCacheMap(store);
      return cache == null ? 0 : cache.size();
    } catch (RuntimeException ex) {
      log.warn("[L100-party-maze] snapshotCacheSize(store) failed: {}", ex.getMessage());
      return 0;
    }
  }

  /**
   * 采集 {@link PartyRuntimeService} 内部迷宫进度缓存当前条目数。
   */
  public static int snapshotCacheSize(PartyRuntimeService partyService) {
    if (partyService == null) {
      return 0;
    }
    try {
      PartyMazeProgressStore store = resolveProgressStore(partyService);
      return snapshotCacheSize(store);
    } catch (RuntimeException ex) {
      log.warn("[L100-party-maze] snapshotCacheSize(service) failed: {}", ex.getMessage());
      return 0;
    }
  }

  private static int trimOverflowEntries(Map<?, ?> cache, int maxEntries) {
    int overflow = cache.size() - maxEntries;
    if (overflow <= 0) {
      return 0;
    }
    int evicted = 0;
    Iterator<?> iterator = cache.keySet().iterator();
    while (evicted < overflow && iterator.hasNext()) {
      Object key = iterator.next();
      if (cache.remove(key) != null) {
        evicted++;
      }
    }
    return evicted;
  }

  private static Field resolveField(Class<?> owner, String fieldName) {
    try {
      Field field = owner.getDeclaredField(fieldName);
      field.setAccessible(true);
      return field;
    } catch (ReflectiveOperationException ex) {
      log.warn(
          "[L100-party-maze] 反射字段定位失败，胶囊已降级为无操作: {}.{} ({})",
          owner.getSimpleName(),
          fieldName,
          ex.getMessage());
      return null;
    }
  }

  private static Map<?, ?> readCacheMap(PartyMazeProgressStore store) {
    if (FIELD_STORE_CACHE == null) {
      return null;
    }
    try {
      Object value = FIELD_STORE_CACHE.get(store);
      if (value instanceof Map<?, ?> map) {
        return map;
      }
      log.warn("[L100-party-maze] PartyMazeProgressStore.cache 不是 Map 类型");
      return null;
    } catch (IllegalAccessException ex) {
      log.warn("[L100-party-maze] 读取 PartyMazeProgressStore.cache 失败: {}", ex.getMessage());
      return null;
    }
  }

  private static PartyMazeProgressStore resolveProgressStore(PartyRuntimeService partyService) {
    if (FIELD_SERVICE_MAZE_STORE == null) {
      return null;
    }
    try {
      Object value = FIELD_SERVICE_MAZE_STORE.get(partyService);
      if (value instanceof PartyMazeProgressStore store) {
        return store;
      }
      return null;
    } catch (IllegalAccessException ex) {
      log.warn(
          "[L100-party-maze] 读取 PartyRuntimeService.mazeProgressStore 失败: {}",
          ex.getMessage());
      return null;
    }
  }
}
