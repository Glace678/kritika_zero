// 【模块职责】验证单机平衡档位暴击配置上界校验以及运行时非有限浮点输入的安全回退。
// 【上游入口与下游输出】独立 CLI 回归入口，覆盖 BalanceProfileValidation 与 SingleplayerBalanceProfile 标量计算。
// 【线程模型与不变量】纯内存无状态断言，不访问数据库、网络或本地存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整暴击上下界或非有限回退策略后需同步运行本回归与 build.py。

package org.jfzr.balance;

import java.util.Properties;

public final class CritBoundsAndNanGuardRegression {
  private static final String CRIT_KNEE = "singleplayer.rebalance.phase4.crit.knee";
  private static final String CRIT_TAIL_SLOPE = "singleplayer.rebalance.phase4.crit.tail-slope";
  private static final String CRIT_HARD_CAP = "singleplayer.rebalance.phase4.crit.hard-cap";

  private static int checks;

  private CritBoundsAndNanGuardRegression() {}

  private static void require(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void requireClose(double actual, double expected, String message) {
    require(
        Double.isFinite(actual) && Math.abs(actual - expected) < 1e-12,
        message + ": expected=" + expected + " actual=" + actual);
  }

  private static void requireIllegalArgument(Runnable action, String label) {
    checks++;
    try {
      action.run();
      throw new AssertionError("Expected IllegalArgumentException for " + label);
    } catch (IllegalArgumentException expected) {
      require(expected.getMessage() != null && !expected.getMessage().isBlank(), label + " msg");
    }
  }

  private static Properties propsOf(String... keyValues) {
    Properties props = new Properties();
    for (int i = 0; i < keyValues.length; i += 2) {
      props.setProperty(keyValues[i], keyValues[i + 1]);
    }
    return props;
  }

  private static void verifyCritUpperBoundsRejected() {
    SingleplayerBalanceProfile base = SingleplayerBalanceProfile.DEFAULT_PHASE4;
    requireIllegalArgument(
        () -> SingleplayerBalanceProfile.fromProperties(
            propsOf(CRIT_KNEE, "25.0", CRIT_HARD_CAP, "25.0"), base),
        "crit.knee=25.0");
    requireIllegalArgument(
        () -> SingleplayerBalanceProfile.fromProperties(
            propsOf(CRIT_HARD_CAP, "1e100"), base),
        "crit.hard-cap=1e100");
    requireIllegalArgument(
        () -> SingleplayerBalanceProfile.fromProperties(
            propsOf(CRIT_KNEE, "10.01", CRIT_HARD_CAP, "10.01"), base),
        "crit.knee=10.01");
    requireIllegalArgument(
        () -> SingleplayerBalanceProfile.fromProperties(
            propsOf(CRIT_HARD_CAP, "10.01"), base),
        "crit.hard-cap=10.01");
    requireIllegalArgument(
        () -> SingleplayerBalanceProfile.fromProperties(
            propsOf(CRIT_HARD_CAP, "NaN"), base),
        "crit.hard-cap=NaN");
    requireIllegalArgument(
        () -> SingleplayerBalanceProfile.fromProperties(
            propsOf(CRIT_KNEE, "Infinity"), base),
        "crit.knee=Infinity");
    requireIllegalArgument(
        () -> SingleplayerBalanceProfile.fromProperties(
            propsOf(CRIT_KNEE, "-Infinity"), base),
        "crit.knee=-Infinity");
    requireIllegalArgument(
        () -> SingleplayerBalanceProfile.fromProperties(
            propsOf(CRIT_TAIL_SLOPE, "NaN"), base),
        "crit.tail-slope=NaN");
    requireIllegalArgument(
        () -> BalanceProfileValidation.validateCombatTuning(
            15, 0.85, 1.25, 2.2, 0.25, 2.8, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY),
        "backAttack non-finite cancelling sum");
  }

  private static void verifyCritValidExtremesAccepted() {
    SingleplayerBalanceProfile base = SingleplayerBalanceProfile.DEFAULT_PHASE4;
    SingleplayerBalanceProfile low =
        SingleplayerBalanceProfile.fromProperties(
            propsOf(CRIT_KNEE, "1.0", CRIT_HARD_CAP, "1.0"), base);
    requireClose(low.critKnee(), 1.0, "low critKnee");
    requireClose(low.critHardCap(), 1.0, "low critHardCap");
    requireClose(low.effectiveCriticalRate(5.0), 1.0, "low crit cap evaluation");

    SingleplayerBalanceProfile high =
        SingleplayerBalanceProfile.fromProperties(
            propsOf(CRIT_KNEE, "10.0", CRIT_HARD_CAP, "10.0", CRIT_TAIL_SLOPE, "1.0"), base);
    requireClose(high.critKnee(), 10.0, "high critKnee");
    requireClose(high.critHardCap(), 10.0, "high critHardCap");
    requireClose(high.critTailSlope(), 1.0, "high critTailSlope");
    requireClose(high.effectiveCriticalRate(10.0), 10.0, "high crit at knee");
    requireClose(high.effectiveCriticalRate(15.0), 10.0, "high crit capped at hardCap");
  }

  private static void verifyNonFiniteRuntimeFallbacks() {
    double[] badInputs = {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY};
    SingleplayerBalanceProfile customBack =
        new SingleplayerBalanceProfile(
            true,
            15,
            0.85,
            1.25,
            2.2,
            0.25,
            2.8,
            1.25,
            1.75,
            SingleplayerBalanceProfile.DEFAULT_PHASE4.difficultyScales(),
            SingleplayerBalanceProfile.EconomyFeesBps.DEFAULT,
            1.15,
            0.45,
            0.30,
            0.20,
            0.20);
    SingleplayerBalanceProfile[] profiles = {
        SingleplayerBalanceProfile.DEFAULT_PHASE4,
        SingleplayerBalanceProfile.VANILLA,
        customBack
    };

    for (SingleplayerBalanceProfile profile : profiles) {
      for (double bad : badInputs) {
        requireClose(profile.effectiveCriticalRate(bad), 1.0, "crit fallback for " + bad);
        requireClose(
            profile.effectiveBackAttackRate(bad),
            profile.backAttackMin(),
            "backAttack fallback for " + bad);
        require(
            profile.autoGold(100000L, bad) == 100000L,
            "autoGold fallback must return nativeNpcGold for " + bad);
        require(
            profile.autoGold(0L, bad) == 0L && profile.autoGold(-50L, bad) == 0L,
            "autoGold non-positive nativeNpcGold must stay 0");
      }
    }
  }

  private static void verifyNormalFinitePathsUnchanged() {
    SingleplayerBalanceProfile p4 = SingleplayerBalanceProfile.DEFAULT_PHASE4;
    SingleplayerBalanceProfile vanilla = SingleplayerBalanceProfile.VANILLA;

    requireClose(p4.effectiveCriticalRate(2.2), 2.2, "p4 crit at knee");
    requireClose(p4.effectiveCriticalRate(3.0), 2.4, "p4 crit soft tail");
    requireClose(p4.effectiveCriticalRate(10.0), 2.8, "p4 crit hard cap");
    requireClose(vanilla.effectiveCriticalRate(5.0), 5.0, "vanilla crit passthrough");
    requireClose(p4.effectiveBackAttackRate(2.5), 1.75, "p4 back attack cap");
    requireClose(vanilla.effectiveBackAttackRate(2.5), 2.5, "vanilla back attack passthrough");
    requireClose(vanilla.effectiveBackAttackRate(-5.0), 1.0, "vanilla back attack lower clamp");
    requireClose(vanilla.effectiveBackAttackRate(1e300), 25.0, "vanilla back attack upper clamp");
    require(p4.autoGold(1000L, 0.0) == 800L, "p4 autoGold min variance");
    require(p4.autoGold(1000L, 1.0) == 1200L, "p4 autoGold max variance");
    require(vanilla.autoGold(1000L, 0.0) == 1000L, "vanilla autoGold passthrough");
  }

  private static void verifyScaleFeeGuardsAndOverflow() {
    SingleplayerBalanceProfile.EconomyFeesBps fees =
        SingleplayerBalanceProfile.EconomyFeesBps.DEFAULT;

    requireIllegalArgument(() -> fees.scaleFee(1_000_000L, -10_000), "scaleFee negative bps");
    requireIllegalArgument(() -> fees.scaleFee(1_000_000L, 50_001), "scaleFee bps above max");
    requireIllegalArgument(() -> fees.scaleFee(0L, -1), "scaleFee zero nativeFee with negative bps");
    require(
        fees.scaleFee(Long.MAX_VALUE / 2, 20_000) == 9_223_372_036_854_775_806L,
        "scaleFee exact large multiplication without intermediate overflow");
    require(
        fees.scaleFee(Long.MAX_VALUE, 20_000) == Long.MAX_VALUE,
        "scaleFee saturates when q * bps exceeds Long.MAX_VALUE");
    require(
        fees.scaleFee(Long.MAX_VALUE / 2 + 1, 20_000) == Long.MAX_VALUE,
        "scaleFee saturates when major + minor exceeds Long.MAX_VALUE");
    require(fees.scaleFee(1_000L, 0) == 0L, "scaleFee zero bps remains free");
    require(fees.scaleFee(0L, 10_000) == 0L, "scaleFee zero nativeFee remains zero");
    require(fees.scaleFee(1L, 1) == 1L, "scaleFee sub-unit positive fee floors at 1");
    require(fees.scaleFee(1_000L, 10_000) == 1_000L, "scaleFee identity bps");
    require(fees.scaleFee(1_000L, 5_000) == 500L, "scaleFee half bps");
  }

  public static void main(String[] args) {
    verifyCritUpperBoundsRejected();
    verifyCritValidExtremesAccepted();
    verifyNonFiniteRuntimeFallbacks();
    verifyNormalFinitePathsUnchanged();
    verifyScaleFeeGuardsAndOverflow();
    System.out.println("PASS CritBoundsAndNanGuardRegression checks=" + checks);
  }
}
