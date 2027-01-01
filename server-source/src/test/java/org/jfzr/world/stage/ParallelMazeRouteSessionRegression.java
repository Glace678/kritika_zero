/* 【模块职责】验证 ParallelMazeRules 构造期 Buff 池不变量与 RouteSession 单局防重进、单次 Boss 锁定。
 * 【上游入口与下游输出】直接调用 ParallelMazeRules、Route 与 RouteSession，不依赖外部数据库或在线连接。
 * 【线程模型与不变量】单线程确定性回归；验证单局会话无连续重进、Boss 仅可进入一次且空 Buff 池在可抽 Buff 时快速失败。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 ParallelMazeRules 构造校验或 RouteSession 状态机后重新编译并运行本类 main。
 */

package org.jfzr.world.stage;

import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

public final class ParallelMazeRouteSessionRegression {
  private ParallelMazeRouteSessionRegression() {}

  public static void main(String[] args) throws Exception {
    verifyBuffPoolValidation();
    verifyUnvisitedPriorityAndNonReentrant();
    verifySingleSectorNonReentrant();
    verifyBossSingleEntryLock();
    verifyInputValidationAndStatelessCompat();
    verifyAdjacentKindBoundsAndInitialUnlock();
    verifyDisjointKindUnconfiguredStepRejection();
    verifyStrictEntryBlocksCrossKindAndLegacyDeprecated();
    System.out.println("PARALLEL_MAZE_ROUTE_SESSION_REGRESSION OK");
  }

  private static void verifyBuffPoolValidation() {
    expectIllegalArgument(
        () -> createRules(0.5, new ParallelMazeRules.Range(1, 2), List.of()),
        "empty buff pool with rollable rank must fail");
    expectIllegalArgument(
        () -> createRules(0.5, new ParallelMazeRules.Range(1, 2), List.of("Buff_A", "  ")),
        "blank buff ID must fail");
    expectIllegalArgument(
        () -> createRules(0.0, new ParallelMazeRules.Range(0, 0), List.of(" ")),
        "blank buff ID must fail even when buffChance is zero");

    var noRollRules = createRules(0.0, new ParallelMazeRules.Range(0, 0), List.of());
    require(noRollRules.buffs().isEmpty(), "empty buff pool allowed when buffChance == 0");

    var zeroCountRules = createRules(0.5, new ParallelMazeRules.Range(0, 0), List.of());
    require(zeroCountRules.buffs().isEmpty(), "empty buff pool allowed when buffCount.maximum == 0");

    var validRules = createRules(0.5, new ParallelMazeRules.Range(1, 2), List.of("Buff_A", "Buff_B"));
    var draws = validRules.drawGroup(new Random(7));
    require(!draws.isEmpty(), "valid rules must draw monster groups");
  }

  private static void verifyUnvisitedPriorityAndNonReentrant() {
    var route = createRoute(List.of(sector("S1", false), sector("S2", false), sector("S3", false)));
    var session = route.openSession();
    var rng = new Random(2026);

    require(session.currentSector() == null, "initial currentSector must be null");
    require(session.visitedSectorIds().isEmpty(), "initial visitedSectorIds must be empty");
    require(!session.bossEntered(), "initial bossEntered must be false");

    var firstThree = new HashSet<String>();
    StageGraph.Sector previous = null;
    for (int i = 0; i < 3; i++) {
      var next = session.next(0, rng);
      require(firstThree.add(next.id()), "first 3 draws must cover 3 unique sectors");
      require(session.currentSector().equals(next), "currentSector must track latest draw");
      previous = next;
    }
    require(firstThree.equals(Set.of("S1", "S2", "S3")), "first 3 draws must visit all normal sectors");
    require(session.visitedSectorIds().equals(Set.of("S1", "S2", "S3")), "visitedSectorIds mismatch");

    expectUnsupported(
        () -> session.visitedSectorIds().add("S_NEW"),
        "visitedSectorIds must return an immutable copy");

    for (int i = 0; i < 20; i++) {
      var next = session.next(50, rng);
      require(!next.id().equals(previous.id()), "consecutive sector re-entry detected: " + next.id());
      require(!next.boss(), "must not enter boss before openingPoints");
      previous = next;
    }
  }

  private static void verifySingleSectorNonReentrant() {
    var route = createRoute(List.of(sector("OnlySector", false)));
    var session = route.openSession();
    var rng = new Random(99);

    var first = session.next(0, rng);
    require("OnlySector".equals(first.id()), "first call must return the sole normal sector");
    require(session.visitedSectorIds().equals(Set.of("OnlySector")), "sole sector must be recorded");

    expectIllegalState(
        () -> session.next(99, rng),
        "second normal call on single-sector route must throw IllegalStateException");
  }

  private static void verifyBossSingleEntryLock() {
    var route = createRoute(List.of(sector("S1", false), sector("S2", false)));
    var session = route.openSession();
    var rng = new Random(1337);

    var boss = session.next(100, rng);
    require("SectorBoss".equals(boss.id()), "must return boss when confirmedPoints >= openingPoints");
    require(session.bossEntered(), "bossEntered must be true after entering boss");
    require(session.currentSector().equals(boss), "currentSector must be boss");

    expectIllegalState(
        () -> session.next(100, rng),
        "second call at openingPoints must throw IllegalStateException");
    expectIllegalState(
        () -> session.next(0, rng),
        "second call with lower points must still throw IllegalStateException");
  }

  private static void verifyInputValidationAndStatelessCompat() {
    var route = createRoute(List.of(sector("S1", false), sector("S2", false)));
    var session = route.openSession();
    var rng = new Random(42);

    expectIllegalArgument(
        () -> session.next(-1, rng),
        "negative confirmedPoints must throw IllegalArgumentException");
    expectNullPointer(
        () -> session.next(0, null),
        "null RandomGenerator must throw NullPointerException");

    var statelessBoss = route.next(100, rng);
    var statelessNormal = route.next(0, rng);
    require("SectorBoss".equals(statelessBoss.id()), "stateless Route.next boss compat broken");
    require(!statelessNormal.boss(), "stateless Route.next normal compat broken");
  }

  private static void verifyAdjacentKindBoundsAndInitialUnlock() {
    var adjMaze = createMultiKindMaze(
        Map.of(
            1, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(1, 5), 1),
            2, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(6, 10), 2)),
        1,
        2);

    require(ParallelMazeRules.initialUnlockedStep(adjMaze) == 1, "默认初始层应为 1");
    require(ParallelMazeRules.initialUnlockedStep(adjMaze, 1) == 1, "Kind 1 初始层应为 1");
    require(ParallelMazeRules.initialUnlockedStep(adjMaze, 2) == 6, "Kind 2 初始层应为 6");

    // 相邻类型满层限时通关不得跨入 Kind 2（6..10）
    require(ParallelMazeRules.nextUnlockedStep(adjMaze, 5, true) == 5,
        "Kind 1 满层限时通关必须封顶在 5，不得跨入 Kind 2");
    require(ParallelMazeRules.nextUnlockedStep(adjMaze, 4, true) == 5,
        "Kind 1 4 层限时跳层必须封顶在 5");
    require(ParallelMazeRules.nextUnlockedStep(adjMaze, 3, false) == 4,
        "Kind 1 超时通关应正常推进到 4");
    require(ParallelMazeRules.nextUnlockedStep(adjMaze, 6, true) == 9,
        "Kind 2 6 层限时通关应正常推进到 9");
    require(ParallelMazeRules.nextUnlockedStep(adjMaze, 10, true) == 10,
        "Kind 2 满层限时通关必须封顶在 10");

    // baseClearStep 高于 Kind 1 上限时，默认入口与 Kind 1 均不得越界到 Kind 2
    var highBaseMaze = createMultiKindMaze(
        Map.of(
            1, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(1, 5), 1),
            2, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(6, 10), 2)),
        8,
        1);
    require(ParallelMazeRules.initialUnlockedStep(highBaseMaze) == 5,
        "默认初始层在 baseClearStep=8 时必须被 Kind 1 封顶在 5");
    require(ParallelMazeRules.initialUnlockedStep(highBaseMaze, 1) == 5,
        "Kind 1 初始层在 baseClearStep=8 时必须封顶在 5");
    require(ParallelMazeRules.initialUnlockedStep(highBaseMaze, 2) == 8,
        "Kind 2 初始层在 baseClearStep=8 时应为 8");

    expectIllegalArgument(
        () -> ParallelMazeRules.initialUnlockedStep(adjMaze, 99),
        "未知 kindId 必须抛出 IllegalArgumentException");
  }

  private static void verifyDisjointKindUnconfiguredStepRejection() {
    var disjointMaze = createMultiKindMaze(
        Map.of(
            1, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(1, 50), 1),
            2, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(101, 150), 2)),
        1,
        2);

    require(ParallelMazeRules.initialUnlockedStep(disjointMaze, 1) == 1, "离散 Kind 1 初始层应为 1");
    require(ParallelMazeRules.initialUnlockedStep(disjointMaze, 2) == 101, "离散 Kind 2 初始层应为 101");
    require(ParallelMazeRules.nextUnlockedStep(disjointMaze, 50, true) == 50,
        "离散 Kind 1 满层 50 限时通关必须封顶在 50，不得跨入 101");

    expectIllegalArgument(
        () -> ParallelMazeRules.nextUnlockedStep(disjointMaze, 100, false),
        "离散类型间隙未配置阶梯 100（超时）必须被拒绝");
    expectIllegalArgument(
        () -> ParallelMazeRules.nextUnlockedStep(disjointMaze, 100, true),
        "离散类型间隙未配置阶梯 100（限时）必须被拒绝");
    expectIllegalArgument(
        () -> ParallelMazeRules.nextUnlockedStep(disjointMaze, 0, false),
        "未配置阶梯 0 必须被拒绝");
    expectIllegalArgument(
        () -> ParallelMazeRules.nextUnlockedStep(disjointMaze, -1, false),
        "负值阶梯 -1 必须被拒绝");
  }

  private static void verifyStrictEntryBlocksCrossKindAndLegacyDeprecated() throws Exception {
    var adjMaze = createMultiKindMaze(
        Map.of(
            1, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(1, 5), 1),
            2, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(6, 10), 2)),
        1,
        2);
    int maxUnlockedAfterKind1 = ParallelMazeRules.nextUnlockedStep(adjMaze, 5, true);
    require(maxUnlockedAfterKind1 == 5, "Kind 1 满层通关后解锁上限应保持 5");

    var crossKindCheck = ParallelMazeRules.verifyEntry(
        adjMaze, "TestStageMaze", true, maxUnlockedAfterKind1, 6, 0, false, 100_000L);
    require(!crossKindCheck.allowed(), "8 参 verifyEntry 必须拦截跨类型越界阶梯 6");

    var legalMaxCheck = ParallelMazeRules.verifyEntry(
        adjMaze, "TestStageMaze", true, maxUnlockedAfterKind1, 5, 0, false, 100_000L);
    require(legalMaxCheck.allowed() && legalMaxCheck.verifiedStep() == 5,
        "8 参 verifyEntry 应放行已解锁的 Kind 1 满层 5");

    var disjointMaze = createMultiKindMaze(
        Map.of(
            1, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(1, 50), 1),
            2, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(101, 150), 2)),
        1,
        2);
    var gapCheck = ParallelMazeRules.verifyEntry(
        disjointMaze, "TestStageMaze", true, 150, 100, 0, false, 100_000L);
    require(!gapCheck.allowed(), "8 参 verifyEntry 必须拦截离散间隙未配置阶梯 100");

    Method legacyVerifyEntry = ParallelMazeRules.class.getMethod(
        "verifyEntry",
        StageReferences.Maze.class,
        String.class,
        int.class,
        int.class,
        boolean.class,
        long.class);
    require(legacyVerifyEntry.isAnnotationPresent(Deprecated.class),
        "6 参 verifyEntry 必须标注 @Deprecated");
  }

  private static StageReferences.Maze createMultiKindMaze(
      Map<Integer, ParallelMazeRules.Kind> kinds, int baseClearStep, int bonusSteps) {
    var levels = new LinkedHashMap<Integer, ParallelMazeRules.Step>();
    var step = new ParallelMazeRules.Step(
        10, 100, "", 0, 100, Map.of("Item_Maze_Ticket_01", 1), Map.of());
    for (ParallelMazeRules.Kind kind : kinds.values()) {
      for (int s = kind.steps().minimum(); s <= kind.steps().maximum(); s++) {
        levels.put(s, step);
      }
    }
    var rank = new ParallelMazeRules.Rank(
        "NORMAL", 1, 100, new ParallelMazeRules.Range(0, 0), 0.0, "B1", null, Map.of());
    var rules = new ParallelMazeRules(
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
    var branch = new StageReferences.Branch(
        "TestStageMaze", "SectorBoss", List.of("S1", "S2"), Set.of());
    return new StageReferences.Maze(
        "TestStageMaze", 600, 100, List.of(branch), levels.keySet(), rules);
  }

  private static ParallelMazeRules createRules(
      double buffChance, ParallelMazeRules.Range buffCount, List<String> buffs) {
    var step = new ParallelMazeRules.Step(
        10, 100, "", 0, 100, Map.of("Item_Maze_Ticket_01", 1), Map.of());
    var kind = new ParallelMazeRules.Kind(new ParallelMazeRules.Range(1, 10), 1);
    var rank = new ParallelMazeRules.Rank(
        "NORMAL", 1, 100, buffCount, buffChance, "B1", null, Map.of());
    return new ParallelMazeRules(
        Map.of(1, step),
        Map.of(1, kind),
        Map.of("NORMAL", rank),
        new ParallelMazeRules.Range(1, 2),
        new ParallelMazeRules.Range(1, 2),
        5.0,
        buffs,
        0.5,
        1,
        1,
        1,
        1,
        10);
  }

  private static ParallelMazeRules.Route createRoute(List<StageGraph.Sector> choices) {
    var rules = createRules(0.0, new ParallelMazeRules.Range(0, 0), List.of());
    var boss = sector("SectorBoss", true);
    var branch = new StageReferences.Branch(
        "TestStageMaze",
        boss.id(),
        choices.stream().map(StageGraph.Sector::id).toList(),
        Set.of());
    var maze = new StageReferences.Maze(
        "TestStageMaze", 600, 100, List.of(branch), Set.of(1), rules);
    return new ParallelMazeRules.Route(maze, 1, "TestStageMaze", choices, boss);
  }

  private static StageGraph.Sector sector(String id, boolean boss) {
    return new StageGraph.Sector(
        id, "TestMap", boss, null, null, Map.of(), List.of(), Map.of(), null);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void expectIllegalArgument(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError(message);
  }

  private static void expectIllegalState(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      return;
    }
    throw new AssertionError(message);
  }

  private static void expectNullPointer(Runnable action, String message) {
    try {
      action.run();
    } catch (NullPointerException expected) {
      return;
    }
    throw new AssertionError(message);
  }

  private static void expectUnsupported(Runnable action, String message) {
    try {
      action.run();
    } catch (UnsupportedOperationException expected) {
      return;
    }
    throw new AssertionError(message);
  }
}
