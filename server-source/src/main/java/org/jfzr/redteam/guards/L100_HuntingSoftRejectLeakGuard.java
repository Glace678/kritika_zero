// 【模块职责】提供 StageEventLimitStore.HUNTING_SOFT_REJECTS 断线幂等清理、TTL 过期淘汰与容量上限驱逐防线胶囊。
// 【上游入口与下游输出】供 GameHandler.cleanupOnlineModesOnDisconnect 与 StageEventLimitStore.recordSoftReject 挂载，下游操作 HUNTING_SOFT_REJECTS。
// 【线程模型与不变量】所有读写均基于 ConcurrentHashMap 原子操作与条件 remove(k,v)，支持高并发断线与结算交错且不修改 SQLite 账本契约。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 python3 server-source/build.py 与 org.jfzr.loadlab.L100_HuntingSoftRejectLeakTest。

package org.jfzr.redteam.guards;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.feature.StageEventLimitStore;
import org.jfzr.session.Session;

/**
 * 零冲突防线胶囊：治理 {@link StageEventLimitStore} 中静态无界表 {@code HUNTING_SOFT_REJECTS}
 * 在玩家断线或异常客户端反复触发 {@code 0x81A0 + 0xEB76} 软拒绝后的内存滞留问题。
 */
public final class L100_HuntingSoftRejectLeakGuard {
  public static final int DEFAULT_MAX_ENTRIES = 8192;
  public static final long DEFAULT_TTL_MS = StageEventLimitStore.HUNTING_SESSION_TTL_MS;

  private static final String SOFT_REJECT_MAP_FIELD = "HUNTING_SOFT_REJECTS";
  private static final String COUNTER_CLASS_NAME =
      "org.jfzr.feature.StageEventLimitStore$SoftRejectCounter";
  private static final String STARTED_AT_FIELD = "startedAt";

  private static final Field FIELD_HUNTING_SOFT_REJECTS = resolveSoftRejectMapField();
  private static final Field FIELD_COUNTER_STARTED_AT = resolveCounterStartedAtField();

  private record TrackedEntry(int characterId, Object counter, long startedAt) {}

  private L100_HuntingSoftRejectLeakGuard() {}

  /**
   * 角色断线幂等清理入口：移除指定角色在 {@code HUNTING_SOFT_REJECTS} 中的软拒绝计数。
   * 对无效角色 ID 与重复调用完全安全幂等。
   */
  public static boolean onCharacterDisconnect(int characterId) {
    if (characterId <= 0) {
      return false;
    }
    return softRejectMap().remove(characterId) != null;
  }

  /**
   * 会话断线便捷重载：当 {@code session != null && session.characterId() > 0} 时执行清理。
   */
  public static boolean onSessionDisconnect(Session session) {
    if (session == null) {
      return false;
    }
    return onCharacterDisconnect(session.characterId());
  }

  /**
   * 使用默认安全容量上限（{@value #DEFAULT_MAX_ENTRIES}）执行过期清理与容量驱逐。
   */
  public static int pruneExpiredAndEnforceCap(long nowMs) {
    return pruneExpiredAndEnforceCap(nowMs, DEFAULT_MAX_ENTRIES);
  }

  /**
   * 淘汰已超过 {@link StageEventLimitStore#HUNTING_SESSION_TTL_MS}（30 分钟）的软拒绝条目，
   * 并在当前条目数仍高于 {@code maxEntries} 时按最老 {@code startedAt} 驱逐超出部分。
   */
  public static int pruneExpiredAndEnforceCap(long nowMs, int maxEntries) {
    ConcurrentHashMap<Integer, Object> map = softRejectMap();
    if (map.isEmpty()) {
      return 0;
    }
    long effectiveNowMs = nowMs > 0L ? nowMs : System.currentTimeMillis();
    int effectiveCap = maxEntries > 0 ? maxEntries : DEFAULT_MAX_ENTRIES;
    int removed = evictExpiredEntries(map, effectiveNowMs);
    if (map.size() > effectiveCap) {
      removed += evictOldestOverCap(map, effectiveCap);
    }
    return removed;
  }

  /**
   * 只读诊断计数：返回当前 {@code HUNTING_SOFT_REJECTS} 中的跟踪条目总数。
   */
  public static int currentTrackedCount() {
    return softRejectMap().size();
  }

  /**
   * 只读诊断查询：判断指定角色当前是否滞留在 {@code HUNTING_SOFT_REJECTS} 中。
   */
  public static boolean isTracked(int characterId) {
    return characterId > 0 && softRejectMap().containsKey(characterId);
  }

  private static int evictExpiredEntries(
      ConcurrentHashMap<Integer, Object> map, long effectiveNowMs) {
    int removed = 0;
    for (Map.Entry<Integer, Object> entry : map.entrySet()) {
      Object counter = entry.getValue();
      long startedAt = readStartedAt(counter);
      if (isExpiredByTtl(startedAt, effectiveNowMs) && map.remove(entry.getKey(), counter)) {
        removed++;
      }
    }
    return removed;
  }

  private static int evictOldestOverCap(
      ConcurrentHashMap<Integer, Object> map, int effectiveCap) {
    List<TrackedEntry> snapshot = new ArrayList<>(map.size());
    for (Map.Entry<Integer, Object> entry : map.entrySet()) {
      Object counter = entry.getValue();
      snapshot.add(new TrackedEntry(entry.getKey(), counter, readStartedAt(counter)));
    }
    int excess = snapshot.size() - effectiveCap;
    if (excess <= 0) {
      return 0;
    }
    snapshot.sort(
        Comparator.comparingLong(TrackedEntry::startedAt)
            .thenComparingInt(TrackedEntry::characterId));
    int removed = 0;
    for (int i = 0; i < excess; i++) {
      TrackedEntry victim = snapshot.get(i);
      if (map.remove(victim.characterId(), victim.counter())) {
        removed++;
      }
    }
    return removed;
  }

  private static boolean isExpiredByTtl(long startedAt, long nowMs) {
    return startedAt <= 0L || (nowMs - startedAt) >= DEFAULT_TTL_MS;
  }

  @SuppressWarnings("unchecked")
  private static ConcurrentHashMap<Integer, Object> softRejectMap() {
    try {
      Object value = FIELD_HUNTING_SOFT_REJECTS.get(null);
      if (value instanceof ConcurrentHashMap<?, ?> map) {
        return (ConcurrentHashMap<Integer, Object>) map;
      }
      throw new IllegalStateException(
          "StageEventLimitStore." + SOFT_REJECT_MAP_FIELD + " 不是 ConcurrentHashMap");
    } catch (IllegalAccessException failure) {
      throw new IllegalStateException("读取 HUNTING_SOFT_REJECTS 失败", failure);
    }
  }

  private static long readStartedAt(Object counter) {
    if (counter == null) {
      return 0L;
    }
    try {
      return FIELD_COUNTER_STARTED_AT.getLong(counter);
    } catch (IllegalAccessException failure) {
      throw new IllegalStateException("读取 SoftRejectCounter.startedAt 失败", failure);
    }
  }

  private static Field resolveSoftRejectMapField() {
    try {
      Field field = StageEventLimitStore.class.getDeclaredField(SOFT_REJECT_MAP_FIELD);
      field.setAccessible(true);
      return field;
    } catch (ReflectiveOperationException failure) {
      throw new IllegalStateException(
          "无法定位 StageEventLimitStore." + SOFT_REJECT_MAP_FIELD, failure);
    }
  }

  private static Field resolveCounterStartedAtField() {
    try {
      Class<?> counterClass = Class.forName(COUNTER_CLASS_NAME);
      Field field = counterClass.getDeclaredField(STARTED_AT_FIELD);
      field.setAccessible(true);
      return field;
    } catch (ReflectiveOperationException failure) {
      throw new IllegalStateException(
          "无法定位 " + COUNTER_CLASS_NAME + "." + STARTED_AT_FIELD, failure);
    }
  }
}
