/* 【模块职责】实现 0xDB71、0x5A13、0x9D9F、0xC7A8 四条自动对战 S2C 报文的逐字节编解码与结构校验。
 * 【上游入口与下游输出】L006AutoBattleChannelService 与次日 AOI 广播接线调用，严格对齐 p12_s2c_catalog.tsv。
 * 【线程模型与不变量】无状态纯函数编解码；容器 tag16、ARRAY_TYPE_TAG(14652)、item_N 与零尾随字节须完全一致。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更字段或标签前核对 p12_s2c_catalog.tsv，并运行 L006AutoBattleChannelTest。
 */

package org.jfzr.expansion.l006;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

/** Byte-exact S2C encoder and reverse decoder for 0xDB71, 0x5A13, 0x9D9F, and 0xC7A8. */
public final class L006AutoBattleBroadcastCodec {
  public static final int OP_GET_AUTO_BATTLE_CHANNELS = 0xDB71;
  public static final int OP_REMOVE_PLAYER_IN_STAGE = 0x5A13;
  public static final int OP_SYNC_BATTLE_RESULT = 0x9D9F;
  public static final int OP_REMOVE_PLAYER_FROM_ROOM = 0xC7A8;

  public static final int CHANNELS_FIELD_TAG16 = 14449;
  public static final int RESULT_FIELD_TAG16 = 52541;
  public static final int CHANNEL_INFO_TYPE16 = OpcodeHash.hash16("Apple::AutoBattle::ChannelInfo");
  public static final int BATTLE_RESULT_TYPE16 =
      OpcodeHash.hash16("Apple::AutoBattle::BattleResultEntry");
  private static final int MAX_ARRAY_ITEMS = 65_535;

  private L006AutoBattleBroadcastCodec() {}

  public record ChannelEntry(
      int channelId,
      String channelName,
      int minCombatPower,
      int activePlayers,
      int activeRooms,
      int maxRooms) {
    public ChannelEntry {
      if (channelId <= 0) {
        throw new IllegalArgumentException("channelId must be positive: " + channelId);
      }
      if (channelName == null) {
        throw new IllegalArgumentException("channelName must not be null");
      }
      if (minCombatPower < 0 || activePlayers < 0 || activeRooms < 0 || maxRooms < 0) {
        throw new IllegalArgumentException("channel counters must be non-negative");
      }
    }
  }

  public record RemovePlayerInStagePayload(String playerId, boolean isRoomOwner) {
    public RemovePlayerInStagePayload {
      Objects.requireNonNull(playerId, "playerId");
    }
  }

  public record BattleResultEntry(
      int roundNo,
      int winnerTeamType,
      String winnerPlayerId,
      int ownerScore,
      int guestScore,
      boolean isRoomOwnerWon) {
    public BattleResultEntry {
      if (roundNo < 0 || ownerScore < 0 || guestScore < 0) {
        throw new IllegalArgumentException("roundNo and scores must be non-negative");
      }
      Objects.requireNonNull(winnerPlayerId, "winnerPlayerId");
    }
  }

  public record RemovePlayerFromRoomPayload(String playerId) {
    public RemovePlayerFromRoomPayload {
      Objects.requireNonNull(playerId, "playerId");
    }
  }

  public static Packet encodeGetAutoBattleChannels(List<ChannelEntry> channels) {
    Objects.requireNonNull(channels, "channels");
    List<byte[]> encodedItems = new ArrayList<>(channels.size());
    for (ChannelEntry entry : channels) {
      Objects.requireNonNull(entry, "channel entry");
      PacketWriter writer = new PacketWriter();
      writer.u32(entry.channelId());
      writer.bytes(RoleListBuilder.wstr(entry.channelName()));
      writer.u32(entry.minCombatPower());
      writer.u32(entry.activePlayers());
      writer.u32(entry.activeRooms());
      writer.u32(entry.maxRooms());
      encodedItems.add(writer.toByteArray());
    }
    ContainerPayload payload = ContainerPayload.arrayOf(encodedItems, CHANNEL_INFO_TYPE16);
    return P12BinaryWireCodec.encodeS2c(OP_GET_AUTO_BATTLE_CHANNELS, Map.of("Channels", payload));
  }

  public static List<ChannelEntry> decodeGetAutoBattleChannels(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int count = readArrayHeader(reader, CHANNELS_FIELD_TAG16);
    List<ChannelEntry> entries = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      expectItemHeader(reader, index, CHANNEL_INFO_TYPE16);
      int channelId = (int) reader.u32();
      String channelName = readWideString(reader);
      int minCombatPower = (int) reader.u32();
      int activePlayers = (int) reader.u32();
      int activeRooms = (int) reader.u32();
      int maxRooms = (int) reader.u32();
      entries.add(
          new ChannelEntry(
              channelId, channelName, minCombatPower, activePlayers, activeRooms, maxRooms));
    }
    requireConsumed(reader, OP_GET_AUTO_BATTLE_CHANNELS);
    return List.copyOf(entries);
  }

  public static Packet encodeRemovePlayerInStage(String playerId, boolean isRoomOwner) {
    Objects.requireNonNull(playerId, "playerId");
    return P12BinaryWireCodec.encodeS2c(
        OP_REMOVE_PLAYER_IN_STAGE,
        Map.of("PlayerId", playerId, "IsRoomOwner", isRoomOwner));
  }

  public static RemovePlayerInStagePayload decodeRemovePlayerInStage(byte[] body) {
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeS2c(OP_REMOVE_PLAYER_IN_STAGE, body);
    String playerId = (String) decoded.get("PlayerId");
    boolean isRoomOwner = Boolean.TRUE.equals(decoded.get("IsRoomOwner"));
    return new RemovePlayerInStagePayload(playerId, isRoomOwner);
  }

  public static Packet encodeSyncBattleResult(List<BattleResultEntry> results) {
    Objects.requireNonNull(results, "results");
    List<byte[]> encodedItems = new ArrayList<>(results.size());
    for (BattleResultEntry entry : results) {
      Objects.requireNonNull(entry, "battle result entry");
      PacketWriter writer = new PacketWriter();
      writer.u32(entry.roundNo());
      writer.u32(entry.winnerTeamType());
      writer.bytes(RoleListBuilder.wstr(entry.winnerPlayerId()));
      writer.u32(entry.ownerScore());
      writer.u32(entry.guestScore());
      writer.u8(entry.isRoomOwnerWon() ? 1 : 0);
      encodedItems.add(writer.toByteArray());
    }
    ContainerPayload payload = ContainerPayload.arrayOf(encodedItems, BATTLE_RESULT_TYPE16);
    return P12BinaryWireCodec.encodeS2c(OP_SYNC_BATTLE_RESULT, Map.of("result", payload));
  }

  public static List<BattleResultEntry> decodeSyncBattleResult(byte[] body) {
    PacketReader reader = new PacketReader(body);
    int count = readArrayHeader(reader, RESULT_FIELD_TAG16);
    List<BattleResultEntry> entries = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      expectItemHeader(reader, index, BATTLE_RESULT_TYPE16);
      int roundNo = (int) reader.u32();
      int winnerTeamType = (int) reader.u32();
      String winnerPlayerId = readWideString(reader);
      int ownerScore = (int) reader.u32();
      int guestScore = (int) reader.u32();
      boolean isRoomOwnerWon = readStrictBool(reader);
      entries.add(
          new BattleResultEntry(
              roundNo, winnerTeamType, winnerPlayerId, ownerScore, guestScore, isRoomOwnerWon));
    }
    requireConsumed(reader, OP_SYNC_BATTLE_RESULT);
    return List.copyOf(entries);
  }

  public static Packet encodeRemovePlayerFromRoom(String playerId) {
    Objects.requireNonNull(playerId, "playerId");
    return P12BinaryWireCodec.encodeS2c(
        OP_REMOVE_PLAYER_FROM_ROOM, Map.of("PlayerId", playerId));
  }

  public static RemovePlayerFromRoomPayload decodeRemovePlayerFromRoom(byte[] body) {
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeS2c(OP_REMOVE_PLAYER_FROM_ROOM, body);
    return new RemovePlayerFromRoomPayload((String) decoded.get("PlayerId"));
  }

  private static int readArrayHeader(PacketReader reader, int expectedFieldTag) {
    int actualTag = reader.u16();
    int actualType = reader.u16();
    if (actualTag != expectedFieldTag || actualType != P12BinaryWireCodec.ARRAY_TYPE_TAG) {
      throw new IllegalArgumentException(
          "Array header mismatch: tag=" + actualTag + " type=" + actualType);
    }
    long rawCount = reader.u32();
    if (rawCount < 0L || rawCount > MAX_ARRAY_ITEMS) {
      throw new IllegalArgumentException("Array count out of bounds: " + rawCount);
    }
    return (int) rawCount;
  }

  private static void expectItemHeader(PacketReader reader, int index, int expectedType16) {
    int actualItemTag = reader.u16();
    int actualType16 = reader.u16();
    if (actualItemTag != P12BinaryWireCodec.itemTag16(index) || actualType16 != expectedType16) {
      throw new IllegalArgumentException("Array item header mismatch at index " + index);
    }
  }

  private static String readWideString(PacketReader reader) {
    int codeUnits = reader.u16();
    if (codeUnits < 1 || codeUnits * 2 > reader.remaining()) {
      throw new IllegalArgumentException("Invalid wide string codeUnits: " + codeUnits);
    }
    byte[] raw = reader.bytes(codeUnits * 2);
    if (raw[raw.length - 1] != 0 || raw[raw.length - 2] != 0) {
      throw new IllegalArgumentException("Unterminated UTF-16LE wide string");
    }
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static boolean readStrictBool(PacketReader reader) {
    int raw = reader.u8();
    if (raw > 1) {
      throw new IllegalArgumentException("Invalid bool wire byte: " + raw);
    }
    return raw == 1;
  }

  private static void requireConsumed(PacketReader reader, int opcode) {
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException(
          "Unread trailing bytes remaining=" + reader.remaining() + " op=" + opcode);
    }
  }
}
