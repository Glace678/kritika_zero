// 【模块职责】仅将一个有界自有回放块交给机主指定的标准 Zstd 可执行文件。
// 【上下游】录制器提供整数数据，不接受归档中的命令、文件名、外部地址。
// 【不变量】串行单线程压缩，输入输出限于本次新临时目录；失败不发布录像。
// 【修改指南】指向可信已安装 zstd，压缩等级改变不应影响读回的帧。
package org.jfzr.feature.replay;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

final class ReplayCompression {
  static final int MAX_RAW_BLOCK_BYTES = 1048576;
  static final int MAX_COMPRESSED_BLOCK_BYTES = 1100000;
  static final int MIN_COMPRESSED_BLOCK_BYTES = 4;
  static final int DEFAULT_MAX_EXPANSION_RATIO = 32;
  static final int MIN_EXPANSION_FLOOR_BYTES = 4096;
  static final long PROCESS_TIMEOUT_SECONDS = 6;
  static final long MAX_ARCHIVE_DECODE_TIMEOUT_SECONDS = 30;
  static final String DECOMPRESS_MEMORY_LIMIT_ARG = "--memory=16MB";
  private static final int STREAM_BUFFER_BYTES = 8192;
  private static final long PROCESS_TIMEOUT_MILLIS = PROCESS_TIMEOUT_SECONDS * 1000L;
  private static final long DEFAULT_ARCHIVE_TIMEOUT_MILLIS =
      MAX_ARCHIVE_DECODE_TIMEOUT_SECONDS * 1000L;
  private static final ScheduledExecutorService WATCHDOG_EXECUTOR = createWatchdogExecutor();

  private final Path program, input, output, decodeInput;
  private final long archiveTimeoutMillis;
  private boolean decodeDeadlineInitialized;
  private long decodeDeadlineNanos;

  ReplayCompression(Path executable, Path scratch) throws IOException {
    this(executable, scratch, DEFAULT_ARCHIVE_TIMEOUT_MILLIS);
  }

  ReplayCompression(Path executable, Path scratch, long archiveTimeoutMillis) throws IOException {
    if (archiveTimeoutMillis < 1L) {
      throw new IllegalArgumentException("positive archive decode timeout required");
    }
    program = executable.toRealPath();
    if (!Files.isRegularFile(program) || !Files.isExecutable(program)) {
      throw new IOException("standard zstd required");
    }
    input = scratch.resolve("block.raw");
    output = scratch.resolve("block.zst");
    decodeInput = scratch.resolve("dec-block.zst");
    this.archiveTimeoutMillis = archiveTimeoutMillis;
  }

  private static ScheduledExecutorService createWatchdogExecutor() {
    var executor =
        new ScheduledThreadPoolExecutor(
            1,
            runnable -> {
              Thread thread = new Thread(runnable, "p18-zstd-watchdog");
              thread.setDaemon(true);
              return thread;
            });
    executor.setRemoveOnCancelPolicy(true);
    return executor;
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
    waitProcess(process, PROCESS_TIMEOUT_MILLIS);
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
    long remainingMillis = remainingDecodeTimeoutMillis();
    if (remainingMillis <= 0L) {
      throw new IOException("Zstd archive decompression timed out");
    }
    long blockTimeoutMillis = Math.min(PROCESS_TIMEOUT_MILLIS, remainingMillis);
    long ratioLimit =
        Math.max(
            (long) MIN_EXPANSION_FLOOR_BYTES,
            (long) compressed.length * DEFAULT_MAX_EXPANSION_RATIO);
    int rawLimit = Math.min(expectedRawBytes, MAX_RAW_BLOCK_BYTES);
    int hardLimit = (int) Math.min((long) rawLimit, ratioLimit);
    try {
      Files.write(decodeInput, compressed);
      return runBoundedDecompress(
          decodeInput, expectedRawBytes, hardLimit, ratioLimit, blockTimeoutMillis);
    } finally {
      Files.deleteIfExists(decodeInput);
    }
  }

  private long remainingDecodeTimeoutMillis() {
    long now = System.nanoTime();
    if (!decodeDeadlineInitialized) {
      decodeDeadlineInitialized = true;
      decodeDeadlineNanos = now + TimeUnit.MILLISECONDS.toNanos(archiveTimeoutMillis);
      return archiveTimeoutMillis;
    }
    long remainingNanos = decodeDeadlineNanos - now;
    if (remainingNanos <= 0L) {
      return 0L;
    }
    return Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos));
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
      Path decInput,
      int expectedRawBytes,
      int hardLimit,
      long ratioLimit,
      long blockTimeoutMillis)
      throws IOException {
    var process =
        new ProcessBuilder(
                program.toString(),
                "-q",
                "-d",
                "-c",
                DECOMPRESS_MEMORY_LIMIT_ARG,
                "--",
                decInput.toString())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start();
    var timedOut = new AtomicBoolean(false);
    ScheduledFuture<?> watchdog = scheduleWatchdog(process, timedOut, blockTimeoutMillis);
    try {
      byte[] raw = readBoundedStream(process, hardLimit, ratioLimit, timedOut);
      long remainingWaitMillis = remainingDecodeTimeoutMillis();
      if (timedOut.get() || remainingWaitMillis <= 0L) {
        throw new IOException("Zstd decompression timed out");
      }
      waitProcess(process, Math.min(blockTimeoutMillis, remainingWaitMillis));
      if (raw.length != expectedRawBytes) {
        throw new IOException("zstd decompressed length mismatch");
      }
      return raw;
    } finally {
      watchdog.cancel(false);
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

  private static ScheduledFuture<?> scheduleWatchdog(
      Process process, AtomicBoolean timedOut, long timeoutMillis) {
    return WATCHDOG_EXECUTOR.schedule(
        () -> {
          timedOut.set(true);
          killProcessTree(process);
        },
        timeoutMillis,
        TimeUnit.MILLISECONDS);
  }

  private static void waitProcess(Process process, long timeoutMillis) throws IOException {
    try {
      if (!process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS) || process.exitValue() != 0) {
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
