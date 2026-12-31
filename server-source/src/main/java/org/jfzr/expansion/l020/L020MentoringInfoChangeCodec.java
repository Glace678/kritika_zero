/* 【模块职责】逐字节编解码 0xEBEA MentoringInfoChange 并集中维护 L020 社交师徒推帧操作码常量。
 * 【上游入口与下游输出】L020FriendMentorPushModule 调入，输出与 p12_s2c_catalog.tsv 对齐的 Packet 与字节负载。
 * 【线程模型与不变量】无状态纯函数；Type 为 4 字节小端 i32，Value 为含 NUL 终止符的 UTF-16LE wstring。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动字节布局后运行 L020FriendPrivacyAndStormTest 核对逐字节对齐。
 */

package org.jfzr.expansion.l020;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

public final class L020MentoringInfoChangeCodec {
  public static final int OP_S2C_CHANGE_FRIEND_INFO = 0x11B4; // 4532
  public static final int OP_S2C_UPDATE_BEST_FRIEND_GIFT_COUNT = 0x18E8; // 6376
  public static final int OP_S2C_BEST_FRIEND_LIST = 0x5538; // 21816
  public static final int OP_S2C_CHANGE_FRIEND_APPLY_INFO = 0x6F0E; // 28430
  public static final int OP_S2C_INIT_FRIEND = 0x9E66; // 40550
  public static final int OP_S2C_MENTORING_INFO_CHANGE = 0xEBEA; // 60394
  public static final int OP_S2C_UPDATE_BEST_FRIEND_ONLINE = 0xFE6F; // 65135

  private static final int MAX_VALUE_CHARS = 4096;

  private L020MentoringInfoChangeCodec() {}

  public record MentoringInfoChangeFrame(int type, String value) {
    public MentoringInfoChangeFrame {
      value = value == null ? "" : value;
    }
  }

  public static byte[] encodePayload(int type, String value) {
    String normalized = value == null ? "" : value;
    if (normalized.length() > MAX_VALUE_CHARS) {
      throw new IllegalArgumentException("MentoringInfoChange Value exceeds limit: " + normalized.length());
    }
    if (normalized.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("MentoringInfoChange Value must not contain embedded NUL");
    }
    PacketWriter writer = new PacketWriter();
    writer.u32(type);
    writer.bytes(RoleListBuilder.wstr(normalized));
    return writer.toByteArray();
  }

  public static byte[] encodePayload(Map<String, Object> fields) {
    int type = extractType(fields);
    String value = extractValue(fields);
    return encodePayload(type, value);
  }

  public static Packet encodePacket(int type, String value) {
    return new Packet(OP_S2C_MENTORING_INFO_CHANGE, encodePayload(type, value));
  }

  public static MentoringInfoChangeFrame decodePayload(byte[] payload) {
    if (payload == null || payload.length < 8) {
      throw new IllegalArgumentException("MentoringInfoChange payload too short");
    }
    PacketReader reader = new PacketReader(payload);
    int type = (int) reader.u32();
    int charCount = reader.u16();
    if (charCount <= 0 || charCount > MAX_VALUE_CHARS + 1) {
      throw new IllegalArgumentException("Invalid MentoringInfoChange wstring charCount: " + charCount);
    }
    int byteLength = charCount * 2;
    if (reader.remaining() != byteLength) {
      throw new IllegalArgumentException("Unexpected MentoringInfoChange trailing bytes: " + reader.remaining());
    }
    byte[] raw = reader.bytes(byteLength);
    if (raw[byteLength - 2] != 0 || raw[byteLength - 1] != 0) {
      throw new IllegalArgumentException("MentoringInfoChange wstring missing NUL terminator");
    }
    String value = new String(raw, 0, byteLength - 2, StandardCharsets.UTF_16LE);
    if (value.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("MentoringInfoChange Value contains embedded NUL");
    }
    return new MentoringInfoChangeFrame(type, value);
  }

  private static int extractType(Map<String, Object> fields) {
    if (fields == null) {
      return 0;
    }
    Object raw = fields.get("Type");
    if (raw instanceof Number number) {
      return number.intValue();
    }
    if (raw instanceof String text && !text.isBlank()) {
      try {
        return Integer.parseInt(text.trim());
      } catch (NumberFormatException ex) {
        throw new IllegalArgumentException("Invalid MentoringInfoChange Type: " + text, ex);
      }
    }
    return 0;
  }

  private static String extractValue(Map<String, Object> fields) {
    if (fields == null) {
      return "";
    }
    Object raw = fields.get("Value");
    return raw == null ? "" : raw.toString();
  }
}
