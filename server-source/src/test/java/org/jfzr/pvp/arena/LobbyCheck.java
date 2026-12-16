/*
 * 【模块职责】在空白临时库验证大厅只更新房态、排位查询不建房、不累计胜负、不回写过期分。
 * 【上游入口与下游输出】通过服务端正式业务分派、真实编码和独立 SQL 回读核实，不打开玩家库。
 * 【线程模型与不变量】同一角色用两次独立数据库连接；每次读取前等批写入结束，另设第二角色反例。
 * 【安全修改指南（供人类与轻量 AI 阅读）】五种房态均不能算作赛果；已有分数、胜负与更新时间分开比较。
 */
package org.jfzr.pvp.arena;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.session.Session;

public final class LobbyCheck {
  private static final int OWNER = 15201;

  private record Stats(int rating, int wins, int losses, String status, long modified) {}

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
    String query = "SELECT rating, wins, losses, room_state, updated_at FROM p12_pvp_match WHERE character_id=?";
    try (Connection read = db.open(); PreparedStatement sql = read.prepareStatement(query)) {
      sql.setInt(1, owner);
      try (ResultSet rows = sql.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new Stats(rows.getInt(1), rows.getInt(2), rows.getInt(3), rows.getString(4), rows.getLong(5));
      }
    }
  }

  private static Map<String, Object> send(Database db, Session session, int operation) {
    var sink = new ArrayList<Packet>();
    check(P12WaveRouter.dispatch(db, session, new Packet(operation, new byte[0]), sink::add), "unhandled");
    P12WaveRouter.flushBatchEngine(db);
    check(sink.size() == 1, "expected one response");
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(operation), sink.getFirst().body());
  }

  private static void observe(Database db, Session session, int rating) throws Exception {
    int id = session.characterId();
    Stats before = stats(db, id);
    String state = P12SocialService.currentPvpRoomState(id);
    var decoded = send(db, session, P12SocialService.OP_PVP_RANK_LIST);
    check(((Number) decoded.get("BattlePoint")).intValue() == rating, "rank point mismatch");
    check(((Number) decoded.get("BattlePointOnline")).intValue() == rating, "online point mismatch");
    check(java.util.Objects.equals(stats(db, id), before), "query altered score or room state");
    check(P12SocialService.currentPvpRoomState(id).equals(state), "query mutated cached state");
  }

  private static void preexistingScore(Database db) throws Exception {
    String seed = "UPDATE p12_pvp_match SET rating=1784,wins=12,losses=3 WHERE character_id=?";
    try (Connection write = db.open(); PreparedStatement sql = write.prepareStatement(seed)) {
      sql.setInt(1, OWNER);
      check(sql.executeUpdate() == 1, "no score to replace");
    }
  }

  private static void retained(Stats score) {
    check(score.rating() == 1784 && score.wins() == 12 && score.losses() == 3, "changed settled score");
  }

  private static void verify(Database db) throws Exception {
    Session owner = player(OWNER);
    send(db, owner, P12SocialService.OP_PVP_CREATE_ROOM);
    Stats initial = stats(db, OWNER);
    System.out.println("new room: " + initial);
    check(initial.wins() == 0 && initial.losses() == 0, "opening a room granted a result");
    check(initial.rating() == 1500 && initial.status().equals("ROOM_WAITING"), "wrong new-room state");
    observe(db, owner, 1500);
    observe(db, player(OWNER + 1), 1500);
    preexistingScore(db);
    int[] operations = {P12SocialService.OP_PVP_CREATE_ROOM, P12SocialService.OP_PVP_JOIN_ROOM,
        P12SocialService.OP_PVP_KICK, P12SocialService.OP_PVP_JOIN_ROOM};
    for (int op : operations) {
      send(db, owner, op);
      retained(stats(db, OWNER));
      observe(db, owner, 1784);
    }
    check(stats(db, OWNER).status().equals("ROOM_JOINED"), "room update was lost");
    check(stats(db, OWNER + 1) == null, "query inserted a second room");
  }

  private static void close(Database db) throws Exception {
    P12WaveRouter.shutdownBatchEngine(db);
    db.close();
  }

  public static void main(String[] args) throws Exception {
    Path file = Files.createTempDirectory("practice-room-").resolve("isolated.sqlite");
    Database db = new Database(file.toString());
    try {
      verify(db);
    } finally {
      close(db);
    }
    Database again = new Database(file.toString());
    try {
      observe(again, player(OWNER), 1784);
      retained(stats(again, OWNER));
      System.out.println("PVP lobby account isolation, room, rank and reconnect verified");
    } finally {
      close(again);
    }
  }
}
