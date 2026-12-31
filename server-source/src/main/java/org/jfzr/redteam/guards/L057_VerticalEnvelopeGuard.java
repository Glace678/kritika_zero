// 【模块职责】强制校验垂直 Y 轴统一单位重力包络、负向遁地/终速边界、反空中螺旋棘轮与击飞参数防呆。
// 【上游入口与下游输出】供移动风控链路与击飞求解器调用，消费位置/权威参数并输出 Signal 或校验后的 Motion。
// 【线程模型与不变量】实例按角色会话单线程持有；仅在校验通过时推进 accepted、lastGroundedY 与滞空状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】改完跑 build.py 与 org.jfzr.redteam.fuzz.MovementTeleportFuzzTest。

package org.jfzr.redteam.guards;

import org.jfzr.fairplay.MovementConsistencyValidator.Authority;
import org.jfzr.fairplay.MovementConsistencyValidator.Transition;
import org.jfzr.fairplay.Signal;
import org.jfzr.fairplay.Signal.Kind;
import org.jfzr.physics.KnockbackLaunchSolver;
import org.jfzr.physics.Vec;

/**
 * L057 vertical-axis physical envelope guard capsule.
 *
 * <p>Enforces: (1) unified scene-unit gravity ballistic/float envelope, (2) negative-Y terminal
 * fall speed and ground-drop clipping limits, (3) anti-aerial spiral ground-ratchet window, and (4)
 * finite non-negative knockback hold validation.
 */
public final class L057_VerticalEnvelopeGuard {
  public static final double GRAVITY_SCENE = 981.0;
  public static final double MAX_FALL_SPEED = 1800.0;
  public static final double MAX_DROP_BELOW_GROUND = 350.0;
  public static final double GROUND_CONTACT_EPSILON = 0.3;
  public static final double AIR_TIME_TOLERANCE_SEC = 0.38;
  public static final double RISE_LEAD_SEC = 0.18;
  public static final double FALL_STEP_MARGIN = 5.0;
  public static final double MAX_DOWNHILL_STEP_Y = 120.0;
  public static final double MAX_SLOPE_STEP_Y = 2.0;
  public static final double MAX_SLOPE_GRADIENT = 0.5;
  public static final double MAX_UNCONFIRMED_CLIMB_Y = 40.0;
  public static final int MAX_UNCONFIRMED_CLIMB_STEPS = 20;
  public static final double MIN_CLIMB_STRAIGHTNESS = 0.55;
  private static final int MIN_SPIRAL_CHECK_STEPS = 4;
  private static final double BASE_HEIGHT_MARGIN = 0.8;
  private static final double MAX_HEIGHT_MARGIN = 30.0;
  private static final double HEIGHT_MARGIN_RATIO = 0.15;

  private final double gravitySceneUnits;
  private final double maxUnconfirmedClimbY;
  private final int maxUnconfirmedClimbSteps;

  private Vec accepted;
  private long lastMs = -1L;
  private long airStartMs = -1L;
  private double airFloorY = Double.NaN;
  private double lastGroundedY = Double.NaN;

  private Vec climbAnchor;
  private double climbStartY = Double.NaN;
  private double unconfirmedClimbGain;
  private double unconfirmedClimbPath;
  private int unconfirmedClimbSteps;

  public L057_VerticalEnvelopeGuard() {
    this(GRAVITY_SCENE, MAX_UNCONFIRMED_CLIMB_Y, MAX_UNCONFIRMED_CLIMB_STEPS);
  }

  public L057_VerticalEnvelopeGuard(double gravitySceneUnits) {
    this(gravitySceneUnits, MAX_UNCONFIRMED_CLIMB_Y, MAX_UNCONFIRMED_CLIMB_STEPS);
  }

  public L057_VerticalEnvelopeGuard(
      double gravitySceneUnits, double maxUnconfirmedClimbY, int maxUnconfirmedClimbSteps) {
    if (!Double.isFinite(gravitySceneUnits) || gravitySceneUnits <= 0.0) {
      throw new IllegalArgumentException("gravitySceneUnits must be finite and positive");
    }
    if (!Double.isFinite(maxUnconfirmedClimbY) || maxUnconfirmedClimbY < 0.0) {
      throw new IllegalArgumentException("maxUnconfirmedClimbY must be finite and non-negative");
    }
    if (maxUnconfirmedClimbSteps < 0) {
      throw new IllegalArgumentException("maxUnconfirmedClimbSteps must be non-negative");
    }
    this.gravitySceneUnits = gravitySceneUnits;
    this.maxUnconfirmedClimbY = maxUnconfirmedClimbY;
    this.maxUnconfirmedClimbSteps = maxUnconfirmedClimbSteps;
  }

  public double gravitySceneUnits() {
    return gravitySceneUnits;
  }

  public Vec lastAccepted() {
    return accepted;
  }

  public double lastGroundedY() {
    return lastGroundedY;
  }

  public long airStartMs() {
    return airStartMs;
  }

  public double maxAllowedAirSeconds(Authority authority) {
    if (authority == null) {
      throw new IllegalArgumentException("authority");
    }
    double floatSec = authority.floatMs() / 1000.0;
    return 2.0 * authority.jump() / gravitySceneUnits + floatSec + AIR_TIME_TOLERANCE_SEC;
  }

  public double peakHeightCap(double groundY, Authority authority) {
    if (!Double.isFinite(groundY) || authority == null) {
      throw new IllegalArgumentException("groundY/authority");
    }
    double apex = apexHeight(authority.jump());
    return groundY + apex + heightMargin(apex);
  }

  /** Confirms authoritative terrain/platform elevation and resets the unconfirmed climb window. */
  public void confirmGround(double confirmedGroundY) {
    if (!Double.isFinite(confirmedGroundY)) {
      throw new IllegalArgumentException("confirmedGroundY");
    }
    this.lastGroundedY = confirmedGroundY;
    resetClimbWindow();
  }

  public Signal observe(long atMs, Vec position, Authority authority, Transition transition) {
    return observe(atMs, position, authority, transition, false);
  }

  public Signal observe(
      long atMs,
      Vec position,
      Authority authority,
      Transition transition,
      boolean allowDropTransition) {
    if (atMs < 0L || position == null || authority == null || transition == null) {
      throw new IllegalArgumentException("invalid vertical observation input");
    }
    if (lastMs < 0L || transition != Transition.NONE) {
      return applyAuthorizedReset(atMs, position);
    }
    if (atMs < lastMs) {
      return new Signal(Kind.CLOCK, 65, atMs - lastMs, 0.0, false);
    }

    double dy = position.y() - accepted.y();
    double planar = position.minus(accepted).planar();
    double dtSec = (atMs - lastMs) / 1000.0;
    double ground = Double.isNaN(lastGroundedY) ? accepted.y() : lastGroundedY;

    if (dy < 0.0) {
      Signal fallSignal = checkNegativeY(position, dy, planar, dtSec, ground, allowDropTransition);
      if (!fallSignal.allowedEvent()) {
        return fallSignal;
      }
      commitDescent(atMs, position, dy, planar, ground, allowDropTransition);
      return Signal.OK;
    }

    if (isSlopeCandidate(position, dy, planar, ground)) {
      Signal ratchetSignal = evaluateSlopeRatchet(position, dy, planar, ground);
      if (!ratchetSignal.allowedEvent()) {
        return ratchetSignal;
      }
      commitGroundStep(atMs, position, position.y());
      return Signal.OK;
    }

    Signal flightSignal = checkPositiveEnvelope(atMs, position, ground, authority);
    if (!flightSignal.allowedEvent()) {
      return flightSignal;
    }
    commitAirOrLevel(atMs, position, ground);
    return Signal.OK;
  }

  /** Creates a validated KnockbackLaunchSolver.Motion rejecting negative or non-finite hold. */
  public static KnockbackLaunchSolver.Motion safeMotion(double up, double hold, double back) {
    return safeMotion(Vec.ZERO, up, hold, back, false);
  }

  /** Creates a validated KnockbackLaunchSolver.Motion with explicit position and apex flag. */
  public static KnockbackLaunchSolver.Motion safeMotion(
      Vec position, double up, double hold, double back, boolean apexReached) {
    if (position == null) {
      throw new IllegalArgumentException("position");
    }
    if (!Double.isFinite(hold) || hold < 0.0) {
      throw new IllegalArgumentException("hold must be finite and non-negative");
    }
    if (!Double.isFinite(up) || !Double.isFinite(back)) {
      throw new IllegalArgumentException("launch velocity components must be finite");
    }
    return new KnockbackLaunchSolver.Motion(position, new Vec(back, up, 0.0), hold, apexReached);
  }

  /** Validates an existing Motion before delegating to KnockbackLaunchSolver.tick. */
  public static KnockbackLaunchSolver.Motion safeTick(
      KnockbackLaunchSolver.Motion motion, double dt) {
    if (motion == null || motion.position() == null || motion.velocity() == null) {
      throw new IllegalArgumentException("motion");
    }
    if (!Double.isFinite(motion.hold()) || motion.hold() < 0.0) {
      throw new IllegalArgumentException("hold must be finite and non-negative");
    }
    return KnockbackLaunchSolver.tick(motion, dt);
  }

  private Signal applyAuthorizedReset(long atMs, Vec position) {
    if (lastMs >= 0L && atMs < lastMs) {
      return new Signal(Kind.CLOCK, 65, atMs, lastMs, false);
    }
    accepted = position;
    lastMs = atMs;
    lastGroundedY = position.y();
    airStartMs = -1L;
    airFloorY = position.y();
    resetClimbWindow();
    return Signal.OK;
  }

  private Signal checkNegativeY(
      Vec position,
      double dy,
      double planar,
      double dtSec,
      double ground,
      boolean allowDropTransition) {
    double fallDistance = -dy;
    double maxFallStep =
        MAX_FALL_SPEED * dtSec + 0.5 * gravitySceneUnits * dtSec * dtSec + FALL_STEP_MARGIN;
    if (!allowDropTransition && fallDistance > maxFallStep) {
      return new Signal(Kind.GEOMETRY, 85, fallDistance, maxFallStep, false);
    }
    double dropBelowGround = ground - position.y();
    if (!allowDropTransition && dropBelowGround > MAX_DROP_BELOW_GROUND) {
      return new Signal(Kind.GEOMETRY, 85, position.y(), ground - MAX_DROP_BELOW_GROUND, false);
    }
    return Signal.OK;
  }

  private void commitDescent(
      long atMs,
      Vec position,
      double dy,
      double planar,
      double ground,
      boolean allowDropTransition) {
    boolean gentleDownhill =
        airStartMs < 0L && (-dy) <= MAX_DOWNHILL_STEP_Y && planar >= (-dy) * 2.0;
    if (allowDropTransition || gentleDownhill) {
      lastGroundedY = position.y();
      airStartMs = -1L;
      resetClimbWindow();
    } else if (position.y() <= ground + GROUND_CONTACT_EPSILON) {
      airStartMs = -1L;
      if (!Double.isNaN(climbStartY) && position.y() <= climbStartY + GROUND_CONTACT_EPSILON) {
        resetClimbWindow();
      }
    }
    accepted = position;
    lastMs = atMs;
  }

  private boolean isSlopeCandidate(Vec position, double dy, double planar, double ground) {
    if (airStartMs >= 0L || dy <= 0.0 || dy > MAX_SLOPE_STEP_Y) {
      return false;
    }
    double aboveGround = position.y() - ground;
    return aboveGround > 0.0
        && aboveGround <= MAX_SLOPE_STEP_Y
        && planar > 0.0
        && dy <= planar * MAX_SLOPE_GRADIENT;
  }

  private Signal evaluateSlopeRatchet(Vec position, double dy, double planar, double ground) {
    Vec anchor = climbAnchor == null ? accepted : climbAnchor;
    double startY = Double.isNaN(climbStartY) ? ground : climbStartY;
    double nextGain = unconfirmedClimbGain + dy;
    int nextSteps = unconfirmedClimbSteps + 1;
    double nextPath = unconfirmedClimbPath + planar;
    double netPlanar = position.minus(anchor).planar();

    boolean overGain = nextGain > maxUnconfirmedClimbY;
    boolean overSteps = nextSteps > maxUnconfirmedClimbSteps;
    boolean spiralDetected =
        nextSteps >= MIN_SPIRAL_CHECK_STEPS && netPlanar < nextPath * MIN_CLIMB_STRAIGHTNESS;

    if (overGain || overSteps || spiralDetected) {
      return new Signal(Kind.FLIGHT, 60, position.y(), startY + maxUnconfirmedClimbY, false);
    }

    climbAnchor = anchor;
    climbStartY = startY;
    unconfirmedClimbGain = nextGain;
    unconfirmedClimbSteps = nextSteps;
    unconfirmedClimbPath = nextPath;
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
      airStartMs = -1L;
      airFloorY = ground;
    } else if (airStartMs < 0L) {
      airStartMs = atMs;
      airFloorY = ground;
    }
    accepted = position;
    lastMs = atMs;
  }

  private void commitGroundStep(long atMs, Vec position, double newGroundY) {
    lastGroundedY = newGroundY;
    airStartMs = -1L;
    accepted = position;
    lastMs = atMs;
  }

  private double computeHeightCap(double floorY, double elapsedSec, Authority authority) {
    double jump = authority.jump();
    double floatSec = authority.floatMs() / 1000.0;
    double tApex = jump / gravitySceneUnits;
    double hApex = apexHeight(jump);
    double margin = heightMargin(hApex);

    double riseElapsed = Math.min(tApex, elapsedSec + RISE_LEAD_SEC);
    double heightOffset;
    if (elapsedSec <= tApex) {
      heightOffset = jump * riseElapsed - 0.5 * gravitySceneUnits * riseElapsed * riseElapsed;
    } else if (elapsedSec <= tApex + floatSec) {
      heightOffset = hApex;
    } else {
      double tFall = elapsedSec - tApex - floatSec;
      heightOffset = Math.max(0.0, hApex - 0.5 * gravitySceneUnits * tFall * tFall);
    }
    return floorY + heightOffset + margin;
  }

  private double apexHeight(double jump) {
    return (jump * jump) / (2.0 * gravitySceneUnits);
  }

  private double heightMargin(double hApex) {
    return BASE_HEIGHT_MARGIN + Math.min(MAX_HEIGHT_MARGIN, hApex * HEIGHT_MARGIN_RATIO);
  }

  private void resetClimbWindow() {
    climbAnchor = null;
    climbStartY = Double.NaN;
    unconfirmedClimbGain = 0.0;
    unconfirmedClimbPath = 0.0;
    unconfirmedClimbSteps = 0;
  }
}
