// 【模块职责】估计已授权运动样本的匿名位置偏差。
// 【上游入口与下游输出】ObservationStream 消费创新量；输入服务器动力学及位置，不回写游戏坐标。
// 【线程模型与不变量】房间线程管理状态；协方差秩条件失败时不发布预测。
// 【安全修改指南（供人类与轻量 AI 阅读）】改协方差需保留线性诊断和模型不匹配反例。

package org.jfzr.fairplay.telemetry;

import java.util.Optional;
import org.jfzr.physics.Vec;

/**
 * Room-thread six-state EKF for authorised movement samples only. Units: metres, seconds; the
 * independent per-axis 2x2 blocks are a permutation of P[x,y,z,vx,vy,vz]. The transition includes
 * axis-wise quadratic drag. The acceleration is server-side input, not an estimate learned from an
 * untrusted position. No positions are sent back to play.
 *
 * <p>Schur pivots must stay strictly positive; a failed prediction is never published. Turn off
 * drag for the exact linear/Gaussian diagnostic, not to disguise model mismatch.
 */
public final class MotionFilter {
  public static final long MAX_SEQUENCE_GAP = 65_536L;
  private static final double MAX_POSTERIOR_SPEED = 1e6;
  private static final double MAX_CONTINUOUS_STEP_SECONDS = 10.0;
  private static final double INITIAL_POSITION_VARIANCE = 1e-4;
  private static final double INITIAL_VELOCITY_VARIANCE = 4.0;
  private static final double MAX_ADAPTIVE_NOISE_DENSITY = 1e5;

  public record Dynamics(double accelerationBound, double drag, double noiseDensity) {
    public Dynamics {
      if (!(accelerationBound > 0
          && accelerationBound <= 1e4
          && drag >= 0
          && drag <= 1
          && noiseDensity > 0
          && noiseDensity <= 1e4)) {
        throw new IllegalArgumentException("Invalid kinematic or noise bounds");
      }
    }
  }

  /** Sender times have first been normalized to the same monotone domain as receipt. */
  public record Frame(
      long sequence,
      long eventNanos,
      long receiptNanos,
      double roundTripMillis,
      Vec measured,
      Vec acceleration) {
    public Frame {
      if (sequence < 0
          || eventNanos < 0
          || receiptNanos < eventNanos
          || measured == null
          || acceleration == null
          || !(roundTripMillis >= 0 && roundTripMillis <= 60_000)) {
        throw new IllegalArgumentException("Bad observation");
      }
    }

    /** Calibrate these terms on trusted recordings, not on the tested cohort. */
    public double variance(long skipped) {
      double age = (receiptNanos - eventNanos) * 1e-9;
      double queueSeconds = Math.abs(age - roundTripMillis * 0.0005);
      double sigma = 0.012 + roundTripMillis * 0.00006 + 0.12 * Math.min(0.2, queueSeconds);
      sigma += 0.0009 * Math.min(32L, skipped);
      return sigma * sigma;
    }
  }

  public record Innovation(
      double squaredDistance, double minimumPivot, long missing, Vec position, Vec velocity) {}

  /** A symmetric block stores the cross covariance once, preventing transpose drift. */
  private record Axis(double position, double speed, double xx, double xv, double vv) {
    double minimumPivot() {
      double pivot = vv - xv * (xv / xx);
      if (!(xx > 0 && pivot > 0) || !Double.isFinite(xx + vv + position + speed)) {
        throw new ArithmeticException("Rejected unstable EKF candidate");
      }
      return Math.min(xx, pivot);
    }

    Axis predict(double dt, double input, double drag, double noiseDensity) {
      double dragSpeed = drag * Math.abs(speed);
      double denom = 1.0 + dt * dragSpeed;
      double predictedSpeed = (speed + dt * input) / denom;
      double predictedPosition = position + 0.5 * dt * (speed + predictedSpeed);
      // Semi-implicit drag keeps jv in (0, 1] and matches the exact linear model when drag == 0.
      double jv = 1.0 / (denom * denom);
      double jx = 0.5 * dt * (1.0 + jv);
      double noise = noiseDensity * dt;
      // Integrating white acceleration preserves its position-speed correlation.
      double varianceX = xx + jx * (2 * xv + jx * vv) + noise * dt * dt / 3;
      double cross = jv * (xv + jx * vv) + noise * dt / 2;
      double varianceV = jv * jv * vv + noise;
      Axis prediction = new Axis(predictedPosition, predictedSpeed, varianceX, cross, varianceV);
      prediction.minimumPivot();
      return prediction;
    }

    Axis joseph(double innovation, double sensorVariance) {
      double s = xx + sensorVariance;
      double kx = xx / s;
      double kv = xv / s;
      // Evaluate I-KH directly using R/S, avoiding subtraction near unit gain.
      double retained = sensorVariance / s;
      double updatedX = retained * retained * xx + kx * kx * sensorVariance;
      double updatedCross = retained * (xv - kv * xx) + kx * kv * sensorVariance;
      // Positive-square factorization of the velocity row of (I-KH)P(I-KH)^T.
      double velocitySchur = vv - xv * (xv / xx);
      double slope = xv / xx - kv;
      double updatedV = velocitySchur + slope * slope * xx + kv * kv * sensorVariance;
      return new Axis(
          position + kx * innovation, speed + kv * innovation, updatedX, updatedCross, updatedV);
    }
  }

  private final Dynamics dynamics;
  private Axis[] axes = new Axis[3];
  private long previousNanos;
  private long receiptNanos = -1;
  private long sequence = -1L;

  public MotionFilter(Dynamics model, Vec origin, Vec initialVelocity, long epochNanos) {
    if (model == null || origin == null || initialVelocity == null || epochNanos < 0) {
      throw new IllegalArgumentException("Model, state, or epoch unavailable");
    }
    if (!Double.isFinite(origin.x())
        || !Double.isFinite(origin.y())
        || !Double.isFinite(origin.z())
        || !Double.isFinite(initialVelocity.x())
        || !Double.isFinite(initialVelocity.y())
        || !Double.isFinite(initialVelocity.z())
        || !Double.isFinite(initialVelocity.length())
        || initialVelocity.length() > MAX_POSTERIOR_SPEED) {
      throw new IllegalArgumentException("Initial motion state out of bounds");
    }
    dynamics = model;
    previousNanos = epochNanos;
    for (int axis = 0; axis < axes.length; axis++) {
      axes[axis] =
          new Axis(
              origin.at(axis),
              initialVelocity.at(axis),
              INITIAL_POSITION_VARIANCE,
              0.0,
              INITIAL_VELOCITY_VARIANCE);
    }
  }

  public long previousNanos() {
    return previousNanos;
  }

  private void reanchor(Vec origin, long eventNanos, long receipt, long seq) {
    for (int axis = 0; axis < axes.length; axis++) {
      axes[axis] =
          new Axis(origin.at(axis), 0.0, INITIAL_POSITION_VARIANCE, 0.0, INITIAL_VELOCITY_VARIANCE);
    }
    previousNanos = eventNanos;
    receiptNanos = receipt;
    sequence = seq;
  }

  /**
   * One monotone stream. Late/duplicate deliveries are not independent evidence. Pauses beyond the
   * continuous step limit re-anchor filter kinematics without discarding monitor evidence.
   */
  public Optional<Innovation> observe(Frame frame) {
    return observeInternal(frame, 0.0);
  }

  /**
   * Observes a frame with bounded maneuver-aware process noise scaling strictly gated by the
   * server-authorized speed limit (m/s). Displacements exceeding {@code authorizedSpeedLimit} never
   * receive noise relaxation.
   */
  public Optional<Innovation> observe(Frame frame, double authorizedSpeedLimit) {
    if (!Double.isFinite(authorizedSpeedLimit) || authorizedSpeedLimit < 0.0) {
      throw new IllegalArgumentException("Invalid authorized speed limit");
    }
    return observeInternal(frame, authorizedSpeedLimit);
  }

  private double resolveNoiseDensity(Frame frame, double dt, double authorizedSpeedLimit) {
    double baseNoise = dynamics.noiseDensity();
    if (authorizedSpeedLimit <= 0.0) {
      return baseNoise;
    }
    double dx = frame.measured().x() - axes[0].position();
    double dy = frame.measured().y() - axes[1].position();
    double dz = frame.measured().z() - axes[2].position();
    double stepSpeed = Math.sqrt(dx * dx + dy * dy + dz * dz) / dt;
    if (!Double.isFinite(stepSpeed) || stepSpeed > authorizedSpeedLimit) {
      return baseNoise;
    }
    double dvx = dx / dt - axes[0].speed();
    double dvy = dy / dt - axes[1].speed();
    double dvz = dz / dt - axes[2].speed();
    double deltaV = Math.sqrt(dvx * dvx + dvy * dvy + dvz * dvz);
    if (!Double.isFinite(deltaV)) {
      return baseNoise;
    }
    double boundedDeltaV = Math.min(deltaV, 2.0 * authorizedSpeedLimit);
    double adaptive = (boundedDeltaV * boundedDeltaV) / dt;
    return Math.min(MAX_ADAPTIVE_NOISE_DENSITY, Math.max(baseNoise, adaptive));
  }

  private Optional<Innovation> observeInternal(Frame frame, double authorizedSpeedLimit) {
    if (frame == null) {
      throw new IllegalArgumentException("Missing motion frame");
    }
    if (frame.sequence() <= sequence
        || frame.eventNanos() <= previousNanos
        || frame.receiptNanos() < receiptNanos) {
      return Optional.empty();
    }
    if (frame.acceleration().length() > dynamics.accelerationBound()) {
      throw new IllegalArgumentException("Requires valid skill authority");
    }
    long skipped = sequence < 0 ? 0L : frame.sequence() - sequence - 1;
    if (frame.sequence() >= Long.MAX_VALUE - MAX_SEQUENCE_GAP || skipped > MAX_SEQUENCE_GAP) {
      throw new IllegalArgumentException("Requires new motion epoch or valid sequence step");
    }
    double dt = (frame.eventNanos() - previousNanos) * 1e-9;
    if (dt > MAX_CONTINUOUS_STEP_SECONDS) {
      if (!Double.isFinite(frame.measured().x())
          || !Double.isFinite(frame.measured().y())
          || !Double.isFinite(frame.measured().z())) {
        throw new ArithmeticException("Non-finite measured position on pause re-anchor");
      }
      reanchor(frame.measured(), frame.eventNanos(), frame.receiptNanos(), frame.sequence());
      return Optional.empty();
    }
    double variance = frame.variance(skipped);
    double noiseDensity = resolveNoiseDensity(frame, dt, authorizedSpeedLimit);
    double distance = 0;
    double smallest = Double.POSITIVE_INFINITY;
    Axis[] proposed = new Axis[3];
    for (int index = 0; index < proposed.length; index++) {
      Axis forecast =
          axes[index].predict(dt, frame.acceleration().at(index), dynamics.drag(), noiseDensity);
      double residual = frame.measured().at(index) - forecast.position();
      distance += residual * residual / (forecast.xx() + variance);
      proposed[index] = forecast.joseph(residual, variance);
      smallest = Math.min(smallest, proposed[index].minimumPivot());
      if (!Double.isFinite(proposed[index].speed())
          || Math.abs(proposed[index].speed()) > MAX_POSTERIOR_SPEED) {
        throw new ArithmeticException("Rejected unstable EKF velocity");
      }
    }
    if (!Double.isFinite(distance)) {
      throw new ArithmeticException("Non-finite innovation");
    }
    axes = proposed;
    previousNanos = frame.eventNanos();
    receiptNanos = frame.receiptNanos();
    sequence = frame.sequence();
    Vec position = new Vec(axes[0].position(), axes[1].position(), axes[2].position());
    Vec velocity = new Vec(axes[0].speed(), axes[1].speed(), axes[2].speed());
    return Optional.of(new Innovation(distance, smallest, skipped, position, velocity));
  }
}
