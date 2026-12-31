// 【模块职责】提供入站坐标防污染决策、战斗权威原点解析及服务端传送/复活锚点重置。
// 【上游入口与下游输出】供 GameHandler、P12CombatReports、StageProjectileContact 及红队靶场调用；消费 Signal、EncounterGeometry 与 ServerPhysicsWorld。
// 【线程模型与不变量】纯静态无状态工具类，线程安全；违规坐标一律 fail-closed 拒绝写入，不受 jfzr.p9.enforceReports 开关影响。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 L058_CombatHitSpoofFuzzTest 验证默认配置瞬移拦截、穿墙阻挡与合法切场复位。

package org.jfzr.redteam.guards;

import org.jfzr.combat.EncounterGeometry;
import org.jfzr.data.Database;
import org.jfzr.fairplay.CombatConsistencyValidator;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.Vec;
import org.jfzr.session.Session;

/**
 * Dual-layer coordinate authority guard capsule (L058 / VULN-2).
 *
 * <p>Layer 1 prevents anomalous inbound position uplinks ({@code DISCONTINUITY}/{@code SPEED}/etc.)
 * from polluting {@link Session#scenePosition()} even when {@code jfzr.p9.enforceReports=false}.
 * Layer 2 resolves combat hit origins strictly from {@link EncounterGeometry#latestAcceptedPosition}
 * with fail-closed semantics when authoritative geometry is missing or stale.
 */
public final class L058_PlayerOriginAuthorityGuard {
  public static final double DEFAULT_MOVEMENT_COMPENSATION = 1200.0;
  public static final long DEFAULT_LATENCY_MS = 300L;

  private L058_PlayerOriginAuthorityGuard() {}

  /**
   * Layer 1 inbound decision: returns {@code true} only when the movement signal is explicitly
   * allowed ({@link Signal.Kind#OK}), regardless of {@code jfzr.p9.enforceReports}.
   */
  public static boolean shouldCommitScenePosition(Signal positionSignal) {
    return positionSignal != null && positionSignal.allowedEvent();
  }

  /**
   * Layer 2 combat-origin resolution: prefers {@link EncounterGeometry#latestAcceptedPosition}.
   * When unavailable, rejects ({@code null}) if {@code failClosed} is {@code true}, otherwise falls
   * back to a finite, non-zero {@code fallbackScenePos}.
   */
  public static Vec resolveCombatOrigin(
      Vec geometryAccepted, float[] fallbackScenePos, boolean failClosed) {
    if (geometryAccepted != null) {
      return geometryAccepted;
    }
    if (failClosed) {
      return null;
    }
    return finiteNonZeroPosition(fallbackScenePos);
  }

  /**
   * Evaluates an inbound position uplink through {@link FairPlayReportBridge#checkPosition} and
   * commits {@link Session#scenePosition(float[])} only if {@link #shouldCommitScenePosition}
   * approves it.
   */
  public static boolean evaluateInboundPosition(
      Database db, Session session, float[] candidatePos, long clientTsMs) {
    if (session == null) {
      return false;
    }
    Signal signal = FairPlayReportBridge.checkPosition(db, session, candidatePos, clientTsMs);
    if (!shouldCommitScenePosition(signal) || !isFinitePosition(candidatePos)) {
      return false;
    }
    session.scenePosition(candidatePos);
    return true;
  }

  /**
   * Explicit server-side warp / sector-transition / rebirth anchor reset without altering direction.
   */
  public static boolean resetAuthoritativeAnchor(
      Session session, EncounterGeometry geometry, float[] newAnchorPos) {
    return resetAuthoritativeAnchor(session, geometry, newAnchorPos, null);
  }

  /**
   * Explicit server-side warp / sector-transition / rebirth anchor reset. Synchronizes session pose,
   * resets {@link FairPlayReportBridge} warp baseline, and clears {@link EncounterGeometry} so
   * legitimate large coordinate jumps never trigger false positives.
   */
  public static boolean resetAuthoritativeAnchor(
      Session session, EncounterGeometry geometry, float[] newAnchorPos, float[] newDirection) {
    if (session == null || !isFinitePosition(newAnchorPos)) {
      return false;
    }
    session.scenePosition(newAnchorPos);
    if (isFinitePosition(newDirection)) {
      session.sceneDirection(newDirection);
    }
    FairPlayReportBridge.recordWarp(session, newAnchorPos);
    if (geometry != null) {
      geometry.reset();
    }
    return true;
  }

  /**
   * Evaluates whether a projectile hit from {@code combatOrigin} to {@code targetPos} is within
   * {@code maxRange} and unobstructed by {@code physics} walls.
   */
  public static boolean isProjectileContactAuthorized(
      Vec combatOrigin, Vec targetPos, double maxRange, ServerPhysicsWorld physics) {
    if (combatOrigin == null || targetPos == null || !Double.isFinite(maxRange) || maxRange < 0.0) {
      return false;
    }
    Signal rangeSignal =
        CombatConsistencyValidator.range(
            combatOrigin, targetPos, 0, 0, maxRange, DEFAULT_MOVEMENT_COMPENSATION, DEFAULT_LATENCY_MS);
    if (!rangeSignal.allowedEvent()) {
      return false;
    }
    return physics == null || !physics.enabled() || !physics.blocked(combatOrigin, targetPos);
  }

  private static boolean isFinitePosition(float[] pos) {
    return pos != null
        && pos.length >= 3
        && Float.isFinite(pos[0])
        && Float.isFinite(pos[1])
        && Float.isFinite(pos[2]);
  }

  private static Vec finiteNonZeroPosition(float[] pos) {
    if (!isFinitePosition(pos)) {
      return null;
    }
    if (pos[0] == 0.0f && pos[1] == 0.0f && pos[2] == 0.0f) {
      return null;
    }
    return new Vec(pos[0], pos[1], pos[2]);
  }
}
