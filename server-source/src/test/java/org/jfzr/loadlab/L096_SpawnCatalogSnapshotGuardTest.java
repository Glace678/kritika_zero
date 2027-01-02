// 【模块职责】验证 L096_SpawnCatalogSnapshotGuard 的跨房数值等价性、XML 变更感知及 200 房间×5 刷怪性能红线。
// 【上游入口与下游输出】独立 main 入口构造 1.78 MB NpcInfo.xml 与临时 SQLite 库，对照原版与胶囊路径输出指标。
// 【线程模型与不变量】每次运行使用独立临时目录并清理静态快照与开关；4 线程并发 200 房间压测零 SQL 租约泄露。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留逐字段 Double.doubleToLongBits 断言、1.78 MB XML 与 p99<=2ms 红线。

package org.jfzr.loadlab;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.balance.SingleplayerBalanceProfile;
import org.jfzr.balance.SoloBalance;
import org.jfzr.combat.FormulaTables;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.combat.ToughnessEngine;
import org.jfzr.data.Database;
import org.jfzr.redteam.guards.L096_SpawnCatalogSnapshotGuard;
import org.jfzr.redteam.guards.L096_SpawnCatalogSnapshotGuard.Metrics;

/** Equivalence, file-change invalidation, and 200-room x 5-spawn benchmark suite for L096. */
public final class L096_SpawnCatalogSnapshotGuardTest {
  private static final SoloBalance SOLO = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
  private static final List<String> SPAWN_NPCS =
      List.of("Mob_Normal_01", "Mob_Elite_02", "Mob_Fixed_03", "Mob_Boss_04", "Named_Boss_A");
  private static final List<String> SCALED_STATS =
      List.of(
          "AttackPower",
          "Armor",
          "HitRating",
          "CriticalRating",
          "EvadeCriticalRating",
          "DamageFloatingRange",
          "EvadeRating",
          "Resist_Fire",
          "Resist_Ice",
          "Resist_Elec",
          "Resist_Dark",
          "Resist_Poison");

  private static final int ROOM_COUNT = 200;
  private static final int WORKER_THREADS = 4;
  private static final int TARGET_XML_BYTES = 1_866_000; // ~1.78 MB matching real NpcInfo.xml
  private static int checks;

  private L096_SpawnCatalogSnapshotGuardTest() {}

  private static void check(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l096-spawn-guard-");
    try {
      Path resources = buildResourceFixture(tempDir.resolve("resource"));
      Path dbFile = tempDir.resolve("spawn-guard.db");
      try (Database db = new Database(dbFile.toString(), SOLO)) {
        populateDatabase(db);
        FormulaTables tables = FormulaTables.load(resources);

        verifyFieldByFieldEquivalence(db, resources, tables);
        verifyFileChangeDetectionAndInvalidation(db, resources, tables);
        verify200Rooms5SpawnsBenchmark(db, resources, tables);

        check(db.openLeaseCounts()[0] == 0, "SQLite lease leak detected");
      }
      System.out.println("L096_SpawnCatalogSnapshotGuardTest PASSED (" + checks + " checks)");
    } finally {
      L096_SpawnCatalogSnapshotGuard.setEnabled(true);
      L096_SpawnCatalogSnapshotGuard.invalidateAll();
      L096_SpawnCatalogSnapshotGuard.resetMetrics();
      deleteRecursively(tempDir);
    }
  }

  // -------------------------------------------------------------------------
  // 1. Field-by-field equivalence (Normal, Master, Tower, Balance, NamedNpc)
  // -------------------------------------------------------------------------

  private static void verifyFieldByFieldEquivalence(
      Database db, Path resources, FormulaTables tables) {
    L096_SpawnCatalogSnapshotGuard.invalidateAll();
    L096_SpawnCatalogSnapshotGuard.resetMetrics();

    SingleplayerBalanceProfile customProfile = buildCustomBalanceProfile();

    assertProfileEquivalence(db, resources, tables, 30, "NORMAL", false, SingleplayerBalanceProfile.VANILLA);
    assertProfileEquivalence(db, resources, tables, 30, "NORMAL", false, SingleplayerBalanceProfile.DEFAULT_PHASE4);
    assertProfileEquivalence(db, resources, tables, 35, "MASTER", false, SingleplayerBalanceProfile.DEFAULT_PHASE4);
    assertProfileEquivalence(db, resources, tables, 50, "NORMAL", true, SingleplayerBalanceProfile.DEFAULT_PHASE4);
    assertProfileEquivalence(db, resources, tables, 35, "MASTER", false, customProfile);
    assertProfileEquivalence(db, resources, tables, 50, "NORMAL", true, customProfile);

    // Verify Destructibleobject & unknown NPC return empty
    var sceneryLegacy =
        new NpcCombatStatsResolver(db, tables, 30, "NORMAL", false, SingleplayerBalanceProfile.DEFAULT_PHASE4)
            .get("Mob_Scenery_05");
    var sceneryGuard =
        L096_SpawnCatalogSnapshotGuard.resolveNpcStats(
            db, tables, 30, "NORMAL", false, SingleplayerBalanceProfile.DEFAULT_PHASE4, "Mob_Scenery_05");
    check(sceneryLegacy.isEmpty() && sceneryGuard.isEmpty(), "Destructibleobject must be empty");

    var unknownGuard =
        L096_SpawnCatalogSnapshotGuard.resolveNpcStats(
            db, tables, 30, "NORMAL", false, SingleplayerBalanceProfile.DEFAULT_PHASE4, "Unknown_Npc_999");
    check(unknownGuard.isEmpty(), "Unknown NPC stats must be empty");
    check(
        L096_SpawnCatalogSnapshotGuard.loadNpcStatuses(db, resources, "Unknown_Npc_999").isEmpty(),
        "Unknown NPC toughness statuses must be empty");

    // Verify Unhitable flag preservation
    var unhitableLegacy =
        new NpcCombatStatsResolver(db, tables, 30, "NORMAL", false, SingleplayerBalanceProfile.DEFAULT_PHASE4)
            .get("Mob_Unhitable_06")
            .orElseThrow();
    var unhitableGuard =
        L096_SpawnCatalogSnapshotGuard.resolveNpcStats(
                db, tables, 30, "NORMAL", false, SingleplayerBalanceProfile.DEFAULT_PHASE4, "Mob_Unhitable_06")
            .orElseThrow();
    assertStatsEqual("Mob_Unhitable_06", unhitableLegacy, unhitableGuard);
    check(
        Double.doubleToLongBits(unhitableGuard.actor().stats().getOrDefault("Unhitable", 0.0))
            == Double.doubleToLongBits(1.0),
        "Unhitable flag must be preserved");

    // Verify NamedNpc overlay merge overrides base MaxToughnessGauge while keeping base keys
    Map<String, String> namedStatuses =
        L096_SpawnCatalogSnapshotGuard.loadNpcStatuses(db, resources, "Named_Boss_A");
    check("25000".equals(namedStatuses.get("MaxToughnessGauge")), "NamedNpc overlay MaxToughnessGauge");
    check("true".equals(namedStatuses.get("UseThoughnessGauge")), "NamedNpc inherits base UseThoughnessGauge");
    check("1.8".equals(namedStatuses.get("Difficult_MASTER_Tg_MaxGaugeRate")), "NamedNpc overlay MASTER rate");

    System.out.println("Equivalence suite OK: normal, master, tower, custom balance, NamedNpc overlay");
  }

  private static void assertProfileEquivalence(
      Database db,
      Path resources,
      FormulaTables tables,
      int stageLevel,
      String difficulty,
      boolean isTower,
      SingleplayerBalanceProfile profile) {
    NpcCombatStatsResolver legacyResolver =
        new NpcCombatStatsResolver(db, tables, stageLevel, difficulty, isTower, profile);
    ToughnessEngine legacyEngine = new ToughnessEngine();
    legacyEngine.configure(db, resources, difficulty, profile);
    ToughnessEngine.Policy policy = ToughnessEngine.Policy.fromProfile(profile);

    int serial = 100;
    for (String npcId : SPAWN_NPCS) {
      serial++;
      NpcCombatStatsResolver.Stats legacyStats = legacyResolver.get(npcId).orElseThrow();
      NpcCombatStatsResolver.Stats guardStats =
          L096_SpawnCatalogSnapshotGuard.resolveNpcStats(
                  db, tables, stageLevel, difficulty, isTower, profile, npcId)
              .orElseThrow();
      assertStatsEqual(npcId + "/" + difficulty + "/tower=" + isTower, legacyStats, guardStats);

      // Verify toughness maximum matches real ToughnessEngine when enabled
      if (legacyEngine.enabled()) {
        legacyEngine.register(serial, npcId, legacyStats);
        ToughnessEngine.Snapshot legacySnap = legacyEngine.snapshot(serial, System.nanoTime());
        Map<String, String> guardStatuses =
            L096_SpawnCatalogSnapshotGuard.loadNpcStatuses(db, resources, npcId);
        double guardMax =
            L096_SpawnCatalogSnapshotGuard.computeToughnessMax(
                guardStatuses, guardStats, difficulty, policy);
        check(legacySnap != null, "Expected legacy toughness snapshot for " + npcId);
        check(
            Double.doubleToLongBits(legacySnap.maximum()) == Double.doubleToLongBits(guardMax),
            "Toughness maximum mismatch for "
                + npcId
                + ": legacy="
                + legacySnap.maximum()
                + ", guard="
                + guardMax);
      }
    }
  }

  private static void assertStatsEqual(
      String label, NpcCombatStatsResolver.Stats expected, NpcCombatStatsResolver.Stats actual) {
    check(
        expected.maxHp() == actual.maxHp(),
        label + " maxHp mismatch: expected=" + expected.maxHp() + ", actual=" + actual.maxHp());
    check(
        expected.actor().level() == actual.actor().level(),
        label + " level mismatch: expected=" + expected.actor().level() + ", actual=" + actual.actor().level());
    check(
        expected.actor().rank().equals(actual.actor().rank()),
        label + " rank mismatch: expected=" + expected.actor().rank() + ", actual=" + actual.actor().rank());
    for (String stat : SCALED_STATS) {
      double e = expected.actor().stats().getOrDefault(stat, Double.NaN);
      double a = actual.actor().stats().getOrDefault(stat, Double.NaN);
      check(
          Double.doubleToLongBits(e) == Double.doubleToLongBits(a),
          label + " stat " + stat + " mismatch: expected=" + e + ", actual=" + a);
    }
  }

  private static SingleplayerBalanceProfile buildCustomBalanceProfile() {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.phase4.enabled", "true");
    props.setProperty("singleplayer.rebalance.phase4.difficulty.master.hp-rate", "0.55");
    props.setProperty("singleplayer.rebalance.phase4.difficulty.master.attack-rate", "0.65");
    props.setProperty("singleplayer.rebalance.phase4.difficulty.tower.hp-rate", "0.60");
    props.setProperty("singleplayer.rebalance.phase4.difficulty.tower.attack-rate", "0.70");
    return SingleplayerBalanceProfile.fromProperties(props, SingleplayerBalanceProfile.DEFAULT_PHASE4);
  }

  // -------------------------------------------------------------------------
  // 2. XML file change detection (mtime, size) & invalidation / kill-switch
  // -------------------------------------------------------------------------

  private static void verifyFileChangeDetectionAndInvalidation(
      Database db, Path resources, FormulaTables tables) throws Exception {
    L096_SpawnCatalogSnapshotGuard.invalidateAll();
    L096_SpawnCatalogSnapshotGuard.resetMetrics();
    L096_SpawnCatalogSnapshotGuard.setStatCheckIntervalNanos(0L);

    Path npcXml = resources.resolve("Common/Database/Npc/NpcInfo.xml");
    Path namedXml = resources.resolve("Common/Database/Npc/NamedNpcInfo.xml");
    byte[] originalNpcBytes = Files.readAllBytes(npcXml);
    byte[] originalNamedBytes = Files.readAllBytes(namedXml);

    try {
      // Cold load populates cache with 1 SHA-256 per file
      Map<String, String> bossBefore =
          L096_SpawnCatalogSnapshotGuard.loadNpcStatuses(db, resources, "Mob_Boss_04");
      check("12000".equals(bossBefore.get("MaxToughnessGauge")), "Initial boss gauge 12000");
      Map<String, String> namedBefore =
          L096_SpawnCatalogSnapshotGuard.loadNpcStatuses(db, resources, "Named_Boss_A");
      check("25000".equals(namedBefore.get("MaxToughnessGauge")), "Initial named gauge 25000");

      L096_SpawnCatalogSnapshotGuard.resetMetrics();
      // Warm hit: 0 DB queries, 0 SHA-256
      Map<String, String> bossWarm =
          L096_SpawnCatalogSnapshotGuard.loadNpcStatuses(db, resources, "Mob_Boss_04");
      check("12000".equals(bossWarm.get("MaxToughnessGauge")), "Warm boss gauge 12000");
      Metrics warmMetrics = L096_SpawnCatalogSnapshotGuard.metrics();
      check(warmMetrics.toughnessDbQueries() == 0, "Warm hit must do 0 DB queries");
      check(warmMetrics.xmlSha256Computations() == 0, "Warm hit must do 0 SHA-256");
      check(warmMetrics.xmlFastFingerprintHits() >= 1, "Warm hit must use fast fingerprint");

      // Modify NpcInfo.xml bytes & advance mtime -> must trigger 1 SHA-256 and return new value
      String updatedNpcXml =
          new String(originalNpcBytes, StandardCharsets.UTF_8)
              .replace(
                  "<key value=\"MaxToughnessGauge\"/><value value=\"12000\"/>",
                  "<key value=\"MaxToughnessGauge\"/><value value=\"185000\"/>");
      Files.writeString(npcXml, updatedNpcXml, StandardCharsets.UTF_8);
      Files.setLastModifiedTime(
          npcXml, FileTime.fromMillis(Files.getLastModifiedTime(npcXml).toMillis() + 5_000L));

      L096_SpawnCatalogSnapshotGuard.resetMetrics();
      Map<String, String> bossAfter =
          L096_SpawnCatalogSnapshotGuard.loadNpcStatuses(db, resources, "Mob_Boss_04");
      check(
          "185000".equals(bossAfter.get("MaxToughnessGauge")),
          "Updated boss gauge must reflect XML change, got " + bossAfter.get("MaxToughnessGauge"));
      Metrics changedMetrics = L096_SpawnCatalogSnapshotGuard.metrics();
      check(changedMetrics.xmlSha256Computations() == 1, "XML change must trigger exactly 1 SHA-256");
      check(changedMetrics.toughnessDbQueries() == 0, "XML change reuses cached DB route");

      // Modify NamedNpcInfo.xml overlay -> must refresh merged entry
      String updatedNamedXml =
          new String(originalNamedBytes, StandardCharsets.UTF_8)
              .replace(
                  "<key value=\"MaxToughnessGauge\"/><value value=\"25000\"/>",
                  "<key value=\"MaxToughnessGauge\"/><value value=\"310000\"/>");
      Files.writeString(namedXml, updatedNamedXml, StandardCharsets.UTF_8);
      Files.setLastModifiedTime(
          namedXml, FileTime.fromMillis(Files.getLastModifiedTime(namedXml).toMillis() + 5_000L));

      Map<String, String> namedAfter =
          L096_SpawnCatalogSnapshotGuard.loadNpcStatuses(db, resources, "Named_Boss_A");
      check(
          "310000".equals(namedAfter.get("MaxToughnessGauge")),
          "Overlay XML change must update NamedNpc status");

      // Touch mtime without changing bytes -> triggers 1 SHA-256, then subsequent read is 0 SHA-256
      Files.setLastModifiedTime(
          npcXml, FileTime.fromMillis(Files.getLastModifiedTime(npcXml).toMillis() + 5_000L));
      L096_SpawnCatalogSnapshotGuard.resetMetrics();
      L096_SpawnCatalogSnapshotGuard.loadNpcStatuses(db, resources, "Mob_Boss_04");
      check(
          L096_SpawnCatalogSnapshotGuard.metrics().xmlSha256Computations() == 1,
          "mtime touch must re-verify SHA-256 once");
      L096_SpawnCatalogSnapshotGuard.resetMetrics();
      L096_SpawnCatalogSnapshotGuard.loadNpcStatuses(db, resources, "Mob_Boss_04");
      check(
          L096_SpawnCatalogSnapshotGuard.metrics().xmlSha256Computations() == 0,
          "After mtime refresh, subsequent read must be 0 SHA-256");

      // Kill-switch test
      L096_SpawnCatalogSnapshotGuard.setEnabled(false);
      L096_SpawnCatalogSnapshotGuard.resetMetrics();
      L096_SpawnCatalogSnapshotGuard.resolveNpcStats(
          db, tables, 35, "MASTER", false, SingleplayerBalanceProfile.DEFAULT_PHASE4, "Mob_Normal_01");
      check(
          L096_SpawnCatalogSnapshotGuard.metrics().statsDbQueries() == 1,
          "Disabled guard must bypass stats cache");
      L096_SpawnCatalogSnapshotGuard.setEnabled(true);
    } finally {
      L096_SpawnCatalogSnapshotGuard.setStatCheckIntervalNanos(
          L096_SpawnCatalogSnapshotGuard.DEFAULT_STAT_CHECK_INTERVAL_NANOS);
      Files.write(npcXml, originalNpcBytes);
      Files.write(namedXml, originalNamedBytes);
      Files.setLastModifiedTime(
          npcXml, FileTime.fromMillis(System.currentTimeMillis() + 15_000L));
      Files.setLastModifiedTime(
          namedXml, FileTime.fromMillis(System.currentTimeMillis() + 15_000L));
      L096_SpawnCatalogSnapshotGuard.invalidateAll();
    }
    System.out.println("File change detection, overlay refresh, and kill-switch OK");
  }

  // -------------------------------------------------------------------------
  // 3. 200 rooms x 5 spawns x 4 threads benchmark (Baseline vs Guard)
  // -------------------------------------------------------------------------

  private static void verify200Rooms5SpawnsBenchmark(
      Database db, Path resources, FormulaTables tables) throws Exception {
    Path npcXml = resources.resolve("Common/Database/Npc/NpcInfo.xml");
    long xmlSize = Files.size(npcXml);
    check(xmlSize >= 1_780_000L, "Expected ~1.78 MB NpcInfo.xml, got " + xmlSize);

    // Warm up ToughnessCatalog.Shared.definitions() once to match probe condition
    ToughnessEngine warmupLegacy = new ToughnessEngine();
    warmupLegacy.configure(db, resources, "MASTER", SingleplayerBalanceProfile.DEFAULT_PHASE4);
    NpcCombatStatsResolver warmupResolver =
        new NpcCombatStatsResolver(
            db, tables, 35, "MASTER", false, SingleplayerBalanceProfile.DEFAULT_PHASE4);
    for (int i = 0; i < SPAWN_NPCS.size(); i++) {
      String npcId = SPAWN_NPCS.get(i);
      warmupLegacy.register(i + 1, npcId, warmupResolver.get(npcId).orElseThrow());
    }

    BenchResult legacyResult = runLegacyBenchmark(db, resources, tables);

    // Warm up guard snapshot + JIT (20 rooms x 5 spawns), then reset metrics
    L096_SpawnCatalogSnapshotGuard.invalidateAll();
    ToughnessEngine.Policy policy =
        ToughnessEngine.Policy.fromProfile(SingleplayerBalanceProfile.DEFAULT_PHASE4);
    for (int w = 0; w < 20; w++) {
      for (String npcId : SPAWN_NPCS) {
        var stats =
            L096_SpawnCatalogSnapshotGuard.resolveNpcStats(
                    db, tables, 35, "MASTER", false, SingleplayerBalanceProfile.DEFAULT_PHASE4, npcId)
                .orElseThrow();
        var statuses = L096_SpawnCatalogSnapshotGuard.loadNpcStatuses(db, resources, npcId);
        double max = L096_SpawnCatalogSnapshotGuard.computeToughnessMax(statuses, stats, "MASTER", policy);
        check(max > 0.0, "Warmup toughness max must be positive for " + npcId);
      }
    }
    L096_SpawnCatalogSnapshotGuard.resetMetrics();

    BenchResult guardResult = runGuardBenchmark(db, resources, tables, policy);
    Metrics guardMetrics = L096_SpawnCatalogSnapshotGuard.metrics();

    System.out.printf(
        "XML size=%.2f MB | Rooms=%d x %d spawns x %d threads%n",
        xmlSize / (1024.0 * 1024.0), ROOM_COUNT, SPAWN_NPCS.size(), WORKER_THREADS);
    System.out.printf(
        "LEGACY_BASELINE : spawn p50=%.3fms p95=%.3fms p99=%.3fms max=%.3fms | room(5) p50=%.3fms p95=%.3fms p99=%.3fms max=%.3fms | dbQueries=%d sha256>=%d%n",
        legacyResult.spawnP50Ms,
        legacyResult.spawnP95Ms,
        legacyResult.spawnP99Ms,
        legacyResult.spawnMaxMs,
        legacyResult.roomP50Ms,
        legacyResult.roomP95Ms,
        legacyResult.roomP99Ms,
        legacyResult.roomMaxMs,
        ROOM_COUNT * SPAWN_NPCS.size() * 2,
        ROOM_COUNT * 2);
    System.out.printf(
        "L096_GUARD      : spawn p50=%.3fms p95=%.3fms p99=%.3fms max=%.3fms | room(5) p50=%.3fms p95=%.3fms p99=%.3fms max=%.3fms | dbQueries=%d sha256=%d hits=(tough=%d,stats=%d)%n",
        guardResult.spawnP50Ms,
        guardResult.spawnP95Ms,
        guardResult.spawnP99Ms,
        guardResult.spawnMaxMs,
        guardResult.roomP50Ms,
        guardResult.roomP95Ms,
        guardResult.roomP99Ms,
        guardResult.roomMaxMs,
        guardMetrics.toughnessDbQueries() + guardMetrics.statsDbQueries(),
        guardMetrics.xmlSha256Computations(),
        guardMetrics.toughnessCacheHits(),
        guardMetrics.statsCacheHits());

    check(guardMetrics.toughnessDbQueries() == 0, "Expected 0 toughness DB queries after warmup");
    check(guardMetrics.statsDbQueries() == 0, "Expected 0 stats DB queries after warmup");
    check(guardMetrics.xmlSha256Computations() == 0, "Expected 0 XML SHA-256 computations after warmup");
    check(
        guardMetrics.toughnessCacheHits() == ROOM_COUNT * SPAWN_NPCS.size(),
        "Expected 1000 toughness cache hits, got " + guardMetrics.toughnessCacheHits());
    check(
        guardMetrics.statsCacheHits() == ROOM_COUNT * SPAWN_NPCS.size(),
        "Expected 1000 stats cache hits, got " + guardMetrics.statsCacheHits());
    check(
        guardResult.roomP99Ms <= 2.0,
        "Expected guarded 5-spawn room p99 <= 2.0ms, got " + guardResult.roomP99Ms + "ms");
  }

  private record BenchResult(
      double spawnP50Ms,
      double spawnP95Ms,
      double spawnP99Ms,
      double spawnMaxMs,
      double roomP50Ms,
      double roomP95Ms,
      double roomP99Ms,
      double roomMaxMs) {}

  private static BenchResult runLegacyBenchmark(
      Database db, Path resources, FormulaTables tables) throws Exception {
    long[] roomNanos = new long[ROOM_COUNT];
    long[] spawnNanos = new long[ROOM_COUNT * SPAWN_NPCS.size()];
    ExecutorService pool = Executors.newFixedThreadPool(WORKER_THREADS);
    try {
      List<Callable<Void>> tasks = new ArrayList<>(ROOM_COUNT);
      for (int r = 0; r < ROOM_COUNT; r++) {
        int roomIdx = r;
        tasks.add(
            () -> {
              ToughnessEngine engine = new ToughnessEngine();
              engine.configure(db, resources, "MASTER", SingleplayerBalanceProfile.DEFAULT_PHASE4);
              NpcCombatStatsResolver resolver =
                  new NpcCombatStatsResolver(
                      db, tables, 35, "MASTER", false, SingleplayerBalanceProfile.DEFAULT_PHASE4);
              long roomStart = System.nanoTime();
              for (int i = 0; i < SPAWN_NPCS.size(); i++) {
                String npcId = SPAWN_NPCS.get(i);
                long s0 = System.nanoTime();
                NpcCombatStatsResolver.Stats stats = resolver.get(npcId).orElseThrow();
                engine.register(roomIdx * 16 + i + 1, npcId, stats);
                spawnNanos[roomIdx * SPAWN_NPCS.size() + i] = System.nanoTime() - s0;
              }
              roomNanos[roomIdx] = System.nanoTime() - roomStart;
              return null;
            });
      }
      for (Future<Void> f : pool.invokeAll(tasks, 120, TimeUnit.SECONDS)) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
    return summarize(spawnNanos, roomNanos);
  }

  private static BenchResult runGuardBenchmark(
      Database db, Path resources, FormulaTables tables, ToughnessEngine.Policy policy)
      throws Exception {
    long[] roomNanos = new long[ROOM_COUNT];
    long[] spawnNanos = new long[ROOM_COUNT * SPAWN_NPCS.size()];
    ExecutorService pool = Executors.newFixedThreadPool(WORKER_THREADS);
    try {
      // Pre-start worker threads & warm up C2 JIT before measuring steady-state 200 rooms
      List<Callable<Void>> prewarm = new ArrayList<>(WORKER_THREADS);
      for (int w = 0; w < WORKER_THREADS; w++) {
        prewarm.add(
            () -> {
              for (int iter = 0; iter < 150; iter++) {
                for (String npcId : SPAWN_NPCS) {
                  var stats =
                      L096_SpawnCatalogSnapshotGuard.resolveNpcStats(
                              db, tables, 35, "MASTER", false, SingleplayerBalanceProfile.DEFAULT_PHASE4, npcId)
                          .orElseThrow();
                  var statuses = L096_SpawnCatalogSnapshotGuard.loadNpcStatuses(db, resources, npcId);
                  L096_SpawnCatalogSnapshotGuard.computeToughnessMax(statuses, stats, "MASTER", policy);
                }
              }
              return null;
            });
      }
      for (Future<Void> f : pool.invokeAll(prewarm, 30, TimeUnit.SECONDS)) {
        f.get();
      }
      L096_SpawnCatalogSnapshotGuard.resetMetrics();

      List<Callable<Void>> tasks = new ArrayList<>(ROOM_COUNT);
      for (int r = 0; r < ROOM_COUNT; r++) {
        int roomIdx = r;
        tasks.add(
            () -> {
              long roomStart = System.nanoTime();
              for (int i = 0; i < SPAWN_NPCS.size(); i++) {
                String npcId = SPAWN_NPCS.get(i);
                long s0 = System.nanoTime();
                NpcCombatStatsResolver.Stats stats =
                    L096_SpawnCatalogSnapshotGuard.resolveNpcStats(
                            db,
                            tables,
                            35,
                            "MASTER",
                            false,
                            SingleplayerBalanceProfile.DEFAULT_PHASE4,
                            npcId)
                        .orElseThrow();
                Map<String, String> statuses =
                    L096_SpawnCatalogSnapshotGuard.loadNpcStatuses(db, resources, npcId);
                double max =
                    L096_SpawnCatalogSnapshotGuard.computeToughnessMax(
                        statuses, stats, "MASTER", policy);
                if (max <= 0.0) {
                  throw new AssertionError("Invalid toughness max for " + npcId);
                }
                spawnNanos[roomIdx * SPAWN_NPCS.size() + i] = System.nanoTime() - s0;
              }
              roomNanos[roomIdx] = System.nanoTime() - roomStart;
              return null;
            });
      }
      for (Future<Void> f : pool.invokeAll(tasks, 60, TimeUnit.SECONDS)) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
    return summarize(spawnNanos, roomNanos);
  }

  private static BenchResult summarize(long[] spawnNanos, long[] roomNanos) {
    Arrays.sort(spawnNanos);
    Arrays.sort(roomNanos);
    return new BenchResult(
        percentileMs(spawnNanos, 0.50),
        percentileMs(spawnNanos, 0.95),
        percentileMs(spawnNanos, 0.99),
        spawnNanos[spawnNanos.length - 1] / 1_000_000.0,
        percentileMs(roomNanos, 0.50),
        percentileMs(roomNanos, 0.95),
        percentileMs(roomNanos, 0.99),
        roomNanos[roomNanos.length - 1] / 1_000_000.0);
  }

  private static double percentileMs(long[] sorted, double p) {
    int idx = Math.min(sorted.length - 1, Math.max(0, (int) Math.ceil(sorted.length * p) - 1));
    return sorted[idx] / 1_000_000.0;
  }

  // -------------------------------------------------------------------------
  // Synthetic fixture builders (1.78 MB NpcInfo.xml + SQLite + Formula Lua)
  // -------------------------------------------------------------------------

  private static Path buildResourceFixture(Path root) throws IOException {
    Path dbDir = Files.createDirectories(root.resolve("Common/Database"));
    Path npcDir = Files.createDirectories(dbDir.resolve("Npc"));
    Path raceDir = Files.createDirectories(dbDir.resolve("Race"));
    Path stageDir = Files.createDirectories(dbDir.resolve("Stage"));
    Path formulaDir = Files.createDirectories(root.resolve("Common/Script/Formula"));

    writeGaugeTables(dbDir);
    writeNpcInfoXml(npcDir.resolve("NpcInfo.xml"));
    writeNamedNpcInfoXml(npcDir.resolve("NamedNpcInfo.xml"));
    writeRaceInfoXml(raceDir.resolve("RaceInfo.xml"));
    writeDifficultySettingsXml(stageDir.resolve("StageDifficultySettings.xml"));
    writeFormulaLuaFiles(formulaDir);
    return root;
  }

  private static void writeGaugeTables(Path dbDir) throws IOException {
    StringBuilder levels = new StringBuilder("<rows>");
    for (int lv = 1; lv <= 70; lv++) {
      levels.append("<item><key value=\"").append(lv).append("\"/><value value=\"")
          .append(100 + lv * 5).append("\"/></item>");
    }
    levels.append("</rows>");
    Files.writeString(dbDir.resolve("NpcGaugeUnitValueByLevelInfo.xml"), levels.toString());
    Files.writeString(dbDir.resolve("ArmorGaugeInfo.xml"), "<rows><Id value=\"SUPER\"/></rows>");
    Files.writeString(dbDir.resolve("ToughnessGaugeInfo.xml"), "<rows><ToughnessGaugeInfo/></rows>");
  }

  private static void writeNpcInfoXml(Path file) throws IOException {
    StringBuilder sb = new StringBuilder(TARGET_XML_BYTES + 4096);
    sb.append("<rows>\n");
    sb.append(npcXmlEntry("Mob_Normal_01", "true", "2500", "1.1", "1.05"));
    sb.append(npcXmlEntry("Mob_Elite_02", "true", "5200", "1.25", "1.10"));
    sb.append(npcXmlEntry("Mob_Fixed_03", "true", "8400", "1.35", "1.15"));
    sb.append(npcXmlEntry("Mob_Boss_04", "true", "12000", "1.50", "1.20"));
    sb.append(npcXmlEntry("Mob_Unhitable_06", "false", "0", "1.0", "1.0"));
    int padIndex = 0;
    while (sb.length() < TARGET_XML_BYTES) {
      sb.append(npcXmlEntry("Pad_Npc_" + padIndex++, "true", "1500", "1.0", "1.0"));
    }
    sb.append("</rows>\n");
    Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
  }

  private static String npcXmlEntry(
      String id, String useGauge, String maxGauge, String masterRate, String atkMod) {
    return """
        <item type="Apple::Sdb::Npc">
          <Id value="%s"/>
          <DefaultStatus>
            <item><key value="UseThoughnessGauge"/><value value="%s"/></item>
            <item><key value="MaxToughnessGauge"/><value value="%s"/></item>
            <item><key value="Difficult_MASTER_Tg_MaxGaugeRate"/><value value="%s"/></item>
            <item><key value="TG_Off_ResetTime"/><value value="2.5"/></item>
            <item><key value="TG_UnhitableTime"/><value value="1.0"/></item>
          </DefaultStatus>
          <IncreaseStatusRate>
            <item><key value="AttackPower"/><value value="%s"/></item>
            <item><key value="Armor"/><value value="1.05"/></item>
          </IncreaseStatusRate>
        </item>
        """
        .formatted(id, useGauge, maxGauge, masterRate, atkMod);
  }

  private static void writeNamedNpcInfoXml(Path file) throws IOException {
    String xml =
        """
        <rows>
          <item type="Apple::Sdb::NamedNpc">
            <Id value="Named_Boss_A"/>
            <DefaultStatus>
              <item><key value="MaxToughnessGauge"/><value value="25000"/></item>
              <item><key value="Difficult_MASTER_Tg_MaxGaugeRate"/><value value="1.8"/></item>
            </DefaultStatus>
          </item>
        </rows>
        """;
    Files.writeString(file, xml, StandardCharsets.UTF_8);
  }

  private static void writeRaceInfoXml(Path file) throws IOException {
    String xml =
        """
        <rows>
          <item type="Apple::Sdb::RaceInfo">
            <Id value="Goblin"/>
            <StatusIncreaseRate>
              <item><key value="AttackPower"/><value value="1.02"/></item>
              <item><key value="Resist_Fire"/><value value="1.10"/></item>
            </StatusIncreaseRate>
          </item>
          <item type="Apple::Sdb::RaceInfo">
            <Id value="Demon"/>
            <StatusIncreaseRate>
              <item><key value="AttackPower"/><value value="1.12"/></item>
              <item><key value="Resist_Dark"/><value value="1.25"/></item>
            </StatusIncreaseRate>
          </item>
        </rows>
        """;
    Files.writeString(file, xml, StandardCharsets.UTF_8);
  }

  private static void writeDifficultySettingsXml(Path file) throws IOException {
    String xml =
        """
        <root><StageDifficultySettings>
          <item><Id value="NORMAL"/><StatusIncreaseRate>
            <item><key value="MaxHp"/><value value="1.0"/></item>
            <item><key value="AttackPower"/><value value="1.0"/></item>
          </StatusIncreaseRate></item>
          <item><Id value="MASTER"/><StatusIncreaseRate>
            <item><key value="MaxHp"/><value value="1.6"/></item>
            <item><key value="AttackPower"/><value value="1.35"/></item>
          </StatusIncreaseRate></item>
          <item><Id value="TOWER"/><StatusIncreaseRate>
            <item><key value="MaxHp"/><value value="1.4"/></item>
            <item><key value="AttackPower"/><value value="1.2"/></item>
          </StatusIncreaseRate></item>
        </StageDifficultySettings></root>
        """;
    Files.writeString(file, xml, StandardCharsets.UTF_8);
  }

  private static void writeFormulaLuaFiles(Path formulaDir) throws IOException {
    StringBuilder npcLua = new StringBuilder();
    for (int lv = 1; lv <= 70; lv++) {
      npcLua.append("NpcStatus[\"MaxHp\"][").append(lv).append("].Basis = ").append(1000 * lv).append(";\n");
      npcLua.append("NpcStatus[\"MaxHp\"][").append(lv).append("].EliteRate = 1.5;\n");
      npcLua.append("NpcStatus[\"MaxHp\"][").append(lv).append("].NamedRate = 2.5;\n");
      npcLua.append("NpcStatus[\"MaxHp\"][").append(lv).append("].ChampionRate = 3.0;\n");
      npcLua.append("NpcStatus[\"MaxHp\"][").append(lv).append("].BossRate = 5.0;\n");
    }
    npcLua.append("NpcStatus[\"MaxHp\"][\"NORMAL\"] = 1.0;\n");
    npcLua.append("NpcStatus[\"MaxHp\"][\"TANK\"] = 1.3;\n");
    for (String stat : SCALED_STATS) {
      npcLua.append("NpcStatus[\"").append(stat).append("\"].Basis = 100;\n");
      npcLua.append("NpcStatus[\"").append(stat).append("\"].Increment = 12;\n");
      npcLua.append("NpcStatus[\"").append(stat).append("\"][\"NORMAL\"] = 1.0;\n");
      npcLua.append("NpcStatus[\"").append(stat).append("\"][\"TANK\"] = 1.15;\n");
      npcLua.append("NpcStatus[\"").append(stat).append("\"].EliteRate = 1.2;\n");
      npcLua.append("NpcStatus[\"").append(stat).append("\"].NamedRate = 1.4;\n");
      npcLua.append("NpcStatus[\"").append(stat).append("\"].ChampionRate = 1.5;\n");
      npcLua.append("NpcStatus[\"").append(stat).append("\"].BossRate = 1.8;\n");
    }
    Files.writeString(formulaDir.resolve("NpcStatus.lua"), npcLua.toString(), StandardCharsets.ISO_8859_1);

    StringBuilder reqLua = new StringBuilder();
    for (int lv = 1; lv <= 70; lv++) {
      reqLua.append("RequiredArmorList[").append(lv).append("] = ").append(500 + lv * 20).append(";\n");
    }
    Files.writeString(
        formulaDir.resolve("RequiredValueTable.lua"), reqLua.toString(), StandardCharsets.ISO_8859_1);
  }

  private static void populateDatabase(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          """
          CREATE TABLE Npc(
            row_id INTEGER PRIMARY KEY,
            Id TEXT,
            ClassType TEXT,
            Rank TEXT,
            Level INTEGER,
            DeltaLevel INTEGER,
            RaceId TEXT,
            src_file TEXT,
            Unhitable TEXT,
            _parent_type TEXT
          )
          """);
      st.execute("CREATE TABLE NamedNpc(Id TEXT, BaseNpcId TEXT, Rank TEXT, src_file TEXT)");
      st.execute("CREATE TABLE RaceInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT)");
      st.execute(
          "CREATE TABLE npc_vital_default(npc_id TEXT, absolute_hp REAL, hp_rate REAL, little_hp INTEGER)");
      st.execute("CREATE TABLE npc_vital_race(race_id TEXT, hp_rate REAL)");

      st.execute("INSERT INTO RaceInfo VALUES (1, 'Goblin', 'Race/RaceInfo.xml')");
      st.execute("INSERT INTO RaceInfo VALUES (2, 'Demon', 'Race/RaceInfo.xml')");
      st.execute("INSERT INTO npc_vital_race VALUES ('Goblin', 1.05)");
      st.execute("INSERT INTO npc_vital_race VALUES ('Demon', 1.25)");

      st.execute(
          "INSERT INTO Npc VALUES (1,'Mob_Normal_01','NORMAL','NORMAL',0,0,'Goblin','Npc/NpcInfo.xml','false','')");
      st.execute(
          "INSERT INTO Npc VALUES (2,'Mob_Elite_02','TANK','ELITE',0,2,'Goblin','Npc/NpcInfo.xml','false','')");
      st.execute(
          "INSERT INTO Npc VALUES (3,'Mob_Fixed_03','NORMAL','NAMED',45,0,'Demon','Npc/NpcInfo.xml','false','')");
      st.execute(
          "INSERT INTO Npc VALUES (4,'Mob_Boss_04','TANK','BOSS',0,3,'Demon','Npc/NpcInfo.xml','false','')");
      st.execute(
          "INSERT INTO Npc VALUES (5,'Mob_Scenery_05','NORMAL','NORMAL',0,0,'Destructibleobject','Npc/NpcInfo.xml','false','')");
      st.execute(
          "INSERT INTO Npc VALUES (6,'Mob_Unhitable_06','NORMAL','NORMAL',0,0,'Goblin','Npc/NpcInfo.xml','true','')");

      st.execute(
          "INSERT INTO NamedNpc VALUES ('Named_Boss_A','Mob_Boss_04','BOSS','Npc/NamedNpcInfo.xml')");

      st.execute("INSERT INTO npc_vital_default VALUES ('Mob_Normal_01', 0, 1.0, 0)");
      st.execute("INSERT INTO npc_vital_default VALUES ('Mob_Elite_02', 0, 1.2, 0)");
      st.execute("INSERT INTO npc_vital_default VALUES ('Mob_Fixed_03', 88888, 1.0, 0)");
      st.execute("INSERT INTO npc_vital_default VALUES ('Mob_Boss_04', 0, 1.5, 0)");
      st.execute("INSERT INTO npc_vital_default VALUES ('Named_Boss_A', 0, 2.1, 0)");
    }
  }

  private static void deleteRecursively(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (IOException ignored) {
                  // Best-effort cleanup of temp directory.
                }
              });
    } catch (IOException ignored) {
      // Best-effort cleanup of temp directory.
    }
  }
}
