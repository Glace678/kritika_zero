// 【模块职责】提供角色断线时的战斗报告与 BuffTickScheduler 地板条目防泄漏清理防线胶囊。
// 【上游入口与下游输出】供 P12CombatReports.clearState 或 SessionGatewayRouter.detachCharacterRuntime 接线调用，输出清理回执。
// 【线程模型与不变量】无状态纯静态入口，依赖 BuffTickScheduler 内部同步；幂等且对空调度器或未选角 serial 安全降级。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改清理顺序、空值降级或残留校验后须重跑 org.jfzr.loadlab.L094_BuffFloorLeakTest。
package org.jfzr.redteam.guards;

import java.util.List;
import org.jfzr.combat.BuffTickScheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * L094 disconnect cleanup guard capsule for {@link BuffTickScheduler}.
 *
 * <p>Ensures combat report state is cleared before removing the actor from {@link BuffTickScheduler}
 * so recycled {@code playerSerial} values never inherit stale floor quotas.
 */
public final class L094_BuffFloorCleanupGuard {
  private static final Logger log = LoggerFactory.getLogger(L094_BuffFloorCleanupGuard.class);

  private L094_BuffFloorCleanupGuard() {}

  /** Structured receipt returned after disconnect cleanup and residual floor verification. */
  public record CleanupReceipt(
      int actorSerial,
      boolean combatReportsCleared,
      boolean schedulerInvoked,
      int remainingFloorsAfterCleanup) {
    public boolean clean() {
      return remainingFloorsAfterCleanup == 0;
    }
  }

  /**
   * Executes disconnect cleanup in strict order: clear combat reports first, then remove the actor
   * from {@link BuffTickScheduler}, and finally verify that zero floor entries remain for the actor.
   *
   * <p>Degrades safely without throwing when {@code scheduler == null} or {@code actorSerial <= 0},
   * and is idempotent when invoked multiple times for the same {@code actorSerial}.
   */
  public static CleanupReceipt cleanupActorOnDisconnect(
      BuffTickScheduler scheduler, int actorSerial, Runnable clearCombatReports) {
    boolean reportsCleared = false;
    boolean schedulerInvoked = false;
    try {
      if (clearCombatReports != null) {
        clearCombatReports.run();
        reportsCleared = true;
      }
    } finally {
      schedulerInvoked = removeActorSafely(scheduler, actorSerial);
    }

    int remaining = countOwnedFloors(scheduler, actorSerial);
    if (remaining != 0) {
      throw new IllegalStateException(
          "Expected 0 residual floors for actor " + actorSerial + " after cleanup, found " + remaining);
    }
    return new CleanupReceipt(actorSerial, reportsCleared, schedulerInvoked, remaining);
  }

  /**
   * Counts all non-expired floor entries currently owned by {@code actorSerial} without advancing
   * wall-clock pruning against synthetic timestamps.
   */
  public static int countOwnedFloors(BuffTickScheduler scheduler, int actorSerial) {
    if (scheduler == null || actorSerial <= 0) {
      return 0;
    }
    List<BuffTickScheduler.FloorEffect> floors = scheduler.activeFloors(0L);
    int owned = 0;
    for (BuffTickScheduler.FloorEffect floor : floors) {
      if (floor.ownerSerial() == actorSerial) {
        owned++;
      }
    }
    return owned;
  }

  private static boolean removeActorSafely(BuffTickScheduler scheduler, int actorSerial) {
    if (scheduler == null) {
      log.debug("[L094] Skip BuffTickScheduler.removeActor: scheduler is null (actorSerial={})", actorSerial);
      return false;
    }
    if (actorSerial <= 0) {
      log.debug("[L094] Skip BuffTickScheduler.removeActor: un-selected actorSerial={}", actorSerial);
      return false;
    }
    scheduler.removeActor(actorSerial);
    return true;
  }
}
