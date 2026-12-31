// 【模块职责】基于已提交 SlotMove 快照生成背包移动回包计划，并在重推背包失败时快速失败回调。
// 【上游入口与下游输出】FeatureInventoryMoves.publishInventoryMoveResults 传入已提交快照与发包回调，输出确定性回包或失败通知。
// 【线程模型与不变量】纯函数与无状态调度；严禁事务外二次查库，重推背包抛出 RuntimeException 时绝不继续发送成功 MOVE_RESULT。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整回包计划或失败路径后，运行 build.py 及 L079_InventoryMoveSyncGuardTest 验证。
package org.jfzr.redteam.guards;

import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import org.jfzr.feature.FeatureDb;

public final class L079_InventoryMoveSyncGuard {
  private static final int DUAL_SWAP_RESULT_COUNT = 2;

  private L079_InventoryMoveSyncGuard() {}

  public record MovePublishPlan(
      boolean shouldPushInventory, boolean sendMoveResult, int swapResultCount) {
    public MovePublishPlan {
      if (swapResultCount < 0) {
        throw new IllegalArgumentException("swapResultCount must be non-negative");
      }
    }
  }

  public static MovePublishPlan planFromCommittedSwap(
      FeatureDb.SlotMove slotMove, boolean pushTableEnabled, boolean sendResultEnabled) {
    Objects.requireNonNull(slotMove, "slotMove");
    boolean dualSlotSwap = slotMove.beforeSource() != null && slotMove.beforeTarget() != null;
    int swapResultCount = 0;
    if (sendResultEnabled && dualSlotSwap) {
      swapResultCount = DUAL_SWAP_RESULT_COUNT;
    }
    return new MovePublishPlan(pushTableEnabled, sendResultEnabled, swapResultCount);
  }

  public static boolean publishOrFailFast(
      Runnable pushInventoryAction,
      Runnable sendMoveResultAction,
      IntConsumer sendSwapResultsAction,
      Consumer<RuntimeException> onPushFailure,
      MovePublishPlan plan) {
    Objects.requireNonNull(pushInventoryAction, "pushInventoryAction");
    Objects.requireNonNull(sendMoveResultAction, "sendMoveResultAction");
    Objects.requireNonNull(sendSwapResultsAction, "sendSwapResultsAction");
    Objects.requireNonNull(onPushFailure, "onPushFailure");
    Objects.requireNonNull(plan, "plan");

    if (plan.shouldPushInventory()) {
      try {
        pushInventoryAction.run();
      } catch (RuntimeException failure) {
        onPushFailure.accept(failure);
        return false;
      }
    }

    if (plan.sendMoveResult()) {
      sendMoveResultAction.run();
    }

    if (plan.swapResultCount() > 0) {
      sendSwapResultsAction.accept(plan.swapResultCount());
    }

    return true;
  }
}
