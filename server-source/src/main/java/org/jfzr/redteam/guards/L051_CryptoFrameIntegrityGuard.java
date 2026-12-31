/* 【模块职责】在 S-box 解密后执行帧边界、已注册 Opcode 与原生 CRC-16 信封完整性熔断校验。
 * 【上游入口与下游输出】ConnectionHandler.deliverFrame 传入解密帧与 OpcodeRegistry，输出强类型 ALLOW/REJECT_CLOSE 决策。
 * 【线程模型与不变量】静态校验纯函数无共享状态；会话级实例由单连接 EventLoop 独占访问，默认对加密流异常零容忍熔断。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整规则后运行 L051_CryptoFrameIntegrityGuard 自测与 CryptoFrameFuzzTest。
 */

package org.jfzr.redteam.guards;

import java.util.concurrent.TimeUnit;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L051_CryptoFrameIntegrityGuard {
  private static final Logger log = LoggerFactory.getLogger(L051_CryptoFrameIntegrityGuard.class);
  private static final int MAX_BODY_BYTES = FrameCodec.MAX_FRAME_U16 - FrameCodec.HEADER_LEN;
  private static final int NATIVE_TRAILER_BYTES = 3;
  private static final int NATIVE_MAX_PAYLOAD = 65526;
  private static final long WARN_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(5);
  private static final int[] CRC16_TABLE = buildCrc16Table();

  public enum Decision {
    ALLOW,
    REJECT_CLOSE
  }

  public enum Reason {
    OK,
    HEARTBEAT_OK,
    ADDITIONAL_HEADER_OK,
    CONTAINER_INNER_OK,
    NATIVE_ENVELOPE_OK,
    NULL_REGISTRY,
    NULL_FRAME,
    FRAME_TOO_SHORT,
    FRAME_LENGTH_MISMATCH,
    UNKNOWN_STREAM_HASH,
    INVALID_OPCODE_RANGE,
    NULL_BODY,
    BODY_TOO_LARGE,
    UNKNOWN_OPCODE_ENCRYPTED,
    UNKNOWN_OPCODE_PLAINTEXT,
    INVALID_CONTAINER_INNER_OPCODE,
    INVALID_NATIVE_BOUNDS,
    INVALID_NATIVE_LENGTH,
    LEGACY_BYPASS_REJECTED,
    INVALID_NATIVE_CHECKSUM,
    VIOLATION_THRESHOLD_EXCEEDED
  }

  public record Evaluation(
      Decision decision,
      Reason reason,
      int streamHash,
      int opcode,
      int bodyLength,
      int violationCount) {
    public boolean isAllowed() {
      return this.decision == Decision.ALLOW;
    }

    public boolean shouldClose() {
      return this.decision == Decision.REJECT_CLOSE;
    }
  }

  private final int encryptedThreshold;
  private final int plaintextThreshold;
  private int violationCount;
  private long totalEvaluated;
  private long suppressedWarnings;
  private long lastWarnNanos;

  private L051_CryptoFrameIntegrityGuard(int encryptedThreshold, int plaintextThreshold) {
    if (encryptedThreshold < 1 || plaintextThreshold < 1) {
      throw new IllegalArgumentException("Circuit-breaker thresholds must be >= 1");
    }
    this.encryptedThreshold = encryptedThreshold;
    this.plaintextThreshold = plaintextThreshold;
  }

  public static L051_CryptoFrameIntegrityGuard strict() {
    return new L051_CryptoFrameIntegrityGuard(1, 1);
  }

  public static L051_CryptoFrameIntegrityGuard withThresholds(
      int encryptedThreshold, int plaintextThreshold) {
    return new L051_CryptoFrameIntegrityGuard(encryptedThreshold, plaintextThreshold);
  }

  /**
   * Stateless post-decryption frame integrity check compatible with the original Kritika wire
   * format (2B length + 2B streamHash + 2B opcode + body).
   */
  public static Evaluation evaluateDecryptedFrame(
      OpcodeRegistry opcodes, int streamHash, int opcode, byte[] body, boolean cryptEnabled) {
    if (opcodes == null) {
      return reject(Reason.NULL_REGISTRY, streamHash, opcode, body == null ? -1 : body.length, 1);
    }
    if (!FrameCodec.isKnownStreamHash(streamHash)) {
      return reject(
          Reason.UNKNOWN_STREAM_HASH, streamHash, opcode, body == null ? -1 : body.length, 1);
    }
    if ((opcode & ~0xFFFF) != 0) {
      return reject(
          Reason.INVALID_OPCODE_RANGE, streamHash, opcode, body == null ? -1 : body.length, 1);
    }
    if (body == null) {
      return reject(Reason.NULL_BODY, streamHash, opcode, -1, 1);
    }
    if (body.length > MAX_BODY_BYTES) {
      return reject(Reason.BODY_TOO_LARGE, streamHash, opcode, body.length, 1);
    }
    return evaluateStreamOpcode(opcodes, streamHash, opcode, body, cryptEnabled);
  }

  /**
   * Direct frame-buffer overload designed for 1-line integration at ConnectionHandler.deliverFrame.
   */
  public static Evaluation evaluateDecryptedFrame(
      OpcodeRegistry opcodes, byte[] frameBytes, int frameLength, boolean cryptEnabled) {
    if (frameBytes == null) {
      return reject(Reason.NULL_FRAME, 0, -1, -1, 1);
    }
    if (frameLength < FrameCodec.MIN_FRAME
        || frameLength > frameBytes.length
        || frameLength > FrameCodec.MAX_FRAME_U16) {
      return reject(Reason.FRAME_TOO_SHORT, 0, -1, frameLength, 1);
    }
    int declaredLength = FrameCodec.peekTotalLength(frameBytes);
    int streamHash = FrameCodec.peekStreamHash(frameBytes);
    int opcode = FrameCodec.peekOpcode(frameBytes);
    if (declaredLength != frameLength) {
      return reject(Reason.FRAME_LENGTH_MISMATCH, streamHash, opcode, frameLength - 6, 1);
    }
    int bodyLen = frameLength - FrameCodec.HEADER_LEN;
    byte[] body =
        bodyLen == 0
            ? new byte[0]
            : java.util.Arrays.copyOfRange(frameBytes, FrameCodec.HEADER_LEN, frameLength);
    return evaluateDecryptedFrame(opcodes, streamHash, opcode, body, cryptEnabled);
  }

  /**
   * Strict production validation for native CRC-16 uplinks. Unconditionally rejects the
   * jfzr.test.legacyUplinks 0xAA55 synthetic fixture bypass.
   */
  public static Evaluation evaluateNativeEnvelope(
      int opcode, byte[] body, int minPayload, int maxPayload) {
    if ((opcode & ~0xFFFF) != 0) {
      return reject(
          Reason.INVALID_OPCODE_RANGE,
          FrameCodec.HASH_NETSTREAM,
          opcode,
          body == null ? -1 : body.length,
          1);
    }
    if (minPayload < 0 || maxPayload < minPayload || maxPayload > NATIVE_MAX_PAYLOAD) {
      return reject(
          Reason.INVALID_NATIVE_BOUNDS,
          FrameCodec.HASH_NETSTREAM,
          opcode,
          body == null ? -1 : body.length,
          1);
    }
    if (body == null) {
      return reject(Reason.NULL_BODY, FrameCodec.HASH_NETSTREAM, opcode, -1, 1);
    }
    if (body.length < minPayload + NATIVE_TRAILER_BYTES
        || body.length > maxPayload + NATIVE_TRAILER_BYTES) {
      return reject(Reason.INVALID_NATIVE_LENGTH, FrameCodec.HASH_NETSTREAM, opcode, body.length, 1);
    }
    if (isValidNativeCrc16(opcode, body)) {
      return allow(Reason.NATIVE_ENVELOPE_OK, FrameCodec.HASH_NETSTREAM, opcode, body.length);
    }
    boolean legacyMarker =
        body[body.length - 2] == (byte) 0xAA && body[body.length - 1] == (byte) 0x55;
    Reason failReason = legacyMarker ? Reason.LEGACY_BYPASS_REJECTED : Reason.INVALID_NATIVE_CHECKSUM;
    return reject(failReason, FrameCodec.HASH_NETSTREAM, opcode, body.length, 1);
  }

  /**
   * Session-scoped evaluation with circuit-breaker threshold and rate-limited summary warnings.
   */
  public Evaluation evaluateSessionFrame(
      OpcodeRegistry opcodes, int streamHash, int opcode, byte[] body, boolean cryptEnabled) {
    this.totalEvaluated++;
    Evaluation base = evaluateDecryptedFrame(opcodes, streamHash, opcode, body, cryptEnabled);
    if (base.isAllowed()) {
      return base;
    }
    this.violationCount++;
    int threshold = cryptEnabled ? this.encryptedThreshold : this.plaintextThreshold;
    boolean trip = this.violationCount >= threshold;
    if (trip) {
      this.logRateLimitedAnomaly(base, cryptEnabled);
      return new Evaluation(
          Decision.REJECT_CLOSE,
          base.reason(),
          base.streamHash(),
          base.opcode(),
          base.bodyLength(),
          this.violationCount);
    }
    return new Evaluation(
        Decision.ALLOW,
        base.reason(),
        base.streamHash(),
        base.opcode(),
        base.bodyLength(),
        this.violationCount);
  }

  public int violationCount() {
    return this.violationCount;
  }

  public long totalEvaluated() {
    return this.totalEvaluated;
  }

  public void reset() {
    this.violationCount = 0;
    this.totalEvaluated = 0L;
    this.suppressedWarnings = 0L;
    this.lastWarnNanos = 0L;
  }

  private static Evaluation evaluateStreamOpcode(
      OpcodeRegistry opcodes, int streamHash, int opcode, byte[] body, boolean cryptEnabled) {
    if (streamHash == FrameCodec.HASH_COMPRESSED && opcode == FrameCodec.OP_HEARTBEAT) {
      return allow(Reason.HEARTBEAT_OK, streamHash, opcode, body.length);
    }
    if (streamHash == FrameCodec.HASH_ADDITIONAL) {
      return allow(Reason.ADDITIONAL_HEADER_OK, streamHash, opcode, body.length);
    }
    if (opcodes.contains(opcode)) {
      return allow(Reason.OK, streamHash, opcode, body.length);
    }
    if (streamHash == FrameCodec.HASH_COMPRESSED) {
      int innerOpcode = findContainerInnerOpcode(body);
      if (innerOpcode >= 0 && opcodes.contains(innerOpcode)) {
        return allow(Reason.CONTAINER_INNER_OK, streamHash, innerOpcode, body.length);
      }
      return reject(Reason.INVALID_CONTAINER_INNER_OPCODE, streamHash, opcode, body.length, 1);
    }
    Reason reason =
        cryptEnabled ? Reason.UNKNOWN_OPCODE_ENCRYPTED : Reason.UNKNOWN_OPCODE_PLAINTEXT;
    return reject(reason, streamHash, opcode, body.length, 1);
  }

  private static int findContainerInnerOpcode(byte[] body) {
    if (body.length < 6) {
      return -1;
    }
    int limit = body.length - 4;
    for (int i = 0; i <= limit; i++) {
      if ((body[i] & 0xFF) == 0xE0 && (body[i + 1] & 0xFF) == 0x55) {
        return (body[i + 2] & 0xFF) | ((body[i + 3] & 0xFF) << 8);
      }
    }
    return -1;
  }

  private static boolean isValidNativeCrc16(int opcode, byte[] body) {
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    crc = crcStep(crc, total);
    crc = crcStep(crc, total >>> 8);
    crc = crcStep(crc, stream);
    crc = crcStep(crc, stream >>> 8);
    crc = crcStep(crc, opcode);
    crc = crcStep(crc, opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }
    int received = ((body[body.length - 2] & 0xFF) << 8) | (body[body.length - 1] & 0xFF);
    return crc == received;
  }

  private static int crcStep(int value, int input) {
    return ((value << 8) & 0xFFFF) ^ CRC16_TABLE[(value >>> 8) ^ (input & 0xFF)];
  }

  private static int[] buildCrc16Table() {
    int[] table = new int[256];
    for (int i = 0; i < table.length; i++) {
      int value = i << 8;
      for (int bit = 0; bit < 8; bit++) {
        int poly = (value & 0x8000) != 0 ? 0x8005 : 0;
        value = ((value << 1) ^ poly) & 0xFFFF;
      }
      table[i] = value;
    }
    return table;
  }

  private void logRateLimitedAnomaly(Evaluation eval, boolean cryptEnabled) {
    long now = System.nanoTime();
    if (this.lastWarnNanos != 0L && now - this.lastWarnNanos < WARN_INTERVAL_NANOS) {
      this.suppressedWarnings++;
      return;
    }
    long suppressed = this.suppressedWarnings;
    this.suppressedWarnings = 0L;
    this.lastWarnNanos = now;
    log.warn(
        "[L051] 熔断异常帧 reason={} stream=0x{} op=0x{} bodyLen={} crypt={} violations={} suppressed={}",
        eval.reason(),
        String.format("%04X", eval.streamHash() & 0xFFFF),
        String.format("%04X", eval.opcode() & 0xFFFF),
        eval.bodyLength(),
        cryptEnabled,
        this.violationCount,
        suppressed);
  }

  private static Evaluation allow(Reason reason, int streamHash, int opcode, int bodyLength) {
    return new Evaluation(Decision.ALLOW, reason, streamHash, opcode, bodyLength, 0);
  }

  private static Evaluation reject(
      Reason reason, int streamHash, int opcode, int bodyLength, int violations) {
    return new Evaluation(Decision.REJECT_CLOSE, reason, streamHash, opcode, bodyLength, violations);
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L051 self-test failed: " + message);
    }
  }

  public static void main(String[] args) {
    OpcodeRegistry registry = OpcodeRegistry.load();
    int validOp = registry.all().keySet().iterator().next();
    int invalidOp = 0xFFFF;
    while (registry.contains(invalidOp)) {
      invalidOp--;
    }

    Evaluation ok = evaluateDecryptedFrame(registry, FrameCodec.HASH_NETSTREAM, validOp, new byte[8], true);
    assertTrue(ok.isAllowed() && ok.reason() == Reason.OK, "valid registered opcode must pass");

    Evaluation hb = evaluateDecryptedFrame(registry, FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[0], true);
    assertTrue(hb.isAllowed() && hb.reason() == Reason.HEARTBEAT_OK, "heartbeat must pass");

    Evaluation badOp = evaluateDecryptedFrame(registry, FrameCodec.HASH_NETSTREAM, invalidOp, new byte[8], true);
    assertTrue(badOp.shouldClose() && badOp.reason() == Reason.UNKNOWN_OPCODE_ENCRYPTED, "unknown encrypted opcode must close");

    byte[] legacyBody = new byte[] {1, 2, 3, 4, 0, (byte) 0xAA, 0x55};
    Evaluation legacy = evaluateNativeEnvelope(validOp, legacyBody, 0, 64);
    assertTrue(legacy.shouldClose() && legacy.reason() == Reason.LEGACY_BYPASS_REJECTED, "0xAA55 bypass must be rejected");

    L051_CryptoFrameIntegrityGuard sessionGuard = strict();
    Evaluation tripped = sessionGuard.evaluateSessionFrame(registry, FrameCodec.HASH_NETSTREAM, invalidOp, new byte[4], true);
    assertTrue(tripped.shouldClose() && sessionGuard.violationCount() == 1, "strict session guard must trip on first violation");

    System.out.println("L051_CryptoFrameIntegrityGuard self-test: ALL PASSED");
  }
}
