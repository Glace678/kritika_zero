// 【模块职责】统一符文强化 4 参原版部位计费解析与保底计数单调向上自愈守卫胶囊。
// 【上游入口与下游输出】供 RuneEnhancement.apply 单行接线调用；委托 EnhanceService 4 参费用公式与 EnhancementJournal.prior 自愈逻辑。
// 【线程模型与不变量】无状态纯静态方法，复用调用方活跃 SQLite 事务连接；严禁改动原版成功率曲线、神器/宠物费用系数与随机序列。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更部位映射或保底边界后，运行 L081_RuneEnhanceParityTest 与 build.py 复验零偏差。

package org.jfzr.redteam.guards;

import java.sql.SQLException;
import java.util.Locale;
import org.jfzr.balance.EnhanceService;
import org.jfzr.economy.zenith.EnhancementJournal;

/**
 * L081 parity guard capsule aligning {@code RuneEnhancement.apply()} with {@code EnhanceService}:
 * (1) resolves {@code equipPart} to its vanilla numeric part code and delegates to the 4-arg
 * {@code EnhanceService.vanillaEnhanceFee}, eliminating artifact and pet equipment fee arbitrage;
 * (2) delegates pity resolution to {@code EnhancementJournal.prior} without discarding its
 * monotonically self-healed return value.
 */
public final class L081_RuneEnhanceParityGuard {
  private static final int MIN_ENHANCE_LEVEL = 0;
  private static final int MAX_ENHANCE_LEVEL = 20;
  private static final int MIN_LEGACY_MISSES = 0;
  private static final int MAX_LEGACY_MISSES = 10;

  private L081_RuneEnhanceParityGuard() {}

  /**
   * Resolves {@code equipPart} using the exact mapping rules of {@code EnhanceService.equipPartCode}
   * and delegates to the 4-argument {@link EnhanceService#vanillaEnhanceFee(int, String, int, int)}.
   */
  public static int resolveVanillaFeeWithEquipPart(
      int itemLevel, String grade, int curEnh, String equipPart) {
    int partCode = equipPartCode(equipPart);
    return EnhanceService.vanillaEnhanceFee(itemLevel, grade, curEnh, partCode);
  }

  /**
   * Mirrors {@code EnhanceService.equipPartCode(String)}: maps artifact/catalapis/talisman/pet
   * symbolic names and pure-digit strings to their vanilla part codes, returning {@code 0} for
   * blank or unrecognized inputs.
   */
  public static int equipPartCode(String equipPart) {
    if (equipPart == null || equipPart.isBlank()) {
      return 0;
    }
    String key = equipPart.trim().toUpperCase(Locale.ROOT);
    return switch (key) {
      case "AETHERARTIFACT", "ARTIFACT" -> 15;
      case "CATALAPIS" -> 17;
      case "TALISMAN" -> 21;
      default -> parseNumericEquipPart(key);
    };
  }

  /**
   * Resolves prior miss count with monotonic upward self-healing when the unified journal is active.
   * When {@code journal != null}, returns {@code journal.prior(curEnh, legacyMisses)} directly so
   * the reconciled value drives the enhancement roll. When {@code journal == null}, validates
   * {@code curEnh} and {@code legacyMisses} bounds and returns {@code legacyMisses}.
   */
  public static int resolvePriorMissesWithSelfHeal(
      EnhancementJournal journal, int curEnh, int legacyMisses) throws SQLException {
    if (journal != null) {
      return journal.prior(curEnh, legacyMisses);
    }
    if (curEnh < MIN_ENHANCE_LEVEL
        || curEnh > MAX_ENHANCE_LEVEL
        || legacyMisses < MIN_LEGACY_MISSES
        || legacyMisses > MAX_LEGACY_MISSES) {
      throw new IllegalArgumentException("Inconsistent pity progress");
    }
    return legacyMisses;
  }

  private static int parseNumericEquipPart(String key) {
    if (key.startsWith("PET_")) {
      return 27;
    }
    for (int i = 0; i < key.length(); i++) {
      if (!Character.isDigit(key.charAt(i))) {
        return 0;
      }
    }
    try {
      return Integer.parseInt(key);
    } catch (NumberFormatException ignored) {
      return 0;
    }
  }
}
