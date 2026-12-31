/* 【模块职责】对 L051_FrameCodecBoundsGuard 执行边界越界、整型溢出、防静默补零与 2500 组畸形长度头模糊回归测试。
 * 【上游入口与下游输出】独立运行无外部资产依赖测试，校验 L051 胶囊与原版 FrameCodec 合法帧等价性并输出通过计数。
 * 【线程模型与不变量】纯内存单线程确定性测试（固定随机种子）；非法入参必须 0 NPE/AIOOBE、0 静默补零，合法帧 100% 等价。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 L051_FrameCodecBoundsGuard 或 FrameCodec 边界逻辑后务必重新运行本测试。
 */

package org.jfzr.redteam.fuzz;

import java.util.Arrays;
import java.util.SplittableRandom;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.redteam.guards.L051_FrameCodecBoundsGuard;

public final class CryptoFrameFuzzTest_PR1077 {
  private static final int FUZZ_CASE_COUNT = 2500;
  private static final int[] KNOWN_STREAMS = {
    FrameCodec.HASH_NETSTREAM, FrameCodec.HASH_COMPRESSED, FrameCodec.HASH_ADDITIONAL
  };
  private static final int[] MALFORMED_LENGTHS = {
    0, 1, 2, 3, 4, 5, 0x7FFFFFFF, 0x80000000, 0xFFFFFFFF
  };

  private CryptoFrameFuzzTest_PR1077() {}

  public static void main(String[] args) {
    FrameCodec framedCodec = new FrameCodec(FrameCodec.Mode.FRAMED, 64);
    FrameCodec dumpCodec = new FrameCodec(FrameCodec.Mode.DUMP, 64);

    verifyNullAndNegativeInputs(framedCodec);
    verifyIntegerOverflowBounds(framedCodec);
    verifyShortArrayNoSilentZeroPad(framedCodec);
    verifyMalformedLengthHeaderFuzz(framedCodec);
    verifyValidFramesEquivalence(framedCodec, dumpCodec);

    System.out.println(
        "L051_CryptoFrameFuzzTest: 全部断言通过 (fuzz_cases="
            + FUZZ_CASE_COUNT
            + ", codecAIOOBE_NPE=0, tryDecodeSilentZeroPad=false)");
  }

  private static void verifyNullAndNegativeInputs(FrameCodec codec) {
    byte[] validFrame = buildFrame(FrameCodec.HASH_NETSTREAM, 0x1234, new byte[] {1, 2, 3, 4});

    assertRejected(
        "null 数组 available=6", L051_FrameCodecBoundsGuard.safeValidate(null, 0, 6));
    assertRejected(
        "null 数组 available=0", L051_FrameCodecBoundsGuard.safeValidate(null, 0, 0));
    assertRejected(
        "null 数组 offset=-1", L051_FrameCodecBoundsGuard.safeValidate(null, -1, 6));
    assertEmptyDecoded(
        "null 数组 safeTryDecode", L051_FrameCodecBoundsGuard.safeTryDecode(codec, null, 6));
    assertEmptyDecoded(
        "null codec safeTryDecode",
        L051_FrameCodecBoundsGuard.safeTryDecode(null, validFrame, validFrame.length));

    assertRejected(
        "负 offset=-1", L051_FrameCodecBoundsGuard.safeValidate(validFrame, -1, 6));
    assertRejected(
        "负 offset=MIN_VALUE",
        L051_FrameCodecBoundsGuard.safeValidate(validFrame, Integer.MIN_VALUE, 6));
    assertRejected(
        "负 available=-1", L051_FrameCodecBoundsGuard.safeValidate(validFrame, 0, -1));
    assertRejected(
        "负 available=MIN_VALUE",
        L051_FrameCodecBoundsGuard.safeValidate(validFrame, 0, Integer.MIN_VALUE));
    assertRejected(
        "offset 超出数组长度",
        L051_FrameCodecBoundsGuard.safeValidate(validFrame, validFrame.length + 1, 0));
    assertEmptyDecoded(
        "负 available safeTryDecode",
        L051_FrameCodecBoundsGuard.safeTryDecode(codec, validFrame, -1));
  }

  private static void verifyIntegerOverflowBounds(FrameCodec codec) {
    byte[] buf16 = buildFrame(FrameCodec.HASH_NETSTREAM, 0x0102, new byte[10]);

    assertRejected(
        "offset=1, available=MAX_VALUE 溢出",
        L051_FrameCodecBoundsGuard.safeValidate(buf16, 1, Integer.MAX_VALUE));
    assertRejected(
        "offset=MAX_VALUE, available=1 溢出",
        L051_FrameCodecBoundsGuard.safeValidate(buf16, Integer.MAX_VALUE, 1));
    assertRejected(
        "offset=MAX_VALUE, available=MAX_VALUE 溢出",
        L051_FrameCodecBoundsGuard.safeValidate(buf16, Integer.MAX_VALUE, Integer.MAX_VALUE));
    assertRejected(
        "offset=6, available=MAX_VALUE-5 溢出",
        L051_FrameCodecBoundsGuard.safeValidate(buf16, 6, Integer.MAX_VALUE - 5));
    assertRejected(
        "offset=16, available=1 越界",
        L051_FrameCodecBoundsGuard.safeValidate(buf16, 16, 1));
    assertEmptyDecoded(
        "available=MAX_VALUE safeTryDecode",
        L051_FrameCodecBoundsGuard.safeTryDecode(codec, buf16, Integer.MAX_VALUE));
  }

  private static void verifyShortArrayNoSilentZeroPad(FrameCodec codec) {
    byte[] short6BClaiming16B = new byte[6];
    writeU16(short6BClaiming16B, 0, 16);
    writeU16(short6BClaiming16B, 2, FrameCodec.HASH_NETSTREAM);
    writeU16(short6BClaiming16B, 4, 0x2233);

    // 验证原版 tryDecode 确实存在静默补零缺陷，确保回归测试有效命中目标根因
    FrameCodec.Decoded rawDecoded = codec.tryDecode(short6BClaiming16B, 16);
    if (rawDecoded.frame() == null || rawDecoded.frame().body().length != 10) {
      throw new AssertionError("预期原版 FrameCodec.tryDecode 复现静默补零缺陷");
    }

    // L051 胶囊必须彻底拒绝短数组声明长帧，0 静默补零
    assertRejected(
        "6B 数组声明 available=16",
        L051_FrameCodecBoundsGuard.safeValidate(short6BClaiming16B, 0, 16));
    assertEmptyDecoded(
        "6B 数组声明 16B safeTryDecode",
        L051_FrameCodecBoundsGuard.safeTryDecode(codec, short6BClaiming16B, 16));

    // 同时验证 available=6（数组真实长度）时应判定为 INCOMPLETE 且不解包
    FrameCodec.Verdict incomplete =
        L051_FrameCodecBoundsGuard.safeValidate(short6BClaiming16B, 0, 6);
    if (incomplete.reject() != FrameCodec.Reject.INCOMPLETE || incomplete.fatal()) {
      throw new AssertionError("6B 数组声明 16B 且 available=6 应返回非致命 INCOMPLETE");
    }
    assertEmptyDecoded(
        "6B 数组声明 16B 且 available=6 safeTryDecode",
        L051_FrameCodecBoundsGuard.safeTryDecode(codec, short6BClaiming16B, 6));
  }

  private static void verifyMalformedLengthHeaderFuzz(FrameCodec codec) {
    SplittableRandom rng = new SplittableRandom(0x0510_2026L ^ 0x55E073DEL);
    int npeOrAioobeCount = 0;
    int silentZeroPadCount = 0;

    for (int i = 0; i < FUZZ_CASE_COUNT; i++) {
      int declaredLen = pickMalformedLength(i, rng);
      int bufLen = (i % 17 == 0) ? 0 : rng.nextInt(1, 32);
      byte[] frame = (i % 29 == 0) ? null : new byte[bufLen];
      if (frame != null) {
        rng.nextBytes(frame);
        writeMalformedHeader(frame, declaredLen, i, rng);
      }
      int offset = pickFuzzOffset(i, bufLen, rng);
      int available = pickFuzzAvailable(i, bufLen, declaredLen, rng);

      try {
        L051_FrameCodecBoundsGuard.safeValidate(frame, offset, available);
        FrameCodec.Decoded decoded = L051_FrameCodecBoundsGuard.safeTryDecode(codec, frame, available);
        if (decoded.frame() != null) {
          if (frame == null || decoded.consumed() > frame.length || decoded.consumed() > available) {
            silentZeroPadCount++;
          }
          if (decoded.consumed() < FrameCodec.HEADER_LEN
              || decoded.consumed() > L051_FrameCodecBoundsGuard.MAX_FRAME_BYTES) {
            throw new AssertionError("解出非法帧长: " + decoded.consumed());
          }
        }
      } catch (NullPointerException | ArrayIndexOutOfBoundsException ex) {
        npeOrAioobeCount++;
      }
    }

    if (npeOrAioobeCount != 0 || silentZeroPadCount != 0) {
      throw new AssertionError(
          "模糊测试失败: codecAIOOBE_NPE="
              + npeOrAioobeCount
              + ", silentZeroPadCount="
              + silentZeroPadCount);
    }
  }

  private static int pickMalformedLength(int index, SplittableRandom rng) {
    if (index < MALFORMED_LENGTHS.length * 40) {
      return MALFORMED_LENGTHS[index % MALFORMED_LENGTHS.length];
    }
    int mode = index % 5;
    if (mode == 0) {
      return rng.nextInt(0, 6);
    }
    if (mode == 1) {
      return 0x7FFFFFFF;
    }
    if (mode == 2) {
      return 0x80000000;
    }
    if (mode == 3) {
      return 0xFFFFFFFF;
    }
    return rng.nextInt(6, 65536);
  }

  private static void writeMalformedHeader(
      byte[] frame, int declaredLen, int index, SplittableRandom rng) {
    if (frame.length < FrameCodec.HEADER_LEN) {
      return;
    }
    writeU16(frame, 0, declaredLen & 0xFFFF);
    int stream =
        (index % 3 == 0) ? rng.nextInt(0, 0x10000) : KNOWN_STREAMS[index % KNOWN_STREAMS.length];
    writeU16(frame, 2, stream);
    writeU16(frame, 4, rng.nextInt(0, 0x10000));
  }

  private static int pickFuzzOffset(int index, int bufLen, SplittableRandom rng) {
    int mode = index % 6;
    if (mode == 0) {
      return -rng.nextInt(1, 16);
    }
    if (mode == 1) {
      return Integer.MAX_VALUE - rng.nextInt(0, 8);
    }
    if (mode == 2) {
      return bufLen + rng.nextInt(1, 16);
    }
    if (mode == 3) {
      return 0;
    }
    return bufLen == 0 ? 0 : rng.nextInt(0, bufLen);
  }

  private static int pickFuzzAvailable(
      int index, int bufLen, int declaredLen, SplittableRandom rng) {
    int mode = index % 7;
    if (mode == 0) {
      return declaredLen;
    }
    if (mode == 1) {
      return Integer.MAX_VALUE;
    }
    if (mode == 2) {
      return Integer.MIN_VALUE;
    }
    if (mode == 3) {
      return -1;
    }
    if (mode == 4) {
      return bufLen + rng.nextInt(1, 64);
    }
    return rng.nextInt(0, Math.max(1, bufLen + 1));
  }

  private static void verifyValidFramesEquivalence(FrameCodec framedCodec, FrameCodec dumpCodec) {
    // 1. totalLength == 6 空体帧契约（EMPTY_BODY）
    byte[] emptyBodyFrame = buildFrame(FrameCodec.HASH_NETSTREAM, FrameCodec.OP_HEARTBEAT, new byte[0]);
    assertEquivalentDecode("6B 空体帧", framedCodec, emptyBodyFrame, 6);
    FrameCodec.Decoded emptyDecoded =
        L051_FrameCodecBoundsGuard.safeTryDecode(framedCodec, emptyBodyFrame, 6);
    if (emptyDecoded.frame().body().length != 0) {
      throw new AssertionError("6B 空体帧必须返回空载荷数组");
    }

    // 2. 三种已知流哈希 + 普通载荷帧
    byte[] sampleBody = new byte[] {0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77};
    for (int stream : KNOWN_STREAMS) {
      byte[] frame = buildFrame(stream, 0x4321, sampleBody);
      assertEquivalentDecode("已知流 0x" + Integer.toHexString(stream), framedCodec, frame, frame.length);
    }

    // 3. 非零 offset 的合法切片验证与原版 FrameCodec.validate 完全一致
    byte[] padded = new byte[4 + sampleBody.length + 6 + 3];
    byte[] inner = buildFrame(FrameCodec.HASH_COMPRESSED, 0x0567, sampleBody);
    System.arraycopy(inner, 0, padded, 4, inner.length);
    FrameCodec.Verdict origOffsetVerdict = FrameCodec.validate(padded, 4, inner.length);
    FrameCodec.Verdict guardOffsetVerdict =
        L051_FrameCodecBoundsGuard.safeValidate(padded, 4, inner.length);
    if (!origOffsetVerdict.equals(guardOffsetVerdict)) {
      throw new AssertionError("非零 offset 合法帧 verdict 不一致");
    }

    // 4. NEED_MORE 与 INCOMPLETE 合法流式边界等价
    assertEquivalentValidate("NEED_MORE 5B", inner, 0, 5);
    assertEquivalentValidate("INCOMPLETE 8B", inner, 0, 8);

    // 5. 最大 u16 帧长 65535 合法帧等价
    byte[] maxPayload = new byte[FrameCodec.MAX_FRAME_U16 - FrameCodec.HEADER_LEN];
    maxPayload[0] = 0x5A;
    maxPayload[maxPayload.length - 1] = (byte) 0xA5;
    byte[] maxFrame = buildFrame(FrameCodec.HASH_NETSTREAM, 0x7788, maxPayload);
    assertEquivalentDecode("65535B 最大合法帧", framedCodec, maxFrame, maxFrame.length);

    // 6. DUMP 模式等价返回 Decoded.EMPTY
    assertEquivalentDecode("DUMP 模式", dumpCodec, inner, inner.length);
  }

  private static void assertEquivalentValidate(String label, byte[] buf, int offset, int avail) {
    FrameCodec.Verdict expected = FrameCodec.validate(buf, offset, avail);
    FrameCodec.Verdict actual = L051_FrameCodecBoundsGuard.safeValidate(buf, offset, avail);
    if (!expected.equals(actual)) {
      throw new AssertionError(label + " verdict 不一致: expected=" + expected + ", actual=" + actual);
    }
  }

  private static void assertEquivalentDecode(
      String label, FrameCodec codec, byte[] buf, int avail) {
    assertEquivalentValidate(label, buf, 0, avail);
    FrameCodec.Decoded expected = codec.tryDecode(buf, avail);
    FrameCodec.Decoded actual = L051_FrameCodecBoundsGuard.safeTryDecode(codec, buf, avail);
    if (expected.consumed() != actual.consumed()) {
      throw new AssertionError(label + " consumed 不一致");
    }
    if (expected.frame() == null && actual.frame() == null) {
      return;
    }
    if (expected.frame() == null || actual.frame() == null) {
      throw new AssertionError(label + " frame 存在性不一致");
    }
    if (expected.frame().opcode() != actual.frame().opcode()
        || !Arrays.equals(expected.frame().body(), actual.frame().body())) {
      throw new AssertionError(label + " opcode 或 body 不一致");
    }
  }

  private static void assertRejected(String label, FrameCodec.Verdict verdict) {
    if (verdict == null || verdict.ok() || !verdict.fatal()) {
      throw new AssertionError(label + " 应返回非 OK 的致命拒绝，实际: " + verdict);
    }
  }

  private static void assertEmptyDecoded(String label, FrameCodec.Decoded decoded) {
    if (decoded == null || decoded.frame() != null || decoded.consumed() != 0) {
      throw new AssertionError(label + " 应返回 Decoded.EMPTY，实际: " + decoded);
    }
  }

  private static byte[] buildFrame(int streamHash, int opcode, byte[] body) {
    int total = FrameCodec.HEADER_LEN + body.length;
    byte[] frame = new byte[total];
    writeU16(frame, 0, total);
    writeU16(frame, 2, streamHash);
    writeU16(frame, 4, opcode);
    System.arraycopy(body, 0, frame, FrameCodec.HEADER_LEN, body.length);
    return frame;
  }

  private static void writeU16(byte[] buf, int pos, int value) {
    buf[pos] = (byte) (value & 0xFF);
    buf[pos + 1] = (byte) ((value >>> 8) & 0xFF);
  }
}
