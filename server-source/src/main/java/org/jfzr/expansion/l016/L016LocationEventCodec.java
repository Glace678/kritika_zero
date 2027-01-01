// 【模块职责】提供 0xD67A 上行严格解码与 0x7BCD 下行回包编码，对齐原版线格式并拦截畸形宽串。
// 【上游入口与下游输出】L016LocationEventDispatcher 调用本类解析请求与生成回包；复用 PacketWriter 与 RoleListBuilder.wstr。
// 【线程模型与不变量】全静态无状态纯函数，线程安全；拒绝嵌入 NUL、超长或截断载荷，不抛未捕获异常。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更线格式前核对 p12_s2c_catalog.tsv:L764 并复跑 L016LocationEventEngineTest。
package org.jfzr.expansion.l016;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

/** 0xD67A (LocationConditionAchieve) 与 0x7BCD (LocationConditionAchieveResult) 协议编解码器。 */
public final class L016LocationEventCodec {
  public static final int OP_LOCATION_CONDITION = 54906;
  public static final int OP_LOCATION_CONDITION_RESULT = 31693;

  public static final int RESULT_OK = 0;
  public static final int RESULT_INVALID_PAYLOAD = 1;
  public static final int RESULT_OUT_OF_SECTOR = 2;
  public static final int RESULT_CONDITION_NOT_MET = 3;
  public static final int RESULT_ALREADY_TRIGGERED = 4;
  public static final int RESULT_RATE_LIMITED = 5;

  public static final int MAX_EVENT_ID_UNITS = 128;
  public static final int MAX_NATIVE_TRAILER_BYTES = 3;
  private static final int MAX_TEXT_BODY_BYTES = 2 + (MAX_EVENT_ID_UNITS + 1) * 2;
  private static final int MAX_BODY_BYTES = MAX_TEXT_BODY_BYTES + MAX_NATIVE_TRAILER_BYTES;

  private L016LocationEventCodec() {}

  /** 0x7BCD 回包解码视图，供测试与诊断核验线格式。 */
  public record DecodedResult(int resultCode, String eventId) {}

  /**
   * 优先通过 NativeRequestEnvelope 验签并剥离 0xD67A 的 3 字节原生校验尾，
   * 对未携带 CRC16 校验尾的裸负载测试包安全回退至 {@link #decodeRequest(byte[])}。
   */
  public static String decodeRequestPacket(Packet packet) {
    if (packet == null || packet.body() == null) {
      return null;
    }
    byte[] body = packet.body();
    if (body.length >= 7) {
      try {
        byte[] stripped = NativeRequestEnvelope.payload(packet, 4, MAX_TEXT_BODY_BYTES);
        return decodeRequest(stripped);
      } catch (IllegalArgumentException ignoredNoValidEnvelope) {
        return decodeRequest(body);
      }
    }
    return decodeRequest(body);
  }

  /**
   * 严格解码 0xD67A 请求体中的 EventId。
   * 校验码元长度上界并容忍原生客户端 0..3 字节 seq/CRC16 trailer，拒绝嵌入 NUL、空串及非法 UTF-16LE 序列；失败返回 null。
   */
  public static String decodeRequest(byte[] body) {
    if (body == null || body.length < 4 || body.length > MAX_BODY_BYTES) {
      return null;
    }
    int units = (body[0] & 0xFF) | ((body[1] & 0xFF) << 8);
    if (units < 1 || units > MAX_EVENT_ID_UNITS + 1) {
      return null;
    }
    int expectedTextBytes = 2 + units * 2;
    int trailing = body.length - expectedTextBytes;
    if (trailing < 0 || trailing > MAX_NATIVE_TRAILER_BYTES) {
      return null;
    }
    String raw = decodeUtf16LeStrict(body, 2, units * 2);
    if (raw == null) {
      return null;
    }
    String stripped = stripSingleTrailingNul(raw);
    if (stripped.isBlank() || stripped.length() > MAX_EVENT_ID_UNITS) {
      return null;
    }
    if (stripped.indexOf('\0') >= 0) {
      return null;
    }
    return stripped;
  }

  /** 构造合法 0xD67A 上行请求体（UTF-16LE 长度前缀宽字符串）。 */
  public static byte[] encodeRequest(String eventId) {
    if (eventId == null || eventId.isBlank() || eventId.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("非法 EventId");
    }
    if (eventId.length() > MAX_EVENT_ID_UNITS) {
      throw new IllegalArgumentException("EventId 超出最大码元长度");
    }
    return RoleListBuilder.wstr(eventId);
  }

  /**
   * 按 p12_s2c_catalog.tsv:L764 线格式编码 0x7BCD 回包体：
   * Result|i32 (小端 4 字节) + EventId|wstring (RoleListBuilder.wstr)。
   */
  public static byte[] encodeResult(int resultCode, String eventId) {
    String safeEventId = sanitizeForReply(eventId);
    return new PacketWriter()
        .u32(Integer.toUnsignedLong(resultCode))
        .bytes(RoleListBuilder.wstr(safeEventId))
        .toByteArray();
  }

  /** 解码 0x7BCD 回包体用于双向线格式核验；载荷畸形返回 null。 */
  public static DecodedResult decodeResult(byte[] body) {
    if (body == null || body.length < 6) {
      return null;
    }
    int resultCode =
        (body[0] & 0xFF)
            | ((body[1] & 0xFF) << 8)
            | ((body[2] & 0xFF) << 16)
            | ((body[3] & 0xFF) << 24);
    Object[] wstrResult = RoleListBuilder.readWstr(body, 4);
    int consumed = (Integer) wstrResult[1];
    if (consumed <= 0 || 4 + consumed != body.length) {
      return null;
    }
    return new DecodedResult(resultCode, (String) wstrResult[0]);
  }

  private static String decodeUtf16LeStrict(byte[] body, int offset, int length) {
    try {
      var decoder =
          StandardCharsets.UTF_16LE
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT);
      return decoder.decode(ByteBuffer.wrap(body, offset, length)).toString();
    } catch (CharacterCodingException invalid) {
      return null;
    }
  }

  private static String stripSingleTrailingNul(String raw) {
    if (!raw.isEmpty() && raw.charAt(raw.length() - 1) == '\0') {
      return raw.substring(0, raw.length() - 1);
    }
    return raw;
  }

  private static String sanitizeForReply(String eventId) {
    if (eventId == null || eventId.isEmpty()) {
      return "";
    }
    String clean = eventId.replace("\0", "");
    if (clean.length() > MAX_EVENT_ID_UNITS) {
      return clean.substring(0, MAX_EVENT_ID_UNITS);
    }
    return clean;
  }
}
