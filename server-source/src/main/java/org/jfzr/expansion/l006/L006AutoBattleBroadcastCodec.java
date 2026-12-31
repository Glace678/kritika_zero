/* 【模块职责】实现 0xDB71（委托 L006WireCodec 原生 pair）、0x5A13、0xC7A8 及 0x9D9F（空数组与未解析边界）S2C 编解码。
 * 【上游入口与下游输出】L006AutoBattleChannelService 与 AOI 广播接线调用，0xDB71 单一委托 L006WireCodec，严格对齐 p12_s2c_catalog.tsv。
 * 【线程模型与不变量】无状态纯函数编解码；0xDB71 严格输出 TAG_CHANNELS(14449)/TYPE_ARRAY(14652)/item_N/TYPE_PAIR(45978) 双 wstring 且零尾随字节。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更字段或标签前核对 native_structured_schema.xml 与 p12_s2c_catalog.tsv，并运行 L006AutoBattleChannelTest。
 */

package org.jfzr.expansion.l006;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.expansion.l006.L006WireCodec.AutoBattleChannel;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;

/**
 * S2C wire codec for L006 auto-battle broadcasts: delegates 0xDB71 to {@link L006WireCodec} native
 * {@code vector<pair<wstring, wstring>>}, preserves verified scalar codecs (0x5A13, 0xC7A8), and
 * explicitly gates non-empty 0x9D9F payloads until native element layout disassembly is confirmed.
 */
public final class L006AutoBattleBroadcastCodec {
  public static final int OP_GET_AUTO_BATTLE_CHANNELS = L006Opcodes.S2C_GET_AUTO_BATTLE_CHANNELS;
  public static final int OP_REMOVE_PLAYER_IN_STAGE = 0x5A13;
  public static final int OP_SYNC_BATTLE_RESULT = 0x9D9F;
  public static final int OP_REMOVE_PLAYER_FROM_ROOM = 0xC7A8;

  public static final int CHANNELS_FIELD_TAG16 = L006Opcodes.TAG_CHANNELS;
  public static final int RESULT_FIELD_TAG16 = 52541;
  private static final int MAX_ARRAY_ITEMS = 65_535;
  private static final String SYNC_BATTLE_RESULT_UNVERIFIED_MSG =
      "0x9D9F SyncBattleResult non-empty element wire schema pending native disassembly "
          + "(writer 0x01839900 / reader 0x018c9880)";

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

  /**
   * Server-side structured battle result model. Wire serialization of non-empty 0x9D9F arrays is
   * intentionally gated until native element layout disassembly is verified.
   */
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

  /** Formats structured channel metadata into a native 0xDB71 {@code pair<wstring, wstring>}. */
  public static AutoBattleChannel toWireChannel(ChannelEntry entry) {
    Objects.requireNonNull(entry, "channel entry");
    return new AutoBattleChannel(String.valueOf(entry.channelId()), formatChannelStatus(entry));
  }

  /** Formats channel name, combat power threshold, and live load into the pair.second wstring. */
  public static String formatChannelStatus(ChannelEntry entry) {
    Objects.requireNonNull(entry, "channel entry");
    return "name="
        + entry.channelName()
        + ";minPower="
        + entry.minCombatPower()
        + ";players="
        + entry.activePlayers()
        + ";rooms="
        + entry.activeRooms()
        + "/"
        + entry.maxRooms();
  }

  /** Encodes 0xDB71 via {@link L006WireCodec#encodeAutoBattleChannels(List)} native pair codec. */
  public static Packet encodeGetAutoBattleChannels(List<ChannelEntry> channels) {
    Objects.requireNonNull(channels, "channels");
    List<AutoBattleChannel> wireChannels = new ArrayList<>(channels.size());
    for (ChannelEntry entry : channels) {
      wireChannels.add(toWireChannel(entry));
    }
    return L006WireCodec.encodeAutoBattleChannels(wireChannels);
  }

  /** Decodes 0xDB71 via {@link L006WireCodec#decodeAutoBattleChannels(byte[])} native pair codec. */
  public static List<AutoBattleChannel> decodeGetAutoBattleChannels(byte[] body) {
    return L006WireCodec.decodeAutoBattleChannels(body).channels();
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

  /**
   * Encodes 0x9D9F {@code SyncBattleResult}. Empty arrays match verified {@code p12_s2c_catalog.tsv}
   * container headers; non-empty arrays are rejected until native element disassembly is verified.
   */
  public static Packet encodeSyncBattleResult(List<BattleResultEntry> results) {
    Objects.requireNonNull(results, "results");
    if (!results.isEmpty()) {
      throw new UnsupportedOperationException(SYNC_BATTLE_RESULT_UNVERIFIED_MSG);
    }
    ContainerPayload emptyPayload = ContainerPayload.arrayOf(List.of(), 0);
    return P12BinaryWireCodec.encodeS2c(OP_SYNC_BATTLE_RESULT, Map.of("result", emptyPayload));
  }

  /**
   * Decodes 0x9D9F {@code SyncBattleResult}. Validates verified array header and trailing bytes;
   * non-empty payloads are rejected until native element disassembly is verified.
   */
  public static List<BattleResultEntry> decodeSyncBattleResult(byte[] body) {
    if (body == null) {
      throw new IllegalArgumentException("Null packet body");
    }
    PacketReader reader = new PacketReader(body);
    int count = readArrayHeader(reader, RESULT_FIELD_TAG16);
    if (count > 0) {
      throw new UnsupportedOperationException(SYNC_BATTLE_RESULT_UNVERIFIED_MSG);
    }
    requireConsumed(reader, OP_SYNC_BATTLE_RESULT);
    return List.of();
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

  private static void requireConsumed(PacketReader reader, int opcode) {
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException(
          "Unread trailing bytes remaining=" + reader.remaining() + " op=" + opcode);
    }
  }
}
