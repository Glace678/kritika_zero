// 【模块职责】为 P12CombatReports.applyMpBatch 提供与 jfzr.p9.enforceReports 开关解耦的纯审计零改写 MP 批量防线胶囊。
// 【上游入口与下游输出】P12CombatReports.applyMpBatch 调用本胶囊；复用 L059_MpAuthorityGuard 溢出安全聚合校验，输出只读审计裁决。
// 【线程模型与不变量】全静态无状态纯函数，线程安全；shouldMutateSessionMp() 恒为 false，绝不改写 session.combatPlayerMp，且任何负 deltaMp / Integer.MIN_VALUE 均标记 NEGATIVE_CLIENT_MP_DELTA。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改判定或解析逻辑后必须运行 L059_MpBatchDefaultEnforceFuzzTest 与 L059_SkillCooldownCancelFuzzTest。
package org.jfzr.redteam.guards;

import java.util.ArrayList;
import java.util.List;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.protocol.PacketReader;
import org.jfzr.redteam.guards.L059_MpAuthorityGuard.BatchValidationResult;
import org.jfzr.redteam.guards.L059_MpAuthorityGuard.MpDeltaEntry;
import org.jfzr.session.Session;

/**
 * Enforce-switch-independent, audit-only zero-mutation guard capsule for {@code
 * P12CombatReports.applyMpBatch}.
 *
 * <p>Guarantees that regardless of {@code jfzr.p9.enforceReports} (default {@code false}), client
 * {@code OP_CHANGE_MP_RESULTS} batches can never mutate {@code session.combatPlayerMp}, and all
 * negative player deltas (including {@code Integer.MIN_VALUE}) are rejected as {@code
 * NEGATIVE_CLIENT_MP_DELTA}.
 */
public final class L059_MpBatchZeroMutationGuard {
  public static final String NEGATIVE_CLIENT_MP_DELTA = "NEGATIVE_CLIENT_MP_DELTA";
  public static final int MAX_BATCH_ENTRIES = L059_MpAuthorityGuard.MAX_BATCH_ENTRIES;

  private L059_MpBatchZeroMutationGuard() {}

  /**
   * Immutable audit decision for a client MP batch packet.
   *
   * <p>{@code shouldMutateSessionMp} is structurally invariant to {@code false}.
   */
  public record ZeroMutationAuditResult(
      boolean allowed,
      boolean shouldMutateSessionMp,
      String reason,
      double authoritativeMp,
      long playerPositiveTotal,
      long playerNetDelta,
      int playerEntryCount,
      boolean enforceReportsEnabledSnapshot) {

    public ZeroMutationAuditResult {
      if (shouldMutateSessionMp) {
        throw new IllegalArgumentException("shouldMutateSessionMp must always be false");
      }
    }

    public static ZeroMutationAuditResult rejected(
        String reason, double authoritativeMp, long positiveTotal, long netDelta, int playerCount) {
      return new ZeroMutationAuditResult(
          false,
          false,
          reason,
          authoritativeMp,
          positiveTotal,
          netDelta,
          playerCount,
          FairPlayReportBridge.enforceReportsEnabled());
    }

    public static ZeroMutationAuditResult auditOnly(
        String reason, double authoritativeMp, long positiveTotal, long netDelta, int playerCount) {
      return new ZeroMutationAuditResult(
          true,
          false,
          reason,
          authoritativeMp,
          positiveTotal,
          netDelta,
          playerCount,
          FairPlayReportBridge.enforceReportsEnabled());
    }
  }

  /**
   * Audits decoded {@code OP_CHANGE_MP_RESULTS} entries for {@code playerSerial} without mutating
   * authoritative MP and independent of {@code jfzr.p9.enforceReports}.
   */
  public static ZeroMutationAuditResult auditBatch(
      int playerSerial, List<MpDeltaEntry> entries, double currentMp, double maxMp) {
    ZeroMutationAuditResult precheckError = validatePreconditions(entries, currentMp, maxMp);
    if (precheckError != null) {
      return precheckError;
    }
    List<MpDeltaEntry> playerEntries = new ArrayList<>();
    for (MpDeltaEntry entry : entries) {
      if (entry == null) {
        return ZeroMutationAuditResult.rejected("NULL_BATCH_ENTRY", currentMp, 0L, 0L, 0);
      }
      if (entry.serial() == playerSerial) {
        playerEntries.add(entry);
      }
    }
    if (playerEntries.isEmpty()) {
      return ZeroMutationAuditResult.auditOnly(
          "AUDIT_ONLY_NON_PLAYER_BATCH", currentMp, 0L, 0L, 0);
    }
    return auditPlayerEntries(playerSerial, playerEntries, currentMp, maxMp);
  }

  /**
   * Session-bound audit entry point for {@code P12CombatReports.applyMpBatch}. Never mutates {@code
   * session.combatPlayerMp()}.
   */
  public static ZeroMutationAuditResult auditSessionBatch(
      Session session, List<MpDeltaEntry> entries) {
    if (session == null) {
      return ZeroMutationAuditResult.rejected("NULL_SESSION", 0.0, 0L, 0L, 0);
    }
    double currentMp = session.combatPlayerMp();
    double maxMp = session.actorStatusValues().getOrDefault("MaxMp", 0.0);
    return auditBatch(session.playerSerial(), entries, currentMp, maxMp);
  }

  /**
   * Decodes raw {@code OP_CHANGE_MP_RESULTS} wire payload and audits it against {@code session}
   * with zero mutation to {@code session.combatPlayerMp()}.
   */
  public static ZeroMutationAuditResult auditRawMpBatch(Session session, byte[] body) {
    if (session == null) {
      return ZeroMutationAuditResult.rejected("NULL_SESSION", 0.0, 0L, 0L, 0);
    }
    double currentMp = session.combatPlayerMp();
    double safeMp = Double.isFinite(currentMp) ? currentMp : 0.0;
    List<MpDeltaEntry> entries = decodeWireEntries(body);
    if (entries == null) {
      return ZeroMutationAuditResult.rejected("MALFORMED_WIRE_BODY", safeMp, 0L, 0L, 0);
    }
    return auditSessionBatch(session, entries);
  }

  /**
   * Decodes {@code OP_CHANGE_MP_RESULTS} body: {@code u32 header, u32 count, count * (u32 serial,
   * u32 deltaMp)}. Returns {@code null} on truncated or out-of-bounds wire bodies.
   */
  public static List<MpDeltaEntry> decodeWireEntries(byte[] body) {
    if (body == null || body.length < 8) {
      return null;
    }
    PacketReader reader = new PacketReader(body);
    reader.u32();
    long rawCount = reader.u32();
    if (rawCount <= 0L || rawCount > MAX_BATCH_ENTRIES || rawCount > reader.remaining() / 8L) {
      return null;
    }
    int count = (int) rawCount;
    List<MpDeltaEntry> entries = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      int serial = (int) reader.u32();
      int deltaMp = (int) reader.u32();
      entries.add(new MpDeltaEntry(serial, deltaMp));
    }
    return entries;
  }

  private static ZeroMutationAuditResult validatePreconditions(
      List<MpDeltaEntry> entries, double currentMp, double maxMp) {
    double safeMp = Double.isFinite(currentMp) ? currentMp : 0.0;
    if (entries == null || entries.isEmpty()) {
      return ZeroMutationAuditResult.rejected("EMPTY_OR_NULL_BATCH", safeMp, 0L, 0L, 0);
    }
    if (entries.size() > MAX_BATCH_ENTRIES) {
      return ZeroMutationAuditResult.rejected("BATCH_SIZE_EXCEEDED", safeMp, 0L, 0L, 0);
    }
    if (!Double.isFinite(maxMp) || maxMp <= 0.0) {
      return ZeroMutationAuditResult.rejected("INVALID_MAX_MP", safeMp, 0L, 0L, 0);
    }
    if (!Double.isFinite(currentMp) || currentMp < 0.0 || currentMp > maxMp) {
      return ZeroMutationAuditResult.rejected("INVALID_CURRENT_MP", safeMp, 0L, 0L, 0);
    }
    return null;
  }

  private static ZeroMutationAuditResult auditPlayerEntries(
      int playerSerial, List<MpDeltaEntry> playerEntries, double currentMp, double maxMp) {
    long positiveTotal = 0L;
    long netDelta = 0L;
    boolean hasNegative = false;
    for (MpDeltaEntry entry : playerEntries) {
      int deltaMp = entry.deltaMp();
      if (deltaMp < 0) {
        hasNegative = true;
      } else {
        positiveTotal = saturatingAdd(positiveTotal, deltaMp);
      }
      netDelta = saturatingAdd(netDelta, deltaMp);
    }
    if (hasNegative) {
      return ZeroMutationAuditResult.rejected(
          NEGATIVE_CLIENT_MP_DELTA, currentMp, positiveTotal, netDelta, playerEntries.size());
    }
    BatchValidationResult delegated =
        L059_MpAuthorityGuard.validateMpBatchPacket(
            playerSerial, playerEntries, currentMp, maxMp, 0L);
    return new ZeroMutationAuditResult(
        delegated.allowed(),
        false,
        delegated.reason(),
        currentMp,
        delegated.playerPositiveTotal(),
        delegated.playerNetDelta(),
        delegated.playerEntryCount(),
        FairPlayReportBridge.enforceReportsEnabled());
  }

  private static long saturatingAdd(long a, long b) {
    long sum = a + b;
    if (((a ^ sum) & (b ^ sum)) < 0L) {
      return sum < 0L ? Long.MAX_VALUE : Long.MIN_VALUE;
    }
    return sum;
  }
}
