// 【模块职责】验证 L117 两级分层穿墙与瞬移取证管线的检出率、穿障距离量化与 10,000 点延迟预算。
// 【上游入口与下游输出】独立 Java 回归入口；构建 98 三角形/16 障碍柱场景并断言零漏检与 <= 20 ms 延迟。
// 【线程模型与不变量】纯内存确定性测试；不修改任何导航或物理源码。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持 98 三角形/16 柱基准与 10,000 点时延门禁不降级。

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.jfzr.forensics.L117WallClipVerifier;
import org.jfzr.forensics.L117WallClipVerifier.Config;
import org.jfzr.forensics.L117WallClipVerifier.Sample;
import org.jfzr.forensics.L117WallClipVerifier.VerificationReport;
import org.jfzr.forensics.L117WallClipVerifier.Violation;
import org.jfzr.forensics.L117WallClipVerifier.ViolationKind;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.Vec;
import org.jfzr.physics.navigation.ConstrainedDelaunay;
import org.jfzr.physics.navigation.NavigationMesh;
import org.jfzr.physics.navigation.Point2;

/**
 * Acceptance & regression test for {@link L117WallClipVerifier}.
 *
 * <p>Validates 100% detection of wall clips and >3x teleports, positive max wall-clip distance,
 * zero-miss NavMesh-only hole screening, packet-loss normalization, and <= 20 ms median latency on
 * a 98-triangle / 16-pillar mesh with 10,000 trajectory samples.
 */
public final class L117KinematicOutlierAnalyzerTest {
  private static final int SAMPLE_COUNT = 10_000;
  private static final double BASE_STEP_CAP = 0.8;
  private static final double NOMINAL_FRAME_MS = 50.0;
  private static final int WARMUP_RUNS = 15;
  private static final int MEASURED_RUNS = 25;

  private static int assertions;

  private L117KinematicOutlierAnalyzerTest() {}

  public static void main(String[] args) {
    ArenaFixture arena = build98Triangle16PillarArena();
    check(arena.mesh().triangles().size() == 98, "期望 98 个导航三角形，实际=" + arena.mesh().triangles().size());
    check(arena.boxes().size() == 16, "期望 16 个障碍柱，实际=" + arena.boxes().size());

    Config config = Config.defaults(BASE_STEP_CAP, NOMINAL_FRAME_MS);
    testTenThousandPointsWithViolationsAndLatency(arena, config);
    testCleanCorridorZeroFalsePositives(arena, config);
    testNavMeshOnlyZeroMissHoleDetection(arena, config);
    testBoxesOnlyClipDetection(arena, config);
    testPacketLossAndChordRatio(arena, config);
    testEdgeCases(arena, config);

    System.out.printf(Locale.ROOT, "L117KinematicOutlierAnalyzerTest PASSED (%d assertions)%n", assertions);
  }

  private static void testTenThousandPointsWithViolationsAndLatency(ArenaFixture arena, Config config) {
    List<Sample> trajectory = buildSafeCorridorTrajectory(SAMPLE_COUNT);
    Set<Integer> expectedWallClips = new HashSet<>();
    Set<Integer> expectedTeleports = new HashSet<>();

    // 注入 5 处穿墙违例（直接在合法走廊附近向相邻障碍柱穿墙，再恢复回走廊，避免附带误跳）
    // 柱子中心在 (10,10), (30,10), (50,10), (70,10) 范围 [cx-2, cx+2] x [8, 12]
    // 合法走廊在 z = 20.0，我们先平滑走到柱边再跨柱穿墙
    injectPillarClipAtCorridor(trajectory, 1200, 10.0, 7.5, 10.0, 12.5); // 穿柱(8..12, 8..12), 距离 5.0m (>3x)
    expectedWallClips.add(1200);
    expectedTeleports.add(1200);

    injectPillarClipAtCorridor(trajectory, 2600, 30.0, 7.5, 30.0, 12.5); // 穿柱(28..32, 8..12), 距离 5.0m (>3x)
    expectedWallClips.add(2600);
    expectedTeleports.add(2600);

    injectPillarClipAtCorridor(trajectory, 4100, 50.0, 7.5, 50.0, 12.5); // 穿柱(48..52, 8..12), 距离 5.0m (>3x)
    expectedWallClips.add(4100);
    expectedTeleports.add(4100);

    // 2 处微步斜切柱角穿墙（位移 ~1.8m < 2.4m，不触发 3x 瞬移，检验纯穿墙零漏检）
    injectPillarClipAtCorridor(trajectory, 5800, 67.6, 8.5, 69.2, 7.6); // 斜切柱(68..72, 8..12) 左下角
    expectedWallClips.add(5800);

    injectPillarClipAtCorridor(trajectory, 7400, 47.6, 11.5, 49.2, 12.4); // 斜切柱(48..52, 8..12) 左上角
    expectedWallClips.add(7400);

    // 注入 4 处合法走廊内单帧 > 3x 技能上限的纯瞬移（不穿墙）
    int[] pureTeleportIndices = {1800, 3300, 6400, 8800};
    for (int idx : pureTeleportIndices) {
      Sample base = trajectory.get(idx);
      double targetX = base.x() + 3.2 <= 84.0 ? base.x() + 3.2 : base.x() - 3.2;
      trajectory.set(idx + 1, new Sample(base.timestampMs() + 50L, targetX, base.y(), base.z()));
      expectedTeleports.add(idx);
    }

    L117WallClipVerifier verifier = new L117WallClipVerifier(arena.mesh(), arena.boxes(), config);
    VerificationReport report = verifier.verify(trajectory);

    check(report.totalSegments() == SAMPLE_COUNT - 1, "总段数应为 9999");
    check(report.wallClipViolationCount() >= expectedWallClips.size(), "穿墙检出数不足: " + report.wallClipViolationCount());
    check(report.teleportViolationCount() >= expectedTeleports.size(), "瞬移检出数不足: " + report.teleportViolationCount());
    check(report.maxWallClipDistance() > 3.9, "最大穿障距离应接近 4m 柱宽，实际=" + report.maxWallClipDistance());
    check(report.tier2ExactChecks() < 500, "一级粗筛应过滤绝大多数正常段，实际 Tier2=" + report.tier2ExactChecks());

    Set<Integer> detectedWallClips = new HashSet<>();
    Set<Integer> detectedTeleports = new HashSet<>();
    for (Violation v : report.violations()) {
      if (v.kind() == ViolationKind.WALL_CLIP || v.kind() == ViolationKind.TELEPORT_AND_WALL_CLIP) {
        detectedWallClips.add(v.startIndex());
      }
      if (v.kind() == ViolationKind.TELEPORT_EXCEEDS_CAP || v.kind() == ViolationKind.TELEPORT_AND_WALL_CLIP) {
        detectedTeleports.add(v.startIndex());
      }
    }
    check(detectedWallClips.containsAll(expectedWallClips), "穿墙漏检: expected=" + expectedWallClips + " got=" + detectedWallClips);
    check(detectedTeleports.containsAll(expectedTeleports), "瞬移漏检: expected=" + expectedTeleports + " got=" + detectedTeleports);

    // JIT 预热 + 25 次实测中位耗时（须 <= 20 ms）
    for (int i = 0; i < WARMUP_RUNS; i++) {
      verifier.verify(trajectory);
    }
    long[] nanos = new long[MEASURED_RUNS];
    for (int i = 0; i < MEASURED_RUNS; i++) {
      long start = System.nanoTime();
      VerificationReport r = verifier.verify(trajectory);
      nanos[i] = System.nanoTime() - start;
      check(r.wallClipViolationCount() >= expectedWallClips.size(), "基准运行结果一致");
    }
    Arrays.sort(nanos);
    double medianMs = nanos[MEASURED_RUNS / 2] / 1_000_000.0;
    double p95Ms = nanos[(int) Math.ceil(0.95 * MEASURED_RUNS) - 1] / 1_000_000.0;
    System.out.printf(
        Locale.ROOT,
        "[L117 Benchmark] 98-tri/16-pillar 10,000-pt: median=%.3f ms, p95=%.3f ms, tier1=%d, tier2=%d, maxClipDist=%.3f m%n",
        medianMs,
        p95Ms,
        report.tier1Candidates(),
        report.tier2ExactChecks(),
        report.maxWallClipDistance());
    check(medianMs <= 20.0, "10,000 点中位耗时超 20 ms 预算: " + medianMs + " ms");
  }

  private static void testCleanCorridorZeroFalsePositives(ArenaFixture arena, Config config) {
    List<Sample> clean = buildSafeCorridorTrajectory(SAMPLE_COUNT);
    L117WallClipVerifier verifier = new L117WallClipVerifier(arena.mesh(), arena.boxes(), config);
    for (int i = 0; i < WARMUP_RUNS; i++) {
      verifier.verify(clean);
    }
    long[] nanos = new long[MEASURED_RUNS];
    VerificationReport report = null;
    for (int i = 0; i < MEASURED_RUNS; i++) {
      long start = System.nanoTime();
      report = verifier.verify(clean);
      nanos[i] = System.nanoTime() - start;
    }
    Arrays.sort(nanos);
    double medianMs = nanos[MEASURED_RUNS / 2] / 1_000_000.0;
    check(report.violations().isEmpty(), "合法 10,000 点走廊轨迹应零误报，实际=" + report.violations().size());
    check(report.maxWallClipDistance() == 0.0, "合法轨迹最大穿障距离应为 0");
    check(medianMs <= 15.0, "合法 10,000 点中位耗时应 <= 15 ms，实际=" + medianMs + " ms");
    System.out.printf(
        Locale.ROOT,
        "[L117 Clean] 10,000-pt clean corridor: median=%.3f ms, tier2=%d, violations=0%n",
        medianMs,
        report.tier2ExactChecks());
  }

  private static void testNavMeshOnlyZeroMissHoleDetection(ArenaFixture arena, Config config) {
    List<Sample> trajectory = buildSafeCorridorTrajectory(500);
    injectWallClip(trajectory, 100, 7.5, 10.0, 12.5, 10.0);
    injectWallClip(trajectory, 250, 27.6, 28.5, 29.2, 27.6);
    injectWallClip(trajectory, 400, 47.5, 50.0, 52.5, 50.0);

    // 不传 boxes（传 null），依赖边界边 double[] AABB 预筛 + PathSafety 精确复核
    VerificationReport report = L117WallClipVerifier.verify(trajectory, arena.mesh(), null, config);
    Set<Integer> clips = new HashSet<>();
    for (Violation v : report.violations()) {
      if (v.kind() == ViolationKind.WALL_CLIP || v.kind() == ViolationKind.TELEPORT_AND_WALL_CLIP) {
        clips.add(v.startIndex());
      }
    }
    check(clips.containsAll(Set.of(100, 250, 400)), "纯 NavMesh 洞穴穿墙漏检: " + clips);
    check(report.maxWallClipDistance() > 3.9, "纯 NavMesh 穿洞跨度应 > 3.9m，实际=" + report.maxWallClipDistance());
  }

  private static void testBoxesOnlyClipDetection(ArenaFixture arena, Config config) {
    List<Sample> trajectory = List.of(
        new Sample(0, 7.0, 0.0, 10.0),
        new Sample(50, 13.0, 0.0, 10.0),
        new Sample(100, 13.2, 0.0, 10.0));
    VerificationReport report = L117WallClipVerifier.verify(trajectory, null, arena.boxes(), config);
    check(report.wallClipViolationCount() == 1, "纯 Box 穿柱应检出 1 次");
    check(report.violations().get(0).hitBoxId() == 0, "命中柱 ID 应为 0");
    check(report.maxWallClipDistance() >= 3.99, "纯 Box 穿透弦长应 >= 4.0m，实际=" + report.maxWallClipDistance());
  }

  private static void testPacketLossAndChordRatio(ArenaFixture arena, Config config) {
    // 2 帧丢包 (100ms = 2 * 50ms)，effectiveCap = 1.6m，步长 2.0m (< 3 * 1.6 = 4.8m) 不应误判瞬移
    List<Sample> packetLoss = List.of(
        new Sample(0, 20.0, 0.0, 20.0),
        new Sample(100, 22.0, 0.0, 20.0),
        new Sample(150, 22.4, 0.0, 20.0));
    VerificationReport okReport = L117WallClipVerifier.verify(packetLoss, arena.mesh(), arena.boxes(), config);
    check(okReport.teleportViolationCount() == 0, "合理丢包跨度归一化不应误判瞬移");

    // 折返抖动验证弦长/折线比量化
    List<Sample> jitter = new ArrayList<>();
    for (int i = 0; i < 12; i++) {
      double x = (i % 2 == 0) ? 20.0 : 20.5;
      jitter.add(new Sample(i * 50L, x, 0.0, 20.0));
    }
    VerificationReport jitterReport = L117WallClipVerifier.verify(jitter, arena.mesh(), arena.boxes(), config);
    check(jitterReport.minChordPolylineRatio() < 0.25, "折返轨迹最小弦长/折线比应显著低于 0.25");
  }

  private static void testEdgeCases(ArenaFixture arena, Config config) {
    L117WallClipVerifier verifier = new L117WallClipVerifier(arena.mesh(), arena.boxes(), config);
    check(verifier.verify(List.of()).totalSegments() == 0, "空轨迹应返回 0 段");
    check(verifier.verify(List.of(new Sample(0, 20.0, 0.0, 20.0))).totalSegments() == 0, "单点轨迹应返回 0 段");

    boolean threw = false;
    try {
      Config.defaults(-1.0, 50.0);
    } catch (IllegalArgumentException expected) {
      threw = true;
    }
    check(threw, "非法配置应抛出 IllegalArgumentException");
  }

  private static void injectPillarClipAtCorridor(
      List<Sample> trajectory, int index, double x0, double z0, double x1, double z1) {
    injectWallClip(trajectory, index, x0, z0, x1, z1);
  }

  private static void injectWallClip(
      List<Sample> trajectory, int index, double x0, double z0, double x1, double z1) {
    long t0 = trajectory.get(index).timestampMs();
    trajectory.set(index, new Sample(t0, x0, 0.0, z0));
    trajectory.set(index + 1, new Sample(t0 + 50L, x1, 0.0, z1));
    if (index + 2 < trajectory.size()) {
      Sample next = trajectory.get(index + 2);
      trajectory.set(index + 2, new Sample(next.timestampMs(), x1 + 0.1, 0.0, z1));
    }
  }

  private static List<Sample> buildSafeCorridorTrajectory(int count) {
    // 沿安全走廊 (z = 20.0 与 x = 20.0, 40.0, 60.0, 80.0 等远离所有柱子的直线) 往返平滑移动
    List<Sample> samples = new ArrayList<>(count);
    double x = 16.0;
    double z = 20.0;
    double dir = 1.0;
    double step = 0.35;
    for (int i = 0; i < count; i++) {
      samples.add(new Sample(i * 50L, x, 0.0, z));
      x += dir * step;
      if (x >= 84.0) {
        x = 84.0;
        dir = -1.0;
      } else if (x <= 16.0) {
        x = 16.0;
        dir = 1.0;
      }
    }
    return samples;
  }

  private record ArenaFixture(NavigationMesh mesh, List<Box> boxes) {}

  private static ArenaFixture build98Triangle16PillarArena() {
    List<Point2> outside = List.of(
        new Point2(0.0, 0.0),
        new Point2(100.0, 0.0),
        new Point2(100.0, 100.0),
        new Point2(0.0, 100.0));
    List<List<Point2>> holes = new ArrayList<>(16);
    List<Box> boxes = new ArrayList<>(16);
    int id = 0;
    for (int row = 0; row < 4; row++) {
      for (int col = 0; col < 4; col++) {
        double cx = col * 20.0 + 10.0;
        double cz = row * 20.0 + 10.0;
        double minX = cx - 2.0, maxX = cx + 2.0;
        double minZ = cz - 2.0, maxZ = cz + 2.0;
        holes.add(List.of(
            new Point2(minX, minZ),
            new Point2(maxX, minZ),
            new Point2(maxX, maxZ),
            new Point2(minX, maxZ)));
        boxes.add(new Box(id++, new Vec(minX, -1.0, minZ), new Vec(maxX, 5.0, maxZ)));
      }
    }
    NavigationMesh mesh = ConstrainedDelaunay.build(outside, holes, List.of());
    return new ArenaFixture(mesh, boxes);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    assertions++;
  }
}
