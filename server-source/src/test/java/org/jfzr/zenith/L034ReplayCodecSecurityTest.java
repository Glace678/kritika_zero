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
              "#!/bin/sh\n"
                  + "last=\"\"\n"
                  + "for arg in \"$@\"; do last=\"$arg\"; done\n"
                  + "tail -c +5 \"$last\"\n"
                  + "printf 'X'\n");
      Path hangZstd = writeStub(root, "hang-zstd.sh", "#!/bin/sh\nexec sleep 30\n");

      verifyForgedMagicRejected(root, forgedZstd);
      verifyDecompressionBombAndTimeout(root, validZstd, bombZstd, trailingZstd, hangZstd);
      verifyEncoderBoundsAndUnsignedMask();
      verifyKd2RoundTripAndTamperRejection(root, validZstd);
      verifyDecodeBlockVarintBoundaries();
      verifyHeapAmplificationBombRejected(root, validZstd);
      verifySingleFrameFragmentationStormRejected(root);
      verifyMemoryLimitArgAndArchiveTimeout(root, validZstd);
      verifyReadPathSymlinksRejected(root, validZstd);
      System.out.println("L034_REPLAY_CODEC_SECURITY_OK");
    } finally {
      deleteTree(root);
    }
  }

  private static String validZstdScript() {
    return "#!/bin/sh\n"
        + "decompress=0\n"
        + "last=\"\"\n"
        + "for arg in \"$@\"; do\n"
        + "  if [ \"$arg\" = \"-d\" ]; then\n"
        + "    decompress=1\n"
        + "  fi\n"
        + "  last=\"$arg\"\n"
        + "done\n"
        + "if [ \"$decompress\" = \"1\" ]; then\n"
        + "  exec tail -c +5 \"$last\"\n"
        + "fi\n"
        + "printf '\\050\\265\\057\\375'\n"
        + "exec cat \"$last\"\n";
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

  private static void verifyHeapAmplificationBombRejected(Path root, Path validZstd)
      throws Exception {
    Object enc = newReplayBlockEncoder(16);
    int[][] zeroFrame = new int[16][11];
    for (int f = 0; f < 600; f++) {
      invokeEncoderAdd(enc, zeroFrame);
    }
    byte[] rawBlock = invokeEncoderBytes(enc);
    var crc = new java.util.zip.CRC32();
    crc.update(rawBlock);
    int blockCrc = (int) crc.getValue();

    byte[] compressedBlock = new byte[35];
    System.arraycopy(ZSTD_MAGIC, 0, compressedBlock, 0, 4);

    int blockCount = 720;
    int totalFrames = 432_000;
    byte[] bombArchive =
        buildSyntheticArchive(
            16, 120, 600, totalFrames, blockCount, compressedBlock, rawBlock.length, blockCrc, 600);
    assertTrue(
        bombArchive.length < 48 * 1024,
        "synthetic heap bomb archive should be ~42.5 KB, got " + bombArchive.length);

    Path bombFile = root.resolve("heap-bomb.kd2");
    Files.write(bombFile, bombArchive);

    System.gc();
    long beforeUsed = usedHeapBytes();
    expectThrows(
        IOException.class,
        () -> ReplayBlockDecoder.decode(bombFile, validZstd),
        "42.5 KB 432k-frame heap amplification bomb must be rejected");
    long afterUsed = usedHeapBytes();
    assertTrue(
        afterUsed - beforeUsed < 16L * 1024 * 1024,
        "heap amplification bomb caused excessive heap growth: " + (afterUsed - beforeUsed));

    expectThrows(
        IOException.class,
        () -> ReplayBlockDecoder.decodeBlock(rawBlock, 16, 65_000),
        "decodeBlock exceeding heap budget must be rejected");
  }

  private static void verifySingleFrameFragmentationStormRejected(Path root) throws Exception {
    Path counterFile = root.resolve("zstd-invocations.count");
    Path countingZstd =
        writeStub(
            root,
            "counting-zstd.sh",
            "#!/bin/sh\n"
                + "c=0\n"
                + "if [ -f \"" + counterFile + "\" ]; then c=$(cat \"" + counterFile + "\"); fi\n"
                + "c=$((c + 1))\n"
                + "printf '%s' \"$c\" > \"" + counterFile + "\"\n"
                + "last=\"\"\n"
                + "for arg in \"$@\"; do last=\"$arg\"; done\n"
                + "exec tail -c +5 \"$last\"\n");

    Object enc = newReplayBlockEncoder(1);
    invokeEncoderAdd(enc, new int[1][11]);
    byte[] singleFrameRaw = invokeEncoderBytes(enc);
    var crc = new java.util.zip.CRC32();
    crc.update(singleFrameRaw);
    int singleCrc = (int) crc.getValue();
    byte[] singleCompressed = new byte[4 + singleFrameRaw.length];
    System.arraycopy(ZSTD_MAGIC, 0, singleCompressed, 0, 4);
    System.arraycopy(singleFrameRaw, 0, singleCompressed, 4, singleFrameRaw.length);

    // Case 1: blockCount > ceil(totalFrames / span) (20 single-frame blocks when span=10)
    byte[] tooManyBlocks =
        buildSyntheticArchive(
            1, 2, 10, 20, 20, singleCompressed, singleFrameRaw.length, singleCrc, 1);
    Path tooManyFile = root.resolve("frag-too-many-blocks.kd2");
    Files.write(tooManyFile, tooManyBlocks);
    expectThrows(
        IOException.class,
        () -> ReplayBlockDecoder.decode(tooManyFile, countingZstd),
        "blockCount > ceil(totalFrames / span) must be rejected");

    // Case 2: blockCount == ceil(totalFrames / span) = 2, but non-final block has frames=1 < span
    byte[] shortNonFinal =
        buildSyntheticTwoBlockArchive(
            1, 2, 10, 11, singleCompressed, singleFrameRaw.length, singleCrc, 1, 10);
    Path shortNonFinalFile = root.resolve("frag-short-nonfinal.kd2");
    Files.write(shortNonFinalFile, shortNonFinal);
    expectThrows(
        IOException.class,
        () -> ReplayBlockDecoder.decode(shortNonFinalFile, countingZstd),
        "non-final block with frames < span must be rejected");

    assertTrue(
        !Files.exists(counterFile),
        "fragmentation storms must be rejected before invoking any zstd subprocess");
  }

  private static void verifyMemoryLimitArgAndArchiveTimeout(Path root, Path validZstd)
      throws Exception {
    Path argsLog = root.resolve("zstd-args.log");
    Path recordingZstd =
        writeStub(
            root,
            "recording-zstd.sh",
            "#!/bin/sh\n"
                + "decompress=0\n"
                + "last=\"\"\n"
                + "for arg in \"$@\"; do\n"
                + "  if [ \"$arg\" = \"-d\" ]; then decompress=1; fi\n"
                + "  last=\"$arg\"\n"
                + "done\n"
                + "if [ \"$decompress\" = \"1\" ]; then\n"
                + "  printf '%s\\n' \"$*\" >> \"" + argsLog + "\"\n"
                + "  exec tail -c +5 \"$last\"\n"
                + "fi\n"
                + "printf '\\050\\265\\057\\375'\n"
                + "exec cat \"$last\"\n");

    Path multiBlockKd2 = root.resolve("multi-block.kd2");
    int tracks = 2;
    int rate = 1; // span = 5 -> 20 frames = 4 blocks
    int totalFrames = 20;
    int[][][] input = buildSyntheticFrames(totalFrames, tracks);
    try (var svc =
        new MatchReplayArchiveService(
            multiBlockKd2,
            validZstd,
            MatchReplayArchiveService.Source.AUTHORIZED_MATCH,
            rate,
            tracks)) {
      for (int f = 0; f < totalFrames; f++) {
        svc.append(input[f]);
      }
      svc.seal();
    }

    ReplayBlockDecoder.DecodedReplay decoded =
        ReplayBlockDecoder.decode(multiBlockKd2, recordingZstd);
    assertFramesEqual(input, decoded.frames());
    String loggedArgs = Files.readString(argsLog, StandardCharsets.UTF_8);
    assertTrue(
        loggedArgs.contains("--memory=16MB -- "),
        "zstd decompress invocation must include --memory=16MB before --, got: " + loggedArgs);

    Path slowZstd =
        writeStub(
            root,
            "slow-zstd.sh",
            "#!/bin/sh\n"
                + "sleep 2\n"
                + "last=\"\"\n"
                + "for arg in \"$@\"; do last=\"$arg\"; done\n"
                + "exec tail -c +5 \"$last\"\n");
    Path slowScratch = Files.createDirectory(root.resolve("slow-scratch"));
    long startNanos = System.nanoTime();
    expectThrows(
        IOException.class,
        () -> invokeDecodeWithTimeout(multiBlockKd2, slowZstd, 4_500L),
        "multi-block slow archive must abort when archive timeout budget is exhausted");
    long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;
    assertTrue(
        elapsedMillis < 7_500L,
        "archive timeout should abort promptly near 4.5s budget, elapsed=" + elapsedMillis + "ms");

    // Also verify ReplayCompression reuses fixed dec-block.zst and leaves no temp files
    Object timedComp = newReplayCompressionWithTimeout(slowZstd, slowScratch, 1_000L);
    byte[] validCompressed = new byte[20];
    System.arraycopy(ZSTD_MAGIC, 0, validCompressed, 0, 4);
    expectThrows(
        IOException.class,
        () -> invokeDecompress(timedComp, validCompressed, 16),
        "ReplayCompression archive timeout must abort slow block");
    try (var entries = Files.list(slowScratch)) {
      long leaked = entries.count();
      assertTrue(leaked == 0, "leaked temp files after archive timeout: " + leaked);
    }
  }

  private static void verifyReadPathSymlinksRejected(Path root, Path validZstd) throws Exception {
    Path realDir = Files.createDirectory(root.resolve("real-read-dir"));
    Path validKd2 = realDir.resolve("legit.kd2");
    try (var svc =
        new MatchReplayArchiveService(
            validKd2, validZstd, MatchReplayArchiveService.Source.OBSERVED_DOJO, 2, 1)) {
      svc.append(new int[1][11]);
      svc.seal();
    }

    Path symlinkFile = realDir.resolve("link-file.kd2");
    Files.createSymbolicLink(symlinkFile, validKd2);
    Path symlinkDir = root.resolve("link-read-dir");
    Files.createSymbolicLink(symlinkDir, realDir);

    expectThrows(
        IOException.class,
        () -> ReplayBlockDecoder.decode(symlinkFile, validZstd),
        "ReplayBlockDecoder.decode must reject symlink archive file");
    expectThrows(
        IOException.class,
        () -> MatchReplayArchiveService.readArchive(symlinkFile, validZstd),
        "MatchReplayArchiveService.readArchive must reject symlink archive file");
    expectThrows(
        IOException.class,
        () -> ReplayBlockDecoder.decode(symlinkDir.resolve("legit.kd2"), validZstd),
        "ReplayBlockDecoder.decode must reject symlink parent directory");
    expectThrows(
        IOException.class,
        () -> MatchReplayArchiveService.readArchive(symlinkDir.resolve("legit.kd2"), validZstd),
        "MatchReplayArchiveService.readArchive must reject symlink parent directory");
  }

  private static byte[] buildSyntheticArchive(
      int tracks,
      int rate,
      int span,
      int totalFrames,
      int blockCount,
      byte[] compressedBlock,
      int rawLength,
      int blockCrc,
      int framesPerBlock) {
    long indexOffset = 32L + (long) blockCount * compressedBlock.length;
    int totalSize = (int) (indexOffset + 4L + (long) blockCount * 24L);
    ByteBuffer buf = ByteBuffer.allocate(totalSize);
    buf.put(new byte[] {'K', 'D', '2', 'P', '1', '8', 1, 10});
    buf.put((byte) MatchReplayArchiveService.Source.CONTROLLED_FIXTURE.ordinal());
    buf.put((byte) tracks);
    buf.putShort((short) rate);
    buf.put((byte) 11);
    buf.put((byte) 0);
    buf.putShort((short) span);
    buf.putInt(totalFrames);
    buf.putInt(blockCount);
    buf.putLong(indexOffset);
    for (int i = 0; i < blockCount; i++) {
      buf.put(compressedBlock);
    }
    buf.putInt(0x49445831);
    long offset = 32L;
    for (int i = 0; i < blockCount; i++) {
      buf.putLong(offset);
      buf.putInt(compressedBlock.length);
      buf.putInt(rawLength);
      buf.putInt(blockCrc);
      buf.putShort((short) framesPerBlock);
      buf.putShort((short) 0);
      offset += compressedBlock.length;
    }
    return buf.array();
  }

  private static byte[] buildSyntheticTwoBlockArchive(
      int tracks,
      int rate,
      int span,
      int totalFrames,
      byte[] compressedBlock,
      int rawLength,
      int blockCrc,
      int firstBlockFrames,
      int secondBlockFrames) {
    long indexOffset = 32L + 2L * compressedBlock.length;
    int totalSize = (int) (indexOffset + 4L + 2L * 24L);
    ByteBuffer buf = ByteBuffer.allocate(totalSize);
    buf.put(new byte[] {'K', 'D', '2', 'P', '1', '8', 1, 10});
    buf.put((byte) MatchReplayArchiveService.Source.CONTROLLED_FIXTURE.ordinal());
    buf.put((byte) tracks);
    buf.putShort((short) rate);
    buf.put((byte) 11);
    buf.put((byte) 0);
    buf.putShort((short) span);
    buf.putInt(totalFrames);
    buf.putInt(2);
    buf.putLong(indexOffset);
    buf.put(compressedBlock);
    buf.put(compressedBlock);
    buf.putInt(0x49445831);
    buf.putLong(32L);
    buf.putInt(compressedBlock.length);
    buf.putInt(rawLength);
    buf.putInt(blockCrc);
    buf.putShort((short) firstBlockFrames);
    buf.putShort((short) 0);
    buf.putLong(32L + compressedBlock.length);
    buf.putInt(compressedBlock.length);
    buf.putInt(rawLength);
    buf.putInt(blockCrc);
    buf.putShort((short) secondBlockFrames);
    buf.putShort((short) 0);
    return buf.array();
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

  private static Object newReplayCompressionWithTimeout(
      Path executable, Path scratch, long timeoutMillis) throws Exception {
    Class<?> cls = Class.forName("org.jfzr.feature.replay.ReplayCompression");
    Constructor<?> ctor = cls.getDeclaredConstructor(Path.class, Path.class, long.class);
    ctor.setAccessible(true);
    return unwrap(() -> ctor.newInstance(executable, scratch, timeoutMillis));
  }

  private static ReplayBlockDecoder.DecodedReplay invokeDecodeWithTimeout(
      Path archive, Path compressor, long timeoutMillis) throws Exception {
    Method m =
        ReplayBlockDecoder.class.getDeclaredMethod(
            "decode", Path.class, Path.class, long.class);
    m.setAccessible(true);
    return (ReplayBlockDecoder.DecodedReplay)
        unwrap(() -> m.invoke(null, archive, compressor, timeoutMillis));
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
