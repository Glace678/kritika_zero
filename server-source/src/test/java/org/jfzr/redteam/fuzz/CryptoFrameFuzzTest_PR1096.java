/* 【模块职责】以确定性种子 0x4C303531L 执行 10,000+ 组加密帧红队模糊压测并验证 L051 防线胶囊。
 * 【上游入口与下游输出】独立运行于 EmbeddedChannel + SboxCryptor + ConnectionHandler，输出量化拦截指标。
 * 【线程模型与不变量】纯内存单线程确定性回放；零 OOM、零未捕获异常、零 ByteBuf 泄漏、原版加密帧 100% 互通。
 * 【安全修改指南（供人类与轻量 AI 阅读）】同步修改 L051_CryptoFrameIntegrityGuard 后须全量复跑本套件。
 */

package org.jfzr.redteam.fuzz;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.handler.StageHandler;
import org.jfzr.net.ConnectionHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.OpcodeRegistry;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L051_CryptoFrameIntegrityGuard;
import org.jfzr.redteam.guards.L051_CryptoFrameIntegrityGuard.Decision;
import org.jfzr.redteam.guards.L051_CryptoFrameIntegrityGuard.Evaluation;
import org.jfzr.redteam.guards.L051_CryptoFrameIntegrityGuard.Reason;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class CryptoFrameFuzzTest_PR1096 {
  private static final long SEED = 0x4C303531L;
  private static final int CIPHERTEXT_FLIP_CASES = 3_000;
  private static final int LENGTH_HEADER_FLIP_CASES = 1_000;
  private static final int EXTREME_HEADER_CASES = 2_500;
  private static final int MIN_ONE_BYTE_SLICES = 2_006;
  private static final int STICKY_FLOOD_FRAMES = 1_500;
  private static final int NORMAL_CONTROL_CASES = 200;

  private static final Constructor<ConnectionHandler> HANDLER_CTOR = resolveHandlerCtor();

  private CryptoFrameFuzzTest_PR1096() {}

  public static void main(String[] args) {
    long startNanos = System.nanoTime();
    OpcodeRegistry registry = OpcodeRegistry.load();
    int[] registeredOpcodes = registry.all().keySet().stream().mapToInt(Integer::intValue).toArray();
    require(registeredOpcodes.length > 100, "opcode registry unexpectedly small");

    Random rng = new Random(SEED);

    CipherFlipStats cipherStats = runCiphertextBitFlips(rng, registry, registeredOpcodes);
    LengthFlipStats lengthStats = runLengthHeaderBitFlips(rng, registry, registeredOpcodes);
    int extremeCases = runExtremeHeaderFuzz(rng, registry, registeredOpcodes);
    int sliceCount = runOneByteFragmentation(rng, registry, registeredOpcodes);
    int stickyFrames = runStickyPacketFlood(rng, registry, registeredOpcodes);
    int controlCases = runNormalControlRoundTrip(rng, registry, registeredOpcodes);

    int totalCases =
        cipherStats.total
            + lengthStats.total
            + extremeCases
            + sliceCount
            + stickyFrames
            + controlCases;
    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

    require(totalCases >= 10_000, "expected >= 10,000 total fuzz cases, got " + totalCases);
    require(elapsedMs < 30_000L, "fuzz suite exceeded 30s eventloop budget: " + elapsedMs + "ms");

    System.out.printf(
        "L051_FUZZ_SUMMARY seed=0x%08X total_cases=%d elapsed_ms=%d%n",
        SEED, totalCases, elapsedMs);
    System.out.printf(
        "  [1] ciphertext_flips=%d baseline_silent_dispatch=%d (%.2f%%) unregistered_op=%d guard_rejected_unreg=%d native_crc_tested=%d native_crc_rejected=%d%n",
        cipherStats.total,
        cipherStats.baselineSilentDispatch,
        cipherStats.baselineSilentDispatch * 100.0 / cipherStats.total,
        cipherStats.unregisteredOpcodeCount,
        cipherStats.guardRejectedUnregistered,
        cipherStats.nativeCrcTested,
        cipherStats.nativeCrcRejected);
    System.out.printf(
        "  [2] length_header_flips=%d shrink_cases=%d baseline_silent_trunc=%d shrink_desync_caught=%d%n",
        lengthStats.total,
        lengthStats.shrinkCases,
        lengthStats.baselineSilentTruncations,
        lengthStats.shrinkDesyncCaught);
    System.out.printf("  [3] extreme_headers=%d oom=0 uncaught=0%n", extremeCases);
    System.out.printf("  [4] one_byte_tcp_slices=%d reassembled_100pct=true%n", sliceCount);
    System.out.printf("  [5] sticky_packet_flood=%d blocked=false%n", stickyFrames);
    System.out.printf("  [6] normal_control_roundtrip=%d allow_100pct=true%n", controlCases);
    System.out.println("CryptoFrameFuzzTest: ALL PASSED");
  }

  private record CipherFlipStats(
      int total,
      int baselineSilentDispatch,
      int unregisteredOpcodeCount,
      int guardRejectedUnregistered,
      int nativeCrcTested,
      int nativeCrcRejected) {}

  private record LengthFlipStats(
      int total, int shrinkCases, int baselineSilentTruncations, int shrinkDesyncCaught) {}

  private static CipherFlipStats runCiphertextBitFlips(
      Random rng, OpcodeRegistry registry, int[] registeredOpcodes) {
    int baselineSilent = 0;
    int unregCount = 0;
    int guardRejectedUnreg = 0;
    int nativeCrcTested = 0;
    int nativeCrcRejected = 0;

    for (int i = 0; i < CIPHERTEXT_FLIP_CASES; i++) {
      int key = 1 + rng.nextInt(65_000);
      int opcode = registeredOpcodes[rng.nextInt(registeredOpcodes.length)];
      boolean useNative = (i % 3 == 0);
      byte[] rawPayload = new byte[8 + rng.nextInt(48)];
      rng.nextBytes(rawPayload);
      byte[] body = useNative ? withValidNativeTrailer(opcode, rawPayload) : rawPayload;

      byte[] plainFrame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
      byte[] wire = plainFrame.clone();
      SboxCryptor.forServerDownlink(key).encodeInPlace(wire, 4, wire.length - 4);

      // Flip 1 bit in ciphertext region [4..wire.length); bias 2/3 toward opcode bytes [4..5]
      // to stress opcode corruption, and 1/3 across full ciphertext body.
      int flipByte =
          (i % 3 != 2) ? (4 + rng.nextInt(2)) : (4 + rng.nextInt(wire.length - 4));
      int flipBit = 1 << rng.nextInt(8);
      wire[flipByte] ^= (byte) flipBit;

      // Baseline unprotected ConnectionHandler dispatch
      CaptureHandler capture = new CaptureHandler(key);
      EmbeddedChannel ch = openChannel(registry, capture, new AtomicLong(1_000_000L));
      try {
        ByteBuf buf = Unpooled.wrappedBuffer(wire);
        ch.writeInbound(buf);
        require(buf.refCnt() == 0, "ciphertext flip ByteBuf leaked at case " + i);
        if (!capture.packets.isEmpty()) {
          baselineSilent++;
          Packet received = capture.packets.get(0);
          boolean isRegistered = registry.contains(received.opcode());
          Evaluation eval =
              L051_CryptoFrameIntegrityGuard.evaluateDecryptedFrame(
                  registry, FrameCodec.HASH_NETSTREAM, received.opcode(), received.body(), true);
          if (!isRegistered) {
            unregCount++;
            require(
                eval.shouldClose() && eval.reason() == Reason.UNKNOWN_OPCODE_ENCRYPTED,
                "guard failed to reject unregistered decrypted opcode at case " + i);
            guardRejectedUnreg++;
          } else {
            require(eval.isAllowed(), "registered opcode unexpectedly rejected at case " + i);
          }

          if (useNative) {
            nativeCrcTested++;
            Evaluation nativeEval =
                L051_CryptoFrameIntegrityGuard.evaluateNativeEnvelope(
                    received.opcode(), received.body(), 0, 1024);
            if (nativeEval.shouldClose()) {
              nativeCrcRejected++;
            }
          }
        }
      } finally {
        ch.finishAndReleaseAll();
      }
    }

    require(
        unregCount == guardRejectedUnreg && unregCount > 1800,
        "guard must reject 100% of unregistered opcode bit-flips");
    require(
        nativeCrcRejected == nativeCrcTested && nativeCrcTested == 1000,
        "strict native CRC-16 must reject corrupted native frames");
    return new CipherFlipStats(
        CIPHERTEXT_FLIP_CASES,
        baselineSilent,
        unregCount,
        guardRejectedUnreg,
        nativeCrcTested,
        nativeCrcRejected);
  }

  private static LengthFlipStats runLengthHeaderBitFlips(
      Random rng, OpcodeRegistry registry, int[] registeredOpcodes) {
    int shrinkCases = 0;
    int baselineSilentTrunc = 0;
    int shrinkDesyncCaught = 0;

    for (int i = 0; i < LENGTH_HEADER_FLIP_CASES; i++) {
      int key = 1 + rng.nextInt(65_000);
      int op1 = registeredOpcodes[rng.nextInt(registeredOpcodes.length)];
      int op2 = registeredOpcodes[rng.nextInt(registeredOpcodes.length)];
      byte[] payload1 = new byte[24 + rng.nextInt(40)];
      byte[] payload2 = new byte[12 + rng.nextInt(24)];
      rng.nextBytes(payload1);
      rng.nextBytes(payload2);
      byte[] body1 = withValidNativeTrailer(op1, payload1);

      byte[] f1 = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, op1, body1);
      byte[] f2 = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, op2, payload2);
      SboxCryptor enc = SboxCryptor.forServerDownlink(key);
      enc.encodeInPlace(f1, 4, f1.length - 4);
      enc.encodeInPlace(f2, 4, f2.length - 4);

      int origLen = f1.length;
      int mutatedLen;
      boolean isShrink = (i < 700);
      if (isShrink) {
        shrinkCases++;
        // Shrink totalLength into [6, origLen - 1]
        mutatedLen = 6 + rng.nextInt(origLen - 6);
      } else {
        // Flip a random bit in the 2-byte length header
        int bit = 1 << rng.nextInt(16);
        mutatedLen = (origLen ^ bit) & 0xFFFF;
      }
      f1[0] = (byte) (mutatedLen & 0xFF);
      f1[1] = (byte) ((mutatedLen >>> 8) & 0xFF);

      CaptureHandler capture = new CaptureHandler(key);
      EmbeddedChannel ch = openChannel(registry, capture, new AtomicLong(2_000_000L));
      try {
        ByteBuf burst = Unpooled.buffer(f1.length + f2.length);
        burst.writeBytes(f1).writeBytes(f2);
        ch.writeInbound(burst);
        require(burst.refCnt() == 0, "length flip ByteBuf leaked at case " + i);

        if (isShrink) {
          require(!capture.packets.isEmpty(), "expected baseline silent truncation at case " + i);
          baselineSilentTrunc++;
          Packet truncated = capture.packets.get(0);
          Evaluation nativeEval =
              L051_CryptoFrameIntegrityGuard.evaluateNativeEnvelope(
                  truncated.opcode(), truncated.body(), 0, 1024);
          boolean headerRejectedFollowup = !ch.isActive();
          if (nativeEval.shouldClose() || headerRejectedFollowup) {
            shrinkDesyncCaught++;
          }
          require(
              nativeEval.shouldClose(),
              "truncated native envelope must be rejected by L051 guard at case " + i);
        }
      } finally {
        ch.finishAndReleaseAll();
      }
    }

    require(
        baselineSilentTrunc == shrinkCases,
        "expected 100% baseline silent truncation on shrink cases");
    require(
        shrinkDesyncCaught == shrinkCases,
        "expected 100% shrink truncation detection by L051 guard");
    return new LengthFlipStats(
        LENGTH_HEADER_FLIP_CASES, shrinkCases, baselineSilentTrunc, shrinkDesyncCaught);
  }

  private static int runExtremeHeaderFuzz(
      Random rng, OpcodeRegistry registry, int[] registeredOpcodes) {
    int validOp = registeredOpcodes[0];
    int invalidOp = findUnregisteredOpcode(registry);

    for (int i = 0; i < EXTREME_HEADER_CASES; i++) {
      int mode = i % 5;
      if (mode == 0) {
        // Zero / tiny / negative-signed 16-bit lengths (0..5, 0x8000..0xFFFF)
        int badLen = (i % 2 == 0) ? rng.nextInt(6) : (0x8000 | rng.nextInt(0x8000));
        byte[] raw = new byte[12];
        raw[0] = (byte) (badLen & 0xFF);
        raw[1] = (byte) ((badLen >>> 8) & 0xFF);
        raw[2] = (byte) (FrameCodec.HASH_NETSTREAM & 0xFF);
        raw[3] = (byte) ((FrameCodec.HASH_NETSTREAM >>> 8) & 0xFF);
        raw[4] = (byte) (validOp & 0xFF);
        raw[5] = (byte) ((validOp >>> 8) & 0xFF);

        FrameCodec.Verdict v = FrameCodec.validate(raw, raw.length);
        if (badLen < 6) {
          require(v.fatal() && v.reject() == FrameCodec.Reject.LEN_TOO_SMALL, "len < 6 must be fatal");
        } else {
          require(v.reject() == FrameCodec.Reject.INCOMPLETE, "oversized len must be INCOMPLETE");
        }
        Evaluation eval =
            L051_CryptoFrameIntegrityGuard.evaluateDecryptedFrame(registry, raw, raw.length, true);
        require(
            eval.shouldClose() && eval.reason() == Reason.FRAME_LENGTH_MISMATCH,
            "mismatched declared length must be rejected");
      } else if (mode == 1) {
        // Unknown stream hash
        int badStream = rng.nextInt(0x10000);
        while (FrameCodec.isKnownStreamHash(badStream)) {
          badStream = (badStream + 1) & 0xFFFF;
        }
        Evaluation eval =
            L051_CryptoFrameIntegrityGuard.evaluateDecryptedFrame(
                registry, badStream, validOp, new byte[4], true);
        require(
            eval.shouldClose() && eval.reason() == Reason.UNKNOWN_STREAM_HASH,
            "unknown stream hash must be rejected");
      } else if (mode == 2) {
        // Out-of-range opcode or oversized body or null body
        int sub = i % 3;
        if (sub == 0) {
          int badOp = (i % 2 == 0) ? -1 - rng.nextInt(1000) : 0x10000 + rng.nextInt(1000);
          Evaluation eval =
              L051_CryptoFrameIntegrityGuard.evaluateDecryptedFrame(
                  registry, FrameCodec.HASH_NETSTREAM, badOp, new byte[4], true);
          require(eval.shouldClose() && eval.reason() == Reason.INVALID_OPCODE_RANGE, "bad opcode range");
        } else if (sub == 1) {
          Evaluation eval =
              L051_CryptoFrameIntegrityGuard.evaluateDecryptedFrame(
                  registry, FrameCodec.HASH_NETSTREAM, validOp, null, true);
          require(eval.shouldClose() && eval.reason() == Reason.NULL_BODY, "null body must be rejected");
        } else {
          Evaluation eval =
              L051_CryptoFrameIntegrityGuard.evaluateDecryptedFrame(
                  registry, FrameCodec.HASH_NETSTREAM, validOp, new byte[65530], true);
          require(eval.shouldClose() && eval.reason() == Reason.BODY_TOO_LARGE, "oversized body rejected");
        }
      } else if (mode == 3) {
        // 0xAA55 synthetic fixture bypass must ALWAYS be rejected by production guard
        byte[] forged = new byte[4 + rng.nextInt(32)];
        rng.nextBytes(forged);
        forged[forged.length - 2] = (byte) 0xAA;
        forged[forged.length - 1] = (byte) 0x55;
        Evaluation eval =
            L051_CryptoFrameIntegrityGuard.evaluateNativeEnvelope(validOp, forged, 0, 1024);
        require(
            eval.shouldClose()
                && (eval.reason() == Reason.LEGACY_BYPASS_REJECTED
                    || eval.reason() == Reason.INVALID_NATIVE_CHECKSUM),
            "0xAA55 bypass must be rejected");
      } else {
        // Invalid container inner opcode on 0x73DE stream
        byte[] junkBody = new byte[12 + rng.nextInt(24)];
        rng.nextBytes(junkBody);
        // Ensure no accidental 0xE0 0x55 marker pointing to a registered opcode
        for (int j = 0; j < junkBody.length - 1; j++) {
          if ((junkBody[j] & 0xFF) == 0xE0 && (junkBody[j + 1] & 0xFF) == 0x55) {
            junkBody[j] = 0x00;
          }
        }
        Evaluation eval =
            L051_CryptoFrameIntegrityGuard.evaluateDecryptedFrame(
                registry, FrameCodec.HASH_COMPRESSED, invalidOp, junkBody, true);
        require(
            eval.shouldClose() && eval.reason() == Reason.INVALID_CONTAINER_INNER_OPCODE,
            "invalid 0x73DE container must be rejected");
      }
    }
    return EXTREME_HEADER_CASES;
  }

  private static int runOneByteFragmentation(
      Random rng, OpcodeRegistry registry, int[] registeredOpcodes) {
    int key = 0x5A3C;
    SboxCryptor enc = SboxCryptor.forServerDownlink(key);
    CaptureHandler capture = new CaptureHandler(key);
    AtomicLong clock = new AtomicLong(10_000_000_000L);
    EmbeddedChannel ch = openChannel(registry, capture, clock);
    L051_CryptoFrameIntegrityGuard sessionGuard = L051_CryptoFrameIntegrityGuard.strict();

    List<Packet> expectedPackets = new ArrayList<>();
    int slicesFed = 0;
    int frameIndex = 0;
    try {
      while (slicesFed < MIN_ONE_BYTE_SLICES) {
        int opcode = registeredOpcodes[rng.nextInt(registeredOpcodes.length)];
        byte[] body = new byte[20 + rng.nextInt(32)];
        rng.nextBytes(body);
        byte[] plain = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
        byte[] wire = plain.clone();
        enc.encodeInPlace(wire, 4, wire.length - 4);
        expectedPackets.add(new Packet(opcode, body));

        for (byte b : wire) {
          ByteBuf oneByte = Unpooled.wrappedBuffer(new byte[] {b});
          ch.writeInbound(oneByte);
          require(oneByte.refCnt() == 0, "1-byte slice ByteBuf leaked at slice " + slicesFed);
          slicesFed++;
        }
        frameIndex++;
        if (frameIndex % 40 == 0) {
          clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
        }
      }

      require(ch.isActive(), "channel closed unexpectedly during 1-byte TCP fragmentation");
      require(
          capture.packets.size() == expectedPackets.size(),
          "1-byte fragmentation frame count mismatch: "
              + capture.packets.size()
              + " vs "
              + expectedPackets.size());
      for (int i = 0; i < expectedPackets.size(); i++) {
        Packet exp = expectedPackets.get(i);
        Packet act = capture.packets.get(i);
        require(exp.opcode() == act.opcode(), "1-byte opcode mismatch at frame " + i);
        require(Arrays.equals(exp.body(), act.body()), "1-byte body mismatch at frame " + i);
        Evaluation eval =
            sessionGuard.evaluateSessionFrame(
                registry, FrameCodec.HASH_NETSTREAM, act.opcode(), act.body(), true);
        require(eval.isAllowed(), "guard rejected valid 1-byte reassembled frame at " + i);
      }
      require(sessionGuard.violationCount() == 0, "unexpected violations on valid 1-byte stream");
    } finally {
      ch.finishAndReleaseAll();
    }
    return slicesFed;
  }

  private static int runStickyPacketFlood(
      Random rng, OpcodeRegistry registry, int[] registeredOpcodes) {
    int key = 0x1357;
    SboxCryptor enc = SboxCryptor.forServerDownlink(key);
    CaptureHandler capture = new CaptureHandler(key);
    AtomicLong clock = new AtomicLong(20_000_000_000L);
    EmbeddedChannel ch = openChannel(registry, capture, clock);
    L051_CryptoFrameIntegrityGuard sessionGuard = L051_CryptoFrameIntegrityGuard.strict();

    List<Packet> expected = new ArrayList<>(STICKY_FLOOD_FRAMES);
    int batchSize = 50; // Within InboundRateLimiter DEFAULT_MAX_FRAMES_PER_READ (64)
    try {
      for (int sent = 0; sent < STICKY_FLOOD_FRAMES; sent += batchSize) {
        int count = Math.min(batchSize, STICKY_FLOOD_FRAMES - sent);
        ByteBuf coalesced = Unpooled.buffer(count * 32);
        for (int j = 0; j < count; j++) {
          int opcode = registeredOpcodes[rng.nextInt(registeredOpcodes.length)];
          byte[] body = new byte[8 + rng.nextInt(20)];
          rng.nextBytes(body);
          byte[] wire = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
          enc.encodeInPlace(wire, 4, wire.length - 4);
          coalesced.writeBytes(wire);
          expected.add(new Packet(opcode, body));
        }
        ch.writeInbound(coalesced);
        require(coalesced.refCnt() == 0, "sticky flood ByteBuf leaked at offset " + sent);
        // Advance virtual clock by 1s every 3 batches (150 frames < 200 fps GAME limit)
        if (((sent / batchSize) + 1) % 3 == 0) {
          clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
        }
      }

      require(ch.isActive(), "channel closed unexpectedly during valid sticky-packet flood");
      require(
          capture.packets.size() == STICKY_FLOOD_FRAMES,
          "sticky flood delivered " + capture.packets.size() + " instead of " + STICKY_FLOOD_FRAMES);
      for (int i = 0; i < STICKY_FLOOD_FRAMES; i++) {
        Packet exp = expected.get(i);
        Packet act = capture.packets.get(i);
        require(
            exp.opcode() == act.opcode() && Arrays.equals(exp.body(), act.body()),
            "sticky flood payload drift at frame " + i);
        Evaluation eval =
            sessionGuard.evaluateSessionFrame(
                registry, FrameCodec.HASH_NETSTREAM, act.opcode(), act.body(), true);
        require(eval.isAllowed(), "guard rejected valid sticky frame at " + i);
      }
      require(sessionGuard.violationCount() == 0, "unexpected violation during valid sticky flood");
    } finally {
      ch.finishAndReleaseAll();
    }
    return STICKY_FLOOD_FRAMES;
  }

  private static int runNormalControlRoundTrip(
      Random rng, OpcodeRegistry registry, int[] registeredOpcodes) {
    int key = 0x2468;
    SboxCryptor enc = SboxCryptor.forServerDownlink(key);
    SboxCryptor dec = SboxCryptor.forClientUplink(key);

    for (int i = 0; i < NORMAL_CONTROL_CASES; i++) {
      int variant = i % 5;
      if (variant == 0) {
        // Standard 0x55E0 registered opcode round-trip
        int op = registeredOpcodes[rng.nextInt(registeredOpcodes.length)];
        byte[] body = new byte[rng.nextInt(128)];
        rng.nextBytes(body);
        byte[] plain = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, op, body);
        byte[] wire = plain.clone();
        enc.encodeInPlace(wire, 4, wire.length - 4);
        dec.decodeInPlace(wire, 4, wire.length - 4);
        require(Arrays.equals(plain, wire), "S-box round-trip mismatch at control " + i);
        Evaluation eval =
            L051_CryptoFrameIntegrityGuard.evaluateDecryptedFrame(registry, wire, wire.length, true);
        require(eval.isAllowed() && eval.reason() == Reason.OK, "valid frame rejected at " + i);
      } else if (variant == 1) {
        // Heartbeat 0x73DE / 0x0237
        byte[] plain = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[0]);
        byte[] wire = plain.clone();
        enc.encodeInPlace(wire, 4, wire.length - 4);
        dec.decodeInPlace(wire, 4, wire.length - 4);
        require(Arrays.equals(plain, wire), "heartbeat round-trip mismatch");
        Evaluation eval =
            L051_CryptoFrameIntegrityGuard.evaluateDecryptedFrame(registry, wire, wire.length, true);
        require(eval.isAllowed() && eval.reason() == Reason.HEARTBEAT_OK, "heartbeat rejected");
      } else if (variant == 2) {
        // Container 0x73DE wrapping inner 0x55E0 registered opcode
        int innerOp = registeredOpcodes[rng.nextInt(registeredOpcodes.length)];
        byte[] containerBody = new byte[10];
        containerBody[2] = (byte) 0xE0;
        containerBody[3] = (byte) 0x55;
        containerBody[4] = (byte) (innerOp & 0xFF);
        containerBody[5] = (byte) ((innerOp >>> 8) & 0xFF);
        byte[] plain = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, 0x9999, containerBody);
        byte[] wire = plain.clone();
        enc.encodeInPlace(wire, 4, wire.length - 4);
        dec.decodeInPlace(wire, 4, wire.length - 4);
        require(Arrays.equals(plain, wire), "container round-trip mismatch");
        Evaluation eval =
            L051_CryptoFrameIntegrityGuard.evaluateDecryptedFrame(registry, wire, wire.length, true);
        require(
            eval.isAllowed() && eval.reason() == Reason.CONTAINER_INNER_OK,
            "valid container rejected");
      } else if (variant == 3) {
        // Additional header 0xFCAA
        byte[] plain = FrameCodec.packetBuffer(FrameCodec.HASH_ADDITIONAL, 0x0001, new byte[4]);
        byte[] wire = plain.clone();
        enc.encodeInPlace(wire, 4, wire.length - 4);
        dec.decodeInPlace(wire, 4, wire.length - 4);
        require(Arrays.equals(plain, wire), "0xFCAA round-trip mismatch");
        Evaluation eval =
            L051_CryptoFrameIntegrityGuard.evaluateDecryptedFrame(registry, wire, wire.length, true);
        require(
            eval.isAllowed() && eval.reason() == Reason.ADDITIONAL_HEADER_OK,
            "valid 0xFCAA frame rejected");
      } else {
        // Valid native CRC-16 envelope round-trip
        int op = registeredOpcodes[rng.nextInt(registeredOpcodes.length)];
        byte[] rawPayload = new byte[4 + rng.nextInt(64)];
        rng.nextBytes(rawPayload);
        byte[] body = withValidNativeTrailer(op, rawPayload);
        byte[] plain = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, op, body);
        byte[] wire = plain.clone();
        enc.encodeInPlace(wire, 4, wire.length - 4);
        dec.decodeInPlace(wire, 4, wire.length - 4);
        require(Arrays.equals(plain, wire), "native envelope round-trip mismatch");
        Evaluation frameEval =
            L051_CryptoFrameIntegrityGuard.evaluateDecryptedFrame(registry, wire, wire.length, true);
        Evaluation nativeEval =
            L051_CryptoFrameIntegrityGuard.evaluateNativeEnvelope(op, body, 0, 1024);
        byte[] extracted = NativeRequestEnvelope.payload(new Packet(op, body), 0, 1024);
        require(frameEval.isAllowed() && nativeEval.isAllowed(), "valid native envelope rejected");
        require(Arrays.equals(rawPayload, extracted), "native envelope payload mismatch");
      }
    }

    require(enc.counter() == dec.counter(), "S-box round-trip counter drift");

    // Verify configurable threshold behavior on session-level guard
    int invalidOp = findUnregisteredOpcode(registry);
    L051_CryptoFrameIntegrityGuard thresholdGuard = L051_CryptoFrameIntegrityGuard.withThresholds(1, 3);
    Evaluation p1 = thresholdGuard.evaluateSessionFrame(registry, FrameCodec.HASH_NETSTREAM, invalidOp, new byte[2], false);
    Evaluation p2 = thresholdGuard.evaluateSessionFrame(registry, FrameCodec.HASH_NETSTREAM, invalidOp, new byte[2], false);
    Evaluation p3 = thresholdGuard.evaluateSessionFrame(registry, FrameCodec.HASH_NETSTREAM, invalidOp, new byte[2], false);
    require(p1.decision() == Decision.ALLOW && p2.decision() == Decision.ALLOW && p3.decision() == Decision.REJECT_CLOSE,
        "plaintext threshold=3 did not trip on 3rd violation");
    thresholdGuard.reset();
    Evaluation e1 = thresholdGuard.evaluateSessionFrame(registry, FrameCodec.HASH_NETSTREAM, invalidOp, new byte[2], true);
    require(e1.decision() == Decision.REJECT_CLOSE && thresholdGuard.violationCount() == 1,
        "encrypted threshold=1 must trip immediately");

    return NORMAL_CONTROL_CASES;
  }

  private static byte[] withValidNativeTrailer(int opcode, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    crc = crc16Step(crc, total);
    crc = crc16Step(crc, total >>> 8);
    crc = crc16Step(crc, stream);
    crc = crc16Step(crc, stream >>> 8);
    crc = crc16Step(crc, opcode);
    crc = crc16Step(crc, opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crc16Step(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return body;
  }

  private static int crc16Step(int crc, int input) {
    crc ^= (input & 0xFF) << 8;
    for (int bit = 0; bit < 8; bit++) {
      int poly = (crc & 0x8000) != 0 ? 0x8005 : 0;
      crc = ((crc << 1) ^ poly) & 0xFFFF;
    }
    return crc;
  }

  private static int findUnregisteredOpcode(OpcodeRegistry registry) {
    for (int op = 0xFFFF; op >= 0; op--) {
      if (!registry.contains(op) && op != FrameCodec.OP_HEARTBEAT) {
        return op;
      }
    }
    throw new AssertionError("no unregistered opcode found");
  }

  private static EmbeddedChannel openChannel(
      OpcodeRegistry registry, CaptureHandler capture, AtomicLong clock) {
    SessionManager sessions = new SessionManager();
    FrameCodec codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
    ConnectionHandler handler = newConnectionHandler(sessions, codec, registry, Stage.GAME, capture, clock::get);
    return new EmbeddedChannel(handler);
  }

  private static Constructor<ConnectionHandler> resolveHandlerCtor() {
    try {
      Constructor<ConnectionHandler> ctor =
          ConnectionHandler.class.getDeclaredConstructor(
              SessionManager.class,
              FrameCodec.class,
              OpcodeRegistry.class,
              Stage.class,
              StageHandler.class,
              LongSupplier.class);
      ctor.setAccessible(true);
      return ctor;
    } catch (ReflectiveOperationException ex) {
      throw new ExceptionInInitializerError(ex);
    }
  }

  private static ConnectionHandler newConnectionHandler(
      SessionManager sessions,
      FrameCodec codec,
      OpcodeRegistry registry,
      Stage stage,
      StageHandler handler,
      LongSupplier clock) {
    try {
      return HANDLER_CTOR.newInstance(sessions, codec, registry, stage, handler, clock);
    } catch (ReflectiveOperationException ex) {
      throw new AssertionError("failed to instantiate ConnectionHandler", ex);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("CryptoFrameFuzzTest failed: " + message);
    }
  }

  private static final class CaptureHandler implements StageHandler {
    private final int cryptKey;
    final List<Packet> packets = new ArrayList<>();

    CaptureHandler(int cryptKey) {
      this.cryptKey = cryptKey;
    }

    @Override
    public Stage stage() {
      return Stage.GAME;
    }

    @Override
    public void onConnect(Session session) {
      session.account("fuzz_player");
      session.enableCrypt(this.cryptKey, this.cryptKey);
    }

    @Override
    public void onPacket(Session session, Packet packet) {
      this.packets.add(packet);
    }
  }
}
