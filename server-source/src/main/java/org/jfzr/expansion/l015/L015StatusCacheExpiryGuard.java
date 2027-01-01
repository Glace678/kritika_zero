// 【模块职责】组合存量面板缓存有效期与 p3_worn 到期时间，并提供带失效守护的面板计算缓存包装器。
// 【上游入口与下游输出】供 StatusItemProjection/PlayerStatusCalculator 挂载点与测试调用；只读查询 L015WardrobeExpiryDeadlineProvider。
// 【线程模型与不变量】静态合并方法无状态线程安全；实例缓存方法同步且有界（最多 256 角色），已过期记录计入上一次缓存时强制触发重算。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整失效合并或守护逻辑后，运行 org.jfzr.expansion.L015WardrobeExpiryCacheTest 验证。

package org.jfzr.expansion.l015;

import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.LongSupplier;
import org.jfzr.data.Database;
import org.jfzr.feature.WardrobeStatusBonuses;

public final class L015StatusCacheExpiryGuard {
  private static final int MAX_CACHED_CHARACTERS = 256;

  private record CachedEntry(
      Object cacheKey,
      Object value,
      long expiresAtEpochMs,
      Set<Long> timedWornInstances) {}

  private final Database db;
  private final LongSupplier clockMs;
  private final LinkedHashMap<Long, CachedEntry> cache = new LinkedHashMap<>(32, 0.75f, true);
  private int cacheHits;
  private int recomputations;

  public L015StatusCacheExpiryGuard(Database db) {
    this(db, System::currentTimeMillis);
  }

  public L015StatusCacheExpiryGuard(Database db, LongSupplier clockMs) {
    this.db = Objects.requireNonNull(db, "Database must not be null");
    this.clockMs = Objects.requireNonNull(clockMs, "Clock supplier must not be null");
  }

  public static long mergeExpiryEpochMs(
      Database db, long characterId, long legacyExpiryEpochMs) throws SQLException {
    return mergeExpiryEpochMs(db, characterId, legacyExpiryEpochMs, System.currentTimeMillis());
  }

  public static long mergeExpiryEpochMs(
      Database db, long characterId, long legacyExpiryEpochMs, long nowEpochMs)
      throws SQLException {
    long wornExpiryMs =
        L015WardrobeExpiryDeadlineProvider.earliestWornBonusExpiryMs(db, characterId, nowEpochMs);
    return Math.min(legacyExpiryEpochMs, wornExpiryMs);
  }

  public static long mergeExpiryEpochMs(
      Database db,
      long characterId,
      long legacyExpiryEpochMs,
      Set<Long> cachedTimedWornInstances,
      long nowEpochMs)
      throws SQLException {
    long merged = mergeExpiryEpochMs(db, characterId, legacyExpiryEpochMs, nowEpochMs);
    if (L015WardrobeExpiryDeadlineProvider.hasExpiredWornBonusInstance(
        db, characterId, cachedTimedWornInstances, nowEpochMs)) {
      return Math.min(merged, nowEpochMs);
    }
    return merged;
  }

  @SuppressWarnings("unchecked")
  public synchronized <T> T computeGuarded(
      long characterId, Object cacheKey, long legacyExpiryEpochMs, Callable<T> loader)
      throws Exception {
    if (characterId <= 0L) {
      throw new IllegalArgumentException("characterId must be positive");
    }
    Objects.requireNonNull(cacheKey, "cacheKey must not be null");
    Objects.requireNonNull(loader, "loader must not be null");

    long nowMs = clockMs.getAsLong();
    CachedEntry existing = cache.get(characterId);
    if (isEntryValid(cacheKey, existing, nowMs)) {
      cacheHits++;
      return (T) existing.value();
    }

    Set<Long> activeTimed =
        L015WardrobeExpiryDeadlineProvider.activeTimedWornBonusInstances(db, characterId, nowMs);
    T freshValue = loader.call();
    long expiresAt =
        mergeExpiryEpochMs(db, characterId, legacyExpiryEpochMs, activeTimed, nowMs);
    putEntry(characterId, new CachedEntry(cacheKey, freshValue, expiresAt, activeTimed));
    recomputations++;
    return freshValue;
  }

  public synchronized WardrobeStatusBonuses.BonusBreakdown computeWardrobeBreakdown(
      long characterId, Object cacheKey, long legacyExpiryEpochMs) throws Exception {
    return computeGuarded(
        characterId,
        cacheKey,
        legacyExpiryEpochMs,
        () -> WardrobeStatusBonuses.breakdown(db, characterId));
  }

  public synchronized long cachedExpiresAtEpochMs(long characterId) {
    CachedEntry entry = cache.get(characterId);
    return entry == null ? -1L : entry.expiresAtEpochMs();
  }

  public synchronized int cacheHits() {
    return cacheHits;
  }

  public synchronized int recomputations() {
    return recomputations;
  }

  public synchronized void invalidate(long characterId) {
    cache.remove(characterId);
  }

  private boolean isEntryValid(Object cacheKey, CachedEntry entry, long nowMs) {
    return entry != null && entry.cacheKey().equals(cacheKey) && nowMs < entry.expiresAtEpochMs();
  }

  private void putEntry(long characterId, CachedEntry entry) {
    cache.put(characterId, entry);
    if (cache.size() > MAX_CACHED_CHARACTERS) {
      cache.remove(cache.keySet().iterator().next());
    }
  }
}
