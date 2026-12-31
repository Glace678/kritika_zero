/* 【模块职责】提供 L004 编解码专用的底层二进制安全读写原语，将截断与畸形载荷转为明确错误码。
 * 【上游入口与下游输出】L004WireCodec_PR984 与 L004RankS2cCodec 调用本类读写小端整数、宽字符串、数组与结构体头。
 * 【线程模型与不变量】无状态工具类，每次调用使用独立 PacketReader/PacketWriter；严禁放过未消费尾字节或越界计数。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持与 P12ValueFields 字节序及 NUL 终止规则完全一致；修改后跑 L004ProtocolWireTest。
 */

package org.jfzr.expansion.l004;

import java.nio.charset.StandardCharsets;
import org.jfzr.expansion.l004.L004ProtocolModels.L004ErrorCode;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

final class L004WirePrimitives {
  static final int MAX_ARRAY_COUNT = 65535;
  static final int MAX_WSTRING_UNITS = 16384;

  private L004WirePrimitives() {}

  static final class WireFormatException extends Exception {
    private final L004ErrorCode errorCode;

    WireFormatException(L004ErrorCode errorCode, String message) {
      super(message);
      this.errorCode = errorCode;
    }

    L004ErrorCode errorCode() {
      return this.errorCode;
    }
  }

  static void writeStructHeader(PacketWriter writer, int tag16, int type16) {
    writer.u16(tag16).u16(type16);
  }

  static void writeDateTime(PacketWriter writer, int tag16, long ticks) {
    writer.u16(tag16).u16(P12BinaryWireCodec.DATETIME_TYPE_TAG).u64(ticks);
  }

  static void writeArrayHeader(PacketWriter writer, int tag16, int count) {
    writer.u16(tag16).u16(P12BinaryWireCodec.ARRAY_TYPE_TAG).u32(count);
  }

  static void writeItemHeader(PacketWriter writer, int index, int elemType16) {
    writer.u16(P12BinaryWireCodec.itemTag16(index)).u16(elemType16);
  }

  static void writeWstr(PacketWriter writer, String text) {
    writer.bytes(RoleListBuilder.wstr(text == null ? "" : text));
  }

  static int readU16(PacketReader reader, String field) throws WireFormatException {
    requireRemaining(reader, 2, field);
    return reader.u16();
  }

  static long readU32(PacketReader reader, String field) throws WireFormatException {
    requireRemaining(reader, 4, field);
    return reader.u32();
  }

  static int readI32(PacketReader reader, String field) throws WireFormatException {
    return (int) readU32(reader, field);
  }

  static long readU64(PacketReader reader, String field) throws WireFormatException {
    requireRemaining(reader, 8, field);
    return reader.u64();
  }

  static boolean readBool(PacketReader reader, String field) throws WireFormatException {
    requireRemaining(reader, 1, field);
    int raw = reader.u8();
    if (raw > 1) {
      throw new WireFormatException(
          L004ErrorCode.INVALID_BOOL, field + " invalid bool byte: " + raw);
    }
    return raw == 1;
  }

  static String readWstr(PacketReader reader, String field) throws WireFormatException {
    int codeUnits = readU16(reader, field + ".len");
    if (codeUnits < 1 || codeUnits > MAX_WSTRING_UNITS) {
      throw new WireFormatException(
          L004ErrorCode.INVALID_STRING_LENGTH, field + " invalid codeUnits=" + codeUnits);
    }
    int byteLen = codeUnits * 2;
    requireRemaining(reader, byteLen, field + ".bytes");
    byte[] raw = reader.bytes(byteLen);
    if (raw[byteLen - 1] != 0 || raw[byteLen - 2] != 0) {
      throw new WireFormatException(
          L004ErrorCode.UNTERMINATED_STRING, field + " missing UTF-16LE NUL terminator");
    }
    return new String(raw, 0, byteLen - 2, StandardCharsets.UTF_16LE);
  }

  static void readStructHeader(PacketReader reader, int expectedTag, int expectedType, String field)
      throws WireFormatException {
    int actualTag = readU16(reader, field + ".tag");
    int actualType = readU16(reader, field + ".type");
    if (actualTag != expectedTag || actualType != expectedType) {
      throw new WireFormatException(
          L004ErrorCode.HEADER_MISMATCH,
          String.format(
              "%s struct header mismatch expected=(%d,%d) actual=(%d,%d)",
              field, expectedTag, expectedType, actualTag, actualType));
    }
  }

  static long readDateTime(PacketReader reader, int expectedTag, String field)
      throws WireFormatException {
    readStructHeader(reader, expectedTag, P12BinaryWireCodec.DATETIME_TYPE_TAG, field);
    return readU64(reader, field + ".ticks");
  }

  static int readArrayHeader(PacketReader reader, int expectedTag, String field)
      throws WireFormatException {
    readStructHeader(reader, expectedTag, P12BinaryWireCodec.ARRAY_TYPE_TAG, field);
    long rawCount = readU32(reader, field + ".count");
    if (rawCount < 0L || rawCount > MAX_ARRAY_COUNT) {
      throw new WireFormatException(
          L004ErrorCode.INVALID_COUNT, field + " invalid array count=" + rawCount);
    }
    return (int) rawCount;
  }

  static void readItemHeader(PacketReader reader, int index, int expectedType16, String field)
      throws WireFormatException {
    int expectedTag = P12BinaryWireCodec.itemTag16(index);
    readStructHeader(reader, expectedTag, expectedType16, field + "[" + index + "]");
  }

  static void requireConsumed(PacketReader reader, String messageName) throws WireFormatException {
    if (reader.remaining() != 0) {
      throw new WireFormatException(
          L004ErrorCode.TRAILING_BYTES,
          messageName + " has unread trailing bytes=" + reader.remaining());
    }
  }

  private static void requireRemaining(PacketReader reader, int needed, String field)
      throws WireFormatException {
    if (reader.remaining() < needed) {
      throw new WireFormatException(
          L004ErrorCode.TRUNCATED_PAYLOAD,
          field + " truncated: need " + needed + "B, remaining=" + reader.remaining() + "B");
    }
  }
}
