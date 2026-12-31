/* 【模块职责】定义 L022 确定性天象历彩蛋枚举，描述昼夜门控属性与环境光色温微调参数。
 * 【上游入口与下游输出】由 L022CelestialAlmanacEngine 判定输出，供 L022ClampedAtmosphere 与平滑混合器消费。
 * 【线程模型与不变量】不可变枚举常量，无可变状态；nightOnly=true 的天象仅允许在太阳仰角 <= -6.0° 生效。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增天象时明确 nightOnly 与色温系数，修改后运行 L022CelestialAlmanacTest。
 */

package org.jfzr.expansion.l022;

public enum CelestialEvent {
  NONE(false, 1.00, 1.00, 1.00, 0.00),
  SPRING_EQUINOX(false, 1.05, 1.02, 0.98, 0.00),
  SUMMER_SOLSTICE(false, 1.08, 1.04, 0.94, -0.02),
  AUTUMN_EQUINOX(false, 1.06, 0.98, 0.90, 0.00),
  WINTER_SOLSTICE_AURORA(true, 0.82, 1.18, 1.14, 0.02),
  FULL_MOON(true, 0.96, 1.02, 1.10, 0.00),
  BLOOD_MOON(true, 1.18, 0.72, 0.70, 0.00),
  METEOR_SHOWER(true, 0.95, 1.00, 1.12, 0.00),
  ANNIVERSARY_STARFALL(true, 1.10, 1.02, 1.12, 0.00);

  private final boolean nightOnly;
  private final double tintScaleR;
  private final double tintScaleG;
  private final double tintScaleB;
  private final double wetnessOffset;

  CelestialEvent(
      boolean nightOnly,
      double tintScaleR,
      double tintScaleG,
      double tintScaleB,
      double wetnessOffset) {
    this.nightOnly = nightOnly;
    this.tintScaleR = tintScaleR;
    this.tintScaleG = tintScaleG;
    this.tintScaleB = tintScaleB;
    this.wetnessOffset = wetnessOffset;
  }

  public boolean isNightOnly() {
    return nightOnly;
  }

  public double tintScaleR() {
    return tintScaleR;
  }

  public double tintScaleG() {
    return tintScaleG;
  }

  public double tintScaleB() {
    return tintScaleB;
  }

  public double wetnessOffset() {
    return wetnessOffset;
  }

  public static CelestialEvent fromId(int id) {
    CelestialEvent[] all = values();
    if (id < 0 || id >= all.length) {
      return NONE;
    }
    return all[id];
  }

  public static CelestialEvent fromLegacy(L022CelestialEvent legacy) {
    return legacy == null ? NONE : legacy.toCanonical();
  }

  public L022CelestialEvent toLegacy() {
    return L022CelestialEvent.fromCanonical(this);
  }
}
