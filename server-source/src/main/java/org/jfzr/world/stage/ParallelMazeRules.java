/* 【模块职责】保存迷宫层级、票券、积分、品质权重和超时修正，区分刷怪成本与拾取后的真实积分。
 * 【上游入口与下游输出】StageReferences 装载，StageInfoDao 验证路线；输出规划和只读判定，不扣票或代发道具。
 * 【线程模型与不变量】全是不可变定义；随机源由本局调用者提供，不从客户端读种子、积分或通行资格。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保留两段不连续层号；缺少原始积分定义时不得由物品名后缀推测。
 */

package org.jfzr.world.stage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.random.RandomGenerator;

public record ParallelMazeRules(
    Map<Integer, Step> levels, Map<Integer, Kind> kinds, Map<String, Rank> ranks,
    Range budget, Range clusters, double combineRadius, List<String> buffs, double timeoutRate,
    int baseClearStep, int bonusSteps, int clearPoints, int latePoints, int maximumPoints) {
  public ParallelMazeRules {
    levels = StageGraph.ordered(levels);
    kinds = StageGraph.ordered(kinds);
    ranks = StageGraph.ordered(ranks);
    buffs = List.copyOf(buffs);
    if (levels.isEmpty() || kinds.isEmpty() || ranks.isEmpty() || !Double.isFinite(timeoutRate)
        || timeoutRate < 0 || timeoutRate > 1 || !Double.isFinite(combineRadius) || combineRadius <= 0
        || baseClearStep < 0 || bonusSteps < 0 || clearPoints < 0 || latePoints < 0 || maximumPoints <= 0) {
      throw new IllegalArgumentException("Invalid parallel maze policy");
    }
    for (int key : levels.keySet()) {
      if (kinds.values().stream().filter(kind -> kind.steps().contains(key)).count() != 1) {
        throw new IllegalArgumentException("Missing or ambiguous maze type: " + key);
      }
    }
    if (buffs.stream().anyMatch(String::isBlank)) {
      throw new IllegalArgumentException("Parallel maze buff pool cannot contain blank IDs");
    }
    boolean canRollBuffs = ranks.values().stream()
        .anyMatch(rank -> rank.buffChance() > 0 && rank.buffCount().maximum() > 0);
    if (canRollBuffs && buffs.isEmpty()) {
      throw new IllegalArgumentException(
          "Parallel maze buff pool cannot be empty when a rank can roll buffs");
    }
  }

  public record Range(int minimum, int maximum) {
    public Range {
      if (minimum < 0 || maximum < minimum || maximum == Integer.MAX_VALUE) {
        throw new IllegalArgumentException("Invalid maze range");
      }
    }

    public boolean contains(int value) {
      return value >= minimum && value <= maximum;
    }

    public int choose(RandomGenerator random) {
      return random.nextInt(minimum, maximum + 1);
    }
  }

  public record Kind(Range steps, int abilitySet) {}

  public record Step(
      int npcLevel, int clearExp, String bossBundle, long requiredDps, long entranceFee,
      Map<String, Integer> items, Map<String, Double> bonuses) {
    public Step {
      items = Map.copyOf(items);
      bonuses = Map.copyOf(bonuses);
      if (npcLevel <= 0 || clearExp < 0 || requiredDps < 0 || entranceFee < 0
          || items.values().stream().anyMatch(count -> count <= 0)) {
        throw new IllegalArgumentException("Invalid maze step");
      }
    }
  }

  public record Points(String bundle, String item, int value) {
    public Points {
      if (bundle.isBlank() || item.isBlank() || value <= 0) {
        throw new IllegalArgumentException("Invalid maze point object");
      }
    }
  }

  public record Rank(
      String id, int cost, int weight, Range buffCount, double buffChance,
      String bundle, Points points, Map<String, Double> bonuses) {
    public Rank {
      bonuses = Map.copyOf(bonuses);
      if (id.isBlank() || cost < 0 || weight < 0 || buffChance < 0 || buffChance > 1
          || !Double.isFinite(buffChance) || cost == 0 && weight > 0
          || points != null && !bundle.equals(points.bundle())) {
        throw new IllegalArgumentException("Invalid maze rank");
      }
    }
  }

  public record Draw(Rank rank, List<String> buffs) {
    public Draw {
      buffs = List.copyOf(buffs);
    }
  }

  /** 一次刷怪值预算的抽选规划，不代表已绑定实际 NPC，也不是拾取或掉落凭证。 */
  public List<Draw> drawGroup(RandomGenerator random) {
    int remaining = budget.choose(random);
    var draws = new ArrayList<Draw>();
    while (remaining > 0) {
      int available = remaining;
      var valid = ranks.values().stream()
          .filter(rank -> rank.weight() > 0 && rank.cost() <= available).toList();
      if (valid.isEmpty()) {
        break;
      }
      var selected = weighted(valid, random);
      draws.add(new Draw(selected, drawBuffs(selected, random)));
      remaining -= selected.cost();
    }
    if (draws.isEmpty()) {
      throw new IllegalStateException("No maze rank fits the configured budget");
    }
    return List.copyOf(draws);
  }

  private static Rank weighted(List<Rank> valid, RandomGenerator random) {
    int total = 0;
    for (var candidate : valid) {
      total = Math.addExact(total, candidate.weight());
    }
    int roll = random.nextInt(total);
    for (var candidate : valid) {
      roll -= candidate.weight();
      if (roll < 0) {
        return candidate;
      }
    }
    throw new IllegalStateException("Invalid maze rank draw");
  }

  private List<String> drawBuffs(Rank rank, RandomGenerator random) {
    if (rank.buffChance() <= 0 || random.nextDouble() >= rank.buffChance()) {
      return List.of();
    }
    int size = rank.buffCount().choose(random);
    var result = new ArrayList<String>();
    for (int i = 0; i < size; i++) {
      result.add(buffs.get(random.nextInt(buffs.size())));
    }
    return List.copyOf(result);
  }

  public record EntryCheck(
      boolean allowed,
      String reason,
      Step step,
      int verifiedStep,
      int verifiedAffixLevel,
      boolean verifiedIntrusionItem) {}

  /** Read-only server verification of parallel-maze step, DPS gate, and client entry parameters. */
  public static EntryCheck verifyEntry(
      StageReferences.Maze maze,
      String stageId,
      int requestedStep,
      int requestedAffixLevel,
      boolean requestedIntrusionItem,
      long combatPower) {
    return verifyEntry(
        maze,
        stageId,
        false,
        Integer.MAX_VALUE,
        requestedStep,
        requestedAffixLevel,
        requestedIntrusionItem,
        combatPower);
  }

  /**
   * 权威服务端平行迷宫入场校验：校验解锁层上限、目标迷宫预期与未开放参数，默认拒绝。
   */
  public static EntryCheck verifyEntry(
      StageReferences.Maze maze,
      String stageId,
      boolean mazeStageExpected,
      int maxUnlockedStep,
      int requestedStep,
      int requestedAffixLevel,
      boolean requestedIntrusionItem,
      long combatPower) {
    if (requestedAffixLevel < 0) {
      return new EntryCheck(false, "negative affix level", null, 0, 0, false);
    }
    if (requestedAffixLevel != 0) {
      return new EntryCheck(false, "unsupported parallel maze affix level", null, 0, 0, false);
    }
    if (requestedIntrusionItem) {
      return new EntryCheck(false, "unsupported parallel maze intrusion item", null, 0, 0, false);
    }
    boolean isMazeStage = maze != null && stageId != null && maze.id().equals(stageId);
    if (mazeStageExpected && !isMazeStage) {
      return new EntryCheck(false, "parallel maze configuration unavailable", null, 0, 0, false);
    }
    if (!isMazeStage) {
      if (requestedStep != 0) {
        return new EntryCheck(false, "parallel maze step on non-maze stage", null, 0, 0, false);
      }
      return new EntryCheck(true, "non-maze", null, 0, 0, false);
    }
    if (requestedStep <= 0 || !maze.steps().contains(requestedStep)) {
      return new EntryCheck(false, "unconfigured parallel maze step", null, 0, 0, false);
    }
    if (maxUnlockedStep < 1 || requestedStep > maxUnlockedStep) {
      return new EntryCheck(false, "parallel maze step exceeds unlocked limit", null, 0, 0, false);
    }
    Step step = maze.rules().levels().get(requestedStep);
    if (step == null) {
      return new EntryCheck(false, "missing parallel maze step rules", null, 0, 0, false);
    }
    if (combatPower < step.requiredDps()) {
      return new EntryCheck(false, "insufficient combat power for maze step", null, 0, 0, false);
    }
    return new EntryCheck(true, "ok", step, requestedStep, 0, false);
  }

  /** 根据迷宫规则推导角色初始默认解锁阶层上限（夹紧至合法配置阶层）。 */
  public static int initialUnlockedStep(StageReferences.Maze maze) {
    if (maze == null || maze.steps().isEmpty()) {
      return 0;
    }
    int minStep = Integer.MAX_VALUE;
    for (int step : maze.steps()) {
      if (step < minStep) {
        minStep = step;
      }
    }
    int base = maze.rules() == null ? 0 : maze.rules().baseClearStep();
    if (base <= 0) {
      return minStep;
    }
    return floorConfiguredStep(maze.steps(), base, minStep);
  }

  /** 通关指定阶层后按规则计算下一解锁阶层上限（向下取最大合法配置阶层）。 */
  public static int nextUnlockedStep(
      StageReferences.Maze maze, int clearedStep, boolean withinTimeLimit) {
    if (maze == null || maze.steps().isEmpty()) {
      return 0;
    }
    int minStep = Integer.MAX_VALUE;
    for (int step : maze.steps()) {
      if (step < minStep) {
        minStep = step;
      }
    }
    int bonus = withinTimeLimit && maze.rules() != null ? maze.rules().bonusSteps() : 0;
    long target = (long) Math.max(0, clearedStep) + 1L + bonus;
    int clampedTarget = target > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) target;
    return floorConfiguredStep(maze.steps(), clampedTarget, minStep);
  }

  private static int floorConfiguredStep(java.util.Set<Integer> steps, int target, int minStep) {
    int best = minStep;
    for (int step : steps) {
      if (step <= target && step > best) {
        best = step;
      }
    }
    return best;
  }

  private static String sectorKey(String sectorId) {
    if (sectorId == null || sectorId.isBlank()) {
      throw new IllegalArgumentException("Blank maze sector id");
    }
    return sectorId.trim().toLowerCase(Locale.ROOT);
  }

  public record ChoiceCheck(boolean allowed, String reason, StageGraph.Sector sector) {}

  public record Route(
      StageReferences.Maze maze, int step, String stage,
      List<StageGraph.Sector> choices, StageGraph.Sector boss) {
    public Route {
      Objects.requireNonNull(maze, "maze");
      Objects.requireNonNull(boss, "boss");
      choices = List.copyOf(choices);
      String bossKey = sectorKey(boss.id());
      if (choices.isEmpty() || !maze.rules().levels().containsKey(step)) {
        throw new IllegalArgumentException("Unverified maze route");
      }
      Set<String> seen = new HashSet<>();
      for (StageGraph.Sector room : choices) {
        String key = sectorKey(room.id());
        if (key.equals(bossKey) || !seen.add(key)) {
          throw new IllegalArgumentException("Unverified or duplicate maze route sector: " + room.id());
        }
      }
    }

    public Step requirements() {
      return maze.rules().levels().get(step);
    }

    /**
     * 无状态静态抽样兼容入口，不追踪当前扇区、已访问集合或 Boss 单次进入锁定。
     *
     * @deprecated 单局运行期禁止继续调用无状态入口；请 {@code PartyDungeonSync}、
     *     {@code L025ParallelMazeRuntime} 等边界外调用方迁移至 {@link #openSession()}
     *     获取有状态 {@link RouteSession} 推进路线并执行分支校验。
     */
    @Deprecated
    public StageGraph.Sector next(int confirmedPoints, RandomGenerator random) {
      if (confirmedPoints < 0) {
        throw new IllegalArgumentException("Negative maze points");
      }
      if (confirmedPoints >= maze.openingPoints()) {
        return boss;
      }
      return choices.get(random.nextInt(choices.size()));
    }

    /** 为单局平行迷宫创建有状态路线会话推进器。 */
    public RouteSession openSession() {
      return new RouteSession(this);
    }

    public boolean timedOut(long elapsedNanos) {
      if (elapsedNanos < 0) {
        throw new IllegalArgumentException("Invalid elapsed time");
      }
      return elapsedNanos > maze.seconds() * 1_000_000_000L;
    }

    public double rewardRate(long elapsedNanos) {
      return timedOut(elapsedNanos) ? maze.rules().timeoutRate() : 1.0;
    }
  }

  /**
   * 单局平行迷宫有状态路线会话推进器，追踪当前扇区、已访问普通扇区集合、积分单调上限与 Boss 单次进入锁。
   * 线程模型：本对象为单局有状态实例，非多线程共享对象，必须由单局事件循环或房间锁串行驱动，不得跨线程复用。
   */
  public static final class RouteSession {
    private final Route route;
    private StageGraph.Sector currentSector;
    private final LinkedHashSet<String> visitedSectorIds = new LinkedHashSet<>();
    private final Set<String> visitedSectorKeys = new HashSet<>();
    private int lastConfirmedPoints;
    private boolean bossEntered;

    private RouteSession(Route route) {
      this.route = Objects.requireNonNull(route, "route");
    }

    public StageGraph.Sector currentSector() {
      return currentSector;
    }

    public Set<String> visitedSectorIds() {
      return Collections.unmodifiableSet(new LinkedHashSet<>(visitedSectorIds));
    }

    public int lastConfirmedPoints() {
      return lastConfirmedPoints;
    }

    public boolean bossEntered() {
      return bossEntered;
    }

    public StageGraph.Sector next(int confirmedPoints, RandomGenerator random) {
      if (confirmedPoints < 0) {
        throw new IllegalArgumentException("Negative maze points");
      }
      Objects.requireNonNull(random, "random");
      if (bossEntered) {
        throw new IllegalStateException("Parallel maze boss sector already entered");
      }
      if (confirmedPoints < lastConfirmedPoints) {
        throw new IllegalArgumentException(
            "Confirmed maze points regressed: " + confirmedPoints + " < " + lastConfirmedPoints);
      }
      if (confirmedPoints >= route.maze().openingPoints()) {
        lastConfirmedPoints = confirmedPoints;
        bossEntered = true;
        currentSector = route.boss();
        return route.boss();
      }
      StageGraph.Sector selected = selectNormalSector(random);
      lastConfirmedPoints = confirmedPoints;
      currentSector = selected;
      visitedSectorIds.add(selected.id());
      visitedSectorKeys.add(sectorKey(selected.id()));
      return selected;
    }

    /** 只读校验客户端提交的下一扇区分支是否属于当前合法候选。 */
    public ChoiceCheck verifyChoice(String requestedSectorId, int confirmedPoints) {
      if (confirmedPoints < 0) {
        return new ChoiceCheck(false, "negative maze points", null);
      }
      if (bossEntered) {
        return new ChoiceCheck(false, "boss sector already entered", null);
      }
      if (confirmedPoints < lastConfirmedPoints) {
        return new ChoiceCheck(false, "confirmed maze points regressed", null);
      }
      if (requestedSectorId == null || requestedSectorId.isBlank()) {
        return new ChoiceCheck(false, "blank target sector", null);
      }
      String key = sectorKey(requestedSectorId);
      boolean bossUnlocked = confirmedPoints >= route.maze().openingPoints();
      if (key.equals(sectorKey(route.boss().id()))) {
        return bossUnlocked
            ? new ChoiceCheck(true, "ok", route.boss())
            : new ChoiceCheck(false, "boss sector locked before opening points", null);
      }
      StageGraph.Sector candidate = findChoice(key);
      if (candidate == null) {
        return new ChoiceCheck(false, "sector not in route choices", null);
      }
      if (bossUnlocked) {
        return new ChoiceCheck(false, "boss sector required after opening points", null);
      }
      if (visitedSectorKeys.contains(key)) {
        return new ChoiceCheck(false, "normal sector already visited", null);
      }
      return new ChoiceCheck(true, "ok", candidate);
    }

    /** {@link #verifyChoice(String, int)} 的显式分支校验别名。 */
    public ChoiceCheck verifyNextSector(String requestedSectorId, int confirmedPoints) {
      return verifyChoice(requestedSectorId, confirmedPoints);
    }

    private StageGraph.Sector findChoice(String key) {
      for (StageGraph.Sector sector : route.choices()) {
        if (sectorKey(sector.id()).equals(key)) {
          return sector;
        }
      }
      return null;
    }

    private StageGraph.Sector selectNormalSector(RandomGenerator random) {
      List<StageGraph.Sector> unvisited = route.choices().stream()
          .filter(sector -> !visitedSectorKeys.contains(sectorKey(sector.id())))
          .toList();
      if (unvisited.isEmpty()) {
        throw new IllegalStateException("All normal maze sectors already visited");
      }
      return unvisited.get(random.nextInt(unvisited.size()));
    }
  }
}
