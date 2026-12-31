/* 【模块职责】以确定性种子 0x4C303531 提供 L051 R2 权威单入口实弹回归套件，覆盖全部 8 项探针与 EXTRA-1/EXTRA-2 传输边界。
 * 【上游入口与下游输出】独立 main 入口运行于纯内存 EmbeddedChannel 与虚拟时钟，输出主干基线与 6 枚权威防线胶囊对照指标。
 * 【线程模型与不变量】纯内存单线程确定性回放；适配提交 c76e293b7 的 FrameCodec 异常契约与 40 帧/100ms 突发限流，零 OOM 与零 ByteBuf 泄漏。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变动 L051 权威防线或传输边界后运行 build.py 并执行 org.jfzr.redteam.fuzz.L051_R2LiveFireSuiteTest。
 */

package org.jfzr.redteam.fuzz;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntPredicate;
import org.jfzr.crypto.CryptorFactory;
import org.jfzr.crypto.ICryptor;
import org.jfzr.crypto.IdentityCryptor;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.handler.StageHandler;
import org.jfzr.net.ConnectionHandler;
import org.jfzr.net.InboundRateLimiter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.FramePrivacy;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.OpcodeRegistry;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L051_ArenaPoolLeakGuard;
import org.jfzr.redteam.guards.L051_ContainerUnwrapGuard;
import org.jfzr.redteam.guards.L051_CryptoContractGuard;
import org.jfzr.redteam.guards.L051_CryptoFrameIntegrityGuard;
import org.jfzr.redteam.guards.L051_CryptoFrameIntegrityGuard.Evaluation;
import org.jfzr.redteam.guards.L051_CryptoFrameIntegrityGuard.Reason;
import org.jfzr.redteam.guards.L051_FrameCodecBoundsGuard;
import org.jfzr.redteam.guards.L051_ProtocolEdgeGuard;
import org.jfzr.runtime.p18.ArenaPacketPool;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L051_R2LiveFireSuiteTest {
  private static final long SEED = 0x4C303531L;
  private static final int PROBE1_CASES = 600;
  private static final int PROBE2_FUZZ_CASES = 1_500;
  private static final int PROBE3_CASES = 300;
  private static final int PROBE4_EXTREME_CASES = 600;
  private static final int PROBE4_MIN_ONE_BYTE_SLICES = 1_200;
  private static final int PROBE4_STICKY_FRAMES = 480;
  private static final int PROBE5_NOISE_CASES = 2_000;
  private static final int PROBE7_FUZZ_ROUNDS = 400;
  private static final int HANDSHAKE_KEY = -118295816;
  private static final int PROBE5_SMUGGLED_OP = 0x945D;
  private static final int ALLOWED_INNER_OP = 0x008D;
  private static final int ALLOWED_OUTER_OP = 0x0400;
  private static final int SENSITIVE_OP = 0xB685;
  private static final int[] CRC16_TABLE = buildCrc16Table();
  private static final int[] KNOWN_STREAMS = {
    FrameCodec.HASH_NETSTREAM, FrameCodec.HASH_COMPRESSED, FrameCodec.HASH_ADDITIONAL
  };

  private static int totalChecks;

  private L051_R2LiveFireSuiteTest() {}

  public static void main(String[] args) {
    long startNanos = System.nanoTime();
    OpcodeRegistry opcodes = OpcodeRegistry.load();
    int[] registeredOps = opcodes.all().keySet().stream().mapToInt(Integer::intValue).toArray();
    require(registeredOps.length > 1000, "bundled OpcodeRegistry unexpectedly small");

    Random rng = new Random(SEED);
    String p1 = runProbe1CiphertextBitFlips(rng, opcodes, registeredOps);
    String p2 = runProbe2FrameCodecBounds(rng);
    String p3 = runProbe3LengthHeaderTruncation(rng, opcodes, registeredOps);
    String p4 = runProbe4ExtremeFragmentationAndSticky(rng, opcodes, registeredOps);
    String p5 = runProbe5ContainerUnwrapSmuggling(rng, opcodes);
    String p6 = runProbe6CryptoContract(rng);
    String p7 = runProbe7ArenaPoolLeak(rng);
    String p8 = runProbe8ProtocolEdges();
    String e1 = runExtra1BurstAndPerReadLimits(opcodes, registeredOps);
    String e2 = runExtra2AccAndByteRateBoundaries(opcodes, registeredOps);

    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    require(elapsedMs < 30_000L, "L051 R2 suite exceeded 30s budget: " + elapsedMs + "ms");

    System.out.printf(
        "L051_R2_LIVE_FIRE_SUMMARY seed=0x%08X checks=%d elapsed_ms=%d oom=0 leaks=0%n",
        SEED, totalChecks, elapsedMs);
    System.out.println("  [PROBE-1] " + p1);
    System.out.println("  [PROBE-2] " + p2);
    System.out.println("  [PROBE-3] " + p3);
    System.out.println("  [PROBE-4] " + p4);
    System.out.println("  [PROBE-5] " + p5);
    System.out.println("  [PROBE-6] " + p6);
    System.out.println("  [PROBE-7] " + p7);
    System.out.println("  [PROBE-8] " + p8);
    System.out.println("  [EXTRA-1] " + e1);
    System.out.println("  [EXTRA-2] " + e2);
    System.out.println("L051_R2LiveFireSuiteTest: ALL 10 PROBES PASSED");
  }

  private static String runProbe1CiphertextBitFlips(
      Random rng, OpcodeRegistry opcodes, int[] registeredOps) {
    int baselineSilent = 0;
    int unregCount = 0;
    int guardRejectedUnreg = 0;
    int nativeTested = 0;
    int nativeRejected = 0;

    for (int i = 0; i < PROBE1_CASES; i++) {
      int key = 1 + rng.nextInt(65_000);
      int op = registeredOps[rng.nextInt(registeredOps.length)];
      boolean useNative = (i % 3 == 0);
      byte[] raw = randomBytes(rng, 8 + rng.nextInt(40));
      byte[] body = useNative ? withValidNativeTrailer(op, raw) : raw;
      byte[] wire = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, op, body);
      SboxCryptor.forServerDownlink(key).encodeInPlace(wire, 4, wire.length - 4);
      int flipPos = (i % 3 != 2) ? (4 + rng.nextInt(2)) : (4 + rng.nextInt(wire.length - 4));
      wire[flipPos] ^= (byte) (1 << rng.nextInt(8));

      CaptureHandler capture = new CaptureHandler(Stage.GAME, key, true);
      EmbeddedChannel ch = openChannel(opcodes, Stage.GAME, capture, new AtomicLong(1_000_000L));
      try {
        ByteBuf buf = Unpooled.wrappedBuffer(wire);
        ch.writeInbound(buf);
        require(buf.refCnt() == 0, "PROBE-1 ByteBuf leaked at case " + i);
        if (!capture.packets.isEmpty()) {
          baselineSilent++;
          Packet pkt = capture.packets.get(0);
          Evaluation eval =
              L051_CryptoFrameIntegrityGuard.evaluateDecryptedFrame(
                  opcodes, FrameCodec.HASH_NETSTREAM, pkt.opcode(), pkt.body(), true);
          if (!opcodes.contains(pkt.opcode())) {
            unregCount++;
            require(
                eval.shouldClose() && eval.reason() == Reason.UNKNOWN_OPCODE_ENCRYPTED,
                "PROBE-1 guard missed unregistered opcode");
            guardRejectedUnreg++;
          }
          if (useNative) {
            nativeTested++;
            Evaluation nativeEval =
                L051_CryptoFrameIntegrityGuard.evaluateNativeEnvelope(
                    pkt.opcode(), pkt.body(), 0, 1024);
            require(nativeEval.shouldClose(), "PROBE-1 guard missed tampered native CRC-16");
            nativeRejected++;
          }
        }
      } finally {
        ch.finishAndReleaseAll();
      }
    }

    L051_CryptoFrameIntegrityGuard strictGuard = L051_CryptoFrameIntegrityGuard.strict();
    int invalidOp = findUnregisteredOpcode(opcodes);
    Evaluation tripped =
        strictGuard.evaluateSessionFrame(
            opcodes, FrameCodec.HASH_NETSTREAM, invalidOp, new byte[4], true);
    require(
        tripped.shouldClose() && strictGuard.violationCount() == 1,
        "PROBE-1 strict session guard must trip on first violation");
    require(unregCount > 300 && guardRejectedUnreg == unregCount, "PROBE-1 unreg reject mismatch");
    require(nativeTested == PROBE1_CASES / 3 && nativeRejected == nativeTested, "PROBE-1 CRC mismatch");

    return String.format(
        "cases=%d baseline_silent=%d unreg_guard_blocked=%d/%d native_crc_blocked=%d/%d",
        PROBE1_CASES, baselineSilent, guardRejectedUnreg, unregCount, nativeRejected, nativeTested);
  }

  private static String runProbe2FrameCodecBounds(Random rng) {
    FrameCodec framed = new FrameCodec(FrameCodec.Mode.FRAMED, 64);
    FrameCodec dump = new FrameCodec(FrameCodec.Mode.DUMP, 64);
    byte[] short6Claim16 = new byte[6];
    writeU16Le(short6Claim16, 0, 16);
    writeU16Le(short6Claim16, 2, FrameCodec.HASH_NETSTREAM);
    writeU16Le(short6Claim16, 4, 0x2233);

    // Trunk c76e293b7 contract: validate/tryDecode throw IAE on invalid bounds instead of zero-pad
    expectThrows(
        IllegalArgumentException.class,
        () -> FrameCodec.validate(null, 0, 6),
        "PROBE-2 trunk validate(null) must throw IAE");
    expectThrows(
        IllegalArgumentException.class,
        () -> FrameCodec.validate(short6Claim16, 1, Integer.MAX_VALUE),
        "PROBE-2 trunk validate(overflow) must throw IAE");
    expectThrows(
        IllegalArgumentException.class,
        () -> framed.tryDecode(short6Claim16, 16),
        "PROBE-2 trunk tryDecode(short array) must throw IAE");

    // Guard contract: fail-closed Verdict/Decoded.EMPTY without throwing
    require(
        L051_FrameCodecBoundsGuard.safeValidate(null, 0, 6).fatal(),
        "PROBE-2 guard safeValidate(null) must be fatal");
    require(
        L051_FrameCodecBoundsGuard.safeValidate(short6Claim16, 1, Integer.MAX_VALUE).fatal(),
        "PROBE-2 guard safeValidate(overflow) must be fatal");
    require(
        L051_FrameCodecBoundsGuard.safeTryDecode(framed, short6Claim16, 16).frame() == null,
        "PROBE-2 guard safeTryDecode(short6Claim16, 16) must return EMPTY");
    require(
        L051_FrameCodecBoundsGuard.safeValidate(short6Claim16, 0, 6).reject()
            == FrameCodec.Reject.INCOMPLETE,
        "PROBE-2 valid 6B incomplete header must return INCOMPLETE");

    for (int i = 0; i < PROBE2_FUZZ_CASES; i++) {
      byte[] buf = (i % 19 == 0) ? null : randomBytes(rng, rng.nextInt(32));
      int offset = (i % 5 == 0) ? -rng.nextInt(16) : (i % 5 == 1 ? Integer.MAX_VALUE : rng.nextInt(36));
      int avail = (i % 4 == 0) ? Integer.MAX_VALUE : (i % 4 == 1 ? -1 : rng.nextInt(64));
      L051_FrameCodecBoundsGuard.safeValidate(buf, offset, avail);
      FrameCodec.Decoded dec = L051_FrameCodecBoundsGuard.safeTryDecode(framed, buf, avail);
      if (dec.frame() != null) {
        require(buf != null && dec.consumed() <= buf.length && dec.consumed() <= avail, "PROBE-2 zero-pad");
      }
    }

    // Valid frame equivalence (6B empty body, 3 known streams, non-zero offset, 65535B max, DUMP)
    byte[] emptyFrame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, FrameCodec.OP_HEARTBEAT, new byte[0]);
    assertEquivalentDecode(framed, emptyFrame);
    for (int stream : KNOWN_STREAMS) {
      assertEquivalentDecode(framed, FrameCodec.packetBuffer(stream, 0x4321, new byte[] {1, 2, 3, 4}));
    }
    byte[] maxFrame =
        FrameCodec.packetBuffer(
            FrameCodec.HASH_NETSTREAM, 0x7788, new byte[FrameCodec.MAX_FRAME_U16 - FrameCodec.HEADER_LEN]);
    assertEquivalentDecode(framed, maxFrame);
    require(
        L051_FrameCodecBoundsGuard.safeTryDecode(dump, emptyFrame, emptyFrame.length).frame() == null,
        "PROBE-2 DUMP mode must return EMPTY");

    return String.format(
        "fuzz=%d trunk_iae_contract=verified guard_zero_pad=0 valid_equiv=100%%", PROBE2_FUZZ_CASES);
  }

  private static String runProbe3LengthHeaderTruncation(
      Random rng, OpcodeRegistry opcodes, int[] registeredOps) {
    int shrinkCases = 0;
    int baselineTrunc = 0;
    int guardCaught = 0;

    for (int i = 0; i < PROBE3_CASES; i++) {
      int key = 1 + rng.nextInt(65_000);
      int op1 = registeredOps[rng.nextInt(registeredOps.length)];
      int op2 = registeredOps[rng.nextInt(registeredOps.length)];
      byte[] body1 = withValidNativeTrailer(op1, randomBytes(rng, 20 + rng.nextInt(32)));
      byte[] f1 = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, op1, body1);
      byte[] f2 = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, op2, randomBytes(rng, 16));
      SboxCryptor enc = SboxCryptor.forServerDownlink(key);
      enc.encodeInPlace(f1, 4, f1.length - 4);
      enc.encodeInPlace(f2, 4, f2.length - 4);

      boolean shrink = i < (PROBE3_CASES * 2 / 3);
      int mutatedLen = shrink ? (6 + rng.nextInt(f1.length - 6)) : ((f1.length ^ (1 << rng.nextInt(16))) & 0xFFFF);
      writeU16Le(f1, 0, mutatedLen);

      CaptureHandler capture = new CaptureHandler(Stage.GAME, key, true);
      EmbeddedChannel ch = openChannel(opcodes, Stage.GAME, capture, new AtomicLong(2_000_000L));
      try {
        ByteBuf burst = Unpooled.buffer(f1.length + f2.length).writeBytes(f1).writeBytes(f2);
        ch.writeInbound(burst);
        require(burst.refCnt() == 0, "PROBE-3 ByteBuf leaked");
        if (shrink) {
          shrinkCases++;
          require(!capture.packets.isEmpty(), "PROBE-3 expected baseline silent truncation");
          baselineTrunc++;
          Packet truncated = capture.packets.get(0);
          Evaluation eval =
              L051_CryptoFrameIntegrityGuard.evaluateNativeEnvelope(
                  truncated.opcode(), truncated.body(), 0, 1024);
          require(eval.shouldClose(), "PROBE-3 guard must reject truncated native envelope");
          guardCaught++;
        }
      } finally {
        ch.finishAndReleaseAll();
      }
    }

    byte[] mismatch = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, registeredOps[0], new byte[10]);
    Evaluation mismatchEval =
        L051_CryptoFrameIntegrityGuard.evaluateDecryptedFrame(opcodes, mismatch, mismatch.length - 2, true);
    require(
        mismatchEval.shouldClose() && mismatchEval.reason() == Reason.FRAME_LENGTH_MISMATCH,
        "PROBE-3 length mismatch must be rejected");

    return String.format(
        "cases=%d shrink=%d baseline_silent_trunc=%d guard_caught=%d/%d",
        PROBE3_CASES, shrinkCases, baselineTrunc, guardCaught, shrinkCases);
  }

  private static String runProbe4ExtremeFragmentationAndSticky(
      Random rng, OpcodeRegistry opcodes, int[] registeredOps) {
    // 4a. Extreme headers & 0xAA55 synthetic bypass rejection
    int invalidOp = findUnregisteredOpcode(opcodes);
    for (int i = 0; i < PROBE4_EXTREME_CASES; i++) {
      int mode = i % 4;
      if (mode == 0) {
        byte[] badLen = new byte[6];
        writeU16Le(badLen, 0, i % 6);
        writeU16Le(badLen, 2, FrameCodec.HASH_NETSTREAM);
        require(FrameCodec.validate(badLen, 6).fatal(), "PROBE-4 len < 6 must be fatal");
      } else if (mode == 1) {
        byte[] badStream = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, registeredOps[0], new byte[4]);
        writeU16Le(badStream, 2, 0xDEAD);
        require(
            L051_CryptoFrameIntegrityGuard.evaluateDecryptedFrame(
                    opcodes, badStream, badStream.length, true)
                .shouldClose(),
            "PROBE-4 unknown stream hash must be rejected");
      } else if (mode == 2) {
        byte[] legacy = new byte[] {1, 2, 3, 4, 0, (byte) 0xAA, 0x55};
        Evaluation ev =
            L051_CryptoFrameIntegrityGuard.evaluateNativeEnvelope(registeredOps[0], legacy, 0, 64);
        require(
            ev.shouldClose() && ev.reason() == Reason.LEGACY_BYPASS_REJECTED,
            "PROBE-4 0xAA55 bypass must be rejected by guard");
        expectThrows(
            IllegalArgumentException.class,
            () -> NativeRequestEnvelope.payload(new Packet(registeredOps[0], legacy), 0, 64),
            "PROBE-4 trunk NativeRequestEnvelope must reject 0xAA55 bypass");
      } else {
        Evaluation ev =
            L051_CryptoFrameIntegrityGuard.evaluateDecryptedFrame(
                opcodes, FrameCodec.HASH_COMPRESSED, invalidOp, new byte[] {1, 2, 3, 4, 5, 6}, true);
        require(
            ev.shouldClose() && ev.reason() == Reason.INVALID_CONTAINER_INNER_OPCODE,
            "PROBE-4 invalid 0x73DE container must be rejected");
      }
    }

    // 4b. 1-byte TCP fragmentation adapted to 40 frames / 100ms burst limit
    int slicesFed = runOneByteFragmentation(rng, opcodes, registeredOps);
    // 4c. Sticky-packet burst adapted to 16 frames/read & 40 frames/100ms burst limit
    int stickyDelivered = runStickyPacketBurst(rng, opcodes, registeredOps);

    return String.format(
        "extreme=%d one_byte_slices=%d sticky_frames=%d burst_40_per_100ms=adapted",
        PROBE4_EXTREME_CASES, slicesFed, stickyDelivered);
  }

  private static int runOneByteFragmentation(
      Random rng, OpcodeRegistry opcodes, int[] registeredOps) {
    int key = 0x5A3C;
    SboxCryptor enc = SboxCryptor.forServerDownlink(key);
    CaptureHandler capture = new CaptureHandler(Stage.GAME, key, true);
    AtomicLong clock = new AtomicLong(10_000_000_000L);
    EmbeddedChannel ch = openChannel(opcodes, Stage.GAME, capture, clock);
    List<Packet> expected = new ArrayList<>();
    int slicesFed = 0;
    try {
      while (slicesFed < PROBE4_MIN_ONE_BYTE_SLICES) {
        int op = registeredOps[rng.nextInt(registeredOps.length)];
        byte[] body = randomBytes(rng, 20 + rng.nextInt(24));
        byte[] wire = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, op, body);
        enc.encodeInPlace(wire, 4, wire.length - 4);
        expected.add(new Packet(op, body));
        for (byte b : wire) {
          ByteBuf one = Unpooled.wrappedBuffer(new byte[] {b});
          ch.writeInbound(one);
          require(one.refCnt() == 0, "PROBE-4 1-byte ByteBuf leaked");
          slicesFed++;
        }
        // Stay strictly within 40 frames / 100ms burst & 200 pps limits
        if (expected.size() % 20 == 0) {
          clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(120));
        }
      }
      require(ch.isActive(), "PROBE-4 1-byte channel closed unexpectedly");
      require(capture.packets.size() == expected.size(), "PROBE-4 1-byte frame count mismatch");
      for (int i = 0; i < expected.size(); i++) {
        require(
            expected.get(i).opcode() == capture.packets.get(i).opcode()
                && Arrays.equals(expected.get(i).body(), capture.packets.get(i).body()),
            "PROBE-4 1-byte payload mismatch at " + i);
      }
    } finally {
      ch.finishAndReleaseAll();
    }
    return slicesFed;
  }

  private static int runStickyPacketBurst(
      Random rng, OpcodeRegistry opcodes, int[] registeredOps) {
    int key = 0x1357;
    SboxCryptor enc = SboxCryptor.forServerDownlink(key);
    CaptureHandler capture = new CaptureHandler(Stage.GAME, key, true);
    AtomicLong clock = new AtomicLong(20_000_000_000L);
    EmbeddedChannel ch = openChannel(opcodes, Stage.GAME, capture, clock);
    List<Packet> expected = new ArrayList<>(PROBE4_STICKY_FRAMES);
    int batchSize = InboundRateLimiter.DEFAULT_MAX_FRAMES_PER_READ_GAME; // 16 frames/read
    try {
      for (int sent = 0; sent < PROBE4_STICKY_FRAMES; sent += batchSize) {
        int count = Math.min(batchSize, PROBE4_STICKY_FRAMES - sent);
        ByteBuf coalesced = Unpooled.buffer(count * 32);
        for (int j = 0; j < count; j++) {
          int op = registeredOps[rng.nextInt(registeredOps.length)];
          byte[] body = randomBytes(rng, 8 + rng.nextInt(16));
          byte[] wire = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, op, body);
          enc.encodeInPlace(wire, 4, wire.length - 4);
          coalesced.writeBytes(wire);
          expected.add(new Packet(op, body));
        }
        ch.writeInbound(coalesced);
        require(coalesced.refCnt() == 0, "PROBE-4 sticky ByteBuf leaked");
        // Advance 110ms per 16-frame batch (~145 pps < 200 pps, 16 < 40 burst/100ms)
        clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(110));
      }
      require(ch.isActive(), "PROBE-4 sticky channel closed unexpectedly");
      require(capture.packets.size() == PROBE4_STICKY_FRAMES, "PROBE-4 sticky count mismatch");
      for (int i = 0; i < PROBE4_STICKY_FRAMES; i++) {
        require(
            expected.get(i).opcode() == capture.packets.get(i).opcode()
                && Arrays.equals(expected.get(i).body(), capture.packets.get(i).body()),
            "PROBE-4 sticky payload mismatch at " + i);
      }
    } finally {
      ch.finishAndReleaseAll();
    }
    return PROBE4_STICKY_FRAMES;
  }

  private static String runProbe5ContainerUnwrapSmuggling(Random rng, OpcodeRegistry opcodes) {
    IntPredicate allowlist = Set.of(ALLOWED_INNER_OP)::contains;

    // 5a. Old 10B garbage-prefix 0x945D smuggle is now blocked by BOTH trunk & guard
    byte[] garbageSmugglePayload = new byte[16];
    for (int i = 0; i < 10; i++) {
      garbageSmugglePayload[i] = (byte) (0xA0 + i);
    }
    garbageSmugglePayload[10] = (byte) 0xE0;
    garbageSmugglePayload[11] = (byte) 0x55;
    garbageSmugglePayload[12] = (byte) 0x5D;
    garbageSmugglePayload[13] = (byte) 0x94;
    garbageSmugglePayload[14] = (byte) 0xCA;
    garbageSmugglePayload[15] = (byte) 0xFE;
    byte[] garbageFrame =
        FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, 0x1111, garbageSmugglePayload);
    require(
        FrameCodec.unwrapContainer(garbageFrame) == null,
        "PROBE-5 trunk c76e293b7 must block 10B-garbage-prefix smuggle");
    require(
        L051_ContainerUnwrapGuard.safeUnwrap(garbageFrame, opcodes, allowlist) == null,
        "PROBE-5 guard must block 10B-garbage-prefix smuggle");

    // 5b. Structured offset=8 with disallowed registered opcode 0x945D: guard blocks via allowlist
    byte[] disallowedStructured =
        buildContainer(ALLOWED_OUTER_OP, 8, PROBE5_SMUGGLED_OP, new byte[] {1, 2});
    boolean trunkUnwrappedDisallowed = FrameCodec.unwrapContainer(disallowedStructured) != null;
    require(
        L051_ContainerUnwrapGuard.safeUnwrap(disallowedStructured, opcodes, allowlist) == null,
        "PROBE-5 guard must reject non-allowlisted inner opcode 0x945D");

    // 5c. 2,000 random 0x73DE noise frames: 0 smuggles
    int smuggles = 0;
    for (int i = 0; i < PROBE5_NOISE_CASES; i++) {
      int totalLen = 12 + rng.nextInt(180);
      byte[] noise = randomBytes(rng, totalLen);
      writeU16Le(noise, 0, totalLen);
      writeU16Le(noise, 2, FrameCodec.HASH_COMPRESSED);
      if (FrameCodec.peekOpcode(noise) == FrameCodec.OP_HEARTBEAT) {
        writeU16Le(noise, 4, 0x1111);
      }
      if (L051_ContainerUnwrapGuard.safeUnwrap(noise, opcodes, allowlist) != null) {
        smuggles++;
      }
    }
    require(smuggles == 0, "PROBE-5 random 0x73DE noise must yield 0 smuggles");

    // 5d. Legitimate structured containers (offsets 8, 10, 12) & heartbeat preserved
    for (int magicOffset : new int[] {8, 10, 12}) {
      byte[] valid = buildContainer(ALLOWED_OUTER_OP, magicOffset, ALLOWED_INNER_OP, new byte[] {9, 8});
      Packet inner =
          L051_ContainerUnwrapGuard.safeUnwrap(
              valid, opcodes, outer -> outer == ALLOWED_OUTER_OP, allowlist);
      require(
          inner != null && inner.opcode() == ALLOWED_INNER_OP && Arrays.equals(inner.body(), new byte[] {9, 8}),
          "PROBE-5 valid structured container failed at offset=" + magicOffset);
    }
    byte[] hb = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[0]);
    require(
        FrameCodec.isHeartbeat(hb)
            && L051_ContainerUnwrapGuard.safeUnwrap(hb, opcodes, allowlist) == null,
        "PROBE-5 heartbeat must skip unwrap");

    return String.format(
        "noise=%d smuggle=0 trunk_garbage_fixed=true trunk_no_allowlist=%s guard_allowlist=100%%",
        PROBE5_NOISE_CASES, trunkUnwrappedDisallowed);
  }

  private static String runProbe6CryptoContract(Random rng) {
    // 6a. Trunk S-box table copy isolation + guard safeTableCopy isolation
    byte[] trunkEnc = SboxCryptor.encodeTable();
    byte origByte = trunkEnc[0];
    trunkEnc[0] = (byte) ~origByte;
    require(SboxCryptor.encodeTable()[0] == origByte, "PROBE-6 trunk SboxCryptor.encodeTable must clone");

    byte[] guardEnc = L051_CryptoContractGuard.safeEncodeTableCopy();
    guardEnc[0] = (byte) ~origByte;
    require(
        L051_CryptoContractGuard.safeEncodeTableCopy()[0] == origByte,
        "PROBE-6 guard safeEncodeTableCopy must isolate static table");

    // 6b. IdentityCryptor out-of-bounds slice blocked by both trunk and guard
    byte[] fourBytes = new byte[] {1, 2, 3, 4};
    expectThrows(
        IndexOutOfBoundsException.class,
        () -> IdentityCryptor.INSTANCE.encode(fourBytes, 2, 10),
        "PROBE-6 trunk IdentityCryptor must reject out-of-bounds slice");
    expectThrows(
        IndexOutOfBoundsException.class,
        () -> L051_CryptoContractGuard.safeSliceTransform(IdentityCryptor.INSTANCE, true, fourBytes, 2, 10),
        "PROBE-6 guard safeSliceTransform must reject out-of-bounds slice");

    // 6c. Fail-closed CryptorFactory & guard requireCryptor + round-trip
    expectThrows(
        IllegalStateException.class,
        () -> L051_CryptoContractGuard.requireCryptor(() -> null, "probe6"),
        "PROBE-6 guard requireCryptor(null) must fail-closed");
    ICryptor up = CryptorFactory.clientUplink(HANDSHAKE_KEY);
    ICryptor down = CryptorFactory.serverDownlink(HANDSHAKE_KEY);
    byte[] plain = randomBytes(rng, 48);
    byte[] roundtrip = up.decode(down.encode(plain, 0, plain.length), 0, plain.length);
    require(Arrays.equals(plain, roundtrip), "PROBE-6 S-box round-trip mismatch");

    // 6d. assertNonPlaintextSession closes active channel on pseudo-encrypted IdentityCryptor
    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session session = new Session("l051-r2-pseudo", ch, Stage.GAME);
      L051_CryptoContractGuard.assertNonPlaintextSession(session); // cryptEnabled=false allowed
      session.enableCrypt(HANDSHAKE_KEY, HANDSHAKE_KEY);
      L051_CryptoContractGuard.assertNonPlaintextSession(session); // real SboxCryptor allowed
      injectField(session, "enc", IdentityCryptor.INSTANCE);
      expectThrows(
          IllegalStateException.class,
          () -> L051_CryptoContractGuard.assertNonPlaintextSession(session),
          "PROBE-6 pseudo-encrypted session must throw IllegalStateException");
      require(!ch.isOpen(), "PROBE-6 pseudo-encrypted channel must be forcibly closed");
    } finally {
      ch.finishAndReleaseAll();
    }

    return "sbox_clone=ok identity_oob=blocked fail_closed=ok pseudo_session_closed=true";
  }

  private static String runProbe7ArenaPoolLeak(Random rng) {
    // 7a. Demonstrate raw queue.clear() exhausts pool without drainAndRelease
    ArenaPacketPool rawPool = new ArenaPacketPool(4, 2, 11);
    ArrayBlockingQueue<int[][]> rawQueue = new ArrayBlockingQueue<>(8);
    for (int i = 0; i < 4; i++) {
      int[][] slot = rawPool.tryBorrow();
      require(slot != null, "PROBE-7 raw borrow failed");
      rawQueue.offer(slot);
    }
    rawQueue.clear();
    require(rawPool.tryBorrow() == null, "PROBE-7 raw queue.clear() must exhaust pool");

    // 7b. Guard drainAndRelease zeroes rows, skips END sentinel, absorbs double-release
    int[][] sentinel = new int[0][];
    ArenaPacketPool guardedPool = new ArenaPacketPool(8, 2, 11);
    L051_ArenaPoolLeakGuard guard = new L051_ArenaPoolLeakGuard(guardedPool);
    ArrayBlockingQueue<int[][]> queue = new ArrayBlockingQueue<>(16);

    for (int round = 0; round < PROBE7_FUZZ_ROUNDS; round++) {
      int borrowCount = 1 + rng.nextInt(8);
      int[][] sampleSlot = null;
      for (int i = 0; i < borrowCount; i++) {
        int[][] slot = guard.borrowTracked();
        require(slot != null, "PROBE-7 guarded borrow exhausted at round " + round);
        slot[0][0] = 0x1234 + round;
        slot[1][10] = 0x5678 + i;
        sampleSlot = slot;
        queue.offer(slot);
      }
      queue.offer(sentinel);
      if (round % 10 == 0 && sampleSlot != null) {
        queue.offer(sampleSlot); // Inject duplicate reference to test double-release absorption
      }
      int released = guard.drainAndRelease(queue, sentinel);
      require(released == borrowCount, "PROBE-7 released count mismatch at round " + round);
      guard.assertZeroLeak();
      require(guardedPool.activeLeases() == 0, "PROBE-7 pool activeLeases must be 0");
      int[][] reborrowed = guard.borrowTracked();
      require(reborrowed != null && reborrowed[0][0] == 0 && reborrowed[1][10] == 0, "PROBE-7 slot not zeroed");
      guard.zeroAndRelease(reborrowed);
    }
    require(guard.suppressedDoubleReleases() > 0, "PROBE-7 double-release absorption not exercised");

    return String.format(
        "rounds=%d raw_clear_leaked=true guard_active=0 suppressed_double_releases=%d",
        PROBE7_FUZZ_ROUNDS, guard.suppressedDoubleReleases());
  }

  private static String runProbe8ProtocolEdges() {
    // 8a. PacketWriter.lenPrefixedUtf8 > 65535B (including multibyte UTF-8)
    String overAscii = "A".repeat(65_536);
    String overCjk = "剑".repeat(21_846); // 21846 * 3 = 65538 bytes > 65535
    expectThrows(
        IllegalArgumentException.class,
        () -> new PacketWriter().lenPrefixedUtf8(overAscii),
        "PROBE-8 trunk PacketWriter must reject 65536B ASCII");
    expectThrows(
        IllegalArgumentException.class,
        () -> L051_ProtocolEdgeGuard.safeLenPrefixedUtf8(new PacketWriter(), overCjk),
        "PROBE-8 guard safeLenPrefixedUtf8 must reject 65538B CJK");

    // 8b. PacketReader.lenPrefixedUtf8 truncated read leaves cursor untouched
    byte[] truncatedUtf8 = new byte[] {0x10, 0x00, 0x41, 0x42};
    PacketReader trunkReader = new PacketReader(truncatedUtf8);
    expectThrows(
        IllegalArgumentException.class, trunkReader::lenPrefixedUtf8, "PROBE-8 trunk reader must reject");
    require(trunkReader.position() == 0, "PROBE-8 trunk reader cursor must stay at 0");

    PacketReader guardReader = new PacketReader(truncatedUtf8);
    expectThrows(
        IllegalArgumentException.class,
        () -> L051_ProtocolEdgeGuard.safeReadLenPrefixedUtf8(guardReader),
        "PROBE-8 guard reader must reject");
    require(guardReader.position() == 0, "PROBE-8 guard reader cursor must stay at 0");

    // 8c. NativeRequestEnvelope null packet / null body / 0xAA55
    expectThrows(
        IllegalArgumentException.class,
        () -> NativeRequestEnvelope.payload(null, 0, 64),
        "PROBE-8 trunk envelope(null) must throw IAE");
    expectThrows(
        IllegalArgumentException.class,
        () -> L051_ProtocolEdgeGuard.safeEnvelopePayload(null, 0, 64),
        "PROBE-8 guard envelope(null) must throw IAE");
    expectThrows(
        IllegalArgumentException.class,
        () -> L051_ProtocolEdgeGuard.safeEnvelopePayload(new Packet(0x1234, null), 0, 64),
        "PROBE-8 guard envelope(null body) must throw IAE");

    // 8d. FramePrivacy.preview null safety & sensitive-opcode redaction priority
    String prevDiag = System.getProperty("jfzr.diagnostics.frames");
    try {
      System.setProperty("jfzr.diagnostics.frames", "true");
      require("[redacted]".equals(FramePrivacy.preview(SENSITIVE_OP, null)), "PROBE-8 trunk sensitive redact");
      require(
          "[redacted]".equals(L051_ProtocolEdgeGuard.safePreview(SENSITIVE_OP, null)),
          "PROBE-8 guard sensitive redact");
      require("".equals(FramePrivacy.preview(0x1234, null)), "PROBE-8 trunk null preview");
      require("[null]".equals(L051_ProtocolEdgeGuard.safePreview(0x1234, null)), "PROBE-8 guard null preview");
    } finally {
      if (prevDiag == null) {
        System.clearProperty("jfzr.diagnostics.frames");
      } else {
        System.setProperty("jfzr.diagnostics.frames", prevDiag);
      }
    }

    return "utf8_u16=enforced reader_cursor_clean=true envelope_null_iae=true preview_null_safe=true";
  }

  private static String runExtra1BurstAndPerReadLimits(OpcodeRegistry opcodes, int[] registeredOps) {
    int op = registeredOps[0];

    // E1a. GAME 40 frames / 100ms burst limit: 40 allowed, 41st closes channel
    CaptureHandler burstCap = new CaptureHandler(Stage.GAME, 0, true);
    AtomicLong burstClock = new AtomicLong(30_000_000_000L);
    EmbeddedChannel burstCh = openChannel(opcodes, Stage.GAME, burstCap, burstClock);
    try {
      for (int i = 0; i < InboundRateLimiter.DEFAULT_MAX_BURST_GAME; i++) {
        byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, op, new byte[4]);
        burstCh.writeInbound(Unpooled.wrappedBuffer(frame));
      }
      require(
          burstCh.isActive() && burstCap.packets.size() == InboundRateLimiter.DEFAULT_MAX_BURST_GAME,
          "EXTRA-1 40 frames within 100ms must pass");
      byte[] frame41 = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, op, new byte[4]);
      burstCh.writeInbound(Unpooled.wrappedBuffer(frame41));
      require(!burstCh.isActive(), "EXTRA-1 41st frame within 100ms must close channel");
    } finally {
      burstCh.finishAndReleaseAll();
    }

    // E1b. Authenticated GAME >16 frames/read defers pump without closing (within 40/100ms)
    CaptureHandler deferCap = new CaptureHandler(Stage.GAME, 0, true);
    EmbeddedChannel deferCh = openChannel(opcodes, Stage.GAME, deferCap, new AtomicLong(40_000_000_000L));
    try {
      ByteBuf batch24 = Unpooled.buffer(24 * 10);
      for (int i = 0; i < 24; i++) {
        batch24.writeBytes(FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, op, new byte[4]));
      }
      deferCh.writeInbound(batch24);
      require(batch24.refCnt() == 0, "EXTRA-1 deferred batch ByteBuf leaked");
      require(deferCh.isActive() && deferCap.packets.size() == 16, "EXTRA-1 first pump must cap at 16");
      deferCh.advanceTimeBy(2, TimeUnit.MILLISECONDS);
      deferCh.runScheduledPendingTasks();
      require(deferCh.isActive() && deferCap.packets.size() == 24, "EXTRA-1 deferred pump must deliver all 24");
    } finally {
      deferCh.finishAndReleaseAll();
    }

    // E1c. Unauthenticated GATEWAY >8 frames/read immediately closes channel
    CaptureHandler unauthCap = new CaptureHandler(Stage.GATEWAY, 0, false);
    EmbeddedChannel unauthCh = openChannel(opcodes, Stage.GATEWAY, unauthCap, new AtomicLong(50_000_000_000L));
    try {
      ByteBuf batch9 = Unpooled.buffer(9 * 10);
      for (int i = 0; i < 9; i++) {
        batch9.writeBytes(FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, op, new byte[4]));
      }
      unauthCh.writeInbound(batch9);
      require(batch9.refCnt() == 0, "EXTRA-1 unauth batch ByteBuf leaked");
      require(!unauthCh.isActive(), "EXTRA-1 unauth >8 frames/read must close immediately");
    } finally {
      unauthCh.finishAndReleaseAll();
    }

    return "game_burst_40_per_100ms=enforced auth_16_per_read_defer=ok unauth_8_per_read_close=ok";
  }

  private static String runExtra2AccAndByteRateBoundaries(
      OpcodeRegistry opcodes, int[] registeredOps) {
    int op = registeredOps[0];

    // E2a. Pre-auth cumulative buffer > 4096B closes immediately
    EmbeddedChannel preAuthAccCh =
        openChannel(opcodes, Stage.GAME, new CaptureHandler(Stage.GAME, 0, false), new AtomicLong(60_000_000_000L));
    try {
      byte[] hugeIncomplete = new byte[ConnectionHandler.PRE_AUTH_MAX_ACC_BYTES + 64];
      writeU16Le(hugeIncomplete, 0, FrameCodec.MAX_FRAME_U16);
      writeU16Le(hugeIncomplete, 2, FrameCodec.HASH_NETSTREAM);
      writeU16Le(hugeIncomplete, 4, op);
      ByteBuf buf = Unpooled.wrappedBuffer(hugeIncomplete);
      preAuthAccCh.writeInbound(buf);
      require(buf.refCnt() == 0, "EXTRA-2 pre-auth acc ByteBuf leaked");
      require(!preAuthAccCh.isActive(), "EXTRA-2 pre-auth >4096B must close channel");
    } finally {
      preAuthAccCh.finishAndReleaseAll();
    }

    // E2b. Pre-auth 0xFCAA additional header closes immediately
    EmbeddedChannel fcaaCh =
        openChannel(opcodes, Stage.GAME, new CaptureHandler(Stage.GAME, 0, false), new AtomicLong(70_000_000_000L));
    try {
      byte[] fcaa = FrameCodec.packetBuffer(FrameCodec.HASH_ADDITIONAL, 0x0001, new byte[4]);
      ByteBuf buf = Unpooled.wrappedBuffer(fcaa);
      fcaaCh.writeInbound(buf);
      require(buf.refCnt() == 0, "EXTRA-2 0xFCAA ByteBuf leaked");
      require(!fcaaCh.isActive(), "EXTRA-2 pre-auth 0xFCAA must close channel");
    } finally {
      fcaaCh.finishAndReleaseAll();
    }

    // E2c. Authenticated BPS limit (> 256KB/s) closes immediately with zero ByteBuf leak
    EmbeddedChannel bpsCh =
        openChannel(opcodes, Stage.GAME, new CaptureHandler(Stage.GAME, 0, true), new AtomicLong(80_000_000_000L));
    try {
      ByteBuf flood = Unpooled.wrappedBuffer(new byte[InboundRateLimiter.DEFAULT_MAX_BPS + 1024]);
      bpsCh.writeInbound(flood);
      require(flood.refCnt() == 0, "EXTRA-2 BPS flood ByteBuf leaked");
      require(!bpsCh.isActive(), "EXTRA-2 >256KB/s must close channel");
    } finally {
      bpsCh.finishAndReleaseAll();
    }

    return "preauth_acc_4096=enforced preauth_fcaa=closed auth_bps_256k=enforced bytebuf_leaks=0";
  }

  private static EmbeddedChannel openChannel(
      OpcodeRegistry opcodes, Stage stage, CaptureHandler capture, AtomicLong clock) {
    ConnectionHandler handler =
        new ConnectionHandler(
            new SessionManager(),
            new FrameCodec(FrameCodec.Mode.FRAMED, 64),
            opcodes,
            stage,
            capture,
            clock::get);
    return new EmbeddedChannel(handler);
  }

  private static final class CaptureHandler implements StageHandler {
    private final Stage stage;
    private final int cryptKey;
    private final boolean authenticated;
    final List<Packet> packets = new ArrayList<>();

    CaptureHandler(Stage stage, int cryptKey, boolean authenticated) {
      this.stage = stage;
      this.cryptKey = cryptKey;
      this.authenticated = authenticated;
    }

    @Override
    public Stage stage() {
      return this.stage;
    }

    @Override
    public void onConnect(Session session) {
      if (this.authenticated) {
        session.account("l051_r2_auth");
      }
      if (this.cryptKey != 0) {
        session.enableCrypt(this.cryptKey, this.cryptKey);
      }
    }

    @Override
    public void onPacket(Session session, Packet packet) {
      this.packets.add(packet);
    }
  }

  private static void assertEquivalentDecode(FrameCodec codec, byte[] frame) {
    FrameCodec.Decoded expected = codec.tryDecode(frame, frame.length);
    FrameCodec.Decoded actual = L051_FrameCodecBoundsGuard.safeTryDecode(codec, frame, frame.length);
    require(
        expected.consumed() == actual.consumed()
            && expected.frame() != null
            && actual.frame() != null
            && expected.frame().opcode() == actual.frame().opcode()
            && Arrays.equals(expected.frame().body(), actual.frame().body()),
        "PROBE-2 valid frame equivalence mismatch");
  }

  private static byte[] buildContainer(int outerOp, int magicOffset, int innerOp, byte[] innerBody) {
    int totalLen = magicOffset + 4 + innerBody.length;
    byte[] frame = new byte[totalLen];
    writeU16Le(frame, 0, totalLen);
    writeU16Le(frame, 2, FrameCodec.HASH_COMPRESSED);
    writeU16Le(frame, 4, outerOp);
    writeU16Le(frame, magicOffset - 2, totalLen - (magicOffset - 2));
    frame[magicOffset] = (byte) 0xE0;
    frame[magicOffset + 1] = (byte) 0x55;
    writeU16Le(frame, magicOffset + 2, innerOp);
    System.arraycopy(innerBody, 0, frame, magicOffset + 4, innerBody.length);
    return frame;
  }

  private static byte[] withValidNativeTrailer(int opcode, byte[] payload) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    body[payload.length] = 0x01; // sequence byte
    int crc = computeCrc16(opcode, body);
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return body;
  }

  private static int computeCrc16(int opcode, byte[] body) {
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
    return crc;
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

  private static int findUnregisteredOpcode(OpcodeRegistry opcodes) {
    for (int op = 0xFFFF; op >= 0; op--) {
      if (!opcodes.contains(op)) {
        return op;
      }
    }
    throw new AssertionError("no unregistered opcode found");
  }

  private static byte[] randomBytes(Random rng, int len) {
    byte[] out = new byte[len];
    rng.nextBytes(out);
    return out;
  }

  private static void writeU16Le(byte[] buf, int pos, int value) {
    buf[pos] = (byte) (value & 0xFF);
    buf[pos + 1] = (byte) ((value >>> 8) & 0xFF);
  }

  private static void injectField(Object target, String fieldName, Object value) {
    try {
      Field field = target.getClass().getDeclaredField(fieldName);
      field.setAccessible(true);
      field.set(target, value);
    } catch (ReflectiveOperationException ex) {
      throw new AssertionError("failed to inject field " + fieldName, ex);
    }
  }

  private static void expectThrows(
      Class<? extends Throwable> expected, Runnable action, String message) {
    try {
      action.run();
    } catch (Throwable thrown) {
      if (expected.isInstance(thrown)) {
        totalChecks++;
        return;
      }
      throw new AssertionError(
          message + ": expected " + expected.getSimpleName() + ", got " + thrown, thrown);
    }
    throw new AssertionError(message + ": expected " + expected.getSimpleName() + " but succeeded");
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L051_R2LiveFireSuiteTest failed: " + message);
    }
    totalChecks++;
  }
}
