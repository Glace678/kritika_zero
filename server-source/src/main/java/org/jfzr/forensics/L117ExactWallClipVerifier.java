// 【模块职责】提供精确的离线穿障校验器，修复导航网格半平面边界触点裁剪、跨帧微步累积穿透与三维障碍盒逻辑并集。
// 【上游入口与下游输出】离线取证或回归测试传入只读轨迹、可选导航网格与三维障碍盒，输出逐帧违例与合并后的穿障异常片段。
// 【线程模型与不变量】实例构建后完全不可变且线程安全；单次校验状态与 BVH 工作区均为调用局部变量，只读调用物理库。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁放宽边界退化裁剪与逻辑并集语义；修改后运行 L117ExactWallClipVerifierTest。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import org.jfzr.forensics.L117ForensicReport.AnomalySegment;
import org.jfzr.forensics.L117ForensicReport.AnomalyType;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.Vec;
import org.jfzr.physics.geometry.LegacySweptScene;
import org.jfzr.physics.geometry.SahBvh;
import org.jfzr.physics.navigation.NavigationMesh;
import org.jfzr.physics.navigation.NavigationMesh.Triangle;
import org.jfzr.physics.navigation.PathSafety;
import org.jfzr.physics.navigation.Point2;

/**
 * 精确只读离线穿障校验器，补齐半平面边界触点退化裁剪、跨帧微步累积穿透以及
 * {@link NavigationMesh} 与 3D {@link Box} CCD 逻辑并集校验三处盲区。
 */
public final class L117ExactWallClipVerifier {
  public static final double DEFAULT_STEP_TOLERANCE = 0.05;
  public static final double DEFAULT_CUMULATIVE_TOLERANCE = 0.5;
  public static final Vec DEFAULT_HULL_HALF_EXTENTS = new Vec(0.2, 0.35, 0.2);
  public static final int DEFAULT_MAX_SLICE_POINTS = 128;

  private static final double ORIENT_EPS = 1e-9;
  private static final double PEN_EPS = 1e-6;
  private static final double MIN_SEG_LEN = 1e-9;
  private static final int BVH_THRESHOLD = 16;

  public record Config(
      double stepPenetrationTolerance,
      double cumulativePenetrationTolerance,
      Vec hullHalfExtents,
      int maxSlicePoints) {
    public Config {
      requireNonNegativeFinite(stepPenetrationTolerance, "stepPenetrationTolerance");
      requireNonNegativeFinite(cumulativePenetrationTolerance, "cumulativePenetrationTolerance");
      if (hullHalfExtents == null
          || hullHalfExtents.x() < 0.0
          || hullHalfExtents.y() < 0.0
          || hullHalfExtents.z() < 0.0) {
        throw new IllegalArgumentException("hullHalfExtents 必须为非负三维向量");
      }
      if (maxSlicePoints < 2) {
        throw new IllegalArgumentException("maxSlicePoints 必须 >= 2");
      }
    }

    public static Config defaults() {
      return new Config(
          DEFAULT_STEP_TOLERANCE, DEFAULT_CUMULATIVE_TOLERANCE,
          DEFAULT_HULL_HALF_EXTENTS, DEFAULT_MAX_SLICE_POINTS);
    }

    public static Config fromForensicConfig(L117ForensicConfig config) {
      Objects.requireNonNull(config, "config 不可为空");
      return new Config(
          config.obstaclePenetrationTolerance(), DEFAULT_CUMULATIVE_TOLERANCE,
          config.hullHalfExtents(), config.maxSlicePoints());
    }
  }

  public record StepViolation(
      int startIndex, int endIndex, boolean navMeshOutOfDomain, boolean boxHit, int hitBoxId,
      double navPenetrationDistance, double boxPenetrationDistance, double stepPenetrationDistance) {}

  public record PenetrationReport(
      int totalSegments, int wallClipViolationCount, double maxStepPenetrationDistance,
      double maxCumulativePenetrationDistance, double maxPenetrationDistance,
      List<StepViolation> stepViolations, List<AnomalySegment> anomalies) {
    public PenetrationReport {
      stepViolations = List.copyOf(stepViolations);
      anomalies = List.copyOf(anomalies);
    }

    public boolean hasViolations() {
      return wallClipViolationCount > 0 || !anomalies.isEmpty();
    }
  }

  private record Interval(double start, double end) {}

  private final Config config;
  private final NavMeshAccelerator navAcc;
  private final BoxAccelerator boxAcc;

  public L117ExactWallClipVerifier(NavigationMesh navMesh, List<Box> obstacles) {
    this(navMesh, obstacles, Config.defaults());
  }

  public L117ExactWallClipVerifier(NavigationMesh navMesh, List<Box> obstacles, Config config) {
    this.config = Objects.requireNonNull(config, "config 不可为空");
    boolean hasNav = navMesh != null && !navMesh.triangles().isEmpty();
    boolean hasBoxes = obstacles != null && !obstacles.isEmpty();
    this.navAcc = hasNav ? new NavMeshAccelerator(navMesh) : null;
    this.boxAcc = hasBoxes ? new BoxAccelerator(obstacles, config.hullHalfExtents()) : null;
  }

  public static PenetrationReport verify(
      List<L117TrajectorySample_PR1502> samples, L117ForensicConfig config,
      NavigationMesh navMesh, List<Box> obstacles) {
    return verify(samples, Config.fromForensicConfig(config), navMesh, obstacles);
  }

  public static PenetrationReport verify(
      List<L117TrajectorySample_PR1502> samples, Config config,
      NavigationMesh navMesh, List<Box> obstacles) {
    return new L117ExactWallClipVerifier(navMesh, obstacles, config).verify(samples);
  }

  public static PenetrationReport verifyWallClipSamples(
      List<L117WallClipVerifier.Sample> samples, NavigationMesh navMesh,
      List<Box> obstacles, Config config) {
    return new L117ExactWallClipVerifier(navMesh, obstacles, config).verifyWallClipSamples(samples);
  }

  public PenetrationReport verify(List<L117TrajectorySample_PR1502> samples) {
    Objects.requireNonNull(samples, "samples 不可为空");
    int n = samples.size();
    if (n < 2) {
      return emptyReport(0);
    }
    long[] ts = new long[n];
    double[] coords = new double[n * 3];
    for (int i = 0; i < n; i++) {
      L117TrajectorySample_PR1502 s = Objects.requireNonNull(samples.get(i), "样本不可为空");
      ts[i] = s.tsServerMs();
      coords[i * 3] = s.x();
      coords[i * 3 + 1] = s.y();
      coords[i * 3 + 2] = s.z();
    }
    return scanTrajectory(ts, coords);
  }

  public PenetrationReport verifyWallClipSamples(List<L117WallClipVerifier.Sample> samples) {
    Objects.requireNonNull(samples, "samples 不可为空");
    int n = samples.size();
    if (n < 2) {
      return emptyReport(0);
    }
    long[] ts = new long[n];
    double[] coords = new double[n * 3];
    for (int i = 0; i < n; i++) {
      L117WallClipVerifier.Sample s = Objects.requireNonNull(samples.get(i), "样本不可为空");
      ts[i] = Math.max(0L, s.timestampMs());
      coords[i * 3] = s.x();
      coords[i * 3 + 1] = s.y();
      coords[i * 3 + 2] = s.z();
    }
    return scanTrajectory(ts, coords);
  }

  private PenetrationReport scanTrajectory(long[] ts, double[] coords) {
    int totalSegments = ts.length - 1;
    if (navAcc == null && boxAcc == null) {
      return emptyReport(totalSegments);
    }
    int[] cachedTri = {navAcc != null ? navAcc.locate(coords[0], coords[2]) : -1};
    SahBvh.Workspace workspace = boxAcc != null ? boxAcc.newWorkspace() : null;
    ScanState st = new ScanState();
    int[] boxHitOut = {-1};
    for (int i = 0; i < totalSegments; i++) {
      int a = i * 3;
      int b = a + 3;
      double navPen = navAcc != null
          ? navAcc.uncoveredDistance(coords[a], coords[a + 2], coords[b], coords[b + 2], cachedTri)
          : 0.0;
      boxHitOut[0] = -1;
      double boxPen = boxAcc != null
          ? boxAcc.penetration(
              coords[a], coords[a + 1], coords[a + 2],
              coords[b], coords[b + 1], coords[b + 2], workspace, boxHitOut)
          : 0.0;
      recordStep(st, ts, i, navPen, boxPen, boxHitOut[0]);
    }
    flushSegment(st, ts, totalSegments);
    double maxPen = Math.max(st.globalMaxStepPen, st.globalMaxCumulativePen);
    return new PenetrationReport(
        totalSegments, st.stepViolations.size(), st.globalMaxStepPen,
        st.globalMaxCumulativePen, maxPen, st.stepViolations, st.anomalies);
  }

  private void recordStep(
      ScanState st, long[] ts, int segIdx, double navPen, double boxPen, int hitBoxId) {
    boolean navOut = navPen > PEN_EPS;
    boolean boxHit = hitBoxId >= 0 && boxPen > PEN_EPS;
    double stepPen = Math.max(navPen, boxPen);
    st.globalMaxStepPen = Math.max(st.globalMaxStepPen, stepPen);
    if (!navOut && !boxHit) {
      flushSegment(st, ts, segIdx);
      return;
    }
    st.stepViolations.add(
        new StepViolation(segIdx, segIdx + 1, navOut, boxHit, hitBoxId, navPen, boxPen, stepPen));
    int sourceKey = boxHit ? hitBoxId : -1;
    if (st.segStart >= 0 && st.activeSourceKey != sourceKey) {
      flushSegment(st, ts, segIdx);
    }
    st.accumulate(segIdx, sourceKey, stepPen, config);
  }

  private void flushSegment(ScanState st, long[] ts, int endIdx) {
    if (st.segStart < 0) {
      return;
    }
    if (st.segTriggered) {
      double reportedPen = Math.max(st.segStepMaxPen, st.segCumulativePen);
      st.globalMaxCumulativePen = Math.max(st.globalMaxCumulativePen, st.segCumulativePen);
      long startMs = ts[st.segStart];
      long endMs = Math.max(startMs, ts[endIdx]);
      List<Integer> slice = buildSliceIndices(st.segStart, endIdx, config.maxSlicePoints());
      st.anomalies.add(
          new AnomalySegment(
              AnomalyType.OBSTACLE_PENETRATION, startMs, endMs, st.segStart, endIdx,
              1.0, 1.0, 1.0, reportedPen, st.segCumulativePen, slice));
    }
    st.resetSegment();
  }

  private static List<Integer> buildSliceIndices(int startIdx, int endIdx, int maxPoints) {
    int count = endIdx - startIdx + 1;
    int target = Math.min(count, maxPoints);
    List<Integer> indices = new ArrayList<>(target);
    if (count <= maxPoints) {
      for (int i = startIdx; i <= endIdx; i++) {
        indices.add(i);
      }
      return List.copyOf(indices);
    }
    double step = (double) (count - 1) / (double) (maxPoints - 1);
    for (int k = 0; k < maxPoints; k++) {
      indices.add(Math.min(startIdx + (int) Math.round(k * step), endIdx));
    }
    return List.copyOf(indices);
  }

  private static PenetrationReport emptyReport(int totalSegments) {
    return new PenetrationReport(totalSegments, 0, 0.0, 0.0, 0.0, List.of(), List.of());
  }

  private static void requireNonNegativeFinite(double value, String name) {
    if (!Double.isFinite(value) || value < 0.0) {
      throw new IllegalArgumentException(name + " 必须为非负有限数: " + value);
    }
  }

  static boolean clipHalfPlane(
      double lx, double lz, double rx, double rz,
      double ax, double az, double bx, double bz, double[] tRange) {
    double sa = cross(lx, lz, rx, rz, ax, az);
    double sb = cross(lx, lz, rx, rz, bx, bz);
    if (sa < -ORIENT_EPS && sb < -ORIENT_EPS) {
      return false;
    }
    if (sa < -ORIENT_EPS) {
      double t = sb <= ORIENT_EPS ? 1.0 : sa / (sa - sb);
      tRange[0] = Math.max(tRange[0], t);
    } else if (sb < -ORIENT_EPS) {
      double t = sa <= ORIENT_EPS ? 0.0 : sa / (sa - sb);
      tRange[1] = Math.min(tRange[1], t);
    }
    return tRange[0] <= tRange[1] + ORIENT_EPS;
  }

  private static double cross(double ax, double az, double bx, double bz, double px, double pz) {
    return (bx - ax) * (pz - az) - (bz - az) * (px - ax);
  }

  private static final class ScanState {
    final List<StepViolation> stepViolations = new ArrayList<>();
    final List<AnomalySegment> anomalies = new ArrayList<>();
    double globalMaxStepPen, globalMaxCumulativePen, segStepMaxPen, segCumulativePen;
    int segStart = -1, activeSourceKey = Integer.MIN_VALUE;
    boolean segTriggered;

    void accumulate(int segIdx, int sourceKey, double stepPen, Config config) {
      if (segStart < 0) {
        segStart = segIdx;
        activeSourceKey = sourceKey;
        segStepMaxPen = stepPen;
        segCumulativePen = stepPen;
      } else {
        segStepMaxPen = Math.max(segStepMaxPen, stepPen);
        segCumulativePen += stepPen;
      }
      if (stepPen > config.stepPenetrationTolerance()
          || segCumulativePen > config.cumulativePenetrationTolerance()) {
        segTriggered = true;
      }
    }

    void resetSegment() {
      segStart = -1;
      activeSourceKey = Integer.MIN_VALUE;
      segStepMaxPen = 0.0;
      segCumulativePen = 0.0;
      segTriggered = false;
    }
  }

  private static final class NavMeshAccelerator {
    private static final int STRIDE = 10;
    private final NavigationMesh mesh;
    private final int count;
    private final double[] data; // [x0, z0, x1, z1, x2, z2, minX, maxX, minZ, maxZ]

    NavMeshAccelerator(NavigationMesh mesh) {
      this.mesh = mesh;
      List<Triangle> tris = mesh.triangles();
      this.count = tris.size();
      this.data = new double[count * STRIDE];
      for (int i = 0; i < count; i++) {
        Triangle t = tris.get(i);
        int o = i * STRIDE;
        double ax = t.first().x(), az = t.first().y();
        double bx = t.second().x(), bz = t.second().y();
        double cx = t.third().x(), cz = t.third().y();
        data[o] = ax; data[o + 1] = az; data[o + 2] = bx; data[o + 3] = bz;
        data[o + 4] = cx; data[o + 5] = cz;
        data[o + 6] = Math.min(ax, Math.min(bx, cx));
        data[o + 7] = Math.max(ax, Math.max(bx, cx));
        data[o + 8] = Math.min(az, Math.min(bz, cz));
        data[o + 9] = Math.max(az, Math.max(bz, cz));
      }
    }

    boolean containsPoint(int tri, double px, double pz) {
      int o = tri * STRIDE;
      if (px < data[o + 6] - ORIENT_EPS || px > data[o + 7] + ORIENT_EPS
          || pz < data[o + 8] - ORIENT_EPS || pz > data[o + 9] + ORIENT_EPS) {
        return false;
      }
      return cross(data[o], data[o + 1], data[o + 2], data[o + 3], px, pz) >= -ORIENT_EPS
          && cross(data[o + 2], data[o + 3], data[o + 4], data[o + 5], px, pz) >= -ORIENT_EPS
          && cross(data[o + 4], data[o + 5], data[o], data[o + 1], px, pz) >= -ORIENT_EPS;
    }

    int locate(double px, double pz) {
      for (int i = 0; i < count; i++) {
        if (containsPoint(i, px, pz)) {
          return i;
        }
      }
      return -1;
    }

    double uncoveredDistance(double ax, double az, double bx, double bz, int[] cachedTri) {
      double segLen = Math.hypot(bx - ax, bz - az);
      if (segLen <= MIN_SEG_LEN) {
        return 0.0;
      }
      int last = cachedTri[0];
      if (last >= 0 && containsPoint(last, ax, az) && containsPoint(last, bx, bz)) {
        return 0.0;
      }
      int triA = locate(ax, az);
      if (triA >= 0 && containsPoint(triA, bx, bz)) {
        cachedTri[0] = triA;
        return 0.0;
      }
      int triB = locate(bx, bz);
      if (triB >= 0) {
        cachedTri[0] = triB;
      }
      double uncovered = segLen * Math.max(0.0, 1.0 - coveredFraction(ax, az, bx, bz));
      if (uncovered > PEN_EPS
          && PathSafety.segmentInDomain(mesh, new Point2(ax, az), new Point2(bx, bz))) {
        return 0.0;
      }
      return uncovered;
    }

    private double coveredFraction(double ax, double az, double bx, double bz) {
      double sMinX = Math.min(ax, bx) - ORIENT_EPS, sMaxX = Math.max(ax, bx) + ORIENT_EPS;
      double sMinZ = Math.min(az, bz) - ORIENT_EPS, sMaxZ = Math.max(az, bz) + ORIENT_EPS;
      List<Interval> intervals = new ArrayList<>(4);
      for (int i = 0; i < count; i++) {
        int o = i * STRIDE;
        if (data[o + 7] < sMinX || data[o + 6] > sMaxX || data[o + 9] < sMinZ || data[o + 8] > sMaxZ) {
          continue;
        }
        Interval interval = clipSegmentToTriangle(o, ax, az, bx, bz);
        if (interval != null) {
          intervals.add(interval);
        }
      }
      return mergeCoveredLength(intervals);
    }

    private Interval clipSegmentToTriangle(int o, double ax, double az, double bx, double bz) {
      double[] tRange = {0.0, 1.0};
      if (!clipHalfPlane(data[o], data[o + 1], data[o + 2], data[o + 3], ax, az, bx, bz, tRange)
          || !clipHalfPlane(data[o + 2], data[o + 3], data[o + 4], data[o + 5], ax, az, bx, bz, tRange)
          || !clipHalfPlane(data[o + 4], data[o + 5], data[o], data[o + 1], ax, az, bx, bz, tRange)) {
        return null;
      }
      double start = Math.max(0.0, Math.min(1.0, tRange[0]));
      return new Interval(start, Math.max(start, Math.min(1.0, tRange[1])));
    }

    private static double mergeCoveredLength(List<Interval> intervals) {
      if (intervals.isEmpty()) {
        return 0.0;
      }
      intervals.sort(Comparator.comparingDouble(Interval::start));
      double covered = 0.0, curStart = intervals.get(0).start(), curEnd = intervals.get(0).end();
      for (int i = 1; i < intervals.size(); i++) {
        Interval next = intervals.get(i);
        if (next.start() <= curEnd + ORIENT_EPS) {
          curEnd = Math.max(curEnd, next.end());
        } else {
          covered += Math.max(0.0, curEnd - curStart);
          curStart = next.start();
          curEnd = next.end();
        }
      }
      return Math.min(1.0, covered + Math.max(0.0, curEnd - curStart));
    }
  }

  private static final class BoxAccelerator {
    private final List<Box> boxes;
    private final Vec half;
    private final LegacySweptScene bvh;

    BoxAccelerator(List<Box> obstacles, Vec half) {
      this.boxes = List.copyOf(obstacles);
      this.half = half;
      this.bvh = this.boxes.size() >= BVH_THRESHOLD ? new LegacySweptScene(this.boxes) : null;
    }

    SahBvh.Workspace newWorkspace() {
      return bvh != null ? bvh.workspace() : null;
    }

    double penetration(
        double ax, double ay, double az, double bx, double by, double bz,
        SahBvh.Workspace workspace, int[] hitBoxIdOut) {
      double dx = bx - ax, dy = by - ay, dz = bz - az;
      double segLen = Math.sqrt(dx * dx + dy * dy + dz * dz);
      if (segLen <= MIN_SEG_LEN) {
        return 0.0;
      }
      Vec origin = new Vec(ax, ay, az);
      Vec delta = new Vec(dx, dy, dz);
      SweptColliderCCD.Hit hit = bvh != null
          ? bvh.first(origin, delta, half, workspace)
          : SweptColliderCCD.first(origin, delta, half, boxes);
      if (hit == null) {
        return 0.0;
      }
      hitBoxIdOut[0] = hit.id();
      double best = 0.0;
      for (Box box : boxes) {
        best = Math.max(best, slabPenetration(origin, delta, half, box, segLen));
      }
      return best;
    }

    private static double slabPenetration(
        Vec origin, Vec delta, Vec half, Box box, double segLen) {
      double enter = 0.0, exit = 1.0;
      for (int axis = 0; axis < 3; axis++) {
        double minBound = box.min().at(axis) - half.at(axis) - origin.at(axis);
        double maxBound = box.max().at(axis) + half.at(axis) - origin.at(axis);
        double v = delta.at(axis);
        if (Math.abs(v) <= 1e-12) {
          if (minBound > 0.0 || maxBound < 0.0) {
            return 0.0;
          }
          continue;
        }
        double t0 = minBound / v, t1 = maxBound / v;
        enter = Math.max(enter, Math.min(t0, t1));
        exit = Math.min(exit, Math.max(t0, t1));
        if (exit < enter) {
          return 0.0;
        }
      }
      return Math.max(0.0, exit - enter) * segLen;
    }
  }
}
