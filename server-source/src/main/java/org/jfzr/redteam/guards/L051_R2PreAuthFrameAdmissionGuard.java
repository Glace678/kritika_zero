// 【模块职责】提供预认证帧头声明长度快速准入判定与未认证粘包单次读分片调度纯函数防线胶囊。
// 【上游入口与下游输出】供 L051_R2PreAuthAdmissionFuzzTest 及次日 ConnectionHandler.pump/allowDispatch 单行接线调用，输出 ALLOW/DEFER_PUMP/REJECT_CLOSE。
// 【线程模型与不变量】无共享可变状态、纯函数线程安全；不放宽 PRE_AUTH_MAX_ACC_BYTES=4096、16 KiB/s 未认证字节速率及 10s 预认证超时底线。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改判定规则后编译并运行 org.jfzr.redteam.fuzz.L051_R2PreAuthAdmissionFuzzTest，确保零修改存量文件。
package org.jfzr.redteam.guards;

import org.jfzr.net.ConnectionHandler;
import org.jfzr.net.InboundRateLimiter;
import org.jfzr.protocol.FrameCodec;

public final class L051_R2PreAuthFrameAdmissionGuard {
  public static final int PRE_AUTH_MAX_ACC_BYTES = ConnectionHandler.PRE_AUTH_MAX_ACC_BYTES;

  public enum Decision {
    ALLOW,
    DEFER_PUMP,
    REJECT_CLOSE
  }

  private L051_R2PreAuthFrameAdmissionGuard() {}

  /**
   * 校验 6 字节帧头声明总长度是否超过当前有效累计缓冲上限。
   *
   * <p>当 {@code preAuth} 为真时，强制收紧上限不超过 {@link ConnectionHandler#PRE_AUTH_MAX_ACC_BYTES}（4096B），
   * 阻断仅发送 6 字节即声明超大长度（如 65535B）的不可达半包占槽攻击。
   */
  public static Decision checkDeclaredLength(
      int declaredLength, int effectiveMaxAccBytes, boolean preAuth) {
    if (declaredLength < FrameCodec.HEADER_LEN
        || declaredLength > FrameCodec.MAX_FRAME_U16
        || effectiveMaxAccBytes < FrameCodec.HEADER_LEN) {
      return Decision.REJECT_CLOSE;
    }
    int effectiveCap = effectiveMaxAccBytes;
    if (preAuth) {
      effectiveCap = Math.min(effectiveMaxAccBytes, PRE_AUTH_MAX_ACC_BYTES);
    }
    if (declaredLength > effectiveCap) {
      return Decision.REJECT_CLOSE;
    }
    return Decision.ALLOW;
  }

  /**
   * 供 {@code ConnectionHandler.pump()} 在 {@code INCOMPLETE} 判定分支单行接线的便捷入口。
   */
  public static Decision checkIncompleteVerdict(
      FrameCodec.Verdict verdict, int effectiveMaxAccBytes, boolean preAuth) {
    if (verdict == null) {
      return Decision.REJECT_CLOSE;
    }
    if (verdict.reject() == FrameCodec.Reject.NEED_MORE) {
      return Decision.ALLOW;
    }
    if (verdict.fatal() || verdict.header() == null) {
      return Decision.REJECT_CLOSE;
    }
    return checkDeclaredLength(verdict.header().totalLength(), effectiveMaxAccBytes, preAuth);
  }

  /**
   * 校验未认证阶段单次读派发预算：达到 {@code perReadLimit} 时，若 1s 窗口与 100ms 突发预算仍有余量，
   * 返回 {@link Decision#DEFER_PUMP} 交由事件循环延迟继续泵送；预算耗尽或参数非法则立即 {@link Decision#REJECT_CLOSE}。
   */
  public static Decision checkUnauthPerReadBudget(
      int dispatchedInPump,
      int perReadLimit,
      int remainingWindowBudget,
      int remainingBurstBudget) {
    if (dispatchedInPump < 0 || perReadLimit <= 0) {
      return Decision.REJECT_CLOSE;
    }
    if (remainingWindowBudget <= 0 || remainingBurstBudget <= 0) {
      return Decision.REJECT_CLOSE;
    }
    if (dispatchedInPump >= perReadLimit) {
      return Decision.DEFER_PUMP;
    }
    return Decision.ALLOW;
  }

  /**
   * 供 {@code ConnectionHandler.allowDispatch()} 读取 {@link InboundRateLimiter} 剩余预算并单行接线的便捷入口。
   */
  public static Decision checkUnauthPerReadBudget(
      int dispatchedInPump, int perReadLimit, InboundRateLimiter rateLimiter) {
    if (rateLimiter == null) {
      return Decision.REJECT_CLOSE;
    }
    int remainingWindow = rateLimiter.maxFramesPerSec() - rateLimiter.windowFrames();
    int remainingBurst = rateLimiter.maxBurstFramesPer100Ms() - rateLimiter.subWindowFrames();
    return checkUnauthPerReadBudget(dispatchedInPump, perReadLimit, remainingWindow, remainingBurst);
  }
}
