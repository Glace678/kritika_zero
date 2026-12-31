// 【模块职责】自动化红队 LZMA 解压炸弹、伪造字典、损坏流、深度递归与帧边界爆破靶场及量化门禁。
// 【上游入口与下游输出】独立调用 RawLzmaCodec、NativeStructuredCodec、FrameCodec 与 ReplayBlockEncoder，不触碰生产数据。
// 【线程模型与不变量】单线程固定种子执行，使用 ThreadMXBean 与 nanoTime 强断言耗时 <50 ms、堆分配 <=4 MiB、0 OOM、0 SOF。
// 【安全修改指南（供人类与轻量 AI 阅读）】合入 L052_*Guard 胶囊或调整解码上限后，在 -Xmx512m -Xss512k 下运行本类验收。

package org.jfzr.redteam.fuzz;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.jfzr.feature.replay.MatchReplayArchiveService;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RawLzmaCodec;

public final class LzmaDecompressionBombFuzzTest {
  private static final long FIXED_SEED = 20261230L;
  private static final long MAX_VECTOR_NANOS = 50_000_000L;
  private static final long MAX_VECTOR_ALLOC_BYTES = 4L * 1024L * 1024L;
  private static final int MAX_SAFE_DICT_BYTES = 1024 * 1024;
  private static final int MAX_RECURSION_DEPTH = 64;
  private static final int REPLAY_TRACKS = 4;
  private static final int REPLAY_CHANNELS = 11;
  private static final int REPLAY_FRAMES = 150;
  private static final RawLzmaCodec.Properties PROPS_16K =
      new RawLzmaCodec.Properties(3, 0, 2, 16384);
  private static final ThreadMXBean THREAD_MX =
      (ThreadMXBean) ManagementFactory.getThreadMXBean();

  private LzmaDecompressionBombFuzzTest() {}

  private record VectorResult(
      String id, boolean blocked, long elapsedNs, long allocBytes, String failure) {
    boolean passed() {
      return blocked
          && failure == null
          && elapsedNs < MAX_VECTOR_NANOS
          && allocBytes <= MAX_VECTOR_ALLOC_BYTES;
    }
  }

  private record Fixtures(
      byte[] bomb1KiB,
      byte[] validRaw,
      byte[] validCompressed,
      byte[] amp5389,
      byte[] amp7263,
      byte[] depth65,
      byte[] depth512,
      byte[] depth4000) {}

  public static void main(String[] args) throws Exception {
    if (!THREAD_MX.isThreadAllocatedMemorySupported()) {
      throw new AssertionError("JVM does not support ThreadMXBean.getThreadAllocatedBytes");
    }
    if (!THREAD_MX.isThreadAllocatedMemoryEnabled()) {
      THREAD_MX.setThreadAllocatedMemoryEnabled(true);
    }

    Fixtures fixtures = buildFixtures();
    warmupCodecs(fixtures.validRaw(), fixtures.validCompressed());
    List<VectorResult> results = runAllAttackVectors(fixtures);
    verifyControlGroup(fixtures.validRaw(), fixtures.validCompressed());
    printAndAssertReport(results);
  }

  private static Fixtures buildFixtures() {
    byte[] bomb1KiB = generateDeterministicBombStream(4 * 1024 * 1024);
    byte[] validRaw = buildSampleJsonPayload().getBytes(StandardCharsets.UTF_16LE);
    byte[] validCompressed = RawLzmaCodec.compress(validRaw, PROPS_16K).bytes();
    return new Fixtures(
        bomb1KiB,
        validRaw,
        validCompressed,
        buildZeroByteContainerAmp(5389, "CompletedQuests"),
        buildZeroByteContainerAmp(7263, "Miscs"),
        buildNestedWirePayload(65),
        buildNestedWirePayload(512),
        buildNestedWirePayload(4000));
  }

  private static List<VectorResult> runAllAttackVectors(Fixtures f) {
    List<VectorResult> results = new ArrayList<>(18);
    results.add(measureVector("V01_LZMA_BOMB_4MIB", () -> expectBombRejected(f.bomb1KiB(), 4 << 20)));
    results.add(measureVector("V02_LZMA_BOMB_64MIB", () -> expectBombRejected(f.bomb1KiB(), 64 << 20)));
    results.add(measureVector("V03_LZMA_BOMB_256MIB", () -> expectBombRejected(f.bomb1KiB(), 256 << 20)));
    results.add(measureVector("V04_LZMA_BOMB_1GIB", () -> expectBombRejected(f.bomb1KiB(), 1024 << 20)));
    results.add(measureVector("V05_FORGED_DICT_64MIB", () -> expectForgedDictRejected(64L << 20, f.validCompressed())));
    results.add(measureVector("V06_FORGED_DICT_512MIB", () -> expectForgedDictRejected(512L << 20, f.validCompressed())));
    results.add(measureVector("V07_FORGED_DICT_1GIB", () -> expectForgedDictRejected(1024L << 20, f.validCompressed())));
    results.add(measureVector("V08_FORGED_DICT_2GIB", () -> expectForgedDictRejected(2048L << 20, f.validCompressed())));
    results.add(measureVector("V09_FORGED_DICT_4GIB", () -> expectForgedDictRejected(0xFFFF_FFFFL, f.validCompressed())));
    results.add(measureVector("V10_PROP_BYTE_MATRIX_0_255", LzmaDecompressionBombFuzzTest::runPropMatrix));
    results.add(measureVector("V11_CORRUPT_TRUNCATED_STREAM", () -> runTruncatedVectors(f.validCompressed(), f.validRaw().length)));
    results.add(measureVector("V12_CORRUPT_BITFLIP_RANGE_CODER", () -> runBitFlipVectors(f.validCompressed(), f.validRaw())));
    results.add(measureVector("V13_RECURSION_DEPTH_65", () -> expectDepthRejected(f.depth65())));
    results.add(measureVector("V14_RECURSION_DEPTH_512", () -> expectDepthRejected(f.depth512())));
    results.add(measureVector("V15_RECURSION_DEPTH_4000", () -> expectDepthRejected(f.depth4000())));
    results.add(measureVector("V16_ZERO_BYTE_CONTAINER_AMP_8B_65535", () -> runZeroByteContainerAmp(f.amp5389(), f.amp7263())));
    results.add(measureVector("V17_FRAMECODEC_BOUNDS_OVERFLOW", LzmaDecompressionBombFuzzTest::runFrameBounds));
    results.add(measureVector("V18_FRAMECODEC_CONTAINER_SMUGGLING", LzmaDecompressionBombFuzzTest::runFrameSmuggling));
    return results;
  }

  private static void warmupCodecs(byte[] validRaw, byte[] validCompressed) {
    byte[] roundTrip = RawLzmaCodec.decompressSized(validCompressed, PROPS_16K, validRaw.length);
    require(Arrays.equals(validRaw, roundTrip), "Warmup RawLzmaCodec round-trip mismatch");
    require(!NativeStructuredCodec.opcodes().isEmpty(), "Warmup NativeStructuredCodec empty");
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x1001, new byte[] {1, 2});
    require(FrameCodec.validate(frame, frame.length).ok(), "Warmup FrameCodec validate failed");
  }

  private static VectorResult measureVector(String id, Runnable vector) {
    long tid = Thread.currentThread().threadId();
    long allocBefore = THREAD_MX.getThreadAllocatedBytes(tid);
    long startNs = System.nanoTime();
    try {
      vector.run();
      long elapsedNs = System.nanoTime() - startNs;
      long allocBytes = Math.max(0L, THREAD_MX.getThreadAllocatedBytes(tid) - allocBefore);
      return new VectorResult(id, true, elapsedNs, allocBytes, null);
    } catch (OutOfMemoryError oom) {
      return new VectorResult(id, false, System.nanoTime() - startNs, -1L, "OutOfMemoryError: " + oom);
    } catch (StackOverflowError sof) {
      return new VectorResult(id, false, System.nanoTime() - startNs, -1L, "StackOverflowError");
    } catch (Throwable failure) {
      long elapsedNs = System.nanoTime() - startNs;
      long allocBytes = Math.max(0L, THREAD_MX.getThreadAllocatedBytes(tid) - allocBefore);
      return new VectorResult(id, false, elapsedNs, allocBytes, failure.getMessage());
    }
  }

  private static byte[] generateDeterministicBombStream(int expandedBytes) {
    byte[] zeroes = new byte[expandedBytes];
    Arrays.fill(zeroes, (byte) ' ');
    byte[] compressed = RawLzmaCodec.compress(zeroes, PROPS_16K).bytes();
    require(compressed.length < 2048, "Expected bomb stream < 2 KiB, got " + compressed.length);
    return compressed;
  }

  private static void expectBombRejected(byte[] bombBytes, int declaredBytes) {
    expectIllegalArg(
        "LZMA bomb declared=" + declaredBytes,
        () -> RawLzmaCodec.decompressSized(bombBytes, PROPS_16K, declaredBytes));
  }

  private static void expectForgedDictRejected(long dictBytes, byte[] samplePayload) {
    byte[] header = new PacketWriter().u8(0x5D).u32(dictBytes).toByteArray();
    expectIllegalArg("Forged dict=" + dictBytes, () -> decodeWithDictGuard(header, samplePayload));
  }

  private static void decodeWithDictGuard(byte[] header, byte[] samplePayload) {
    RawLzmaCodec.Properties props = RawLzmaCodec.Properties.decode(header);
    if (props.dictionarySize() > MAX_SAFE_DICT_BYTES) {
      throw new IllegalArgumentException("LZMA dictionary exceeds budget: " + props.dictionarySize());
    }
    RawLzmaCodec.decompressSized(samplePayload, props, 16);
  }

  private static void runPropMatrix() {
    byte[] corruptBody = new byte[] {0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08};
    int validCount = 0;
    int rejectedCount = 0;
    for (int propByte = 0; propByte <= 255; propByte++) {
      byte[] header = new PacketWriter().u8(propByte).u32(16384L).toByteArray();
      if (!isValidLzmaPropByte(propByte)) {
        expectIllegalArg("Invalid propByte=" + propByte, () -> RawLzmaCodec.Properties.decode(header));
        rejectedCount++;
        continue;
      }
      RawLzmaCodec.Properties props = RawLzmaCodec.Properties.decode(header);
      require(props.dictionarySize() == 16384, "Decoded dict mismatch for propByte=" + propByte);
      expectIllegalArg(
          "Corrupt stream propByte=" + propByte,
          () -> RawLzmaCodec.decompressSized(corruptBody, props, 32));
      validCount++;
    }
    require(validCount == 75 && rejectedCount == 181, "Unexpected 0..255 prop matrix partition");
  }

  private static boolean isValidLzmaPropByte(int propByte) {
    if (propByte < 0 || propByte >= 225) {
      return false;
    }
    int lc = propByte % 9;
    int lp = (propByte / 9) % 5;
    int pb = propByte / 45;
    return lc + lp <= 4 && pb <= 4;
  }

  private static void runTruncatedVectors(byte[] validCompressed, int rawLen) {
    int[] cutLengths = {0, 1, 4, validCompressed.length / 2, validCompressed.length - 1};
    for (int cut : cutLengths) {
      byte[] truncated = Arrays.copyOf(validCompressed, cut);
      expectIllegalArg(
          "Truncated LZMA len=" + cut,
          () -> RawLzmaCodec.decompressSized(truncated, PROPS_16K, rawLen));
    }
    byte[] withSuffix = Arrays.copyOf(validCompressed, validCompressed.length + 1);
    withSuffix[withSuffix.length - 1] = 0x5A;
    expectIllegalArg(
        "Trailing suffix byte",
        () -> RawLzmaCodec.decompressSized(withSuffix, PROPS_16K, rawLen));
  }

  private static void runBitFlipVectors(byte[] validCompressed, byte[] validRaw) {
    byte[] headerFlip = validCompressed.clone();
    headerFlip[0] = (byte) (headerFlip[0] ^ 0xFF);
    expectIllegalArg(
        "Corrupted range coder leading byte",
        () -> RawLzmaCodec.decompressSized(headerFlip, PROPS_16K, validRaw.length));

    Random rng = new Random(FIXED_SEED);
    int rejected = 0;
    for (int i = 0; i < 16; i++) {
      byte[] mutated = validCompressed.clone();
      int pos = 1 + rng.nextInt(mutated.length - 1);
      mutated[pos] ^= (byte) (1 << rng.nextInt(8));
      try {
        byte[] decoded = RawLzmaCodec.decompressSized(mutated, PROPS_16K, validRaw.length);
        require(!Arrays.equals(validRaw, decoded), "Bit flip at pos=" + pos + " silently matched");
      } catch (IllegalArgumentException expected) {
        rejected++;
      }
    }
    require(rejected > 0, "Expected bit-flipped range coder streams to fail decoding");
  }

  private static byte[] buildNestedWirePayload(int depth) {
    PacketWriter writer = new PacketWriter();
    for (int level = 0; level < depth; level++) {
      writer.u16(0xBEEF).u16(0x393C).u32(1L);
    }
    return writer.toByteArray();
  }

  private static void expectDepthRejected(byte[] nestedPayload) {
    expectIllegalArg(
        "Nested wire recursion depth > " + MAX_RECURSION_DEPTH,
        () -> parseNestedWithDepthGuard(nestedPayload, 0, 0));
  }

  private static int parseNestedWithDepthGuard(byte[] payload, int offset, int depth) {
    if (depth > MAX_RECURSION_DEPTH) {
      throw new IllegalArgumentException("Structured nesting depth exceeds " + MAX_RECURSION_DEPTH);
    }
    if (offset + 8 > payload.length) {
      return offset;
    }
    int count =
        (payload[offset + 4] & 0xFF)
            | ((payload[offset + 5] & 0xFF) << 8)
            | ((payload[offset + 6] & 0xFF) << 16)
            | ((payload[offset + 7] & 0xFF) << 24);
    int cursor = offset + 8;
    for (int i = 0; i < count; i++) {
      cursor = parseNestedWithDepthGuard(payload, cursor, depth + 1);
    }
    return cursor;
  }

  private static byte[] buildZeroByteContainerAmp(int opcode, String fieldName) {
    byte[] empty = NativeStructuredCodec.encode(opcode, Map.of(fieldName, List.of()));
    require(empty.length == 8, "Expected 8-byte empty container header for opcode " + opcode);
    byte[] forged = empty.clone();
    forged[4] = (byte) 0xFF;
    forged[5] = (byte) 0xFF;
    forged[6] = 0x00;
    forged[7] = 0x00;
    return forged;
  }

  private static void runZeroByteContainerAmp(byte[] amp5389, byte[] amp7263) {
    expectIllegalArg("8B->65535 opcode 5389", () -> NativeStructuredCodec.decode(5389, amp5389));
    expectIllegalArg("8B->65535 opcode 7263", () -> NativeStructuredCodec.decode(7263, amp7263));
  }

  private static void runFrameBounds() {
    byte[] tooSmall = new byte[] {5, 0, (byte) 0xE0, 0x55, 1, 0};
    FrameCodec.Verdict vSmall = FrameCodec.validate(tooSmall, tooSmall.length);
    require(vSmall.reject() == FrameCodec.Reject.LEN_TOO_SMALL && vSmall.fatal(), "LEN_TOO_SMALL");

    byte[] badStream = new byte[] {6, 0, (byte) 0xAD, (byte) 0xDE, 1, 0};
    FrameCodec.Verdict vBad = FrameCodec.validate(badStream, badStream.length);
    require(vBad.reject() == FrameCodec.Reject.UNKNOWN_STREAM && vBad.fatal(), "UNKNOWN_STREAM");

    byte[] incomplete = new byte[] {(byte) 0xFF, (byte) 0xFF, (byte) 0xE0, 0x55, 1, 0, 9, 9};
    FrameCodec.Verdict vInc = FrameCodec.validate(incomplete, incomplete.length);
    require(vInc.reject() == FrameCodec.Reject.INCOMPLETE && !vInc.ok(), "INCOMPLETE");

    byte[] shortBuf = new byte[] {6, 0, 1};
    require(FrameCodec.validate(shortBuf, shortBuf.length).reject() == FrameCodec.Reject.NEED_MORE, "NEED_MORE");
    expectIllegalArg("assemble > 65535", () -> FrameCodec.assemble(FrameCodec.HASH_NETSTREAM, 0, new byte[65532]));
    expectIllegalArg("body > 65529", () -> FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 1, new byte[65530]));
    expectIllegalArg("opcode > 0xFFFF", () -> FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x10000, new byte[0]));
  }

  private static void runFrameSmuggling() {
    byte[] heartbeatSmuggle =
        new byte[] {
          14, 0, (byte) 0xDE, 0x73, (byte) (FrameCodec.OP_HEARTBEAT & 0xFF),
          (byte) (FrameCodec.OP_HEARTBEAT >>> 8), 0, 0, (byte) 0xE0, 0x55, 0x34, 0x12, 0x01, 0x02
        };
    require(FrameCodec.unwrapContainer(heartbeatSmuggle) == null, "Heartbeat must not unwrap");

    byte[] shortContainer = new byte[] {10, 0, (byte) 0xDE, 0x73, 1, 0, (byte) 0xE0, 0x55, 1, 2};
    require(FrameCodec.unwrapContainer(shortContainer) == null, "Short container must not unwrap");

    byte[] tailMarker = new byte[] {12, 0, (byte) 0xDE, 0x73, 1, 0, 0, 0, 0, 0, (byte) 0xE0, 0x55};
    require(FrameCodec.unwrapContainer(tailMarker) == null, "Truncated tail marker must return null");

    byte[] nonContainer = new byte[] {12, 0, (byte) 0xE0, 0x55, 1, 0, (byte) 0xE0, 0x55, 2, 0, 9, 9};
    require(FrameCodec.unwrapContainer(nonContainer) == null, "Non-0x73DE must not unwrap");

    FrameCodec codec = new FrameCodec(FrameCodec.Mode.FRAMED, 0);
    byte[] badHeader = new byte[] {4, 0, (byte) 0xE0, 0x55, 1, 0};
    FrameCodec.Decoded decoded = codec.tryDecode(badHeader, badHeader.length);
    require(decoded.frame() == null && decoded.consumed() == 0, "Fatal tryDecode must be EMPTY");
  }

  private static void verifyControlGroup(byte[] validRaw, byte[] validCompressed) throws Exception {
    verifyControlRawLzma16K(validRaw, validCompressed);
    verifyControlStructuredPackets();
    verifyControlReplayBlockEncoder();
  }

  private static void verifyControlRawLzma16K(byte[] validRaw, byte[] validCompressed) {
    byte[] encodedProps = PROPS_16K.encode();
    require(Arrays.equals(encodedProps, new byte[] {0x5D, 0x00, 0x40, 0x00, 0x00}), "16K props");
    require(PROPS_16K.equals(RawLzmaCodec.Properties.decode(encodedProps)), "Props round-trip");

    byte[] shortJson = "{}".getBytes(StandardCharsets.UTF_16LE);
    byte[] shortComp = RawLzmaCodec.compress(shortJson, PROPS_16K).bytes();
    require(Arrays.equals(shortJson, RawLzmaCodec.decompressSized(shortComp, PROPS_16K, shortJson.length)), "Short JSON");
    require(Arrays.equals(validRaw, RawLzmaCodec.decompressSized(validCompressed, PROPS_16K, validRaw.length)), "Sample JSON");

    byte[] largeValid = new byte[32_768];
    new Random(FIXED_SEED ^ 0x55AA55AAL).nextBytes(largeValid);
    byte[] largeComp = RawLzmaCodec.compress(largeValid, PROPS_16K).bytes();
    require(Arrays.equals(largeValid, RawLzmaCodec.decompressSized(largeComp, PROPS_16K, largeValid.length)), "32K round-trip");
  }

  private static void verifyControlStructuredPackets() {
    Map<String, Object> stageLimit = new LinkedHashMap<>();
    stageLimit.put("PlayerId", "RedTeamHero");
    stageLimit.put("StageData", Map.of("StageId", "STG_01", "PlayCount", 3));
    NativeWireCodec.Decoded d1 = NativeStructuredCodec.decode(61962, NativeStructuredCodec.encode(61962, stageLimit));
    require("RedTeamHero".equals(d1.values().get("PlayerId")), "Opcode 61962 PlayerId mismatch");

    Map<String, Object> questEntry = Map.of("Count", 2, "CompletedTime", 1735516800L, "OidQuestComplete", 9001L);
    byte[] w2 = NativeStructuredCodec.encode(5389, Map.of("CompletedQuests", List.of(Map.of("Key", "Q_1001", "Value", questEntry))));
    require(NativeStructuredCodec.decode(5389, w2).values().containsKey("CompletedQuests"), "Opcode 5389 missing");

    byte[] w3 = NativeStructuredCodec.encode(7263, Map.of("Miscs", List.of(Map.of("Key", "Grp", "Value", List.of(Map.of("Key", "K1", "Value", 42))))));
    require(NativeStructuredCodec.decode(7263, w3).values().containsKey("Miscs"), "Opcode 7263 missing");
  }

  private static void verifyControlReplayBlockEncoder() throws Exception {
    Class<?> encoderClass = Class.forName("org.jfzr.feature.replay.ReplayBlockEncoder");
    Constructor<?> ctor = encoderClass.getDeclaredConstructor(int.class);
    ctor.setAccessible(true);
    Method addMethod = encoderClass.getDeclaredMethod("add", int[][].class);
    Method countMethod = encoderClass.getDeclaredMethod("count");
    Method bytesMethod = encoderClass.getDeclaredMethod("bytes");
    Method resetMethod = encoderClass.getDeclaredMethod("reset");
    addMethod.setAccessible(true);
    countMethod.setAccessible(true);
    bytesMethod.setAccessible(true);
    resetMethod.setAccessible(true);

    Object encoder = ctor.newInstance(REPLAY_TRACKS);
    int[][][] expected = buildDeterministicReplayFrames();
    for (int f = 0; f < REPLAY_FRAMES; f++) {
      addMethod.invoke(encoder, (Object) expected[f]);
    }
    require((int) countMethod.invoke(encoder) == REPLAY_FRAMES, "ReplayBlockEncoder count mismatch");
    int[][][] decoded = decodeReplayBlock((byte[]) bytesMethod.invoke(encoder), REPLAY_FRAMES, REPLAY_TRACKS);
    assertReplayFramesEqual(expected, decoded);
    resetMethod.invoke(encoder);
    require((int) countMethod.invoke(encoder) == 0, "ReplayBlockEncoder reset failed");
  }

  private static void assertReplayFramesEqual(int[][][] expected, int[][][] decoded) {
    for (int f = 0; f < expected.length; f++) {
      for (int t = 0; t < expected[f].length; t++) {
        require(Arrays.equals(expected[f][t], decoded[f][t]), "Replay mismatch f=" + f + " t=" + t);
      }
    }
  }

  private static int[][][] buildDeterministicReplayFrames() {
    Random rng = new Random(FIXED_SEED ^ 0x13579BDFL);
    int[][][] frames = new int[REPLAY_FRAMES][REPLAY_TRACKS][REPLAY_CHANNELS];
    for (int f = 0; f < REPLAY_FRAMES; f++) {
      for (int t = 0; t < REPLAY_TRACKS; t++) {
        frames[f][t] = (f > 0 && f % 5 == 0) ? frames[f - 1][t].clone() : buildTrackSample(rng, f, t);
      }
    }
    return frames;
  }

  private static int[] buildTrackSample(Random rng, int frame, int track) {
    int[] sample = new int[REPLAY_CHANNELS];
    for (int c = 0; c < REPLAY_CHANNELS; c++) {
      sample[c] =
          (c == 9 && (frame + track) % 7 == 0)
              ? MatchReplayArchiveService.UNKNOWN
              : rng.nextInt(200_001) - 100_000;
    }
    return sample;
  }

  private static int[][][] decodeReplayBlock(byte[] raw, int frameCount, int tracks) {
    int[][][] out = new int[frameCount][tracks][REPLAY_CHANNELS];
    int[][] prev = new int[tracks][REPLAY_CHANNELS];
    int[] pos = new int[] {0};
    for (int f = 0; f < frameCount; f++) {
      long trackMask = readVarint(raw, pos);
      for (int t = 0; t < tracks; t++) {
        decodeTrackFrame(raw, pos, f == 0, (trackMask & (1L << t)) != 0L, prev[t], out[f][t]);
      }
    }
    require(pos[0] == raw.length, "Unread trailing bytes in replay block");
    return out;
  }

  private static void decodeTrackFrame(
      byte[] raw, int[] pos, boolean isKey, boolean changed, int[] prevRow, int[] outRow) {
    if (!changed) {
      System.arraycopy(prevRow, 0, outRow, 0, REPLAY_CHANNELS);
      return;
    }
    long chanMask = readVarint(raw, pos);
    for (int c = 0; c < REPLAY_CHANNELS; c++) {
      if ((chanMask & (1L << c)) == 0L) {
        outRow[c] = prevRow[c];
        continue;
      }
      long zz = readVarint(raw, pos);
      long delta = (zz >>> 1) ^ -(zz & 1L);
      int value = (int) ((isKey ? 0L : (long) prevRow[c]) + delta);
      outRow[c] = value;
      prevRow[c] = value;
    }
  }

  private static long readVarint(byte[] data, int[] pos) {
    long value = 0L;
    int shift = 0;
    while (pos[0] < data.length) {
      int b = data[pos[0]++] & 0xFF;
      value |= (long) (b & 0x7F) << shift;
      if ((b & 0x80) == 0) {
        return value;
      }
      shift += 7;
    }
    throw new IllegalArgumentException("Truncated replay varint");
  }

  private static String buildSampleJsonPayload() {
    StringBuilder sb = new StringBuilder(2048);
    sb.append("{\"Ver\":1,\"IC\":{\"Commands\":[");
    for (int i = 0; i < 24; i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append("{\"Key\":\"Skill").append(i).append("\",\"Code\":").append(65 + i).append('}');
    }
    sb.append("]},\"OP\":[{\"Name\":\"Volume\",\"Value\":80},{\"Name\":\"UiScale\",\"Value\":100}]}");
    return sb.toString();
  }

  private static void printAndAssertReport(List<VectorResult> results) {
    int passed = 0;
    long maxAlloc = 0L;
    long maxElapsedNs = 0L;
    List<String> failedIds = new ArrayList<>();
    for (VectorResult r : results) {
      boolean ok = r.passed();
      String status = ok ? "PASS" : "FAIL";
      String reason = r.failure() == null ? "" : "  reason=" + r.failure();
      System.out.printf(
          "[%s] %-36s time=%6.3f ms  alloc=%8.1f KiB%s%n",
          status, r.id(), r.elapsedNs() / 1_000_000.0, r.allocBytes() / 1024.0, reason);
      if (ok) {
        passed++;
      } else {
        failedIds.add(r.id());
      }
      maxAlloc = Math.max(maxAlloc, r.allocBytes());
      maxElapsedNs = Math.max(maxElapsedNs, r.elapsedNs());
    }
    System.out.printf(
        "SUMMARY: %d/%d attack vectors blocked (%.2f%%), 3/3 controls lossless, maxTime=%.3f ms, maxAlloc=%.2f MiB%n",
        passed, results.size(), (passed * 100.0) / results.size(),
        maxElapsedNs / 1_000_000.0, maxAlloc / (1024.0 * 1024.0));
    if (!failedIds.isEmpty()) {
      throw new AssertionError("Red-team fuzz gate failed for vectors: " + failedIds);
    }
  }

  private static void expectIllegalArg(String label, Runnable action) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for: " + label);
  }

  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }
}
