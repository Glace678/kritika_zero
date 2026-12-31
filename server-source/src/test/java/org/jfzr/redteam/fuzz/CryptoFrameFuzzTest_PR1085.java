/* 【模块职责】验证 L051_FrameCodecBoundsGuard_PR1085 的越界防护、防溢出、防静默补零与原版合法帧等价性。
 * 【上游入口与下游输出】独立运行无外部资产模糊与回归测试，输出校验计数；不依赖数据库、网络或静态资源。
 * 【线程模型与不变量】纯内存单线程确定性测试；2,500 组畸形头与越界参数必须 0 NPE/AIOOBE 且 0 静默零填充。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 FrameCodec 或 L051_FrameCodecBoundsGuard_PR1085 时同步运行本测试。
 */

package org.jfzr.redteam.fuzz;

import java.util.Arrays;
import java.util.Random;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L051_FrameCodecBoundsGuard_PR1085;

public final class CryptoFrameFuzzTest_PR1085 {
  private static final int MALFORMED_FUZZ_CASES = 2500;
  private static final int[] KNOWN_STREAMS = {
    FrameCodec.HASH_NETSTREAM, FrameCodec.HASH_COMPRESSED, FrameCodec.HASH_ADDITIONAL
  };
  private static final int[] EDGE_DECLARED_LENGTHS = {
    0, 1, 2, 3, 4, 5, 0x7FFFFFFF, 0x80000000, 0xFFFFFFFF
  };

  private CryptoFrameFuzzTest_PR1085() {}

  public static void main(String[] args) {
    FrameCodec framedCodec = new FrameCodec(FrameCodec.Mode.FRAMED, 0);
    FrameCodec dumpCodec = new FrameCodec(FrameCodec.Mode.DUMP, 0);

    verifyNullAndNegativeBounds(framedCodec);
    verifyIntegerOverflowBounds(framedCodec);
    verifyShortArrayDeclaredLongFrame(framedCodec);
    verifyMalformedHeaderFuzzBatch(framedCodec);
    verifyValidFramesEquivalence(framedCodec, dumpCodec);

    System.out.println(
        "L051_CryptoFrameFuzzTest: all checks passed (malformed_fuzz="
            + MALFORMED_FUZZ_CASES
            + ", npe=0, aioobe=0, silent_zero_pad=0)");
  }

  private static void verifyNullAndNegativeBounds(FrameCodec codec) {
    assertFatalReject("null avail=0", L051_FrameCodecBoundsGuard_PR1085.safeValidate(null, 0, 0));
    assertFatalReject("null avail=6", L051_FrameCodecBoundsGuard_PR1085.safeValidate(null, 0, 6));
    assertFatalReject("null avail=16", L051_FrameCodecBoundsGuard_PR1085.safeValidate(null, 0, 16));
    assertFatalReject("null neg offset", L051_FrameCodecBoundsGuard_PR1085.safeValidate(null, -1, 6));
    assertEmptyDecoded("decode null 0", L051_FrameCodecBoundsGuard_PR1085.safeTryDecode(codec, null, 0));
    assertEmptyDecoded("decode null 16", L051_FrameCodecBoundsGuard_PR1085.safeTryDecode(codec, null, 16));

    byte[] sample = buildRawFrame(16, FrameCodec.HASH_NETSTREAM, 0x1234, 16);
    assertEmptyDecoded(
        "decode null codec", L051_FrameCodecBoundsGuard_PR1085.safeTryDecode(null, sample, sample.length));
    assertFatalReject("offset=-1", L051_FrameCodecBoundsGuard_PR1085.safeValidate(sample, -1, 6));
    assertFatalReject(
        "offset=MIN_VALUE", L051_FrameCodecBoundsGuard_PR1085.safeValidate(sample, Integer.MIN_VALUE, 6));
    assertFatalReject("avail=-1", L051_FrameCodecBoundsGuard_PR1085.safeValidate(sample, 0, -1));
    assertFatalReject(
        "avail=MIN_VALUE", L051_FrameCodecBoundsGuard_PR1085.safeValidate(sample, 0, Integer.MIN_VALUE));
    assertFatalReject("offset>len", L051_FrameCodecBoundsGuard_PR1085.safeValidate(sample, 17, 0));
    assertEmptyDecoded("decode avail=-1", L051_FrameCodecBoundsGuard_PR1085.safeTryDecode(codec, sample, -1));
  }

  private static void verifyIntegerOverflowBounds(FrameCodec codec) {
    byte[] buf = buildRawFrame(16, FrameCodec.HASH_NETSTREAM, 0x2222, 16);
    int[][] overflowPairs = {
      {1, Integer.MAX_VALUE},
      {6, Integer.MAX_VALUE},
      {Integer.MAX_VALUE, 1},
      {Integer.MAX_VALUE, 6},
      {Integer.MAX_VALUE, Integer.MAX_VALUE},
      {4, Integer.MAX_VALUE - 2}
    };
    for (int[] pair : overflowPairs) {
      String label = "overflow offset=" + pair[0] + " avail=" + pair[1];
      assertFatalReject(
          label, L051_FrameCodecBoundsGuard_PR1085.safeValidate(buf, pair[0], pair[1]));
    }
    assertEmptyDecoded(
        "decode avail=MAX_VALUE",
        L051_FrameCodecBoundsGuard_PR1085.safeTryDecode(codec, buf, Integer.MAX_VALUE));
  }

  private static void verifyShortArrayDeclaredLongFrame(FrameCodec codec) {
    int[] declaredLengths = {16, 64, 1024, FrameCodec.MAX_FRAME_U16};
    for (int declared : declaredLengths) {
      byte[] shortFrame6B = buildRawFrame(declared, FrameCodec.HASH_NETSTREAM, 0x3333, 6);
      assertFatalReject(
          "6B array declaring " + declared + "B with avail=" + declared,
          L051_FrameCodecBoundsGuard_PR1085.safeValidate(shortFrame6B, 0, declared));
      assertEmptyDecoded(
          "decode 6B array declaring " + declared + "B (no silent zero pad)",
          L051_FrameCodecBoundsGuard_PR1085.safeTryDecode(codec, shortFrame6B, declared));

      FrameCodec.Verdict incomplete =
          L051_FrameCodecBoundsGuard_PR1085.safeValidate(shortFrame6B, 0, 6);
      if (incomplete.reject() != FrameCodec.Reject.INCOMPLETE) {
        throw new AssertionError("expected INCOMPLETE for 6B buffer declaring " + declared);
      }
      assertEmptyDecoded(
          "decode incomplete 6B array declaring " + declared + "B",
          L051_FrameCodecBoundsGuard_PR1085.safeTryDecode(codec, shortFrame6B, 6));
    }

    byte[] tenBytes = new byte[10];
    assertFatalReject(
        "offset=5 avail=6 on 10B array",
        L051_FrameCodecBoundsGuard_PR1085.safeValidate(tenBytes, 5, 6));
  }

  private static void verifyMalformedHeaderFuzzBatch(FrameCodec codec) {
    Random rng = new Random(2026051L);
    int npeCount = 0;
    int aioobeCount = 0;
    int otherExCount = 0;
    int silentZeroPadCount = 0;

    for (int i = 0; i < MALFORMED_FUZZ_CASES; i++) {
      FuzzVector vec = nextMalformedVector(rng, i);
      try {
        FrameCodec.Verdict verdict =
            L051_FrameCodecBoundsGuard_PR1085.safeValidate(vec.frame, vec.offset, vec.available);
        FrameCodec.Decoded decoded =
            L051_FrameCodecBoundsGuard_PR1085.safeTryDecode(codec, vec.frame, vec.available);
        if (isSilentZeroPad(vec, decoded)) {
          silentZeroPadCount++;
        }
        if (verdict.ok() && (vec.frame == null || vec.offset < 0 || vec.available < 0)) {
          throw new AssertionError("illegal vector accepted at case " + i);
        }
      } catch (NullPointerException e) {
        npeCount++;
      } catch (ArrayIndexOutOfBoundsException e) {
        aioobeCount++;
      } catch (RuntimeException e) {
        otherExCount++;
      }
    }

    if (npeCount != 0 || aioobeCount != 0 || otherExCount != 0 || silentZeroPadCount != 0) {
      throw new AssertionError(
          "fuzz invariants violated: npe="
              + npeCount
              + ", aioobe="
              + aioobeCount
              + ", otherEx="
              + otherExCount
              + ", silentZeroPad="
              + silentZeroPadCount);
    }
  }

  private static boolean isSilentZeroPad(FuzzVector vec, FrameCodec.Decoded decoded) {
    if (decoded.frame() == null) {
      return false;
    }
    int frameLen = decoded.consumed();
    return vec.frame == null || frameLen > vec.frame.length || frameLen < FrameCodec.MIN_FRAME;
  }

  private static FuzzVector nextMalformedVector(Random rng, int index) {
    int declared =
        index < EDGE_DECLARED_LENGTHS.length * 100
            ? EDGE_DECLARED_LENGTHS[index % EDGE_DECLARED_LENGTHS.length]
            : rng.nextInt();
    int mode = index % 6;
    if (mode == 0) {
      return new FuzzVector(null, rng.nextInt(16) - 4, declared);
    }
    int actualLen = mode == 1 ? 6 : rng.nextInt(32);
    int stream = KNOWN_STREAMS[index % KNOWN_STREAMS.length];
    byte[] frame = buildRawFrame(declared, stream, rng.nextInt(0x10000), actualLen);
    if (mode == 2) {
      return new FuzzVector(frame, -1 - rng.nextInt(16), Math.max(6, actualLen));
    }
    if (mode == 3) {
      return new FuzzVector(frame, 1 + rng.nextInt(8), Integer.MAX_VALUE);
    }
    if (mode == 4) {
      int fakeAvail = actualLen + 1 + rng.nextInt(128);
      return new FuzzVector(frame, 0, fakeAvail);
    }
    int offset = rng.nextInt(actualLen + 5);
    int avail = (index % 3 == 0) ? declared : rng.nextInt(actualLen + 20) - 5;
    return new FuzzVector(frame, offset, avail);
  }

  private static void verifyValidFramesEquivalence(FrameCodec framedCodec, FrameCodec dumpCodec) {
    for (int stream : KNOWN_STREAMS) {
      byte[] emptyBodyFrame = buildValidFrame(stream, 0x0567, new byte[0]);
      assertValidateEquivalent(emptyBodyFrame, 0, emptyBodyFrame.length);
      FrameCodec.Decoded d1 =
          L051_FrameCodecBoundsGuard_PR1085.safeTryDecode(framedCodec, emptyBodyFrame, 6);
      FrameCodec.Decoded d2 =
          L051_FrameCodecBoundsGuard_PR1085.safeTryDecode(framedCodec, emptyBodyFrame, 6);
      FrameCodec.Decoded stock = framedCodec.tryDecode(emptyBodyFrame, 6);
      assertDecodedEquivalent(stock, d1);
      if (d1.frame().body() != d2.frame().body() || d1.frame().body().length != 0) {
        throw new AssertionError("totalLength==6 must reuse EMPTY_BODY singleton");
      }

      byte[] payload = new byte[] {0x11, 0x22, 0x33, 0x44, (byte) 0xAA, (byte) 0xFF};
      byte[] normalFrame = buildValidFrame(stream, 0x1234, payload);
      assertValidateEquivalent(normalFrame, 0, normalFrame.length);
      assertDecodedEquivalent(
          framedCodec.tryDecode(normalFrame, normalFrame.length),
          L051_FrameCodecBoundsGuard_PR1085.safeTryDecode(framedCodec, normalFrame, normalFrame.length));
      assertEmptyDecoded(
          "DUMP mode returns EMPTY",
          L051_FrameCodecBoundsGuard_PR1085.safeTryDecode(dumpCodec, normalFrame, normalFrame.length));
    }

    byte[] maxBody = new byte[FrameCodec.MAX_FRAME_U16 - FrameCodec.HEADER_LEN];
    maxBody[0] = 0x5A;
    maxBody[maxBody.length - 1] = 0x7E;
    byte[] maxFrame = buildValidFrame(FrameCodec.HASH_NETSTREAM, 0x9999, maxBody);
    assertValidateEquivalent(maxFrame, 0, maxFrame.length);
    assertDecodedEquivalent(
        framedCodec.tryDecode(maxFrame, maxFrame.length),
        L051_FrameCodecBoundsGuard_PR1085.safeTryDecode(framedCodec, maxFrame, maxFrame.length));

    verifyOffsetAndPartialEquivalence();
  }

  private static void verifyOffsetAndPartialEquivalence() {
    byte[] largeAcc = new byte[70000];
    byte[] inner = buildValidFrame(FrameCodec.HASH_COMPRESSED, 0x0237, new byte[] {1, 2, 3, 4});
    System.arraycopy(inner, 0, largeAcc, 32, inner.length);
    assertValidateEquivalent(largeAcc, 32, largeAcc.length - 32);
    assertValidateEquivalent(new byte[3], 0, 3);
    assertValidateEquivalent(new byte[0], 0, 0);

    byte[] badStream = buildRawFrame(10, 0x1234, 0x0001, 10);
    assertValidateEquivalent(badStream, 0, badStream.length);

    byte[] tinyLen = buildRawFrame(5, FrameCodec.HASH_NETSTREAM, 0x0001, 6);
    assertValidateEquivalent(tinyLen, 0, tinyLen.length);
  }

  private static byte[] buildValidFrame(int streamHash, int opcode, byte[] body) {
    return FrameCodec.assemble(streamHash, opcode, FrameCodec.tail(opcode, body));
  }

  private static byte[] buildRawFrame(int declaredLen, int streamHash, int opcode, int actualLen) {
    byte[] buf = new byte[actualLen];
    if (actualLen >= 2) {
      buf[0] = (byte) (declaredLen & 0xFF);
      buf[1] = (byte) ((declaredLen >>> 8) & 0xFF);
    }
    if (actualLen >= 4) {
      buf[2] = (byte) (streamHash & 0xFF);
      buf[3] = (byte) ((streamHash >>> 8) & 0xFF);
    }
    if (actualLen >= 6) {
      buf[4] = (byte) (opcode & 0xFF);
      buf[5] = (byte) ((opcode >>> 8) & 0xFF);
    }
    return buf;
  }

  private static void assertValidateEquivalent(byte[] buf, int offset, int available) {
    FrameCodec.Verdict expected = FrameCodec.validate(buf, offset, available);
    FrameCodec.Verdict actual = L051_FrameCodecBoundsGuard_PR1085.safeValidate(buf, offset, available);
    if (!expected.equals(actual)) {
      throw new AssertionError("Verdict mismatch: expected=" + expected + ", actual=" + actual);
    }
  }

  private static void assertDecodedEquivalent(
      FrameCodec.Decoded expected, FrameCodec.Decoded actual) {
    if (expected.consumed() != actual.consumed()) {
      throw new AssertionError(
          "consumed mismatch: expected=" + expected.consumed() + ", actual=" + actual.consumed());
    }
    Packet ep = expected.frame();
    Packet ap = actual.frame();
    if (ep == null && ap == null) {
      return;
    }
    if (ep == null || ap == null || ep.opcode() != ap.opcode() || !Arrays.equals(ep.body(), ap.body())) {
      throw new AssertionError("Packet mismatch: expected=" + ep + ", actual=" + ap);
    }
  }

  private static void assertFatalReject(String label, FrameCodec.Verdict verdict) {
    if (verdict == null || verdict.ok() || !verdict.fatal()) {
      throw new AssertionError(label + ": expected fatal reject, got " + verdict);
    }
  }

  private static void assertEmptyDecoded(String label, FrameCodec.Decoded decoded) {
    if (decoded == null || decoded.frame() != null || decoded.consumed() != 0) {
      throw new AssertionError(label + ": expected Decoded.EMPTY, got " + decoded);
    }
  }

  private record FuzzVector(byte[] frame, int offset, int available) {}
}
