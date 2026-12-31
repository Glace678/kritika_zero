/* 【模块职责】L064 符文保底自愈守卫胶囊的定向回归测试。
 * 【上游入口与下游输出】直接调用 L064_RunePityReconcileGuard 纯函数接口，断言与 EnhancementJournal.prior 契约完全一致。
 * 【线程模型与不变量】单线程纯内存无 I/O 执行；覆盖向上自愈、高值保留、上限钳制、缺省行回退及越界拒绝。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后编译运行本类，全部断言通过且退出码为 0。
 */

package org.jfzr.redteam.fuzz;

import org.jfzr.economy.zenith.EnhancementPrd;
import org.jfzr.redteam.guards.L064_RunePityReconcileGuard;
import org.jfzr.redteam.guards.L064_RunePityReconcileGuard.PityDecision;

public final class L064_RunePityReconcileGuardTest {
  private static int passed = 0;

  private L064_RunePityReconcileGuardTest() {}

  public static void main(String[] args) {
    testProbe4UpwardSelfHeal();
    testUpwardSelfHealRespectsLevelCap();
    testHighPityConsistentBeyondLegacyMirror();
    testPreserveHigherPityWithoutDowngrade();
    testMissingPityRowDefaultsToLegacy();
    testInvalidBoundsRejected();
    testMaxMissesParityAcrossAllLevels();
    System.out.println("L064_RunePityReconcileGuardTest PASS: assertions=" + passed);
  }

  private static void testProbe4UpwardSelfHeal() {
    PityDecision decision = L064_RunePityReconcileGuard.reconcilePriorMisses(10, 2L, 4);
    check(
        decision.effectiveMisses() == 4,
        "PROBE 4 (level=10, pity=2, legacy=4) expected effectiveMisses=4, got "
            + decision.effectiveMisses());
    check(
        decision.requiresUpwardPersist(),
        "PROBE 4 (level=10, pity=2, legacy=4) expected requiresUpwardPersist=true");
  }

  private static void testUpwardSelfHealRespectsLevelCap() {
    // level=8 的 PRD cap=4，最大失败次数为 3，legacy=6 向上对齐时不得突破 3
    PityDecision clampedLow = L064_RunePityReconcileGuard.reconcilePriorMisses(8, 1L, 6);
    check(
        clampedLow.effectiveMisses() == 3,
        "level=8 cap-1 expected 3, got " + clampedLow.effectiveMisses());
    check(clampedLow.requiresUpwardPersist(), "level=8 upward heal should require persist");

    // level=0 的 PRD cap=1，最大失败次数为 0
    PityDecision clampedZero = L064_RunePityReconcileGuard.reconcilePriorMisses(0, 0L, 2);
    check(
        clampedZero.effectiveMisses() == 0,
        "level=0 cap-1 expected 0, got " + clampedZero.effectiveMisses());
    check(clampedZero.requiresUpwardPersist(), "level=0 upward heal should require persist");

    // level=15 及以上上限为 100
    PityDecision highLevelHeal = L064_RunePityReconcileGuard.reconcilePriorMisses(15, 3L, 8);
    check(
        highLevelHeal.effectiveMisses() == 8,
        "level=15 upward heal expected 8, got " + highLevelHeal.effectiveMisses());
    check(highLevelHeal.requiresUpwardPersist(), "level=15 upward heal should require persist");
  }

  private static void testHighPityConsistentBeyondLegacyMirror() {
    PityDecision decision = L064_RunePityReconcileGuard.reconcilePriorMisses(15, 15L, 10);
    check(
        decision.effectiveMisses() == 15,
        "level=15, pity=15, legacy=10 expected effectiveMisses=15, got "
            + decision.effectiveMisses());
    check(
        !decision.requiresUpwardPersist(),
        "level=15, pity=15, legacy=10 is consistent and should not require persist");

    PityDecision exactMatch = L064_RunePityReconcileGuard.reconcilePriorMisses(10, 4L, 4);
    check(exactMatch.effectiveMisses() == 4, "exact match expected 4");
    check(!exactMatch.requiresUpwardPersist(), "exact match should not require persist");
  }

  private static void testPreserveHigherPityWithoutDowngrade() {
    PityDecision decision = L064_RunePityReconcileGuard.reconcilePriorMisses(10, 6L, 2);
    check(
        decision.effectiveMisses() == 6,
        "level=10, pity=6, legacy=2 expected preserve 6, got " + decision.effectiveMisses());
    check(
        !decision.requiresUpwardPersist(),
        "level=10, pity=6, legacy=2 should not require upward persist");

    PityDecision highTier = L064_RunePityReconcileGuard.reconcilePriorMisses(16, 25L, 3);
    check(
        highTier.effectiveMisses() == 25,
        "level=16, pity=25, legacy=3 expected preserve 25, got " + highTier.effectiveMisses());
    check(!highTier.requiresUpwardPersist(), "level=16 preserve high pity should not persist");
  }

  private static void testMissingPityRowDefaultsToLegacy() {
    PityDecision missingRow =
        L064_RunePityReconcileGuard.reconcilePriorMissesOrDefault(10, null, 4);
    check(
        missingRow.effectiveMisses() == 4,
        "missing pity row should default to legacy=4, got " + missingRow.effectiveMisses());
    check(
        !missingRow.requiresUpwardPersist(),
        "missing pity row defaulting to legacy should not require upward persist");

    expectIllegalArgument(
        () -> L064_RunePityReconcileGuard.reconcilePriorMissesOrDefault(10, null, 11),
        "missing pity row with invalid legacy=11");
  }

  private static void testInvalidBoundsRejected() {
    expectIllegalArgument(
        () -> L064_RunePityReconcileGuard.reconcilePriorMisses(-1, 2L, 2), "level=-1");
    expectIllegalArgument(
        () -> L064_RunePityReconcileGuard.reconcilePriorMisses(21, 2L, 2), "level=21");
    expectIllegalArgument(
        () -> L064_RunePityReconcileGuard.reconcilePriorMisses(10, 2L, -1), "legacy=-1");
    expectIllegalArgument(
        () -> L064_RunePityReconcileGuard.reconcilePriorMisses(10, 2L, 11), "legacy=11");
    expectIllegalArgument(
        () -> L064_RunePityReconcileGuard.reconcilePriorMisses(10, -1L, 0), "pity=-1");
    expectIllegalArgument(
        () -> L064_RunePityReconcileGuard.reconcilePriorMisses(10, 101L, 10), "pity=101");
  }

  private static void testMaxMissesParityAcrossAllLevels() {
    for (int level = 0; level <= 20; level++) {
      int expected = level < 15 ? EnhancementPrd.profile(level).cap() - 1 : 100;
      int actual = L064_RunePityReconcileGuard.maxMissesForLevel(level);
      check(
          actual == expected,
          "maxMissesForLevel(" + level + ") expected " + expected + ", got " + actual);
    }
    expectIllegalArgument(() -> L064_RunePityReconcileGuard.maxMissesForLevel(-1), "max level=-1");
    expectIllegalArgument(() -> L064_RunePityReconcileGuard.maxMissesForLevel(21), "max level=21");
  }

  private static void expectIllegalArgument(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException ex) {
      check(
          "Inconsistent pity progress".equals(ex.getMessage()),
          label + " expected message 'Inconsistent pity progress', got '" + ex.getMessage() + "'");
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for " + label);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    passed++;
  }
}
