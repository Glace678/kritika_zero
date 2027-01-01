// 【模块职责】验证遥测米制缩放一致性、自适应 EKF 变向零误报、传送预算防护、异常通道隔离与暂停重锚同步。
// 【上游入口与下游输出】独立回归入口 main；调用 FairPlayReportBridge、MotionFilter、ObservationStream 与 SequentialMonitor。
// 【线程模型与不变量】纯内存单线程确定性回放，测试结束清理会话态、归档遥测与系统属性。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更遥测缩放、自适应噪声或传送预算后必须复跑本测试与 Phase10TelemetryRegression。

package org.jfzr.hardening;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.MovementConsistencyValidator;
import org.jfzr.fairplay.MovementConsistencyValidator.Authority;
import org.jfzr.fairplay.MovementConsistencyValidator.Bounds;
import org.jfzr.fairplay.MovementConsistencyValidator.Transition;
import org.jfzr.fairplay.Signal;
import org.jfzr.fairplay.telemetry.MotionFilter;
import org.jfzr.fairplay.telemetry.ObservationStream;
import org.jfzr.fairplay.telemetry.ReviewFamily;
import org.jfzr.fairplay.telemetry.SequentialMonitor;
import org.jfzr.fairplay.telemetry.SplitCalibration;
import org.jfzr.fairplay.telemetry.SplitCalibration.Metric;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.Vec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L136TelemetryUnitCalibrationTest {
  private static final Bounds SAFE_BOUNDS =
      new Bounds(
          new Vec(-100_000.0, -10_000.0, -100_000.0), new Vec(100_000.0, 10_000.0, 100_000.0));
  private static final Authority DEFAULT_AUTHORITY =
      new Authority(600.0, 1.5, 1.2, 200.0, 600.0, 1000L, 981.0);
  private static final ServerPhysicsWorld OPEN_WORLD =
      new ServerPhysicsWorld(false, List.of(), List.of(), false, ignored -> {});

  private static int assertions;

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("断言失败: " + label);
    }
    assertions++;
  }

  private static Session newSession(String id, int charId, String account) {
    Session session = new Session(id, null, Stage.GAME);
    session.characterId(charId);
    session.account(account);
    return session;
  }

  private static SplitCalibration buildMotionIntervalCalibration() {
    SplitCalibration.Trainer trainer = new SplitCalibration.Trainer("default");
    int lowIndex = SplitCalibration.TAIL_RANK - 1;
    int highIndex = SplitCalibration.SIZE - SplitCalibration.TAIL_RANK;
    for (int i = 0; i < SplitCalibration.SIZE; i++) {
      double u = (i + 1.0) / (SplitCalibration.SIZE + 1.0);
      double motion = i <= lowIndex ? 0.0 : ((i - lowIndex) / (double) (highIndex - lowIndex)) * 10.0;
      double interval;
      if (i < lowIndex) {
        interval = 0.001 + (i / (double) lowIndex) * 0.015;
      } else if (i <= highIndex) {
        interval = 0.016 + ((i - lowIndex) / (double) (highIndex - lowIndex)) * (2.0 - 0.016);
      } else {
        interval = 2.0 + ((i - highIndex) / (double) (SplitCalibration.SIZE - 1 - highIndex)) * 0.5;
      }
      trainer.add(new SplitCalibration.Reading(motion, interval, 100.0 + u * 5000.0, 20.0 + u * 1000.0));
    }
    return trainer.freeze();
  }

  private static void verifyWarpUnitScalingConsistency() {
    FairPlayReportBridge.clearArchivedTelemetry();
    Session single = newSession("l136-warp-12", 21001, "l136_warp_12");
    List<Session> batch = new ArrayList<>();
    try {
      check(
          FairPlayReportBridge.checkPosition(null, single, new float[] {0f, 0f, 0f}, 1000L)
              .allowedEvent(),
          "12次传送基线帧应放行");
      for (int i = 0; i < 12; i++) {
        FairPlayReportBridge.recordWarp(single, new float[] {5000f, 0f, 5000f});
        Signal step =
            FairPlayReportBridge.checkPosition(
                null, single, new float[] {5005f, 0f, 5000f}, 1050L + i * 50L);
        check(step.allowedEvent(), "第 " + (i + 1) + " 次合法传送后 5cm 步进必须返回 OK，实际=" + step);
      }
      ReviewFamily.Report report12 = FairPlayReportBridge.reviewActiveTelemetry();
      check(report12.reviewStreams() == 0 && report12.by() == 0, "12次传送复核必须为 0，实际=" + report12);
      check(
          FairPlayReportBridge.telemetryAnomalyCount(single) == 0L,
          "12次合法传送遥测异常计数必须为 0");
      check(!FairPlayReportBridge.isHighRisk(single), "12次合法传送不得标记 highRisk");

      for (int s = 0; s < 5; s++) {
        Session session = newSession("l136-warp-50-" + s, 21100 + s, "l136_warp_50_" + s);
        batch.add(session);
        check(
            FairPlayReportBridge.checkPosition(null, session, new float[] {0f, 0f, 0f}, 1000L)
                .allowedEvent(),
            "50次传送会话初始化应放行");
        for (int w = 0; w < 10; w++) {
          float tx = (w % 2 == 0) ? 5000f : 12000f;
          float tz = (w % 2 == 0) ? 5000f : -8000f;
          FairPlayReportBridge.recordWarp(session, new float[] {tx, 0f, tz});
          Signal step =
              FairPlayReportBridge.checkPosition(
                  null, session, new float[] {tx + 5f, 0f, tz}, 1050L + w * 50L);
          check(step.allowedEvent(), "50次合法传送后 5cm 步进必须放行，实际=" + step);
        }
        check(FairPlayReportBridge.telemetryAnomalyCount(session) == 0L, "50次合法传送异常计数必须为 0");
      }
      ReviewFamily.Report report50 = FairPlayReportBridge.reviewActiveTelemetry();
      check(report50.reviewStreams() == 0 && report50.by() == 0, "50次传送复核必须为 0，实际=" + report50);
    } finally {
      FairPlayReportBridge.clear(single);
      for (Session s : batch) {
        FairPlayReportBridge.clear(s);
      }
      FairPlayReportBridge.clearArchivedTelemetry();
    }
  }

  private static void verifyLegitDirectionReversalsZeroFalseReview() {
    FairPlayReportBridge.clearArchivedTelemetry();
    Session shortStrafe = newSession("l136-strafe-30", 22001, "l136_strafe_30");
    Session longStrafe = newSession("l136-strafe-10k", 22002, "l136_strafe_10k");
    try {
      float x = 0f;
      int dir = 1;
      for (int frame = 0; frame < 30; frame++) {
        if (frame > 0 && frame % 5 == 0) {
          dir = -dir;
        }
        x += dir * 10.0f; // 600 cm/s at 60fps
        Signal sig =
            FairPlayReportBridge.checkPosition(null, shortStrafe, new float[] {x, 0f, 0f}, 1000L + frame * 16L);
        check(sig.allowedEvent(), "30帧 600cm/s 变向走位必须放行，frame=" + frame + " sig=" + sig);
      }
      ReviewFamily.Report report30 = FairPlayReportBridge.reviewActiveTelemetry();
      check(report30.reviewStreams() == 0 && report30.by() == 0, "30帧变向走位不得触发 BY，实际=" + report30);

      // 10,000 帧高 APM 600cm/s 急停变向走位叠加 200ms RTT 抖动与重传
      SplittableRandom rng = new SplittableRandom(0x136CAFE2026L);
      MovementConsistencyValidator validator = new MovementConsistencyValidator(OPEN_WORLD, SAFE_BOUNDS);
      FairPlayEnforcementEngine scorer =
          new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
      check(
          validator.observe(0L, 0L, Vec.ZERO, 0.0, DEFAULT_AUTHORITY, Transition.STAGE_ENTRY)
              .allowedEvent(),
          "10k 校验器初始化应放行");

      long serverMs = 0L;
      long clientMs = 0L;
      double vx = 0.0;
      double vz = 0.0;
      double px = 0.0;
      double pz = 0.0;
      int fpMove = 0;
      int fpBan = 0;
      for (int frame = 1; frame <= 10_000; frame++) {
        boolean coalesced = rng.nextDouble() < 0.03;
        long clientStepMs = coalesced ? 33L : 16L;
        clientMs += clientStepMs;
        long arrivedMs = Math.max(serverMs, clientMs + rng.nextLong(100L, 301L));
        serverMs = arrivedMs;

        int phase = (frame / 6) % 4;
        if (phase == 0) {
          vx = 600.0;
          vz = 0.0;
        } else if (phase == 1) {
          vx = -600.0;
          vz = 0.0;
        } else if (phase == 2) {
          vx = 0.0;
          vz = 0.0; // 急停
        } else {
          vx = 0.0;
          vz = (frame % 12 < 6) ? 600.0 : -600.0;
        }
        px += vx * (clientStepMs * 0.001);
        pz += vz * (clientStepMs * 0.001);

        Signal vSig =
            validator.observe(
                serverMs, clientMs, new Vec(px, 0.0, pz), 0.0, DEFAULT_AUTHORITY, Transition.NONE);
        if (!vSig.allowedEvent()) {
          fpMove++;
        }
        var decision = scorer.assessMonotonic(22002L, serverMs, vSig);
        if (decision.grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND) {
          fpBan++;
        }

        // 同步通过桥接器喂入 10,000 帧 600cm/s 急停变向轨迹验证遥测 EKF 与 BY 复核零误报
        float bx = (float) (vx * 0.016667);
        float bz = (float) (vz * 0.016667);
        x += bx;
        float z = (frame % 2 == 0) ? bz : 0f;
        FairPlayReportBridge.checkPosition(
            null, longStrafe, new float[] {x, 0f, z}, -1L);
      }
      ReviewFamily.Report report10k = FairPlayReportBridge.reviewActiveTelemetry();
      check(fpMove == 0, "10,000帧高APM急停变向 MovementConsistencyValidator 误报必须为 0，实际=" + fpMove);
      check(fpBan == 0, "10,000帧高APM急停变向误封必须为 0，实际=" + fpBan);
      check(
          report10k.reviewStreams() == 0 && report10k.by() == 0,
          "10,000帧急停变向 BY 复核必须为 0，实际=" + report10k);
    } finally {
      FairPlayReportBridge.clear(shortStrafe);
      FairPlayReportBridge.clear(longStrafe);
      FairPlayReportBridge.clearArchivedTelemetry();
    }
  }

  private static boolean runSlowSpeedhackProbe() {
    var validator = new MovementConsistencyValidator(OPEN_WORLD, SAFE_BOUNDS);
    validator.observe(0L, 0L, Vec.ZERO, 0.0, DEFAULT_AUTHORITY, Transition.STAGE_ENTRY);
    long serverMs = 0L;
    double clientMs = 0.0;
    double x = 0.0;
    for (int step = 1; step <= 300; step++) {
      serverMs += 100L;
      boolean fastWindow = ((serverMs - 1L) / 6000L) % 2L == 0L;
      clientMs += fastWindow ? 115.0 : 100.0;
      x += 40.0;
      Signal sig =
          validator.observe(
              serverMs, Math.round(clientMs), new Vec(x, 0.0, 0.0), 0.0, DEFAULT_AUTHORITY, Transition.NONE);
      if (sig.kind() == Signal.Kind.CLOCK) {
        return true;
      }
    }
    return false;
  }

  private static boolean runMicroTeleportProbe() {
    var validator = new MovementConsistencyValidator(OPEN_WORLD, SAFE_BOUNDS);
    validator.observe(0L, 0L, Vec.ZERO, 0.0, DEFAULT_AUTHORITY, Transition.STAGE_ENTRY);
    long serverMs = 0L;
    double x = 0.0;
    for (int step = 1; step <= 100; step++) {
      serverMs += 100L;
      x += (step % 10 == 0) ? 350.0 : 30.0;
      Signal sig =
          validator.observe(serverMs, serverMs, new Vec(x, 0.0, 0.0), 0.0, DEFAULT_AUTHORITY, Transition.NONE);
      if (sig.kind() == Signal.Kind.SPEED || sig.kind() == Signal.Kind.DISCONTINUITY) {
        return true;
      }
    }
    return false;
  }

  private static boolean runTimestampRollbackProbe() {
    var validator = new MovementConsistencyValidator(OPEN_WORLD, SAFE_BOUNDS);
    validator.observe(1000L, 10_000L, Vec.ZERO, 0.0, DEFAULT_AUTHORITY, Transition.STAGE_ENTRY);
    for (int step = 1; step <= 10; step++) {
      Signal sig =
          validator.observe(
              1000L + step * 100L, 10_000L - step * 50L, Vec.ZERO, 0.0, DEFAULT_AUTHORITY, Transition.NONE);
      if (sig.kind() == Signal.Kind.CLOCK) {
        return true;
      }
    }
    return false;
  }

  private static boolean runReconnectLaunderingProbe() {
    FairPlayReportBridge.clearArchivedTelemetry();
    Session s1 = newSession("l136-reconn-1", 23001, "l136_reconn_acct");
    Session s2 = newSession("l136-reconn-2", 23001, "l136_reconn_acct");
    try {
      for (int i = 0; i < 15; i++) {
        float x = (i % 2 == 0) ? 0f : 500f;
        FairPlayReportBridge.checkPosition(null, s1, new float[] {x, 0f, 0f}, 1000L + i * 50L);
      }
      FairPlayReportBridge.clear(s1);
      FairPlayReportBridge.checkPosition(null, s2, new float[] {10f, 0f, 0f}, 3000L);
      return FairPlayReportBridge.reviewActiveTelemetry().reviewStreams() >= 1;
    } finally {
      FairPlayReportBridge.clear(s1);
      FairPlayReportBridge.clear(s2);
      FairPlayReportBridge.clearArchivedTelemetry();
    }
  }

  private static void verifyStealthProbesAndWarpBudgetDefense() {
    check(runSlowSpeedhackProbe(), "探针1: 1.15x 慢速变速必须 100% 检出");
    check(runMicroTeleportProbe(), "探针2: 低频微瞬移必须 100% 检出");
    check(runReconnectLaunderingProbe(), "探针3: 断线重连洗白必须 100% 检出");
    check(runTimestampRollbackProbe(), "探针4: 时间戳回滚伪造必须 100% 检出");

    // 高频伪造 recordWarp 超出 10s 预算并伴随超速位移，无法洗白运动异常
    FairPlayReportBridge.clearArchivedTelemetry();
    Session abuser = newSession("l136-warp-abuse", 23099, "l136_warp_abuse");
    try {
      FairPlayReportBridge.checkPosition(null, abuser, new float[] {0f, 0f, 0f}, 1000L);
      for (int i = 0; i < 28; i++) {
        float base = (i % 2 == 0) ? 0f : 800f;
        FairPlayReportBridge.recordWarp(abuser, new float[] {base, 0f, 0f});
        FairPlayReportBridge.checkPosition(
            null, abuser, new float[] {base + 500f, 0f, 0f}, 1050L + i * 50L);
      }
      check(FairPlayReportBridge.isHighRisk(abuser), "超预算高频传送必须置位 highRisk");
      check(
          FairPlayReportBridge.telemetryAnomalyCount(abuser) > 0L,
          "超预算高频传送必须递增 telemetryAnomalyCount");
      ReviewFamily.Report report = FairPlayReportBridge.reviewActiveTelemetry();
      check(
          report.reviewStreams() >= 1,
          "超预算传送后后续超速位移必须继续被 SequentialMonitor 捕获，实际=" + report);
    } finally {
      FairPlayReportBridge.clear(abuser);
      FairPlayReportBridge.clearArchivedTelemetry();
    }
  }

  private static SequentialMonitor inspectSessionMonitor(Session session) throws Exception {
    Field statesField = FairPlayReportBridge.class.getDeclaredField("STATES");
    statesField.setAccessible(true);
    @SuppressWarnings("unchecked")
    ConcurrentHashMap<String, Object> states = (ConcurrentHashMap<String, Object>) statesField.get(null);
    Object state = states.get(session.id());
    check(state != null, "SessionState 应存在");
    Field telemetryField = state.getClass().getDeclaredField("telemetry");
    telemetryField.setAccessible(true);
    ObservationStream stream = (ObservationStream) telemetryField.get(state);
    check(stream != null, "ObservationStream 应存在");
    return stream.monitor();
  }

  private static void verifyEkfExceptionChannelIsolation() throws Exception {
    SplitCalibration cal = buildMotionIntervalCalibration();
    SequentialMonitor direct = new SequentialMonitor(cal);
    direct.addExtremeMotionOnly("default");
    for (SequentialMonitor.Trace trace : direct.traces()) {
      if (trace.metric() == Metric.MOTION && trace.upper()) {
        check(trace.wald() == 4 && trace.page() == 4, "addExtremeMotionOnly 必须记入 MOTION 上尾");
      } else if (trace.metric() != Metric.MOTION) {
        check(
            trace.wald() == 0 && trace.page() == 0 && !trace.review(),
            "addExtremeMotionOnly 不得污染非运动通道: " + trace);
      }
    }

    FairPlayReportBridge.clearArchivedTelemetry();
    Session session = newSession("l136-ekf-isolation", 24001, "l136_ekf_isolation");
    try {
      FairPlayReportBridge.checkPosition(null, session, new float[] {0f, 0f, 0f}, 1000L);
      FairPlayReportBridge.checkPosition(null, session, new float[] {5f, 0f, 0f}, 1016L);
      // 1e10 厘米 -> 1e8 米，触发 MotionFilter ArithmeticException 分支
      FairPlayReportBridge.checkPosition(null, session, new float[] {1e10f, 0f, 0f}, 1032L);
      check(
          FairPlayReportBridge.telemetryAnomalyCount(session) >= 1L,
          "EKF ArithmeticException 应递增 telemetryAnomalyCount");
      SequentialMonitor monitor = inspectSessionMonitor(session);
      boolean sawMotionUpper = false;
      for (SequentialMonitor.Trace trace : monitor.traces()) {
        if (trace.metric() == Metric.DPS || trace.metric() == Metric.YIELD) {
          check(
              trace.wald() == 0 && trace.page() == 0 && !trace.review(),
              "EKF 异常后 DPS/YIELD 上下尾必须保持 0，实际=" + trace);
        } else if (trace.metric() == Metric.MOTION && trace.upper()) {
          sawMotionUpper = trace.wald() > 0 || trace.page() > 0;
        }
      }
      check(sawMotionUpper, "EKF 异常必须记入 MOTION 上尾");
    } finally {
      FairPlayReportBridge.clear(session);
      FairPlayReportBridge.clearArchivedTelemetry();
    }
  }

  private static void verifyPauseReanchorIntervalSyncAndLateDrop() {
    SplitCalibration cal = buildMotionIntervalCalibration();
    MotionFilter.Dynamics dynamics = new MotionFilter.Dynamics(32.0, 0.0, 10.0);
    ObservationStream stream = new ObservationStream(cal, dynamics, Vec.ZERO, Vec.ZERO, 0L);

    long t1 = 50_000_000L;
    long t2 = 100_000_000L;
    check(
        stream.addMotion(new MotionFilter.Frame(1, t1, t1, 20.0, new Vec(0.1, 0, 0), Vec.ZERO))
            .isPresent(),
        "正常帧1应被接受");
    check(
        stream.addMotion(new MotionFilter.Frame(2, t2, t2, 20.0, new Vec(0.2, 0, 0), Vec.ZERO))
            .isPresent(),
        "正常帧2应被接受");

    // 跨越 12 秒暂停，触发 MotionFilter 重锚返回 empty，应同步推进 lastEventNanos
    long tPause = t2 + 12_000_000_000L;
    Optional<MotionFilter.Innovation> reanchor =
        stream.addMotion(new MotionFilter.Frame(3, tPause, tPause, 20.0, new Vec(0.2, 0, 0), Vec.ZERO));
    check(reanchor.isEmpty(), "超 10 秒暂停帧应触发重锚并返回 empty");

    // 注入迟到重复帧，不得误推进或回退 lastEventNanos，且应被丢弃
    long droppedBeforeLate = stream.droppedFrames();
    Optional<MotionFilter.Innovation> late =
        stream.addMotion(new MotionFilter.Frame(2, t2, tPause + 1_000_000L, 20.0, new Vec(0.2, 0, 0), Vec.ZERO));
    check(late.isEmpty(), "迟到重复帧必须被丢弃");
    check(stream.droppedFrames() == droppedBeforeLate + 1L, "迟到重复帧应递增 droppedFrames");

    // 重锚后 50ms 正常帧，写入 INTERVAL 的间隔必须为 0.05s 而非 12.05s
    long tResume = tPause + 50_000_000L;
    Optional<MotionFilter.Innovation> resumed =
        stream.addMotion(new MotionFilter.Frame(4, tResume, tResume, 20.0, new Vec(0.25, 0, 0), Vec.ZERO));
    check(resumed.isPresent(), "暂停重锚后 50ms 正常帧应被接受");

    for (SequentialMonitor.Trace trace : stream.monitor().traces()) {
      if (trace.metric() == Metric.INTERVAL && trace.upper()) {
        check(
            trace.wald() <= 0 && trace.page() == 0 && !trace.review(),
            "暂停重锚后 INTERVAL 上尾不得出现虚假超长间隔，实际=" + trace);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    String prevSampling = System.getProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP);
    System.setProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP, "true");
    try {
      verifyWarpUnitScalingConsistency();
      verifyLegitDirectionReversalsZeroFalseReview();
      verifyStealthProbesAndWarpBudgetDefense();
      verifyEkfExceptionChannelIsolation();
      verifyPauseReanchorIntervalSyncAndLateDrop();
      System.out.println("PASS L136TelemetryUnitCalibrationTest assertions=" + assertions);
    } finally {
      FairPlayReportBridge.clearArchivedTelemetry();
      if (prevSampling == null) {
        System.clearProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP);
      } else {
        System.setProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP, prevSampling);
      }
    }
  }
}
