/* 【模块职责】以确定性种子 0x4C303531 验证 L051_R2CryptoReplayIntegrityGuard 对位翻转、长度头截断、重放与降级的 100% 拦截。
 * 【上游入口与下游输出】独立运行于 EmbeddedChannel + SboxCryptor + ConnectionHandler + SessionManager，输出量化统计与零残留断言。
 * 【线程模型与不变量】纯内存单线程确定性回放；零未捕获异常、零 ByteBuf 泄漏、SessionManager 残留为 0、原版加密帧 100% 逐字节互通。
 * 【安全修改指南（供人类与轻量 AI 阅读）】同步调整 L051_R2CryptoReplayIntegrityGuard 后须全量复跑本压测套件。
 */

package org.jfzr.redteam.fuzz;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.crypto.ICryptor;
import org.jfzr.crypto.IdentityCryptor;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.handler.StageHandler;
import org.jfzr.net.ConnectionHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeRegistry;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L051_R2CryptoReplayIntegrityGuard;
import org.jfzr.redteam.guards.L051_R2CryptoReplayIntegrityGuard.Evaluation;
import org.jfzr.redteam.guards.L051_R2CryptoReplayIntegrityGuard.Reason;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L051_R2CryptoReplayFuzzTest {
  private static final long SEED = 0x4C303531L;
  private static final int CIPHERTEXT_BITFLIP_CASES = 3_000;
  private static final int LENGTH_TRUNCATION_CASES = 1_000;
  private static final int REPLAY_CASES = 400;
  private static final int CONTAINER_SMUGGLE_CASES = 200;
  private static final int NORMAL_ROUNDTRIP_CASES = 400;

  private L051_R2CryptoReplayFuzzTest() {}

  public static void main(String[] args) {
    long startNanos = System.nanoTime();
    OpcodeRegistry registry = OpcodeRegistry.load();
    int[] registeredOpcodes =
        registry.all().keySet().stream().mapToInt(Integer::intValue).toArray();
    require(registeredOpcodes.length > 100, "opcode registry unexpectedly small");

    Random rng = new Random(SEED);
    SessionManager sessions = new SessionManager();

    BitFlipStats bitFlipStats =
        runCiphertextBitFlipSuite(rng, registry, registeredOpcodes, sessions);
    TruncationStats truncStats =
        runLengthTruncationSuite(rng, registry, registeredOpcodes, sessions);
    ReplayStats replayStats = runReplaySuite(rng, registry, registeredOpcodes);
    int containerBlocked = runContainerSmuggleSuite(rng, registry, registeredOpcodes);
    int normalPassed = runNormalEncryptedRoundTripSuite(rng, registry, registeredOpcodes);
    int downgradeRejected = runNonSboxDowngradeSuite(registry, registeredOpcodes[0]);

    require(
        sessions.size() == 0,
        "SessionManager residual sessions must be 0, got " + sessions.size());

    int primaryTotal = bitFlipStats.total + truncStats.total;
    int primaryBlocked = bitFlipStats.guardRejected + truncStats.guardRejected;
    require(primaryTotal == 4_000 && primaryBlocked == 4_000, "4,000 primary samples must be 100% blocked");
    require(replayStats.total == REPLAY_CASES && replayStats.rejected == REPLAY_CASES, "replay 100% blocked");
    require(containerBlocked == CONTAINER_SMUGGLE_CASES, "container smuggle 100% blocked");
    require(normalPassed == NORMAL_ROUNDTRIP_CASES, "normal encrypted round-trip 100% consistent");
    require(downgradeRejected == 4, "all non-SboxCryptor downgrades must be rejected");

    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    printSummary(
        bitFlipStats,
        truncStats,
        replayStats,
        containerBlocked,
        normalPassed,
        downgradeRejected,
        sessions.size(),
        elapsedMs);
  }

  private record BitFlipStats(int total, int baselineSilentDispatch, int guardRejected) {}

  private record TruncationStats(int total, int baselineSilentTrunc, int guardRejected) {}

  private record ReplayStats(int total, int exactWindowRejected, int desyncRejected, int rejected) {}

  private static BitFlipStats runCiphertextBitFlipSuite(
      Random rng, OpcodeRegistry registry, int[] registeredOpcodes, SessionManager sessions) {
    int baselineSilent = 0;
    int guardRejected = 0;

    for (int i = 0; i < CIPHERTEXT_BITFLIP_CASES; i++) {
      int key = 1 + rng.nextInt(65_000);
      int opcode = registeredOpcodes[rng.nextInt(registeredOpcodes.length)];
      byte[] body = new byte[8 + rng.nextInt(48)];
      rng.nextBytes(body);

      byte[] plain = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
      byte[] wire = plain.clone();
      SboxCryptor.forServerDownlink(key).encodeInPlace(wire, 4, wire.length - 4);
      flipCiphertextOpcodeToUnregistered(rng, registry, key, wire);

      if (dispatchesSilentlyInBaseline(registry, sessions, key, wire)) {
        baselineSilent++;
      }
      SboxCryptor guardCryptor = SboxCryptor.forClientUplinkWithReplayWindow(key);
      byte[] guardedFrame = wire.clone();
      Evaluation eval =
          L051_R2CryptoReplayIntegrityGuard.decodeAndVerifyInPlace(
              guardCryptor, registry, guardedFrame, guardedFrame.length, true);
      require(
          eval.shouldClose() && eval.reason() == Reason.UNKNOWN_OPCODE_ENCRYPTED,
          "bitflip case " + i + " must be rejected with UNKNOWN_OPCODE_ENCRYPTED, got " + eval);
      guardRejected++;
    }
    require(
        baselineSilent == CIPHERTEXT_BITFLIP_CASES,
        "expected baseline silent dispatch 3000/3000, got " + baselineSilent);
    return new BitFlipStats(CIPHERTEXT_BITFLIP_CASES, baselineSilent, guardRejected);
  }

  private static void flipCiphertextOpcodeToUnregistered(
      Random rng, OpcodeRegistry registry, int key, byte[] wire) {
    int startPos = rng.nextInt(2);
    int startBit = rng.nextInt(8);
    for (int attempt = 0; attempt < 16; attempt++) {
      int byteIdx = 4 + ((startPos + (attempt / 8)) & 1);
      int bitMask = 1 << ((startBit + attempt) & 7);
      wire[byteIdx] ^= (byte) bitMask;
      byte[] probe = wire.clone();
      SboxCryptor.forClientUplink(key).decodeInPlace(probe, 4, probe.length - 4);
      if (!registry.contains(FrameCodec.peekOpcode(probe))) {
        return;
      }
      wire[byteIdx] ^= (byte) bitMask;
    }
    throw new AssertionError("Unable to find unregistered opcode bit-flip within 16 bits");
  }

  private static TruncationStats runLengthTruncationSuite(
      Random rng, OpcodeRegistry registry, int[] registeredOpcodes, SessionManager sessions) {
    int baselineSilentTrunc = 0;
    int guardRejected = 0;

    for (int i = 0; i < LENGTH_TRUNCATION_CASES; i++) {
      int key = 1 + rng.nextInt(65_000);
      int opcode = registeredOpcodes[rng.nextInt(registeredOpcodes.length)];
      byte[] body = new byte[16 + rng.nextInt(48)];
      rng.nextBytes(body);

      byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
      SboxCryptor.forServerDownlink(key).encodeInPlace(frame, 4, frame.length - 4);
      int origLen = frame.length;
      int shrunkLen = 6 + rng.nextInt(origLen - 6);
      frame[0] = (byte) (shrunkLen & 0xFF);
      frame[1] = (byte) ((shrunkLen >>> 8) & 0xFF);

      if (dispatchesSilentlyInBaseline(registry, sessions, key, frame)) {
        baselineSilentTrunc++;
      }

      SboxCryptor guardCryptor = SboxCryptor.forClientUplinkWithReplayWindow(key);
      byte[] guarded = frame.clone();
      Evaluation eval =
          L051_R2CryptoReplayIntegrityGuard.decodeAndVerifyInPlace(
              guardCryptor, registry, guarded, origLen, true);
      require(
          eval.shouldClose() && eval.reason() == Reason.FRAME_LENGTH_MISMATCH,
          "truncated frame case " + i + " must be rejected with FRAME_LENGTH_MISMATCH");
      guardRejected++;
    }
    require(
        baselineSilentTrunc == LENGTH_TRUNCATION_CASES,
        "expected baseline silent truncation 1000/1000, got " + baselineSilentTrunc);
    return new TruncationStats(LENGTH_TRUNCATION_CASES, baselineSilentTrunc, guardRejected);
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

  private static ReplayStats runReplaySuite(
      Random rng, OpcodeRegistry registry, int[] registeredOpcodes) {
    int exactWindowRejected = 0;
    int desyncRejected = 0;

    for (int i = 0; i < REPLAY_CASES; i++) {
      int key = 1 + rng.nextInt(65_000);
      int opcode = registeredOpcodes[rng.nextInt(registeredOpcodes.length)];
      boolean alignedStartRow = (i < REPLAY_CASES / 2);
      int bodyLen =
          alignedStartRow
              ? (findStartRowCycleLength(key) - 2)
              : findDesyncBodyLength(rng, registry, key, opcode);
      byte[] body = new byte[bodyLen];
      rng.nextBytes(body);

      byte[] plain = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
      byte[] wire = plain.clone();
      SboxCryptor.forServerDownlink(key).encodeInPlace(wire, 4, wire.length - 4);

      SboxCryptor uplink = SboxCryptor.forClientUplinkWithReplayWindow(key);
      byte[] first = wire.clone();
      Evaluation firstEval =
          L051_R2CryptoReplayIntegrityGuard.decodeAndVerifyInPlace(
              uplink, registry, first, first.length, true);
      require(firstEval.isAllowed() && Arrays.equals(plain, first), "initial frame must pass");

      byte[] replayed = wire.clone();
      Evaluation replayEval =
          L051_R2CryptoReplayIntegrityGuard.decodeAndVerifyInPlace(
              uplink, registry, replayed, replayed.length, true);
      if (alignedStartRow) {
        require(
            replayEval.shouldClose() && replayEval.reason() == Reason.REPLAY_DETECTED,
            "aligned replay case " + i + " must trigger REPLAY_DETECTED, got " + replayEval);
        exactWindowRejected++;
      } else {
        require(
            replayEval.shouldClose()
                && (replayEval.reason() == Reason.REPLAY_DETECTED
                    || replayEval.reason() == Reason.UNKNOWN_OPCODE_ENCRYPTED),
            "immediate replay case " + i + " must be rejected, got " + replayEval);
        desyncRejected++;
      }
    }
    int totalRejected = exactWindowRejected + desyncRejected;
    return new ReplayStats(REPLAY_CASES, exactWindowRejected, desyncRejected, totalRejected);
  }

  private static int findDesyncBodyLength(
      Random rng, OpcodeRegistry registry, int key, int opcode) {
    int base = 10 + rng.nextInt(32);
    for (int delta = 0; delta < 64; delta++) {
      int candidateLen = base + delta;
      byte[] plain = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, new byte[candidateLen]);
      SboxCryptor.forServerDownlink(key).encodeInPlace(plain, 4, plain.length - 4);
      SboxCryptor probe = SboxCryptor.forClientUplink(key);
      probe.decodeInPlace(plain.clone(), 4, plain.length - 4);
      byte[] second = plain.clone();
      probe.decodeInPlace(second, 4, second.length - 4);
      if (!registry.contains(FrameCodec.peekOpcode(second))) {
        return candidateLen;
      }
    }
    return base;
  }

  private static int runContainerSmuggleSuite(
      Random rng, OpcodeRegistry registry, int[] registeredOpcodes) {
    int invalidOuterOp = findUnregisteredOpcode(registry);
    int blocked = 0;

    for (int i = 0; i < CONTAINER_SMUGGLE_CASES; i++) {
      int targetOp = registeredOpcodes[rng.nextInt(registeredOpcodes.length)];
      byte[] smuggleBody;
      if (i % 2 == 0) {
        // Arbitrary offset 0xE0 0x55 smuggle that old L051_CryptoFrameIntegrityGuard allowed.
        int pad = 4 + rng.nextInt(16);
        smuggleBody = new byte[pad + 8];
        rng.nextBytes(smuggleBody);
        smuggleBody[pad] = (byte) 0xE0;
        smuggleBody[pad + 1] = (byte) 0x55;
        smuggleBody[pad + 2] = (byte) (targetOp & 0xFF);
        smuggleBody[pad + 3] = (byte) ((targetOp >>> 8) & 0xFF);
      } else {
        // Offset-6 container with mismatched inner totalLength (!= frameLength - 6).
        byte[] inner = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, targetOp, new byte[] {1, 2, 3, 4});
        smuggleBody = Arrays.copyOf(inner, inner.length + 4);
      }
      byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, invalidOuterOp, smuggleBody);
      Evaluation eval =
          L051_R2CryptoReplayIntegrityGuard.decodeAndVerifyInPlace(
              null, registry, frame, frame.length, false);
      require(
          eval.shouldClose() && eval.reason() == Reason.INVALID_CONTAINER_FRAME,
          "container smuggle case " + i + " must be rejected");
      blocked++;
    }
    return blocked;
  }

  private static int runNormalEncryptedRoundTripSuite(
      Random rng, OpcodeRegistry registry, int[] registeredOpcodes) {
    int key = 0x51A2B3C4;
    SboxCryptor enc = SboxCryptor.forServerDownlink(key);
    SboxCryptor dec = SboxCryptor.forClientUplinkWithReplayWindow(key);
    int invalidOuterOp = findUnregisteredOpcode(registry);
    int passed = 0;

    for (int i = 0; i < NORMAL_ROUNDTRIP_CASES; i++) {
      byte[] plain;
      Reason expectedReason;
      int mod = i % 4;
      if (mod == 0) {
        int op = registeredOpcodes[rng.nextInt(registeredOpcodes.length)];
        byte[] body = new byte[4 + rng.nextInt(64)];
        rng.nextBytes(body);
        plain = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, op, body);
        expectedReason = Reason.OK;
      } else if (mod == 1) {
        plain = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[0]);
        expectedReason = Reason.HEARTBEAT_OK;
      } else if (mod == 2) {
        int innerOp = registeredOpcodes[rng.nextInt(registeredOpcodes.length)];
        byte[] innerBody = new byte[4 + rng.nextInt(24)];
        rng.nextBytes(innerBody);
        byte[] inner = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, innerOp, innerBody);
        plain = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, invalidOuterOp, inner);
        expectedReason = Reason.CONTAINER_INNER_OK;
      } else {
        byte[] body = new byte[4 + rng.nextInt(16)];
        rng.nextBytes(body);
        plain = FrameCodec.packetBuffer(FrameCodec.HASH_ADDITIONAL, 0x0001, body);
        expectedReason = Reason.ADDITIONAL_HEADER_OK;
      }

      byte[] wire = plain.clone();
      enc.encodeInPlace(wire, 4, wire.length - 4);
      Evaluation eval =
          L051_R2CryptoReplayIntegrityGuard.decodeAndVerifyInPlace(
              dec, registry, wire, wire.length, true);
      require(
          eval.isAllowed() && eval.reason() == expectedReason,
          "normal roundtrip case " + i + " expected " + expectedReason + ", got " + eval);
      require(Arrays.equals(plain, wire), "normal roundtrip byte mismatch at case " + i);
      passed++;
    }
    return passed;
  }

  private static int runNonSboxDowngradeSuite(OpcodeRegistry registry, int validOp) {
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, validOp, new byte[8]);
    int rejected = 0;

    Evaluation nullEval =
        L051_R2CryptoReplayIntegrityGuard.decodeAndVerifyInPlace(
            null, registry, frame.clone(), frame.length, true);
    require(nullEval.shouldClose() && nullEval.reason() == Reason.NULL_CRYPTOR, "null cryptor");
    rejected++;

    Evaluation idEval =
        L051_R2CryptoReplayIntegrityGuard.decodeAndVerifyInPlace(
            IdentityCryptor.INSTANCE, registry, frame.clone(), frame.length, true);
    require(
        idEval.shouldClose() && idEval.reason() == Reason.NON_SBOX_CRYPTOR_REJECTED,
        "IdentityCryptor downgrade");
    rejected++;

    ICryptor fake = new FakeNonSboxCryptor();
    Evaluation fakeEval =
        L051_R2CryptoReplayIntegrityGuard.decodeAndVerifyInPlace(
            fake, registry, frame.clone(), frame.length, true);
    require(
        fakeEval.shouldClose() && fakeEval.reason() == Reason.NON_SBOX_CRYPTOR_REJECTED,
        "custom non-SboxCryptor downgrade");
    rejected++;

    Evaluation dirEval =
        L051_R2CryptoReplayIntegrityGuard.decodeAndVerifyInPlace(
            SboxCryptor.forServerDownlink(0x42), registry, frame.clone(), frame.length, true);
    require(
        dirEval.shouldClose() && dirEval.reason() == Reason.INVALID_CRYPTOR_DIRECTION,
        "downlink SboxCryptor direction misuse");
    rejected++;

    return rejected;
  }

  private static boolean dispatchesSilentlyInBaseline(
      OpcodeRegistry registry, SessionManager sessions, int key, byte[] wire) {
    CaptureHandler capture = new CaptureHandler(key);
    ConnectionHandler handler =
        new ConnectionHandler(
            sessions,
            new FrameCodec(FrameCodec.Mode.FRAMED, 0),
            registry,
            Stage.GAME,
            capture,
            new AtomicLong(1_000_000L)::get);
    EmbeddedChannel ch = new EmbeddedChannel(handler);
    try {
      ByteBuf buf = Unpooled.wrappedBuffer(wire);
      ch.writeInbound(buf);
      require(buf.refCnt() == 0, "ByteBuf leaked during baseline dispatch");
      return !capture.packets.isEmpty();
    } finally {
      ch.finishAndReleaseAll();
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

  private static void printSummary(
      BitFlipStats bitFlipStats,
      TruncationStats truncStats,
      ReplayStats replayStats,
      int containerBlocked,
      int normalPassed,
      int downgradeRejected,
      int residualSessions,
      long elapsedMs) {
    System.out.printf(
        "L051_R2_FUZZ_SUMMARY seed=0x%08X elapsed_ms=%d residual_sessions=%d%n",
        SEED, elapsedMs, residualSessions);
    System.out.printf(
        "  [1] ciphertext_bitflips=%d baseline_silent=%d/%d guard_rejected=%d/%d (100.00%%)%n",
        bitFlipStats.total,
        bitFlipStats.baselineSilentDispatch,
        bitFlipStats.total,
        bitFlipStats.guardRejected,
        bitFlipStats.total);
    System.out.printf(
        "  [2] length_truncations=%d baseline_silent=%d/%d guard_rejected=%d/%d (100.00%%)%n",
        truncStats.total,
        truncStats.baselineSilentTrunc,
        truncStats.total,
        truncStats.guardRejected,
        truncStats.total);
    System.out.printf(
        "  [3] replay_samples=%d exact_window_rejected=%d desync_rejected=%d total_rejected=%d/%d (100.00%%)%n",
        replayStats.total,
        replayStats.exactWindowRejected,
        replayStats.desyncRejected,
        replayStats.rejected,
        replayStats.total);
    System.out.printf(
        "  [4] container_smuggle_blocked=%d/%d (100.00%%)%n",
        containerBlocked, CONTAINER_SMUGGLE_CASES);
    System.out.printf(
        "  [5] normal_encrypted_roundtrip=%d/%d byte_exact=100.00%%%n",
        normalPassed, NORMAL_ROUNDTRIP_CASES);
    System.out.printf("  [6] non_sbox_downgrade_rejected=%d/4 (100.00%%)%n", downgradeRejected);
    System.out.println("L051_R2CryptoReplayFuzzTest: ALL PASSED");
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L051_R2CryptoReplayFuzzTest failed: " + message);
    }
  }

  private static final class CaptureHandler implements StageHandler {
    private final int key;
    private final List<Packet> packets = new ArrayList<>();

    private CaptureHandler(int key) {
      this.key = key;
    }

    @Override
    public Stage stage() {
      return Stage.GAME;
    }

    @Override
    public void onConnect(Session session) {
      session.account("l051_r2_probe");
      session.enableCrypt(this.key, this.key);
    }

    @Override
    public void onPacket(Session session, Packet packet) {
      this.packets.add(packet);
    }
  }

  private static final class FakeNonSboxCryptor implements ICryptor {
    @Override
    public String name() {
      return "fake-non-sbox";
    }

    @Override
    public byte[] encode(byte[] payload, int offset, int length) {
      return Arrays.copyOfRange(payload, offset, offset + length);
    }

    @Override
    public byte[] decode(byte[] payload, int offset, int length) {
      return Arrays.copyOfRange(payload, offset, offset + length);
    }

    @Override
    public ICryptor fresh() {
      return new FakeNonSboxCryptor();
    }
  }
}
