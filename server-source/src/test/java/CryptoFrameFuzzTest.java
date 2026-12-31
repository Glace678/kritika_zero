/* 【模块职责】对 L051_ContainerUnwrapGuard 执行 2,000 组随机 0x73DE 噪声帧、构造走私载荷与合法容器帧回归测试。
 * 【上游入口与下游输出】独立运行无头协议测试，加载内置 OpcodeRegistry 并验证走私阻断率 100%、合法解包率 100%。
 * 【线程模型与不变量】纯内存单线程确定性随机种子；断言失败直接抛 AssertionError 并以非零码退出。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L051_ContainerUnwrapGuard 时同步运行本测试确认无回归。
 */

import java.util.Arrays;
import java.util.Random;
import java.util.Set;
import java.util.function.IntPredicate;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeRegistry;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L051_ContainerUnwrapGuard;

public final class CryptoFrameFuzzTest {
  private static final int NOISE_FRAME_COUNT = 2000;
  private static final int PROBE5_OUTER_OPCODE = 0x1111;
  private static final int PROBE5_SMUGGLED_OPCODE = 0x945D;
  private static final int ALLOWED_INNER_OPCODE_A = 0x008D;
  private static final int ALLOWED_INNER_OPCODE_B = 0x0138;
  private static final int ALLOWED_OUTER_CONTAINER_OP = 0x0400;
  private static final Set<Integer> ALLOWED_INNER_SET =
      Set.of(ALLOWED_INNER_OPCODE_A, ALLOWED_INNER_OPCODE_B);
  private static final IntPredicate INNER_ALLOWLIST = ALLOWED_INNER_SET::contains;

  private static int passedChecks = 0;

  private CryptoFrameFuzzTest() {}

  public static void main(String[] args) {
    OpcodeRegistry opcodes = OpcodeRegistry.load();
    check(opcodes.contains(PROBE5_SMUGGLED_OPCODE), "0x945D must exist in bundled OpcodeRegistry");
    check(opcodes.contains(ALLOWED_INNER_OPCODE_A), "0x008D must exist in bundled OpcodeRegistry");
    check(opcodes.contains(ALLOWED_INNER_OPCODE_B), "0x0138 must exist in bundled OpcodeRegistry");

    verifyRandomNoiseFrames(opcodes);
    verifyProbe5CraftedSmuggling(opcodes);
    verifyArbitraryOffsetAndMalformedLengthSmuggling(opcodes);
    verifyWhitelistAndOuterGuardBoundaries(opcodes);
    verifyHeartbeatAndStandardFramesUnchanged(opcodes);
    verifyLegitimateStructuredContainers(opcodes);

    System.out.println(
        "PASS CryptoFrameFuzzTest: "
            + passedChecks
            + " checks passed (noiseFrames="
            + NOISE_FRAME_COUNT
            + ", smuggleSucceeded=0)");
  }

  private static void verifyRandomNoiseFrames(OpcodeRegistry opcodes) {
    Random rng = new Random(0x0051_0051L);
    int smuggleCount = 0;
    for (int i = 0; i < NOISE_FRAME_COUNT; i++) {
      int totalLen = 12 + rng.nextInt(181);
      byte[] frame = new byte[totalLen];
      rng.nextBytes(frame);
      writeU16Le(frame, 0, totalLen);
      writeU16Le(frame, 2, FrameCodec.HASH_COMPRESSED);
      int outerOp = readU16Le(frame, 4);
      if (outerOp == FrameCodec.OP_HEARTBEAT) {
        writeU16Le(frame, 4, 0x1111);
      }
      Packet unwrapped = L051_ContainerUnwrapGuard.safeUnwrap(frame, opcodes, INNER_ALLOWLIST);
      if (unwrapped != null) {
        smuggleCount++;
      }
    }
    check(
        smuggleCount == 0,
        "2,000 random 0x73DE noise frames must yield 0 unwrapped packets, got " + smuggleCount);
  }

  private static void verifyProbe5CraftedSmuggling(OpcodeRegistry opcodes) {
    byte[] probe5Payload = new byte[16];
    for (int i = 0; i < 10; i++) {
      probe5Payload[i] = (byte) (0xA0 + i);
    }
    probe5Payload[10] = (byte) 0xE0;
    probe5Payload[11] = (byte) 0x55;
    probe5Payload[12] = (byte) 0x5D;
    probe5Payload[13] = (byte) 0x94;
    probe5Payload[14] = (byte) 0xCA;
    probe5Payload[15] = (byte) 0xFE;

    byte[] probe5Frame =
        FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, PROBE5_OUTER_OPCODE, probe5Payload);

    Packet legacyUnwrapped = FrameCodec.unwrapContainer(probe5Frame);
    check(
        legacyUnwrapped != null && legacyUnwrapped.opcode() == PROBE5_SMUGGLED_OPCODE,
        "baseline FrameCodec.unwrapContainer reproduces PROBE-5 smuggle of 0x945D");

    Packet guardedStrict =
        L051_ContainerUnwrapGuard.safeUnwrap(probe5Frame, opcodes, INNER_ALLOWLIST);
    check(guardedStrict == null, "L051 guard must block PROBE-5 smuggled frame");

    Packet guardedEvenIfOpAllowed =
        L051_ContainerUnwrapGuard.safeUnwrap(
            probe5Frame, opcodes, op -> op == PROBE5_SMUGGLED_OPCODE);
    check(
        guardedEvenIfOpAllowed == null,
        "L051 guard must block PROBE-5 non-structured offset even if opcode were allowlisted");
  }

  private static void verifyArbitraryOffsetAndMalformedLengthSmuggling(OpcodeRegistry opcodes) {
    int[] forbiddenOffsets = {6, 7, 9, 11, 13, 14, 15, 16, 20};
    byte[] sampleBody = new byte[] {(byte) 0xCA, (byte) 0xFE};
    for (int magicOffset : forbiddenOffsets) {
      byte[] forged = buildContainerAtMagicOffset(
          PROBE5_OUTER_OPCODE, magicOffset, ALLOWED_INNER_OPCODE_A, sampleBody, true);
      Packet result = L051_ContainerUnwrapGuard.safeUnwrap(forged, opcodes, INNER_ALLOWLIST);
      check(
          result == null,
          "forbidden non-structured offset=" + magicOffset + " must be rejected");
    }

    int[] structuredOffsets = {8, 10, 12};
    for (int magicOffset : structuredOffsets) {
      byte[] badLenShort = buildContainerAtMagicOffset(
          ALLOWED_OUTER_CONTAINER_OP, magicOffset, ALLOWED_INNER_OPCODE_A, sampleBody, false);
      writeU16Le(badLenShort, magicOffset - 2, badLenShort.length - (magicOffset - 2) - 1);
      check(
          L051_ContainerUnwrapGuard.safeUnwrap(badLenShort, opcodes, INNER_ALLOWLIST) == null,
          "short innerTotalLen at offset=" + magicOffset + " must be rejected");

      byte[] badLenLong = buildContainerAtMagicOffset(
          ALLOWED_OUTER_CONTAINER_OP, magicOffset, ALLOWED_INNER_OPCODE_A, sampleBody, false);
      writeU16Le(badLenLong, magicOffset - 2, badLenLong.length - (magicOffset - 2) + 2);
      check(
          L051_ContainerUnwrapGuard.safeUnwrap(badLenLong, opcodes, INNER_ALLOWLIST) == null,
          "inflated innerTotalLen at offset=" + magicOffset + " must be rejected");

      byte[] badLenTooSmall = buildContainerAtMagicOffset(
          ALLOWED_OUTER_CONTAINER_OP, magicOffset, ALLOWED_INNER_OPCODE_A, sampleBody, false);
      writeU16Le(badLenTooSmall, magicOffset - 2, 4);
      check(
          L051_ContainerUnwrapGuard.safeUnwrap(badLenTooSmall, opcodes, INNER_ALLOWLIST) == null,
          "innerTotalLen < 6 at offset=" + magicOffset + " must be rejected");
    }
  }

  private static void verifyWhitelistAndOuterGuardBoundaries(OpcodeRegistry opcodes) {
    byte[] disallowedInner = buildContainerAtMagicOffset(
        ALLOWED_OUTER_CONTAINER_OP, 8, PROBE5_SMUGGLED_OPCODE, new byte[] {1, 2}, true);
    check(
        L051_ContainerUnwrapGuard.safeUnwrap(disallowedInner, opcodes, INNER_ALLOWLIST) == null,
        "disallowed inner opcode 0x945D at structured offset must be rejected");

    byte[] unregisteredInner = buildContainerAtMagicOffset(
        ALLOWED_OUTER_CONTAINER_OP, 8, 0xFFFF, new byte[] {1, 2}, true);
    check(
        L051_ContainerUnwrapGuard.safeUnwrap(unregisteredInner, opcodes, op -> true) == null,
        "unregistered inner opcode must be rejected even with permissive predicate");

    byte[] validFrame = buildContainerAtMagicOffset(
        ALLOWED_OUTER_CONTAINER_OP, 8, ALLOWED_INNER_OPCODE_A, new byte[] {9, 8}, true);
    byte[] badOuterLen = Arrays.copyOf(validFrame, validFrame.length);
    writeU16Le(badOuterLen, 0, badOuterLen.length + 4);
    check(
        L051_ContainerUnwrapGuard.safeUnwrap(badOuterLen, opcodes, INNER_ALLOWLIST) == null,
        "outer totalLength mismatch must be rejected");

    check(
        L051_ContainerUnwrapGuard.safeUnwrap(
                validFrame, opcodes, outer -> outer == 0x2222, INNER_ALLOWLIST)
            == null,
        "disallowed outer container opcode must be rejected");

    check(
        L051_ContainerUnwrapGuard.safeUnwrap(null, opcodes, INNER_ALLOWLIST) == null,
        "null frame must return null");
    check(
        L051_ContainerUnwrapGuard.safeUnwrap(new byte[11], opcodes, INNER_ALLOWLIST) == null,
        "frame shorter than 12 bytes must return null");
    check(
        L051_ContainerUnwrapGuard.safeUnwrap(validFrame, null, INNER_ALLOWLIST) == null,
        "null OpcodeRegistry must fail closed");
    check(
        L051_ContainerUnwrapGuard.safeUnwrap(validFrame, opcodes, null) == null,
        "null inner allowlist must fail closed");
  }

  private static void verifyHeartbeatAndStandardFramesUnchanged(OpcodeRegistry opcodes) {
    byte[] hbShort =
        FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[0]);
    check(FrameCodec.isHeartbeat(hbShort), "6B 0x73DE/0x0237 must remain heartbeat");
    check(
        L051_ContainerUnwrapGuard.safeUnwrap(hbShort, opcodes, INNER_ALLOWLIST) == null,
        "6B heartbeat must skip unwrap");

    byte[] hbWithInnerLikeBody = buildContainerAtMagicOffset(
        FrameCodec.OP_HEARTBEAT, 8, ALLOWED_INNER_OPCODE_A, new byte[] {1, 2, 3}, true);
    check(FrameCodec.isHeartbeat(hbWithInnerLikeBody), "long 0x73DE/0x0237 must remain heartbeat");
    check(
        L051_ContainerUnwrapGuard.safeUnwrap(hbWithInnerLikeBody, opcodes, INNER_ALLOWLIST) == null,
        "heartbeat frame must never be unwrapped even if body resembles inner frame");

    byte[] normalFrame =
        FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, ALLOWED_INNER_OPCODE_A, new byte[16]);
    check(
        L051_ContainerUnwrapGuard.safeUnwrap(normalFrame, opcodes, INNER_ALLOWLIST) == null,
        "standard 0x55E0 frame must not be unwrapped as container");
  }

  private static void verifyLegitimateStructuredContainers(OpcodeRegistry opcodes) {
    int[] structuredOffsets = {8, 10, 12};
    byte[][] bodies = {new byte[0], new byte[] {0x11, 0x22}, new byte[64]};
    for (int i = 0; i < bodies[2].length; i++) {
      bodies[2][i] = (byte) (i * 3 + 1);
    }

    for (int magicOffset : structuredOffsets) {
      for (byte[] body : bodies) {
        byte[] frame = buildContainerAtMagicOffset(
            ALLOWED_OUTER_CONTAINER_OP, magicOffset, ALLOWED_INNER_OPCODE_B, body, true);
        Packet unwrapped =
            L051_ContainerUnwrapGuard.safeUnwrap(
                frame, opcodes, outer -> outer == ALLOWED_OUTER_CONTAINER_OP, INNER_ALLOWLIST);
        check(
            unwrapped != null,
            "legitimate structured container at offset="
                + magicOffset
                + " bodyLen="
                + body.length
                + " must unwrap");
        check(
            unwrapped.opcode() == ALLOWED_INNER_OPCODE_B,
            "unwrapped opcode must equal 0x0138");
        check(
            Arrays.equals(unwrapped.body(), body),
            "unwrapped body bytes must match exactly");
      }
    }
  }

  private static byte[] buildContainerAtMagicOffset(
      int outerOpcode, int magicOffset, int innerOpcode, byte[] innerBody, boolean validInnerLen) {
    int totalLen = magicOffset + 4 + innerBody.length;
    byte[] frame = new byte[totalLen];
    writeU16Le(frame, 0, totalLen);
    writeU16Le(frame, 2, FrameCodec.HASH_COMPRESSED);
    writeU16Le(frame, 4, outerOpcode);
    if (validInnerLen && magicOffset - 2 >= FrameCodec.HEADER_LEN) {
      writeU16Le(frame, magicOffset - 2, totalLen - (magicOffset - 2));
    }
    frame[magicOffset] = (byte) 0xE0;
    frame[magicOffset + 1] = (byte) 0x55;
    writeU16Le(frame, magicOffset + 2, innerOpcode);
    if (innerBody.length > 0) {
      System.arraycopy(innerBody, 0, frame, magicOffset + 4, innerBody.length);
    }
    return frame;
  }

  private static void writeU16Le(byte[] buf, int pos, int value) {
    buf[pos] = (byte) (value & 0xFF);
    buf[pos + 1] = (byte) ((value >>> 8) & 0xFF);
  }

  private static int readU16Le(byte[] buf, int pos) {
    return (buf[pos] & 0xFF) | ((buf[pos + 1] & 0xFF) << 8);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("CryptoFrameFuzzTest failed: " + message);
    }
    passedChecks++;
  }
}
