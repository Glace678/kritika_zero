// 【模块职责】提供热路径 SahBvh.Workspace 线程复用、属性键名预拆分缓存、建房静态元数据 TTL 缓存与时间戳幂等门禁。
// 【上游入口与下游输出】ServerPhysicsWorld、DamageFormulaEngine、ToughnessEngine 与 ToughnessCatalog 可单行接入，仅缓存只读静态表。
// 【线程模型与不变量】Workspace 按线程隔离；键名与 TTL 快照无锁读取且有界，不缓存角色或数据库动态行，物理与数值 100% 等价。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动后运行 build.py 与 L096_CombatHotpathCacheGuardTest 验证等价性与分配率下降。

package org.jfzr.redteam.guards;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.LongSupplier;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService;
import org.jfzr.physics.geometry.LegacySweptScene;
import org.jfzr.physics.geometry.SahBvh;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Combat hotpath allocation guard and read-only room-creation metadata TTL cache (L096).
 *
 * <p>Preserves exact SweptColliderCCD hit outcomes, exact DamageFormulaEngine attribute math, and
 * exact content-verified ToughnessCatalog static tables without caching any dynamic DB or actor
 * state.
 */
public final class L096_CombatHotpathCacheGuard {
  private static final Logger LOG = LoggerFactory.getLogger(L096_CombatHotpathCacheGuard.class);

  public static final int MAX_THREAD_WORKSPACES = 64;
  public static final int MAX_ATTR_CACHE_ENTRIES = 1024;
  public static final int MAX_METADATA_CACHE_ENTRIES = 64;
  public static final long DEFAULT_TTL_NANOS = 5_000_000_000L;

  private static final ThreadLocal<IdentityHashMap<LegacySweptScene, SahBvh.Workspace>>
      THREAD_WORKSPACES = ThreadLocal.withInitial(() -> new IdentityHashMap<>(8));

  private static final ConcurrentHashMap<String, List<AttrKeyPair>> ATTR_KEY_CACHE =
      new ConcurrentHashMap<>();

  private static final ConcurrentHashMap<Path, TtlSnapshotCache<WaterNavSnapshot>>
      WATER_NAV_CACHES = new ConcurrentHashMap<>();

  private static final ConcurrentHashMap<Path, TtlSnapshotCache<ToughnessXmlEntry<?>>>
      TOUGHNESS_XML_CACHES = new ConcurrentHashMap<>();

  private static final ExecutorService REFRESH_EXECUTOR =
      Executors.newSingleThreadExecutor(L096_CombatHotpathCacheGuard::newRefreshThread);

  private L096_CombatHotpathCacheGuard() {}

  private static Thread newRefreshThread(Runnable task) {
    Thread thread = new Thread(task, "l096-metadata-ttl-refresh");
    thread.setDaemon(true);
    return thread;
  }

  // -------------------------------------------------------------------------
  // 1. Thread-local SahBvh.Workspace reuser for LegacySweptScene.first(...)
  // -------------------------------------------------------------------------

  /** Returns a thread-local reusable SahBvh.Workspace bound to the given scene instance. */
  public static SahBvh.Workspace workspaceFor(LegacySweptScene scene) {
    Objects.requireNonNull(scene, "scene");
    IdentityHashMap<LegacySweptScene, SahBvh.Workspace> map = THREAD_WORKSPACES.get();
    SahBvh.Workspace workspace = map.get(scene);
    if (workspace != null) {
      return workspace;
    }
    if (map.size() >= MAX_THREAD_WORKSPACES) {
      map.clear();
    }
    workspace = scene.workspace();
    map.put(scene, workspace);
    return workspace;
  }

  /**
   * Executes Swept CCD against {@code scene} using a thread-local reusable {@link SahBvh.Workspace},
   * eliminating per-query traversal array allocations while keeping bit-identical results.
   */
  public static SweptColliderCCD.Hit firstHit(
      LegacySweptScene scene, Vec origin, Vec delta, Vec half) {
    return scene.first(origin, delta, half, workspaceFor(scene));
  }

  /** Clears thread-local workspaces for the current thread (for worker teardown or tests). */
  public static void clearThreadWorkspaces() {
    THREAD_WORKSPACES.remove();
  }

  // -------------------------------------------------------------------------
  // 2. Bounded attribute name pre-split and key-name cache
  // -------------------------------------------------------------------------

  /** Precomputed stat lookup keys for a single non-"none" attribute token. */
  public record AttrKeyPair(
      String attr, String elementalPlayerKey, String physicalKey, String resistKey) {
    public static final String ELEMENTAL_NPC_KEY = "ElementalEnchantLevel";

    public String enchantKey(boolean elemental, boolean attackerIsPlayer) {
      if (elemental) {
        return attackerIsPlayer ? elementalPlayerKey : ELEMENTAL_NPC_KEY;
      }
      return physicalKey;
    }
  }

  /**
   * Resolves whitespace-separated attribute names into precomputed key pairs, using a bounded
   * concurrent cache to eliminate per-hit regex splitting and string concatenation.
   */
  public static List<AttrKeyPair> resolveAttributes(String names) {
    if (names == null || names.isBlank()) {
      return List.of();
    }
    List<AttrKeyPair> cached = ATTR_KEY_CACHE.get(names);
    if (cached != null) {
      return cached;
    }
    List<AttrKeyPair> parsed = parseAttributes(names);
    if (ATTR_KEY_CACHE.size() < MAX_ATTR_CACHE_ENTRIES) {
      List<AttrKeyPair> existing = ATTR_KEY_CACHE.putIfAbsent(names, parsed);
      if (existing != null) {
        return existing;
      }
    }
    return parsed;
  }

  private static List<AttrKeyPair> parseAttributes(String names) {
    String[] tokens = names.trim().split("\\s+");
    List<AttrKeyPair> result = new ArrayList<>(tokens.length);
    for (String attr : tokens) {
      if (attr.isEmpty() || attr.equalsIgnoreCase("none")) {
        continue;
      }
      result.add(
          new AttrKeyPair(
              attr,
              "ElementalEnchant" + attr + "Level",
              "PhysicalEnchant" + attr + "Level",
              "Resist_" + attr));
    }
    return List.copyOf(result);
  }

  /**
   * Reference attribute damage calculation using cached {@link AttrKeyPair} keys; bit-identical to
   * {@code DamageFormulaEngine.attributes(...)}.
   */
  public static double applyAttributes(
      double damage,
      Map<String, Double> attackerStats,
      boolean attackerIsPlayer,
      Map<String, Double> defenderStats,
      boolean defenderIsPlayer,
      String names,
      boolean elemental) {
    List<AttrKeyPair> pairs = resolveAttributes(names);
    if (pairs.isEmpty()) {
      return damage;
    }
    for (AttrKeyPair pair : pairs) {
      String key = pair.enchantKey(elemental, attackerIsPlayer);
      long enchantLevel =
          (!elemental && defenderIsPlayer) ? 0L : (long) finiteStat(attackerStats, key, 0.0);
      double rate =
          elemental
              ? Math.clamp(finiteStat(attackerStats, "ElementalEnchantDamageBonus", .003), 0.0, .1)
              : .003;
      long resist = (long) finiteStat(defenderStats, pair.resistKey(), 0.0);
      damage += Math.max(0.0, damage * (enchantLevel - resist) * rate);
    }
    return damage;
  }

  private static double finiteStat(Map<String, Double> stats, String key, double missing) {
    double value = stats.getOrDefault(key, missing);
    if (!Double.isFinite(value)) {
      throw new IllegalArgumentException("Nonfinite " + key);
    }
    return value;
  }

  public static int attributeCacheSize() {
    return ATTR_KEY_CACHE.size();
  }

  public static void clearAttributeCache() {
    ATTR_KEY_CACHE.clear();
  }

  // -------------------------------------------------------------------------
  // 3. Room-creation static metadata TTL cache (waterNav & ToughnessCatalog)
  // -------------------------------------------------------------------------

  /** Immutable water navigation metadata snapshot. */
  public record WaterNavSnapshot(
      Path realPath, FileTime modifiedTime, long size, WaterZoneInteractionService.Grid grid) {}

  /** Immutable three-file byte bundle for ToughnessCatalog static XML tables. */
  public record ToughnessXmlBundle(byte[] levels, byte[] types, byte[] icons) {
    public static ToughnessXmlBundle read(Path databaseRoot) throws IOException {
      return new ToughnessXmlBundle(
          Files.readAllBytes(databaseRoot.resolve("NpcGaugeUnitValueByLevelInfo.xml")),
          Files.readAllBytes(databaseRoot.resolve("ArmorGaugeInfo.xml")),
          Files.readAllBytes(databaseRoot.resolve("ToughnessGaugeInfo.xml")));
    }

    public boolean matches(ToughnessXmlBundle other) {
      return other != null
          && Arrays.equals(levels, other.levels)
          && Arrays.equals(types, other.types)
          && Arrays.equals(icons, other.icons);
    }
  }

  private record ToughnessXmlEntry<T>(Path realRoot, ToughnessXmlBundle bundle, T parsed) {}

  /**
   * Lock-free-read TTL snapshot cache with single-flight async refresh so Netty EventLoop threads
   * never block on repeated filesystem syscalls during concurrent room creation.
   */
  public static final class TtlSnapshotCache<T> {
    private record Entry<T>(T value, long loadedAtNanos) {}

    private final long ttlNanos;
    private final LongSupplier nanoClock;
    private final Executor refreshExecutor;
    private final AtomicReference<Entry<T>> current = new AtomicReference<>();
    private final AtomicBoolean refreshing = new AtomicBoolean(false);

    public TtlSnapshotCache(long ttlNanos, LongSupplier nanoClock, Executor refreshExecutor) {
      if (ttlNanos < 0) {
        throw new IllegalArgumentException("ttlNanos must be >= 0");
      }
      this.ttlNanos = ttlNanos;
      this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
      this.refreshExecutor = Objects.requireNonNull(refreshExecutor, "refreshExecutor");
    }

    public T getOrLoad(Function<T, T> loader) {
      Objects.requireNonNull(loader, "loader");
      long now = nanoClock.getAsLong();
      Entry<T> entry = current.get();
      if (entry != null) {
        if (now - entry.loadedAtNanos < ttlNanos) {
          return entry.value;
        }
        triggerAsyncRefresh(entry, loader);
        return entry.value;
      }
      return loadSynchronously(loader);
    }

    private synchronized T loadSynchronously(Function<T, T> loader) {
      Entry<T> entry = current.get();
      if (entry != null) {
        return entry.value;
      }
      T loaded = loader.apply(null);
      current.set(new Entry<>(loaded, nanoClock.getAsLong()));
      return loaded;
    }

    private void triggerAsyncRefresh(Entry<T> stale, Function<T, T> loader) {
      if (!refreshing.compareAndSet(false, true)) {
        return;
      }
      try {
        refreshExecutor.execute(() -> runAsyncRefresh(stale, loader));
      } catch (RuntimeException ex) {
        refreshing.set(false);
        LOG.warn("L096 failed to schedule async metadata TTL refresh", ex);
      }
    }

    private void runAsyncRefresh(Entry<T> stale, Function<T, T> loader) {
      try {
        T refreshed = loader.apply(stale.value);
        current.set(new Entry<>(refreshed, nanoClock.getAsLong()));
      } catch (RuntimeException ex) {
        LOG.warn("L096 async metadata TTL refresh failed; retaining previous snapshot", ex);
      } finally {
        refreshing.set(false);
      }
    }

    public void invalidate() {
      current.set(null);
    }
  }

  /**
   * TTL-cached equivalent of {@code ServerPhysicsWorld.lookup(Path)} that avoids holding a global
   * synchronized lock across {@code toRealPath}, {@code getLastModifiedTime}, and {@code size}.
   */
  public static WaterZoneInteractionService.Grid lookupWaterNav(Path path) {
    return lookupWaterNav(path, DEFAULT_TTL_NANOS, System::nanoTime, REFRESH_EXECUTOR);
  }

  public static WaterZoneInteractionService.Grid lookupWaterNav(
      Path path, long ttlNanos, LongSupplier nanoClock, Executor refreshExecutor) {
    Objects.requireNonNull(path, "path");
    Path cacheKey = path.toAbsolutePath().normalize();
    TtlSnapshotCache<WaterNavSnapshot> cache =
        getOrCreateCache(WATER_NAV_CACHES, cacheKey, ttlNanos, nanoClock, refreshExecutor);
    return cache.getOrLoad(previous -> reloadWaterNav(path, previous)).grid();
  }

  private static WaterNavSnapshot reloadWaterNav(Path path, WaterNavSnapshot previous) {
    try {
      Path realPath = path.toRealPath();
      FileTime modifiedTime = Files.getLastModifiedTime(realPath);
      long size = Files.size(realPath);
      if (previous != null
          && realPath.equals(previous.realPath())
          && modifiedTime.equals(previous.modifiedTime())
          && size == previous.size()) {
        return previous;
      }
      var grid = new WaterZoneInteractionService.Grid(WaterZoneInteractionService.load(realPath));
      return new WaterNavSnapshot(realPath, modifiedTime, size, grid);
    } catch (Exception ex) {
      throw new IllegalStateException("Failed to load water nav metadata from " + path, ex);
    }
  }

  /**
   * TTL-cached static XML loader for {@code ToughnessCatalog.Shared.current()}, caching only
   * read-only static XML table snapshots (never dynamic character or DB rows).
   */
  public static <T> T lookupToughnessXml(
      Path databaseRoot, Function<ToughnessXmlBundle, T> parser) {
    return lookupToughnessXml(
        databaseRoot, parser, DEFAULT_TTL_NANOS, System::nanoTime, REFRESH_EXECUTOR);
  }

  @SuppressWarnings("unchecked")
  public static <T> T lookupToughnessXml(
      Path databaseRoot,
      Function<ToughnessXmlBundle, T> parser,
      long ttlNanos,
      LongSupplier nanoClock,
      Executor refreshExecutor) {
    Objects.requireNonNull(databaseRoot, "databaseRoot");
    Objects.requireNonNull(parser, "parser");
    Path cacheKey = databaseRoot.toAbsolutePath().normalize();
    TtlSnapshotCache<ToughnessXmlEntry<?>> cache =
        getOrCreateCache(TOUGHNESS_XML_CACHES, cacheKey, ttlNanos, nanoClock, refreshExecutor);
    ToughnessXmlEntry<?> entry =
        cache.getOrLoad(previous -> reloadToughnessXml(databaseRoot, previous, parser));
    return (T) entry.parsed();
  }

  private static <T> ToughnessXmlEntry<T> reloadToughnessXml(
      Path databaseRoot,
      ToughnessXmlEntry<?> previous,
      Function<ToughnessXmlBundle, T> parser) {
    try {
      Path realRoot = databaseRoot.toRealPath();
      ToughnessXmlBundle bundle = ToughnessXmlBundle.read(realRoot);
      if (previous != null
          && realRoot.equals(previous.realRoot())
          && bundle.matches(previous.bundle())) {
        @SuppressWarnings("unchecked")
        ToughnessXmlEntry<T> reused = (ToughnessXmlEntry<T>) previous;
        return reused;
      }
      return new ToughnessXmlEntry<>(realRoot, bundle, parser.apply(bundle));
    } catch (IOException ex) {
      throw new IllegalStateException("Failed to read toughness XML bundle from " + databaseRoot, ex);
    }
  }

  private static <V> TtlSnapshotCache<V> getOrCreateCache(
      ConcurrentHashMap<Path, TtlSnapshotCache<V>> registry,
      Path key,
      long ttlNanos,
      LongSupplier nanoClock,
      Executor refreshExecutor) {
    TtlSnapshotCache<V> existing = registry.get(key);
    if (existing != null) {
      return existing;
    }
    if (registry.size() >= MAX_METADATA_CACHE_ENTRIES) {
      registry.clear();
    }
    return registry.computeIfAbsent(
        key, ignored -> new TtlSnapshotCache<>(ttlNanos, nanoClock, refreshExecutor));
  }

  public static void clearMetadataCaches() {
    WATER_NAV_CACHES.clear();
    TOUGHNESS_XML_CACHES.clear();
  }

  // -------------------------------------------------------------------------
  // 4. Same-timestamp idempotency gate for ToughnessEngine.advance(now)
  // -------------------------------------------------------------------------

  /**
   * Tracks the last advanced timestamp for a synchronized room engine so repeated calls to
   * {@code snapshot / multiplier / armored / hit} at the same {@code now} skip redundant scans.
   */
  public static final class AdvanceGate {
    private boolean valid;
    private long lastAdvancedNanos;

    public boolean shouldAdvance(long now) {
      if (valid && lastAdvancedNanos == now) {
        return false;
      }
      valid = true;
      lastAdvancedNanos = now;
      return true;
    }

    public void invalidate() {
      valid = false;
    }
  }
}
