// 【模块职责】验证冷却抖动债务预算、纯运动遥测通道与位移豁免窗口的零误封与外挂检出。
// 【上游入口与下游输出】独立回归测试入口 main；覆盖 CombatConsistencyValidator、FairPlayReportBridge、ObservationStream 与 SequentialMonitor。
// 【线程模型与不变量】纯内存单线程确定性回放，不依赖外部数据库或真实账号，测试结束后清理系统属性与会话态。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更冷却宽限、遥测通道或位移窗口后必须重跑本测试与全量 FairPlay 回归。

package org.jfzr.hardening;

import static org.jfzr.fairplay.Signal.Kind.COOLDOWN;
import static org.jfzr.fairplay.Signal.Kind.DISCONTINUITY;

import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import org.jfzr.fairplay.CombatConsistencyValidator;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.fairplay.telemetry.MotionFilter;
import org.jfzr.fairplay.telemetry.ObservationStream;
import org.jfzr.fairplay.telemetry.ReviewFamily;
import org.jfzr.fairplay.telemetry.SequentialMonitor;
import org.jfzr.fairplay.telemetry.SplitCalibration;
import org.jfzr.physics.Vec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L136LegitCalibrationTest {
  private static int assertions;

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAIL: " + label);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    verifyLegit10kHighAttackSpeedJitter();
    verifyCooldownCheatsDetected();
    verifyCooldownJitterPropertyTightening();
    verifyMobilityExemptionWindows();
    verifyMotionOnlyTelemetryZeroFalseReview();
    System.out.println("L136LegitCalibrationTest PASS assertions=" + assertions);
  }

  private static void verifyLegit10kHighAttackSpeedJitter() {
    CombatConsistencyValidator validator =
        CombatConsistencyValidator.withJitterBudget(1_000_000_000L);
    FairPlayEnforcementEngine scorer =
        new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
    SplittableRandom rng = new SplittableRandom(0x136CAFEBABEL);

    long cooldownMs = 300L;
    long baseRttMs = 200L;
    int fpCooldown = 0;
    int fpBanEvents = 0;
    long lastArrivalMs = 0L;

    for (int frame = 0; frame < 10_000; frame++) {
      int skill = frame % 4;
      long clientTimeMs = (frame / 4L) * cooldownMs + (skill * 75L);
      long jitterMs = rng.nextLong(-50L, 51L);
      boolean coalesced = rng.nextDouble() < 0.03;
      long extraCoalesceDelayMs = coalesced ? rng.nextLong(5L, 21L) : 0L;
      long arrivalMs = Math.max(lastArrivalMs, clientTimeMs + baseRttMs + jitterMs + extraCoalesceDelayMs);
      lastArrivalMs = arrivalMs;

      Signal signal = validator.cast(skill, arrivalMs, cooldownMs, 10L);
      if (signal.kind() == COOLDOWN) {
        fpCooldown++;
      }
      var decision = scorer.assessMonotonic(1001L, arrivalMs, signal);
      if (decision.grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND) {
        fpBanEvents++;
      }
    }

    check(fpCooldown == 0, "10,000-frame legit high-RTT combo fpCooldown must be 0, got=" + fpCooldown);
    check(fpBanEvents == 0, "10,000-frame legit high-RTT combo fpBanEvents must be 0, got=" + fpBanEvents);
  }

  private static void verifyCooldownCheatsDetected() {
    // 1. Continuous 150ms early cast on 300ms cooldown -> 100% immediate COOLDOWN detection
    CombatConsistencyValidator immediateCheat =
        CombatConsistencyValidator.withJitterBudget(10_000L);
    check(immediateCheat.cast(1, 1_000L, 300L, 10L).allowedEvent(), "initial cast ok");
    int detected150 = 0;
    for (int i = 1; i <= 10; i++) {
      Signal sig = immediateCheat.cast(1, 1_000L + i * 150L, 300L, 10L);
      if (sig.kind() == COOLDOWN) {
        detected150++;
      }
    }
    check(detected150 >= 5, "150ms-early no-CD cheat must trigger COOLDOWN, got=" + detected150);

    // 2. Continuous 100ms early cast on 300ms cooldown -> caught once debt exceeds grace
    CombatConsistencyValidator sustainedCheat =
        CombatConsistencyValidator.withJitterBudget(10_000L);
    check(sustainedCheat.cast(2, 1_000L, 300L, 10L).allowedEvent(), "sustained cheat baseline ok");
    check(
        sustainedCheat.cast(2, 1_200L, 300L, 10L).allowedEvent(),
        "single 100ms jitter within 120ms grace");
    Signal secondEarly = sustainedCheat.cast(2, 1_400L, 300L, 10L);
    check(
        secondEarly.kind() == COOLDOWN,
        "second consecutive 100ms early cast must trigger COOLDOWN via debt anchor");

    // 3. Gradual 40ms early shave cannot lower long-term average cooldown
    CombatConsistencyValidator gradualCheat =
        CombatConsistencyValidator.withJitterBudget(10_000L);
    check(gradualCheat.cast(3, 1_000L, 300L, 10L).allowedEvent(), "gradual baseline ok");
    boolean gradualCaught = false;
    for (int i = 1; i <= 5; i++) {
      if (gradualCheat.cast(3, 1_000L + i * 260L, 300L, 10L).kind() == COOLDOWN) {
        gradualCaught = true;
        break;
      }
    }
    check(gradualCaught, "repeated 40ms early shave must trigger COOLDOWN");

    // 4. Short cooldown (100ms) clamps effective grace to 40% = 40ms
    CombatConsistencyValidator shortCd = CombatConsistencyValidator.withJitterBudget(10_000L);
    check(shortCd.cast(4, 1_000L, 100L, 10L).allowedEvent(), "short CD baseline ok");
    check(
        shortCd.cast(4, 1_050L, 100L, 10L).kind() == COOLDOWN,
        "50ms early on 100ms CD exceeds 40% cap");

    // 5. Strict single-arg constructor preserves 0ms grace backward compatibility and monotonicity
    CombatConsistencyValidator strict = new CombatConsistencyValidator(100L);
    check(strict.cast(5, 40L, 600L, 10L).allowedEvent(), "strict baseline ok");
    Signal strictEarly = strict.cast(5, 600L, 600L, 10L);
    check(strictEarly.kind() == COOLDOWN, "strict 0ms grace preserved");
    check(strictEarly.allowed() == 0.0, "strict 0ms grace allowed must be 0.0, got=" + strictEarly.allowed());

    CombatConsistencyValidator explicitZero = new CombatConsistencyValidator(100L, 0L, 0L, 0L);
    check(explicitZero.cast(6, 40L, 600L, 10L).allowedEvent(), "explicit 0ms baseline ok");
    Signal zeroEarly = explicitZero.cast(6, 600L, 600L, 10L);
    check(
        zeroEarly.kind() == COOLDOWN && zeroEarly.allowed() == 0.0,
        "maxJitterGraceMs=0 must yield COOLDOWN with allowed=0.0, got=" + zeroEarly);

    CombatConsistencyValidator graceOne = new CombatConsistencyValidator(100L, 1L, 0L, 0L);
    check(graceOne.cast(7, 40L, 600L, 10L).allowedEvent(), "grace 1ms baseline ok");
    Signal oneEarly = graceOne.cast(7, 600L, 600L, 10L);
    check(
        oneEarly.kind() == COOLDOWN && oneEarly.allowed() == 1.0,
        "maxJitterGraceMs=1 must yield COOLDOWN with allowed=1.0, got=" + oneEarly);
    check(
        zeroEarly.allowed() <= oneEarly.allowed(),
        "effective grace must be monotonic between 0ms and 1ms");
  }

  private static void verifyCooldownJitterPropertyTightening() throws InterruptedException {
    String prevJitterProp = System.getProperty(FairPlayReportBridge.COOLDOWN_JITTER_PROP);
    Session strictSession = new Session("l136-jitter-strict", null, Stage.GAME);
    Session defaultSession = new Session("l136-jitter-default", null, Stage.GAME);
    strictSession.characterId(1364);
    strictSession.account("l136_jitter_strict");
    defaultSession.characterId(1365);
    defaultSession.account("l136_jitter_default");
    try {
      System.setProperty(FairPlayReportBridge.COOLDOWN_JITTER_PROP, "0");
      check(
          FairPlayReportBridge.checkSkillCast(null, strictSession, 901, 300L, 10L).allowedEvent(),
          "strict property baseline cast ok");
      Thread.sleep(200L);
      Signal tightened =
          FairPlayReportBridge.checkSkillCast(null, strictSession, 901, 300L, 10L);
      check(
          tightened.kind() == COOLDOWN && tightened.allowed() == 0.0,
          "-Djfzr.p9.cooldownJitterMs=0 must enforce 0ms grace via checkSkillCast, got=" + tightened);

      System.clearProperty(FairPlayReportBridge.COOLDOWN_JITTER_PROP);
      check(
          FairPlayReportBridge.checkSkillCast(null, defaultSession, 902, 300L, 10L).allowedEvent(),
          "default jitter baseline cast ok");
      Thread.sleep(200L);
      Signal defaultAllowed =
          FairPlayReportBridge.checkSkillCast(null, defaultSession, 902, 300L, 10L);
      check(
          defaultAllowed.allowedEvent(),
          "clearing jfzr.p9.cooldownJitterMs must restore withJitterBudget acceptance, got="
              + defaultAllowed);
    } finally {
      FairPlayReportBridge.clear(strictSession);
      FairPlayReportBridge.clear(defaultSession);
      restoreProperty(FairPlayReportBridge.COOLDOWN_JITTER_PROP, prevJitterProp);
    }
  }

  private static void verifyMobilityExemptionWindows() throws Exception {
    Session session = new Session("l136-mobility-session", null, Stage.GAME);
    session.characterId(1361);
    session.account("l136_mobility");
    try {
      check(
          FairPlayReportBridge.checkPosition(null, session, new float[] {0f, 0f, 0f}, 1000L)
              .allowedEvent(),
          "mobility baseline ok");

      // DASH window allows fast horizontal burst (exceeds DEFAULT_AUTHORITY, within DASH_AUTHORITY)
      FairPlayReportBridge.grantMobilityWindow(
          session, FairPlayReportBridge.MobilityKind.DASH, 1000L);
      Thread.sleep(200L);
      check(
          FairPlayReportBridge.checkPosition(null, session, new float[] {900f, 0f, 0f}, 1200L)
              .allowedEvent(),
          "dash displacement allowed inside active window");

      // KNOCKBACK window allows high vertical launch + knockback horizontal displacement
      FairPlayReportBridge.grantMobilityWindow(
          session, FairPlayReportBridge.MobilityKind.KNOCKBACK, 1000L);
      Thread.sleep(150L);
      check(
          FairPlayReportBridge.checkPosition(null, session, new float[] {1500f, 350f, 0f}, 1350L)
              .allowedEvent(),
          "knockback airborne displacement allowed inside active window");

      // BLINK window allows instant teleport and resets grounded baseline
      FairPlayReportBridge.grantMobilityWindow(
          session, FairPlayReportBridge.MobilityKind.BLINK, 500L);
      Thread.sleep(20L);
      check(
          FairPlayReportBridge.checkPosition(null, session, new float[] {7500f, 0f, 0f}, 1370L)
              .allowedEvent(),
          "blink teleport allowed inside active window");

      // Clearing mobility window restores strict teleport detection immediately
      FairPlayReportBridge.clearMobilityWindow(session);
      Signal afterClear =
          FairPlayReportBridge.checkPosition(null, session, new float[] {18000f, 0f, 0f}, 1390L);
      check(
          afterClear.kind() == DISCONTINUITY,
          "teleport after clearMobilityWindow must trigger DISCONTINUITY");

      // Expired window automatically reverts to strict detection
      FairPlayReportBridge.grantMobilityWindow(
          session, FairPlayReportBridge.MobilityKind.BLINK, 30L);
      Thread.sleep(60L);
      Signal afterExpiry =
          FairPlayReportBridge.checkPosition(null, session, new float[] {25000f, 0f, 0f}, 1450L);
      check(
          afterExpiry.kind() == DISCONTINUITY,
          "teleport after expired mobility window must trigger DISCONTINUITY");
    } finally {
      FairPlayReportBridge.clear(session);
    }
  }

  private static void verifyMotionOnlyTelemetryZeroFalseReview() {
    String prevAlias = System.getProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_ALIAS_PROP);
    String prevPrimary = System.getProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP);
    Session walk20 = new Session("l136-walk-20", null, Stage.GAME);
    Session walk1000 = new Session("l136-walk-1000", null, Stage.GAME);
    walk20.characterId(1362);
    walk1000.characterId(1363);
    try {
      System.clearProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP);
      System.setProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_ALIAS_PROP, "true");
      check(
          FairPlayReportBridge.telemetrySamplingEnabled(),
          "jfzr.fairplay.telemetrySampling=true enables telemetry sampling");

      // 20 frames of normal walking
      for (int i = 0; i < 20; i++) {
        Signal sig =
            FairPlayReportBridge.checkPosition(
                null, walk20, new float[] {i * 5f, 0f, 0f}, 1000L + i * 16L);
        check(sig.allowedEvent(), "20-frame walk position allowed at frame " + i);
      }
      ReviewFamily.Report report20 = FairPlayReportBridge.reviewActiveTelemetry();
      check(report20.streams() >= 1, "20-frame walk stream active");
      check(
          report20.reviewStreams() == 0,
          "20-frame normal walking must have 0 false reviews, got=" + report20);

      // 1,000 frames of normal walking
      for (int i = 0; i < 1000; i++) {
        Signal sig =
            FairPlayReportBridge.checkPosition(
                null, walk1000, new float[] {i * 0.2f, 0f, 0f}, 1000L + i * 16L);
        check(sig.allowedEvent(), "1000-frame walk position allowed at frame " + i);
      }
      ReviewFamily.Report report1000 = FairPlayReportBridge.reviewActiveTelemetry();
      check(report1000.streams() >= 2, "1000-frame walk stream active");
      check(
          report1000.reviewStreams() == 0,
          "1000-frame normal walking must have 0 false reviews, got=" + report1000);

      // 2,000 independent pure-motion streams via ObservationStream.observeMotionOnly
      SplitCalibration.Trainer trainer = new SplitCalibration.Trainer("walk");
      for (int i = 0; i < SplitCalibration.SIZE; i++) {
        double u = (i + 1.0) / (SplitCalibration.SIZE + 1.0);
        double motion = i < SplitCalibration.TAIL_RANK ? 0.0 : u * 25.0;
        trainer.add(new SplitCalibration.Reading(motion, 0.016 + u * 2.0, u * 5000.0, u * 1000.0));
      }
      SplitCalibration cal = trainer.freeze();
      MotionFilter.Dynamics dynamics = new MotionFilter.Dynamics(32.0, 0.0, 10.0);
      List<SequentialMonitor> cohort = new ArrayList<>(SequentialMonitor.MAX_PLAYERS);
      for (int p = 0; p < SequentialMonitor.MAX_PLAYERS; p++) {
        ObservationStream stream = new ObservationStream(cal, dynamics, Vec.ZERO, Vec.ZERO, 0L);
        for (int step = 1; step <= 25; step++) {
          long tNs = step * 16_666_667L;
          MotionFilter.Frame frame =
              new MotionFilter.Frame(step, tNs, tNs + 20_000_000L, 20.0, new Vec(step * 0.05, 0, 0), Vec.ZERO);
          check(stream.observeMotionOnly(frame).isPresent(), "motion-only frame accepted");
        }
        for (SequentialMonitor.Trace trace : stream.monitor().traces()) {
          if (trace.metric() != SplitCalibration.Metric.MOTION) {
            check(
                trace.wald() == 0 && trace.page() == 0 && !trace.review(),
                "non-motion channel must remain untouched: " + trace);
          }
        }
        cohort.add(stream.monitor());
      }
      ReviewFamily.Report cohortReport = FairPlayEnforcementEngine.reviewTelemetry(cohort);
      check(
          cohortReport.streams() == SequentialMonitor.MAX_PLAYERS
              && cohortReport.reviewStreams() == 0,
          "2,000 pure-motion streams must yield reviewStreams=0, got=" + cohortReport);
    } finally {
      FairPlayReportBridge.clear(walk20);
      FairPlayReportBridge.clear(walk1000);
      restoreProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_ALIAS_PROP, prevAlias);
      restoreProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP, prevPrimary);
    }
  }

  private static void restoreProperty(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }
}
