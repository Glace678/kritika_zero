// 【模块职责】实现 L006 5 组协议的逐字节 S2C 编解码与零异常 C2S 载荷安全校验。
// 【上游入口与下游输出】L006PacketDispatcher 调用本类解析上行与生成 S2C Packet，只读复用既有原生编解码工具。
// 【线程模型与不变量】无共享可变状态；严格遵守小端字节序、UTF-16LE 终结符与容器头边界，畸形包零异常拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整任意字段布局后必须运行 L006ProtocolRouterTest 验证双向逐字节一致。
package org.jfzr.expansion.l006;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.RoleDynamicNativeCodec;
import org.jfzr.protocol.RoleListBuilder;

/**
 * Byte-exact wire codec for L006 tournament and auto-battle channel protocols.
 */
public final class L006WireCodec {
  public static final int MAX_C2S_BODY_BYTES = 1024;
  public static final int MAX_WSTRING_CODE_UNITS = 1024;
  public static final int MAX_CHANNELS = 256;

  private L006WireCodec() {}

  public record DecodeResult<T>(boolean valid, T value, String error) {
    public static <T> DecodeResult<T> ok(T value) {
      return new DecodeResult<>(true, value, "");
    }

    public static <T> DecodeResult<T> reject(String error) {
      return new DecodeResult<>(false, null, error == null ? "invalid payload" : error);
    }
  }

  public record EmptyRequest() {}

  public record TournamentCancelRequest(boolean cancel) {}

  public record SetPvpAwaitingRequest(boolean awaiting) {}

  public record FinalPlayerIdsReply(String key, String value) {}

  public record TournamentWinnerReply(String winnerPlayerId) {}

  public record TournamentCancelReply(boolean isCancel) {}

  public record DynamicAwaitingReply(String accountId, String playerId, boolean isPvpAwaiting) {}

  public record AutoBattleChannel(String channelId, String channelStatus) {}

  public record AutoBattleChannelsReply(List<AutoBattleChannel> channels) {}

  // ==================== Safe C2S Decoders (zero uncaught exceptions) ====================

  public static DecodeResult<EmptyRequest> decodeEmptyRequest(byte[] body) {
    if (body == null || body.length == 0) {
      return DecodeResult.ok(new EmptyRequest());
    }
    if (body.length > MAX_C2S_BODY_BYTES) {
      return DecodeResult.reject("oversized C2S payload: " + body.length);
    }
    return DecodeResult.reject("unexpected trailing C2S bytes: " + body.length);
  }

  public static DecodeResult<TournamentCancelRequest> decodeTournamentCancelRequest(byte[] body) {
    DecodeResult<Boolean> parsed = decodeOptionalBoolFlag(body, true);
    if (!parsed.valid()) {
      return DecodeResult.reject(parsed.error());
    }
    return DecodeResult.ok(new TournamentCancelRequest(parsed.value()));
  }

  public static DecodeResult<SetPvpAwaitingRequest> decodeSetPvpAwaitingRequest(byte[] body) {
    DecodeResult<Boolean> parsed = decodeOptionalBoolFlag(body, true);
    if (!parsed.valid()) {
      return DecodeResult.reject(parsed.error());
    }
    return DecodeResult.ok(new SetPvpAwaitingRequest(parsed.value()));
  }

  public static DecodeResult<?> decodeC2sPayload(int c2sOpcode, byte[] body) {
    return switch (c2sOpcode) {
      case L006Opcodes.C2S_GET_PVP_TOURNAMENT_FINAL_PLAYER_IDS,
          L006Opcodes.C2S_GET_PVP_TOURNAMENT_WINNER,
          L006Opcodes.C2S_GET_AUTO_BATTLE_CHANNEL_LIST ->
          decodeEmptyRequest(body);
      case L006Opcodes.C2S_UPDATE_PVP_TOURNAMENT_CANCEL ->
          decodeTournamentCancelRequest(body);
      case L006Opcodes.C2S_REQUEST_SET_PVP_AWAITING ->
          decodeSetPvpAwaitingRequest(body);
      default -> DecodeResult.reject("unsupported L006 C2S opcode: " + c2sOpcode);
    };
  }

  private static DecodeResult<Boolean> decodeOptionalBoolFlag(byte[] body, boolean defaultWhenEmpty) {
    if (body == null || body.length == 0) {
      return DecodeResult.ok(defaultWhenEmpty);
    }
    if (body.length > MAX_C2S_BODY_BYTES) {
      return DecodeResult.reject("oversized C2S payload: " + body.length);
    }
    if (body.length != 1) {
      return DecodeResult.reject("expected 0 or 1 byte bool payload, got: " + body.length);
    }
    int flag = body[0] & 0xFF;
    if (flag > 1) {
      return DecodeResult.reject("invalid bool wire byte: " + flag);
    }
    return DecodeResult.ok(flag == 1);
  }

  // ==================== 0x8515 GetPvpTournamentFinalPlayerIds ====================

  public static Packet encodeFinalPlayerIds(String key, String value) {
    PacketWriter writer = new PacketWriter();
    writer.u16(L006Opcodes.TAG_PREV_FINAL_PLAYER_IDS);
    writer.u16(L006Opcodes.TYPE_PAIR);
    writer.bytes(RoleListBuilder.wstr(sanitizeWideString(key)));
    writer.bytes(RoleListBuilder.wstr(sanitizeWideString(value)));
    return new Packet(L006Opcodes.S2C_GET_PVP_TOURNAMENT_FINAL_PLAYER_IDS, writer.toByteArray());
  }

  public static FinalPlayerIdsReply decodeFinalPlayerIds(byte[] body) {
    PacketReader reader = new PacketReader(requireBody(body));
    int tag16 = reader.u16();
    int type16 = reader.u16();
    if (tag16 != L006Opcodes.TAG_PREV_FINAL_PLAYER_IDS || type16 != L006Opcodes.TYPE_PAIR) {
      throw new IllegalArgumentException(
          "PrevFinalPlayerIds header mismatch: tag=" + tag16 + ", type=" + type16);
    }
    String key = readWideString(reader);
    String value = readWideString(reader);
    requireConsumed(reader, L006Opcodes.S2C_GET_PVP_TOURNAMENT_FINAL_PLAYER_IDS);
    return new FinalPlayerIdsReply(key, value);
  }

  // ==================== 0x9758 GetPvpTournamentWinner ====================

  public static Packet encodeTournamentWinner(String winnerPlayerId) {
    PacketWriter writer = new PacketWriter();
    writer.bytes(RoleListBuilder.wstr(sanitizeWideString(winnerPlayerId)));
    return new Packet(L006Opcodes.S2C_GET_PVP_TOURNAMENT_WINNER, writer.toByteArray());
  }

  public static TournamentWinnerReply decodeTournamentWinner(byte[] body) {
    PacketReader reader = new PacketReader(requireBody(body));
    String winner = readWideString(reader);
    requireConsumed(reader, L006Opcodes.S2C_GET_PVP_TOURNAMENT_WINNER);
    return new TournamentWinnerReply(winner);
  }

  // ==================== 0x2BB2 UpdatePvpTournamentCancel ====================

  public static Packet encodeTournamentCancel(boolean isCancel) {
    PacketWriter writer = new PacketWriter();
    writer.u8(isCancel ? 1 : 0);
    return new Packet(L006Opcodes.S2C_UPDATE_PVP_TOURNAMENT_CANCEL, writer.toByteArray());
  }

  public static TournamentCancelReply decodeTournamentCancel(byte[] body) {
    PacketReader reader = new PacketReader(requireBody(body));
    int flag = reader.u8();
    if (flag > 1) {
      throw new IllegalArgumentException("Invalid IsCancel bool wire byte: " + flag);
    }
    requireConsumed(reader, L006Opcodes.S2C_UPDATE_PVP_TOURNAMENT_CANCEL);
    return new TournamentCancelReply(flag == 1);
  }

  // ==================== 0x3D6C PartialListPlayersDynamicInfo ====================

  public static Packet encodePartialDynamicAwaiting(
      String accountId,
      String playerId,
      Map<String, Object> dynamicInfo,
      boolean isPvpAwaiting) {
    if (dynamicInfo == null || dynamicInfo.isEmpty()) {
      throw new IllegalArgumentException("Missing authoritative DynamicInfo snapshot for 0x3D6C");
    }
    Map<String, Object> mergedDynamic = new LinkedHashMap<>(dynamicInfo);
    mergedDynamic.put("IsPvpAwaiting", isPvpAwaiting ? 1L : 0L);
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("AccountId", sanitizeWideString(accountId));
    payload.put("PlayerId", sanitizeWideString(playerId));
    payload.put("DynamicInfo", mergedDynamic);
    byte[] body = RoleDynamicNativeCodec.encode(payload);
    return new Packet(L006Opcodes.S2C_PARTIAL_LIST_PLAYERS_DYNAMIC_INFO, body);
  }

  public static Packet encodePartialDynamicAwaiting(
      RoleBusinessFrames.Snapshot snapshot, boolean isPvpAwaiting) {
    if (snapshot == null || snapshot.character() == null) {
      throw new IllegalArgumentException("Missing RoleBusinessFrames.Snapshot for 0x3D6C");
    }
    return encodePartialDynamicAwaiting(
        snapshot.account(), snapshot.character().name(), snapshot.dynamicInfo(), isPvpAwaiting);
  }

  public static Packet encodePartialDynamicAwaiting(
      RoleBusinessFrames frames, RoleBusinessFrames.Snapshot snapshot, boolean isPvpAwaiting) {
    if (frames == null || snapshot == null) {
      throw new IllegalArgumentException("Missing RoleBusinessFrames or Snapshot for 0x3D6C");
    }
    Packet basePacket =
        frames.byOpcode(snapshot, L006Opcodes.S2C_PARTIAL_LIST_PLAYERS_DYNAMIC_INFO);
    return encodePartialDynamicAwaiting(basePacket, isPvpAwaiting);
  }

  @SuppressWarnings("unchecked")
  public static Packet encodePartialDynamicAwaiting(
      Packet baseDynamicPacket, boolean isPvpAwaiting) {
    if (baseDynamicPacket == null
        || baseDynamicPacket.opcode() != L006Opcodes.S2C_PARTIAL_LIST_PLAYERS_DYNAMIC_INFO) {
      throw new IllegalArgumentException("Expected 0x3D6C base packet for DynamicInfo overlay");
    }
    NativeWireCodec.Decoded decoded = RoleDynamicNativeCodec.decode(requireBody(baseDynamicPacket.body()));
    Map<String, Object> values = decoded.values();
    Object dynamicObj = values.get("DynamicInfo");
    if (!(dynamicObj instanceof Map<?, ?> rawDynamic) || rawDynamic.isEmpty()) {
      throw new IllegalArgumentException("Missing DynamicInfo struct in base 0x3D6C packet");
    }
    String accountId = String.valueOf(values.getOrDefault("AccountId", ""));
    String playerId = String.valueOf(values.getOrDefault("PlayerId", ""));
    return encodePartialDynamicAwaiting(
        accountId, playerId, (Map<String, Object>) rawDynamic, isPvpAwaiting);
  }

  @SuppressWarnings("unchecked")
  public static DynamicAwaitingReply decodePartialDynamicAwaiting(byte[] body) {
    NativeWireCodec.Decoded decoded = RoleDynamicNativeCodec.decode(requireBody(body));
    Map<String, Object> values = decoded.values();
    String accountId = String.valueOf(values.getOrDefault("AccountId", ""));
    String playerId = String.valueOf(values.getOrDefault("PlayerId", ""));
    Object dynamicObj = values.get("DynamicInfo");
    if (!(dynamicObj instanceof Map<?, ?> rawDynamic)) {
      throw new IllegalArgumentException("Missing DynamicInfo struct in 0x3D6C payload");
    }
    Map<String, Object> dynamicMap = (Map<String, Object>) rawDynamic;
    Object awaitingRaw = dynamicMap.get("IsPvpAwaiting");
    long awaitingBit = awaitingRaw instanceof Number num ? num.longValue() : 0L;
    if (awaitingBit != 0L && awaitingBit != 1L) {
      throw new IllegalArgumentException("Invalid IsPvpAwaiting bool wire value: " + awaitingBit);
    }
    return new DynamicAwaitingReply(accountId, playerId, awaitingBit == 1L);
  }

  // ==================== 0xDB71 GetAutoBattleChannels ====================

  public static Packet encodeAutoBattleChannels(List<AutoBattleChannel> channels) {
    List<AutoBattleChannel> safeList = channels == null ? List.of() : channels;
    if (safeList.size() > MAX_CHANNELS) {
      throw new IllegalArgumentException("Channel list exceeds maximum: " + safeList.size());
    }
    PacketWriter writer = new PacketWriter();
    writer.u16(L006Opcodes.TAG_CHANNELS);
    writer.u16(L006Opcodes.TYPE_ARRAY);
    writer.u32(safeList.size());
    for (int index = 0; index < safeList.size(); index++) {
      AutoBattleChannel channel = safeList.get(index);
      String id = channel == null ? "" : sanitizeWideString(channel.channelId());
      String status = channel == null ? "" : sanitizeWideString(channel.channelStatus());
      writer.u16(P12BinaryWireCodec.itemTag16(index));
      writer.u16(L006Opcodes.TYPE_PAIR);
      writer.bytes(RoleListBuilder.wstr(id));
      writer.bytes(RoleListBuilder.wstr(status));
    }
    return new Packet(L006Opcodes.S2C_GET_AUTO_BATTLE_CHANNELS, writer.toByteArray());
  }

  public static AutoBattleChannelsReply decodeAutoBattleChannels(byte[] body) {
    PacketReader reader = new PacketReader(requireBody(body));
    int tag16 = reader.u16();
    int type16 = reader.u16();
    if (tag16 != L006Opcodes.TAG_CHANNELS || type16 != L006Opcodes.TYPE_ARRAY) {
      throw new IllegalArgumentException(
          "Channels array header mismatch: tag=" + tag16 + ", type=" + type16);
    }
    long rawCount = reader.u32();
    if (rawCount < 0L || rawCount > MAX_CHANNELS) {
      throw new IllegalArgumentException("Channels count out of bounds: " + rawCount);
    }
    int count = (int) rawCount;
    List<AutoBattleChannel> channels = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      int itemTag = reader.u16();
      int pairType = reader.u16();
      if (itemTag != P12BinaryWireCodec.itemTag16(index) || pairType != L006Opcodes.TYPE_PAIR) {
        throw new IllegalArgumentException(
            "Channel pair header mismatch at index " + index);
      }
      String channelId = readWideString(reader);
      String channelStatus = readWideString(reader);
      channels.add(new AutoBattleChannel(channelId, channelStatus));
    }
    requireConsumed(reader, L006Opcodes.S2C_GET_AUTO_BATTLE_CHANNELS);
    return new AutoBattleChannelsReply(List.copyOf(channels));
  }

  // ==================== Internal Wire Helpers ====================

  private static byte[] requireBody(byte[] body) {
    if (body == null) {
      throw new IllegalArgumentException("Null packet body");
    }
    return body;
  }

  private static void requireConsumed(PacketReader reader, int opcode) {
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException(
          "Unread S2C bytes remaining=" + reader.remaining() + " opcode=" + opcode);
    }
  }

  private static String sanitizeWideString(String text) {
    if (text == null || text.isEmpty()) {
      return "";
    }
    if (text.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("Wide string cannot contain NUL character");
    }
    if (text.length() >= MAX_WSTRING_CODE_UNITS) {
      throw new IllegalArgumentException("Wide string exceeds max length: " + text.length());
    }
    return text;
  }

  private static String readWideString(PacketReader reader) {
    int codeUnits = reader.u16();
    if (codeUnits < 1 || codeUnits > MAX_WSTRING_CODE_UNITS) {
      throw new IllegalArgumentException("Wide string codeUnits out of bounds: " + codeUnits);
    }
    int byteLen = codeUnits * 2;
    if (byteLen > reader.remaining()) {
      throw new IllegalArgumentException(
          "Truncated wide string: need " + byteLen + " bytes, remaining=" + reader.remaining());
    }
    byte[] raw = reader.bytes(byteLen);
    if (raw[byteLen - 2] != 0 || raw[byteLen - 1] != 0) {
      throw new IllegalArgumentException("Unterminated wide string");
    }
    return new String(raw, 0, byteLen - 2, StandardCharsets.UTF_16LE);
  }
}
