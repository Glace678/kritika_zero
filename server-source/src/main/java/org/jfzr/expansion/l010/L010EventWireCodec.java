/* 【模块职责】提供周期活动领奖 0x40B8/0x566E 双号兼容解码与 0x2DA1 失败列表推送编解码。
 * 【上游入口与下游输出】L010PeriodEventRewardService 调用解码 C2S 载荷，并构造对齐 p12_s2c_catalog 的 0x2DA1 推包。
 * 【线程模型与不变量】纯无状态静态编解码器；严格限制 EventIds 数组上限为 64 项并拒绝未消费尾字节。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整标签或边界后运行 L010PeriodEventRewardTest 验证双号与 0x2DA1 往返。
 */

package org.jfzr.expansion.l010;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

/** Wire codec for dual-opcode period event reward requests (0x40B8 / 0x566E) and 0x2DA1 push. */
public final class L010EventWireCodec {
  public static final int OP_REQUEST_PERIOD_EVENTS_REWARD = 0x40B8;
  public static final int OP_REQUEST_PERIOD_EVENTS_REWARD_LEGACY = 0x566E;
  public static final int OP_SEND_EVENTS_REWARD_FAILED = 0x2DA1;
  public static final int EVENT_IDS_FIELD_TAG = 34494;
  public static final int ARRAY_TYPE_TAG = P12BinaryWireCodec.ARRAY_TYPE_TAG;
  public static final int MAX_EVENT_IDS = 64;
  private static final int MAX_KEY_LENGTH = 160;
  private static final DecodedRewardRequest INVALID_REQUEST =
      new DecodedRewardRequest(List.of(), 0, false);

  private L010EventWireCodec() {}

  /** Decoded payload of a 0x40B8 / 0x566E period-event reward request. */
  public record DecodedRewardRequest(List<String> eventIds, int rewardTier, boolean valid) {}

  private record WideStringRead(String value, int nextOffset, boolean valid) {}

  public static boolean supportsRequestOpcode(int opcode) {
    return opcode == OP_REQUEST_PERIOD_EVENTS_REWARD
        || opcode == OP_REQUEST_PERIOD_EVENTS_REWARD_LEGACY;
  }

  /**
   * Decodes both native bounded {@code EventIds} array payloads ({@code <= 64} items, optional
   * trailing {@code u32} tier) and legacy single {@code wstring} (+ optional {@code u32} tier).
   */
  public static DecodedRewardRequest decodePeriodRewardRequest(byte[] body) {
    if (body == null || body.length < 4) {
      return INVALID_REQUEST;
    }
    if (isEventIdsArrayHeader(body)) {
      return decodeEventIdsArray(body);
    }
    return decodeSingleWideString(body);
  }

  /** Encodes {@code SendEventsRewardFailed (0x2DA1)} aligned with p12_s2c_catalog.tsv:L272. */
  public static Packet encodeSendEventsRewardFailed(List<String> failedEventIds) {
    List<byte[]> encodedItems = new ArrayList<>();
    if (failedEventIds != null) {
      for (String eventId : failedEventIds) {
        if (encodedItems.size() >= MAX_EVENT_IDS) {
          break;
        }
        if (isValidKey(eventId)) {
          encodedItems.add(RoleListBuilder.wstr(eventId));
        }
      }
    }
    ContainerPayload arrayPayload = ContainerPayload.arrayOf(encodedItems, 0);
    return P12BinaryWireCodec.encodeS2c(
        OP_SEND_EVENTS_REWARD_FAILED, Map.of("EventIds", arrayPayload));
  }

  /** Decodes a {@code SendEventsRewardFailed (0x2DA1)} packet back into its event ID list. */
  public static List<String> decodeSendEventsRewardFailed(Packet packet) {
    if (packet == null || packet.opcode() != OP_SEND_EVENTS_REWARD_FAILED) {
      throw new IllegalArgumentException("Unexpected opcode for SendEventsRewardFailed");
    }
    byte[] body = packet.body();
    if (body == null || body.length < 8) {
      throw new IllegalArgumentException("Truncated SendEventsRewardFailed payload");
    }
    PacketReader reader = new PacketReader(body);
    int fieldTag = reader.u16();
    int typeTag = reader.u16();
    if (fieldTag != EVENT_IDS_FIELD_TAG || typeTag != ARRAY_TYPE_TAG) {
      throw new IllegalArgumentException("Invalid EventIds array header in 0x2DA1");
    }
    long count = reader.u32();
    if (count < 0L || count > MAX_EVENT_IDS) {
      throw new IllegalArgumentException("Invalid EventIds count in 0x2DA1: " + count);
    }
    List<String> result = new ArrayList<>((int) count);
    int offset = 8;
    for (int index = 0; index < count; index++) {
      WideStringRead read = readWideStringAt(body, offset);
      if (!read.valid()) {
        throw new IllegalArgumentException("Malformed EventId string at index " + index);
      }
      result.add(read.value());
      offset = read.nextOffset();
    }
    if (offset != body.length) {
      throw new IllegalArgumentException("Unconsumed trailing bytes in 0x2DA1");
    }
    return List.copyOf(result);
  }

  /** Encodes a single-event legacy C2S payload ({@code wstring}). */
  public static byte[] encodeSingleRequest(String eventKey) {
    return RoleListBuilder.wstr(eventKey);
  }

  /** Encodes a single-event legacy C2S payload with reward tier ({@code wstring + u32}). */
  public static byte[] encodeSingleRequest(String eventKey, int rewardTier) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(eventKey))
        .u32(rewardTier)
        .toByteArray();
  }

  /** Encodes a native {@code EventIds} array C2S payload. */
  public static byte[] encodeEventIdsRequest(List<String> eventIds) {
    return encodeEventIdsRequest(eventIds, -1);
  }

  /** Encodes a native {@code EventIds} array C2S payload with optional {@code tier >= 0}. */
  public static byte[] encodeEventIdsRequest(List<String> eventIds, int rewardTier) {
    PacketWriter writer = new PacketWriter()
        .u16(EVENT_IDS_FIELD_TAG)
        .u16(ARRAY_TYPE_TAG)
        .u32(eventIds.size());
    for (String eventId : eventIds) {
      writer.bytes(RoleListBuilder.wstr(eventId));
    }
    if (rewardTier >= 0) {
      writer.u32(rewardTier);
    }
    return writer.toByteArray();
  }

  public static boolean isValidKey(String key) {
    return key != null
        && !key.isBlank()
        && key.length() <= MAX_KEY_LENGTH
        && key.equals(key.strip())
        && key.chars().noneMatch(Character::isISOControl);
  }

  private static boolean isEventIdsArrayHeader(byte[] body) {
    return body.length >= 8
        && readU16(body, 0) == EVENT_IDS_FIELD_TAG
        && readU16(body, 2) == ARRAY_TYPE_TAG;
  }

  private static DecodedRewardRequest decodeEventIdsArray(byte[] body) {
    long count = readU32(body, 4);
    if (count < 1L || count > MAX_EVENT_IDS) {
      return INVALID_REQUEST;
    }
    int offset = 8;
    List<String> eventIds = new ArrayList<>((int) count);
    for (int index = 0; index < count; index++) {
      WideStringRead read = readWideStringAt(body, offset);
      if (!read.valid() || !isValidKey(read.value())) {
        return INVALID_REQUEST;
      }
      eventIds.add(read.value());
      offset = read.nextOffset();
    }
    return finalizeWithOptionalTier(body, offset, List.copyOf(eventIds));
  }

  private static DecodedRewardRequest decodeSingleWideString(byte[] body) {
    WideStringRead read = readWideStringAt(body, 0);
    if (!read.valid() || !isValidKey(read.value())) {
      return INVALID_REQUEST;
    }
    return finalizeWithOptionalTier(body, read.nextOffset(), List.of(read.value()));
  }

  private static DecodedRewardRequest finalizeWithOptionalTier(
      byte[] body, int offset, List<String> eventIds) {
    if (offset == body.length) {
      return new DecodedRewardRequest(eventIds, 0, true);
    }
    if (offset + 4 == body.length) {
      int tier = readIntAt(body, offset);
      if (tier >= 0) {
        return new DecodedRewardRequest(eventIds, tier, true);
      }
    }
    return INVALID_REQUEST;
  }

  private static WideStringRead readWideStringAt(byte[] body, int offset) {
    if (offset < 0 || offset + 4 > body.length) {
      return new WideStringRead("", -1, false);
    }
    int codeUnits = readU16(body, offset);
    int next = offset + 2 + codeUnits * 2;
    if (codeUnits < 1 || next > body.length) {
      return new WideStringRead("", -1, false);
    }
    if (body[next - 2] != 0 || body[next - 1] != 0) {
      return new WideStringRead("", -1, false);
    }
    String text = new String(body, offset + 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
    return new WideStringRead(text, next, true);
  }

  private static int readU16(byte[] body, int offset) {
    return (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
  }

  private static long readU32(byte[] body, int offset) {
    return Integer.toUnsignedLong(readIntAt(body, offset));
  }

  private static int readIntAt(byte[] body, int offset) {
    return (body[offset] & 0xFF)
        | ((body[offset + 1] & 0xFF) << 8)
        | ((body[offset + 2] & 0xFF) << 16)
        | ((body[offset + 3] & 0xFF) << 24);
  }
}
