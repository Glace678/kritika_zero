/* 【模块职责】保存迷宫层级、票券、积分、品质权重和超时修正，区分刷怪成本与拾取后的真实积分。
 * 【上游入口与下游输出】StageReferences 装载，StageInfoDao 验证路线；输出规划和只读判定，不扣票或代发道具。
 * 【线程模型与不变量】全是不可变定义；随机源由本局调用者提供，不从客户端读种子、积分或通行资格。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保留两段不连续层号；缺少原始积分定义时不得由物品名后缀推测。
 */

package org.jfzr.world.stage;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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

  /** Resolves the unique {@link Kind} whose step range contains {@code step}. */
  public Kind kindForStep(int step) {
    List<Kind> matched = kinds.values().stream()
        .filter(kind -> kind.steps().contains(step))
        .toList();
    if (matched.size() != 1) {
      throw new IllegalArgumentException("Missing or ambiguous maze type: " + step);
    }
    return matched.getFirst();
  }

  /**
   * Computes the maximum unlocked step within the {@link Kind} range containing
   * {@code requestedStep} given the character's {@code highestClearedStep}.
   */
  public int maxUnlockedStep(int requestedStep, int highestClearedStep) {
    if (highestClearedStep < 0) {
      throw new IllegalArgumentException("Negative highest cleared step: " + highestClearedStep);
    }
    Range range = kindForStep(requestedStep).steps();
    int baseLimit = range.contains(baseClearStep) ? baseClearStep : range.minimum();
    if (highestClearedStep < range.minimum()) {
      return baseLimit;
    }
    if (highestClearedStep >= range.maximum()) {
      return range.maximum();
    }
    int candidate = saturatedAdd(highestClearedStep, bonusSteps);
    return Math.min(range.maximum(), Math.max(baseLimit, candidate));
  }

  private static int saturatedAdd(int left, int right) {
    long sum = (long) left + (long) right;
    if (sum >= Integer.MAX_VALUE) {
      return Integer.MAX_VALUE;
    }
    if (sum <= Integer.MIN_VALUE) {
      return Integer.MIN_VALUE;
    }
    return (int) sum;
  }

  public record EntryCheck(
      boolean allowed,
      String reason,
      Step step,
      int verifiedStep,
      int verifiedAffixLevel,
      boolean verifiedIntrusionItem) {}

  /**
   * Backward-compatible 6-argument entry verification delegating to the 8-argument overload with
   * {@code knownMazeStage = false} and conservative {@code highestClearedStep = 0}.
   *
   * <p>Upstream callers (such as {@code DungeonEntry.java:L163,L400}) should migrate to the
   * 8-argument overload to pass the character's persisted highest cleared step and explicit
   * maze-stage flag so missing maze rules fail closed.
   */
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
        requestedStep,
        0,
        requestedAffixLevel,
        requestedIntrusionItem,
        combatPower);
  }

  /**
   * Authoritative read-only server verification of parallel-maze stage identity, step unlock
   * limits, DPS gate, and client entry parameters, failing closed when maze rules are unavailable.
   */
  public static EntryCheck verifyEntry(
      StageReferences.Maze maze,
      String stageId,
      boolean knownMazeStage,
      int requestedStep,
      int highestClearedStep,
      int requestedAffixLevel,
      boolean requestedIntrusionItem,
      long combatPower) {
    if (stageId == null || stageId.isBlank()) {
      return new EntryCheck(false, "invalid stage id", null, 0, 0, false);
    }
    if (requestedAffixLevel < 0) {
      return new EntryCheck(false, "negative affix level", null, 0, 0, false);
    }
    if (highestClearedStep < 0) {
      return new EntryCheck(false, "negative highest cleared step", null, 0, 0, false);
    }
    if (maze == null) {
      if (knownMazeStage) {
        return new EntryCheck(false, "parallel maze rules unavailable", null, 0, 0, false);
      }
      return verifyNonMazeStep(requestedStep);
    }
    boolean isMazeStage = knownMazeStage || maze.id().equals(stageId);
    if (!isMazeStage) {
      return verifyNonMazeStep(requestedStep);
    }
    if (!maze.id().equals(stageId)) {
      return new EntryCheck(false, "parallel maze stage mismatch", null, 0, 0, false);
    }
    return verifyMazeStep(maze, requestedStep, highestClearedStep, combatPower);
  }

  private static EntryCheck verifyNonMazeStep(int requestedStep) {
    if (requestedStep != 0) {
      return new EntryCheck(false, "parallel maze step on non-maze stage", null, 0, 0, false);
    }
    return new EntryCheck(true, "non-maze", null, 0, 0, false);
  }

  private static EntryCheck verifyMazeStep(
      StageReferences.Maze maze,
      int requestedStep,
      int highestClearedStep,
      long combatPower) {
    if (requestedStep <= 0 || !maze.steps().contains(requestedStep)) {
      return new EntryCheck(false, "unconfigured parallel maze step", null, 0, 0, false);
    }
    Step step = maze.rules().levels().get(requestedStep);
    if (step == null) {
      return new EntryCheck(false, "missing parallel maze step rules", null, 0, 0, false);
    }
    if (requestedStep > maze.rules().maxUnlockedStep(requestedStep, highestClearedStep)) {
      return new EntryCheck(false, "parallel maze step not unlocked", null, 0, 0, false);
    }
    if (combatPower < step.requiredDps()) {
      return new EntryCheck(false, "insufficient combat power for maze step", null, 0, 0, false);
    }
    return new EntryCheck(true, "ok", step, requestedStep, 0, false);
  }

  public record Route(
      StageReferences.Maze maze, int step, String stage,
      List<StageGraph.Sector> choices, StageGraph.Sector boss) {
    public Route {
      choices = List.copyOf(choices);
      if (choices.isEmpty() || !maze.rules().levels().containsKey(step)
          || choices.stream().anyMatch(room -> room.id().equals(boss.id()))) {
        throw new IllegalArgumentException("Unverified maze route");
      }
    }

    public Step requirements() {
      return maze.rules().levels().get(step);
    }

    public StageGraph.Sector next(int confirmedPoints, RandomGenerator random) {
      if (confirmedPoints < 0) {
        throw new IllegalArgumentException("Negative maze points");
      }
      if (confirmedPoints >= maze.openingPoints()) {
        return boss;
      }
      return choices.get(random.nextInt(choices.size()));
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
}
