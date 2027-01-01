// 【模块职责】实现 L007 多模式实时排名计算、完美冲线彩蛋判定与统一防刷门控结算。
// 【上游入口与下游输出】读取 L007MiniGameModeCatalog 与 DailyGrants.businessDay，输出结构化结算明细供 0x52B8 编码。
// 【线程模型与不变量】纯函数无状态结算；所有金币、积分与彩蛋宝箱必须通过 10s 时长、60s 冷却、日上限及同账号校验。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整防刷阈值或彩蛋条件后运行 L007MiniGameModesAndSnapshotTest。
package org.jfzr.expansion.l007;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.expansion.l007.L007MiniGameModeCatalog.ModeConfig;
import org.jfzr.expansion.l007.L007MiniGameModeCatalog.ModeKind;
import org.jfzr.feature.DailyGrants;
import org.jfzr.pvp.PartyMiniGameService;

public final class L007MiniGameEasterEggSettler {
  public static final long MIN_REWARD_DURATION_MS = PartyMiniGameService.MIN_REWARD_DURATION_MS;
  public static final long REWARD_COOLDOWN_MS = PartyMiniGameService.MINIGAME_REWARD_COOLDOWN_MS;
  public static final int DAILY_REWARD_LIMIT = PartyMiniGameService.DAILY_REWARD_MATCH_LIMIT;
  public static final String REJECT_AFK_INACTIVE = "AFK_INACTIVE";
  private static final long PERFECT_BONUS_GOLD = 150L;
  private static final int PERFECT_BONUS_ACTIVITY = 100;
  private static final long TEAM_MILESTONE_BONUS_GOLD = 120L;

  public record AntiFarmContext(
      long matchDurationMs,
      long lastRewardedAtMs,
      int dailyRewardedCount,
      long nowMs,
      boolean sameAccountDetected) {}

  public record AntiFarmGateResult(boolean allowed, String rejectReason) {}

  public record PlayerRunRecord(
      int characterId,
      int actorSerial,
      String playerName,
      int rawScore,
      int teamBonusScore,
      long finishTimeMs,
      int stepsTaken,
      int turnTimeoutCount,
      int obstacleHitCount,
      boolean reachedGoal,
      AntiFarmContext gateContext) {}

  public record ChestGrant(String itemId, int count, String reason) {}

  public record LiveRankEntry(
      int rank,
      int characterId,
      int actorSerial,
      String playerName,
      int effectiveScore,
      long finishTimeMs) {}

  public record PlayerSettlement(
      int rank,
      int characterId,
      int actorSerial,
      String playerName,
      int finalScore,
      long finishTimeMs,
      long rewardGold,
      int activityPoints,
      boolean perfectFinish,
      List<ChestGrant> easterEggChests,
      boolean rewardGated,
      String gateRejectReason) {}

  public record MatchSettlement(
      ModeConfig mode,
      LocalDate businessDay,
      int totalTeamScore,
      boolean teamMilestoneReached,
      List<PlayerSettlement> rankings) {}

  private record ScoredRun(PlayerRunRecord run, int effectiveScore) {}

  private L007MiniGameEasterEggSettler() {}

  public static AntiFarmGateResult evaluateAntiFarmGate(AntiFarmContext ctx) {
    if (ctx == null) {
      return new AntiFarmGateResult(false, "MISSING_GATE_CONTEXT");
    }
    if (ctx.sameAccountDetected()) {
      return new AntiFarmGateResult(false, "SAME_ACCOUNT_IN_MATCH");
    }
    if (ctx.matchDurationMs() < MIN_REWARD_DURATION_MS) {
      return new AntiFarmGateResult(false, "DURATION_TOO_SHORT");
    }
    if (ctx.lastRewardedAtMs() > 0L && (ctx.nowMs() - ctx.lastRewardedAtMs()) < REWARD_COOLDOWN_MS) {
      return new AntiFarmGateResult(false, "COOLDOWN_ACTIVE");
    }
    if (ctx.dailyRewardedCount() >= DAILY_REWARD_LIMIT) {
      return new AntiFarmGateResult(false, "DAILY_LIMIT_REACHED");
    }
    return new AntiFarmGateResult(true, "");
  }

  public static boolean isPerfectFinish(
      ModeConfig mode, PlayerRunRecord run, boolean teamMilestoneReached) {
    if (mode == null || run == null) {
      return false;
    }
    if (!run.reachedGoal() || run.turnTimeoutCount() > 0 || run.obstacleHitCount() > 0) {
      return false;
    }
    if (run.finishTimeMs() <= 0L || run.finishTimeMs() > mode.targetFinishMs()) {
      return false;
    }
    if (run.stepsTaken() <= 0 || run.stepsTaken() > mode.targetMaxSteps()) {
      return false;
    }
    if (mode.kind() == ModeKind.TEAM_COOP && !teamMilestoneReached) {
      return false;
    }
    return true;
  }

  public static List<LiveRankEntry> computeLiveRankings(ModeConfig mode, List<PlayerRunRecord> runs) {
    validateMatchInput(mode, runs);
    List<ScoredRun> sorted = sortScoredRuns(mode, runs);
    List<LiveRankEntry> liveRanks = new ArrayList<>(sorted.size());
    for (int i = 0; i < sorted.size(); i++) {
      ScoredRun scored = sorted.get(i);
      PlayerRunRecord run = scored.run();
      liveRanks.add(
          new LiveRankEntry(
              i + 1,
              run.characterId(),
              run.actorSerial(),
              safeName(run.playerName()),
              scored.effectiveScore(),
              run.finishTimeMs()));
    }
    return List.copyOf(liveRanks);
  }

  public static MatchSettlement settle(ModeConfig mode, List<PlayerRunRecord> runs, long nowMs) {
    validateMatchInput(mode, runs);
    List<ScoredRun> sorted = sortScoredRuns(mode, runs);
    long totalTeamScoreLong = 0L;
    for (ScoredRun scored : sorted) {
      totalTeamScoreLong += scored.effectiveScore();
    }
    int totalTeamScore = clampToNonNegativeInt(totalTeamScoreLong);
    boolean teamMilestoneReached =
        mode.kind() == ModeKind.TEAM_COOP && totalTeamScore >= mode.teamMilestoneScore();
    LocalDate businessDay = DailyGrants.businessDay(Instant.ofEpochMilli(nowMs));
    List<PlayerSettlement> rankings = new ArrayList<>(sorted.size());
    for (int i = 0; i < sorted.size(); i++) {
      rankings.add(buildPlayerSettlement(mode, sorted.get(i), i + 1, teamMilestoneReached));
    }
    return new MatchSettlement(
        mode, businessDay, totalTeamScore, teamMilestoneReached, List.copyOf(rankings));
  }

  private static PlayerSettlement buildPlayerSettlement(
      ModeConfig mode, ScoredRun scored, int rank, boolean teamMilestoneReached) {
    PlayerRunRecord run = scored.run();
    int score = scored.effectiveScore();
    if (run.stepsTaken() <= 0 && score == 0) {
      return new PlayerSettlement(
          rank,
          run.characterId(),
          run.actorSerial(),
          safeName(run.playerName()),
          score,
          run.finishTimeMs(),
          0L,
          0,
          false,
          List.of(),
          true,
          REJECT_AFK_INACTIVE);
    }
    boolean perfect = isPerfectFinish(mode, run, teamMilestoneReached);
    AntiFarmGateResult gate = evaluateAntiFarmGate(run.gateContext());
    if (!gate.allowed()) {
      return new PlayerSettlement(
          rank,
          run.characterId(),
          run.actorSerial(),
          safeName(run.playerName()),
          score,
          run.finishTimeMs(),
          0L,
          0,
          perfect,
          List.of(),
          true,
          gate.rejectReason());
    }
    long gold = computeRewardGold(mode, rank, score, perfect, teamMilestoneReached);
    long activityLong = (long) score + (perfect ? PERFECT_BONUS_ACTIVITY : 0L);
    int activityPoints = clampToNonNegativeInt(activityLong);
    List<ChestGrant> chests = resolveEasterEggChests(mode, perfect);
    return new PlayerSettlement(
        rank,
        run.characterId(),
        run.actorSerial(),
        safeName(run.playerName()),
        score,
        run.finishTimeMs(),
        gold,
        activityPoints,
        perfect,
        chests,
        false,
        "");
  }

  private static List<ChestGrant> resolveEasterEggChests(ModeConfig mode, boolean perfect) {
    if (!perfect || mode.easterEggChestCount() <= 0) {
      return List.of();
    }
    String reason =
        mode.kind() == ModeKind.TEAM_COOP ? "PERFECT_TEAM_COOP" : "PERFECT_FINISH";
    return List.of(new ChestGrant(mode.easterEggChestItemId(), mode.easterEggChestCount(), reason));
  }

  private static long computeRewardGold(
      ModeConfig mode, int rank, int score, boolean perfect, boolean teamMilestoneReached) {
    long rankFactor = switch (rank) {
      case 1 -> 100L;
      case 2 -> 65L;
      case 3 -> 45L;
      default -> 25L;
    };
    long baseGold = (mode.baseClearGold() * rankFactor) / 100L;
    long bonusGold = Math.max(0L, score);
    if (perfect) {
      bonusGold += PERFECT_BONUS_GOLD;
    }
    if (teamMilestoneReached) {
      bonusGold += TEAM_MILESTONE_BONUS_GOLD;
    }
    return baseGold + bonusGold;
  }

  private static List<ScoredRun> sortScoredRuns(ModeConfig mode, List<PlayerRunRecord> runs) {
    List<ScoredRun> scored = new ArrayList<>(runs.size());
    for (PlayerRunRecord run : runs) {
      scored.add(new ScoredRun(run, computeEffectiveScore(mode, run)));
    }
    scored.sort(
        Comparator.comparingInt(ScoredRun::effectiveScore)
            .reversed()
            .thenComparingLong(entry -> sortableFinishTime(entry.run().finishTimeMs()))
            .thenComparingInt(entry -> entry.run().characterId()));
    return scored;
  }

  private static int computeEffectiveScore(ModeConfig mode, PlayerRunRecord run) {
    long rawSum = (long) run.rawScore() + (long) run.teamBonusScore();
    long base = Math.max(0L, rawSum);
    if (mode.kind() == ModeKind.TIME_ATTACK_SPRINT
        && run.reachedGoal()
        && run.finishTimeMs() > 0L
        && run.finishTimeMs() <= mode.sprintThresholdMs()) {
      double scaled = base * mode.sprintMultiplier();
      if (scaled >= Integer.MAX_VALUE) {
        return Integer.MAX_VALUE;
      }
      return clampToNonNegativeInt(Math.round(scaled));
    }
    return clampToNonNegativeInt(base);
  }

  private static int clampToNonNegativeInt(long value) {
    if (value <= 0L) {
      return 0;
    }
    if (value >= Integer.MAX_VALUE) {
      return Integer.MAX_VALUE;
    }
    return (int) value;
  }

  private static long sortableFinishTime(long finishTimeMs) {
    return finishTimeMs > 0L ? finishTimeMs : Long.MAX_VALUE;
  }

  private static void validateMatchInput(ModeConfig mode, List<PlayerRunRecord> runs) {
    if (mode == null || runs == null) {
      throw new IllegalArgumentException("ModeConfig and runs must not be null");
    }
    if (!L007MiniGameModeCatalog.isPartySizeEligible(mode, runs.size())) {
      throw new IllegalArgumentException(
          "Party size "
              + runs.size()
              + " outside eligible range ["
              + mode.minPlayers()
              + ", "
              + mode.maxPlayers()
              + "] for mode "
              + mode.modeCode());
    }
    Set<Integer> seenCharacterIds = new HashSet<>(runs.size() * 2);
    for (PlayerRunRecord run : runs) {
      validatePlayerRun(run, seenCharacterIds);
    }
  }

  private static void validatePlayerRun(PlayerRunRecord run, Set<Integer> seenCharacterIds) {
    if (run == null) {
      throw new IllegalArgumentException("PlayerRunRecord must not be null");
    }
    if (run.characterId() <= 0) {
      throw new IllegalArgumentException("characterId must be positive: " + run.characterId());
    }
    if (run.stepsTaken() < 0 || run.turnTimeoutCount() < 0 || run.obstacleHitCount() < 0) {
      throw new IllegalArgumentException(
          "Negative run counters for characterId=" + run.characterId());
    }
    if (!seenCharacterIds.add(run.characterId())) {
      throw new IllegalArgumentException("Duplicate characterId in match: " + run.characterId());
    }
  }

  private static String safeName(String name) {
    return name == null ? "" : name;
  }
}
