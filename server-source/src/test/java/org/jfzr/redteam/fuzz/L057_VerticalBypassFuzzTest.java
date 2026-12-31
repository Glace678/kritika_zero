// 【模块职责】验证 L057_VerticalRatchetGuard 对遁地、平步棘轮、原地悬浮及冲刺/击飞超时浮空的 100% 检出，以及原版跳跃、合法上坡与击飞下落的 0 误杀。
// 【上游入口与下游输出】独立 main 入口运行全部实弹对抗、模糊测试与阴性对照用例并输出断言统计。
// 【线程模型与不变量】纯内存单线程确定性随机种子执行，不依赖外部网络或数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持确定性种子，新增用例后通过 javac/java 直接运行确认全绿。

package org.jfzr.redteam.fuzz;

import java.util.SplittableRandom;
import org.jfzr.fairplay.MovementConsistencyValidator.Authority;
import org.jfzr.fairplay.MovementConsistencyValidator.Transition;
import org.jfzr.fairplay.Signal;
import org.jfzr.fairplay.Signal.Kind;
import org.jfzr.physics.Vec;
import org.jfzr.redteam.guards.L057_VerticalRatchetGuard;

public final class L057_VerticalBypassFuzzTest {
  private static final Authority LEGACY_DASH_6ARG =
      new Authority(600.0, 1.5, 1.2, 2400.0, 600.0, 1000L);
  private static final Authority LEGACY_KNOCKBACK_6ARG =
      new Authority(600.0, 1.5, 1.2, 2400.0, 1800.0, 3000L);
  private static final Authority STANDARD_JUMP_AUTH =
      new Authority(600.0, 1.0, 1.0, 0.0, 600.0, 0L, L057_VerticalRatchetGuard.GRAVITY_CM_S2);

  private static int assertions;

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("断言失败: " + label);
    }
  }

  private static L057_VerticalRatchetGuard freshGuardAtOrigin() {
    L057_VerticalRatchetGuard guard = new L057_VerticalRatchetGuard();
    Signal init =
        guard.observe(0L, Vec.ZERO, L057_VerticalRatchetGuard.DEFAULT_AUTHORITY, Transition.STAGE_ENTRY);
    check(init.allowedEvent(), "初始 STAGE_ENTRY 锚点应放行");
    return guard;
  }

  private static void testInstantMinus9999UndergroundDrop() {
    L057_VerticalRatchetGuard guard = freshGuardAtOrigin();
    Signal drop1ms =
        guard.observe(
            1L,
            new Vec(0.0, -9999.0, 0.0),
            L057_VerticalRatchetGuard.DEFAULT_AUTHORITY,
            Transition.NONE);
    check(!drop1ms.allowedEvent(), "1ms 瞬降 -9999 遁地必须被拦截");
    check(drop1ms.kind() == Kind.GEOMETRY && drop1ms.weight() == 85, "遁地应返回 GEOMETRY(85)");
    check(guard.lastAccepted().equals(Vec.ZERO), "被拒遁地包不得污染 lastAccepted");

    // 场景地形下界内但超单步坠落终速的 1ms 瞬降 (-300)
    Signal fastDrop =
        guard.observe(
            2L,
            new Vec(0.0, -300.0, 0.0),
            L057_VerticalRatchetGuard.DEFAULT_AUTHORITY,
            Transition.NONE);
    check(!fastDrop.allowedEvent() && fastDrop.kind() == Kind.GEOMETRY, "1ms 瞬降 -300 必须触发终速拦截");

    // 静态 1 行接线辅助方法验证
    Signal staticDrop =
        L057_VerticalRatchetGuard.checkNegativeYDrop(
            Vec.ZERO, new Vec(0.0, -9999.0, 0.0), 0.0, 0.001, 0.001, -500.0);
    check(!staticDrop.allowedEvent() && staticDrop.kind() == Kind.GEOMETRY, "静态负向检查应拦截 -9999");
  }

  private static void testAlternatingPlus2FlatStepRatchetToY80() {
    // 变体 A：正常 50ms 节拍交替 (+2.0, planar=5.0) + 平步 (stepDy=0.0)，目标 y=80
    L057_VerticalRatchetGuard guard = freshGuardAtOrigin();
    double x = 0.0;
    double y = 0.0;
    long t = 0L;
    boolean detected = false;
    for (int pair = 1; pair <= 40; pair++) {
      x += 5.0;
      y += 2.0;
      t += 50L;
      Signal climb =
          guard.observe(t, new Vec(x, y, 0.0), L057_VerticalRatchetGuard.DEFAULT_AUTHORITY, Transition.NONE);
      if (!climb.allowedEvent()) {
        check(climb.kind() == Kind.FLIGHT, "交替+2.0平步棘轮应返回 FLIGHT");
        detected = true;
        break;
      }
      x += 5.0;
      t += 50L;
      Signal flat =
          guard.observe(t, new Vec(x, y, 0.0), L057_VerticalRatchetGuard.DEFAULT_AUTHORITY, Transition.NONE);
      if (!flat.allowedEvent()) {
        check(flat.kind() == Kind.FLIGHT, "平步帧上触发滞空拦截应返回 FLIGHT");
        detected = true;
        break;
      }
    }
    check(detected, "50ms 交替 +2.0 + 平步棘轮爬升至 y=80 必须 100% 检出");
    check(
        guard.lastGroundedY() <= L057_VerticalRatchetGuard.DEFAULT_MAX_CONTINUOUS_SLOPE_GAIN_Y + 1e-6,
        "平步包不得清零 continuousSlopeGainY 或无限抬高 lastGroundedY");

    // 变体 B：1ms 高频突刺交替 +2.0 + 平步棘轮（绕过时间阈值但触发 MAX_UNSUPPORTED_AIR_HEIGHT）
    L057_VerticalRatchetGuard burstGuard = freshGuardAtOrigin();
    double bx = 0.0;
    double by = 0.0;
    long bt = 0L;
    boolean burstDetected = false;
    for (int pair = 1; pair <= 40; pair++) {
      bx += 5.0;
      by += 2.0;
      bt += 1L;
      Signal climb =
          burstGuard.observe(
              bt, new Vec(bx, by, 0.0), L057_VerticalRatchetGuard.DEFAULT_AUTHORITY, Transition.NONE);
      if (!climb.allowedEvent()) {
        check(climb.kind() == Kind.FLIGHT, "1ms 高频交替棘轮应返回 FLIGHT");
        burstDetected = true;
        break;
      }
      bx += 5.0;
      bt += 1L;
      burstGuard.observe(
          bt, new Vec(bx, by, 0.0), L057_VerticalRatchetGuard.DEFAULT_AUTHORITY, Transition.NONE);
    }
    check(burstDetected, "1ms 高频交替 +2.0 + 平步棘轮目标 y=80 必须 100% 检出");
  }

  private static void testInPlacePlus005HoverToY20() {
    // 变体 A：原地 (planar=0) 每帧 +0.05 悬浮爬升，目标 y=20（400 步）
    L057_VerticalRatchetGuard guard = freshGuardAtOrigin();
    boolean detected = false;
    for (int step = 1; step <= 400; step++) {
      double y = step * 0.05;
      long atMs = step * 50L;
      Signal sig =
          guard.observe(
              atMs, new Vec(0.0, y, 0.0), L057_VerticalRatchetGuard.DEFAULT_AUTHORITY, Transition.NONE);
      if (!sig.allowedEvent()) {
        check(sig.kind() == Kind.FLIGHT, "原地 +0.05 悬浮必须返回 FLIGHT");
        check(y < 20.0, "原地 +0.05 悬浮应在到达 y=20 前被截断");
        detected = true;
        break;
      }
    }
    check(detected, "原地 +0.05 悬浮目标 y=20 必须 100% 检出");
    check(guard.lastGroundedY() <= 1e-6, "原地 +0.05 不得抬高 lastGroundedY");

    // 变体 B：带微水平位移 (planar=0.2) 伪装斜坡的 +0.05 悬浮爬升，目标 y=20
    L057_VerticalRatchetGuard disguised = freshGuardAtOrigin();
    boolean disguisedDetected = false;
    for (int step = 1; step <= 400; step++) {
      double x = step * 0.2;
      double y = step * 0.05;
      long atMs = step * 50L;
      Signal sig =
          disguised.observe(
              atMs, new Vec(x, y, 0.0), L057_VerticalRatchetGuard.DEFAULT_AUTHORITY, Transition.NONE);
      if (!sig.allowedEvent()) {
        check(sig.kind() == Kind.FLIGHT, "伪装微斜坡 +0.05 悬浮必须返回 FLIGHT");
        disguisedDetected = true;
        break;
      }
    }
    check(disguisedDetected, "伪装微斜坡 +0.05 悬浮目标 y=20 必须 100% 检出");
  }

  private static void testDashAndKnockbackTimeoutHoverDetection() {
    // 即使传入历史 6 参构造器（g=9.81），守卫仍强制按 981.0 cm/s² 收敛滞空上限
    L057_VerticalRatchetGuard dashGuard = freshGuardAtOrigin();
    double dashMaxAir = dashGuard.maxAllowedAirSeconds(LEGACY_DASH_6ARG);
    check(dashMaxAir > 2.55 && dashMaxAir < 2.65, "DASH 最大滞空应收敛至 ~2.603s 而非 123.7s");

    boolean dashDetected = false;
    for (int step = 1; step <= 80; step++) {
      long atMs = step * 50L;
      Signal sig =
          dashGuard.observe(atMs, new Vec(step * 10.0, 80.0, 0.0), LEGACY_DASH_6ARG, Transition.NONE);
      if (!sig.allowedEvent()) {
        check(sig.kind() == Kind.FLIGHT && atMs <= 2750L, "DASH 超时浮空应在 2.75s 内被检出");
        dashDetected = true;
        break;
      }
    }
    check(dashDetected, "DASH 6 参/7 参超时浮空必须 100% 检出");

    L057_VerticalRatchetGuard kbGuard = freshGuardAtOrigin();
    double kbMaxAir = kbGuard.maxAllowedAirSeconds(LEGACY_KNOCKBACK_6ARG);
    check(kbMaxAir > 7.00 && kbMaxAir < 7.10, "KNOCKBACK 最大滞空应收敛至 ~7.050s 而非 370.35s");

    boolean kbDetected = false;
    for (int step = 1; step <= 180; step++) {
      long atMs = step * 50L;
      Signal sig =
          kbGuard.observe(atMs, new Vec(step * 5.0, 300.0, 0.0), LEGACY_KNOCKBACK_6ARG, Transition.NONE);
      if (!sig.allowedEvent()) {
        check(sig.kind() == Kind.FLIGHT && atMs <= 7200L, "KNOCKBACK 超时浮空应在 7.2s 内被检出");
        kbDetected = true;
        break;
      }
    }
    check(kbDetected, "KNOCKBACK 6 参/7 参超时浮空必须 100% 检出");
  }

  private static void testLegitimateVanillaJumpZeroFalsePositives() {
    L057_VerticalRatchetGuard guard = freshGuardAtOrigin();
    double v0 = 600.0;
    double g = L057_VerticalRatchetGuard.GRAVITY_CM_S2;
    double totalAirSec = 2.0 * v0 / g;
    for (int ms = 50; ms <= 1200; ms += 50) {
      double t = ms / 1000.0;
      double y = Math.max(0.0, v0 * t - 0.5 * g * t * t);
      Signal sig = guard.observe(ms, new Vec(t * 240.0, y, 0.0), STANDARD_JUMP_AUTH, Transition.NONE);
      check(sig.allowedEvent(), "原版标准跳跃应 0 误杀 t=" + t + " y=" + y);
    }
    Signal land =
        guard.observe(
            (long) Math.ceil(totalAirSec * 1000.0) + 50L,
            new Vec(310.0, 0.0, 0.0),
            STANDARD_JUMP_AUTH,
            Transition.NONE);
    check(land.allowedEvent() && guard.airStartMs() < 0L, "原版跳跃落地后应正常清除滞空状态");
  }

  private static void testLegitimateContinuousUphillAndStairsZeroFalsePositives() {
    // 场景 A：无地形支撑短坡（总高 6.0）+ 平台平稳行走 + 下坡回落 + 再次短坡
    L057_VerticalRatchetGuard shortSlope = freshGuardAtOrigin();
    long t = 0L;
    double x = 0.0;
    double y = 0.0;
    for (int i = 1; i <= 3; i++) {
      x += 5.0;
      y += 2.0;
      t += 50L;
      Signal sig =
          shortSlope.observe(
              t, new Vec(x, y, 0.0), L057_VerticalRatchetGuard.DEFAULT_AUTHORITY, Transition.NONE);
      check(sig.allowedEvent(), "合法无支撑短坡 step=" + i + " 应 0 误杀");
    }
    // 平稳走两步再下坡回到 y=0，验证下坡自然衰减 continuousSlopeGainY
    for (int i = 0; i < 2; i++) {
      x += 5.0;
      t += 50L;
      check(
          shortSlope
              .observe(t, new Vec(x, y, 0.0), L057_VerticalRatchetGuard.DEFAULT_AUTHORITY, Transition.NONE)
              .allowedEvent(),
          "短坡平台平走应 0 误杀");
    }
    for (int i = 1; i <= 3; i++) {
      x += 5.0;
      y -= 2.0;
      t += 50L;
      check(
          shortSlope
              .observe(t, new Vec(x, y, 0.0), L057_VerticalRatchetGuard.DEFAULT_AUTHORITY, Transition.NONE)
              .allowedEvent(),
          "合法下坡回落 step=" + i + " 应 0 误杀");
    }
    check(shortSlope.continuousSlopeGainY() <= 1e-6, "回落至原始地面后 continuousSlopeGainY 应衰减归零");

    // 场景 B：有真实地形支撑的地图长楼梯连续上坡（总高 120.0，60 步）
    L057_VerticalRatchetGuard mapStairs = freshGuardAtOrigin();
    for (int step = 1; step <= 60; step++) {
      Signal sig =
          mapStairs.observe(
              step * 50L,
              new Vec(step * 5.0, step * 2.0, 0.0),
              L057_VerticalRatchetGuard.DEFAULT_AUTHORITY,
              Transition.NONE,
              true,
              false);
      check(sig.allowedEvent(), "带真实地形支撑的地图长楼梯 step=" + step + " 应 0 误杀");
    }
    check(Math.abs(mapStairs.lastGroundedY() - 120.0) < 1e-6, "地图长楼梯接地基线应平滑跟随至 120.0");
  }

  private static void testLegitimateKnockbackLaunchAndFreeFallZeroFalsePositives() {
    L057_VerticalRatchetGuard guard = freshGuardAtOrigin();
    double v0 = 1800.0;
    double g = L057_VerticalRatchetGuard.GRAVITY_CM_S2;
    double tApex = v0 / g;
    double hApex = (v0 * v0) / (2.0 * g);
    double holdSec = 2.0;
    double totalSec = 2.0 * tApex + holdSec;

    for (int ms = 50; ms <= (int) Math.floor(totalSec * 1000.0); ms += 50) {
      double t = ms / 1000.0;
      double y;
      if (t <= tApex) {
        y = v0 * t - 0.5 * g * t * t;
      } else if (t <= tApex + holdSec) {
        y = hApex;
      } else {
        double tFall = t - tApex - holdSec;
        y = Math.max(0.0, hApex - 0.5 * g * tFall * tFall);
      }
      Signal sig =
          guard.observe(
              ms, new Vec(t * 150.0, y, 0.0), L057_VerticalRatchetGuard.KNOCKBACK_AUTHORITY, Transition.NONE);
      check(sig.allowedEvent(), "合法击飞抛物线与高速下落应 0 误杀 t=" + t + " y=" + y);
    }
    Signal land =
        guard.observe(
            (long) Math.ceil(totalSec * 1000.0) + 50L,
            new Vec(900.0, 0.0, 0.0),
            L057_VerticalRatchetGuard.KNOCKBACK_AUTHORITY,
            Transition.NONE);
    check(land.allowedEvent() && guard.airStartMs() < 0L, "击飞高速下落着陆应 0 误杀");

    // 合法下台阶（单步 -20cm）与 250cm 高台自由落体
    L057_VerticalRatchetGuard dropGuard = new L057_VerticalRatchetGuard();
    check(
        dropGuard
            .observe(0L, new Vec(0.0, 250.0, 0.0), L057_VerticalRatchetGuard.DEFAULT_AUTHORITY, Transition.STAGE_ENTRY)
            .allowedEvent(),
        "高台锚点应放行");
    check(
        dropGuard
            .observe(50L, new Vec(15.0, 230.0, 0.0), L057_VerticalRatchetGuard.DEFAULT_AUTHORITY, Transition.NONE)
            .allowedEvent(),
        "合法下台阶 -20cm 应 0 误杀");
    double y0 = 230.0;
    for (int step = 1; step <= 13; step++) {
      double tf = step * 0.05;
      double y = Math.max(0.0, y0 - 0.5 * g * tf * tf);
      Signal sig =
          dropGuard.observe(
              50L + step * 50L,
              new Vec(15.0 + step * 10.0, y, 0.0),
              L057_VerticalRatchetGuard.DEFAULT_AUTHORITY,
              Transition.NONE);
      check(sig.allowedEvent(), "230cm 高台自由落体 step=" + step + " 应 0 误杀");
    }
  }

  private static void testDeterministicFuzzAdversarialSuite() {
    SplittableRandom rng = new SplittableRandom(0x5700_2026L);
    for (int round = 0; round < 60; round++) {
      L057_VerticalRatchetGuard guard = freshGuardAtOrigin();
      int mode = round % 3;
      if (mode == 0) {
        double badY = -600.0 - rng.nextDouble(9500.0);
        Signal sig =
            guard.observe(
                1L + rng.nextInt(50),
                new Vec(rng.nextDouble(20.0), badY, rng.nextDouble(20.0)),
                L057_VerticalRatchetGuard.DEFAULT_AUTHORITY,
                Transition.NONE);
        check(!sig.allowedEvent() && sig.kind() == Kind.GEOMETRY, "Fuzz 遁地 round=" + round);
      } else if (mode == 1) {
        double dy = 0.02 + rng.nextDouble(0.08);
        boolean caught = false;
        for (int s = 1; s <= 500; s++) {
          Signal sig =
              guard.observe(
                  s * 50L,
                  new Vec(0.0, s * dy, 0.0),
                  L057_VerticalRatchetGuard.DEFAULT_AUTHORITY,
                  Transition.NONE);
          if (!sig.allowedEvent()) {
            check(sig.kind() == Kind.FLIGHT, "Fuzz 微步悬浮 round=" + round);
            caught = true;
            break;
          }
        }
        check(caught, "Fuzz 微步悬浮必检出 round=" + round);
      } else {
        double x = 0.0;
        double y = 0.0;
        long t = 0L;
        boolean caught = false;
        for (int pair = 1; pair <= 50; pair++) {
          double stepY = 1.2 + rng.nextDouble(0.8);
          x += stepY * 2.5;
          y += stepY;
          t += 50L;
          Signal s1 =
              guard.observe(
                  t, new Vec(x, y, 0.0), L057_VerticalRatchetGuard.DEFAULT_AUTHORITY, Transition.NONE);
          if (!s1.allowedEvent()) {
            caught = true;
            break;
          }
          x += 5.0;
          t += 50L;
          Signal s2 =
              guard.observe(
                  t, new Vec(x, y, 0.0), L057_VerticalRatchetGuard.DEFAULT_AUTHORITY, Transition.NONE);
          if (!s2.allowedEvent()) {
            caught = true;
            break;
          }
        }
        check(caught, "Fuzz 随机交替平步棘轮必检出 round=" + round);
      }
    }
  }

  private static void testBaselineVulnReproAndWiringHelpers() {
    // 验证未接线前基线 MovementConsistencyValidator.height() 放行 1ms 瞬降 -9999
    var world = new org.jfzr.physics.ServerPhysicsWorld(false, java.util.List.of(), java.util.List.of(), false, ignored -> {});
    var bounds =
        new org.jfzr.fairplay.MovementConsistencyValidator.Bounds(
            new Vec(-100_000.0, -10_000.0, -100_000.0), new Vec(100_000.0, 10_000.0, 100_000.0));
    var legacy = new org.jfzr.fairplay.MovementConsistencyValidator(world, bounds);
    check(
        legacy
            .observe(0L, 0L, Vec.ZERO, 0.0, L057_VerticalRatchetGuard.DEFAULT_AUTHORITY, Transition.STAGE_ENTRY)
            .allowedEvent(),
        "基线锚点初始化");
    Signal legacyDrop =
        legacy.observe(
            1L,
            1L,
            new Vec(0.0, -9999.0, 0.0),
            0.0,
            L057_VerticalRatchetGuard.DEFAULT_AUTHORITY,
            Transition.NONE);
    check(legacyDrop.allowedEvent(), "复现基线缺陷：MovementConsistencyValidator 放行 1ms -9999 遁地");

    // 验证次日 1 行接线静态辅助方法 updateGroundedState 封堵 +0.05 悬浮与平步清零
    var s0 = new L057_VerticalRatchetGuard.GroundState(0.0, 0.0, 0.0);
    var hoverState =
        L057_VerticalRatchetGuard.updateGroundedState(
            s0, Vec.ZERO, new Vec(0.0, 0.05, 0.0), 0.0, false, 6.0);
    check(hoverState.lastGroundedY() == 0.0, "updateGroundedState 禁止 +0.05 原地悬浮抬升 lastGroundedY");

    var climbed =
        L057_VerticalRatchetGuard.updateGroundedState(
            s0, Vec.ZERO, new Vec(5.0, 2.0, 0.0), 0.0, false, 6.0);
    check(climbed.continuousSlopeGainY() == 2.0, "合法单步上坡记录 continuousSlopeGainY=2.0");
    var afterFlat =
        L057_VerticalRatchetGuard.updateGroundedState(
            climbed, new Vec(5.0, 2.0, 0.0), new Vec(10.0, 2.0, 0.0), 2.0, false, 6.0);
    check(afterFlat.continuousSlopeGainY() == 2.0, "单个 stepDy=0 平步包禁止清零 continuousSlopeGainY");

    // 验证高空缓降 (-0.01/tick) 无法绕过滞空超时检测
    L057_VerticalRatchetGuard slowFall = freshGuardAtOrigin();
    boolean slowFallCaught = false;
    for (int step = 1; step <= 80; step++) {
      double y = 100.0 - step * 0.01;
      Signal sig =
          slowFall.observe(
              step * 50L, new Vec(0.0, y, 0.0), L057_VerticalRatchetGuard.DEFAULT_AUTHORITY, Transition.NONE);
      if (!sig.allowedEvent()) {
        check(sig.kind() == Kind.FLIGHT, "高空缓降超时应返回 FLIGHT");
        slowFallCaught = true;
        break;
      }
    }
    check(slowFallCaught, "高空缓降绕过必须 100% 检出");
  }

  public static void main(String[] args) {
    testBaselineVulnReproAndWiringHelpers();
    testInstantMinus9999UndergroundDrop();
    testAlternatingPlus2FlatStepRatchetToY80();
    testInPlacePlus005HoverToY20();
    testDashAndKnockbackTimeoutHoverDetection();
    testLegitimateVanillaJumpZeroFalsePositives();
    testLegitimateContinuousUphillAndStairsZeroFalsePositives();
    testLegitimateKnockbackLaunchAndFreeFallZeroFalsePositives();
    testDeterministicFuzzAdversarialSuite();
    System.out.println("L057_VerticalBypassFuzzTest PASS (" + assertions + " assertions)");
  }
}
