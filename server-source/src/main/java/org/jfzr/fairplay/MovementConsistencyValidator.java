// 【模块职责】将移动样本与服务器提供的地形、时钟及位移边界比较。
// 【上游入口与下游输出】验证器消费权威移动上下文，返回当前位置观测和一致性信号。
// 【线程模型与不变量】状态按角色实例推进；XZ 坐标与单调毫秒不可混用。
// 【安全修改指南（供人类与轻量 AI 阅读）】只核验已授权轨迹，不用信号替代地形或推断真实处分。

package org.jfzr.fairplay;

import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.Vec;
import static org.jfzr.fairplay.Signal.*;
import static org.jfzr.fairplay.Signal.Kind.*;

/**
 * Per actor, XZ plane, all times in monotonic milliseconds. Authority, terrain and warp are server
 * inputs.
 */
public final class MovementConsistencyValidator {
  public enum Transition {
    NONE,
    WARP,
    STAGE_ENTRY,
    BLINK
  }

  public static final double DEFAULT_GRAVITY = 9.81;

  public record Authority(
      double base,
      double buff,
      double sprint,
      double skill,
      double jump,
      long floatMs,
      double gravity) {
    public Authority(
        double base, double buff, double sprint, double skill, double jump, long floatMs) {
      this(base, buff, sprint, skill, jump, floatMs, DEFAULT_GRAVITY);
    }

    public Authority {
      if (!Double.isFinite(base * buff * sprint + skill + jump + gravity)
          || base <= 0
          || buff <= 0
          || sprint <= 0
          || skill < 0
          || jump < 0
          || floatMs < 0
          || floatMs > 60_000
          || gravity <= 0) {
        throw new IllegalArgumentException();
      }
    }

    public double limit() {
      return base * buff * sprint + skill;
    }
  }

  public record Bounds(Vec min, Vec max) {
    public Bounds {
      for (int i = 0; i < 3; i++) {
        if (max.at(i) < min.at(i)) {
          throw new IllegalArgumentException();
        }
      }
    }

    boolean includes(Vec p) {
      for (int i = 0; i < 3; i++) {
        if (p.at(i) < min.at(i) || p.at(i) > max.at(i)) {
          return false;
        }
      }
      return true;
    }
  }

  private static final long MAX_CLIENT_REORDER_MS = 150L;
  private static final long MAX_CLOCK_ROLLBACK_MS = 1000L;
  private static final int MAX_REORDERS_PER_WINDOW = 6;
  private static final int MAX_MID_ROLLBACKS_PER_WINDOW = 2;
  private static final long LONG_DRIFT_WINDOW_MS = 30_000L;
  private static final long ROLLBACK_WINDOW_MS = 10_000L;
  private static final int MAX_ROLLBACKS_IN_WINDOW = 4;
  private static final long CLIENT_STALL_WINDOW_MS = 6_000L;
  private static final double CLOCK_DEBT_RATIO = 1.03;
  private static final double CLOCK_DEBT_DECAY_MS = 180.0;
  private static final double CLOCK_DEBT_THRESHOLD_MS = 1200.0;
  private static final long SPIKE_WINDOW_MS = 6_000L;
  private static final double SPIKE_SPEED_MULTIPLIER = 1.8;
  private static final double SPIKE_MIN_STEP_RATIO = 0.25;
  private static final long CLOCK_WINDOW_MS = 6000L;
  private static final long U32_WRAP_MOD = 1L << 32;
  private static final long U32_WRAP_MARGIN_MS = 60_000L;
  private static final double CLOCK_EXCESS_THRESHOLD_MS = 2500.0;
  private static final double CLOCK_DEBT_DECAY_RATE = 0.15;
  private static final int CLEAN_WINDOWS_FOR_DRIFT_DECAY = 2;
  private static final double MIN_STALL_MOVEMENT_DISTANCE = 120.0;
  private static final double MAX_LAG_GRACE_SEC = 5.0;
  private static final long LAG_GRACE_COOLDOWN_MS = 15_000L;
  private static final double MAX_SHADOW_RECOVERY_SEC = 12.0;
  private static final int SHADOW_CONFIRM_STEPS = 3;

  private final ServerPhysicsWorld world;
  private final Bounds bounds;
  private Vec accepted;
  private long last = -1, lastClient = -1, start, clientStart, windowMaxClient, airStart = -1;
  private boolean windowWrapped;
  private long longWindowDt, longWindowAdvanced;
  private long lastClientAdvanceAt = -1L;
  private long rollbackT0 = -1L, rollbackT1 = -1L, rollbackT2 = -1L;
  private long spikePrev1 = -1L, spikePrev2 = -1L;
  private double airFloor, budget, clockDebtMs, clockExcessMs;
  private int drift, reorderCount, midRollbackCount, cleanClockWindows;
  private double stalledPlanarDistance;
  private int stalledPacketCount;
  private long lastLagGraceAt = -1L;
  private Vec shadowPos;
  private long shadowAt = -1L, shadowClient = -1L;
  private int shadowCleanSteps;

  public MovementConsistencyValidator(ServerPhysicsWorld world, Bounds bounds) {
    this.world = world;
    this.bounds = bounds;
  }

  public Vec lastAccepted() {
    return accepted;
  }

  static boolean isU32Wrap(long previous, long current) {
    if (previous < U32_WRAP_MOD - U32_WRAP_MARGIN_MS || previous >= U32_WRAP_MOD) {
      return false;
    }
    if (current < 0L || current > U32_WRAP_MARGIN_MS) {
      return false;
    }
    long wrappedDelta = (current + U32_WRAP_MOD) - previous;
    return wrappedDelta >= 0L && wrappedDelta <= U32_WRAP_MARGIN_MS;
  }

  private static long clientAdvance(long origin, long current, boolean wrapped) {
    if (current >= origin) {
      return current - origin;
    }
    if (wrapped || (origin < U32_WRAP_MOD && current < U32_WRAP_MOD)) {
      return (current + U32_WRAP_MOD) - origin;
    }
    return current - origin;
  }

  private Signal evaluateRollback(long at, long client) {
    long rollback = lastClient - client;
    if (rollback > MAX_CLOCK_ROLLBACK_MS) {
      return issue(CLOCK, 65, client - lastClient, 0);
    }
    if (rollbackT2 >= 0L && at - rollbackT2 <= ROLLBACK_WINDOW_MS) {
      return issue(CLOCK, 65, MAX_ROLLBACKS_IN_WINDOW, MAX_ROLLBACKS_IN_WINDOW - 1);
    }
    rollbackT2 = rollbackT1;
    rollbackT1 = rollbackT0;
    rollbackT0 = at;
    if (lastClientAdvanceAt >= 0L && at - lastClientAdvanceAt >= CLIENT_STALL_WINDOW_MS) {
      return issue(CLOCK, 65, at - lastClientAdvanceAt, CLIENT_STALL_WINDOW_MS);
    }
    if (rollback <= MAX_CLIENT_REORDER_MS) {
      reorderCount++;
      if (reorderCount > MAX_REORDERS_PER_WINDOW) {
        return issue(CLOCK, 65, reorderCount, MAX_REORDERS_PER_WINDOW);
      }
      return Signal.OK;
    }
    midRollbackCount++;
    if (midRollbackCount >= MAX_MID_ROLLBACKS_PER_WINDOW) {
      return issue(CLOCK, 65, client - lastClient, 0);
    }
    return Signal.OK;
  }

  private void recordWindowClient(long client, boolean wrapped) {
    if (wrapped) {
      windowWrapped = true;
      windowMaxClient = client;
      return;
    }
    if (client > windowMaxClient
        && (!windowWrapped || client < U32_WRAP_MOD - U32_WRAP_MARGIN_MS)) {
      windowMaxClient = client;
    }
  }

  private long computeAdvanced(long effectiveClient) {
    if (!windowWrapped && effectiveClient >= clientStart) {
      return effectiveClient - clientStart;
    }
    if (windowWrapped || (clientStart < U32_WRAP_MOD && effectiveClient < U32_WRAP_MOD)) {
      return (effectiveClient + U32_WRAP_MOD) - clientStart;
    }
    return effectiveClient - clientStart;
  }

  private Signal clock(long at, long client) {
    if (at < last) {
      return issue(CLOCK, 65, at - last, 0);
    }

    boolean wrapped = false;
    if (client < lastClient) {
      if (isU32Wrap(lastClient, client)) {
        wrapped = true;
      } else {
        Signal rollbackSignal = evaluateRollback(at, client);
        if (!rollbackSignal.allowedEvent()) {
          return rollbackSignal;
        }
      }
    }
    recordWindowClient(client, wrapped);

    long dt = at - start;
    if (dt < CLOCK_WINDOW_MS) {
      return Signal.OK;
    }

    long effectiveClient = windowWrapped ? windowMaxClient : Math.max(client, windowMaxClient);
    long advanced = computeAdvanced(effectiveClient);
    start = at;
    clientStart = effectiveClient;
    windowMaxClient = effectiveClient;
    windowWrapped = false;
    reorderCount = 0;
    midRollbackCount = 0;

    if (advanced > 2.0 * dt + 500) {
      return critical(CLOCK, (double) advanced / dt, 2.0);
    }

    double excess = advanced - (1.06 * dt + 300.0);
    if (excess > 0.0) {
      drift++;
      cleanClockWindows = 0;
      clockExcessMs += excess;
    } else {
      cleanClockWindows++;
      clockExcessMs = Math.max(0.0, clockExcessMs - CLOCK_DEBT_DECAY_RATE * dt);
      if (cleanClockWindows >= CLEAN_WINDOWS_FOR_DRIFT_DECAY && clockExcessMs <= 0.0) {
        drift = Math.max(0, drift - 1);
      }
    }
    double debtExcess = advanced - CLOCK_DEBT_RATIO * dt;
    if (debtExcess > 0.0) {
      clockDebtMs += debtExcess;
    } else {
      clockDebtMs = Math.max(0.0, clockDebtMs - CLOCK_DEBT_DECAY_MS);
    }
    if (drift >= 2 || clockDebtMs >= CLOCK_DEBT_THRESHOLD_MS || clockExcessMs >= CLOCK_EXCESS_THRESHOLD_MS) {
      return critical(CLOCK, (double) advanced / dt, 1.06);
    }

    longWindowDt += dt;
    longWindowAdvanced += Math.max(0L, advanced);
    if (longWindowDt >= LONG_DRIFT_WINDOW_MS) {
      long totalDt = longWindowDt;
      long totalAdvanced = longWindowAdvanced;
      longWindowDt = 0L;
      longWindowAdvanced = 0L;
      if (totalAdvanced > 1.06 * totalDt + 600) {
        return critical(CLOCK, (double) totalAdvanced / totalDt, 1.06);
      }
    }
    return Signal.OK;
  }

  private Signal detectMicroTeleportSpike(long at, double dt, double d, double speed) {
    double spikeCap = speed * Math.max(dt, 0.05) * SPIKE_SPEED_MULTIPLIER;
    double minStep = speed * SPIKE_MIN_STEP_RATIO;
    if (d <= spikeCap || d <= minStep) {
      return Signal.OK;
    }
    if (spikePrev2 >= 0L && at - spikePrev2 <= SPIKE_WINDOW_MS) {
      return issue(SPEED, 34, d, spikeCap);
    }
    spikePrev2 = spikePrev1;
    spikePrev1 = at;
    return Signal.OK;
  }

  private Signal height(long at, Vec p, double ground, Authority authority) {
    if (!Double.isFinite(ground)) {
      throw new IllegalArgumentException("ground");
    }

    if (p.y() <= ground + .3) {
      airStart = -1;
      return Signal.OK;
    }
    if (airStart < 0) {
      airStart = at;
      airFloor = ground;
    }
    double t = Math.max(0, (at - airStart - authority.floatMs) / 1000d);
    double cap =
        Math.max(airFloor, ground)
            + .8
            + authority.jump * t
            - 0.5 * authority.gravity * t * t
            + authority.jump * .30;
    if (t > 2 * authority.jump / authority.gravity + .38 || p.y() > cap) {
      return issue(FLIGHT, 60, p.y(), cap);
    }

    return Signal.OK;
  }

  private void clearShadowState() {
    shadowPos = null;
    shadowAt = -1L;
    shadowClient = -1L;
    shadowCleanSteps = 0;
  }

  private void advanceClientState(long at, long client, boolean hasClientTimestamp) {
    if (hasClientTimestamp && (client > lastClient || isU32Wrap(lastClient, client))) {
      lastClient = client;
      lastClientAdvanceAt = at;
      stalledPlanarDistance = 0.0;
      stalledPacketCount = 0;
    }
  }

  private boolean isClockConsistent(long at, long client, boolean hasClientTimestamp) {
    if (!hasClientTimestamp) {
      return false;
    }
    boolean wrapped = isU32Wrap(lastClient, client);
    if (!wrapped && client <= lastClient) {
      return false;
    }
    long serverDtMs = at - last;
    if (serverDtMs <= 0L) {
      return false;
    }
    long clientDtMs = clientAdvance(lastClient, client, wrapped);
    long minClientDt = Math.round(serverDtMs * 0.85) - 300L;
    long maxClientDt = Math.round(serverDtMs * 1.06) + 300L;
    return clientDtMs > 0L && clientDtMs >= minClientDt && clientDtMs <= maxClientDt;
  }

  private boolean isLagPlausible(
      long at,
      long client,
      boolean hasClientTimestamp,
      Vec p,
      double rawDt,
      double d,
      double speed) {
    return rawDt > 2.0
        && rawDt <= MAX_SHADOW_RECOVERY_SEC
        && d <= speed * rawDt + 1e-6
        && !world.blocked(accepted, p)
        && isClockConsistent(at, client, hasClientTimestamp);
  }

  private Signal checkClientStall(long at, long client, boolean hasClientTimestamp, double d) {
    if (!hasClientTimestamp || client != lastClient) {
      return Signal.OK;
    }
    stalledPlanarDistance += d;
    stalledPacketCount++;
    if (lastClientAdvanceAt >= 0L
        && at - lastClientAdvanceAt >= CLIENT_STALL_WINDOW_MS
        && stalledPlanarDistance >= MIN_STALL_MOVEMENT_DISTANCE) {
      return issue(CLOCK, 65, at - lastClientAdvanceAt, CLIENT_STALL_WINDOW_MS);
    }
    return Signal.OK;
  }

  private Signal tryShadowRecovery(
      long at,
      long client,
      boolean hasClientTimestamp,
      Vec p,
      double ground,
      Authority authority,
      double speed) {
    if (world.blocked(accepted, p)) {
      clearShadowState();
      return null;
    }
    if (shadowPos == null) {
      shadowPos = p;
      shadowAt = at;
      shadowClient = client;
      shadowCleanSteps = 0;
      return null;
    }
    double stepDt = (at - shadowAt) * 0.001;
    double stepDist = p.minus(shadowPos).planar();
    boolean shadowClockForward =
        !hasClientTimestamp || client > shadowClient || isU32Wrap(shadowClient, client);
    if (stepDt <= 0.0
        || !shadowClockForward
        || stepDist > speed * stepDt + 1e-6
        || world.blocked(shadowPos, p)) {
      shadowPos = p;
      shadowAt = at;
      shadowClient = client;
      shadowCleanSteps = 0;
      return null;
    }
    shadowPos = p;
    shadowAt = at;
    shadowClient = client;
    shadowCleanSteps++;
    double totalDt = (at - last) * 0.001;
    if (shadowCleanSteps < SHADOW_CONFIRM_STEPS
        || totalDt <= 0.0
        || totalDt > MAX_SHADOW_RECOVERY_SEC
        || p.minus(accepted).planar() > speed * totalDt + 1e-6
        || !isClockConsistent(at, client, hasClientTimestamp)) {
      return null;
    }
    var airborne = height(at, p, ground, authority);
    if (!airborne.allowedEvent()) {
      clearShadowState();
      return airborne;
    }
    accepted = p;
    last = at;
    budget = 0.0;
    advanceClientState(at, client, hasClientTimestamp);
    clearShadowState();
    return Signal.OK;
  }

  public Signal observe(
      long at, long client, Vec p, double ground, Authority authority, Transition authorized) {
    return observe(at, client, true, p, ground, authority, authorized);
  }

  Signal observe(
      long at,
      long client,
      boolean hasClientTimestamp,
      Vec p,
      double ground,
      Authority authority,
      Transition authorized) {
    if (at < 0 || client < 0 || authorized == null || !Double.isFinite(ground)) {
      throw new IllegalArgumentException("clock");
    }

    if (!bounds.includes(p)) {
      return issue(GEOMETRY, 85, 1, 0);
    }

    double speed = authority.limit(), bucket = speed * .36 + .12;
    if (last < 0 || authorized != Transition.NONE) {
      if (last >= 0 && at < last) {
        return issue(CLOCK, 65, at, last);
      }

      if (last < 0 || authorized == Transition.STAGE_ENTRY) {
        start = at;
        clientStart = client;
        windowMaxClient = client;
        windowWrapped = false;
        drift = 0;
        reorderCount = 0;
        midRollbackCount = 0;
        longWindowDt = 0L;
        longWindowAdvanced = 0L;
        clockDebtMs = 0.0;
        clockExcessMs = 0.0;
        cleanClockWindows = 0;
        rollbackT0 = -1L;
        rollbackT1 = -1L;
        rollbackT2 = -1L;
        spikePrev1 = -1L;
        spikePrev2 = -1L;
        lastLagGraceAt = -1L;
      } else {
        recordWindowClient(client, isU32Wrap(lastClient, client));
      }
      last = at;
      lastClient = client;
      lastClientAdvanceAt = at;
      stalledPlanarDistance = 0.0;
      stalledPacketCount = 0;
      clearShadowState();
      accepted = p;
      budget = bucket;
      airStart = -1;
      return Signal.OK;
    }
    var timing = clock(at, client);
    if (!timing.allowedEvent()) {
      return timing;
    }

    double rawDt = (at - last) * .001;
    double dt = Math.min(2, rawDt);
    double d = p.minus(accepted).planar(), allowance = Math.min(budget, bucket) + speed * dt;
    if (d > allowance + 1e-6) {
      boolean lagPlausible =
          isLagPlausible(at, client, hasClientTimestamp, p, rawDt, d, speed);
      boolean cooldownReady =
          lastLagGraceAt < 0L || at - lastLagGraceAt >= LAG_GRACE_COOLDOWN_MS;
      if (lagPlausible && rawDt <= MAX_LAG_GRACE_SEC && cooldownReady) {
        var airborne = height(at, p, ground, authority);
        if (!airborne.allowedEvent()) {
          return airborne;
        }
        budget = 0.0;
        lastLagGraceAt = at;
        accepted = p;
        last = at;
        advanceClientState(at, client, hasClientTimestamp);
        clearShadowState();
        return Signal.OK;
      }
      Signal shadowResult =
          tryShadowRecovery(at, client, hasClientTimestamp, p, ground, authority, speed);
      if (shadowResult != null) {
        return shadowResult;
      }
      if (!lagPlausible && d > Math.max(speed * 1.8, allowance + speed)) {
        return issue(DISCONTINUITY, 85, d, allowance);
      }
      return issue(SPEED, 34, d, allowance);
    }

    var spike = detectMicroTeleportSpike(at, dt, d, speed);
    if (!spike.allowedEvent()) {
      return spike;
    }

    if (world.blocked(accepted, p)) {
      return issue(GEOMETRY, 85, d, 0);
    }

    var airborne = height(at, p, ground, authority);
    if (!airborne.allowedEvent()) {
      return airborne;
    }

    var stall = checkClientStall(at, client, hasClientTimestamp, d);
    if (!stall.allowedEvent()) {
      return stall;
    }

    budget = Math.min(bucket, Math.max(0, allowance - d));
    accepted = p;
    last = at;
    advanceClientState(at, client, hasClientTimestamp);
    clearShadowState();
    return Signal.OK;
  }
}
