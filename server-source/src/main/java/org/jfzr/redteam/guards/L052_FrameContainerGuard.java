/* 【模块职责】提供严格帧切片边界校验与抗走私 0x73DE 容器解包守卫（L052）。
 * 【上游入口与下游输出】供入站帧解析器与红队验证入口调用；委托 FrameCodec.validate，输出安全 Verdict 或严格解包后的内层 Packet。
 * 【线程模型与不变量】无状态纯静态工具类，线程安全；绝不修改输入数组，绝不在线性负载区扫描 0xE0 0x55 魔数。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 server-source/build.py 与 L052_FrameContainerGuardTest，禁止触碰 FrameCodec/ConnectionHandler。
 */

package org.jfzr.redteam.guards;

import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;

public final class L052_FrameContainerGuard {
  private static final int CONTAINER_MAGIC_LO = 0xE0;
  private static final int CONTAINER_MAGIC_HI = 0x55;
  private static final int INNER_HEADER_BYTES = 4;
  private static final int MIN_CONTAINER_BYTES = FrameCodec.HEADER_LEN + INNER_HEADER_BYTES;
  private static final int MAX_INNER_BODY_BYTES = FrameCodec.MAX_FRAME_U16 - FrameCodec.HEADER_LEN;

  private L052_FrameContainerGuard() {}

  public static FrameCodec.Verdict validateSliceSafe(byte[] frame, int offset, int available) {
    if (frame == null) {
      throw new IllegalArgumentException("frame must not be null");
    }
    if (offset < 0 || available < 0 || offset > frame.length || available > frame.length - offset) {
      throw new IllegalArgumentException(
          "Invalid frame slice: offset="
              + offset
              + ", available="
              + available
              + ", length="
              + frame.length);
    }
    return FrameCodec.validate(frame, offset, available);
  }

  public static Packet unwrapContainerStrict(byte[] frame, int expectedMagicOffset) {
    if (frame == null || frame.length < MIN_CONTAINER_BYTES) {
      return null;
    }
    int totalLength = FrameCodec.peekTotalLength(frame);
    if (totalLength != frame.length) {
      return null;
    }
    if (FrameCodec.peekStreamHash(frame) != FrameCodec.HASH_COMPRESSED
        || FrameCodec.isHeartbeat(frame)) {
      return null;
    }
    if (expectedMagicOffset < FrameCodec.HEADER_LEN
        || expectedMagicOffset > frame.length - INNER_HEADER_BYTES) {
      return null;
    }
    int magicLo = frame[expectedMagicOffset] & 0xFF;
    int magicHi = frame[expectedMagicOffset + 1] & 0xFF;
    if (magicLo != CONTAINER_MAGIC_LO || magicHi != CONTAINER_MAGIC_HI) {
      return null;
    }
    int innerBodyLen = frame.length - expectedMagicOffset - INNER_HEADER_BYTES;
    if (innerBodyLen < 0 || innerBodyLen > MAX_INNER_BODY_BYTES) {
      return null;
    }
    int innerOpcode =
        (frame[expectedMagicOffset + 2] & 0xFF) | ((frame[expectedMagicOffset + 3] & 0xFF) << 8);
    byte[] innerBody = new byte[innerBodyLen];
    System.arraycopy(frame, expectedMagicOffset + INNER_HEADER_BYTES, innerBody, 0, innerBodyLen);
    return new Packet(innerOpcode, innerBody);
  }
}
