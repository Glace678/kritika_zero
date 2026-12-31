// 【模块职责】独立 LZMA 解压炸弹守卫胶囊，在分配字典与流式解压前拦截超大字典、高膨胀比与超预算输出。
// 【上游入口与下游输出】供 RawLzmaCodec 及协议边界按 1 行委托接入；返回校验后的 Properties 或受控还原字节数组。
// 【线程模型与不变量】无共享可变状态、完全线程安全；硬红线默认 1 MiB 字典、4 MiB 输出、64x 膨胀比（>4096B 起效）与 8 KiB 分片缓冲。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改阈值或分片逻辑后，运行 L052_LzmaBombGuardTest 与 LobbyPreferenceLzmaLimitRegression 验证。

package org.jfzr.redteam.guards;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import org.jfzr.protocol.RawLzmaCodec;
import org.tukaani.xz.LZMAInputStream;

public final class L052_LzmaBombGuard {
  public static final int DEFAULT_MAX_DICT_BYTES = 1_048_576;
  public static final int DEFAULT_MAX_OUTPUT_BYTES = 4 * 1024 * 1024;
  public static final int DEFAULT_MAX_EXPANSION_RATIO = 64;
  public static final int MIN_RATIO_CHECK_BYTES = 4096;
  public static final int MIN_DICT_BYTES = 4096;
  private static final int MAX_PROTOCOL_DICT_BYTES = DEFAULT_MAX_OUTPUT_BYTES;
  private static final int STREAM_CHUNK_BYTES = 8192;

  private L052_LzmaBombGuard() {}

  public static RawLzmaCodec.Properties validateAndClampProperties(byte[] rawProps) {
    return validateAndClampProperties(rawProps, DEFAULT_MAX_DICT_BYTES);
  }

  public static RawLzmaCodec.Properties validateAndClampProperties(
      byte[] rawProps, int maxDictBytes) {
    validateMaxDictBytes(maxDictBytes);
    if (rawProps == null || rawProps.length != 5) {
      throw new IllegalArgumentException("LZMA properties require five bytes");
    }
    int propByte = rawProps[0] & 0xFF;
    if (propByte >= 225) {
      throw new IllegalArgumentException("Invalid LZMA property byte: " + propByte);
    }
    int lc = propByte % 9;
    int remainder = propByte / 9;
    int lp = remainder % 5;
    int pb = remainder / 5;
    if (lc + lp > 4 || pb > 4) {
      throw new IllegalArgumentException("Unsupported LZMA lc/lp/pb combination");
    }
    long dictSize = readUnsignedLe32(rawProps, 1);
    if (dictSize < MIN_DICT_BYTES || dictSize > maxDictBytes) {
      throw new IllegalArgumentException("LZMA dictionary size out of allowed bounds: " + dictSize);
    }
    return new RawLzmaCodec.Properties(lc, lp, pb, (int) dictSize);
  }

  public static int clampDictionarySize(
      RawLzmaCodec.Properties props, int maxDictBytes, int outputBudgetBytes) {
    Objects.requireNonNull(props, "LZMA properties must not be null");
    validateMaxDictBytes(maxDictBytes);
    if (outputBudgetBytes < 0 || outputBudgetBytes > DEFAULT_MAX_OUTPUT_BYTES) {
      throw new IllegalArgumentException("Invalid LZMA output budget");
    }
    int declaredDict = props.dictionarySize();
    if (declaredDict < MIN_DICT_BYTES || declaredDict > maxDictBytes) {
      throw new IllegalArgumentException(
          "LZMA dictionary size exceeds allowed limit: " + declaredDict);
    }
    int clamped = Math.min(declaredDict, Math.min(maxDictBytes, outputBudgetBytes));
    return Math.max(MIN_DICT_BYTES, clamped);
  }

  public static byte[] decompressBounded(
      byte[] payload, RawLzmaCodec.Properties props, int maxOutputBytes) {
    return decompressBounded(
        payload,
        props,
        maxOutputBytes,
        DEFAULT_MAX_EXPANSION_RATIO,
        DEFAULT_MAX_DICT_BYTES);
  }

  public static byte[] decompressBounded(
      byte[] payload,
      RawLzmaCodec.Properties props,
      int maxOutputBytes,
      int maxExpansionRatio,
      int maxDictBytes) {
    validateCommonInputs(payload, props, maxOutputBytes, maxExpansionRatio, maxDictBytes);
    long maxRatioBytes = computeRatioLimit(payload.length, maxExpansionRatio);
    int effectiveLimit = computeEffectiveLimit(maxOutputBytes, maxRatioBytes);
    int effectiveDict = clampDictionarySize(props, maxDictBytes, effectiveLimit);
    byte propByte = props.encode()[0];

    try {
      ByteArrayInputStream sourceStream = new ByteArrayInputStream(payload);
      try (LZMAInputStream lzmaIn =
          new LZMAInputStream(sourceStream, -1L, propByte, effectiveDict)) {
        return readChunksBounded(
            lzmaIn, sourceStream, payload.length, maxOutputBytes, maxExpansionRatio, maxRatioBytes);
      }
    } catch (IOException ioException) {
      throw new IllegalArgumentException("Cannot decode LZMA stream", ioException);
    }
  }

  public static byte[] decompressSizedBounded(
      byte[] payload, RawLzmaCodec.Properties props, int expectedOutputBytes) {
    return decompressSizedBounded(
        payload,
        props,
        expectedOutputBytes,
        DEFAULT_MAX_OUTPUT_BYTES,
        DEFAULT_MAX_EXPANSION_RATIO,
        DEFAULT_MAX_DICT_BYTES);
  }

  public static byte[] decompressSizedBounded(
      byte[] payload,
      RawLzmaCodec.Properties props,
      int expectedOutputBytes,
      int maxOutputBytes,
      int maxExpansionRatio) {
    return decompressSizedBounded(
        payload,
        props,
        expectedOutputBytes,
        maxOutputBytes,
        maxExpansionRatio,
        DEFAULT_MAX_DICT_BYTES);
  }

  public static byte[] decompressSizedBounded(
      byte[] payload,
      RawLzmaCodec.Properties props,
      int expectedOutputBytes,
      int maxOutputBytes,
      int maxExpansionRatio,
      int maxDictBytes) {
    validateCommonInputs(payload, props, maxOutputBytes, maxExpansionRatio, maxDictBytes);
    if (expectedOutputBytes < 0 || expectedOutputBytes > maxOutputBytes) {
      throw new IllegalArgumentException("Invalid LZMA expected output size");
    }
    long maxRatioBytes = computeRatioLimit(payload.length, maxExpansionRatio);
    if (expectedOutputBytes > MIN_RATIO_CHECK_BYTES && expectedOutputBytes > maxRatioBytes) {
      throw new IllegalArgumentException("LZMA expansion ratio exceeds allowed limit");
    }
    int effectiveDict = clampDictionarySize(props, maxDictBytes, expectedOutputBytes);
    byte propByte = props.encode()[0];

    try {
      ByteArrayInputStream sourceStream = new ByteArrayInputStream(payload);
      try (LZMAInputStream lzmaIn =
          new LZMAInputStream(sourceStream, (long) expectedOutputBytes, propByte, effectiveDict)) {
        return readExactChunksBounded(
            lzmaIn,
            sourceStream,
            payload.length,
            expectedOutputBytes,
            maxExpansionRatio,
            maxRatioBytes);
      }
    } catch (IOException ioException) {
      throw new IllegalArgumentException("Cannot decode sized LZMA stream", ioException);
    }
  }

  private static void validateMaxDictBytes(int maxDictBytes) {
    if (maxDictBytes < MIN_DICT_BYTES || maxDictBytes > MAX_PROTOCOL_DICT_BYTES) {
      throw new IllegalArgumentException("Invalid LZMA max dictionary limit: " + maxDictBytes);
    }
  }

  private static void validateCommonInputs(
      byte[] payload,
      RawLzmaCodec.Properties props,
      int maxOutputBytes,
      int maxExpansionRatio,
      int maxDictBytes) {
    validateMaxDictBytes(maxDictBytes);
    if (maxOutputBytes < 0 || maxOutputBytes > DEFAULT_MAX_OUTPUT_BYTES) {
      throw new IllegalArgumentException("Invalid LZMA output limit");
    }
    if (maxExpansionRatio <= 0) {
      throw new IllegalArgumentException("Invalid LZMA expansion ratio limit");
    }
    if (payload == null || payload.length == 0 || payload.length > DEFAULT_MAX_OUTPUT_BYTES) {
      throw new IllegalArgumentException("Invalid LZMA input limits");
    }
    Objects.requireNonNull(props, "LZMA properties must not be null");
  }

  private static long computeRatioLimit(long inputBytes, int maxExpansionRatio) {
    return inputBytes * (long) maxExpansionRatio;
  }

  private static int computeEffectiveLimit(int maxOutputBytes, long maxRatioBytes) {
    long ratioCap = Math.max((long) MIN_RATIO_CHECK_BYTES, maxRatioBytes);
    return (int) Math.min((long) maxOutputBytes, ratioCap);
  }

  private static byte[] readChunksBounded(
      LZMAInputStream lzmaIn,
      ByteArrayInputStream sourceStream,
      int payloadLength,
      int maxOutputBytes,
      int maxExpansionRatio,
      long maxRatioBytes)
      throws IOException {
    List<byte[]> chunks = new ArrayList<>();
    byte[] scratch = new byte[STREAM_CHUNK_BYTES];
    int totalRead = 0;
    int read;
    while ((read = lzmaIn.read(scratch, 0, STREAM_CHUNK_BYTES)) >= 0) {
      if (read == 0) {
        continue;
      }
      long nextTotal = (long) totalRead + read;
      if (nextTotal > maxOutputBytes) {
        throw new IllegalArgumentException("LZMA output exceeds allowed size");
      }
      checkLiveExpansionRatio(
          nextTotal, payloadLength, sourceStream, maxExpansionRatio, maxRatioBytes);
      chunks.add(Arrays.copyOf(scratch, read));
      totalRead = (int) nextTotal;
    }
    if (sourceStream.available() != 0) {
      throw new IllegalArgumentException("Unread compressed suffix");
    }
    return mergeChunks(chunks, totalRead);
  }

  private static byte[] readExactChunksBounded(
      LZMAInputStream lzmaIn,
      ByteArrayInputStream sourceStream,
      int payloadLength,
      int expectedOutputBytes,
      int maxExpansionRatio,
      long maxRatioBytes)
      throws IOException {
    List<byte[]> chunks = new ArrayList<>();
    byte[] scratch = new byte[STREAM_CHUNK_BYTES];
    int totalRead = 0;
    int read;
    while ((read = lzmaIn.read(scratch, 0, STREAM_CHUNK_BYTES)) >= 0) {
      if (read == 0) {
        continue;
      }
      long nextTotal = (long) totalRead + read;
      if (nextTotal > expectedOutputBytes) {
        throw new IllegalArgumentException("LZMA stream size differs from expected raw size");
      }
      checkLiveExpansionRatio(
          nextTotal, payloadLength, sourceStream, maxExpansionRatio, maxRatioBytes);
      chunks.add(Arrays.copyOf(scratch, read));
      totalRead = (int) nextTotal;
    }
    if (totalRead != expectedOutputBytes || sourceStream.available() != 0) {
      throw new IllegalArgumentException("LZMA stream size differs from expected raw size");
    }
    return mergeChunks(chunks, totalRead);
  }

  private static void checkLiveExpansionRatio(
      long nextTotal,
      int payloadLength,
      ByteArrayInputStream sourceStream,
      int maxExpansionRatio,
      long maxRatioBytes) {
    long consumed = Math.max(1L, (long) payloadLength - sourceStream.available());
    long liveLimit = computeRatioLimit(consumed, maxExpansionRatio) + MIN_RATIO_CHECK_BYTES;
    if (nextTotal > MIN_RATIO_CHECK_BYTES
        && (nextTotal > maxRatioBytes || nextTotal > liveLimit)) {
      throw new IllegalArgumentException("LZMA expansion ratio exceeds allowed limit");
    }
  }

  private static byte[] mergeChunks(List<byte[]> chunks, int totalBytes) {
    if (totalBytes == 0) {
      return new byte[0];
    }
    if (chunks.size() == 1 && chunks.get(0).length == totalBytes) {
      return chunks.get(0);
    }
    byte[] result = new byte[totalBytes];
    int offset = 0;
    for (byte[] chunk : chunks) {
      System.arraycopy(chunk, 0, result, offset, chunk.length);
      offset += chunk.length;
    }
    return result;
  }

  private static long readUnsignedLe32(byte[] data, int offset) {
    int bits =
        (data[offset] & 0xFF)
            | ((data[offset + 1] & 0xFF) << 8)
            | ((data[offset + 2] & 0xFF) << 16)
            | ((data[offset + 3] & 0xFF) << 24);
    return Integer.toUnsignedLong(bits);
  }
}
