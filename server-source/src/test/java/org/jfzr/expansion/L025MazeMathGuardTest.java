/* 【模块职责】验证 L025MazeMathGuard 的饱和积分累加防溢出与空 Buff 池安全抽取边界行为。
 * 【上游入口与下游输出】独立运行无资产回归测试，调用 org.jfzr.expansion.l025.L025MazeMathGuard 输出断言结果。
 * 【线程模型与不变量】纯内存单线程测试；验证溢出截断、负数拒绝、空 buffs 无异常及正常配置与原实现 100% 等价。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 L025MazeMathGuard 或接入点时同步编译并执行本测试类。
 */

package org.jfzr.expansion;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.jfzr.expansion.l025.L025MazeMathGuard;
import org.jfzr.world.stage.ParallelMazeRules;

public final class L025MazeMathGuardTest {
  private L025MazeMathGuardTest() {}

  public static void main(String[] args) {
    verifySaturatingAddNormal();
    verifySaturatingAddOverflowAndCap();
    verifySaturatingAddRejectsInvalidInputs();
    verifyConstructorRejectsRollableEmptyBuffPool();
    verifySafeDrawGroupWithLegalEmptyBuffPool();
    verifySafeDrawGroupMatchesOriginalWhenBuffsPresent();
    verifySafeDrawGroupNullChecks();
    System.out.println("l025_maze_math_guard: all checks passed");
  }

  private static void verifySaturatingAddNormal() {
    assertEquals(0, L025MazeMathGuard.saturatingAddPoints(0, 0, 100), "0 + 0");
    assertEquals(35, L025MazeMathGuard.saturatingAddPoints(10, 25, 100), "10 + 25");
    assertEquals(100, L025MazeMathGuard.saturatingAddPoints(60, 40, 100), "exact cap");
    assertEquals(100, L025MazeMathGuard.saturatingAddPoints(60, 50, 100), "exceeds cap");
  }

  private static void verifySaturatingAddOverflowAndCap() {
    assertEquals(
        1000,
        L025MazeMathGuard.saturatingAddPoints(10, Integer.MAX_VALUE, 1000),
        "10 + Integer.MAX_VALUE saturates to maxPoints");
    assertEquals(
        Integer.MAX_VALUE,
        L025MazeMathGuard.saturatingAddPoints(
            Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE),
        "MAX_VALUE + MAX_VALUE saturates to Integer.MAX_VALUE");
    assertEquals(
        100,
        L025MazeMathGuard.saturatingAddPoints(250, 0, 100),
        "currentPoints > maxPoints clamps to maxPoints");
    assertEquals(
        100,
        L025MazeMathGuard.saturatingAddPoints(250, 15, 100),
        "currentPoints > maxPoints with gain clamps to maxPoints");
  }

  private static void verifySaturatingAddRejectsInvalidInputs() {
    expectIllegalArg(
        "negative currentPoints",
        () -> L025MazeMathGuard.saturatingAddPoints(-1, 10, 100));
    expectIllegalArg(
        "MIN_VALUE currentPoints",
        () -> L025MazeMathGuard.saturatingAddPoints(Integer.MIN_VALUE, 10, 100));
    expectIllegalArg(
        "negative gainedPoints",
        () -> L025MazeMathGuard.saturatingAddPoints(10, -1, 100));
    expectIllegalArg(
        "MIN_VALUE gainedPoints",
        () -> L025MazeMathGuard.saturatingAddPoints(10, Integer.MIN_VALUE, 100));
    expectIllegalArg(
        "zero maxPoints",
        () -> L025MazeMathGuard.saturatingAddPoints(10, 5, 0));
    expectIllegalArg(
        "negative maxPoints",
        () -> L025MazeMathGuard.saturatingAddPoints(10, 5, -10));
  }

  private static void verifyConstructorRejectsRollableEmptyBuffPool() {
    expectIllegalArg(
        "ParallelMazeRules.<init> must reject empty buffs when rank can roll buffs",
        () -> buildSampleRules(List.of(), 1.0, new ParallelMazeRules.Range(1, 2)));
  }

  private static void verifySafeDrawGroupWithLegalEmptyBuffPool() {
    ParallelMazeRules zeroChanceRules =
        buildSampleRules(List.of(), 0.0, new ParallelMazeRules.Range(1, 2));
    assertEmptyBuffDrawsMatchOriginal(zeroChanceRules, "buffChance=0.0");

    ParallelMazeRules zeroCountRules =
        buildSampleRules(List.of(), 1.0, new ParallelMazeRules.Range(0, 0));
    assertEmptyBuffDrawsMatchOriginal(zeroCountRules, "buffCount=[0,0]");
  }

  private static void assertEmptyBuffDrawsMatchOriginal(ParallelMazeRules rules, String label) {
    for (long seed = 1L; seed <= 10L; seed++) {
      List<ParallelMazeRules.Draw> expected = rules.drawGroup(new Random(seed));
      List<ParallelMazeRules.Draw> actual =
          L025MazeMathGuard.safeDrawGroup(rules, new Random(seed));
      if (actual.isEmpty()) {
        throw new AssertionError("expected non-empty draws for " + label);
      }
      if (!expected.equals(actual)) {
        throw new AssertionError(
            "safeDrawGroup diverged from rules.drawGroup for " + label + " seed=" + seed);
      }
      for (ParallelMazeRules.Draw draw : actual) {
        if (!draw.buffs().isEmpty()) {
          throw new AssertionError("expected empty buffs list for " + label + ", got " + draw.buffs());
        }
        if (!rules.ranks().containsKey(draw.rank().id())) {
          throw new AssertionError("unexpected rank: " + draw.rank().id());
        }
      }
    }
  }

  private static void verifySafeDrawGroupMatchesOriginalWhenBuffsPresent() {
    ParallelMazeRules rules = buildSampleRules(List.of("BUFF_ATK", "BUFF_SPD", "BUFF_CRIT"));
    for (long seed = 1L; seed <= 20L; seed++) {
      List<ParallelMazeRules.Draw> expected = rules.drawGroup(new Random(seed));
      List<ParallelMazeRules.Draw> actual =
          L025MazeMathGuard.safeDrawGroup(rules, new Random(seed));
      if (!expected.equals(actual)) {
        throw new AssertionError(
            "safeDrawGroup diverged from rules.drawGroup for seed "
                + seed
                + ": expected "
                + expected
                + ", got "
                + actual);
      }
    }
  }

  private static void verifySafeDrawGroupNullChecks() {
    ParallelMazeRules rules = buildSampleRules(List.of("BUFF_ATK"));
    expectNullPointer("null rules", () -> L025MazeMathGuard.safeDrawGroup(null, new Random(1L)));
    expectNullPointer("null random", () -> L025MazeMathGuard.safeDrawGroup(rules, null));
  }

  private static ParallelMazeRules buildSampleRules(List<String> buffs) {
    return buildSampleRules(buffs, 1.0, new ParallelMazeRules.Range(1, 2));
  }

  private static ParallelMazeRules buildSampleRules(
      List<String> buffs, double buffChance, ParallelMazeRules.Range buffCount) {
    Map<Integer, ParallelMazeRules.Step> levels = new LinkedHashMap<>();
    levels.put(
        1, new ParallelMazeRules.Step(70, 1000, "Boss_1", 1000L, 0L, Map.of(), Map.of()));
    Map<Integer, ParallelMazeRules.Kind> kinds = new LinkedHashMap<>();
    kinds.put(1, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(1, 1), 101));
    Map<String, ParallelMazeRules.Rank> ranks = new LinkedHashMap<>();
    ranks.put(
        "NORMAL",
        new ParallelMazeRules.Rank(
            "NORMAL",
            10,
            80,
            buffCount,
            buffChance,
            "Bundle_N",
            null,
            Map.of()));
    ranks.put(
        "ELITE",
        new ParallelMazeRules.Rank(
            "ELITE",
            20,
            20,
            buffCount,
            buffChance,
            "Bundle_E",
            null,
            Map.of()));
    return new ParallelMazeRules(
        levels,
        kinds,
        ranks,
        new ParallelMazeRules.Range(20, 30),
        new ParallelMazeRules.Range(1, 2),
        5.0,
        buffs,
        0.5,
        1,
        0,
        100,
        50,
        1000);
  }

  private static void expectIllegalArg(String label, Runnable action) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    } catch (Throwable other) {
      throw new AssertionError(
          label + " threw " + other.getClass().getName() + " instead of IllegalArgumentException",
          other);
    }
    throw new AssertionError(label + " did not throw IllegalArgumentException");
  }

  private static void expectNullPointer(String label, Runnable action) {
    try {
      action.run();
    } catch (NullPointerException expected) {
      return;
    } catch (Throwable other) {
      throw new AssertionError(
          label + " threw " + other.getClass().getName() + " instead of NullPointerException",
          other);
    }
    throw new AssertionError(label + " did not throw NullPointerException");
  }

  private static void assertEquals(int expected, int actual, String label) {
    if (expected != actual) {
      throw new AssertionError(label + ": expected " + expected + ", got " + actual);
    }
  }
}
