// 【模块职责】提供练习房清 CD 与重开练习房的风控冷却同步桥接胶囊，防止合法练习重放误报并拦截非练习房伪造清 CD。
// 【上游入口与下游输出】供 StagePracticeControl.reduceCooldownsLocked 与 renewPracticeLocked 1 行接线调用；底层复用 L059_FairPlayCastSyncGuard 同步冷却表并输出标准 FairPlay Signal。
// 【线程模型与不变量】按 ownerId 并发隔离授权练习房状态，默认 fail-closed；非练习房或未授权调用零放行且绝不修改风控冷却表，部分减 CD 封顶 1 小时且不产生负剩余时间或溢出。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 与 org.jfzr.redteam.fuzz.L059_PracticeCooldownSyncFuzzTest。

package org.jfzr.redteam.guards;

import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.fairplay.Signal;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.StagePracticeControl;
import org.jfzr.session.Session;

/**
 * Practice-room FairPlay cooldown synchronization guard bridging {@code StagePracticeControl}
 * cooldown reductions and practice renewals into {@link L059_FairPlayCastSyncGuard} with strict
 * fail-closed authorization checks.
 */
public final class L059_PracticeFairPlaySyncGuard {
  public static final long MAX_REDUCE_MS = L059_FairPlayCastSyncGuard.MAX_PRACTICE_REDUCE_MS;

  private static final L059_PracticeFairPlaySyncGuard SHARED =
      new L059_PracticeFairPlaySyncGuard(L059_FairPlayCastSyncGuard.shared());

  private final L059_FairPlayCastSyncGuard castSyncGuard;
  private final Set<Long> authorizedPracticeOwners = ConcurrentHashMap.newKeySet();

  public enum RejectReason {
    NONE,
    INVALID_OWNER,
    INVALID_TIMESTAMP,
    UNAUTHORIZED_NON_PRACTICE
  }

  public record SyncResult(
      boolean applied, int affectedSkills, long effectiveReduceMs, RejectReason rejectReason) {
    public static SyncResult applied(int affectedSkills, long effectiveReduceMs) {
      return new SyncResult(true, affectedSkills, effectiveReduceMs, RejectReason.NONE);
    }

    public static SyncResult rejected(RejectReason reason) {
      return new SyncResult(false, 0, 0L, reason);
    }
  }

  public L059_PracticeFairPlaySyncGuard() {
    this(new L059_FairPlayCastSyncGuard());
  }

  public L059_PracticeFairPlaySyncGuard(L059_FairPlayCastSyncGuard castSyncGuard) {
    this.castSyncGuard = Objects.requireNonNull(castSyncGuard, "castSyncGuard");
  }

  public static L059_PracticeFairPlaySyncGuard shared() {
    return SHARED;
  }

  public L059_FairPlayCastSyncGuard castSyncGuard() {
    return castSyncGuard;
  }

  public void authorizePracticeSession(long ownerId) {
    if (ownerId > 0L) {
      authorizedPracticeOwners.add(ownerId);
    }
  }

  public void revokePracticeSession(long ownerId) {
    if (ownerId > 0L) {
      authorizedPracticeOwners.remove(ownerId);
    }
  }

  public boolean isPracticeAuthorized(long ownerId) {
    return ownerId > 0L && authorizedPracticeOwners.contains(ownerId);
  }

  /**
   * Synchronizes a practice-room cooldown reduction or full clear for an owner that has an active
   * authorized practice session. Unauthorized or non-practice calls are rejected fail-closed.
   */
  public SyncResult onPracticeCooldownReduce(long ownerId, long reduceMs, long nowMs) {
    return onPracticeCooldownReduce(ownerId, isPracticeAuthorized(ownerId), false, reduceMs, nowMs);
  }

  /**
   * Synchronizes a practice-room cooldown reduction or full clear using explicit authorization
   * flags aligned with {@code StagePracticeControl.reduceCooldownsLocked}.
   */
  public SyncResult onPracticeCooldownReduce(
      long ownerId, boolean authorizedPractice, boolean gmPrivileged, long reduceMs, long nowMs) {
    if (ownerId <= 0L) {
      return SyncResult.rejected(RejectReason.INVALID_OWNER);
    }
    if (nowMs < 0L) {
      return SyncResult.rejected(RejectReason.INVALID_TIMESTAMP);
    }
    if (!authorizedPractice && !gmPrivileged) {
      return SyncResult.rejected(RejectReason.UNAUTHORIZED_NON_PRACTICE);
    }
    return applyAuthorizedReduction(ownerId, reduceMs, nowMs);
  }

  /**
   * 1-line wiring entry for {@code StagePracticeControl.reduceCooldownsLocked}, re-verifying
   * practice-room authorization against {@link StagePracticeControl#isAuthorizedPractice}.
   */
  public SyncResult onPracticeCooldownReduce(
      StageCombatState room,
      Database db,
      Session actor,
      boolean gmPrivileged,
      long reduceMs,
      long nowMs) {
    if (actor == null) {
      return SyncResult.rejected(RejectReason.INVALID_OWNER);
    }
    boolean roomMatched =
        room != null && actor.stageRoom() != null && actor.stageRoom().combat() == room;
    boolean authorizedPractice = StagePracticeControl.isAuthorizedPractice(room, db, actor);
    boolean gmAllowed = gmPrivileged && roomMatched;
    return onPracticeCooldownReduce(
        actor.characterId(), authorizedPractice, gmAllowed, reduceMs, nowMs);
  }

  /**
   * Synchronizes a full cooldown reset when renewing an authorized practice room. Unauthorized or
   * non-practice calls are rejected fail-closed.
   */
  public SyncResult onPracticeRenew(long ownerId, long nowMs) {
    return onPracticeRenew(ownerId, isPracticeAuthorized(ownerId), nowMs);
  }

  /**
   * Synchronizes a full cooldown reset on practice renewal using an explicit authorization flag
   * aligned with {@code StagePracticeControl.renewPracticeLocked}.
   */
  public SyncResult onPracticeRenew(long ownerId, boolean authorizedPractice, long nowMs) {
    if (ownerId <= 0L) {
      return SyncResult.rejected(RejectReason.INVALID_OWNER);
    }
    if (nowMs < 0L) {
      return SyncResult.rejected(RejectReason.INVALID_TIMESTAMP);
    }
    if (!authorizedPractice) {
      return SyncResult.rejected(RejectReason.UNAUTHORIZED_NON_PRACTICE);
    }
    return applyAuthorizedReduction(ownerId, 0L, nowMs);
  }

  /**
   * 1-line wiring entry for {@code StagePracticeControl.renewPracticeLocked}, re-verifying
   * practice-room authorization against {@link StagePracticeControl#isAuthorizedPractice}.
   */
  public SyncResult onPracticeRenew(
      StageCombatState room, Database db, Session actor, long nowMs) {
    if (actor == null) {
      return SyncResult.rejected(RejectReason.INVALID_OWNER);
    }
    boolean authorizedPractice = StagePracticeControl.isAuthorizedPractice(room, db, actor);
    return onPracticeRenew(actor.characterId(), authorizedPractice, nowMs);
  }

  private SyncResult applyAuthorizedReduction(long ownerId, long reduceMs, long nowMs) {
    long effectiveReduceMs = reduceMs <= 0L ? 0L : Math.min(reduceMs, MAX_REDUCE_MS);
    int affected = castSyncGuard.syncPracticeCooldownReduction(ownerId, effectiveReduceMs, nowMs);
    return SyncResult.applied(affected, effectiveReduceMs);
  }

  public Signal precheckCooldown(long ownerId, int skillHash, long nowMs) {
    return castSyncGuard.precheckCooldown(ownerId, skillHash, nowMs);
  }

  public Signal commitAcceptedCast(
      long ownerId, int skillHash, long nowMs, long cooldownMs, long authoritativeMpCost) {
    return castSyncGuard.commitAcceptedCast(
        ownerId, skillHash, nowMs, cooldownMs, authoritativeMpCost);
  }

  public long remainingCooldownMs(long ownerId, int skillHash, long nowMs) {
    return castSyncGuard.remainingCooldownMs(ownerId, skillHash, nowMs);
  }

  public int trackedSkillCount(long ownerId) {
    return castSyncGuard.trackedSkillCount(ownerId);
  }

  public void clearOwner(long ownerId) {
    revokePracticeSession(ownerId);
    castSyncGuard.clearOwner(ownerId);
  }
}
