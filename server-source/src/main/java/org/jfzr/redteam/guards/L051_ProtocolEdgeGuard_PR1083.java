/* 【模块职责】统一封堵协议读写截断、游标污染、信封空指针与帧预览空指针边界缺陷。
 * 【上游入口与下游输出】供 PacketWriter、PacketReader、NativeRequestEnvelope、FramePrivacy 及红队单测调用。
 * 【线程模型与不变量】纯静态无共享可变状态；越界或空输入必须抛出 IllegalArgumentException 且不污染读写游标。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动任意封装后运行 CryptoFrameFuzzTest_PR1083 与 PacketReaderBoundsRegression。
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
 * L051 协议边界独占防护胶囊：在不修改存量类的前提下提供安全读写、信封校验与诊断预览封装。
 */
public final class L051_ProtocolEdgeGuard_PR1083 {
  public static final int MAX_U16_UTF8_BYTES = 65535;
  public static final int MAX_NATIVE_PAYLOAD = 65526;
  private static final int TRAILER_BYTES = 3;
  private static final int PREVIEW_MAX_BYTES = 96;
  private static final String PROP_LEGACY_UPLINKS = "jfzr.test.legacyUplinks";
  private static final String PROP_DIAGNOSTICS_FRAMES = "jfzr.diagnostics.frames";
  private static final int[] CHECKSUM_TABLE = buildChecksumTable();
  private static final Field PACKET_READER_DATA_FIELD = resolvePacketReaderDataField();

  private L051_ProtocolEdgeGuard_PR1083() {}

  /**
   * 写入带 u16 字节长度前缀的 UTF-8 字符串，按实际 UTF-8 字节数校验不超过 65535，杜绝静默截断。
   */
  public static PacketWriter safeLenPrefixedUtf8(PacketWriter writer, String text) {
    if (writer == null) {
      throw new IllegalArgumentException("writer must not be null");
    }
    byte[] payload = text == null ? new byte[0] : text.getBytes(StandardCharsets.UTF_8);
    if (payload.length > MAX_U16_UTF8_BYTES) {
      throw new IllegalArgumentException(
          "UTF-8 payload length exceeds u16 max (65535): " + payload.length);
    }
    writer.u16(payload.length);
    return writer.bytes(payload);
  }

  /**
   * 安全读取带 u16 字节长度前缀的 UTF-8 字符串：先无副作用探测 2 字节长度并校验剩余字节，失败时零推进游标。
   */
  public static String safeReadLenPrefixedUtf8(PacketReader reader) {
    if (reader == null) {
      throw new IllegalArgumentException("reader must not be null");
    }
    int remaining = reader.remaining();
    if (remaining < 2) {
      throw new IllegalArgumentException(
          "lenPrefixedUtf8 requires 2-byte length prefix (remaining=" + remaining + ")");
    }
    byte[] raw = peekRawBytes(reader);
    int pos = reader.position();
    int utf8Length = (raw[pos] & 0xFF) | ((raw[pos + 1] & 0xFF) << 8);
    if (utf8Length > remaining - 2) {
      throw new IllegalArgumentException(
          "lenPrefixedUtf8 declared length exceeds remaining: "
              + utf8Length
              + " (remainingPayload="
              + (remaining - 2)
              + ")");
    }
    int actualLength = reader.u16();
    return new String(reader.bytes(actualLength), StandardCharsets.UTF_8);
  }

  /**
   * 安全提取原生上行信封负载：判空 packet 与 body 抛 IllegalArgumentException，并在非测试态拒绝 0xAA55 旁路。
   */
  public static byte[] safeEnvelopePayload(Packet packet, int min, int max) {
    if (min < 0 || max < min || max > MAX_NATIVE_PAYLOAD) {
      throw new IllegalArgumentException("Invalid native payload bounds");
    }
    if (packet == null) {
      throw new IllegalArgumentException("packet must not be null");
    }
    byte[] body = packet.body();
    if (body == null) {
      throw new IllegalArgumentException("packet body must not be null");
    }
    int length = body.length;
    if (length < min + TRAILER_BYTES || length > max + TRAILER_BYTES) {
      throw new IllegalArgumentException("Native request has an invalid length or checksum");
    }
    if (validChecksum(packet.opcode(), body) || isAllowedSyntheticFixture(body)) {
      return Arrays.copyOf(body, length - TRAILER_BYTES);
    }
    throw new IllegalArgumentException("Native request has an invalid length or checksum");
  }

  /**
   * 安全生成协议帧诊断预览：受敏 Opcode 优先返回 "[redacted]"，诊断开启且 data 为 null 时返回 "[null]"。
   */
  public static String safePreview(int op, byte[] data) {
    if (FramePrivacy.sensitive(op)) {
      return "[redacted]";
    }
    if (!Boolean.getBoolean(PROP_DIAGNOSTICS_FRAMES)) {
      return "[disabled]";
    }
    if (data == null) {
      return "[null]";
    }
    return Hex.toHex(data, 0, Math.min(data.length, PREVIEW_MAX_BYTES));
  }

  private static boolean isAllowedSyntheticFixture(byte[] body) {
    if (!Boolean.getBoolean(PROP_LEGACY_UPLINKS)) {
      return false;
    }
    int length = body.length;
    return body[length - 2] == (byte) 0xAA && body[length - 1] == 0x55;
  }

  private static boolean validChecksum(int opcode, byte[] body) {
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int value =
        step(
            step(step(step(step(step(0, total), total >>> 8), stream), stream >>> 8), opcode),
            opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      value = step(value, body[i]);
    }
    int received = ((body[body.length - 2] & 0xFF) << 8) | (body[body.length - 1] & 0xFF);
    return value == received;
  }

  private static int step(int value, int input) {
    return ((value << 8) & 0xFFFF) ^ CHECKSUM_TABLE[(value >>> 8) ^ (input & 0xFF)];
  }

  private static int[] buildChecksumTable() {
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

  private static Field resolvePacketReaderDataField() {
    try {
      Field field = PacketReader.class.getDeclaredField("data");
      field.setAccessible(true);
      return field;
    } catch (ReflectiveOperationException ex) {
      throw new ExceptionInInitializerError(ex);
    }
  }

  private static byte[] peekRawBytes(PacketReader reader) {
    try {
      return (byte[]) PACKET_READER_DATA_FIELD.get(reader);
    } catch (IllegalAccessException ex) {
      throw new IllegalStateException("Failed to inspect PacketReader buffer", ex);
    }
  }
}
