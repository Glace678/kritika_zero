/* 【模块职责】统一封堵协议读写截断、游标污染与空指针四项边界缺陷（L051 独占防护胶囊）。
 * 【上游入口与下游输出】供 PacketWriter、PacketReader、NativeRequestEnvelope、FramePrivacy 接线调用，零副作用回退。
 * 【线程模型与不变量】无共享可变状态；写入超 u16 拒绝、读失败游标零推进、空包抛 IAE、敏感帧优先脱敏。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动任意封装后运行 CryptoFrameFuzzTest 与 PacketReaderBoundsRegression。
 */

package org.jfzr.redteam.guards;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.FramePrivacy;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.util.Hex;

/**
 * L051 protocol edge guard capsule sealing u16 UTF-8 silent truncation, PacketReader cursor
 * corruption on truncated reads, NativeRequestEnvelope null-dereference / 0xAA55 bypass, and
 * FramePrivacy null-data NPE when diagnostics are enabled.
 */
public final class L051_ProtocolEdgeGuard {
  public static final int MAX_U16_UTF8_BYTES = 0xFFFF;
  private static final int TRAILER_BYTES = 3;
  private static final int MAX_NATIVE_PAYLOAD = 65526;
  private static final int PREVIEW_MAX_BYTES = 96;
  private static final int[] CHECKSUM = checksumTable();
  private static final Field READER_DATA_FIELD = resolveReaderDataField();

  private L051_ProtocolEdgeGuard() {}

  /**
   * Encodes UTF-8 bytes and enforces the u16 length prefix ceiling (65535 bytes) before writing.
   */
  public static PacketWriter safeLenPrefixedUtf8(PacketWriter writer, String text) {
    if (writer == null) {
      throw new IllegalArgumentException("PacketWriter must not be null");
    }
    byte[] payload = text == null ? new byte[0] : text.getBytes(StandardCharsets.UTF_8);
    if (payload.length > MAX_U16_UTF8_BYTES) {
      throw new IllegalArgumentException(
          "lenPrefixedUtf8 payload exceeds u16 limit "
              + MAX_U16_UTF8_BYTES
              + ": "
              + payload.length);
    }
    writer.u16(payload.length);
    return writer.bytes(payload);
  }

  /**
   * Reads a u16-prefixed UTF-8 string while guaranteeing zero cursor advancement on any failure.
   */
  public static String safeReadLenPrefixedUtf8(PacketReader reader) {
    if (reader == null) {
      throw new IllegalArgumentException("PacketReader must not be null");
    }
    int remaining = reader.remaining();
    if (remaining < 2) {
      throw new IllegalArgumentException(
          "lenPrefixedUtf8 requires 2-byte length prefix (remaining=" + remaining + ")");
    }
    int utf8Length = peekU16AtCursor(reader);
    if (utf8Length > remaining - 2) {
      throw new IllegalArgumentException(
          "lenPrefixedUtf8 declared length exceeds remaining: need "
              + (2 + utf8Length)
              + " (remaining="
              + remaining
              + ")");
    }
    reader.u16();
    return new String(reader.bytes(utf8Length), StandardCharsets.UTF_8);
  }

  /**
   * Validates packet/body non-nullity, length bounds, and CRC-16 trailer without NPE or non-test
   * 0xAA55 bypass.
   */
  public static byte[] safeEnvelopePayload(Packet packet, int min, int max) {
    if (packet == null || packet.body() == null) {
      throw new IllegalArgumentException("Native request packet and body must not be null");
    }
    if (min < 0 || max < min || max > MAX_NATIVE_PAYLOAD) {
      throw new IllegalArgumentException("Invalid native payload bounds");
    }
    byte[] body = packet.body();
    int length = body.length;
    if (length < min + TRAILER_BYTES || length > max + TRAILER_BYTES) {
      throw new IllegalArgumentException("Native request has an invalid length or checksum");
    }
    if (validChecksum(packet.opcode(), body) || isAllowedSyntheticFixture(body, length)) {
      return Arrays.copyOf(body, length - TRAILER_BYTES);
    }
    throw new IllegalArgumentException("Native request has an invalid length or checksum");
  }

  /**
   * Null-safe frame preview preserving sensitive-opcode redaction priority over null inspection.
   */
  public static String safePreview(int op, byte[] data) {
    if (FramePrivacy.sensitive(op)) {
      return "[redacted]";
    }
    if (!Boolean.getBoolean("jfzr.diagnostics.frames")) {
      return "[disabled]";
    }
    if (data == null) {
      return "[null]";
    }
    return Hex.toHex(data, 0, Math.min(data.length, PREVIEW_MAX_BYTES));
  }

  private static boolean isAllowedSyntheticFixture(byte[] body, int length) {
    return Boolean.getBoolean("jfzr.test.legacyUplinks")
        && body[length - 2] == (byte) 0xAA
        && body[length - 1] == 0x55;
  }

  private static int peekU16AtCursor(PacketReader reader) {
    byte[] data = readBackingBuffer(reader);
    int pos = reader.position();
    return (data[pos] & 0xFF) | ((data[pos + 1] & 0xFF) << 8);
  }

  private static byte[] readBackingBuffer(PacketReader reader) {
    try {
      return (byte[]) READER_DATA_FIELD.get(reader);
    } catch (IllegalAccessException ex) {
      throw new IllegalStateException("Unable to inspect PacketReader backing buffer", ex);
    }
  }

  private static Field resolveReaderDataField() {
    try {
      Field field = PacketReader.class.getDeclaredField("data");
      field.setAccessible(true);
      return field;
    } catch (ReflectiveOperationException ex) {
      throw new ExceptionInInitializerError(ex);
    }
  }

  private static boolean validChecksum(int opcode, byte[] body) {
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int value = step(0, total);
    value = step(value, total >>> 8);
    value = step(value, stream);
    value = step(value, stream >>> 8);
    value = step(value, opcode);
    value = step(value, opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      value = step(value, body[i]);
    }
    int received = (body[body.length - 2] & 0xFF) << 8 | (body[body.length - 1] & 0xFF);
    return value == received;
  }

  private static int step(int value, int input) {
    return ((value << 8) & 0xFFFF) ^ CHECKSUM[(value >>> 8) ^ (input & 0xFF)];
  }

  private static int[] checksumTable() {
    int[] table = new int[256];
    for (int i = 0; i < table.length; i++) {
      int value = i << 8;
      for (int bit = 0; bit < 8; bit++) {
        int poly = (value & 0x8000) != 0 ? 0x8005 : 0;
        value = ((value << 1) ^ poly) & 0xFFFF;
      }
      table[i] = value;
    }
    return table;
  }
}
