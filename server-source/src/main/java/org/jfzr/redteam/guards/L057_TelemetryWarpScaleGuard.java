// 【模块职责】提供遥测坐标厘米到米制统一缩放与传送/跨图 EKF 重锚守卫，消除合法传送后的 DISCONTINUITY(85) 误报。
// 【上游入口与下游输出】供 FairPlayReportBridge.recordWarp 与 movementOf(worldChanged) 接线调用；操作 ObservationStream.resetMotionEpoch。
// 【线程模型与不变量】无共享可变状态、纯函数式校验；遇到 null 或 NaN/Infinity 坐标或非法时间戳时严格拒绝重锚，不污染滤波器协方差矩阵。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持与 FairPlayReportBridge.TELEMETRY_POSITION_SCALE(0.01) 一致，改后运行 server-source/build.py 与 L057_TelemetryWarpScaleTest。

package org.jfzr.redteam.guards;

import org.jfzr.fairplay.telemetry.ObservationStream;
import org.jfzr.physics.Vec;

/**
 * L057 遥测传送缩放重锚守卫胶囊：统一对场景坐标执行 0.01 米制缩放后再重置 EKF 运动纪元。
 */
public final class L057_TelemetryWarpScaleGuard {
  public static final double TELEMETRY_POSITION_SCALE = 0.01;
  public static final long EPOCH_BACKOFF_NANOS = 16_666_667L;
  public static final long NANOS_PER_MILLI = 1_000_000L;
  private static final long MAX_SAFE_NOW_MS = Long.MAX_VALUE / NANOS_PER_MILLI;

  public record ResyncResult(boolean applied, Vec scaledAnchor, long epochNanos, String error) {
    public static ResyncResult success(Vec scaledAnchor, long epochNanos) {
      return new ResyncResult(true, scaledAnchor, epochNanos, null);
    }

    public static ResyncResult rejected(String error) {
      return new ResyncResult(false, null, -1L, error);
    }
  }

  private L057_TelemetryWarpScaleGuard() {}

  public static Vec toTelemetryMeters(Vec scenePos) {
    if (scenePos == null) {
      throw new IllegalArgumentException("场景坐标 scenePos 不能为空");
    }
    return toTelemetryMeters(scenePos.x(), scenePos.y(), scenePos.z());
  }

  public static Vec toTelemetryMeters(float[] scenePos) {
    if (scenePos == null || scenePos.length < 3) {
      throw new IllegalArgumentException("场景坐标数组 scenePos 不能为空且长度至少为 3");
    }
    return toTelemetryMeters(scenePos[0], scenePos[1], scenePos[2]);
  }

  public static Vec toTelemetryMeters(double x, double y, double z) {
    if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
      throw new IllegalArgumentException("场景坐标包含非有限值（NaN 或 Infinity）");
    }
    double sx = x * TELEMETRY_POSITION_SCALE;
    double sy = y * TELEMETRY_POSITION_SCALE;
    double sz = z * TELEMETRY_POSITION_SCALE;
    if (!Double.isFinite(sx) || !Double.isFinite(sy) || !Double.isFinite(sz)) {
      throw new IllegalArgumentException("缩放后的遥测坐标溢出为非有限值");
    }
    return new Vec(sx, sy, sz);
  }

  public static ResyncResult resyncAfterWarp(ObservationStream stream, Vec scenePos, long nowMs) {
    if (stream == null) {
      return ResyncResult.rejected("TELEMETRY_STREAM_NULL: ObservationStream 不能为空");
    }
    if (scenePos == null) {
      return ResyncResult.rejected("SCENE_POS_NULL: 场景坐标 scenePos 不能为空");
    }
    return resyncValidated(stream, scenePos.x(), scenePos.y(), scenePos.z(), nowMs);
  }

  public static ResyncResult resyncAfterWarp(
      ObservationStream stream, float[] scenePos, long nowMs) {
    if (stream == null) {
      return ResyncResult.rejected("TELEMETRY_STREAM_NULL: ObservationStream 不能为空");
    }
    if (scenePos == null || scenePos.length < 3) {
      return ResyncResult.rejected("SCENE_POS_INVALID: 场景坐标数组不能为空且长度至少为 3");
    }
    return resyncValidated(stream, scenePos[0], scenePos[1], scenePos[2], nowMs);
  }

  private static ResyncResult resyncValidated(
      ObservationStream stream, double x, double y, double z, long nowMs) {
    if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
      return ResyncResult.rejected("SCENE_POS_NON_FINITE: 场景坐标包含 NaN 或 Infinity，已拒绝重锚");
    }
    if (nowMs < 0L || nowMs > MAX_SAFE_NOW_MS) {
      return ResyncResult.rejected("INVALID_TIMESTAMP_MS: 服务器时间戳非法或超出纳秒安全上界");
    }
    Vec scaled = toTelemetryMeters(x, y, z);
    long nowNanos = Math.max(1L, nowMs) * NANOS_PER_MILLI;
    long epochNanos = Math.max(0L, nowNanos - EPOCH_BACKOFF_NANOS);
    stream.resetMotionEpoch(scaled, Vec.ZERO, epochNanos);
    return ResyncResult.success(scaled, epochNanos);
  }
}
