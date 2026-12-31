// 【模块职责】提供三维位姿逐分量有限性校验、三维位移信用核算与背击垂直高度差上限判定，封堵纵向瞬移与异常高度背击。
// 【上游入口与下游输出】供 EncounterGeometry 与 HitFeedbackValidator 接线调用；输出布尔准入结果或三维位移消耗值，不修改房间状态。
// 【线程模型与不变量】无状态纯函数工具类，线程安全；所有非有限值、超大坐标溢出与负容差均按 fail-closed 拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整默认高度差或坐标上限后，运行 L058_CombatHitSpoofFuzzTest 验证挑飞放行与瞬移拦截。

package org.jfzr.redteam.guards;

import org.jfzr.combat.EncounterGeometry;

/**
 * L058（VULN-6）零冲突防御胶囊：补齐三维位姿合法性、三维位移距离与背击垂直高度差窗口校验。
 */
public final class L058_EncounterGeometry3DGuard {
  /** 朝向向量最小有效模长，与 EncounterGeometry.Pose.valid() 保持一致。 */
  public static final double MIN_FACING_NORM = 0.01;

  /** 默认背击垂直高度差上限（覆盖正常高低台地形与挑飞连招浮空高度）。 */
  public static final double DEFAULT_MAX_VERTICAL_BACK_DELTA = 250.0;

  /** 合法世界坐标绝对值安全上限，防止 1e308 级极大有限浮点在差值或范数计算时溢出/相消。 */
  public static final double MAX_ABS_COORDINATE = 1.0e9;

  private L058_EncounterGeometry3DGuard() {}

  /**
   * 校验三维位姿（含位置与水平朝向）的逐分量有限性、坐标防相消上界及朝向非零模长。
   */
  public static boolean isValidPose(double x, double y, double z, double dx, double dz) {
    if (!Double.isFinite(x)
        || !Double.isFinite(y)
        || !Double.isFinite(z)
        || !Double.isFinite(dx)
        || !Double.isFinite(dz)) {
      return false;
    }
    if (Math.abs(x) > MAX_ABS_COORDINATE
        || Math.abs(y) > MAX_ABS_COORDINATE
        || Math.abs(z) > MAX_ABS_COORDINATE) {
      return false;
    }
    double l1Sum = Math.abs(x) + Math.abs(y) + Math.abs(z) + Math.abs(dx) + Math.abs(dz);
    if (!Double.isFinite(l1Sum)) {
      return false;
    }
    double facing = Math.hypot(dx, dz);
    return Double.isFinite(facing) && facing > MIN_FACING_NORM;
  }

  /**
   * 校验二维平面位姿（供 EncounterGeometry.Pose.valid() 接线替代求和相消写法）。
   */
  public static boolean isValidPose(double x, double z, double dx, double dz) {
    return isValidPose(x, 0.0, z, dx, dz);
  }

  /**
   * 计算包含垂直位移在内的三维欧氏位移长度；任意分量非有限或结果溢出时返回正无穷（fail-closed）。
   */
  public static double compute3DTravel(double dx, double dy, double dz) {
    if (!Double.isFinite(dx) || !Double.isFinite(dy) || !Double.isFinite(dz)) {
      return Double.POSITIVE_INFINITY;
    }
    double planar = Math.hypot(dx, dz);
    if (!Double.isFinite(planar)) {
      return Double.POSITIVE_INFINITY;
    }
    double total = Math.hypot(planar, dy);
    if (!Double.isFinite(total)) {
      return Double.POSITIVE_INFINITY;
    }
    return total;
  }

  /**
   * 判断当前可用移动信用是否足以支付本次三维位移。
   */
  public static boolean canAfford3DTravel(
      double availableCredit, double dx, double dy, double dz) {
    if (!Double.isFinite(availableCredit) || availableCredit < 0.0) {
      return false;
    }
    double travel = compute3DTravel(dx, dy, dz);
    return Double.isFinite(travel) && travel <= availableCredit;
  }

  /**
   * 校验攻击者与防御者之间的垂直高度差是否位于背击允许窗口内。
   */
  public static boolean isWithinVerticalBackWindow(
      double attackerY, double defenderY, double maxDeltaY) {
    if (!Double.isFinite(attackerY)
        || !Double.isFinite(defenderY)
        || !Double.isFinite(maxDeltaY)
        || maxDeltaY < 0.0) {
      return false;
    }
    double deltaY = Math.abs(attackerY - defenderY);
    return Double.isFinite(deltaY) && deltaY <= maxDeltaY;
  }

  /**
   * 使用默认浮空容差 {@link #DEFAULT_MAX_VERTICAL_BACK_DELTA} 校验背击垂直高度差窗口。
   */
  public static boolean isWithinVerticalBackWindow(double attackerY, double defenderY) {
    return isWithinVerticalBackWindow(attackerY, defenderY, DEFAULT_MAX_VERTICAL_BACK_DELTA);
  }

  /**
   * 综合校验三维位姿合法性、背击垂直高度差窗口以及 XZ 平面背击几何条件。
   */
  public static boolean isBehind3D(
      EncounterGeometry.Pose attacker,
      double attackerY,
      EncounterGeometry.Pose defender,
      double defenderY,
      double maxDeltaY) {
    if (attacker == null || defender == null) {
      return false;
    }
    if (!isValidPose(attacker.x(), attackerY, attacker.z(), attacker.dx(), attacker.dz())
        || !isValidPose(defender.x(), defenderY, defender.z(), defender.dx(), defender.dz())) {
      return false;
    }
    if (!isWithinVerticalBackWindow(attackerY, defenderY, maxDeltaY)) {
      return false;
    }
    return EncounterGeometry.behind(attacker, defender);
  }

  /**
   * 使用默认浮空容差综合判定三维背击。
   */
  public static boolean isBehind3D(
      EncounterGeometry.Pose attacker,
      double attackerY,
      EncounterGeometry.Pose defender,
      double defenderY) {
    return isBehind3D(attacker, attackerY, defender, defenderY, DEFAULT_MAX_VERTICAL_BACK_DELTA);
  }
}
