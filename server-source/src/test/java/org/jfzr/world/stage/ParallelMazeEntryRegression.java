/* 【模块职责】定向回归验证 ParallelMazeRules 的层号区间解锁上限、跳层拦截与空规则失败关闭契约。
 * 【上游入口与下游输出】独立 main 入口直接调用 ParallelMazeRules.kindForStep、maxUnlockedStep 与 verifyEntry 重载。
 * 【线程模型与不变量】纯内存无状态单元测试；覆盖单区间、双不连续 Kind 区间、溢出/负值保护及 6 参向后兼容。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 ParallelMazeRules 准入语义后须重跑本测试与 DungeonEntryResourceLimitsRegression。
 */

package org.jfzr.world.stage;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.world.stage.ParallelMazeRules.EntryCheck;
import org.jfzr.world.stage.ParallelMazeRules.Kind;
import org.jfzr.world.stage.ParallelMazeRules.Range;
import org.jfzr.world.stage.ParallelMazeRules.Rank;
import org.jfzr.world.stage.ParallelMazeRules.Step;

public final class ParallelMazeEntryRegression {
  private static final String MAZE_STAGE = "ParallelMaze_01";
  private static final String NORMAL_STAGE = "NormalStage";

  private ParallelMazeEntryRegression() {}

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }

  public static void main(String[] args) {
    testScenarioAStepSkipAndOverflow();
    testScenarioBDisjointKindRanges();
    testScenarioCNullRulesFailClosedAndInputGuards();
    testScenarioDSixArgBackwardCompatibility();
    System.out.println("PARALLEL_MAZE_ENTRY_REGRESSION OK");
  }

  private static void testScenarioAStepSkipAndOverflow() {
    var maze = buildMaze(
        Map.of(1, new Kind(new Range(1, 10), 1)),
        new int[] {1, 2, 3, 5, 10},
        1,
        1);

    EntryCheck s1At0 = ParallelMazeRules.verifyEntry(maze, MAZE_STAGE, true, 1, 0, 0, false, 1000L);
    check(s1At0.allowed() && "ok".equals(s1At0.reason()) && s1At0.verifiedStep() == 1,
        "step 1 at highestCleared=0 must be allowed, got " + s1At0);

    EntryCheck s2At0 = ParallelMazeRules.verifyEntry(maze, MAZE_STAGE, true, 2, 0, 0, false, 1000L);
    check(!s2At0.allowed() && "parallel maze step not unlocked".equals(s2At0.reason()),
        "step 2 at highestCleared=0 must be rejected as not unlocked, got " + s2At0);

    EntryCheck s5At0 = ParallelMazeRules.verifyEntry(maze, MAZE_STAGE, true, 5, 0, 0, false, 1000L);
    check(!s5At0.allowed() && "parallel maze step not unlocked".equals(s5At0.reason()),
        "step 5 at highestCleared=0 must be rejected as not unlocked, got " + s5At0);

    EntryCheck s2At1 = ParallelMazeRules.verifyEntry(maze, MAZE_STAGE, true, 2, 1, 0, false, 1000L);
    check(s2At1.allowed() && "ok".equals(s2At1.reason()) && s2At1.verifiedStep() == 2,
        "step 2 at highestCleared=1 must be allowed, got " + s2At1);

    EntryCheck s3At1 = ParallelMazeRules.verifyEntry(maze, MAZE_STAGE, true, 3, 1, 0, false, 1000L);
    check(!s3At1.allowed() && "parallel maze step not unlocked".equals(s3At1.reason()),
        "step 3 at highestCleared=1 must be rejected as not unlocked, got " + s3At1);

    check(maze.rules().maxUnlockedStep(10, Integer.MAX_VALUE) == 10,
        "highestCleared=Integer.MAX_VALUE must cap at range max without overflow");
    EntryCheck s10AtMax = ParallelMazeRules.verifyEntry(
        maze, MAZE_STAGE, true, 10, Integer.MAX_VALUE, 0, false, 1000L);
    check(s10AtMax.allowed() && s10AtMax.verifiedStep() == 10,
        "step 10 at highestCleared=Integer.MAX_VALUE must be allowed, got " + s10AtMax);

    var overflowBonusMaze = buildMaze(
        Map.of(1, new Kind(new Range(1, 10), 1)),
        new int[] {1, 10},
        1,
        Integer.MAX_VALUE);
    check(overflowBonusMaze.rules().maxUnlockedStep(10, 1) == 10,
        "bonusSteps=Integer.MAX_VALUE must saturate and cap at range max");

    boolean threwNegative = false;
    try {
      maze.rules().maxUnlockedStep(1, -1);
    } catch (IllegalArgumentException expected) {
      threwNegative = true;
    }
    check(threwNegative, "maxUnlockedStep must throw IllegalArgumentException for negative highestClearedStep");

    EntryCheck lowDps = ParallelMazeRules.verifyEntry(maze, MAZE_STAGE, true, 1, 0, 0, false, 50L);
    check(!lowDps.allowed() && "insufficient combat power for maze step".equals(lowDps.reason()),
        "insufficient combat power must still be rejected, got " + lowDps);
  }

  private static void testScenarioBDisjointKindRanges() {
    var kinds = new LinkedHashMap<Integer, Kind>();
    kinds.put(1, new Kind(new Range(1, 100), 1));
    kinds.put(2, new Kind(new Range(1001, 1020), 2));
    var maze = buildMaze(kinds, new int[] {1, 50, 100, 1001, 1002, 1020}, 1, 1);

    check(maze.rules().kindForStep(50).abilitySet() == 1, "step 50 must map to Kind 1");
    check(maze.rules().kindForStep(1001).abilitySet() == 2, "step 1001 must map to Kind 2");

    check(maze.rules().maxUnlockedStep(1001, 50) == 1001,
        "Kind 2 with highestCleared=50 must unlock Kind 2 lower bound 1001");
    EntryCheck s1001At50 = ParallelMazeRules.verifyEntry(
        maze, MAZE_STAGE, true, 1001, 50, 0, false, 1000L);
    check(s1001At50.allowed() && s1001At50.verifiedStep() == 1001,
        "step 1001 at highestCleared=50 must be allowed, got " + s1001At50);

    EntryCheck s1002At50 = ParallelMazeRules.verifyEntry(
        maze, MAZE_STAGE, true, 1002, 50, 0, false, 1000L);
    check(!s1002At50.allowed() && "parallel maze step not unlocked".equals(s1002At50.reason()),
        "step 1002 at highestCleared=50 must be rejected, got " + s1002At50);

    EntryCheck s1002At1001 = ParallelMazeRules.verifyEntry(
        maze, MAZE_STAGE, true, 1002, 1001, 0, false, 1000L);
    check(s1002At1001.allowed() && s1002At1001.verifiedStep() == 1002,
        "step 1002 at highestCleared=1001 must be allowed, got " + s1002At1001);

    check(maze.rules().maxUnlockedStep(100, 1001) == 100,
        "Kind 1 with highestCleared=1001 (>= max 100) must unlock full Kind 1 range up to 100");
  }

  private static void testScenarioCNullRulesFailClosedAndInputGuards() {
    EntryCheck nullMazeKnownStep0 = ParallelMazeRules.verifyEntry(
        null, MAZE_STAGE, true, 0, 0, 0, false, 0L);
    check(!nullMazeKnownStep0.allowed()
            && "parallel maze rules unavailable".equals(nullMazeKnownStep0.reason()),
        "null maze + knownMazeStage=true + step=0 must fail closed, got " + nullMazeKnownStep0);

    EntryCheck nullMazeKnownStep1 = ParallelMazeRules.verifyEntry(
        null, MAZE_STAGE, true, 1, 0, 0, false, 1000L);
    check(!nullMazeKnownStep1.allowed()
            && "parallel maze rules unavailable".equals(nullMazeKnownStep1.reason()),
        "null maze + knownMazeStage=true + step=1 must fail closed, got " + nullMazeKnownStep1);

    EntryCheck nullMazeNormalStep0 = ParallelMazeRules.verifyEntry(
        null, NORMAL_STAGE, false, 0, 0, 0, false, 0L);
    check(nullMazeNormalStep0.allowed() && "non-maze".equals(nullMazeNormalStep0.reason()),
        "null maze + knownMazeStage=false + normal stage + step=0 must allow non-maze, got "
            + nullMazeNormalStep0);

    EntryCheck nullMazeNormalStep1 = ParallelMazeRules.verifyEntry(
        null, NORMAL_STAGE, false, 1, 0, 0, false, 0L);
    check(!nullMazeNormalStep1.allowed()
            && "parallel maze step on non-maze stage".equals(nullMazeNormalStep1.reason()),
        "null maze + knownMazeStage=false + step=1 must reject, got " + nullMazeNormalStep1);

    EntryCheck emptyStage = ParallelMazeRules.verifyEntry(null, "", false, 0, 0, 0, false, 0L);
    check(!emptyStage.allowed() && "invalid stage id".equals(emptyStage.reason()),
        "empty stageId must be rejected, got " + emptyStage);

    EntryCheck nullStage = ParallelMazeRules.verifyEntry(null, null, false, 0, 0, 0, false, 0L);
    check(!nullStage.allowed() && "invalid stage id".equals(nullStage.reason()),
        "null stageId must be rejected, got " + nullStage);

    EntryCheck negAffix = ParallelMazeRules.verifyEntry(
        null, NORMAL_STAGE, false, 0, 0, -1, false, 0L);
    check(!negAffix.allowed() && "negative affix level".equals(negAffix.reason()),
        "negative affix must be rejected, got " + negAffix);

    EntryCheck negCleared = ParallelMazeRules.verifyEntry(
        null, NORMAL_STAGE, false, 0, -1, 0, false, 0L);
    check(!negCleared.allowed() && "negative highest cleared step".equals(negCleared.reason()),
        "negative highestClearedStep must be rejected, got " + negCleared);

    var maze = buildMaze(Map.of(1, new Kind(new Range(1, 10), 1)), new int[] {1}, 1, 1);
    EntryCheck mismatch = ParallelMazeRules.verifyEntry(
        maze, "DifferentMazeStage", true, 1, 0, 0, false, 1000L);
    check(!mismatch.allowed() && "parallel maze stage mismatch".equals(mismatch.reason()),
        "knownMazeStage with mismatched stageId must be rejected, got " + mismatch);
  }

  private static void testScenarioDSixArgBackwardCompatibility() {
    var maze = buildMaze(
        Map.of(1, new Kind(new Range(1, 10), 1)),
        new int[] {1, 5},
        1,
        1);

    EntryCheck s1 = ParallelMazeRules.verifyEntry(maze, MAZE_STAGE, 1, 0, false, 1000L);
    check(s1.allowed() && "ok".equals(s1.reason()) && s1.verifiedStep() == 1,
        "6-arg verifyEntry step=1 must be allowed, got " + s1);

    EntryCheck s5 = ParallelMazeRules.verifyEntry(maze, MAZE_STAGE, 5, 0, false, 1000L);
    check(!s5.allowed() && "parallel maze step not unlocked".equals(s5.reason()),
        "6-arg verifyEntry step=5 must be rejected as not unlocked, got " + s5);

    EntryCheck nonMaze = ParallelMazeRules.verifyEntry(maze, NORMAL_STAGE, 0, 0, false, 0L);
    check(nonMaze.allowed() && "non-maze".equals(nonMaze.reason()),
        "6-arg verifyEntry on normal stage step=0 must remain allowed, got " + nonMaze);
  }

  private static StageReferences.Maze buildMaze(
      Map<Integer, Kind> kinds, int[] stepKeys, int baseClearStep, int bonusSteps) {
    var levels = new LinkedHashMap<Integer, Step>();
    for (int key : stepKeys) {
      levels.put(key, new Step(10, 100, "", 100L, 0L, Map.of(), Map.of()));
    }
    var ranks = Map.of(
        "NORMAL",
        new Rank("NORMAL", 1, 100, new Range(0, 0), 0.0, "B1", null, Map.of()));
    var rules = new ParallelMazeRules(
        levels,
        kinds,
        ranks,
        new Range(1, 2),
        new Range(1, 2),
        5.0,
        List.of(),
        0.5,
        baseClearStep,
        bonusSteps,
        1,
        1,
        10);
    var branch = new StageReferences.Branch(MAZE_STAGE, "Boss", List.of("Sector01"), Set.of());
    return new StageReferences.Maze(MAZE_STAGE, 600, 100, List.of(branch), levels.keySet(), rules);
  }
}
