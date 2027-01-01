// 【模块职责】独立复现并压测 L060 投射物命中伪造、生命周期重放、逆序飞行、伪造坐标与规格放大 6 类攻击向量。
// 【上游入口与下游输出】通过 Java 21 main 直接执行，调用 L060_ProjectileFlightGuard 并验证全部拦截与放行断言。
// 【线程模型与不变量】包含 8 线程 10,000 次并发只读校验压测，无外部测试框架依赖，不修改磁盘或数据库状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增或调整校验规则时同步补齐对应正反用例，使用 javac/java 独立编译运行。
package org.jfzr.redteam.fuzz;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.redteam.guards.L060_ProjectileFlightGuard;
import org.jfzr.redteam.guards.L060_ProjectileFlightGuard.BoundCastSpec;
import org.jfzr.redteam.guards.L060_ProjectileFlightGuard.FlightVerdict;

public final class BuffProjectileSpoofFuzzTest {
  private static final long ONE_MS_NANOS = 1_000_000L;
  private static final long ONE_SEC_NANOS = 1_000_000_000L;

  private BuffProjectileSpoofFuzzTest() {}

  public static void main(String[] args) throws Exception {
    L060_ProjectileFlightGuard.runSelfTest();
    System.out.println("L060_ProjectileFlightGuard.runSelfTest() PASS");

    testCase1UnregisteredMeleeHighFrequencyFallback();
    System.out.println("Case 1 (unregistered melee fallback & serial binding) PASS");

    testCase2CatalogLifetimeExpiryReplay();
    System.out.println("Case 2 (catalog lifetime expiry replay) PASS");

    testCase3FirstHitZeroMsAndReverseOrderFlight();
    System.out.println("Case 3 (first-hit 0ms & far-then-near reverse flight) PASS");

    testCase4UntrustedPositionAndLosBypassGate();
    System.out.println("Case 4 (untrusted position & LoS bypass gate) PASS");

    testCase5ConservativeSpecMergeAndConcurrencyFuzz();
    System.out.println("Case 5 (max legal envelope merge & 8-thread 10,000 concurrency fuzz) PASS");

    testCaseN3SerialZeroInstantAoeEnvelopeAndCleave();
    System.out.println("Case N3 (zero_serial reject, zero_speed_aoe, max envelope, melee cleave=3) PASS");

    System.out.println("ALL L060 BuffProjectileSpoofFuzzTest CASES PASS");
  }

  private static void testCase1UnregisteredMeleeHighFrequencyFallback() {
    Set<Integer> emptySerials = Set.of();
    double meleeDist = 180.0;
    double maxMeleeRange = 350.0;

    FlightVerdict hit1 =
        L060_ProjectileFlightGuard.verifyCastAndProjectileBinding(
            false, 0, emptySerials, meleeDist, maxMeleeRange, 0);
    FlightVerdict hit2 =
        L060_ProjectileFlightGuard.verifyCastAndProjectileBinding(
            false, 0, emptySerials, meleeDist, maxMeleeRange, 1);
    FlightVerdict hit3 =
        L060_ProjectileFlightGuard.verifyCastAndProjectileBinding(
            false, 0, emptySerials, meleeDist, maxMeleeRange, 2);
    FlightVerdict hit4 =
        L060_ProjectileFlightGuard.verifyCastAndProjectileBinding(
            false, 0, emptySerials, meleeDist, maxMeleeRange, 3);

    assertTrue(hit1.allowed(), "Case 1: first melee fallback hit within range should pass");
    assertTrue(hit2.allowed(), "Case 1: second melee cleave hit in 100ms window should pass");
    assertTrue(hit3.allowed(), "Case 1: third melee cleave hit in 100ms window should pass");
    assertTrue(!hit4.allowed(), "Case 1: fourth melee fallback hit in 100ms window must be rejected");
    verifyCase1SerialBindingAndCap(meleeDist, maxMeleeRange);
  }

  private static void verifyCase1SerialBindingAndCap(double meleeDist, double maxMeleeRange) {
    Set<Integer> oversizedSerials = new HashSet<>();
    for (int i = 1; i <= L060_ProjectileFlightGuard.MAX_TRACKED_PROJECTILE_SERIALS + 1; i++) {
      oversizedSerials.add(i);
    }
    FlightVerdict overflowVerdict =
        L060_ProjectileFlightGuard.verifyCastAndProjectileBinding(
            true, 1, oversizedSerials, 600.0, maxMeleeRange, 0);
    assertTrue(
        !overflowVerdict.allowed(),
        "Case 1: tracked projectile set exceeding 256 cap must be rejected");

    FlightVerdict overflowZeroSerial =
        L060_ProjectileFlightGuard.verifyCastAndProjectileBinding(
            true, false, 0, oversizedSerials, meleeDist, maxMeleeRange, 0);
    assertTrue(
        !overflowZeroSerial.allowed(),
        "Case 1: zero projectileSerial must not bypass 256 tracked projectile cap");

    FlightVerdict zeroSerialRanged =
        L060_ProjectileFlightGuard.verifyCastAndProjectileBinding(
            true, 0, Set.of(1001, 1002), 600.0, maxMeleeRange, 0);
    assertTrue(
        !zeroSerialRanged.allowed(),
        "Case 1: ranged active cast with zero projectileSerial must be rejected");

    FlightVerdict forgedSerial =
        L060_ProjectileFlightGuard.verifyCastAndProjectileBinding(
            true, 7777, Set.of(1001, 1002), 600.0, maxMeleeRange, 0);
    assertTrue(!forgedSerial.allowed(), "Case 1: forged projectileSerial must be rejected");
  }

  private static void testCase2CatalogLifetimeExpiryReplay() {
    long castStart = 50_000_000_000L;
    long expiryNanos = L060_ProjectileFlightGuard.resolveCastExpiryNanos(castStart, 2.0);
    long replayAt3s = castStart + 3 * ONE_SEC_NANOS;
    long validAt1500ms = castStart + 1_500 * ONE_MS_NANOS;

    assertTrue(
        L060_ProjectileFlightGuard.isCastExpired(replayAt3s, expiryNanos),
        "Case 2: replay at t=+3.0s must be blocked for 2.0s catalog lifetime");
    assertTrue(
        !L060_ProjectileFlightGuard.isCastExpired(validAt1500ms, expiryNanos),
        "Case 2: legitimate hit at t=+1.5s within 2.0s lifetime should pass");

    long clampedMaxExpiry = L060_ProjectileFlightGuard.resolveCastExpiryNanos(castStart, 120.0);
    assertTrue(
        clampedMaxExpiry == castStart + 15 * ONE_SEC_NANOS,
        "Case 2: catalog lifetime above 15s must clamp to MAX_CAST_LIFETIME_SEC");
  }

  private static void testCase3FirstHitZeroMsAndReverseOrderFlight() {
    long castStart = 100_000_000_000L;
    double targetADistance = 1200.0;
    double targetBDistance = 400.0;
    double speed = 1000.0;
    long tolerance = L060_ProjectileFlightGuard.FLIGHT_LATENCY_TOLERANCE_NANOS;

    FlightVerdict spoofFirstHitA =
        L060_ProjectileFlightGuard.verifyAbsoluteFlightTime(
            castStart, castStart + 10 * ONE_MS_NANOS, targetADistance, speed, tolerance);
    FlightVerdict spoofReverseHitB =
        L060_ProjectileFlightGuard.verifyAbsoluteFlightTime(
            castStart, castStart + 20 * ONE_MS_NANOS, targetBDistance, speed, tolerance);
    FlightVerdict legitHitA =
        L060_ProjectileFlightGuard.verifyAbsoluteFlightTime(
            castStart, castStart + 1_150 * ONE_MS_NANOS, targetADistance, speed, tolerance);
    FlightVerdict legitHitB =
        L060_ProjectileFlightGuard.verifyAbsoluteFlightTime(
            castStart, castStart + 200 * ONE_MS_NANOS, targetBDistance, speed, tolerance);
    FlightVerdict zeroSpeedAoe =
        L060_ProjectileFlightGuard.verifyAbsoluteFlightTime(
            castStart, castStart + 10 * ONE_MS_NANOS, targetADistance, 0.0, tolerance);
    FlightVerdict nanSpeedReject =
        L060_ProjectileFlightGuard.verifyAbsoluteFlightTime(
            castStart, castStart + 10 * ONE_MS_NANOS, targetADistance, Double.NaN, tolerance);

    assertTrue(!spoofFirstHitA.allowed(), "Case 3: t=+10ms first hit at 1200 units must be rejected");
    assertTrue(
        !spoofReverseHitB.allowed(),
        "Case 3: t=+20ms reverse-order hit at 400 units must be rejected");
    assertTrue(legitHitA.allowed(), "Case 3: t=+1150ms legitimate hit at 1200 units should pass");
    assertTrue(legitHitB.allowed(), "Case 3: t=+200ms legitimate hit at 400 units should pass");
    assertTrue(
        zeroSpeedAoe.allowed(),
        "Case 3: zero-speed instant/AoE skill within max range should pass");
    assertTrue(!nanSpeedReject.allowed(), "Case 3: NaN speed must be rejected");
  }

  private static void testCase4UntrustedPositionAndLosBypassGate() {
    boolean rejectedWhenEnforceDisabled =
        L060_ProjectileFlightGuard.shouldRejectUntrustedPosition(false, true, 50 * ONE_MS_NANOS);
    boolean rejectedWhenStale =
        L060_ProjectileFlightGuard.shouldRejectUntrustedPosition(
            true, false, L060_ProjectileFlightGuard.MAX_POSITION_AGE_NANOS + ONE_MS_NANOS);
    boolean acceptedWhenFreshValid =
        L060_ProjectileFlightGuard.shouldRejectUntrustedPosition(false, false, 100 * ONE_MS_NANOS);

    assertTrue(
        rejectedWhenEnforceDisabled,
        "Case 4: rejected position must fail closed even when enforceReportsEnabled=false");
    assertTrue(rejectedWhenStale, "Case 4: position older than 2s must be rejected");
    assertTrue(!acceptedWhenFreshValid, "Case 4: fresh validated position should be accepted");
  }

  private static void testCase5ConservativeSpecMergeAndConcurrencyFuzz() throws Exception {
    BoundCastSpec mergedMultiStage =
        L060_ProjectileFlightGuard.conservativeMergeSpec(
            1000.0, 2.5, 4, 1400.0, 2400.0, 6.0, 12, 2800.0);
    assertTrue(
        mergedMultiStage.speed() == 2400.0,
        "Case 5: merged speed must take max legal envelope value");
    assertTrue(
        mergedMultiStage.lifeTimeSec() == 6.0,
        "Case 5: merged lifeTimeSec must take max legal envelope value");
    assertTrue(
        mergedMultiStage.maxPierce() == 12,
        "Case 5: merged maxPierce must take max legal envelope value");
    assertTrue(
        mergedMultiStage.maxRange() == 2800.0,
        "Case 5: merged maxRange must take max legal envelope value");

    BoundCastSpec mergedNormalAndAbnormal =
        L060_ProjectileFlightGuard.conservativeMergeSpec(
            1000.0, 2.5, 4, 1400.0, 90_000.0, 999.0, 999, 99_999.0);
    assertTrue(
        mergedNormalAndAbnormal.speed() == L060_ProjectileFlightGuard.MAX_CONSERVATIVE_SPEED,
        "Case 5: oversized child speed must clamp to MAX_CONSERVATIVE_SPEED");
    assertTrue(
        mergedNormalAndAbnormal.lifeTimeSec() == L060_ProjectileFlightGuard.MAX_CAST_LIFETIME_SEC,
        "Case 5: oversized child lifeTimeSec must clamp to MAX_CAST_LIFETIME_SEC");
    assertTrue(
        mergedNormalAndAbnormal.maxPierce() == L060_ProjectileFlightGuard.MAX_CONSERVATIVE_PIERCE,
        "Case 5: oversized child maxPierce must clamp to MAX_CONSERVATIVE_PIERCE");
    assertTrue(
        mergedNormalAndAbnormal.maxRange() == L060_ProjectileFlightGuard.MAX_CONSERVATIVE_RANGE,
        "Case 5: oversized child maxRange must clamp to MAX_CONSERVATIVE_RANGE");

    runConcurrentFuzz(8, 10_000);
  }

  private static void testCaseN3SerialZeroInstantAoeEnvelopeAndCleave() {
    verifyCaseN3ZeroSerialAndCleave();
    verifyCaseN3ZeroSpeedAoeAndMaxEnvelope();
  }

  private static void verifyCaseN3ZeroSerialAndCleave() {
    Set<Integer> activeSerials = Set.of(501, 502);
    FlightVerdict zeroSerialRanged =
        L060_ProjectileFlightGuard.verifyCastAndProjectileBinding(
            true, 0, activeSerials, 750.0, 350.0, 0);
    assertTrue(
        !zeroSerialRanged.allowed(),
        "Case N3: zero_serial on ranged skill must return rejected");

    FlightVerdict explicitNonProjectileInstant =
        L060_ProjectileFlightGuard.verifyCastAndProjectileBinding(
            true, false, 0, activeSerials, 750.0, 350.0, 0);
    assertTrue(
        explicitNonProjectileInstant.allowed(),
        "Case N3: explicit non-projectile instant skill in active cast should pass");

    FlightVerdict melee2ndHit =
        L060_ProjectileFlightGuard.verifyCastAndProjectileBinding(
            false, 0, Set.of(), 180.0, 350.0, 1);
    FlightVerdict melee3rdHit =
        L060_ProjectileFlightGuard.verifyCastAndProjectileBinding(
            false, 0, Set.of(), 180.0, 350.0, 2);
    FlightVerdict melee4thHit =
        L060_ProjectileFlightGuard.verifyCastAndProjectileBinding(
            false, 0, Set.of(), 180.0, 350.0, 3);
    assertTrue(melee2ndHit.allowed(), "Case N3: melee_2nd_hit must be true");
    assertTrue(melee3rdHit.allowed(), "Case N3: melee_3rd_hit must be true");
    assertTrue(!melee4thHit.allowed(), "Case N3: melee_4th_hit beyond window cap must be rejected");
  }

  private static void verifyCaseN3ZeroSpeedAoeAndMaxEnvelope() {
    long castStart = 200_000_000_000L;
    long castExpiry = L060_ProjectileFlightGuard.resolveCastExpiryNanos(castStart, 3.0);
    FlightVerdict zeroSpeedAoe =
        L060_ProjectileFlightGuard.verifyAbsoluteFlightTime(
            castStart,
            castStart + 5 * ONE_MS_NANOS,
            1200.0,
            0.0,
            L060_ProjectileFlightGuard.FLIGHT_LATENCY_TOLERANCE_NANOS);
    assertTrue(zeroSpeedAoe.allowed(), "Case N3: zero_speed_aoe must be true");

    FlightVerdict aoeContractOk =
        L060_ProjectileFlightGuard.verifyInstantAoeContact(
            castStart, castStart + 50 * ONE_MS_NANOS, castExpiry, 1200.0, 1800.0, 2, 8);
    assertTrue(aoeContractOk.allowed(), "Case N3: instant AoE within range/window/hits should pass");
    FlightVerdict aoeOutOfRange =
        L060_ProjectileFlightGuard.verifyInstantAoeContact(
            castStart, castStart + 50 * ONE_MS_NANOS, castExpiry, 2000.0, 1800.0, 0, 8);
    assertTrue(!aoeOutOfRange.allowed(), "Case N3: instant AoE beyond maxRange must be rejected");
    FlightVerdict aoeExpired =
        L060_ProjectileFlightGuard.verifyInstantAoeContact(
            castStart, castExpiry + ONE_MS_NANOS, castExpiry, 900.0, 1800.0, 0, 8);
    assertTrue(!aoeExpired.allowed(), "Case N3: expired instant AoE cast must be rejected");
    FlightVerdict aoeHitLimit =
        L060_ProjectileFlightGuard.verifyInstantAoeContact(
            castStart, castStart + 50 * ONE_MS_NANOS, castExpiry, 900.0, 1800.0, 8, 8);
    assertTrue(!aoeHitLimit.allowed(), "Case N3: instant AoE exceeding hit cap must be rejected");

    BoundCastSpec mergedEnvelope =
        L060_ProjectileFlightGuard.conservativeMergeSpec(
            800.0, 1.5, 2, 900.0, 1800.0, 4.0, 6, 2200.0);
    assertTrue(mergedEnvelope.speed() == 1800.0, "Case N3: merged speed must take max value");
    assertTrue(mergedEnvelope.lifeTimeSec() == 4.0, "Case N3: merged lifeTime must take max value");
    assertTrue(mergedEnvelope.maxPierce() == 6, "Case N3: merged maxPierce must take max value");
    assertTrue(mergedEnvelope.maxRange() == 2200.0, "Case N3: merged maxRange must take max value");
  }

  private static void runConcurrentFuzz(int threads, int totalIterations) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    AtomicInteger completed = new AtomicInteger();
    Set<Integer> validSerials = Set.of(10, 20, 30, 40);
    int perThread = totalIterations / threads;
    List<Callable<Void>> tasks = new ArrayList<>(threads);

    for (int t = 0; t < threads; t++) {
      final int workerId = t;
      tasks.add(
          () -> {
            long base = 1_000_000_000L * (workerId + 1L);
            for (int i = 0; i < perThread; i++) {
              verifySingleConcurrentStep(base, i, validSerials);
              completed.incrementAndGet();
            }
            return null;
          });
    }

    try {
      List<Future<Void>> futures = pool.invokeAll(tasks);
      for (Future<Void> future : futures) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }

    assertTrue(
        completed.get() == perThread * threads,
        "Case 5: all concurrent iterations must complete without error");
  }

  private static void verifySingleConcurrentStep(long base, int step, Set<Integer> validSerials) {
    int serial =
        switch (step % 3) {
          case 0 -> 10;
          case 1 -> 999;
          default -> 0;
        };
    FlightVerdict binding =
        L060_ProjectileFlightGuard.verifyCastAndProjectileBinding(
            true, serial, validSerials, 500.0, 350.0, 0);
    assertTrue(binding.allowed() == (serial == 10), "Concurrent binding mismatch");

    FlightVerdict early =
        L060_ProjectileFlightGuard.verifyAbsoluteFlightTime(
            base,
            base + 15 * ONE_MS_NANOS,
            1200.0,
            1000.0,
            L060_ProjectileFlightGuard.FLIGHT_LATENCY_TOLERANCE_NANOS);
    assertTrue(!early.allowed(), "Concurrent early ranged hit must be rejected");

    FlightVerdict instantAoe =
        L060_ProjectileFlightGuard.verifyAbsoluteFlightTime(
            base,
            base + 15 * ONE_MS_NANOS,
            1200.0,
            0.0,
            L060_ProjectileFlightGuard.FLIGHT_LATENCY_TOLERANCE_NANOS);
    assertTrue(instantAoe.allowed(), "Concurrent zero-speed AoE hit should pass");

    long expiry = L060_ProjectileFlightGuard.resolveCastExpiryNanos(base, 2.0);
    assertTrue(
        L060_ProjectileFlightGuard.isCastExpired(base + 3 * ONE_SEC_NANOS, expiry),
        "Concurrent expiry check mismatch");
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("BuffProjectileSpoofFuzzTest FAILED: " + message);
    }
  }
}
