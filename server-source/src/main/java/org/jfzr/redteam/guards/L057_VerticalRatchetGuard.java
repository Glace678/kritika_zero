// 【模块职责】强制校验全量垂直 Y 轴厘米制重力包络、负向坠落终速与场景下界、防平步棘轮及反原地悬浮接地判定。
// 【上游入口与下游输出】供移动风控桥接层与红队实弹靶场调用，消费位移样本与权威参数并输出 Signal 或更新后的接地状态。
// 【线程模型与不变量】实例按角色会话单线程持有；仅在校验通过时推进 accepted、lastGroundedY 与滞空/坠落计时，绝不因单次平步包清零连续爬升量。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 server-source/build.py 与 org.jfzr.redteam.fuzz.L057_VerticalBypassFuzzTest 验证全绿。

package org.jfzr.redteam.guards;

import org.jfzr.fairplay.MovementConsistencyValidator.Authority;
import org.jfzr.fairplay.MovementConsistencyValidator.Transition;
import org.jfzr.fairplay.Signal;
import org.jfzr.fairplay.Signal.Kind;
import org.jfzr.physics.Vec;

/**
 * L057 全量垂直物理包络与防棘轮悬浮守卫胶囊。
 *
 * <p>闭环修复三处垂直防线漏洞：
 * <ol>
 *   <li>统一厘米制重力 {@link #GRAVITY_CM_S2}（981.0 cm/s²），收敛 DASH/KNOCKBACK 滞空包络；
 *   <li>负向 Y 轴自由落体终速包络与场景最低地形下界校验，拦截 1ms 瞬降 -9999 遁地；
 *   <li>接地确认收紧为 {@code stepDy <= 0.0}，且 {@code continuousSlopeGainY} 仅在真实地形支撑或显著回落时衰减，
 *       彻底封堵 {@code +0.05} 原地悬浮与交替 {@code +2.0}+平步包棘轮爬升。
 * </ol>
 */
public final class L057_VerticalRatchetGuard {
  public static final double GRAVITY_CM_S2 = 981.0;
  public static final double DEFAULT_MIN_TERRAIN_Y = -500.0;
  public static final double MAX_TERMINAL_FALL_SPEED = 2400.0;
  public static final double FALL_SPEED_MARGIN = 350.0;
  public static final double STEP_DOWN_MARGIN = 25.0;
  public static final double MAX_DROP_BELOW_GROUND = 400.0;
  public static final double MAX_DOWNHILL_STEP_Y = 120.0;
  public static final double GROUND_CONTACT_EPSILON = 0.3;
  public static final double GROUND_CONFIRM_MAX_DY = 0.0;
  public static final double MAX_SLOPE_STEP_Y = 2.0;
  public static final double MIN_SLOPE_PLANAR_RATIO = 2.0;
  public static final double DEFAULT_MAX_CONTINUOUS_SLOPE_GAIN_Y = 6.0;
  public static final double MAX_UNSUPPORTED_AIR_HEIGHT = 50.0;
  public static final double AIR_TIME_TOLERANCE_SEC = 0.38;
  public static final double RISE_LEAD_SEC = 0.18;
  private static final double BASE_HEIGHT_MARGIN = 0.8;
  private static final double MAX_HEIGHT_MARGIN = 30.0;
  private static final double HEIGHT_MARGIN_RATIO = 0.15;

  public static final Authority DEFAULT_AUTHORITY =
      new Authority(600.0, 1.5, 1.2, 200.0, 600.0, 1000L, GRAVITY_CM_S2);
  public static final Authority DASH_AUTHORITY =
      new Authority(600.0, 1.5, 1.2, 2400.0, 600.0, 1000L, GRAVITY_CM_S2);
  public static final Authority KNOCKBACK_AUTHORITY =
      new Authority(600.0, 1.5, 1.2, 2400.0, 1800.0, 3000L, GRAVITY_CM_S2);

  /** 无状态接地快照，供 FairPlayReportBridge 次日 1 行接线复用。 */
  public record GroundState(
      double lastGroundedY, double continuousSlopeGainY, double confirmedFloorY) {}

  private final double minTerrainY;
  private final double maxContinuousSlopeGainY;

  private Vec accepted;
  private long lastMs = -1L;
  private long airStartMs = -1L;
  private long fallStartMs = -1L;
  private double airFloorY = Double.NaN;
  private double lastGroundedY = Double.NaN;
  private double confirmedFloorY = Double.NaN;
  private double continuousSlopeGainY;

  public L057_VerticalRatchetGuard() {
    this(DEFAULT_MIN_TERRAIN_Y, DEFAULT_MAX_CONTINUOUS_SLOPE_GAIN_Y);
  }

  public L057_VerticalRatchetGuard(double minTerrainY, double maxContinuousSlopeGainY) {
    if (!Double.isFinite(minTerrainY)) {
      throw new IllegalArgumentException("minTerrainY must be finite");
    }
    if (!Double.isFinite(maxContinuousSlopeGainY) || maxContinuousSlopeGainY < 0.0) {
      throw new IllegalArgumentException("maxContinuousSlopeGainY must be finite and non-negative");
    }
    this.minTerrainY = minTerrainY;
    this.maxContinuousSlopeGainY = maxContinuousSlopeGainY;
  }

  /** 将任意 Authority 规范化为厘米制重力（981.0 cm/s²），防止 6 参构造器遗漏导致滞空膨胀。 */
  public static Authority withCmGravity(Authority authority) {
    if (authority == null) {
      throw new IllegalArgumentException("authority");
    }
    if (authority.gravity() >= GRAVITY_CM_S2) {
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

  public double minTerrainY() {
    return minTerrainY;
  }

  public double maxAllowedAirSeconds(Authority authority) {
    Authority normalized = withCmGravity(authority);
    double floatSec = normalized.floatMs() / 1000.0;
    return 2.0 * normalized.jump() / normalized.gravity() + floatSec + AIR_TIME_TOLERANCE_SEC;
  }

  public double peakHeightCap(double groundY, Authority authority) {
    if (!Double.isFinite(groundY)) {
      throw new IllegalArgumentException("groundY");
    }
    Authority normalized = withCmGravity(authority);
    double apex = apexHeight(normalized.jump(), normalized.gravity());
    return groundY + apex + heightMargin(apex);
  }

  /** 权威地形/导航网格确认地面高度，重置连续斜坡爬升累计。 */
  public void confirmTerrainSupport(double terrainY) {
    if (!Double.isFinite(terrainY) || terrainY < minTerrainY) {
      throw new IllegalArgumentException("invalid terrainY");
    }
    this.lastGroundedY = terrainY;
    this.confirmedFloorY = terrainY;
    this.continuousSlopeGainY = 0.0;
    this.airStartMs = -1L;
    this.fallStartMs = -1L;
  }

  public Signal observe(long atMs, Vec position, Authority authority, Transition transition) {
    return observe(atMs, position, authority, transition, false, false);
  }

  public Signal observe(
      long atMs,
      Vec position,
      Authority authority,
      Transition transition,
      boolean terrainSupported,
      boolean allowDropTransition) {
    if (atMs < 0L || position == null || authority == null || transition == null) {
      throw new IllegalArgumentException("invalid vertical observation input");
    }
    if (!isFiniteVec(position)) {
      return new Signal(Kind.GEOMETRY, 85, 0.0, 0.0, false);
    }
    if (position.y() < minTerrainY) {
      return new Signal(Kind.GEOMETRY, 85, position.y(), minTerrainY, false);
    }
    if (lastMs < 0L || transition != Transition.NONE) {
      return applyAuthorizedReset(atMs, position);
    }
    if (atMs < lastMs) {
      return new Signal(Kind.CLOCK, 65, atMs - lastMs, 0.0, false);
    }
    return evaluateStep(
        atMs, position, withCmGravity(authority), terrainSupported, allowDropTransition);
  }

  /** 供 MovementConsistencyValidator.height() 次日 1 行接线复用的负向 Y 轴核验入口。 */
  public static Signal checkNegativeYDrop(
      Vec prevAccepted,
      Vec current,
      double ground,
      double dtSec,
      double fallElapsedSec,
      double minTerrainY) {
    if (current == null || !isFiniteVec(current) || !Double.isFinite(ground)) {
      return new Signal(Kind.GEOMETRY, 85, 0.0, 0.0, false);
    }
    if (current.y() < minTerrainY) {
      return new Signal(Kind.GEOMETRY, 85, current.y(), minTerrainY, false);
    }
    if (prevAccepted == null) {
      return Signal.OK;
    }
    double stepDy = current.y() - prevAccepted.y();
    if (stepDy >= 0.0) {
      return Signal.OK;
    }
    double fallDistance = -stepDy;
    double maxStepDrop = maxAllowedFallStep(dtSec, fallElapsedSec);
    if (fallDistance > maxStepDrop) {
      return new Signal(Kind.GEOMETRY, 85, fallDistance, maxStepDrop, false);
    }
    if (ground - current.y() > MAX_DROP_BELOW_GROUND) {
      return new Signal(Kind.GEOMETRY, 85, current.y(), ground - MAX_DROP_BELOW_GROUND, false);
    }
    return Signal.OK;
  }

  /** 供 FairPlayReportBridge.updateGroundedY() 次日 1 行接线复用的防棘轮接地更新逻辑。 */
  public static GroundState updateGroundedState(
      GroundState state,
      Vec prevAccepted,
      Vec current,
      double ground,
      boolean terrainSupported,
      double maxContinuousSlopeGainY) {
    if (state == null || Double.isNaN(state.lastGroundedY()) || prevAccepted == null) {
      return new GroundState(current.y(), 0.0, current.y());
    }
    double floor = Double.isNaN(state.confirmedFloorY()) ? ground : state.confirmedFloorY();
    double stepDy = current.y() - prevAccepted.y();
    if (terrainSupported && stepDy <= MAX_SLOPE_STEP_Y) {
      return new GroundState(current.y(), 0.0, current.y());
    }
    if (current.y() <= ground + GROUND_CONTACT_EPSILON && stepDy <= GROUND_CONFIRM_MAX_DY) {
      double nextGain = decaySlopeGainOnDescent(state.continuousSlopeGainY(), stepDy, current.y(), floor);
      double nextGround = Math.min(state.lastGroundedY(), current.y());
      double nextFloor = Math.min(floor, nextGround);
      return new GroundState(nextGround, nextGain, nextFloor);
    }
    return evaluateSlopeStepState(state, prevAccepted, current, ground, floor, maxContinuousSlopeGainY);
  }

  private Signal evaluateStep(
      long atMs,
      Vec position,
      Authority authority,
      boolean terrainSupported,
      boolean allowDropTransition) {
    double stepDy = position.y() - accepted.y();
    double dtSec = (atMs - lastMs) / 1000.0;
    double ground = Double.isNaN(lastGroundedY) ? accepted.y() : lastGroundedY;

    if (stepDy < 0.0) {
      Signal fallSignal = checkDescent(atMs, position, dtSec, ground, allowDropTransition);
      if (!fallSignal.allowedEvent()) {
        return fallSignal;
      }
      if (position.y() > ground + GROUND_CONTACT_EPSILON && !terrainSupported) {
        Signal airSignal = checkPositiveEnvelope(atMs, position, ground, authority);
        if (!airSignal.allowedEvent()) {
          return airSignal;
        }
      }
      commitAccepted(atMs, position, ground, terrainSupported, allowDropTransition);
      return Signal.OK;
    }

    if (isValidSlopeAdvance(position, stepDy, ground, terrainSupported)) {
      commitAccepted(atMs, position, ground, terrainSupported, allowDropTransition);
      return Signal.OK;
    }

    Signal flightSignal = checkPositiveEnvelope(atMs, position, ground, authority);
    if (!flightSignal.allowedEvent()) {
      return flightSignal;
    }
    commitAccepted(atMs, position, ground, terrainSupported, allowDropTransition);
    return Signal.OK;
  }

  private Signal checkDescent(
      long atMs, Vec position, double dtSec, double ground, boolean allowDropTransition) {
    if (allowDropTransition) {
      return Signal.OK;
    }
    double fallElapsedSec =
        fallStartMs < 0L ? dtSec : Math.max(dtSec, (atMs - fallStartMs) / 1000.0);
    return checkNegativeYDrop(accepted, position, ground, dtSec, fallElapsedSec, minTerrainY);
  }

  private boolean isValidSlopeAdvance(
      Vec position, double stepDy, double ground, boolean terrainSupported) {
    if (airStartMs >= 0L) {
      return false;
    }
    return canAdvanceSlope(
        accepted, position, stepDy, ground, continuousSlopeGainY, terrainSupported, maxContinuousSlopeGainY);
  }

  private Signal checkPositiveEnvelope(
      long atMs, Vec position, double ground, Authority authority) {
    if (position.y() <= ground + GROUND_CONTACT_EPSILON) {
      return Signal.OK;
    }
    if (continuousSlopeGainY >= maxContinuousSlopeGainY
        && position.y() - ground > MAX_UNSUPPORTED_AIR_HEIGHT) {
      return new Signal(Kind.FLIGHT, 60, position.y(), ground + MAX_UNSUPPORTED_AIR_HEIGHT, false);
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

  private void commitAccepted(
      long atMs,
      Vec position,
      double ground,
      boolean terrainSupported,
      boolean allowDropTransition) {
    double stepDy = position.y() - accepted.y();
    double planar = position.minus(accepted).planar();
    boolean gentleDownhill =
        stepDy < 0.0
            && airStartMs < 0L
            && (-stepDy) <= MAX_DOWNHILL_STEP_Y
            && planar >= (-stepDy) * MIN_SLOPE_PLANAR_RATIO;

    if (allowDropTransition || gentleDownhill) {
      lastGroundedY = position.y();
      confirmedFloorY = Math.min(confirmedFloorY, position.y());
      continuousSlopeGainY =
          decaySlopeGainOnDescent(continuousSlopeGainY, stepDy, position.y(), confirmedFloorY);
      airStartMs = -1L;
      fallStartMs = -1L;
    } else {
      GroundState updated =
          updateGroundedState(
              new GroundState(lastGroundedY, continuousSlopeGainY, confirmedFloorY),
              accepted,
              position,
              ground,
              terrainSupported,
              maxContinuousSlopeGainY);
      lastGroundedY = updated.lastGroundedY();
      continuousSlopeGainY = updated.continuousSlopeGainY();
      confirmedFloorY = updated.confirmedFloorY();
      updateAirAndFallTimers(atMs, position, stepDy, terrainSupported);
    }
    accepted = position;
    lastMs = atMs;
  }

  private void updateAirAndFallTimers(
      long atMs, Vec position, double stepDy, boolean terrainSupported) {
    if (terrainSupported || position.y() <= lastGroundedY + GROUND_CONTACT_EPSILON) {
      airStartMs = -1L;
      fallStartMs = -1L;
      airFloorY = lastGroundedY;
      return;
    }
    if (airStartMs < 0L) {
      airStartMs = atMs;
      airFloorY = lastGroundedY;
    }
    if (stepDy < 0.0) {
      if (fallStartMs < 0L) {
        fallStartMs = lastMs;
      }
    } else {
      fallStartMs = -1L;
    }
  }

  private Signal applyAuthorizedReset(long atMs, Vec position) {
    if (lastMs >= 0L && atMs < lastMs) {
      return new Signal(Kind.CLOCK, 65, atMs, lastMs, false);
    }
    accepted = position;
    lastMs = atMs;
    lastGroundedY = position.y();
    confirmedFloorY = position.y();
    continuousSlopeGainY = 0.0;
    airStartMs = -1L;
    fallStartMs = -1L;
    airFloorY = position.y();
    return Signal.OK;
  }

  private static GroundState evaluateSlopeStepState(
      GroundState state,
      Vec prevAccepted,
      Vec current,
      double ground,
      double floor,
      double maxContinuousSlopeGainY) {
    double stepDy = current.y() - prevAccepted.y();
    if (canAdvanceSlope(
        prevAccepted,
        current,
        stepDy,
        ground,
        state.continuousSlopeGainY(),
        false,
        maxContinuousSlopeGainY)) {
      return new GroundState(current.y(), state.continuousSlopeGainY() + stepDy, floor);
    }
    return state;
  }

  private static boolean canAdvanceSlope(
      Vec prevAccepted,
      Vec current,
      double stepDy,
      double ground,
      double currentGain,
      boolean terrainSupported,
      double maxContinuousSlopeGainY) {
    double dyAboveGround = current.y() - ground;
    double planar = current.minus(prevAccepted).planar();
    if (stepDy <= 0.0 || stepDy > MAX_SLOPE_STEP_Y || dyAboveGround <= 0.0 || dyAboveGround > MAX_SLOPE_STEP_Y) {
      return false;
    }
    if (planar < dyAboveGround * MIN_SLOPE_PLANAR_RATIO) {
      return false;
    }
    return terrainSupported || currentGain + stepDy <= maxContinuousSlopeGainY;
  }

  private static double decaySlopeGainOnDescent(
      double currentGain, double stepDy, double currentY, double confirmedFloorY) {
    if (stepDy >= 0.0) {
      return currentGain;
    }
    if (currentY <= confirmedFloorY + GROUND_CONTACT_EPSILON) {
      return 0.0;
    }
    return Math.max(0.0, currentGain + stepDy);
  }

  private static double maxAllowedFallStep(double dtSec, double fallElapsedSec) {
    if (dtSec <= 0.0) {
      return GROUND_CONTACT_EPSILON;
    }
    double t = Math.max(dtSec, fallElapsedSec);
    double vMax = Math.min(MAX_TERMINAL_FALL_SPEED, GRAVITY_CM_S2 * t + FALL_SPEED_MARGIN);
    return vMax * dtSec + 0.5 * GRAVITY_CM_S2 * dtSec * dtSec + STEP_DOWN_MARGIN;
  }

  private static double computeHeightCap(double floorY, double elapsedSec, Authority authority) {
    double jump = authority.jump();
    double g = authority.gravity();
    double floatSec = authority.floatMs() / 1000.0;
    double tApex = jump / g;
    double hApex = apexHeight(jump, g);
    double margin = heightMargin(hApex);
    double riseElapsed = Math.min(tApex, elapsedSec + RISE_LEAD_SEC);
    double heightOffset;
    if (elapsedSec <= tApex) {
      heightOffset = jump * riseElapsed - 0.5 * g * riseElapsed * riseElapsed;
    } else if (elapsedSec <= tApex + floatSec) {
      heightOffset = hApex;
    } else {
      double tFall = elapsedSec - tApex - floatSec;
      heightOffset = Math.max(0.0, hApex - 0.5 * g * tFall * tFall);
    }
    return floorY + heightOffset + margin;
  }

  private static double apexHeight(double jump, double gravity) {
    return (jump * jump) / (2.0 * gravity);
  }

  private static double heightMargin(double hApex) {
    return BASE_HEIGHT_MARGIN + Math.min(MAX_HEIGHT_MARGIN, hApex * HEIGHT_MARGIN_RATIO);
  }

  private static boolean isFiniteVec(Vec p) {
    return Double.isFinite(p.x()) && Double.isFinite(p.y()) && Double.isFinite(p.z());
  }
}
