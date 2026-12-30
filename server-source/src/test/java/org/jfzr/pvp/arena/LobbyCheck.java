/* 【模块职责】用隔离数据库确认训练房成员、准备状态与排位积分各自独立。
 * 【上游入口与下游输出】经正式业务路由编解码，再由独立 SQL 连接回读当前生产表。
 * 【线程模型与不变量】房间操作不发赛果，读榜不创角色，同一编号可以存在于两个独立世界。
 * 【安全修改指南（供人类与轻量 AI 阅读）】只创建自带的临时库，不使用玩家库或历史镜像表。
 */
package org.jfzr.pvp.arena;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.session.Session;

public final class LobbyCheck {
  private static final int OWNER = 15201;
  private static final byte[] EMPTY = new byte[0];

  private record Stats(int rating, int wins, int losses, long modified) {}
  private record Place(int room, int team, int seat, boolean ready) {}

  private static void check(boolean condition, String why) {
    if (!condition) {
      throw new AssertionError(why);
    }
  }

  private static Session player(int id) {
    Session session = new Session("lobby-" + id, null, null);
    session.characterId(id);
    session.playerSerial(id + 45000);
    session.account("Test" + id);
    return session;
  }

  private static Stats stats(Database db, int owner) throws Exception {
    String query = "SELECT rating,wins,losses,updated_at FROM pvp_player_rating WHERE character_id=?";
    try (Connection read = db.open(); PreparedStatement sql = read.prepareStatement(query)) {
      sql.setInt(1, owner);
      try (ResultSet rows = sql.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new Stats(rows.getInt(1), rows.getInt(2), rows.getInt(3), rows.getLong(4));
      }
    }
  }

  private static Place place(Database db, int owner) throws Exception {
    String query = "SELECT r.room_serial,m.team,m.slot_index,m.is_ready FROM pvp_room r "
        + "JOIN pvp_room_member m ON m.room_serial=r.room_serial "
        + "WHERE m.character_id=? AND r.state<>'SETTLED' ORDER BY r.room_serial DESC LIMIT 1";
    try (Connection read = db.open(); PreparedStatement sql = read.prepareStatement(query)) {
      sql.setInt(1, owner);
      try (ResultSet rows = sql.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new Place(rows.getInt(1), rows.getInt(2), rows.getInt(3), rows.getInt(4) != 0);
      }
    }
  }

  private static Map<String, Object> send(Database db, Session session, int operation, byte[] body) {
    var replies = new ArrayList<Packet>();
    check(P12WaveRouter.dispatch(db, session, new Packet(operation, body), replies::add), "unhandled");
    P12WaveRouter.flushBatchEngine(db);
    var route = P12BinaryWireCodec.route(operation);
    if (!route.emitsReply()) {
      check(replies.isEmpty(), "state-only operation emitted a reply");
      return Map.of();
    }
    check(replies.size() == 1, "expected one response");
    if (operation == PvpMatchService.OP_RANK_LIST) {
      return decodePvpRankList(route, replies.getFirst().body());
    }
    return P12BinaryWireCodec.decodeReply(route, replies.getFirst().body());
  }

  private static Map<String, Object> decodePvpRankList(
      P12BinaryWireCodec.RouteSchema route, byte[] body) {
    var reader = new org.jfzr.protocol.PacketReader(body);
    var decoded = new java.util.LinkedHashMap<String, Object>();
    for (var field : route.fields()) {
      Object val = switch (field.type()) {
        case "i32", "u32" -> reader.u32();
        case "struct_hdr" -> {
          check(reader.u16() == field.tag16() && reader.u16() == field.type16(), "struct hdr");
          yield field.tag16() + ":" + field.type16();
        }
        case "date_time" -> {
          check(reader.u16() == field.tag16() && reader.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG, "dt");
          yield reader.u64();
        }
        case "array" -> readPvpRankArray(reader, field);
        case "map" -> readPvpRecordMap(reader, field);
        default -> throw new IllegalArgumentException("Unexpected field: " + field.type());
      };
      decoded.put(field.name(), val);
    }
    check(reader.remaining() == 0, "unread bytes in 0x180A: " + reader.remaining());
    return decoded;
  }

  private static int readPvpRankArray(
      org.jfzr.protocol.PacketReader reader, P12BinaryWireCodec.FieldSpec field) {
    check(reader.u16() == field.tag16() && reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "arr hdr");
    int count = (int) reader.u32();
    for (int i = 0; i < count; i++) {
      check(reader.u16() == P12BinaryWireCodec.itemTag16(i), "item tag");
      check(reader.u16() == org.jfzr.pvp.RankingWireEncoder.PVP_RANK_TYPE16, "item type16");
      reader.u32();
      reader.u64();
      int units = reader.u16();
      reader.bytes(units * 2);
      reader.u32();
      reader.u32();
      reader.u32();
      reader.u32();
      reader.u32();
      reader.u32();
    }
    return count;
  }

  private static int readPvpRecordMap(
      org.jfzr.protocol.PacketReader reader, P12BinaryWireCodec.FieldSpec field) {
    check(reader.u16() == field.tag16() && reader.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "map hdr");
    int count = (int) reader.u32();
    for (int i = 0; i < count; i++) {
      reader.u32();
      check(reader.u16() == P12BinaryWireCodec.mapValueTag16(i), "val tag");
      check(reader.u16() == org.jfzr.pvp.RankingWireEncoder.PVP_RECORD_VALUE_TYPE16, "val type16");
      reader.u32();
      reader.u32();
    }
    return count;
  }

  private static void observe(Database db, Session session, int rating) throws Exception {
    int id = session.characterId();
    Stats previous = stats(db, id);
    Place member = place(db, id);
    var decoded = send(db, session, PvpMatchService.OP_RANK_LIST, EMPTY);
    check(((Number) decoded.get("BattlePoint")).intValue() == rating, "rank point mismatch: " + decoded);
    check(((Number) decoded.get("BattlePointOnline")).intValue() == rating, "online rank mismatch");
    check(Objects.equals(stats(db, id), previous), "rank lookup wrote a score or timestamp");
    check(Objects.equals(place(db, id), member), "rank lookup changed room membership");
  }

  private static void seedSettledScore(Database db) throws Exception {
    String change = "UPDATE pvp_player_rating SET rating=1784,wins=12,losses=3 WHERE character_id=?";
    try (Connection write = db.open(); PreparedStatement sql = write.prepareStatement(change)) {
      sql.setInt(1, OWNER);
      check(sql.executeUpdate() == 1, "no score to seed");
    }
  }

  private static void verifyPlayers(Database db) throws Exception {
    Session owner = player(OWNER);
    Session guest = player(OWNER + 1);
    send(db, owner, PvpMatchService.OP_CREATE_ROOM, EMPTY);
    Stats initial = stats(db, OWNER);
    Place host = place(db, OWNER);
    check(initial.rating() == 1500 && initial.wins() == 0 && initial.losses() == 0, "opening granted a result");
    check(host != null && host.seat() == 0 && !host.ready(), "no new waiting room");
    observe(db, owner, 1500);
    observe(db, guest, 0);
    check(stats(db, OWNER + 1) == null && place(db, OWNER + 1) == null, "read created a player");
    seedSettledScore(db);
    Stats saved = stats(db, OWNER);
    send(db, guest, PvpMatchService.OP_JOIN_ROOM, new PacketWriter().u32(host.room()).toByteArray());
    Place visitor = place(db, OWNER + 1);
    check(visitor.room() == host.room() && visitor.seat() != host.seat(), "guest failed to join");
    send(db, owner, PvpMatchService.OP_READY, EMPTY);
    check(place(db, OWNER).ready() && !place(db, OWNER + 1).ready(), "ready changed the wrong player");
    send(db, guest, PvpMatchService.OP_LEAVE_ROOM, EMPTY);
    check(place(db, OWNER + 1) == null && place(db, OWNER).ready(), "leave changed the wrong player");
    observe(db, owner, 1784);
    check(saved.equals(stats(db, OWNER)), "lobby action changed settled scores");
  }

  private static void belowFirstPage(Database db) throws Exception {
    String seed = "INSERT INTO pvp_player_rating(character_id,player_name,rating,wins,updated_at) "
        + "VALUES(?, 'top page fixture', 2500, 100, 1)";
    try (Connection write = db.open(); PreparedStatement insert = write.prepareStatement(seed)) {
      write.setAutoCommit(false);
      for (int i = 0; i < 101; i++) {
        insert.setInt(1, OWNER + 100 + i);
        insert.addBatch();
      }
      insert.executeBatch();
      write.commit();
    }
    observe(db, player(OWNER), 1784);
    var capped = send(db, player(OWNER), PvpMatchService.OP_RANK_LIST, EMPTY);
    check(((Number) capped.get("ListCount")).intValue() == 100, "uncapped rank page");
    check(((Number) capped.get("PvpGradeNumber")).intValue() == 4, "no personal grade below page one");
    observe(db, player(OWNER + 2), 0);
  }

  private static void independentWorld(Database original, Path file) throws Exception {
    Database other = new Database(file.toString());
    try {
      send(other, player(OWNER), PvpMatchService.OP_CREATE_ROOM, EMPTY);
      observe(other, player(OWNER), 1500);
      check(!place(other, OWNER).ready() && place(original, OWNER).ready(), "worlds share room state");
      observe(original, player(OWNER), 1784);
    } finally {
      close(other);
    }
  }

  private static void close(Database db) throws Exception {
    P12WaveRouter.shutdownBatchEngine(db);
    db.close();
  }

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("practice-room-");
    Path file = root.resolve("isolated.sqlite");
    Database db = new Database(file.toString());
    try {
      verifyPlayers(db);
      belowFirstPage(db);
      independentWorld(db, root.resolve("other.sqlite"));
    } finally {
      close(db);
    }
    Database reopened = new Database(file.toString());
    try {
      observe(reopened, player(OWNER), 1784);
      var saved = stats(reopened, OWNER);
      check(saved.wins() == 12 && saved.losses() == 3 && place(reopened, OWNER).ready(), "reconnect lost state");
      System.out.println("PVP lobby persisted rank and room, two worlds and reconnect verified");
    } finally {
      close(reopened);
    }
  }
}
