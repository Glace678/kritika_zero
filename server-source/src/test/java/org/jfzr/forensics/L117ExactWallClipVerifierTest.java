// 【模块职责】验证 L117ExactWallClipVerifier 的边界触点裁剪、NavMesh+Box 并集、微步累积穿透与万点性能门禁。
// 【上游入口与下游输出】独立 Java 21 回归测试入口 main()，覆盖 [2a]/[2b]/[2c] 复现场景、正常边界零误报与万点基准。
// 【线程模型与不变量】纯内存单线程确定性测试，固定随机种子 seed=117004，不修改任何存量代码或物理库。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁放宽 100.0 越界、7 次穿箱、>=10.0 累积穿透及 <=20ms 延迟验收门槛。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import org.jfzr.forensics.L117ExactWallClipVerifier.Config;
import org.jfzr.forensics.L117ExactWallClipVerifier.PenetrationReport;
import org.jfzr.forensics.L117ExactWallClipVerifier.StepViolation;
import org.jfzr.forensics.L117ForensicReport.AnomalySegment;
import org.jfzr.forensics.L117ForensicReport.AnomalyType;
import org.jfzr.forensics.L117WallClipVerifier.Sample;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.Vec;
import org.jfzr.physics.navigation.ConstrainedDelaunay;
import org.jfzr.physics.navigation.NavigationMesh;
import org.jfzr.physics.navigation.PathSafety;
import org.jfzr.physics.navigation.Point2;

/**
 * {@link L117ExactWallClipVerifier} 验收与回归测试。
 */
public final class L117ExactWallClipVerifierTest {
  private static final long BENCHMARK_SEED = 117_004L;
  private static final int BENCHMARK_POINTS = 10_000;
  private static final int WARMUP_RUNS = 5;
  private static final int MEASURED_RUNS = 5;

  private static int assertions;

  private L117ExactWallClipVerifierTest() {}

  public static void main(String[] args) {
    testBoundaryContactClipping2a();
    testNavMeshAndBoxUnion2b();
    testMicroStepCumulativePenetration2c();
    testTenThousandPointBenchmarkSeed117004();
    testCleanTrajectoryAndEdgeCases();
    System.out.printf(
        Locale.ROOT, "PASS L117ExactWallClipVerifierTest (%d assertions)%n", assertions);
  }

  private static void testBoundaryContactClipping2a() {
    NavigationMesh singleTri =
        ConstrainedDelaunay.build(
            List.of(new Point2(0.0, 0.0), new Point2(100.0, 0.0), new Point2(50.0, 100.0)),
            List.of(),
            List.of());
    L117ExactWallClipVerifier verifier = new L117ExactWallClipVerifier(singleTri, List.of());

    // exit(50,0 -> 50,-100): 起点落在网格底边上，终点严格在网格外
    List<L117TrajectorySample_PR1502> exitTraj =
        List.of(sample(0L, 50.0, 0.0, 0.0), sample(50L, 50.0, 0.0, -100.0));
    boolean exitInDomain =
        PathSafety.segmentInDomain(singleTri, new Point2(50.0, 0.0), new Point2(50.0, -100.0));
    PenetrationReport exitReport = verifier.verify(exitTraj);
    check(!exitInDomain, "[2a] PathSafety 应判定 exit(50,0->50,-100) 域外");
    check(exitReport.wallClipViolationCount() == 1, "[2a] exit 应检出 1 次穿障");
    check(
        Math.abs(exitReport.maxPenetrationDistance() - 100.0) < 1e-6,
        "[2a] exit 越界距离应接近 100.0，实际=" + exitReport.maxPenetrationDistance());
    check(exitReport.anomalies().size() == 1, "[2a] exit 应产出 1 个异常片段");
    check(
        exitReport.anomalies().get(0).type() == AnomalyType.OBSTACLE_PENETRATION,
        "[2a] exit 异常类型应为 OBSTACLE_PENETRATION");

    // enter(50,-100 -> 50,0): 起点在网格外，终点落在网格底边上
    List<L117TrajectorySample_PR1502> enterTraj =
        List.of(sample(0L, 50.0, 0.0, -100.0), sample(50L, 50.0, 0.0, 0.0));
    boolean enterInDomain =
        PathSafety.segmentInDomain(singleTri, new Point2(50.0, -100.0), new Point2(50.0, 0.0));
    PenetrationReport enterReport = verifier.verify(enterTraj);
    check(!enterInDomain, "[2a] PathSafety 应判定 enter(50,-100->50,0) 域外");
    check(enterReport.wallClipViolationCount() == 1, "[2a] enter 应检出 1 次穿障");
    check(
        Math.abs(enterReport.maxPenetrationDistance() - 100.0) < 1e-6,
        "[2a] enter 越界距离应接近 100.0，实际=" + enterReport.maxPenetrationDistance());
    check(enterReport.anomalies().size() == 1, "[2a] enter 应产出 1 个异常片段");

    // 沿合法边界 (0,0)->(100,0) 共线移动：必须 0 穿障（防误报）
    List<L117TrajectorySample_PR1502> legalEdge =
        List.of(sample(0L, 0.0, 0.0, 0.0), sample(50L, 100.0, 0.0, 0.0));
    boolean edgeInDomain =
        PathSafety.segmentInDomain(singleTri, new Point2(0.0, 0.0), new Point2(100.0, 0.0));
    PenetrationReport legalReport = verifier.verify(legalEdge);
    check(edgeInDomain, "[2a] PathSafety 应判定合法边界 (0,0)->(100,0) 在域内");
    check(legalReport.wallClipViolationCount() == 0, "[2a] 合法边界共线移动不应误报");
    check(legalReport.maxPenetrationDistance() == 0.0, "[2a] 合法边界穿障距离应为 0.0");
    check(legalReport.anomalies().isEmpty(), "[2a] 合法边界异常列表应为空");

    // 沿底边延伸越出 (50,0)->(150,0)：应精确检出 50.0 域外距离
    List<L117TrajectorySample_PR1502> extendEdge =
        List.of(sample(0L, 50.0, 0.0, 0.0), sample(50L, 150.0, 0.0, 0.0));
    PenetrationReport extendReport = verifier.verify(extendEdge);
    check(extendReport.wallClipViolationCount() == 1, "[2a] 边界延伸越界应检出 1 次穿障");
    check(
        Math.abs(extendReport.maxPenetrationDistance() - 50.0) < 1e-6,
        "[2a] 边界延伸越界距离应为 50.0，实际=" + extendReport.maxPenetrationDistance());
  }

  private static void testNavMeshAndBoxUnion2b() {
    NavigationMesh arenaMesh =
        ConstrainedDelaunay.build(
            List.of(
                new Point2(0.0, 0.0),
                new Point2(1_000.0, 0.0),
                new Point2(1_000.0, 1_000.0),
                new Point2(0.0, 1_000.0)),
            List.of(),
            List.of());
    Box doorBox = new Box(7, new Vec(200.0, -5.0, 180.0), new Vec(250.0, 50.0, 220.0));
    List<Box> boxes = List.of(doorBox);

    // 轨迹全程位于 2D 导航网格内部，沿 z=200 从 x=180 步进 10 穿过 Box(id=7, x∈[200,250])
    List<L117TrajectorySample_PR1502> samples = new ArrayList<>();
    List<Sample> wallClipSamples = new ArrayList<>();
    for (int i = 0; i <= 9; i++) {
      double x = 180.0 + i * 10.0;
      long ts = i * 50L;
      samples.add(sample(ts, x, 0.0, 200.0));
      wallClipSamples.add(new Sample(ts, x, 0.0, 200.0));
    }

    L117ExactWallClipVerifier verifier = new L117ExactWallClipVerifier(arenaMesh, boxes);
    PenetrationReport report = verifier.verify(samples);
    check(
        report.wallClipViolationCount() == 7,
        "[2b] 混合障碍穿箱步数应为 7，实际=" + report.wallClipViolationCount());
    check(
        report.maxStepPenetrationDistance() >= 10.0,
        "[2b] 单步最大穿障距离应 >= 10.0，实际=" + report.maxStepPenetrationDistance());
    check(
        report.maxPenetrationDistance() >= 10.0,
        "[2b] 最大穿障距离应 >= 10.0，实际=" + report.maxPenetrationDistance());
    check(report.anomalies().size() == 1, "[2b] 连续穿箱应合并产出 1 个异常片段");
    for (StepViolation v : report.stepViolations()) {
      check(!v.navMeshOutOfDomain(), "[2b] 2D 网格内穿箱不应误标 navMeshOutOfDomain");
      check(v.boxHit() && v.hitBoxId() == 7, "[2b] 每步均应命中 Box(id=7)");
    }

    PenetrationReport wallClipReport = verifier.verifyWallClipSamples(wallClipSamples);
    check(
        wallClipReport.wallClipViolationCount() == 7,
        "[2b] Sample 入口混合障碍穿箱步数应为 7，实际=" + wallClipReport.wallClipViolationCount());
    check(
        wallClipReport.maxPenetrationDistance() >= 10.0,
        "[2b] Sample 入口最大穿障距离应 >= 10.0，实际=" + wallClipReport.maxPenetrationDistance());
  }

  private static void testMicroStepCumulativePenetration2c() {
    Box wall = new Box(1, new Vec(10.0, -5.0, -5.0), new Vec(20.0, 5.0, 5.0));
    List<L117TrajectorySample_PR1502> microSteps = new ArrayList<>(301);
    for (int i = 0; i <= 300; i++) {
      double x = 9.0 + i * 0.04;
      microSteps.add(sample(i * 50L, x, 0.0, 0.0));
    }

    Config config = Config.defaults();
    PenetrationReport report =
        L117ExactWallClipVerifier.verify(microSteps, config, null, List.of(wall));
    check(
        report.maxStepPenetrationDistance() <= config.stepPenetrationTolerance(),
        "[2c] 单步穿透应 <= 0.05 容差，实际=" + report.maxStepPenetrationDistance());
    check(!report.anomalies().isEmpty(), "[2c] 0.04/tick 微步穿墙必须检出至少 1 个异常片段");
    AnomalySegment seg = report.anomalies().get(0);
    check(seg.type() == AnomalyType.OBSTACLE_PENETRATION, "[2c] 异常类型应为 OBSTACLE_PENETRATION");
    check(
        report.maxCumulativePenetrationDistance() >= 10.0,
        "[2c] 累积穿透深度应 >= 10.0，实际=" + report.maxCumulativePenetrationDistance());
    check(
        seg.maxPenetrationDistance() >= 10.0,
        "[2c] 异常片段穿透深度应 >= 10.0，实际=" + seg.maxPenetrationDistance());
    check(!seg.reproducibleSliceIndices().isEmpty(), "[2c] 异常片段可复现索引切片不可为空");

    // 同步验证 NavMesh 微步域外累积穿透（20 步 * 0.04 = 0.8 > 0.5）
    NavigationMesh tri =
        ConstrainedDelaunay.build(
            List.of(new Point2(0.0, 0.0), new Point2(100.0, 0.0), new Point2(50.0, 100.0)),
            List.of(),
            List.of());
    List<L117TrajectorySample_PR1502> navMicro = new ArrayList<>(25);
    for (int i = 0; i <= 20; i++) {
      navMicro.add(sample(i * 50L, 50.0, 0.0, -i * 0.04));
    }
    PenetrationReport navMicroReport =
        L117ExactWallClipVerifier.verify(navMicro, config, tri, List.of());
    check(!navMicroReport.anomalies().isEmpty(), "[2c] NavMesh 0.04/tick 微步出界应触发累积告警");
    check(
        navMicroReport.maxCumulativePenetrationDistance() >= 0.79,
        "[2c] NavMesh 累积出界深度应接近 0.8，实际="
            + navMicroReport.maxCumulativePenetrationDistance());
  }

  private static void testTenThousandPointBenchmarkSeed117004() {
    ArenaFixture arena = build98Triangle16PillarArena();
    check(
        arena.mesh().triangles().size() == 98,
        "基准导航网格应为 98 个三角形，实际=" + arena.mesh().triangles().size());
    check(arena.boxes().size() == 16, "基准障碍物应为 16 根柱体，实际=" + arena.boxes().size());

    List<L117TrajectorySample_PR1502> trajectory =
        buildBenchmarkTrajectory(new Random(BENCHMARK_SEED), BENCHMARK_POINTS);
    Set<Integer> injectedIndices = injectFiveWallClips(trajectory);

    L117ExactWallClipVerifier verifier =
        new L117ExactWallClipVerifier(arena.mesh(), arena.boxes(), Config.defaults());

    PenetrationReport initial = verifier.verify(trajectory);
    Set<Integer> detectedStarts = new HashSet<>();
    for (StepViolation v : initial.stepViolations()) {
      detectedStarts.add(v.startIndex());
    }
    check(
        detectedStarts.containsAll(injectedIndices),
        "万点基准 5 处注入穿障必须 5/5 全部检出: expected=" + injectedIndices + " got=" + detectedStarts);
    check(
        initial.anomalies().size() >= 5,
        "万点基准应检出至少 5 个穿障异常片段，实际=" + initial.anomalies().size());

    for (int w = 0; w < WARMUP_RUNS; w++) {
      verifier.verify(trajectory);
    }
    double[] timesMs = new double[MEASURED_RUNS];
    for (int r = 0; r < MEASURED_RUNS; r++) {
      long t0 = System.nanoTime();
      PenetrationReport report = verifier.verify(trajectory);
      long t1 = System.nanoTime();
      check(report.equals(initial), "基准多次执行结果必须确定性一致");
      timesMs[r] = (t1 - t0) / 1_000_000.0;
    }
    Arrays.sort(timesMs);
    double medianMs = timesMs[MEASURED_RUNS / 2];
    System.out.printf(
        Locale.ROOT,
        "[L117Exact Benchmark] seed=%d 98-tri/16-pillar 10k-pt: median=%.3f ms, violations=%d, anomalies=%d%n",
        BENCHMARK_SEED,
        medianMs,
        initial.wallClipViolationCount(),
        initial.anomalies().size());
    check(medianMs <= 20.0, "10,000 点轨迹中位耗时超过 20 ms 门槛: " + medianMs + " ms");
  }

  private static void testCleanTrajectoryAndEdgeCases() {
    ArenaFixture arena = build98Triangle16PillarArena();
    L117ExactWallClipVerifier verifier =
        new L117ExactWallClipVerifier(arena.mesh(), arena.boxes(), Config.defaults());

    List<L117TrajectorySample_PR1502> clean =
        buildBenchmarkTrajectory(new Random(BENCHMARK_SEED), BENCHMARK_POINTS);
    PenetrationReport cleanReport = verifier.verify(clean);
    check(!cleanReport.hasViolations(), "正常走廊 10,000 点轨迹应保持 0 穿障误报");
    check(cleanReport.maxPenetrationDistance() == 0.0, "正常轨迹最大穿障距离应为 0.0");

    check(verifier.verify(List.of()).totalSegments() == 0, "空轨迹段数应为 0");
    check(
        verifier.verify(List.of(sample(0L, 20.0, 0.0, 20.0))).totalSegments() == 0,
        "单点轨迹段数应为 0");

    expectIllegal(
        () -> new Config(-0.1, 0.5, Config.defaults().hullHalfExtents(), 64), "负单步容差");
    expectIllegal(
        () -> new Config(0.05, -0.5, Config.defaults().hullHalfExtents(), 64), "负累积容差");
    expectIllegal(() -> new Config(0.05, 0.5, new Vec(-0.1, 0.1, 0.1), 64), "负碰撞半宽");
    expectIllegal(() -> new Config(0.05, 0.5, Config.defaults().hullHalfExtents(), 1), "过小切片上限");
  }

  private static List<L117TrajectorySample_PR1502> buildBenchmarkTrajectory(
      Random rng, int count) {
    List<L117TrajectorySample_PR1502> samples = new ArrayList<>(count);
    double x = 16.0;
    double z = 20.0;
    double dir = 1.0;
    for (int i = 0; i < count; i++) {
      double jitterZ = (rng.nextDouble() - 0.5) * 0.2;
      samples.add(sample(i * 50L, x, 0.0, z + jitterZ));
      x += dir * (0.30 + rng.nextDouble() * 0.10);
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

  private static Set<Integer> injectFiveWallClips(List<L117TrajectorySample_PR1502> trajectory) {
    Set<Integer> indices = new HashSet<>();
    injectIsolatedClip(trajectory, 1_200, 14.0, 10.0, 7.5, 10.0, 12.5);
    indices.add(1_200);
    injectIsolatedClip(trajectory, 2_600, 34.0, 30.0, 7.5, 30.0, 12.5);
    indices.add(2_600);
    injectIsolatedClip(trajectory, 4_100, 54.0, 50.0, 7.5, 50.0, 12.5);
    indices.add(4_100);
    injectIsolatedClip(trajectory, 5_800, 64.0, 67.6, 8.5, 69.2, 7.6);
    indices.add(5_800);
    injectIsolatedClip(trajectory, 7_400, 44.0, 47.6, 11.5, 49.2, 12.4);
    indices.add(7_400);
    return indices;
  }

  private static void injectIsolatedClip(
      List<L117TrajectorySample_PR1502> trajectory,
      int idx,
      double safeX,
      double x0,
      double z0,
      double x1,
      double z1) {
    long tPrev = trajectory.get(idx - 1).tsServerMs();
    long t0 = trajectory.get(idx).tsServerMs();
    long tNext = trajectory.get(idx + 2).tsServerMs();
    trajectory.set(idx - 1, sample(tPrev, safeX, 0.0, z0));
    trajectory.set(idx, sample(t0, x0, 0.0, z0));
    trajectory.set(idx + 1, sample(t0 + 50L, x1, 0.0, z1));
    trajectory.set(idx + 2, sample(tNext, safeX, 0.0, 15.0));
  }

  private record ArenaFixture(NavigationMesh mesh, List<Box> boxes) {}

  private static ArenaFixture build98Triangle16PillarArena() {
    List<Point2> outside =
        List.of(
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
        holes.add(
            List.of(
                new Point2(minX, minZ),
                new Point2(maxX, minZ),
                new Point2(maxX, maxZ),
                new Point2(minX, maxZ)));
        boxes.add(new Box(id++, new Vec(minX, -1.0, minZ), new Vec(maxX, 5.0, maxZ)));
      }
    }
    return new ArenaFixture(ConstrainedDelaunay.build(outside, holes, List.of()), boxes);
  }

  private static L117TrajectorySample_PR1502 sample(long tsMs, double x, double y, double z) {
    return new L117TrajectorySample_PR1502(tsMs, tsMs, x, y, z, 600.0, 0, 50);
  }

  private static void expectIllegal(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("预期抛出 IllegalArgumentException: " + label);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
    assertions++;
  }
}
