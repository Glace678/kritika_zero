// 【模块职责】红队离线靶场回归测试：复现普通扇区 pendingAlive 提前清场与 clearedSectors 切图短路绕过，并验证 L061_PendingAliveSectorClearGuard 阻断与等价放行。
// 【上游入口与下游输出】直接调用 L061_PendingAliveSectorClearGuard 与 L016SectorClearGuard，输出命令行断言汇总。
// 【线程模型与不变量】单线程纯内存断言，零外部数据库、端口或运行时共享状态依赖，不修改任何存量代码行为。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L061_PendingAliveSectorClearGuard 或 L016SectorClearGuard 判定契约后必须运行本测试。
package org.jfzr.redteam.fuzz;

import java.util.HashSet;
import java.util.Set;
import org.jfzr.expansion.l016.L016SectorClearGuard;
import org.jfzr.expansion.l016.L016SectorClearGuard.ClearDecision;
import org.jfzr.expansion.l016.L016SectorClearGuard.RejectReason;
import org.jfzr.redteam.guards.L061_PendingAliveSectorClearGuard;

public final class L061_PendingAliveClearBypassTest {
  private static int assertions;

  private L061_PendingAliveClearBypassTest() {}

  private enum PassageOutcome {
    READY,
    LIVING_ACTORS,
    PENDING_ACTORS
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L061_PendingAliveClearBypassTest failed: " + label);
    }
  }

  /** Mirrors unwired StageSectorProgress.checkOrdinarySectorClear (L246-L263). */
  private static boolean unwiredOrdinaryClear(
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

  /** Mirrors unwired StageWaveRuntime.passage (L105-L133) cache hit vs livePassage. */
  private static PassageOutcome unwiredPassage(
      String stage,
      String sector,
      Set<String> clearedSectors,
      int livingCount,
      int pendingAliveCount) {
    if (clearedSectors.contains(L061_PendingAliveSectorClearGuard.formatSectorKey(stage, sector))) {
      return PassageOutcome.READY;
    }
    return livePassage(livingCount, pendingAliveCount);
  }

  /** Mirrors wired StageWaveRuntime.passage (L105) guarded by L061_PendingAliveSectorClearGuard. */
  private static PassageOutcome guardedPassage(
      String stage,
      String sector,
      Set<String> clearedSectors,
      int livingCount,
      int pendingAliveCount) {
    if (L061_PendingAliveSectorClearGuard.allowClearedSectorBypass(
        stage, sector, clearedSectors, pendingAliveCount)) {
      return PassageOutcome.READY;
    }
    return livePassage(livingCount, pendingAliveCount);
  }

  private static PassageOutcome livePassage(int livingCount, int pendingAliveCount) {
    if (livingCount > 0) {
      return PassageOutcome.LIVING_ACTORS;
    }
    return pendingAliveCount != 0 ? PassageOutcome.PENDING_ACTORS : PassageOutcome.READY;
  }

  private static void testUnwiredBypassReproduced() {
    Set<String> clearedSectors = new HashSet<>();
    String stage = "Stage01";
    String sector = "Sector01";
    // Sector has 1 classified hostile mob (now dead => livingCount=0) and 1 UNKNOWN mob in pendingAlive.
    boolean unwiredCleared = unwiredOrdinaryClear(false, 2, 1, 0, 0);
    check(unwiredCleared, "unwired checkOrdinarySectorClear should prematurely clear with pendingAlive=1");

    clearedSectors.add(L061_PendingAliveSectorClearGuard.formatSectorKey(stage, sector));
    PassageOutcome unwiredOutcome = unwiredPassage(stage, sector, clearedSectors, 0, 1);
    check(
        unwiredOutcome == PassageOutcome.READY,
        "unwired passage should short-circuit to READY via clearedSectors while pendingAlive=1");

    // Contrast: wired guard blocks both premature clear and passage cache short-circuit.
    ClearDecision clearDecision =
        L061_PendingAliveSectorClearGuard.evaluateOrdinaryClear(false, 2, 1, 0, 0, 1);
    check(clearDecision.isBlocked(), "L061 guard must block ordinary clear when pendingAlive=1");
    check(
        clearDecision.rejectReason() == RejectReason.PENDING_UNCLASSIFIED_ACTORS,
        "L061 guard must report PENDING_UNCLASSIFIED_ACTORS");
    PassageOutcome guardedOutcome = guardedPassage(stage, sector, clearedSectors, 0, 1);
    check(
        guardedOutcome == PassageOutcome.PENDING_ACTORS,
        "wired passage must fall through to PENDING_ACTORS even if clearedSectors already contains key");
    System.out.println("  [OK] Case 1: Unwired pendingAlive bypass reproduced and blocked by L061 guard");
  }

  private static void testBlocksPositiveAndNegativePendingAlive() {
    for (int pending : new int[] {1, 2, 10, Integer.MAX_VALUE}) {
      ClearDecision ordinary =
          L061_PendingAliveSectorClearGuard.evaluateOrdinaryClear(false, 5, 4, 0, 0, pending);
      check(
          ordinary.isBlocked() && ordinary.rejectReason() == RejectReason.PENDING_UNCLASSIFIED_ACTORS,
          "ordinary clear must block pending=" + pending);
      check(
          !L061_PendingAliveSectorClearGuard.allowOrdinaryClear(false, 5, 4, 0, 0, pending),
          "allowOrdinaryClear must return false for pending=" + pending);

      ClearDecision bypass = L061_PendingAliveSectorClearGuard.evaluateClearedSectorBypass(pending);
      check(
          bypass.isBlocked() && bypass.rejectReason() == RejectReason.PENDING_UNCLASSIFIED_ACTORS,
          "bypass decision must block pending=" + pending);
      check(
          !L061_PendingAliveSectorClearGuard.allowClearedSectorBypass(pending),
          "allowClearedSectorBypass must return false for pending=" + pending);
    }

    for (int negative : new int[] {-1, -42, Integer.MIN_VALUE}) {
      ClearDecision ordinary =
          L061_PendingAliveSectorClearGuard.evaluateOrdinaryClear(false, 5, 5, 0, 0, negative);
      check(
          ordinary.isBlocked() && ordinary.rejectReason() == RejectReason.INVALID_PENDING_ALIVE_COUNT,
          "ordinary clear must reject negative pending=" + negative);

      ClearDecision bypass = L061_PendingAliveSectorClearGuard.evaluateClearedSectorBypass(negative);
      check(
          bypass.isBlocked() && bypass.rejectReason() == RejectReason.INVALID_PENDING_ALIVE_COUNT,
          "bypass decision must reject negative pending=" + negative);
      check(
          !L061_PendingAliveSectorClearGuard.allowClearedSectorBypass(negative),
          "allowClearedSectorBypass must return false for negative pending=" + negative);
    }
    System.out.println("  [OK] Case 2: Positive and negative pendingAliveCount 100% blocked");
  }

  private static void testBoundaryAndClearedSectorsBypassCases() {
    // All-unknown sector: classifiedCount == 0 && pendingAliveCount > 0.
    ClearDecision allUnknown =
        L061_PendingAliveSectorClearGuard.evaluateOrdinaryClear(false, 3, 0, 0, 0, 3);
    check(
        allUnknown.isBlocked()
            && allUnknown.rejectReason() == RejectReason.PENDING_UNCLASSIFIED_ACTORS,
        "all-unknown sector must be rejected as PENDING_UNCLASSIFIED_ACTORS");

    // Duplicate clear (cleared == true) must be rejected regardless of pendingAliveCount.
    for (int pending : new int[] {0, 1, -1}) {
      ClearDecision dup =
          L061_PendingAliveSectorClearGuard.evaluateOrdinaryClear(true, 5, 5, 0, 0, pending);
      check(
          dup.isBlocked() && dup.rejectReason() == RejectReason.ALREADY_CLEARED,
          "cleared=true must reject with ALREADY_CLEARED for pending=" + pending);
    }

    Set<String> clearedSectors = Set.of("Stage01/Sector01", "/Sector02");
    verifyClearedSectorWriteBoundaries(clearedSectors);
    verifyClearedSectorBypassBoundaries(clearedSectors);
    System.out.println("  [OK] Case 3: All-unknown, duplicate clear, and clearedSectors boundaries verified");
  }

  private static void verifyClearedSectorWriteBoundaries(Set<String> clearedSectors) {
    ClearDecision pendingWrite =
        L061_PendingAliveSectorClearGuard.validateClearedSectorWrite(
            "Stage01", "Sector03", clearedSectors, 1, 0, 0);
    check(
        pendingWrite.isBlocked()
            && pendingWrite.rejectReason() == RejectReason.PENDING_UNCLASSIFIED_ACTORS,
        "rememberClearedSector write must block pendingAliveCount > 0");

    ClearDecision negativeWrite =
        L061_PendingAliveSectorClearGuard.validateClearedSectorWrite(
            "Stage01", "Sector03", clearedSectors, -1, 0, 0);
    check(
        negativeWrite.isBlocked()
            && negativeWrite.rejectReason() == RejectReason.INVALID_PENDING_ALIVE_COUNT,
        "rememberClearedSector write must block pendingAliveCount < 0");

    ClearDecision dupWrite =
        L061_PendingAliveSectorClearGuard.validateClearedSectorWrite(
            "Stage01", "Sector01", clearedSectors, 0, 0, 0);
    check(
        dupWrite.isBlocked() && dupWrite.rejectReason() == RejectReason.ALREADY_CLEARED,
        "duplicate clearedSectors key must be rejected");

    ClearDecision blankSector =
        L061_PendingAliveSectorClearGuard.validateClearedSectorWrite(
            "Stage01", "  ", clearedSectors, 0, 0, 0);
    check(
        blankSector.isBlocked() && blankSector.rejectReason() == RejectReason.INVALID_SECTOR_KEY,
        "blank sector must be rejected as INVALID_SECTOR_KEY");

    check(
        L061_PendingAliveSectorClearGuard.canRememberClearedSector(
            "Stage01", "Sector03", clearedSectors, 0, 0, 0),
        "valid sector with pendingAliveCount=0 must allow clearedSectors write");
  }

  private static void verifyClearedSectorBypassBoundaries(Set<String> clearedSectors) {
    check(
        !L061_PendingAliveSectorClearGuard.allowClearedSectorBypass(
            "Stage01", "Sector01", clearedSectors, 1),
        "pre-existing clearedSectors key must NOT bypass when pendingAliveCount=1");
    check(
        !L061_PendingAliveSectorClearGuard.allowClearedSectorBypass(
            "Stage01", "Sector01", clearedSectors, -1),
        "pre-existing clearedSectors key must NOT bypass when pendingAliveCount=-1");
    check(
        L061_PendingAliveSectorClearGuard.allowClearedSectorBypass(
            "Stage01", "Sector01", clearedSectors, 0),
        "pre-existing clearedSectors key must allow bypass when pendingAliveCount=0");
    check(
        !L061_PendingAliveSectorClearGuard.allowClearedSectorBypass(
            "Stage01", "Sector99", clearedSectors, 0),
        "absent clearedSectors key must not bypass");
    check(
        !L061_PendingAliveSectorClearGuard.allowClearedSectorBypass(
            "Stage01", null, clearedSectors, 0),
        "null sector must not bypass");
    check(
        !L061_PendingAliveSectorClearGuard.allowClearedSectorBypass(
            "Stage01", "Sector01", null, 0),
        "null clearedSectors set must not bypass");
  }

  private static void testNormalPathEquivalenceAndContractParity() {
    boolean[] clearedValues = {false, true};
    int[] counts = {-1, 0, 1, 3};
    int[] thresholds = {0, 1, 2};
    for (boolean cleared : clearedValues) {
      for (int known : counts) {
        verifyEquivalenceSlice(cleared, known, counts, thresholds);
      }
    }

    // Non-zero clearThreshold (e.g. ServerConfig.sectorClearRemain == 1).
    check(
        L061_PendingAliveSectorClearGuard.allowOrdinaryClear(false, 4, 4, 1, 1, 0),
        "livingCount == clearThreshold (1) must be allowed when pendingAliveCount=0");
    check(
        !L061_PendingAliveSectorClearGuard.allowOrdinaryClear(false, 4, 4, 1, 1, 1),
        "livingCount == clearThreshold (1) must still be blocked when pendingAliveCount=1");

    // Draining pendingAlive from 1 -> 0 restores normal passage and clear.
    Set<String> clearedSectors = Set.of("Stage01/Sector01");
    check(
        guardedPassage("Stage01", "Sector01", clearedSectors, 0, 0) == PassageOutcome.READY,
        "wired passage returns READY once pendingAliveCount drains to 0");
    System.out.println("  [OK] Case 4: Full equivalence when pendingAliveCount == 0 and L016 parity verified");
  }

  private static void verifyEquivalenceSlice(
      boolean cleared, int known, int[] counts, int[] thresholds) {
    for (int classified : counts) {
      for (int living : counts) {
        for (int threshold : thresholds) {
          boolean expected = unwiredOrdinaryClear(cleared, known, classified, living, threshold);
          ClearDecision l061 =
              L061_PendingAliveSectorClearGuard.evaluateOrdinaryClear(
                  cleared, known, classified, living, threshold, 0);
          ClearDecision l016 =
              L016SectorClearGuard.evaluateOrdinaryClear(
                  cleared, known, classified, living, threshold, 0);
          check(
              l061.allowed() == expected,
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
          check(l061.equals(l016), "L061 decision must match L016SectorClearGuard contract");
        }
      }
    }
  }

  public static void main(String[] args) {
    testUnwiredBypassReproduced();
    testBlocksPositiveAndNegativePendingAlive();
    testBoundaryAndClearedSectorsBypassCases();
    testNormalPathEquivalenceAndContractParity();
    System.out.println("L061_PendingAliveClearBypassTest PASS assertions=" + assertions);
  }
}
