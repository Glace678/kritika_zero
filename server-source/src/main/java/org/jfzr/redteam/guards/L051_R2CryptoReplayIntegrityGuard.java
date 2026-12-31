/* 【模块职责】统一整合 S-box 密文重放窗口检测与解密后结构化帧完整性校验的独立防线胶囊。
 * 【上游入口与下游输出】ConnectionHandler.pump 传入加密器、OpcodeRegistry 与入站帧缓冲，原地解密并输出 ALLOW/REJECT_CLOSE 决策。
 * 【线程模型与不变量】无状态纯函数 + 原子时间窗限频告警，热路径零额外数组拷贝、零 INFO 日志；仅接受原版 2B+2B+2B 线格式与偏移 6 结构化容器。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整规则后运行本类 main 自测与 org.jfzr.redteam.fuzz.L051_R2CryptoReplayFuzzTest。
 */

package org.jfzr.redteam.guards;

import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.crypto.ICryptor;
import org.jfzr.crypto.IdentityCryptor;
import org.jfzr.crypto.ReplayDetectedException;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L051_R2CryptoReplayIntegrityGuard {
  private static final Logger log =
      LoggerFactory.getLogger(L051_R2CryptoReplayIntegrityGuard.class);
  private static final long WARN_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(5);
  private static final int CONTAINER_MIN_LEN = FrameCodec.HEADER_LEN * 2;
  private static final AtomicLong LAST_WARN_NANOS = new AtomicLong(0L);
  private static final AtomicLong SUPPRESSED_WARNINGS = new AtomicLong(0L);

  private L051_R2CryptoReplayIntegrityGuard() {}

  public enum Decision {
    ALLOW,
    REJECT_CLOSE
  }

  public enum Reason {
    OK,
    HEARTBEAT_OK,
    ADDITIONAL_HEADER_OK,
    CONTAINER_INNER_OK,
    NULL_FRAME,
    INVALID_FRAME_BOUNDS,
    FRAME_LENGTH_MISMATCH,
    UNKNOWN_STREAM_HASH,
    NULL_REGISTRY,
    NULL_CRYPTOR,
    NON_SBOX_CRYPTOR_REJECTED,
    INVALID_CRYPTOR_DIRECTION,
    REPLAY_DETECTED,
    DECODE_FAILED,
    UNKNOWN_OPCODE_ENCRYPTED,
    UNKNOWN_OPCODE_PLAINTEXT,
    INVALID_CONTAINER_FRAME
  }

  public record Evaluation(
      Decision decision, Reason reason, int streamHash, int opcode, int frameLength) {
    public boolean isAllowed() {
      return this.decision == Decision.ALLOW;
    }

    public boolean shouldClose() {
      return this.decision == Decision.REJECT_CLOSE;
    }
  }

  /**
   * 统一 1 行接线入口：前置边界与明文头校验 -> SboxCryptor 原地重放窗口解密 -> 解密后结构化帧完整性校验。
   */
  public static Evaluation decodeAndVerifyInPlace(
      ICryptor cryptor,
      OpcodeRegistry opcodes,
      byte[] frameBytes,
      int frameLength,
      boolean cryptEnabled) {
    Evaluation preCheck = validateFrameHeader(frameBytes, frameLength);
    if (preCheck != null) {
      return preCheck;
    }
    int streamHash = FrameCodec.peekStreamHash(frameBytes);
    if (cryptEnabled) {
      Evaluation decryptFailure = decryptCheckedInPlace(cryptor, frameBytes, frameLength, streamHash);
      if (decryptFailure != null) {
        return decryptFailure;
      }
    }
    return verifyDecodedFrame(opcodes, frameBytes, frameLength, streamHash, cryptEnabled);
  }

  private static Evaluation validateFrameHeader(byte[] frameBytes, int frameLength) {
    if (frameBytes == null) {
      return rejectAndLog(Reason.NULL_FRAME, 0, -1, frameLength);
    }
    if (frameLength < FrameCodec.MIN_FRAME
        || frameLength > frameBytes.length
        || frameLength > FrameCodec.MAX_FRAME_U16) {
      return rejectAndLog(Reason.INVALID_FRAME_BOUNDS, 0, -1, frameLength);
    }
    int declaredLength = FrameCodec.peekTotalLength(frameBytes);
    int streamHash = FrameCodec.peekStreamHash(frameBytes);
    if (declaredLength != frameLength) {
      return rejectAndLog(Reason.FRAME_LENGTH_MISMATCH, streamHash, -1, frameLength);
    }
    if (!FrameCodec.isKnownStreamHash(streamHash)) {
      return rejectAndLog(Reason.UNKNOWN_STREAM_HASH, streamHash, -1, frameLength);
    }
    return null;
  }

  private static Evaluation decryptCheckedInPlace(
      ICryptor cryptor, byte[] frameBytes, int frameLength, int streamHash) {
    if (cryptor == null) {
      return rejectAndLog(Reason.NULL_CRYPTOR, streamHash, -1, frameLength);
    }
    if (!(cryptor instanceof SboxCryptor sbox)) {
      return rejectAndLog(Reason.NON_SBOX_CRYPTOR_REJECTED, streamHash, -1, frameLength);
    }
    if (!sbox.isDecodeDirection()) {
      return rejectAndLog(Reason.INVALID_CRYPTOR_DIRECTION, streamHash, -1, frameLength);
    }
    int cipherLength = frameLength - FrameCodec.CRYPT_OFFSET;
    try {
      sbox.decodeFrameCheckedInPlace(frameBytes, FrameCodec.CRYPT_OFFSET, cipherLength);
      return null;
    } catch (ReplayDetectedException replay) {
      return rejectAndLog(Reason.REPLAY_DETECTED, streamHash, -1, frameLength);
    } catch (IllegalStateException | IllegalArgumentException | IndexOutOfBoundsException failure) {
      return rejectAndLog(Reason.DECODE_FAILED, streamHash, -1, frameLength);
    }
  }

  private static Evaluation verifyDecodedFrame(
      OpcodeRegistry opcodes,
      byte[] frameBytes,
      int frameLength,
      int streamHash,
      boolean cryptEnabled) {
    if (FrameCodec.peekTotalLength(frameBytes) != frameLength) {
      return rejectAndLog(Reason.FRAME_LENGTH_MISMATCH, streamHash, -1, frameLength);
    }
    int opcode = FrameCodec.peekOpcode(frameBytes);
    if (streamHash == FrameCodec.HASH_COMPRESSED && opcode == FrameCodec.OP_HEARTBEAT) {
      return allow(Reason.HEARTBEAT_OK, streamHash, opcode, frameLength);
    }
    if (streamHash == FrameCodec.HASH_ADDITIONAL) {
      return allow(Reason.ADDITIONAL_HEADER_OK, streamHash, opcode, frameLength);
    }
    if (opcodes == null) {
      return rejectAndLog(Reason.NULL_REGISTRY, streamHash, opcode, frameLength);
    }
    if (streamHash == FrameCodec.HASH_COMPRESSED) {
      return verifyStructuredContainer(opcodes, frameBytes, frameLength, streamHash, opcode);
    }
    if (opcodes.contains(opcode)) {
      return allow(Reason.OK, streamHash, opcode, frameLength);
    }
    Reason reason =
        cryptEnabled ? Reason.UNKNOWN_OPCODE_ENCRYPTED : Reason.UNKNOWN_OPCODE_PLAINTEXT;
    return rejectAndLog(reason, streamHash, opcode, frameLength);
  }

  /**
   * 仅允许固定偏移 6 且内层总长恰好等于 frameLength - 6 的 0x55E0 结构化容器帧，彻底杜绝任意偏移扫描。
   */
  private static Evaluation verifyStructuredContainer(
      OpcodeRegistry opcodes,
      byte[] frameBytes,
      int frameLength,
      int streamHash,
      int outerOpcode) {
    if (frameLength < CONTAINER_MIN_LEN) {
      return rejectAndLog(Reason.INVALID_CONTAINER_FRAME, streamHash, outerOpcode, frameLength);
    }
    int innerStart = FrameCodec.HEADER_LEN;
    int innerTotalLen = readU16Le(frameBytes, innerStart);
    int innerStreamHash = readU16Le(frameBytes, innerStart + 2);
    int innerOpcode = readU16Le(frameBytes, innerStart + 4);
    int expectedInnerLen = frameLength - innerStart;
    if (innerTotalLen < FrameCodec.HEADER_LEN
        || innerTotalLen != expectedInnerLen
        || innerStreamHash != FrameCodec.HASH_NETSTREAM
        || !opcodes.contains(innerOpcode)) {
      return rejectAndLog(Reason.INVALID_CONTAINER_FRAME, streamHash, outerOpcode, frameLength);
    }
    return allow(Reason.CONTAINER_INNER_OK, streamHash, innerOpcode, frameLength);
  }

  private static int readU16Le(byte[] data, int offset) {
    return (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8);
  }

  private static Evaluation allow(Reason reason, int streamHash, int opcode, int frameLength) {
    return new Evaluation(Decision.ALLOW, reason, streamHash, opcode, frameLength);
  }

  private static Evaluation rejectAndLog(
      Reason reason, int streamHash, int opcode, int frameLength) {
    logRateLimitedAnomaly(reason, streamHash, opcode, frameLength);
    return new Evaluation(Decision.REJECT_CLOSE, reason, streamHash, opcode, frameLength);
  }

  private static void logRateLimitedAnomaly(
      Reason reason, int streamHash, int opcode, int frameLength) {
    long now = System.nanoTime();
    long prev = LAST_WARN_NANOS.get();
    if (prev != 0L && now - prev < WARN_INTERVAL_NANOS) {
      SUPPRESSED_WARNINGS.incrementAndGet();
      return;
    }
    if (!LAST_WARN_NANOS.compareAndSet(prev, now)) {
      SUPPRESSED_WARNINGS.incrementAndGet();
      return;
    }
    long suppressed = SUPPRESSED_WARNINGS.getAndSet(0L);
    log.warn(
        "[L051-R2] 拦截异常加密/重放帧 reason={} stream=0x{} op=0x{} frameLen={} suppressed={}",
        reason,
        String.format("%04X", streamHash & 0xFFFF),
        opcode < 0 ? "NONE" : String.format("%04X", opcode & 0xFFFF),
        frameLength,
        suppressed);
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L051_R2CryptoReplayIntegrityGuard self-test failed: " + message);
    }
  }

  private static int findUnregisteredOpcode(OpcodeRegistry registry) {
    for (int candidate = 0xFFFF; candidate >= 0; candidate--) {
      if (!registry.contains(candidate) && candidate != FrameCodec.OP_HEARTBEAT) {
        return candidate;
      }
    }
    throw new IllegalStateException("No unregistered opcode available");
  }

  public static void main(String[] args) {
    OpcodeRegistry registry = OpcodeRegistry.load();
    int validOp = registry.all().keySet().iterator().next();
    int invalidOp = findUnregisteredOpcode(registry);
    int key = 0x12345678;

    verifyEncryptedRoundTripAndReplay(registry, validOp, key);
    verifyHeartbeatAndAdditionalHeader(registry, key);
    verifyStructuredContainerRules(registry, validOp, invalidOp);
    verifyDowngradeAndMalformedRejections(registry, validOp, invalidOp, key);

    System.out.println("L051_R2CryptoReplayIntegrityGuard self-test: ALL PASSED");
  }

  private static int findStartRowCycleLength(int key) {
    int startRow = SboxCryptor.rowOf(key);
    for (int cipherLen = 4; cipherLen <= 1024; cipherLen++) {
      if (SboxCryptor.rowOf(key + cipherLen) == startRow) {
        return cipherLen;
      }
    }
    throw new IllegalStateException("No startRow cycle found within 1024 bytes");
  }

  private static void verifyEncryptedRoundTripAndReplay(
      OpcodeRegistry registry, int validOp, int key) {
    int cipherLen = findStartRowCycleLength(key);
    byte[] body = new byte[cipherLen - 2];
    for (int i = 0; i < body.length; i++) {
      body[i] = (byte) (i * 31 + 7);
    }
    byte[] plain = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, validOp, body);
    byte[] wire = plain.clone();
    SboxCryptor.forServerDownlink(key).encodeInPlace(wire, 4, wire.length - 4);

    SboxCryptor uplink = SboxCryptor.forClientUplinkWithReplayWindow(key);
    byte[] first = wire.clone();
    Evaluation ok = decodeAndVerifyInPlace(uplink, registry, first, first.length, true);
    assertTrue(ok.isAllowed() && ok.reason() == Reason.OK, "valid encrypted frame must pass");
    assertTrue(Arrays.equals(plain, first), "in-place decrypted frame must match plaintext");

    byte[] replay = wire.clone();
    Evaluation replayed = decodeAndVerifyInPlace(uplink, registry, replay, replay.length, true);
    assertTrue(
        replayed.shouldClose() && replayed.reason() == Reason.REPLAY_DETECTED,
        "exact ciphertext replay at same startRow must trigger REPLAY_DETECTED");
  }

  private static void verifyHeartbeatAndAdditionalHeader(OpcodeRegistry registry, int key) {
    SboxCryptor enc = SboxCryptor.forServerDownlink(key);
    SboxCryptor dec = SboxCryptor.forClientUplinkWithReplayWindow(key);
    for (int i = 0; i < 4; i++) {
      byte[] hb = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[0]);
      enc.encodeInPlace(hb, 4, hb.length - 4);
      Evaluation eval = decodeAndVerifyInPlace(dec, registry, hb, hb.length, true);
      assertTrue(eval.isAllowed() && eval.reason() == Reason.HEARTBEAT_OK, "heartbeat must pass");
    }
    byte[] extra = FrameCodec.packetBuffer(FrameCodec.HASH_ADDITIONAL, 0x0001, new byte[] {1, 2, 3, 4});
    enc.encodeInPlace(extra, 4, extra.length - 4);
    Evaluation extraEval = decodeAndVerifyInPlace(dec, registry, extra, extra.length, true);
    assertTrue(
        extraEval.isAllowed() && extraEval.reason() == Reason.ADDITIONAL_HEADER_OK,
        "0xFCAA additional header must pass");
  }

  private static void verifyStructuredContainerRules(
      OpcodeRegistry registry, int validOp, int invalidOp) {
    byte[] inner = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, validOp, new byte[] {9, 8, 7});
    byte[] validContainer = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, invalidOp, inner);
    Evaluation ok = decodeAndVerifyInPlace(null, registry, validContainer, validContainer.length, false);
    assertTrue(
        ok.isAllowed() && ok.reason() == Reason.CONTAINER_INNER_OK && ok.opcode() == validOp,
        "offset-6 structured 0x73DE container must pass");

    byte[] smuggleBody = new byte[16];
    smuggleBody[10] = (byte) 0xE0;
    smuggleBody[11] = (byte) 0x55;
    smuggleBody[12] = (byte) (validOp & 0xFF);
    smuggleBody[13] = (byte) ((validOp >>> 8) & 0xFF);
    byte[] smuggle = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, invalidOp, smuggleBody);
    Evaluation blocked = decodeAndVerifyInPlace(null, registry, smuggle, smuggle.length, false);
    assertTrue(
        blocked.shouldClose() && blocked.reason() == Reason.INVALID_CONTAINER_FRAME,
        "arbitrary-offset 0xE0 0x55 smuggle must be rejected");
  }

  private static void verifyDowngradeAndMalformedRejections(
      OpcodeRegistry registry, int validOp, int invalidOp, int key) {
    byte[] validFrame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, validOp, new byte[8]);
    Evaluation idEval =
        decodeAndVerifyInPlace(IdentityCryptor.INSTANCE, registry, validFrame.clone(), validFrame.length, true);
    assertTrue(
        idEval.shouldClose() && idEval.reason() == Reason.NON_SBOX_CRYPTOR_REJECTED,
        "IdentityCryptor downgrade must be rejected when cryptEnabled=true");

    Evaluation dirEval =
        decodeAndVerifyInPlace(
            SboxCryptor.forServerDownlink(key), registry, validFrame.clone(), validFrame.length, true);
    assertTrue(
        dirEval.shouldClose() && dirEval.reason() == Reason.INVALID_CRYPTOR_DIRECTION,
        "downlink cryptor must be rejected for uplink decode");

    byte[] trunc = validFrame.clone();
    trunc[0] = (byte) (validFrame.length - 2);
    trunc[1] = 0;
    Evaluation truncEval = decodeAndVerifyInPlace(null, registry, trunc, trunc.length, false);
    assertTrue(
        truncEval.shouldClose() && truncEval.reason() == Reason.FRAME_LENGTH_MISMATCH,
        "declaredLength != frameLength must be rejected");

    byte[] unknown = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, invalidOp, new byte[8]);
    Evaluation unknownEval = decodeAndVerifyInPlace(null, registry, unknown, unknown.length, false);
    assertTrue(
        unknownEval.shouldClose() && unknownEval.reason() == Reason.UNKNOWN_OPCODE_PLAINTEXT,
        "unknown opcode must be rejected");
  }
}
