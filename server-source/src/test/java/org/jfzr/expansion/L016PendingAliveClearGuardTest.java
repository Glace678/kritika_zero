// 【模块职责】确定性单元测试 L016SectorClearGuard 的 pendingAlive 阻断、清空放行、负数防御与常规清场等价性。
// 【上游入口与下游输出】直接调用 org.jfzr.expansion.l016.L016SectorClearGuard 纯函数接口，校验返回布尔值与 RejectReason 枚举。
// 【线程模型与不变量】单线程纯内存断言，零外部数据库或网络依赖，不修改任何共享运行时状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 L016SectorClearGuard 判定规则或原因码时同步更新本用例并全量执行。
package org.jfzr.expansion;

import java.util.Set;
import org.jfzr.expansion.l016.L016SectorClearGuard;
import org.jfzr.expansion.l016.L016SectorClearGuard.ClearDecision;
import org.jfzr.expansion.l016.L016SectorClearGuard.RejectReason;

public final class L016PendingAliveClearGuardTest {
  private static int assertions;

  private L016PendingAliveClearGuardTest() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L016PendingAliveClearGuardTest failed: " + label);
    }
  }

  private static boolean originalOrdinaryClear(
      boolean cleared,
      int knownNpcCount,
      int classifiedCount,
      int livingCount,
      int clearThreshold) {
    if (cleared || knownNpcCount <= 0) {
      return false;
    }
    if (classifiedCount <= 0) {
      return false;
    }
    return livingCount <= clearThreshold;
  }

  private static void testBlocksWhenPendingAlivePresent() {
    for (int pending : new int[] {1, 2, 10, Integer.MAX_VALUE}) {
      ClearDecision decision =
          L016SectorClearGuard.evaluateOrdinaryClear(false, 5, 4, 0, 0, pending);
      check(!decision.allowed(), "must block when pendingAliveCount=" + pending);
      check(decision.isBlocked(), "isBlocked must be true when pendingAliveCount=" + pending);
      check(
          decision.rejectReason() == RejectReason.PENDING_UNCLASSIFIED_ACTORS,
          "expected PENDING_UNCLASSIFIED_ACTORS for pending=" + pending);
      check(
          !L016SectorClearGuard.allowOrdinaryClear(false, 5, 4, 0, 0, pending),
          "allowOrdinaryClear must return false for pending=" + pending);
    }
    // Even if all NPCs in the sector are unclassified (classifiedCount == 0), pendingAlive blocks explicitly.
    ClearDecision onlyUnknown = L016SectorClearGuard.evaluateOrdinaryClear(false, 2, 0, 0, 0, 2);
    check(!onlyUnknown.allowed(), "sector with only unknown monsters must be blocked");
    check(
        onlyUnknown.rejectReason() == RejectReason.PENDING_UNCLASSIFIED_ACTORS,
        "sector with only unknown monsters should report PENDING_UNCLASSIFIED_ACTORS");
  }

  private static void testAllowsAfterPendingAliveCleared() {
    ClearDecision decision = L016SectorClearGuard.evaluateOrdinaryClear(false, 5, 5, 0, 0, 0);
    check(decision.allowed(), "must allow when pendingAliveCount=0 and living=0<=0");
    check(!decision.isBlocked(), "isBlocked must be false when allowed");
    check(decision.rejectReason() == null, "rejectReason must be null when allowed");
    check(
        L016SectorClearGuard.allowOrdinaryClear(false, 5, 5, 0, 0, 0),
        "allowOrdinaryClear must return true once pendingAlive is drained");

    // Non-zero clearThreshold (e.g. ServerConfig.sectorClearRemain == 1) still respected.
    ClearDecision thresholdAllow = L016SectorClearGuard.evaluateOrdinaryClear(false, 4, 4, 1, 1, 0);
    check(thresholdAllow.allowed(), "livingCount == clearThreshold should be allowed");
  }

  private static void testNegativePendingAliveDefensivelyBlocked() {
    for (int negative : new int[] {-1, -42, Integer.MIN_VALUE}) {
      ClearDecision decision =
          L016SectorClearGuard.evaluateOrdinaryClear(false, 5, 5, 0, 0, negative);
      check(!decision.allowed(), "negative pendingAliveCount must be blocked: " + negative);
      check(
          decision.rejectReason() == RejectReason.INVALID_PENDING_ALIVE_COUNT,
          "expected INVALID_PENDING_ALIVE_COUNT for " + negative);
      check(
          !L016SectorClearGuard.allowOrdinaryClear(false, 5, 5, 0, 0, negative),
          "allowOrdinaryClear must reject negative pendingAliveCount=" + negative);
    }
  }

  private static void testEquivalenceWithOriginalOrdinaryClearWhenNoPending() {
    boolean[] clearedValues = {false, true};
    int[] counts = {-1, 0, 1, 3};
    int[] thresholds = {0, 1, 2};
    for (boolean cleared : clearedValues) {
      for (int known : counts) {
        verifyEquivalenceForKnown(cleared, known, counts, thresholds);
      }
    }
    check(
        L016SectorClearGuard.evaluateOrdinaryClear(true, 5, 5, 0, 0, 0).rejectReason()
            == RejectReason.ALREADY_CLEARED,
        "cleared=true should yield ALREADY_CLEARED");
    check(
        L016SectorClearGuard.evaluateOrdinaryClear(false, 0, 5, 0, 0, 0).rejectReason()
            == RejectReason.NO_KNOWN_NPCS,
        "knownNpcCount=0 should yield NO_KNOWN_NPCS");
    check(
        L016SectorClearGuard.evaluateOrdinaryClear(false, 5, 0, 0, 0, 0).rejectReason()
            == RejectReason.NO_CLASSIFIED_NPCS,
        "classifiedCount=0 should yield NO_CLASSIFIED_NPCS");
    check(
        L016SectorClearGuard.evaluateOrdinaryClear(false, 5, 5, 2, 1, 0).rejectReason()
            == RejectReason.LIVING_ABOVE_THRESHOLD,
        "livingCount > clearThreshold should yield LIVING_ABOVE_THRESHOLD");
  }

  private static void verifyEquivalenceForKnown(
      boolean cleared, int known, int[] counts, int[] thresholds) {
    for (int classified : counts) {
      for (int living : counts) {
        for (int threshold : thresholds) {
          boolean expected = originalOrdinaryClear(cleared, known, classified, living, threshold);
          boolean actual =
              L016SectorClearGuard.allowOrdinaryClear(
                  cleared, known, classified, living, threshold, 0);
          check(
              actual == expected,
              "equivalence mismatch for cleared="
                  + cleared
                  + ", known="
                  + known
                  + ", classified="
                  + classified
                  + ", living="
                  + living
                  + ", threshold="
                  + threshold);
        }
      }
    }
  }

  private static void testSecondaryClearedSectorWriteKeyChecks() {
    Set<String> alreadyCleared = Set.of("Stage01/Sector01", "/Sector02");

    ClearDecision nullSector =
        L016SectorClearGuard.validateClearedSectorWrite("Stage01", null, alreadyCleared, 0, 0, 0);
    check(
        !nullSector.allowed() && nullSector.rejectReason() == RejectReason.INVALID_SECTOR_KEY,
        "null sector must be rejected as INVALID_SECTOR_KEY");

    ClearDecision blankSector =
        L016SectorClearGuard.validateClearedSectorWrite("Stage01", "  ", alreadyCleared, 0, 0, 0);
    check(
        !blankSector.allowed() && blankSector.rejectReason() == RejectReason.INVALID_SECTOR_KEY,
        "blank sector must be rejected as INVALID_SECTOR_KEY");

    ClearDecision duplicate =
        L016SectorClearGuard.validateClearedSectorWrite(
            "Stage01", "Sector01", alreadyCleared, 0, 0, 0);
    check(
        !duplicate.allowed() && duplicate.rejectReason() == RejectReason.ALREADY_CLEARED,
        "already recorded sector key must be rejected as ALREADY_CLEARED");

    ClearDecision nullStageDuplicate =
        L016SectorClearGuard.validateClearedSectorWrite(null, "Sector02", alreadyCleared, 0, 0, 0);
    check(
        !nullStageDuplicate.allowed()
            && nullStageDuplicate.rejectReason() == RejectReason.ALREADY_CLEARED,
        "null stage must normalize to empty prefix matching /Sector02");
  }

  private static void testSecondaryClearedSectorWriteCountChecks() {
    Set<String> alreadyCleared = Set.of("Stage01/Sector01", "/Sector02");

    ClearDecision pendingBlocked =
        L016SectorClearGuard.validateClearedSectorWrite(
            "Stage01", "Sector03", alreadyCleared, 1, 0, 0);
    check(
        !pendingBlocked.allowed()
            && pendingBlocked.rejectReason() == RejectReason.PENDING_UNCLASSIFIED_ACTORS,
        "pendingAliveCount > 0 must block clearedSectors write");

    ClearDecision negativeBlocked =
        L016SectorClearGuard.validateClearedSectorWrite(
            "Stage01", "Sector03", alreadyCleared, -1, 0, 0);
    check(
        !negativeBlocked.allowed()
            && negativeBlocked.rejectReason() == RejectReason.INVALID_PENDING_ALIVE_COUNT,
        "pendingAliveCount < 0 must block clearedSectors write");

    ClearDecision livingBlocked =
        L016SectorClearGuard.validateClearedSectorWrite(
            "Stage01", "Sector03", alreadyCleared, 0, 2, 1);
    check(
        !livingBlocked.allowed()
            && livingBlocked.rejectReason() == RejectReason.LIVING_ABOVE_THRESHOLD,
        "livingCount > clearThreshold must block clearedSectors write");

    check(
        L016SectorClearGuard.canRememberClearedSector(
            "Stage01", "Sector03", alreadyCleared, 0, 0, 0),
        "valid sector with pendingAliveCount=0 must allow clearedSectors write");
    check(
        L016SectorClearGuard.canRememberClearedSector(null, "Sector03", null, 0, 0, 0),
        "null clearedSectors set with valid sector should be allowed");
  }

  private static void testClearedSectorBypassDefense() {
    check(L016SectorClearGuard.allowClearedSectorBypass(0), "bypass allowed only when pending=0");
    check(!L016SectorClearGuard.allowClearedSectorBypass(1), "bypass blocked when pending=1");
    check(!L016SectorClearGuard.allowClearedSectorBypass(-1), "bypass blocked when pending=-1");
  }

  public static void main(String[] args) {
    testBlocksWhenPendingAlivePresent();
    testAllowsAfterPendingAliveCleared();
    testNegativePendingAliveDefensivelyBlocked();
    testEquivalenceWithOriginalOrdinaryClearWhenNoPending();
    testSecondaryClearedSectorWriteKeyChecks();
    testSecondaryClearedSectorWriteCountChecks();
    testClearedSectorBypassDefense();
    System.out.println("L016PendingAliveClearGuardTest PASS assertions=" + assertions);
  }
}
