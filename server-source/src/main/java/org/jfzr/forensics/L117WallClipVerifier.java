// 【模块职责】提供两级分层穿墙与瞬移取证管线，结合双精度粗筛与 PathSafety 精确复核。
// 【上游入口与下游输出】离线或取证入口输入只读轨迹、可选导航网格与障碍盒，输出违例切片与穿障指标。
// 【线程模型与不变量】实例构建后完全不可变且线程安全；只读调用 PathSafety 与 SweptColliderCCD。
// 【安全修改指南（供人类与轻量 AI 阅读）】粗筛容差必须保持保守零漏检；改后运行 L117KinematicOutlierAnalyzerTest。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jfzr.physics.SweptColliderCCD.Box;
import org.jfzr.physics.Vec;
import org.jfzr.physics.navigation.NavigationMesh;
import org.jfzr.physics.navigation.PathSafety;
import org.jfzr.physics.navigation.Point2;

/**
 * Two-tier hierarchical wall-clip and teleport forensics verifier.
 *
 * <p>Tier 1 runs a zero-allocation binary64 coarse screen (teleport cap with packet-loss
 * normalization, windowed chord-to-polyline ratio anomaly, obstacle box / boundary-edge AABB
 * pre-screen, and triangle cache check). Tier 2 invokes {@link PathSafety#segmentInDomain} only on
 * Tier-1 candidates and quantifies penetration distance without offline shortest-path graphs.
 */
public final class L117WallClipVerifier {
  private static final Vec DEFAULT_HULL = new Vec(0.2, 0.35, 0.2);

  public record Sample(long timestampMs, double x, double y, double z) {
    public Sample {
      if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
        throw new IllegalArgumentException("Non-finite trajectory coordinate");
      }
    }
  }

  public record Config(
      double baseStepCap,
      double nominalFrameMs,
      double maxPacketLossFactor,
      double teleportMultiplier,
      int chordWindowSize,
      double chordJumpThreshold,
      Vec colliderHalfExtents) {
    public Config {
      validateConfig(
          baseStepCap,
          nominalFrameMs,
          maxPacketLossFactor,
          teleportMultiplier,
          chordWindowSize,
          chordJumpThreshold,
          colliderHalfExtents);
    }

    public static Config defaults(double baseStepCap, double nominalFrameMs) {
      return new Config(baseStepCap, nominalFrameMs, 3.0, 3.0, 8, 0.35, DEFAULT_HULL);
    }
  }

  public enum ViolationKind {
    TELEPORT_EXCEEDS_CAP,
    WALL_CLIP,
    TELEPORT_AND_WALL_CLIP
  }

  public record Violation(
      int startIndex,
      int endIndex,
      ViolationKind kind,
      double displacement,
      double effectiveSkillCap,
      double wallClipDistance,
      double chordPolylineRatio,
      int hitBoxId,
      Sample start,
      Sample finish) {}

  public record VerificationReport(
      int totalSegments,
      int tier1Candidates,
      int tier2ExactChecks,
      int teleportViolationCount,
      int wallClipViolationCount,
      double maxWallClipDistance,
      double maxDisplacementRatio,
      double minChordPolylineRatio,
      double maxChordRatioJump,
      List<Violation> violations) {}

  private static final class ScanState {
    final int winSize;
    final double[] winSteps;
    final double[] winX;
    final double[] winZ;
    final List<Violation> violations = new ArrayList<>();
    int tier1Candidates, tier2ExactChecks, teleportCount, wallClipCount, cachedTri;
    double maxWallClip, maxDispRatio, maxChordJump, winPolyline;
    double minChordRatio = 1.0, prevChordRatio = 1.0;

    ScanState(int winSize, Sample first, int initialTri) {
      this.winSize = winSize;
      this.winSteps = new double[winSize];
      this.winX = new double[winSize];
      this.winZ = new double[winSize];
      this.winX[0] = first.x();
      this.winZ[0] = first.z();
      this.cachedTri = initialTri;
    }

    double pushWindowStep(int segIdx, double stepDist, double x1, double z1) {
      int slot = segIdx % winSize;
      if (segIdx >= winSize) {
        winPolyline -= winSteps[slot];
      }
      winSteps[slot] = stepDist;
      winPolyline += stepDist;
      int oldest = segIdx >= winSize ? (segIdx + 1) % winSize : 0;
      double chord = Math.hypot(x1 - winX[oldest], z1 - winZ[oldest]);
      double ratio = winPolyline > 1e-9 ? Math.min(1.0, chord / winPolyline) : 1.0;
      winX[(segIdx + 1) % winSize] = x1;
      winZ[(segIdx + 1) % winSize] = z1;
      return ratio;
    }
  }

  private final NavigationMesh navMesh;
  private final Config config;
  private final L117SpatialIndex spatial;

  public L117WallClipVerifier(NavigationMesh navMesh, List<Box> boxes, Config config) {
    this.navMesh = navMesh;
    this.config = Objects.requireNonNull(config, "config");
    this.spatial = new L117SpatialIndex(navMesh, boxes, config.colliderHalfExtents());
  }

  public static VerificationReport verify(
      List<Sample> trajectory, NavigationMesh navMesh, List<Box> boxes, Config config) {
    return new L117WallClipVerifier(navMesh, boxes, config).verify(trajectory);
  }

  public VerificationReport verify(List<Sample> trajectory) {
    Objects.requireNonNull(trajectory, "trajectory");
    int count = trajectory.size();
    if (count < 2) {
      return new VerificationReport(0, 0, 0, 0, 0, 0.0, 0.0, 1.0, 0.0, List.of());
    }
    Sample first = trajectory.get(0);
    int initialTri = spatial.hasTriangles() ? spatial.locateTriangle(first.x(), first.z()) : -1;
    ScanState state = new ScanState(config.chordWindowSize(), first, initialTri);
    int totalSegments = count - 1;
    for (int i = 0; i < totalSegments; i++) {
      evaluateSegment(state, i, trajectory.get(i), trajectory.get(i + 1));
    }
    return new VerificationReport(
        totalSegments,
        state.tier1Candidates,
        state.tier2ExactChecks,
        state.teleportCount,
        state.wallClipCount,
        state.maxWallClip,
        state.maxDispRatio,
        state.minChordRatio,
        state.maxChordJump,
        List.copyOf(state.violations));
  }

  private void evaluateSegment(ScanState st, int idx, Sample s0, Sample s1) {
    double dx = s1.x() - s0.x(), dy = s1.y() - s0.y(), dz = s1.z() - s0.z();
    double stepDist = Math.sqrt(dx * dx + dy * dy + dz * dz);
    double effectiveCap = effectiveSkillCap(s0.timestampMs(), s1.timestampMs());
    double dispRatio = stepDist / effectiveCap;
    if (dispRatio > st.maxDispRatio) {
      st.maxDispRatio = dispRatio;
    }

    double chordRatio = st.pushWindowStep(idx, stepDist, s1.x(), s1.z());
    double chordJump = idx >= 1 ? Math.abs(chordRatio - st.prevChordRatio) : 0.0;
    if (idx >= 1 && chordRatio < st.minChordRatio) {
      st.minChordRatio = chordRatio;
    }
    if (chordJump > st.maxChordJump) {
      st.maxChordJump = chordJump;
    }
    st.prevChordRatio = chordRatio;

    boolean teleport = stepDist > config.teleportMultiplier() * effectiveCap;
    boolean chordAnomaly = chordJump > config.chordJumpThreshold() && stepDist > effectiveCap;
    int boxHitId = spatial.screenObstacles(s0, s1);
    int nextTri = spatial.checkTriangleCache(st.cachedTri, s0.x(), s0.z(), s1.x(), s1.z());
    boolean triCacheMiss = spatial.hasTriangles() && nextTri < 0;
    st.cachedTri = nextTri >= 0 ? nextTri : spatial.locateTriangle(s1.x(), s1.z());

    if (!teleport && !chordAnomaly && boxHitId == Integer.MIN_VALUE && !triCacheMiss) {
      return;
    }
    verifyCandidate(st, idx, s0, s1, stepDist, effectiveCap, chordRatio, teleport, boxHitId);
  }

  private void verifyCandidate(
      ScanState st,
      int idx,
      Sample s0,
      Sample s1,
      double stepDist,
      double effectiveCap,
      double chordRatio,
      boolean teleport,
      int boxHitId) {
    st.tier1Candidates++;
    boolean wallClip = false;
    if (navMesh != null) {
      st.tier2ExactChecks++;
      wallClip = !PathSafety.segmentInDomain(navMesh, new Point2(s0.x(), s0.z()), new Point2(s1.x(), s1.z()));
    } else if (boxHitId >= 0) {
      wallClip = true;
    }
    if (!teleport && !wallClip) {
      return;
    }

    double clipDist = wallClip ? spatial.computeWallClipDistance(s0, s1, stepDist) : 0.0;
    if (clipDist > st.maxWallClip) {
      st.maxWallClip = clipDist;
    }
    if (teleport) {
      st.teleportCount++;
    }
    if (wallClip) {
      st.wallClipCount++;
    }
    ViolationKind kind = classifyViolation(teleport, wallClip);
    st.violations.add(
        new Violation(
            idx, idx + 1, kind, stepDist, effectiveCap, clipDist, chordRatio, Math.max(-1, boxHitId), s0, s1));
  }

  private double effectiveSkillCap(long t0, long t1) {
    double dt = t1 > t0 ? (double) (t1 - t0) : config.nominalFrameMs();
    double factor = Math.max(1.0, Math.min(config.maxPacketLossFactor(), dt / config.nominalFrameMs()));
    return config.baseStepCap() * factor;
  }

  private static ViolationKind classifyViolation(boolean teleport, boolean wallClip) {
    if (teleport && wallClip) {
      return ViolationKind.TELEPORT_AND_WALL_CLIP;
    }
    if (teleport) {
      return ViolationKind.TELEPORT_EXCEEDS_CAP;
    }
    return ViolationKind.WALL_CLIP;
  }

  private static void validateConfig(
      double baseStepCap,
      double nominalFrameMs,
      double maxPacketLossFactor,
      double teleportMultiplier,
      int chordWindowSize,
      double chordJumpThreshold,
      Vec colliderHalfExtents) {
    if (!Double.isFinite(baseStepCap) || baseStepCap <= 0.0) {
      throw new IllegalArgumentException("baseStepCap must be positive");
    }
    if (!Double.isFinite(nominalFrameMs) || nominalFrameMs <= 0.0) {
      throw new IllegalArgumentException("nominalFrameMs must be positive");
    }
    if (!Double.isFinite(maxPacketLossFactor) || maxPacketLossFactor < 1.0) {
      throw new IllegalArgumentException("maxPacketLossFactor must be >= 1.0");
    }
    if (!Double.isFinite(teleportMultiplier) || teleportMultiplier <= 0.0) {
      throw new IllegalArgumentException("teleportMultiplier must be positive");
    }
    if (chordWindowSize < 2) {
      throw new IllegalArgumentException("chordWindowSize must be >= 2");
    }
    if (!Double.isFinite(chordJumpThreshold) || chordJumpThreshold <= 0.0) {
      throw new IllegalArgumentException("chordJumpThreshold must be positive");
    }
    Objects.requireNonNull(colliderHalfExtents, "colliderHalfExtents");
  }
}
