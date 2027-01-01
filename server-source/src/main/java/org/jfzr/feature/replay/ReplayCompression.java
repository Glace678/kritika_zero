// 【模块职责】仅将一个有界自有回放块交给机主指定的标准 Zstd 可执行文件。
// 【上下游】录制器提供整数数据，不接受归档中的命令、文件名、外部地址。
// 【不变量】串行单线程压缩，输入输出限于本次新临时目录；失败不发布录像。
// 【修改指南】指向可信已安装 zstd，压缩等级改变不应影响读回的帧。
package org.jfzr.feature.replay;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

final class ReplayCompression {
  static final int MAX_RAW_BLOCK_BYTES = 1048576;
  static final int MAX_COMPRESSED_BLOCK_BYTES = 1100000;
  static final int MIN_COMPRESSED_BLOCK_BYTES = 4;
  static final int DEFAULT_MAX_EXPANSION_RATIO = 512;
  static final int MIN_EXPANSION_FLOOR_BYTES = 65536;
  private static final int STREAM_BUFFER_BYTES = 8192;
  private static final long PROCESS_TIMEOUT_SECONDS = 6;

  private final Path program, scratch, input, output;
  private final int maxExpansionRatio;

  ReplayCompression(Path executable, Path scratch) throws IOException {
    this(executable, scratch, DEFAULT_MAX_EXPANSION_RATIO);
  }

  ReplayCompression(Path executable, Path scratch, int maxExpansionRatio) throws IOException {
    if (maxExpansionRatio < 1) {
      throw new IllegalArgumentException("maxExpansionRatio must be >= 1");
    }
    program = executable.toRealPath();
    if (!Files.isRegularFile(program) || !Files.isExecutable(program)) {
      throw new IOException("standard zstd required");
    }
    this.scratch = scratch;
    input = scratch.resolve("block.raw");
    output = scratch.resolve("block.zst");
    this.maxExpansionRatio = maxExpansionRatio;
  }

  static long expansionLimitBytes(int compressedBytes, int maxExpansionRatio) {
    if (compressedBytes < 1 || maxExpansionRatio < 1) {
      throw new IllegalArgumentException("positive compressedBytes and maxExpansionRatio required");
    }
    return Math.max(
        (long) MIN_EXPANSION_FLOOR_BYTES, (long) compressedBytes * (long) maxExpansionRatio);
  }

  static boolean isWithinExpansionLimit(
      int compressedBytes, int rawBytes, int maxExpansionRatio) {
    if (compressedBytes < MIN_COMPRESSED_BLOCK_BYTES
        || compressedBytes > MAX_COMPRESSED_BLOCK_BYTES
        || rawBytes < 1
        || rawBytes > MAX_RAW_BLOCK_BYTES
        || maxExpansionRatio < 1) {
      return false;
    }
    return rawBytes <= expansionLimitBytes(compressedBytes, maxExpansionRatio);
  }

  boolean isWithinExpansionLimit(int compressedBytes, int rawBytes) {
    return isWithinExpansionLimit(compressedBytes, rawBytes, maxExpansionRatio);
  }

  static boolean hasZstdMagic(byte[] data) {
    return data != null
        && data.length >= 4
        && data[0] == 0x28
        && data[1] == (byte) 0xB5
        && data[2] == 0x2F
        && data[3] == (byte) 0xFD;
  }

  byte[] compress(byte[] data) throws IOException {
    if (data == null || data.length < 1 || data.length > MAX_RAW_BLOCK_BYTES) {
      throw new IOException("oversized replay block");
    }
    Files.write(input, data);
    var process =
        new ProcessBuilder(
                program.toString(), "-q", "-3", "--single-thread", "-c", "--", input.toString())
            .redirectOutput(output.toFile())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start();
    waitProcess(process);
    long size = Files.size(output);
    if (size < MIN_COMPRESSED_BLOCK_BYTES || size > MAX_COMPRESSED_BLOCK_BYTES) {
      throw new IOException("invalid compressed replay block");
    }
    byte[] compressed = Files.readAllBytes(output);
    if (!hasZstdMagic(compressed)) {
      throw new IOException("invalid zstd frame magic");
    }
    return compressed;
  }

  byte[] decompress(byte[] compressed, int expectedRawBytes) throws IOException {
    validateDecompressArgs(compressed, expectedRawBytes);
    long ratioLimit = expansionLimitBytes(compressed.length, maxExpansionRatio);
    int rawLimit = Math.min(expectedRawBytes, MAX_RAW_BLOCK_BYTES);
    int hardLimit = (int) Math.min((long) rawLimit, ratioLimit);
    Path decInput = Files.createTempFile(scratch, "dec-", ".zst");
    try {
      Files.write(decInput, compressed);
      return runBoundedDecompress(decInput, expectedRawBytes, hardLimit, ratioLimit);
    } finally {
      Files.deleteIfExists(decInput);
    }
  }

  private static void validateDecompressArgs(byte[] compressed, int expectedRawBytes)
      throws IOException {
    if (compressed == null
        || compressed.length < MIN_COMPRESSED_BLOCK_BYTES
        || compressed.length > MAX_COMPRESSED_BLOCK_BYTES) {
      throw new IOException("invalid compressed replay block");
    }
    if (!hasZstdMagic(compressed)) {
      throw new IOException("invalid zstd frame magic");
    }
    if (expectedRawBytes < 1 || expectedRawBytes > MAX_RAW_BLOCK_BYTES) {
      throw new IOException("invalid expected raw block size");
    }
  }

  private byte[] runBoundedDecompress(
      Path decInput, int expectedRawBytes, int hardLimit, long ratioLimit) throws IOException {
    var process =
        new ProcessBuilder(program.toString(), "-q", "-d", "-c", "--", decInput.toString())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start();
    var done = new CountDownLatch(1);
    var timedOut = new AtomicBoolean(false);
    startWatchdog(process, done, timedOut);
    try {
      byte[] raw = readBoundedStream(process, hardLimit, ratioLimit, timedOut);
      if (timedOut.get()) {
        throw new IOException("Zstd decompression timed out");
      }
      waitProcess(process);
      if (raw.length != expectedRawBytes) {
        throw new IOException("zstd decompressed length mismatch");
      }
      return raw;
    } finally {
      done.countDown();
      killProcessTree(process);
    }
  }

  private static byte[] readBoundedStream(
      Process process, int hardLimit, long ratioLimit, AtomicBoolean timedOut) throws IOException {
    var out = new ByteArrayOutputStream(Math.min(hardLimit, 65536));
    byte[] buf = new byte[STREAM_BUFFER_BYTES];
    long total = 0;
    try (InputStream in = process.getInputStream()) {
      int n;
      while ((n = in.read(buf)) != -1) {
        total += n;
        if (total > hardLimit) {
          killProcessTree(process);
          String reason =
              total > ratioLimit
                  ? "zstd expansion ratio exceeded"
                  : "zstd decompressed output exceeded limit";
          throw new IOException(reason);
        }
        out.write(buf, 0, n);
      }
    } catch (IOException e) {
      if (timedOut.get()) {
        throw new IOException("Zstd decompression timed out", e);
      }
      throw e;
    }
    return out.toByteArray();
  }

  private static void startWatchdog(
      Process process, CountDownLatch done, AtomicBoolean timedOut) {
    Thread watchdog =
        new Thread(
            () -> {
              try {
                if (!done.await(PROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                  timedOut.set(true);
                  killProcessTree(process);
                }
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            },
            "p18-zstd-watchdog");
    watchdog.setDaemon(true);
    watchdog.start();
  }

  private static void waitProcess(Process process) throws IOException {
    try {
      if (!process.waitFor(PROCESS_TIMEOUT_SECONDS, TimeUnit.SECONDS) || process.exitValue() != 0) {
        throw new IOException("Zstd did not finish");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("Zstd interrupted", e);
    } finally {
      killProcessTree(process);
    }
  }

  private static void killProcessTree(Process process) {
    if (!process.isAlive()) {
      return;
    }
    process.descendants().forEach(ProcessHandle::destroyForcibly);
    process.destroyForcibly();
  }
}
