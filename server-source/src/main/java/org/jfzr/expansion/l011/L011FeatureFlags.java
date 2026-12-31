// 【模块职责】收口 L011 灵魂系统全包唯一特性开关工具类，提供默认开启与运行期实时热回滚读取。
// 【上下游】被 L011Opcode0x4498Disambiguator、L011SoulCapacityPolicy、L011SoulForgeService 与 L011SoulPassiveBonusEngine 统一委托调用。
// 【线程模型与不变量】无状态实时读取 JVM 系统属性 jfzr.l011.soul.enabled（默认 true），绝不在类加载期缓存静态布尔值。
// 【验证入口】编译后运行 org.jfzr.expansion.L011SoulForgeAndAntiDupeTest 与 org.jfzr.expansion.L011SoulEquipResonanceAndCombatPowerTest。
package org.jfzr.expansion.l011;

/** Single source of truth for the live L011 soul expansion feature flag. */
public final class L011FeatureFlags {
  public static final String PROPERTY_SOUL_ENABLED = "jfzr.l011.soul.enabled";
  public static final boolean DEFAULT_SOUL_ENABLED = true;

  private L011FeatureFlags() {}

  public static boolean isSoulEnabled() {
    String raw = System.getProperty(PROPERTY_SOUL_ENABLED);
    if (raw == null || raw.isBlank()) {
      return DEFAULT_SOUL_ENABLED;
    }
    return Boolean.parseBoolean(raw.trim());
  }

  public static void setSoulEnabled(boolean enabled) {
    System.setProperty(PROPERTY_SOUL_ENABLED, Boolean.toString(enabled));
  }

  public static void resetSoulEnabled() {
    System.clearProperty(PROPERTY_SOUL_ENABLED);
  }
}
