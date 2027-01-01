// 【模块职责】验证 L136 隐蔽移动外挂加固（慢速变速、低频微瞬移、时间戳微回拨与遥测异常闭环）。
// 【上游入口与下游输出】直接调用 MovementConsistencyValidator、FairPlayReportBridge 与 MotionFilter 输出断言与基准结果。
// 【线程模型与不变量】单线程确定性回放，不依赖外部网络或正式库，测试后清理临时会话与系统属性。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改阈值后同步复跑本测试、FairPlayValidatorRegression 与 LiveGmAndBanRegression。

package org.jfzr.hardening;

import java.util.List;
import java.util.SplittableRandom;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.MovementConsistencyValidator;
import org.jfzr.fairplay.MovementConsistencyValidator.Authority;
import org.jfzr.fairplay.MovementConsistencyValidator.Bounds;
import org.jfzr.fairplay.MovementConsistencyValidator.Transition;
import org.jfzr.fairplay.SessionObservations;
import org.jfzr.fairplay.Signal;
import org.jfzr.fairplay.telemetry.MotionFilter;
import org.jfzr.fairplay.telemetry.ObservationStream;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.Vec;
import org.jfzr.session.Session;

/**
 * L136 红蓝对抗与合法轨迹零误报回归测试。
 */
public final class L136StealthMovementTest {
  private static final Bounds SAFE_BOUNDS =
      new Bounds(
          new Vec(-100_000.0, -10_000.0, -100_000.0), new Vec(100_000.0, 10_000.0, 100_000.0));
  private static final Authority DEFAULT_AUTHORITY =
      new Authority(600.0, 1.5, 1.2, 200.0, 600.0, 1000L);
  private static final ServerPhysicsWorld OPEN_WORLD =
      new ServerPhysicsWorld(false, List.of(), List.of(), false, ignored -> {});

  private static int assertions;

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("断言失败: " + label);
    }
    assertions++;
  }

  private static MovementConsistencyValidator newValidator(long atMs, long clientMs) {
    var validator = new MovementConsistencyValidator(OPEN_WORLD, SAFE_BOUNDS);
    Signal init =
        validator.observe(atMs, clientMs, Vec.ZERO, 0.0, DEFAULT_AUTHORITY, Transition.STAGE_ENTRY);
    check(init.allowedEvent(), "初始化 STAGE_ENTRY 应放行");
    return validator;
  }

  private static boolean probe1AlternatingSlowSpeedhack() {
    var validator = newValidator(0L, 0L);
    long serverMs = 0L;
    double clientMs = 0.0;
    double x = 0.0;
    for (int step = 1; step <= 300; step++) {
      serverMs += 100L;
      boolean fastWindow = ((serverMs - 1L) / 6000L) % 2L == 0L;
      clientMs += fastWindow ? 115.0 : 100.0;
      x += 40.0;
      Signal signal =
          validator.observe(
              serverMs,
              Math.round(clientMs),
              new Vec(x, 0.0, 0.0),
              0.0,
              DEFAULT_AUTHORITY,
              Transition.NONE);
      if (signal.kind() == Signal.Kind.CLOCK) {
        return true;
      }
    }
    return false;
  }

  private static boolean probe2LowFreqMicroTeleport() {
    var validator = newValidator(0L, 0L);
    long serverMs = 0L;
    double x = 0.0;
    for (int step = 1; step <= 100; step++) {
      serverMs += 100L;
      boolean teleportTick = (step % 10) == 0;
      double stepDist = teleportTick ? 350.0 : 30.0;
      x += stepDist;
      Signal signal =
          validator.observe(
              serverMs,
              serverMs,
              new Vec(x, 0.0, 0.0),
              0.0,
              DEFAULT_AUTHORITY,
              Transition.NONE);
      if (signal.kind() == Signal.Kind.SPEED || signal.kind() == Signal.Kind.DISCONTINUITY) {
        return true;
      }
    }
    return false;
  }

  private static void verifySingleSpikeAndTransitionExempt() {
    var validator = newValidator(0L, 0L);
    Signal singleSpike =
        validator.observe(
            100L, 100L, new Vec(350.0, 0.0, 0.0), 0.0, DEFAULT_AUTHORITY, Transition.NONE);
    check(singleSpike.allowedEvent(), "偶发单次合包尖峰应被短窗容忍");

    for (int i = 1; i <= 5; i++) {
      long t = 100L + i * 200L;
      Signal blink =
          validator.observe(
              t, t, new Vec(350.0 + i * 500.0, 0.0, 0.0), 0.0, DEFAULT_AUTHORITY, Transition.BLINK);
      check(blink.allowedEvent(), "合法 BLINK 过渡态应豁免");
    }
  }

  private static boolean probe3TimestampRollbackForgery() {
    var validator = newValidator(1000L, 10_000L);
    boolean rapidDetected = false;
    for (int step = 1; step <= 10; step++) {
      long serverMs = 1000L + step * 100L;
      long forgedClient = 10_000L - (step * 50L);
      Signal signal =
          validator.observe(
              serverMs, forgedClient, Vec.ZERO, 0.0, DEFAULT_AUTHORITY, Transition.NONE);
      if (signal.kind() == Signal.Kind.CLOCK) {
        rapidDetected = true;
        break;
      }
    }

    var stallValidator = newValidator(1000L, 10_000L);
    boolean stallDetected = false;
    for (int step = 1; step <= 4; step++) {
      long serverMs = 1000L + step * 2500L;
      long forgedClient = 10_000L - (step * 20L);
      Signal signal =
          stallValidator.observe(
              serverMs, forgedClient, Vec.ZERO, 0.0, DEFAULT_AUTHORITY, Transition.NONE);
      if (signal.kind() == Signal.Kind.CLOCK) {
        stallDetected = true;
        break;
      }
    }

    var wrapValidator = newValidator(1000L, 0xFFFF_FFF0L);
    Signal wrapped =
        wrapValidator.observe(1060L, 44L, Vec.ZERO, 0.0, DEFAULT_AUTHORITY, Transition.NONE);
    check(wrapped.allowedEvent(), "合法 32 位时间戳回绕不得误判为回拨");

    return rapidDetected && stallDetected;
  }

  private static void verifyTelemetryPauseAndExceptionClosure() {
    Session session = new Session("l136-telemetry-test", null, null);
    session.characterId(13601);
    session.account("l136_tester");
    String prevProp = System.getProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP);
    try {
      System.setProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP, "true");
      ObservationStream.Window normalWindow = new ObservationStream.Window(0.1, 0.0, 0.0);
      long tNanos = 1_000_000_000L;
      for (int i = 1; i <= 5; i++) {
        tNanos += 100_000_000L;
        MotionFilter.Frame frame =
            new MotionFilter.Frame(i, tNanos, tNanos, 20.0, new Vec(i * 10.0, 0.0, 0.0), Vec.ZERO);
        FairPlayReportBridge.recordTelemetrySample(session, frame, normalWindow);
      }
      int obsBeforePause = FairPlayReportBridge.telemetryObservations(session);
      check(obsBeforePause == 5, "停顿前应累计 5 条遥测观测");

      // 2.5s 短暂停顿不应重置遥测流
      tNanos += 2_500_000_000L;
      MotionFilter.Frame afterShortPause =
          new MotionFilter.Frame(6, tNanos, tNanos, 20.0, new Vec(60.0, 0.0, 0.0), Vec.ZERO);
      FairPlayReportBridge.recordTelemetrySample(
          session, afterShortPause, new ObservationStream.Window(2.5, 0.0, 0.0));
      int obsAfterShortPause = FairPlayReportBridge.telemetryObservations(session);
      check(obsAfterShortPause == 6, "2.5s 短暂停顿不得清空遥测流");

      // 15s 长停顿仅重锚滤波器状态，不丢弃 SequentialMonitor 已累计证据
      tNanos += 15_000_000_000L;
      MotionFilter.Frame afterLongPause =
          new MotionFilter.Frame(7, tNanos, tNanos, 20.0, new Vec(65.0, 0.0, 0.0), Vec.ZERO);
      FairPlayReportBridge.recordTelemetrySample(
          session, afterLongPause, new ObservationStream.Window(15.0, 0.0, 0.0));
      check(
          FairPlayReportBridge.telemetryObservations(session) == 6,
          "15s 长停顿重锚后必须保留既有 SequentialMonitor 证据");

      tNanos += 100_000_000L;
      MotionFilter.Frame resumed =
          new MotionFilter.Frame(8, tNanos, tNanos, 20.0, new Vec(70.0, 0.0, 0.0), Vec.ZERO);
      FairPlayReportBridge.recordTelemetrySample(session, resumed, normalWindow);
      check(
          FairPlayReportBridge.telemetryObservations(session) == 7,
          "长停顿重锚后后续合法帧应继续累计");

      // 极端跳变触发 MotionFilter ArithmeticException，必须在桥接层闭环上报 DISCONTINUITY
      int obsBeforeAnomaly = SessionObservations.list(null).size();
      tNanos += 100_000_000L;
      MotionFilter.Frame extremeJump =
          new MotionFilter.Frame(9, tNanos, tNanos, 20.0, new Vec(1e12, 0.0, 0.0), Vec.ZERO);
      FairPlayReportBridge.recordTelemetrySample(session, extremeJump, normalWindow);
      check(
          FairPlayReportBridge.telemetryAnomalyCount(session) >= 1L,
          "极端跳变 ArithmeticException 应递增遥测异常计数");
      check(FairPlayReportBridge.isHighRisk(session), "极端跳变应标记会话 highRisk");
      check(
          FairPlayReportBridge.lastSignal(session).kind() == Signal.Kind.DISCONTINUITY,
          "极端跳变应向当前会话上报 DISCONTINUITY 信号");
      check(
          SessionObservations.list(null).size() > obsBeforeAnomaly,
          "极端跳变应落盘/写入观测违规记录");
    } finally {
      FairPlayReportBridge.clear(session);
      if (prevProp == null) {
        System.clearProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP);
      } else {
        System.setProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP, prevProp);
      }
    }
  }

  private static void verifyCheckPositionShortPausePreservesTelemetry() throws InterruptedException {
    Session session = new Session("l136-checkpos-pause", null, null);
    session.characterId(13602);
    session.account("l136_pause_tester");
    String prevProp = System.getProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP);
    try {
      System.setProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP, "true");
      check(
          FairPlayReportBridge.checkPosition(null, session, new float[] {0f, 0f, 0f}, 1000L)
              .allowedEvent(),
          "checkPosition 首帧应放行");
      check(
          FairPlayReportBridge.checkPosition(null, session, new float[] {10f, 0f, 0f}, 1050L)
              .allowedEvent(),
          "checkPosition 第二帧应放行");
      int before = FairPlayReportBridge.telemetryObservations(session);
      check(before >= 2, "停顿前 checkPosition 应累计 >=2 条遥测观测");

      Thread.sleep(2050L);
      check(
          FairPlayReportBridge.checkPosition(null, session, new float[] {20f, 0f, 0f}, 3100L)
              .allowedEvent(),
          "2s 停顿后 checkPosition 应放行");
      int after = FairPlayReportBridge.telemetryObservations(session);
      check(after == before + 1, "checkPosition 经 2s 停顿不得清空遥测流，期望=" + (before + 1) + " 实际=" + after);

      int expectedObs = after;
      long clientMs = 3100L;
      for (int step = 1; step <= 3; step++) {
        Thread.sleep(2050L);
        clientMs += 2050L;
        check(
            FairPlayReportBridge.checkPosition(
                    null, session, new float[] {20f + step * 10f, 0f, 0f}, clientMs)
                .allowedEvent(),
            "连续 2s 间隔第 " + step + " 帧 checkPosition 应放行");
        expectedObs++;
        int currentObs = FairPlayReportBridge.telemetryObservations(session);
        check(
            currentObs == expectedObs,
            "连续 2s 间隔第 " + step + " 帧必须持续累计遥测观测，期望=" + expectedObs + " 实际=" + currentObs);
      }
    } finally {
      FairPlayReportBridge.clear(session);
      if (prevProp == null) {
        System.clearProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP);
      } else {
        System.setProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP, prevProp);
      }
    }
  }

  private static int runLegit10kFramesWithJitterAndCoalescing() {
    var rand = new SplittableRandom(0x1360_2026L);
    var validator = newValidator(0L, 0L);
    long serverMs = 0L;
    long clientMs = 0L;
    double x = 0.0;
    double z = 0.0;
    int fpSpeed = 0;

    for (int frame = 1; frame <= 10_000; frame++) {
      boolean coalesced = rand.nextDouble() < 0.03;
      int mergedTicks = coalesced ? 2 : 1;
      long clientStepMs = mergedTicks * 50L;
      clientMs += clientStepMs;

      long rttJitterMs = rand.nextLong(100L, 301L);
      long arrivedMs = clientMs + rttJitterMs;
      if (arrivedMs < serverMs) {
        arrivedMs = serverMs;
      }
      serverMs = arrivedMs;

      double moveSpeed = DEFAULT_AUTHORITY.limit() * 0.90;
      double stepDist = moveSpeed * (clientStepMs * 0.001);
      double angle = (frame % 360) * Math.PI / 180.0;
      x += Math.cos(angle) * stepDist;
      z += Math.sin(angle) * stepDist;

      Transition transition = (frame % 250 == 0) ? Transition.BLINK : Transition.NONE;
      if (transition == Transition.BLINK) {
        x += 400.0;
      }

      Signal signal =
          validator.observe(
              serverMs, clientMs, new Vec(x, 0.0, z), 0.0, DEFAULT_AUTHORITY, transition);
      if (!signal.allowedEvent()) {
        fpSpeed++;
      }
    }
    return fpSpeed;
  }

  public static void main(String[] args) throws Exception {
    boolean probe1 = probe1AlternatingSlowSpeedhack();
    boolean probe2 = probe2LowFreqMicroTeleport();
    verifySingleSpikeAndTransitionExempt();
    boolean probe3 = probe3TimestampRollbackForgery();
    verifyTelemetryPauseAndExceptionClosure();
    verifyCheckPositionShortPausePreservesTelemetry();
    int fpSpeed = runLegit10kFramesWithJitterAndCoalescing();

    System.out.println("PROBE_1_SLOW_SPEEDHACK_1_15X_DETECTED=" + probe1);
    System.out.println("PROBE_2_LOW_FREQ_MICRO_TELEPORT_DETECTED=" + probe2);
    System.out.println("PROBE_3_TIMESTAMP_ROLLBACK_FORGERY_DETECTED=" + probe3);
    System.out.println("LEGIT_10K_FRAMES_FP_SPEED=" + fpSpeed);

    check(probe1, "PROBE_1 交替 1.15x 慢速变速必须 100% 检出");
    check(probe2, "PROBE_2 低频 350 单位微瞬移必须 100% 检出");
    check(probe3, "PROBE_3 持续时间戳微回拨必须 100% 检出");
    check(fpSpeed == 0, "LEGIT_10K_FRAMES 合法高抖动+合包轨迹必须零误报，实际 fpSpeed=" + fpSpeed);

    System.out.println("L136StealthMovementTest PASS (" + assertions + " assertions)");
  }
}
