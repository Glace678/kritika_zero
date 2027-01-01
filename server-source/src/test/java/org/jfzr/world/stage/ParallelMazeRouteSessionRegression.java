/* 【模块职责】验证 ParallelMazeRules 构造期 Buff 池不变量与 RouteSession 单局防重进、单次 Boss 锁定。
 * 【上游入口与下游输出】直接调用 ParallelMazeRules、Route 与 RouteSession，不依赖外部数据库或在线连接。
 * 【线程模型与不变量】单线程确定性回归；验证单局会话无连续重进、Boss 仅可进入一次且空 Buff 池在可抽 Buff 时快速失败。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 ParallelMazeRules 构造校验或 RouteSession 状态机后重新编译并运行本类 main。
 */

package org.jfzr.world.stage;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

public final class ParallelMazeRouteSessionRegression {
  private ParallelMazeRouteSessionRegression() {}

  public static void main(String[] args) {
    verifyBuffPoolValidation();
    verifyDuplicateRouteChoiceRejected();
    verifyUnvisitedPriorityAndNonReentrant();
    verifyTwoSectorExhaustionBlocksPingPong();
    verifySingleSectorNonReentrant();
    verifyPointsMonotonicity();
    verifyExplicitBranchChoice();
    verifyBossSingleEntryLock();
    verifyInputValidationAndStatelessCompat();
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

  private static void verifyDuplicateRouteChoiceRejected() {
    expectIllegalArgument(
        () -> createRoute(List.of(sector("S1", false), sector("S1", false))),
        "exact duplicate route choice must fail");
    expectIllegalArgument(
        () -> createRoute(List.of(sector("S1", false), sector("s1", false))),
        "case-insensitive duplicate route choice must fail");
    expectIllegalArgument(
        () -> createRoute(List.of(sector("S1", false), sector(" S1 ", false))),
        "whitespace-padded duplicate route choice must fail");
    expectIllegalArgument(
        () -> createRoute(List.of(sector("S1", false), sector("sectorboss", false))),
        "case-insensitive boss collision in route choices must fail");
    expectIllegalArgument(
        () -> createRoute(List.of(sector("   ", false))),
        "blank sector id in route choices must fail");
  }

  private static void verifyUnvisitedPriorityAndNonReentrant() {
    var route = createRoute(List.of(sector("S1", false), sector("S2", false), sector("S3", false)));
    var session = route.openSession();
    var rng = new Random(2026);

    require(session.currentSector() == null, "initial currentSector must be null");
    require(session.visitedSectorIds().isEmpty(), "initial visitedSectorIds must be empty");
    require(session.lastConfirmedPoints() == 0, "initial lastConfirmedPoints must be 0");
    require(!session.bossEntered(), "initial bossEntered must be false");

    var firstThree = new HashSet<String>();
    for (int i = 0; i < 3; i++) {
      var next = session.next(i * 20, rng);
      require(firstThree.add(next.id()), "first 3 draws must cover 3 unique sectors");
      require(session.currentSector().equals(next), "currentSector must track latest draw");
      require(session.lastConfirmedPoints() == i * 20, "lastConfirmedPoints must advance");
    }
    require(firstThree.equals(Set.of("S1", "S2", "S3")), "first 3 draws must visit all normal sectors");
    require(session.visitedSectorIds().equals(Set.of("S1", "S2", "S3")), "visitedSectorIds mismatch");

    expectUnsupported(
        () -> session.visitedSectorIds().add("S_NEW"),
        "visitedSectorIds must return an immutable copy");

    expectIllegalState(
        () -> session.next(50, rng),
        "normal draw after all 3 normal sectors visited must throw IllegalStateException");
    require(session.lastConfirmedPoints() == 40, "failed draw must not advance lastConfirmedPoints");

    var boss = session.next(100, rng);
    require("SectorBoss".equals(boss.id()), "boss must still be reachable after normal exhaustion");
    require(session.bossEntered(), "bossEntered must be true after reaching boss");
  }

  private static void verifyTwoSectorExhaustionBlocksPingPong() {
    var route = createRoute(List.of(sector("S1", false), sector("S2", false)));
    var session = route.openSession();
    var rng = new Random(77);

    var first = session.next(10, rng);
    var second = session.next(20, rng);
    require(!first.id().equals(second.id()), "two draws must visit both normal sectors");
    require(session.visitedSectorIds().equals(Set.of("S1", "S2")), "both sectors must be recorded");

    expectIllegalState(
        () -> session.next(30, rng),
        "3rd normal draw on 2-sector route must block S1 <-> S2 ping-pong");
    expectIllegalState(
        () -> session.next(99, rng),
        "repeated normal draw below openingPoints must remain blocked");

    var boss = session.next(100, rng);
    require("SectorBoss".equals(boss.id()), "boss entry at openingPoints must succeed");
  }

  private static void verifyPointsMonotonicity() {
    var route = createRoute(List.of(sector("S1", false), sector("S2", false), sector("S3", false)));
    var session = route.openSession();
    var rng = new Random(123);

    session.next(10, rng);
    require(session.lastConfirmedPoints() == 10, "lastConfirmedPoints must be 10");

    expectIllegalArgument(
        () -> session.next(0, rng),
        "points regression 10 -> 0 must throw IllegalArgumentException");
    expectIllegalArgument(
        () -> session.next(9, rng),
        "points regression 10 -> 9 must throw IllegalArgumentException");

    session.next(10, rng);
    require(session.lastConfirmedPoints() == 10, "equal points must be accepted");

    var third = session.next(25, rng);
    require(!third.boss(), "increasing points below threshold must pick normal sector");
    require(session.lastConfirmedPoints() == 25, "lastConfirmedPoints must advance to 25");
  }

  private static void verifyExplicitBranchChoice() {
    var route = createRoute(List.of(sector("S1", false), sector("S2", false)));
    var session = route.openSession();
    var rng = new Random(55);

    var okNormal = session.verifyChoice("S1", 10);
    require(okNormal.allowed() && "S1".equals(okNormal.sector().id()), "unvisited normal sector allowed");
    var okCaseInsensitive = session.verifyNextSector("s2", 10);
    require(okCaseInsensitive.allowed() && "S2".equals(okCaseInsensitive.sector().id()),
        "verifyNextSector must match sector id case-insensitively");

    require(!session.verifyChoice("SectorBoss", 99).allowed(),
        "boss jump before openingPoints must be rejected");
    require(!session.verifyNextSector("SectorHidden", 10).allowed(),
        "forged hidden sector must be rejected");
    require(!session.verifyChoice("  ", 10).allowed(), "blank sector must be rejected");
    require(!session.verifyChoice(null, 10).allowed(), "null sector must be rejected");
    require(!session.verifyChoice("S1", -1).allowed(), "negative points must be rejected");

    require(session.currentSector() == null && session.visitedSectorIds().isEmpty()
        && session.lastConfirmedPoints() == 0 && !session.bossEntered(),
        "verifyChoice must be strictly read-only");

    var first = session.next(10, rng);
    String otherId = "S1".equals(first.id()) ? "S2" : "S1";
    require(!session.verifyChoice(first.id(), 10).allowed(),
        "re-entering already visited normal sector must be rejected");
    require(!session.verifyChoice(otherId, 0).allowed(),
        "points regression 10 -> 0 in verifyChoice must be rejected");
    require(session.verifyChoice(otherId, 10).allowed(),
        "unvisited normal sector with non-regressing points must be allowed");

    var okBoss = session.verifyChoice("SectorBoss", 100);
    require(okBoss.allowed() && "SectorBoss".equals(okBoss.sector().id()),
        "boss sector at openingPoints must be allowed");
    require(!session.verifyChoice(otherId, 100).allowed(),
        "normal sector at or above openingPoints must be rejected in favor of boss");

    session.next(100, rng);
    require(!session.verifyChoice("SectorBoss", 100).allowed(),
        "all branch choices must be rejected after boss entered");
    require(!session.verifyNextSector(otherId, 100).allowed(),
        "normal sector choice must be rejected after boss entered");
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
