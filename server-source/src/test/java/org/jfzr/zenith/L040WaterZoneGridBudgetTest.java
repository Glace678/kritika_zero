// 【模块职责】验证 WaterZoneInteractionService.Grid 构造期的全局桶条目预算与单桶重叠上限。
// 【上游入口与下游输出】驱动 WaterZoneInteractionService.load、Grid、WaterZoneInteractionService 与 ServerPhysicsWorld.configured。
// 【线程模型与不变量】单线程隔离测试，确保恶意目录在 256 MiB 堆下快速抛出 IllegalArgumentException 且合法边界查询不变。
// 【安全修改指南】仅覆盖 Grid 桶配额与边界查询回归，不修改 WaterZoneCatalogReader 解析契约。

package org.jfzr.zenith;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService;
import org.jfzr.physics.WaterZoneInteractionService.Grid;
import org.jfzr.physics.WaterZoneInteractionService.Zone;

public final class L040WaterZoneGridBudgetTest {
  private static int assertions;

  private L040WaterZoneGridBudgetTest() {}

  private static void check(boolean valid, String label) {
    assertions++;
    if (!valid) {
      throw new AssertionError(label);
    }
  }

  private static void expectIae(Runnable action, String expectedFragment, String label) {
    assertions++;
    try {
      action.run();
    } catch (IllegalArgumentException ex) {
      String message = ex.getMessage();
      if (message == null || !message.contains(expectedFragment)) {
        throw new AssertionError(
            label
                + ": expected IllegalArgumentException containing '"
                + expectedFragment
                + "', got '"
                + message
                + "'");
      }
      return;
    }
    throw new AssertionError(label + ": expected IllegalArgumentException");
  }

  /** Creates a rectangular zone spanning cellsX x cellsZ grid cells (each cell is 4m x 4m). */
  private static Zone rectZone(
      String map, int cellX0, int cellZ0, int cellsX, int cellsZ, double surfaceY) {
    double minX = cellX0 * 4.0 + 0.1;
    double minZ = cellZ0 * 4.0 + 0.1;
    double maxX = (cellX0 + cellsX - 1) * 4.0 + 3.9;
    double maxZ = (cellZ0 + cellsZ - 1) * 4.0 + 3.9;
    List<Vec> vertices =
        List.of(
            new Vec(minX, 0.5, minZ),
            new Vec(maxX, 0.5, minZ),
            new Vec(maxX, 0.5, maxZ),
            new Vec(minX, 0.5, maxZ));
    return new Zone(map, vertices, surfaceY, 1.0, 0.5);
  }

  private static String buildDisjointFullSpanZonesJson(int count) {
    var sb = new StringBuilder(count * 140 + 32);
    sb.append("{\"version\":2,\"zones\":[");
    for (int i = 0; i < count; i++) {
      if (i > 0) {
        sb.append(',');
      }
      int cellX0 = i * 128;
      double minX = cellX0 * 4.0 + 0.1;
      double maxX = (cellX0 + 127) * 4.0 + 3.9;
      sb.append("{\"map\":\"m\",\"surfaceY\":1.0,\"limit\":1.0,\"drag\":0.5,\"polygon\":[[")
          .append(minX)
          .append(",0.1],[")
          .append(maxX)
          .append(",0.1],[")
          .append(maxX)
          .append(",511.9],[")
          .append(minX)
          .append(",511.9]],\"depth\":[0.5,0.5,0.5,0.5]}");
    }
    sb.append("]}");
    return sb.toString();
  }

  private static void testTwoThousandDisjointFullSpanZonesFailFastWithoutOom() throws IOException {
    String json = buildDisjointFullSpanZonesJson(2_000);
    Path file = Files.createTempFile("l040-grid-oom-", ".json");
    try {
      Files.writeString(file, json);
      List<Zone> zones;
      try {
        zones = WaterZoneInteractionService.load(file);
      } catch (Exception ex) {
        throw new AssertionError("2,000 valid zones JSON should parse cleanly", ex);
      }
      check(zones.size() == 2_000, "2,000 disjoint zones should be parsed by catalog reader");

      long startNanos = System.nanoTime();
      expectIae(
          () -> new Grid(zones),
          "navigation grid bucket budget exceeded",
          "2,000 disjoint 128x128 zones must fail fast on global bucket budget");
      long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
      check(
          elapsedMs < 2_000L,
          "2,000 disjoint 128x128 zones must fail fast without OOM, elapsedMs=" + elapsedMs);

      verifyServerPhysicsWorldConfiguredWrapsBudgetFailure(file);
    } finally {
      Files.deleteIfExists(file);
    }
  }

  private static void verifyServerPhysicsWorldConfiguredWrapsBudgetFailure(Path file) {
    String prevPhysics = System.getProperty("jfzr.p9.physics");
    String prevWaterNav = System.getProperty("jfzr.p9.waterNav");
    try {
      System.setProperty("jfzr.p9.physics", "true");
      System.setProperty("jfzr.p9.waterNav", file.toString());
      assertions++;
      try {
        ServerPhysicsWorld.configured();
        throw new AssertionError("ServerPhysicsWorld.configured() should reject oversized grid");
      } catch (IllegalArgumentException ex) {
        check(
            "invalid p9 water nav".equals(ex.getMessage()),
            "ServerPhysicsWorld.configured() must preserve 'invalid p9 water nav' wrapper");
        check(
            ex.getCause() instanceof IllegalArgumentException
                && ex.getCause().getMessage().contains("navigation grid bucket budget exceeded"),
            "ServerPhysicsWorld.configured() cause must expose bucket budget failure");
      }
    } finally {
      restoreProperty("jfzr.p9.physics", prevPhysics);
      restoreProperty("jfzr.p9.waterNav", prevWaterNav);
    }
  }

  private static void restoreProperty(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  private static void testOverlapLimitExceededFailsFast() {
    List<Zone> zones = new ArrayList<>(Grid.MAX_ZONES_PER_BUCKET + 1);
    for (int i = 0; i <= Grid.MAX_ZONES_PER_BUCKET; i++) {
      zones.add(rectZone("overlap_map", 0, 0, 1, 1, 1.0 + i * 2.0));
    }
    expectIae(
        () -> new Grid(zones),
        "navigation bucket overlap limit exceeded",
        "65 overlapping zones in one bucket must fail immediately");
  }

  private static void testExactGlobalBudgetBoundaryAndQuery() {
    int fullSpanZonesAtBudget = Grid.MAX_TOTAL_BUCKET_ENTRIES / Grid.MAX_ZONE_BUCKETS;
    check(fullSpanZonesAtBudget == 16, "expected 16 full-span zones at global budget");

    List<Zone> atBudget = new ArrayList<>(fullSpanZonesAtBudget);
    for (int i = 0; i < fullSpanZonesAtBudget; i++) {
      atBudget.add(rectZone("budget_map", i * 128, 0, 128, 128, 1.0));
    }
    WaterZoneInteractionService service =
        new WaterZoneInteractionService(atBudget, false, event -> {});
    var firstSample = service.update(1, "budget_map", new Vec(10.0, 1.0, 10.0), 1_000_000L);
    check(firstSample.zone() != null, "first zone at exact global budget must be queryable");
    double lastZoneCenterX = ((fullSpanZonesAtBudget - 1) * 128 + 1) * 4.0;
    var lastSample =
        service.update(2, "budget_map", new Vec(lastZoneCenterX, 1.0, 10.0), 1_000_000L);
    check(lastSample.zone() != null, "last zone at exact global budget must be queryable");

    List<Zone> overBudget = new ArrayList<>(atBudget);
    overBudget.add(rectZone("budget_map", fullSpanZonesAtBudget * 128, 0, 1, 1, 1.0));
    expectIae(
        () -> new Grid(overBudget),
        "navigation grid bucket budget exceeded",
        "1 bucket over MAX_TOTAL_BUCKET_ENTRIES must be rejected");
  }

  private static void testExactOverlapBoundaryAndQuery() {
    List<Zone> atOverlapCap = new ArrayList<>(Grid.MAX_ZONES_PER_BUCKET);
    for (int i = 0; i < Grid.MAX_ZONES_PER_BUCKET; i++) {
      atOverlapCap.add(rectZone("stack_map", 0, 0, 1, 1, 1.0 + i * 3.0));
    }
    WaterZoneInteractionService service =
        new WaterZoneInteractionService(atOverlapCap, false, event -> {});

    double firstY = 1.0;
    double lastY = 1.0 + (Grid.MAX_ZONES_PER_BUCKET - 1) * 3.0;
    var firstHit = service.update(10, "stack_map", new Vec(2.0, firstY, 2.0), 1_000_000L);
    check(
        firstHit.zone() != null && Double.compare(firstHit.zone().y(), firstY) == 0,
        "first overlapping zone at cap must be queryable");
    var lastHit = service.update(11, "stack_map", new Vec(2.0, lastY, 2.0), 1_000_000L);
    check(
        lastHit.zone() != null && Double.compare(lastHit.zone().y(), lastY) == 0,
        "64th overlapping zone at cap must be queryable");
  }

  private static void testCrossMapBudgetAndSingleZonePrecedence() {
    int fullSpanZonesAtBudget = Grid.MAX_TOTAL_BUCKET_ENTRIES / Grid.MAX_ZONE_BUCKETS;
    List<Zone> crossMap = new ArrayList<>(fullSpanZonesAtBudget + 1);
    for (int i = 0; i < fullSpanZonesAtBudget; i++) {
      crossMap.add(rectZone("map_" + i, 0, 0, 128, 128, 1.0));
    }
    new Grid(crossMap);
    check(true, "16 full-span zones across 16 maps must succeed at global budget");

    crossMap.add(rectZone("map_overflow", 0, 0, 1, 1, 1.0));
    expectIae(
        () -> new Grid(crossMap),
        "navigation grid bucket budget exceeded",
        "global budget must accumulate across distinct maps");

    Zone singleHuge = rectZone("huge_map", 0, 0, 513, 513, 1.0);
    expectIae(
        () -> new Grid(List.of(singleHuge)),
        "navigation area too large",
        "single zone exceeding both caps must preserve 'navigation area too large'");

    Grid emptyGrid = new Grid(List.of());
    check(emptyGrid != null, "empty zone list must construct cleanly");
  }

  public static void main(String[] args) throws Exception {
    testTwoThousandDisjointFullSpanZonesFailFastWithoutOom();
    testOverlapLimitExceededFailsFast();
    testExactGlobalBudgetBoundaryAndQuery();
    testExactOverlapBoundaryAndQuery();
    testCrossMapBudgetAndSingleZonePrecedence();
    System.out.println("L040WaterZoneGridBudgetTest PASS assertions=" + assertions);
  }
}
