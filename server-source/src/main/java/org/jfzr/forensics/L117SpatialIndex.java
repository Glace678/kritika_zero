// 【模块职责】将导航网格与障碍盒预展开为原始双精度数组，提供零分配粗筛与穿障跨度计算。
// 【上游入口与下游输出】由 L117WallClipVerifier 构建并调用，只读调用 SweptColliderCCD.first()。
// 【线程模型与不变量】构建后完全不可变且线程安全；保守容差保证粗筛阶段零漏检。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿放宽严格内点与共享边判定；改后跑 L117KinematicOutlierAnalyzerTest。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.forensics.L117WallClipVerifier.Sample;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.Vec;
import org.jfzr.physics.navigation.NavigationMesh;
import org.jfzr.physics.navigation.NavigationMesh.Edge;
import org.jfzr.physics.navigation.NavigationMesh.Triangle;

/**
 * Immutable primitive-array spatial index used by {@link L117WallClipVerifier} for zero-allocation
 * Tier-1 screening and Tier-2 penetration distance calculation.
 */
final class L117SpatialIndex {
  private static final double ORIENT_EPS = 1e-11;
  private static final double MIN_CLIP_EPS = 1e-6;

  private final List<Box> boxes;
  private final Vec halfExtents;

  private final int triCount;
  private final double[] triAx, triAy, triBx, triBy, triCx, triCy;
  private final double[] triMinX, triMaxX, triMinY, triMaxY;
  private final int[] triNeighbors;

  private final int boundaryCount;
  private final double[] edgeAx, edgeAy, edgeBx, edgeBy;
  private final double[] edgeMinX, edgeMaxX, edgeMinY, edgeMaxY;

  private final int boxCount;
  private final double[] boxMinX, boxMaxX, boxMinY, boxMaxY, boxMinZ, boxMaxZ;

  L117SpatialIndex(NavigationMesh navMesh, List<Box> boxes, Vec halfExtents) {
    this.boxes = boxes == null ? List.of() : List.copyOf(boxes);
    this.halfExtents = halfExtents;

    List<Triangle> triangles = navMesh == null ? List.of() : navMesh.triangles();
    this.triCount = triangles.size();
    this.triAx = new double[triCount];
    this.triAy = new double[triCount];
    this.triBx = new double[triCount];
    this.triBy = new double[triCount];
    this.triCx = new double[triCount];
    this.triCy = new double[triCount];
    this.triMinX = new double[triCount];
    this.triMaxX = new double[triCount];
    this.triMinY = new double[triCount];
    this.triMaxY = new double[triCount];
    this.triNeighbors = new int[triCount * 3];
    Arrays.fill(this.triNeighbors, -1);
    initTriangles(navMesh, triangles);

    List<Edge> boundaries = navMesh == null ? List.of() : List.copyOf(navMesh.boundaries());
    this.boundaryCount = boundaries.size();
    this.edgeAx = new double[boundaryCount];
    this.edgeAy = new double[boundaryCount];
    this.edgeBx = new double[boundaryCount];
    this.edgeBy = new double[boundaryCount];
    this.edgeMinX = new double[boundaryCount];
    this.edgeMaxX = new double[boundaryCount];
    this.edgeMinY = new double[boundaryCount];
    this.edgeMaxY = new double[boundaryCount];
    initBoundaries(boundaries);

    this.boxCount = this.boxes.size();
    this.boxMinX = new double[boxCount];
    this.boxMaxX = new double[boxCount];
    this.boxMinY = new double[boxCount];
    this.boxMaxY = new double[boxCount];
    this.boxMinZ = new double[boxCount];
    this.boxMaxZ = new double[boxCount];
    initBoxes();
  }

  boolean hasTriangles() {
    return triCount > 0;
  }

  /**
   * Returns {@code Integer.MIN_VALUE} when clean; returns {@code >= 0} for confirmed CCD box id;
   * returns {@code -1} when a boundary-edge candidate is triggered without boxes.
   */
  int screenObstacles(Sample s0, Sample s1) {
    if (boxCount > 0) {
      return screenBoxes(s0, s1);
    }
    if (boundaryCount > 0 && screenBoundaryEdges(s0.x(), s0.z(), s1.x(), s1.z())) {
      return -1;
    }
    return Integer.MIN_VALUE;
  }

  int checkTriangleCache(int cachedTri, double x0, double z0, double x1, double z1) {
    if (triCount == 0 || cachedTri < 0 || !strictlyInsideTriangle(cachedTri, x0, z0)) {
      return -1;
    }
    if (strictlyInsideTriangle(cachedTri, x1, z1)) {
      return cachedTri;
    }
    for (int e = 0; e < 3; e++) {
      int neighbor = triNeighbors[cachedTri * 3 + e];
      if (neighbor >= 0
          && strictlyInsideTriangle(neighbor, x1, z1)
          && crossesTriangleEdge(cachedTri, e, x0, z0, x1, z1)) {
        return neighbor;
      }
    }
    return -1;
  }

  int locateTriangle(double x, double z) {
    for (int i = 0; i < triCount; i++) {
      if (x < triMinX[i] || x > triMaxX[i] || z < triMinY[i] || z > triMaxY[i]) {
        continue;
      }
      if (strictlyInsideTriangle(i, x, z)) {
        return i;
      }
    }
    return -1;
  }

  double computeWallClipDistance(Sample s0, Sample s1, double stepDist) {
    double boxDist = computeBoxPenetrationDistance(s0, s1, stepDist);
    double holeDist = triCount > 0 ? computeNavMeshUncoveredDistance(s0.x(), s0.z(), s1.x(), s1.z()) : 0.0;
    double best = Math.max(boxDist, holeDist);
    return best > 0.0 ? best : Math.min(stepDist, MIN_CLIP_EPS);
  }

  private void initTriangles(NavigationMesh navMesh, List<Triangle> triangles) {
    if (triCount == 0) {
      return;
    }
    Map<Triangle, Integer> indexMap = new IdentityHashMap<>(triCount * 2);
    for (int i = 0; i < triCount; i++) {
      Triangle t = triangles.get(i);
      indexMap.put(t, i);
      double ax = t.first().x(), ay = t.first().y();
      double bx = t.second().x(), by = t.second().y();
      double cx = t.third().x(), cy = t.third().y();
      triAx[i] = ax;
      triAy[i] = ay;
      triBx[i] = bx;
      triBy[i] = by;
      triCx[i] = cx;
      triCy[i] = cy;
      triMinX[i] = Math.min(ax, Math.min(bx, cx));
      triMaxX[i] = Math.max(ax, Math.max(bx, cx));
      triMinY[i] = Math.min(ay, Math.min(by, cy));
      triMaxY[i] = Math.max(ay, Math.max(by, cy));
    }
    populateNeighbors(navMesh, triangles, indexMap);
  }

  private void populateNeighbors(
      NavigationMesh navMesh, List<Triangle> triangles, Map<Triangle, Integer> indexMap) {
    Map<Edge, List<Triangle>> adjacency = navMesh.adjacency();
    for (int i = 0; i < triCount; i++) {
      Triangle t = triangles.get(i);
      List<Edge> edges = t.edges();
      for (int e = 0; e < 3; e++) {
        List<Triangle> shared = adjacency.get(edges.get(e));
        if (shared == null || shared.size() != 2) {
          continue;
        }
        Triangle other = shared.get(0) == t ? shared.get(1) : shared.get(0);
        Integer otherIdx = indexMap.get(other);
        if (otherIdx != null) {
          triNeighbors[i * 3 + e] = otherIdx;
        }
      }
    }
  }

  private void initBoundaries(List<Edge> boundaries) {
    for (int i = 0; i < boundaryCount; i++) {
      Edge edge = boundaries.get(i);
      double ax = edge.first().x(), ay = edge.first().y();
      double bx = edge.second().x(), by = edge.second().y();
      edgeAx[i] = ax;
      edgeAy[i] = ay;
      edgeBx[i] = bx;
      edgeBy[i] = by;
      edgeMinX[i] = Math.min(ax, bx);
      edgeMaxX[i] = Math.max(ax, bx);
      edgeMinY[i] = Math.min(ay, by);
      edgeMaxY[i] = Math.max(ay, by);
    }
  }

  private void initBoxes() {
    for (int i = 0; i < boxCount; i++) {
      Box b = boxes.get(i);
      boxMinX[i] = b.min().x();
      boxMaxX[i] = b.max().x();
      boxMinY[i] = b.min().y();
      boxMaxY[i] = b.max().y();
      boxMinZ[i] = b.min().z();
      boxMaxZ[i] = b.max().z();
    }
  }

  private int screenBoxes(Sample s0, Sample s1) {
    double hx = halfExtents.x(), hy = halfExtents.y(), hz = halfExtents.z();
    double segMinX = Math.min(s0.x(), s1.x()) - hx, segMaxX = Math.max(s0.x(), s1.x()) + hx;
    double segMinY = Math.min(s0.y(), s1.y()) - hy, segMaxY = Math.max(s0.y(), s1.y()) + hy;
    double segMinZ = Math.min(s0.z(), s1.z()) - hz, segMaxZ = Math.max(s0.z(), s1.z()) + hz;

    boolean anyOverlap = false;
    for (int i = 0; i < boxCount; i++) {
      if (segMaxX < boxMinX[i] || segMinX > boxMaxX[i] || segMaxZ < boxMinZ[i] || segMinZ > boxMaxZ[i]) {
        continue;
      }
      if (segMaxY >= boxMinY[i] && segMinY <= boxMaxY[i] && boxSegmentChord(s0, s1, i, hx, hy, hz, 1.0) >= 0.0) {
        anyOverlap = true;
        break;
      }
    }
    if (!anyOverlap) {
      return Integer.MIN_VALUE;
    }
    Vec origin = new Vec(s0.x(), s0.y(), s0.z());
    Vec delta = new Vec(s1.x() - s0.x(), s1.y() - s0.y(), s1.z() - s0.z());
    SweptColliderCCD.Hit hit = SweptColliderCCD.first(origin, delta, halfExtents, boxes);
    return hit != null ? hit.id() : Integer.MIN_VALUE;
  }

  private boolean screenBoundaryEdges(double x0, double z0, double x1, double z1) {
    double minX = Math.min(x0, x1) - ORIENT_EPS, maxX = Math.max(x0, x1) + ORIENT_EPS;
    double minZ = Math.min(z0, z1) - ORIENT_EPS, maxZ = Math.max(z0, z1) + ORIENT_EPS;
    for (int i = 0; i < boundaryCount; i++) {
      if (maxX < edgeMinX[i] || minX > edgeMaxX[i] || maxZ < edgeMinY[i] || minZ > edgeMaxY[i]) {
        continue;
      }
      if (segmentsMayIntersect(x0, z0, x1, z1, edgeAx[i], edgeAy[i], edgeBx[i], edgeBy[i])) {
        return true;
      }
    }
    return false;
  }

  private boolean crossesTriangleEdge(int tri, int edgeIdx, double x0, double z0, double x1, double z1) {
    double ux = switch (edgeIdx) { case 0 -> triAx[tri]; case 1 -> triBx[tri]; default -> triCx[tri]; };
    double uy = switch (edgeIdx) { case 0 -> triAy[tri]; case 1 -> triBy[tri]; default -> triCy[tri]; };
    double vx = switch (edgeIdx) { case 0 -> triBx[tri]; case 1 -> triCx[tri]; default -> triAx[tri]; };
    double vy = switch (edgeIdx) { case 0 -> triBy[tri]; case 1 -> triCy[tri]; default -> triAy[tri]; };
    double o1 = orient2d(x0, z0, x1, z1, ux, uy);
    double o2 = orient2d(x0, z0, x1, z1, vx, vy);
    return (o1 > ORIENT_EPS && o2 < -ORIENT_EPS) || (o1 < -ORIENT_EPS && o2 > ORIENT_EPS);
  }

  private boolean strictlyInsideTriangle(int i, double px, double pz) {
    double c1 = orient2d(triAx[i], triAy[i], triBx[i], triBy[i], px, pz);
    double c2 = orient2d(triBx[i], triBy[i], triCx[i], triCy[i], px, pz);
    double c3 = orient2d(triCx[i], triCy[i], triAx[i], triAy[i], px, pz);
    return c1 > ORIENT_EPS && c2 > ORIENT_EPS && c3 > ORIENT_EPS;
  }

  private double computeBoxPenetrationDistance(Sample s0, Sample s1, double stepDist) {
    if (boxCount == 0 || stepDist <= 0.0) {
      return 0.0;
    }
    double maxChord = 0.0;
    double hx = halfExtents.x(), hy = halfExtents.y(), hz = halfExtents.z();
    for (int i = 0; i < boxCount; i++) {
      double chord = boxSegmentChord(s0, s1, i, 0.0, 0.0, 0.0, stepDist);
      if (chord <= 0.0) {
        chord = boxSegmentChord(s0, s1, i, hx, hy, hz, stepDist);
      }
      if (chord > maxChord) {
        maxChord = chord;
      }
    }
    return maxChord;
  }

  /** Returns chord length >= 0 on slab hit, or -1.0 on miss. Zero allocation. */
  private double boxSegmentChord(
      Sample s0, Sample s1, int i, double hx, double hy, double hz, double stepDist) {
    double tEnter = 0.0;
    double tExit = 1.0;
    for (int axis = 0; axis < 3; axis++) {
      double lo = switch (axis) { case 0 -> boxMinX[i] - hx; case 1 -> boxMinY[i] - hy; default -> boxMinZ[i] - hz; };
      double hi = switch (axis) { case 0 -> boxMaxX[i] + hx; case 1 -> boxMaxY[i] + hy; default -> boxMaxZ[i] + hz; };
      double orig = switch (axis) { case 0 -> s0.x(); case 1 -> s0.y(); default -> s0.z(); };
      double dir = switch (axis) { case 0 -> s1.x() - s0.x(); case 1 -> s1.y() - s0.y(); default -> s1.z() - s0.z(); };
      if (dir == 0.0) {
        if (orig < lo || orig > hi) {
          return -1.0;
        }
        continue;
      }
      double t0 = (lo - orig) / dir;
      double t1 = (hi - orig) / dir;
      tEnter = Math.max(tEnter, Math.min(t0, t1));
      tExit = Math.min(tExit, Math.max(t0, t1));
      if (tExit < tEnter) {
        return -1.0;
      }
    }
    if (tExit < 0.0 || tEnter > 1.0) {
      return -1.0;
    }
    return (tExit - tEnter) * stepDist;
  }

  private double computeNavMeshUncoveredDistance(double x0, double z0, double x1, double z1) {
    double planarLen = Math.hypot(x1 - x0, z1 - z0);
    if (planarLen <= 0.0) {
      return 0.0;
    }
    double minX = Math.min(x0, x1), maxX = Math.max(x0, x1);
    double minZ = Math.min(z0, z1), maxZ = Math.max(z0, z1);
    List<double[]> intervals = new ArrayList<>(8);
    for (int i = 0; i < triCount; i++) {
      if (maxX < triMinX[i] || minX > triMaxX[i] || maxZ < triMinY[i] || minZ > triMaxY[i]) {
        continue;
      }
      double[] span = clipSegmentToTriangle(i, x0, z0, x1, z1);
      if (span != null) {
        intervals.add(span);
      }
    }
    if (intervals.isEmpty()) {
      return planarLen;
    }
    return Math.max(0.0, 1.0 - mergeCoverage(intervals)) * planarLen;
  }

  private static double mergeCoverage(List<double[]> intervals) {
    intervals.sort((a, b) -> Double.compare(a[0], b[0]));
    double covered = 0.0;
    double curStart = intervals.get(0)[0];
    double curEnd = intervals.get(0)[1];
    for (int i = 1; i < intervals.size(); i++) {
      double[] next = intervals.get(i);
      if (next[0] <= curEnd) {
        curEnd = Math.max(curEnd, next[1]);
      } else {
        covered += curEnd - curStart;
        curStart = next[0];
        curEnd = next[1];
      }
    }
    return covered + (curEnd - curStart);
  }

  private double[] clipSegmentToTriangle(int i, double x0, double z0, double x1, double z1) {
    double uMin = 0.0, uMax = 1.0;
    double[] vx = {triAx[i], triBx[i], triCx[i]};
    double[] vy = {triAy[i], triBy[i], triCy[i]};
    for (int e = 0; e < 3; e++) {
      int n = (e + 1) % 3;
      double s0 = orient2d(vx[e], vy[e], vx[n], vy[n], x0, z0);
      double s1 = orient2d(vx[e], vy[e], vx[n], vy[n], x1, z1);
      if (s0 < 0.0 && s1 < 0.0) {
        return null;
      }
      if (s0 < 0.0) {
        uMin = Math.max(uMin, -s0 / (s1 - s0));
      } else if (s1 < 0.0) {
        uMax = Math.min(uMax, s0 / (s0 - s1));
      }
      if (uMin > uMax) {
        return null;
      }
    }
    return new double[] {uMin, uMax};
  }

  private static boolean segmentsMayIntersect(
      double ax, double ay, double bx, double by, double cx, double cy, double dx, double dy) {
    double o1 = orient2d(ax, ay, bx, by, cx, cy);
    double o2 = orient2d(ax, ay, bx, by, dx, dy);
    double o3 = orient2d(cx, cy, dx, dy, ax, ay);
    double o4 = orient2d(cx, cy, dx, dy, bx, by);
    boolean sep1 = (o1 > ORIENT_EPS && o2 > ORIENT_EPS) || (o1 < -ORIENT_EPS && o2 < -ORIENT_EPS);
    boolean sep2 = (o3 > ORIENT_EPS && o4 > ORIENT_EPS) || (o3 < -ORIENT_EPS && o4 < -ORIENT_EPS);
    return !sep1 && !sep2;
  }

  private static double orient2d(double ax, double ay, double bx, double by, double cx, double cy) {
    return (bx - ax) * (cy - ay) - (by - ay) * (cx - ax);
  }
}
