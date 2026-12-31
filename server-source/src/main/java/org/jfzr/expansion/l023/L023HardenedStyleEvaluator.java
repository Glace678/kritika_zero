/* 【模块职责】L023 加固版风格评分与单调时钟衰减内核，提供有界滑窗、指数复读归零与防篡改受击扣分。
 * 【上游入口与下游输出】供 L023AuthoritativeStyleTracker 委托调用；输出有限清洗后的 StyleState 与 StyleReport。
 * 【线程模型与不变量】无状态纯数学求值器，线程安全；所有分数与熵恒为有限值且落在 [0,100]，时钟倒退绝不续期宽限。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不修改存量 StyleDirectorEngine；改动后运行 L023StyleMathAndClockRedTeamTest 与 LoopG13 回归。
 */

package org.jfzr.expansion.l023;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.feature.zenith.StyleDirectorEngine;
import org.jfzr.feature.zenith.StyleDirectorEngine.StyleRank;
import org.jfzr.feature.zenith.StyleDirectorEngine.StyleReport;

public final class L023HardenedStyleEvaluator {
  public static final double MIN_SCORE = StyleDirectorEngine.MIN_SCORE;
  public static final double MAX_SCORE = StyleDirectorEngine.MAX_SCORE;
  public static final long DECAY_GRACE_MS = StyleDirectorEngine.DECAY_GRACE_MS;
  public static final double DECAY_POINTS_PER_SEC = StyleDirectorEngine.DECAY_POINTS_PER_SEC;
  public static final int WINDOW_CAPACITY = 10;
  public static final int MAX_REPEAT_STREAK_FOR_GAIN = 5;
  public static final double MAX_NO_DAMAGE_BONUS = 12.0;
  public static final double NO_DAMAGE_STEP = 2.0;
  public static final double CHAIN_LINK_BONUS = 2.5;
  public static final double MAX_TACTICAL_BONUS = 12.0;
  public static final double DEFAULT_HEAVY_DAMAGE_PENALTY = 30.0;
  public static final double CLOCK_ANOMALY_DECAY_PENALTY = DECAY_POINTS_PER_SEC;

  private static final long NANOS_PER_MILLI = 1_000_000L;
  private static final double LOG2 = Math.log(2.0);
  private static final double[] RANK_THRESHOLDS = {0.0, 20.0, 38.0, 54.0, 68.0, 80.0, 92.0};

  public enum ActionCategory {
    BASIC(5.0, true),
    SKILL(8.0, true),
    AIRBORNE_CHASE(10.0, true),
    SUPER_ARMOR_BREAK(12.0, true),
    PERFECT_EVADE(9.0, false),
    PERFECT_PARRY(11.0, false),
    EX_SKILL(14.0, true);

    private final double baseGain;
    private final boolean offensive;

    ActionCategory(double baseGain, boolean offensive) {
      this.baseGain = baseGain;
      this.offensive = offensive;
    }

    public double baseGain() {
      return baseGain;
    }

    public boolean isOffensive() {
      return offensive;
    }
  }

  public enum ClockRiskSignal { NONE, CLOCK_BACKWARD, CLOCK_OVERFLOW }

  public record HitSample(int skillId, ActionCategory category) {}

  public record StyleState(
      double score,
      double noDamageBonus,
      double shannonEntropyBits,
      StyleRank rank,
      int distinctSkills,
      int repeatStreak,
      double lastDeltaScore,
      long lastValidHitNanos,
      boolean hasValidHit,
      ClockRiskSignal clockRiskSignal,
      int clockAnomalyCount,
      boolean damageInputSanitized,
      List<HitSample> recentHits) {
    public StyleState {
      score = sanitizeScore(score);
      noDamageBonus = sanitizeRange(noDamageBonus, 0.0, MAX_NO_DAMAGE_BONUS);
      shannonEntropyBits = sanitizeNonNegative(shannonEntropyBits);
      rank = rankForScore(score);
      distinctSkills = Math.max(0, distinctSkills);
      repeatStreak = Math.max(0, repeatStreak);
      lastDeltaScore = Double.isFinite(lastDeltaScore) ? lastDeltaScore : 0.0;
      clockRiskSignal = clockRiskSignal == null ? ClockRiskSignal.NONE : clockRiskSignal;
      clockAnomalyCount = Math.max(0, clockAnomalyCount);
      recentHits = sanitizeWindow(recentHits);
    }

    public StyleReport toStyleReport() {
      double cleanEntropy = sanitizeNonNegative(shannonEntropyBits);
      double cleanScore = sanitizeScore(score);
      return new StyleReport(cleanEntropy, cleanScore, rankForScore(cleanScore), distinctSkills);
    }
  }

  private record ClockDelta(ClockRiskSignal signal, long elapsedMs) {}

  private record WindowMetrics(
      double entropyBits, int distinctSkills, int distinctOffensiveSkills) {}

  public StyleState initialState() {
    return new StyleState(
        MIN_SCORE, 0.0, 0.0, StyleRank.D, 0, 0, 0.0, 0L, false,
        ClockRiskSignal.NONE, 0, false, List.of());
  }

  public StyleState recordHit(
      StyleState current, int skillId, ActionCategory category, long nowNanos) {
    return recordHit(current, skillId, category, 0.0, nowNanos);
  }

  public StyleState recordHit(
      StyleState current,
      int skillId,
      ActionCategory category,
      double tacticalBonus,
      long nowNanos) {
    StyleState safe = current == null ? initialState() : current;
    if (category == null) {
      throw new IllegalArgumentException("ActionCategory must not be null");
    }
    if (safe.hasValidHit()) {
      ClockDelta delta = evaluateClockDelta(safe.lastValidHitNanos(), nowNanos);
      if (delta.signal() != ClockRiskSignal.NONE) {
        return rejectClockAnomalyHit(safe, delta.signal());
      }
      safe = applyElapsedDecay(safe, delta.elapsedMs(), ClockRiskSignal.NONE);
    }
    return applyValidHit(safe, skillId, category, tacticalBonus, nowNanos);
  }

  public StyleState applyDecay(StyleState current, long nowNanos) {
    StyleState safe = current == null ? initialState() : current;
    if (!safe.hasValidHit()) {
      return new StyleState(
          safe.score(), safe.noDamageBonus(), safe.shannonEntropyBits(), safe.rank(),
          safe.distinctSkills(), safe.repeatStreak(), 0.0, safe.lastValidHitNanos(), false,
          ClockRiskSignal.NONE, safe.clockAnomalyCount(), false, safe.recentHits());
    }
    ClockDelta delta = evaluateClockDelta(safe.lastValidHitNanos(), nowNanos);
    if (delta.signal() != ClockRiskSignal.NONE) {
      return applyClockAnomalyDecay(safe, delta.signal());
    }
    return applyElapsedDecay(safe, delta.elapsedMs(), ClockRiskSignal.NONE);
  }

  public StyleState applyDamagePenalty(StyleState current, double penaltyPoints) {
    StyleState safe = current == null ? initialState() : current;
    return applyDamageCore(safe, penaltyPoints, safe.clockRiskSignal());
  }

  public StyleState applyDamagePenalty(StyleState current, double penaltyPoints, long nowNanos) {
    StyleState safe = current == null ? initialState() : current;
    StyleState decayed = applyDecay(safe, nowNanos);
    return applyDamageCore(decayed, penaltyPoints, decayed.clockRiskSignal());
  }

  private StyleState applyValidHit(
      StyleState base, int skillId, ActionCategory category, double tacticalBonus, long nowNanos) {
    List<HitSample> nextWindow = appendWindow(base.recentHits(), new HitSample(skillId, category));
    HitSample previous = base.recentHits().isEmpty()
        ? null
        : base.recentHits().get(base.recentHits().size() - 1);
    int nextRepeat = (previous != null && previous.skillId() == skillId)
        ? base.repeatStreak() + 1
        : 1;
    WindowMetrics metrics = computeWindowMetrics(nextWindow);
    boolean singleSkillSpam = metrics.distinctOffensiveSkills() <= 1 && nextWindow.size() >= 3;
    double gain = computeHitGain(category, nextRepeat, previous, skillId, metrics,
        singleSkillSpam, nextWindow.size(), tacticalBonus);
    double nextNoDamage = computeNextNoDamageBonus(
        base.noDamageBonus(), nextRepeat, metrics, singleSkillSpam);
    double bonusDelta = nextNoDamage - base.noDamageBonus();
    double rawTotal = base.score() + gain + bonusDelta;
    double nextScore = sanitizeScore(rawTotal);
    double actualDelta = nextScore - base.score();
    return new StyleState(
        nextScore, nextNoDamage, metrics.entropyBits(), rankForScore(nextScore),
        metrics.distinctSkills(), nextRepeat, actualDelta, nowNanos, true,
        ClockRiskSignal.NONE, base.clockAnomalyCount(), false, nextWindow);
  }

  private double computeHitGain(
      ActionCategory category,
      int repeatStreak,
      HitSample previous,
      int skillId,
      WindowMetrics metrics,
      boolean singleSkillSpam,
      int windowSize,
      double tacticalBonus) {
    int effectiveStreak = singleSkillSpam ? Math.max(repeatStreak, windowSize - 1) : repeatStreak;
    double repeatMultiplier = computeRepeatMultiplier(effectiveStreak);
    if (repeatMultiplier <= 0.0) {
      return 0.0;
    }
    if (singleSkillSpam || repeatStreak > 1) {
      return sanitizeNonNegative(category.baseGain() * repeatMultiplier);
    }
    double diversityScale = 1.0 + 0.60 * metrics.entropyBits();
    boolean chained = previous != null
        && previous.category() != category
        && previous.skillId() != skillId
        && metrics.distinctSkills() >= 2;
    double chainBonus = chained ? CHAIN_LINK_BONUS : 0.0;
    double cleanTactical = sanitizeRange(tacticalBonus, 0.0, MAX_TACTICAL_BONUS);
    return sanitizeNonNegative(category.baseGain() * diversityScale + chainBonus + cleanTactical);
  }

  private double computeNextNoDamageBonus(
      double currentBonus, int repeatStreak, WindowMetrics metrics, boolean singleSkillSpam) {
    if (singleSkillSpam || repeatStreak > 1 || metrics.distinctSkills() < 2) {
      return sanitizeRange(currentBonus, 0.0, MAX_NO_DAMAGE_BONUS);
    }
    return sanitizeRange(currentBonus + NO_DAMAGE_STEP, 0.0, MAX_NO_DAMAGE_BONUS);
  }

  private StyleState rejectClockAnomalyHit(StyleState state, ClockRiskSignal signal) {
    return new StyleState(
        state.score(), state.noDamageBonus(), state.shannonEntropyBits(), state.rank(),
        state.distinctSkills(), state.repeatStreak(), 0.0, state.lastValidHitNanos(),
        state.hasValidHit(), signal, state.clockAnomalyCount() + 1, false, state.recentHits());
  }

  private StyleState applyClockAnomalyDecay(StyleState state, ClockRiskSignal signal) {
    double baseScore = sanitizeScore(state.score());
    double nextScore = sanitizeScore(baseScore - CLOCK_ANOMALY_DECAY_PENALTY);
    double nextBonus = nextScore <= MIN_SCORE ? 0.0 : state.noDamageBonus();
    List<HitSample> nextWindow = nextScore <= MIN_SCORE ? List.of() : state.recentHits();
    double nextEntropy = nextScore <= MIN_SCORE ? 0.0 : state.shannonEntropyBits();
    int nextDistinct = nextScore <= MIN_SCORE ? 0 : state.distinctSkills();
    int nextRepeat = nextScore <= MIN_SCORE ? 0 : state.repeatStreak();
    return new StyleState(
        nextScore, nextBonus, nextEntropy, rankForScore(nextScore),
        nextDistinct, nextRepeat, nextScore - baseScore, state.lastValidHitNanos(),
        state.hasValidHit(), signal, state.clockAnomalyCount() + 1, false, nextWindow);
  }

  private StyleState applyElapsedDecay(
      StyleState state, long elapsedMs, ClockRiskSignal signal) {
    double baseScore = sanitizeScore(state.score());
    if (elapsedMs <= DECAY_GRACE_MS) {
      return new StyleState(
          baseScore, state.noDamageBonus(), state.shannonEntropyBits(), rankForScore(baseScore),
          state.distinctSkills(), state.repeatStreak(), 0.0, state.lastValidHitNanos(),
          state.hasValidHit(), signal, state.clockAnomalyCount(), false, state.recentHits());
    }
    double decaySec = (elapsedMs - DECAY_GRACE_MS) / 1000.0;
    double decayPoints = decaySec * DECAY_POINTS_PER_SEC;
    double nextScore = (!Double.isFinite(decayPoints) || decayPoints >= baseScore)
        ? MIN_SCORE
        : sanitizeScore(baseScore - decayPoints);
    if (nextScore <= MIN_SCORE) {
      return new StyleState(
          MIN_SCORE, 0.0, 0.0, StyleRank.D, 0, 0, -baseScore,
          state.lastValidHitNanos(), state.hasValidHit(), signal,
          state.clockAnomalyCount(), false, List.of());
    }
    double nextBonus = Math.min(state.noDamageBonus(), nextScore);
    return new StyleState(
        nextScore, nextBonus, state.shannonEntropyBits(), rankForScore(nextScore),
        state.distinctSkills(), state.repeatStreak(), nextScore - baseScore,
        state.lastValidHitNanos(), state.hasValidHit(), signal,
        state.clockAnomalyCount(), false, state.recentHits());
  }

  private StyleState applyDamageCore(
      StyleState state, double penaltyPoints, ClockRiskSignal signal) {
    double baseScore = sanitizeScore(state.score());
    double priorBonus = sanitizeRange(state.noDamageBonus(), 0.0, MAX_NO_DAMAGE_BONUS);
    boolean invalidPenalty = !Double.isFinite(penaltyPoints) || penaltyPoints <= 0.0;
    double deduction = invalidPenalty ? DEFAULT_HEAVY_DAMAGE_PENALTY : penaltyPoints;
    double rawAfterDamage = baseScore - priorBonus - deduction;
    double nextScore = (!Double.isFinite(rawAfterDamage) || rawAfterDamage <= MIN_SCORE)
        ? MIN_SCORE
        : sanitizeScore(rawAfterDamage);
    if (invalidPenalty) {
      nextScore = enforceFailClosedRankDrop(state.rank(), nextScore);
    }
    return new StyleState(
        nextScore, 0.0, sanitizeNonNegative(state.shannonEntropyBits()), rankForScore(nextScore),
        state.distinctSkills(), 0, nextScore - baseScore, state.lastValidHitNanos(),
        state.hasValidHit(), signal, state.clockAnomalyCount(), invalidPenalty,
        state.recentHits());
  }

  private static double enforceFailClosedRankDrop(StyleRank beforeRank, double candidateScore) {
    int beforeOrdinal = beforeRank.ordinal();
    if (beforeOrdinal <= 0) {
      return MIN_SCORE;
    }
    int dropTiers = beforeOrdinal >= 2 ? 2 : 1;
    int maxAllowedOrdinal = Math.max(0, beforeOrdinal - dropTiers);
    double ceiling = maxAllowedOrdinal + 1 < RANK_THRESHOLDS.length
        ? RANK_THRESHOLDS[maxAllowedOrdinal + 1] - 1.0
        : MAX_SCORE;
    return sanitizeScore(Math.min(candidateScore, ceiling));
  }

  private static ClockDelta evaluateClockDelta(long lastValidHitNanos, long nowNanos) {
    if (nowNanos < lastValidHitNanos) {
      return new ClockDelta(ClockRiskSignal.CLOCK_BACKWARD, 0L);
    }
    long deltaNanos = nowNanos - lastValidHitNanos;
    if (deltaNanos < 0L) {
      return new ClockDelta(ClockRiskSignal.CLOCK_OVERFLOW, 0L);
    }
    return new ClockDelta(ClockRiskSignal.NONE, deltaNanos / NANOS_PER_MILLI);
  }

  private static double computeRepeatMultiplier(int effectiveStreak) {
    if (effectiveStreak <= 1) {
      return 1.0;
    }
    if (effectiveStreak > MAX_REPEAT_STREAK_FOR_GAIN) {
      return 0.0;
    }
    return Math.pow(0.5, effectiveStreak - 1);
  }

  private static WindowMetrics computeWindowMetrics(List<HitSample> window) {
    if (window.isEmpty()) {
      return new WindowMetrics(0.0, 0, 0);
    }
    Map<Integer, Integer> counts = new HashMap<>();
    Set<Integer> offensiveSkills = new HashSet<>();
    for (HitSample sample : window) {
      counts.merge(sample.skillId(), 1, Integer::sum);
      if (sample.category().isOffensive()) {
        offensiveSkills.add(sample.skillId());
      }
    }
    double total = window.size();
    double entropy = 0.0;
    for (int count : counts.values()) {
      double probability = count / total;
      entropy -= probability * (Math.log(probability) / LOG2);
    }
    return new WindowMetrics(sanitizeNonNegative(entropy), counts.size(), offensiveSkills.size());
  }

  private static List<HitSample> appendWindow(List<HitSample> existing, HitSample next) {
    int start = existing.size() >= WINDOW_CAPACITY ? existing.size() - WINDOW_CAPACITY + 1 : 0;
    List<HitSample> updated = new ArrayList<>(Math.min(WINDOW_CAPACITY, existing.size() + 1));
    for (int i = start; i < existing.size(); i++) {
      updated.add(existing.get(i));
    }
    updated.add(next);
    return List.copyOf(updated);
  }

  private static List<HitSample> sanitizeWindow(List<HitSample> raw) {
    if (raw == null || raw.isEmpty()) {
      return List.of();
    }
    List<HitSample> filtered = new ArrayList<>(Math.min(WINDOW_CAPACITY, raw.size()));
    for (HitSample sample : raw) {
      if (sample != null && sample.category() != null) {
        filtered.add(sample);
      }
    }
    int start = Math.max(0, filtered.size() - WINDOW_CAPACITY);
    return List.copyOf(filtered.subList(start, filtered.size()));
  }

  public static StyleRank rankForScore(double score) {
    double s = sanitizeScore(score);
    for (int i = RANK_THRESHOLDS.length - 1; i >= 0; i--) {
      if (s >= RANK_THRESHOLDS[i]) {
        return StyleRank.values()[i];
      }
    }
    return StyleRank.D;
  }

  private static double sanitizeScore(double value) {
    return sanitizeRange(value, MIN_SCORE, MAX_SCORE);
  }

  private static double sanitizeRange(double value, double min, double max) {
    if (!Double.isFinite(value)) {
      return min;
    }
    return Math.clamp(value, min, max);
  }

  private static double sanitizeNonNegative(double value) {
    if (!Double.isFinite(value) || value < 0.0) {
      return 0.0;
    }
    return value;
  }
}
