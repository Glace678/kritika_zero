// 【模块职责】编解码 L003 转职券 C2S 请求与 S2C 4 字节小端结果，执行版本化字段与长度边界强校验。
// 【上游入口与下游输出】L003ClassChangeEndpoint 调用本类解析 0x259A/0xA970 并编码 0x2724/0x3768 回包。
// 【线程模型与不变量】无状态纯函数工具类；未核实客户端 serialize_va=0x017DF010 C2S 布局前按显式版本校验，失败即拒单。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更字段或上限后必须复跑 L003ProtocolCodecTest 并核对 0x259A/0xA970 双链路。

package org.jfzr.expansion.l003;

import java.nio.charset.StandardCharsets;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

/**
 * Dual-opcode wire codec for {@code RequestUseClassChangeItem} / {@code UseClassChangeItemResult}.
 *
 * <p>Empirical evidence sources:
 * <ul>
 *   <li>{@code server-source/src/main/resources/opcodes.csv} (lines 260, 266):
 *       formula hash16(md5(fullname)) maps C2S {@code 0x259A} (9626) to S2C {@code 0x2724} (10020).
 *   <li>{@code server-source/src/main/resources/p12_wire_schemas.tsv} (line 209) and
 *       {@code p12_s2c_catalog.tsv} (line 464): client binary maps C2S {@code 0xA970} (43376)
 *       to S2C {@code 0x3768} (14184), {@code serialize_va=0x017DF010}, S2C schema
 *       {@code Result|i32|0|0} (exact 4-byte little-endian signed int32).
 *   <li>{@code ConsumableUseCodec.java} (lines 25-37) and {@code RoleTextFields.java} (lines 18-41):
 *       empirical Kritika Zero inventory item-use header ({@code u32 tabIndex + u16 slotIndex}) and
 *       UTF-16LE {@code wstring} ({@code u16 codeUnits + UTF-16LE + NUL}).
 *   <li><strong>Unverified C2S field-order guard</strong>: {@code p12_wire_schemas.tsv} does not
 *       contain C2S field definitions. Until {@code serialize_va=0x017DF010} / C2S serializer
 *       disassembly or live capture verifies exact C2S order, callers select an explicit
 *       {@link WireSchemaVersion}; mismatched layouts fail closed with non-zero error codes.
 * </ul>
 */
public final class L003ClassChangeCodec {
  public static final int OP_C2S_FORMULA = 0x259A;
  public static final int OP_S2C_FORMULA = 0x2724;
  public static final int OP_C2S_BINARY = 0xA970;
  public static final int OP_S2C_BINARY = 0x3768;

  public static final int RESULT_OK = 0;
  public static final int ERR_UNSUPPORTED_OPCODE = 1;
  public static final int ERR_MALFORMED_PAYLOAD = 2;
  public static final int ERR_INVALID_UTF16_STRING = 3;
  public static final int ERR_INVALID_SLOT_OR_UID = 4;
  public static final int ERR_INVALID_TARGET_CLASS = 5;
  public static final int ERR_INVALID_SESSION = 6;
  public static final int ERR_SERVICE_UNAVAILABLE = 7;
  public static final int ERR_BUSINESS_REJECTED = 8;
  public static final int ERR_INTERNAL_ERROR = 9;
  public static final int ERR_UNCOMMITTED_TRANSACTION = 10;

  public static final int S2C_RESULT_BYTES = 4;
  public static final int MAX_C2S_PAYLOAD_BYTES = 256;
  public static final int MAX_INVENTORY_TAB = 15;
  public static final int MAX_INVENTORY_SLOT = 511;
  public static final int MIN_CLASS_ID_LENGTH = 2;
  public static final int MAX_CLASS_ID_LENGTH = 64;
  private static final int NATIVE_TRAILER_BYTES = 3;
  private static final int V1_HEADER_BYTES = 6;
  private static final int V2_HEADER_BYTES = 8;

  private L003ClassChangeCodec() {}

  /** Explicit versioned C2S wire layouts; never silently guessed across versions. */
  public enum WireSchemaVersion {
    /** Empirical Kritika Zero item-use layout: u32 tabIndex + u16 slotIndex + wstring targetClassId. */
    V1_TAB_SLOT_TARGET_CLASS,
    /** Alternative UID-addressed layout: u64 itemInstanceUid + wstring targetClassId. */
    V2_ITEM_UID_TARGET_CLASS
  }

  public record DecodedRequest(
      int requestOpcode,
      int replyOpcode,
      WireSchemaVersion schemaVersion,
      int tabIndex,
      int slotIndex,
      long itemInstanceUid,
      String targetClassId,
      boolean nativeTrailerVerified) {}

  public record DecodeResult(DecodedRequest request, int errorCode, String errorReason) {
    public boolean isValid() {
      return request != null && errorCode == RESULT_OK;
    }

    public static DecodeResult ok(DecodedRequest request) {
      return new DecodeResult(request, RESULT_OK, "");
    }

    public static DecodeResult reject(int nonZeroCode, String reason) {
      int safeCode = nonZeroCode == RESULT_OK ? ERR_MALFORMED_PAYLOAD : nonZeroCode;
      return new DecodeResult(null, safeCode, reason == null ? "invalid request" : reason);
    }
  }

  public static boolean isSupportedRequestOpcode(int opcode) {
    return opcode == OP_C2S_FORMULA || opcode == OP_C2S_BINARY;
  }

  public static boolean isSupportedReplyOpcode(int opcode) {
    return opcode == OP_S2C_FORMULA || opcode == OP_S2C_BINARY;
  }

  public static int replyOpcodeFor(int requestOpcode) {
    if (requestOpcode == OP_C2S_FORMULA) {
      return OP_S2C_FORMULA;
    }
    if (requestOpcode == OP_C2S_BINARY) {
      return OP_S2C_BINARY;
    }
    throw new IllegalArgumentException(
        "Unsupported class change request opcode: 0x" + Integer.toHexString(requestOpcode));
  }

  public static DecodeResult decodeC2s(Packet packet) {
    return decodeC2s(packet, WireSchemaVersion.V1_TAB_SLOT_TARGET_CLASS);
  }

  public static DecodeResult decodeC2s(Packet packet, WireSchemaVersion version) {
    if (version == null) {
      return DecodeResult.reject(ERR_MALFORMED_PAYLOAD, "Missing schema version");
    }
    if (packet == null || !isSupportedRequestOpcode(packet.opcode())) {
      return DecodeResult.reject(ERR_UNSUPPORTED_OPCODE, "Unsupported request opcode");
    }
    byte[] body = packet.body();
    if (body == null || body.length == 0) {
      return DecodeResult.reject(ERR_MALFORMED_PAYLOAD, "Empty C2S payload");
    }
    if (body.length > MAX_C2S_PAYLOAD_BYTES) {
      return DecodeResult.reject(ERR_MALFORMED_PAYLOAD, "C2S payload exceeds maximum length");
    }
    int replyOpcode = replyOpcodeFor(packet.opcode());
    if (version == WireSchemaVersion.V1_TAB_SLOT_TARGET_CLASS) {
      return decodeV1TabSlot(packet, body, replyOpcode);
    }
    return decodeV2ItemUid(packet, body, replyOpcode);
  }

  public static DecodedRequest decodeC2sOrThrow(Packet packet, WireSchemaVersion version) {
    DecodeResult result = decodeC2s(packet, version);
    if (!result.isValid()) {
      throw new IllegalArgumentException(
          "C2S decode failed [code=" + result.errorCode() + "]: " + result.errorReason());
    }
    return result.request();
  }

  private static DecodeResult decodeV1TabSlot(Packet packet, byte[] body, int replyOpcode) {
    if (body.length < V1_HEADER_BYTES + 2) {
      return DecodeResult.reject(ERR_MALFORMED_PAYLOAD, "Truncated V1 header");
    }
    PacketReader reader = new PacketReader(body);
    long rawTab = reader.u32();
    int slotIndex = reader.u16();
    if (rawTab > MAX_INVENTORY_TAB || slotIndex > MAX_INVENTORY_SLOT) {
      return DecodeResult.reject(ERR_INVALID_SLOT_OR_UID, "Tab or slot index out of bounds");
    }
    return finishDecode(
        packet, reader, replyOpcode, WireSchemaVersion.V1_TAB_SLOT_TARGET_CLASS, (int) rawTab,
        slotIndex, -1L);
  }

  private static DecodeResult decodeV2ItemUid(Packet packet, byte[] body, int replyOpcode) {
    if (body.length < V2_HEADER_BYTES + 2) {
      return DecodeResult.reject(ERR_MALFORMED_PAYLOAD, "Truncated V2 header");
    }
    PacketReader reader = new PacketReader(body);
    long itemUid = reader.u64();
    if (itemUid <= 0L) {
      return DecodeResult.reject(ERR_INVALID_SLOT_OR_UID, "Item instance UID must be positive");
    }
    return finishDecode(
        packet, reader, replyOpcode, WireSchemaVersion.V2_ITEM_UID_TARGET_CLASS, -1, -1, itemUid);
  }

  private static DecodeResult finishDecode(
      Packet packet,
      PacketReader reader,
      int replyOpcode,
      WireSchemaVersion version,
      int tabIndex,
      int slotIndex,
      long itemUid) {
    StringRead text = readStrictWString(reader);
    if (text.errorCode() != RESULT_OK) {
      return DecodeResult.reject(text.errorCode(), text.errorReason());
    }
    int consumedBytes = reader.position();
    int remaining = reader.remaining();
    if (remaining == 0) {
      return DecodeResult.ok(
          new DecodedRequest(
              packet.opcode(), replyOpcode, version, tabIndex, slotIndex, itemUid,
              text.value(), false));
    }
    if (remaining == NATIVE_TRAILER_BYTES && verifyNativeTrailer(packet, consumedBytes)) {
      return DecodeResult.ok(
          new DecodedRequest(
              packet.opcode(), replyOpcode, version, tabIndex, slotIndex, itemUid,
              text.value(), true));
    }
    return DecodeResult.reject(ERR_MALFORMED_PAYLOAD, "Unexpected trailing bytes or invalid CRC");
  }

  private static boolean verifyNativeTrailer(Packet packet, int payloadLength) {
    try {
      byte[] verified = NativeRequestEnvelope.payload(packet, payloadLength, payloadLength);
      return verified.length == payloadLength;
    } catch (IllegalArgumentException invalidTrailer) {
      return false;
    }
  }

  private record StringRead(String value, int errorCode, String errorReason) {}

  private static StringRead readStrictWString(PacketReader reader) {
    if (reader.remaining() < 2) {
      return new StringRead(null, ERR_MALFORMED_PAYLOAD, "Missing wstring length prefix");
    }
    int codeUnits = reader.u16();
    int maxCodeUnits = MAX_CLASS_ID_LENGTH + 1;
    if (codeUnits < MIN_CLASS_ID_LENGTH + 1 || codeUnits > maxCodeUnits) {
      return new StringRead(null, ERR_INVALID_UTF16_STRING, "Invalid wstring code unit count");
    }
    int byteLen = codeUnits * 2;
    if (reader.remaining() < byteLen) {
      return new StringRead(null, ERR_MALFORMED_PAYLOAD, "Truncated wstring UTF-16LE bytes");
    }
    byte[] raw = reader.bytes(byteLen);
    return validateUtf16ClassId(raw, codeUnits);
  }

  private static StringRead validateUtf16ClassId(byte[] raw, int codeUnits) {
    int lastOffset = (codeUnits - 1) * 2;
    if (raw[lastOffset] != 0 || raw[lastOffset + 1] != 0) {
      return new StringRead(null, ERR_INVALID_UTF16_STRING, "Missing UTF-16LE NUL terminator");
    }
    for (int i = 0; i < codeUnits - 1; i++) {
      int lo = raw[i * 2] & 0xFF;
      int hi = raw[i * 2 + 1] & 0xFF;
      char ch = (char) (lo | (hi << 8));
      if (ch == 0 || Character.isSurrogate(ch)) {
        return new StringRead(null, ERR_INVALID_UTF16_STRING, "Illegal NUL or surrogate in UTF-16");
      }
      if (!isAllowedClassIdChar(ch)) {
        return new StringRead(null, ERR_INVALID_TARGET_CLASS, "Illegal target class character");
      }
    }
    String decoded = new String(raw, 0, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
    return new StringRead(decoded, RESULT_OK, "");
  }

  private static boolean isAllowedClassIdChar(char ch) {
    boolean upper = ch >= 'A' && ch <= 'Z';
    boolean lower = ch >= 'a' && ch <= 'z';
    boolean digit = ch >= '0' && ch <= '9';
    return upper || lower || digit || ch == '_';
  }

  /** Encodes S2C {@code UseClassChangeItemResult} as an exact 4-byte little-endian int32. */
  public static Packet encodeResult(int replyOpcode, int resultCode) {
    if (!isSupportedReplyOpcode(replyOpcode)) {
      throw new IllegalArgumentException(
          "Unsupported class change reply opcode: 0x" + Integer.toHexString(replyOpcode));
    }
    byte[] body = new PacketWriter().u32(Integer.toUnsignedLong(resultCode)).toByteArray();
    return new Packet(replyOpcode, body);
  }

  public static Packet encodeResultForRequest(int requestOpcode, int resultCode) {
    return encodeResult(replyOpcodeFor(requestOpcode), resultCode);
  }

  public static int decodeResult(Packet packet) {
    if (packet == null || !isSupportedReplyOpcode(packet.opcode())) {
      throw new IllegalArgumentException("Unsupported S2C result opcode");
    }
    byte[] body = packet.body();
    if (body == null || body.length != S2C_RESULT_BYTES) {
      throw new IllegalArgumentException("UseClassChangeItemResult must be exactly 4 bytes");
    }
    return (int) new PacketReader(body).u32();
  }

  public static Packet encodeC2sV1(int requestOpcode, int tabIndex, int slotIndex, String targetClassId) {
    validateEncodeCommon(requestOpcode, targetClassId);
    if (tabIndex < 0 || tabIndex > MAX_INVENTORY_TAB || slotIndex < 0 || slotIndex > MAX_INVENTORY_SLOT) {
      throw new IllegalArgumentException("Invalid tabIndex or slotIndex");
    }
    byte[] body =
        new PacketWriter()
            .u32(Integer.toUnsignedLong(tabIndex))
            .u16(slotIndex)
            .bytes(RoleListBuilder.wstr(targetClassId))
            .toByteArray();
    return new Packet(requestOpcode, body);
  }

  public static Packet encodeC2sV2(int requestOpcode, long itemInstanceUid, String targetClassId) {
    validateEncodeCommon(requestOpcode, targetClassId);
    if (itemInstanceUid <= 0L) {
      throw new IllegalArgumentException("itemInstanceUid must be positive");
    }
    byte[] body =
        new PacketWriter()
            .u64(itemInstanceUid)
            .bytes(RoleListBuilder.wstr(targetClassId))
            .toByteArray();
    return new Packet(requestOpcode, body);
  }

  private static void validateEncodeCommon(int requestOpcode, String targetClassId) {
    if (!isSupportedRequestOpcode(requestOpcode)) {
      throw new IllegalArgumentException("Unsupported C2S request opcode");
    }
    if (targetClassId == null
        || targetClassId.length() < MIN_CLASS_ID_LENGTH
        || targetClassId.length() > MAX_CLASS_ID_LENGTH) {
      throw new IllegalArgumentException("Invalid targetClassId length");
    }
  }
}
