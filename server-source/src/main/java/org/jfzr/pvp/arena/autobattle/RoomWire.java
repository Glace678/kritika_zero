/* 【模块职责】序列化房间列表和已选择的棋盘坐标，不为缺席的对手生成角色。
 * 【上游入口与下游输出】0x4921 → 0x94EB，0x3208 → 0x7358；使用 P12BinaryWireCodec 容器头。
 * 【线程模型与不变量】在房间事务内生成不可变快照；坐标按 x、y 排序，空席位只含空 ID 和零级。
 * 【安全修改指南（供人类与轻量 AI 阅读）】对照 RoomInfo 与 PlayerInfo 的序列化布局，运行 ZenithSocialRegression。
 */

package org.jfzr.pvp.arena.autobattle;

import static org.jfzr.social.community.SocialBody.require;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.social.community.SocialBody;

final class RoomWire {
  static final int MAX_PAGE_SIZE = 50;
  private static final int ROOM_TAG = OpcodeHash.hash16(
      "Apple::Protocol::FromServer::AutoBattleSystem::GetRoomList::RoomInfo");
  private static final int PLAYER_TAG = OpcodeHash.hash16("Apple::AutoBattle::PlayerInfo");
  private static final int PAIR_TAG = OpcodeHash.hash16("pair");
  private static final int FRAME_LIMIT = FrameCodec.MAX_FRAME_U16 - FrameCodec.HEADER_LEN;
  private static final int HEADER_SIZE = 20;
  private static final int ITEM_HEADER_SIZE = 4;

  private RoomWire() {}

  static void listReadOnly(Connection connection, SocialBody body, Map<String, Object> reply)
      throws SQLException {
    listReadOnly(connection, body, reply, FRAME_LIMIT);
  }

  static void listReadOnly(
      Connection connection, SocialBody body, Map<String, Object> reply, int frameLimit)
      throws SQLException {
    int page = body.positive();
    int size = body.positive();
    int mode = body.number();
    boolean all = body.bit();
    body.done();
    require(mode == 0 && size <= MAX_PAGE_SIZE, "unsupported free room filter");
    if (!RoomSql.hasRoomSchema(connection)) {
      require(page == 1, "page out of bounds");
      reply.put("MaxPageCount", 0L);
      reply.put("CurrentPageCount", 0);
      reply.put("RoomInfos", ContainerPayload.arrayOf(List.of(), ROOM_TAG));
      return;
    }
    int count = RoomSql.countPublicRooms(connection, all);
    long pageCount = ((long) count + size - 1) / size;
    require(page == 1 || page <= pageCount, "page out of bounds");
    List<RoomSql.Room> rooms = count == 0
        ? List.of()
        : RoomSql.listPublicRooms(connection, all, size, (long) (page - 1) * size);
    List<byte[]> records = encodeRooms(rooms, frameLimit);
    reply.put("MaxPageCount", pageCount);
    reply.put("CurrentPageCount", count == 0 ? 0 : page);
    reply.put("RoomInfos", ContainerPayload.arrayOf(records, ROOM_TAG));
  }

  static List<byte[]> encodeRooms(List<RoomSql.Room> rooms, int frameLimit) {
    List<byte[]> records = new ArrayList<>();
    int length = HEADER_SIZE;
    for (RoomSql.Room room : rooms) {
      byte[] entry = encode(room);
      int entryBytes = ITEM_HEADER_SIZE + entry.length;
      if (length + entryBytes > frameLimit) {
        break;
      }
      length += entryBytes;
      records.add(entry);
    }
    return records;
  }

  private static byte[] encode(RoomSql.Room room) {
    PacketWriter writer = new PacketWriter();
    writer.u8(0).u8(isPlaying(room) ? 1 : 0).u32(room.number()).u32(room.cost());
    writer.bytes(RoleListBuilder.wstr(room.title())).bytes(RoleListBuilder.wstr(room.stage()));
    player(writer, "RedTeam", room.seats().getFirst());
    player(writer, "BlueTeam", room.seats().size() == 2 ? room.guest() : null);
    return writer.toByteArray();
  }

  private static boolean isPlaying(RoomSql.Room room) {
    if (room.phase() != null && !RoomSql.PHASE_LOBBY.equals(room.phase())) {
      return true;
    }
    for (RoomSql.Seat seat : room.seats()) {
      if ("LOCKED".equals(seat.state()) || "POSITIONED".equals(seat.state())) {
        return true;
      }
    }
    return false;
  }

  private static void player(PacketWriter writer, String team, RoomSql.Seat seat) {
    writer.fieldTag(team).u16(PLAYER_TAG);
    if (seat == null) {
      writer.bytes(RoleListBuilder.wstr("")).u32(0);
      return;
    }
    writer.bytes(RoleListBuilder.wstr(seat.name())).u32(seat.level());
  }

  static ContainerPayload positions(List<CardSelection.Placement> cards) {
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>();
    for (CardSelection.Placement card : cards) {
      byte[] position = new PacketWriter().u32(card.x()).u32(card.y()).toByteArray();
      entries.add(Map.entry(position, RoleListBuilder.wstr(card.cardId())));
    }
    return ContainerPayload.mapOf(entries, PAIR_TAG, 0);
  }
}
