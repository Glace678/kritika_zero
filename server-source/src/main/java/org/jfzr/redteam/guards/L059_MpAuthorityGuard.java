// 【模块职责】隔离并校验技能权威蓝耗换算与客户端 OP_CHANGE_MP_RESULTS 批次 MP 上报，防止批拆分回蓝、负蓝耗与百分比截断。
// 【上游入口与下游输出】CombatActionRouter.resolveSkillMpCost 与 P12CombatReports.applyMpBatch 调用本胶囊；输出权威蓝耗与只读审计结果。
// 【线程模型与不变量】全静态无状态纯函数，线程安全；默认 fail-closed，客户端 MP 批次仅作观测审计，绝不覆盖服务端权威 combatPlayerMp。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改阈值或换算逻辑后必须运行 L059_SkillCooldownCancelFuzzTest 核对与 SkillCast.openCastWindow 一致性。
package org.jfzr.redteam.guards;

import java.util.List;
import org.jfzr.session.Session;

/**
 * Fail-closed MP authority guard capsule for L059.
 *
 * <p>Eliminates two MP authority bypasses:
 * <ul>
 *   <li>Percentage {@code ConsumeMp} values in {@code (0, 0.5)} being truncated to {@code 0L} by
 *       {@code RegisteredSkillCatalog.mpCost}, and negative/non-finite/overflowing costs.</li>
 *   <li>Client {@code OP_CHANGE_MP_RESULTS} (0x04B1) batches bypassing per-entry 50% checks via
 *       split positive entries (e.g. {@code 2 x +500}), negative delta smuggling, or
 *       {@code Integer.MIN_VALUE} overflow, and directly mutating {@code session.combatPlayerMp}.</li>
 * </ul>
 */
public final class L059_MpAuthorityGuard {
  public static final int MAX_BATCH_ENTRIES = 256;
  public static final double MAX_SINGLE_MP_RATIO = 0.50;
  private static final double LONG_MAX_EXCLUSIVE_BOUND = Math.scalb(1.0, 63);

  private L059_MpAuthorityGuard() {}

  /** Single decoded (serial, deltaMp) entry from OP_CHANGE_MP_RESULTS. */
  public record MpDeltaEntry(int serial, int deltaMp) {}

  /**
   * Immutable validation outcome for a client MP batch packet.
   * {@code shouldMutateAuthoritativeMp} is always {@code false} (fail-closed audit-only policy).
   */
  public record BatchValidationResult(
      boolean allowed,
      boolean shouldMutateAuthoritativeMp,
      String reason,
      double authoritativeMp,
      long playerPositiveTotal,
      long playerNetDelta,
      int playerEntryCount) {

    public static BatchValidationResult rejected(
        String reason, double authoritativeMp, long positiveTotal, long netDelta, int playerCount) {
      return new BatchValidationResult(
          false, false, reason, authoritativeMp, positiveTotal, netDelta, playerCount);
    }

    public static BatchValidationResult auditOnly(
        String reason, double authoritativeMp, long positiveTotal, long netDelta, int playerCount) {
      return new BatchValidationResult(
          true, false, reason, authoritativeMp, positiveTotal, netDelta, playerCount);
    }
  }

  /**
   * Resolves authoritative skill MP cost aligned strictly with {@code SkillCast.openCastWindow}:
   * {@code catalogConsumeMp <= 1.0 ? Math.ceil(catalogConsumeMp * maxMp) : Math.ceil(catalogConsumeMp)}.
   *
   * @throws IllegalArgumentException if {@code catalogConsumeMp} is NaN, infinite, negative, or
   *     overflows {@code long}, or if {@code maxMp} is non-finite or {@code <= 0.0}.
   */
  public static long resolveAuthoritativeMpCost(double catalogConsumeMp, double maxMp) {
    if (!Double.isFinite(catalogConsumeMp) || catalogConsumeMp < 0.0) {
      throw new IllegalArgumentException(
          "Rejected invalid catalogConsumeMp: " + catalogConsumeMp);
    }
    if (!Double.isFinite(maxMp) || maxMp <= 0.0) {
      throw new IllegalArgumentException("Rejected invalid authoritative maxMp: " + maxMp);
    }
    if (catalogConsumeMp == 0.0) {
      return 0L;
    }
    double rawCost = catalogConsumeMp <= 1.0 ? catalogConsumeMp * maxMp : catalogConsumeMp;
    double ceiled = Math.ceil(rawCost);
    if (!Double.isFinite(ceiled) || ceiled < 0.0 || ceiled >= LONG_MAX_EXCLUSIVE_BOUND) {
      throw new IllegalArgumentException("Rejected overflowing authoritative MP cost: " + ceiled);
    }
    return (long) ceiled;
  }

  /**
   * Fail-closed validation for client {@code OP_CHANGE_MP_RESULTS} batches with zero server-authorized
   * recovery budget. Client MP batches are strictly audit-only and never overwrite authoritative MP.
   */
  public static BatchValidationResult validateMpBatchPacket(
      int playerSerial, List<MpDeltaEntry> entries, double currentMp, double maxMp) {
    return validateMpBatchPacket(playerSerial, entries, currentMp, maxMp, 0L);
  }

  /**
   * Validates a client {@code OP_CHANGE_MP_RESULTS} batch against overflow, negative delta smuggling,
   * per-entry ratio caps, and cumulative server-authorized recovery budget.
   */
  public static BatchValidationResult validateMpBatchPacket(
      int playerSerial,
      List<MpDeltaEntry> entries,
      double currentMp,
      double maxMp,
      long authorizedRecoveryBudget) {
    BatchValidationResult precheckFailure =
        validatePreconditions(entries, currentMp, maxMp, authorizedRecoveryBudget);
    if (precheckFailure != null) {
      return precheckFailure;
    }
    long maxSingleCap = Math.max(1L, Math.round(maxMp * MAX_SINGLE_MP_RATIO));
    return scanBatchEntries(
        playerSerial, entries, currentMp, maxSingleCap, authorizedRecoveryBudget);
  }

  /**
   * Session-bound audit wrapper for {@code P12CombatReports.applyMpBatch}. Reads authoritative MP
   * state from {@code session} and guarantees zero mutation to {@code session.combatPlayerMp()}.
   */
  public static BatchValidationResult auditSessionMpBatch(
      Session session, List<MpDeltaEntry> entries) {
    if (session == null) {
      return BatchValidationResult.rejected("NULL_SESSION", 0.0, 0L, 0L, 0);
    }
    double currentMp = session.combatPlayerMp();
    double maxMp = session.actorStatusValues().getOrDefault("MaxMp", 0.0);
    return validateMpBatchPacket(session.playerSerial(), entries, currentMp, maxMp, 0L);
  }

  private static BatchValidationResult validatePreconditions(
      List<MpDeltaEntry> entries, double currentMp, double maxMp, long authorizedRecoveryBudget) {
    double safeMp = Double.isFinite(currentMp) ? currentMp : 0.0;
    if (entries == null || entries.isEmpty()) {
      return BatchValidationResult.rejected("EMPTY_OR_NULL_BATCH", safeMp, 0L, 0L, 0);
    }
    if (entries.size() > MAX_BATCH_ENTRIES) {
      return BatchValidationResult.rejected("BATCH_SIZE_EXCEEDED", safeMp, 0L, 0L, 0);
    }
    if (!Double.isFinite(maxMp) || maxMp <= 0.0) {
      return BatchValidationResult.rejected("INVALID_MAX_MP", safeMp, 0L, 0L, 0);
    }
    if (!Double.isFinite(currentMp) || currentMp < 0.0 || currentMp > maxMp) {
      return BatchValidationResult.rejected("INVALID_CURRENT_MP", safeMp, 0L, 0L, 0);
    }
    if (authorizedRecoveryBudget < 0L) {
      return BatchValidationResult.rejected("INVALID_RECOVERY_BUDGET", currentMp, 0L, 0L, 0);
    }
    return null;
  }

  private static BatchValidationResult scanBatchEntries(
      int playerSerial,
      List<MpDeltaEntry> entries,
      double currentMp,
      long maxSingleCap,
      long authorizedRecoveryBudget) {
    long positiveTotal = 0L;
    long netDelta = 0L;
    int playerEntries = 0;

    for (MpDeltaEntry entry : entries) {
      if (entry == null) {
        return BatchValidationResult.rejected(
            "NULL_BATCH_ENTRY", currentMp, positiveTotal, netDelta, playerEntries);
      }
      int deltaMp = entry.deltaMp();
      if (deltaMp == Integer.MIN_VALUE) {
        return BatchValidationResult.rejected(
            "DELTA_ABS_OVERFLOW", currentMp, positiveTotal, netDelta, playerEntries);
      }
      if (entry.serial() != playerSerial) {
        continue;
      }
      playerEntries++;
      BatchValidationResult entryError =
          checkPlayerEntry(deltaMp, currentMp, maxSingleCap, positiveTotal, netDelta, playerEntries);
      if (entryError != null) {
        return entryError;
      }
      try {
        positiveTotal = Math.addExact(positiveTotal, (long) deltaMp);
        netDelta = Math.addExact(netDelta, (long) deltaMp);
      } catch (ArithmeticException overflow) {
        return BatchValidationResult.rejected(
            "CUMULATIVE_MP_OVERFLOW", currentMp, positiveTotal, netDelta, playerEntries);
      }
      if (positiveTotal > authorizedRecoveryBudget) {
        return BatchValidationResult.rejected(
            "CLIENT_MP_RECOVERY_EXCEEDS_BUDGET", currentMp, positiveTotal, netDelta, playerEntries);
      }
    }

    String auditReason =
        playerEntries == 0 ? "AUDIT_ONLY_NON_PLAYER_BATCH" : "AUDIT_ONLY_NO_MUTATION";
    return BatchValidationResult.auditOnly(
        auditReason, currentMp, positiveTotal, netDelta, playerEntries);
  }

  private static BatchValidationResult checkPlayerEntry(
      int deltaMp,
      double currentMp,
      long maxSingleCap,
      long positiveTotal,
      long netDelta,
      int playerEntries) {
    if (deltaMp < 0) {
      return BatchValidationResult.rejected(
          "NEGATIVE_CLIENT_MP_DELTA", currentMp, positiveTotal, netDelta, playerEntries);
    }
    if (deltaMp > maxSingleCap) {
      return BatchValidationResult.rejected(
          "SINGLE_ENTRY_MP_RATIO_EXCEEDED", currentMp, positiveTotal, netDelta, playerEntries);
    }
    return null;
  }
}
