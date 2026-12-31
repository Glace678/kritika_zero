// 【模块职责】L094 实弹靶场回归测试：复现断线后 64 地板泄漏与 playerSerial 复用触顶丢弃，并验证防线胶囊清理归零。
// 【上游入口与下游输出】独立可执行 main 与 runAll 入口（可供 ChaosNetworkPartitionDropTest 直接调用），验证 L094_BuffFloorCleanupGuard。
// 【线程模型与不变量】每次用例使用独立 BuffTickScheduler 并在 finally 恢复默认调度器，不污染全局状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 BuffTickScheduler 配额或 L094_BuffFloorCleanupGuard 后须重跑本靶场并保持 0 退出码。
package org.jfzr.loadlab;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.redteam.guards.L094_BuffFloorCleanupGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * Live-fire range for L094: BuffTickScheduler floor quota leak on disconnect and recycled
 * {@code playerSerial = 4201} quota exhaustion.
 *
 * <p>Exposes {@link #runAll()} for direct inclusion in {@code ChaosNetworkPartitionDropTest}.
 */
public final class L094_BuffFloorLeakTest {
  private static final int REUSED_PLAYER_SERIAL = 4201;
  private static final int ISOLATED_ACTOR_SERIAL = 4202;
  private static final int MAX_FLOORS_PER_OWNER = 64;
  private static final int NEW_PLAYER_FLOOR_SERIAL = 9001;
  private static int assertions;

  private L094_BuffFloorLeakTest() {}

  public static void main(String[] args) {
    runAll();
    System.out.println("PASS L094_BuffFloorLeakTest (" + assertions + " assertions)");
  }

  public static void runAll() {
    assertions = 0;
    testBaselineClearStateLeaks64FloorsAndDropsReusedSerial();
    testGuardCapsuleCleansFloorsAndAllowsReusedSerial();
    testGuardExecutesCombatReportCleanupBeforeSchedulerRemoval();
    testGuardEdgeCases();
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L094 assertion failed: " + label);
    }
  }

  private static void populateFloors(
      BuffTickScheduler scheduler, int ownerSerial, int count, long endTimeMs) {
    for (int i = 1; i <= count; i++) {
      scheduler.addFloor(
          new BuffTickScheduler.FloorEffect(
              ownerSerial,
              i,
              "floor_l094_" + ownerSerial + "_" + i,
              10.0F + i,
              0.0F,
              20.0F,
              0.0F,
              0.0F,
              1.0F,
              endTimeMs,
              true));
    }
  }

  private static boolean hasFloorSerial(
      BuffTickScheduler scheduler, int ownerSerial, int floorSerial, long nowMs) {
    for (BuffTickScheduler.FloorEffect floor : scheduler.activeFloors(nowMs)) {
      if (floor.ownerSerial() == ownerSerial && floor.floorSerial() == floorSerial) {
        return true;
      }
    }
    return false;
  }

  /**
   * Reproduces baseline probe {@code buffFloorLeak}: {@code P12CombatReports.clearState} leaves
   * 64 floors behind, causing a new player reusing {@code playerSerial = 4201} to hit the quota
   * ceiling and silently lose newly cast floor skills.
   */
  private static void testBaselineClearStateLeaks64FloorsAndDropsReusedSerial() {
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);
    P12CombatReports.bindDefaultBuffScheduler(scheduler);
    try {
      long nowMs = System.currentTimeMillis();
      long endMs = nowMs + 60_000L;

      Session oldSession = new Session("l094-old-session", null, Stage.GAME);
      oldSession.playerSerial(REUSED_PLAYER_SERIAL);
      P12CombatReports.stateOf(oldSession).floorOpCount = MAX_FLOORS_PER_OWNER;
      populateFloors(scheduler, REUSED_PLAYER_SERIAL, MAX_FLOORS_PER_OWNER, endMs);

      check(
          L094_BuffFloorCleanupGuard.countOwnedFloors(scheduler, REUSED_PLAYER_SERIAL)
              == MAX_FLOORS_PER_OWNER,
          "baseline pre-disconnect floor count must be 64");

      // Stock disconnect path only calls P12CombatReports.clearState without scheduler.removeActor.
      P12CombatReports.clearState(oldSession);

      int floorsAfterClearState =
          L094_BuffFloorCleanupGuard.countOwnedFloors(scheduler, REUSED_PLAYER_SERIAL);
      check(
          floorsAfterClearState == MAX_FLOORS_PER_OWNER,
          "baseline floorsAfterClearState must remain 64");

      // New session reuses playerSerial = 4201 and attempts to cast a floor skill.
      Session newSession = new Session("l094-reused-session", null, Stage.GAME);
      newSession.playerSerial(REUSED_PLAYER_SERIAL);
      scheduler.addFloor(
          new BuffTickScheduler.FloorEffect(
              newSession.playerSerial(),
              NEW_PLAYER_FLOOR_SERIAL,
              "floor_new_player_skill",
              5.0F,
              0.0F,
              5.0F,
              0.0F,
              0.0F,
              1.0F,
              endMs,
              true));

      boolean newPlayerFloorDroppedByStaleQuota =
          !hasFloorSerial(scheduler, REUSED_PLAYER_SERIAL, NEW_PLAYER_FLOOR_SERIAL, nowMs);
      check(
          newPlayerFloorDroppedByStaleQuota,
          "baseline newPlayerFloorDroppedByStaleQuota must be true");
      check(
          L094_BuffFloorCleanupGuard.countOwnedFloors(scheduler, REUSED_PLAYER_SERIAL)
              == MAX_FLOORS_PER_OWNER,
          "baseline stale floor count must stay saturated at 64");
    } finally {
      P12CombatReports.bindDefaultBuffScheduler(null);
      scheduler.close();
    }
  }

  /**
   * Verifies that cleaning disconnect state through {@link L094_BuffFloorCleanupGuard} drains all
   * 64 floors (plus buffs/HP) for {@code playerSerial = 4201}, preserves other actors, and lets
   * the new player reusing {@code 4201} create floor effects normally.
   */
  private static void testGuardCapsuleCleansFloorsAndAllowsReusedSerial() {
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);
    P12CombatReports.bindDefaultBuffScheduler(scheduler);
    try {
      long nowMs = System.currentTimeMillis();
      long endMs = nowMs + 60_000L;

      Session oldSession = new Session("l094-guarded-old", null, Stage.GAME);
      oldSession.playerSerial(REUSED_PLAYER_SERIAL);
      P12CombatReports.stateOf(oldSession).floorOpCount = MAX_FLOORS_PER_OWNER;

      populateFloors(scheduler, REUSED_PLAYER_SERIAL, MAX_FLOORS_PER_OWNER, endMs);
      populateFloors(scheduler, ISOLATED_ACTOR_SERIAL, 2, endMs);
      scheduler.setActorHp(REUSED_PLAYER_SERIAL, 5000.0, 10000.0);
      scheduler.applyBuff(
          REUSED_PLAYER_SERIAL,
          REUSED_PLAYER_SERIAL,
          new BuffTickScheduler.BuffSpec(
              "buff_l094_dot", "combat", 1, 3, 30_000L, 1_000L, 10.0, 0.0, Map.of(), true, false),
          nowMs);

      L094_BuffFloorCleanupGuard.CleanupReceipt receipt =
          L094_BuffFloorCleanupGuard.cleanupActorOnDisconnect(
              scheduler,
              oldSession.playerSerial(),
              () -> P12CombatReports.clearState(oldSession));

      check(receipt.combatReportsCleared(), "guard must run clearCombatReports");
      check(receipt.schedulerInvoked(), "guard must invoke scheduler.removeActor");
      check(receipt.clean(), "guard receipt must confirm 0 remaining floors");
      check(
          L094_BuffFloorCleanupGuard.countOwnedFloors(scheduler, REUSED_PLAYER_SERIAL) == 0,
          "guarded actor residual floor count must be 0");
      check(
          scheduler.activeBuffs(REUSED_PLAYER_SERIAL, nowMs).isEmpty(),
          "guarded actor buffs must be cleared");
      check(
          scheduler.actorHp(REUSED_PLAYER_SERIAL) < 0.0,
          "guarded actor HP entry must be cleared");
      check(
          L094_BuffFloorCleanupGuard.countOwnedFloors(scheduler, ISOLATED_ACTOR_SERIAL) == 2,
          "unrelated actor floors must remain intact");

      // New player reusing playerSerial = 4201 can now create a floor normally.
      Session newSession = new Session("l094-guarded-new", null, Stage.GAME);
      newSession.playerSerial(REUSED_PLAYER_SERIAL);
      scheduler.addFloor(
          new BuffTickScheduler.FloorEffect(
              newSession.playerSerial(),
              NEW_PLAYER_FLOOR_SERIAL,
              "floor_new_player_skill",
              5.0F,
              0.0F,
              5.0F,
              0.0F,
              0.0F,
              1.0F,
              endMs,
              true));

      check(
          hasFloorSerial(scheduler, REUSED_PLAYER_SERIAL, NEW_PLAYER_FLOOR_SERIAL, nowMs),
          "new player reusing playerSerial 4201 must create floor successfully");
      check(
          L094_BuffFloorCleanupGuard.countOwnedFloors(scheduler, REUSED_PLAYER_SERIAL) == 1,
          "reused serial floor count must be 1 after new floor cast");
    } finally {
      P12CombatReports.bindDefaultBuffScheduler(null);
      scheduler.close();
    }
  }

  private static void testGuardExecutesCombatReportCleanupBeforeSchedulerRemoval() {
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);
    try {
      long endMs = System.currentTimeMillis() + 60_000L;
      populateFloors(scheduler, REUSED_PLAYER_SERIAL, 4, endMs);

      List<Integer> observedFloorsDuringReportClear = new ArrayList<>();
      L094_BuffFloorCleanupGuard.CleanupReceipt receipt =
          L094_BuffFloorCleanupGuard.cleanupActorOnDisconnect(
              scheduler,
              REUSED_PLAYER_SERIAL,
              () ->
                  observedFloorsDuringReportClear.add(
                      L094_BuffFloorCleanupGuard.countOwnedFloors(scheduler, REUSED_PLAYER_SERIAL)));

      check(
          observedFloorsDuringReportClear.size() == 1
              && observedFloorsDuringReportClear.getFirst() == 4,
          "clearCombatReports must execute before scheduler.removeActor");
      check(receipt.remainingFloorsAfterCleanup() == 0, "floors must be 0 after cleanup");
    } finally {
      scheduler.close();
    }
  }

  private static void testGuardEdgeCases() {
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);
    try {
      long endMs = System.currentTimeMillis() + 60_000L;
      populateFloors(scheduler, ISOLATED_ACTOR_SERIAL, 3, endMs);

      // Edge case 1: actorSerial <= 0 (disconnected before character selection).
      int[] reportCalls = {0};
      L094_BuffFloorCleanupGuard.CleanupReceipt zeroReceipt =
          L094_BuffFloorCleanupGuard.cleanupActorOnDisconnect(
              scheduler, 0, () -> reportCalls[0]++);
      L094_BuffFloorCleanupGuard.CleanupReceipt negativeReceipt =
          L094_BuffFloorCleanupGuard.cleanupActorOnDisconnect(
              scheduler, -7, () -> reportCalls[0]++);
      check(reportCalls[0] == 2, "clearCombatReports must still run when actorSerial <= 0");
      check(!zeroReceipt.schedulerInvoked() && zeroReceipt.clean(), "serial=0 degrades safely");
      check(
          !negativeReceipt.schedulerInvoked() && negativeReceipt.clean(),
          "serial<0 degrades safely");
      check(
          L094_BuffFloorCleanupGuard.countOwnedFloors(scheduler, ISOLATED_ACTOR_SERIAL) == 3,
          "invalid serial cleanup must not affect existing actors");

      // Edge case 2: duplicate cleanup of same actorSerial is idempotent.
      populateFloors(scheduler, REUSED_PLAYER_SERIAL, 5, endMs);
      L094_BuffFloorCleanupGuard.CleanupReceipt first =
          L094_BuffFloorCleanupGuard.cleanupActorOnDisconnect(
              scheduler, REUSED_PLAYER_SERIAL, null);
      L094_BuffFloorCleanupGuard.CleanupReceipt second =
          L094_BuffFloorCleanupGuard.cleanupActorOnDisconnect(
              scheduler, REUSED_PLAYER_SERIAL, null);
      check(first.schedulerInvoked() && first.clean(), "first cleanup succeeds");
      check(second.schedulerInvoked() && second.clean(), "duplicate cleanup is idempotent");
      check(!first.combatReportsCleared(), "null clearCombatReports degrades safely");

      // Edge case 3: null scheduler degrades safely while still clearing combat reports.
      L094_BuffFloorCleanupGuard.CleanupReceipt nullSchedulerReceipt =
          L094_BuffFloorCleanupGuard.cleanupActorOnDisconnect(
              null, REUSED_PLAYER_SERIAL, () -> reportCalls[0]++);
      check(reportCalls[0] == 3, "clearCombatReports runs even when scheduler is null");
      check(
          !nullSchedulerReceipt.schedulerInvoked() && nullSchedulerReceipt.clean(),
          "null scheduler degrades safely");
    } finally {
      scheduler.close();
    }
  }
}
