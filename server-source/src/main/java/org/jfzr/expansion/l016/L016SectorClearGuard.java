// 【模块职责】提供副本普通扇区清场前置守卫与 clearedSectors 写入前二次校验，阻断未分类存活怪（pendingAlive）导致的提前开门。
// 【上游入口与下游输出】供 StageSectorProgress.checkOrdinarySectorClear 与 StageWaveRuntime.passage 接线调用，输出确定性放行/拒绝结论与原因码。
// 【线程模型与不变量】纯函数无共享可变状态，线程安全；任何 pendingAliveCount != 0（含负数防御）均严格拒绝清场与绕过门禁。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更判定逻辑后运行 python3 server-source/build.py 与 org.jfzr.expansion.L016PendingAliveClearGuardTest。
package org.jfzr.expansion.l016;

import java.util.Objects;
import java.util.Set;

/**
 * Deterministic sector-clear guard closing the {@code pendingAlive} bypass window in
 * {@code StageSectorProgress.checkOrdinarySectorClear}.
 */
public final class L016SectorClearGuard {
  private L016SectorClearGuard() {}

  /** Reason why an ordinary sector clear or {@code clearedSectors} write was rejected. */
  public enum RejectReason {
    ALREADY_CLEARED,
    INVALID_PENDING_ALIVE_COUNT,
    PENDING_UNCLASSIFIED_ACTORS,
    NO_KNOWN_NPCS,
    NO_CLASSIFIED_NPCS,
    LIVING_ABOVE_THRESHOLD,
    INVALID_SECTOR_KEY
  }

  /** Immutable evaluation outcome for diagnostics, risk control, and logging. */
  public record ClearDecision(boolean allowed, RejectReason rejectReason) {
    public ClearDecision {
      if (allowed && rejectReason != null) {
        throw new IllegalArgumentException("Allowed decision must not carry a rejectReason");
      }
      if (!allowed && rejectReason == null) {
        throw new IllegalArgumentException("Rejected decision requires a non-null rejectReason");
      }
    }

    public static ClearDecision allow() {
      return new ClearDecision(true, null);
    }

    public static ClearDecision deny(RejectReason reason) {
      return new ClearDecision(false, Objects.requireNonNull(reason, "reason"));
    }

    public boolean isBlocked() {
      return !allowed;
    }
  }

  /**
   * Evaluates whether an ordinary (non-boss, non-tower) sector satisfies all clear preconditions.
   *
   * <p>When {@code pendingAliveCount == 0}, this is 100% equivalent to the original
   * {@code StageSectorProgress.checkOrdinarySectorClear} predicate. Any {@code pendingAliveCount > 0}
   * is blocked with {@link RejectReason#PENDING_UNCLASSIFIED_ACTORS}, and any negative count is
   * defensively rejected with {@link RejectReason#INVALID_PENDING_ALIVE_COUNT}.
   */
  public static ClearDecision evaluateOrdinaryClear(
      boolean cleared,
      int knownNpcCount,
      int classifiedCount,
      int livingCount,
      int clearThreshold,
      int pendingAliveCount) {
    if (cleared) {
      return ClearDecision.deny(RejectReason.ALREADY_CLEARED);
    }
    if (pendingAliveCount < 0) {
      return ClearDecision.deny(RejectReason.INVALID_PENDING_ALIVE_COUNT);
    }
    if (pendingAliveCount > 0) {
      return ClearDecision.deny(RejectReason.PENDING_UNCLASSIFIED_ACTORS);
    }
    if (knownNpcCount <= 0) {
      return ClearDecision.deny(RejectReason.NO_KNOWN_NPCS);
    }
    if (classifiedCount <= 0) {
      return ClearDecision.deny(RejectReason.NO_CLASSIFIED_NPCS);
    }
    if (livingCount > clearThreshold) {
      return ClearDecision.deny(RejectReason.LIVING_ABOVE_THRESHOLD);
    }
    return ClearDecision.allow();
  }

  /** Convenience boolean gate for 2-line wiring in {@code StageSectorProgress.checkOrdinarySectorClear}. */
  public static boolean allowOrdinaryClear(
      boolean cleared,
      int knownNpcCount,
      int classifiedCount,
      int livingCount,
      int clearThreshold,
      int pendingAliveCount) {
    return evaluateOrdinaryClear(
            cleared, knownNpcCount, classifiedCount, livingCount, clearThreshold, pendingAliveCount)
        .allowed();
  }

  /**
   * Secondary validation helper executed right before recording a sector into
   * {@code session.clearedSectors()}.
   */
  public static ClearDecision validateClearedSectorWrite(
      String stage,
      String sector,
      Set<String> clearedSectors,
      int pendingAliveCount,
      int livingCount,
      int clearThreshold) {
    if (sector == null || sector.isBlank()) {
      return ClearDecision.deny(RejectReason.INVALID_SECTOR_KEY);
    }
    String key = formatSectorKey(stage, sector);
    if (clearedSectors != null && clearedSectors.contains(key)) {
      return ClearDecision.deny(RejectReason.ALREADY_CLEARED);
    }
    if (pendingAliveCount < 0) {
      return ClearDecision.deny(RejectReason.INVALID_PENDING_ALIVE_COUNT);
    }
    if (pendingAliveCount > 0) {
      return ClearDecision.deny(RejectReason.PENDING_UNCLASSIFIED_ACTORS);
    }
    if (livingCount > clearThreshold) {
      return ClearDecision.deny(RejectReason.LIVING_ABOVE_THRESHOLD);
    }
    return ClearDecision.allow();
  }

  /** Boolean convenience wrapper around {@link #validateClearedSectorWrite}. */
  public static boolean canRememberClearedSector(
      String stage,
      String sector,
      Set<String> clearedSectors,
      int pendingAliveCount,
      int livingCount,
      int clearThreshold) {
    return validateClearedSectorWrite(
            stage, sector, clearedSectors, pendingAliveCount, livingCount, clearThreshold)
        .allowed();
  }

  /**
   * Double-defense helper for {@code StageWaveRuntime.passage}: even if a sector key is already
   * present in {@code session.clearedSectors()}, bypassing the {@code PENDING_ACTORS} gate is only
   * permitted when {@code pendingAliveCount == 0}.
   */
  public static boolean allowClearedSectorBypass(int pendingAliveCount) {
    return pendingAliveCount == 0;
  }

  /** Builds the canonical {@code stage/sector} key matching {@code StageSectorProgress.rememberClearedSector}. */
  public static String formatSectorKey(String stage, String sector) {
    String normalizedStage = stage == null ? "" : stage;
    String normalizedSector = sector == null ? "" : sector;
    return normalizedStage + "/" + normalizedSector;
  }
}
