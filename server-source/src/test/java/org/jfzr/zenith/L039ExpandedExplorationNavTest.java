// 【模块职责】验证 ExpandedExplorationNav.cellAt 对非有限值、负零下溢及原点/上界边界的精确判定。
// 【上游入口与下游输出】在临时目录生成合规 ASCII TSV 投影并加载；断言越界一律返回 -1、合法点返回准确格索引。
// 【线程模型与不变量】单线程独立临时目录执行，退出前清理临时文件；不触碰生产数据、数据库或网络。
// 【安全修改指南】仅覆盖 ExpandedExplorationNav.cellAt 边界契约；修改网格格式时须同步更新投影头与哈希。

package org.jfzr.zenith;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.jfzr.physics.navigation.ExpandedExplorationNav;

public final class L039ExpandedExplorationNavTest {
  private static final String SOURCE_HASH =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

  private L039ExpandedExplorationNavTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l039-expanded-nav-");
    try {
      verifyZeroOriginBounds(tempDir);
      verifyLargeOriginBounds(tempDir);
      verifyMissingFloorCell(tempDir);
    } finally {
      deleteDirectory(tempDir);
    }
    System.out.println("PASS: L039ExpandedExplorationNavTest");
  }

  private static void verifyZeroOriginBounds(Path tempDir) throws IOException {
    int width = 3;
    int height = 2;
    int step = 1000;
    ExpandedExplorationNav nav = loadGrid(tempDir, "zero_origin.tsv", width, height, step, 0, 0, -1);

    // 严格小于原点的极小负数不得因除法下溢为 -0.0 而落入 cell 0
    assertEquals(-1, nav.cellAt(-Double.MIN_VALUE, 0.0), "x=-Double.MIN_VALUE 应返回 -1");
    assertEquals(-1, nav.cellAt(0.0, -Double.MIN_VALUE), "z=-Double.MIN_VALUE 应返回 -1");
    assertEquals(-1, nav.cellAt(-Double.MIN_VALUE, -Double.MIN_VALUE), "双轴 -Double.MIN_VALUE 应返回 -1");
    assertEquals(-1, nav.cellAt(Math.nextDown(0.0), 0.0), "x=nextDown(0.0) 应返回 -1");
    assertEquals(-1, nav.cellAt(0.0, Math.nextDown(0.0)), "z=nextDown(0.0) 应返回 -1");

    // IEEE-754 -0.0 与 0.0 数值相等，在 origin=0 时应归属 cell 0
    assertEquals(0, nav.cellAt(-0.0, 0.0), "x=-0.0 在 originX=0 时应与 0.0 一致返回 0");
    assertEquals(0, nav.cellAt(0.0, -0.0), "z=-0.0 在 originZ=0 时应与 0.0 一致返回 0");
    assertEquals(0, nav.cellAt(0.0, 0.0), "原点 (0,0) 应返回 0");

    // 非有限与极大/极小值一律返回 -1
    verifyNonFiniteAndExtreme(nav, 0.0, 0.0);

    // 合法上界前一点与恰好越界上界点
    double maxX = (double) width * step;
    double maxZ = (double) height * step;
    int lastId = height * width - 1;
    assertEquals(lastId, nav.cellAt(Math.nextDown(maxX), Math.nextDown(maxZ)), "上界前一点应落入末格");
    assertEquals(-1, nav.cellAt(maxX, 0.0), "x 恰好到达上界应返回 -1");
    assertEquals(-1, nav.cellAt(0.0, maxZ), "z 恰好到达上界应返回 -1");
  }

  private static void verifyLargeOriginBounds(Path tempDir) throws IOException {
    int width = 4;
    int height = 3;
    int step = 1500;
    int originX = 1_000_000_000;
    int originZ = -1_000_000_000;
    ExpandedExplorationNav nav =
        loadGrid(tempDir, "large_origin.tsv", width, height, step, originX, originZ, -1);

    // 大偏移原点下界前一点必须拦截
    assertEquals(-1, nav.cellAt(Math.nextDown((double) originX), originZ),
        "x=nextDown(originX) 应返回 -1");
    assertEquals(-1, nav.cellAt(originX, Math.nextDown((double) originZ)),
        "z=nextDown(originZ) 应返回 -1");
    assertEquals(0, nav.cellAt(originX, originZ), "大偏移原点本身应返回 0");

    // 大偏移合法上界前一点与越界点
    double maxX = originX + (double) width * step;
    double maxZ = originZ + (double) height * step;
    int lastId = height * width - 1;
    assertEquals(lastId, nav.cellAt(Math.nextDown(maxX), Math.nextDown(maxZ)),
        "大偏移上界前一点应落入末格");
    assertEquals(-1, nav.cellAt(maxX, originZ), "大偏移 x 上界应返回 -1");
    assertEquals(-1, nav.cellAt(originX, maxZ), "大偏移 z 上界应返回 -1");

    verifyNonFiniteAndExtreme(nav, originX, originZ);
  }

  private static void verifyMissingFloorCell(Path tempDir) throws IOException {
    ExpandedExplorationNav nav = loadGrid(tempDir, "hole.tsv", 2, 2, 1000, 0, 0, 1);
    assertEquals(0, nav.cellAt(500.0, 500.0), "可行走格 0 应返回 0");
    assertEquals(-1, nav.cellAt(1500.0, 500.0), "缺失格 1 应返回 -1");
    assertEquals(3, nav.cellAt(1500.0, 1500.0), "可行走格 3 应返回 3");
  }

  private static void verifyNonFiniteAndExtreme(
      ExpandedExplorationNav nav, double validX, double validZ) {
    assertEquals(-1, nav.cellAt(Double.NaN, validZ), "x=NaN 应返回 -1");
    assertEquals(-1, nav.cellAt(validX, Double.NaN), "z=NaN 应返回 -1");
    assertEquals(-1, nav.cellAt(Double.POSITIVE_INFINITY, validZ), "x=+Infinity 应返回 -1");
    assertEquals(-1, nav.cellAt(Double.NEGATIVE_INFINITY, validZ), "x=-Infinity 应返回 -1");
    assertEquals(-1, nav.cellAt(validX, Double.POSITIVE_INFINITY), "z=+Infinity 应返回 -1");
    assertEquals(-1, nav.cellAt(validX, Double.NEGATIVE_INFINITY), "z=-Infinity 应返回 -1");
    assertEquals(-1, nav.cellAt(Double.MAX_VALUE, validZ), "x=MAX_VALUE 应返回 -1");
    assertEquals(-1, nav.cellAt(-Double.MAX_VALUE, validZ), "x=-MAX_VALUE 应返回 -1");
  }

  private static ExpandedExplorationNav loadGrid(
      Path tempDir, String name, int width, int height, int step, int originX, int originZ,
      int skipCell) throws IOException {
    StringBuilder sb = new StringBuilder();
    sb.append("zenith-explore-layout-v1\n");
    sb.append("scope\ttest_stage\ttest_sector\t").append(SOURCE_HASH).append('\n');
    sb.append("grid\t").append(width).append('\t').append(height).append('\t')
        .append(step).append('\t').append(originX).append('\t').append(originZ).append('\n');
    int total = width * height;
    for (int id = 0; id < total; id++) {
      if (id != skipCell) {
        sb.append("cell\t").append(id).append("\t0\n");
      }
    }
    byte[] bytes = sb.toString().getBytes(StandardCharsets.US_ASCII);
    Path file = tempDir.resolve(name);
    Files.write(file, bytes);
    return ExpandedExplorationNav.load(file, sha256(bytes), SOURCE_HASH);
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  private static void deleteDirectory(Path dir) throws IOException {
    try (var stream = Files.list(dir)) {
      for (Path entry : stream.toList()) {
        Files.deleteIfExists(entry);
      }
    }
    Files.deleteIfExists(dir);
  }

  private static void assertEquals(int expected, int actual, String message) {
    if (expected != actual) {
      throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }
}
