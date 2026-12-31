// 【模块职责】实弹回归验证 L057 遥测传送缩放重锚守卫胶囊，复现 N03 误报并验证胶囊缩放重锚与边界防污染。
// 【上游入口与下游输出】独立 main 入口驱动 FairPlayReportBridge、ObservationStream 与 L057_TelemetryWarpScaleGuard，输出断言统计。
// 【线程模型与不变量】所有状态隔离在临时 SQLite、EmbeddedChannel 与局部 ObservationStream，结束自动恢复系统属性并清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L057_TelemetryWarpScaleGuard 或 FairPlayReportBridge 遥测重锚逻辑后复跑本测试。

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.fairplay.telemetry.MotionFilter;
import org.jfzr.fairplay.telemetry.ObservationStream;
import org.jfzr.fairplay.telemetry.SequentialMonitor;
import org.jfzr.fairplay.telemetry.SplitCalibration;
import org.jfzr.physics.Vec;
import org.jfzr.redteam.guards.L057_TelemetryWarpScaleGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L057_TelemetryWarpScaleTest {
  private static final MotionFilter.Dynamics TELEMETRY_DYNAMICS =
      new MotionFilter.Dynamics(32.0, 0.0, 10.0);
  private static final long FRAME_STEP_NANOS = 16_666_667L;
  private static int checks;

  private L057_TelemetryWarpScaleTest() {}

  public static void main(String[] args) throws Exception {
    String prevTelemetry = System.getProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP);
    System.setProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP, "true");
    Path tempDir = Files.createTempDirectory("l057-telemetry-warp-");
    Database db = new Database(tempDir.resolve("l057_telemetry.db").toString(), SoloBalance.VANILLA);
    db.applySchema();
    try {
      testN03BaselineUnscaledWarpTriggersDiscontinuity85(db);
      testUnscaledObservationStreamThrowsEkfVelocityOverflow();
      testGuardedWarpResync20NormalFramesZeroFalsePositives();
      testGuardedWorldChangedCrossStageResyncZeroDrift();
      testInvalidInputsRejectWithoutPollutingFilterState();
      System.out.println("PASS L057_TelemetryWarpScaleTest checks=" + checks);
    } finally {
      if (prevTelemetry == null) {
        System.clearProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP);
      } else {
        System.setProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP, prevTelemetry);
      }
      db.close();
      deleteRecursively(tempDir);
    }
  }

  /**
   * N03 实弹复现：FairPlayReportBridge.recordWarp(60000, 0, 60000) 传入未缩放坐标，
   * 下一帧 5u 正常移动被 L1516-1521 升级为 DISCONTINUITY(weight=85)。
   */
  private static void testN03BaselineUnscaledWarpTriggersDiscontinuity85(Database db) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session("l057-n03-baseline", channel, Stage.GAME);
    session.account("acc_l057_n03");
    session.characterId(57001);
    session.playerSerial(57001);
    session.currentStage("Stage01");
    session.combatSector("Sector01");
    try {
      float[] startPos = new float[] {100.0f, 0.0f, 100.0f};
      session.scenePosition(startPos);
      Signal init = FairPlayReportBridge.checkPosition(db, session, startPos, 1000L);
      check(init == Signal.OK, "N03 initial checkPosition must be OK, got " + init);

      float[] warpTarget = new float[] {60_000.0f, 0.0f, 60_000.0f};
      session.scenePosition(warpTarget);
      FairPlayReportBridge.recordWarp(session, warpTarget);

      Signal triggered = Signal.OK;
      for (int step = 1; step <= 5; step++) {
        float[] nextStep = new float[] {60_000.0f + step * 5.0f, 0.0f, 60_000.0f};
        Signal s = FairPlayReportBridge.checkPosition(db, session, nextStep, 1000L + step * 50L);
        if (!s.allowedEvent()) {
          triggered = s;
          break;
        }
      }
      check(
          triggered.kind() == Signal.Kind.DISCONTINUITY && triggered.weight() == 85,
          "N03 baseline unscaled recordWarp + 5u move must trigger DISCONTINUITY(85), got "
              + triggered);
    } finally {
      FairPlayReportBridge.clear(session);
      channel.finishAndReleaseAll();
    }
  }

  /**
   * 在 ObservationStream/MotionFilter 层复现未缩放锚点 (60000,0,60000) 与缩放采样 (600.05,0,600)
   * 产生 -59400m 残差并抛出 ArithmeticException("Rejected unstable EKF velocity")。
   */
  private static void testUnscaledObservationStreamThrowsEkfVelocityOverflow() {
    Vec startScene = new Vec(100.0, 0.0, 100.0);
    long baseEpoch = 1_000_000_000L;
    ObservationStream stream = newTelemetryStream(startScene, baseEpoch);

    Vec rawWarpTarget = new Vec(60_000.0, 0.0, 60_000.0);
    long warpEpoch = baseEpoch + 50_000_000L;
    stream.resetMotionEpoch(rawWarpTarget, Vec.ZERO, warpEpoch);

    boolean threwArithmetic = false;
    long eventNanos = warpEpoch;
    for (int step = 1; step <= 5; step++) {
      eventNanos += FRAME_STEP_NANOS;
      Vec scaledNextStep =
          L057_TelemetryWarpScaleGuard.toTelemetryMeters(60_000.0 + step * 5.0, 0.0, 60_000.0);
      MotionFilter.Frame nextFrame =
          new MotionFilter.Frame(step, eventNanos, eventNanos, 20.0, scaledNextStep, Vec.ZERO);
      try {
        stream.observeMotionOnly(nextFrame);
      } catch (ArithmeticException ex) {
        threwArithmetic = ex.getMessage() != null && ex.getMessage().contains("EKF");
        if (threwArithmetic) {
          break;
        }
      }
    }
    check(
        threwArithmetic,
        "unscaled resetMotionEpoch + scaled 5u move must throw ArithmeticException");
  }

  /**
   * 验证经 L057_TelemetryWarpScaleGuard.resyncAfterWarp 缩放重锚至 (60000,0,60000) 后，
   * 连续 20 帧正常 5u 移动均为 OK 且 SequentialMonitor 无异常漂移。
   */
  private static void testGuardedWarpResync20NormalFramesZeroFalsePositives() {
    long nowMs = 2_000L;
    ObservationStream stream =
        newTelemetryStream(new Vec(100.0, 0.0, 100.0), nowMs * 1_000_000L - FRAME_STEP_NANOS);

    Vec warpTarget = new Vec(60_000.0, 0.0, 60_000.0);
    long epochNanos = L057_TelemetryWarpScaleGuard.resyncAfterWarp(stream, warpTarget, nowMs);
    check(
        epochNanos == nowMs * 1_000_000L - L057_TelemetryWarpScaleGuard.EPOCH_BACKOFF_NANOS,
        "resyncAfterWarp must return expected backed-off epochNanos");

    long moveStepNanos = 50_000_000L;
    long lastEventNanos = epochNanos;
    for (int i = 1; i <= 20; i++) {
      long eventNanos = lastEventNanos + moveStepNanos;
      Vec scenePos = new Vec(60_000.0 + i * 5.0, 0.0, 60_000.0);
      Vec scaledPos = L057_TelemetryWarpScaleGuard.toTelemetryMeters(scenePos);
      MotionFilter.Frame frame =
          new MotionFilter.Frame(i, eventNanos, eventNanos, 20.0, scaledPos, Vec.ZERO);
      Optional<MotionFilter.Innovation> update = stream.observeMotionOnly(frame);
      check(update.isPresent(), "post-warp frame #" + i + " must be accepted as OK");
      check(
          Double.isFinite(update.get().squaredDistance())
              && update.get().squaredDistance() < 10.0,
          "post-warp frame #" + i + " innovation must stay normal, got "
              + update.get().squaredDistance());
      lastEventNanos = eventNanos;
    }

    assertMonitorHasNoMotionDrift(stream.monitor(), 20, "post-warp 20 frames");
  }

  /**
   * 验证跨 Stage worldChanged 重置路径：从 Stage A (100,0,100) 切换至 Stage B (-55000,120,48000)，
   * 经胶囊重锚后连续 20 帧正常移动均为 OK 且 SequentialMonitor 无异常漂移。
   */
  private static void testGuardedWorldChangedCrossStageResyncZeroDrift() {
    long nowMs = 5_000L;
    long moveStepNanos = 50_000_000L;
    ObservationStream stream =
        newTelemetryStream(new Vec(100.0, 0.0, 100.0), nowMs * 1_000_000L - FRAME_STEP_NANOS);

    // Stage A 正常观测 2 帧。
    long stageAEvent = nowMs * 1_000_000L;
    for (int i = 1; i <= 2; i++) {
      Vec scaledA = L057_TelemetryWarpScaleGuard.toTelemetryMeters(100.0 + i * 5.0, 0.0, 100.0);
      MotionFilter.Frame frame =
          new MotionFilter.Frame(i, stageAEvent, stageAEvent, 20.0, scaledA, Vec.ZERO);
      check(stream.observeMotionOnly(frame).isPresent(), "Stage A frame #" + i + " must pass");
      stageAEvent += moveStepNanos;
    }

    // 跨 Stage worldChanged 切换至 Stage B 远距离出生点，使用 float[] 重载重锚。
    long switchMs = 5_200L;
    float[] stageBSpawn = new float[] {-55_000.0f, 120.0f, 48_000.0f};
    long epochNanos = L057_TelemetryWarpScaleGuard.resyncAfterWarp(stream, stageBSpawn, switchMs);

    long lastEventNanos = epochNanos;
    for (int i = 1; i <= 20; i++) {
      long eventNanos = lastEventNanos + moveStepNanos;
      Vec scaledB =
          L057_TelemetryWarpScaleGuard.toTelemetryMeters(
              -55_000.0 + i * 5.0, 120.0, 48_000.0 + i * 2.0);
      MotionFilter.Frame frame =
          new MotionFilter.Frame(i, eventNanos, eventNanos, 20.0, scaledB, Vec.ZERO);
      Optional<MotionFilter.Innovation> update = stream.observeMotionOnly(frame);
      check(update.isPresent(), "Stage B frame #" + i + " must be accepted as OK");
      lastEventNanos = eventNanos;
    }

    assertMonitorHasNoMotionDrift(stream.monitor(), 22, "cross-stage worldChanged");
  }

  /**
   * 边界防污染测试：null、NaN、±Infinity、null stream 与非法时间戳必须拒绝重锚并抛出明确异常，
   * 且不得污染已有 ObservationStream 的滤波器状态与协方差矩阵。
   */
  private static void testInvalidInputsRejectWithoutPollutingFilterState() {
    long nowMs = 8_000L;
    long initEpoch = nowMs * 1_000_000L - FRAME_STEP_NANOS;
    ObservationStream stream = newTelemetryStream(new Vec(500.0, 0.0, 500.0), initEpoch);

    long moveStepNanos = 50_000_000L;
    // 正常观测 1 帧建立有效协方差状态。
    long event1 = initEpoch + moveStepNanos;
    MotionFilter.Frame frame1 =
        new MotionFilter.Frame(
            1L,
            event1,
            event1,
            20.0,
            L057_TelemetryWarpScaleGuard.toTelemetryMeters(505.0, 0.0, 500.0),
            Vec.ZERO);
    check(stream.observeMotionOnly(frame1).isPresent(), "pre-reject frame must succeed");

    assertThrowsIae(() -> L057_TelemetryWarpScaleGuard.toTelemetryMeters((Vec) null), "null Vec");
    assertThrowsIae(
        () -> L057_TelemetryWarpScaleGuard.toTelemetryMeters((float[]) null), "null float[]");
    assertThrowsIae(
        () -> L057_TelemetryWarpScaleGuard.toTelemetryMeters(new float[] {1.0f, 2.0f}),
        "short float[]");
    assertThrowsIae(
        () -> L057_TelemetryWarpScaleGuard.toTelemetryMeters(Double.NaN, 0.0, 0.0), "NaN double");
    assertThrowsIae(
        () -> L057_TelemetryWarpScaleGuard.toTelemetryMeters(0.0, Double.POSITIVE_INFINITY, 0.0),
        "+Infinity double");
    assertThrowsIae(
        () -> L057_TelemetryWarpScaleGuard.toTelemetryMeters(0.0, 0.0, Double.NEGATIVE_INFINITY),
        "-Infinity double");
    assertThrowsIae(
        () -> L057_TelemetryWarpScaleGuard.resyncAfterWarp(null, new Vec(1.0, 0.0, 1.0), nowMs),
        "null stream");
    assertThrowsIae(
        () -> L057_TelemetryWarpScaleGuard.resyncAfterWarp(stream, (Vec) null, nowMs),
        "null warp Vec");
    assertThrowsIae(
        () ->
            L057_TelemetryWarpScaleGuard.resyncAfterWarp(
                stream, new float[] {Float.NaN, 0.0f, 0.0f}, nowMs),
        "NaN warp float[]");
    assertThrowsIae(
        () ->
            L057_TelemetryWarpScaleGuard.resyncAfterWarp(
                stream, new float[] {0.0f, Float.POSITIVE_INFINITY, 0.0f}, nowMs),
        "+Infinity warp float[]");
    assertThrowsIae(
        () ->
            L057_TelemetryWarpScaleGuard.resyncAfterWarp(
                stream, new float[] {0.0f, 0.0f, Float.NEGATIVE_INFINITY}, nowMs),
        "-Infinity warp float[]");
    assertThrowsIae(
        () -> L057_TelemetryWarpScaleGuard.resyncAfterWarp(stream, new Vec(1.0, 0.0, 1.0), -1L),
        "negative nowMs");
    assertThrowsIae(
        () ->
            L057_TelemetryWarpScaleGuard.resyncAfterWarp(
                stream, new Vec(1.0, 0.0, 1.0), Long.MAX_VALUE),
        "overflow nowMs");

    // 验证上述全部非法调用未污染原有 EKF 状态：紧接着在原锚点正常移动仍应顺利通过。
    long event2 = event1 + moveStepNanos;
    MotionFilter.Frame frame2 =
        new MotionFilter.Frame(
            2L,
            event2,
            event2,
            20.0,
            L057_TelemetryWarpScaleGuard.toTelemetryMeters(510.0, 0.0, 500.0),
            Vec.ZERO);
    Optional<MotionFilter.Innovation> afterReject = stream.observeMotionOnly(frame2);
    check(afterReject.isPresent(), "filter state must remain unpolluted after rejected resync");
    check(
        Double.isFinite(afterReject.get().minimumPivot()) && afterReject.get().minimumPivot() > 0.0,
        "covariance minimum pivot must stay strictly positive");
    assertMonitorHasNoMotionDrift(stream.monitor(), 2, "post-reject unpolluted filter");
  }

  private static void assertMonitorHasNoMotionDrift(
      SequentialMonitor monitor, int expectedObservations, String label) {
    check(
        monitor.observations() == expectedObservations,
        label + ": expected " + expectedObservations + " observations, got "
            + monitor.observations());
    check(!monitor.review(), label + ": SequentialMonitor must not trigger review()");
    for (SequentialMonitor.Trace trace : monitor.traces()) {
      if (trace.metric() == SplitCalibration.Metric.MOTION && trace.upper()) {
        check(
            trace.wald() <= 0 && trace.page() == 0 && !trace.review(),
            label + ": MOTION upper trace must have no drift, got " + trace);
      }
    }
  }

  private static ObservationStream newTelemetryStream(Vec sceneOrigin, long epochNanos) {
    Vec scaledOrigin = L057_TelemetryWarpScaleGuard.toTelemetryMeters(sceneOrigin);
    return new ObservationStream(
        buildDefaultCalibration(), TELEMETRY_DYNAMICS, scaledOrigin, Vec.ZERO, epochNanos);
  }

  private static SplitCalibration buildDefaultCalibration() {
    SplitCalibration.Trainer trainer = new SplitCalibration.Trainer("default");
    int lowIndex = SplitCalibration.TAIL_RANK - 1;
    int highIndex = SplitCalibration.SIZE - SplitCalibration.TAIL_RANK;
    for (int i = 0; i < SplitCalibration.SIZE; i++) {
      double motion = i <= lowIndex ? 0.0 : ((i - lowIndex) / (double) (highIndex - lowIndex)) * 10.0;
      double u = (i + 1.0) / (SplitCalibration.SIZE + 1.0);
      trainer.add(new SplitCalibration.Reading(motion, 0.016 + u * 0.5, u * 5000.0, u * 1000.0));
    }
    return trainer.freeze();
  }

  private static void assertThrowsIae(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException ex) {
      check(
          ex.getMessage() != null && !ex.getMessage().isBlank(),
          label + ": IllegalArgumentException must include explicit message");
      return;
    }
    throw new AssertionError(label + ": expected IllegalArgumentException");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    checks++;
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a))
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                  // best-effort temp cleanup
                }
              });
    }
  }
}
