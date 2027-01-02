// 【模块职责】提供 L061 普通扇区清场、clearedSectors 写前校验与切图缓存短路二次守卫，阻断未分类存活怪（pendingAlive）提前开门与绕过门禁。
// 【上游入口与下游输出】对齐并复用 org.jfzr.expansion.l016.L016SectorClearGuard 契约，供 StageSectorProgress 与 StageWaveRuntime 接线调用并输出确定性裁决。
// 【线程模型与不变量】纯函数无共享可变状态，线程安全；任何 pendingAliveCount != 0（含负数防御）均严格拒绝清场、落盘缓存与切图短路。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更逻辑后执行 python3 server-source/build.py 与 org.jfzr.redteam.fuzz.L061_PendingAliveClearBypassTest。
package org.jfzr.redteam.guards;

import java.util.Set;
import org.jfzr.expansion.l016.L016SectorClearGuard;
import org.jfzr.expansion.l016.L016SectorClearGuard.ClearDecision;
import org.jfzr.expansion.l016.L016SectorClearGuard.RejectReason;

/**
 * Stateless redteam defense capsule closing the {@code pendingAlive} ordinary-sector clear and
 * {@code clearedSectors} passage-cache short-circuit bypass.
 *
 * <p>Contractually aligned with {@link L016SectorClearGuard}:
 *
 * <ul>
 *   <li>{@code pendingAliveCount > 0} is deterministically rejected with {@link
 *       RejectReason#PENDING_UNCLASSIFIED_ACTORS}.
 *   <li>{@code pendingAliveCount < 0} is defensively rejected with {@link
 *       RejectReason#INVALID_PENDING_ALIVE_COUNT}.
 *   <li>{@code pendingAliveCount == 0} is 100% equivalent to the original {@code
 *       StageSectorProgress.checkOrdinarySectorClear} predicate.
 * </ul>
 */
public final class L061_PendingAliveSectorClearGuard {
  private L061_PendingAliveSectorClearGuard() {}

  /**
   * Evaluates ordinary (non-boss, non-tower) sector clear preconditions with structured reason
   * codes for audit logging and risk telemetry.
   */
  public static ClearDecision evaluateOrdinaryClear(
      boolean cleared,
      int knownNpcCount,
      int classifiedCount,
      int livingCount,
      int clearThreshold,
      int pendingAliveCount) {
    return L016SectorClearGuard.evaluateOrdinaryClear(
        cleared, knownNpcCount, classifiedCount, livingCount, clearThreshold, pendingAliveCount);
  }

  /**
   * Single-line boolean gate for {@code StageSectorProgress.checkOrdinarySectorClear}.
   *
   * <p>Returns {@code true} iff {@code pendingAliveCount == 0} and all original ordinary-sector
   * clear conditions hold.
   */
  public static boolean allowOrdinaryClear(
      boolean cleared,
      int knownNpcCount,
      int classifiedCount,
      int livingCount,
      int clearThreshold,
      int pendingAliveCount) {
    return L016SectorClearGuard.allowOrdinaryClear(
        cleared, knownNpcCount, classifiedCount, livingCount, clearThreshold, pendingAliveCount);
  }

  /**
   * Secondary validation entry executed immediately before {@code
   * StageSectorProgress.rememberClearedSector} writes into {@code session.clearedSectors()}.
   */
  public static ClearDecision validateClearedSectorWrite(
      String stage,
      String sector,
      Set<String> clearedSectors,
      int pendingAliveCount,
      int livingCount,
      int clearThreshold) {
    return L016SectorClearGuard.validateClearedSectorWrite(
        stage, sector, clearedSectors, pendingAliveCount, livingCount, clearThreshold);
  }

  /** Boolean convenience wrapper around {@link #validateClearedSectorWrite}. */
  public static boolean canRememberClearedSector(
      String stage,
      String sector,
      Set<String> clearedSectors,
      int pendingAliveCount,
      int livingCount,
      int clearThreshold) {
    return L016SectorClearGuard.canRememberClearedSector(
        stage, sector, clearedSectors, pendingAliveCount, livingCount, clearThreshold);
  }

  /**
   * Structured evaluation for {@code StageWaveRuntime.passage} at the {@code clearedSectors}
   * cache-hit branch ({@code L105}).
   *
   * <p>Even when {@code session.clearedSectors()} contains the current {@code stage/sector} key,
   * short-circuiting past {@code livePassage}'s {@code PENDING_ACTORS} check is allowed only when
   * {@code pendingAliveCount == 0}.
   */
  public static ClearDecision evaluateClearedSectorBypass(int pendingAliveCount) {
    if (pendingAliveCount < 0) {
      return ClearDecision.deny(RejectReason.INVALID_PENDING_ALIVE_COUNT);
    }
    if (pendingAliveCount > 0) {
      return ClearDecision.deny(RejectReason.PENDING_UNCLASSIFIED_ACTORS);
    }
    return ClearDecision.allow();
  }

  /**
   * Single-line boolean gate for {@code StageWaveRuntime.passage} ({@code L105}): permits taking
   * the {@code clearedSectors} fast-path only when {@code pendingAliveCount == 0}.
   */
  public static boolean allowClearedSectorBypass(int pendingAliveCount) {
    return L016SectorClearGuard.allowClearedSectorBypass(pendingAliveCount);
  }

  /**
   * Full cache-hit predicate combining canonical {@code stage/sector} lookup with the {@code
   * pendingAliveCount == 0} guard.
   */
  public static boolean allowClearedSectorBypass(
      String stage, String sector, Set<String> clearedSectors, int pendingAliveCount) {
    if (sector == null || sector.isBlank() || clearedSectors == null) {
      return false;
    }
    String key = formatSectorKey(stage, sector);
    return clearedSectors.contains(key) && allowClearedSectorBypass(pendingAliveCount);
  }

  /** Builds the canonical {@code stage/sector} key matching {@code StageSectorProgress}. */
  public static String formatSectorKey(String stage, String sector) {
    return L016SectorClearGuard.formatSectorKey(stage, sector);
  }
}
