// 【模块职责】提供无状态投射物序号绑定、目录生命周期到期、绝对飞行时间、位置风控门控与保守规格合并校验。
// 【上游入口与下游输出】供 StageProjectileContact、RegisteredProjectileCatalog 与 GameHandler 接线调用；复用 NativeShotProfile.minFlightTimeNanos 并输出 FlightVerdict/BoundCastSpec。
// 【线程模型与不变量】纯静态无状态方法与不可变记录类型，无共享可变状态，高并发线程安全；不修改输入集合。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更常数或判定边界后，须运行 L060_ProjectileFlightGuard.runSelfTest() 与 BuffProjectileSpoofFuzzTest 全量复验。
package org.jfzr.redteam.guards;

import java.util.Set;
import org.jfzr.combat.NativeShotProfile;

public final class L060_ProjectileFlightGuard {
  public static final int MAX_MELEE_FALLBACK_HITS_PER_WINDOW = 3;
  public static final long MELEE_WINDOW_NANOS = 100_000_000L;
  public static final double DEFAULT_CAST_LIFETIME_SEC = 5.0;
  public static final double MAX_CAST_LIFETIME_SEC = 15.0;
  public static final long FLIGHT_LATENCY_TOLERANCE_NANOS = 150_000_000L;
  public static final double MIN_ENFORCED_PROJECTILE_SPEED = 1.0;
  public static final int MAX_TRACKED_PROJECTILE_SERIALS = 256;
  public static final long MAX_POSITION_AGE_NANOS = 2_000_000_000L;

  public static final double MAX_CONSERVATIVE_SPEED = 50_000.0;
  public static final int MAX_CONSERVATIVE_PIERCE = 64;
  public static final double DEFAULT_CONSERVATIVE_RANGE = 1500.0;
  public static final double MAX_CONSERVATIVE_RANGE = 4000.0;

  private static final double NANOS_PER_SECOND = 1_000_000_000.0;

  public record FlightVerdict(
      boolean allowed, String reason, long elapsedNanos, long requiredNanos) {
    public static FlightVerdict allow(String reason, long elapsedNanos, long requiredNanos) {
      return new FlightVerdict(true, reason, elapsedNanos, requiredNanos);
    }

    public static FlightVerdict reject(String reason, long elapsedNanos, long requiredNanos) {
      return new FlightVerdict(false, reason, elapsedNanos, requiredNanos);
    }
  }

  public record BoundCastSpec(double speed, double lifeTimeSec, int maxPierce, double maxRange) {}

  private L060_ProjectileFlightGuard() {}

  public static FlightVerdict verifyCastAndProjectileBinding(
      boolean hasActiveCast,
      int projectileSerial,
      Set<Integer> activeProjectileSerials,
      double distanceToTarget,
      double maxMeleeRange,
      int meleeHitsInWindow) {
    boolean requiresProjectileSerial =
        !Double.isFinite(maxMeleeRange)
            || maxMeleeRange <= 0.0
            || distanceToTarget > maxMeleeRange;
    return verifyCastAndProjectileBinding(
        hasActiveCast,
        requiresProjectileSerial,
        projectileSerial,
        activeProjectileSerials,
        distanceToTarget,
        maxMeleeRange,
        meleeHitsInWindow);
  }

  public static FlightVerdict verifyCastAndProjectileBinding(
      boolean hasActiveCast,
      boolean requiresProjectileSerial,
      int projectileSerial,
      Set<Integer> activeProjectileSerials,
      double distanceToTarget,
      double maxMeleeRange,
      int meleeHitsInWindow) {
    if (!Double.isFinite(distanceToTarget) || distanceToTarget < 0.0) {
      return FlightVerdict.reject("INVALID_DISTANCE", 0L, 0L);
    }
    if (hasActiveCast) {
      return verifyActiveCastSerial(
          requiresProjectileSerial, projectileSerial, activeProjectileSerials);
    }
    return verifyUnregisteredMeleeFallback(distanceToTarget, maxMeleeRange, meleeHitsInWindow);
  }

  private static FlightVerdict verifyActiveCastSerial(
      boolean requiresProjectileSerial,
      int projectileSerial,
      Set<Integer> activeProjectileSerials) {
    if (activeProjectileSerials != null
        && activeProjectileSerials.size() > MAX_TRACKED_PROJECTILE_SERIALS) {
      return FlightVerdict.reject("TRACKED_PROJECTILE_CAPACITY_EXCEEDED", 0L, 0L);
    }
    if (projectileSerial == 0) {
      if (requiresProjectileSerial) {
        return FlightVerdict.reject("MISSING_PROJECTILE_SERIAL", 0L, 0L);
      }
      return FlightVerdict.allow("ACTIVE_CAST_NON_PROJECTILE_OK", 0L, 0L);
    }
    if (activeProjectileSerials == null || activeProjectileSerials.isEmpty()) {
      return FlightVerdict.reject("UNREGISTERED_PROJECTILE_SERIAL", 0L, 0L);
    }
    if (!activeProjectileSerials.contains(projectileSerial)) {
      return FlightVerdict.reject("UNBOUND_PROJECTILE_SERIAL", 0L, 0L);
    }
    return FlightVerdict.allow("ACTIVE_CAST_BOUND_SERIAL", 0L, 0L);
  }

  private static FlightVerdict verifyUnregisteredMeleeFallback(
      double distanceToTarget, double maxMeleeRange, int meleeHitsInWindow) {
    if (!Double.isFinite(maxMeleeRange) || maxMeleeRange <= 0.0) {
      return FlightVerdict.reject("INVALID_MELEE_RANGE", 0L, 0L);
    }
    if (distanceToTarget > maxMeleeRange) {
      return FlightVerdict.reject("UNREGISTERED_MELEE_OUT_OF_RANGE", 0L, 0L);
    }
    if (meleeHitsInWindow < 0 || meleeHitsInWindow >= MAX_MELEE_FALLBACK_HITS_PER_WINDOW) {
      return FlightVerdict.reject("UNREGISTERED_MELEE_RATE_EXCEEDED", 0L, 0L);
    }
    return FlightVerdict.allow("UNREGISTERED_MELEE_FALLBACK_OK", 0L, 0L);
  }

  public static long resolveCastExpiryNanos(long castStartNanos, double catalogLifeTimeSec) {
    double effectiveSec = DEFAULT_CAST_LIFETIME_SEC;
    if (Double.isFinite(catalogLifeTimeSec) && catalogLifeTimeSec > 0.0) {
      effectiveSec = Math.min(catalogLifeTimeSec, MAX_CAST_LIFETIME_SEC);
    }
    long lifeTimeNanos = Math.round(effectiveSec * NANOS_PER_SECOND);
    if (castStartNanos > Long.MAX_VALUE - lifeTimeNanos) {
      return Long.MAX_VALUE;
    }
    return castStartNanos + lifeTimeNanos;
  }

  public static boolean isCastExpired(long nowNanos, long castExpiryNanos) {
    return nowNanos > castExpiryNanos;
  }

  public static FlightVerdict verifyAbsoluteFlightTime(
      long castStartNanos,
      long nowNanos,
      double targetDistance,
      double speed,
      long toleranceNanos) {
    if (!Double.isFinite(targetDistance) || targetDistance < 0.0) {
      return FlightVerdict.reject("INVALID_TARGET_DISTANCE", 0L, 0L);
    }
    if (nowNanos < castStartNanos) {
      return FlightVerdict.reject("NEGATIVE_ELAPSED_FLIGHT_TIME", 0L, 0L);
    }
    long elapsedNanos = nowNanos - castStartNanos;
    if (targetDistance <= NativeShotProfile.MELEE_CONTACT_OFFSET) {
      return FlightVerdict.allow("MELEE_CONTACT_OFFSET_OK", elapsedNanos, 0L);
    }
    if (!Double.isFinite(speed)) {
      return FlightVerdict.reject("INVALID_PROJECTILE_SPEED", elapsedNanos, 0L);
    }
    if (speed <= 0.0) {
      if (targetDistance > MAX_CONSERVATIVE_RANGE) {
        return FlightVerdict.reject("INSTANT_AOE_OUT_OF_RANGE", elapsedNanos, 0L);
      }
      return FlightVerdict.allow("INSTANT_AOE_FLIGHT_EXEMPT", elapsedNanos, 0L);
    }
    double effectiveSpeed = Math.max(speed, MIN_ENFORCED_PROJECTILE_SPEED);
    long clampedTolerance = Math.max(0L, Math.min(toleranceNanos, FLIGHT_LATENCY_TOLERANCE_NANOS));
    long requiredNanos =
        NativeShotProfile.minFlightTimeNanos(targetDistance, effectiveSpeed, clampedTolerance);
    if (elapsedNanos < requiredNanos) {
      return FlightVerdict.reject("FLIGHT_TIME_TOO_SHORT", elapsedNanos, requiredNanos);
    }
    return FlightVerdict.allow("FLIGHT_TIME_OK", elapsedNanos, requiredNanos);
  }

  public static FlightVerdict verifyInstantAoeContact(
      long castStartNanos,
      long nowNanos,
      long castExpiryNanos,
      double targetDistance,
      double maxRange,
      int consumedHits,
      int maxPierce) {
    if (!Double.isFinite(targetDistance) || targetDistance < 0.0) {
      return FlightVerdict.reject("INVALID_TARGET_DISTANCE", 0L, 0L);
    }
    if (nowNanos < castStartNanos) {
      return FlightVerdict.reject("NEGATIVE_ELAPSED_FLIGHT_TIME", 0L, 0L);
    }
    long elapsedNanos = nowNanos - castStartNanos;
    if (isCastExpired(nowNanos, castExpiryNanos)) {
      return FlightVerdict.reject("CAST_WINDOW_EXPIRED", elapsedNanos, 0L);
    }
    double effectiveMaxRange =
        (Double.isFinite(maxRange) && maxRange > 0.0)
            ? Math.min(maxRange, MAX_CONSERVATIVE_RANGE)
            : DEFAULT_CONSERVATIVE_RANGE;
    if (targetDistance > effectiveMaxRange) {
      return FlightVerdict.reject("INSTANT_AOE_OUT_OF_RANGE", elapsedNanos, 0L);
    }
    int effectiveMaxPierce = maxPierce > 0 ? Math.min(maxPierce, MAX_CONSERVATIVE_PIERCE) : 1;
    if (consumedHits < 0 || consumedHits >= effectiveMaxPierce) {
      return FlightVerdict.reject("INSTANT_AOE_HIT_LIMIT_EXCEEDED", elapsedNanos, 0L);
    }
    return FlightVerdict.allow("INSTANT_AOE_CONTACT_OK", elapsedNanos, 0L);
  }

  public static boolean shouldRejectUntrustedPosition(
      boolean enforceReportsEnabled,
      boolean positionValidatorRejected,
      long latestAcceptedPosAgeNanos) {
    if (positionValidatorRejected) {
      return true;
    }
    if (latestAcceptedPosAgeNanos < 0L || latestAcceptedPosAgeNanos > MAX_POSITION_AGE_NANOS) {
      return true;
    }
    return false;
  }

  public static BoundCastSpec conservativeMergeSpec(
      double speedA,
      double lifeA,
      int pierceA,
      double rangeA,
      double speedB,
      double lifeB,
      int pierceB,
      double rangeB) {
    double mergedSpeed = selectMaxLegalPositiveDouble(speedA, speedB, 0.0, MAX_CONSERVATIVE_SPEED);
    double mergedLife =
        selectMaxLegalPositiveDouble(
            lifeA, lifeB, DEFAULT_CAST_LIFETIME_SEC, MAX_CAST_LIFETIME_SEC);
    int mergedPierce = selectMaxLegalPierce(pierceA, pierceB);
    double mergedRange =
        selectMaxLegalPositiveDouble(
            rangeA, rangeB, DEFAULT_CONSERVATIVE_RANGE, MAX_CONSERVATIVE_RANGE);
    return new BoundCastSpec(mergedSpeed, mergedLife, mergedPierce, mergedRange);
  }

  private static double selectMaxLegalPositiveDouble(
      double a, double b, double fallback, double maxCap) {
    boolean validA = Double.isFinite(a) && a > 0.0;
    boolean validB = Double.isFinite(b) && b > 0.0;
    if (validA && validB) {
      return Math.min(Math.max(a, b), maxCap);
    }
    if (validA) {
      return Math.min(a, maxCap);
    }
    if (validB) {
      return Math.min(b, maxCap);
    }
    return fallback;
  }

  private static int selectMaxLegalPierce(int pierceA, int pierceB) {
    boolean validA = pierceA > 0;
    boolean validB = pierceB > 0;
    if (validA && validB) {
      return Math.min(Math.max(pierceA, pierceB), MAX_CONSERVATIVE_PIERCE);
    }
    if (validA) {
      return Math.min(pierceA, MAX_CONSERVATIVE_PIERCE);
    }
    if (validB) {
      return Math.min(pierceB, MAX_CONSERVATIVE_PIERCE);
    }
    return 1;
  }

  public static void runSelfTest() {
    selfTestCastBinding();
    selfTestExpiry();
    selfTestFlightTime();
    selfTestPositionAndMerge();
  }

  private static void selfTestCastBinding() {
    Set<Integer> active = Set.of(101, 202);
    require(
        verifyCastAndProjectileBinding(true, 101, active, 800.0, 350.0, 0).allowed(),
        "bound active projectile serial should pass");
    require(
        !verifyCastAndProjectileBinding(true, 999, active, 800.0, 350.0, 0).allowed(),
        "unbound active projectile serial should be rejected");
    require(
        !verifyCastAndProjectileBinding(true, 0, active, 800.0, 350.0, 0).allowed(),
        "ranged active cast with zero projectileSerial must be rejected");
    require(
        verifyCastAndProjectileBinding(true, false, 0, active, 800.0, 350.0, 0).allowed(),
        "explicit non-projectile instant cast with zero serial should pass");
    require(
        verifyCastAndProjectileBinding(false, 0, active, 200.0, 350.0, 0).allowed(),
        "first unregistered melee within range should pass");
    require(
        verifyCastAndProjectileBinding(false, 0, active, 200.0, 350.0, 1).allowed(),
        "second unregistered melee cleave target in window should pass");
    require(
        verifyCastAndProjectileBinding(false, 0, active, 200.0, 350.0, 2).allowed(),
        "third unregistered melee cleave target in window should pass");
    require(
        !verifyCastAndProjectileBinding(false, 0, active, 200.0, 350.0, 3).allowed(),
        "fourth unregistered melee in window should be rejected");
    require(
        !verifyCastAndProjectileBinding(false, 0, active, 500.0, 350.0, 0).allowed(),
        "out-of-range unregistered melee should be rejected");
  }

  private static void selfTestExpiry() {
    long start = 1_000_000_000L;
    require(
        resolveCastExpiryNanos(start, 2.0) == start + 2_000_000_000L,
        "2s catalog lifetime should map to +2s expiry");
    require(
        resolveCastExpiryNanos(start, 0.0) == start + 5_000_000_000L,
        "non-positive lifetime should fallback to 5s");
    require(
        resolveCastExpiryNanos(start, 60.0) == start + 15_000_000_000L,
        "oversized lifetime should clamp to 15s");
    require(
        isCastExpired(start + 2_000_000_001L, resolveCastExpiryNanos(start, 2.0)),
        "expired cast should be detected");
  }

  private static void selfTestFlightTime() {
    long start = 10_000_000_000L;
    FlightVerdict earlyFar =
        verifyAbsoluteFlightTime(
            start, start + 10_000_000L, 1200.0, 1000.0, FLIGHT_LATENCY_TOLERANCE_NANOS);
    require(!earlyFar.allowed(), "first-hit 10ms ranged contact must be rejected");
    FlightVerdict validFar =
        verifyAbsoluteFlightTime(
            start, start + 1_150_000_000L, 1200.0, 1000.0, FLIGHT_LATENCY_TOLERANCE_NANOS);
    require(validFar.allowed(), "valid 1150ms ranged contact should pass");
    FlightVerdict zeroSpeedAoe =
        verifyAbsoluteFlightTime(
            start, start + 10_000_000L, 600.0, 0.0, FLIGHT_LATENCY_TOLERANCE_NANOS);
    require(zeroSpeedAoe.allowed(), "zero-speed instant/AoE ranged hit within range should pass");
    FlightVerdict zeroSpeedTooFar =
        verifyAbsoluteFlightTime(
            start,
            start + 10_000_000L,
            MAX_CONSERVATIVE_RANGE + 1.0,
            0.0,
            FLIGHT_LATENCY_TOLERANCE_NANOS);
    require(!zeroSpeedTooFar.allowed(), "zero-speed instant/AoE beyond max range must be rejected");
    FlightVerdict aoeContractOk =
        verifyInstantAoeContact(
            start, start + 50_000_000L, start + 2_000_000_000L, 900.0, 1500.0, 2, 5);
    require(aoeContractOk.allowed(), "instant AoE within range/window/pierce should pass");
    FlightVerdict aoeContractHitLimit =
        verifyInstantAoeContact(
            start, start + 50_000_000L, start + 2_000_000_000L, 900.0, 1500.0, 5, 5);
    require(!aoeContractHitLimit.allowed(), "instant AoE exceeding hit limit must be rejected");
    FlightVerdict meleeOffset =
        verifyAbsoluteFlightTime(
            start, start, NativeShotProfile.MELEE_CONTACT_OFFSET, 0.0, FLIGHT_LATENCY_TOLERANCE_NANOS);
    require(meleeOffset.allowed(), "contact within melee offset should pass");
  }

  private static void selfTestPositionAndMerge() {
    require(
        shouldRejectUntrustedPosition(false, true, 10_000_000L),
        "rejected position must be blocked even when enforceReports is false");
    require(
        shouldRejectUntrustedPosition(true, false, MAX_POSITION_AGE_NANOS + 1L),
        "stale position must be rejected");
    require(
        !shouldRejectUntrustedPosition(false, false, 500_000_000L),
        "fresh validated position should be accepted");

    BoundCastSpec legitMulti =
        conservativeMergeSpec(1000.0, 2.0, 3, 1200.0, 2400.0, 4.5, 8, 2500.0);
    require(legitMulti.speed() == 2400.0, "merge should pick max legal speed");
    require(legitMulti.lifeTimeSec() == 4.5, "merge should pick max legal lifetime");
    require(legitMulti.maxPierce() == 8, "merge should pick max legal pierce");
    require(legitMulti.maxRange() == 2500.0, "merge should pick max legal range");

    BoundCastSpec clamped =
        conservativeMergeSpec(1000.0, 2.0, 3, 1200.0, 99_000.0, 99.0, 200, 99_000.0);
    require(clamped.speed() == MAX_CONSERVATIVE_SPEED, "merge speed must respect hard cap");
    require(clamped.lifeTimeSec() == MAX_CAST_LIFETIME_SEC, "merge lifetime must respect hard cap");
    require(clamped.maxPierce() == MAX_CONSERVATIVE_PIERCE, "merge pierce must respect hard cap");
    require(clamped.maxRange() == MAX_CONSERVATIVE_RANGE, "merge range must respect hard cap");
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L060_ProjectileFlightGuard self-test failed: " + message);
    }
  }
}
