// 【模块职责】集中校验单机战斗曲线、反馈、难度以及经济费用档位。
// 【上游入口与下游输出】StageCombatState、DamageFormulaEngine 与 ToughnessEngine 解析 SoloBalance 和可选 UTF-8 热配置。
// 【线程模型与不变量】以 AtomicReference 发布完整档位；当前调用读取不可变配置，不共享半成品。
// 【安全修改指南（供人类与轻量 AI 阅读）】改费率、暴击或护甲时先核对单位及上下界，再跑 Phase4BalanceAndFeatureChecks。

package org.jfzr.balance;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;

/**
 * Authoritative Phase 4 single-player balance & combat tuning profile.
 *
 * <p>Guarantees 100% vanilla fallback whenever {@code singleplayer.rebalance.enabled=false} or
 * {@code singleplayer.rebalance.phase4.enabled=false}. Supports optional hot-reload from a UTF-8
 * properties file ({@code singleplayer.rebalance.phase4.profile.file}) with {@code
 * phase4.profile.version=1}; invalid files keep the last valid profile intact.
 */
public final class SingleplayerBalanceProfile {

  public record DifficultyScale(double hpRate, double attackRate, double extraGoldRate) {
    public DifficultyScale {
      if (!Double.isFinite(hpRate + attackRate + extraGoldRate)
          || hpRate <= 0
          || hpRate > 10
          || attackRate <= 0
          || attackRate > 10
          || extraGoldRate < 0
          || extraGoldRate > 10) {
        throw new IllegalArgumentException("Invalid Phase 4 difficulty scale");
      }
    }
  }

  public record EconomyFeesBps(
      int enhanceBps, int salvageBps, int repairBps, int craftBps, int appraiseBps) {
    public static final EconomyFeesBps DEFAULT =
        new EconomyFeesBps(10_000, 10_000, 10_000, 10_000, 10_000);

    public EconomyFeesBps {
      for (int bps : new int[] {enhanceBps, salvageBps, repairBps, craftBps, appraiseBps}) {
        if (bps < 0 || bps > 50_000) {
          throw new IllegalArgumentException("Fee BPS out of bounds: " + bps);
        }
      }
    }

    /**
     * Scales {@code nativeFee} by {@code bps} basis points (10,000 bps = 100%).
     *
     * <p>Contract:
     * <ul>
     *   <li>Invalid {@code bps} ({@code < 0} or {@code > 50_000}) always throws {@link
     *       IllegalArgumentException}, even when {@code nativeFee <= 0}.
     *   <li>{@code nativeFee <= 0} or {@code bps == 0} returns {@code 0L}; positive scaled fees
     *       floor at {@code 1L}.
     *   <li>Intermediate multiplication splits {@code nativeFee} into quotient and remainder by
     *       {@code 10_000L} to prevent false overflow on large fees.
     *   <li>When the true scaled result exceeds {@link Long#MAX_VALUE}, this method
     *       deterministically saturates and returns {@link Long#MAX_VALUE} instead of throwing
     *       {@link ArithmeticException}.
     * </ul>
     */
    public long scaleFee(long nativeFee, int bps) {
      if (bps < 0 || bps > 50_000) {
        throw new IllegalArgumentException("Fee BPS out of bounds: " + bps);
      }
      if (nativeFee <= 0 || bps == 0) {
        return 0L;
      }
      if (bps == 10_000) {
        return nativeFee;
      }

      long q = nativeFee / 10_000L;
      if (q > Long.MAX_VALUE / bps) {
        return Long.MAX_VALUE;
      }

      long major = q * bps;
      long minor = ((nativeFee % 10_000L) * bps) / 10_000L;
      if (major > Long.MAX_VALUE - minor) {
        return Long.MAX_VALUE;
      }

      return Math.max(1L, major + minor);
    }
  }

  public static final SingleplayerBalanceProfile VANILLA =
      new SingleplayerBalanceProfile(
          false,
          15,
          0.85,
          1.25,
          2.2,
          0.25,
          2.8,
          1.0,
          1.75,
          Map.of(
              "NORMAL", new DifficultyScale(1.0, 1.0, 1.0),
              "CHALLENGE", new DifficultyScale(1.0, 1.0, 1.0),
              "MASTER", new DifficultyScale(1.0, 1.0, 1.0),
              "HELL", new DifficultyScale(1.0, 1.0, 1.0),
              "HERO", new DifficultyScale(1.0, 1.0, 1.0),
              "TOWER", new DifficultyScale(1.0, 1.0, 1.0)),
          EconomyFeesBps.DEFAULT,
          1.15,
          0.45,
          0.30,
          0.20,
          0.20);

  public static final SingleplayerBalanceProfile DEFAULT_PHASE4 =
      new SingleplayerBalanceProfile(
          true,
          15,
          0.85,
          1.25,
          2.2,
          0.25,
          2.8,
          1.0,
          1.75,
          Map.of(
              "NORMAL", new DifficultyScale(1.00, 1.00, 1.00),
              "CHALLENGE", new DifficultyScale(0.90, 0.93, 1.06),
              "MASTER", new DifficultyScale(0.83, 0.88, 1.14),
              "HELL", new DifficultyScale(0.73, 0.78, 1.25),
              "HERO", new DifficultyScale(0.57, 0.69, 1.36),
              "TOWER", new DifficultyScale(0.80, 0.82, 1.20)),
          EconomyFeesBps.DEFAULT,
          1.15,
          0.45,
          0.30,
          0.20,
          0.20);

  public record FeedbackTuning(
      boolean enabled,
      int resetMs,
      int immunityMs,
      int publishMs,
      double crash,
      double grab,
      double ex) {
    public static final FeedbackTuning DEFAULT =
        new FeedbackTuning(true, 1500, 1000, 50, 2, 1.4, 2.5);

    public FeedbackTuning {
      if (resetMs < 1
          || resetMs > 120000
          || immunityMs < 0
          || immunityMs > 120000
          || publishMs < 15
          || publishMs > 1000) {
        throw new IllegalArgumentException("feedback timing");
      }

      if (!Double.isFinite(crash + grab + ex)
          || Math.min(crash, Math.min(grab, ex)) <= 0
          || Math.max(crash, Math.max(grab, ex)) > 10) {
        throw new IllegalArgumentException("feedback coefficient");
      }
    }

    static FeedbackTuning read(Properties inputProperties, FeedbackTuning base) {
      String text = "singleplayer.rebalance.p6.feedback.";
      String enabled =
          inputProperties.getProperty(text + "enabled", Boolean.toString(base.enabled())).trim();
      if (!"true".equalsIgnoreCase(enabled) && !"false".equalsIgnoreCase(enabled)) {
        throw new IllegalArgumentException("feedback.enabled");
      }

      return new FeedbackTuning(
          Boolean.parseBoolean(enabled),
          BalanceProfileFiles.integer(inputProperties, text + "reset-ms", base.resetMs()),
          BalanceProfileFiles.integer(inputProperties, text + "immunity-ms", base.immunityMs()),
          BalanceProfileFiles.integer(inputProperties, text + "publish-ms", base.publishMs()),
          BalanceProfileFiles.dbl(inputProperties, text + "crash", base.crash()),
          BalanceProfileFiles.dbl(inputProperties, text + "grab", base.grab()),
          BalanceProfileFiles.dbl(inputProperties, text + "ex", base.ex()));
    }
  }

  private final FeedbackTuning feedback;

  public FeedbackTuning feedback() {
    return feedback;
  }

  private final boolean active;
  private final int armorCurveMinLevel;
  private final double armorReductionCap;
  private final double armorKMultiplier;
  private final double critKnee;
  private final double critTailSlope;
  private final double critHardCap;
  private final double backAttackMin;
  private final double backAttackMax;
  private final Map<String, DifficultyScale> difficulties;
  private final EconomyFeesBps fees;
  private final double toughnessVulnerableMultiplier;
  private final double toughnessNormalHpShare;
  private final double toughnessNamedHpShare;
  private final double toughnessBossHpShare;
  private final double autoGoldVariance;

  public SingleplayerBalanceProfile(
      boolean active,
      int armorCurveMinLevel,
      double armorReductionCap,
      double armorKMultiplier,
      double critKnee,
      double critTailSlope,
      double critHardCap,
      double backAttackMin,
      double backAttackMax,
      Map<String, DifficultyScale> difficulties,
      EconomyFeesBps fees,
      double toughnessVulnerableMultiplier,
      double toughnessNormalHpShare,
      double toughnessNamedHpShare,
      double toughnessBossHpShare,
      double autoGoldVariance) {
    this(
        active,
        armorCurveMinLevel,
        armorReductionCap,
        armorKMultiplier,
        critKnee,
        critTailSlope,
        critHardCap,
        backAttackMin,
        backAttackMax,
        difficulties,
        fees,
        toughnessVulnerableMultiplier,
        toughnessNormalHpShare,
        toughnessNamedHpShare,
        toughnessBossHpShare,
        autoGoldVariance,
        FeedbackTuning.DEFAULT);
  }

  SingleplayerBalanceProfile(
      boolean active,
      int armorCurveMinLevel,
      double armorReductionCap,
      double armorKMultiplier,
      double critKnee,
      double critTailSlope,
      double critHardCap,
      double backAttackMin,
      double backAttackMax,
      Map<String, DifficultyScale> difficulties,
      EconomyFeesBps fees,
      double toughnessVulnerableMultiplier,
      double toughnessNormalHpShare,
      double toughnessNamedHpShare,
      double toughnessBossHpShare,
      double autoGoldVariance,
      FeedbackTuning feedback) {
    this.feedback = Objects.requireNonNull(feedback);
    BalanceProfileValidation.validateCombatTuning(
        armorCurveMinLevel,
        armorReductionCap,
        armorKMultiplier,
        critKnee,
        critTailSlope,
        critHardCap,
        backAttackMin,
        backAttackMax);
    BalanceProfileValidation.validatePressureTuning(
        toughnessVulnerableMultiplier,
        toughnessNormalHpShare,
        toughnessNamedHpShare,
        toughnessBossHpShare,
        autoGoldVariance);

    this.active = active;
    this.armorCurveMinLevel = armorCurveMinLevel;
    this.armorReductionCap = armorReductionCap;
    this.armorKMultiplier = armorKMultiplier;
    this.critKnee = critKnee;
    this.critTailSlope = critTailSlope;
    this.critHardCap = critHardCap;
    this.backAttackMin = backAttackMin;
    this.backAttackMax = backAttackMax;
    this.difficulties = BalanceProfileValidation.normalizeDifficulties(difficulties);
    this.fees = Objects.requireNonNull(fees);
    this.toughnessVulnerableMultiplier = toughnessVulnerableMultiplier;
    this.toughnessNormalHpShare = toughnessNormalHpShare;
    this.toughnessNamedHpShare = toughnessNamedHpShare;
    this.toughnessBossHpShare = toughnessBossHpShare;
    this.autoGoldVariance = autoGoldVariance;
  }

  public boolean active() {
    return active;
  }

  public int armorCurveMinLevel() {
    return armorCurveMinLevel;
  }

  public double armorReductionCap() {
    return armorReductionCap;
  }

  public double armorKMultiplier() {
    return armorKMultiplier;
  }

  public double critKnee() {
    return critKnee;
  }

  public double critTailSlope() {
    return critTailSlope;
  }

  public double critHardCap() {
    return critHardCap;
  }

  public double backAttackMin() {
    return backAttackMin;
  }

  public double backAttackMax() {
    return backAttackMax;
  }

  public EconomyFeesBps fees() {
    return fees;
  }

  public double toughnessVulnerableMultiplier() {
    return toughnessVulnerableMultiplier;
  }

  public double toughnessNormalHpShare() {
    return toughnessNormalHpShare;
  }

  public double toughnessNamedHpShare() {
    return toughnessNamedHpShare;
  }

  public double toughnessBossHpShare() {
    return toughnessBossHpShare;
  }

  public double autoGoldVariance() {
    return autoGoldVariance;
  }

  /**
   * Computes Phase 4 smooth PvE armor reduction for level >= armorCurveMinLevel: {@code d =
   * min(armorReductionCap, armor / (armor + armorKMultiplier * K(level)))}. Falls back to {@code
   * nativeReduction} when Phase 4 is disabled or level < minLevel.
   */
  public double armorReduction(
      int attackerLevel, double armor, double armorBasisK, double nativeReduction) {
    double safeNative =
        Double.isFinite(nativeReduction) ? Math.clamp(nativeReduction, 0.0, 1.0) : 0.0;
    if (!active || attackerLevel < armorCurveMinLevel) {
      return safeNative;
    }
    if (!Double.isFinite(armor) || !Double.isFinite(armorBasisK)) {
      return safeNative;
    }
    double safeArmor = Math.max(0.0, armor);
    double denom = safeArmor + armorKMultiplier * Math.max(1.0, armorBasisK);
    if (!Double.isFinite(denom) || denom <= 0.0) {
      return safeNative;
    }
    return Math.min(armorReductionCap, safeArmor / denom);
  }

  /**
   * Soft-capped critical damage multiplier: {@code min(hardCap, min(x, knee) + tailSlope * max(0, x
   * - knee))} after native [1, 25] clamp.
   */
  public double effectiveCriticalRate(double rawCriticalRate) {
    if (!Double.isFinite(rawCriticalRate)) {
      return 1.0;
    }

    double clamped = Math.clamp(rawCriticalRate, 1.0, 25.0);
    if (!active) {
      return clamped;
    }

    return Math.min(
        critHardCap,
        Math.min(clamped, critKnee) + critTailSlope * Math.max(0.0, clamped - critKnee));
  }

  /** Bounded back-attack damage multiplier after native [1, 25] clamp. */
  public double effectiveBackAttackRate(double rawBackRate) {
    if (!Double.isFinite(rawBackRate)) {
      return backAttackMin;
    }

    double clamped = Math.clamp(rawBackRate, 1.0, 25.0);
    if (!active) {
      return clamped;
    }

    return Math.clamp(clamped, backAttackMin, backAttackMax);
  }

  /** Computes Phase 4 auto-gold drop with +-20% floor variance (exact integer). */
  public long autoGold(long nativeNpcGold, double unitDraw) {
    if (nativeNpcGold <= 0) {
      return 0L;
    }

    if (!active || autoGoldVariance <= 0.0) {
      return nativeNpcGold;
    }

    if (!Double.isFinite(unitDraw)) {
      return nativeNpcGold;
    }

    double u = Math.clamp(unitDraw, 0.0, 1.0);
    double factor = (1.0 - autoGoldVariance) + (2.0 * autoGoldVariance * u);
    return Math.max(1L, (long) Math.floor(nativeNpcGold * factor));
  }

  public DifficultyScale difficulty(String name) {
    if (!active || name == null || name.isBlank()) {
      return VANILLA.difficulties.get("NORMAL");
    }

    return difficulties.getOrDefault(
        name.trim().toUpperCase(Locale.ROOT), VANILLA.difficulties.get("NORMAL"));
  }

  public double difficultyHpRate(String difficulty) {
    return difficulty(difficulty).hpRate();
  }

  public double difficultyAttackRate(String difficulty) {
    return difficulty(difficulty).attackRate();
  }

  public double difficultyExtraGoldRate(String difficulty) {
    return difficulty(difficulty).extraGoldRate();
  }

  /**
   * Resolves the live authoritative profile for a database SoloBalance mode (supports 1s
   * hot-reload).
   */
  public static SingleplayerBalanceProfile resolve(SoloBalance solo) {
    return BalanceProfileFiles.resolve(solo);
  }

  public static SingleplayerBalanceProfile fromProperties(
      Properties props, SingleplayerBalanceProfile base) {
    return BalanceProfileFiles.fromProperties(props, base);
  }

  Map<String, DifficultyScale> difficultyScales() {
    return difficulties;
  }
}
