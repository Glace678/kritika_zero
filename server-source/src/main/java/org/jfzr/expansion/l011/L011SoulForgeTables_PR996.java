// 【模块职责】定义 L011 灵魂石强化（0x0BA8）、3合1升品合成（0x24FC）与分解（0x3913）的原版分阶概率、费用与保底配置表。
// 【上下游】由 L011SoulForgeService_PR996 读取规则与随机源；不访问数据库或修改存量共享代码。
// 【线程模型与不变量】纯不可变配置与无状态计算，默认采用 SecureRandom 服务端真随机；万分比范围 [0,10000]，等级范围 [0,15]。
// 【验证入口】编译后运行 org.jfzr.expansion.L011SoulForgeAndAntiDupeTest_PR996 与 LoopG07CollectionSoulRegression。
package org.jfzr.expansion.l011;

import java.security.SecureRandom;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.LongSupplier;

/** Original-faithful Kritika soul enhancement, synthesis upgrade, and disassemble tables. */
public final class L011SoulForgeTables_PR996 {
  public static final int MAX_SOUL_LEVEL = 15;
  public static final int BASIS_POINTS = 10_000;
  public static final int COMBINE_MATERIAL_COUNT = 3;

  private static final SecureRandom SECURE_RANDOM = new SecureRandom();
  private static final LongSupplier DEFAULT_RANDOM_SOURCE = SECURE_RANDOM::nextLong;

  // Base enhancement success rates in basis points for current levels 0..14.
  // +0..+4: 100%, +5..+9: tiered decay, +10..+14: high-tier decay.
  private static final int[] BASE_ENHANCE_RATE_BPS = {
    10_000, 10_000, 10_000, 10_000, 10_000,
    8_500, 7_500, 6_500, 5_500, 4_500,
    3_500, 2_800, 2_200, 1_600, 1_000
  };

  // Base P9_Essence cost for current levels 0..14 (increases monotonically with level).
  private static final int[] BASE_ENHANCE_ESSENCE = {
    1, 1, 2, 2, 3,
    4, 5, 6, 8, 10,
    12, 15, 18, 22, 26
  };

  // Base gold cost for current levels 0..14 before grade multiplier.
  private static final long[] BASE_ENHANCE_GOLD = {
    1_000L, 1_500L, 2_000L, 2_500L, 3_500L,
    5_000L, 7_000L, 9_500L, 12_500L, 16_000L,
    22_000L, 30_000L, 40_000L, 55_000L, 75_000L
  };

  // Base pity failure threshold for current levels 0..14.
  // Once fail_count >= pityThreshold, the next attempt is 100% guaranteed.
  private static final int[] BASE_ENHANCE_PITY = {
    1, 1, 1, 1, 1,
    2, 3, 3, 4, 5,
    6, 7, 8, 9, 10
  };

  private L011SoulForgeTables_PR996() {}

  public enum SoulGrade {
    LOW(0, 1, 7_500, 5_000L, 2, "LOW"),
    MIDDLE(1, 2, 6_000, 12_000L, 3, "MIDDLE"),
    HIGH(2, 3, 4_500, 25_000L, 4, "HIGH"),
    RARE(3, 5, 3_000, 50_000L, 5, "RARE"),
    LEGEND(4, 8, 2_000, 100_000L, 6, "LEGEND", "LEGENDARY"),
    MYTH(5, 12, 0, 0L, 0, "MYTH", "MYTHIC");

    private final int tierIndex;
    private final int goldMultiplier;
    private final int combineUpgradeRateBps;
    private final long combineGoldCost;
    private final int combinePityThreshold;
    private final List<String> sqlAliases;

    SoulGrade(
        int tierIndex,
        int goldMultiplier,
        int combineUpgradeRateBps,
        long combineGoldCost,
        int combinePityThreshold,
        String... sqlAliases) {
      this.tierIndex = tierIndex;
      this.goldMultiplier = goldMultiplier;
      this.combineUpgradeRateBps = combineUpgradeRateBps;
      this.combineGoldCost = combineGoldCost;
      this.combinePityThreshold = combinePityThreshold;
      this.sqlAliases = List.of(sqlAliases);
    }

    public int tierIndex() {
      return tierIndex;
    }

    public int goldMultiplier() {
      return goldMultiplier;
    }

    public List<String> sqlAliases() {
      return sqlAliases;
    }

    public Optional<SoulGrade> nextGrade() {
      SoulGrade[] all = values();
      int next = ordinal() + 1;
      if (next >= all.length) {
        return Optional.empty();
      }
      return Optional.of(all[next]);
    }

    public static SoulGrade parse(String raw) {
      if (raw == null || raw.isBlank()) {
        throw new IllegalArgumentException("Soul grade is blank");
      }
      String normalized = raw.trim().toUpperCase(Locale.ROOT);
      return switch (normalized) {
        case "LOW" -> LOW;
        case "MIDDLE" -> MIDDLE;
        case "HIGH" -> HIGH;
        case "RARE" -> RARE;
        case "LEGEND", "LEGENDARY" -> LEGEND;
        case "MYTH", "MYTHIC" -> MYTH;
        default -> throw new IllegalArgumentException("Unsupported soul grade: " + raw);
      };
    }
  }

  public record EnhanceRule(
      SoulGrade grade,
      int currentLevel,
      int successRateBps,
      int essenceCost,
      long goldCost,
      int pityThreshold) {}

  public record CombineRule(
      SoulGrade sourceGrade,
      SoulGrade targetGrade,
      int upgradeRateBps,
      long goldCost,
      int pityThreshold) {}

  public static LongSupplier secureRandomSupplier() {
    return DEFAULT_RANDOM_SOURCE;
  }

  public static EnhanceRule enhanceRule(SoulGrade grade, int currentLevel) {
    if (grade == null) {
      throw new IllegalArgumentException("Soul grade is required");
    }
    if (currentLevel < 0 || currentLevel >= MAX_SOUL_LEVEL) {
      throw new IllegalArgumentException(
          "Enhanceable soul level must be in [0, " + (MAX_SOUL_LEVEL - 1) + "]: " + currentLevel);
    }
    int baseRate = BASE_ENHANCE_RATE_BPS[currentLevel];
    int rateBps = adjustEnhanceRate(baseRate, grade, currentLevel);
    int essenceCost = BASE_ENHANCE_ESSENCE[currentLevel] + grade.tierIndex();
    long goldCost = Math.multiplyExact(BASE_ENHANCE_GOLD[currentLevel], grade.goldMultiplier());
    int pityThreshold = adjustEnhancePity(BASE_ENHANCE_PITY[currentLevel], grade, currentLevel);
    return new EnhanceRule(grade, currentLevel, rateBps, essenceCost, goldCost, pityThreshold);
  }

  public static CombineRule combineRule(SoulGrade sourceGrade) {
    if (sourceGrade == null) {
      throw new IllegalArgumentException("Source soul grade is required");
    }
    SoulGrade target =
        sourceGrade
            .nextGrade()
            .orElseThrow(
                () ->
                    new IllegalArgumentException(
                        "Max-grade soul cannot be combined further: " + sourceGrade));
    return new CombineRule(
        sourceGrade,
        target,
        sourceGrade.combineUpgradeRateBps,
        sourceGrade.combineGoldCost,
        sourceGrade.combinePityThreshold);
  }

  public static int disassembleEssenceYield(SoulGrade grade, int level) {
    if (grade == null) {
      throw new IllegalArgumentException("Soul grade is required");
    }
    if (level < 0 || level > MAX_SOUL_LEVEL) {
      throw new IllegalArgumentException("Soul level out of bounds: " + level);
    }
    return 1 + grade.tierIndex() + (level / 5);
  }

  public static int rollBasisPoints(LongSupplier randomSource) {
    if (randomSource == null) {
      throw new IllegalArgumentException("Random source is required");
    }
    return (int) Math.floorMod(randomSource.getAsLong(), BASIS_POINTS);
  }

  public static int pickIndex(LongSupplier randomSource, int bound) {
    if (randomSource == null || bound <= 0) {
      throw new IllegalArgumentException("Valid random source and positive bound are required");
    }
    return (int) Math.floorMod(randomSource.getAsLong(), bound);
  }

  private static int adjustEnhanceRate(int baseRate, SoulGrade grade, int currentLevel) {
    if (currentLevel < 5) {
      return BASIS_POINTS;
    }
    int penalty = grade.tierIndex() * 150;
    return Math.max(500, baseRate - penalty);
  }

  private static int adjustEnhancePity(int basePity, SoulGrade grade, int currentLevel) {
    if (currentLevel < 5) {
      return 1;
    }
    return basePity + (grade.tierIndex() / 2);
  }
}
