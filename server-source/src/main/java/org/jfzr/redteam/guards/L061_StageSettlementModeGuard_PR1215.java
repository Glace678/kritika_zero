// 【模块职责】严格隔离副本模式与榜单/分级阶段奖励路由，阻断 ChaosTower_Rank+HERO 跨模式污染与越级领奖。
// 【上游入口与下游输出】StageG12LifecycleBridge.applyPendingRow 调用；根据关卡 ID、难度与真实清层数输出权威路由与层数上限。
// 【线程模型与不变量】无状态纯函数，线程安全；混沌塔绝不写入 ARENA 榜或 ARENA_GRADED，且不以 HERO 难度名虚增层数。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增终局模式须显式归类并保持互斥；修改后运行 L061_StageClearLootFuzzTest_PR1215。

package org.jfzr.redteam.guards;

import java.util.Locale;
import org.jfzr.combat.ChaosTower;
import org.jfzr.feature.StageGradedRewardStore;
import org.jfzr.feature.StageRankingStore;

public final class L061_StageSettlementModeGuard_PR1215 {
  public enum Mode {
    MONSTER_WAVE,
    CHAOS_TOWER,
    ARENA,
    NORMAL_STAGE
  }

  public record Classification(
      Mode mode,
      String targetBoard,
      boolean allowArenaGradedTrack,
      boolean allowArenaClearCount,
      int cappedClearedSectors,
      String reason) {}

  private L061_StageSettlementModeGuard_PR1215() {}

  public static Classification classify(
      String stageId, String difficulty, int actualClearedSectors) {
    String trimmed = stageId == null ? "" : stageId.trim();
    if (trimmed.isEmpty()) {
      return new Classification(Mode.NORMAL_STAGE, "", false, false, 0, "EMPTY_STAGE");
    }
    Mode mode = resolveMode(trimmed);
    int safeSectors = resolveSafeSectors(mode, difficulty, actualClearedSectors);
    return switch (mode) {
      case CHAOS_TOWER -> new Classification(
          Mode.CHAOS_TOWER, StageRankingStore.BOARD_CHAOS_TOWER, false, false, safeSectors, "OK");
      case MONSTER_WAVE -> new Classification(
          Mode.MONSTER_WAVE, StageRankingStore.BOARD_MONSTER_WAVE, false, false, safeSectors, "OK");
      case ARENA -> new Classification(
          Mode.ARENA, StageRankingStore.BOARD_ARENA, true, true, safeSectors, "OK");
      case NORMAL_STAGE -> new Classification(
          Mode.NORMAL_STAGE, "", false, false, safeSectors, "NORMAL_STAGE");
    };
  }

  public static boolean canWriteBoard(String stageId, String targetBoard) {
    if (targetBoard == null || targetBoard.isBlank()) {
      return false;
    }
    Classification classified = classify(stageId, "", 1);
    return targetBoard.equals(classified.targetBoard());
  }

  public static boolean canRecordGradedTrack(String stageId, String gradedStageId) {
    if (gradedStageId == null || gradedStageId.isBlank()) {
      return false;
    }
    Classification classified = classify(stageId, "", 1);
    if (StageGradedRewardStore.DEFAULT_GRADED_STAGE.equals(gradedStageId)) {
      return classified.allowArenaGradedTrack();
    }
    return classified.mode() != Mode.CHAOS_TOWER
        && gradedStageId.equalsIgnoreCase(stageId == null ? "" : stageId.trim());
  }

  public static int safeClearedSectors(String stageId, String difficulty, int actualClearedSectors) {
    return classify(stageId, difficulty, actualClearedSectors).cappedClearedSectors();
  }

  private static Mode resolveMode(String stageId) {
    if (ChaosTower.ID.equalsIgnoreCase(stageId)) {
      return Mode.CHAOS_TOWER;
    }
    String upper = stageId.toUpperCase(Locale.ROOT);
    if (upper.contains("CHAOS_TOWER") || upper.contains("CHAOSTOWER")) {
      return Mode.CHAOS_TOWER;
    }
    if (upper.contains("MONSTERWAVE")
        || upper.contains("MONSTER_WAVE")
        || upper.startsWith("WAVE")
        || upper.contains("_WAVE")) {
      return Mode.MONSTER_WAVE;
    }
    if (upper.contains("ARENA") || upper.contains("GRADED") || upper.contains("INFINITE")) {
      return Mode.ARENA;
    }
    return Mode.NORMAL_STAGE;
  }

  private static int resolveSafeSectors(Mode mode, String difficulty, int actualClearedSectors) {
    if (actualClearedSectors > 0) {
      return Math.min(actualClearedSectors, StageRankingStore.MAX_CLEAR_SECTORS);
    }
    if (mode == Mode.CHAOS_TOWER || mode == Mode.NORMAL_STAGE) {
      return 1;
    }
    int numericTier = parseTrailingPositiveInt(difficulty);
    return numericTier > 0 ? Math.min(numericTier, StageRankingStore.MAX_CLEAR_SECTORS) : 1;
  }

  private static int parseTrailingPositiveInt(String text) {
    if (text == null || text.isBlank()) {
      return 0;
    }
    String trimmed = text.trim();
    int end = trimmed.length();
    int start = end;
    while (start > 0 && Character.isDigit(trimmed.charAt(start - 1))) {
      start--;
    }
    if (start == end) {
      return 0;
    }
    try {
      return Math.max(0, Integer.parseInt(trimmed.substring(start, end)));
    } catch (NumberFormatException overflow) {
      return 0;
    }
  }
}
