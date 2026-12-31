// 【模块职责】为安全遥测报文提供有界、零未捕获异常的线协议安全解码与畸形信号生成。
// 【上游入口与下游输出】接收 0x35DF/0xA14C/0xDCE6 原始负载，输出 DecodeOutcome 与 SEQUENCE 风控信号。
// 【线程模型与不变量】实例不可变且无共享可变状态，可跨 Netty EventLoop 安全复用；单次解码使用独立栈上游标。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整路径或批次上限后同步运行 L001RedTeamDefenseTest 与 server-source/build.py。

package org.jfzr.expansion.l001;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.jfzr.fairplay.Signal;

/**
 * Bounded, exception-safe wire decoder for L001 security telemetry packets. Never throws uncaught
 * decoding exceptions into the Netty EventLoop; every malformed input yields a {@link
 * DecodeOutcome} carrying a {@link Signal.Kind#SEQUENCE} risk signal (weight 45..65).
 */
public final class SafeSecurityWireReader {
  public static final int MAX_BATCH_ENTRIES = 32;
  public static final int MAX_PATH_BYTES = 520;
  public static final int MAX_HASH_BYTES = 64;

  private static final int WEIGHT_TRUNCATED = 45;
  private static final int WEIGHT_TRAILING = 50;
  private static final int WEIGHT_INVALID_UTF16 = 55;
  private static final int WEIGHT_INVALID_COUNT = 60;
  private static final int WEIGHT_OVERSIZED_PATH = 65;

  public enum MalformedReason {
    NULL_PAYLOAD,
    TRUNCATED_STREAM,
    TRAILING_BYTES,
    NEGATIVE_OR_EXCESS_COUNT,
    INVALID_PATH_LENGTH,
    EMBEDDED_NUL,
    LONE_HIGH_SURROGATE,
    LONE_LOW_SURROGATE,
    INVALID_HASH_LENGTH,
    UNEXPECTED_ERROR
  }

  public record DecodeOutcome<T>(
      boolean valid, T value, MalformedReason reason, String detail, Signal signal) {
    public static <T> DecodeOutcome<T> ok(T value) {
      return new DecodeOutcome<>(true, value, null, "", Signal.OK);
    }

    public static <T> DecodeOutcome<T> malformed(
        MalformedReason reason, String detail, int weight, double observed, double allowed) {
      Signal sig = new Signal(Signal.Kind.SEQUENCE, weight, observed, allowed, false);
      return new DecodeOutcome<>(false, null, reason, detail == null ? "" : detail, sig);
    }
  }

  public record HashEntry(String path, byte[] hashBytes) {
    public HashEntry {
      hashBytes = hashBytes == null ? new byte[0] : Arrays.copyOf(hashBytes, hashBytes.length);
    }

    @Override
    public byte[] hashBytes() {
      return Arrays.copyOf(hashBytes, hashBytes.length);
    }
  }

  public record HashBatchPayload(long sequence, List<HashEntry> entries) {
    public HashBatchPayload {
      entries = entries == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(entries));
    }
  }

  public record DebuggerReportPayload(long sequence, int debugFlags) {}

  private final int maxBatchEntries;
  private final int maxPathBytes;
  private final int maxHashBytes;

  public SafeSecurityWireReader() {
    this(MAX_BATCH_ENTRIES, MAX_PATH_BYTES, MAX_HASH_BYTES);
  }

  public SafeSecurityWireReader(int maxBatchEntries, int maxPathBytes) {
    this(maxBatchEntries, maxPathBytes, MAX_HASH_BYTES);
  }

  public SafeSecurityWireReader(int maxBatchEntries, int maxPathBytes, int maxHashBytes) {
    if (maxBatchEntries <= 0 || maxPathBytes < 2 || (maxPathBytes & 1) != 0 || maxHashBytes <= 0) {
      throw new IllegalArgumentException("invalid reader bounds");
    }
    this.maxBatchEntries = maxBatchEntries;
    this.maxPathBytes = maxPathBytes;
    this.maxHashBytes = maxHashBytes;
  }

  public int maxBatchEntries() {
    return maxBatchEntries;
  }

  public int maxPathBytes() {
    return maxPathBytes;
  }

  public int maxHashBytes() {
    return maxHashBytes;
  }

  public DecodeOutcome<HashBatchPayload> decodeHashBatch(byte[] payload) {
    if (payload == null) {
      return DecodeOutcome.malformed(
          MalformedReason.NULL_PAYLOAD, "null payload", WEIGHT_TRUNCATED, 0, 1);
    }
    try {
      return parseHashBatch(new Cursor(payload));
    } catch (RuntimeException ex) {
      return DecodeOutcome.malformed(
          MalformedReason.UNEXPECTED_ERROR,
          "decode failed: " + ex.getClass().getSimpleName(),
          WEIGHT_INVALID_COUNT,
          1,
          0);
    }
  }

  public DecodeOutcome<DebuggerReportPayload> decodeDebuggerReport(byte[] payload) {
    if (payload == null) {
      return DecodeOutcome.malformed(
          MalformedReason.NULL_PAYLOAD, "null payload", WEIGHT_TRUNCATED, 0, 1);
    }
    try {
      Cursor cursor = new Cursor(payload);
      if (cursor.remaining() < 12) {
        return DecodeOutcome.malformed(
            MalformedReason.TRUNCATED_STREAM,
            "debugger report requires 12 bytes",
            WEIGHT_TRUNCATED,
            cursor.remaining(),
            12);
      }
      long sequence = cursor.readI64Le();
      int flags = cursor.readI32Le();
      if (cursor.remaining() != 0) {
        return DecodeOutcome.malformed(
            MalformedReason.TRAILING_BYTES,
            "unconsumed trailing bytes: " + cursor.remaining(),
            WEIGHT_TRAILING,
            cursor.remaining(),
            0);
      }
      return DecodeOutcome.ok(new DebuggerReportPayload(sequence, flags));
    } catch (RuntimeException ex) {
      return DecodeOutcome.malformed(
          MalformedReason.UNEXPECTED_ERROR,
          "decode failed: " + ex.getClass().getSimpleName(),
          WEIGHT_INVALID_COUNT,
          1,
          0);
    }
  }

  public DecodeOutcome<String> decodeUtf16LePath(byte[] payload) {
    if (payload == null) {
      return DecodeOutcome.malformed(
          MalformedReason.NULL_PAYLOAD, "null payload", WEIGHT_TRUNCATED, 0, 1);
    }
    try {
      Cursor cursor = new Cursor(payload);
      DecodeOutcome<String> pathOutcome = readUtf16LePath(cursor);
      if (!pathOutcome.valid()) {
        return pathOutcome;
      }
      if (cursor.remaining() != 0) {
        return DecodeOutcome.malformed(
            MalformedReason.TRAILING_BYTES,
            "unconsumed trailing bytes: " + cursor.remaining(),
            WEIGHT_TRAILING,
            cursor.remaining(),
            0);
      }
      return pathOutcome;
    } catch (RuntimeException ex) {
      return DecodeOutcome.malformed(
          MalformedReason.UNEXPECTED_ERROR,
          "decode failed: " + ex.getClass().getSimpleName(),
          WEIGHT_INVALID_UTF16,
          1,
          0);
    }
  }

  public DecodeOutcome<Integer> decodeSignedCount(byte[] payload) {
    if (payload == null) {
      return DecodeOutcome.malformed(
          MalformedReason.NULL_PAYLOAD, "null payload", WEIGHT_TRUNCATED, 0, 1);
    }
    try {
      Cursor cursor = new Cursor(payload);
      if (cursor.remaining() < 4) {
        return DecodeOutcome.malformed(
            MalformedReason.TRUNCATED_STREAM,
            "count requires 4 bytes",
            WEIGHT_TRUNCATED,
            cursor.remaining(),
            4);
      }
      int count = cursor.readI32Le();
      if (count < 0 || count > maxBatchEntries) {
        return DecodeOutcome.malformed(
            MalformedReason.NEGATIVE_OR_EXCESS_COUNT,
            "invalid count: " + count,
            WEIGHT_INVALID_COUNT,
            count,
            maxBatchEntries);
      }
      if (cursor.remaining() != 0) {
        return DecodeOutcome.malformed(
            MalformedReason.TRAILING_BYTES,
            "unconsumed trailing bytes: " + cursor.remaining(),
            WEIGHT_TRAILING,
            cursor.remaining(),
            0);
      }
      return DecodeOutcome.ok(count);
    } catch (RuntimeException ex) {
      return DecodeOutcome.malformed(
          MalformedReason.UNEXPECTED_ERROR,
          "decode failed: " + ex.getClass().getSimpleName(),
          WEIGHT_INVALID_COUNT,
          1,
          0);
    }
  }

  private DecodeOutcome<HashBatchPayload> parseHashBatch(Cursor cursor) {
    if (cursor.remaining() < 12) {
      return DecodeOutcome.malformed(
          MalformedReason.TRUNCATED_STREAM,
          "batch header requires 12 bytes",
          WEIGHT_TRUNCATED,
          cursor.remaining(),
          12);
    }
    long sequence = cursor.readI64Le();
    int count = cursor.readI32Le();
    if (count < 0 || count > maxBatchEntries) {
      return DecodeOutcome.malformed(
          MalformedReason.NEGATIVE_OR_EXCESS_COUNT,
          "batch count out of range: " + count,
          WEIGHT_INVALID_COUNT,
          count,
          maxBatchEntries);
    }
    List<HashEntry> entries = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      DecodeOutcome<HashEntry> entryOutcome = readHashEntry(cursor);
      if (!entryOutcome.valid()) {
        return DecodeOutcome.malformed(
            entryOutcome.reason(),
            entryOutcome.detail(),
            entryOutcome.signal().weight(),
            entryOutcome.signal().observed(),
            entryOutcome.signal().allowed());
      }
      entries.add(entryOutcome.value());
    }
    if (cursor.remaining() != 0) {
      return DecodeOutcome.malformed(
          MalformedReason.TRAILING_BYTES,
          "unconsumed trailing bytes: " + cursor.remaining(),
          WEIGHT_TRAILING,
          cursor.remaining(),
          0);
    }
    return DecodeOutcome.ok(new HashBatchPayload(sequence, entries));
  }

  private DecodeOutcome<HashEntry> readHashEntry(Cursor cursor) {
    DecodeOutcome<String> pathOutcome = readUtf16LePath(cursor);
    if (!pathOutcome.valid()) {
      return DecodeOutcome.malformed(
          pathOutcome.reason(),
          pathOutcome.detail(),
          pathOutcome.signal().weight(),
          pathOutcome.signal().observed(),
          pathOutcome.signal().allowed());
    }
    if (cursor.remaining() < 2) {
      return DecodeOutcome.malformed(
          MalformedReason.TRUNCATED_STREAM,
          "hash length prefix truncated",
          WEIGHT_TRUNCATED,
          cursor.remaining(),
          2);
    }
    int hashLen = cursor.readU16Le();
    if (hashLen > maxHashBytes) {
      return DecodeOutcome.malformed(
          MalformedReason.INVALID_HASH_LENGTH,
          "hash length exceeds cap: " + hashLen,
          WEIGHT_INVALID_COUNT,
          hashLen,
          maxHashBytes);
    }
    if (cursor.remaining() < hashLen) {
      return DecodeOutcome.malformed(
          MalformedReason.TRUNCATED_STREAM,
          "hash bytes truncated: need " + hashLen,
          WEIGHT_TRUNCATED,
          cursor.remaining(),
          hashLen);
    }
    byte[] hash = cursor.readBytes(hashLen);
    return DecodeOutcome.ok(new HashEntry(pathOutcome.value(), hash));
  }

  private DecodeOutcome<String> readUtf16LePath(Cursor cursor) {
    if (cursor.remaining() < 2) {
      return DecodeOutcome.malformed(
          MalformedReason.TRUNCATED_STREAM,
          "path length prefix truncated",
          WEIGHT_TRUNCATED,
          cursor.remaining(),
          2);
    }
    int byteLen = cursor.readU16Le();
    if (byteLen <= 0 || (byteLen & 1) != 0 || byteLen > maxPathBytes) {
      return DecodeOutcome.malformed(
          MalformedReason.INVALID_PATH_LENGTH,
          "invalid UTF-16LE path byte length: " + byteLen,
          WEIGHT_OVERSIZED_PATH,
          byteLen,
          maxPathBytes);
    }
    if (cursor.remaining() < byteLen) {
      return DecodeOutcome.malformed(
          MalformedReason.TRUNCATED_STREAM,
          "path bytes truncated: need " + byteLen,
          WEIGHT_TRUNCATED,
          cursor.remaining(),
          byteLen);
    }
    return decodeValidatedUtf16Le(cursor, byteLen);
  }

  private DecodeOutcome<String> decodeValidatedUtf16Le(Cursor cursor, int byteLen) {
    int charCount = byteLen >>> 1;
    char[] units = new char[charCount];
    for (int i = 0; i < charCount; i++) {
      units[i] = (char) cursor.readU16Le();
    }
    int effectiveLen = charCount;
    if (units[charCount - 1] == '\0') {
      effectiveLen = charCount - 1;
    }
    if (effectiveLen == 0) {
      return DecodeOutcome.malformed(
          MalformedReason.INVALID_PATH_LENGTH,
          "empty UTF-16LE path after trailing NUL strip",
          WEIGHT_OVERSIZED_PATH,
          0,
          1);
    }
    DecodeOutcome<String> surrogateCheck = validateCodeUnits(units, effectiveLen);
    if (!surrogateCheck.valid()) {
      return surrogateCheck;
    }
    return DecodeOutcome.ok(new String(units, 0, effectiveLen));
  }

  private DecodeOutcome<String> validateCodeUnits(char[] units, int length) {
    for (int i = 0; i < length; i++) {
      char c = units[i];
      if (c == '\0') {
        return DecodeOutcome.malformed(
            MalformedReason.EMBEDDED_NUL,
            "embedded NUL at index " + i,
            WEIGHT_INVALID_UTF16,
            i,
            length);
      }
      if (Character.isHighSurrogate(c)) {
        if (i + 1 >= length || !Character.isLowSurrogate(units[i + 1])) {
          return DecodeOutcome.malformed(
              MalformedReason.LONE_HIGH_SURROGATE,
              "lone high surrogate at index " + i,
              WEIGHT_INVALID_UTF16,
              i,
              length);
        }
        i++;
      } else if (Character.isLowSurrogate(c)) {
        return DecodeOutcome.malformed(
            MalformedReason.LONE_LOW_SURROGATE,
            "lone low surrogate at index " + i,
            WEIGHT_INVALID_UTF16,
            i,
            length);
      }
    }
    return DecodeOutcome.ok("");
  }

  private static final class Cursor {
    private final byte[] data;
    private int pos;

    Cursor(byte[] data) {
      this.data = data;
    }

    int remaining() {
      return data.length - pos;
    }

    int readU16Le() {
      int value = (data[pos] & 0xFF) | ((data[pos + 1] & 0xFF) << 8);
      pos += 2;
      return value;
    }

    int readI32Le() {
      int value =
          (data[pos] & 0xFF)
              | ((data[pos + 1] & 0xFF) << 8)
              | ((data[pos + 2] & 0xFF) << 16)
              | ((data[pos + 3] & 0xFF) << 24);
      pos += 4;
      return value;
    }

    long readI64Le() {
      long value = 0L;
      for (int i = 0; i < 8; i++) {
        value |= ((long) data[pos + i] & 0xFFL) << (8 * i);
      }
      pos += 8;
      return value;
    }

    byte[] readBytes(int count) {
      byte[] out = new byte[count];
      System.arraycopy(data, pos, out, 0, count);
      pos += count;
      return out;
    }
  }
}
