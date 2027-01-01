/* 【模块职责】压缩及解包原生 raw LZMA 字节，不替上层写封包。
 * 【上游入口与下游输出】为 EventConfigurationCodec 提供压缩器；Phase4LocalChecks 回读属性与原始长度。
 * 【线程模型与不变量】单次处理不共享流状态；字典与默认解压上限收紧至 4 MiB，属性与限额必须配套。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改属性或终止规则后跑 Phase4LocalChecks，再核对事件配置原字节。
 */

package org.jfzr.protocol;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Objects;
import org.tukaani.xz.LZMA2Options;
import org.tukaani.xz.LZMAInputStream;
import org.tukaani.xz.LZMAOutputStream;

public final class RawLzmaCodec {
  private static final int MAX_BYTES = 67108864;
  static final int DEFAULT_MAX_DECOMPRESS_BYTES = 4 * 1024 * 1024;
  static final int DEFAULT_MAX_DICTIONARY_BYTES = 4 * 1024 * 1024;
  static final int DEFAULT_MAX_EXPANSION_RATIO = 64;
  static final int MIN_RATIO_CHECK_BYTES = 4096;
  private static final int STREAM_CHUNK_BYTES = 8192;

  private RawLzmaCodec() {}

  public static RawLzmaCodec.Compressed compress(
      byte[] payload, RawLzmaCodec.Properties inputProperties) {
    return compress(payload, inputProperties, false);
  }

  public static RawLzmaCodec.Compressed compress(
      byte[] payload, RawLzmaCodec.Properties inputProperties, boolean enabled) {
    if (payload == null || payload.length > 67108864) {
      throw new IllegalArgumentException("Invalid raw data size");
    }
    Objects.requireNonNull(inputProperties);

    try {
      LZMA2Options lzma2Options = new LZMA2Options(5);
      lzma2Options.setNiceLen(32);
      lzma2Options.setLcLp(inputProperties.lc(), inputProperties.lp());
      lzma2Options.setPb(inputProperties.pb());
      lzma2Options.setDictSize(inputProperties.dictionarySize());
      ByteArrayOutputStream payloadStream = new ByteArrayOutputStream();
      try (LZMAOutputStream lzmaOutputStream =
          new LZMAOutputStream(payloadStream, lzma2Options, enabled)) {
        lzmaOutputStream.write(payload);
      }
      return new RawLzmaCodec.Compressed(
          payloadStream.toByteArray(), inputProperties, payload.length);
    } catch (IOException ioException) {
      throw new IllegalArgumentException("Cannot compress business data", ioException);
    }
  }

  public static EventConfigurationCodec.RawLzmaCompressor compressor(
      RawLzmaCodec.Properties inputProperties) {
    return payload -> {
      RawLzmaCodec.Compressed currentCompressed = compress(payload, inputProperties);
      return new EventConfigurationCodec.LzmaBlock(
          currentCompressed.bytes(), currentCompressed.properties().encode());
    };
  }

  public static byte[] decompress(
      byte[] payload, RawLzmaCodec.Properties inputProperties, int decompressIndex) {
    if (payload == null
        || payload.length == 0
        || payload.length > DEFAULT_MAX_DECOMPRESS_BYTES
        || decompressIndex < 0
        || decompressIndex > DEFAULT_MAX_DECOMPRESS_BYTES) {
      throw new IllegalArgumentException("Invalid LZMA input limits");
    }
    Objects.requireNonNull(inputProperties);
    if (inputProperties.dictionarySize() > DEFAULT_MAX_DICTIONARY_BYTES) {
      throw new IllegalArgumentException("LZMA dictionary size exceeds allowed limit");
    }

    long maxRatioBytes =
        Math.max(
            (long) MIN_RATIO_CHECK_BYTES,
            (long) payload.length * (long) DEFAULT_MAX_EXPANSION_RATIO);
    int effectiveOutputBudget = (int) Math.min((long) decompressIndex, maxRatioBytes);
    int effectiveDictionarySize =
        clampedDictionarySize(inputProperties.dictionarySize(), effectiveOutputBudget);

    try {
      ByteArrayInputStream sourceStream = new ByteArrayInputStream(payload);
      try (LZMAInputStream lzmaInputStream =
          new LZMAInputStream(
              sourceStream, -1L, inputProperties.encode()[0], effectiveDictionarySize)) {
        return readBounded(lzmaInputStream, sourceStream, payload.length, decompressIndex);
      }
    } catch (IOException ioException) {
      throw new IllegalArgumentException("Cannot decode LZMA stream", ioException);
    }
  }

  static int clampedDictionarySize(int declaredDict, int outputBudget) {
    return Math.max(4096, Math.min(declaredDict, Math.max(4096, outputBudget)));
  }

  private static byte[] readBounded(
      LZMAInputStream lzmaInputStream,
      ByteArrayInputStream sourceStream,
      int compressedLength,
      int maxOutputBytes)
      throws IOException {
    ByteArrayOutputStream payloadStream =
        new ByteArrayOutputStream(Math.min(maxOutputBytes, STREAM_CHUNK_BYTES));
    byte[] buffer = new byte[STREAM_CHUNK_BYTES];
    int totalRead = 0;
    int number;
    while ((number = lzmaInputStream.read(buffer)) >= 0) {
      if (number > maxOutputBytes - totalRead) {
        throw new IllegalArgumentException("LZMA output exceeds allowed size");
      }
      int nextTotal = totalRead + number;
      long consumed = Math.max(1L, (long) compressedLength - sourceStream.available());
      if (nextTotal > MIN_RATIO_CHECK_BYTES
          && nextTotal > consumed * (long) DEFAULT_MAX_EXPANSION_RATIO) {
        throw new IllegalArgumentException("LZMA expansion ratio exceeds allowed limit");
      }
      payloadStream.write(buffer, 0, number);
      totalRead = nextTotal;
    }
    if (sourceStream.available() != 0) {
      throw new IllegalArgumentException("Unread compressed suffix");
    }
    return payloadStream.toByteArray();
  }

  public static byte[] decompressSized(
      byte[] payload, RawLzmaCodec.Properties inputProperties, int expectedOutputBytes) {
    return decompressSized(
        payload,
        inputProperties,
        expectedOutputBytes,
        DEFAULT_MAX_DECOMPRESS_BYTES,
        DEFAULT_MAX_EXPANSION_RATIO);
  }

  public static byte[] decompressSized(
      byte[] payload,
      RawLzmaCodec.Properties inputProperties,
      int expectedOutputBytes,
      int maxOutputBytes,
      int maxExpansionRatio) {
    validateSizedLimits(
        payload, inputProperties, expectedOutputBytes, maxOutputBytes, maxExpansionRatio);
    int effectiveDictionarySize =
        clampedDictionarySize(inputProperties.dictionarySize(), expectedOutputBytes);
    try {
      ByteArrayInputStream sourceStream = new ByteArrayInputStream(payload);
      try (LZMAInputStream lzmaInputStream =
          new LZMAInputStream(
              sourceStream,
              (long) expectedOutputBytes,
              inputProperties.encode()[0],
              effectiveDictionarySize)) {
        return readExactBounded(
            lzmaInputStream, sourceStream, payload.length, expectedOutputBytes, maxExpansionRatio);
      }
    } catch (IOException ioException) {
      throw new IllegalArgumentException("Cannot decode sized LZMA stream", ioException);
    }
  }

  private static void validateSizedLimits(
      byte[] payload,
      RawLzmaCodec.Properties inputProperties,
      int expectedOutputBytes,
      int maxOutputBytes,
      int maxExpansionRatio) {
    if (maxOutputBytes < 0 || maxOutputBytes > DEFAULT_MAX_DECOMPRESS_BYTES) {
      throw new IllegalArgumentException("Invalid LZMA output limit");
    }
    if (maxExpansionRatio <= 0) {
      throw new IllegalArgumentException("Invalid LZMA expansion ratio limit");
    }
    if (payload == null
        || payload.length == 0
        || payload.length > DEFAULT_MAX_DECOMPRESS_BYTES
        || expectedOutputBytes < 0
        || expectedOutputBytes > maxOutputBytes) {
      throw new IllegalArgumentException("Invalid LZMA input limits");
    }
    if (expectedOutputBytes > MIN_RATIO_CHECK_BYTES
        && expectedOutputBytes > (long) payload.length * (long) maxExpansionRatio) {
      throw new IllegalArgumentException("LZMA expansion ratio exceeds allowed limit");
    }
    Objects.requireNonNull(inputProperties);
    if (inputProperties.dictionarySize() > DEFAULT_MAX_DICTIONARY_BYTES) {
      throw new IllegalArgumentException("LZMA dictionary size exceeds allowed limit");
    }
  }

  private static byte[] readExactBounded(
      LZMAInputStream lzmaInputStream,
      ByteArrayInputStream sourceStream,
      int compressedLength,
      int expectedOutputBytes,
      int maxExpansionRatio)
      throws IOException {
    ByteArrayOutputStream outputStream =
        new ByteArrayOutputStream(Math.min(expectedOutputBytes, STREAM_CHUNK_BYTES));
    byte[] buffer = new byte[STREAM_CHUNK_BYTES];
    int totalRead = 0;
    int read;
    while ((read = lzmaInputStream.read(buffer)) >= 0) {
      if (read > expectedOutputBytes - totalRead) {
        throw new IllegalArgumentException("LZMA stream size differs from expected raw size");
      }
      int nextTotal = totalRead + read;
      long consumed = Math.max(1L, (long) compressedLength - sourceStream.available());
      if (nextTotal > MIN_RATIO_CHECK_BYTES
          && nextTotal > consumed * (long) maxExpansionRatio) {
        throw new IllegalArgumentException("LZMA expansion ratio exceeds allowed limit");
      }
      outputStream.write(buffer, 0, read);
      totalRead = nextTotal;
    }
    if (totalRead != expectedOutputBytes || sourceStream.available() != 0) {
      throw new IllegalArgumentException("LZMA stream size differs from expected raw size");
    }
    return outputStream.toByteArray();
  }

  public static record Compressed(byte[] bytes, RawLzmaCodec.Properties properties, int rawSize) {
    public Compressed(byte[] bytes, RawLzmaCodec.Properties properties, int rawSize) {
      Objects.requireNonNull(bytes);
      Objects.requireNonNull(properties);
      if (bytes.length != 0 && bytes.length <= 67108864 && rawSize >= 0 && rawSize <= 67108864) {
        bytes = (byte[]) bytes.clone();
        this.bytes = bytes;
        this.properties = properties;
        this.rawSize = rawSize;
      } else {
        throw new IllegalArgumentException("Invalid compressed data size");
      }
    }

    public byte[] bytes() {
      return (byte[]) this.bytes.clone();
    }
  }

  public static record Properties(int lc, int lp, int pb, int dictionarySize) {
    public Properties(int lc, int lp, int pb, int dictionarySize) {
      if (lc >= 0
          && lp >= 0
          && lc + lp <= 4
          && pb >= 0
          && pb <= 4
          && dictionarySize >= 4096
          && dictionarySize <= DEFAULT_MAX_DICTIONARY_BYTES) {
        this.lc = lc;
        this.lp = lp;
        this.pb = pb;
        this.dictionarySize = dictionarySize;
      } else {
        throw new IllegalArgumentException("Unsupported LZMA properties");
      }
    }

    public byte[] encode() {
      return new PacketWriter()
          .u8((this.pb * 5 + this.lp) * 9 + this.lc)
          .u32((long) this.dictionarySize)
          .toByteArray();
    }

    public static RawLzmaCodec.Properties decode(byte[] payload) {
      if (payload != null && payload.length == 5) {
        int number = payload[0] & 255;
        PacketReader packetReader = new PacketReader(payload);
        packetReader.u8();
        long u32 = packetReader.u32();
        if (number < 225 && u32 <= (long) DEFAULT_MAX_DICTIONARY_BYTES) {
          return new RawLzmaCodec.Properties(number % 9, number / 9 % 5, number / 45, (int) u32);
        } else {
          throw new IllegalArgumentException("Invalid LZMA property block");
        }
      } else {
        throw new IllegalArgumentException("LZMA properties require five bytes");
      }
    }
  }
}
