// 【模块职责】提供双 Opcode 兼容（0xCF2E/0xC50F）的工单请求线层编解码与精确 i32 回包构建（0xAF0C/0x48CE）。
// 【上游入口与下游输出】L014PetitionPacketHandler 调用本类解码 C2S 请求并构建 S2C 回包；不触碰数据库或会话。
// 【线程模型与不变量】全静态无状态工具；UTF-16LE 宽字符串严格校 NUL 终止、无内嵌 \0、总长 <=16384 字节且无尾字节残留。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改字段顺序、长度上限或 Opcode 映射后必须运行 L014PetitionCodecTest。
package org.jfzr.expansion.l014;

import java.nio.charset.StandardCharsets;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.util.TextSanitizer;

/**
 * Dual-opcode wire codec for PetitionSystem::RequestSendPetition.
 *
 * <p>Supports both canonical opcodes ({@code 0xCF2E -> 0xAF0C}, per {@code opcodes.csv:1100,1302})
 * and legacy alias opcodes ({@code 0xC50F -> 0x48CE}, per {@code Phase9Wire.java:82}), encoding the
 * reply strictly as {@code Result|i32;RemainTime|i32} per {@code p12_s2c_catalog.tsv:598}.
 */
public final class L014PetitionWireCodec {
  /** 原版真值 C2S Opcode（Apple::Protocol::ToServer::PetitionSystem::RequestSendPetition）。 */
  public static final int C2S_REQUEST_SEND_PETITION = 0xCF2E;
  /** 现网兼容别名 C2S Opcode（Phase9Wire.java:82）。 */
  public static final int C2S_REQUEST_SEND_PETITION_LEGACY = 0xC50F;
  /** 原版真值 S2C Opcode（Apple::Protocol::FromServer::PetitionSystem::RequestSendPetition）。 */
  public static final int S2C_REQUEST_SEND_PETITION = 0xAF0C;
  /** 现网兼容别名 S2C Opcode（p12_s2c_catalog.tsv:598）。 */
  public static final int S2C_REQUEST_SEND_PETITION_LEGACY = 0x48CE;

  /** 标题最大 Unicode 码点数（与 L014InputSanitizer / TextSanitizer 对齐）。 */
  public static final int MAX_TITLE_CODE_POINTS = L014InputSanitizer.MAX_TITLE_CODE_POINTS;
  /** 标题最大 UTF-8 字节数（与 L014InputSanitizer / TextSanitizer 对齐）。 */
  public static final int MAX_TITLE_UTF8_BYTES = L014InputSanitizer.MAX_TITLE_UTF8_BYTES;
  /** 标题最大码元数别名（兼容旧常量引用，统一收敛为 120）。 */
  public static final int MAX_TITLE_CODE_UNITS = MAX_TITLE_CODE_POINTS;
  /** 正文最大 Unicode 码点数。 */
  public static final int MAX_CONTENT_CODE_POINTS = L014InputSanitizer.MAX_CONTENT_CODE_POINTS;
  /** 正文最大 UTF-8 字节数。 */
  public static final int MAX_CONTENT_UTF8_BYTES = L014InputSanitizer.MAX_CONTENT_UTF8_BYTES;
  /** 正文最大 UTF-16 码元数别名（不含末尾 NUL 终止符）。 */
  public static final int MAX_CONTENT_CODE_UNITS = MAX_CONTENT_CODE_POINTS;
  /** 单包净荷最大字节数。 */
  public static final int MAX_PACKET_BYTES = 16384;
  /** S2C 回包固定字节数：Result(i32) + RemainTime(i32)。 */
  public static final int REPLY_BODY_BYTES = 8;

  private L014PetitionWireCodec() {}

  /** 线层解码错误分类，供网关映射为显式 S2C 错误码。 */
  public enum DecodeError {
    UNSUPPORTED_OPCODE,
    PACKET_TOO_LARGE,
    MALFORMED_ENVELOPE,
    TRUNCATED_PAYLOAD,
    INVALID_STRING_LENGTH,
    TITLE_TOO_LONG,
    CONTENT_TOO_LONG,
    UNTERMINATED_STRING,
    EMBEDDED_NUL,
    TRAILING_BYTES
  }

  /** 带结构化错误类型的解码异常，避免路由层吞错或丢失失败原因。 */
  public static final class DecodeException extends IllegalArgumentException {
    private final DecodeError error;

    public DecodeException(DecodeError error, String message) {
      super(message);
      this.error = error;
    }

    public DecodeException(DecodeError error, String message, Throwable cause) {
      super(message, cause);
      this.error = error;
    }

    public DecodeError error() {
      return error;
    }
  }

  /** 解码后的工单提交请求。 */
  public record DecodedRequest(int requestOpcode, String title, String content, int category) {}

  /** 解码后的工单提交回包。 */
  public record DecodedReply(int replyOpcode, int resultCode, int remainSeconds) {}

  /** 判断是否为本网关支持的工单上行 Opcode（0xCF2E 或 0xC50F）。 */
  public static boolean supportsRequestOpcode(int opcode) {
    return opcode == C2S_REQUEST_SEND_PETITION || opcode == C2S_REQUEST_SEND_PETITION_LEGACY;
  }

  /** 判断是否为本网关支持的工单下行 Opcode（0xAF0C 或 0x48CE）。 */
  public static boolean supportsReplyOpcode(int opcode) {
    return opcode == S2C_REQUEST_SEND_PETITION || opcode == S2C_REQUEST_SEND_PETITION_LEGACY;
  }

  /** 根据请求 Opcode 返回对应的下行回包 Opcode：0xCF2E -> 0xAF0C，0xC50F -> 0x48CE。 */
  public static int replyOpcodeFor(int requestOpcode) {
    if (requestOpcode == C2S_REQUEST_SEND_PETITION) {
      return S2C_REQUEST_SEND_PETITION;
    }
    if (requestOpcode == C2S_REQUEST_SEND_PETITION_LEGACY) {
      return S2C_REQUEST_SEND_PETITION_LEGACY;
    }
    throw new DecodeException(
        DecodeError.UNSUPPORTED_OPCODE,
        "Unsupported petition request opcode: 0x" + Integer.toHexString(requestOpcode));
  }

  /** 解码带原生应用层校验尾的 Packet（与 Phase9Wire.decode 一致）。 */
  public static DecodedRequest decodePacket(Packet packet) {
    if (packet == null) {
      throw new DecodeException(DecodeError.MALFORMED_ENVELOPE, "Packet must not be null");
    }
    int opcode = packet.opcode();
    if (!supportsRequestOpcode(opcode)) {
      throw new DecodeException(
          DecodeError.UNSUPPORTED_OPCODE,
          "Unsupported petition request opcode: 0x" + Integer.toHexString(opcode));
    }
    if (packet.bodyLength() > MAX_PACKET_BYTES + 3) {
      throw new DecodeException(
          DecodeError.PACKET_TOO_LARGE,
          "Petition packet exceeds max bytes: " + packet.bodyLength());
    }
    byte[] payload;
    try {
      payload = NativeRequestEnvelope.payload(packet, 0, MAX_PACKET_BYTES);
    } catch (IllegalArgumentException ex) {
      throw new DecodeException(DecodeError.MALFORMED_ENVELOPE, ex.getMessage(), ex);
    }
    return decodePayload(opcode, payload);
  }

  /** 解码已剥离原生校验尾的净荷字节（布局：WideString title, WideString content, i32 category）。 */
  public static DecodedRequest decodePayload(int requestOpcode, byte[] payload) {
    if (!supportsRequestOpcode(requestOpcode)) {
      throw new DecodeException(
          DecodeError.UNSUPPORTED_OPCODE,
          "Unsupported petition request opcode: 0x" + Integer.toHexString(requestOpcode));
    }
    if (payload == null) {
      throw new DecodeException(DecodeError.TRUNCATED_PAYLOAD, "Petition payload is null");
    }
    if (payload.length > MAX_PACKET_BYTES) {
      throw new DecodeException(
          DecodeError.PACKET_TOO_LARGE,
          "Petition payload exceeds max bytes: " + payload.length);
    }

    PacketReader reader = new PacketReader(payload);
    String title =
        readWideString(
            reader,
            MAX_TITLE_CODE_POINTS,
            MAX_TITLE_UTF8_BYTES,
            DecodeError.TITLE_TOO_LONG,
            "title");
    String content =
        readWideString(
            reader,
            MAX_CONTENT_CODE_POINTS,
            MAX_CONTENT_UTF8_BYTES,
            DecodeError.CONTENT_TOO_LONG,
            "content");
    if (reader.remaining() < 4) {
      throw new DecodeException(
          DecodeError.TRUNCATED_PAYLOAD, "Missing 4-byte petition category field");
    }
    int category = (int) reader.u32();
    if (reader.remaining() != 0) {
      throw new DecodeException(
          DecodeError.TRAILING_BYTES,
          "Trailing bytes after petition payload: " + reader.remaining());
    }
    return new DecodedRequest(requestOpcode, title, content, category);
  }

  /** 编码工单请求净荷（不含原生 3 字节校验尾），供单测与上行构造复用。 */
  public static byte[] encodeRequestPayload(String title, String content, int category) {
    PacketWriter writer = new PacketWriter();
    writeWideString(writer, title);
    writeWideString(writer, content);
    writer.u32(Integer.toUnsignedLong(category));
    return writer.toByteArray();
  }

  /**
   * 构造工单 S2C 回包。
   *
   * <p>严格按 {@code p12_s2c_catalog.tsv:598} 的 {@code Result|i32;RemainTime|i32} 写入小端 u32，
   * {@code remainSeconds} 钳制为非负值，彻底杜绝 {@code f32} 比特错位。
   */
  public static Packet encodeReply(int requestOpcode, int resultCode, int remainSeconds) {
    int replyOpcode = replyOpcodeFor(requestOpcode);
    int clampedRemain = Math.max(0, remainSeconds);
    PacketWriter writer = new PacketWriter();
    writer.u32(Integer.toUnsignedLong(resultCode));
    writer.u32(Integer.toUnsignedLong(clampedRemain));
    return new Packet(replyOpcode, writer.toByteArray());
  }

  /** 解码工单 S2C 回包，校验 Opcode 与固定 8 字节长度。 */
  public static DecodedReply decodeReply(Packet replyPacket) {
    if (replyPacket == null || !supportsReplyOpcode(replyPacket.opcode())) {
      throw new DecodeException(
          DecodeError.UNSUPPORTED_OPCODE, "Unsupported or null petition reply packet");
    }
    byte[] body = replyPacket.body();
    if (body == null || body.length != REPLY_BODY_BYTES) {
      throw new DecodeException(
          DecodeError.TRUNCATED_PAYLOAD,
          "Expected 8-byte petition reply body, got " + (body == null ? 0 : body.length));
    }
    PacketReader reader = new PacketReader(body);
    int resultCode = (int) reader.u32();
    int remainSeconds = (int) reader.u32();
    return new DecodedReply(replyPacket.opcode(), resultCode, remainSeconds);
  }

  /**
   * 计算剩余冷却秒数并防止时钟回拨出现负值或溢出。
   *
   * <p>当 {@code lastCreatedEpochSeconds <= 0} 时视为无历史记录返回 0；否则按
   * {@code Math.max(0, cooldownSeconds - Math.max(0, nowEpochSeconds - lastCreatedEpochSeconds))}
   * 钳制并限制在 {@link Integer#MAX_VALUE} 内。
   */
  public static int computeRemainingCooldownSeconds(
      long cooldownSeconds, long nowEpochSeconds, long lastCreatedEpochSeconds) {
    if (cooldownSeconds <= 0L || lastCreatedEpochSeconds <= 0L) {
      return 0;
    }
    long elapsed = Math.max(0L, nowEpochSeconds - lastCreatedEpochSeconds);
    long remain = Math.max(0L, cooldownSeconds - elapsed);
    return (int) Math.min(remain, Integer.MAX_VALUE);
  }

  private static String readWideString(
      PacketReader reader,
      int maxCodePoints,
      int maxUtf8Bytes,
      DecodeError tooLongError,
      String fieldName) {
    if (reader.remaining() < 2) {
      throw new DecodeException(
          DecodeError.TRUNCATED_PAYLOAD, "Missing UTF-16LE length prefix for " + fieldName);
    }
    int codeUnitsWithNul = reader.u16();
    if (codeUnitsWithNul < 1) {
      throw new DecodeException(
          DecodeError.INVALID_STRING_LENGTH,
          "Invalid UTF-16LE length 0 for " + fieldName + " (NUL terminator required)");
    }
    int maxWireCodeUnits = maxCodePoints * 2;
    if (codeUnitsWithNul > maxWireCodeUnits + 1) {
      throw new DecodeException(
          tooLongError,
          fieldName + " exceeds max " + maxCodePoints + " code points: " + (codeUnitsWithNul - 1));
    }
    int byteLen = codeUnitsWithNul * 2;
    if (byteLen > reader.remaining()) {
      throw new DecodeException(
          DecodeError.TRUNCATED_PAYLOAD,
          "Truncated UTF-16LE stream for " + fieldName + ": need " + byteLen + " bytes");
    }
    byte[] raw = reader.bytes(byteLen);
    if (raw[byteLen - 2] != 0 || raw[byteLen - 1] != 0) {
      throw new DecodeException(
          DecodeError.UNTERMINATED_STRING, "Missing UTF-16LE NUL terminator for " + fieldName);
    }
    String text = new String(raw, 0, byteLen - 2, StandardCharsets.UTF_16LE);
    if (text.indexOf('\0') >= 0) {
      throw new DecodeException(
          DecodeError.EMBEDDED_NUL, "Embedded NUL character in " + fieldName);
    }
    int codePoints = text.codePointCount(0, text.length());
    if (codePoints > maxCodePoints) {
      throw new DecodeException(
          tooLongError, fieldName + " exceeds max " + maxCodePoints + " code points: " + codePoints);
    }
    int utf8Bytes = TextSanitizer.utf8Length(text);
    if (utf8Bytes > maxUtf8Bytes) {
      throw new DecodeException(
          tooLongError, fieldName + " exceeds max " + maxUtf8Bytes + " UTF-8 bytes: " + utf8Bytes);
    }
    return text;
  }

  private static void writeWideString(PacketWriter writer, String text) {
    String safe = text == null ? "" : text;
    byte[] utf16 = safe.getBytes(StandardCharsets.UTF_16LE);
    int codeUnitsWithNul = safe.length() + 1;
    writer.u16(codeUnitsWithNul);
    writer.bytes(utf16);
    writer.u16(0);
  }
}
