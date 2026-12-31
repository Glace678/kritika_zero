// 【模块职责】验证水区目录 JSON 解析前置上限与 RFC 8259 四位十六进制 Unicode 转义边界。
// 【上游入口与下游输出】通过 WaterZoneInteractionService.load 驱动 WaterZoneCatalogReader 与 WaterZoneJsonCursor。
// 【线程模型与不变量】单线程临时文件隔离测试，校验超限快速失败、非法转义拒绝及既有 nav-v2 兼容性。
// 【安全修改指南】仅覆盖水区 JSON 解析边界，不触碰跨模块共享逻辑或既有基线回归断言。

package org.jfzr.zenith;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService;
import org.jfzr.physics.WaterZoneInteractionService.Grid;
import org.jfzr.physics.WaterZoneInteractionService.Sample;
import org.jfzr.physics.WaterZoneInteractionService.Zone;

public final class L040WaterZoneJsonFuzzTest {
  private static int assertions;

  private L040WaterZoneJsonFuzzTest() {}

  private static void check(boolean valid, String label) {
    assertions++;
    if (!valid) {
      throw new AssertionError(label);
    }
  }

  private static List<Zone> loadJson(String json) throws IOException, SQLException {
    Path file = Files.createTempFile("l040-water-json-", ".json");
    try {
      Files.writeString(file, json);
      return WaterZoneInteractionService.load(file);
    } finally {
      Files.deleteIfExists(file);
    }
  }

  private static void expectSqlFailure(String json, String expectedFragment, String label)
      throws IOException {
    assertions++;
    try {
      loadJson(json);
    } catch (SQLException ex) {
      String message = ex.getMessage();
      if (message == null || !message.contains(expectedFragment)) {
        throw new AssertionError(
            label + ": expected SQLException containing '" + expectedFragment + "', got '"
                + message + "'");
      }
      return;
    }
    throw new AssertionError(label + ": expected SQLException");
  }

  private static String buildPolygon(int vertexCount) {
    var sb = new StringBuilder(vertexCount * 8);
    sb.append('[');
    for (int i = 0; i < vertexCount; i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append('[').append(i % 16).append(',').append((i / 16) % 16).append(']');
    }
    sb.append(']');
    return sb.toString();
  }

  private static String buildDepths(int depthCount) {
    var sb = new StringBuilder(depthCount * 4);
    sb.append('[');
    for (int i = 0; i < depthCount; i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append("0.5");
    }
    sb.append(']');
    return sb.toString();
  }

  private static String buildZoneJson(String mapField, String polygonJson, String depthsJson) {
    return "{\"version\":2,\"zones\":[{\"map\":\""
        + mapField
        + "\",\"surfaceY\":1.0,\"limit\":1.2,\"drag\":0.7,\"polygon\":"
        + polygonJson
        + ",\"depth\":"
        + depthsJson
        + "}]}";
  }

  private static void testExcessiveDepthEntriesRejected() throws Exception {
    String rect = "[[0,0],[8,0],[8,8],[0,8]]";
    String hundredThousandDepths = buildZoneJson("depth_flood", rect, buildDepths(100_000));
    expectSqlFailure(
        hundredThousandDepths,
        "too many depth entries",
        "4 vertices with 100,000 depth entries must be rejected immediately");

    String fiveDepths = buildZoneJson("depth_excess", rect, "[0.3,0.4,0.5,0.6,0.7]");
    expectSqlFailure(
        fiveDepths,
        "excess depth entries",
        "4 vertices with 5 depth entries must be rejected in finish()");

    String threeDepths = buildZoneJson("depth_short", rect, "[0.3,0.4,0.5]");
    expectSqlFailure(
        threeDepths,
        "missing navigation field 7",
        "4 vertices with 3 depth entries must preserve missing navigation field 7");
  }

  private static void testPolygonVertexCapAndFastFail() throws Exception {
    String maxValidJson = buildZoneJson("max_poly", buildPolygon(1024), buildDepths(1024));
    List<Zone> maxZones = loadJson(maxValidJson);
    check(maxZones.size() == 1 && maxZones.getFirst().vertices().size() == 1024,
        "1024-vertex polygon must remain accepted");

    String hugePolyJson = buildZoneJson("huge_poly", buildPolygon(200_000), "[0.5,0.5,0.5,0.5]");
    Path hugeFile = Files.createTempFile("l040-huge-poly-", ".json");
    try {
      Files.writeString(hugeFile, hugePolyJson);
      for (int warmup = 0; warmup < 3; warmup++) {
        try {
          WaterZoneInteractionService.load(hugeFile);
          throw new AssertionError("warmup should have failed");
        } catch (SQLException expected) {
          check(
              expected.getMessage().contains("too many polygon vertices"),
              "warmup error message mismatch");
        }
      }
      long startNanos = System.nanoTime();
      try {
        WaterZoneInteractionService.load(hugeFile);
        throw new AssertionError("200,000-vertex polygon must fail");
      } catch (SQLException expected) {
        long elapsedNanos = System.nanoTime() - startNanos;
        check(
            expected.getMessage().contains("too many polygon vertices"),
            "200,000-vertex polygon must report too many polygon vertices");
        check(
            elapsedNanos < 5_000_000L,
            "200,000-vertex polygon must fail fast (< 5ms), actual="
                + (elapsedNanos / 1_000_000.0) + "ms");
      }
    } finally {
      Files.deleteIfExists(hugeFile);
    }
  }

  private static String buildEmptyZonesJson(int count) {
    String entry = "{\"polygon\":[],\"depth\":[]}";
    var sb = new StringBuilder(count * (entry.length() + 1) + 16);
    sb.append("{\"zones\":[");
    for (int i = 0; i < count; i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append(entry);
    }
    sb.append("]}");
    return sb.toString();
  }

  private static void testEmptyZonesArrayCap() throws Exception {
    List<Zone> atCap = loadJson(buildEmptyZonesJson(65_536));
    check(atCap.isEmpty(), "65536 empty zones must be accepted and return empty list");

    expectSqlFailure(
        buildEmptyZonesJson(65_537),
        "too many water zones",
        "65537 empty zones must be rejected");
  }

  private static void testUnicodeEscapeValidation() throws Exception {
    String rect = "[[0,0],[8,0],[8,8],[0,8]]";
    String depths = "[0.3,0.4,0.5,0.6]";

    List<Zone> validAscii = loadJson(buildZoneJson("\\u0041_map", rect, depths));
    check(
        validAscii.size() == 1 && "A_map".equals(validAscii.getFirst().map()),
        "\\u0041 must decode to 'A'");

    List<Zone> validCjk = loadJson(buildZoneJson("\\u4e2d\\u6587", rect, depths));
    check(
        validCjk.size() == 1 && "中文".equals(validCjk.getFirst().map()),
        "\\u4e2d\\u6587 must decode to '中文'");

    expectSqlFailure(
        buildZoneJson("\\u+041", rect, depths),
        "bad unicode",
        "\\u+041 with leading plus sign must be rejected");
    expectSqlFailure(
        buildZoneJson("\\u-001", rect, depths),
        "bad unicode",
        "\\u-001 with leading minus sign must be rejected");
    expectSqlFailure(
        buildZoneJson("\\u004g", rect, depths),
        "bad unicode",
        "\\u004g with non-hex char must be rejected");
    expectSqlFailure(
        buildZoneJson("\\u041", rect, depths),
        "bad unicode",
        "truncated \\u041 escape must be rejected");
    expectSqlFailure(
        buildZoneJson("\\u\uFF10041", rect, depths),
        "bad unicode",
        "fullwidth digit in unicode escape must be rejected");
  }

  private static void testNestingAndValidNavV2Compatibility() throws Exception {
    String nested64 = "{\"extra\":" + "[".repeat(64) + "0" + "]".repeat(64) + ",\"zones\":[]}";
    check(loadJson(nested64).isEmpty(), "64-level nesting must remain accepted");

    String nested65 = "{\"extra\":" + "[".repeat(65) + "0" + "]".repeat(65) + ",\"zones\":[]}";
    expectSqlFailure(nested65, "json nesting too deep", "65-level nesting must remain rejected");

    String validNavV2 =
        """
        {"version":2,"zones":[
          {"map":"nav_v2_lake","surfaceY":1.25,"limit":1.2,"drag":0.65,
           "polygon":[[0,0],[4,0],[4,4],[0,4]],"depth":[0.2,0.4,0.6,0.3]},
          {"map":"nav_v2_empty","surfaceY":1.0,"limit":1.0,"drag":0.5,
           "polygon":[],"depth":[]}
        ]}
        """;
    List<Zone> zones = loadJson(validNavV2);
    check(zones.size() == 1, "valid nav-v2 file should load 1 non-empty zone");
    check("nav_v2_lake".equals(zones.getFirst().map()), "valid nav-v2 map name preserved");
    check(zones.getFirst().vertices().size() == 4, "valid nav-v2 vertex count preserved");
  }

  private static Zone rectZone(String map, double minX, double minZ, double maxX, double maxZ) {
    return new Zone(
        map,
        List.of(
            new Vec(minX, 0.5, minZ),
            new Vec(maxX, 0.5, minZ),
            new Vec(maxX, 0.5, maxZ),
            new Vec(minX, 0.5, maxZ)),
        1.0,
        1.2,
        0.5);
  }

  private static void expectGridFailure(List<Zone> zones, String expectedFragment, String label) {
    assertions++;
    try {
      new Grid(zones);
    } catch (IllegalArgumentException ex) {
      String message = ex.getMessage();
      if (message == null || !message.contains(expectedFragment)) {
        throw new AssertionError(
            label + ": expected IllegalArgumentException containing '" + expectedFragment
                + "', got '" + message + "'");
      }
      return;
    }
    throw new AssertionError(label + ": expected IllegalArgumentException");
  }

  private static void testGridBucketExplosionFastFail() {
    // 3,000 overlapping zones each spanning 128x128 = 16,384 cells (49,152,000 entries if uncapped)
    List<Zone> overlappingBomb = new ArrayList<>(3_000);
    Zone maxSpanZone = rectZone("bomb_map", 0.0, 0.0, 508.0, 508.0);
    for (int i = 0; i < 3_000; i++) {
      overlappingBomb.add(maxSpanZone);
    }
    long startNanos = System.nanoTime();
    expectGridFailure(
        overlappingBomb,
        "navigation grid bucket budget exceeded",
        "3,000 overlapping 16384-cell zones must fail fast without OOM");
    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
    check(
        elapsedMs < 1_000L,
        "3,000 overlapping 16384-cell zones must reject in milliseconds, actual=" + elapsedMs + "ms");

    // Non-overlapping zones exceeding global 2,000,000 bucket entry budget
    List<Zone> spreadBomb = new ArrayList<>(123);
    for (int i = 0; i < 123; i++) {
      double baseX = i * 520.0;
      spreadBomb.add(rectZone("spread_map", baseX, 0.0, baseX + 508.0, 508.0));
    }
    expectGridFailure(
        spreadBomb,
        "navigation grid bucket budget exceeded",
        "123 non-overlapping 16384-cell zones (2,015,232 entries) must exceed global budget");
  }

  private static void testGridBucketBoundariesAndOverlapCap() {
    // Empty zone list must be accepted.
    var emptyService = new WaterZoneInteractionService(List.of(), true, event -> {});
    Sample emptySample = emptyService.update(1, "empty_map", new Vec(1.0, 1.0, 1.0), 1_000_000_000L);
    check(emptySample.zone() == null, "empty grid must accept construction and return null zone");

    // Exactly 64 overlapping zones in a single bucket must succeed and support update() queries.
    List<Zone> atOverlapCap = new ArrayList<>(64);
    for (int i = 0; i < 64; i++) {
      atOverlapCap.add(rectZone("overlap_map", 0.0, 0.0, 3.0, 3.0));
    }
    var service64 = new WaterZoneInteractionService(atOverlapCap, true, event -> {});
    Sample hit = service64.update(1, "overlap_map", new Vec(1.5, 1.0, 1.5), 1_000_000_000L);
    check(hit.zone() != null, "64 overlapping zones in one bucket must succeed and match update()");

    // 65 overlapping zones in a single bucket must fail immediately.
    List<Zone> overOverlapCap = new ArrayList<>(atOverlapCap);
    overOverlapCap.add(rectZone("overlap_map", 0.0, 0.0, 3.0, 3.0));
    expectGridFailure(
        overOverlapCap,
        "navigation bucket overlap limit exceeded",
        "65 overlapping zones in one bucket must be rejected");

    // Exact global budget boundary: 64*16384 (1,048,576) + 64*14848 (950,272) + 18*64 (1,152) = 2,000,000
    List<Zone> exactBudget = new ArrayList<>(146);
    Zone patchA = rectZone("budget_map", 0.0, 0.0, 508.0, 508.0);
    Zone patchB = rectZone("budget_map", 1000.0, 0.0, 1460.0, 508.0);
    Zone patchC = rectZone("budget_map", 2000.0, 0.0, 2028.0, 28.0);
    for (int i = 0; i < 64; i++) {
      exactBudget.add(patchA);
      exactBudget.add(patchB);
    }
    for (int i = 0; i < 18; i++) {
      exactBudget.add(patchC);
    }
    new Grid(exactBudget);
    assertions++;

    // Adding 1 more single-cell zone pushes total entries to 2,000,001 and must fail.
    List<Zone> overBudget = new ArrayList<>(exactBudget);
    overBudget.add(rectZone("budget_map", 3000.0, 0.0, 3003.0, 3.0));
    expectGridFailure(
        overBudget,
        "navigation grid bucket budget exceeded",
        "2,000,001 total bucket entries must be rejected");
  }

  private static void testRealisticMultiMapSmallTilesUnaffected() {
    // Realistic full navigation export scale: 23 maps, 18,606 small 4m tiles (< 100k bucket entries).
    List<Zone> realistic = new ArrayList<>(18_606);
    for (int i = 0; i < 18_606; i++) {
      String map = "map_" + (i % 23);
      int tileIdx = i / 23;
      double x = (tileIdx % 64) * 4.0;
      double z = (tileIdx / 64) * 4.0;
      realistic.add(rectZone(map, x, z, x + 3.5, z + 3.5));
    }
    var events = new ArrayList<WaterZoneInteractionService.Event>();
    var service = new WaterZoneInteractionService(realistic, true, events::add);
    Sample inside = service.update(7, "map_0", new Vec(1.5, 1.0, 1.5), 1_000_000_000L);
    check(inside.zone() != null, "realistic 18,606-tile grid must resolve water zone");
    check(events.size() == 1 && "enter".equals(events.getFirst().state()),
        "realistic 18,606-tile grid must emit enter event");
    Sample outside = service.update(7, "map_0", new Vec(1000.0, 1.0, 1000.0), 2_000_000_000L);
    check(outside.zone() == null, "outside query on realistic grid must return null zone");
  }

  public static void main(String[] args) throws Exception {
    testExcessiveDepthEntriesRejected();
    testPolygonVertexCapAndFastFail();
    testEmptyZonesArrayCap();
    testUnicodeEscapeValidation();
    testNestingAndValidNavV2Compatibility();
    testGridBucketExplosionFastFail();
    testGridBucketBoundariesAndOverlapCap();
    testRealisticMultiMapSmallTilesUnaffected();
    System.out.println("L040WaterZoneJsonFuzzTest PASS assertions=" + assertions);
  }
}
