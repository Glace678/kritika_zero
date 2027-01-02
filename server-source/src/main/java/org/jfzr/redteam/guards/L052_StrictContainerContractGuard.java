/* 【模块职责】提供与生产 FrameCodec 完整 6 字节内层帧头契约 100% 一致的严格容器解包与切片校验守卫（L052）。
 * 【上游入口与下游输出】供红队验证与统一接线审查调用；直接委托 FrameCodec.validate 与 FrameCodec.unwrapContainer，输出 Verdict 或内层 Packet。
 * 【线程模型与不变量】无状态纯静态工具类，线程安全；不修改输入数组，不接受调用方任意魔数偏移，确保零契约漂移。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 server-source/build.py 与 L052_StrictContainerContractGuardTest，保持与 FrameCodec 零漂移。
 */

package org.jfzr.redteam.guards;

import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;

/**
 * Strict L052 container contract guard that delegates directly to {@link FrameCodec} so the 6-byte
 * inner {@code 0x55E0} header contract (including inner {@code totalLength} exact match at offset
 * {@value FrameCodec#HEADER_LEN}) never drifts from production.
 */
public final class L052_StrictContainerContractGuard {
  public static final int INNER_HEADER_BYTES = FrameCodec.HEADER_LEN;
  public static final int MIN_CONTAINER_BYTES = FrameCodec.HEADER_LEN + INNER_HEADER_BYTES;

  private L052_StrictContainerContractGuard() {}

  /**
   * Validates a frame header slice starting at offset 0 by delegating to {@link
   * FrameCodec#validate(byte[], int, int)}.
   */
  public static FrameCodec.Verdict validateSliceSafe(byte[] frame, int available) {
    return FrameCodec.validate(frame, 0, available);
  }

  /**
   * Validates a frame header slice at {@code [offset, offset + available)} by delegating directly
   * to {@link FrameCodec#validate(byte[], int, int)}.
   */
  public static FrameCodec.Verdict validateSliceSafe(byte[] frame, int offset, int available) {
    return FrameCodec.validate(frame, offset, available);
  }

  /**
   * Strictly unwraps a {@code 0x73DE} container frame carrying a complete 6-byte {@code 0x55E0}
   * inner frame at {@link FrameCodec#HEADER_LEN} (offset 6).
   *
   * <p>Returns {@code null} safely for {@code null}, truncated ({@code < 12} bytes), heartbeat,
   * non-container, or contract-violating frames.
   */
  public static Packet unwrapContainerStrict(byte[] frame) {
    if (frame == null || frame.length < MIN_CONTAINER_BYTES) {
      return null;
    }
    return FrameCodec.unwrapContainer(frame);
  }
}
