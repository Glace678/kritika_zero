// 【模块职责】回归验证 ParallelMazeRules.RouteSession 单候选边界回退、多候选防自环与显式选房校验原语。
// 【上游入口与下游输出】独立 main 入口直接覆盖 Route.openSession、RouteSession.next/select 与只读状态查询。
// 【线程模型与不变量】单线程确定性回归，不依赖外部数据库或网络；验证 Boss 单次锁与非法选房均不污染会话状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 ParallelMazeRules.RouteSession 契约后必须复跑本测试。

package org.jfzr.hardening;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageReferences;

public final class L143ParallelMazeRouteSessionTest {
  private static final String BOSS_ID = "SectorBoss";

  private L143ParallelMazeRouteSessionTest() {}

  public static void main(String[] args) {
    testMultiChoiceNonReentrantRandomAndExplicit();
    testSingleChoiceSecondAdvanceFallback();
    testExplicitBossBlockedBeforeOpeningPoints();
    testBossSingleEntryLockAfterRandomOrExplicit();
    testUnknownAndInvalidSectorRejectedWithoutMutation();
    testBlankChoiceDelegatesToStatefulNextAndQueries();
    System.out.println("L143_PARALLEL_MAZE_ROUTE_SESSION_TEST OK");
  }

  private static void testMultiChoiceNonReentrantRandomAndExplicit() {
    var route = createRoute(List.of(sector("S1", false), sector("S2", false), sector("S3", false)));
    var session = route.openSession();
    var rng = new Random(2027);

    var visitedFirstPass = new HashSet<String>();
    StageGraph.Sector prev = null;
    for (int i = 0; i < 3; i++) {
      var next = session.next(0, rng);
      check(visitedFirstPass.add(next.id()), "前 3 次随机推进应优先覆盖未访问扇区");
      check(session.currentSector().equals(next), "currentSector 应同步更新");
      prev = next;
    }
    check(visitedFirstPass.equals(Set.of("S1", "S2", "S3")), "应完整覆盖全部普通扇区");
    check(session.visitedSectorIds().equals(Set.of("S1", "S2", "S3")), "visitedSectorIds 应包含全部普通扇区");

    for (int i = 0; i < 30; i++) {
      var next = session.next(50, rng);
      check(!next.id().equals(prev.id()), "多候选随机推进禁止连续自环: " + next.id());
      prev = next;
    }

    String currentId = prev.id();
    expectIllegalState(
        () -> session.select(50, currentId, rng),
        "多候选下显式选择当前所在扇区必须拒绝连续自环");
    check(currentId.equals(session.currentSector().id()), "拒绝自环后 currentSector 不得变更");

    String otherId = currentId.equals("S1") ? "S2" : "S1";
    var explicitNext = session.select(50, otherId, rng);
    check(otherId.equals(explicitNext.id()), "多候选下显式切换至其他合法普通扇区应成功");
    check(otherId.equals(session.currentSector().id()), "显式推进后 currentSector 应同步更新");
  }

  private static void testSingleChoiceSecondAdvanceFallback() {
    var route = createRoute(List.of(sector("OnlySector", false)));
    var session = route.openSession();
    var rng = new Random(99);

    var first = session.next(0, rng);
    check("OnlySector".equals(first.id()), "单候选首次推进应返回唯一普通扇区");
    check(session.visitedSectorIds().equals(Set.of("OnlySector")), "首次推进应记录已访问集合");

    var second = session.next(50, rng);
    check("OnlySector".equals(second.id()), "单候选第二次随机推进应确定性回退而不抛异常");
    var third = session.select(80, "OnlySector", rng);
    check("OnlySector".equals(third.id()), "单候选显式选择唯一普通扇区应允许回退");
    check(!session.bossEntered(), "未达 openingPoints 时 bossEntered 必须为 false");

    var boss = session.next(100, rng);
    check(BOSS_ID.equals(boss.id()), "单候选达标后应正常进入 Boss 扇区");
    check(session.bossEntered(), "进入 Boss 后 bossEntered 必须为 true");
    expectIllegalState(
        () -> session.next(100, rng),
        "单候选进入 Boss 后再次推进必须拒绝");
  }

  private static void testExplicitBossBlockedBeforeOpeningPoints() {
    var route = createRoute(List.of(sector("S1", false), sector("S2", false)));
    var session = route.openSession();
    var rng = new Random(7);

    check(!session.canEnterBoss(0), "0 分时 canEnterBoss 必须为 false");
    check(!session.canEnterBoss(99), "未达 openingPoints 时 canEnterBoss 必须为 false");
    check(session.canEnterBoss(100), "达到 openingPoints 且未进 Boss 时 canEnterBoss 必须为 true");

    expectIllegalState(
        () -> session.select(99, BOSS_ID, rng),
        "未达 openingPoints 显式直选 Boss 必须抛 IllegalStateException");
    check(!session.bossEntered(), "直选 Boss 被拒后 bossEntered 必须保持 false");
    check(session.currentSector() == null, "直选 Boss 被拒后 currentSector 不得被污染");

    var s1 = session.select(40, "S1", rng);
    check("S1".equals(s1.id()), "拒绝后仍可正常显式进入合法普通扇区");
    expectIllegalState(
        () -> session.select(99, BOSS_ID, rng),
        "推进普通扇区后积分仍不足时直选 Boss 依然必须被拒");
    check("S1".equals(session.currentSector().id()), "二次拒止后 currentSector 仍应为 S1");
  }

  private static void testBossSingleEntryLockAfterRandomOrExplicit() {
    var rng = new Random(1337);

    // 路径 1：显式进入 Boss 后，随机/显式二次重入一律拒止
    var routeA = createRoute(List.of(sector("S1", false), sector("S2", false)));
    var sessionA = routeA.openSession();
    var bossA = sessionA.select(100, BOSS_ID, rng);
    check(BOSS_ID.equals(bossA.id()), "达标后显式选 Boss 应成功");
    check(sessionA.bossEntered(), "显式进 Boss 后 bossEntered 必须为 true");
    check(!sessionA.canEnterBoss(100), "已进 Boss 后 canEnterBoss 必须为 false");
    check(sessionA.currentSector().equals(bossA), "显式进 Boss 后 currentSector 必须为 Boss");

    expectIllegalState(() -> sessionA.next(100, rng), "已进 Boss 后随机推进必须拒止");
    expectIllegalState(() -> sessionA.select(100, BOSS_ID, rng), "已进 Boss 后显式重入 Boss 必须拒止");
    expectIllegalState(() -> sessionA.select(50, "S1", rng), "已进 Boss 后显式切回普通扇区必须拒止");
    expectIllegalState(() -> sessionA.select(100, null, rng), "已进 Boss 后空选回退推进必须拒止");
    expectIllegalState(() -> sessionA.select(100, "NO_SUCH_SECTOR", rng), "已进 Boss 后任何选房一律拒止");

    // 路径 2：随机进入 Boss 后，显式重入同样拒止
    var routeB = createRoute(List.of(sector("S1", false), sector("S2", false)));
    var sessionB = routeB.openSession();
    var bossB = sessionB.next(100, rng);
    check(BOSS_ID.equals(bossB.id()), "达标后随机推进应进入 Boss");
    expectIllegalState(() -> sessionB.select(100, BOSS_ID, rng), "随机进 Boss 后显式重入 Boss 必须拒止");
    expectIllegalState(() -> sessionB.select(0, "S2", rng), "随机进 Boss 后显式切普通扇区必须拒止");
  }

  private static void testUnknownAndInvalidSectorRejectedWithoutMutation() {
    var route = createRoute(List.of(sector("S1", false), sector("S2", false)));
    var session = route.openSession();
    var rng = new Random(42);

    expectIllegalArgument(
        () -> session.select(-1, "S1", rng),
        "负积分调用 select 必须抛 IllegalArgumentException");
    expectIllegalArgument(
        () -> session.select(0, "UNKNOWN_SECTOR", rng),
        "不存在的扇区 ID 必须抛 IllegalArgumentException");
    expectIllegalArgument(
        () -> session.select(50, " S1 ", rng),
        "带空白的非法扇区 ID 必须抛 IllegalArgumentException");
    check(session.currentSector() == null, "非法选房后 currentSector 不得被修改");
    check(session.visitedSectorIds().isEmpty(), "非法选房后 visitedSectorIds 必须保持为空");
    check(!session.bossEntered(), "非法选房后 bossEntered 必须保持 false");
  }

  @SuppressWarnings("deprecation")
  private static void testBlankChoiceDelegatesToStatefulNextAndQueries() {
    var route = createRoute(List.of(sector("S1", false), sector("S2", false)));
    var session = route.openSession();
    var rng = new Random(123);

    check(session.route().equals(route), "route() 只读查询应返回关联 Route");
    check(!session.canEnterBoss(-1), "负积分时 canEnterBoss 必须为 false");

    expectNullPointer(
        () -> session.select(0, "   ", null),
        "空白 chosenSectorId 回退至 next 时空 random 必须抛 NullPointerException");

    var first = session.select(0, null, rng);
    check(first != null && !first.boss(), "null chosenSectorId 应回退至有状态普通推进");
    var second = session.select(0, "  ", rng);
    check(!second.id().equals(first.id()), "空白 chosenSectorId 应继承防自环不变量");

    expectUnsupported(
        () -> session.visitedSectorIds().add("INJECT"),
        "visitedSectorIds 必须返回不可变副本");

    // 校验 @Deprecated(forRemoval = false) 的 Route.next 向后兼容行为未被破坏
    var compatBoss = route.next(100, rng);
    var compatNormal = route.next(0, rng);
    check(BOSS_ID.equals(compatBoss.id()), "无状态兼容入口 Route.next 应保持 Boss 返回兼容");
    check(!compatNormal.boss(), "无状态兼容入口 Route.next 应保持普通扇区返回兼容");
  }

  private static ParallelMazeRules.Route createRoute(List<StageGraph.Sector> choices) {
    var step = new ParallelMazeRules.Step(
        10, 100, "", 0, 100, Map.of("Item_Maze_Ticket_01", 1), Map.of());
    var kind = new ParallelMazeRules.Kind(new ParallelMazeRules.Range(1, 10), 1);
    var rank = new ParallelMazeRules.Rank(
        "NORMAL", 1, 100, new ParallelMazeRules.Range(0, 0), 0.0, "B1", null, Map.of());
    var rules = new ParallelMazeRules(
        Map.of(1, step),
        Map.of(1, kind),
        Map.of("NORMAL", rank),
        new ParallelMazeRules.Range(1, 2),
        new ParallelMazeRules.Range(1, 2),
        5.0,
        List.of(),
        0.5,
        1,
        1,
        1,
        1,
        10);
    var boss = sector(BOSS_ID, true);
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

  private static void check(boolean condition, String message) {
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
