/* 【模块职责】红队一致性与边界回归测试：验证 L064_EnhancePrdAuthorityGuard 单源 PRD 守卫及接线前分裂基线。
 * 【上游入口与下游输出】直接通过 main 运行；覆盖 +0..+19 全梯度单调性、硬保底一致性、符文加成钳制与非法入参拦截。
 * 【线程模型与不变量】纯内存无副作用执行，不触碰数据库或网络；接线前分裂基线断言仅记录存量 EnhanceService 现状。
 * 【安全修改指南（供人类与轻量 AI 阅读）】次日完成 EnhanceService.java:L107 单行接线后，可将分裂基线断言切换为等值断言。
 */

package org.jfzr.redteam.fuzz;

import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloEconomy;
import org.jfzr.economy.zenith.EnhancementPrd;
import org.jfzr.redteam.guards.L064_EnhancePrdAuthorityGuard;

/**
 * L064 高阶 PRD 单源权威守卫红队一致性测试。
 */
public final class L064_EnhancePrdAuthorityTest {
  private static final int[] EXPECTED_HIGH_CAPS = {22, 26, 32, 41, 58};
  private static final int[] EXPECTED_HIGH_INIT_BPS = {51, 37, 25, 15, 8};

  private L064_EnhancePrdAuthorityTest() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void expectIllegalArg(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("FAIL (expected IllegalArgumentException): " + message);
  }

  public static void main(String[] args) {
    verifyHighTierAuthorityConsistency();
    verifyFullTierMonotonicityAndRuneClamp();
    verifyForecastSemanticsAndGuards();
    verifyFailClosedInputs();
    verifyPreWiringSplitBaseline();
    System.out.println("ALL L064 ENHANCE PRD AUTHORITY TESTS PASSED");
  }

  /** 验证 +15..+19 守卫胶囊与 SoloEconomy 单源口径在 cap、首抽 bps 与 cap-1 必成点完全一致。 */
  private static void verifyHighTierAuthorityConsistency() {
    StringBuilder summary = new StringBuilder();
    for (int i = 0; i < EXPECTED_HIGH_CAPS.length; i++) {
      int level = SoloEconomy.HIGH_TIER_MIN_LEVEL + i;
      int expectedCap = EXPECTED_HIGH_CAPS[i];
      int expectedInitBps = EXPECTED_HIGH_INIT_BPS[i];

      L064_EnhancePrdAuthorityGuard.assertCurveConsistency(level);

      EnhancementPrd.Profile guardProfile = L064_EnhancePrdAuthorityGuard.profile(level);
      SoloEconomy.HighTierPrdProfile authority = SoloEconomy.highTierPrdProfile(level);
      check(guardProfile.cap() == expectedCap, "+" + level + " cap must be " + expectedCap);
      check(authority.cap() == expectedCap, "+" + level + " authority cap must be " + expectedCap);

      int guardInitBps = L064_EnhancePrdAuthorityGuard.resolveChanceBps(level, 0, 0, true);
      int guardInitNoPrdBps = L064_EnhancePrdAuthorityGuard.resolveChanceBps(level, 0, 0, false);
      check(guardInitBps == expectedInitBps, "+" + level + " miss=0 bps must be " + expectedInitBps);
      check(guardInitNoPrdBps == expectedInitBps, "+" + level + " usePrd=false miss=0 bps must match");
      check(authority.chanceBps(0) == expectedInitBps, "+" + level + " authority miss=0 bps must match");

      EnhancementPrd.Forecast beforePity =
          L064_EnhancePrdAuthorityGuard.resolveForecast(true, true, level, expectedCap - 2, false, false);
      EnhancementPrd.Forecast atPity =
          L064_EnhancePrdAuthorityGuard.resolveForecast(true, true, level, expectedCap - 1, false, false);
      check(beforePity != null && !beforePity.guaranteed(), "+" + level + " miss=cap-2 must not be guaranteed");
      check(
          atPity != null && atPity.guaranteed() && atPity.chanceBps() == 10000,
          "+" + level + " miss=cap-1 must have guaranteed=true and chanceBps=10000");

      if (i > 0) {
        summary.append(", ");
      }
      summary.append("+")
          .append(level)
          .append("(cap=")
          .append(guardProfile.cap())
          .append(",initBps=")
          .append(guardInitBps)
          .append(",guaranteed=")
          .append(atPity.guaranteed())
          .append(")");
    }
    System.out.println("PASS [1/5]: +15..+19 single-source parity verified: " + summary);
  }

  /** 验证 +0..+19 全梯度单阶单调不降、跨阶不倒挂及幸运符文加成钳制到 [1, 10000]。 */
  private static void verifyFullTierMonotonicityAndRuneClamp() {
    for (int level = 0; level < SoloEconomy.MAX_ENHANCE_LEVEL; level++) {
      L064_EnhancePrdAuthorityGuard.assertCurveConsistency(level);
      EnhancementPrd.Profile profile = L064_EnhancePrdAuthorityGuard.profile(level);
      int cap = profile.cap();
      int prevBps = -1;
      for (int misses = 0; misses <= cap + 5; misses++) {
        int bps = L064_EnhancePrdAuthorityGuard.resolveChanceBps(level, misses, 0, true);
        check(bps >= prevBps, "Non-decreasing bps violated at +" + level + ", misses=" + misses);
        check(bps >= 1 && bps <= 10000, "bps out of [1,10000] at +" + level + ", misses=" + misses);
        if (misses >= cap - 1) {
          check(bps == 10000, "Hard pity bps must be 10000 at +" + level + ", misses=" + misses);
        }
        EnhancementPrd.Forecast forecast =
            L064_EnhancePrdAuthorityGuard.resolveForecast(true, true, level, misses, false, false);
        check(
            forecast != null && forecast.guaranteed() == (misses >= cap - 1),
            "Forecast guaranteed must equal (misses >= cap - 1) at +" + level + ", misses=" + misses);
        prevBps = bps;
      }
    }

    // 跨阶位单调不倒挂（任意 misses >= 0）
    for (int misses = 0; misses <= 60; misses++) {
      double prevChance = Double.POSITIVE_INFINITY;
      int prevBps = Integer.MAX_VALUE;
      for (int level = 0; level < SoloEconomy.MAX_ENHANCE_LEVEL; level++) {
        double chance = L064_EnhancePrdAuthorityGuard.profile(level).chance(misses);
        int bps = L064_EnhancePrdAuthorityGuard.resolveChanceBps(level, misses, 0, true);
        check(
            chance <= prevChance,
            "Cross-tier chance inversion at +" + level + ", misses=" + misses);
        check(
            bps <= prevBps,
            "Cross-tier bps inversion at +" + level + ", misses=" + misses);
        prevChance = chance;
        prevBps = bps;
      }
    }

    // 幸运符文叠加与 [1, 10000] 钳制
    check(
        L064_EnhancePrdAuthorityGuard.resolveChanceBps(15, 0, 500, true) == 551,
        "+15 miss=0 +500 rune bonus must be 551 bps");
    check(
        L064_EnhancePrdAuthorityGuard.resolveChanceBps(19, 0, 10000, true) == 10000,
        "+19 miss=0 +10000 rune bonus must clamp to 10000 bps");
    check(
        L064_EnhancePrdAuthorityGuard.resolveChanceBps(19, 0, Integer.MAX_VALUE, true) == 10000,
        "+19 miss=0 +MAX_VALUE rune bonus must clamp to 10000 bps");
    check(
        L064_EnhancePrdAuthorityGuard.resolveChanceBps(15, 0, -250, true) == 51,
        "Negative rune bonus must clamp to 0 bonus");
    check(
        L064_EnhancePrdAuthorityGuard.resolveChanceBps(10, 0, Integer.MAX_VALUE, false) == 10000,
        "Non-PRD +10 +MAX_VALUE rune bonus must clamp to 10000 bps without overflow");
    System.out.println("PASS [2/5]: +0..+19 monotonicity, cross-tier non-inversion, and rune bonus clamping");
  }

  /** 验证 resolveForecast 在非单机、未启用 PRD、成功、降级或越界场景返回 null。 */
  private static void verifyForecastSemanticsAndGuards() {
    check(L064_EnhancePrdAuthorityGuard.resolveForecast(false, true, 15, 0, false, false) == null, "soloEnabled=false");
    check(L064_EnhancePrdAuthorityGuard.resolveForecast(true, false, 15, 0, false, false) == null, "usePrd=false");
    check(L064_EnhancePrdAuthorityGuard.resolveForecast(true, true, 15, 0, true, false) == null, "improved=true");
    check(L064_EnhancePrdAuthorityGuard.resolveForecast(true, true, 15, 0, false, true) == null, "downgraded=true");
    check(L064_EnhancePrdAuthorityGuard.resolveForecast(true, true, -1, 0, false, false) == null, "nextLevel=-1");
    check(L064_EnhancePrdAuthorityGuard.resolveForecast(true, true, 20, 0, false, false) == null, "nextLevel=20");
    System.out.println("PASS [3/5]: resolveForecast null-guard semantics verified");
  }

  /** 验证非法输入（curEnh < 0、curEnh >= 20、misses < 0）严格 fail-closed 抛出 IllegalArgumentException。 */
  private static void verifyFailClosedInputs() {
    expectIllegalArg(() -> L064_EnhancePrdAuthorityGuard.profile(-1), "profile(-1)");
    expectIllegalArg(() -> L064_EnhancePrdAuthorityGuard.profile(20), "profile(20)");
    expectIllegalArg(() -> L064_EnhancePrdAuthorityGuard.profile(Integer.MIN_VALUE), "profile(MIN_VALUE)");
    expectIllegalArg(() -> L064_EnhancePrdAuthorityGuard.profile(Integer.MAX_VALUE), "profile(MAX_VALUE)");

    expectIllegalArg(() -> L064_EnhancePrdAuthorityGuard.resolveChanceBps(-1, 0, 0, true), "chance curEnh=-1");
    expectIllegalArg(() -> L064_EnhancePrdAuthorityGuard.resolveChanceBps(20, 0, 0, true), "chance curEnh=20");
    expectIllegalArg(() -> L064_EnhancePrdAuthorityGuard.resolveChanceBps(15, -1, 0, true), "chance misses=-1");
    expectIllegalArg(
        () -> L064_EnhancePrdAuthorityGuard.resolveChanceBps(10, Integer.MIN_VALUE, 0, false),
        "chance misses=MIN_VALUE");

    expectIllegalArg(
        () -> L064_EnhancePrdAuthorityGuard.resolveForecast(true, true, 15, -1, false, false),
        "forecast blessing=-1");

    expectIllegalArg(() -> L064_EnhancePrdAuthorityGuard.assertCurveConsistency(-1), "assertCurveConsistency(-1)");
    expectIllegalArg(() -> L064_EnhancePrdAuthorityGuard.assertCurveConsistency(20), "assertCurveConsistency(20)");
    System.out.println("PASS [4/5]: fail-closed IllegalArgumentException guards verified");
  }

  /**
   * 接线前分裂基线（Pre-wiring split baseline）：
   * 记录存量 EnhanceService.soloPrdProfile（公开口径）与 EnhanceService.resolveSoloEnhanceChanceBps /
   * resolveSoloForecast（私有 HIGH_TIER_PROFILES 实际扣费口径）的当前分裂现状。
   * 次日按 L064_exploit_dossier.md 完成 EnhanceService.java:L107 单行接线后，
   * 可将下方分裂断言一键切换为与 guardProfile / guardInitBps / guaranteed==true 的等值断言。
   */
  private static void verifyPreWiringSplitBaseline() {
    for (int i = 0; i < EXPECTED_HIGH_CAPS.length; i++) {
      int level = SoloEconomy.HIGH_TIER_MIN_LEVEL + i;
      EnhancementPrd.Profile publicProfile = EnhanceService.soloPrdProfile(level);
      EnhancementPrd.Profile guardProfile = L064_EnhancePrdAuthorityGuard.profile(level);
      int authorityCap = guardProfile.cap();
      int authorityInitBps = L064_EnhancePrdAuthorityGuard.resolveChanceBps(level, 0, 0, true);

      // 公开查询口径已与守卫胶囊一致
      check(publicProfile.cap() == authorityCap, "public soloPrdProfile cap matches guard at +" + level);
      check(
          EnhanceService.soloPrdChanceBps(level, 0) == authorityInitBps,
          "public soloPrdChanceBps(0) matches guard at +" + level);

      // 接线前分裂基线：存量实际扣费抽签与保底预报仍读取私有 HIGH_TIER_PROFILES（caps={48,58,72,85,96}）
      int currentLiveInitBps = EnhanceService.resolveSoloEnhanceChanceBps(level, 0, 0, true);
      EnhancementPrd.Forecast currentLivePity =
          EnhanceService.resolveSoloForecast(true, true, level, authorityCap - 1, false, false);
      check(
          currentLiveInitBps < authorityInitBps,
          "[Pre-wiring split baseline] live resolveSoloEnhanceChanceBps("
              + level
              + ",0)="
              + currentLiveInitBps
              + " is currently lower than authority "
              + authorityInitBps);
      check(
          currentLivePity != null && !currentLivePity.guaranteed(),
          "[Pre-wiring split baseline] live resolveSoloForecast at authority cap-1 ("
              + (authorityCap - 1)
              + ") is currently guaranteed=false for +"
              + level);
    }
    System.out.println("PASS [5/5]: pre-wiring split baseline documented (+15..+19 live path vs single-source guard)");
  }
}
