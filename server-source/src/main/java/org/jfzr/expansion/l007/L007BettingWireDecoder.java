/* 【模块职责】解码竞猜下注包的定长标量与原生变长数组载荷，消除 12B/16B 长度硬编码截断缺陷。
 * 【上游入口与下游输出】供 L007 协议层与竞猜下注入口调用，输出经过边界校验的选项与注额模型。
 * 【线程模型与不变量】无共享可变状态，线程安全；强制 0 < count <= 1000、总长 <= 4096 且注额 <= MAX_BET_STAKE。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改解码分支后运行 L007BettingLifecycleTest 验证定长、变长与越界拒绝用例。
 */

package org.jfzr.expansion.l007;

import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.PacketReader;

/**
 * Wire-compatible betting request stake decoder for {@code 0x30A2} ({@code RequestBetting}).
 *
 * <p>Supports 8-byte compact scalar, 12-byte/16-byte zero-tagged scalar, 12-byte native array
 * header, and variable-length native array payloads ({@code 12 + count * 4} or {@code 12 + count *
 * 8}) with strict bounds validation.
 */
public final class L007BettingWireDecoder {
  public static final long MAX_BET_STAKE = 10_000_000L;
  public static final int MAX_PAYLOAD_BYTES = 4096;
  public static final long MAX_ARRAY_COUNT = 1000L;
  public static final long UNIT_STAKE_PER_TICKET = 100L;
  public static final int ARRAY_TYPE_TAG = P12BinaryWireCodec.ARRAY_TYPE_TAG;

  public enum WireFormat {
    COMPACT_8B,
    SCALAR_12B,
    SCALAR_16B,
    ARRAY_HEADER_12B,
    ARRAY_U32_ELEMENTS,
    ARRAY_U64_ELEMENTS
  }

  public record DecodedBettingRequest(
      int optionId, long stake, int elementCount, WireFormat format) {}

  private L007BettingWireDecoder() {}

  /** Returns decoded betting stake in gold, or {@code 0L} when the payload is invalid. */
  public static long readBettingStake(byte[] body) {
    DecodedBettingRequest decoded = decode(body);
    return decoded == null ? 0L : decoded.stake();
  }

  /** Decodes and validates a {@code RequestBetting} body, returning {@code null} on rejection. */
  public static DecodedBettingRequest decode(byte[] body) {
    if (body == null || body.length < 8 || body.length > MAX_PAYLOAD_BYTES) {
      return null;
    }
    PacketReader reader = new PacketReader(body);
    long rawOptionId = reader.u32();
    if (rawOptionId <= 0L || rawOptionId > Integer.MAX_VALUE) {
      return null;
    }
    int optionId = (int) rawOptionId;
    if (body.length == 8) {
      return decodeCompact8(optionId, reader);
    }
    if (body.length < 12) {
      return null;
    }
    int tag16 = reader.u16();
    int type16 = reader.u16();
    if (type16 == ARRAY_TYPE_TAG && tag16 > 0) {
      return decodeNativeArray(optionId, reader);
    }
    if (tag16 != 0 || type16 != 0) {
      return null;
    }
    return decodeZeroTaggedScalar(optionId, body.length, reader);
  }

  private static DecodedBettingRequest decodeCompact8(int optionId, PacketReader reader) {
    long stake = reader.u32();
    if (!isValidStake(stake)) {
      return null;
    }
    return new DecodedBettingRequest(optionId, stake, 1, WireFormat.COMPACT_8B);
  }

  private static DecodedBettingRequest decodeZeroTaggedScalar(
      int optionId, int totalLength, PacketReader reader) {
    if (totalLength == 12) {
      long stake32 = reader.u32();
      if (!isValidStake(stake32)) {
        return null;
      }
      return new DecodedBettingRequest(optionId, stake32, 1, WireFormat.SCALAR_12B);
    }
    if (totalLength == 16) {
      long stake64 = reader.u64();
      if (!isValidStake(stake64)) {
        return null;
      }
      return new DecodedBettingRequest(optionId, stake64, 1, WireFormat.SCALAR_16B);
    }
    return null;
  }

  private static DecodedBettingRequest decodeNativeArray(int optionId, PacketReader reader) {
    long count = reader.u32();
    if (count <= 0L || count > MAX_ARRAY_COUNT) {
      return null;
    }
    int remaining = reader.remaining();
    WireFormat format = resolveArrayFormat(count, remaining);
    if (format == null) {
      return null;
    }
    consumeArrayElements(reader, (int) count, format);
    long stake = count * UNIT_STAKE_PER_TICKET;
    if (!isValidStake(stake)) {
      return null;
    }
    return new DecodedBettingRequest(optionId, stake, (int) count, format);
  }

  private static WireFormat resolveArrayFormat(long count, int remaining) {
    if (remaining == 0) {
      return WireFormat.ARRAY_HEADER_12B;
    }
    if (remaining == count * 4L) {
      return WireFormat.ARRAY_U32_ELEMENTS;
    }
    if (remaining == count * 8L) {
      return WireFormat.ARRAY_U64_ELEMENTS;
    }
    return null;
  }

  private static void consumeArrayElements(PacketReader reader, int count, WireFormat format) {
    if (format == WireFormat.ARRAY_U32_ELEMENTS) {
      for (int i = 0; i < count; i++) {
        reader.u32();
      }
      return;
    }
    if (format == WireFormat.ARRAY_U64_ELEMENTS) {
      for (int i = 0; i < count; i++) {
        reader.u64();
      }
    }
  }

  private static boolean isValidStake(long stake) {
    return stake > 0L && stake <= MAX_BET_STAKE;
  }
}
