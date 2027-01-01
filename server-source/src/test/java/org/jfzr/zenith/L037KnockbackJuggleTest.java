// 【模块职责】验证 KnockbackLaunchSolver 的浮空连击衰减、重力递增、速度/高度上限与受身保底机制。
// 【上游入口与下游输出】直接调用 KnockbackLaunchSolver.impact/applyAirHit/tick，断言 KB-04、KB-05 与正常连招手感。
// 【线程模型与不变量】单线程确定性物理回归测试，不依赖外部数据库或网络。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改衰减系数、高度或速度上限时同步核对 PhysicsAuthorityRegressionTest。

package org.jfzr.zenith;

import org.jfzr.physics.KnockbackLaunchSolver;
import org.jfzr.physics.KnockbackLaunchSolver.Exchange;
import org.jfzr.physics.KnockbackLaunchSolver.Motion;
import org.jfzr.physics.Vec;

public final class L037KnockbackJuggleTest {
  private static int assertions;

  private static void check(boolean valid, String label) {
    assertions++;
    if (!valid) {
      throw new AssertionError("断言失败: " + label);
    }
  }

  private static void close(double actual, double expected, double eps, String label) {
    check(
        Math.abs(actual - expected) <= eps,
        label + " (期望=" + expected + ", 实际=" + actual + ", 容差=" + eps + ")");
  }

  private static void testKb04HundredMicroKnockbacksLand() {
    Motion m = new Motion(Vec.ZERO, new Vec(2.0, 3.0, 0.0), 0.0, false);
    double maxY = m.position().y();
    double minY = m.position().y();
    boolean protectionTriggered = false;

    // 模拟每 0.1s 施加一次微挑空动量，持续 10 秒（100 次连击企图无限浮空锁死）
    Vec microMomentum = new Vec(15.0, 140.0, 0.0);
    for (int hit = 0; hit < 100; hit++) {
      m = KnockbackLaunchSolver.applyAirHit(m, microMomentum, 35.0, false, true);
      if (m.recoveryProtected()) {
        protectionTriggered = true;
      }
      for (int step = 0; step < 10; step++) {
        m = KnockbackLaunchSolver.tick(m, 0.01);
        maxY = Math.max(maxY, m.position().y());
        minY = Math.min(minY, m.position().y());
      }
    }

    check(protectionTriggered, "KB-04 百次高频微击退必须触发受身保底");
    check(m.recoveryProtected(), "KB-04 结束时仍应处于受身保底状态");
    check(maxY <= KnockbackLaunchSolver.MAX_AIR_HEIGHT + 1e-9, "KB-04 最大浮空高度必须 <= 6.0m，实际=" + maxY);
    check(minY <= 0.0, "KB-04 触发受身保底后必须强制下落落地 (minY <= 0.0)，实际=" + minY);
  }

  private static void testKb05ExtremeMomentumSpeedCap() {
    Vec hugeUp = new Vec(0.0, 1e6, 0.0);
    Exchange exUp = KnockbackLaunchSolver.impact(hugeUp, 1.0, false, true);
    close(exUp.deltaVelocity().length(), KnockbackLaunchSolver.MAX_LAUNCH_SPEED, 1e-7, "KB-05 单轴 1e6 动量速度上限");
    close(exUp.deltaVelocity().y(), KnockbackLaunchSolver.MAX_LAUNCH_SPEED, 1e-7, "KB-05 单轴 1e6 方向保持");
    close(
        exUp.deltaVelocity().scale(1.0).add(exUp.absorbed()).minus(hugeUp).length(),
        0.0,
        1e-6,
        "KB-05 钳制后动量守恒");

    Vec hugeDiag = new Vec(6e5, 8e5, -1e6);
    Exchange exDiag = KnockbackLaunchSolver.impact(hugeDiag, 2.5, true, true);
    check(
        exDiag.deltaVelocity().length() <= KnockbackLaunchSolver.MAX_LAUNCH_SPEED + 1e-9,
        "KB-05 三轴极大动量速度模长必须 <= 100.0 m/s");
    close(
        exDiag.deltaVelocity().scale(2.5).add(exDiag.absorbed()).minus(hugeDiag).length(),
        0.0,
        1e-5,
        "KB-05 三轴钳制后动量守恒");

    // 零向量防除零
    Exchange exZero = KnockbackLaunchSolver.impact(Vec.ZERO, 10.0, false, false);
    close(exZero.deltaVelocity().length(), 0.0, 1e-9, "零动量速度增量应为 0");
    close(exZero.absorbed().length(), 0.0, 1e-9, "零动量吸收量应为 0");

    // 合法边界：mass=1, momentum=(35,70,-20) 模长 80.78 < 100.0 不被误钳制
    Vec legal = new Vec(35.0, 70.0, -20.0);
    Exchange exLegal = KnockbackLaunchSolver.impact(legal, 1.0, true, true);
    close(exLegal.deltaVelocity().minus(legal).length(), 0.0, 1e-9, "合法 80.78 m/s 击飞不应被误钳制");
  }

  private static void testHeightCapTriggersRecoveryProtection() {
    // 即使单次高速上抛也不可突破 MAX_AIR_HEIGHT (6.0m)
    Motion m = new Motion(Vec.ZERO, new Vec(0.0, 80.0, 0.0), 0.0, false);
    double maxY = 0.0;
    boolean hitProtection = false;
    for (int i = 0; i < 200; i++) {
      m = KnockbackLaunchSolver.tick(m, 0.01);
      maxY = Math.max(maxY, m.position().y());
      if (m.recoveryProtected()) {
        hitProtection = true;
      }
    }

    check(maxY <= KnockbackLaunchSolver.MAX_AIR_HEIGHT + 1e-9, "高速单次挑空最大高度必须 <= 6.0m，实际=" + maxY);
    check(hitProtection, "触及高度上限后必须触发受身保底");
    check(m.position().y() <= 0.0, "触顶受身保底后应强制下落至地面");
  }

  private static void testFirstLaunchAndThreeHitComboFeel() {
    // 1. 首次挑空曲线与 0.036s 顶点滞空手感与原版完全一致
    Motion first = new Motion(Vec.ZERO, new Vec(6.0, 3.0, 0.0), 0.0, false);
    check(first.juggleCount() == 0 && !first.recoveryProtected(), "4参构造默认 juggleCount=0 且未触发受身保护");
    double apexHoldRecorded = 0.0;
    for (int i = 0; i < 30; i++) {
      first = KnockbackLaunchSolver.tick(first, 0.01);
      if (first.apexReached() && apexHoldRecorded == 0.0) {
        apexHoldRecorded = first.hold();
      }
    }
    check(apexHoldRecorded > 0.025 && apexHoldRecorded <= 0.036, "首次挑空顶点滞空应保持原版 0.036s 窗口");

    // 2. 正常 3 段空中连击：每次上抛速度按 0.75^juggleCount 衰减、顶点滞空递减、未触发受身保底
    Motion combo = new Motion(new Vec(0.0, 1.0, 0.0), new Vec(0.0, 0.0, 0.0), 0.0, true);
    Vec hitMomentum = new Vec(0.0, 160.0, 0.0); // mass=40 => dv.y = 4.0
    double[] launchVy = new double[3];
    double[] apexHolds = new double[3];

    for (int seg = 0; seg < 3; seg++) {
      combo = KnockbackLaunchSolver.applyAirHit(combo, hitMomentum, 40.0, false, true);
      check(combo.juggleCount() == seg + 1, "第 " + (seg + 1) + " 段连击 juggleCount 递增");
      check(!combo.recoveryProtected(), "3 段正常连击不应误触发受身保底");
      launchVy[seg] = combo.velocity().y();
      double expectedVy = 4.0 * Math.pow(KnockbackLaunchSolver.JUGGLE_DECAY_BASE, seg + 1);
      close(launchVy[seg], expectedVy, 1e-9, "第 " + (seg + 1) + " 段挑空衰减系数 0.75^n");

      // 推进至顶点记录滞空时间
      double holdAtApex = 0.0;
      for (int step = 0; step < 50; step++) {
        combo = KnockbackLaunchSolver.tick(combo, 0.01);
        if (combo.apexReached()) {
          holdAtApex = combo.hold();
          break;
        }
      }
      apexHolds[seg] = holdAtApex;
    }

    check(launchVy[0] > launchVy[1] && launchVy[1] > launchVy[2], "3 段连击上抛速度严格递减");
    check(apexHolds[0] > apexHolds[1] && apexHolds[1] > apexHolds[2], "3 段连击顶点滞空时间严格递减");
  }

  private static void testFallGravityScalingAndBounds() {
    // 验证下落重力随 juggleCount 递增：juggleCount=3 下落快于 juggleCount=0
    Motion fall0 = new Motion(new Vec(0.0, 3.0, 0.0), Vec.ZERO, 0.0, true, 0, false);
    Motion fall3 = new Motion(new Vec(0.0, 3.0, 0.0), Vec.ZERO, 0.0, true, 3, false);
    for (int i = 0; i < 10; i++) {
      fall0 = KnockbackLaunchSolver.tick(fall0, 0.01);
      fall3 = KnockbackLaunchSolver.tick(fall3, 0.01);
    }
    check(fall3.velocity().y() < fall0.velocity().y(), "juggleCount 越高下落速度越快（重力递增）");
    check(fall3.position().y() < fall0.position().y(), "juggleCount 越高相同时间内下落距离更大");

    boolean rejectedNegativeJuggle = false;
    try {
      new Motion(Vec.ZERO, Vec.ZERO, 0.0, false, -1, false);
    } catch (IllegalArgumentException expected) {
      rejectedNegativeJuggle = true;
    }
    check(rejectedNegativeJuggle, "负数 juggleCount 必须被拒绝");
  }

  private static void testExtremeCubeOverflowAndSmallMassClamping() {
    double expectedAxis = KnockbackLaunchSolver.MAX_LAUNCH_SPEED / Math.sqrt(3.0);
    Vec cube15 = new Vec(1.5e308, 1.5e308, 1.5e308);
    Vec cubeMax = new Vec(Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE);

    for (Vec cube : new Vec[] {cube15, cubeMax}) {
      for (double mass : new double[] {1.0, 2e306}) {
        Exchange ex = KnockbackLaunchSolver.impact(cube, mass, false, true);
        close(ex.deltaVelocity().length(), KnockbackLaunchSolver.MAX_LAUNCH_SPEED, 1e-9, "极值立方动量速度严格上限");
        close(ex.deltaVelocity().x(), expectedAxis, 1e-9, "极值立方动量等轴 x 分量");
        close(ex.deltaVelocity().y(), expectedAxis, 1e-9, "极值立方动量等轴 y 分量");
        close(ex.deltaVelocity().z(), expectedAxis, 1e-9, "极值立方动量等轴 z 分量");
        check(Double.isFinite(ex.absorbed().length()), "极值立方动量吸收量必须有限");
      }
    }

    Exchange smallMass = KnockbackLaunchSolver.impact(new Vec(50.0, 0.0, 0.0), 0.25, false, true);
    close(smallMass.deltaVelocity().x(), 100.0, 1e-9, "小质量超限速度精确钳制为 100");
    close(smallMass.deltaVelocity().length(), 100.0, 1e-9, "小质量超限模长为 100");
    close(smallMass.absorbed().x(), 25.0, 1e-9, "小质量超限动量守恒吸收量");

    Motion extremeStart = new Motion(new Vec(0.0, 1.0, 0.0), cube15, 0.0, false);
    Motion downHit = KnockbackLaunchSolver.applyAirHit(extremeStart, new Vec(0.0, -10.0, 0.0), 1.0, false, true);
    check(
        downHit.velocity().length() <= KnockbackLaunchSolver.MAX_LAUNCH_SPEED + 1e-9,
        "applyAirHit 极端初速下压分支必须 <= 100.0 m/s，实际=" + downHit.velocity().length());

    Motion upHit = KnockbackLaunchSolver.applyAirHit(extremeStart, new Vec(0.0, 10.0, 0.0), 1.0, false, true);
    check(
        upHit.velocity().length() <= KnockbackLaunchSolver.MAX_LAUNCH_SPEED + 1e-9,
        "applyAirHit 极端初速挑空分支必须 <= 100.0 m/s，实际=" + upHit.velocity().length());
  }

  public static void main(String[] args) {
    testKb04HundredMicroKnockbacksLand();
    testKb05ExtremeMomentumSpeedCap();
    testExtremeCubeOverflowAndSmallMassClamping();
    testHeightCapTriggersRecoveryProtection();
    testFirstLaunchAndThreeHitComboFeel();
    testFallGravityScalingAndBounds();
    System.out.println("L037KnockbackJuggleTest PASS assertions=" + assertions);
  }
}
