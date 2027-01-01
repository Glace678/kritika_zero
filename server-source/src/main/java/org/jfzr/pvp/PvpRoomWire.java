// 竞技场房间列表的读写格式；保留原包字段顺序、类型、编码与空列表。
package org.jfzr.pvp;

import static org.jfzr.pvp.PvpMatchViews.CHANNEL_INFO_TYPE16;
import static org.jfzr.pvp.PvpMatchViews.INVITE_PLAYER_TYPE16;
import static org.jfzr.pvp.PvpMatchViews.PLAYER_INFO_TYPE16;
import static org.jfzr.pvp.PvpMatchViews.ROOM_LIST_ENTRY_TYPE16;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.P12BinaryWireCodec.FieldSpec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.PvpMatchViews.ChannelView;
import org.jfzr.pvp.PvpMatchViews.InviteCandidate;
import org.jfzr.pvp.PvpMatchViews.RoomListEntry;
import org.jfzr.pvp.PvpMatchViews.RoomMemberView;
import org.jfzr.pvp.PvpMatchViews.RoomSnapshot;

final class PvpRoomWire {
  private PvpRoomWire() {}

  static void populateRoomInfo(RoomSnapshot room, Map<String, Object> overrides) {
    if (room == null) {
      return;
    }
    int joinCount = room.members().size();
    int totalCount = Math.max(joinCount, room.openCapacity());
    String realMap = room.realMapId() == null || room.realMapId().isBlank()
        ? room.mapId() : room.realMapId();
    overrides.put("RoomSerial", room.roomSerial());
    overrides.put("RoomNumber", (long) room.roomSerial());
    overrides.put("RoomName", room.roomName());
    overrides.put("IsSecret", room.isSecret());
    overrides.put("IsPlaying", room.isPlaying());
    overrides.put("RequestEntry", false);
    overrides.put("RedTeamScore", (long) room.redScore());
    overrides.put("BlueTeamScore", (long) room.blueScore());
    overrides.put("BattleType", room.battleType());
    overrides.put("FightEndScore", (long) room.fightEndScore());
    overrides.put("RoomMaxPlayerCount", (long) room.maxPlayers());
    overrides.put("RoomMaxTeamPlayerCount", (long) Math.max(1, room.maxPlayers() / 2));
    overrides.put("JoinPlayerCount", (long) joinCount);
    overrides.put("TotalPlayerCount", (long) totalCount);
    overrides.put("IsRankGame", room.isRanked());
    overrides.put("RankLimitLow", (long) room.rankLimitLow());
    overrides.put("RankLimitHigh", (long) room.rankLimitHigh());
    overrides.put("MapId", room.mapId());
    overrides.put("RealMapId", realMap);
    overrides.put("PlayerList", encodePlayerList(room));
    overrides.put("PlayerId", room.hostName());
  }

  static ContainerPayload encodePlayerList(RoomSnapshot room) {
    List<byte[]> items = new ArrayList<>(room.members().size());
    for (RoomMemberView m : room.members()) {
      PacketWriter w = new PacketWriter();
      w.u32(m.characterId());
      w.bytes(RoleListBuilder.wstr(m.playerName()));
      w.u32(m.team());
      w.u32(Math.max(0, m.slotIndex()));
      w.u32(m.listType());
      w.u8(m.ready() ? 1 : 0);
      w.u8(m.characterId() == room.hostId() ? 1 : 0);
      w.u32(m.score());
      w.u32(m.kills());
      w.u32(m.deaths());
      items.add(w.toByteArray());
    }
    return ContainerPayload.arrayOf(items, PLAYER_INFO_TYPE16);
  }

  static Packet encodeRoomListAppending(List<RoomListEntry> rooms, boolean isFirstPacket) {
    List<byte[]> items = new ArrayList<>(rooms.size());
    for (RoomListEntry r : rooms) {
      PacketWriter w = new PacketWriter();
      w.u32(r.roomSerial());
      w.u32(r.roomSerial());
      w.bytes(RoleListBuilder.wstr(r.roomName()));
      w.u8(r.isSecret() ? 1 : 0);
      w.u8(r.isPlaying() ? 1 : 0);
      w.bytes(RoleListBuilder.wstr(r.battleType()));
      w.bytes(RoleListBuilder.wstr(r.mapId()));
      w.u32(r.fightEndScore());
      w.u32(r.joinPlayerCount());
      w.u32(r.totalPlayerCount());
      w.u32(r.maxPlayers());
      w.u8(r.isRanked() ? 1 : 0);
      items.add(w.toByteArray());
    }
    return P12BinaryWireCodec.encodeS2c(
        PvpMatchService.OP_S2C_ROOM_LIST_APPENDING,
        Map.of(
            "IsFirstPacket", isFirstPacket,
            "RoomList", ContainerPayload.arrayOf(items, ROOM_LIST_ENTRY_TYPE16)));
  }

  static ContainerPayload encodeChannelList(List<ChannelView> channels) {
    List<byte[]> items = new ArrayList<>(channels.size());
    for (ChannelView ch : channels) {
      PacketWriter w = new PacketWriter();
      w.bytes(RoleListBuilder.wstr(ch.channelId()));
      w.u32(ch.channelNumber());
      w.u32(ch.activePlayers());
      w.u32(ch.activeRooms());
      w.u32(ch.maxPlayers());
      items.add(w.toByteArray());
    }
    return ContainerPayload.arrayOf(items, CHANNEL_INFO_TYPE16);
  }

  static ContainerPayload encodeInvitePlayerList(List<InviteCandidate> candidates) {
    List<byte[]> items = new ArrayList<>(candidates.size());
    for (InviteCandidate c : candidates) {
      PacketWriter w = new PacketWriter();
      w.u32(c.characterId());
      w.bytes(RoleListBuilder.wstr(c.playerName()));
      w.u32(c.rating());
      w.u32(c.grade());
      items.add(w.toByteArray());
    }
    return ContainerPayload.arrayOf(items, INVITE_PLAYER_TYPE16);
  }

  static Map<String, Object> decodeTypedFields(List<FieldSpec> fields, byte[] body) {
    PacketReader reader = new PacketReader(body);
    var out = new java.util.LinkedHashMap<String, Object>(fields.size() * 2);
    for (FieldSpec field : fields) {
      Object value = readTypedField(reader, field);
      String key = out.containsKey(field.name()) ? field.indexedKey() : field.name();
      out.put(key, value);
    }
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException("Unread PVP wire bytes remaining=" + reader.remaining());
    }
    return java.util.Collections.unmodifiableMap(out);
  }

  private static Object readTypedField(PacketReader reader, FieldSpec field) {
    return switch (field.type()) {
      case "bool" -> reader.u8() != 0;
      case "u8", "i8" -> reader.u8();
      case "u16", "i16" -> reader.u16();
      case "u32", "i32" -> reader.u32();
      case "u64", "i64" -> reader.u64();
      case "f32" -> Float.intBitsToFloat((int) reader.u32());
      case "f64" -> Double.longBitsToDouble(reader.u64());
      case "wstring" -> readWstr(reader);
      case "string" -> readNarrowString(reader);
      case "vec2f" -> readVec(reader, 2);
      case "vec3f" -> readVec(reader, 3);
      case "vec4f" -> readVec(reader, 4);
      case "date_time" -> {
        if (reader.u16() != field.tag16() || reader.u16() != P12BinaryWireCodec.DATETIME_TYPE_TAG) {
          throw new IllegalArgumentException("DateTime header mismatch: " + field.name());
        }
        yield reader.u64();
      }
      case "struct_hdr" -> {
        int tag = reader.u16();
        int type = reader.u16();
        if (tag != field.tag16() || type != field.type16()) {
          throw new IllegalArgumentException("Struct header mismatch: " + field.name());
        }
        yield tag + ":" + type;
      }
      case "map" -> {
        if (reader.u16() != field.tag16() || reader.u16() != P12BinaryWireCodec.MAP_TYPE_TAG) {
          throw new IllegalArgumentException("Map header mismatch: " + field.name());
        }
        long count = reader.u32();
        if (count > 0L) {
          throw new IllegalArgumentException("Unexpected non-empty map in PVP reply: " + field.name());
        }
        yield count;
      }
      case "array" -> readTypedArray(reader, field);
      default -> throw new IllegalArgumentException("Unsupported PVP field type: " + field.type());
    };
  }

  private static List<Map<String, Object>> readTypedArray(PacketReader reader, FieldSpec field) {
    if (reader.u16() != field.tag16() || reader.u16() != P12BinaryWireCodec.ARRAY_TYPE_TAG) {
      throw new IllegalArgumentException("Array header mismatch: " + field.name());
    }
    int count = (int) reader.u32();
    List<Map<String, Object>> list = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      if (reader.u16() != P12BinaryWireCodec.itemTag16(i)) {
        throw new IllegalArgumentException("Array item tag mismatch at " + i);
      }
      int elemType = reader.u16();
      list.add(readTypedElement(reader, field.name(), elemType));
    }
    return List.copyOf(list);
  }

  private static Map<String, Object> readTypedElement(
      PacketReader reader, String fieldName, int elemType) {
    if (elemType == CHANNEL_INFO_TYPE16) {
      return Map.of(
          "ChannelId", readWstr(reader),
          "ChannelNumber", reader.u32(),
          "ActivePlayers", reader.u32(),
          "ActiveRooms", reader.u32(),
          "MaxPlayers", reader.u32());
    }
    if (elemType == ROOM_LIST_ENTRY_TYPE16) {
      var m = new java.util.LinkedHashMap<String, Object>();
      m.put("RoomSerial", reader.u32());
      m.put("RoomNumber", reader.u32());
      m.put("RoomName", readWstr(reader));
      m.put("IsSecret", reader.u8() != 0);
      m.put("IsPlaying", reader.u8() != 0);
      m.put("BattleType", readWstr(reader));
      m.put("MapId", readWstr(reader));
      m.put("FightEndScore", reader.u32());
      m.put("JoinPlayerCount", reader.u32());
      m.put("TotalPlayerCount", reader.u32());
      m.put("RoomMaxPlayerCount", reader.u32());
      m.put("IsRankGame", reader.u8() != 0);
      return m;
    }
    if (elemType == PLAYER_INFO_TYPE16) {
      var m = new java.util.LinkedHashMap<String, Object>();
      m.put("CharacterId", reader.u32());
      m.put("PlayerName", readWstr(reader));
      m.put("Team", reader.u32());
      m.put("SlotIndex", reader.u32());
      m.put("ListType", reader.u32());
      m.put("IsReady", reader.u8() != 0);
      m.put("IsHost", reader.u8() != 0);
      m.put("Score", reader.u32());
      m.put("Kills", reader.u32());
      m.put("Deaths", reader.u32());
      return m;
    }
    if (elemType == INVITE_PLAYER_TYPE16) {
      return Map.of(
          "CharacterId", reader.u32(),
          "PlayerName", readWstr(reader),
          "Rating", reader.u32(),
          "Grade", reader.u32());
    }
    throw new IllegalArgumentException("Unknown PVP array element type: " + elemType);
  }

  private static String readWstr(PacketReader reader) {
    int units = reader.u16();
    if (units < 1 || units * 2 > reader.remaining()) {
      throw new IllegalArgumentException("Invalid wstring length: " + units);
    }
    byte[] raw = reader.bytes(units * 2);
    return new String(raw, 0, raw.length - 2, java.nio.charset.StandardCharsets.UTF_16LE);
  }

  private static String readNarrowString(PacketReader reader) {
    int count = reader.u16();
    if (count < 1 || count > reader.remaining()) {
      throw new IllegalArgumentException("Invalid narrow string length: " + count);
    }
    byte[] raw = reader.bytes(count);
    return new String(raw, 0, raw.length - 1, java.nio.charset.StandardCharsets.ISO_8859_1);
  }

  private static List<Float> readVec(PacketReader reader, int dims) {
    List<Float> vals = new ArrayList<>(dims);
    for (int i = 0; i < dims; i++) {
      vals.add(Float.intBitsToFloat((int) reader.u32()));
    }
    return List.copyOf(vals);
  }
}
