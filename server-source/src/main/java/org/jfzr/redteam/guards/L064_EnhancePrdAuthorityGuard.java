/* 【模块职责】提供 +0 至 +19 单机 PRD 强化曲线的唯一权威静态门面，消除 EnhanceService 双表分裂。
 * 【上游入口与下游输出】供 EnhanceService.soloProfile 单行接线与启动/测试自检调用；0..14 委托 EnhancementPrd，15..19 转换自 SoloEconomy。
 * 【线程模型与不变量】无共享可变状态，纯函数只读计算；严禁硬编码第二套目标概率或保底上限，非法入参 fail-closed 抛 IllegalArgumentException。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更逻辑后运行 python3 server-source/build.py 与 org.jfzr.redteam.fuzz.L064_EnhancePrdAuthorityTest。
 */

package org.jfzr.redteam.guards;

import org.jfzr.balance.SoloEconomy;
import org.jfzr.economy.zenith.EnhancementPrd;

/**
 * +0..+19 单机强化 PRD 唯一权威静态守卫胶囊。
 *
 * <p>0..14 直接委托 {@link EnhancementPrd#profile(int)}；15..19 直接从 {@link
 * SoloEconomy#highTierPrdProfile(int)} 转换并缓存不可变数组，保证公开查询、失败预报与实际扣费抽签口径完全一致。
 */
public final class L064_EnhancePrdAuthorityGuard {
  private static final int MIN_CHANCE_BPS = 1;
  private static final int MAX_CHANCE_BPS = 10000;
  private static final EnhancementPrd.Profile[] HIGH_TIER_PROFILES = buildHighTierProfiles();

  private L064_EnhancePrdAuthorityGuard() {}

  private static EnhancementPrd.Profile[] buildHighTierProfiles() {
    int count = SoloEconomy.MAX_ENHANCE_LEVEL - SoloEconomy.HIGH_TIER_MIN_LEVEL;
    EnhancementPrd.Profile[] profiles = new EnhancementPrd.Profile[count];
    for (int i = 0; i < count; i++) {
      int level = SoloEconomy.HIGH_TIER_MIN_LEVEL + i;
      SoloEconomy.HighTierPrdProfile authority = SoloEconomy.highTierPrdProfile(level);
      profiles[i] = new EnhancementPrd.Profile(authority.target(), authority.cap(), authority.slope());
    }
    return profiles;
  }

  /**
   * 返回 +0..+19 单机 PRD 权威配置。
   *
   * @throws IllegalArgumentException 当 curEnh 越界（&lt; 0 或 &gt;= {@link SoloEconomy#MAX_ENHANCE_LEVEL}）时抛出
   */
  public static EnhancementPrd.Profile profile(int curEnh) {
    if (curEnh < 0 || curEnh >= SoloEconomy.MAX_ENHANCE_LEVEL) {
      throw new IllegalArgumentException("Unsupported enhancement level for PRD: " + curEnh);
    }
    if (curEnh < SoloEconomy.HIGH_TIER_MIN_LEVEL) {
      return EnhancementPrd.profile(curEnh);
    }
    return HIGH_TIER_PROFILES[curEnh - SoloEconomy.HIGH_TIER_MIN_LEVEL];
  }

  /**
   * 对齐 SoloEconomy 与单源 PRD 口径计算万分比成功概率，并钳制到 [1, 10000]。
   *
   * @throws IllegalArgumentException 当 curEnh 越界或 misses &lt; 0 时抛出
   */
  public static int resolveChanceBps(int curEnh, int misses, int runeBonusBps, boolean usePrd) {
    if (curEnh < 0 || curEnh >= SoloEconomy.MAX_ENHANCE_LEVEL) {
      throw new IllegalArgumentException("Unsupported enhance level: " + curEnh);
    }
    if (misses < 0) {
      throw new IllegalArgumentException("Negative miss count: " + misses);
    }
    int bonus = Math.max(0, runeBonusBps);
    if (!usePrd && curEnh < SoloEconomy.HIGH_TIER_MIN_LEVEL) {
      long combined = (long) SoloEconomy.enhanceChance(curEnh, misses) + bonus;
      return (int) Math.clamp(combined, MIN_CHANCE_BPS, MAX_CHANCE_BPS);
    }
    double chance = Math.min(1.0, profile(curEnh).chance(misses) + bonus / 10000.0);
    return (int) Math.clamp(Math.round(chance * 10000.0), MIN_CHANCE_BPS, MAX_CHANCE_BPS);
  }

  /**
   * 统一从单源 {@link #profile(int)} 生成保底预报，保证 {@code guaranteed == (blessing >= cap - 1)}。
   */
  public static EnhancementPrd.Forecast resolveForecast(
      boolean soloEnabled,
      boolean usePrd,
      int nextLevel,
      int blessing,
      boolean improved,
      boolean downgraded) {
    if (!soloEnabled
        || !usePrd
        || improved
        || downgraded
        || nextLevel < 0
        || nextLevel >= SoloEconomy.MAX_ENHANCE_LEVEL) {
      return null;
    }
    return profile(nextLevel).forecast(blessing);
  }

  /**
   * 供测试与启动自检调用：校验指定阶位在 target、cap、slope、首抽 chanceBps(0) 与 cap - 1 必成点上完全一致。
   *
   * @throws IllegalArgumentException 当 curEnh 越界时抛出
   * @throws IllegalStateException 当守卫曲线与权威基线存在任何偏差时抛出
   */
  public static void assertCurveConsistency(int curEnh) {
    EnhancementPrd.Profile guardProfile = profile(curEnh);
    if (curEnh < SoloEconomy.HIGH_TIER_MIN_LEVEL) {
      EnhancementPrd.Profile base = EnhancementPrd.profile(curEnh);
      verifyProfileParity(
          curEnh,
          guardProfile,
          base.target(),
          base.cap(),
          base.slope(),
          base.forecast(0).chanceBps(),
          base.chance(base.cap() - 1),
          base.forecast(base.cap() - 1).chanceBps());
      return;
    }
    SoloEconomy.HighTierPrdProfile authority = SoloEconomy.highTierPrdProfile(curEnh);
    verifyProfileParity(
        curEnh,
        guardProfile,
        authority.target(),
        authority.cap(),
        authority.slope(),
        authority.chanceBps(0),
        authority.chance(authority.cap() - 1),
        authority.chanceBps(authority.cap() - 1));
  }

  private static void verifyProfileParity(
      int curEnh,
      EnhancementPrd.Profile guardProfile,
      double expectedTarget,
      int expectedCap,
      double expectedSlope,
      int expectedInitialBps,
      double expectedPityChance,
      int expectedPityBps) {
    if (Double.doubleToRawLongBits(guardProfile.target())
        != Double.doubleToRawLongBits(expectedTarget)) {
      throw new IllegalStateException("Target mismatch at +" + curEnh);
    }
    if (guardProfile.cap() != expectedCap) {
      throw new IllegalStateException("Cap mismatch at +" + curEnh);
    }
    if (Double.doubleToRawLongBits(guardProfile.slope())
        != Double.doubleToRawLongBits(expectedSlope)) {
      throw new IllegalStateException("Slope mismatch at +" + curEnh);
    }
    int guardInitialBps = guardProfile.forecast(0).chanceBps();
    int resolvedInitialBps = resolveChanceBps(curEnh, 0, 0, true);
    if (guardInitialBps != expectedInitialBps || resolvedInitialBps != expectedInitialBps) {
      throw new IllegalStateException(
          "Initial chanceBps mismatch at +" + curEnh + ": expected=" + expectedInitialBps);
    }
    verifyHardPityPoint(curEnh, guardProfile, expectedCap, expectedPityChance, expectedPityBps);
  }

  private static void verifyHardPityPoint(
      int curEnh,
      EnhancementPrd.Profile guardProfile,
      int cap,
      double expectedPityChance,
      int expectedPityBps) {
    EnhancementPrd.Forecast pityForecast = guardProfile.forecast(cap - 1);
    if (guardProfile.chance(cap - 1) != 1.0
        || expectedPityChance != 1.0
        || pityForecast.chanceBps() != MAX_CHANCE_BPS
        || expectedPityBps != MAX_CHANCE_BPS
        || !pityForecast.guaranteed()) {
      throw new IllegalStateException("Hard pity mismatch at +" + curEnh + ", cap=" + cap);
    }
    if (cap > 1 && guardProfile.forecast(cap - 2).guaranteed()) {
      throw new IllegalStateException("Premature guaranteed flag at +" + curEnh + ", miss=" + (cap - 2));
    }
  }
}
