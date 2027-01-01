// 【模块职责】验证 Zstd 有界流式解压熔断、魔数校验、编码器边界与 KD2 块解码器完整性闭环。
// 【上下游】使用本地可执行脚本桩驱动 MatchReplayArchiveService、ReplayBlockDecoder、ReplayCompression 与 ReplayBlockEncoder。
// 【不变量】无需系统预装 zstd；所有临时目录与子进程在测试结束时彻底清理，无堆 OOM。
// 【修改指南】新增 KD2 校验规则或压缩熔断阈值时，同步补充对应的正反例断言。
package org.jfzr.zenith;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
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
import java.util.zip.CRC32;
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
      Path zstdSpawnLog = root.resolve("zstd-spawns.log");
      Path countingZstd = writeStub(root, "counting-zstd.sh", countingZstdScript(zstdSpawnLog));

      verifyForgedMagicRejected(root, forgedZstd);
      verifyDecompressionBombAndTimeout(root, validZstd, bombZstd, trailingZstd, hangZstd);
      verifyEncoderBoundsAndUnsignedMask();
      verifyKd2RoundTripAndTamperRejection(root, validZstd);
      verifyStrictBlockLayoutAndBudget(root, validZstd, countingZstd, zstdSpawnLog);
      verifyDecodeBlockVarintBoundaries();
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

  private static String countingZstdScript(Path spawnLog) {
    return "#!/bin/sh\n"
        + "printf '1\\n' >> \""
        + spawnLog.toAbsolutePath()
        + "\"\n"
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

  private static void verifyStrictBlockLayoutAndBudget(
      Path root, Path validZstd, Path countingZstd, Path spawnLog) throws Exception {
    int[] legalFrameCounts = {1, 10, 20, 25};
    Path multiBlockArchive = null;
    byte[] multiBlockBytes = null;
    int multiBlockIndexOffset = 0;
    for (int count : legalFrameCounts) {
      Path kd2 = root.resolve("legal-" + count + ".kd2");
      int[][][] input = buildSyntheticFrames(count, 4);
      try (var svc =
          new MatchReplayArchiveService(
              kd2, validZstd, MatchReplayArchiveService.Source.AUTHORIZED_MATCH, 2, 4)) {
        for (int f = 0; f < count; f++) {
          svc.append(input[f]);
        }
        svc.seal();
      }
      ReplayBlockDecoder.DecodedReplay decoded =
          MatchReplayArchiveService.readArchive(kd2, validZstd);
      assertTrue(
          decoded.header().frames() == count
              && decoded.header().span() == 10
              && decoded.header().blockCount() == (count + 9) / 10,
          "legal archive header mismatch for frames=" + count);
      assertFramesEqual(input, decoded.frames());
      if (count == 25) {
        multiBlockArchive = kd2;
        multiBlockBytes = Files.readAllBytes(kd2);
        multiBlockIndexOffset = (int) decoded.header().indexOffset();
      }
    }

    int[] stormCounts = new int[200];
    Arrays.fill(stormCounts, 1);
    byte[] stormArchive = buildCustomKd2(120, 2, stormCounts);
    expectDecodeRejectedZeroSpawns(
        root, "fragmented-storm.kd2", stormArchive, countingZstd, spawnLog);

    byte[] shortNonTail = buildCustomKd2(2, 2, new int[] {7, 8});
    expectDecodeRejectedZeroSpawns(
        root, "short-non-tail-block.kd2", shortNonTail, countingZstd, spawnLog);

    byte[] interBlockGap = insertInterBlockGap(multiBlockBytes, multiBlockIndexOffset, 3, 16);
    expectDecodeRejectedZeroSpawns(
        root, "inter-block-gap.kd2", interBlockGap, countingZstd, spawnLog);

    byte[] preIndexGap = insertPreIndexGap(multiBlockBytes, multiBlockIndexOffset, 1);
    expectDecodeRejectedZeroSpawns(root, "pre-index-gap.kd2", preIndexGap, countingZstd, spawnLog);

    verifyDecodeTimeBudgetExceeded(root, multiBlockArchive, countingZstd, spawnLog);
  }

  private static byte[] buildCustomKd2(int rate, int tracks, int[] blockFrameCounts)
      throws Exception {
    int span = rate * 5;
    int totalFrames = 0;
    byte[][] compressedBlocks = new byte[blockFrameCounts.length][];
    int[] rawLengths = new int[blockFrameCounts.length];
    int[] crcs = new int[blockFrameCounts.length];
    long blocksBytes = 0L;
    for (int i = 0; i < blockFrameCounts.length; i++) {
      int framesInBlock = blockFrameCounts[i];
      totalFrames += framesInBlock;
      Object enc = newReplayBlockEncoder(tracks);
      for (int f = 0; f < framesInBlock; f++) {
        invokeEncoderAdd(enc, new int[tracks][11]);
      }
      byte[] raw = invokeEncoderBytes(enc);
      byte[] compressed = new byte[4 + raw.length];
      System.arraycopy(ZSTD_MAGIC, 0, compressed, 0, 4);
      System.arraycopy(raw, 0, compressed, 4, raw.length);
      var crc = new CRC32();
      crc.update(raw);
      compressedBlocks[i] = compressed;
      rawLengths[i] = raw.length;
      crcs[i] = (int) crc.getValue();
      blocksBytes += compressed.length;
    }
    var out = new ByteArrayOutputStream();
    var data = new DataOutputStream(out);
    data.write(new byte[] {'K', 'D', '2', 'P', '1', '8', 1, 10});
    data.writeByte(MatchReplayArchiveService.Source.AUTHORIZED_MATCH.ordinal());
    data.writeByte(tracks);
    data.writeShort(rate);
    data.writeByte(11);
    data.writeByte(0);
    data.writeShort(span);
    data.writeInt(totalFrames);
    data.writeInt(blockFrameCounts.length);
    data.writeLong(32L + blocksBytes);
    for (byte[] block : compressedBlocks) {
      data.write(block);
    }
    data.writeInt(0x49445831);
    long offset = 32L;
    for (int i = 0; i < blockFrameCounts.length; i++) {
      data.writeLong(offset);
      data.writeInt(compressedBlocks[i].length);
      data.writeInt(rawLengths[i]);
      data.writeInt(crcs[i]);
      data.writeShort(blockFrameCounts[i]);
      data.writeShort(0);
      offset += compressedBlocks[i].length;
    }
    data.flush();
    return out.toByteArray();
  }

  private static byte[] insertInterBlockGap(
      byte[] validBytes, int indexOffset, int blockCount, int gapLen) {
    ByteBuffer orig = ByteBuffer.wrap(validBytes);
    long block0Offset = orig.getLong(indexOffset + 4);
    int block0Compressed = orig.getInt(indexOffset + 4 + 8);
    int gapPos = (int) (block0Offset + block0Compressed);
    byte[] mutated = new byte[validBytes.length + gapLen];
    System.arraycopy(validBytes, 0, mutated, 0, gapPos);
    Arrays.fill(mutated, gapPos, gapPos + gapLen, (byte) 0x5A);
    System.arraycopy(validBytes, gapPos, mutated, gapPos + gapLen, validBytes.length - gapPos);
    int newIndexOffset = indexOffset + gapLen;
    ByteBuffer buf = ByteBuffer.wrap(mutated);
    buf.putLong(24, newIndexOffset);
    for (int i = 1; i < blockCount; i++) {
      int entryPos = newIndexOffset + 4 + i * 24;
      buf.putLong(entryPos, buf.getLong(entryPos) + gapLen);
    }
    return mutated;
  }

  private static byte[] insertPreIndexGap(byte[] validBytes, int indexOffset, int gapLen) {
    byte[] mutated = new byte[validBytes.length + gapLen];
    System.arraycopy(validBytes, 0, mutated, 0, indexOffset);
    Arrays.fill(mutated, indexOffset, indexOffset + gapLen, (byte) 0x5A);
    System.arraycopy(
        validBytes, indexOffset, mutated, indexOffset + gapLen, validBytes.length - indexOffset);
    ByteBuffer.wrap(mutated).putLong(24, indexOffset + gapLen);
    return mutated;
  }

  private static void verifyDecodeTimeBudgetExceeded(
      Path root, Path validArchive, Path countingZstd, Path spawnLog) throws Exception {
    Path scratch = Files.createDirectory(root.resolve("budget-scratch"));
    Object comp = newReplayCompression(countingZstd, scratch);
    long fileSize = Files.size(validArchive);
    Class<?> compClass = Class.forName("org.jfzr.feature.replay.ReplayCompression");
    Method decodeMethod =
        ReplayBlockDecoder.class.getDeclaredMethod(
            "decodeWithCompression", Path.class, long.class, compClass, long.class);
    decodeMethod.setAccessible(true);
    Files.deleteIfExists(spawnLog);
    expectThrows(
        IOException.class,
        () -> unwrap(() -> decodeMethod.invoke(null, validArchive, fileSize, comp, 0L)),
        "expired decode time budget must throw IOException");
    long spawns = Files.exists(spawnLog) ? Files.readAllLines(spawnLog).size() : 0L;
    assertTrue(spawns == 0L, "expired time budget must abort before spawning zstd: " + spawns);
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

  private static void expectDecodeRejectedZeroSpawns(
      Path root, String name, byte[] data, Path countingZstd, Path spawnLog) throws Exception {
    Files.deleteIfExists(spawnLog);
    expectDecodeRejected(root, name, data, countingZstd);
    long spawns = Files.exists(spawnLog) ? Files.readAllLines(spawnLog).size() : 0L;
    assertTrue(
        spawns == 0L, "rejected archive spawned zstd subprocesses (" + name + "): " + spawns);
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
