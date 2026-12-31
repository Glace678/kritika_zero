// 【模块职责】实弹复现 L057 N03 遥测传送未缩放误报缺陷，并验证 L057_TelemetryWarpScaleGuard 胶囊缩放重锚与边界防护。
// 【上游入口与下游输出】直接驱动 FairPlayReportBridge、ObservationStream、SequentialMonitor 与 L057_TelemetryWarpScaleGuard，输出验收日志。
// 【线程模型与不变量】单线程确定性执行；每个用例独立构造会话与观测流并在 finally 恢复系统属性与清理会话。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持实弹复现与零误报断言，不得放宽 SequentialMonitor 漂移或非有限输入校验。

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.Optional;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.fairplay.telemetry.MotionFilter;
import org.jfzr.fairplay.telemetry.ObservationStream;
import org.jfzr.fairplay.telemetry.SequentialMonitor;
import org.jfzr.fairplay.telemetry.SplitCalibration;
import org.jfzr.physics.Vec;
import org.jfzr.redteam.guards.L057_TelemetryWarpScaleGuard;
import org.jfzr.redteam.guards.L057_TelemetryWarpScaleGuard.ResyncResult;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L057_TelemetryWarpScaleTest {
  private static final MotionFilter.Dynamics TELEMETRY_DYNAMICS =
      new MotionFilter.Dynamics(32.0, 0.0, 10.0);
  private static final long FRAME_STEP_NANOS = 50_000_000L;

  public static void main(String[] args) throws Exception {
    testN03LiveBridgeUnscaledWarpTriggersDiscontinuity85();
    testUnscaledVsGuardedWarpAndTwentyNormalFrames();
    testCrossStageWorldChangedResyncZeroFalsePositive();
    testEdgeCasesRejectInvalidInputsWithoutPollutingFilter();
    System.out.println("ALL L057_TelemetryWarpScaleTest CASES PASSED");
  }

  private static void testN03LiveBridgeUnscaledWarpTriggersDiscontinuity85() throws Exception {
    String prevSampling = System.getProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP);
    System.setProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP, "true");
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session("l057-n03-live", channel, Stage.GAME);
    session.characterId(5703);
    session.account("l057_n03_probe");
    try {
      Signal init = FairPlayReportBridge.checkPosition(null, session, new float[] {0f, 0f, 0f}, 1000L);
      require(init.allowedEvent(), "初始采样应为 OK，实际为 " + init);

      FairPlayReportBridge.recordWarp(session, new float[] {60_000f, 0f, 60_000f});
      Thread.sleep(60L);

      Signal afterWarp =
          FairPlayReportBridge.checkPosition(null, session, new float[] {60_005f, 0f, 60_000f}, 1060L);
      require(
          afterWarp.kind() == Signal.Kind.DISCONTINUITY && afterWarp.weight() == 85,
          "N03 存量未缩放路径应触发 DISCONTINUITY(85)，实际为 " + afterWarp);
      System.out.println("PASS [N03-Live]: 复现 recordWarp(60000,0,60000) 后 5u 移动触发 DISCONTINUITY(85)");
    } finally {
      FairPlayReportBridge.clear(session);
      channel.finishAndReleaseAll();
      restoreProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP, prevSampling);
    }
  }

  private static void testUnscaledVsGuardedWarpAndTwentyNormalFrames() {
    SplitCalibration calibration = buildDefaultCalibration();
    long t0Ms = 10_000L;
    long t0Nanos = t0Ms * L057_TelemetryWarpScaleGuard.NANOS_PER_MILLI;
    Vec warpScene = new Vec(60_000.0, 0.0, 60_000.0);

    ObservationStream unscaledStream =
        new ObservationStream(calibration, TELEMETRY_DYNAMICS, Vec.ZERO, Vec.ZERO, t0Nanos);
    long unscaledEpoch = t0Nanos - L057_TelemetryWarpScaleGuard.EPOCH_BACKOFF_NANOS;
    unscaledStream.resetMotionEpoch(warpScene, Vec.ZERO, unscaledEpoch);
    Vec firstMovedMeters = L057_TelemetryWarpScaleGuard.toTelemetryMeters(new Vec(60_005.0, 0.0, 60_000.0));
    boolean threwOverflow = false;
    try {
      MotionFilter.Frame badFrame =
          new MotionFilter.Frame(1L, t0Nanos + FRAME_STEP_NANOS, t0Nanos + FRAME_STEP_NANOS, 20.0, firstMovedMeters, Vec.ZERO);
      unscaledStream.observeMotionOnly(badFrame);
    } catch (ArithmeticException ex) {
      threwOverflow = ex.getMessage() != null && ex.getMessage().contains("Rejected unstable EKF velocity");
    }
    require(threwOverflow, "未缩放重锚至 (60000,0,60000) 后输入米制 5u 移动必须抛出 EKF 速度溢出异常");

    ObservationStream guardedStream =
        new ObservationStream(calibration, TELEMETRY_DYNAMICS, Vec.ZERO, Vec.ZERO, t0Nanos);
    ResyncResult res = L057_TelemetryWarpScaleGuard.resyncAfterWarp(guardedStream, warpScene, t0Ms);
    require(res.applied() && res.error() == null, "胶囊重锚应成功，实际错误=" + res.error());
    assertVecEquals(res.scaledAnchor(), 600.0, 0.0, 600.0, "缩放锚点应为 (600,0,600)");

    verifyTwentyNormalFrames(guardedStream, warpScene, t0Nanos, 1L);
    System.out.println("PASS [Guard-20Frames]: 胶囊缩放重锚后连续 20 帧 5u 移动全 OK 且 SequentialMonitor 无异常漂移");
  }

  private static void testCrossStageWorldChangedResyncZeroFalsePositive() {
    SplitCalibration calibration = buildDefaultCalibration();
    long t0Ms = 20_000L;
    long t0Nanos = t0Ms * L057_TelemetryWarpScaleGuard.NANOS_PER_MILLI;
    Vec stageA = L057_TelemetryWarpScaleGuard.toTelemetryMeters(new Vec(100.0, 0.0, 100.0));
    ObservationStream stream =
        new ObservationStream(calibration, TELEMETRY_DYNAMICS, stageA, Vec.ZERO, t0Nanos);

    MotionFilter.Frame stageAFrame =
        new MotionFilter.Frame(
            1L,
            t0Nanos + FRAME_STEP_NANOS,
            t0Nanos + FRAME_STEP_NANOS,
            20.0,
            L057_TelemetryWarpScaleGuard.toTelemetryMeters(new Vec(105.0, 0.0, 100.0)),
            Vec.ZERO);
    require(stream.observeMotionOnly(stageAFrame).isPresent(), "Stage A 采样应成功");

    long stageBMs = t0Ms + 500L;
    float[] stageBSpawn = new float[] {-45_000f, 120f, 58_000f};
    ResyncResult res = L057_TelemetryWarpScaleGuard.resyncAfterWarp(stream, stageBSpawn, stageBMs);
    require(res.applied() && res.error() == null, "跨 Stage worldChanged 重锚应成功");
    assertVecEquals(res.scaledAnchor(), -450.0, 1.2, 580.0, "Stage B 缩放锚点校验");

    long stageBNanos = stageBMs * L057_TelemetryWarpScaleGuard.NANOS_PER_MILLI;
    verifyTwentyNormalFrames(
        stream, new Vec(stageBSpawn[0], stageBSpawn[1], stageBSpawn[2]), stageBNanos, 2L);
    require(stream.monitor().observations() == 21, "跨 Stage 总观测计数应为 21");
    System.out.println("PASS [WorldChanged]: 跨 Stage 重锚后连续 20 帧正常移动零误报且监控无漂移");
  }

  private static void testEdgeCasesRejectInvalidInputsWithoutPollutingFilter() {
    assertThrowsIllegalArgument(() -> L057_TelemetryWarpScaleGuard.toTelemetryMeters((Vec) null), "null Vec");
    assertThrowsIllegalArgument(
        () -> L057_TelemetryWarpScaleGuard.toTelemetryMeters((float[]) null), "null float[]");
    assertThrowsIllegalArgument(
        () -> L057_TelemetryWarpScaleGuard.toTelemetryMeters(new float[] {1f, 2f}), "short float[]");
    assertThrowsIllegalArgument(
        () -> L057_TelemetryWarpScaleGuard.toTelemetryMeters(Double.NaN, 0.0, 0.0), "NaN double");
    assertThrowsIllegalArgument(
        () -> L057_TelemetryWarpScaleGuard.toTelemetryMeters(0.0, Double.POSITIVE_INFINITY, 0.0),
        "+Inf double");
    assertThrowsIllegalArgument(
        () -> L057_TelemetryWarpScaleGuard.toTelemetryMeters(0.0, 0.0, Double.NEGATIVE_INFINITY),
        "-Inf double");

    SplitCalibration calibration = buildDefaultCalibration();
    long t0Ms = 30_000L;
    long t0Nanos = t0Ms * L057_TelemetryWarpScaleGuard.NANOS_PER_MILLI;
    Vec anchorMeters = L057_TelemetryWarpScaleGuard.toTelemetryMeters(new Vec(500.0, 0.0, 500.0));
    ObservationStream stream =
        new ObservationStream(calibration, TELEMETRY_DYNAMICS, anchorMeters, Vec.ZERO, t0Nanos);

    require(!L057_TelemetryWarpScaleGuard.resyncAfterWarp(null, new Vec(1, 2, 3), t0Ms).applied(), "null stream");
    ResyncResult nullVec = L057_TelemetryWarpScaleGuard.resyncAfterWarp(stream, (Vec) null, t0Ms);
    require(!nullVec.applied() && nullVec.error() != null, "null Vec 必须拒绝并返回明确错误");

    ResyncResult nanArr =
        L057_TelemetryWarpScaleGuard.resyncAfterWarp(stream, new float[] {Float.NaN, 0f, 0f}, t0Ms);
    require(!nanArr.applied() && nanArr.error() != null, "NaN 数组必须拒绝并返回明确错误");

    ResyncResult infArr =
        L057_TelemetryWarpScaleGuard.resyncAfterWarp(
            stream, new float[] {0f, Float.POSITIVE_INFINITY, 0f}, t0Ms);
    require(!infArr.applied() && infArr.error() != null, "+Inf 数组必须拒绝并返回明确错误");

    ResyncResult negInfArr =
        L057_TelemetryWarpScaleGuard.resyncAfterWarp(
            stream, new float[] {0f, 0f, Float.NEGATIVE_INFINITY}, t0Ms);
    require(!negInfArr.applied() && negInfArr.error() != null, "-Inf 数组必须拒绝并返回明确错误");

    ResyncResult negTs = L057_TelemetryWarpScaleGuard.resyncAfterWarp(stream, new Vec(1, 2, 3), -1L);
    require(!negTs.applied() && negTs.error() != null, "负时间戳必须拒绝");

    ResyncResult overflowTs =
        L057_TelemetryWarpScaleGuard.resyncAfterWarp(stream, new Vec(1, 2, 3), Long.MAX_VALUE);
    require(!overflowTs.applied() && overflowTs.error() != null, "溢出时间戳必须拒绝");

    MotionFilter.Frame healthyAfterReject =
        new MotionFilter.Frame(
            1L,
            t0Nanos + FRAME_STEP_NANOS,
            t0Nanos + FRAME_STEP_NANOS,
            20.0,
            L057_TelemetryWarpScaleGuard.toTelemetryMeters(new Vec(505.0, 0.0, 500.0)),
            Vec.ZERO);
    Optional<MotionFilter.Innovation> update = stream.observeMotionOnly(healthyAfterReject);
    require(update.isPresent(), "拒绝非法重锚后原 EKF 协方差应保持完好且可正常观测");
    require(!stream.monitor().review(), "拒绝非法重锚后不应触发 review 告警");
    System.out.println("PASS [EdgeCases]: null/NaN/±Infinity/非法时间戳全部拒绝且不污染 EKF 滤波器");
  }

  private static void verifyTwentyNormalFrames(
      ObservationStream stream, Vec baseScenePos, long baseNanos, long startSeq) {
    int beforeObs = stream.monitor().observations();
    for (int i = 1; i <= 20; i++) {
      long eventNanos = baseNanos + i * FRAME_STEP_NANOS;
      Vec movedScene = new Vec(baseScenePos.x() + i * 5.0, baseScenePos.y(), baseScenePos.z());
      Vec movedMeters = L057_TelemetryWarpScaleGuard.toTelemetryMeters(movedScene);
      MotionFilter.Frame frame =
          new MotionFilter.Frame(startSeq + i - 1, eventNanos, eventNanos, 20.0, movedMeters, Vec.ZERO);
      Optional<MotionFilter.Innovation> innovation = stream.observeMotionOnly(frame);
      require(innovation.isPresent(), "第 " + i + " 帧正常移动应被 EKF 正常接受");
      require(
          Double.isFinite(innovation.get().squaredDistance())
              && innovation.get().squaredDistance() <= 10.0,
          "第 " + i + " 帧平方创新量异常偏大: " + innovation.get().squaredDistance());
    }
    SequentialMonitor monitor = stream.monitor();
    require(monitor.observations() == beforeObs + 20, "应精确记录 20 帧观测");
    require(!monitor.review(), "连续 20 帧正常移动不应触发 SequentialMonitor.review()");
    for (SequentialMonitor.Trace trace : monitor.traces()) {
      if (trace.metric() == SplitCalibration.Metric.MOTION) {
        require(trace.firstReview() == 0, "MOTION 通道不应触发复核: " + trace);
        require(trace.page() == 0, "MOTION 通道 Page 统计不应出现漂移: " + trace);
      }
    }
  }

  private static SplitCalibration buildDefaultCalibration() {
    SplitCalibration.Trainer trainer = new SplitCalibration.Trainer("default");
    int lowIndex = SplitCalibration.TAIL_RANK - 1;
    int highIndex = SplitCalibration.SIZE - SplitCalibration.TAIL_RANK;
    for (int i = 0; i < SplitCalibration.SIZE; i++) {
      double motion = i <= lowIndex ? 0.0 : ((i - lowIndex) / (double) (highIndex - lowIndex)) * 10.0;
      double u = (i + 1.0) / (SplitCalibration.SIZE + 1.0);
      trainer.add(new SplitCalibration.Reading(motion, 0.016 + u * 1.984, u * 5000.0, u * 1000.0));
    }
    return trainer.freeze();
  }

  private static void assertThrowsIllegalArgument(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("预期抛出 IllegalArgumentException: " + label);
  }

  private static void assertVecEquals(Vec actual, double x, double y, double z, String label) {
    require(actual != null, label + ": Vec 为空");
    require(
        Math.abs(actual.x() - x) < 1e-9
            && Math.abs(actual.y() - y) < 1e-9
            && Math.abs(actual.z() - z) < 1e-9,
        label + ": 期望 (" + x + "," + y + "," + z + ")，实际 " + actual);
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
