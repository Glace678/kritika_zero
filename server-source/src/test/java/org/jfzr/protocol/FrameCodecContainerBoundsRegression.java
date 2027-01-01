/* 【模块职责】验证 FrameCodec.unwrapContainer 严格首偏移全消费校验，以及 validate/tryDecode 的数组边界防御。
 * 【上游入口与下游输出】独立运行无资产回归测试，不依赖数据库或网络；所有断言失败均抛出 AssertionError。
 * 【线程模型与不变量】纯内存单线程测试；非法容器帧一律返回 null，越界/空数组入参一律抛出 IllegalArgumentException。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 FrameCodec 时同步运行本测试、Phase4TransportRegression 与 PacketReaderBoundsRegression。
 */

package org.jfzr.protocol;

import java.util.Arrays;

public final class FrameCodecContainerBoundsRegression {
  private FrameCodecContainerBoundsRegression() {}

  public static void main(String[] args) {
    verifyValidFirstOffsetContainers();
    verifyPoc5AndLeadingGarbageRejected();
    verifyTrailingBytesRejected();
    verifyOuterLengthInnerHashAndHeartbeatRules();
    verifyValidateBounds();
    verifyTryDecodeBounds();
    verifyPeekBounds();
    verifyAssembleBounds();
    verifyTailBounds();
    System.out.println("frame_codec_container_bounds: all checks passed");
  }

  private static void verifyValidFirstOffsetContainers() {
    byte[] expectedBody = new byte[] {0x41, 0x42, 0x43, 0x44};
    byte[] innerFrame = buildRawFrame(10, FrameCodec.HASH_NETSTREAM, 0x6101, expectedBody);
    byte[] containerFrame =
        buildRawFrame(6 + innerFrame.length, FrameCodec.HASH_COMPRESSED, 0x1001, innerFrame);

    Packet unwrapped = FrameCodec.unwrapContainer(containerFrame);
    require(unwrapped != null, "合法首偏移容器帧应成功解包");
    assertEquals(0x6101, unwrapped.opcode(), "合法容器内层 opcode 不一致");
    require(Arrays.equals(expectedBody, unwrapped.body()), "合法容器内层 body 不一致");

    byte[] emptyInner = buildRawFrame(6, FrameCodec.HASH_NETSTREAM, 0x6102, new byte[0]);
    byte[] emptyBodyContainer =
        buildRawFrame(6 + emptyInner.length, FrameCodec.HASH_COMPRESSED, 0x1002, emptyInner);
    Packet unwrappedEmpty = FrameCodec.unwrapContainer(emptyBodyContainer);
    require(unwrappedEmpty != null, "空包体合法首偏移容器帧应成功解包");
    assertEquals(0x6102, unwrappedEmpty.opcode(), "空包体容器内层 opcode 不一致");
    assertEquals(0, unwrappedEmpty.bodyLength(), "空包体容器内层 body 长度应为 0");
  }

  private static void verifyPoc5AndLeadingGarbageRejected() {
    byte[] poc5 =
        new byte[] {
          0x10, 0x00, (byte) 0xDE, 0x73, 0x01, 0x10,
          0x11, 0x22,
          (byte) 0xE0, 0x55, (byte) 0xEF, (byte) 0xBE,
          0x41, 0x42, 0x43, 0x44
        };
    assertEquals(16, poc5.length, "[POC-5] 帧长应为 16");
    require(FrameCodec.unwrapContainer(poc5) == null, "[POC-5] 16 字节伪造走私帧必须返回 null");

    byte[] validInner10 =
        buildRawFrame(10, FrameCodec.HASH_NETSTREAM, 0xBEEF, new byte[] {0x41, 0x42, 0x43, 0x44});
    byte[] leadingNoiseAndInner = new byte[2 + validInner10.length];
    leadingNoiseAndInner[0] = 0x11;
    leadingNoiseAndInner[1] = 0x22;
    System.arraycopy(validInner10, 0, leadingNoiseAndInner, 2, validInner10.length);
    byte[] shiftedContainer =
        buildRawFrame(
            6 + leadingNoiseAndInner.length,
            FrameCodec.HASH_COMPRESSED,
            0x1001,
            leadingNoiseAndInner);
    require(
        FrameCodec.unwrapContainer(shiftedContainer) == null,
        "前导噪声拼接偏移 8 合法内层帧必须返回 null（禁用隐式跳字节）");
  }

  private static void verifyTrailingBytesRejected() {
    byte[] validInner10 =
        buildRawFrame(10, FrameCodec.HASH_NETSTREAM, 0x6201, new byte[] {1, 2, 3, 4});
    byte[] innerWithTrailer = Arrays.copyOf(validInner10, validInner10.length + 2);
    innerWithTrailer[10] = (byte) 0xAA;
    innerWithTrailer[11] = (byte) 0xBB;
    byte[] trailingContainer =
        buildRawFrame(18, FrameCodec.HASH_COMPRESSED, 0x1001, innerWithTrailer);
    assertEquals(18, trailingContainer.length, "尾字节走私帧总长应为 18");
    require(
        FrameCodec.unwrapContainer(trailingContainer) == null,
        "含 2 字节未消费尾字节的容器帧必须返回 null");
  }

  private static void verifyOuterLengthInnerHashAndHeartbeatRules() {
    byte[] validInner10 =
        buildRawFrame(10, FrameCodec.HASH_NETSTREAM, 0x6301, new byte[] {5, 6, 7, 8});

    byte[] outerDeclaresShorter =
        buildRawFrame(12, FrameCodec.HASH_COMPRESSED, 0x1001, validInner10);
    require(
        FrameCodec.unwrapContainer(outerDeclaresShorter) == null,
        "外层声明长度小于数组实际长度时必须返回 null");

    byte[] outerDeclaresLonger =
        buildRawFrame(20, FrameCodec.HASH_COMPRESSED, 0x1001, validInner10);
    require(
        FrameCodec.unwrapContainer(outerDeclaresLonger) == null,
        "外层声明长度大于数组实际长度时必须返回 null");

    byte[] nestedCompressed =
        buildRawFrame(10, FrameCodec.HASH_COMPRESSED, 0x6302, new byte[] {1, 2, 3, 4});
    byte[] nonNetstreamInnerA =
        buildRawFrame(16, FrameCodec.HASH_COMPRESSED, 0x1001, nestedCompressed);
    require(
        FrameCodec.unwrapContainer(nonNetstreamInnerA) == null,
        "内层流哈希为 0x73DE 时必须返回 null");

    byte[] additionalInner =
        buildRawFrame(10, FrameCodec.HASH_ADDITIONAL, 0x6303, new byte[] {1, 2, 3, 4});
    byte[] nonNetstreamInnerB =
        buildRawFrame(16, FrameCodec.HASH_COMPRESSED, 0x1001, additionalInner);
    require(
        FrameCodec.unwrapContainer(nonNetstreamInnerB) == null,
        "内层流哈希为 0xFCAA 时必须返回 null");

    byte[] truncatedInner =
        buildRawFrame(12, FrameCodec.HASH_NETSTREAM, 0x6304, new byte[] {1, 2, 3, 4});
    byte[] truncatedContainer =
        buildRawFrame(16, FrameCodec.HASH_COMPRESSED, 0x1001, truncatedInner);
    require(
        FrameCodec.unwrapContainer(truncatedContainer) == null,
        "内层声明长度超出容器可用字节时必须返回 null");

    byte[] heartbeat6 = buildRawFrame(6, FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[0]);
    require(FrameCodec.isHeartbeat(heartbeat6), "6 字节心跳帧 isHeartbeat 必须为 true");
    require(FrameCodec.unwrapContainer(heartbeat6) == null, "6 字节心跳帧 unwrapContainer 必须返回 null");

    byte[] heartbeatWithInner =
        buildRawFrame(16, FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, validInner10);
    require(FrameCodec.isHeartbeat(heartbeatWithInner), "带负载 0x73DE 心跳帧 isHeartbeat 必须为 true");
    require(
        FrameCodec.unwrapContainer(heartbeatWithInner) == null,
        "带负载 0x73DE 心跳帧 unwrapContainer 必须返回 null");

    require(FrameCodec.unwrapContainer(null) == null, "null 输入必须返回 null");
    require(FrameCodec.unwrapContainer(new byte[11]) == null, "小于 12 字节输入必须返回 null");
    byte[] plainOuter = buildRawFrame(16, FrameCodec.HASH_NETSTREAM, 0x6305, validInner10);
    require(FrameCodec.unwrapContainer(plainOuter) == null, "非 0x73DE 外层帧必须返回 null");
  }

  private static void verifyValidateBounds() {
    byte[] buf8 = buildRawFrame(8, FrameCodec.HASH_NETSTREAM, 0x6401, new byte[] {0x01, 0x02});
    expectIllegalArg("validate(null, 0, 6)", () -> FrameCodec.validate(null, 0, 6));
    expectIllegalArg("validate(null, 0, 0)", () -> FrameCodec.validate(null, 0, 0));
    expectIllegalArg("validate(buf, -1, 6)", () -> FrameCodec.validate(buf8, -1, 6));
    expectIllegalArg("validate(buf, 0, -1)", () -> FrameCodec.validate(buf8, 0, -1));
    expectIllegalArg("validate(buf, 4, 6) with len=8", () -> FrameCodec.validate(buf8, 4, 6));
    expectIllegalArg("validate(buf, 9, 0) with len=8", () -> FrameCodec.validate(buf8, 9, 0));
    expectIllegalArg("validate(buf, 0, 9) with len=8", () -> FrameCodec.validate(buf8, 0, 9));
    expectIllegalArg(
        "validate(buf, Integer.MAX_VALUE, 1)",
        () -> FrameCodec.validate(buf8, Integer.MAX_VALUE, 1));
    expectIllegalArg(
        "validate(buf, 1, Integer.MAX_VALUE)",
        () -> FrameCodec.validate(buf8, 1, Integer.MAX_VALUE));

    FrameCodec.Verdict ok = FrameCodec.validate(buf8, 0, 8);
    require(ok.ok(), "合法 8 字节帧 validate 应通过");
    FrameCodec.Verdict emptyTail = FrameCodec.validate(buf8, 8, 0);
    require(emptyTail.reject() == FrameCodec.Reject.NEED_MORE, "offset==len, available==0 应返回 NEED_MORE");
    FrameCodec.Verdict emptyBuf = FrameCodec.validate(new byte[0], 0, 0);
    require(emptyBuf.reject() == FrameCodec.Reject.NEED_MORE, "空数组 available==0 应返回 NEED_MORE");
  }

  private static void verifyTryDecodeBounds() {
    FrameCodec codec = new FrameCodec(FrameCodec.Mode.FRAMED, 256);
    byte[] shortBuf = buildRawFrame(16, FrameCodec.HASH_NETSTREAM, 0x6501, new byte[] {0x01, 0x02});
    assertEquals(8, shortBuf.length, "shortBuf 实际长度应为 8");

    expectIllegalArg("tryDecode(shortBuf, 16) with len=8", () -> codec.tryDecode(shortBuf, 16));
    expectIllegalArg("tryDecode(null, 6)", () -> codec.tryDecode(null, 6));
    expectIllegalArg("tryDecode(shortBuf, -1)", () -> codec.tryDecode(shortBuf, -1));

    FrameCodec.Decoded incomplete = codec.tryDecode(shortBuf, 8);
    require(incomplete.frame() == null && incomplete.consumed() == 0, "半包 tryDecode 应返回 EMPTY");

    byte[] validFrame = buildRawFrame(8, FrameCodec.HASH_NETSTREAM, 0x6502, new byte[] {0x11, 0x22});
    FrameCodec.Decoded decoded = codec.tryDecode(validFrame, 8);
    require(decoded.frame() != null, "合法 8 字节帧 tryDecode 应成功");
    assertEquals(8, decoded.consumed(), "合法 8 字节帧 consumed 应为 8");
    assertEquals(0x6502, decoded.frame().opcode(), "合法帧 opcode 不一致");
    require(Arrays.equals(new byte[] {0x11, 0x22}, decoded.frame().body()), "合法帧 body 不一致");
  }

  private static void verifyPeekBounds() {
    expectIllegalArg("peekTotalLength(null)", () -> FrameCodec.peekTotalLength(null));
    expectIllegalArg("peekTotalLength(len=0)", () -> FrameCodec.peekTotalLength(new byte[0]));
    expectIllegalArg("peekTotalLength(len=1)", () -> FrameCodec.peekTotalLength(new byte[1]));
    assertEquals(
        6, FrameCodec.peekTotalLength(new byte[] {0x06, 0x00}), "2 字节合法 peekTotalLength");

    expectIllegalArg("peekStreamHash(null)", () -> FrameCodec.peekStreamHash(null));
    expectIllegalArg("peekStreamHash(len=3)", () -> FrameCodec.peekStreamHash(new byte[3]));
    assertEquals(
        FrameCodec.HASH_NETSTREAM,
        FrameCodec.peekStreamHash(new byte[] {0x06, 0x00, (byte) 0xE0, 0x55}),
        "4 字节合法 peekStreamHash");

    expectIllegalArg("peekOpcode(null)", () -> FrameCodec.peekOpcode(null));
    expectIllegalArg("peekOpcode(len=5)", () -> FrameCodec.peekOpcode(new byte[5]));
    assertEquals(
        0x1234,
        FrameCodec.peekOpcode(new byte[] {0x06, 0x00, (byte) 0xE0, 0x55, 0x34, 0x12}),
        "6 字节合法 peekOpcode");
  }

  private static void verifyAssembleBounds() {
    expectIllegalArg(
        "assemble(null tail)", () -> FrameCodec.assemble(FrameCodec.HASH_NETSTREAM, 0, null));
    expectIllegalArg(
        "assemble(len=0)", () -> FrameCodec.assemble(FrameCodec.HASH_NETSTREAM, 0, new byte[0]));
    expectIllegalArg(
        "assemble(len=1)", () -> FrameCodec.assemble(FrameCodec.HASH_NETSTREAM, 0, new byte[1]));
    expectIllegalArg(
        "assemble(len=65532)",
        () -> FrameCodec.assemble(FrameCodec.HASH_NETSTREAM, 0, new byte[65532]));
    expectIllegalArg(
        "assemble(unknown hash)", () -> FrameCodec.assemble(0x1234, 0, new byte[] {0x01, 0x02}));

    byte[] minFrame = FrameCodec.assemble(FrameCodec.HASH_NETSTREAM, 0, new byte[] {0x34, 0x12});
    assertEquals(6, minFrame.length, "最小合法 assemble 帧长应为 6");
    assertEquals(6, FrameCodec.peekTotalLength(minFrame), "最小合法 assemble 声明长度");
    assertEquals(FrameCodec.HASH_NETSTREAM, FrameCodec.peekStreamHash(minFrame), "最小合法 streamHash");
    assertEquals(0x1234, FrameCodec.peekOpcode(minFrame), "最小合法 opcode");

    byte[] maxTail = new byte[FrameCodec.MAX_FRAME_U16 - FrameCodec.CRYPT_OFFSET];
    byte[] maxFrame = FrameCodec.assemble(FrameCodec.HASH_NETSTREAM, 0, maxTail);
    assertEquals(FrameCodec.MAX_FRAME_U16, maxFrame.length, "最大合法 assemble 帧长应为 65535");
    assertEquals(FrameCodec.MAX_FRAME_U16, FrameCodec.peekTotalLength(maxFrame), "最大合法声明长度");
  }

  private static void verifyTailBounds() {
    expectIllegalArg("tail(-1, empty)", () -> FrameCodec.tail(-1, new byte[0]));
    expectIllegalArg("tail(MIN_VALUE, null)", () -> FrameCodec.tail(Integer.MIN_VALUE, null));
    expectIllegalArg("tail(0x10000, empty)", () -> FrameCodec.tail(0x10000, new byte[0]));
    expectIllegalArg("tail(0x10001, body)", () -> FrameCodec.tail(0x10001, new byte[] {1, 2}));
    expectIllegalArg(
        "tail(payload > 65529)",
        () -> FrameCodec.tail(0x1234, new byte[FrameCodec.MAX_FRAME_U16 - FrameCodec.HEADER_LEN + 1]));

    byte[] zeroNull = FrameCodec.tail(0, null);
    require(Arrays.equals(new byte[] {0x00, 0x00}, zeroNull), "tail(0, null) 应返回 2 字节操作码数组");
    byte[] maxOpNull = FrameCodec.tail(0xFFFF, null);
    require(
        Arrays.equals(new byte[] {(byte) 0xFF, (byte) 0xFF}, maxOpNull),
        "tail(0xFFFF, null) 应返回 2 字节操作码数组");

    byte[] maxPayload = new byte[FrameCodec.MAX_FRAME_U16 - FrameCodec.HEADER_LEN];
    byte[] maxTail = FrameCodec.tail(0xABCD, maxPayload);
    assertEquals(FrameCodec.MAX_FRAME_U16 - FrameCodec.CRYPT_OFFSET, maxTail.length, "最大合法 tail 长度");
    byte[] maxFrame = FrameCodec.assemble(FrameCodec.HASH_NETSTREAM, 0xABCD, maxTail);
    assertEquals(FrameCodec.MAX_FRAME_U16, maxFrame.length, "最大 tail 组装帧长应为 65535");
    assertEquals(0xABCD, FrameCodec.peekOpcode(maxFrame), "最大 tail 组装帧 opcode 一致");
  }

  private static byte[] buildRawFrame(int declaredLength, int streamHash, int opcode, byte[] body) {
    byte[] frame = new byte[FrameCodec.HEADER_LEN + body.length];
    frame[0] = (byte) (declaredLength & 0xFF);
    frame[1] = (byte) ((declaredLength >>> 8) & 0xFF);
    frame[2] = (byte) (streamHash & 0xFF);
    frame[3] = (byte) ((streamHash >>> 8) & 0xFF);
    frame[4] = (byte) (opcode & 0xFF);
    frame[5] = (byte) ((opcode >>> 8) & 0xFF);
    System.arraycopy(body, 0, frame, FrameCodec.HEADER_LEN, body.length);
    return frame;
  }

  private static void expectIllegalArg(String label, Runnable action) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    } catch (Throwable other) {
      throw new AssertionError(
          label + " threw " + other.getClass().getName() + " instead of IllegalArgumentException",
          other);
    }
    throw new AssertionError(label + " did not throw IllegalArgumentException");
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void assertEquals(int expected, int actual, String label) {
    if (expected != actual) {
      throw new AssertionError(label + ": expected " + expected + ", got " + actual);
    }
  }
}
