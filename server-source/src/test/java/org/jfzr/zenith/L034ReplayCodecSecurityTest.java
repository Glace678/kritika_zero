// 【模块职责】验证 Zstd 有界流式解压熔断、魔数校验、编码器边界与 KD2 块解码器完整性闭环。
// 【上下游】使用本地可执行脚本桩驱动 MatchReplayArchiveService、ReplayBlockDecoder、ReplayCompression 与 ReplayBlockEncoder。
// 【不变量】无需系统预装 zstd；所有临时目录与子进程在测试结束时彻底清理，无堆 OOM。
// 【修改指南】新增 KD2 校验规则或压缩熔断阈值时，同步补充对应的正反例断言。
package org.jfzr.zenith;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Comparator;
import org.jfzr.feature.replay.MatchReplayArchiveService;
import org.jfzr.feature.replay.ReplayBlockDecoder;

public final class L034ReplayCodecSecurityTest {
  private static final byte[] ZSTD_MAGIC = {0x28, (byte) 0xB5, 0x2F, (byte) 0xFD};

  private L034ReplayCodecSecurityTest() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("l034-replay-security-");
    try {
      Path validZstd = writeStub(root, "valid-zstd.sh", validZstdScript());
      Path forgedZstd = writeStub(root, "forged-zstd.sh", "#!/bin/sh\nprintf 'NOTZ'\n");
      Path bombZstd =
          writeStub(
              root,
              "bomb-zstd.sh",
              "#!/bin/sh\nexec dd if=/dev/zero bs=8192 count=16384 2>/dev/null\n");
      Path trailingZstd =
          writeStub(
              root,
              "trailing-zstd.sh",
              "#!/bin/sh\ntail -c +5 \"$5\"\nprintf 'X'\n");
      Path hangZstd = writeStub(root, "hang-zstd.sh", "#!/bin/sh\nexec sleep 30\n");

      verifyForgedMagicRejected(root, forgedZstd);
      verifyDecompressionBombAndTimeout(root, validZstd, bombZstd, trailingZstd, hangZstd);
      verifyEncoderBoundsAndUnsignedMask();
      verifyKd2RoundTripAndTamperRejection(root, validZstd);
      verifyDecodeBlockVarintBoundaries();
      verifyDecodedHeapBudgetAndStreaming(root, validZstd);
      System.out.println("L034_REPLAY_CODEC_SECURITY_OK");
    } finally {
      deleteTree(root);
    }
  }

  private static String validZstdScript() {
    return "#!/bin/sh\n"
        + "for arg in \"$@\"; do\n"
        + "  if [ \"$arg\" = \"-d\" ]; then\n"
        + "    exec tail -c +5 \"$5\"\n"
        + "  fi\n"
        + "done\n"
        + "printf '\\050\\265\\057\\375'\n"
        + "exec cat \"$6\"\n";
  }

  private static Path writeStub(Path dir, String name, String content) throws IOException {
    Path script = dir.resolve(name);
    Files.writeString(script, content, StandardCharsets.UTF_8);
    Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
    return script;
  }

  private static void verifyForgedMagicRejected(Path root, Path forgedZstd) throws Exception {
    Path target = root.resolve("forged.kd2");
    int[][] sample = new int[2][11];
    try (var svc =
        new MatchReplayArchiveService(
            target, forgedZstd, MatchReplayArchiveService.Source.CONTROLLED_FIXTURE, 20, 2)) {
      svc.append(sample);
      expectThrows(IOException.class, svc::seal, "forged NOTZ magic must be rejected on seal");
    }
    assertTrue(!Files.exists(target), "forged archive must not be published");
  }

  private static void verifyDecompressionBombAndTimeout(
      Path root, Path validZstd, Path bombZstd, Path trailingZstd, Path hangZstd)
      throws Exception {
    Path scratch = Files.createDirectory(root.resolve("zstd-scratch"));
    byte[] smallPayload = new byte[5000];
    System.arraycopy(ZSTD_MAGIC, 0, smallPayload, 0, 4);

    Object bombComp = newReplayCompression(bombZstd, scratch);
    long beforeUsed = usedHeapBytes();
    expectThrows(
        IOException.class,
        () -> invokeDecompress(bombComp, smallPayload, 500_000),
        "100x decompression bomb must trip expansion ratio circuit breaker");
    long afterUsed = usedHeapBytes();
    assertTrue(
        afterUsed - beforeUsed < 16L * 1024 * 1024,
        "decompression bomb caused excessive heap growth");

    byte[] largePayload = new byte[50_000];
    System.arraycopy(ZSTD_MAGIC, 0, largePayload, 0, 4);
    expectThrows(
        IOException.class,
        () -> invokeDecompress(bombComp, largePayload, 1_048_576),
        "1 MiB hard cap bomb must be aborted");

    byte[] badMagic = {'N', 'O', 'T', 'Z', 1, 2, 3, 4};
    Object validComp = newReplayCompression(validZstd, scratch);
    expectThrows(
        IOException.class,
        () -> invokeDecompress(validComp, badMagic, 4),
        "non-zstd magic must be rejected in decompress");

    byte[] validCompressed = new byte[20];
    System.arraycopy(ZSTD_MAGIC, 0, validCompressed, 0, 4);
    Object trailingComp = newReplayCompression(trailingZstd, scratch);
    expectThrows(
        IOException.class,
        () -> invokeDecompress(trailingComp, validCompressed, 16),
        "extra trailing byte in stdout must be rejected");

    Object hangComp = newReplayCompression(hangZstd, scratch);
    expectThrows(
        IOException.class,
        () -> invokeDecompress(hangComp, validCompressed, 16),
        "hanging zstd process must time out and be killed");

    try (var entries = Files.list(scratch)) {
      long leaked = entries.filter(p -> p.getFileName().toString().startsWith("dec-")).count();
      assertTrue(leaked == 0, "leaked temporary dec-*.zst files: " + leaked);
    }
  }

  private static void verifyEncoderBoundsAndUnsignedMask() throws Exception {
    expectThrows(
        IllegalArgumentException.class,
        () -> newReplayBlockEncoder(0),
        "tracks == 0 must be rejected");
    expectThrows(
        IllegalArgumentException.class,
        () -> newReplayBlockEncoder(-3),
        "negative tracks must be rejected");
    expectThrows(
        IllegalArgumentException.class,
        () -> newReplayBlockEncoder(17),
        "tracks > 16 must be rejected");

    Object enc16 = newReplayBlockEncoder(16);
    expectThrows(
        IllegalArgumentException.class,
        () -> invokeEncoderAdd(enc16, null),
        "null sample must be rejected");
    int[][] nullRow = new int[16][];
    expectThrows(
        IllegalArgumentException.class,
        () -> invokeEncoderAdd(enc16, nullRow),
        "null track row must be rejected");

    int[][] frame16 = new int[16][11];
    frame16[15][0] = 42;
    invokeEncoderAdd(enc16, frame16);
    byte[] encoded = invokeEncoderBytes(enc16);
    assertTrue(
        (encoded[0] & 0xFF) == 0xFF
            && (encoded[1] & 0xFF) == 0xFF
            && (encoded[2] & 0xFF) == 0x03,
        "16-track mask must encode as 3-byte unsigned varint 0xFFFF, not 10-byte negative varint");

    verifyEncoderBlockSizeLimit();
  }

  private static void verifyEncoderBlockSizeLimit() throws Exception {
    Object enc = newReplayBlockEncoder(16);
    int[][] sample = new int[16][11];
    boolean hitLimit = false;
    for (int f = 0; f < 30_000; f++) {
      for (int t = 0; t < 16; t++) {
        for (int c = 0; c < 11; c++) {
          sample[t][c] = ((f + t + c) & 1) == 0 ? Integer.MAX_VALUE : Integer.MIN_VALUE;
        }
      }
      try {
        invokeEncoderAdd(enc, sample);
      } catch (IllegalStateException expected) {
        hitLimit = true;
        break;
      }
    }
    assertTrue(hitLimit, "encoder must reject block exceeding 1 MiB raw byte limit");
  }

  private static void verifyKd2RoundTripAndTamperRejection(Path root, Path validZstd)
      throws Exception {
    Path kd2 = root.resolve("valid.kd2");
    int tracks = 4;
    int rate = 2; // span = 10 frames per block -> 25 frames = 3 blocks
    int totalFrames = 25;
    int[][][] input = buildSyntheticFrames(totalFrames, tracks);

    try (var svc =
        new MatchReplayArchiveService(
            kd2, validZstd, MatchReplayArchiveService.Source.AUTHORIZED_MATCH, rate, tracks)) {
      for (int f = 0; f < totalFrames; f++) {
        svc.append(input[f]);
      }
      svc.seal();
    }

    ReplayBlockDecoder.DecodedReplay decoded = MatchReplayArchiveService.readArchive(kd2, validZstd);
    assertTrue(
        decoded.header().source() == MatchReplayArchiveService.Source.AUTHORIZED_MATCH
            && decoded.header().tracks() == tracks
            && decoded.header().rate() == rate
            && decoded.header().frames() == totalFrames
            && decoded.header().blockCount() == 3,
        "decoded KD2 header mismatch");
    assertFramesEqual(input, decoded.frames());

    byte[] validBytes = Files.readAllBytes(kd2);
    int indexOffset = (int) decoded.header().indexOffset();
    verifyTamperedFiles(root, validZstd, validBytes, indexOffset);
  }

  private static void verifyTamperedFiles(
      Path root, Path validZstd, byte[] validBytes, int indexOffset) throws Exception {
    byte[] badHeaderMagic = validBytes.clone();
    badHeaderMagic[0] = 'X';
    expectDecodeRejected(root, "bad-header-magic.kd2", badHeaderMagic, validZstd);

    byte[] badIndexMagic = validBytes.clone();
    badIndexMagic[indexOffset] ^= 0x01;
    expectDecodeRejected(root, "bad-index-magic.kd2", badIndexMagic, validZstd);

    byte[] negCompLen = validBytes.clone();
    ByteBuffer.wrap(negCompLen).putInt(indexOffset + 4 + 8, -1);
    expectDecodeRejected(root, "neg-comp-len.kd2", negCompLen, validZstd);

    byte[] overflowOffset = validBytes.clone();
    ByteBuffer.wrap(overflowOffset).putLong(indexOffset + 4, Long.MAX_VALUE);
    expectDecodeRejected(root, "overflow-offset.kd2", overflowOffset, validZstd);

    byte[] hugeRawLen = validBytes.clone();
    ByteBuffer.wrap(hugeRawLen).putInt(indexOffset + 4 + 12, 2_000_000);
    expectDecodeRejected(root, "huge-raw-len.kd2", hugeRawLen, validZstd);

    byte[] badCrc = validBytes.clone();
    int oldCrc = ByteBuffer.wrap(badCrc).getInt(indexOffset + 4 + 16);
    ByteBuffer.wrap(badCrc).putInt(indexOffset + 4 + 16, ~oldCrc);
    expectDecodeRejected(root, "bad-crc.kd2", badCrc, validZstd);

    byte[] truncated = Arrays.copyOf(validBytes, validBytes.length - 5);
    expectDecodeRejected(root, "truncated.kd2", truncated, validZstd);

    byte[] trailingGarbage = Arrays.copyOf(validBytes, validBytes.length + 1);
    trailingGarbage[trailingGarbage.length - 1] = 0x7F;
    expectDecodeRejected(root, "trailing-garbage.kd2", trailingGarbage, validZstd);
  }

  private static void verifyDecodeBlockVarintBoundaries() throws Exception {
    byte[] truncated = {(byte) 0x80};
    expectThrows(
        IOException.class,
        () -> ReplayBlockDecoder.decodeBlock(truncated, 1, 1),
        "truncated varint must be rejected");

    byte[] overlong = new byte[11];
    Arrays.fill(overlong, 0, 10, (byte) 0x81);
    overlong[10] = 0x01;
    expectThrows(
        IOException.class,
        () -> ReplayBlockDecoder.decodeBlock(overlong, 1, 1),
        "overlong >10-byte varint must be rejected");

    byte[] invalidMask = {0x02}; // track bit 1 set when tracks == 1
    expectThrows(
        IOException.class,
        () -> ReplayBlockDecoder.decodeBlock(invalidMask, 1, 1),
        "out-of-range track mask must be rejected");

    Object enc = newReplayBlockEncoder(1);
    invokeEncoderAdd(enc, new int[1][11]);
    byte[] validRaw = invokeEncoderBytes(enc);
    byte[] rawWithTrailing = Arrays.copyOf(validRaw, validRaw.length + 1);
    expectThrows(
        IOException.class,
        () -> ReplayBlockDecoder.decodeBlock(rawWithTrailing, 1, 1),
        "trailing byte inside raw block must be rejected");
  }

  private static void verifyDecodedHeapBudgetAndStreaming(Path root, Path validZstd)
      throws Exception {
    verifyDecodeBlockHeapBudgetAndArgs();
    verifyCustomBudgetOverloadOnSmallArchive(root, validZstd);
    verifyMaxFrameArchiveBudgetAndStreaming(root, validZstd);
  }

  private static void verifyDecodeBlockHeapBudgetAndArgs() throws Exception {
    byte[] minimalRaw = {0x00};
    expectThrows(
        IOException.class,
        () -> ReplayBlockDecoder.decodeBlock(minimalRaw, 16, 0xFFFF),
        "decodeBlock with 65535 frames x 16 tracks must trip default 64 MiB heap budget");
    expectThrows(
        IllegalArgumentException.class,
        () -> ReplayBlockDecoder.decodeBlock(minimalRaw, 1, 1, 0L),
        "zero heap budget in decodeBlock must throw IllegalArgumentException");
    expectThrows(
        IllegalArgumentException.class,
        () -> ReplayBlockDecoder.decodeBlock(minimalRaw, 1, 1, -16L),
        "negative heap budget in decodeBlock must throw IllegalArgumentException");
    expectThrows(
        IllegalArgumentException.class,
        () -> ReplayBlockDecoder.estimateDecodedHeapBytes(-1, 1),
        "negative frames in estimateDecodedHeapBytes must throw IllegalArgumentException");
    assertTrue(
        ReplayBlockDecoder.estimateDecodedHeapBytes(Integer.MAX_VALUE, Integer.MAX_VALUE)
            == Long.MAX_VALUE,
        "estimateDecodedHeapBytes must saturate on overflow");
  }

  private static void verifyCustomBudgetOverloadOnSmallArchive(Path root, Path validZstd)
      throws Exception {
    Path smallKd2 = root.resolve("valid.kd2");
    long estimated = ReplayBlockDecoder.estimateDecodedHeapBytes(25, 4);
    assertTrue(
        estimated > 0L && estimated < ReplayBlockDecoder.DEFAULT_MAX_DECODED_HEAP_BYTES,
        "small archive heap estimate out of expected range: " + estimated);
    expectThrows(
        IllegalArgumentException.class,
        () -> MatchReplayArchiveService.readArchive(smallKd2, validZstd, 0L),
        "zero heap budget in readArchive must throw IllegalArgumentException");
    expectThrows(
        IOException.class,
        () -> MatchReplayArchiveService.readArchive(smallKd2, validZstd, estimated - 1L),
        "tight custom heap budget below estimate must reject readArchive");
    ReplayBlockDecoder.DecodedReplay exact =
        MatchReplayArchiveService.readArchive(smallKd2, validZstd, estimated);
    assertTrue(
        exact.frames().length == 25 && exact.header().tracks() == 4,
        "exact custom heap budget must allow readArchive");
  }

  private static void verifyMaxFrameArchiveBudgetAndStreaming(Path root, Path validZstd)
      throws Exception {
    Path maxKd2 = root.resolve("max-stationary.kd2");
    int tracks = 16;
    int rate = 120; // span = 600 frames/block -> 432,000 frames = 720 blocks
    int totalFrames = 432_000;
    int[][] keyFrame = new int[tracks][11];
    for (int t = 0; t < tracks; t++) {
      for (int c = 0; c < 11; c++) {
        keyFrame[t][c] = (t + 1) * 100 + c;
      }
    }
    int[][] lastFrame = new int[tracks][11];
    for (int t = 0; t < tracks; t++) {
      lastFrame[t] = keyFrame[t].clone();
    }
    lastFrame[tracks - 1][10] = 987_654;

    try (var svc =
        new MatchReplayArchiveService(
            maxKd2, validZstd, MatchReplayArchiveService.Source.CONTROLLED_FIXTURE, rate, tracks)) {
      for (int f = 0; f < totalFrames - 1; f++) {
        svc.append(keyFrame);
      }
      svc.append(lastFrame);
      svc.seal();
    }

    long beforeTempDirs = countDecodeTempDirs();
    long beforeUsed = usedHeapBytes();
    expectThrows(
        IOException.class,
        () -> MatchReplayArchiveService.readArchive(maxKd2, validZstd),
        "432000 x 16 archive must be rejected with IOException instead of OOM");
    long afterUsed = usedHeapBytes();
    assertTrue(
        afterUsed - beforeUsed < 32L * 1024 * 1024,
        "rejected oversized decode caused excessive heap growth: " + (afterUsed - beforeUsed));
    assertTrue(
        countDecodeTempDirs() == beforeTempDirs,
        "temp p18-decode-* directory leaked after heap budget rejection");

    int[] blocksSeen = {0};
    int[] framesSeen = {0};
    ReplayBlockDecoder.Header streamedHeader =
        ReplayBlockDecoder.decodeBlocks(
            maxKd2,
            validZstd,
            (header, blockIndex, startFrame, blockFrames) -> {
              assertTrue(blockIndex == blocksSeen[0], "unexpected blockIndex: " + blockIndex);
              assertTrue(startFrame == framesSeen[0], "unexpected startFrame: " + startFrame);
              assertTrue(blockFrames.length == 600, "unexpected block length: " + blockFrames.length);
              if (blockIndex == 0) {
                assertFrameEqual(keyFrame, blockFrames[0], "first keyframe mismatch");
              }
              if (blockIndex == 719) {
                assertFrameEqual(keyFrame, blockFrames[0], "last block keyframe mismatch");
                assertFrameEqual(lastFrame, blockFrames[blockFrames.length - 1], "final frame mismatch");
              }
              blocksSeen[0]++;
              framesSeen[0] += blockFrames.length;
            });
    assertTrue(
        streamedHeader.frames() == totalFrames
            && streamedHeader.tracks() == tracks
            && streamedHeader.blockCount() == 720
            && blocksSeen[0] == 720
            && framesSeen[0] == totalFrames,
        "streaming decodeBlocks did not traverse all 720 blocks / 432000 frames");
    assertTrue(
        countDecodeTempDirs() == beforeTempDirs,
        "temp p18-decode-* directory leaked after streaming decodeBlocks");

    expectThrows(
        IOException.class,
        () ->
            ReplayBlockDecoder.decodeBlocks(
                maxKd2,
                validZstd,
                (header, blockIndex, startFrame, blockFrames) -> {
                  throw new IOException("consumer abort");
                }),
        "consumer IOException must propagate from decodeBlocks");
    assertTrue(
        countDecodeTempDirs() == beforeTempDirs,
        "temp p18-decode-* directory leaked after consumer exception");
  }

  private static void assertFrameEqual(int[][] expected, int[][] actual, String message) {
    assertTrue(expected.length == actual.length, message + " (track count)");
    for (int t = 0; t < expected.length; t++) {
      assertTrue(Arrays.equals(expected[t], actual[t]), message + " (track " + t + ")");
    }
  }

  private static long countDecodeTempDirs() throws IOException {
    Path tmpDir = Path.of(System.getProperty("java.io.tmpdir"));
    try (var entries = Files.list(tmpDir)) {
      return entries.filter(p -> p.getFileName().toString().startsWith("p18-decode-")).count();
    }
  }

  private static int[][][] buildSyntheticFrames(int totalFrames, int tracks) {
    int[][][] input = new int[totalFrames][tracks][11];
    for (int f = 0; f < totalFrames; f++) {
      for (int t = 0; t < tracks; t++) {
        if (f == 3) {
          input[f][t] = input[f - 1][t].clone();
          continue;
        }
        for (int c = 0; c < 11; c++) {
          if (c == 7 && (f + t) % 2 == 0) {
            input[f][t][c] = MatchReplayArchiveService.UNKNOWN;
          } else if (c == 8 && f == 5) {
            input[f][t][c] = Integer.MAX_VALUE;
          } else {
            input[f][t][c] = (f * 37 - t * 13 + c * 101) * ((c % 2 == 0) ? 1 : -1);
          }
        }
      }
    }
    return input;
  }

  private static void assertFramesEqual(int[][][] expected, int[][][] actual) {
    assertTrue(expected.length == actual.length, "frame count mismatch");
    for (int f = 0; f < expected.length; f++) {
      assertTrue(expected[f].length == actual[f].length, "track count mismatch at frame " + f);
      for (int t = 0; t < expected[f].length; t++) {
        assertTrue(
            Arrays.equals(expected[f][t], actual[f][t]),
            "channel mismatch at frame " + f + " track " + t);
      }
    }
  }

  private static void expectDecodeRejected(
      Path root, String name, byte[] data, Path validZstd) throws Exception {
    Path file = root.resolve(name);
    Files.write(file, data);
    expectThrows(
        IOException.class,
        () -> ReplayBlockDecoder.decode(file, validZstd),
        "tampered archive must be rejected: " + name);
  }

  private static Object newReplayCompression(Path executable, Path scratch) throws Exception {
    Class<?> cls = Class.forName("org.jfzr.feature.replay.ReplayCompression");
    Constructor<?> ctor = cls.getDeclaredConstructor(Path.class, Path.class);
    ctor.setAccessible(true);
    return unwrap(() -> ctor.newInstance(executable, scratch));
  }

  private static byte[] invokeDecompress(Object comp, byte[] compressed, int expectedRaw)
      throws Exception {
    Method m = comp.getClass().getDeclaredMethod("decompress", byte[].class, int.class);
    m.setAccessible(true);
    return (byte[]) unwrap(() -> m.invoke(comp, compressed, expectedRaw));
  }

  private static Object newReplayBlockEncoder(int tracks) throws Exception {
    Class<?> cls = Class.forName("org.jfzr.feature.replay.ReplayBlockEncoder");
    Constructor<?> ctor = cls.getDeclaredConstructor(int.class);
    ctor.setAccessible(true);
    return unwrap(() -> ctor.newInstance(tracks));
  }

  private static void invokeEncoderAdd(Object enc, int[][] sample) throws Exception {
    Method m = enc.getClass().getDeclaredMethod("add", int[][].class);
    m.setAccessible(true);
    unwrap(() -> m.invoke(enc, (Object) sample));
  }

  private static byte[] invokeEncoderBytes(Object enc) throws Exception {
    Method m = enc.getClass().getDeclaredMethod("bytes");
    m.setAccessible(true);
    return (byte[]) unwrap(() -> m.invoke(enc));
  }

  private interface ThrowingSupplier {
    Object get() throws Exception;
  }

  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static Object unwrap(ThrowingSupplier action) throws Exception {
    try {
      return action.get();
    } catch (InvocationTargetException e) {
      if (e.getCause() instanceof Exception ex) {
        throw ex;
      }
      throw e;
    }
  }

  private static void expectThrows(
      Class<? extends Throwable> expected, ThrowingRunnable action, String message)
      throws Exception {
    try {
      action.run();
    } catch (Throwable t) {
      if (expected.isInstance(t)) {
        return;
      }
      throw new AssertionError(message + " (unexpected exception: " + t + ")", t);
    }
    throw new AssertionError(message);
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static long usedHeapBytes() {
    Runtime rt = Runtime.getRuntime();
    return rt.totalMemory() - rt.freeMemory();
  }

  private static void deleteTree(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
