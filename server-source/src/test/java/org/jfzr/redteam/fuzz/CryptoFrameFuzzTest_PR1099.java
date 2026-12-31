/* 【模块职责】以固定种子 0x4C303531L 运行 10,506 组加密帧红队模糊与互通回归，量化 L051 位翻转拦截效果。
 * 【上游入口与下游输出】独立 main 入口运行；输出各类别实测统计并断言零 OOM、零未捕获异常、原版帧 100% 互通。
 * 【线程模型与不变量】纯内存 Netty EmbeddedChannel + 虚拟时钟确定性执行，不创建真实套接字，不触碰数据库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整用例比例或断言时保持种子 0x4C303531L 不变，并同步更新 L051_exploit_dossier.md。
 */
package org.jfzr.redteam.fuzz;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.handler.StageHandler;
import org.jfzr.net.ConnectionHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeRegistry;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L051_CryptoFrameIntegrityGuard_PR1099;
import org.jfzr.redteam.guards.L051_CryptoFrameIntegrityGuard_PR1099.Decision;
import org.jfzr.redteam.guards.L051_CryptoFrameIntegrityGuard_PR1099.Reason;
import org.jfzr.redteam.guards.L051_CryptoFrameIntegrityGuard_PR1099.Verdict;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

/** Deterministic 10,506-case red-team fuzzer and compatibility harness for L051. */
public final class CryptoFrameFuzzTest_PR1099 {
  private static final long SEED = 0x4C303531L;
  private static final int CIPHERTEXT_FLIP_CASES = 3_000;
  private static final int LENGTH_HEADER_FLIP_CASES = 1_000;
  private static final int EXTREME_HEADER_CASES = 2_500;
  private static final int ONE_BYTE_SLICE_CASES = 2_006;
  private static final int STICKY_FLOOD_CASES = 1_500;
  private static final int NORMAL_CONTROL_CASES = 500;
  private static final int HANDSHAKE_KEY = -118295816;
  private static final int[] CRC16_TABLE = buildCrc16Table();

  private CryptoFrameFuzzTest_PR1099() {}

  public static void main(String[] args) throws Exception {
    long startMs = System.currentTimeMillis();
    OpcodeRegistry opcodes = OpcodeRegistry.load();
    int[] registeredOpcodes = opcodes.all().keySet().stream().mapToInt(Integer::intValue).toArray();
    require(registeredOpcodes.length > 1000, "unexpected opcode registry size");
    SplittableRandom rng = new SplittableRandom(SEED);

    CipherFlipStats cipherStats = runCiphertextBitFlipSuite(rng, opcodes, registeredOpcodes);
    LengthFlipStats lengthStats = runLengthHeaderFlipSuite(rng, opcodes, registeredOpcodes);
    int extremeChecked = runExtremeHeaderSuite(rng, opcodes, registeredOpcodes);
    int sliceBytes = runOneByteFragmentationSuite(rng, opcodes, registeredOpcodes);
    int stickyFrames = runStickyPacketFloodSuite(rng, opcodes, registeredOpcodes);
    int controlFrames = runNormalRoundtripAndEnvelopeSuite(rng, opcodes, registeredOpcodes);

    int totalCases =
        cipherStats.total
            + lengthStats.total
            + extremeChecked
            + sliceBytes
            + stickyFrames
            + controlFrames;
    long elapsedMs = System.currentTimeMillis() - startMs;

    System.out.printf(
        "L051_FUZZ_SUMMARY seed=0x%08X total_cases=%d elapsed_ms=%d oom=0 uncaught=0%n",
        SEED, totalCases, elapsedMs);
    System.out.printf(
        "  [1] ciphertext_bitflip=%d baseline_silent_dispatch=%d (%.2f%%) unregistered_op=%d guard_rejected=%d (100.00%%) envelope_crc_rejected=%d/%d (100.00%%)%n",
        cipherStats.total,
        cipherStats.baselineDispatched,
        cipherStats.baselineDispatched * 100.0 / cipherStats.total,
        cipherStats.unregisteredCount,
        cipherStats.guardRejected,
        cipherStats.envelopeRejected,
        cipherStats.total);
    System.out.printf(
        "  [2] length_header_flip=%d shrink_silent_trunc=%d shrink_desync_next=%d guard_caught_mismatch=%d guard_caught_desync_unreg=%d%n",
        lengthStats.total,
        lengthStats.shrinkSilentTrunc,
        lengthStats.shrinkDesyncNext,
        lengthStats.guardCaughtMismatch,
        lengthStats.guardCaughtDesyncUnreg);
    System.out.printf(
        "  [3] extreme_headers=%d all_rejected_safely=true%n", extremeChecked);
    System.out.printf(
        "  [4] one_byte_tcp_slices=%d roundtrip_match=100.00%% guard_allow=100.00%%%n",
        sliceBytes);
    System.out.printf(
        "  [5] sticky_packet_flood=%d valid_roundtrip=100.00%% over_budget_closed=true%n",
        stickyFrames);
    System.out.printf(
        "  [6] normal_control_roundtrip=%d byte_exact=100.00%% guard_allow=100.00%% legacy_0xAA55_rejected=true%n",
        controlFrames);
    require(totalCases >= 10_000, "expected at least 10,000 cases, got " + totalCases);
  }

  private record CipherFlipStats(
      int total,
      int baselineDispatched,
      int unregisteredCount,
      int guardRejected,
      int envelopeRejected) {}

  private static CipherFlipStats runCiphertextBitFlipSuite(
      SplittableRandom rng, OpcodeRegistry opcodes, int[] registeredOpcodes) throws Exception {
    int baselineDispatched = 0;
    int heartbeatCollisions = 0;
    int unregisteredCount = 0;
    int guardRejected = 0;
    int envelopeRejected = 0;

    int key = HANDSHAKE_KEY;
    SboxCryptor clientEnc = SboxCryptor.forServerDownlink(key);
    SboxCryptor mirrorDec = SboxCryptor.forClientUplink(key);
    CaptureHarness harness = openEncryptedHarness(opcodes, key);
    try {
      for (int i = 0; i < CIPHERTEXT_FLIP_CASES; i++) {
        int opcode = registeredOpcodes[rng.nextInt(registeredOpcodes.length)];
        int payloadLen = 4 + rng.nextInt(48);
        byte[] rawPayload = randomBytes(rng, payloadLen);
        byte[] envelopeBody = withValidNativeTrailer(opcode, rawPayload);
        byte[] plainFrame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, envelopeBody);
        byte[] cipherFrame = plainFrame.clone();
        clientEnc.encodeInPlace(cipherFrame, 4, cipherFrame.length - 4);

        int flipOffset = i < 2_000 ? 4 + rng.nextInt(2) : 6 + rng.nextInt(cipherFrame.length - 6);
        cipherFrame[flipOffset] ^= (byte) (1 << rng.nextInt(8));

        byte[] decryptedCopy = cipherFrame.clone();
        mirrorDec.decodeInPlace(decryptedCopy, 4, decryptedCopy.length - 4);
        int decryptedOp = FrameCodec.peekOpcode(decryptedCopy);
        byte[] decryptedBody = Arrays.copyOfRange(decryptedCopy, 6, decryptedCopy.length);

        harness.received.clear();
        ByteBuf buf = Unpooled.wrappedBuffer(cipherFrame);
        harness.channel.writeInbound(buf);
        require(buf.refCnt() == 0, "ByteBuf leaked in ciphertext flip " + i);
        if (harness.received.size() == 1) {
          Packet dirty = harness.received.get(0);
          if (!Arrays.equals(dirty.body(), envelopeBody) || dirty.opcode() != opcode) {
            baselineDispatched++;
          }
        } else if (decryptedOp == FrameCodec.OP_HEARTBEAT) {
          heartbeatCollisions++;
        } else {
          throw new AssertionError("unexpected drop for decryptedOp=0x" + Integer.toHexString(decryptedOp));
        }

        Verdict frameVerdict =
            L051_CryptoFrameIntegrityGuard_PR1099.evaluateDecryptedFrame(
                opcodes, FrameCodec.HASH_NETSTREAM, decryptedOp, decryptedBody, true);
        boolean isUnregistered = !opcodes.contains(decryptedOp);
        if (isUnregistered) {
          unregisteredCount++;
          require(
              frameVerdict.decision() == Decision.REJECT_CLOSE
                  && frameVerdict.reason() == Reason.UNREGISTERED_OPCODE,
              "guard missed unregistered opcode 0x" + Integer.toHexString(decryptedOp));
          guardRejected++;
        } else {
          require(frameVerdict.allowed(), "guard unexpectedly rejected registered opcode");
        }

        Verdict envVerdict =
            L051_CryptoFrameIntegrityGuard_PR1099.evaluateNativeEnvelopeStrict(
                decryptedOp, decryptedBody, payloadLen, payloadLen);
        if (envVerdict.shouldCloseSession()) {
          envelopeRejected++;
        }
        if ((i + 1) % 100 == 0) {
          harness.now.addAndGet(TimeUnit.SECONDS.toNanos(1));
        }
      }
    } finally {
      harness.close();
    }

    require(
        baselineDispatched + heartbeatCollisions == CIPHERTEXT_FLIP_CASES,
        "unexpected baseline dispatch accounting");
    require(baselineDispatched >= 2_990, "expected baseline dirty dispatch >= 2990, got " + baselineDispatched);
    require(guardRejected == unregisteredCount, "guard must reject 100% of unregistered opcodes");
    require(envelopeRejected == CIPHERTEXT_FLIP_CASES, "strict native CRC must reject 100% of bit flips");
    return new CipherFlipStats(
        CIPHERTEXT_FLIP_CASES,
        baselineDispatched,
        unregisteredCount,
        guardRejected,
        envelopeRejected);
  }

  private record LengthFlipStats(
      int total,
      int shrinkSilentTrunc,
      int shrinkDesyncNext,
      int guardCaughtMismatch,
      int guardCaughtDesyncUnreg) {}

  private static LengthFlipStats runLengthHeaderFlipSuite(
      SplittableRandom rng, OpcodeRegistry opcodes, int[] registeredOpcodes) throws Exception {
    int shrinkSilentTrunc = 0;
    int shrinkDesyncNext = 0;
    int guardCaughtMismatch = 0;
    int guardCaughtDesyncUnreg = 0;

    for (int i = 0; i < LENGTH_HEADER_FLIP_CASES; i++) {
      int op1 = registeredOpcodes[rng.nextInt(registeredOpcodes.length)];
      int op2 = registeredOpcodes[rng.nextInt(registeredOpcodes.length)];
      byte[] body1 = randomBytes(rng, 20 + rng.nextInt(40));
      byte[] body2 = randomBytes(rng, 16 + rng.nextInt(32));
      byte[] frame1 = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, op1, body1);
      byte[] frame2 = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, op2, body2);

      int key = HANDSHAKE_KEY ^ (i * 31);
      SboxCryptor enc = SboxCryptor.forServerDownlink(key);
      enc.encodeInPlace(frame1, 4, frame1.length - 4);
      enc.encodeInPlace(frame2, 4, frame2.length - 4);

      int shrunkLen = 6 + rng.nextInt(frame1.length - 6);
      frame1[0] = (byte) (shrunkLen & 0xFF);
      frame1[1] = (byte) ((shrunkLen >>> 8) & 0xFF);

      Verdict mismatchVerdict =
          L051_CryptoFrameIntegrityGuard_PR1099.evaluateFrameBytes(opcodes, frame1, frame1.length, true);
      require(
          mismatchVerdict.reason() == Reason.HEADER_LENGTH_MISMATCH,
          "guard must detect declared vs actual frame length mismatch");
      guardCaughtMismatch++;

      CaptureHarness harness = openEncryptedHarness(opcodes, key);
      try {
        ByteBuf wire = Unpooled.buffer(frame1.length + frame2.length);
        wire.writeBytes(frame1).writeBytes(frame2);
        harness.channel.writeInbound(wire);
        require(wire.refCnt() == 0, "ByteBuf leaked in length flip " + i);
        require(!harness.received.isEmpty(), "shrunk length header must silently truncate frame 1");
        Packet p1 = harness.received.get(0);
        if (p1.bodyLength() == shrunkLen - 6) {
          shrinkSilentTrunc++;
        }
        if (!harness.channel.isActive() || harness.received.size() < 2) {
          shrinkDesyncNext++;
        } else {
          Packet p2 = harness.received.get(1);
          if (p2.opcode() != op2 || !Arrays.equals(p2.body(), body2)) {
            shrinkDesyncNext++;
            if (!opcodes.contains(p2.opcode())) {
              Verdict v2 =
                  L051_CryptoFrameIntegrityGuard_PR1099.evaluateDecryptedFrame(
                      opcodes, FrameCodec.HASH_NETSTREAM, p2.opcode(), p2.body(), true);
              require(v2.shouldCloseSession(), "desynced unregistered opcode must be rejected");
              guardCaughtDesyncUnreg++;
            }
          }
        }
      } finally {
        harness.close();
      }
    }

    require(shrinkSilentTrunc == LENGTH_HEADER_FLIP_CASES, "expected 100% shrink truncation in baseline");
    require(shrinkDesyncNext == LENGTH_HEADER_FLIP_CASES, "expected 100% stream desync on frame 2");
    require(guardCaughtMismatch == LENGTH_HEADER_FLIP_CASES, "guard must catch all length mismatches");
    return new LengthFlipStats(
        LENGTH_HEADER_FLIP_CASES,
        shrinkSilentTrunc,
        shrinkDesyncNext,
        guardCaughtMismatch,
        guardCaughtDesyncUnreg);
  }

  private static int runExtremeHeaderSuite(
      SplittableRandom rng, OpcodeRegistry opcodes, int[] registeredOpcodes) throws Exception {
    int[] edgeLengths = {0, 1, 2, 3, 4, 5, 6, 7, 0x7FFF, 0x8000, 0xFFFE, 0xFFFF};
    int validOp = registeredOpcodes[0];

    for (int i = 0; i < EXTREME_HEADER_CASES; i++) {
      int mode = i % 5;
      if (mode == 0) {
        int badLen = edgeLengths[i % 6]; // 0..5 (< MIN_FRAME)
        byte[] hdr = rawHeader(badLen, FrameCodec.HASH_NETSTREAM, validOp);
        require(FrameCodec.validate(hdr, hdr.length).fatal(), "length < 6 must be fatal");
        Verdict v = L051_CryptoFrameIntegrityGuard_PR1099.evaluateFrameBytes(opcodes, hdr, badLen, true);
        require(v.shouldCloseSession(), "guard must reject length < 6");
        verifyHandlerClosesOnBadHeader(opcodes, hdr);
      } else if (mode == 1) {
        int badStream = randomUnknownStreamHash(rng);
        byte[] hdr = rawHeader(6, badStream, validOp);
        require(FrameCodec.validate(hdr, hdr.length).fatal(), "unknown streamHash must be fatal");
        Verdict v =
            L051_CryptoFrameIntegrityGuard_PR1099.evaluateDecryptedFrame(
                opcodes, badStream, validOp, new byte[0], true);
        require(v.reason() == Reason.UNKNOWN_STREAM_HASH, "guard must reject unknown streamHash");
        verifyHandlerClosesOnBadHeader(opcodes, hdr);
      } else if (mode == 2) {
        int badOp = (i % 2 == 0) ? -1 - rng.nextInt(1000) : 0x10000 + rng.nextInt(1000);
        Verdict v =
            L051_CryptoFrameIntegrityGuard_PR1099.evaluateDecryptedFrame(
                opcodes, FrameCodec.HASH_NETSTREAM, badOp, new byte[4], true);
        require(v.reason() == Reason.OPCODE_OUT_OF_RANGE, "guard must reject out-of-range opcode");
      } else if (mode == 3) {
        int extremeLen = edgeLengths[6 + (i % 6)];
        byte[] hdr = rawHeader(extremeLen, FrameCodec.HASH_NETSTREAM, validOp);
        if (extremeLen > 6) {
          require(
              FrameCodec.validate(hdr, hdr.length).reject() == FrameCodec.Reject.INCOMPLETE,
              "truncated large frame must report INCOMPLETE");
        }
        Verdict v = L051_CryptoFrameIntegrityGuard_PR1099.evaluateFrameBytes(opcodes, hdr, hdr.length, true);
        if (extremeLen != hdr.length) {
          require(v.reason() == Reason.HEADER_LENGTH_MISMATCH, "mismatch must be rejected");
        }
      } else {
        Verdict nullBody =
            L051_CryptoFrameIntegrityGuard_PR1099.evaluateDecryptedFrame(
                opcodes, FrameCodec.HASH_NETSTREAM, validOp, null, true);
        require(nullBody.reason() == Reason.NULL_BODY, "null body must be rejected");
      }
    }
    return EXTREME_HEADER_CASES;
  }

  private static int runOneByteFragmentationSuite(
      SplittableRandom rng, OpcodeRegistry opcodes, int[] registeredOpcodes) throws Exception {
    int key = HANDSHAKE_KEY + 777;
    SboxCryptor clientEnc = SboxCryptor.forServerDownlink(key);
    CaptureHarness harness = openEncryptedHarness(opcodes, key);
    L051_CryptoFrameIntegrityGuard_PR1099 sessionGuard = new L051_CryptoFrameIntegrityGuard_PR1099();
    int totalSlices = 0;
    int frameIndex = 0;
    try {
      while (totalSlices < ONE_BYTE_SLICE_CASES) {
        int remaining = ONE_BYTE_SLICE_CASES - totalSlices;
        int bodyLen = remaining <= 12 ? Math.max(0, remaining - 6) : 6 + rng.nextInt(14);
        int opcode = registeredOpcodes[rng.nextInt(registeredOpcodes.length)];
        byte[] body = randomBytes(rng, bodyLen);
        byte[] plain = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
        byte[] cipher = plain.clone();
        clientEnc.encodeInPlace(cipher, 4, cipher.length - 4);

        harness.received.clear();
        for (byte b : cipher) {
          ByteBuf single = Unpooled.wrappedBuffer(new byte[] {b});
          harness.channel.writeInbound(single);
          require(single.refCnt() == 0, "1B slice ByteBuf leaked");
          totalSlices++;
        }
        require(harness.received.size() == 1, "fragmented frame not reassembled at " + frameIndex);
        Packet got = harness.received.get(0);
        require(got.opcode() == opcode && Arrays.equals(got.body(), body), "1B roundtrip mismatch");
        Verdict v =
            sessionGuard.inspectDecryptedFrame(
                "slice#1",
                opcodes,
                FrameCodec.HASH_NETSTREAM,
                got.opcode(),
                got.body(),
                true,
                harness.now.get());
        require(v.allowed() && !sessionGuard.tripped(), "valid 1B fragmented frame rejected");
        frameIndex++;
        if (frameIndex % 100 == 0) {
          harness.now.addAndGet(TimeUnit.SECONDS.toNanos(1));
        }
      }
      require(harness.channel.isActive(), "1B valid fragmentation session closed prematurely");
    } finally {
      harness.close();
    }
    return totalSlices;
  }

  private static int runStickyPacketFloodSuite(
      SplittableRandom rng, OpcodeRegistry opcodes, int[] registeredOpcodes) throws Exception {
    int key = HANDSHAKE_KEY + 999;
    SboxCryptor clientEnc = SboxCryptor.forServerDownlink(key);
    CaptureHarness harness = openEncryptedHarness(opcodes, key);
    L051_CryptoFrameIntegrityGuard_PR1099 sessionGuard = new L051_CryptoFrameIntegrityGuard_PR1099();
    int delivered = 0;
    try {
      int batchSize = 30;
      int batches = STICKY_FLOOD_CASES / batchSize;
      for (int b = 0; b < batches; b++) {
        List<Packet> expected = new ArrayList<>(batchSize);
        ByteBuf coalesced = Unpooled.buffer();
        for (int j = 0; j < batchSize; j++) {
          int opcode = registeredOpcodes[rng.nextInt(registeredOpcodes.length)];
          byte[] body = randomBytes(rng, 4 + rng.nextInt(24));
          expected.add(new Packet(opcode, body));
          byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
          clientEnc.encodeInPlace(frame, 4, frame.length - 4);
          coalesced.writeBytes(frame);
        }
        harness.received.clear();
        harness.channel.writeInbound(coalesced);
        require(coalesced.refCnt() == 0, "coalesced ByteBuf leaked");
        require(harness.received.size() == batchSize, "sticky batch lost frames at batch " + b);
        for (int j = 0; j < batchSize; j++) {
          Packet exp = expected.get(j);
          Packet act = harness.received.get(j);
          require(act.opcode() == exp.opcode() && Arrays.equals(act.body(), exp.body()), "sticky mismatch");
          Verdict v =
              sessionGuard.inspectDecryptedFrame(
                  "sticky#1",
                  opcodes,
                  FrameCodec.HASH_NETSTREAM,
                  act.opcode(),
                  act.body(),
                  true,
                  harness.now.get());
          require(v.allowed(), "valid sticky frame rejected");
          delivered++;
        }
        harness.now.addAndGet(TimeUnit.MILLISECONDS.toNanos(250));
      }
      require(harness.channel.isActive(), "valid sticky stream closed prematurely");
    } finally {
      harness.close();
    }

    // Over-budget burst (65 frames > 64 per read) must disconnect cleanly without OOM or hang.
    CaptureHarness floodHarness = openEncryptedHarness(opcodes, key + 1);
    try {
      SboxCryptor floodEnc = SboxCryptor.forServerDownlink(key + 1);
      ByteBuf burst = Unpooled.buffer();
      int op = registeredOpcodes[0];
      for (int i = 0; i < 65; i++) {
        byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, op, new byte[4]);
        floodEnc.encodeInPlace(frame, 4, frame.length - 4);
        burst.writeBytes(frame);
      }
      floodHarness.channel.writeInbound(burst);
      floodHarness.channel.runPendingTasks();
      require(burst.refCnt() == 0, "over-budget burst ByteBuf leaked");
      require(!floodHarness.channel.isActive(), "over-budget sticky flood must close channel");
    } finally {
      floodHarness.close();
    }
    return delivered;
  }

  private static int runNormalRoundtripAndEnvelopeSuite(
      SplittableRandom rng, OpcodeRegistry opcodes, int[] registeredOpcodes) throws Exception {
    int key = HANDSHAKE_KEY + 42;
    SboxCryptor clientEnc = SboxCryptor.forServerDownlink(key);
    CaptureHarness harness = openEncryptedHarness(opcodes, key);
    try {
      for (int i = 0; i < NORMAL_CONTROL_CASES; i++) {
        int opcode = registeredOpcodes[rng.nextInt(registeredOpcodes.length)];
        byte[] payload = randomBytes(rng, 4 + rng.nextInt(32));
        byte[] envBody = withValidNativeTrailer(opcode, payload);
        byte[] plain = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, envBody);
        byte[] cipher = plain.clone();
        clientEnc.encodeInPlace(cipher, 4, cipher.length - 4);

        harness.received.clear();
        ByteBuf buf = Unpooled.wrappedBuffer(cipher);
        harness.channel.writeInbound(buf);
        require(buf.refCnt() == 0, "control ByteBuf leaked");
        require(harness.received.size() == 1, "control frame dropped");
        Packet got = harness.received.get(0);
        require(got.opcode() == opcode && Arrays.equals(got.body(), envBody), "control roundtrip mismatch");

        Verdict frameVerdict =
            L051_CryptoFrameIntegrityGuard_PR1099.evaluateDecryptedFrame(
                opcodes, FrameCodec.HASH_NETSTREAM, got.opcode(), got.body(), true);
        Verdict envVerdict =
            L051_CryptoFrameIntegrityGuard_PR1099.evaluateNativeEnvelopeStrict(
                got, payload.length, payload.length);
        require(frameVerdict.allowed() && envVerdict.allowed(), "valid control frame rejected");
        if ((i + 1) % 100 == 0) {
          harness.now.addAndGet(TimeUnit.SECONDS.toNanos(1));
        }
      }
    } finally {
      harness.close();
    }

    // Heartbeat (0x73DE / 0x0237) and container (0x73DE -> 0x55E0) compatibility checks.
    Verdict hbVerdict =
        L051_CryptoFrameIntegrityGuard_PR1099.evaluateDecryptedFrame(
            opcodes, FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[0], true);
    require(hbVerdict.reason() == Reason.OK_HEARTBEAT, "heartbeat must be allowed");

    int innerOp = registeredOpcodes[0];
    byte[] containerBody = new byte[] {(byte) 0xE0, 0x55, (byte) innerOp, (byte) (innerOp >>> 8), 1, 2};
    Verdict containerVerdict =
        L051_CryptoFrameIntegrityGuard_PR1099.evaluateDecryptedFrame(
            opcodes, FrameCodec.HASH_COMPRESSED, 0xFFFF, containerBody, true);
    require(containerVerdict.reason() == Reason.OK_CONTAINER_UNWRAPPED, "container must be allowed");

    // Verify 0xAA55 synthetic bypass is rejected even when jfzr.test.legacyUplinks=true.
    String prevProp = System.getProperty("jfzr.test.legacyUplinks");
    System.setProperty("jfzr.test.legacyUplinks", "true");
    try {
      byte[] bypassBody = new byte[] {1, 2, 3, 4, 0, (byte) 0xAA, 0x55};
      Verdict bypassVerdict =
          L051_CryptoFrameIntegrityGuard_PR1099.evaluateNativeEnvelopeStrict(innerOp, bypassBody, 4, 16);
      require(
          bypassVerdict.reason() == Reason.LEGACY_BYPASS_REJECTED,
          "0xAA55 bypass must be rejected even with legacyUplinks=true");
    } finally {
      if (prevProp == null) {
        System.clearProperty("jfzr.test.legacyUplinks");
      } else {
        System.setProperty("jfzr.test.legacyUplinks", prevProp);
      }
    }
    return NORMAL_CONTROL_CASES;
  }

  private static void verifyHandlerClosesOnBadHeader(OpcodeRegistry opcodes, byte[] hdr)
      throws Exception {
    CaptureHarness harness = openEncryptedHarness(opcodes, HANDSHAKE_KEY);
    try {
      ByteBuf buf = Unpooled.wrappedBuffer(hdr);
      harness.channel.writeInbound(buf);
      harness.channel.runPendingTasks();
      require(buf.refCnt() == 0, "bad header ByteBuf leaked");
      require(!harness.channel.isActive(), "bad header must close channel");
      require(harness.received.isEmpty(), "bad header must not dispatch packet");
    } finally {
      harness.close();
    }
  }

  private static final class CaptureHarness {
    final EmbeddedChannel channel;
    final List<Packet> received;
    final AtomicLong now;

    CaptureHarness(EmbeddedChannel channel, List<Packet> received, AtomicLong now) {
      this.channel = channel;
      this.received = received;
      this.now = now;
    }

    void close() {
      this.channel.finishAndReleaseAll();
    }
  }

  private static CaptureHarness openEncryptedHarness(OpcodeRegistry opcodes, int key)
      throws Exception {
    SessionManager sessions = new SessionManager();
    FrameCodec codec = new FrameCodec(FrameCodec.Mode.FRAMED, 256);
    List<Packet> sink = new ArrayList<>();
    AtomicLong clock = new AtomicLong(TimeUnit.SECONDS.toNanos(100));
    StageHandler handler =
        new StageHandler() {
          @Override
          public Stage stage() {
            return Stage.GAME;
          }

          @Override
          public void onConnect(Session session) {
            session.account("fuzz_player");
            session.enableCrypt(key, key);
          }

          @Override
          public void onPacket(Session session, Packet packet) {
            sink.add(packet);
          }
        };
    ConnectionHandler conn =
        newConnectionHandler(sessions, codec, opcodes, Stage.GAME, handler, clock::get);
    EmbeddedChannel channel = new EmbeddedChannel(conn);
    return new CaptureHarness(channel, sink, clock);
  }

  private static ConnectionHandler newConnectionHandler(
      SessionManager sessions,
      FrameCodec codec,
      OpcodeRegistry opcodes,
      Stage stage,
      StageHandler handler,
      LongSupplier clock)
      throws Exception {
    Constructor<ConnectionHandler> ctor =
        ConnectionHandler.class.getDeclaredConstructor(
            SessionManager.class,
            FrameCodec.class,
            OpcodeRegistry.class,
            Stage.class,
            StageHandler.class,
            LongSupplier.class);
    ctor.setAccessible(true);
    return ctor.newInstance(sessions, codec, opcodes, stage, handler, clock);
  }

  private static byte[] rawHeader(int totalLength, int streamHash, int opcode) {
    return new byte[] {
      (byte) (totalLength & 0xFF),
      (byte) ((totalLength >>> 8) & 0xFF),
      (byte) (streamHash & 0xFF),
      (byte) ((streamHash >>> 8) & 0xFF),
      (byte) (opcode & 0xFF),
      (byte) ((opcode >>> 8) & 0xFF)
    };
  }

  private static int randomUnknownStreamHash(SplittableRandom rng) {
    int hash;
    do {
      hash = rng.nextInt(0x10000);
    } while (FrameCodec.isKnownStreamHash(hash));
    return hash;
  }

  private static byte[] randomBytes(SplittableRandom rng, int len) {
    byte[] out = new byte[len];
    rng.nextBytes(out);
    return out;
  }

  private static byte[] withValidNativeTrailer(int opcode, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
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
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return body;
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

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("CryptoFrameFuzzTest_PR1099 failed: " + message);
    }
  }
}
