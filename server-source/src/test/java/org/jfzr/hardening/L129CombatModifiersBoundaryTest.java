// 【模块职责】验证 CombatModifiers 四参永久哨兵、确定性浮点累加顺序、空集合下界钳制与 putPermanent 前置校验不变量。
// 【上游入口与下游输出】离线直接驱动 org.jfzr.combat.CombatModifiers 公开方法，无外部网络或数据库依赖。
// 【线程模型与不变量】单线程确定性断言：永久哨兵跨负/极值时间戳不驱逐，合法空集合零拷贝，非法写入零副作用。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 CombatModifiers 后编译并运行本类及 L129CombatModifiersExpiryCapTest、CombatModifiersZenithBoundaryRegression。

package org.jfzr.hardening;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.Map;
import org.jfzr.combat.CombatModifiers;

/**
 * Adversarial boundary regression tests for CombatModifiers L129 invariants.
 */
public final class L129CombatModifiersBoundaryTest {
  private static final double MIN_RATE_FLOOR = -0.99;

  public static void main(String[] args) throws Exception {
    testFourArgPutPermanentSentinelAcrossExtremeTimestamps();
    testDeterministicInsertionOrderAcrossDistinctKeyNames();
    testEmptyEffectsZeroCopyAndRateFloorClamping();
    testPutPermanentInvalidInputHasNoClockOrPruneSideEffects();
    System.out.println("L129_COMBAT_MODIFIERS_BOUNDARY_TEST OK");
  }

  private static void testFourArgPutPermanentSentinelAcrossExtremeTimestamps() {
    var mods = new CombatModifiers();
    var base = Map.of("AttackPower", 1000.0);

    mods.put("perm_4arg", Map.of("AttackPower", 250.0), Long.MAX_VALUE, -1000L);
    check(
        mods.apply(base, -1000L).get("AttackPower") == 1250.0,
        "4-arg Long.MAX_VALUE sentinel must persist at now=-1000L");
    check(
        mods.apply(base, -500L).get("AttackPower") == 1250.0,
        "4-arg Long.MAX_VALUE sentinel must persist at negative now=-500L");
    check(
        mods.apply(base, Long.MIN_VALUE).get("AttackPower") == 1250.0,
        "4-arg Long.MAX_VALUE sentinel must persist at now=Long.MIN_VALUE");
    check(
        mods.apply(base, 0L).get("AttackPower") == 1250.0,
        "4-arg Long.MAX_VALUE sentinel must persist at now=0L");
    check(
        mods.apply(base, Long.MAX_VALUE).get("AttackPower") == 1250.0,
        "4-arg Long.MAX_VALUE sentinel must persist at now=Long.MAX_VALUE");

    // A regular timed entry alongside the 4-arg sentinel must still expire normally.
    mods.put("timed_alongside", Map.of("AttackPower", 100.0), 500L, 100L);
    check(
        mods.apply(base, 499L).get("AttackPower") == 1350.0,
        "timed entry active before deadline alongside 4-arg sentinel");
    check(
        mods.apply(base, 500L).get("AttackPower") == 1250.0,
        "timed entry expires at deadline while 4-arg sentinel remains");
  }

  private static void testDeterministicInsertionOrderAcrossDistinctKeyNames() {
    var base = Map.of("AttackPower", 0.0);
    String[][] keyTriples = {
      {"src_a", "src_b", "src_c"},
      {"zzz_99", "aaa_01", "mmm_50"},
      {"alpha_x", "beta_y", "gamma_z"},
      {"k1", "k2", "k3"},
      {"buff_omega", "buff_delta", "buff_sigma"},
      {"x_hash_1", "y_hash_2", "z_hash_3"}
    };

    for (String[] keys : keyTriples) {
      // Order 1: (1e16 + 1.0) + (-1e16) == 0.0
      var modsZero = new CombatModifiers();
      modsZero.putPermanent(keys[0], Map.of("AttackPower", 1e16));
      modsZero.putPermanent(keys[1], Map.of("AttackPower", 1.0));
      modsZero.putPermanent(keys[2], Map.of("AttackPower", -1e16));
      double zeroResult = modsZero.apply(base, 0L).get("AttackPower");
      check(
          zeroResult == 0.0,
          "insertion order (1e16, 1.0, -1e16) must yield 0.0 for keys "
              + String.join(",", keys)
              + ", got "
              + zeroResult);

      // Order 2: (1e16 + (-1e16)) + 1.0 == 1.0
      var modsOne = new CombatModifiers();
      modsOne.putPermanent(keys[0], Map.of("AttackPower", 1e16));
      modsOne.putPermanent(keys[1], Map.of("AttackPower", -1e16));
      modsOne.putPermanent(keys[2], Map.of("AttackPower", 1.0));
      double oneResult = modsOne.apply(base, 0L).get("AttackPower");
      check(
          oneResult == 1.0,
          "insertion order (1e16, -1e16, 1.0) must yield 1.0 for keys "
              + String.join(",", keys)
              + ", got "
              + oneResult);
    }
  }

  private static void testEmptyEffectsZeroCopyAndRateFloorClamping() {
    var mods = new CombatModifiers();

    Map<String, Double> emptyBase = Map.of();
    check(
        mods.apply(emptyBase, 10L) == emptyBase,
        "empty effects with empty original must preserve zero-copy identity");

    Map<String, Double> validBase =
        Map.of("AttackPower", 1000.0, "DamagePlusRate", MIN_RATE_FLOOR);
    check(
        mods.apply(validBase, 20L) == validBase,
        "empty effects with valid original at -0.99 boundary must preserve zero-copy identity");

    // Immutable Map.of with out-of-bounds rate must clamp to -0.99 without UnsupportedOperationException.
    Map<String, Double> outOfBoundsImmutable =
        Map.of(
            "AttackPower", 1000.0,
            "DamagePlusRate", -11.0,
            "DamagePlusRateToBossMonster", -5.0,
            "DamagePlusRateToSuperiorMonster", -3.0,
            "DamagePlusRateToSuperArmor", -2.0,
            "DamagePlusRateForCounter", -1.5);
    Map<String, Double> clamped = mods.apply(outOfBoundsImmutable, 30L);
    check(clamped != outOfBoundsImmutable, "clamped result must be a new map instance");
    check(clamped.get("AttackPower") == 1000.0, "unrelated keys must be preserved");
    for (String key :
        new String[] {
          "DamagePlusRate",
          "DamagePlusRateToBossMonster",
          "DamagePlusRateToSuperiorMonster",
          "DamagePlusRateToSuperArmor",
          "DamagePlusRateForCounter"
        }) {
      check(
          clamped.get(key) == MIN_RATE_FLOOR,
          "empty effects must clamp " + key + " to -0.99, got " + clamped.get(key));
    }

    // Even when effects become empty during apply() due to expiry, clamping still applies.
    mods.put("short_lived", Map.of("AttackPower", 50.0), 40L, 30L);
    Map<String, Double> afterExpiry = mods.apply(Map.of("DamagePlusRate", -11.0), 40L);
    check(
        afterExpiry.get("DamagePlusRate") == MIN_RATE_FLOOR,
        "clamping must still apply when all timed effects expire inside apply()");
  }

  private static void testPutPermanentInvalidInputHasNoClockOrPruneSideEffects() throws Exception {
    var mods = new CombatModifiers();
    mods.put("active_timed", Map.of("AttackPower", 300.0), 5_000L, 1_000L);

    Field lastObservedField = CombatModifiers.class.getDeclaredField("lastObservedNow");
    lastObservedField.setAccessible(true);
    Field hasObservedField = CombatModifiers.class.getDeclaredField("hasObservedNow");
    hasObservedField.setAccessible(true);

    long clockBefore = lastObservedField.getLong(mods);
    boolean hasObservedBefore = hasObservedField.getBoolean(mods);
    check(clockBefore == 1_000L && hasObservedBefore, "baseline observed clock must be 1000L");

    Map<String, Double> nanDelta = Map.of("AttackPower", Double.NaN);
    checkInvalidDelta(
        () -> mods.putPermanent("bad_nan", nanDelta, 9_999L),
        "putPermanent with NaN must throw invalid status delta");

    Map<String, Double> infDelta = Map.of("AttackPower", Double.POSITIVE_INFINITY);
    checkInvalidDelta(
        () -> mods.putPermanent("bad_inf", infDelta, 9_999L),
        "putPermanent with Infinity must throw invalid status delta");

    checkInvalidDelta(
        () -> mods.putPermanent("   ", Map.of("AttackPower", 10.0), 9_999L),
        "putPermanent with blank source must throw invalid status delta");

    checkInvalidDelta(
        () -> mods.putPermanent(null, Map.of("AttackPower", 10.0), 9_999L),
        "putPermanent with null source must throw invalid status delta");

    Map<String, Double> nullKeyDelta = new HashMap<>();
    nullKeyDelta.put(null, 10.0);
    checkInvalidDelta(
        () -> mods.putPermanent("bad_null_key", nullKeyDelta, 9_999L),
        "putPermanent with null key must throw invalid status delta");

    check(
        lastObservedField.getLong(mods) == clockBefore,
        "invalid putPermanent must not advance lastObservedNow");
    check(
        hasObservedField.getBoolean(mods) == hasObservedBefore,
        "invalid putPermanent must not mutate hasObservedNow");

    var applied = mods.apply(Map.of("AttackPower", 1000.0), 4_999L);
    check(
        applied.get("AttackPower") == 1300.0,
        "invalid putPermanent with future now=9999 must not evict unexpired timed entry");
  }

  private static void checkInvalidDelta(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      if ("invalid status delta".equals(expected.getMessage())) {
        return;
      }
      throw new AssertionError(
          message + " (unexpected IAE message: " + expected.getMessage() + ")", expected);
    }
    throw new AssertionError(message + " (expected IllegalArgumentException)");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }
}
