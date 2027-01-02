// 【模块职责】声明式定义 L007 组队小游戏多模式规则目录与棋盘格事件判定引擎。
// 【上游入口与下游输出】供 L007 结算器与协议快照只读查询模式参数、人数门槛、棋盘格事件与冲线规则。
// 【线程模型与不变量】全静态不可变配置与纯函数判定，无共享可变状态，棋盘格位置严格夹逼在 [0, boardTiles]。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更模式阈值或格事件后运行 L007MiniGameModesAndSnapshotTest。
package org.jfzr.expansion.l007;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jfzr.protocol.OpcodeHash;

public final class L007MiniGameModeCatalog {
  public static final int MODE_TYPE_OBSTACLE_RACE = 1;
  public static final int MODE_TYPE_TEAM_COOP = 2;
  public static final int MODE_TYPE_TIME_ATTACK_SPRINT = 3;

  public enum ModeKind {
    OBSTACLE_RACE,
    TEAM_COOP,
    TIME_ATTACK_SPRINT
  }

  public enum TileEventKind {
    NORMAL,
    BOOST,
    OBSTACLE,
    COOP_SWITCH,
    BONUS_GOLD,
    GOAL
  }

  public record ModeConfig(
      int modeType,
      ModeKind kind,
      String modeCode,
      int modeHash,
      int boardIndex,
      int boardTiles,
      int minPlayers,
      int maxPlayers,
      int maxRounds,
      int timeLimitSec,
      long targetFinishMs,
      int targetMaxSteps,
      int teamMilestoneScore,
      long sprintThresholdMs,
      double sprintMultiplier,
      long baseClearGold,
      String easterEggChestItemId,
      int easterEggChestCount,
      Set<Integer> obstacleTiles,
      Set<Integer> boostTiles,
      Set<Integer> coopSwitchTiles,
      Set<Integer> bonusGoldTiles) {}

  public record TileStepOutcome(
      int newPosition,
      TileEventKind eventKind,
      int scoreDelta,
      int teamScoreDelta,
      boolean obstacleHit,
      boolean reachedGoal) {}

  private static final ModeConfig OBSTACLE_RACE_CONFIG =
      new ModeConfig(
          MODE_TYPE_OBSTACLE_RACE,
          ModeKind.OBSTACLE_RACE,
          "OBSTACLE_RACE",
          modeHashFor("PartyMiniGame::OBSTACLE_RACE"),
          1,
          24,
          2,
          4,
          10,
          180,
          90_000L,
          10,
          0,
          0L,
          1.0,
          500L,
          "Item_MiniGame_ObstaclePerfect_Box",
          1,
          Set.of(4, 9, 14, 19),
          Set.of(3, 11, 17),
          Set.of(),
          Set.of(6, 12, 18));

  private static final ModeConfig TEAM_COOP_CONFIG =
      new ModeConfig(
          MODE_TYPE_TEAM_COOP,
          ModeKind.TEAM_COOP,
          "TEAM_COOP",
          modeHashFor("PartyMiniGame::TEAM_COOP"),
          2,
          24,
          2,
          4,
          12,
          210,
          150_000L,
          12,
          600,
          0L,
          1.0,
          450L,
          "Item_MiniGame_TeamCoop_Box",
          1,
          Set.of(13, 21),
          Set.of(7, 16),
          Set.of(5, 10, 15, 20),
          Set.of(6, 18));

  private static final ModeConfig TIME_ATTACK_SPRINT_CONFIG =
      new ModeConfig(
          MODE_TYPE_TIME_ATTACK_SPRINT,
          ModeKind.TIME_ATTACK_SPRINT,
          "TIME_ATTACK_SPRINT",
          modeHashFor("PartyMiniGame::TIME_ATTACK_SPRINT"),
          3,
          24,
          2,
          4,
          8,
          90,
          45_000L,
          8,
          0,
          30_000L,
          1.5,
          600L,
          "Item_MiniGame_TimeAttackPerfect_Box",
          1,
          Set.of(8, 16),
          Set.of(2, 6, 10, 14, 18, 22),
          Set.of(),
          Set.of(12));

  private static final List<ModeConfig> ALL_MODES =
      List.of(OBSTACLE_RACE_CONFIG, TEAM_COOP_CONFIG, TIME_ATTACK_SPRINT_CONFIG);

  private static final Map<Integer, ModeConfig> BY_MODE_TYPE =
      Map.of(
          MODE_TYPE_OBSTACLE_RACE, OBSTACLE_RACE_CONFIG,
          MODE_TYPE_TEAM_COOP, TEAM_COOP_CONFIG,
          MODE_TYPE_TIME_ATTACK_SPRINT, TIME_ATTACK_SPRINT_CONFIG);

  private static final Map<ModeKind, ModeConfig> BY_KIND =
      Map.of(
          ModeKind.OBSTACLE_RACE, OBSTACLE_RACE_CONFIG,
          ModeKind.TEAM_COOP, TEAM_COOP_CONFIG,
          ModeKind.TIME_ATTACK_SPRINT, TIME_ATTACK_SPRINT_CONFIG);

  private L007MiniGameModeCatalog() {}

  private static int modeHashFor(String key) {
    return (int) (OpcodeHash.hash(key) & 0xFFFF_FFFFL);
  }

  public static List<ModeConfig> allModes() {
    return ALL_MODES;
  }

  public static List<Integer> allModeHashes() {
    return ALL_MODES.stream().map(ModeConfig::modeHash).toList();
  }

  public static Optional<ModeConfig> findByModeType(int modeType) {
    return Optional.ofNullable(BY_MODE_TYPE.get(modeType));
  }

  public static ModeConfig resolveByModeType(int modeType) {
    ModeConfig config = BY_MODE_TYPE.get(modeType);
    if (config == null) {
      throw new IllegalArgumentException("Unsupported L007 minigame modeType: " + modeType);
    }
    return config;
  }

  public static ModeConfig resolveByKind(ModeKind kind) {
    if (kind == null) {
      throw new IllegalArgumentException("ModeKind must not be null");
    }
    return BY_KIND.get(kind);
  }

  public static boolean isPartySizeEligible(ModeConfig config, int playerCount) {
    if (config == null) {
      return false;
    }
    return playerCount >= config.minPlayers() && playerCount <= config.maxPlayers();
  }

  public static TileEventKind tileEventAt(ModeConfig config, int position) {
    if (config == null) {
      throw new IllegalArgumentException("ModeConfig must not be null");
    }
    if (position >= config.boardTiles()) {
      return TileEventKind.GOAL;
    }
    if (config.obstacleTiles().contains(position)) {
      return TileEventKind.OBSTACLE;
    }
    if (config.coopSwitchTiles().contains(position)) {
      return TileEventKind.COOP_SWITCH;
    }
    if (config.boostTiles().contains(position)) {
      return TileEventKind.BOOST;
    }
    if (config.bonusGoldTiles().contains(position)) {
      return TileEventKind.BONUS_GOLD;
    }
    return TileEventKind.NORMAL;
  }

  public static TileStepOutcome evaluateStep(
      ModeConfig config, int currentPosition, int diceRoll, boolean dodged, long elapsedMs) {
    if (config == null) {
      throw new IllegalArgumentException("ModeConfig must not be null");
    }
    if (currentPosition < 0 || diceRoll <= 0) {
      throw new IllegalArgumentException("Invalid step input: pos=" + currentPosition + ", roll=" + diceRoll);
    }
    int rawNext = Math.min(config.boardTiles(), currentPosition + diceRoll);
    TileEventKind event = tileEventAt(config, rawNext);
    return switch (event) {
      case GOAL -> evaluateGoalTile(config);
      case OBSTACLE -> evaluateObstacleTile(config, rawNext, dodged);
      case BOOST -> evaluateBoostTile(config, rawNext, dodged);
      case COOP_SWITCH -> new TileStepOutcome(rawNext, event, 40, 60, false, false);
      case BONUS_GOLD -> new TileStepOutcome(rawNext, event, 25, 0, false, false);
      case NORMAL -> evaluateNormalTile(config, rawNext);
    };
  }

  private static TileStepOutcome evaluateGoalTile(ModeConfig config) {
    int baseGoalScore = switch (config.kind()) {
      case OBSTACLE_RACE -> 120;
      case TEAM_COOP -> 100;
      case TIME_ATTACK_SPRINT -> 150;
    };
    int teamDelta = config.kind() == ModeKind.TEAM_COOP ? 80 : 0;
    return new TileStepOutcome(config.boardTiles(), TileEventKind.GOAL, baseGoalScore, teamDelta, false, true);
  }

  private static TileStepOutcome evaluateObstacleTile(ModeConfig config, int landedPos, boolean dodged) {
    if (dodged) {
      return new TileStepOutcome(landedPos, TileEventKind.OBSTACLE, 30, 0, false, false);
    }
    int pushBack = config.kind() == ModeKind.OBSTACLE_RACE ? 1 : 0;
    int penaltyPos = Math.max(0, landedPos - pushBack);
    int scorePenalty = config.kind() == ModeKind.TIME_ATTACK_SPRINT ? -40 : -35;
    if (config.kind() == ModeKind.TEAM_COOP) {
      scorePenalty = -20;
    }
    return new TileStepOutcome(penaltyPos, TileEventKind.OBSTACLE, scorePenalty, 0, true, false);
  }

  private static TileStepOutcome evaluateBoostTile(ModeConfig config, int landedPos, boolean dodged) {
    int extraSteps = config.kind() == ModeKind.TEAM_COOP ? 1 : 2;
    int boostedPos = Math.min(config.boardTiles(), landedPos + extraSteps);
    int boostScore = config.kind() == ModeKind.TIME_ATTACK_SPRINT ? 50 : 40;
    if (config.kind() == ModeKind.TEAM_COOP) {
      boostScore = 30;
    }
    TileEventKind landingEvent = tileEventAt(config, boostedPos);
    return switch (landingEvent) {
      case GOAL -> {
        TileStepOutcome goal = evaluateGoalTile(config);
        yield new TileStepOutcome(
            goal.newPosition(),
            TileEventKind.BOOST,
            boostScore + goal.scoreDelta(),
            goal.teamScoreDelta(),
            false,
            true);
      }
      case OBSTACLE -> {
        TileStepOutcome obstacle = evaluateObstacleTile(config, boostedPos, dodged);
        yield new TileStepOutcome(
            obstacle.newPosition(),
            TileEventKind.BOOST,
            boostScore + obstacle.scoreDelta(),
            0,
            obstacle.obstacleHit(),
            false);
      }
      case BONUS_GOLD -> new TileStepOutcome(boostedPos, TileEventKind.BOOST, boostScore + 25, 0, false, false);
      case COOP_SWITCH -> new TileStepOutcome(boostedPos, TileEventKind.BOOST, boostScore + 40, 60, false, false);
      case BOOST, NORMAL -> new TileStepOutcome(boostedPos, TileEventKind.BOOST, boostScore, 0, false, false);
    };
  }

  private static TileStepOutcome evaluateNormalTile(ModeConfig config, int landedPos) {
    int score = config.kind() == ModeKind.OBSTACLE_RACE ? 10 : 15;
    int teamDelta = config.kind() == ModeKind.TEAM_COOP ? 10 : 0;
    return new TileStepOutcome(landedPos, TileEventKind.NORMAL, score, teamDelta, false, false);
  }
}
