// 【模块职责】提供 0xA6B8 非 EX 命中批次的幂等单点充能守卫，消除内层 StageProjectileContact 与外层 CombatHandler 的双倍充能。
// 【上游入口与下游输出】由 CombatHandler.onHitReport 开启批次并查询外层差额，由 StageProjectileContact.finishProjectileContact 登记内层已充能次数。
// 【线程模型与不变量】基于 ThreadLocal 栈维护当前线程批次帧并支持嵌套；characterId<=0 或 hits<=0 零开销短路，退出作用域必然清理且不跨请求串扰。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改抵扣或栈清理逻辑后，运行 L058_GaugeSingleChargeTest 验证单段、多段、混合包及异常清理。

package org.jfzr.redteam.guards;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * L058 批次幂等单点充能守卫胶囊：确保单次非 EX 命中仅充能一次，同时保留未走内层记账路径的外层差额兜底能力。
 */
public final class L058_GaugeSingleChargeGuard {
  private static final ThreadLocal<Deque<BatchFrame>> BATCH_STACK = new ThreadLocal<>();

  private L058_GaugeSingleChargeGuard() {}

  /**
   * 为指定角色开启一个单点充能批次作用域；支持同线程嵌套调用，退出 try-with-resources 时自动弹出并清理。
   */
  public static BatchScope openBatch(long characterId) {
    if (characterId <= 0L) {
      return BatchScope.NOOP;
    }
    Deque<BatchFrame> stack = BATCH_STACK.get();
    if (stack == null) {
      stack = new ArrayDeque<>(4);
      BATCH_STACK.set(stack);
    }
    BatchFrame frame = new BatchFrame(characterId);
    stack.addFirst(frame);
    return new BatchScope(frame);
  }

  /**
   * 在内层（StageProjectileContact.finishProjectileContact）完成非 EX 命中充能后登记已充能次数。
   * 若当前线程无活跃批次作用域或入参非正，则静默返回无副作用。
   */
  public static void recordInnerCharge(long characterId, int hits) {
    if (characterId <= 0L || hits <= 0) {
      return;
    }
    BatchFrame frame = findInnermostFrame(characterId);
    if (frame == null) {
      return;
    }
    frame.innerCharged = addSaturating(frame.innerCharged, hits);
  }

  /**
   * 计算外层（CombatHandler.onHitReport）尚需补记的非 EX 命中差额，并抵扣内层已记账次数。
   * 当内层已记账次数覆盖全部观测命中时返回 0；若存在未触发内层记账的命中则仅返回差额。
   */
  public static int remainingOuterHits(long characterId, int observedNonExHits) {
    if (characterId <= 0L || observedNonExHits <= 0) {
      return 0;
    }
    BatchFrame frame = findInnermostFrame(characterId);
    if (frame == null) {
      return observedNonExHits;
    }
    int deducted = Math.min(observedNonExHits, frame.innerCharged);
    frame.innerCharged -= deducted;
    return observedNonExHits - deducted;
  }

  /**
   * 返回当前线程活跃批次栈深度，用于测试与诊断确认 ThreadLocal 已彻底清理。
   */
  public static int activeDepth() {
    Deque<BatchFrame> stack = BATCH_STACK.get();
    return stack == null ? 0 : stack.size();
  }

  private static BatchFrame findInnermostFrame(long characterId) {
    Deque<BatchFrame> stack = BATCH_STACK.get();
    if (stack == null || stack.isEmpty()) {
      return null;
    }
    for (BatchFrame frame : stack) {
      if (frame.characterId == characterId) {
        return frame;
      }
    }
    return null;
  }

  private static void closeFrame(BatchFrame frame) {
    Deque<BatchFrame> stack = BATCH_STACK.get();
    if (stack == null || stack.isEmpty()) {
      BATCH_STACK.remove();
      return;
    }
    if (stack.peekFirst() == frame) {
      stack.removeFirst();
    } else {
      stack.removeFirstOccurrence(frame);
    }
    if (stack.isEmpty()) {
      BATCH_STACK.remove();
    }
  }

  private static int addSaturating(int base, int delta) {
    int remaining = Integer.MAX_VALUE - base;
    if (delta >= remaining) {
      return Integer.MAX_VALUE;
    }
    return base + delta;
  }

  private static final class BatchFrame {
    final long characterId;
    int innerCharged;

    BatchFrame(long characterId) {
      this.characterId = characterId;
    }
  }

  /**
   * 单次命中批次作用域句柄，实现 AutoCloseable 且 close() 幂等、不抛出受检异常。
   */
  public static final class BatchScope implements AutoCloseable {
    static final BatchScope NOOP = new BatchScope(null);

    private final BatchFrame frame;
    private boolean closed;

    private BatchScope(BatchFrame frame) {
      this.frame = frame;
    }

    @Override
    public void close() {
      if (closed || frame == null) {
        return;
      }
      closed = true;
      closeFrame(frame);
    }
  }
}
