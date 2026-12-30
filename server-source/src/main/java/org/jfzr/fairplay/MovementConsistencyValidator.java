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

  public record Authority(
      double base, double buff, double sprint, double skill, double jump, long floatMs) {
    public Authority {
      if (!Double.isFinite(base * buff * sprint + skill + jump)
          || base <= 0
          || buff <= 0
          || sprint <= 0
          || skill < 0
          || jump < 0
          || floatMs < 0
          || floatMs > 60_000) {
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
  private static final long U32_WRAP_MOD = 1L << 32;
  private static final long U32_WRAP_MARGIN_MS = 60_000L;
  private static final double CLOCK_EXCESS_THRESHOLD_MS = 2500.0;
  private static final double CLOCK_DEBT_DECAY_RATE = 0.15;
  private static final int CLEAN_WINDOWS_FOR_DRIFT_DECAY = 2;

  private final ServerPhysicsWorld world;
  private final Bounds bounds;
  private Vec accepted;
  private long last = -1, lastClient = -1, start, clientStart, airStart = -1;
  private double airFloor, budget, clockExcessMs;
  private int drift, cleanClockWindows;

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

  private Signal clock(long at, long client) {
    if (at < last) {
      return issue(CLOCK, 65, at - last, 0);
    }

    boolean wrapped = false;
    if (client < lastClient) {
      if (isU32Wrap(lastClient, client)) {
        wrapped = true;
      } else {
        long rollback = lastClient - client;
        if (rollback <= MAX_CLIENT_REORDER_MS || rollback <= MAX_CLOCK_ROLLBACK_MS) {
          return Signal.OK;
        }
        return issue(CLOCK, 65, client - lastClient, 0);
      }
    }

    long dt = at - start;
    if (dt >= 6000) {
      long advanced =
          client >= clientStart
              ? client - clientStart
              : ((wrapped || (clientStart < U32_WRAP_MOD && client < U32_WRAP_MOD))
                  ? (client + U32_WRAP_MOD) - clientStart
                  : client - clientStart);
      start = at;
      clientStart = client;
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
      if (drift >= 2 || clockExcessMs >= CLOCK_EXCESS_THRESHOLD_MS) {
        return critical(CLOCK, (double) advanced / dt, 1.06);
      }
    }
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
        Math.max(airFloor, ground) + .8 + authority.jump * t - 4.905 * t * t + authority.jump * .30;
    if (t > 2 * authority.jump / 9.81 + .38 || p.y() > cap) {
      return issue(FLIGHT, 60, p.y(), cap);
    }

    return Signal.OK;
  }

  public Signal observe(
      long at, long client, Vec p, double ground, Authority authority, Transition authorized) {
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
        drift = 0;
        clockExcessMs = 0.0;
        cleanClockWindows = 0;
      }
      last = at;
      lastClient = client;
      accepted = p;
      budget = bucket;
      airStart = -1;
      return Signal.OK;
    }
    var timing = clock(at, client);
    if (!timing.allowedEvent()) {
      return timing;
    }

    double dt = Math.min(2, (at - last) * .001);
    double d = p.minus(accepted).planar(), allowance = Math.min(budget, bucket) + speed * dt;
    if (d > Math.max(speed * 1.8, allowance + speed)) {
      return issue(DISCONTINUITY, 85, d, allowance);
    }

    if (d > allowance + 1e-6) {
      return issue(SPEED, 34, d, allowance);
    }

    if (world.blocked(accepted, p)) {
      return issue(GEOMETRY, 85, d, 0);
    }

    var airborne = height(at, p, ground, authority);
    if (!airborne.allowedEvent()) {
      return airborne;
    }

    budget = Math.min(bucket, Math.max(0, allowance - d));
    accepted = p;
    last = at;
    if (client >= lastClient || isU32Wrap(lastClient, client)) {
      lastClient = client;
    }
    return Signal.OK;
  }
}
