// 【模块职责】对单次战斗命中执行四重权威门禁（存活目标、真实正伤害、配对去重与技能冷却），阻断非法续杯与刷分。
// 【上游入口与下游输出】L023StyleAntiCheatGuard 与 StageProjectileContact 传入命中样本；输出不可变门禁裁决供华丽度与风控消费。
// 【线程模型与不变量】实例方法同步保护冷却表、时钟水位与 HitFeedbackValidator；任一不变量失败绝不刷新 1500ms 宽限期或推进计数。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁放宽零伤/死尸/无敌木桩/冷却/时钟校验；修改后运行 L023StyleRedTeamDefenseTest。

package org.jfzr.expansion.l023;

import java.util.HashMap;
import java.util.Map;
import org.jfzr.combat.HitFeedbackValidator;

/**
 * Authoritative 4-invariant hit gate guarding style score gains and the 1500ms decay grace window.
 */
public final class L023StyleHitGate {
  public static final long DECAY_GRACE_MS = 1_500L;
  public static final long MAX_CLOCK_AHEAD_MS = 3_000L;
  private static final long MAX_SAFE_MS = Long.MAX_VALUE / 1_000_000L;

  public enum RejectReason {
    NONE,
    INVALID_TARGET,
    DEAD_CORPSE,
    INVULNERABLE_OR_DUMMY,
    ZERO_OR_INVALID_DAMAGE,
    CLOCK_ROLLBACK,
    CLOCK_FUTURE,
    COOLDOWN_VIOLATION,
    DUPLICATE_OR_INVALID_CONTACT
  }

  public record HitAttempt(
      int attackerSerial,
      int targetSerial,
      double targetHpBefore,
      boolean targetDestroyed,
      boolean targetInvulnerableOrDummy,
      double authoritativeDamage,
      int skillId,
      long skillCooldownMs,
      long eventTimeMs,
      long castId,
      int hitSegment,
      boolean basicAttack) {}

  public record GateResult(
      boolean accepted,
      RejectReason rejectReason,
      long graceDeadlineMs,
      int acceptedHits) {}

  private final HitFeedbackValidator feedbackValidator;
  private final long maxClockAheadMs;
  private final Map<Integer, Long> lastSkillCastAtMs = new HashMap<>();
  private final Map<Integer, Long> lastSkillCastId = new HashMap<>();
  private long lastAcceptedTimeMs = -1L;
  private long graceDeadlineMs = 0L;
  private int acceptedHits = 0;

  public L023StyleHitGate() {
    this(new HitFeedbackValidator(), MAX_CLOCK_AHEAD_MS);
  }

  public L023StyleHitGate(HitFeedbackValidator feedbackValidator, long maxClockAheadMs) {
    if (feedbackValidator == null || maxClockAheadMs < 0L) {
      throw new IllegalArgumentException("invalid hit gate configuration");
    }
    this.feedbackValidator = feedbackValidator;
    this.maxClockAheadMs = maxClockAheadMs;
  }

  public synchronized GateResult evaluate(HitAttempt attempt, long serverNowMs) {
    if (attempt == null) {
      return reject(RejectReason.INVALID_TARGET);
    }
    RejectReason targetReason = checkTargetInvariant(attempt);
    if (targetReason != RejectReason.NONE) {
      return reject(targetReason);
    }
    if (!Double.isFinite(attempt.authoritativeDamage()) || attempt.authoritativeDamage() <= 0.0) {
      return reject(RejectReason.ZERO_OR_INVALID_DAMAGE);
    }
    RejectReason clockReason = checkClockInvariant(attempt.eventTimeMs(), serverNowMs);
    if (clockReason != RejectReason.NONE) {
      return reject(clockReason);
    }
    if (!checkCooldownInvariant(attempt)) {
      return reject(RejectReason.COOLDOWN_VIOLATION);
    }
    if (!claimFeedbackContact(attempt)) {
      return reject(RejectReason.DUPLICATE_OR_INVALID_CONTACT);
    }
    recordAcceptedHit(attempt);
    return new GateResult(true, RejectReason.NONE, graceDeadlineMs, acceptedHits);
  }

  public synchronized long graceDeadlineMs() {
    return graceDeadlineMs;
  }

  public synchronized int acceptedHits() {
    return acceptedHits;
  }

  public synchronized long lastAcceptedTimeMs() {
    return lastAcceptedTimeMs;
  }

  public synchronized void reset() {
    feedbackValidator.reset();
    lastSkillCastAtMs.clear();
    lastSkillCastId.clear();
    lastAcceptedTimeMs = -1L;
    graceDeadlineMs = 0L;
    acceptedHits = 0;
  }

  private RejectReason checkTargetInvariant(HitAttempt attempt) {
    if (attempt.attackerSerial() <= 0
        || attempt.targetSerial() <= 0
        || attempt.attackerSerial() == attempt.targetSerial()) {
      return RejectReason.INVALID_TARGET;
    }
    if (attempt.targetInvulnerableOrDummy()) {
      return RejectReason.INVULNERABLE_OR_DUMMY;
    }
    if (attempt.targetDestroyed()
        || !Double.isFinite(attempt.targetHpBefore())
        || attempt.targetHpBefore() <= 0.0) {
      return RejectReason.DEAD_CORPSE;
    }
    return RejectReason.NONE;
  }

  private RejectReason checkClockInvariant(long eventTimeMs, long serverNowMs) {
    if (eventTimeMs < 0L || serverNowMs < 0L || eventTimeMs > MAX_SAFE_MS) {
      return RejectReason.CLOCK_ROLLBACK;
    }
    if (lastAcceptedTimeMs >= 0L && eventTimeMs < lastAcceptedTimeMs) {
      return RejectReason.CLOCK_ROLLBACK;
    }
    if (serverNowMs <= Long.MAX_VALUE - maxClockAheadMs
        && eventTimeMs > serverNowMs + maxClockAheadMs) {
      return RejectReason.CLOCK_FUTURE;
    }
    return RejectReason.NONE;
  }

  private boolean checkCooldownInvariant(HitAttempt attempt) {
    long cooldownMs = attempt.skillCooldownMs();
    if (cooldownMs < 0L) {
      return false;
    }
    if (cooldownMs == 0L) {
      return true;
    }
    int skillKey = attempt.skillId();
    Long previousAt = lastSkillCastAtMs.get(skillKey);
    if (previousAt == null) {
      return true;
    }
    Long previousCastId = lastSkillCastId.get(skillKey);
    if (attempt.castId() > 0L && previousCastId != null && previousCastId == attempt.castId()) {
      return true;
    }
    return attempt.eventTimeMs() - previousAt >= cooldownMs;
  }

  private boolean claimFeedbackContact(HitAttempt attempt) {
    long nowNanos = attempt.eventTimeMs() * 1_000_000L;
    if (attempt.castId() > 0L) {
      return feedbackValidator.claim(
          attempt.castId(),
          attempt.hitSegment(),
          attempt.targetSerial(),
          nowNanos,
          attempt.basicAttack());
    }
    return feedbackValidator.claimPair(attempt.attackerSerial(), attempt.targetSerial(), nowNanos);
  }

  private void recordAcceptedHit(HitAttempt attempt) {
    if (attempt.skillCooldownMs() > 0L) {
      int skillKey = attempt.skillId();
      Long previousCastId = lastSkillCastId.get(skillKey);
      boolean sameCast =
          attempt.castId() > 0L && previousCastId != null && previousCastId == attempt.castId();
      if (!sameCast) {
        lastSkillCastAtMs.put(skillKey, attempt.eventTimeMs());
        lastSkillCastId.put(skillKey, attempt.castId());
      }
    }
    lastAcceptedTimeMs = attempt.eventTimeMs();
    graceDeadlineMs =
        attempt.eventTimeMs() <= Long.MAX_VALUE - DECAY_GRACE_MS
            ? attempt.eventTimeMs() + DECAY_GRACE_MS
            : Long.MAX_VALUE;
    acceptedHits++;
  }

  private GateResult reject(RejectReason reason) {
    return new GateResult(false, reason, graceDeadlineMs, acceptedHits);
  }
}
