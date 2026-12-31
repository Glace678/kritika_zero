// 【模块职责】验证水区目录 JSON 解析前置上限与 RFC 8259 四位十六进制 Unicode 转义边界。
// 【上游入口与下游输出】通过 WaterZoneInteractionService.load 驱动 WaterZoneCatalogReader 与 WaterZoneJsonCursor。
// 【线程模型与不变量】单线程临时文件隔离测试，校验超限快速失败、非法转义拒绝及既有 nav-v2 兼容性。
// 【安全修改指南】仅覆盖水区 JSON 解析边界，不触碰跨模块共享逻辑或既有基线回归断言。

package org.jfzr.zenith;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.physics.WaterZoneInteractionService;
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

  private static void testEmptyPolygonValidation() throws Exception {
    List<Zone> validBareEmpty = loadJson("{\"zones\":[{\"polygon\":[],\"depth\":[]}]}");
    check(validBareEmpty.isEmpty(), "bare empty placeholder must remain accepted");

    List<Zone> validZeroEmpty =
        loadJson(
            "{\"zones\":[{\"map\":\"empty_zero\",\"surfaceY\":0.0,\"limit\":0.0,\"drag\":0.0,"
                + "\"polygon\":[],\"depth\":[]}]}");
    check(validZeroEmpty.isEmpty(), "empty placeholder with valid zero fields must remain accepted");

    expectSqlFailure(
        "{\"zones\":[{\"polygon\":[],\"depth\":[0.5]}]}",
        "excess depth entries",
        "empty polygon with non-empty depth must be rejected");
    expectSqlFailure(
        "{\"zones\":[{\"surfaceY\":1e500,\"polygon\":[],\"depth\":[]}]}",
        "invalid navigation zone",
        "empty polygon with non-finite surfaceY must be rejected");
    expectSqlFailure(
        "{\"zones\":[{\"limit\":-0.1,\"polygon\":[],\"depth\":[]}]}",
        "invalid navigation zone",
        "empty polygon with negative limit must be rejected");
    expectSqlFailure(
        "{\"zones\":[{\"limit\":1e500,\"polygon\":[],\"depth\":[]}]}",
        "invalid navigation zone",
        "empty polygon with non-finite limit must be rejected");
    expectSqlFailure(
        "{\"zones\":[{\"limit\":2.0,\"polygon\":[],\"depth\":[]}]}",
        "invalid navigation zone",
        "empty polygon with out-of-range limit must be rejected");
    expectSqlFailure(
        "{\"zones\":[{\"drag\":-0.1,\"polygon\":[],\"depth\":[]}]}",
        "invalid navigation zone",
        "empty polygon with negative drag must be rejected");
    expectSqlFailure(
        "{\"zones\":[{\"drag\":1e500,\"polygon\":[],\"depth\":[]}]}",
        "invalid navigation zone",
        "empty polygon with non-finite drag must be rejected");
    expectSqlFailure(
        "{\"zones\":[{\"drag\":15.0,\"polygon\":[],\"depth\":[]}]}",
        "invalid navigation zone",
        "empty polygon with out-of-range drag must be rejected");
    expectSqlFailure(
        "{\"zones\":[{\"map\":\"   \",\"polygon\":[],\"depth\":[]}]}",
        "invalid navigation zone",
        "empty polygon with blank map must be rejected");
  }

  public static void main(String[] args) throws Exception {
    testExcessiveDepthEntriesRejected();
    testPolygonVertexCapAndFastFail();
    testEmptyZonesArrayCap();
    testUnicodeEscapeValidation();
    testNestingAndValidNavV2Compatibility();
    testEmptyPolygonValidation();
    System.out.println("L040WaterZoneJsonFuzzTest PASS assertions=" + assertions);
  }
}
