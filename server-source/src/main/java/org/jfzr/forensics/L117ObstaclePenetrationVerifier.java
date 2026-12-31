// 【模块职责】对导航网格与三维轴对齐障碍物执行宽相-窄相两级分层穿障校验并计算穿障深度。
// 【上游入口与下游输出】L117KinematicOutlierAnalyzer 调用；输出全局最大穿障距离与穿障异常片段。
// 【线程模型与不变量】无全局静态状态；网格缓存与 BVH 工作区均为单次分析局部变量，完全线程安全。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持平面坐标 (x, z) 与 NavigationMesh.Point2 一致。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.jfzr.forensics.L117ForensicReport.AnomalySegment;
import org.jfzr.forensics.L117ForensicReport.AnomalyType;
import org.jfzr.forensics.L117TrajectorySanitizer_PR1502.IndexedSample;
import org.jfzr.forensics.L117TrajectorySanitizer_PR1502.SanitizedTrajectory;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.Vec;
import org.jfzr.physics.geometry.LegacySweptScene;
import org.jfzr.physics.geometry.SahBvh;
import org.jfzr.physics.navigation.NavigationMesh;
import org.jfzr.physics.navigation.NavigationMesh.Triangle;

final class L117ObstaclePenetrationVerifier {
  private static final double ORIENT_EPS = 1e-9;
  private static final int BVH_THRESHOLD = 16;

  record VerificationResult(double maxPenetrationDistance, List<AnomalySegment> anomalies) {}

  private record Interval(double start, double end) {}

  private static final class NavMeshAccelerator {
    private final int count;
    private final double[] x0, z0, x1, z1, x2, z2;
    private final double[] minX, maxX, minZ, maxZ;

    NavMeshAccelerator(NavigationMesh mesh) {
      List<Triangle> tris = mesh.triangles();
      this.count = tris.size();
      this.x0 = new double[count];
      this.z0 = new double[count];
      this.x1 = new double[count];
      this.z1 = new double[count];
      this.x2 = new double[count];
      this.z2 = new double[count];
      this.minX = new double[count];
      this.maxX = new double[count];
      this.minZ = new double[count];
      this.maxZ = new double[count];
      for (int i = 0; i < count; i++) {
        Triangle t = tris.get(i);
        x0[i] = t.first().x();
        z0[i] = t.first().y();
        x1[i] = t.second().x();
        z1[i] = t.second().y();
        x2[i] = t.third().x();
        z2[i] = t.third().y();
        minX[i] = Math.min(x0[i], Math.min(x1[i], x2[i]));
        maxX[i] = Math.max(x0[i], Math.max(x1[i], x2[i]));
        minZ[i] = Math.min(z0[i], Math.min(z1[i], z2[i]));
        maxZ[i] = Math.max(z0[i], Math.max(z1[i], z2[i]));
      }
    }

    boolean containsPoint(int tri, double px, double pz) {
      if (px < minX[tri] - ORIENT_EPS || px > maxX[tri] + ORIENT_EPS
          || pz < minZ[tri] - ORIENT_EPS || pz > maxZ[tri] + ORIENT_EPS) {
        return false;
      }
      return cross(x0[tri], z0[tri], x1[tri], z1[tri], px, pz) >= -ORIENT_EPS
          && cross(x1[tri], z1[tri], x2[tri], z2[tri], px, pz) >= -ORIENT_EPS
          && cross(x2[tri], z2[tri], x0[tri], z0[tri], px, pz) >= -ORIENT_EPS;
    }

    int locate(double px, double pz) {
      for (int i = 0; i < count; i++) {
        if (containsPoint(i, px, pz)) {
          return i;
        }
      }
      return -1;
    }

    double uncoveredDistance(
        double ax, double az, double bx, double bz, int[] cachedTri) {
      double segLen = Math.hypot(bx - ax, bz - az);
      if (segLen <= 1e-9) {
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
      return segLen * (1.0 - coveredFraction(ax, az, bx, bz));
    }

    private double coveredFraction(double ax, double az, double bx, double bz) {
      double segMinX = Math.min(ax, bx) - ORIENT_EPS;
      double segMaxX = Math.max(ax, bx) + ORIENT_EPS;
      double segMinZ = Math.min(az, bz) - ORIENT_EPS;
      double segMaxZ = Math.max(az, bz) + ORIENT_EPS;
      List<Interval> intervals = new ArrayList<>(4);
      for (int i = 0; i < count; i++) {
        if (maxX[i] < segMinX || minX[i] > segMaxX || maxZ[i] < segMinZ || minZ[i] > segMaxZ) {
          continue;
        }
        Interval interval = clipSegmentToTriangle(i, ax, az, bx, bz);
        if (interval != null) {
          intervals.add(interval);
        }
      }
      return mergeCoveredLength(intervals);
    }

    private Interval clipSegmentToTriangle(int tri, double ax, double az, double bx, double bz) {
      double[] tRange = {0.0, 1.0};
      if (!clipHalfPlane(x0[tri], z0[tri], x1[tri], z1[tri], ax, az, bx, bz, tRange)) {
        return null;
      }
      if (!clipHalfPlane(x1[tri], z1[tri], x2[tri], z2[tri], ax, az, bx, bz, tRange)) {
        return null;
      }
      if (!clipHalfPlane(x2[tri], z2[tri], x0[tri], z0[tri], ax, az, bx, bz, tRange)) {
        return null;
      }
      return new Interval(tRange[0], tRange[1]);
    }
  }

  private L117ObstaclePenetrationVerifier() {}

  static VerificationResult verify(
      SanitizedTrajectory trajectory,
      L117ForensicConfig config,
      NavigationMesh navMesh,
      List<Box> obstacles) {
    List<IndexedSample> samples = trajectory.samples();
    boolean hasNav = navMesh != null && !navMesh.triangles().isEmpty();
    boolean hasBoxes = obstacles != null && !obstacles.isEmpty();
    if (samples.size() < 2 || (!hasNav && !hasBoxes)) {
      return new VerificationResult(0.0, List.of());
    }
    NavMeshAccelerator navAcc = hasNav ? new NavMeshAccelerator(navMesh) : null;
    LegacySweptScene bvh = hasBoxes && obstacles.size() >= BVH_THRESHOLD
        ? new LegacySweptScene(obstacles)
        : null;
    SahBvh.Workspace workspace = bvh != null ? bvh.workspace() : null;
    return scanTrajectory(samples, config, navAcc, obstacles, bvh, workspace);
  }

  private static VerificationResult scanTrajectory(
      List<IndexedSample> samples,
      L117ForensicConfig config,
      NavMeshAccelerator navAcc,
      List<Box> obstacles,
      LegacySweptScene bvh,
      SahBvh.Workspace workspace) {
    int[] cachedTri = {-1};
    double globalMaxPen = 0.0;
    List<AnomalySegment> anomalies = new ArrayList<>();
    int segStart = -1;
    double segMaxPen = 0.0;
    for (int i = 1; i < samples.size(); i++) {
      L117TrajectorySample_PR1502 from = samples.get(i - 1).sample();
      L117TrajectorySample_PR1502 to = samples.get(i).sample();
      double pen = evaluateStepPenetration(from, to, config, navAcc, cachedTri, obstacles, bvh, workspace);
      globalMaxPen = Math.max(globalMaxPen, pen);
      if (pen > config.obstaclePenetrationTolerance()) {
        if (segStart < 0) {
          segStart = i - 1;
          segMaxPen = pen;
        } else {
          segMaxPen = Math.max(segMaxPen, pen);
        }
      } else if (segStart >= 0) {
        anomalies.add(buildPenetrationSegment(samples, segStart, i - 1, segMaxPen, config));
        segStart = -1;
        segMaxPen = 0.0;
      }
    }
    if (segStart >= 0) {
      anomalies.add(buildPenetrationSegment(samples, segStart, samples.size() - 1, segMaxPen, config));
    }
    return new VerificationResult(globalMaxPen, anomalies);
  }

  private static double evaluateStepPenetration(
      L117TrajectorySample_PR1502 from,
      L117TrajectorySample_PR1502 to,
      L117ForensicConfig config,
      NavMeshAccelerator navAcc,
      int[] cachedTri,
      List<Box> obstacles,
      LegacySweptScene bvh,
      SahBvh.Workspace workspace) {
    double navPen = navAcc != null
        ? navAcc.uncoveredDistance(from.x(), from.z(), to.x(), to.z(), cachedTri)
        : 0.0;
    double boxPen = obstacles != null && !obstacles.isEmpty()
        ? boxPenetration(from, to, config.hullHalfExtents(), obstacles, bvh, workspace)
        : 0.0;
    return Math.max(navPen, boxPen);
  }

  private static double boxPenetration(
      L117TrajectorySample_PR1502 from,
      L117TrajectorySample_PR1502 to,
      Vec half,
      List<Box> obstacles,
      LegacySweptScene bvh,
      SahBvh.Workspace workspace) {
    Vec origin = from.position3d();
    Vec delta = to.position3d().minus(origin);
    double segLen = delta.length();
    if (segLen <= 1e-9) {
      return 0.0;
    }
    SweptColliderCCD.Hit hit = bvh != null
        ? bvh.first(origin, delta, half, workspace)
        : SweptColliderCCD.first(origin, delta, half, obstacles);
    if (hit == null) {
      return 0.0;
    }
    double maxPen = 0.0;
    for (Box box : obstacles) {
      double depth = slabPenetration(origin, delta, half, box, segLen);
      if (depth > maxPen) {
        maxPen = depth;
      }
    }
    return maxPen;
  }

  private static double slabPenetration(Vec origin, Vec delta, Vec half, Box box, double segLen) {
    double enter = 0.0;
    double exit = 1.0;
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
      double t0 = minBound / v;
      double t1 = maxBound / v;
      enter = Math.max(enter, Math.min(t0, t1));
      exit = Math.min(exit, Math.max(t0, t1));
      if (exit < enter) {
        return 0.0;
      }
    }
    return Math.max(0.0, exit - enter) * segLen;
  }

  private static boolean clipHalfPlane(
      double lx, double lz, double rx, double rz,
      double ax, double az, double bx, double bz,
      double[] tRange) {
    double sa = cross(lx, lz, rx, rz, ax, az);
    double sb = cross(lx, lz, rx, rz, bx, bz);
    if (sa < -ORIENT_EPS && sb < -ORIENT_EPS) {
      return false;
    }
    if (sa < 0.0 && sb > 0.0) {
      double t = sa / (sa - sb);
      tRange[0] = Math.max(tRange[0], t);
    } else if (sa > 0.0 && sb < 0.0) {
      double t = sa / (sa - sb);
      tRange[1] = Math.min(tRange[1], t);
    }
    return tRange[0] <= tRange[1] + ORIENT_EPS;
  }

  private static double cross(double ax, double az, double bx, double bz, double px, double pz) {
    return (bx - ax) * (pz - az) - (bz - az) * (px - ax);
  }

  private static double mergeCoveredLength(List<Interval> intervals) {
    if (intervals.isEmpty()) {
      return 0.0;
    }
    intervals.sort(Comparator.comparingDouble(Interval::start));
    double covered = 0.0;
    double curStart = intervals.get(0).start();
    double curEnd = intervals.get(0).end();
    for (int i = 1; i < intervals.size(); i++) {
      Interval next = intervals.get(i);
      if (next.start() <= curEnd + 1e-9) {
        curEnd = Math.max(curEnd, next.end());
      } else {
        covered += Math.max(0.0, curEnd - curStart);
        curStart = next.start();
        curEnd = next.end();
      }
    }
    covered += Math.max(0.0, curEnd - curStart);
    return Math.min(1.0, covered);
  }

  private static AnomalySegment buildPenetrationSegment(
      List<IndexedSample> samples,
      int startIdx,
      int endIdx,
      double maxPenetration,
      L117ForensicConfig config) {
    IndexedSample first = samples.get(startIdx);
    IndexedSample last = samples.get(endIdx);
    List<Integer> slice =
        L117TrajectorySanitizer_PR1502.buildSliceIndices(samples, startIdx, endIdx, config.maxSlicePoints());
    return new AnomalySegment(
        AnomalyType.OBSTACLE_PENETRATION,
        first.sample().tsServerMs(),
        last.sample().tsServerMs(),
        first.originalIndex(),
        last.originalIndex(),
        1.0,
        1.0,
        1.0,
        maxPenetration,
        maxPenetration,
        slice);
  }
}
