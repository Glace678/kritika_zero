/* 【模块职责】为 0x73DE 容器帧提供结构化偏移、内层长度与内外层 Opcode 白名单防线，阻断全文扫描走私。
 * 【上游入口与下游输出】供 ConnectionHandler.dispatchDecoded 接线替代 FrameCodec.unwrapContainer，输出经白名单核验的内层 Packet 或 null。
 * 【线程模型与不变量】无状态纯函数，线程安全；仅检查固定结构化偏移且 fail-closed，心跳帧与非 0x73DE 帧一律返回 null。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整结构化偏移或白名单校验后，运行 build.py 与 CryptoFrameFuzzTest 验证走私拦截率 100%。
 */

package org.jfzr.redteam.guards;

import java.util.function.IntPredicate;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeRegistry;
import org.jfzr.protocol.Packet;

public final class L051_ContainerUnwrapGuard {
  public static final int MIN_CONTAINER_FRAME_LEN = 12;
  private static final int INNER_MAGIC_LO = 0xE0;
  private static final int INNER_MAGIC_HI = 0x55;
  private static final int[] STRUCTURED_MAGIC_OFFSETS = {8, 10, 12};

  private L051_ContainerUnwrapGuard() {}

  /**
   * Unwraps a 0x73DE container frame only if the inner 0x55E0 frame sits at a structured offset,
   * its preceding 2-byte little-endian length matches the exact remaining bytes, and its opcode is
   * both registered and allowed by {@code allowedInnerOpcodes}.
   */
  public static Packet safeUnwrap(
      byte[] frameBytes, OpcodeRegistry opcodes, IntPredicate allowedInnerOpcodes) {
    return safeUnwrap(frameBytes, opcodes, null, allowedInnerOpcodes);
  }

  /**
   * Extended overload enforcing both outer container opcode and inner packet opcode allowlists.
   */
  public static Packet safeUnwrap(
      byte[] frameBytes,
      OpcodeRegistry opcodes,
      IntPredicate allowedOuterOpcodes,
      IntPredicate allowedInnerOpcodes) {
    if (!isValidOuterContainer(frameBytes, opcodes, allowedOuterOpcodes, allowedInnerOpcodes)) {
      return null;
    }

    for (int offset : STRUCTURED_MAGIC_OFFSETS) {
      if (offset + 4 > frameBytes.length) {
        break;
      }
      if (!matchesStructuredInnerHeader(frameBytes, offset)) {
        continue;
      }
      return extractVerifiedInnerPacket(frameBytes, offset, opcodes, allowedInnerOpcodes);
    }
    return null;
  }

  private static boolean isValidOuterContainer(
      byte[] frameBytes,
      OpcodeRegistry opcodes,
      IntPredicate allowedOuterOpcodes,
      IntPredicate allowedInnerOpcodes) {
    if (frameBytes == null || frameBytes.length < MIN_CONTAINER_FRAME_LEN) {
      return false;
    }
    if (opcodes == null || allowedInnerOpcodes == null) {
      return false;
    }
    if (FrameCodec.peekTotalLength(frameBytes) != frameBytes.length) {
      return false;
    }
    if (FrameCodec.peekStreamHash(frameBytes) != FrameCodec.HASH_COMPRESSED) {
      return false;
    }
    if (FrameCodec.isHeartbeat(frameBytes)) {
      return false;
    }
    if (allowedOuterOpcodes != null && !allowedOuterOpcodes.test(FrameCodec.peekOpcode(frameBytes))) {
      return false;
    }
    return true;
  }

  private static boolean matchesStructuredInnerHeader(byte[] frameBytes, int offset) {
    if (offset - 2 < FrameCodec.HEADER_LEN) {
      return false;
    }
    if ((frameBytes[offset] & 0xFF) != INNER_MAGIC_LO
        || (frameBytes[offset + 1] & 0xFF) != INNER_MAGIC_HI) {
      return false;
    }
    int innerTotalLen = readU16Le(frameBytes, offset - 2);
    int expectedInnerLen = frameBytes.length - (offset - 2);
    return innerTotalLen >= FrameCodec.MIN_FRAME && innerTotalLen == expectedInnerLen;
  }

  private static Packet extractVerifiedInnerPacket(
      byte[] frameBytes, int offset, OpcodeRegistry opcodes, IntPredicate allowedInnerOpcodes) {
    int innerOpcode = readU16Le(frameBytes, offset + 2);
    if (!opcodes.contains(innerOpcode) || !allowedInnerOpcodes.test(innerOpcode)) {
      return null;
    }
    int innerBodyLen = frameBytes.length - offset - 4;
    byte[] innerBody = new byte[innerBodyLen];
    if (innerBodyLen > 0) {
      System.arraycopy(frameBytes, offset + 4, innerBody, 0, innerBodyLen);
    }
    return new Packet(innerOpcode, innerBody);
  }

  private static int readU16Le(byte[] data, int pos) {
    return (data[pos] & 0xFF) | ((data[pos + 1] & 0xFF) << 8);
  }
}
