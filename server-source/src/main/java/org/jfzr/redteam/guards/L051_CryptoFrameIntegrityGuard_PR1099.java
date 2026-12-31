/* 【模块职责】在 S-box 解密后对帧头边界、已注册 Opcode 与原生信封 CRC-16 实施熔断校验，阻断位翻转脏派发。
 * 【上游入口与下游输出】供 ConnectionHandler.deliverFrame 1 行接入；输出 ALLOW / REJECT_CLOSE 强类型决策与原因码，不改原版线协议。
 * 【线程模型与不变量】静态评估方法无状态且热路径零分配；会话级实例归单连接 EventLoop 独占，告警按时间窗限频且不输出逐帧 INFO。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改判定或 CRC 逻辑后运行本类自测与 org.jfzr.redteam.fuzz.CryptoFrameFuzzTest_PR1099。
 */
package org.jfzr.redteam.guards;

import java.util.concurrent.TimeUnit;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeRegistry;
import org.jfzr.protocol.Packet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * L051 drop-in integrity guard for S-box decrypted frames and native CRC-16 request envelopes.
 * Preserves byte-for-byte wire compatibility with original Kritika clients (2B length + 2B
 * streamHash + 2B opcode + body).
 */
public final class L051_CryptoFrameIntegrityGuard_PR1099 {
  private static final Logger log = LoggerFactory.getLogger(L051_CryptoFrameIntegrityGuard_PR1099.class);
  public static final int MAX_BODY_BYTES = FrameCodec.MAX_FRAME_U16 - FrameCodec.HEADER_LEN;
  public static final int MAX_NATIVE_PAYLOAD_BYTES = MAX_BODY_BYTES - 3;
  private static final int NATIVE_TRAILER_BYTES = 3;
  private static final long DEFAULT_LOG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(5);
  private static final int[] CRC16_TABLE = buildCrc16Table();

  private static final Verdict ALLOW_STANDARD =
      new Verdict(Decision.ALLOW, Reason.OK, -1, FrameCodec.HASH_NETSTREAM, 0);
  private static final Verdict ALLOW_HEARTBEAT =
      new Verdict(
          Decision.ALLOW,
          Reason.OK_HEARTBEAT,
          FrameCodec.OP_HEARTBEAT,
          FrameCodec.HASH_COMPRESSED,
          0);
  private static final Verdict ALLOW_ADDITIONAL =
      new Verdict(
          Decision.ALLOW, Reason.OK_ADDITIONAL_HEADER, -1, FrameCodec.HASH_ADDITIONAL, 0);
  private static final Verdict ALLOW_CONTAINER =
      new Verdict(
          Decision.ALLOW, Reason.OK_CONTAINER_UNWRAPPED, -1, FrameCodec.HASH_COMPRESSED, 0);
  private static final Verdict ALLOW_NATIVE =
      new Verdict(Decision.ALLOW, Reason.OK_NATIVE_ENVELOPE, -1, FrameCodec.HASH_NETSTREAM, 0);

  public enum Decision {
    ALLOW,
    REJECT_CLOSE
  }

  public enum Reason {
    OK,
    OK_HEARTBEAT,
    OK_ADDITIONAL_HEADER,
    OK_CONTAINER_UNWRAPPED,
    OK_NATIVE_ENVELOPE,
    NULL_FRAME,
    FRAME_LENGTH_INVALID,
    HEADER_LENGTH_MISMATCH,
    UNKNOWN_STREAM_HASH,
    OPCODE_OUT_OF_RANGE,
    NULL_BODY,
    BODY_LENGTH_OUT_OF_RANGE,
    OPCODE_REGISTRY_MISSING,
    UNREGISTERED_OPCODE,
    ENVELOPE_BOUNDS_INVALID,
    ENVELOPE_LENGTH_INVALID,
    ENVELOPE_CRC_MISMATCH,
    LEGACY_BYPASS_REJECTED,
    SESSION_TRIPPED
  }

  public record Verdict(
      Decision decision, Reason reason, int opcode, int streamHash, int bodyLength) {
    public boolean allowed() {
      return this.decision == Decision.ALLOW;
    }

    public boolean shouldCloseSession() {
      return this.decision == Decision.REJECT_CLOSE;
    }
  }

  private final int maxAllowedAnomalies;
  private final long logIntervalNanos;
  private long inspectedFrames;
  private long rejectedFrames;
  private int consecutiveAnomalies;
  private long lastWarnNanos = Long.MIN_VALUE;
  private long suppressedWarnings;
  private boolean tripped;

  public L051_CryptoFrameIntegrityGuard_PR1099() {
    this(0, DEFAULT_LOG_INTERVAL_NANOS);
  }

  public L051_CryptoFrameIntegrityGuard_PR1099(int maxAllowedAnomalies, long logIntervalNanos) {
    if (maxAllowedAnomalies < 0) {
      throw new IllegalArgumentException("maxAllowedAnomalies must be >= 0");
    }
    if (logIntervalNanos < 0L) {
      throw new IllegalArgumentException("logIntervalNanos must be >= 0");
    }
    this.maxAllowedAnomalies = maxAllowedAnomalies;
    this.logIntervalNanos = logIntervalNanos;
  }

  /**
   * Stateless O(1) fast-path check for a decrypted frame. Zero heap allocation and zero logging on
   * valid frames.
   */
  public static Verdict evaluateDecryptedFrame(
      OpcodeRegistry opcodes, int streamHash, int opcode, byte[] body, boolean cryptEnabled) {
    if (!FrameCodec.isKnownStreamHash(streamHash)) {
      return reject(Reason.UNKNOWN_STREAM_HASH, opcode, streamHash, bodyLen(body));
    }
    if (opcode < 0 || opcode > 0xFFFF) {
      return reject(Reason.OPCODE_OUT_OF_RANGE, opcode, streamHash, bodyLen(body));
    }
    if (body == null) {
      return reject(Reason.NULL_BODY, opcode, streamHash, -1);
    }
    if (body.length > MAX_BODY_BYTES) {
      return reject(Reason.BODY_LENGTH_OUT_OF_RANGE, opcode, streamHash, body.length);
    }
    if (streamHash == FrameCodec.HASH_COMPRESSED && opcode == FrameCodec.OP_HEARTBEAT) {
      return ALLOW_HEARTBEAT;
    }
    if (streamHash == FrameCodec.HASH_ADDITIONAL) {
      return ALLOW_ADDITIONAL;
    }
    if (opcodes == null) {
      return reject(Reason.OPCODE_REGISTRY_MISSING, opcode, streamHash, body.length);
    }
    if (opcodes.contains(opcode)) {
      return ALLOW_STANDARD;
    }
    if (streamHash == FrameCodec.HASH_COMPRESSED && hasRegisteredInnerOpcode(opcodes, body)) {
      return ALLOW_CONTAINER;
    }
    return reject(Reason.UNREGISTERED_OPCODE, opcode, streamHash, body.length);
  }

  /**
   * Convenience 1-line wiring entry for ConnectionHandler.deliverFrame(frameBytes, frameLength).
   */
  public static Verdict evaluateFrameBytes(
      OpcodeRegistry opcodes, byte[] frameBytes, int frameLength, boolean cryptEnabled) {
    if (frameBytes == null) {
      return reject(Reason.NULL_FRAME, -1, -1, -1);
    }
    if (frameLength < FrameCodec.MIN_FRAME
        || frameLength > FrameCodec.MAX_FRAME_U16
        || frameLength > frameBytes.length) {
      return reject(Reason.FRAME_LENGTH_INVALID, -1, -1, frameLength);
    }
    int declaredLength = FrameCodec.peekTotalLength(frameBytes);
    int streamHash = FrameCodec.peekStreamHash(frameBytes);
    int opcode = FrameCodec.peekOpcode(frameBytes);
    if (declaredLength != frameLength) {
      return reject(Reason.HEADER_LENGTH_MISMATCH, opcode, streamHash, frameLength - 6);
    }
    return evaluateDecryptedHeaderAndBody(opcodes, streamHash, opcode, frameBytes, frameLength);
  }

  /**
   * Strict CRC-16 validation for native request envelopes. Unconditionally rejects the synthetic
   * 0xAA55 trailer bypass regardless of the jfzr.test.legacyUplinks system property.
   */
  public static Verdict evaluateNativeEnvelopeStrict(
      int opcode, byte[] body, int minimum, int maximum) {
    if (opcode < 0 || opcode > 0xFFFF) {
      return reject(Reason.OPCODE_OUT_OF_RANGE, opcode, FrameCodec.HASH_NETSTREAM, bodyLen(body));
    }
    if (minimum < 0 || maximum < minimum || maximum > MAX_NATIVE_PAYLOAD_BYTES) {
      return reject(Reason.ENVELOPE_BOUNDS_INVALID, opcode, FrameCodec.HASH_NETSTREAM, bodyLen(body));
    }
    if (body == null) {
      return reject(Reason.NULL_BODY, opcode, FrameCodec.HASH_NETSTREAM, -1);
    }
    int len = body.length;
    if (len < minimum + NATIVE_TRAILER_BYTES || len > maximum + NATIVE_TRAILER_BYTES) {
      return reject(Reason.ENVELOPE_LENGTH_INVALID, opcode, FrameCodec.HASH_NETSTREAM, len);
    }
    if (hasValidNativeCrc16(opcode, body)) {
      return ALLOW_NATIVE;
    }
    if (body[len - 2] == (byte) 0xAA && body[len - 1] == 0x55) {
      return reject(Reason.LEGACY_BYPASS_REJECTED, opcode, FrameCodec.HASH_NETSTREAM, len);
    }
    return reject(Reason.ENVELOPE_CRC_MISMATCH, opcode, FrameCodec.HASH_NETSTREAM, len);
  }

  public static Verdict evaluateNativeEnvelopeStrict(Packet packet, int minimum, int maximum) {
    if (packet == null) {
      return reject(Reason.NULL_FRAME, -1, FrameCodec.HASH_NETSTREAM, -1);
    }
    return evaluateNativeEnvelopeStrict(packet.opcode(), packet.body(), minimum, maximum);
  }

  /** Session-scoped stateful inspection with circuit breaker and rate-limited warning logs. */
  public Verdict inspectDecryptedFrame(
      String sessionTag,
      OpcodeRegistry opcodes,
      int streamHash,
      int opcode,
      byte[] body,
      boolean cryptEnabled,
      long nowNanos) {
    this.inspectedFrames++;
    if (this.tripped) {
      this.rejectedFrames++;
      return reject(Reason.SESSION_TRIPPED, opcode, streamHash, bodyLen(body));
    }
    Verdict verdict = evaluateDecryptedFrame(opcodes, streamHash, opcode, body, cryptEnabled);
    return this.applySessionPolicy(sessionTag, verdict, cryptEnabled, nowNanos);
  }

  public Verdict inspectFrameBytes(
      String sessionTag,
      OpcodeRegistry opcodes,
      byte[] frameBytes,
      int frameLength,
      boolean cryptEnabled,
      long nowNanos) {
    this.inspectedFrames++;
    if (this.tripped) {
      this.rejectedFrames++;
      return reject(Reason.SESSION_TRIPPED, -1, -1, frameLength);
    }
    Verdict verdict = evaluateFrameBytes(opcodes, frameBytes, frameLength, cryptEnabled);
    return this.applySessionPolicy(sessionTag, verdict, cryptEnabled, nowNanos);
  }

  public void reset() {
    this.inspectedFrames = 0L;
    this.rejectedFrames = 0L;
    this.consecutiveAnomalies = 0;
    this.lastWarnNanos = Long.MIN_VALUE;
    this.suppressedWarnings = 0L;
    this.tripped = false;
  }

  public long inspectedFrames() {
    return this.inspectedFrames;
  }

  public long rejectedFrames() {
    return this.rejectedFrames;
  }

  public int consecutiveAnomalies() {
    return this.consecutiveAnomalies;
  }

  public long suppressedWarnings() {
    return this.suppressedWarnings;
  }

  public boolean tripped() {
    return this.tripped;
  }

  private Verdict applySessionPolicy(
      String sessionTag, Verdict verdict, boolean cryptEnabled, long nowNanos) {
    if (verdict.allowed()) {
      this.consecutiveAnomalies = 0;
      return verdict;
    }
    this.rejectedFrames++;
    this.consecutiveAnomalies++;
    boolean exceedThreshold = this.consecutiveAnomalies > this.maxAllowedAnomalies;
    if (exceedThreshold) {
      this.tripped = true;
    }
    this.logRateLimitedWarn(sessionTag, verdict, cryptEnabled, nowNanos);
    if (exceedThreshold) {
      return verdict;
    }
    return ALLOW_STANDARD;
  }

  private void logRateLimitedWarn(
      String sessionTag, Verdict verdict, boolean cryptEnabled, long nowNanos) {
    if (this.lastWarnNanos != Long.MIN_VALUE
        && nowNanos - this.lastWarnNanos < this.logIntervalNanos) {
      this.suppressedWarnings++;
      return;
    }
    long suppressed = this.suppressedWarnings;
    this.suppressedWarnings = 0L;
    this.lastWarnNanos = nowNanos;
    log.warn(
        "[L051] session={} decision={} reason={} stream=0x{} op=0x{} bodyLen={} crypt={} anomalies={}/{} suppressed={}",
        sessionTag,
        verdict.decision(),
        verdict.reason(),
        Integer.toHexString(verdict.streamHash() & 0xFFFF).toUpperCase(),
        Integer.toHexString(verdict.opcode() & 0xFFFF).toUpperCase(),
        verdict.bodyLength(),
        cryptEnabled,
        this.consecutiveAnomalies,
        this.maxAllowedAnomalies,
        suppressed);
  }

  private static Verdict evaluateDecryptedHeaderAndBody(
      OpcodeRegistry opcodes, int streamHash, int opcode, byte[] frameBytes, int frameLength) {
    int bodyLength = frameLength - FrameCodec.HEADER_LEN;
    if (!FrameCodec.isKnownStreamHash(streamHash)) {
      return reject(Reason.UNKNOWN_STREAM_HASH, opcode, streamHash, bodyLength);
    }
    if (streamHash == FrameCodec.HASH_COMPRESSED && opcode == FrameCodec.OP_HEARTBEAT) {
      return ALLOW_HEARTBEAT;
    }
    if (streamHash == FrameCodec.HASH_ADDITIONAL) {
      return ALLOW_ADDITIONAL;
    }
    if (opcodes == null) {
      return reject(Reason.OPCODE_REGISTRY_MISSING, opcode, streamHash, bodyLength);
    }
    if (opcodes.contains(opcode)) {
      return ALLOW_STANDARD;
    }
    if (streamHash == FrameCodec.HASH_COMPRESSED
        && hasRegisteredInnerOpcodeInSlice(opcodes, frameBytes, FrameCodec.HEADER_LEN, frameLength)) {
      return ALLOW_CONTAINER;
    }
    return reject(Reason.UNREGISTERED_OPCODE, opcode, streamHash, bodyLength);
  }

  private static boolean hasRegisteredInnerOpcode(OpcodeRegistry opcodes, byte[] body) {
    return hasRegisteredInnerOpcodeInSlice(opcodes, body, 0, body.length);
  }

  private static boolean hasRegisteredInnerOpcodeInSlice(
      OpcodeRegistry opcodes, byte[] buf, int start, int end) {
    int limit = end - 4;
    for (int i = start; i <= limit; i++) {
      if ((buf[i] & 0xFF) == 0xE0 && (buf[i + 1] & 0xFF) == 0x55) {
        int innerOpcode = (buf[i + 2] & 0xFF) | ((buf[i + 3] & 0xFF) << 8);
        return opcodes.contains(innerOpcode);
      }
    }
    return false;
  }

  private static boolean hasValidNativeCrc16(int opcode, byte[] body) {
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = crcStep(0, total);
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

  private static int crcStep(int crc, int input) {
    return ((crc << 8) & 0xFFFF) ^ CRC16_TABLE[(crc >>> 8) ^ (input & 0xFF)];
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

  private static int bodyLen(byte[] body) {
    return body == null ? -1 : body.length;
  }

  private static Verdict reject(Reason reason, int opcode, int streamHash, int bodyLength) {
    return new Verdict(Decision.REJECT_CLOSE, reason, opcode, streamHash, bodyLength);
  }

  /** Built-in unit self-test verifying stateless, strict-envelope, and session guard contracts. */
  public static void main(String[] args) {
    OpcodeRegistry opcodes = OpcodeRegistry.load();
    int validOpcode = opcodes.all().keySet().iterator().next();
    int invalidOpcode = findUnregisteredOpcode(opcodes);

    check(
        evaluateDecryptedFrame(opcodes, FrameCodec.HASH_NETSTREAM, validOpcode, new byte[12], true)
            .allowed(),
        "registered netstream frame must be allowed");
    check(
        evaluateDecryptedFrame(
                opcodes, FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[0], true)
            .reason()
            == Reason.OK_HEARTBEAT,
        "heartbeat frame must be allowed");
    check(
        evaluateDecryptedFrame(opcodes, FrameCodec.HASH_NETSTREAM, invalidOpcode, new byte[12], true)
            .reason()
            == Reason.UNREGISTERED_OPCODE,
        "unregistered opcode must trigger REJECT_CLOSE");
    check(
        evaluateDecryptedFrame(opcodes, 0x1234, validOpcode, new byte[4], true).reason()
            == Reason.UNKNOWN_STREAM_HASH,
        "unknown stream hash must trigger REJECT_CLOSE");
    check(
        evaluateDecryptedFrame(
                opcodes, FrameCodec.HASH_NETSTREAM, validOpcode, new byte[MAX_BODY_BYTES + 1], true)
            .reason()
            == Reason.BODY_LENGTH_OUT_OF_RANGE,
        "oversized body must trigger REJECT_CLOSE");

    byte[] bypassBody = new byte[] {1, 2, 3, 4, 0, (byte) 0xAA, 0x55};
    check(
        evaluateNativeEnvelopeStrict(validOpcode, bypassBody, 4, 16).reason()
            == Reason.LEGACY_BYPASS_REJECTED,
        "0xAA55 synthetic bypass must be unconditionally rejected");

    L051_CryptoFrameIntegrityGuard_PR1099 sessionGuard = new L051_CryptoFrameIntegrityGuard_PR1099();
    Verdict v1 =
        sessionGuard.inspectDecryptedFrame(
            "selftest#1", opcodes, FrameCodec.HASH_NETSTREAM, invalidOpcode, new byte[8], true, 100L);
    check(v1.shouldCloseSession() && sessionGuard.tripped(), "zero-tolerance guard must trip");
    System.out.println("L051_CryptoFrameIntegrityGuard_PR1099 self-test: ALL CHECKS PASSED");
  }

  private static int findUnregisteredOpcode(OpcodeRegistry opcodes) {
    for (int op = 0xFFFF; op >= 0; op--) {
      if (op != FrameCodec.OP_HEARTBEAT && !opcodes.contains(op)) {
        return op;
      }
    }
    throw new AssertionError("No unregistered opcode found in 16-bit space");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L051 self-test failed: " + message);
    }
  }
}
