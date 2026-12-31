// 【模块职责】验证录像归档的防软链穿越、受控根目录规范化、目录配额 LRU 淘汰、尾块预算与封存异常清理。
// 【上下游】直接调用 MatchReplayArchiveService 公开与受控入口；使用临时目录与受控伪 Zstd 脚本。
// 【不变量】每个用例隔离在独立临时树内，结束后彻底清理；不触碰游戏服数据库或静态资产。
// 【修改指南】运行方式：javac 编译后执行 java org.jfzr.zenith.L034ReplayArchiveIsolationTest。
package org.jfzr.zenith;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.feature.replay.MatchReplayArchiveService;
import org.jfzr.feature.replay.ReplayBlockDecoder;

public final class L034ReplayArchiveIsolationTest {
  private L034ReplayArchiveIsolationTest() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("l034-replay-isolation-");
    try {
      Path fastZstd = writeFastZstd(root);
      Path roundTripZstd = writeRoundTripZstd(root);
      testSymlinkTargetsRejected(root, fastZstd);
      testSymlinkDirectoryRejected(root, fastZstd);
      testReplayIdValidation(root, fastZstd);
      testReadSideSymlinkIsolation(root, roundTripZstd);
      testReadArchiveInRootTraversalRejected(root, roundTripZstd);
      testDirectoryQuotaAndLruEviction(root, fastZstd);
      testConcurrentSealQuotaEnforcement(root, fastZstd);
      testTrailerIncludedInArchiveLimit(root);
      testSealFailureCleanupWithoutTryWithResources(root, fastZstd);
      System.out.println("L034_REPLAY_ARCHIVE_ISOLATION_OK");
    } finally {
      deleteTree(root);
    }
  }

  private static Path writeFastZstd(Path root) throws IOException {
    Path script = root.resolve("fast-zstd.sh");
    Files.writeString(
        script,
        "#!/bin/sh\nprintf '\\050\\265\\057\\375ZSTD_PAYLOAD_BLOCK_0123456789'\n",
        StandardCharsets.UTF_8);
    Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
    return script;
  }

  private static Path writeRoundTripZstd(Path root) throws IOException {
    Path script = root.resolve("roundtrip-zstd.sh");
    String body =
        "#!/bin/sh\n"
            + "for arg in \"$@\"; do\n"
            + "  if [ \"$arg\" = \"-d\" ]; then\n"
            + "    exec tail -c +5 \"$5\"\n"
            + "  fi\n"
            + "done\n"
            + "printf '\\050\\265\\057\\375'\n"
            + "exec cat \"$6\"\n";
    Files.writeString(script, body, StandardCharsets.UTF_8);
    Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
    return script;
  }

  private static Path writeSizedZstd(Path root, String name, int firstBlocks, int firstSize, int lastSize)
      throws IOException {
    Path counter = root.resolve(name + ".count");
    Path script = root.resolve(name + ".sh");
    String body =
        "#!/bin/sh\n"
            + "c=0\n"
            + "if [ -f \"" + counter + "\" ]; then c=$(cat \"" + counter + "\"); fi\n"
            + "c=$((c + 1))\n"
            + "printf '%s' \"$c\" > \"" + counter + "\"\n"
            + "printf '\\050\\265\\057\\375'\n"
            + "if [ \"$c\" -le " + firstBlocks + " ]; then\n"
            + "  head -c " + (firstSize - 4) + " /dev/zero\n"
            + "else\n"
            + "  head -c " + (lastSize - 4) + " /dev/zero\n"
            + "fi\n";
    Files.writeString(script, body, StandardCharsets.UTF_8);
    Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
    return script;
  }

  private static Path writeFailOnSealZstd(Path root) throws IOException {
    Path script = root.resolve("fail-zstd.sh");
    Files.writeString(script, "#!/bin/sh\nexit 1\n", StandardCharsets.UTF_8);
    Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
    return script;
  }

  private static void testSymlinkTargetsRejected(Path root, Path zstd) throws Exception {
    Path archiveDir = Files.createDirectory(root.resolve("sym-archive"));
    Path outsideDir = Files.createDirectory(root.resolve("sym-outside"));

    Path missingExternal = outsideDir.resolve("never-created.kd2");
    Path danglingLink = archiveDir.resolve("dangling.kd2");
    Files.createSymbolicLink(danglingLink, missingExternal);

    Path existingExternal = outsideDir.resolve("protected.txt");
    Files.writeString(existingExternal, "ORIGINAL_SECRET", StandardCharsets.UTF_8);
    Path activeLink = archiveDir.resolve("active.kd2");
    Files.createSymbolicLink(activeLink, existingExternal);

    expectIoException(
        "5-arg ctor must reject dangling symlink",
        () -> new MatchReplayArchiveService(
            danglingLink, zstd, MatchReplayArchiveService.Source.AUTHORIZED_MATCH, 20, 1));
    expectIoException(
        "5-arg ctor must reject active symlink",
        () -> new MatchReplayArchiveService(
            activeLink, zstd, MatchReplayArchiveService.Source.AUTHORIZED_MATCH, 20, 1));
    expectIoException(
        "openInRoot must reject dangling symlink",
        () -> MatchReplayArchiveService.openInRoot(
            archiveDir, "dangling", zstd, MatchReplayArchiveService.Source.AUTHORIZED_MATCH, 20, 1));
    expectIoException(
        "openInRoot must reject active symlink",
        () -> MatchReplayArchiveService.openInRoot(
            archiveDir, "active", zstd, MatchReplayArchiveService.Source.AUTHORIZED_MATCH, 20, 1));

    assertTrue(!Files.exists(missingExternal, LinkOption.NOFOLLOW_LINKS), "external target must not be created");
    assertTrue(
        "ORIGINAL_SECRET".equals(Files.readString(existingExternal, StandardCharsets.UTF_8)),
        "existing external target must remain unmodified");
    assertTrue(countTempRecordDirs(archiveDir) == 0, "no temp dirs after symlink rejection");
  }

  private static void testSymlinkDirectoryRejected(Path root, Path zstd) throws Exception {
    Path realOutside = Files.createDirectory(root.resolve("dir-outside"));
    Path linkDir = root.resolve("dir-link");
    Files.createSymbolicLink(linkDir, realOutside);

    expectIoException(
        "5-arg ctor must reject symlink parent dir",
        () -> new MatchReplayArchiveService(
            linkDir.resolve("escape.kd2"), zstd, MatchReplayArchiveService.Source.OBSERVED_DOJO, 20, 1));
    expectIoException(
        "resolveReplayPath must reject symlink root dir",
        () -> MatchReplayArchiveService.resolveReplayPath(linkDir, "escape"));
    expectIoException(
        "openInRoot must reject symlink root dir",
        () -> MatchReplayArchiveService.openInRoot(
            linkDir, "escape", zstd, MatchReplayArchiveService.Source.OBSERVED_DOJO, 20, 1));
    expectIoException(
        "enforceDirectoryQuota must reject symlink root dir",
        () -> MatchReplayArchiveService.enforceDirectoryQuota(linkDir, 1024, 2));
  }

  private static void testReplayIdValidation(Path root, Path zstd) throws Exception {
    Path archiveDir = Files.createDirectory(root.resolve("id-archive"));
    Path realRoot = archiveDir.toRealPath();
    List<String> invalidIds = List.of(
        "",
        ".",
        "..",
        ".kd2",
        "../pwn",
        "..\\pwn",
        "../../etc/cron.d/pwn",
        "foo/bar",
        "foo\\bar",
        "null\0byte",
        "mid..dots",
        "a".repeat(97),
        "bad name",
        "semi;colon");

    expectIoException(
        "null replayId must be rejected",
        () -> MatchReplayArchiveService.resolveReplayPath(archiveDir, null));
    for (String bad : invalidIds) {
      expectIoException(
          "invalid replayId must be rejected: " + bad,
          () -> MatchReplayArchiveService.resolveReplayPath(archiveDir, bad));
      expectIoException(
          "openInRoot must reject invalid replayId: " + bad,
          () -> MatchReplayArchiveService.openInRoot(
              archiveDir, bad, zstd, MatchReplayArchiveService.Source.AUTHORIZED_MATCH, 20, 1));
    }

    Path resolved = MatchReplayArchiveService.resolveReplayPath(archiveDir, "match_01-v2.0");
    assertTrue(realRoot.equals(resolved.getParent()), "resolved parent must equal realRoot");
    assertTrue(resolved.startsWith(realRoot), "resolved path must start with realRoot");
    assertTrue("match_01-v2.0.kd2".equals(resolved.getFileName().toString()), "auto .kd2 suffix expected");

    Path maxLenResolved = MatchReplayArchiveService.resolveReplayPath(archiveDir, "a".repeat(96));
    assertTrue(realRoot.equals(maxLenResolved.getParent()), "96-char replayId must be allowed");
  }

  private static void testReadSideSymlinkIsolation(Path root, Path roundTripZstd) throws Exception {
    Path archiveDir = Files.createDirectory(root.resolve("read-sym-archive"));
    Path outsideDir = Files.createDirectory(root.resolve("read-sym-outside"));

    Path outsideSecret = writeArchiveWithHp(outsideDir.resolve("secret.kd2"), roundTripZstd, 77777);
    Path insideArchive = writeControlledArchiveWithHp(archiveDir, "inside_ok", roundTripZstd, 12345);

    ReplayBlockDecoder.DecodedReplay direct =
        MatchReplayArchiveService.readArchive(insideArchive, roundTripZstd);
    assertTrue(direct.frames()[0][0][5] == 12345, "readArchive must decode valid regular archive");
    ReplayBlockDecoder.DecodedReplay byId =
        MatchReplayArchiveService.readArchiveInRoot(archiveDir, "inside_ok", roundTripZstd);
    assertTrue(byId.frames()[0][0][5] == 12345, "readArchiveInRoot must decode valid replayId");
    ReplayBlockDecoder.DecodedReplay bySuffix =
        MatchReplayArchiveService.readArchiveInRoot(archiveDir, "inside_ok.kd2", roundTripZstd);
    assertTrue(bySuffix.frames()[0][0][5] == 12345, "readArchiveInRoot must accept .kd2 suffix");

    Path symlinkKd2 = archiveDir.resolve("escape_secret.kd2");
    Files.createSymbolicLink(symlinkKd2, outsideSecret);
    expectIoException(
        "readArchive must reject symlink pointing outside archive root",
        () -> MatchReplayArchiveService.readArchive(symlinkKd2, roundTripZstd));
    expectIoException(
        "readArchiveInRoot must reject symlink pointing outside archive root",
        () -> MatchReplayArchiveService.readArchiveInRoot(archiveDir, "escape_secret", roundTripZstd));

    Path linkDir = root.resolve("read-sym-link-dir");
    Files.createSymbolicLink(linkDir, archiveDir);
    expectIoException(
        "readArchive must reject archive accessed via symlink parent dir",
        () -> MatchReplayArchiveService.readArchive(linkDir.resolve("inside_ok.kd2"), roundTripZstd));
    expectIoException(
        "readArchiveInRoot must reject symlink archive root",
        () -> MatchReplayArchiveService.readArchiveInRoot(linkDir, "inside_ok", roundTripZstd));

    Files.createDirectory(archiveDir.resolve("dir_not_file.kd2"));
    expectIoException(
        "readArchiveInRoot must reject directory target",
        () -> MatchReplayArchiveService.readArchiveInRoot(archiveDir, "dir_not_file", roundTripZstd));
    expectIoException(
        "readArchiveInRoot must reject missing archive",
        () -> MatchReplayArchiveService.readArchiveInRoot(archiveDir, "does_not_exist", roundTripZstd));
  }

  private static void testReadArchiveInRootTraversalRejected(Path root, Path roundTripZstd)
      throws Exception {
    Path archiveDir = Files.createDirectory(root.resolve("read-traversal-archive"));
    writeArchiveWithHp(root.resolve("secret.kd2"), roundTripZstd, 77777);
    List<String> invalidIds = List.of(
        "",
        ".",
        "..",
        ".kd2",
        "../secret",
        "..\\secret",
        "../../etc/passwd",
        "sub/a",
        "sub\\a",
        "null\0byte",
        "mid..dots",
        "a".repeat(97),
        "bad name",
        "semi;colon");

    expectIoException(
        "readArchiveInRoot must reject null replayId",
        () -> MatchReplayArchiveService.readArchiveInRoot(archiveDir, null, roundTripZstd));
    for (String bad : invalidIds) {
      expectIoException(
          "readArchiveInRoot must reject invalid replayId: " + bad,
          () -> MatchReplayArchiveService.readArchiveInRoot(archiveDir, bad, roundTripZstd));
    }
  }

  private static void testConcurrentSealQuotaEnforcement(Path root, Path zstd) throws Exception {
    Path probeDir = Files.createDirectory(root.resolve("concurrent-probe"));
    long singleSize = Files.size(writeControlledArchive(probeDir, "probe", zstd, 100_000L, 10));

    Path fileLimitDir = Files.createDirectory(root.resolve("concurrent-file-limit"));
    long generousBytes = singleSize * 16L;
    runConcurrentSeals(fileLimitDir, zstd, 8, generousBytes, 2);
    long remainingFiles = countRegularKd2Files(fileLimitDir);
    long remainingBytes = totalKd2Bytes(fileLimitDir);
    assertTrue(
        remainingFiles >= 1 && remainingFiles <= 2,
        "8 concurrent seals with maxFiles=2 must leave <= 2 files, got " + remainingFiles);
    assertTrue(
        remainingBytes <= generousBytes,
        "8 concurrent seals must stay within byte quota, got " + remainingBytes);
    assertTrue(
        countTempRecordDirs(fileLimitDir) == 0,
        "8 concurrent seals must leave zero .p18-record-* temp dirs");

    Path byteLimitDir = Files.createDirectory(root.resolve("concurrent-byte-limit"));
    long twoArchiveBytes = singleSize * 2L + 10L;
    runConcurrentSeals(byteLimitDir, zstd, 8, twoArchiveBytes, 16);
    long byteLimitedFiles = countRegularKd2Files(byteLimitDir);
    long byteLimitedBytes = totalKd2Bytes(byteLimitDir);
    assertTrue(
        byteLimitedBytes <= twoArchiveBytes,
        "8 concurrent seals with byte quota must stay <= " + twoArchiveBytes + ", got " + byteLimitedBytes);
    assertTrue(
        byteLimitedFiles >= 1 && byteLimitedFiles <= 2,
        "8 concurrent seals with 2x byte quota must leave <= 2 files, got " + byteLimitedFiles);
    assertTrue(
        countTempRecordDirs(byteLimitDir) == 0,
        "8 concurrent byte-limited seals must leave zero .p18-record-* temp dirs");
  }

  private static void runConcurrentSeals(
      Path archiveDir, Path zstd, int threads, long maxBytes, int maxFiles) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch go = new CountDownLatch(1);
    List<Future<Path>> futures = new ArrayList<>(threads);
    try {
      for (int i = 0; i < threads; i++) {
        final String replayId = "concurrent_" + i;
        futures.add(
            pool.submit(
                () -> {
                  int[][] sample = new int[1][11];
                  try (var archive =
                      MatchReplayArchiveService.openInRoot(
                          archiveDir,
                          replayId,
                          zstd,
                          MatchReplayArchiveService.Source.AUTHORIZED_MATCH,
                          20,
                          1,
                          maxBytes,
                          maxFiles)) {
                    archive.append(sample);
                    ready.countDown();
                    assertTrue(go.await(10, TimeUnit.SECONDS), "concurrent start latch timed out");
                    return archive.seal();
                  }
                }));
      }
      assertTrue(ready.await(10, TimeUnit.SECONDS), "concurrent worker ready latch timed out");
      go.countDown();
      for (Future<Path> future : futures) {
        future.get(30, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(10, TimeUnit.SECONDS);
    }
  }

  private static Path writeArchiveWithHp(Path target, Path zstd, int hp) throws IOException {
    int[][] sample = new int[1][11];
    sample[0][5] = hp;
    try (var archive =
        new MatchReplayArchiveService(
            target, zstd, MatchReplayArchiveService.Source.AUTHORIZED_MATCH, 20, 1)) {
      archive.append(sample);
      return archive.seal();
    }
  }

  private static Path writeControlledArchiveWithHp(
      Path archiveDir, String replayId, Path zstd, int hp) throws IOException {
    int[][] sample = new int[1][11];
    sample[0][5] = hp;
    try (var archive =
        MatchReplayArchiveService.openInRoot(
            archiveDir, replayId, zstd, MatchReplayArchiveService.Source.AUTHORIZED_MATCH, 20, 1)) {
      archive.append(sample);
      return archive.seal();
    }
  }

  private static void testDirectoryQuotaAndLruEviction(Path root, Path zstd) throws Exception {
    Path archiveDir = Files.createDirectory(root.resolve("quota-archive"));
    Path outsideDir = Files.createDirectory(root.resolve("quota-outside"));

    Path nonKd2 = archiveDir.resolve("readme.txt");
    Files.writeString(nonKd2, "DO_NOT_DELETE", StandardCharsets.UTF_8);

    Path outsideSentinel = outsideDir.resolve("sentinel.kd2");
    Files.writeString(outsideSentinel, "OUTSIDE_KEEP", StandardCharsets.UTF_8);
    Path symlinkKd2 = archiveDir.resolve("000_oldest_link.kd2");
    Files.createSymbolicLink(symlinkKd2, outsideSentinel);

    Path subDirKd2 = Files.createDirectory(archiveDir.resolve("000_subdir.kd2"));
    Path subChild = subDirKd2.resolve("inside.kd2");
    Files.writeString(subChild, "SUBDIR_KEEP", StandardCharsets.UTF_8);

    Path activeTemp = Files.createDirectory(archiveDir.resolve(".p18-record-in-use"));

    // Write first archive to measure exact sealed byte size
    Path a1 = writeControlledArchive(archiveDir, "r1", zstd, 10_000L, 10);
    long singleSize = Files.size(a1);
    Files.setLastModifiedTime(a1, FileTime.fromMillis(1_000_000L));

    // Byte quota holds at most 2 archives (2 * singleSize + 10 bytes), file quota allows 10
    long twoArchiveQuota = singleSize * 2L + 10L;
    Path a2 = writeControlledArchive(archiveDir, "r2", zstd, twoArchiveQuota, 10);
    Files.setLastModifiedTime(a2, FileTime.fromMillis(2_000_000L));
    assertTrue(Files.exists(a1) && Files.exists(a2), "r1 and r2 should both fit within 2x byte quota");
    assertTrue(totalKd2Bytes(archiveDir) <= twoArchiveQuota, "total bytes must stay <= quota after r2");

    Path a3 = writeControlledArchive(archiveDir, "r3", zstd, twoArchiveQuota, 10);
    Files.setLastModifiedTime(a3, FileTime.fromMillis(3_000_000L));
    assertTrue(!Files.exists(a1), "oldest r1 must be evicted when r3 exceeds byte quota");
    assertTrue(Files.exists(a2) && Files.exists(a3), "r2 and r3 must remain after byte eviction");
    assertTrue(totalKd2Bytes(archiveDir) <= twoArchiveQuota, "total bytes must stay <= quota after r3");

    // File-count quota = 2 with large byte quota must evict r2 when r4 is published
    Path a4 = writeControlledArchive(archiveDir, "r4", zstd, singleSize * 10L, 2);
    Files.setLastModifiedTime(a4, FileTime.fromMillis(4_000_000L));
    assertTrue(!Files.exists(a2), "oldest r2 must be evicted by maxFiles=2");
    assertTrue(Files.exists(a3) && Files.exists(a4), "r3 and r4 must remain after file-count eviction");

    // Direct enforceDirectoryQuota to 1 file must evict r3 and keep r4
    int evicted = MatchReplayArchiveService.enforceDirectoryQuota(archiveDir, singleSize * 10L, 1);
    assertTrue(evicted == 1, "direct enforceDirectoryQuota must evict exactly 1 file");
    assertTrue(!Files.exists(a3) && Files.exists(a4), "only newest r4 should remain");

    // Oversized single archive exceeding directory byte quota must fail without evicting r4
    expectIoException(
        "archive larger than directory quota must fail on seal",
        () -> writeControlledArchive(archiveDir, "too_big", zstd, singleSize - 1L, 5));
    assertTrue(Files.exists(a4), "existing r4 must not be deleted when incoming archive exceeds total quota");

    // Non-.kd2, symlink .kd2, outside target, subdir .kd2, and active temp dir must be untouched
    assertTrue(Files.exists(nonKd2), "non-.kd2 file must be untouched");
    assertTrue(Files.isSymbolicLink(symlinkKd2), "symlink .kd2 must not be deleted");
    assertTrue(
        "OUTSIDE_KEEP".equals(Files.readString(outsideSentinel, StandardCharsets.UTF_8)),
        "outside symlink target must be untouched");
    assertTrue(Files.isDirectory(subDirKd2) && Files.exists(subChild), "subdir .kd2 must not be deleted");
    assertTrue(Files.isDirectory(activeTemp), "active .p18-record-* dir must not be deleted");
  }

  private static Path writeControlledArchive(
      Path archiveDir, String replayId, Path zstd, long maxBytes, int maxFiles) throws IOException {
    int[][] sample = new int[1][11];
    try (var archive =
        MatchReplayArchiveService.openInRoot(
            archiveDir,
            replayId,
            zstd,
            MatchReplayArchiveService.Source.AUTHORIZED_MATCH,
            20,
            1,
            maxBytes,
            maxFiles)) {
      archive.append(sample);
      return archive.seal();
    }
  }

  private static void testTrailerIncludedInArchiveLimit(Path root) throws Exception {
    Path archiveDir = Files.createDirectory(root.resolve("limit-archive"));
    int blockBytes = 1024 * 1024;
    long headerBytes = 32L;
    long trailerFor128Blocks = 4L + 24L * 128L;
    long exactLastBlock = MatchReplayArchiveService.MAX_ARCHIVE_BYTES
        - (headerBytes + 127L * blockBytes) - trailerFor128Blocks;
    int overflowOnlyWithTrailer = (int) exactLastBlock + 1;

    // Case 1: payload fits 128 MiB without trailer, but exceeds 128 MiB with trailer -> must reject
    Path overflowZstd = writeSizedZstd(root, "zstd-overflow", 127, blockBytes, overflowOnlyWithTrailer);
    int[][] sample = new int[1][11];
    MatchReplayArchiveService overflowArchive =
        MatchReplayArchiveService.openInRoot(
            archiveDir,
            "overflow_trailer",
            overflowZstd,
            MatchReplayArchiveService.Source.CONTROLLED_FIXTURE,
            1,
            1);
    boolean rejected = false;
    try {
      for (int i = 0; i < 127 * 5; i++) {
        overflowArchive.append(sample);
      }
      overflowArchive.append(sample);
      overflowArchive.seal();
    } catch (IOException expected) {
      rejected = expected.getMessage() != null && expected.getMessage().contains("size limit");
    }
    assertTrue(rejected, "128 MiB check must include index trailer bytes");
    assertTrue(countTempRecordDirs(archiveDir) == 0, "failed seal on size limit must clean temp dirs");

    // Case 2: exact 128 MiB including trailer -> must succeed and match MAX_ARCHIVE_BYTES exactly
    Path exactZstd = writeSizedZstd(root, "zstd-exact", 127, blockBytes, (int) exactLastBlock);
    Path published;
    try (var exactArchive =
        MatchReplayArchiveService.openInRoot(
            archiveDir,
            "exact_128mib",
            exactZstd,
            MatchReplayArchiveService.Source.CONTROLLED_FIXTURE,
            1,
            1,
            MatchReplayArchiveService.MAX_ARCHIVE_BYTES,
            2)) {
      for (int i = 0; i < 127 * 5; i++) {
        exactArchive.append(sample);
      }
      exactArchive.append(sample);
      published = exactArchive.seal();
    }
    assertTrue(
        Files.size(published) == MatchReplayArchiveService.MAX_ARCHIVE_BYTES,
        "sealed archive at exact boundary must equal 128 MiB");
    Files.deleteIfExists(published);
  }

  private static void testSealFailureCleanupWithoutTryWithResources(Path root, Path fastZstd)
      throws Exception {
    Path archiveDir = Files.createDirectory(root.resolve("seal-cleanup"));
    Path failingZstd = writeFailOnSealZstd(root);
    int[][] sample = new int[1][11];

    // Case 1: seal() fails during compression, caller does NOT call close()
    MatchReplayArchiveService noTwr =
        MatchReplayArchiveService.openInRoot(
            archiveDir,
            "fail_compress",
            failingZstd,
            MatchReplayArchiveService.Source.OBSERVED_DOJO,
            20,
            1);
    noTwr.append(sample);
    expectIoException("seal must throw when compressor fails", noTwr::seal);
    assertTrue(
        countTempRecordDirs(archiveDir) == 0,
        "seal() failure without try-with-resources must leave zero .p18-record-* dirs");
    assertTrue(
        !Files.exists(archiveDir.resolve("fail_compress.kd2"), LinkOption.NOFOLLOW_LINKS),
        "failed seal must not publish target");

    // Case 2: TOCTOU dangling symlink planted between open and seal, caller does NOT call close()
    Path outsideDir = Files.createDirectory(root.resolve("toctou-outside"));
    Path externalTarget = outsideDir.resolve("toctou-never.kd2");
    MatchReplayArchiveService toctou =
        MatchReplayArchiveService.openInRoot(
            archiveDir,
            "toctou_race",
            fastZstd,
            MatchReplayArchiveService.Source.OBSERVED_DOJO,
            20,
            1);
    toctou.append(sample);
    Files.createSymbolicLink(archiveDir.resolve("toctou_race.kd2"), externalTarget);
    expectIoException("seal must reject TOCTOU symlink at destination", toctou::seal);
    assertTrue(
        !Files.exists(externalTarget, LinkOption.NOFOLLOW_LINKS),
        "TOCTOU external target must not be created");
    assertTrue(
        countTempRecordDirs(archiveDir) == 0,
        "TOCTOU seal failure without try-with-resources must leave zero .p18-record-* dirs");
  }

  private static long countRegularKd2Files(Path dir) throws IOException {
    long count = 0L;
    try (var entries = Files.list(dir)) {
      for (Path p : entries.toList()) {
        if (p.getFileName().toString().endsWith(".kd2")
            && !Files.isSymbolicLink(p)
            && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
          count++;
        }
      }
    }
    return count;
  }

  private static long totalKd2Bytes(Path dir) throws IOException {
    long total = 0L;
    try (var entries = Files.list(dir)) {
      for (Path p : entries.toList()) {
        if (p.getFileName().toString().endsWith(".kd2")
            && !Files.isSymbolicLink(p)
            && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
          total += Files.size(p);
        }
      }
    }
    return total;
  }

  private static long countTempRecordDirs(Path dir) throws IOException {
    try (var entries = Files.list(dir)) {
      return entries
          .filter(p -> p.getFileName().toString().startsWith(".p18-record-"))
          .count();
    }
  }

  @FunctionalInterface
  private interface IoAction {
    void run() throws Exception;
  }

  private static void expectIoException(String message, IoAction action) throws Exception {
    try {
      action.run();
    } catch (IOException expected) {
      return;
    }
    throw new AssertionError(message);
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTree(Path root) throws IOException {
    if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      var paths = walk.sorted(Comparator.reverseOrder()).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }
}
