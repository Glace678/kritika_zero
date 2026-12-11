package org.jfzr.combat.p5;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Server-side Anti-Infinite-Stunlock and Berserk Recovery guard for Elite and Boss actors.
 *
 * <p>Applies exponential diminishing returns to consecutive hitstun requests within an active
 * combo window, enforces hard hit-count and cumulative stun-time ceilings, and grants temporary
 * SuperArmor immunity plus Berserk (Enrage) recovery when an infinite-stunlock loop is detected
 * or when a Boss recovers from final-stage groggy collapse.
 */
public final class BossStunlockGuard {

  /** Immutable evaluation result of a single incoming hitstun application. */
  public record StunVerdict(
      int actorSerial,
      double effectiveHitstunMillis,
      int chainHitCount,
      double cumulativeStunMillis,
      boolean stunlockImmunityActive,
      boolean stunlockEscapeTriggered,
      boolean berserkActive,
      long immuneUntilNanos,
      long berserkUntilNanos,
      double toughnessLossScale,
      double actionSpeedMultiplier) {}

  private static final class GuardState {
    final int serial;
    final ToughnessTierPolicy policy;
    int chainHits;
    double cumulativeStunMs;
    long lastHitNanos = Long.MIN_VALUE;
    long immuneUntilNanos;
    int escapeCount;
    long berserkUntilNanos;

    GuardState(int serial, ToughnessTierPolicy policy) {
      this.serial = serial;
      this.policy = policy;
    }
  }

  private final Map<Integer, GuardState> states = new LinkedHashMap<>();

  public synchronized void register(int actorSerial, ToughnessTierPolicy policy) {
    if (actorSerial <= 0) {
      throw new IllegalArgumentException("actorSerial must be positive");
    }
    Objects.requireNonNull(policy, "policy");
    states.put(actorSerial, new GuardState(actorSerial, policy));
  }

  public synchronized boolean isTracked(int actorSerial) {
    return states.containsKey(actorSerial);
  }

  /**
   * Evaluates an incoming hitstun request (in milliseconds) against the actor's diminishing-returns
   * curve and anti-infinite-stunlock ceiling.
   */
  public synchronized StunVerdict evaluateHitstun(int actorSerial, double requestedHitstunMillis, long nowNanos) {
    GuardState s = states.get(actorSerial);
    if (s == null) {
      double clean = Double.isFinite(requestedHitstunMillis) && requestedHitstunMillis > 0.0 ? requestedHitstunMillis : 0.0;
      return new StunVerdict(actorSerial, clean, clean > 0.0 ? 1 : 0, clean, false, false, false, 0L, 0L, 1.0, 1.0);
    }
    if (!Double.isFinite(requestedHitstunMillis) || requestedHitstunMillis <= 0.0) {
      return sample(s, 0.0, false, nowNanos);
    }

    // Active stunlock immunity or berserk initial grace suppresses all flinch/hitstun
    if (nowNanos < s.immuneUntilNanos) {
      return sample(s, 0.0, false, nowNanos);
    }

    // Reset combo chain if gap since previous hit exceeds policy threshold
    if (s.lastHitNanos != Long.MIN_VALUE
        && nowNanos - s.lastHitNanos >= s.policy.stunlockChainResetGapNanos()) {
      s.chainHits = 0;
      s.cumulativeStunMs = 0.0;
    }

    s.lastHitNanos = nowNanos;
    int candidateHit = s.chainHits + 1;
    double decayed = requestedHitstunMillis * Math.pow(s.policy.hitstunDecayGamma(), candidateHit - 1);

    boolean hitLimitReached = candidateHit > s.policy.maxConsecutiveStunHits();
    boolean decayFloorReached = decayed < s.policy.minEffectiveHitstunMillis();
    boolean timeLimitReached = (s.cumulativeStunMs + decayed) > s.policy.maxCumulativeStunMillis();

    if (hitLimitReached || decayFloorReached || timeLimitReached) {
      return triggerEscape(s, nowNanos);
    }

    s.chainHits = candidateHit;
    s.cumulativeStunMs += decayed;
    return sample(s, decayed, false, nowNanos);
  }

  /**
   * Activates Berserk recovery after final-stage toughness collapse recovery or repeated stunlock escapes.
   */
  public synchronized StunVerdict triggerBerserkRecovery(int actorSerial, long nowNanos, long graceImmunityNanos) {
    GuardState s = states.get(actorSerial);
    if (s == null) {
      return new StunVerdict(actorSerial, 0.0, 0, 0.0, false, false, false, 0L, 0L, 1.0, 1.0);
    }
    s.chainHits = 0;
    s.cumulativeStunMs = 0.0;
    long effectiveGrace = Math.max(0L, graceImmunityNanos);
    s.immuneUntilNanos = Math.max(s.immuneUntilNanos, safeAdd(nowNanos, effectiveGrace));
    s.berserkUntilNanos = Math.max(s.berserkUntilNanos, safeAdd(nowNanos, s.policy.berserkDurationNanos()));
    return sample(s, 0.0, false, nowNanos);
  }

  /** Resets hitstun accumulation and grants phase transition immunity when a Boss changes phase. */
  public synchronized StunVerdict onPhaseTransition(int actorSerial, long nowNanos, long phaseImmunityNanos) {
    GuardState s = states.get(actorSerial);
    if (s == null) {
      return new StunVerdict(actorSerial, 0.0, 0, 0.0, false, false, false, 0L, 0L, 1.0, 1.0);
    }
    s.chainHits = 0;
    s.cumulativeStunMs = 0.0;
    s.escapeCount = 0;
    s.berserkUntilNanos = 0L;
    s.immuneUntilNanos = safeAdd(nowNanos, Math.max(0L, phaseImmunityNanos));
    return sample(s, 0.0, false, nowNanos);
  }

  public synchronized StunVerdict snapshot(int actorSerial, long nowNanos) {
    GuardState s = states.get(actorSerial);
    return s == null ? null : sample(s, 0.0, false, nowNanos);
  }

  public synchronized double toughnessLossScale(int actorSerial, long nowNanos) {
    GuardState s = states.get(actorSerial);
    if (s == null) {
      return 1.0;
    }
    return nowNanos < s.berserkUntilNanos ? s.policy.berserkToughnessLossScale() : 1.0;
  }

  public synchronized void remove(int actorSerial) {
    states.remove(actorSerial);
  }

  public synchronized void reset() {
    states.clear();
  }

  private StunVerdict triggerEscape(GuardState s, long nowNanos) {
    s.chainHits = 0;
    s.cumulativeStunMs = 0.0;
    s.escapeCount++;
    s.immuneUntilNanos = safeAdd(nowNanos, s.policy.stunlockEscapeImmunityNanos());
    if (s.escapeCount >= s.policy.stunlockEscapesBeforeBerserk()) {
      s.berserkUntilNanos = Math.max(s.berserkUntilNanos, safeAdd(nowNanos, s.policy.berserkDurationNanos()));
    }
    return sample(s, 0.0, true, nowNanos);
  }

  private static StunVerdict sample(GuardState s, double effectiveMs, boolean escapedNow, long nowNanos) {
    boolean immune = nowNanos < s.immuneUntilNanos;
    boolean berserk = nowNanos < s.berserkUntilNanos;
    double tgScale = berserk ? s.policy.berserkToughnessLossScale() : 1.0;
    double spdMult = berserk ? s.policy.berserkActionSpeedMultiplier() : 1.0;
    return new StunVerdict(
        s.serial,
        effectiveMs,
        s.chainHits,
        s.cumulativeStunMs,
        immune,
        escapedNow,
        berserk,
        immune ? s.immuneUntilNanos : 0L,
        berserk ? s.berserkUntilNanos : 0L,
        tgScale,
        spdMult);
  }

  private static long safeAdd(long base, long delta) {
    if (delta <= 0L) {
      return base;
    }
    long r = base + delta;
    return ((base ^ r) & (delta ^ r)) < 0L ? Long.MAX_VALUE : r;
  }
}
