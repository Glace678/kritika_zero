// 【模块职责】回归验证平行迷宫升序配置阶层索引步进解锁、断档跨段、入场校验与单调持久化契约。
// 【上游入口与下游输出】独立 main 入口覆盖 ParallelMazeRules.nextUnlockedStep、verifyEntry 与 PartyMazeProgressStore。
// 【线程模型与不变量】仅使用临时 SQLite 目录与内存合成配置，测试结束清理临时目录，不触碰生产库或原版 XML。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更迷宫解锁步进或持久化规则后复跑本测试，确认 1..100 与 1001..1020 跨段无回归。

package org.jfzr.world.stage;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.party.PartyMazeProgressStore;

public final class ParallelMazeStepUnlockRegression {
  private static final String MAZE_STAGE = "ParallelMaze_Stage";
  private static final long REQUIRED_DPS = 50_000L;

  private ParallelMazeStepUnlockRegression() {}

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }

  public static void main(String[] args) throws Exception {
    testTwoTierDiscontinuousProgression();
    testSyntheticGapAndContinuousParity();
    testNullMazeSafety();
    testSqlitePersistenceAcrossGap();
    System.out.println("PARALLEL_MAZE_STEP_UNLOCK_REGRESSION OK");
  }

  private static void testTwoTierDiscontinuousProgression() {
    StageReferences.Maze mazeNoBonus = buildTwoTierMaze(1, 0);
    StageReferences.Maze mazeBonus1 = buildTwoTierMaze(0, 1);

    check(ParallelMazeRules.initialUnlockedStep(mazeNoBonus) == 1, "baseClearStep=1 初始解锁应为 1");
    check(ParallelMazeRules.initialUnlockedStep(mazeBonus1) == 1, "baseClearStep=0 初始解锁应回落为 1");

    // 核心跨断档：通关第 100 层跨入 1001..1020
    check(
        ParallelMazeRules.nextUnlockedStep(mazeNoBonus, 100, false) == 1001,
        "bonus=0 超时通关 100 层应解锁 1001");
    check(
        ParallelMazeRules.nextUnlockedStep(mazeNoBonus, 100, true) == 1001,
        "bonus=0 限时通关 100 层应解锁 1001");
    check(
        ParallelMazeRules.nextUnlockedStep(mazeBonus1, 100, false) == 1001,
        "bonus=1 超时通关 100 层应解锁 1001");
    check(
        ParallelMazeRules.nextUnlockedStep(mazeBonus1, 100, true) == 1002,
        "bonus=1 限时通关 100 层应解锁 1002");

    // 跨段前带奖励推进与普通推进
    check(
        ParallelMazeRules.nextUnlockedStep(mazeBonus1, 99, true) == 1001,
        "bonus=1 限时通关 99 层应跨越断档解锁 1001");
    check(
        ParallelMazeRules.nextUnlockedStep(mazeBonus1, 99, false) == 100,
        "bonus=1 超时通关 99 层应解锁 100");

    // 终局最高层封顶不越界
    check(
        ParallelMazeRules.nextUnlockedStep(mazeBonus1, 1020, true) == 1020,
        "限时通关最高层 1020 应封顶在 1020");
    check(
        ParallelMazeRules.nextUnlockedStep(mazeNoBonus, 1020, false) == 1020,
        "超时通关最高层 1020 应封顶在 1020");
    check(
        ParallelMazeRules.nextUnlockedStep(mazeBonus1, 1019, true) == 1020,
        "bonus=1 限时通关 1019 应夹紧至 1020");

    // 防御性输入：断档空洞值与非正层号
    check(
        ParallelMazeRules.nextUnlockedStep(mazeNoBonus, 500, false) == 1001,
        "断档空洞值 500 应先定位左侧最近合法层 100 再步进至 1001");
    check(
        ParallelMazeRules.nextUnlockedStep(mazeBonus1, 500, true) == 1002,
        "断档空洞值 500 在 bonus=1 限时内应步进至 1002");
    check(
        ParallelMazeRules.nextUnlockedStep(mazeNoBonus, 0, false) == 1,
        "clearedStep=0 且 bonus=0 应推进至首个合法层 1");
    check(
        ParallelMazeRules.nextUnlockedStep(mazeBonus1, -5, false) == 1,
        "clearedStep<0 且超时应推进至首个合法层 1");
    check(
        ParallelMazeRules.nextUnlockedStep(mazeBonus1, 0, true) == 2,
        "clearedStep=0 且 bonus=1 限时内应推进至第 2 个合法层 2");

    // verifyEntry 契约核验：已解锁 1001 放行，未配置断档继续拒绝，未解锁 1002 拒绝
    var allow1001 =
        ParallelMazeRules.verifyEntry(
            mazeBonus1, MAZE_STAGE, true, 1001, 1001, 0, false, REQUIRED_DPS);
    check(allow1001.allowed() && allow1001.verifiedStep() == 1001, "已解锁且战力达标的 1001 层应放行");

    for (int invalidStep : new int[] {0, 101, 1000, 1021}) {
      var denied =
          ParallelMazeRules.verifyEntry(
              mazeBonus1, MAZE_STAGE, true, 1020, invalidStep, 0, false, REQUIRED_DPS);
      check(
          !denied.allowed() && "unconfigured parallel maze step".equals(denied.reason()),
          "非法断档层 " + invalidStep + " 必须被 unconfigured parallel maze step 拒绝");
    }

    var locked1002 =
        ParallelMazeRules.verifyEntry(
            mazeBonus1, MAZE_STAGE, true, 1001, 1002, 0, false, REQUIRED_DPS);
    check(
        !locked1002.allowed()
            && "parallel maze step exceeds unlocked limit".equals(locked1002.reason()),
        "超出 maxUnlockedStep 的 1002 层必须被拒绝");
  }

  private static void testSyntheticGapAndContinuousParity() {
    StageReferences.Maze gapMaze = buildCustomStepsMaze(List.of(1, 2, 5), 1, 1);
    check(ParallelMazeRules.nextUnlockedStep(gapMaze, 2, false) == 5, "{1,2,5} 超时通关 2 应解锁 5");
    check(ParallelMazeRules.nextUnlockedStep(gapMaze, 1, true) == 5, "{1,2,5} bonus=1 限时通关 1 应解锁 5");
    check(ParallelMazeRules.nextUnlockedStep(gapMaze, 1, false) == 2, "{1,2,5} 超时通关 1 应解锁 2");
    check(ParallelMazeRules.nextUnlockedStep(gapMaze, 5, true) == 5, "{1,2,5} 通关最高层 5 应封顶在 5");

    StageReferences.Maze continuousNoBonus = buildCustomStepsMaze(List.of(1, 2, 3), 1, 0);
    check(ParallelMazeRules.nextUnlockedStep(continuousNoBonus, 1, true) == 2, "连续 {1,2,3} 1->2");
    check(ParallelMazeRules.nextUnlockedStep(continuousNoBonus, 3, true) == 3, "连续 {1,2,3} 3->3");

    StageReferences.Maze continuousBonus = buildCustomStepsMaze(List.of(1, 2, 3), 0, 1);
    check(ParallelMazeRules.nextUnlockedStep(continuousBonus, 1, true) == 3, "连续 bonus=1 1->3");
    check(ParallelMazeRules.nextUnlockedStep(continuousBonus, 1, false) == 2, "连续 bonus=1 超时 1->2");
  }

  private static void testNullMazeSafety() {
    check(ParallelMazeRules.nextUnlockedStep(null, 100, false) == 0, "null maze 应返回 0");
    check(ParallelMazeRules.initialUnlockedStep(null) == 0, "null maze initialUnlockedStep 应返回 0");
  }

  private static void testSqlitePersistenceAcrossGap() throws Exception {
    StageReferences.Maze mazeNoBonus = buildTwoTierMaze(1, 0);
    StageReferences.Maze mazeBonus1 = buildTwoTierMaze(1, 1);
    Path tmpDir = Files.createTempDirectory("parallel-maze-unlock-");
    Path dbPath = tmpDir.resolve("maze_progress.db");
    try (Database db = new Database(dbPath.toString())) {
      int characterId = 7001;
      PartyMazeProgressStore store = new PartyMazeProgressStore(db);

      int unlocked = store.recordClear(characterId, mazeNoBonus, 100, false, 1_000_000L);
      check(unlocked == 1001, "通关 100 层后 recordClear 应返回 1001，实际=" + unlocked);

      PartyMazeProgressStore reloaded = new PartyMazeProgressStore(db);
      int persisted = reloaded.maxUnlockedStep(characterId, mazeNoBonus);
      check(persisted == 1001, "重载 SQLite 后 maxUnlockedStep 应为 1001，实际=" + persisted);

      int afterLowerClear = reloaded.recordClear(characterId, mazeNoBonus, 50, true, 1_001_000L);
      check(afterLowerClear == 1001, "重打低阶 50 层后进度必须单调保持 1001，实际=" + afterLowerClear);

      PartyMazeProgressStore reloadedAgain = new PartyMazeProgressStore(db);
      check(reloadedAgain.maxUnlockedStep(characterId, mazeNoBonus) == 1001, "再次重载仍应保持 1001");

      int withBonus = reloadedAgain.recordClear(characterId, mazeBonus1, 100, true, 1_002_000L);
      check(withBonus == 1002, "bonus=1 限时通关 100 层后应推进至 1002，实际=" + withBonus);

      PartyMazeProgressStore finalReload = new PartyMazeProgressStore(db);
      check(finalReload.maxUnlockedStep(characterId, mazeBonus1) == 1002, "最终重载应持久化 1002");
    } finally {
      deleteRecursive(tmpDir);
    }
  }

  private static StageReferences.Maze buildTwoTierMaze(int baseClearStep, int bonusSteps) {
    Map<Integer, ParallelMazeRules.Step> levels = new LinkedHashMap<>();
    for (int step = 1; step <= 100; step++) {
      levels.put(step, makeStep(step));
    }
    for (int step = 1001; step <= 1020; step++) {
      levels.put(step, makeStep(step));
    }
    Map<Integer, ParallelMazeRules.Kind> kinds =
        Map.of(
            1, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(1, 100), 1),
            2, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(1001, 1020), 2));
    return buildMaze(levels, kinds, baseClearStep, bonusSteps);
  }

  private static StageReferences.Maze buildCustomStepsMaze(
      List<Integer> stepIds, int baseClearStep, int bonusSteps) {
    Map<Integer, ParallelMazeRules.Step> levels = new LinkedHashMap<>();
    int maxStep = 1;
    for (int step : stepIds) {
      levels.put(step, makeStep(step));
      if (step > maxStep) {
        maxStep = step;
      }
    }
    Map<Integer, ParallelMazeRules.Kind> kinds =
        Map.of(1, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(1, maxStep), 1));
    return buildMaze(levels, kinds, baseClearStep, bonusSteps);
  }

  private static ParallelMazeRules.Step makeStep(int step) {
    long dps = step >= 1001 ? REQUIRED_DPS : 0L;
    return new ParallelMazeRules.Step(Math.min(99, Math.max(1, step)), 100, "", dps, 0L, Map.of(), Map.of());
  }

  private static StageReferences.Maze buildMaze(
      Map<Integer, ParallelMazeRules.Step> levels,
      Map<Integer, ParallelMazeRules.Kind> kinds,
      int baseClearStep,
      int bonusSteps) {
    var rank =
        new ParallelMazeRules.Rank(
            "NORMAL", 1, 100, new ParallelMazeRules.Range(0, 0), 0.0, "B1", null, Map.of());
    var rules =
        new ParallelMazeRules(
            levels,
            kinds,
            Map.of("NORMAL", rank),
            new ParallelMazeRules.Range(1, 2),
            new ParallelMazeRules.Range(1, 2),
            5.0,
            List.of(),
            0.5,
            baseClearStep,
            bonusSteps,
            1,
            1,
            10);
    var branch =
        new StageReferences.Branch("MazeSourceStage", "BossSector", List.of("S1", "S2"), Set.of());
    return new StageReferences.Maze(MAZE_STAGE, 600, 100, List.of(branch), levels.keySet(), rules);
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
