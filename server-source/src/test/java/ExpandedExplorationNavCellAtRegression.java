// 【模块职责】验证 ExpandedExplorationNav.cellAt 在跨原点、负原点与精确格界下的归属映射。
// 【上游入口与下游输出】构造最小内存/临时 TSV 探索布局；输出格映射精确性断言结果。
// 【线程模型与不变量】单线程独立回归测试；所有坐标判定须与 cells() 精确半开区间完全一致。
// 【安全修改指南】仅验证 cellAt 契约，不改动 StageExplorationGuard 或任何线上资产。

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import org.jfzr.physics.navigation.ExpandedExplorationNav;
import org.jfzr.physics.navigation.ExpandedExplorationNav.Cell;

public final class ExpandedExplorationNavCellAtRegression {
  private static final String SOURCE_SHA = "a".repeat(64);

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("nav-cellat-regression-");
    try {
      verifyCaseAUnwalkableAdjacentToOriginX(tempDir);
      verifyCaseBLastWalkableAdjacentToZeroUpperBoundX(tempDir);
      verifyZAxisMirrorCases(tempDir);
      verifyNegativeZeroAndNonFiniteValues(tempDir);
      verifyExactHalfOpenBoundariesAndExtremeOrigins(tempDir);
      System.out.println("PASS: ExpandedExplorationNavCellAtRegression");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyCaseAUnwalkableAdjacentToOriginX(Path dir) throws Exception {
    // originX = -1000, step = 1000, width = 2: cell 0 [-1000, 0) unwalkable, cell 1 [0, 1000) walkable.
    var nav = loadLayout(dir, "caseA_x.tsv", 2, 1, 1000, -1000, 0, List.of(1));
    assertCellAt(nav, -5e-14, 0.0, -1, "CaseA x=-5e-14 must not round into cell 1");
    assertCellAt(nav, -Double.MIN_VALUE, 500.0, -1, "CaseA x=-Double.MIN_VALUE must be in unwalkable cell 0");
    assertCellAt(nav, Math.nextDown(0.0), 0.0, -1, "CaseA x=nextDown(0.0) must be excluded from cell 1");
    assertCellAt(nav, 0.0, 0.0, 1, "CaseA x=0.0 must map to cell 1");
    assertCellAt(nav, -0.0, 0.0, 1, "CaseA x=-0.0 must map to cell 1");
    assertCellAt(nav, Math.nextDown(1000.0), 500.0, 1, "CaseA x=nextDown(1000.0) must map to cell 1");
    assertCellAt(nav, 1000.0, 500.0, -1, "CaseA x=1000.0 must be excluded by half-open upper bound");
  }

  private static void verifyCaseBLastWalkableAdjacentToZeroUpperBoundX(Path dir) throws Exception {
    // originX = -64000, step = 1000, width = 64: cell 63 [-1000, 0) walkable.
    var nav = loadLayout(dir, "caseB_x.tsv", 64, 1, 1000, -64000, 0, List.of(0, 63));
    assertCellAt(nav, -3e-12, 0.0, 63, "CaseB x=-3e-12 must stay inside cell 63");
    assertCellAt(nav, -Double.MIN_VALUE, 999.5, 63, "CaseB x=-Double.MIN_VALUE must stay inside cell 63");
    assertCellAt(nav, Math.nextDown(0.0), 0.0, 63, "CaseB x=nextDown(0.0) must stay inside cell 63");
    assertCellAt(nav, -1000.0, 0.0, 63, "CaseB x=-1000.0 lower bound must map to cell 63");
    assertCellAt(nav, Math.nextDown(-1000.0), 0.0, -1, "CaseB x=nextDown(-1000.0) is in unwalkable cell 62");
    assertCellAt(nav, 0.0, 0.0, -1, "CaseB x=0.0 must be excluded at maxX=0");
    assertCellAt(nav, -0.0, 0.0, -1, "CaseB x=-0.0 must be excluded at maxX=0");
    assertCellAt(nav, -64000.0, 0.0, 0, "CaseB x=-64000.0 must map to cell 0");
    assertCellAt(nav, Math.nextDown(-64000.0), 0.0, -1, "CaseB x=nextDown(-64000.0) must be out of bounds");
  }

  private static void verifyZAxisMirrorCases(Path dir) throws Exception {
    // Mirror of CaseA along Z: originZ = -1000, step = 1000, height = 2, only cell 1 [0, 1000) walkable.
    var navA = loadLayout(dir, "caseA_z.tsv", 1, 2, 1000, 0, -1000, List.of(1));
    assertCellAt(navA, 0.0, -5e-14, -1, "CaseA_Z z=-5e-14 must not round into cell 1");
    assertCellAt(navA, 500.0, -Double.MIN_VALUE, -1, "CaseA_Z z=-Double.MIN_VALUE must be in unwalkable cell 0");
    assertCellAt(navA, 0.0, 0.0, 1, "CaseA_Z z=0.0 must map to cell 1");
    assertCellAt(navA, 0.0, -0.0, 1, "CaseA_Z z=-0.0 must map to cell 1");

    // Mirror of CaseB along Z: originZ = -64000, step = 1000, height = 64, cell 63 [-1000, 0) walkable.
    var navB = loadLayout(dir, "caseB_z.tsv", 1, 64, 1000, 0, -64000, List.of(0, 63));
    assertCellAt(navB, 0.0, -3e-12, 63, "CaseB_Z z=-3e-12 must stay inside cell 63");
    assertCellAt(navB, 999.5, -Double.MIN_VALUE, 63, "CaseB_Z z=-Double.MIN_VALUE must stay inside cell 63");
    assertCellAt(navB, 0.0, 0.0, -1, "CaseB_Z z=0.0 must be excluded at maxZ=0");
    assertCellAt(navB, 0.0, -0.0, -1, "CaseB_Z z=-0.0 must be excluded at maxZ=0");
  }

  private static void verifyNegativeZeroAndNonFiniteValues(Path dir) throws Exception {
    // origin = (0, 0), step = 1000, 1x1 grid -> cell 0 is [0, 1000) x [0, 1000).
    var navOriginZero = loadLayout(dir, "origin_zero.tsv", 1, 1, 1000, 0, 0, List.of(0));
    assertCellAt(navOriginZero, -0.0, 0.0, 0, "-0.0 at minX=0 must map to cell 0");
    assertCellAt(navOriginZero, 0.0, -0.0, 0, "-0.0 at minZ=0 must map to cell 0");
    assertCellAt(navOriginZero, -0.0, -0.0, 0, "(-0.0, -0.0) at (minX, minZ)=(0, 0) must map to cell 0");
    assertCellAt(navOriginZero, Double.NaN, 500.0, -1, "NaN X must return -1");
    assertCellAt(navOriginZero, 500.0, Double.NaN, -1, "NaN Z must return -1");
    assertCellAt(navOriginZero, Double.POSITIVE_INFINITY, 500.0, -1, "+Inf X must return -1");
    assertCellAt(navOriginZero, Double.NEGATIVE_INFINITY, 500.0, -1, "-Inf X must return -1");
    assertCellAt(navOriginZero, 500.0, Double.POSITIVE_INFINITY, -1, "+Inf Z must return -1");
    assertCellAt(navOriginZero, 500.0, Double.NEGATIVE_INFINITY, -1, "-Inf Z must return -1");
  }

  private static void verifyExactHalfOpenBoundariesAndExtremeOrigins(Path dir) throws Exception {
    // Extreme negative origin: -1_000_000_000, step = 2000, 64x64 grid.
    int maxWorld = 1_000_000_000;
    int lastId = 64 * 64 - 1;
    var navNeg = loadLayout(dir, "extreme_neg.tsv", 64, 64, 2000, -maxWorld, -maxWorld, List.of(0, lastId));
    long negMax = -maxWorld + 64L * 2000L;
    assertCellAt(navNeg, -maxWorld, -maxWorld, 0, "Extreme negative min corner must map to cell 0");
    assertCellAt(navNeg, Math.nextDown(-maxWorld), -maxWorld, -1, "Below extreme negative minX must return -1");
    assertCellAt(navNeg, Math.nextDown(negMax), Math.nextDown(negMax), lastId,
        "Just below extreme negative max corner must map to last cell");
    assertCellAt(navNeg, negMax, Math.nextDown(negMax), -1, "At extreme negative maxX must return -1");

    // Extreme positive origin: +1_000_000_000, step = 2000, 64x64 grid.
    var navPos = loadLayout(dir, "extreme_pos.tsv", 64, 64, 2000, maxWorld, maxWorld, List.of(0, lastId));
    long posMax = maxWorld + 64L * 2000L;
    assertCellAt(navPos, maxWorld, maxWorld, 0, "Extreme positive min corner must map to cell 0");
    assertCellAt(navPos, Math.nextDown(maxWorld), maxWorld, -1, "Below extreme positive minX must return -1");
    assertCellAt(navPos, Math.nextDown(posMax), Math.nextDown(posMax), lastId,
        "Just below extreme positive max corner must map to last cell");
    assertCellAt(navPos, posMax, Math.nextDown(posMax), -1, "At extreme positive maxX must return -1");
  }

  private static void assertCellAt(
      ExpandedExplorationNav nav, double xMm, double zMm, int expected, String message) {
    int actual = nav.cellAt(xMm, zMm);
    int oracle = oracleCellAt(nav.cells(), xMm, zMm);
    if (actual != expected || actual != oracle) {
      throw new AssertionError(message + " (xMm=" + xMm + ", zMm=" + zMm
          + ", expected=" + expected + ", oracle=" + oracle + ", actual=" + actual + ")");
    }
  }

  private static int oracleCellAt(List<Cell> cells, double xMm, double zMm) {
    if (!Double.isFinite(xMm) || !Double.isFinite(zMm)) {
      return -1;
    }
    for (Cell cell : cells) {
      double minX = (double) cell.minXmm();
      double maxX = (double) (cell.minXmm() + cell.stepMm());
      double minZ = (double) cell.minZmm();
      double maxZ = (double) (cell.minZmm() + cell.stepMm());
      if (xMm >= minX && xMm < maxX && zMm >= minZ && zMm < maxZ) {
        return cell.id();
      }
    }
    return -1;
  }

  private static ExpandedExplorationNav loadLayout(
      Path dir, String name, int width, int height, int step, int originX, int originZ, List<Integer> cellIds)
      throws IOException {
    var sb = new StringBuilder();
    sb.append("zenith-explore-layout-v1\n");
    sb.append("scope\tcellat_stage\tcellat_sector\t").append(SOURCE_SHA).append('\n');
    sb.append("grid\t").append(width).append('\t').append(height).append('\t').append(step)
        .append('\t').append(originX).append('\t').append(originZ).append('\n');
    for (int id : cellIds) {
      sb.append("cell\t").append(id).append("\t0\n");
    }
    byte[] bytes = sb.toString().getBytes(StandardCharsets.US_ASCII);
    Path file = dir.resolve(name);
    Files.write(file, bytes);
    return ExpandedExplorationNav.load(file, sha256(bytes), SOURCE_SHA);
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 unavailable", impossible);
    }
  }

  private static void deleteRecursively(Path dir) throws IOException {
    try (var stream = Files.walk(dir)) {
      List<Path> paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path path : paths) {
        Files.deleteIfExists(path);
      }
    }
  }
}
