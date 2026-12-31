// 【模块职责】交付 L057 全量垂直物理包络与防棘轮/防原地悬浮守卫胶囊，统一厘米制重力、负向坠落终速与接地确认约束。
// 【上游入口与下游输出】供 FairPlayReportBridge 与 MovementConsistencyValidator 接线调用，消费坐标与权威参数并输出 Signal 或 GroundState。
// 【线程模型与不变量】实例按单会话单线程持有；仅在校验通过时推进 accepted、lastGroundedY 与 continuousSlopeGainY，禁止平步包清零累计爬升量。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 server-source/build.py 与 org.jfzr.redteam.fuzz.L057_VerticalBypassFuzzTest 验证全绿。

package org.jfzr.redteam.guards;

import org.jfzr.fairplay.MovementConsistencyValidator.Authority;
import org.jfzr.fairplay.MovementConsistencyValidator.Transition;
import org.jfzr.fairplay.Signal;
import org.jfzr.fairplay.Signal.Kind;
import org.jfzr.physics.Vec;

/**
 * L057 full vertical physical envelope and anti-ratchet/anti-hover guard capsule.
 *
 * <p>Closes three vertical-axis bypasses without modifying shared production classes:
 *
 * <ol>
 *   <li>Negative-Y instant underground clipping (e.g. 1ms drop to {@code -9999}) via free-fall
 *       terminal velocity envelope and scene minimum terrain floor checks.
 *   <li>Gravity unit mismatch on {@code DASH_AUTHORITY} / {@code KNOCKBACK_AUTHORITY} via unified
 *       centimeter-scale {@link #GRAVITY_CM_S2} ({@code 981.0 cm/s^2}).
 *   <li>Flat-step ratchet ({@code +2.0} alternating with {@code stepDy=0}) and in-place {@code
 *       +0.05} hover bypasses by tightening ground confirmation to {@code stepDy <= 0.0} and
 *       forbidding flat-step resets of {@code continuousSlopeGainY}.
 * </ol>
 */
public final class L057_VerticalRatchetGuard {
  public static final double GRAVITY_CM_S2 = 981.0;
  public static final double METER_SCALE_GRAVITY_CUTOFF = 100.0;
  public static final double DEFAULT_SCENE_MIN_Y = -500.0;
  public static final double MAX_DROP_BELOW_GROUND = 350.0;
  public static final double TERMINAL_FALL_SPEED_CM_S = 2400.0;
  public static final double FALL_VELOCITY_MARGIN_CM_S = 350.0;
  public static final double FALL_STEP_MARGIN_CM = 15.0;
  public static final double GROUND_CONTACT_EPSILON = 0.3;
  public static final double MAX_SLOPE_STEP_Y = 2.0;
  public static final double MAX_CONTINUOUS_SLOPE_GAIN_Y = 24.0;
  public static final double MAX_UNSUPPORTED_AIR_HEIGHT = 50.0;
  public static final double MAX_DOWNHILL_STEP_Y = 30.0;
  public static final double AIR_TIME_TOLERANCE_SEC = 0.38;
  public static final double RISE_LEAD_SEC = 0.18;
  private static final double BASE_HEIGHT_MARGIN = 0.8;
  private static final double MAX_HEIGHT_MARGIN = 30.0;
  private static final double HEIGHT_MARGIN_RATIO = 0.15;

  public static final Authority DEFAULT_AUTHORITY_CM =
      new Authority(600.0, 1.5, 1.2, 200.0, 600.0, 1000L, GRAVITY_CM_S2);
  public static final Authority DASH_AUTHORITY_CM =
      new Authority(600.0, 1.5, 1.2, 2400.0, 600.0, 1000L, GRAVITY_CM_S2);
  public static final Authority KNOCKBACK_AUTHORITY_CM =
      new Authority(600.0, 1.5, 1.2, 2400.0, 1800.0, 3000L, GRAVITY_CM_S2);

  /** Immutable snapshot for 1-line wiring into {@code FairPlayReportBridge.updateGroundedY}. */
  public record GroundState(double lastGroundedY, double continuousSlopeGainY) {}

  private final double gravityCmS2;
  private final double sceneMinY;
  private final double maxContinuousSlopeGainY;

  private Vec accepted;
  private long lastMs = -1L;
  private long airStartMs = -1L;
  private double airFloorY = Double.NaN;
  private double lastGroundedY = Double.NaN;
  private double continuousSlopeGainY;
  private double fallElapsedSec;

  public L057_VerticalRatchetGuard() {
    this(GRAVITY_CM_S2, DEFAULT_SCENE_MIN_Y, MAX_CONTINUOUS_SLOPE_GAIN_Y);
  }

  public L057_VerticalRatchetGuard(
      double gravityCmS2, double sceneMinY, double maxContinuousSlopeGainY) {
    if (!Double.isFinite(gravityCmS2) || gravityCmS2 <= 0.0) {
      throw new IllegalArgumentException("gravityCmS2 must be finite and positive");
    }
    if (!Double.isFinite(sceneMinY)) {
      throw new IllegalArgumentException("sceneMinY must be finite");
    }
    if (!Double.isFinite(maxContinuousSlopeGainY) || maxContinuousSlopeGainY < 0.0) {
      throw new IllegalArgumentException("maxContinuousSlopeGainY must be finite and non-negative");
    }
    this.gravityCmS2 = gravityCmS2;
    this.sceneMinY = sceneMinY;
    this.maxContinuousSlopeGainY = maxContinuousSlopeGainY;
  }

  /** Normalizes legacy meter-scale authorities (e.g. g=9.81) to centimeter-scale gravity 981.0. */
  public static Authority normalizeAuthority(Authority authority) {
    if (authority == null) {
      throw new IllegalArgumentException("authority");
    }
    if (authority.gravity() >= METER_SCALE_GRAVITY_CUTOFF) {
      return authority;
    }
    return new Authority(
        authority.base(),
        authority.buff(),
        authority.sprint(),
        authority.skill(),
        authority.jump(),
        authority.floatMs(),
        GRAVITY_CM_S2);
  }

  /**
   * One-line negative-Y check suitable for wiring at {@code MovementConsistencyValidator.java:282}.
   */
  public static Signal validateNegativeY(
      double prevY, double nextY, double groundY, double dtSec, double sceneMinY) {
    if (!Double.isFinite(prevY) || !Double.isFinite(nextY) || !Double.isFinite(groundY)) {
      return new Signal(Kind.GEOMETRY, 85, 1.0, 0.0, false);
    }
    if (nextY < sceneMinY) {
      return new Signal(Kind.GEOMETRY, 85, nextY, sceneMinY, false);
    }
    double clampedDt = Math.max(0.0, dtSec);
    double fallDistance = prevY - nextY;
    if (fallDistance > 0.0) {
      double vMax = Math.min(TERMINAL_FALL_SPEED_CM_S, GRAVITY_CM_S2 * clampedDt + FALL_VELOCITY_MARGIN_CM_S);
      double maxFallStep =
          vMax * clampedDt + 0.5 * GRAVITY_CM_S2 * clampedDt * clampedDt + FALL_STEP_MARGIN_CM;
      if (fallDistance > maxFallStep) {
        return new Signal(Kind.GEOMETRY, 85, fallDistance, maxFallStep, false);
      }
    }
    if (groundY - nextY > MAX_DROP_BELOW_GROUND) {
      return new Signal(Kind.GEOMETRY, 85, nextY, groundY - MAX_DROP_BELOW_GROUND, false);
    }
    return Signal.OK;
  }

  /**
   * One-line anti-ratchet ground transition suitable for wiring at {@code
   * FairPlayReportBridge.java:1897}.
   */
  public static GroundState nextGroundState(
      double lastGroundedY,
      double continuousSlopeGainY,
      Vec prevAccepted,
      Vec current,
      double ground,
      boolean terrainConfirmed) {
    return nextGroundState(
        lastGroundedY,
        continuousSlopeGainY,
        prevAccepted,
        current,
        ground,
        terrainConfirmed,
        MAX_CONTINUOUS_SLOPE_GAIN_Y);
  }

  public static GroundState nextGroundState(
      double lastGroundedY,
      double continuousSlopeGainY,
      Vec prevAccepted,
      Vec current,
      double ground,
      boolean terrainConfirmed,
      double maxSlopeGainY) {
    if (current == null || !isFiniteVec(current)) {
      return new GroundState(lastGroundedY, continuousSlopeGainY);
    }
    if (Double.isNaN(lastGroundedY) || prevAccepted == null || terrainConfirmed) {
      return new GroundState(current.y(), 0.0);
    }
    double stepDy = current.y() - prevAccepted.y();
    if (current.y() <= ground + GROUND_CONTACT_EPSILON && stepDy <= 0.0) {
      double nextGain = stepDy < 0.0 ? Math.max(0.0, continuousSlopeGainY + stepDy) : continuousSlopeGainY;
      double nextGround = Math.min(lastGroundedY, current.y());
      return new GroundState(nextGround, nextGain);
    }
    double dy = current.y() - ground;
    double planar = current.minus(prevAccepted).planar();
    if (isValidSlopeAdvance(stepDy, dy, planar, continuousSlopeGainY, maxSlopeGainY)) {
      return new GroundState(current.y(), continuousSlopeGainY + stepDy);
    }
    return new GroundState(lastGroundedY, continuousSlopeGainY);
  }

  public Vec lastAccepted() {
    return accepted;
  }

  public double lastGroundedY() {
    return lastGroundedY;
  }

  public double continuousSlopeGainY() {
    return continuousSlopeGainY;
  }

  public long airStartMs() {
    return airStartMs;
  }

  public double maxAllowedAirSeconds(Authority authority) {
    Authority normalized = normalizeAuthority(authority);
    double effectiveG = Math.max(gravityCmS2, normalized.gravity());
    double floatSec = normalized.floatMs() / 1000.0;
    return 2.0 * normalized.jump() / effectiveG + floatSec + AIR_TIME_TOLERANCE_SEC;
  }

  /** Confirms authoritative terrain support and resets continuous unconfirmed slope gain. */
  public void confirmGround(double confirmedGroundY) {
    if (!Double.isFinite(confirmedGroundY)) {
      throw new IllegalArgumentException("confirmedGroundY");
    }
    this.lastGroundedY = confirmedGroundY;
    this.continuousSlopeGainY = 0.0;
    this.airStartMs = -1L;
    this.fallElapsedSec = 0.0;
  }

  public Signal observe(long atMs, Vec position, Authority authority, Transition transition) {
    return observe(atMs, position, authority, transition, false, false);
  }

  public Signal observe(
      long atMs,
      Vec position,
      Authority authority,
      Transition transition,
      boolean allowDropTransition,
      boolean terrainConfirmed) {
    if (atMs < 0L || position == null || authority == null || transition == null) {
      throw new IllegalArgumentException("invalid vertical observation input");
    }
    if (!isFiniteVec(position)) {
      return new Signal(Kind.GEOMETRY, 85, 1.0, 0.0, false);
    }
    if (lastMs < 0L || transition != Transition.NONE) {
      return applyAuthorizedReset(atMs, position);
    }
    if (atMs < lastMs) {
      return new Signal(Kind.CLOCK, 65, atMs - lastMs, 0.0, false);
    }

    Authority effectiveAuth = normalizeAuthority(authority);
    double stepDy = position.y() - accepted.y();
    double planar = position.minus(accepted).planar();
    double dtSec = (atMs - lastMs) / 1000.0;
    double ground = Double.isNaN(lastGroundedY) ? accepted.y() : lastGroundedY;

    if (stepDy < 0.0 || position.y() < sceneMinY) {
      return handleDescent(atMs, position, stepDy, planar, dtSec, ground, allowDropTransition, terrainConfirmed);
    }

    fallElapsedSec = 0.0;
    return handleAscentOrLevel(atMs, position, stepDy, planar, ground, effectiveAuth, terrainConfirmed);
  }

  private Signal applyAuthorizedReset(long atMs, Vec position) {
    if (lastMs >= 0L && atMs < lastMs) {
      return new Signal(Kind.CLOCK, 65, atMs, lastMs, false);
    }
    accepted = position;
    lastMs = atMs;
    lastGroundedY = position.y();
    continuousSlopeGainY = 0.0;
    airStartMs = -1L;
    airFloorY = position.y();
    fallElapsedSec = 0.0;
    return Signal.OK;
  }

  private Signal handleDescent(
      long atMs,
      Vec position,
      double stepDy,
      double planar,
      double dtSec,
      double ground,
      boolean allowDropTransition,
      boolean terrainConfirmed) {
    if (position.y() < sceneMinY) {
      return new Signal(Kind.GEOMETRY, 85, position.y(), sceneMinY, false);
    }
    double nextFallSec = fallElapsedSec + dtSec;
    double fallDistance = -stepDy;
    double vMax = Math.min(TERMINAL_FALL_SPEED_CM_S, gravityCmS2 * nextFallSec + FALL_VELOCITY_MARGIN_CM_S);
    double maxFallStep = vMax * dtSec + 0.5 * gravityCmS2 * dtSec * dtSec + FALL_STEP_MARGIN_CM;
    if (!allowDropTransition && fallDistance > maxFallStep) {
      return new Signal(Kind.GEOMETRY, 85, fallDistance, maxFallStep, false);
    }
    if (!allowDropTransition && !terrainConfirmed && (ground - position.y()) > MAX_DROP_BELOW_GROUND) {
      return new Signal(Kind.GEOMETRY, 85, position.y(), ground - MAX_DROP_BELOW_GROUND, false);
    }
    commitDescent(atMs, position, stepDy, planar, ground, nextFallSec, allowDropTransition, terrainConfirmed);
    return Signal.OK;
  }

  private void commitDescent(
      long atMs,
      Vec position,
      double stepDy,
      double planar,
      double ground,
      double nextFallSec,
      boolean allowDropTransition,
      boolean terrainConfirmed) {
    boolean gentleDownhill =
        airStartMs < 0L && (-stepDy) <= MAX_DOWNHILL_STEP_Y && planar >= (-stepDy) * 2.0;
    if (terrainConfirmed || allowDropTransition) {
      lastGroundedY = position.y();
      continuousSlopeGainY = 0.0;
      airStartMs = -1L;
      fallElapsedSec = 0.0;
    } else if (gentleDownhill) {
      lastGroundedY = position.y();
      continuousSlopeGainY = Math.max(0.0, continuousSlopeGainY + stepDy);
      airStartMs = -1L;
      fallElapsedSec = 0.0;
    } else if (position.y() <= ground + GROUND_CONTACT_EPSILON) {
      GroundState next =
          nextGroundState(
              lastGroundedY, continuousSlopeGainY, accepted, position, ground, false, maxContinuousSlopeGainY);
      lastGroundedY = next.lastGroundedY();
      continuousSlopeGainY = next.continuousSlopeGainY();
      airStartMs = -1L;
      fallElapsedSec = 0.0;
    } else {
      fallElapsedSec = nextFallSec;
    }
    accepted = position;
    lastMs = atMs;
  }

  private Signal handleAscentOrLevel(
      long atMs,
      Vec position,
      double stepDy,
      double planar,
      double ground,
      Authority authority,
      boolean terrainConfirmed) {
    if (terrainConfirmed) {
      lastGroundedY = position.y();
      continuousSlopeGainY = 0.0;
      airStartMs = -1L;
      accepted = position;
      lastMs = atMs;
      return Signal.OK;
    }

    double dy = position.y() - ground;
    if (airStartMs < 0L
        && isValidSlopeAdvance(stepDy, dy, planar, continuousSlopeGainY, maxContinuousSlopeGainY)) {
      continuousSlopeGainY += stepDy;
      lastGroundedY = position.y();
      accepted = position;
      lastMs = atMs;
      return Signal.OK;
    }

    if (continuousSlopeGainY >= maxContinuousSlopeGainY
        && position.y() - ground > MAX_UNSUPPORTED_AIR_HEIGHT) {
      return new Signal(Kind.FLIGHT, 60, position.y(), ground + MAX_UNSUPPORTED_AIR_HEIGHT, false);
    }

    Signal flightSignal = checkPositiveEnvelope(atMs, position, ground, authority);
    if (!flightSignal.allowedEvent()) {
      return flightSignal;
    }
    commitAirOrLevel(atMs, position, ground);
    return Signal.OK;
  }

  private Signal checkPositiveEnvelope(
      long atMs, Vec position, double ground, Authority authority) {
    if (position.y() <= ground + GROUND_CONTACT_EPSILON) {
      return Signal.OK;
    }
    long effectiveAirStart = airStartMs < 0L ? atMs : airStartMs;
    double effectiveFloor = airStartMs < 0L ? ground : Math.max(airFloorY, ground);
    double elapsedSec = (atMs - effectiveAirStart) / 1000.0;
    double maxAirSec = maxAllowedAirSeconds(authority);
    double cap = computeHeightCap(effectiveFloor, elapsedSec, authority);
    if (elapsedSec > maxAirSec || position.y() > cap) {
      return new Signal(Kind.FLIGHT, 60, position.y(), cap, false);
    }
    return Signal.OK;
  }

  private void commitAirOrLevel(long atMs, Vec position, double ground) {
    if (position.y() <= ground + GROUND_CONTACT_EPSILON) {
      GroundState next =
          nextGroundState(
              lastGroundedY, continuousSlopeGainY, accepted, position, ground, false, maxContinuousSlopeGainY);
      lastGroundedY = next.lastGroundedY();
      continuousSlopeGainY = next.continuousSlopeGainY();
      airStartMs = -1L;
      airFloorY = lastGroundedY;
    } else if (airStartMs < 0L) {
      airStartMs = atMs;
      airFloorY = ground;
    }
    accepted = position;
    lastMs = atMs;
  }

  private double computeHeightCap(double floorY, double elapsedSec, Authority authority) {
    double effectiveG = Math.max(gravityCmS2, authority.gravity());
    double jump = authority.jump();
    double floatSec = authority.floatMs() / 1000.0;
    double tApex = jump / effectiveG;
    double hApex = (jump * jump) / (2.0 * effectiveG);
    double margin = BASE_HEIGHT_MARGIN + Math.min(MAX_HEIGHT_MARGIN, hApex * HEIGHT_MARGIN_RATIO);

    double heightOffset;
    if (elapsedSec <= tApex) {
      double riseElapsed = Math.min(tApex, elapsedSec + RISE_LEAD_SEC);
      heightOffset = jump * riseElapsed - 0.5 * effectiveG * riseElapsed * riseElapsed;
    } else if (elapsedSec <= tApex + floatSec) {
      heightOffset = hApex;
    } else {
      double tFall = elapsedSec - tApex - floatSec;
      heightOffset = Math.max(0.0, hApex - 0.5 * effectiveG * tFall * tFall);
    }
    return floorY + heightOffset + margin;
  }

  private static boolean isValidSlopeAdvance(
      double stepDy, double dy, double planar, double currentSlopeGainY, double maxSlopeGainY) {
    return stepDy > 0.0
        && dy > 0.0
        && stepDy <= MAX_SLOPE_STEP_Y
        && dy <= MAX_SLOPE_STEP_Y
        && planar >= stepDy * 2.0
        && currentSlopeGainY + stepDy <= maxSlopeGainY;
  }

  private static boolean isFiniteVec(Vec v) {
    return Double.isFinite(v.x()) && Double.isFinite(v.y()) && Double.isFinite(v.z());
  }
}
