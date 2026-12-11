package org.jfzr.combat.p5;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Multi-stage toughness and anti-infinite-stunlock tier policy for Elite, Named, and Boss enemies.
 *
 * <p>Aligns stage counts with native {@code ToughnessGaugeInfo.xml} Wood/Iron/Silver/Gold tiers
 * ({@code 2500 / 5000 / 10000 / 1000000}) while keeping all durations in monotonic nanoseconds.
 */
public record ToughnessTierPolicy(
    int stageCount,
    List<Double> stageGaugeShares,
    List<Double> stageBreakMultipliers,
    List<Long> stageBreakDurationsNanos,
    long stageTransitionImmunityNanos,
    double hitstunDecayGamma,
    double minEffectiveHitstunMillis,
    int maxConsecutiveStunHits,
    double maxCumulativeStunMillis,
    long stunlockChainResetGapNanos,
    long stunlockEscapeImmunityNanos,
    int stunlockEscapesBeforeBerserk,
    long berserkDurationNanos,
    double berserkToughnessLossScale,
    double berserkActionSpeedMultiplier) {

  public ToughnessTierPolicy {
    if (stageCount < 1 || stageCount > 6) {
      throw new IllegalArgumentException("stageCount must be in [1, 6]");
    }
    Objects.requireNonNull(stageGaugeShares, "stageGaugeShares");
    Objects.requireNonNull(stageBreakMultipliers, "stageBreakMultipliers");
    Objects.requireNonNull(stageBreakDurationsNanos, "stageBreakDurationsNanos");
    if (stageGaugeShares.size() != stageCount
        || stageBreakMultipliers.size() != stageCount
        || stageBreakDurationsNanos.size() != stageCount) {
      throw new IllegalArgumentException("Stage array lengths must match stageCount");
    }
    double shareSum = 0.0;
    double prevMult = 1.0;
    for (int i = 0; i < stageCount; i++) {
      double share = stageGaugeShares.get(i);
      double mult = stageBreakMultipliers.get(i);
      long dur = stageBreakDurationsNanos.get(i);
      if (!Double.isFinite(share) || share <= 0.0) {
        throw new IllegalArgumentException("Invalid stage share at index " + i);
      }
      if (!Double.isFinite(mult) || mult < prevMult || mult > 3.0) {
        throw new IllegalArgumentException("Stage break multipliers must be finite and monotonic >= 1.0");
      }
      if (dur <= 0L || dur > 120_000_000_000L) {
        throw new IllegalArgumentException("Invalid stage break duration at index " + i);
      }
      shareSum += share;
      prevMult = mult;
    }
    if (Math.abs(shareSum - 1.0) > 1e-6) {
      throw new IllegalArgumentException("stageGaugeShares must sum to 1.0, got " + shareSum);
    }
    if (stageTransitionImmunityNanos < 0L
        || !Double.isFinite(hitstunDecayGamma)
        || hitstunDecayGamma <= 0.0
        || hitstunDecayGamma >= 1.0
        || !Double.isFinite(minEffectiveHitstunMillis)
        || minEffectiveHitstunMillis <= 0.0
        || maxConsecutiveStunHits < 1
        || !Double.isFinite(maxCumulativeStunMillis)
        || maxCumulativeStunMillis <= 0.0
        || stunlockChainResetGapNanos <= 0L
        || stunlockEscapeImmunityNanos <= 0L
        || stunlockEscapesBeforeBerserk < 1
        || berserkDurationNanos <= 0L
        || !Double.isFinite(berserkToughnessLossScale)
        || berserkToughnessLossScale <= 0.0
        || berserkToughnessLossScale > 1.0
        || !Double.isFinite(berserkActionSpeedMultiplier)
        || berserkActionSpeedMultiplier < 1.0) {
      throw new IllegalArgumentException("Invalid stunlock or berserk parameters");
    }
    stageGaugeShares = List.copyOf(stageGaugeShares);
    stageBreakMultipliers = List.copyOf(stageBreakMultipliers);
    stageBreakDurationsNanos = List.copyOf(stageBreakDurationsNanos);
  }

  /** Normal monster policy: single toughness bar, light anti-infinite-juggle guard. */
  public static ToughnessTierPolicy normalDefault() {
    return new ToughnessTierPolicy(
        1,
        List.of(1.0),
        List.of(1.15),
        List.of(1_800_000_000L),
        400_000_000L,
        0.92,
        90.0,
        18,
        5400.0,
        1_800_000_000L,
        1_500_000_000L,
        3,
        4_000_000_000L,
        0.85,
        1.10);
  }

  /** Elite / Champion / Named policy: 2-stage toughness bar + anti-stunlock super-armor escape. */
  public static ToughnessTierPolicy eliteNamedDefault() {
    return new ToughnessTierPolicy(
        2,
        List.of(0.45, 0.55),
        List.of(1.20, 1.38),
        List.of(2_200_000_000L, 4_000_000_000L),
        650_000_000L,
        0.88,
        110.0,
        12,
        4200.0,
        1_800_000_000L,
        2_500_000_000L,
        2,
        6_000_000_000L,
        0.78,
        1.15);
  }

  /** Boss policy: 3-stage segmented toughness bar + strict anti-infinite-stunlock & berserk recovery. */
  public static ToughnessTierPolicy bossDefault() {
    return new ToughnessTierPolicy(
        3,
        List.of(0.30, 0.35, 0.35),
        List.of(1.18, 1.32, 1.55),
        List.of(2_500_000_000L, 3_500_000_000L, 5_500_000_000L),
        900_000_000L,
        0.84,
        130.0,
        8,
        3200.0,
        1_600_000_000L,
        3_500_000_000L,
        2,
        8_000_000_000L,
        0.70,
        1.22);
  }

  /** Selects the tier policy matching an authoritative NPC rank string. */
  public static ToughnessTierPolicy forRank(String rank) {
    String normalized = rank == null ? "" : rank.strip().toUpperCase(Locale.ROOT);
    return switch (normalized) {
      case "BOSS" -> bossDefault();
      case "ELITE", "CHAMPION", "NAMED", "SUBBOSS" -> eliteNamedDefault();
      default -> normalDefault();
    };
  }
}
