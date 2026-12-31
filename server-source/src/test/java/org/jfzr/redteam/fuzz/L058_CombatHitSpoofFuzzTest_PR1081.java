package org.jfzr.redteam.fuzz;

import java.util.Random;
import org.jfzr.combat.EncounterGeometry;
import org.jfzr.redteam.guards.L058_EncounterGeometry3DGuard;

/**
 * L058（VULN-6）三维几何位移信用与背击高度差 Fuzz/回归验证套件。
 */
public final class L058_CombatHitSpoofFuzzTest_PR1081 {
  private static int checks;

  private L058_CombatHitSpoofFuzzTest_PR1081() {}

  private static void check(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
  }

  private static void verifyVerticalTeleportBlockedIn1Ms() {
    // 复现 EncounterGeometry.advancePose 信用累计：初始 100，1ms 增加 1.2，上限 600
    double initialCredit = 100.0;
    long dtNanos = 1_000_000L;
    double creditAfter1Ms = Math.min(600.0, initialCredit + Math.max(0L, dtNanos) * 1e-9 * 1200.0);

    double upTravel = L058_EncounterGeometry3DGuard.compute3DTravel(0.0, 50000.0, 0.0);
    check(Math.abs(upTravel - 50000.0) < 1e-9, "纯纵向 y=50000 必须计入三维位移距离");
    check(
        !L058_EncounterGeometry3DGuard.canAfford3DTravel(creditAfter1Ms, 0.0, 50000.0, 0.0),
        "1ms 内 y=50000 纵向瞬移必须被拦截");
    check(
        !L058_EncounterGeometry3DGuard.canAfford3DTravel(creditAfter1Ms, 0.0, -50000.0, 0.0),
        "1ms 内 y=-50000 向下瞬移必须被拦截");
    check(
        L058_EncounterGeometry3DGuard.canAfford3DTravel(creditAfter1Ms, 30.0, 80.0, 40.0),
        "1ms 信用额度内的合法三维小幅位移应放行");
  }

  private static void verifyExtremeVerticalBackAttackRejected() {
    EncounterGeometry.Pose attacker = new EncounterGeometry.Pose(-50.0, 0.0, 1.0, 0.0);
    EncounterGeometry.Pose defender = new EncounterGeometry.Pose(0.0, 0.0, 1.0, 0.0);

    check(EncounterGeometry.behind(attacker, defender), "基准 XZ 平面几何应满足背击");
    check(
        !L058_EncounterGeometry3DGuard.isWithinVerticalBackWindow(50000.0, 0.0, 250.0),
        "50000 高度差必须拒绝背击窗口");
    check(
        !L058_EncounterGeometry3DGuard.isWithinVerticalBackWindow(0.0, 50000.0),
        "反向 50000 高度差必须拒绝默认背击窗口");
    check(
        !L058_EncounterGeometry3DGuard.isBehind3D(attacker, 50000.0, defender, 0.0, 250.0),
        "50000 高度差下三维背击判定必须拒绝");
    check(
        !L058_EncounterGeometry3DGuard.isBehind3D(attacker, 0.0, defender, 50000.0),
        "防御者高出 50000 时三维背击判定必须拒绝");
  }

  private static void verifyPoseCancellationAndBoundsRejected() {
    // 复现旧逻辑 Double.isFinite(x + z + dx + dz) 正负相消缺陷
    check(Double.isFinite(1e308 + (-1e308) + 1.0 + 0.0), "基准验证：1e308 + (-1e308) 求和相消为有限值");
    check(
        !L058_EncounterGeometry3DGuard.isValidPose(1e308, 0.0, -1e308, 1.0, 0.0),
        "Pose(1e308, -1e308, 1, 0) 正负相消必须拒绝");
    check(
        !L058_EncounterGeometry3DGuard.isValidPose(1e308, -1e308, 1.0, 0.0),
        "二维重载 Pose(1e308, -1e308, 1, 0) 必须拒绝");
    check(
        !L058_EncounterGeometry3DGuard.isValidPose(1e308, 0.0, 0.0, 1.0, 0.0),
        "单轴 1e308 极大有限坐标必须拒绝");
    check(
        !L058_EncounterGeometry3DGuard.isValidPose(0.0, 0.0, 0.0, 1e308, -1e308),
        "朝向向量溢出 1e308 必须拒绝");
    check(!L058_EncounterGeometry3DGuard.isValidPose(0.0, 0.0, 0.0, 0.0, 0.0), "零朝向必须拒绝");
    check(
        !L058_EncounterGeometry3DGuard.isValidPose(0.0, 0.0, 0.0, 0.005, 0.005),
        "朝向模长小于等于 0.01 必须拒绝");
    check(
        !L058_EncounterGeometry3DGuard.isWithinVerticalBackWindow(1e308, -1e308, 250.0),
        "高度差溢出 1e308 - (-1e308) 必须拒绝");
    check(
        !L058_EncounterGeometry3DGuard.isWithinVerticalBackWindow(10.0, 10.0, -1.0),
        "负容差 maxDeltaY 必须拒绝");
    check(
        Double.isInfinite(
            L058_EncounterGeometry3DGuard.compute3DTravel(
                Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE)),
        "三维位移溢出必须返回正无穷");
    check(
        !L058_EncounterGeometry3DGuard.canAfford3DTravel(600.0, 1e308, 1e308, 1e308),
        "极大有限三维位移必须超出信用被拒绝");
  }

  private static void verifyNonFiniteInputsRejected() {
    double[] nonFinite = {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY};
    for (double bad : nonFinite) {
      check(!L058_EncounterGeometry3DGuard.isValidPose(bad, 0.0, 0.0, 1.0, 0.0), "x 非有限拒绝");
      check(!L058_EncounterGeometry3DGuard.isValidPose(0.0, bad, 0.0, 1.0, 0.0), "y 非有限拒绝");
      check(!L058_EncounterGeometry3DGuard.isValidPose(0.0, 0.0, bad, 1.0, 0.0), "z 非有限拒绝");
      check(!L058_EncounterGeometry3DGuard.isValidPose(0.0, 0.0, 0.0, bad, 1.0), "dx 非有限拒绝");
      check(!L058_EncounterGeometry3DGuard.isValidPose(0.0, 0.0, 0.0, 1.0, bad), "dz 非有限拒绝");
      check(
          Double.isInfinite(L058_EncounterGeometry3DGuard.compute3DTravel(bad, 0.0, 0.0)),
          "compute3DTravel 非有限 dx 返回正无穷");
      check(
          Double.isInfinite(L058_EncounterGeometry3DGuard.compute3DTravel(0.0, bad, 0.0)),
          "compute3DTravel 非有限 dy 返回正无穷");
      check(
          !L058_EncounterGeometry3DGuard.isWithinVerticalBackWindow(bad, 0.0, 250.0),
          "attackerY 非有限拒绝");
      check(
          !L058_EncounterGeometry3DGuard.isWithinVerticalBackWindow(0.0, bad, 250.0),
          "defenderY 非有限拒绝");
      check(
          !L058_EncounterGeometry3DGuard.isWithinVerticalBackWindow(0.0, 0.0, bad),
          "maxDeltaY 非有限拒绝");
    }
  }

  private static void verifyNormalLaunchComboBackAttackAllowed() {
    EncounterGeometry.Pose attacker = new EncounterGeometry.Pose(-80.0, 0.0, 1.0, 0.0);
    EncounterGeometry.Pose defender = new EncounterGeometry.Pose(0.0, 0.0, 1.0, 0.0);

    check(
        L058_EncounterGeometry3DGuard.isWithinVerticalBackWindow(120.0, 0.0, 250.0),
        "正常挑飞高度差 dy=120 应放行");
    check(
        L058_EncounterGeometry3DGuard.isBehind3D(attacker, 120.0, defender, 0.0),
        "正常挑飞高度差 dy=120 合法背击应放行");
    check(
        L058_EncounterGeometry3DGuard.isBehind3D(attacker, 0.0, defender, 120.0),
        "高低台/浮空受击 dy=120 合法背击应放行");
    check(
        L058_EncounterGeometry3DGuard.isBehind3D(attacker, 250.0, defender, 0.0, 250.0),
        "精确边界 dy=250.0 应放行");
    check(
        !L058_EncounterGeometry3DGuard.isBehind3D(attacker, 250.01, defender, 0.0, 250.0),
        "超过边界 dy=250.01 应拒绝");
  }

  private static void runDeterministicFuzz() {
    Random rng = new Random(0x58L);
    double[] poison = {
      Double.NaN,
      Double.POSITIVE_INFINITY,
      Double.NEGATIVE_INFINITY,
      Double.MAX_VALUE,
      -Double.MAX_VALUE,
      1e308,
      -1e308
    };

    for (int i = 0; i < 2000; i++) {
      double dx = (rng.nextDouble() - 0.5) * 200.0;
      double dy = (rng.nextDouble() - 0.5) * 400.0;
      double dz = (rng.nextDouble() - 0.5) * 200.0;
      double travel = L058_EncounterGeometry3DGuard.compute3DTravel(dx, dy, dz);
      double planar = Math.hypot(dx, dz);
      check(Double.isFinite(travel) && travel + 1e-9 >= planar, "三维位移不得小于平面位移");
      check(travel + 1e-9 >= Math.abs(dy), "三维位移不得小于垂直位移绝对值");

      double attackerY = (rng.nextDouble() - 0.5) * 1000.0;
      double defenderY = (rng.nextDouble() - 0.5) * 1000.0;
      double maxDelta = rng.nextDouble() * 300.0;
      boolean expectedWindow = Math.abs(attackerY - defenderY) <= maxDelta;
      check(
          L058_EncounterGeometry3DGuard.isWithinVerticalBackWindow(attackerY, defenderY, maxDelta)
              == expectedWindow,
          "随机有限高度差判定必须与精确公式一致");

      double bad = poison[i % poison.length];
      check(
          !L058_EncounterGeometry3DGuard.isValidPose(bad, 0.0, -bad, 1.0, 0.0),
          "极端浮点对称相消必须始终拒绝");
    }
  }

  public static void main(String[] args) {
    verifyVerticalTeleportBlockedIn1Ms();
    verifyExtremeVerticalBackAttackRejected();
    verifyPoseCancellationAndBoundsRejected();
    verifyNonFiniteInputsRejected();
    verifyNormalLaunchComboBackAttackAllowed();
    runDeterministicFuzz();
    System.out.println("L058_CombatHitSpoofFuzzTest PASSED (" + checks + " checks)");
  }
}
