// 【模块职责】统一执行场景坐标到遥测米制缩放（0.01）与 EKF 传送/切图重锚守卫，防止单位错配触发误报。
// 【上游入口与下游输出】供 FairPlayReportBridge.recordWarp 与 worldChanged 重置路径调用；向 ObservationStream 输出米制重锚并返还纪元纳秒。
// 【线程模型与不变量】无状态纯静态工具类；任何 null、非有限坐标或非法时间戳均先拒绝并抛错，绝不污染滤波器协方差矩阵。
// 【安全修改指南（供人类与轻量 AI 阅读）】缩放系数须与 FairPlayReportBridge.TELEMETRY_POSITION_SCALE 保持 0.01 一致，改后运行 build.py 与 L057_TelemetryWarpScaleTest。

package org.jfzr.redteam.guards;

import org.jfzr.fairplay.telemetry.ObservationStream;
import org.jfzr.physics.Vec;

/**
 * L057 遥测传送缩放重锚守卫胶囊。
 *
 * <p>针对 {@code FairPlayReportBridge.recordWarp()} 传入未缩放场景坐标以及跨 Stage {@code worldChanged}
 * 重置遗漏遥测重锚的缺陷，统一提供 0.01 米制缩放、有限值校验与安全的 EKF 纪元重锚入口。
 */
public final class L057_TelemetryWarpScaleGuard {
  public static final double TELEMETRY_POSITION_SCALE = 0.01;
  public static final long EPOCH_BACKOFF_NANOS = 16_666_667L;
  private static final long NANOS_PER_MILLI = 1_000_000L;
  private static final long MAX_SAFE_NOW_MS = Long.MAX_VALUE / NANOS_PER_MILLI;

  private L057_TelemetryWarpScaleGuard() {}

  /**
   * 将场景单位坐标强制缩放为遥测米制坐标（乘以 0.01），并校验非空与有限值。
   *
   * @param scenePos 场景坐标向量
   * @return 缩放后的遥测米制坐标
   * @throws IllegalArgumentException 当向量为 null 或任一分量/缩放结果非有限时抛出
   */
  public static Vec toTelemetryMeters(Vec scenePos) {
    if (scenePos == null) {
      throw new IllegalArgumentException("Telemetry warp position must not be null");
    }
    return toTelemetryMeters(scenePos.x(), scenePos.y(), scenePos.z());
  }

  /**
   * 将三维原始浮点场景坐标校验有限值后缩放为遥测米制坐标（乘以 0.01）。
   *
   * @param x 场景 X 坐标
   * @param y 场景 Y 坐标
   * @param z 场景 Z 坐标
   * @return 缩放后的遥测米制坐标
   * @throws IllegalArgumentException 当任一分量或缩放结果含 NaN/Infinity 时抛出
   */
  public static Vec toTelemetryMeters(double x, double y, double z) {
    if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
      throw new IllegalArgumentException(
          "Telemetry warp position contains non-finite coordinate: (" + x + ", " + y + ", " + z + ")");
    }
    double sx = x * TELEMETRY_POSITION_SCALE;
    double sy = y * TELEMETRY_POSITION_SCALE;
    double sz = z * TELEMETRY_POSITION_SCALE;
    if (!Double.isFinite(sx) || !Double.isFinite(sy) || !Double.isFinite(sz)) {
      throw new IllegalArgumentException("Scaled telemetry warp position overflowed to non-finite");
    }
    return new Vec(sx, sy, sz);
  }

  /**
   * 将 {@code float[]} 场景坐标校验长度与有限值后缩放为遥测米制坐标（乘以 0.01）。
   *
   * @param scenePos 长度至少为 3 的场景坐标数组
   * @return 缩放后的遥测米制坐标
   * @throws IllegalArgumentException 当数组为 null、长度不足 3 或含 NaN/Infinity 时抛出
   */
  public static Vec toTelemetryMeters(float[] scenePos) {
    if (scenePos == null || scenePos.length < 3) {
      throw new IllegalArgumentException("Telemetry warp float[] position must have length >= 3");
    }
    return toTelemetryMeters(scenePos[0], scenePos[1], scenePos[2]);
  }

  /**
   * 统一在合法传送（{@code recordWarp}）或跨 Stage 重置（{@code worldChanged}）后按米制缩放重锚 EKF。
   *
   * <p>若 {@code stream == null}、{@code scenePos == null}、坐标含 {@code NaN}/{@code Infinity} 或
   * {@code nowMs} 非法，直接拒绝重锚并抛出 {@link IllegalArgumentException}，绝不触碰原滤波器状态。
   *
   * @param stream 会话当前的遥测观测流
   * @param scenePos 传送/切图后的场景坐标
   * @param nowMs 当前服务端单调毫秒时间戳（须为非负且不发生纳秒乘法溢出）
   * @return 写入 {@code ObservationStream.resetMotionEpoch} 的新纪元纳秒时间戳，可供上游同步游标
   * @throws IllegalArgumentException 当入参非法时抛出
   */
  public static long resyncAfterWarp(ObservationStream stream, Vec scenePos, long nowMs) {
    if (stream == null) {
      throw new IllegalArgumentException("Telemetry ObservationStream must not be null");
    }
    Vec scaledPos = toTelemetryMeters(scenePos);
    return resyncScaledPosition(stream, scaledPos, nowMs);
  }

  /**
   * 重载入口：直接接收 {@code float[]} 场景坐标，先做非空/有限值校验与缩放再重锚 EKF。
   *
   * @param stream 会话当前的遥测观测流
   * @param scenePos 传送/切图后的场景坐标数组
   * @param nowMs 当前服务端单调毫秒时间戳
   * @return 新纪元纳秒时间戳
   * @throws IllegalArgumentException 当入参非法时抛出
   */
  public static long resyncAfterWarp(ObservationStream stream, float[] scenePos, long nowMs) {
    if (stream == null) {
      throw new IllegalArgumentException("Telemetry ObservationStream must not be null");
    }
    Vec scaledPos = toTelemetryMeters(scenePos);
    return resyncScaledPosition(stream, scaledPos, nowMs);
  }

  private static long resyncScaledPosition(ObservationStream stream, Vec scaledPos, long nowMs) {
    if (nowMs < 0L || nowMs > MAX_SAFE_NOW_MS) {
      throw new IllegalArgumentException("Telemetry warp timestamp out of range: " + nowMs);
    }
    long nowNanos = Math.max(1L, nowMs) * NANOS_PER_MILLI;
    long epochNanos = Math.max(0L, nowNanos - EPOCH_BACKOFF_NANOS);
    stream.resetMotionEpoch(scaledPos, Vec.ZERO, epochNanos);
    return epochNanos;
  }
}
