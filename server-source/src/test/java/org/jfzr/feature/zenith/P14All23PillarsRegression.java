/* 【模块职责】全 23 座圣柱服务端集成回归测试，覆盖 ZenithPillarHub 与全部核心玩法、数学及实时目录。
 * 【上游入口与下游输出】独立 main() 入口，读取本地只读 Resource 并使用临时隔离 SQLite 库校验全部断言。
 * 【线程模型与不变量】单测试进程隔离运行，绝不写入线上 jfzr.db 或修改原版 XML 资源。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增圣柱服务后必须在此补齐正反例断言并保持全绿。
 */

package org.jfzr.feature.zenith;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.world.zenithboss.WorldBossCatalog;

public final class P14All23PillarsRegression {
  public static void main(String[] args) throws Exception {
    if (args.length == 3 && "--effect-index".equals(args[0])) {
      verifyEffectCatalog(java.nio.file.Path.of(args[1]), java.nio.file.Path.of(args[2]));
      return;
    }
    if (args.length == 3 && "--effect-bindings".equals(args[0])) {
      exportEffectBindings(Path.of(args[1]), Path.of(args[2]));
      return;
    }
    Path resourceRoot = Path.of(args.length > 0 ? args[0] : "E:/疾风之刃/Resource");
    ZenithPillarHub hub = ZenithPillarHub.create(resourceRoot);
    try {
      verifyHubAndExploration(hub);
      verifyAoiAndWorldBoss(hub, resourceRoot);
      verifyEndlessRiftAndWeather(hub);
      verifyBuildcraftDojoBlackboxStyle(hub);
      System.out.println("ALL_23_PILLARS_SERVER_REGRESSION_PASSED");
    } finally {
      hub.detachIfActive();
    }
  }

  private static void verifyHubAndExploration(ZenithPillarHub hub) {
    List<Map<String, Object>> rows = ZenithPillarHub.activeStatusRows();
    assertTrue(rows.size() == 23, "Expected 23 pillar status rows, got " + rows.size());
    assertTrue(hub.explorationCatalog() != null, "ExplorationEffectCatalog should initialize");
    assertTrue(hub.explorationCatalog().summary().scannedStages() > 0, "Should scan real Stage XMLs");
    assertTrue(hub.crossLevel() != null && hub.bossAvatar() != null && hub.returneeWishlist() != null,
        "Pillar XXI real XML engines must be loaded");
    System.out.println("[PASS] Pillar I/II/XXI Hub & Exploration: stages="
        + hub.explorationCatalog().summary().scannedStages()
        + " effects=" + hub.explorationCatalog().summary().indexedEffects()
        + " missing=" + hub.explorationCatalog().summary().missingRefs());
  }

  private static void verifyAoiAndWorldBoss(ZenithPillarHub hub, Path resourceRoot) throws Exception {
    for (long i = 1; i <= 100; i++) {
      hub.aoiGrid().put(i, "town", "channel-1", (i % 10) * 8.0, (i / 10) * 8.0);
    }
    List<Long> near = hub.aoiGrid().nearby(1L);
    assertTrue(!near.isEmpty() && near.size() < 100, "SpatialAoiGrid must bound 100-player visibility");
    WorldBossCatalog wb = WorldBossCatalog.load(resourceRoot).orElseThrow();
    assertTrue(!wb.encounters().isEmpty(), "WorldBossCatalog must load real CN encounters");
    System.out.println("[PASS] Pillar X/XIV AOI & WorldBoss: nearby=" + near.size()
        + " encounters=" + wb.encounters().size());
  }

  private static void verifyEndlessRiftAndWeather(ZenithPillarHub hub) {
    var s1 = hub.endlessRift().startRun(9001L, 20261221L);
    assertTrue(s1.floor() == 1 && s1.doorMasks().length == 36, "Rift floor 1 topology must have 36 cells");
    int openDir = Integer.numberOfTrailingZeros(s1.doorMasks()[0] & 0x0F);
    var moved = hub.endlessRift().moveDirection(9001L, openDir);
    assertTrue(moved.currentCell() != 0, "Should move through open WFC door");
    var floor2 = hub.endlessRift().observePlayerDodgeAndAdvance(9001L, 2, true);
    assertTrue(floor2.floor() == 2 && floor2.bossEntropy() >= 0.9, "Floor should advance with entropy >= 0.9");
    var atmo = hub.townWeather().sampleAt(1766280000000L);
    assertTrue(atmo.gameHour() >= 0.0 && atmo.gameHour() < 24.0
        && atmo.surfaceWetness() >= 0.0 && atmo.surfaceWetness() <= 1.0, "Town atmosphere bounds valid");
    double lean = hub.altSquad().computeMountLeanRadians(12.0, 0.06, 9.80665);
    assertTrue(lean > 0.3 && lean <= Math.toRadians(38.0), "Mount lean banking physics valid");
    System.out.println("[PASS] Pillar XII/XV/XVI Rift+Weather+MountLean: floor=" + floor2.floor()
        + " weather=" + atmo.weather() + " leanDeg=" + Math.round(Math.toDegrees(lean)));
  }

  private static void verifyBuildcraftDojoBlackboxStyle(ZenithPillarHub hub) {
    var baseDims = Map.of(
        BuildcraftSynergyService.Dimension.EQUIPMENT,
        new BuildcraftSynergyService.StatDelta(5000, 0.25, 0.5, 40000),
        BuildcraftSynergyService.Dimension.ENHANCE, new BuildcraftSynergyService.StatDelta(2200, 0.10, 0.2, 8000),
        BuildcraftSynergyService.Dimension.TRANSMOG_OKLAB_DYE,
        new BuildcraftSynergyService.StatDelta(999999, 1.0, 9.0, 999999));
    var dyeA = new BuildcraftSynergyService.AppearanceSpec("skin_a",
        new BuildcraftSynergyService.OklabDye(0.65, 0.12, -0.08),
        new BuildcraftSynergyService.OklabDye(0.85, -0.05, 0.14));
    var snap = hub.buildcraft().evaluate(baseDims, dyeA);
    assertTrue(snap.totalAttackPower() == 7200.0 && snap.appearanceDecoupled() && snap.dyeGamutValid(),
        "Transmog & Oklab dye must NEVER mutate combat stats");

    var blocked = hub.dojoQol().evaluateAntiSalvage(
        new DojoAndQolService.GearItemDescriptor(77L, 5, 13, Set.of("BOSS_DAMAGE"), false));
    var safe = hub.dojoQol().evaluateAntiSalvage(
        new DojoAndQolService.GearItemDescriptor(78L, 2, 0, Set.of(), false));
    assertTrue(blocked.blocked() && !safe.blocked(), "Anti-salvage must lock mythic/+13 and allow common");
    hub.dojoQol().savePreset(9001L, 0, "RaidBurst", List.of(101L, 102L), List.of(1, 2, 3));
    assertTrue("RaidBurst".equals(hub.dojoQol().swapPreset(9001L, 0).name()), "Preset swap must match");
    var restart = hub.dojoQol().issueZeroReloadRestart("Stage_01", System.nanoTime() - 50_000L);
    var dojo = hub.dojoQol().aggregateDojo(List.of(12000L, 18000L, 30000L), 2, 2.0);
    assertTrue(restart.resetLatencyMicros() >= 1 && dojo.dps() == 30000.0, "Dojo DPS & restart valid");

    for (long t = 1; t <= 10; t++) {
      var frame = new TimeTravelBlackboxService.TickFrame(
          t, t * 0.5, 0.0, 1000, 5000 - (int) t * 50, (int) t, t * 31);
      hub.blackbox().record("duel-1", frame);
    }
    var fork = hub.blackbox().forkCounterfactual("duel-1", "duel-branch", 5L);
    var rewound = hub.blackbox().rewind("duel-1", 4L);
    assertTrue(fork.frames().size() == 5 && rewound.tick() == 4L, "Blackbox rewind & counterfactual fork valid");

    var spam = hub.styleDirector().evaluateStyle(List.of(10, 10, 10, 10, 10), 0, 0, 0);
    var rich = hub.styleDirector().evaluateStyle(List.of(10, 11, 12, 13, 14, 15, 16, 17), 2, 2, 1);
    assertTrue(spam.shannonEntropyBits() == 0.0 && rich.rank() == StyleDirectorEngine.StyleRank.SSS,
        "Shannon entropy must punish spam and reward diverse SSS combos");
    var cone = new StyleDirectorEngine.TelegraphHazard(
        StyleDirectorEngine.SdfShape.CONE, 0, 0, 1, 0, 10.0, 0.0, Math.toRadians(30.0));
    assertTrue(hub.styleDirector().evaluateSdfDistance(cone, 5.0, 0.0) < 0.0
        && hub.styleDirector().evaluateSdfDistance(cone, 0.0, 8.0) > 0.0, "SDF cone hazard sign valid");
    System.out.println("[PASS] Pillar XVII/XVIII/XX/XXII Buildcraft+Dojo+Blackbox+Style+SDF: rank=" + rich.rank());
  }

  private static void assertTrue(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError(msg);
    }
  }
  private static void verifyEffectCatalog(Path realRoot, Path scratch) throws Exception {
    var fixture = java.nio.file.Files.createTempDirectory(scratch, "owned-visual-paths-");
    var effects = java.nio.file.Files.createDirectories(fixture.resolve("AppleMain/Effect"));
    var stages = java.nio.file.Files.createDirectories(fixture.resolve("Common/Database/Stage"));
    java.nio.file.Files.writeString(effects.resolve("Present.effectInfo"), "owned");
    java.nio.file.Files.writeString(stages.resolve("quiet.xml"), "<stage value='0.025'/>");
    java.nio.file.Files.writeString(stages.resolve("effects.xml"), """
        <stage first="fx/Present.EFFECTINFO" second="fx/Missing.EfFeCtInFo"
            third="fx/Other.effectInfo" repeated="fx/Missing.EfFeCtInFo" short="fx/Miss.effect"/>
        """);
    var sample = ExplorationEffectCatalogService.scan(fixture);
    var view = sample.summary();
    var names = view.bindings().stream().map(ExplorationEffectCatalogService.FallbackBinding::missingRef).toList();
    if (view.scannedStages() != 2 || view.indexedEffects() != 1
        || !names.equals(java.util.List.of("fx/Missing.EfFeCtInFo", "fx/Other.effectInfo"))
        || !sample.resolveEffectOrFallback("fx/Present.EFFECTINFO").equals("fx/Present.EFFECTINFO")) {
      throw new AssertionError("Effect paths, order, mixed case, source count or duplicate handling changed");
    }
    verifyWideEffectReferences(fixture, stages.resolve("effects.xml"));
    var allocator = java.lang.management.ManagementFactory.getPlatformMXBean(
        com.sun.management.ThreadMXBean.class);
    long allocationBefore = allocator == null ? -1 : allocator.getCurrentThreadAllocatedBytes();
    long begin = System.nanoTime();
    var real = ExplorationEffectCatalogService.scan(realRoot).summary();
    long elapsed = System.nanoTime() - begin;
    if (allocationBefore >= 0) {
      long allocated = allocator.getCurrentThreadAllocatedBytes() - allocationBefore;
      System.out.println("P22_EFFECT_ALLOCATED_BYTES " + allocated);
    }
    var digest = java.security.MessageDigest.getInstance("SHA-256");
    for (var binding : real.bindings()) {
      digest.update((binding.toString() + "\\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    System.out.printf("P22_EFFECT_INDEX %d %d %d %s %d%n", real.scannedStages(), real.indexedEffects(),
        real.missingRefs(), java.util.HexFormat.of().formatHex(digest.digest()), elapsed);
  }
  private static void verifyWideEffectReferences(Path fixture, Path stage) throws Exception {
    for (String codec : List.of("UTF-16LE", "UTF-16BE", "UTF-32LE", "UTF-32BE")) {
      for (String marker : List.of("", "\uFEFF")) {
        String xml = marker + "<?xml version='1.0' encoding='" + codec + "'?>"
            + "<r a='fx/Present.effectInfo' b='fx\\Missing.EFFECTINFO' c='x.effectInfo/y.effectInfo'"
            + " d='.effectInfo' e='fx\\Missing.EFFECTINFO' f='ignored.effect'/>";
        java.nio.file.Files.writeString(stage, xml, java.nio.charset.Charset.forName(codec));
        var catalog = ExplorationEffectCatalogService.scan(fixture);
        var missing = catalog.summary().bindings().stream()
            .map(ExplorationEffectCatalogService.FallbackBinding::missingRef).toList();
        assertTrue(missing.equals(List.of("fx/Missing.EFFECTINFO", "x.effectInfo/y.effectInfo")),
            "Wrong wide-stage references: " + codec + " count=" + missing.size());
        assertTrue(catalog.resolveEffectOrFallback("fx\\Missing.EFFECTINFO")
            .equals(catalog.resolveEffectOrFallback("fx/Missing.EFFECTINFO")), "Windows spelling lost fallback");
        assertTrue(catalog.resolveEffectOrFallback("fx\\Present.effectInfo").equals("fx\\Present.effectInfo"),
            "Existing authored reference changed");
      }
    }
  }

  private static void exportEffectBindings(Path resourceRoot, Path freshOutput) throws Exception {
    var catalog = ExplorationEffectCatalogService.scan(resourceRoot);
    var summary = catalog.summary();
    try (var out = java.nio.file.Files.newBufferedWriter(freshOutput, java.nio.charset.StandardCharsets.UTF_8,
        java.nio.file.StandardOpenOption.CREATE_NEW)) {
      for (var row : summary.bindings()) {
        String result = catalog.resolveEffectOrFallback(row.missingRef());
        out.write(row.stageFile() + "\t" + row.missingRef() + "\t" + result);
        out.newLine();
      }
    }
    System.out.printf("P22_EFFECT_EXPORT %d %d %d%n",
        summary.scannedStages(), summary.indexedEffects(), summary.missingRefs());
  }

}
