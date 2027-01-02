/* 【模块职责】验证 L052_StrictContainerContractGuard 与生产 FrameCodec 完整 6 字节内层帧契约 100% 一致。
 * 【上游入口与下游输出】独立无资产单测入口；构造合法容器与各类畸形/走私/越界帧，逐项断言守卫与 FrameCodec 行为完全一致。
 * 【线程模型与不变量】纯内存单线程测试；所有畸形输入均须返回 null 或受控抛出 IllegalArgumentException（0 AIOOBE）。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 L052_StrictContainerContractGuard 后同步运行 server-source/build.py 与本单测。
 */

package org.jfzr.redteam.fuzz;

import java.util.Arrays;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L052_StrictContainerContractGuard;

public final class L052_StrictContainerContractGuardTest {
  private static final int OUTER_OPCODE = 0x0101;
  private static final int INNER_OPCODE = 0x1234;
  private static final int SMUGGLED_OPCODE = 0x5678;

  private L052_StrictContainerContractGuardTest() {}

  public static void main(String[] args) {
    byte[] warmup = buildValidContainer(OUTER_OPCODE, INNER_OPCODE, new byte[] {1, 2});
    L052_StrictContainerContractGuard.unwrapContainerStrict(warmup);
    L052_StrictContainerContractGuard.validateSliceSafe(warmup, 0, warmup.length);

    long startNs = System.nanoTime();
    verifyValidContainerRoundTrip();
    verifyTamperedInnerTotalLengthRejected();
    verifyMissingInnerLengthPrefixRejected();
    verifyDecoyMagicSmugglingAndBadInnerStreamRejected();
    verifyHeartbeatNonContainerAndShortInputs();
    verifySliceBoundsParity();

    long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
    assertTrue(elapsedMs < 200L, "elapsedMs must be < 200ms, actual=" + elapsedMs);
    System.out.println(
        "L052_StrictContainerContractGuardTest PASS: 100% parity with FrameCodec, "
            + "TAMPERED_INNER_LEN=null, NO_INNER_LEN_PREFIX=null, valid round-trip lossless, "
            + "elapsedMs="
            + elapsedMs);
  }

  private static void verifyValidContainerRoundTrip() {
    byte[] payload = new byte[] {0x01, 0x02, 0x03, 0x04};
    byte[] validContainer = buildValidContainer(OUTER_OPCODE, INNER_OPCODE, payload);
    assertEquals(16, validContainer.length, "standard container length");

    Packet codecPacket = FrameCodec.unwrapContainer(validContainer);
    Packet guardPacket = L052_StrictContainerContractGuard.unwrapContainerStrict(validContainer);
    assertSamePacket("valid non-empty container", codecPacket, guardPacket);
    assertTrue(guardPacket != null, "valid container must unwrap");
    assertEquals(INNER_OPCODE, guardPacket.opcode(), "unwrapped inner opcode");
    assertTrue(Arrays.equals(payload, guardPacket.body()), "unwrapped inner body must match");

    // Empty inner payload: frame.length == 12 (6B outer header + 6B inner header)
    byte[] emptyPayloadContainer = buildValidContainer(OUTER_OPCODE, 0x7777, new byte[0]);
    assertEquals(12, emptyPayloadContainer.length, "empty inner payload container length");
    Packet codecEmpty = FrameCodec.unwrapContainer(emptyPayloadContainer);
    Packet guardEmpty =
        L052_StrictContainerContractGuard.unwrapContainerStrict(emptyPayloadContainer);
    assertSamePacket("valid empty-body container", codecEmpty, guardEmpty);
    assertTrue(guardEmpty != null, "empty inner payload container must unwrap");
    assertEquals(0x7777, guardEmpty.opcode(), "empty inner opcode");
    assertEquals(0, guardEmpty.bodyLength(), "empty inner bodyLength must be 0");
  }

  private static void verifyTamperedInnerTotalLengthRejected() {
    byte[] base = buildValidContainer(OUTER_OPCODE, INNER_OPCODE, new byte[] {0x0A, 0x0B, 0x0C, 0x0D});

    // Over-declared inner totalLength: 999 != 10
    byte[] tamperedLarge = Arrays.copyOf(base, base.length);
    writeU16LE(tamperedLarge, FrameCodec.HEADER_LEN, 999);
    assertBothReject("TAMPERED_INNER_LEN(999!=10)", tamperedLarge);

    // Under-declared inner totalLength: 6 != 10 (trailing bytes smuggling)
    byte[] tamperedSmall = Arrays.copyOf(base, base.length);
    writeU16LE(tamperedSmall, FrameCodec.HEADER_LEN, 6);
    assertBothReject("TAMPERED_INNER_LEN(6!=10)", tamperedSmall);

    // Below minimum header length: 4 < 6
    byte[] tamperedTooSmall = Arrays.copyOf(base, base.length);
    writeU16LE(tamperedTooSmall, FrameCodec.HEADER_LEN, 4);
    assertBothReject("TAMPERED_INNER_LEN(4<6)", tamperedTooSmall);
  }

  private static void verifyMissingInnerLengthPrefixRejected() {
    // Legacy 4-byte inner header layout: magic 0xE0 0x55 shifted directly to offset 6
    byte[] outerBody = new byte[8];
    outerBody[0] = (byte) 0xE0;
    outerBody[1] = 0x55;
    outerBody[2] = (byte) (INNER_OPCODE & 0xFF);
    outerBody[3] = (byte) (INNER_OPCODE >>> 8);
    outerBody[4] = 0x11;
    outerBody[5] = 0x22;
    outerBody[6] = 0x33;
    outerBody[7] = 0x44;
    byte[] noLenPrefixFrame =
        FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, OUTER_OPCODE, outerBody);
    assertEquals(14, noLenPrefixFrame.length, "no-inner-len-prefix container length");
    assertBothReject("NO_INNER_LEN_PREFIX(offset=6)", noLenPrefixFrame);
  }

  private static void verifyDecoyMagicSmugglingAndBadInnerStreamRejected() {
    // Decoy 0xE0 0x55 + smuggled opcode embedded deeper in payload at offset 14
    byte[] outerBody = new byte[16];
    outerBody[0] = 0x00;
    outerBody[1] = 0x00;
    outerBody[2] = 0x11;
    outerBody[3] = 0x22;
    outerBody[8] = (byte) 0xE0;
    outerBody[9] = 0x55;
    outerBody[10] = (byte) (SMUGGLED_OPCODE & 0xFF);
    outerBody[11] = (byte) (SMUGGLED_OPCODE >>> 8);
    outerBody[12] = (byte) 0xAA;
    outerBody[13] = (byte) 0xBB;
    byte[] smuggleFrame =
        FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, 0x0999, outerBody);
    assertBothReject("DECOY_MAGIC_SMUGGLE", smuggleFrame);

    // Inner frame with HASH_COMPRESSED instead of HASH_NETSTREAM
    byte[] nestedCompressedInner =
        FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, INNER_OPCODE, new byte[] {1, 2});
    byte[] nestedCompressedOuter =
        FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, OUTER_OPCODE, nestedCompressedInner);
    assertBothReject("INNER_HASH_COMPRESSED", nestedCompressedOuter);

    // Inner frame with HASH_ADDITIONAL instead of HASH_NETSTREAM
    byte[] nestedAdditionalInner =
        FrameCodec.packetBuffer(FrameCodec.HASH_ADDITIONAL, INNER_OPCODE, new byte[] {1, 2});
    byte[] nestedAdditionalOuter =
        FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, OUTER_OPCODE, nestedAdditionalInner);
    assertBothReject("INNER_HASH_ADDITIONAL", nestedAdditionalOuter);
  }

  private static void verifyHeartbeatNonContainerAndShortInputs() {
    // Heartbeat frame (even if carrying a valid inner 0x55E0 frame) must not be unwrapped
    byte[] innerValid =
        FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, INNER_OPCODE, new byte[] {1, 2});
    byte[] heartbeatWithInner =
        FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, innerValid);
    assertTrue(FrameCodec.isHeartbeat(heartbeatWithInner), "heartbeatWithInner must be heartbeat");
    assertBothReject("HEARTBEAT_WITH_INNER", heartbeatWithInner);

    byte[] emptyHeartbeat =
        FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[0]);
    assertTrue(FrameCodec.isHeartbeat(emptyHeartbeat), "emptyHeartbeat must be heartbeat");
    assertBothReject("HEARTBEAT_EMPTY", emptyHeartbeat);

    // Normal HASH_NETSTREAM frame must not be unwrapped
    byte[] normalFrame =
        FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, INNER_OPCODE, new byte[] {1, 2, 3, 4, 5, 6});
    assertBothReject("NORMAL_NETSTREAM", normalFrame);

    // Outer totalLength mismatch
    byte[] badOuterLen = buildValidContainer(OUTER_OPCODE, INNER_OPCODE, new byte[] {9, 8, 7});
    writeU16LE(badOuterLen, 0, badOuterLen.length + 2);
    assertBothReject("MISMATCHED_OUTER_TOTAL_LEN", badOuterLen);

    // Null and short (< 12 bytes) frames must safely return null
    assertBothReject("NULL_FRAME", null);
    assertBothReject("EMPTY_BYTES", new byte[0]);
    assertBothReject("SHORT_6_BYTES", new byte[6]);
    assertBothReject("SHORT_11_BYTES", new byte[11]);
  }

  private static void verifySliceBoundsParity() {
    byte[] netFrame =
        FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x4321, new byte[] {0x10, 0x20, 0x30});

    // Invalid bounds: both FrameCodec.validate and guard must throw IllegalArgumentException
    expectBothIllegalArg("null frame", null, 0, 6);
    expectBothIllegalArg("negative offset -1", netFrame, -1, 6);
    expectBothIllegalArg("negative offset -100", netFrame, -100, 6);
    expectBothIllegalArg("negative available", netFrame, 0, -1);
    expectBothIllegalArg("offset > length", netFrame, netFrame.length + 1, 0);
    expectBothIllegalArg("available > length", netFrame, 0, netFrame.length + 1);
    expectBothIllegalArg("offset + available > length", netFrame, 4, netFrame.length - 3);
    expectBothIllegalArg("int overflow available", netFrame, 4, Integer.MAX_VALUE);

    // Valid slices: exact Verdict parity
    assertSameVerdict("full frame", netFrame, 0, netFrame.length);
    assertSameVerdict("needMore (<6)", netFrame, 0, 3);
    assertSameVerdict("incomplete", netFrame, 0, netFrame.length - 1);

    byte[] padded = new byte[4 + netFrame.length];
    System.arraycopy(netFrame, 0, padded, 4, netFrame.length);
    assertSameVerdict("non-zero offset", padded, 4, netFrame.length);

    byte[] badStream = Arrays.copyOf(netFrame, netFrame.length);
    writeU16LE(badStream, 2, 0xDEAD);
    assertSameVerdict("unknown stream", badStream, 0, badStream.length);

    byte[] tooSmallLen = Arrays.copyOf(netFrame, netFrame.length);
    writeU16LE(tooSmallLen, 0, 4);
    assertSameVerdict("len too small", tooSmallLen, 0, tooSmallLen.length);

    // Two-arg overload parity
    assertEquals(
        FrameCodec.validate(netFrame, netFrame.length),
        L052_StrictContainerContractGuard.validateSliceSafe(netFrame, netFrame.length),
        "two-arg validateSliceSafe parity");
  }

  private static byte[] buildValidContainer(int outerOpcode, int innerOpcode, byte[] innerBody) {
    byte[] innerFrame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, innerOpcode, innerBody);
    return FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, outerOpcode, innerFrame);
  }

  private static void writeU16LE(byte[] buf, int offset, int value) {
    buf[offset] = (byte) (value & 0xFF);
    buf[offset + 1] = (byte) ((value >>> 8) & 0xFF);
  }

  private static void assertBothReject(String label, byte[] frame) {
    Packet codecResult = FrameCodec.unwrapContainer(frame);
    Packet guardResult = L052_StrictContainerContractGuard.unwrapContainerStrict(frame);
    assertTrue(codecResult == null, label + ": FrameCodec.unwrapContainer must return null");
    assertTrue(guardResult == null, label + ": guard.unwrapContainerStrict must return null");
  }

  private static void assertSamePacket(String label, Packet expected, Packet actual) {
    if (expected == null && actual == null) {
      return;
    }
    assertTrue(expected != null && actual != null, label + ": nullability mismatch");
    assertEquals(expected.opcode(), actual.opcode(), label + ": opcode mismatch");
    assertTrue(Arrays.equals(expected.body(), actual.body()), label + ": body mismatch");
  }

  private static void assertSameVerdict(String label, byte[] frame, int offset, int available) {
    FrameCodec.Verdict expected = FrameCodec.validate(frame, offset, available);
    FrameCodec.Verdict actual =
        L052_StrictContainerContractGuard.validateSliceSafe(frame, offset, available);
    assertEquals(expected, actual, label + ": verdict mismatch");
  }

  private static void expectBothIllegalArg(String label, byte[] frame, int offset, int available) {
    expectIllegalArg(
        "FrameCodec.validate " + label, () -> FrameCodec.validate(frame, offset, available));
    expectIllegalArg(
        "guard.validateSliceSafe " + label,
        () -> L052_StrictContainerContractGuard.validateSliceSafe(frame, offset, available));
  }

  private static void expectIllegalArg(String label, Runnable action) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for: " + label);
  }

  private static void assertTrue(boolean cond, String message) {
    if (!cond) {
      throw new AssertionError(message);
    }
  }

  private static void assertEquals(Object expected, Object actual, String message) {
    if (!expected.equals(actual)) {
      throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }
}
