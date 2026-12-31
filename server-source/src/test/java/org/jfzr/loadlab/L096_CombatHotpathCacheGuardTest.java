// 【模块职责】验证 L096 热路径对象复用与静态元数据缓存防线的物理/数值逐位等价性与堆分配率下降。
// 【上游入口与下游输出】独立 main 入口运行 200 并发 120 Tick CCD 压测、属性键缓存校验与 TTL 刷新校验。
// 【线程模型与不变量】每次运行使用独立临时目录并清理 ThreadLocal 与静态缓存；零 NaN、零穿墙、零精度漂移。
// 【安全修改指南（供人类与轻量 AI 阅读）】扩展用例时保留逐位 Double.doubleToLongBits 断言与真实分配字节对比。

package org.jfzr.loadlab;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.SweptColliderCCD.Hit;
import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService;
import org.jfzr.physics.geometry.LegacySweptScene;
import org.jfzr.redteam.guards.L096_CombatHotpathCacheGuard;
import org.jfzr.redteam.guards.L096_CombatHotpathCacheGuard.AdvanceGate;

/** Equivalence and allocation-rate verification suite for L096_CombatHotpathCacheGuard. */
public final class L096_CombatHotpathCacheGuardTest {
  private static final Vec HULL = new Vec(0.2, 0.35, 0.2);
  private static final int CONCURRENCY = 200;
  private static final int TICKS = 120;
  private static int checks;

  private L096_CombatHotpathCacheGuardTest() {}

  private static void check(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  public static void main(String[] args) throws Exception {
    try {
      verifyCcdEquivalence200x120();
      verifyCcdAllocationReduction();
      verifyAttributeCacheEquivalenceAndAllocation();
      verifyMetadataTtlCaches();
      verifyAdvanceGate();
      System.out.println("L096_CombatHotpathCacheGuardTest PASSED (" + checks + " checks)");
    } finally {
      L096_CombatHotpathCacheGuard.clearThreadWorkspaces();
      L096_CombatHotpathCacheGuard.clearAttributeCache();
      L096_CombatHotpathCacheGuard.clearMetadataCaches();
    }
  }

  // -------------------------------------------------------------------------
  // 1. 200-concurrency x 120-tick CCD bit-for-bit equivalence (NaN=0, tunnel=0)
  // -------------------------------------------------------------------------

  private static List<Box> buildObstacleScene() {
    List<Box> boxes = new ArrayList<>(96);
    int id = 1;
    for (int gx = 0; gx < 8; gx++) {
      for (int gz = 0; gz < 8; gz++) {
        double x = gx * 6.0;
        double z = gz * 6.0;
        boxes.add(new Box(id++, new Vec(x, 0.0, z), new Vec(x + 1.8, 3.0, z + 1.8)));
      }
    }
    // Add thin barrier walls to explicitly test tunneling resistance.
    for (int w = 0; w < 16; w++) {
      double wx = 4.0 + w * 3.0;
      boxes.add(new Box(id++, new Vec(wx, 0.0, -2.0), new Vec(wx + 0.05, 4.0, 50.0)));
    }
    // Add tie-break pairs sharing the exact same impact plane.
    for (int t = 0; t < 16; t++) {
      double tz = t * 3.0;
      boxes.add(new Box(id++, new Vec(-5.0, 0.0, tz), new Vec(-4.0, 3.0, tz + 1.5)));
    }
    return List.copyOf(boxes);
  }

  private static void verifyCcdEquivalence200x120() throws Exception {
    LegacySweptScene scene = new LegacySweptScene(buildObstacleScene());
    ExecutorService pool = Executors.newFixedThreadPool(8);
    AtomicInteger hitCount = new AtomicInteger();
    AtomicInteger nanCount = new AtomicInteger();
    AtomicInteger tunnelCount = new AtomicInteger();
    try {
      List<Future<Void>> futures = new ArrayList<>(CONCURRENCY);
      for (int worker = 0; worker < CONCURRENCY; worker++) {
        int seed = 10_000 + worker;
        futures.add(
            pool.submit(
                () -> {
                  runWorkerSweeps(scene, seed, hitCount, nanCount, tunnelCount);
                  return null;
                }));
      }
      for (Future<Void> future : futures) {
        future.get(30, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
    check(hitCount.get() > 0, "expected non-zero CCD hits in 200x120 workload");
    check(nanCount.get() == 0, "expected NaN=0, got " + nanCount.get());
    check(tunnelCount.get() == 0, "expected tunneling=0, got " + tunnelCount.get());
    System.out.println(
        "CCD 200x120 equivalence OK: totalSweeps="
            + (CONCURRENCY * TICKS)
            + ", hits="
            + hitCount.get()
            + ", NaN=0, tunneling=0");
  }

  private static void runWorkerSweeps(
      LegacySweptScene scene,
      int seed,
      AtomicInteger hitCount,
      AtomicInteger nanCount,
      AtomicInteger tunnelCount) {
    SplittableRandom rng = new SplittableRandom(seed);
    for (int tick = 0; tick < TICKS; tick++) {
      Vec origin = new Vec(rng.nextDouble(-6.0, 50.0), 1.0, rng.nextDouble(-1.0, 48.0));
      Vec delta =
          (tick % 10 == 0)
              ? new Vec(8.0, 0.0, 0.0)
              : new Vec(rng.nextDouble(-4.0, 4.0), rng.nextDouble(-0.5, 0.5), rng.nextDouble(-4.0, 4.0));
      Hit expected = scene.first(origin, delta, HULL);
      Hit actual = L096_CombatHotpathCacheGuard.firstHit(scene, origin, delta, HULL);
      assertHitsBitIdentical(expected, actual, nanCount);
      if (actual != null) {
        hitCount.incrementAndGet();
      } else if (tick % 10 == 0 && crossesThinWall(origin, delta)) {
        tunnelCount.incrementAndGet();
      }
    }
    L096_CombatHotpathCacheGuard.clearThreadWorkspaces();
  }

  private static boolean crossesThinWall(Vec origin, Vec delta) {
    double startX = origin.x() + HULL.x();
    double endX = origin.x() + delta.x() + HULL.x();
    for (int w = 0; w < 16; w++) {
      double wx = 4.0 + w * 3.0;
      if (startX < wx && endX > wx + 0.05) {
        return true;
      }
    }
    return false;
  }

  private static void assertHitsBitIdentical(Hit expected, Hit actual, AtomicInteger nanCount) {
    if (expected == null && actual == null) {
      return;
    }
    check(expected != null && actual != null, "hit presence mismatch: " + expected + " vs " + actual);
    if (!Double.isFinite(actual.t())
        || !Double.isFinite(actual.normal().x())
        || !Double.isFinite(actual.normal().y())
        || !Double.isFinite(actual.normal().z())) {
      nanCount.incrementAndGet();
    }
    check(expected.id() == actual.id(), "hit id mismatch");
    check(
        Double.doubleToLongBits(expected.t()) == Double.doubleToLongBits(actual.t()),
        "hit t mismatch");
    check(
        Double.doubleToLongBits(expected.normal().x())
            == Double.doubleToLongBits(actual.normal().x()),
        "normal.x mismatch");
    check(
        Double.doubleToLongBits(expected.normal().y())
            == Double.doubleToLongBits(actual.normal().y()),
        "normal.y mismatch");
    check(
        Double.doubleToLongBits(expected.normal().z())
            == Double.doubleToLongBits(actual.normal().z()),
        "normal.z mismatch");
  }

  // -------------------------------------------------------------------------
  // 2. CCD heap allocation reduction measurement
  // -------------------------------------------------------------------------

  private static void verifyCcdAllocationReduction() {
    LegacySweptScene scene = new LegacySweptScene(buildObstacleScene());
    int queries = CONCURRENCY * TICKS;
    Vec[] origins = new Vec[queries];
    Vec[] deltas = new Vec[queries];
    SplittableRandom rng = new SplittableRandom(42L);
    for (int i = 0; i < queries; i++) {
      origins[i] = new Vec(rng.nextDouble(-2.0, 48.0), 1.0, rng.nextDouble(0.0, 46.0));
      deltas[i] = new Vec(rng.nextDouble(-2.5, 2.5), 0.0, rng.nextDouble(-2.5, 2.5));
    }
    // Warm up JIT and thread-local workspace.
    for (int i = 0; i < 2000; i++) {
      scene.first(origins[i], deltas[i], HULL);
      L096_CombatHotpathCacheGuard.firstHit(scene, origins[i], deltas[i], HULL);
    }

    long baselineBytes = measureAllocatedBytes(() -> runBaselineSweeps(scene, origins, deltas));
    long guardedBytes = measureAllocatedBytes(() -> runGuardedSweeps(scene, origins, deltas));
    double reductionPct =
        baselineBytes > 0 ? (1.0 - (double) guardedBytes / baselineBytes) * 100.0 : 0.0;
    System.out.printf(
        "CCD allocation (200x120=%d queries): baseline=%d B, guarded=%d B (reduction=%.1f%%)%n",
        queries, baselineBytes, guardedBytes, reductionPct);
    check(
        guardedBytes < baselineBytes,
        "expected guarded CCD allocation < baseline: " + guardedBytes + " vs " + baselineBytes);
  }

  private static int runBaselineSweeps(LegacySweptScene scene, Vec[] origins, Vec[] deltas) {
    int hits = 0;
    for (int i = 0; i < origins.length; i++) {
      if (scene.first(origins[i], deltas[i], HULL) != null) {
        hits++;
      }
    }
    return hits;
  }

  private static int runGuardedSweeps(LegacySweptScene scene, Vec[] origins, Vec[] deltas) {
    int hits = 0;
    for (int i = 0; i < origins.length; i++) {
      if (L096_CombatHotpathCacheGuard.firstHit(scene, origins[i], deltas[i], HULL) != null) {
        hits++;
      }
    }
    return hits;
  }

  // -------------------------------------------------------------------------
  // 3. Attribute key pre-split cache equivalence & allocation reduction
  // -------------------------------------------------------------------------

  private static double referenceAttributes(
      double damage,
      Map<String, Double> attacker,
      boolean attackerPlayer,
      Map<String, Double> defender,
      boolean defenderPlayer,
      String names,
      boolean elemental) {
    if (names == null || names.isBlank()) {
      return damage;
    }
    for (String attr : names.trim().split("\\s+")) {
      if (attr.isEmpty() || attr.equalsIgnoreCase("none")) {
        continue;
      }
      String key = resolveReferenceKey(attr, elemental, attackerPlayer);
      long enchant = (!elemental && defenderPlayer) ? 0L : (long) attacker.getOrDefault(key, 0.0).doubleValue();
      double rate =
          elemental
              ? Math.clamp(attacker.getOrDefault("ElementalEnchantDamageBonus", .003), 0.0, .1)
              : .003;
      long resist = (long) defender.getOrDefault("Resist_" + attr, 0.0).doubleValue();
      damage += Math.max(0.0, damage * (enchant - resist) * rate);
    }
    return damage;
  }

  private static String resolveReferenceKey(String attr, boolean elemental, boolean attackerPlayer) {
    if (elemental) {
      return attackerPlayer ? "ElementalEnchant" + attr + "Level" : "ElementalEnchantLevel";
    }
    return "PhysicalEnchant" + attr + "Level";
  }

  private static void verifyAttributeCacheEquivalenceAndAllocation() {
    L096_CombatHotpathCacheGuard.clearAttributeCache();
    Map<String, Double> playerStats =
        Map.of(
            "ElementalEnchantFireLevel", 45.0,
            "ElementalEnchantIceLevel", 30.0,
            "ElementalEnchantDamageBonus", 0.004,
            "PhysicalEnchantSlashLevel", 25.0,
            "PhysicalEnchantPierceLevel", 15.0);
    Map<String, Double> npcStats =
        Map.of(
            "ElementalEnchantLevel", 20.0,
            "Resist_Fire", 10.0,
            "Resist_Ice", 5.0,
            "Resist_Slash", 4.0);
    String[] samples = {null, "", "   ", "none", "NONE", "  Fire  ", "Fire   Ice\tNone", "Slash Pierce"};
    for (String names : samples) {
      for (boolean elemental : new boolean[] {true, false}) {
        double expPlayer =
            referenceAttributes(1250.5, playerStats, true, npcStats, false, names, elemental);
        double actPlayer =
            L096_CombatHotpathCacheGuard.applyAttributes(
                1250.5, playerStats, true, npcStats, false, names, elemental);
        check(
            Double.doubleToLongBits(expPlayer) == Double.doubleToLongBits(actPlayer),
            "player attribute mismatch for " + names);
        double expNpc =
            referenceAttributes(800.0, npcStats, false, playerStats, true, names, elemental);
        double actNpc =
            L096_CombatHotpathCacheGuard.applyAttributes(
                800.0, npcStats, false, playerStats, true, names, elemental);
        check(
            Double.doubleToLongBits(expNpc) == Double.doubleToLongBits(actNpc),
            "npc attribute mismatch for " + names);
      }
    }

    int iterations = 50_000;
    for (int i = 0; i < 2000; i++) {
      referenceAttributes(1000.0, playerStats, true, npcStats, false, "Fire Ice", true);
      L096_CombatHotpathCacheGuard.applyAttributes(
          1000.0, playerStats, true, npcStats, false, "Fire Ice", true);
    }
    long baseAlloc =
        measureAllocatedBytes(
            () -> {
              double sum = 0.0;
              for (int i = 0; i < iterations; i++) {
                sum += referenceAttributes(1000.0, playerStats, true, npcStats, false, "Fire Ice", true);
              }
              check(sum > 0, "baseline sum");
            });
    long guardAlloc =
        measureAllocatedBytes(
            () -> {
              double sum = 0.0;
              for (int i = 0; i < iterations; i++) {
                sum +=
                    L096_CombatHotpathCacheGuard.applyAttributes(
                        1000.0, playerStats, true, npcStats, false, "Fire Ice", true);
              }
              check(sum > 0, "guarded sum");
            });
    System.out.printf(
        "Attribute cache allocation (%d hits): baseline=%d B, guarded=%d B%n",
        iterations, baseAlloc, guardAlloc);
    check(guardAlloc < baseAlloc, "expected attribute cache allocation < baseline");

    // Verify bounded cache growth.
    for (int i = 0; i < L096_CombatHotpathCacheGuard.MAX_ATTR_CACHE_ENTRIES + 200; i++) {
      L096_CombatHotpathCacheGuard.resolveAttributes("Attr_" + i);
    }
    check(
        L096_CombatHotpathCacheGuard.attributeCacheSize()
            <= L096_CombatHotpathCacheGuard.MAX_ATTR_CACHE_ENTRIES,
        "attribute cache exceeded max bound");
  }

  // -------------------------------------------------------------------------
  // 4. WaterNav & ToughnessCatalog static metadata TTL caches
  // -------------------------------------------------------------------------

  private static void verifyMetadataTtlCaches() throws Exception {
    L096_CombatHotpathCacheGuard.clearMetadataCaches();
    Path tempDir = Files.createTempDirectory("l096-metadata-ttl-");
    try {
      verifyWaterNavTtlCache(tempDir);
      verifyToughnessXmlTtlCache(tempDir);
    } finally {
      deleteRecursive(tempDir);
    }
  }

  private static void verifyWaterNavTtlCache(Path tempDir) throws Exception {
    Path navFile = tempDir.resolve("water_nav.json");
    Files.writeString(navFile, "{\"zones\":[]}", StandardCharsets.UTF_8);
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    long ttl = 5_000_000_000L;
    ExecutorService asyncRefresh = Executors.newSingleThreadExecutor();
    try {
      WaterZoneInteractionService.Grid first =
          L096_CombatHotpathCacheGuard.lookupWaterNav(navFile, ttl, clock::get, asyncRefresh);
      for (int i = 0; i < CONCURRENCY; i++) {
        clock.addAndGet(1_000_000L);
        WaterZoneInteractionService.Grid cached =
            L096_CombatHotpathCacheGuard.lookupWaterNav(navFile, ttl, clock::get, asyncRefresh);
        check(cached == first, "expected identical WaterNav Grid within TTL");
      }

      // Modify file content and advance clock beyond TTL.
      String updatedJson =
          "{\"zones\":[{\"map\":\"m1\",\"surfaceY\":1.0,\"limit\":0.8,\"drag\":2.0,"
              + "\"polygon\":[[0,0],[4,0],[4,4],[0,4]],\"depth\":[0.5,0.5,0.5,0.5]}]}";
      Files.writeString(navFile, updatedJson, StandardCharsets.UTF_8);
      clock.addAndGet(ttl + 1L);

      // First call after TTL triggers async refresh without blocking caller.
      WaterZoneInteractionService.Grid stale =
          L096_CombatHotpathCacheGuard.lookupWaterNav(navFile, ttl, clock::get, asyncRefresh);
      check(stale == first, "expected stale-while-revalidate snapshot");

      // Wait for async refresh task to complete.
      asyncRefresh.submit(() -> {}).get(5, TimeUnit.SECONDS);
      WaterZoneInteractionService.Grid refreshed =
          L096_CombatHotpathCacheGuard.lookupWaterNav(navFile, ttl, clock::get, asyncRefresh);
      check(refreshed != first, "expected refreshed WaterNav Grid after async TTL reload");
    } finally {
      asyncRefresh.shutdownNow();
    }
  }

  private static void verifyToughnessXmlTtlCache(Path tempDir) throws Exception {
    Path dbRoot = tempDir.resolve("Common/Database");
    Files.createDirectories(dbRoot);
    writeToughnessXmls(dbRoot, "100");

    AtomicLong clock = new AtomicLong(10_000_000_000L);
    long ttl = 5_000_000_000L;
    AtomicInteger parseCalls = new AtomicInteger();
    ExecutorService asyncRefresh = Executors.newSingleThreadExecutor();
    ExecutorService callers = Executors.newFixedThreadPool(8);
    try {
      CountDownLatch start = new CountDownLatch(1);
      List<Future<String>> results = new ArrayList<>(CONCURRENCY);
      for (int i = 0; i < CONCURRENCY; i++) {
        results.add(
            callers.submit(
                () -> {
                  start.await();
                  return L096_CombatHotpathCacheGuard.lookupToughnessXml(
                      dbRoot,
                      bundle -> {
                        parseCalls.incrementAndGet();
                        return new String(bundle.levels(), StandardCharsets.UTF_8);
                      },
                      ttl,
                      clock::get,
                      asyncRefresh);
                }));
      }
      start.countDown();
      String expected = results.get(0).get(10, TimeUnit.SECONDS);
      for (Future<String> future : results) {
        check(future.get(10, TimeUnit.SECONDS) == expected, "expected shared parsed XML snapshot");
      }
      check(parseCalls.get() == 1, "expected exactly 1 XML parse across 200 concurrent rooms");

      // Advance past TTL with unchanged bytes -> should NOT re-parse.
      clock.addAndGet(ttl + 1L);
      L096_CombatHotpathCacheGuard.lookupToughnessXml(
          dbRoot,
          bundle -> {
            parseCalls.incrementAndGet();
            return new String(bundle.levels(), StandardCharsets.UTF_8);
          },
          ttl,
          clock::get,
          asyncRefresh);
      asyncRefresh.submit(() -> {}).get(5, TimeUnit.SECONDS);
      check(parseCalls.get() == 1, "unchanged XML bytes must not trigger re-parse");

      // Modify XML content and advance past TTL -> should re-parse once asynchronously.
      writeToughnessXmls(dbRoot, "250");
      clock.addAndGet(ttl + 1L);
      L096_CombatHotpathCacheGuard.lookupToughnessXml(
          dbRoot,
          bundle -> {
            parseCalls.incrementAndGet();
            return new String(bundle.levels(), StandardCharsets.UTF_8);
          },
          ttl,
          clock::get,
          asyncRefresh);
      asyncRefresh.submit(() -> {}).get(5, TimeUnit.SECONDS);
      String updated =
          L096_CombatHotpathCacheGuard.lookupToughnessXml(
              dbRoot,
              bundle -> {
                parseCalls.incrementAndGet();
                return new String(bundle.levels(), StandardCharsets.UTF_8);
              },
              ttl,
              clock::get,
              asyncRefresh);
      check(parseCalls.get() == 2, "expected 2nd parse after XML content changed");
      check(updated.contains("250"), "expected updated XML content after async reload");
    } finally {
      callers.shutdownNow();
      asyncRefresh.shutdownNow();
    }
  }

  private static void writeToughnessXmls(Path dbRoot, String levelValue) throws Exception {
    Files.writeString(
        dbRoot.resolve("NpcGaugeUnitValueByLevelInfo.xml"),
        "<root><item><key value=\"1\"/><value value=\"" + levelValue + "\"/></item></root>",
        StandardCharsets.UTF_8);
    Files.writeString(
        dbRoot.resolve("ArmorGaugeInfo.xml"),
        "<root><Id value=\"LIGHT\"/></root>",
        StandardCharsets.UTF_8);
    Files.writeString(
        dbRoot.resolve("ToughnessGaugeInfo.xml"),
        "<root><ToughnessGaugeInfo/></root>",
        StandardCharsets.UTF_8);
  }

  // -------------------------------------------------------------------------
  // 5. Same-timestamp AdvanceGate
  // -------------------------------------------------------------------------

  private static void verifyAdvanceGate() {
    AdvanceGate gate = new AdvanceGate();
    check(gate.shouldAdvance(1000L), "first advance must run");
    check(!gate.shouldAdvance(1000L), "same timestamp must short-circuit");
    check(gate.shouldAdvance(1001L), "new timestamp must run");
    check(!gate.shouldAdvance(1001L), "repeated new timestamp must short-circuit");
    gate.invalidate();
    check(gate.shouldAdvance(1001L), "invalidated gate must re-run same timestamp");
  }

  private static long measureAllocatedBytes(Runnable task) {
    ThreadMXBean mx = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    long tid = Thread.currentThread().threadId();
    long before = mx.getThreadAllocatedBytes(tid);
    task.run();
    long after = mx.getThreadAllocatedBytes(tid);
    return Math.max(0L, after - before);
  }

  private static void deleteRecursive(Path root) throws Exception {
    try (var stream = Files.walk(root)) {
      List<Path> paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path path : paths) {
        Files.deleteIfExists(path);
      }
    }
  }
}
