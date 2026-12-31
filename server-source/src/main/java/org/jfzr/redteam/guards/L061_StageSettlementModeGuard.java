// 【模块职责】隔离跨模式通关结算（排除混沌塔等独立结算副本），并提供精确榜单模式白名单分类与房间真实清场扇区数裁决。
// 【上游入口与下游输出】供 StageClearRewards 与 StageG12LifecycleBridge 接入；纯函数无状态裁决，不修改既有协议或存储表结构。
// 【线程模型与不变量】所有集合与方法均为不可变/无状态线程安全；独立结算副本永不进入普通提交或 Arena 榜单，扇区数绝不从难度名推导。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更白名单或独立模式集合后运行 python3 server-source/build.py 与 org.jfzr.redteam.L061_StageClearLootFuzzTest。

package org.jfzr.redteam.guards;

import java.util.Locale;
import java.util.Set;
import org.jfzr.combat.ChaosTower;
import org.jfzr.feature.StageGradedRewardStore;
import org.jfzr.feature.StageRankingStore;

public final class L061_StageSettlementModeGuard {
  public enum RankingMode {
    ARENA,
    MONSTER_WAVE,
    STANDARD
  }

  public static final int MIN_CLEARED_SECTORS = 1;
  public static final int MAX_CLEARED_SECTORS = StageRankingStore.MAX_CLEAR_SECTORS;

  private static final Set<String> INDEPENDENT_SETTLEMENT_STAGES =
      Set.of(normalizeKey(ChaosTower.ID));

  private static final Set<String> DEFAULT_ARENA_STAGES =
      Set.of(
          normalizeKey(StageGradedRewardStore.DEFAULT_GRADED_STAGE),
          "ARENA_STAGE01",
          "ARENA_STAGE02",
          "ARENA_STAGE03");

  private static final Set<String> DEFAULT_MONSTER_WAVE_STAGES =
      Set.of(
          "MONSTERWAVE_STAGE01",
          "MONSTERWAVE_STAGE02",
          "MONSTERWAVE_STAGE03",
          "EVENT_MONSTERWAVE");

  private L061_StageSettlementModeGuard() {}

  /**
   * Returns true only when the stage may settle through standard 0x3BBF -> stage_clear_commit.
   * Independent settlement modes such as ChaosTower_Rank settle via TowerSettlement and are excluded.
   */
  public static boolean isStandardClearEligible(String stageId) {
    String key = normalizeKey(stageId);
    if (key.isEmpty()) {
      return false;
    }
    return !INDEPENDENT_SETTLEMENT_STAGES.contains(key);
  }

  /**
   * Classifies a stage into ARENA, MONSTER_WAVE, or STANDARD using exact canonical whitelists.
   * Broad substring heuristics (e.g., CHAOS/TOWER/INFINITE/GRADED/ARENA) are strictly forbidden.
   */
  public static RankingMode classifyRankingMode(String stageId) {
    return classifyRankingMode(stageId, DEFAULT_ARENA_STAGES, DEFAULT_MONSTER_WAVE_STAGES);
  }

  /**
   * Classifies a stage against explicit caller-supplied Arena and MonsterWave whitelists.
   * Independent settlement stages always classify as STANDARD and never enter Arena/MonsterWave.
   */
  public static RankingMode classifyRankingMode(
      String stageId, Set<String> arenaWhitelist, Set<String> monsterWaveWhitelist) {
    String key = normalizeKey(stageId);
    if (key.isEmpty() || INDEPENDENT_SETTLEMENT_STAGES.contains(key)) {
      return RankingMode.STANDARD;
    }
    if (containsNormalized(monsterWaveWhitelist, key)) {
      return RankingMode.MONSTER_WAVE;
    }
    if (containsNormalized(arenaWhitelist, key)) {
      return RankingMode.ARENA;
    }
    return RankingMode.STANDARD;
  }

  public static boolean isArenaStage(String stageId) {
    return classifyRankingMode(stageId) == RankingMode.ARENA;
  }

  public static boolean isMonsterWaveStage(String stageId) {
    return classifyRankingMode(stageId) == RankingMode.MONSTER_WAVE;
  }

  /**
   * Resolves authoritative cleared sector count strictly from server-recorded room sector count.
   * Enforces lower bound 1 and upper bound StageRankingStore.MAX_CLEAR_SECTORS; never derives from difficulty.
   */
  public static int resolveAuthoritativeClearedSectors(int recordedSectorCount) {
    if (recordedSectorCount <= MIN_CLEARED_SECTORS) {
      return MIN_CLEARED_SECTORS;
    }
    return Math.min(recordedSectorCount, MAX_CLEARED_SECTORS);
  }

  /**
   * Counts cleared sectors recorded in the server room for the specified stage only,
   * then delegates to {@link #resolveAuthoritativeClearedSectors(int)}.
   */
  public static int resolveAuthoritativeClearedSectors(
      Set<String> roomClearedSectors, String stageId) {
    if (roomClearedSectors == null || roomClearedSectors.isEmpty()) {
      return MIN_CLEARED_SECTORS;
    }
    String stageKey = normalizeKey(stageId);
    if (stageKey.isEmpty()) {
      return resolveAuthoritativeClearedSectors(roomClearedSectors.size());
    }
    String prefix = stageKey + "/";
    int matched = 0;
    for (String entry : roomClearedSectors) {
      if (entry != null && normalizeKey(entry).startsWith(prefix)) {
        matched++;
      }
    }
    return resolveAuthoritativeClearedSectors(matched);
  }

  public static Set<String> independentSettlementStages() {
    return INDEPENDENT_SETTLEMENT_STAGES;
  }

  public static Set<String> defaultArenaStages() {
    return DEFAULT_ARENA_STAGES;
  }

  public static Set<String> defaultMonsterWaveStages() {
    return DEFAULT_MONSTER_WAVE_STAGES;
  }

  private static String normalizeKey(String raw) {
    if (raw == null) {
      return "";
    }
    return raw.trim().toUpperCase(Locale.ROOT);
  }

  private static boolean containsNormalized(Set<String> candidates, String targetKey) {
    if (candidates == null || candidates.isEmpty()) {
      return false;
    }
    if (candidates.contains(targetKey)) {
      return true;
    }
    for (String candidate : candidates) {
      if (targetKey.equals(normalizeKey(candidate))) {
        return true;
      }
    }
    return false;
  }
}
