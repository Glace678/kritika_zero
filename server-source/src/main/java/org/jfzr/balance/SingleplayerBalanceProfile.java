// 【模块职责】集中校验单机战斗曲线、反馈、难度以及经济费用档位。
// 【上游入口与下游输出】StageCombatState、DamageFormulaEngine 与 ToughnessEngine 解析 SoloBalance 和可选 UTF-8 热配置。
// 【线程模型与不变量】以 AtomicReference 发布完整档位；当前调用读取不可变配置，不共享半成品。
// 【安全修改指南（供人类与轻量 AI 阅读）】改费率、暴击或护甲时先核对单位及上下界，再跑 Phase4BalanceAndFeatureChecks。

package org.jfzr.balance;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Authoritative Phase 4 single-player balance & combat tuning profile.
 *
 * <p>Guarantees 100% vanilla fallback whenever {@code singleplayer.rebalance.enabled=false} or
 * {@code singleplayer.rebalance.phase4.enabled=false}. Supports optional hot-reload from a UTF-8
 * properties file ({@code singleplayer.rebalance.phase4.profile.file}) with {@code
 * phase4.profile.version=1}; invalid files keep the last valid profile intact.
 */
public final class SingleplayerBalanceProfile {
  private static final Logger log = LoggerFactory.getLogger(SingleplayerBalanceProfile.class);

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

    public long scaleFee(long nativeFee, int bps) {
      if (nativeFee <= 0 || bps == 0) {
        return 0L;
      }

      if (bps == 10_000) {
        return nativeFee;
      }

      return Math.max(1L, Math.floorDiv(Math.multiplyExact(nativeFee, (long) bps), 10_000L));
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

  private static final AtomicReference<CachedFile> HOT_CACHE = new AtomicReference<>();

  private record CachedFile(
      Path path,
      long mtimeMillis,
      long size,
      long checkedNanos,
      SingleplayerBalanceProfile profile) {}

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
          integer(inputProperties, text + "reset-ms", base.resetMs()),
          integer(inputProperties, text + "immunity-ms", base.immunityMs()),
          integer(inputProperties, text + "publish-ms", base.publishMs()),
          dbl(inputProperties, text + "crash", base.crash()),
          dbl(inputProperties, text + "grab", base.grab()),
          dbl(inputProperties, text + "ex", base.ex()));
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

  private SingleplayerBalanceProfile(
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
    validateCombatTuning(
        armorCurveMinLevel,
        armorReductionCap,
        armorKMultiplier,
        critKnee,
        critTailSlope,
        critHardCap,
        backAttackMin,
        backAttackMax);
    validatePressureTuning(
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
    this.difficulties = Map.copyOf(Objects.requireNonNull(difficulties));
    this.fees = Objects.requireNonNull(fees);
    this.toughnessVulnerableMultiplier = toughnessVulnerableMultiplier;
    this.toughnessNormalHpShare = toughnessNormalHpShare;
    this.toughnessNamedHpShare = toughnessNamedHpShare;
    this.toughnessBossHpShare = toughnessBossHpShare;
    this.autoGoldVariance = autoGoldVariance;
  }

  private static void validateCombatTuning(
      int armorCurveMinLevel,
      double armorReductionCap,
      double armorKMultiplier,
      double critKnee,
      double critTailSlope,
      double critHardCap,
      double backAttackMin,
      double backAttackMax) {
    if (armorCurveMinLevel < 1 || armorCurveMinLevel > 150) {
      throw new IllegalArgumentException("armorCurveMinLevel");
    }

    if (!Double.isFinite(armorReductionCap) || armorReductionCap <= 0 || armorReductionCap > 0.95) {
      throw new IllegalArgumentException("armorReductionCap");
    }

    if (!Double.isFinite(armorKMultiplier) || armorKMultiplier <= 0 || armorKMultiplier > 10) {
      throw new IllegalArgumentException("armorKMultiplier");
    }

    if (!Double.isFinite(critKnee + critTailSlope + critHardCap)
        || critKnee < 1.0
        || critHardCap < critKnee
        || critTailSlope < 0
        || critTailSlope > 1.0) {
      throw new IllegalArgumentException("crit bounds");
    }

    if (!Double.isFinite(backAttackMin + backAttackMax)
        || backAttackMin < 1.0
        || backAttackMax < backAttackMin
        || backAttackMax > 5.0) {
      throw new IllegalArgumentException("backAttack bounds");
    }
  }

  private static void validatePressureTuning(
      double toughnessVulnerableMultiplier,
      double toughnessNormalHpShare,
      double toughnessNamedHpShare,
      double toughnessBossHpShare,
      double autoGoldVariance) {
    if (!Double.isFinite(toughnessVulnerableMultiplier)
        || toughnessVulnerableMultiplier < 1.0
        || toughnessVulnerableMultiplier > 2.0) {
      throw new IllegalArgumentException("toughnessVulnerableMultiplier");
    }

    if (!Double.isFinite(toughnessNormalHpShare + toughnessNamedHpShare + toughnessBossHpShare)
        || toughnessNormalHpShare <= 0
        || toughnessNormalHpShare > 1.0
        || toughnessNamedHpShare <= 0
        || toughnessNamedHpShare > 1.0
        || toughnessBossHpShare <= 0
        || toughnessBossHpShare > 1.0) {
      throw new IllegalArgumentException("toughness shares");
    }

    if (!Double.isFinite(autoGoldVariance) || autoGoldVariance < 0 || autoGoldVariance > 0.5) {
      throw new IllegalArgumentException("autoGoldVariance");
    }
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
    if (!active || attackerLevel < armorCurveMinLevel) {
      return nativeReduction;
    }

    double safeArmor = Math.max(0.0, armor);
    double denom = safeArmor + armorKMultiplier * Math.max(1.0, armorBasisK);
    if (!Double.isFinite(denom) || denom <= 0.0) {
      return nativeReduction;
    }

    return Math.min(armorReductionCap, safeArmor / denom);
  }

  /**
   * Soft-capped critical damage multiplier: {@code min(hardCap, min(x, knee) + tailSlope * max(0, x
   * - knee))} after native [1, 25] clamp.
   */
  public double effectiveCriticalRate(double rawCriticalRate) {
    double clamped = Math.clamp(rawCriticalRate, 1.0, 25.0);
    if (!active) {
      return clamped;
    }

    return Math.min(
        critHardCap,
        Math.min(clamped, critKnee) + critTailSlope * Math.max(0.0, clamped - critKnee));
  }

  /** Bounded back-attack damage multiplier in Phase 4 mode. */
  public double effectiveBackAttackRate(double rawBackRate) {
    if (!active) {
      return rawBackRate;
    }

    return Math.clamp(rawBackRate, backAttackMin, backAttackMax);
  }

  /** Computes Phase 4 auto-gold drop with +-20% floor variance (exact integer). */
  public long autoGold(long nativeNpcGold, double unitDraw) {
    if (nativeNpcGold <= 0) {
      return 0L;
    }

    if (!active || autoGoldVariance <= 0.0) {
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
    if (solo == null || !solo.enabled()) {
      return VANILLA;
    }

    String fileProp = System.getProperty("singleplayer.rebalance.phase4.profile.file", "").trim();
    if (!fileProp.isEmpty()) {
      SingleplayerBalanceProfile loaded = loadHot(Path.of(fileProp));
      if (loaded != null) {
        return loaded;
      }
    }
    boolean phase4Enabled =
        Boolean.parseBoolean(System.getProperty("singleplayer.rebalance.phase4.enabled", "true"));
    if (!phase4Enabled) {
      return VANILLA;
    }

    return fromProperties(System.getProperties(), DEFAULT_PHASE4);
  }

  private static SingleplayerBalanceProfile loadHot(Path path) {
    long now = System.nanoTime();
    CachedFile prev = HOT_CACHE.get();
    if (prev != null && prev.path.equals(path) && (now - prev.checkedNanos) < 1_000_000_000L) {
      return prev.profile;
    }
    try {
      if (!Files.isRegularFile(path)) {
        return prev != null && prev.path.equals(path) ? prev.profile : null;
      }

      long mtime = Files.getLastModifiedTime(path).toMillis();
      long size = Files.size(path);
      if (prev != null
          && prev.path.equals(path)
          && prev.mtimeMillis == mtime
          && prev.size == size) {
        HOT_CACHE.set(new CachedFile(path, mtime, size, now, prev.profile));
        return prev.profile;
      }
      if (size > 256 * 1024) {
        throw new IOException("Oversized profile file");
      }

      Properties props = new Properties();
      props.load(new StringReader(Files.readString(path, StandardCharsets.UTF_8)));
      if (!"1".equals(props.getProperty("phase4.profile.version", "").trim())) {
        throw new IllegalArgumentException("Missing or unsupported phase4.profile.version=1");
      }
      String explicit = props.getProperty("singleplayer.rebalance.phase4.enabled");
      if (explicit == null || explicit.isBlank()) {
        throw new IllegalArgumentException(
            "Profile file must explicitly set singleplayer.rebalance.phase4.enabled");
      }
      SingleplayerBalanceProfile parsed =
          Boolean.parseBoolean(explicit.trim()) ? fromProperties(props, DEFAULT_PHASE4) : VANILLA;
      HOT_CACHE.set(new CachedFile(path, mtime, size, now, parsed));
      return parsed;
    } catch (Exception bad) {
      log.warn("[balance] Ignored invalid Phase 4 profile file {}: {}", path, bad.getMessage());
      return prev != null && prev.path.equals(path) ? prev.profile : null;
    }
  }

  public static SingleplayerBalanceProfile fromProperties(
      Properties props, SingleplayerBalanceProfile base) {
    if (props == null) {
      return base;
    }

    double cap = dbl(props, "singleplayer.rebalance.phase4.armor.cap", base.armorReductionCap);
    double kMul =
        dbl(props, "singleplayer.rebalance.phase4.armor.k-multiplier", base.armorKMultiplier);
    double knee = dbl(props, "singleplayer.rebalance.phase4.crit.knee", base.critKnee);
    double slope = dbl(props, "singleplayer.rebalance.phase4.crit.tail-slope", base.critTailSlope);
    double hardCap = dbl(props, "singleplayer.rebalance.phase4.crit.hard-cap", base.critHardCap);
    double backMax = dbl(props, "singleplayer.rebalance.phase4.back.max", base.backAttackMax);
    double vuln =
        dbl(
            props,
            "jfzr.toughness.vulnerableMultiplier",
            dbl(
                props,
                "singleplayer.rebalance.phase4.toughness.vulnerable-multiplier",
                base.toughnessVulnerableMultiplier));
    EconomyFeesBps fees =
        new EconomyFeesBps(
            integer(props, "singleplayer.rebalance.phase4.fee.enhance-bps", base.fees.enhanceBps()),
            integer(props, "singleplayer.rebalance.phase4.fee.salvage-bps", base.fees.salvageBps()),
            integer(props, "singleplayer.rebalance.phase4.fee.repair-bps", base.fees.repairBps()),
            integer(props, "singleplayer.rebalance.phase4.fee.craft-bps", base.fees.craftBps()),
            integer(
                props, "singleplayer.rebalance.phase4.fee.appraise-bps", base.fees.appraiseBps()));
    return new SingleplayerBalanceProfile(
        true,
        base.armorCurveMinLevel,
        cap,
        kMul,
        knee,
        slope,
        hardCap,
        base.backAttackMin,
        backMax,
        base.difficulties,
        fees,
        vuln,
        dbl(props, "singleplayer.rebalance.p6.feedback.normal-share", base.toughnessNormalHpShare),
        dbl(props, "singleplayer.rebalance.p6.feedback.named-share", base.toughnessNamedHpShare),
        dbl(props, "singleplayer.rebalance.p6.feedback.boss-share", base.toughnessBossHpShare),
        base.autoGoldVariance,
        FeedbackTuning.read(props, base.feedback));
  }

  private static double dbl(Properties inputProperties, String dblKey, double d) {
    String property = inputProperties.getProperty(dblKey);
    return property == null || property.isBlank() ? d : Double.parseDouble(property.trim());
  }

  private static int integer(Properties inputProperties, String integerKey, int d) {
    String property = inputProperties.getProperty(integerKey);
    return property == null || property.isBlank() ? d : Integer.parseInt(property.trim());
  }
}
