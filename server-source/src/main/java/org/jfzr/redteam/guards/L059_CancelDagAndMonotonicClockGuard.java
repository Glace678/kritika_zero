// 【模块职责】收敛 L059 取消派生边（Cancel DAG）白名单与单调时钟冷却锚点，隔离墙钟跳变并拦截 0ms 连发与非派生打断。
// 【上游入口与下游输出】供 SkillCast.start/hydratePersistedCooldowns/persistCastState 与 SpecialAttackStateService 单行接入；输出放行判定与单调锚点快照。
// 【线程模型与不变量】全局角色台账与派生边表采用 ConcurrentHashMap，单角色台账加锁保证判定与提交原子性；全链路仅依赖单调纳秒差值。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改取消窗或锚点换算后，运行 python3 server-source/build.py 与 L059_CancelDagMonotonicFuzzTest。
package org.jfzr.redteam.guards;

import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.jfzr.combat.SkillCast;

/** Converged defense capsule for Cancel DAG whitelist enforcement and monotonic cooldown anchoring. */
public final class L059_CancelDagAndMonotonicClockGuard {
  public static final long NANOS_PER_MILLI = 1_000_000L;
  public static final long DEFAULT_GLOBAL_COOLDOWN_NANOS = 150_000_000L;
  public static final long MAX_GLOBAL_LOCK_NANOS = 500_000_000L;
  public static final long DEFAULT_ACTION_WINDOW_NANOS = 600_000_000L;
  public static final long DEFAULT_ZERO_CD_FLOOR_NANOS = 300_000_000L;
  public static final long DEFAULT_SPECIAL_ACTIVE_NANOS = 15_000_000_000L;
  public static final long DEFAULT_SPECIAL_COOLDOWN_NANOS = 30_000_000_000L;
  public static final long MAX_COOLDOWN_MS = 365L * 24L * 60L * 60L * 1000L;

  private static final long PROCESS_BOOT_EPOCH_ID = initProcessEpochId();
  private static final L059_CancelDagAndMonotonicClockGuard SHARED =
      new L059_CancelDagAndMonotonicClockGuard(
          System::nanoTime, PROCESS_BOOT_EPOCH_ID, DEFAULT_ZERO_CD_FLOOR_NANOS);

  public enum Reason {
    ALLOWED,
    ALLOWED_CANCEL_DERIVATIVE,
    INVALID_ARGUMENT,
    SAME_SKILL_COOLDOWN,
    CANCEL_TOO_EARLY,
    CANCEL_WINDOW_CLOSED,
    UNAUTHORIZED_CANCEL_INTERRUPTION,
    GLOBAL_COOLDOWN,
    SPECIAL_ATTACK_COOLDOWN
  }

  public record Decision(boolean allowed, Reason reason, long remainingNanos, boolean bypassedGcd) {
    public static Decision allow(boolean bypassedGcd) {
      Reason code = bypassedGcd ? Reason.ALLOWED_CANCEL_DERIVATIVE : Reason.ALLOWED;
      return new Decision(true, code, 0L, bypassedGcd);
    }

    public static Decision reject(Reason reason, long remainingNanos) {
      return new Decision(false, reason, Math.max(0L, remainingNanos), false);
    }
  }

  public record CancelEdge(
      String fromSkillId, String toSkillId, long minCancelNanos, long maxCancelNanos) {
    public CancelEdge {
      if (isBlank(fromSkillId) || isBlank(toSkillId)) {
        throw new IllegalArgumentException("fromSkillId and toSkillId must not be blank");
      }
      if (fromSkillId.equals(toSkillId)) {
        throw new IllegalArgumentException("same skill cannot cancel into itself");
      }
      if (minCancelNanos <= 0L || maxCancelNanos < minCancelNanos) {
        throw new IllegalArgumentException("invalid cancel window");
      }
    }
  }

  /** Persistence anchor recording bounded remainingMs with process monotonic boot epoch. */
  public record MonotonicCooldownAnchor(
      long remainingMs, long processEpochId, long capturedMonoNanos) {

    public static MonotonicCooldownAnchor capture(
        long deadlineNanos, long nowNanos, long definitionCooldownMs, long processEpochId) {
      long maxMs = Math.clamp(definitionCooldownMs, 0L, MAX_COOLDOWN_MS);
      long clampedMs = Math.clamp(remainingMillisAt(deadlineNanos, nowNanos), 0L, maxMs);
      return new MonotonicCooldownAnchor(clampedMs, processEpochId, nowNanos);
    }

    public static MonotonicCooldownAnchor fromRemainingMs(
        long remainingMs, long processEpochId, long capturedMonoNanos) {
      return new MonotonicCooldownAnchor(remainingMs, processEpochId, capturedMonoNanos);
    }

    public long resolvedRemainingMs(
        long nowNanos, long definitionCooldownMs, long currentProcessEpochId) {
      long maxMs = Math.clamp(definitionCooldownMs, 0L, MAX_COOLDOWN_MS);
      if (maxMs <= 0L || remainingMs <= 0L) {
        return 0L;
      }
      long bounded = Math.clamp(remainingMs, 0L, maxMs);
      if (processEpochId == currentProcessEpochId) {
        long elapsedMs = Math.max(0L, nowNanos - capturedMonoNanos) / NANOS_PER_MILLI;
        return Math.clamp(bounded - elapsedMs, 0L, maxMs);
      }
      return bounded;
    }

    public long restoreDeadlineNanos(
        long nowNanos, long definitionCooldownMs, long currentProcessEpochId) {
      long clampedMs = resolvedRemainingMs(nowNanos, definitionCooldownMs, currentProcessEpochId);
      return nowNanos + clampedMs * NANOS_PER_MILLI;
    }

    public static long remainingMillisAt(long deadlineNanos, long nowNanos) {
      long remNanos = deadlineNanos - nowNanos;
      return remNanos <= 0L ? 0L : Math.ceilDiv(remNanos, NANOS_PER_MILLI);
    }
  }

  private record EdgeKey(String fromSkillId, String toSkillId) {}

  private static final class ActorLedger {
    final Map<String, Long> skillReadyUntil = new HashMap<>();
    String activeSkillId;
    long activeCastStartNanos;
    boolean hasActiveWindow;
    long activeWindowUntilNanos;
    boolean hasGlobalLock;
    long globalReadyUntilNanos;
    boolean hasSpecialCooldown;
    long specialCooldownUntilNanos;
    boolean hasSpecialActive;
    long specialActiveUntilNanos;

    void pruneExpired(long nowNanos) {
      skillReadyUntil.entrySet().removeIf(entry -> nowNanos - entry.getValue() >= 0L);
      if (hasActiveWindow && nowNanos - activeWindowUntilNanos >= 0L) {
        hasActiveWindow = false;
      }
      if (hasGlobalLock && nowNanos - globalReadyUntilNanos >= 0L) {
        hasGlobalLock = false;
      }
      if (hasSpecialCooldown && nowNanos - specialCooldownUntilNanos >= 0L) {
        hasSpecialCooldown = false;
      }
      if (hasSpecialActive && nowNanos - specialActiveUntilNanos >= 0L) {
        hasSpecialActive = false;
      }
    }

    void clearTransientAction() {
      activeSkillId = null;
      activeCastStartNanos = 0L;
      hasActiveWindow = false;
      activeWindowUntilNanos = 0L;
      hasGlobalLock = false;
      globalReadyUntilNanos = 0L;
    }

    void clearAll() {
      skillReadyUntil.clear();
      clearTransientAction();
      hasSpecialCooldown = false;
      specialCooldownUntilNanos = 0L;
      hasSpecialActive = false;
      specialActiveUntilNanos = 0L;
    }
  }

  private final LongSupplier monotonicNanos;
  private final long processEpochId;
  private final long zeroCooldownFloorNanos;
  private final ConcurrentHashMap<Long, ActorLedger> ledgers = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<EdgeKey, CancelEdge> cancelEdges = new ConcurrentHashMap<>();

  public L059_CancelDagAndMonotonicClockGuard() {
    this(System::nanoTime, PROCESS_BOOT_EPOCH_ID, DEFAULT_ZERO_CD_FLOOR_NANOS);
  }

  public L059_CancelDagAndMonotonicClockGuard(LongSupplier monotonicNanos) {
    this(monotonicNanos, PROCESS_BOOT_EPOCH_ID, DEFAULT_ZERO_CD_FLOOR_NANOS);
  }

  public L059_CancelDagAndMonotonicClockGuard(LongSupplier monotonicNanos, long processEpochId) {
    this(monotonicNanos, processEpochId, DEFAULT_ZERO_CD_FLOOR_NANOS);
  }

  public L059_CancelDagAndMonotonicClockGuard(
      LongSupplier monotonicNanos, long processEpochId, long zeroCooldownFloorNanos) {
    this.monotonicNanos = Objects.requireNonNull(monotonicNanos, "monotonicNanos");
    this.processEpochId = processEpochId;
    this.zeroCooldownFloorNanos = Math.max(1L, zeroCooldownFloorNanos);
    registerDefaultCancelDag();
  }

  public static L059_CancelDagAndMonotonicClockGuard shared() {
    return SHARED;
  }

  public long processEpochId() {
    return processEpochId;
  }

  private static long initProcessEpochId() {
    long candidate = new SecureRandom().nextLong();
    return candidate == 0L ? 1L : candidate;
  }

  private void registerDefaultCancelDag() {
    registerCancelEdge(new CancelEdge("F_DoubleSlash", "F_DoubleSlash_AA", 60L * NANOS_PER_MILLI, 500L * NANOS_PER_MILLI));
    registerCancelEdge(new CancelEdge("F_DoubleSlash", "F_SpinSlash", 60L * NANOS_PER_MILLI, 500L * NANOS_PER_MILLI));
    registerCancelEdge(new CancelEdge("F_DoubleSlash", "F_UpperSlash", 70L * NANOS_PER_MILLI, 500L * NANOS_PER_MILLI));
    registerCancelEdge(new CancelEdge("WarriorSlash", "WarriorCancelDash", 80L * NANOS_PER_MILLI, 600L * NANOS_PER_MILLI));
  }

  public void registerCancelEdge(CancelEdge edge) {
    Objects.requireNonNull(edge, "edge");
    cancelEdges.put(new EdgeKey(edge.fromSkillId(), edge.toSkillId()), edge);
  }

  public Decision evaluateAndCommitSkillCast(
      long actorKey, SkillCast.Definition definition, long actionWindowNanos, long globalLockNanos) {
    if (definition == null || isBlank(definition.id())) {
      return Decision.reject(Reason.INVALID_ARGUMENT, 0L);
    }
    double cdSec = definition.cooldown();
    if (!Double.isFinite(cdSec) || cdSec < 0.0) {
      return Decision.reject(Reason.INVALID_ARGUMENT, 0L);
    }
    return evaluateAndCommitSkillCast(
        actorKey, definition.id(), definition.ordinaryCooldownNanos(), actionWindowNanos, globalLockNanos);
  }

  public Decision evaluateAndCommitSkillCast(
      long actorKey, String skillId, long skillCooldownNanos) {
    return evaluateAndCommitSkillCast(
        actorKey, skillId, skillCooldownNanos, DEFAULT_ACTION_WINDOW_NANOS, DEFAULT_GLOBAL_COOLDOWN_NANOS);
  }

  public Decision evaluateAndCommitSkillCast(
      long actorKey,
      String skillId,
      long skillCooldownNanos,
      long actionWindowNanos,
      long globalLockNanos) {
    if (actorKey <= 0L || isBlank(skillId)
        || skillCooldownNanos < 0L || actionWindowNanos < 0L || globalLockNanos < 0L) {
      return Decision.reject(Reason.INVALID_ARGUMENT, 0L);
    }
    long effectiveCd = Math.max(skillCooldownNanos, zeroCooldownFloorNanos);
    long effectiveWindow = actionWindowNanos > 0L ? actionWindowNanos : DEFAULT_ACTION_WINDOW_NANOS;
    long effectiveGcd = Math.min(globalLockNanos, MAX_GLOBAL_LOCK_NANOS);
    ActorLedger ledger = ledgers.computeIfAbsent(actorKey, ignored -> new ActorLedger());
    synchronized (ledger) {
      long nowNanos = monotonicNanos.getAsLong();
      Decision sameSkill = checkSameSkillCooldown(ledger, skillId, nowNanos);
      if (sameSkill != null) {
        return sameSkill;
      }
      Decision cancelCheck = checkActiveWindowAndCancelDag(ledger, skillId, nowNanos);
      if (!cancelCheck.allowed()) {
        return cancelCheck;
      }
      commitSkillCast(ledger, skillId, effectiveCd, effectiveWindow, effectiveGcd, nowNanos);
      return cancelCheck;
    }
  }

  private Decision checkSameSkillCooldown(ActorLedger ledger, String skillId, long nowNanos) {
    Long readyAt = ledger.skillReadyUntil.get(skillId);
    if (readyAt == null) {
      return null;
    }
    long diff = nowNanos - readyAt;
    return diff < 0L ? Decision.reject(Reason.SAME_SKILL_COOLDOWN, -diff) : null;
  }

  private Decision checkActiveWindowAndCancelDag(
      ActorLedger ledger, String nextSkillId, long nowNanos) {
    long activeRem = remainingOrZero(ledger.hasActiveWindow, ledger.activeWindowUntilNanos, nowNanos);
    long gcdRem = remainingOrZero(ledger.hasGlobalLock, ledger.globalReadyUntilNanos, nowNanos);
    if (activeRem == 0L && gcdRem == 0L) {
      return Decision.allow(false);
    }
    if (ledger.activeSkillId == null) {
      return Decision.reject(Reason.GLOBAL_COOLDOWN, gcdRem);
    }
    CancelEdge edge = cancelEdges.get(new EdgeKey(ledger.activeSkillId, nextSkillId));
    if (edge == null) {
      Reason reason = activeRem > 0L ? Reason.UNAUTHORIZED_CANCEL_INTERRUPTION : Reason.GLOBAL_COOLDOWN;
      return Decision.reject(reason, Math.max(activeRem, gcdRem));
    }
    long elapsed = nowNanos - ledger.activeCastStartNanos;
    if (elapsed < edge.minCancelNanos()) {
      return Decision.reject(Reason.CANCEL_TOO_EARLY, edge.minCancelNanos() - elapsed);
    }
    if (elapsed > edge.maxCancelNanos()) {
      return Decision.reject(Reason.CANCEL_WINDOW_CLOSED, Math.max(activeRem, gcdRem));
    }
    return Decision.allow(true);
  }

  private void commitSkillCast(
      ActorLedger ledger,
      String skillId,
      long effectiveCd,
      long effectiveWindow,
      long effectiveGcd,
      long nowNanos) {
    ledger.pruneExpired(nowNanos);
    ledger.skillReadyUntil.put(skillId, nowNanos + effectiveCd);
    ledger.activeSkillId = skillId;
    ledger.activeCastStartNanos = nowNanos;
    ledger.hasActiveWindow = effectiveWindow > 0L;
    ledger.activeWindowUntilNanos = nowNanos + effectiveWindow;
    ledger.hasGlobalLock = effectiveGcd > 0L;
    ledger.globalReadyUntilNanos = nowNanos + effectiveGcd;
  }

  public MonotonicCooldownAnchor exportSkillCooldownAnchor(
      long actorKey, String skillId, long definitionCooldownMs) {
    long nowNanos = monotonicNanos.getAsLong();
    ActorLedger ledger = actorKey > 0L && !isBlank(skillId) ? ledgers.get(actorKey) : null;
    if (ledger == null) {
      return new MonotonicCooldownAnchor(0L, processEpochId, nowNanos);
    }
    synchronized (ledger) {
      Long readyAt = ledger.skillReadyUntil.get(skillId);
      if (readyAt == null) {
        return new MonotonicCooldownAnchor(0L, processEpochId, nowNanos);
      }
      return MonotonicCooldownAnchor.capture(readyAt, nowNanos, definitionCooldownMs, processEpochId);
    }
  }

  public long hydrateSkillCooldownAnchor(
      long actorKey, String skillId, MonotonicCooldownAnchor anchor, long definitionCooldownMs) {
    if (actorKey <= 0L || isBlank(skillId) || anchor == null) {
      return 0L;
    }
    ActorLedger ledger = ledgers.computeIfAbsent(actorKey, ignored -> new ActorLedger());
    synchronized (ledger) {
      long nowNanos = monotonicNanos.getAsLong();
      long remMs = anchor.resolvedRemainingMs(nowNanos, definitionCooldownMs, processEpochId);
      if (remMs <= 0L) {
        return 0L;
      }
      long restoredDeadline = nowNanos + remMs * NANOS_PER_MILLI;
      Long existing = ledger.skillReadyUntil.get(skillId);
      if (existing == null || restoredDeadline - existing > 0L) {
        ledger.skillReadyUntil.put(skillId, restoredDeadline);
      }
      return remMs;
    }
  }

  public Decision tryTriggerSpecialAttack(long actorKey) {
    return tryTriggerSpecialAttack(
        actorKey, DEFAULT_SPECIAL_COOLDOWN_NANOS, DEFAULT_SPECIAL_ACTIVE_NANOS);
  }

  public Decision tryTriggerSpecialAttack(
      long actorKey, long cooldownNanos, long activeDurationNanos) {
    if (actorKey <= 0L || cooldownNanos < 0L || activeDurationNanos < 0L) {
      return Decision.reject(Reason.INVALID_ARGUMENT, 0L);
    }
    ActorLedger ledger = ledgers.computeIfAbsent(actorKey, ignored -> new ActorLedger());
    synchronized (ledger) {
      long nowNanos = monotonicNanos.getAsLong();
      long rem = remainingOrZero(ledger.hasSpecialCooldown, ledger.specialCooldownUntilNanos, nowNanos);
      if (rem > 0L) {
        return Decision.reject(Reason.SPECIAL_ATTACK_COOLDOWN, rem);
      }
      ledger.hasSpecialCooldown = cooldownNanos > 0L;
      ledger.specialCooldownUntilNanos = nowNanos + cooldownNanos;
      ledger.hasSpecialActive = activeDurationNanos > 0L;
      ledger.specialActiveUntilNanos = nowNanos + activeDurationNanos;
      return Decision.allow(false);
    }
  }

  public MonotonicCooldownAnchor exportSpecialAttackAnchor(long actorKey, long definitionCooldownMs) {
    long nowNanos = monotonicNanos.getAsLong();
    ActorLedger ledger = actorKey > 0L ? ledgers.get(actorKey) : null;
    if (ledger == null) {
      return new MonotonicCooldownAnchor(0L, processEpochId, nowNanos);
    }
    synchronized (ledger) {
      if (!ledger.hasSpecialCooldown) {
        return new MonotonicCooldownAnchor(0L, processEpochId, nowNanos);
      }
      return MonotonicCooldownAnchor.capture(
          ledger.specialCooldownUntilNanos, nowNanos, definitionCooldownMs, processEpochId);
    }
  }

  public long hydrateSpecialAttackAnchor(
      long actorKey, MonotonicCooldownAnchor anchor, long definitionCooldownMs) {
    if (actorKey <= 0L || anchor == null) {
      return 0L;
    }
    ActorLedger ledger = ledgers.computeIfAbsent(actorKey, ignored -> new ActorLedger());
    synchronized (ledger) {
      long nowNanos = monotonicNanos.getAsLong();
      long remMs = anchor.resolvedRemainingMs(nowNanos, definitionCooldownMs, processEpochId);
      if (remMs <= 0L) {
        return 0L;
      }
      long restoredDeadline = nowNanos + remMs * NANOS_PER_MILLI;
      if (!ledger.hasSpecialCooldown || restoredDeadline - ledger.specialCooldownUntilNanos > 0L) {
        ledger.hasSpecialCooldown = true;
        ledger.specialCooldownUntilNanos = restoredDeadline;
      }
      return remMs;
    }
  }

  public long remainingSkillCooldownNanos(long actorKey, String skillId) {
    ActorLedger ledger = actorKey > 0L && !isBlank(skillId) ? ledgers.get(actorKey) : null;
    if (ledger == null) {
      return 0L;
    }
    synchronized (ledger) {
      Long readyAt = ledger.skillReadyUntil.get(skillId);
      if (readyAt == null) {
        return 0L;
      }
      return remainingOrZero(true, readyAt, monotonicNanos.getAsLong());
    }
  }

  public long remainingSkillCooldownMs(long actorKey, String skillId) {
    return ceilMillis(remainingSkillCooldownNanos(actorKey, skillId));
  }

  public long remainingSpecialCooldownNanos(long actorKey) {
    ActorLedger ledger = actorKey > 0L ? ledgers.get(actorKey) : null;
    if (ledger == null) {
      return 0L;
    }
    synchronized (ledger) {
      return remainingOrZero(
          ledger.hasSpecialCooldown, ledger.specialCooldownUntilNanos, monotonicNanos.getAsLong());
    }
  }

  public long remainingSpecialCooldownMs(long actorKey) {
    return ceilMillis(remainingSpecialCooldownNanos(actorKey));
  }

  public void onRoomReset(long actorKey, boolean explicitPracticeReset) {
    ActorLedger ledger = actorKey > 0L ? ledgers.get(actorKey) : null;
    if (ledger == null) {
      return;
    }
    synchronized (ledger) {
      if (explicitPracticeReset) {
        ledger.clearAll();
        return;
      }
      ledger.clearTransientAction();
      ledger.pruneExpired(monotonicNanos.getAsLong());
    }
  }

  public void evictActor(long actorKey) {
    if (actorKey > 0L) {
      ledgers.remove(actorKey);
    }
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }

  private static long ceilMillis(long remNanos) {
    return remNanos <= 0L ? 0L : Math.ceilDiv(remNanos, NANOS_PER_MILLI);
  }

  private static long remainingOrZero(boolean active, long deadlineNanos, long nowNanos) {
    if (!active) {
      return 0L;
    }
    long diff = nowNanos - deadlineNanos;
    return diff < 0L ? -diff : 0L;
  }
}
