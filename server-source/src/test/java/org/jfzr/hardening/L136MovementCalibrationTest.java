// 【模块职责】验证机动重力厘米制校准、BLINK 遥测重同步、微瞬移双轨门限与冻结时钟停滞校验。
// 【上游入口与下游输出】独立回归入口 main；直接验证 FairPlayReportBridge 与 MovementConsistencyValidator 的红蓝契约。
// 【线程模型与不变量】纯内存单线程确定性回放，不依赖外部数据库或网络，测试结束后清理会话与系统属性。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整重力常量、微瞬移阈值或时钟停滞窗口后，必须复跑本测试与 L136 全量回归。

package org.jfzr.hardening;

import java.lang.reflect.Field;
import java.util.List;
import java.util.SplittableRandom;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.MovementConsistencyValidator;
import org.jfzr.fairplay.MovementConsistencyValidator.Authority;
import org.jfzr.fairplay.MovementConsistencyValidator.Bounds;
import org.jfzr.fairplay.MovementConsistencyValidator.Transition;
import org.jfzr.fairplay.Signal;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.Vec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/** L136 机动重力、微瞬移双轨门限与冻结时钟定向校准回归测试。 */
public final class L136MovementCalibrationTest {
  private static final Bounds SAFE_BOUNDS =
      new Bounds(
          new Vec(-100_000.0, -10_000.0, -100_000.0), new Vec(100_000.0, 10_000.0, 100_000.0));
  private static final Authority DEFAULT_CM_AUTHORITY =
      new Authority(600.0, 1.5, 1.2, 200.0, 600.0, 1000L, 981.0);
  private static final Authority KNOCKBACK_CM_AUTHORITY =
      new Authority(600.0, 1.5, 1.2, 2400.0, 1800.0, 3000L, 981.0);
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
        validator.observe(
            atMs, clientMs, Vec.ZERO, 0.0, DEFAULT_CM_AUTHORITY, Transition.STAGE_ENTRY);
    check(init.allowedEvent(), "STAGE_ENTRY 初始化应放行");
    return validator;
  }

  private static Authority readBridgeAuthority(String fieldName) throws Exception {
    Field field = FairPlayReportBridge.class.getDeclaredField(fieldName);
    field.setAccessible(true);
    return (Authority) field.get(null);
  }

  private static void verifyMobilityGravityAndWindowExpiry() throws Exception {
    Authority defAuth = readBridgeAuthority("DEFAULT_AUTHORITY");
    Authority dashAuth = readBridgeAuthority("DASH_AUTHORITY");
    Authority kbAuth = readBridgeAuthority("KNOCKBACK_AUTHORITY");
    check(defAuth.gravity() == 981.0, "DEFAULT_AUTHORITY 重力必须为 981.0 cm/s^2");
    check(dashAuth.gravity() == 981.0, "DASH_AUTHORITY 重力必须为 981.0 cm/s^2");
    check(kbAuth.gravity() == 981.0, "KNOCKBACK_AUTHORITY 重力必须为 981.0 cm/s^2");

    var validator = newValidator(0L, 0L);
    Signal legitKnockback =
        validator.observe(150L, 150L, new Vec(200.0, 350.0, 0.0), 0.0, KNOCKBACK_CM_AUTHORITY, Transition.NONE);
    check(legitKnockback.allowedEvent(), "合法击飞 y=350cm 应放行");

    Signal landing =
        validator.observe(1200L, 1200L, new Vec(350.0, 0.0, 0.0), 0.0, DEFAULT_CM_AUTHORITY, Transition.NONE);
    check(landing.allowedEvent(), "击飞窗口自然过期落地回归 DEFAULT_AUTHORITY 不得误报");

    var overHeightValidator = newValidator(0L, 0L);
    Signal overHeight =
        overHeightValidator.observe(
            200L, 200L, new Vec(100.0, 5000.0, 0.0), 0.0, KNOCKBACK_CM_AUTHORITY, Transition.NONE);
    check(overHeight.kind() == Signal.Kind.FLIGHT, "击飞超物理上限 y=5000cm 必须触发 FLIGHT");
  }

  private static void verifyBlinkTelemetryResync() throws Exception {
    Session session = new Session("l136-cal-blink", null, Stage.GAME);
    session.characterId(13610);
    session.account("l136_cal_blink");
    String prevProp = System.getProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP);
    try {
      System.setProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP, "true");
      for (int i = 0; i < 6; i++) {
        Signal walk =
            FairPlayReportBridge.checkPosition(
                null, session, new float[] {i * 8f, 0f, 0f}, 1000L + i * 20L);
        check(walk.allowedEvent(), "BLINK 前正常走位帧应放行: " + i);
      }
      check(FairPlayReportBridge.telemetryObservations(session) >= 5, "BLINK 前应已建立遥测观测流");

      FairPlayReportBridge.grantMobilityWindow(
          session, FairPlayReportBridge.MobilityKind.BLINK, 500L);
      Thread.sleep(20L);
      Signal blink =
          FairPlayReportBridge.checkPosition(null, session, new float[] {7500f, 0f, 0f}, 1150L);
      check(blink.allowedEvent(), "授权 BLINK 瞬移 7500 单位应返回 Signal.OK");
      check(
          FairPlayReportBridge.telemetryAnomalyCount(session) == 0L,
          "BLINK 遥测重同步后 telemetryAnomalyCount 必须为 0");
      check(!FairPlayReportBridge.isHighRisk(session), "BLINK 后不得标记 highRisk");

      FairPlayReportBridge.clearMobilityWindow(session);
      for (int i = 1; i <= 5; i++) {
        Thread.sleep(20L);
        Signal afterBlink =
            FairPlayReportBridge.checkPosition(
                null, session, new float[] {7500f + i * 8f, 0f, 0f}, 1150L + i * 20L);
        check(afterBlink.allowedEvent(), "BLINK 重同步后正常走位应持续放行: " + i);
      }
      check(
          FairPlayReportBridge.telemetryAnomalyCount(session) == 0L,
          "BLINK 后续走位不得产生遥测异常计数");
    } finally {
      FairPlayReportBridge.clear(session);
      restoreProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP, prevProp);
    }
  }

  private static void verifyTcp300msCoalescingZeroFalsePositive() {
    var validator = newValidator(0L, 0L);
    long serverMs = 0L;
    long clientMs = 0L;
    double x = 0.0;
    double legitSpeed = DEFAULT_CM_AUTHORITY.limit() * 0.90; // 1152.0 u/s
    int violations = 0;

    // 6 秒内构造 3 次 300ms TCP 合包抖动（每次合包位移 345.6 单位）
    for (int burst = 0; burst < 3; burst++) {
      for (int i = 0; i < 10; i++) {
        serverMs += 100L;
        clientMs += 100L;
        x += legitSpeed * 0.10;
        if (!validator
            .observe(serverMs, clientMs, new Vec(x, 0.0, 0.0), 0.0, DEFAULT_CM_AUTHORITY, Transition.NONE)
            .allowedEvent()) {
          violations++;
        }
      }
      // 前序服务端停顿 300ms 收到迟到小包，随后 50ms 内到达 300ms 合包（345.6 单位）
      serverMs += 300L;
      clientMs += 50L;
      x += legitSpeed * 0.05;
      if (!validator
          .observe(serverMs, clientMs, new Vec(x, 0.0, 0.0), 0.0, DEFAULT_CM_AUTHORITY, Transition.NONE)
          .allowedEvent()) {
        violations++;
      }
      serverMs += 50L;
      clientMs += 300L;
      x += legitSpeed * 0.30; // 345.6
      if (!validator
          .observe(serverMs, clientMs, new Vec(x, 0.0, 0.0), 0.0, DEFAULT_CM_AUTHORITY, Transition.NONE)
          .allowedEvent()) {
        violations++;
      }
    }
    check(violations == 0, "6 秒内 3 次 300ms TCP 合包抖动误报必须为 0，实际=" + violations);

    // 偶发单次 350 单位尖峰仍应放行
    var singleValidator = newValidator(0L, 0L);
    Signal singleSpike =
        singleValidator.observe(
            100L, 100L, new Vec(350.0, 0.0, 0.0), 0.0, DEFAULT_CM_AUTHORITY, Transition.NONE);
    check(singleSpike.allowedEvent(), "偶发单次 350 单位尖峰应豁免");
  }

  private static void verifyLegit10kHighApmJitterZeroFalsePositive() {
    var rand = new SplittableRandom(0x136C_A11BL);
    var validator = newValidator(0L, 0L);
    long serverMs = 0L;
    long clientMs = 0L;
    double x = 0.0;
    double z = 0.0;
    int violations = 0;

    for (int frame = 1; frame <= 10_000; frame++) {
      long clientStepMs = rand.nextDouble() < 0.04 ? 100L : 50L;
      clientMs += clientStepMs;
      long arrivedMs = Math.max(serverMs, clientMs + rand.nextLong(50L, 251L));
      serverMs = arrivedMs;

      double stepDist = DEFAULT_CM_AUTHORITY.limit() * 0.90 * (clientStepMs * 0.001);
      double angle = (frame % 360) * Math.PI / 180.0;
      x += Math.cos(angle) * stepDist;
      z += Math.sin(angle) * stepDist;

      Signal sig =
          validator.observe(
              serverMs, clientMs, new Vec(x, 0.0, z), 0.0, DEFAULT_CM_AUTHORITY, Transition.NONE);
      if (!sig.allowedEvent()) {
        violations++;
      }
    }
    check(violations == 0, "10,000 帧合法高 APM+200ms 抖动必须零误报，实际=" + violations);
  }

  private static void verifyRedTeamSlowMicroTeleportsDetected() {
    // 探针 A：每 400ms 瞬移 319 单位（其余帧每 100ms 走 30 单位），应在 2 秒内检出
    var validator319 = newValidator(0L, 0L);
    long detectedAt319 = -1L;
    double x = 0.0;
    for (int step = 1; step <= 40; step++) {
      long t = step * 100L;
      x += (step % 4 == 0) ? 319.0 : 30.0;
      Signal sig =
          validator319.observe(t, t, new Vec(x, 0.0, 0.0), 0.0, DEFAULT_CM_AUTHORITY, Transition.NONE);
      if (sig.kind() == Signal.Kind.SPEED && sig.weight() == 34) {
        detectedAt319 = t;
        break;
      }
    }
    check(
        detectedAt319 > 0L && detectedAt319 <= 2_000L,
        "319 单位/400ms 微瞬移必须在 2 秒内触发 SPEED(34)，实际 detectedAt=" + detectedAt319);

    // 探针 B：每 3.1 秒瞬移 350 单位（其余帧每 100ms 走 30 单位），应在 10-13 秒内检出
    var validator350 = newValidator(0L, 0L);
    long detectedAt350 = -1L;
    x = 0.0;
    for (int step = 1; step <= 200; step++) {
      long t = step * 100L;
      x += (step % 31 == 0) ? 350.0 : 30.0;
      Signal sig =
          validator350.observe(t, t, new Vec(x, 0.0, 0.0), 0.0, DEFAULT_CM_AUTHORITY, Transition.NONE);
      if (sig.kind() == Signal.Kind.SPEED && sig.weight() == 34) {
        detectedAt350 = t;
        break;
      }
    }
    check(
        detectedAt350 >= 10_000L && detectedAt350 <= 13_000L,
        "350 单位/3.1s 微瞬移必须在 10-13 秒内触发 SPEED(34)，实际 detectedAt=" + detectedAt350);

    // 探针 C：外挂同步伪造 clientTsMs 暴涨企图抬高 effectiveDt，无停顿信用时仍须检出
    var forgedClockValidator = newValidator(0L, 0L);
    boolean forgedDetected = false;
    long c = 0L;
    x = 0.0;
    for (int step = 1; step <= 30; step++) {
      long t = step * 100L;
      boolean tp = (step % 4 == 0);
      c += tp ? 300L : 100L;
      x += tp ? 319.0 : 30.0;
      Signal sig =
          forgedClockValidator.observe(
              t, c, new Vec(x, 0.0, 0.0), 0.0, DEFAULT_CM_AUTHORITY, Transition.NONE);
      if (!sig.allowedEvent()) {
        forgedDetected = true;
        break;
      }
    }
    check(forgedDetected, "无前序停顿信用时伪造 clientTsMs 暴涨不得绕过微瞬移检测");
  }

  private static void verifyFrozenClientClockDetection() {
    var validator = newValidator(1_000L, 5_000L);
    long detectedAt = -1L;
    for (int step = 1; step <= 200; step++) {
      long t = 1_000L + step * 100L;
      Signal sig =
          validator.observe(
              t, 5_000L, new Vec(step * 10.0, 0.0, 0.0), 0.0, DEFAULT_CM_AUTHORITY, Transition.NONE);
      if (sig.kind() == Signal.Kind.CLOCK && sig.weight() == 65) {
        detectedAt = t - 1_000L;
        break;
      }
    }
    check(
        detectedAt == 6_000L,
        "持续冻结 client == lastClient 必须在停滞满 6,000ms 时触发 CLOCK(65)，实际=" + detectedAt);

    // 短于 6,000ms 的同时间戳重传包与静默后恢复推进应放行
    var dupValidator = newValidator(1_000L, 5_000L);
    check(
        dupValidator
            .observe(3_000L, 5_000L, Vec.ZERO, 0.0, DEFAULT_CM_AUTHORITY, Transition.NONE)
            .allowedEvent(),
        "短于 6,000ms 的同时间戳重传包应放行");
    check(
        dupValidator
            .observe(9_000L, 13_000L, Vec.ZERO, 0.0, DEFAULT_CM_AUTHORITY, Transition.NONE)
            .allowedEvent(),
        "静默后 client > lastClient 恢复推进应放行");

    // 覆盖 FairPlayReportBridge.checkPosition 正数 clientTsMs 短期重传兼容
    Session session = new Session("l136-cal-clock", null, Stage.GAME);
    session.characterId(13611);
    session.account("l136_cal_clock");
    try {
      check(
          FairPlayReportBridge.checkPosition(null, session, new float[] {0f, 0f, 0f}, 2000L)
              .allowedEvent(),
          "桥接首帧正数 clientTsMs 应放行");
      check(
          FairPlayReportBridge.checkPosition(null, session, new float[] {5f, 0f, 0f}, 2000L)
              .allowedEvent(),
          "桥接短时同时间戳重传应放行");
    } finally {
      FairPlayReportBridge.clear(session);
    }
  }

  private static void restoreProperty(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  public static void main(String[] args) throws Exception {
    verifyMobilityGravityAndWindowExpiry();
    verifyBlinkTelemetryResync();
    verifyTcp300msCoalescingZeroFalsePositive();
    verifyLegit10kHighApmJitterZeroFalsePositive();
    verifyRedTeamSlowMicroTeleportsDetected();
    verifyFrozenClientClockDetection();
    System.out.println("L136MovementCalibrationTest PASS (" + assertions + " assertions)");
  }
}
