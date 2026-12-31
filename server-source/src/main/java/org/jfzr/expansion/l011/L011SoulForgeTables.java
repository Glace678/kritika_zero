// 【模块职责】定义 L011 灵魂石强化/合成/分解的分品阶曲线、费用表、保底阈值与服务端真随机骰子。
// 【上下游】由 L011SoulForgeService 只读调用，零数据库写入；支持测试注入确定性 LongSupplier。
// 【线程模型与不变量】全静态不可变配置表，天然线程安全；概率采用万分比 [1,10000]，等级上限 15。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整概率或费用后运行 L011SoulForgeAndAntiDupeTest 验证曲线单调性。
package org.jfzr.expansion.l011;

import java.security.SecureRandom;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongSupplier;

/** Immutable vanilla-faithful soul stone forging curves, fees, pity thresholds, and RNG helpers. */
public final class L011SoulForgeTables {
  public static final int MAX_SOUL_LEVEL = 15;
  public static final int MAX_SOUL_CAPACITY = 256;
  public static final int MAX_BATCH_SIZE = 64;
  public static final int RATE_DENOMINATOR = 10_000;

  private static final SecureRandom SECURE_RANDOM = new SecureRandom();
  public static final LongSupplier DEFAULT_RANDOM_SOURCE = SECURE_RANDOM::nextLong;

  // Base success rates (bps) for current level 0..14:
  // +0..+4 guaranteed (10000), +5..+9 step decay, +10..+14 high-tier decay.
  private static final int[] BASE_ENHANCE_RATE_BPS = {
    10_000, 10_000, 10_000, 10_000, 10_000,
    8_500, 7_500, 6_500, 5_500, 4_500,
    3_500, 2_800, 2_200, 1_600, 1_000
  };

  private static final int[] BASE_ENHANCE_PITY = {
    1, 1, 1, 1, 1,
    3, 3, 4, 4, 5,
    6, 6, 7, 8, 10
  };

  private L011SoulForgeTables() {}

  public enum Grade {
    LOW(0, 10_000, 1, 2_000L, 1, "LOW"),
    MIDDLE(1, 9_500, 2, 5_000L, 2, "MIDDLE"),
    HIGH(2, 9_000, 3, 12_000L, 3, "HIGH"),
    RARE(3, 8_500, 4, 25_000L, 5, "RARE"),
    LEGEND(4, 8_000, 6, 50_000L, 8, "LEGEND", "LEGENDARY"),
    MYTH(5, 7_500, 8, 100_000L, 12, "MYTH", "MYTHIC");

    private final int tier;
    private final int rateFactorBps;
    private final int baseEssence;
    private final long baseGold;
    private final int baseDisassembleEssence;
    private final List<String> sqlAliases;

    Grade(
        int tier,
        int rateFactorBps,
        int baseEssence,
        long baseGold,
        int baseDisassembleEssence,
        String... sqlAliases) {
      this.tier = tier;
      this.rateFactorBps = rateFactorBps;
      this.baseEssence = baseEssence;
      this.baseGold = baseGold;
      this.baseDisassembleEssence = baseDisassembleEssence;
      this.sqlAliases = List.of(sqlAliases);
    }

    public int tier() {
      return tier;
    }

    public List<String> sqlAliases() {
      return sqlAliases;
    }

    public Optional<Grade> nextGrade() {
      Grade[] all = values();
      if (tier + 1 >= all.length) {
        return Optional.empty();
      }
      return Optional.of(all[tier + 1]);
    }

    public static Grade parse(String raw) {
      if (raw == null || raw.isBlank()) {
        throw new IllegalArgumentException("Soul grade must not be blank");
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
      Grade grade,
      int currentLevel,
      int successRateBps,
      int essenceCost,
      long goldCost,
      int pityThreshold) {}

  public record CombineRule(
      Grade sourceGrade,
      Grade nextGrade,
      int upgradeRateBps,
      long goldCost,
      int pityThreshold) {}

  public static EnhanceRule enhanceRule(Grade grade, int currentLevel) {
    Objects.requireNonNull(grade, "grade");
    if (currentLevel < 0 || currentLevel >= MAX_SOUL_LEVEL) {
      throw new IllegalArgumentException(
          "Soul level out of enhanceable range [0, 14]: " + currentLevel);
    }
    int baseRate = BASE_ENHANCE_RATE_BPS[currentLevel];
    int rateBps =
        baseRate == RATE_DENOMINATOR
            ? RATE_DENOMINATOR
            : Math.max(500, (baseRate * grade.rateFactorBps) / RATE_DENOMINATOR);
    int essenceCost = grade.baseEssence + (currentLevel * (grade.tier + 1)) / 2;
    long goldCost = Math.multiplyExact(grade.baseGold, currentLevel + 1L);
    int pityThreshold = BASE_ENHANCE_PITY[currentLevel] + (currentLevel >= 5 ? grade.tier / 2 : 0);
    return new EnhanceRule(grade, currentLevel, rateBps, essenceCost, goldCost, pityThreshold);
  }

  public static CombineRule combineRule(Grade sourceGrade) {
    Objects.requireNonNull(sourceGrade, "sourceGrade");
    return switch (sourceGrade) {
      case LOW -> new CombineRule(Grade.LOW, Grade.MIDDLE, 6_000, 10_000L, 3);
      case MIDDLE -> new CombineRule(Grade.MIDDLE, Grade.HIGH, 4_500, 25_000L, 4);
      case HIGH -> new CombineRule(Grade.HIGH, Grade.RARE, 3_000, 60_000L, 5);
      case RARE -> new CombineRule(Grade.RARE, Grade.LEGEND, 2_000, 150_000L, 6);
      case LEGEND -> new CombineRule(Grade.LEGEND, Grade.MYTH, 1_000, 350_000L, 8);
      case MYTH ->
          throw new IllegalArgumentException("MYTH soul stones cannot be combined further");
    };
  }

  public static int disassembleEssence(Grade grade, int level) {
    Objects.requireNonNull(grade, "grade");
    if (level < 0 || level > MAX_SOUL_LEVEL) {
      throw new IllegalArgumentException("Invalid soul level: " + level);
    }
    return grade.baseDisassembleEssence + (level / 3);
  }

  public static boolean rollSuccess(int rateBps, LongSupplier randomSource) {
    Objects.requireNonNull(randomSource, "randomSource");
    if (rateBps <= 0) {
      return false;
    }
    if (rateBps >= RATE_DENOMINATOR) {
      return true;
    }
    int roll = (int) Math.floorMod(randomSource.getAsLong(), RATE_DENOMINATOR);
    return roll < rateBps;
  }

  public static int pickIndex(int bound, LongSupplier randomSource) {
    Objects.requireNonNull(randomSource, "randomSource");
    if (bound <= 0) {
      throw new IllegalArgumentException("Candidate bound must be positive: " + bound);
    }
    if (bound == 1) {
      return 0;
    }
    return (int) Math.floorMod(randomSource.getAsLong(), bound);
  }
}
