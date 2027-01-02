// 【模块职责】L066 0x4977 VIP 加速空包 10 倍时长套利守卫胶囊的确定性边界与模糊回归测试。
// 【上游入口与下游输出】直接验证 L066_VipBoostDurationGuard 全部契约方法；纯内存无外部依赖，不触碰正式存档。
// 【线程模型与不变量】单线程确定性种子（0x4C303636）2,000 次模糊搜索与边界矩阵校验，确保所有非法直购组合 fail-closed。
// 【安全修改指南（供人类与轻量 AI 阅读）】扩充用例时保持确定性随机种子与 PASS L066_VipBoostArbitrageFuzzTest 输出契约。
package org.jfzr.redteam.fuzz;

import java.util.Random;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.redteam.guards.L066_VipBoostDurationGuard;

public final class L066_VipBoostArbitrageFuzzTest {
  private static final long FUZZ_SEED = 0x4C303636L;
  private static final int FUZZ_ITERATIONS = 2_000;
  private static final long DAY_MS = 86_400_000L;
  private static final long THIRTY_DAYS_MS = 30L * DAY_MS;
  private static final int OP_VIP_BOOST = L066_VipBoostDurationGuard.OP_CASHSHOP_VIP_BOOST;
  private static final int OP_PERIOD_PKG = 0x7E09;
  private static final int OP_PLAYER_SLOT = 0xE2C7;

  private L066_VipBoostArbitrageFuzzTest() {}

  public static void main(String[] args) {
    checkOidZeroAndNegativeRejected();
    checkLegitimateDirectTiersAndParity();
    checkLegacyCashProductAndOtherOpcodesPreserved();
    checkUnknownDirectOidsAndMismatchesRejected();
    fuzzDirectVipBoostBoundaries();
    System.out.println("PASS L066_VipBoostArbitrageFuzzTest");
  }

  private static void checkOidZeroAndNegativeRejected() {
    long[] badOids = {0L, -1L, -104_100_401L, Integer.MIN_VALUE, Long.MIN_VALUE};
    for (long badOid : badOids) {
      require(
          L066_VipBoostDurationGuard.rejectDirectFallbackOnOidZero(OP_VIP_BOOST, badOid),
          "0x4977 with requestedOid=" + badOid + " must reject direct fallback");
      require(
          !L066_VipBoostDurationGuard.rejectDirectFallbackOnOidZero(OP_PERIOD_PKG, badOid),
          "non-0x4977 opcode must not trigger VIP boost fallback rejection");
      expectRejection(
          () ->
              L066_VipBoostDurationGuard.resolveAuthoritativeDurationMs(
                  OP_VIP_BOOST,
                  badOid,
                  true,
                  L066_VipBoostDurationGuard.OID_VIP_BOOST_3D,
                  THIRTY_DAYS_MS),
          "direct fallback with requestedOid=" + badOid + " must reject 450pt->30d arbitrage");
    }
    expectRejection(
        () ->
            L066_VipBoostDurationGuard.verifyPriceDurationParity(
                L066_VipBoostDurationGuard.OID_VIP_BOOST_3D, 450L, THIRTY_DAYS_MS),
        "450 points granting 30 days must violate parity");
  }

  private static void checkLegitimateDirectTiersAndParity() {
    long[][] validTiers = {
      {L066_VipBoostDurationGuard.OID_VIP_BOOST_3D, 3L * DAY_MS, 450L},
      {L066_VipBoostDurationGuard.OID_VIP_BOOST_7D, 7L * DAY_MS, 1_050L},
      {L066_VipBoostDurationGuard.OID_VIP_BOOST_14D, 14L * DAY_MS, 2_100L}
    };
    for (long[] tier : validTiers) {
      long oid = tier[0];
      long expectedDurationMs = tier[1];
      long expectedPoints = tier[2];

      require(
          !L066_VipBoostDurationGuard.rejectDirectFallbackOnOidZero(OP_VIP_BOOST, oid),
          "explicit valid oid=" + oid + " must not be blocked by oid-zero fallback guard");
      long resolved =
          L066_VipBoostDurationGuard.resolveAuthoritativeDurationMs(
              OP_VIP_BOOST, oid, true, oid, THIRTY_DAYS_MS);
      require(
          resolved == expectedDurationMs,
          "oid=" + oid + " expected " + expectedDurationMs + "ms but got " + resolved);
      L066_VipBoostDurationGuard.verifyPriceDurationParity(oid, expectedPoints, resolved);

      expectRejection(
          () ->
              L066_VipBoostDurationGuard.verifyPriceDurationParity(
                  oid, expectedPoints - 1L, expectedDurationMs),
          "underpriced tier must reject for oid=" + oid);
      expectRejection(
          () ->
              L066_VipBoostDurationGuard.verifyPriceDurationParity(
                  oid, expectedPoints + 1L, expectedDurationMs),
          "overpriced tier must reject for oid=" + oid);
      expectRejection(
          () ->
              L066_VipBoostDurationGuard.verifyPriceDurationParity(
                  oid, expectedPoints, expectedDurationMs + DAY_MS),
          "inflated duration must reject for oid=" + oid);
      expectRejection(
          () -> L066_VipBoostDurationGuard.verifyPriceDurationParity(oid, 0L, expectedDurationMs),
          "zero points must reject for oid=" + oid);
    }
  }

  private static void checkLegacyCashProductAndOtherOpcodesPreserved() {
    long legacyZero =
        L066_VipBoostDurationGuard.resolveAuthoritativeDurationMs(
            OP_VIP_BOOST, 0L, false, 0L, THIRTY_DAYS_MS);
    require(legacyZero == THIRTY_DAYS_MS, "legacy cash_product oid=0 must preserve 30 days");

    long legacyExplicit =
        L066_VipBoostDurationGuard.resolveAuthoritativeDurationMs(
            OP_VIP_BOOST, 12345L, false, 12345L, THIRTY_DAYS_MS);
    require(legacyExplicit == THIRTY_DAYS_MS, "legacy cash_product must preserve caller duration");

    expectRejection(
        () ->
            L066_VipBoostDurationGuard.resolveAuthoritativeDurationMs(
                OP_VIP_BOOST, 0L, false, 0L, 0L),
        "legacy cash_product with non-positive duration must reject");

    long permanentOther =
        L066_VipBoostDurationGuard.resolveAuthoritativeDurationMs(
            OP_PLAYER_SLOT, 0L, true, 104_100_301L, 0L);
    require(permanentOther == 0L, "non-0x4977 opcode must pass through permanent 0ms duration");
  }

  private static void checkUnknownDirectOidsAndMismatchesRejected() {
    long[] unknownOids = {
      0L,
      -1L,
      999_999L,
      104_100_400L,
      104_100_404L,
      (long) Integer.MAX_VALUE + 1L,
      Long.MAX_VALUE
    };
    for (long unknownOid : unknownOids) {
      expectRejection(
          () ->
              L066_VipBoostDurationGuard.resolveAuthoritativeDurationMs(
                  OP_VIP_BOOST, unknownOid, true, unknownOid, THIRTY_DAYS_MS),
          "unknown direct oid=" + unknownOid + " must reject");
      expectRejection(
          () ->
              L066_VipBoostDurationGuard.verifyPriceDurationParity(
                  unknownOid, 450L, 3L * DAY_MS),
          "parity check for unknown oid=" + unknownOid + " must reject");
    }
    expectRejection(
        () ->
            L066_VipBoostDurationGuard.resolveAuthoritativeDurationMs(
                OP_VIP_BOOST,
                L066_VipBoostDurationGuard.OID_VIP_BOOST_3D,
                true,
                L066_VipBoostDurationGuard.OID_VIP_BOOST_14D,
                THIRTY_DAYS_MS),
        "requested 3d oid paired with matched 14d offer must reject");
  }

  private static void fuzzDirectVipBoostBoundaries() {
    Random rng = new Random(FUZZ_SEED);
    for (int i = 0; i < FUZZ_ITERATIONS; i++) {
      long requestedOid = sampleFuzzOid(rng, i);
      long matchedOid = (i % 5 == 0) ? requestedOid : sampleFuzzOid(rng, i + 1);
      long legacyDuration = rng.nextBoolean() ? THIRTY_DAYS_MS : (1L + rng.nextInt(60)) * DAY_MS;

      boolean fallbackBlocked =
          L066_VipBoostDurationGuard.rejectDirectFallbackOnOidZero(OP_VIP_BOOST, requestedOid);
      require(
          fallbackBlocked == (requestedOid <= 0L),
          "rejectDirectFallbackOnOidZero oracle mismatch for requestedOid=" + requestedOid);

      long expectedDuration = expectedDirectDuration(matchedOid);
      boolean shouldPass = requestedOid > 0L && expectedDuration > 0L && requestedOid == matchedOid;
      if (shouldPass) {
        long actual =
            L066_VipBoostDurationGuard.resolveAuthoritativeDurationMs(
                OP_VIP_BOOST, requestedOid, true, matchedOid, legacyDuration);
        require(actual == expectedDuration, "fuzz authoritative duration mismatch");
        verifyFuzzParity(rng, matchedOid, expectedDuration);
      } else {
        expectRejection(
            () ->
                L066_VipBoostDurationGuard.resolveAuthoritativeDurationMs(
                    OP_VIP_BOOST, requestedOid, true, matchedOid, legacyDuration),
            "fuzz invalid direct combo must reject at iter=" + i);
      }
    }
  }

  private static void verifyFuzzParity(Random rng, long validOid, long expectedDurationMs) {
    long expectedPoints = (expectedDurationMs / DAY_MS) * L066_VipBoostDurationGuard.POINTS_PER_DAY;
    L066_VipBoostDurationGuard.verifyPriceDurationParity(validOid, expectedPoints, expectedDurationMs);

    long perturbedPoints = expectedPoints + (rng.nextBoolean() ? 1L : -1L) * (1L + rng.nextInt(500));
    expectRejection(
        () ->
            L066_VipBoostDurationGuard.verifyPriceDurationParity(
                validOid, perturbedPoints, expectedDurationMs),
        "fuzz perturbed points must reject");

    long perturbedDuration = expectedDurationMs + (rng.nextBoolean() ? DAY_MS : -DAY_MS);
    expectRejection(
        () ->
            L066_VipBoostDurationGuard.verifyPriceDurationParity(
                validOid, expectedPoints, perturbedDuration),
        "fuzz perturbed duration must reject");
  }

  private static long sampleFuzzOid(Random rng, int iteration) {
    int mode = iteration % 6;
    if (mode == 0) {
      return L066_VipBoostDurationGuard.OID_VIP_BOOST_3D + rng.nextInt(5) - 1L;
    }
    if (mode == 1) {
      return 0L;
    }
    if (mode == 2) {
      return -1L - rng.nextInt(10_000);
    }
    if (mode == 3) {
      return (long) Integer.MAX_VALUE + rng.nextInt(16);
    }
    if (mode == 4) {
      return 104_100_000L + rng.nextInt(1_000);
    }
    return rng.nextLong();
  }

  private static long expectedDirectDuration(long oidProduct) {
    if (oidProduct == L066_VipBoostDurationGuard.OID_VIP_BOOST_3D) {
      return 3L * DAY_MS;
    }
    if (oidProduct == L066_VipBoostDurationGuard.OID_VIP_BOOST_7D) {
      return 7L * DAY_MS;
    }
    if (oidProduct == L066_VipBoostDurationGuard.OID_VIP_BOOST_14D) {
      return 14L * DAY_MS;
    }
    return -1L;
  }

  private static void expectRejection(Runnable action, String scenario) {
    try {
      action.run();
      throw new AssertionError("expected BusinessRejectionException: " + scenario);
    } catch (BusinessRejectionException expected) {
      require(expected.getMessage() != null && !expected.getMessage().isBlank(), scenario);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
