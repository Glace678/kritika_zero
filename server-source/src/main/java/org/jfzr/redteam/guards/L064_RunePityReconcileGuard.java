/* 【模块职责】提供无状态符文强化保底双表漂移对齐与自愈纯函数判定，统一新旧保底表读口契约。
 * 【上游入口与下游输出】供 RuneEnhancement 抽签前读取保底时单行接线；输入强化等级与新旧表失败次数，输出有效保底与落盘标记。
 * 【线程模型与不变量】无共享可变状态、无 I/O；非法越界一律抛 IllegalArgumentException("Inconsistent pity progress")，高值不降级。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持与 EnhancementJournal.prior(L69-L98) 规则一致，修改后运行 L064_RunePityReconcileGuardTest。
 */

package org.jfzr.redteam.guards;

import org.jfzr.economy.zenith.EnhancementPrd;

public final class L064_RunePityReconcileGuard {
  public static final int MIN_LEVEL = 0;
  public static final int MAX_LEVEL = 20;
  public static final int PRD_EXCLUSIVE_CAP = 15;
  public static final int MIN_LEGACY_MISSES = 0;
  public static final int MAX_LEGACY_MISSES = 10;
  public static final int MIN_PITY_MISSES = 0;
  public static final int MAX_PITY_MISSES = 100;

  private static final String INCONSISTENT_PITY_MESSAGE = "Inconsistent pity progress";

  public record PityDecision(int effectiveMisses, boolean requiresUpwardPersist) {}

  private L064_RunePityReconcileGuard() {}

  /**
   * 依据 EnhancementJournal.prior(L69-L98) 契约对新旧保底计数做纯函数对齐判定：
   * 1. 越界输入严格拒绝并抛出 IllegalArgumentException("Inconsistent pity progress")；
   * 2. Math.min(pityValue, 10) == legacyMisses 时一致，直接返回 pityValue 且无需落盘；
   * 3. pityValue < legacyMisses 时按等级保底上限向上自愈并标记 requiresUpwardPersist = true；
   * 4. pityValue > legacyMisses 时保留高值不降级，无需落盘。
   */
  public static PityDecision reconcilePriorMisses(int level, long pityValue, int legacyMisses) {
    if (level < MIN_LEVEL
        || level > MAX_LEVEL
        || legacyMisses < MIN_LEGACY_MISSES
        || legacyMisses > MAX_LEGACY_MISSES
        || pityValue < MIN_PITY_MISSES
        || pityValue > MAX_PITY_MISSES) {
      throw new IllegalArgumentException(INCONSISTENT_PITY_MESSAGE);
    }
    if (Math.min(pityValue, MAX_LEGACY_MISSES) == legacyMisses) {
      return new PityDecision((int) pityValue, false);
    }
    if (pityValue < legacyMisses) {
      int maxMisses = maxMissesForLevel(level);
      int reconciled = Math.min((int) Math.max(pityValue, legacyMisses), maxMisses);
      return new PityDecision(reconciled, true);
    }
    return new PityDecision((int) pityValue, false);
  }

  /**
   * 当 economy_enhance_pity 尚无记录行（pityValueOrNull == null）时，
   * 沿用 legacyMisses 作为缺省值而不触发误判。
   */
  public static PityDecision reconcilePriorMissesOrDefault(
      int level, Long pityValueOrNull, int legacyMisses) {
    long effectivePity = pityValueOrNull == null ? legacyMisses : pityValueOrNull;
    return reconcilePriorMisses(level, effectivePity, legacyMisses);
  }

  /**
   * 返回指定强化等级允许的保底失败次数上限：
   * level < 15 与 EnhancementPrd.profile(level).cap() - 1 保持一致，level >= 15 上限为 100。
   */
  public static int maxMissesForLevel(int level) {
    if (level < MIN_LEVEL || level > MAX_LEVEL) {
      throw new IllegalArgumentException(INCONSISTENT_PITY_MESSAGE);
    }
    if (level < PRD_EXCLUSIVE_CAP) {
      return EnhancementPrd.profile(level).cap() - 1;
    }
    return MAX_PITY_MISSES;
  }
}
