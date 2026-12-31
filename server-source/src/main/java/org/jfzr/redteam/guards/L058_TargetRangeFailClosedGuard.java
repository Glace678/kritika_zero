// 【模块职责】提供下游目标射程 fail-closed 守卫与 NPC 坐标 roster 回退解析胶囊。
// 【上游入口与下游输出】供 StageTargetDamage、StageProjectileContact 及 L058 回归测试调用；消费 Vec 与 CombatConsistencyValidator，输出 RangeDecision 与 Signal。
// 【线程模型与不变量】纯静态无状态工具类，线程安全；权威原点缺失、目标坐标缺失或非有限值一律 fail-closed 拒绝，严禁回退读取 session.scenePosition()。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后执行 python3 server-source/build.py 并运行 org.jfzr.redteam.fuzz.L058_ProjectileOriginFailClosedTest 验证全绿。

package org.jfzr.redteam.guards;

import org.jfzr.fairplay.CombatConsistencyValidator;
import org.jfzr.fairplay.Signal;
import org.jfzr.physics.Vec;

/**
 * Downstream fail-closed range and target-position guard capsule (L058 / VULN-2 follow-up).
 *
 * <p>Closes two remaining fail-open gaps without modifying locked production files during the
 * concurrent window:
 * <ul>
 *   <li>{@code StageTargetDamage.withinAuthoritativeRange}: forbids falling back to unvalidated
 *       {@code session.scenePosition()} and rejects missing or non-finite origin/target vectors.
 *   <li>{@code StageProjectileContact.verifyProjectileAuthority}: resolves target positions from
 *       finite {@code lootPosition} with fallback to authoritative {@code roster.lastValidPositions}
 *       so melee range ({@code 350.0}) and flight-time checks are never silently skipped.
 * </ul>
 */
public final class L058_TargetRangeFailClosedGuard {
  public static final double DEFAULT_UNREGISTERED_MELEE_RANGE = 350.0;

  public enum RejectReason {
    OK,
    MISSING_AUTHORITATIVE_ORIGIN,
    MISSING_TARGET_POSITION,
    NON_FINITE_COORDINATE,
    INVALID_RANGE_PARAMS,
    OUT_OF_RANGE
  }

  public record RangeDecision(boolean allowed, RejectReason reason, Signal signal) {}

  private L058_TargetRangeFailClosedGuard() {}

  /**
   * Resolves the authoritative player origin strictly in fail-closed mode. Never falls back to
   * {@code session.scenePosition()}; returns {@code null} when missing or non-finite.
   */
  public static Vec resolveAuthoritativeOriginFailClosed(Vec authoritativeOrigin) {
    if (!isFiniteVec(authoritativeOrigin)) {
      return null;
    }
    return authoritativeOrigin;
  }

  /**
   * Evaluates authoritative range strictly in fail-closed mode and returns an explicit diagnostic
   * {@link RangeDecision}. Any missing/non-finite coordinate or invalid range parameter is rejected.
   */
  public static RangeDecision evaluateAuthoritativeRangeFailClosed(
      Vec authoritativeOrigin,
      Vec targetPos,
      double maxRange,
      double maxSpeed,
      long latencyMs) {
    Vec origin = resolveAuthoritativeOriginFailClosed(authoritativeOrigin);
    if (origin == null) {
      return rejectGeometry(RejectReason.MISSING_AUTHORITATIVE_ORIGIN);
    }
    if (targetPos == null) {
      return rejectGeometry(RejectReason.MISSING_TARGET_POSITION);
    }
    if (!isFiniteVec(targetPos)) {
      return rejectGeometry(RejectReason.NON_FINITE_COORDINATE);
    }
    if (!areValidRangeParams(maxRange, maxSpeed, latencyMs)) {
      return rejectGeometry(RejectReason.INVALID_RANGE_PARAMS);
    }
    Signal rangeSignal =
        CombatConsistencyValidator.range(origin, targetPos, 0, 0, maxRange, maxSpeed, latencyMs);
    if (!rangeSignal.allowedEvent()) {
      return new RangeDecision(false, RejectReason.OUT_OF_RANGE, rangeSignal);
    }
    return new RangeDecision(true, RejectReason.OK, Signal.OK);
  }

  /**
   * Boolean fail-closed range gate for {@code StageTargetDamage.withinAuthoritativeRange}.
   * Returns {@code false} whenever {@code authoritativeOrigin == null}, {@code targetPos == null},
   * any coordinate or parameter is non-finite, or the distance exceeds the allowed envelope.
   */
  public static boolean withinAuthoritativeRangeFailClosed(
      Vec authoritativeOrigin,
      Vec targetPos,
      double maxRange,
      double maxSpeed,
      long latencyMs) {
    return evaluateAuthoritativeRangeFailClosed(
            authoritativeOrigin, targetPos, maxRange, maxSpeed, latencyMs)
        .allowed();
  }

  /**
   * Resolves a target NPC position from {@code lootPos}, falling back to authoritative
   * {@code rosterLastValidPos} when {@code lootPos == null}. Returns {@code null} when
   * {@code lootPos} is malformed/non-finite or when both sources are unavailable/non-finite.
   */
  public static Vec resolveTargetPositionWithRosterFallback(
      float[] lootPos, Vec rosterLastValidPos) {
    if (lootPos != null) {
      return toFiniteVec(lootPos);
    }
    if (isFiniteVec(rosterLastValidPos)) {
      return rosterLastValidPos;
    }
    return null;
  }

  /**
   * Convenience overload for 1-line wiring with {@code room.roster.lastValidPosition(npcSerial)}.
   */
  public static Vec resolveTargetPositionWithRosterFallback(
      float[] lootPos, float[] rosterLastValidRaw) {
    return resolveTargetPositionWithRosterFallback(lootPos, toFiniteVec(rosterLastValidRaw));
  }

  /**
   * Fail-closed unregistered melee range check (default cap {@code 350.0}) paired with
   * {@link #resolveTargetPositionWithRosterFallback(float[], Vec)}.
   */
  public static boolean withinUnregisteredMeleeRangeFailClosed(
      Vec authoritativeOrigin, Vec targetPos, double maxMeleeRange) {
    return withinAuthoritativeRangeFailClosed(
        authoritativeOrigin, targetPos, maxMeleeRange, 0.0, 0L);
  }

  private static RangeDecision rejectGeometry(RejectReason reason) {
    Signal signal = new Signal(Signal.Kind.GEOMETRY, 50, 0.0, 1.0, false);
    return new RangeDecision(false, reason, signal);
  }

  private static boolean areValidRangeParams(double maxRange, double maxSpeed, long latencyMs) {
    if (!Double.isFinite(maxRange) || !Double.isFinite(maxSpeed)) {
      return false;
    }
    if (maxRange < 0.0 || maxSpeed < 0.0 || latencyMs < 0L) {
      return false;
    }
    return Double.isFinite(maxRange + maxSpeed);
  }

  private static boolean isFiniteVec(Vec vec) {
    return vec != null
        && Double.isFinite(vec.x())
        && Double.isFinite(vec.y())
        && Double.isFinite(vec.z());
  }

  private static Vec toFiniteVec(float[] pos) {
    if (pos == null || pos.length < 3) {
      return null;
    }
    if (!Float.isFinite(pos[0]) || !Float.isFinite(pos[1]) || !Float.isFinite(pos[2])) {
      return null;
    }
    return new Vec(pos[0], pos[1], pos[2]);
  }
}
