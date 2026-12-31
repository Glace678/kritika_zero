/* 【模块职责】校验好友、活动与对战请求中带终止符的宽字符串及定长小端字段。
 * 【上游入口与下游输出】P12 各领域服务传入 Packet；返回解码值，拒绝时仅设置有线协议允许的字段。
 * 【线程模型与不变量】游标只属于一个请求；每次读前验长度，完整消费后才允许改变业务状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动字段顺序前核对原始线表，运行 ZenithSocialRegression。
 */

package org.jfzr.social.community;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;
import org.jfzr.util.TextSanitizer;

public final class SocialBody {
  public static final int MAX_ID_CODE_POINTS = 64;
  public static final int MAX_ID_RAW_UNITS = 128;
  public static final int MAX_ID_UTF8_BYTES = 256;
  public static final int MAX_MEMO_CODE_POINTS = 120;
  public static final int MAX_MEMO_RAW_UNITS = 480;
  public static final int MAX_STORED_MEMO_CODE_POINTS = MAX_MEMO_CODE_POINTS * 5;

  private final PacketReader reader;

  public SocialBody(Packet packet) {
    reader = new PacketReader(packet.body());
  }

  // 仅 Java 内部调用接收已解码业务体；真实通道不接受无信封的回退格式。
  public static Packet businessPacket(Session session, Packet packet) {
    require(session != null && session.characterId() > 0, "missing selected actor");
    require(packet.body() != null, "missing application payload");
    if (session.channel() == null) {
      return packet;
    }
    require(!session.account().isBlank(), "unbound session");
    try {
      byte[] payload = NativeRequestEnvelope.payload(packet, 0, 65526);
      return new Packet(packet.opcode(), payload);
    } catch (IllegalArgumentException invalid) {
      throw new BusinessRejectionException("invalid native request envelope");
    }
  }

  public static void require(boolean valid, String reason) {
    if (!valid) {
      throw new BusinessRejectionException(reason);
    }
  }

  public void done() {
    require(reader.remaining() == 0, "extra fields");
  }

  public boolean bit() {
    require(reader.remaining() >= 1, "missing flag");
    int value = reader.u8();
    require(value <= 1, "invalid boolean");
    return value == 1;
  }

  public int u16() {
    require(reader.remaining() >= 2, "missing uint16");
    return reader.u16();
  }

  public int number() {
    require(reader.remaining() >= 4, "missing int32");
    return (int) reader.u32();
  }

  public int positive() {
    int value = number();
    require(value > 0, "expected a positive int32");
    return value;
  }

  public long oid() {
    require(reader.remaining() >= 8, "missing int64");
    long value = reader.u64();
    require(value > 0, "invalid identity");
    return value;
  }

  public String id() {
    String value = readText(MAX_ID_RAW_UNITS);
    require(!value.isBlank() && value.equals(value.strip()), "missing or padded identity");
    require(value.codePointCount(0, value.length()) <= MAX_ID_CODE_POINTS, "identity too long");
    require(TextSanitizer.utf8Length(value) <= MAX_ID_UTF8_BYTES, "identity too long");
    require(!TextSanitizer.hasDisallowedCodePoint(value), "invalid identity characters");
    return value;
  }

  public String text() {
    return readText(-1);
  }

  public String memo() {
    return sanitizeMemo(readText(MAX_MEMO_RAW_UNITS));
  }

  public static String sanitizeMemo(String raw) {
    require(raw != null, "missing memo");
    require(raw.length() <= MAX_MEMO_RAW_UNITS, "memo too long");
    require(raw.codePointCount(0, raw.length()) <= MAX_MEMO_CODE_POINTS, "memo too long");
    require(!TextSanitizer.hasDisallowedCodePoint(raw), "invalid memo characters");
    return escapeMarkup(raw);
  }

  public static String sanitizeText(
      String raw, int maxCodePoints, boolean requireNonBlank, String reason) {
    require(raw != null, reason);
    require(raw.codePointCount(0, raw.length()) <= maxCodePoints, reason);
    if (requireNonBlank) {
      require(!raw.isBlank(), reason);
    }
    require(!TextSanitizer.hasDisallowedCodePoint(raw), reason);
    return escapeMarkup(raw);
  }

  public static String escapeUnescapedMarkup(String raw) {
    if (raw == null || raw.isEmpty()) {
      return "";
    }
    if (raw.indexOf('<') < 0 && raw.indexOf('>') < 0) {
      return raw;
    }
    return escapeMarkup(raw);
  }

  static void validateStoredMemo(String value) {
    require(value != null, "missing memo");
    require(
        value.codePointCount(0, value.length()) <= MAX_STORED_MEMO_CODE_POINTS, "memo too long");
    require(!TextSanitizer.hasDisallowedCodePoint(value), "invalid memo characters");
    require(value.indexOf('<') < 0 && value.indexOf('>') < 0, "unescaped memo markup");
  }

  private String readText(int maxCodeUnits) {
    int units = u16();
    require(units > 0, "incomplete wstring");
    require(maxCodeUnits < 0 || units - 1 <= maxCodeUnits, "memo too long");
    require(reader.remaining() >= units * 2, "incomplete wstring");
    byte[] value = reader.bytes((units - 1) * 2);
    require(reader.u16() == 0, "unterminated wstring");
    try {
      String text = StandardCharsets.UTF_16LE.newDecoder().decode(ByteBuffer.wrap(value)).toString();
      require(text.indexOf(0) < 0, "embedded terminator");
      return text;
    } catch (CharacterCodingException malformed) {
      throw new BusinessRejectionException("malformed UTF-16");
    }
  }

  private static String escapeMarkup(String value) {
    return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
  }

  public static void reject(Packet packet, Map<String, Object> reply) {
    var route = P12BinaryWireCodec.route(packet.opcode());
    reply.put("Result", 1);
    if (route == null || !route.emitsReply()) {
      return;
    }
    for (var field : route.fields()) {
      if ("Result".equals(field.name())) {
        if ("bool".equals(field.type())) {
          reply.put("Result", false);
        }
        return;
      }
    }
    // 例如 0x29F0 只有胜者字段，没有错误码，不能借用默认零值冒充中立战果。
    reply.put("zenith.suppressUnresolvedReply", true);
  }
}
