/* 【模块职责】持久化免费对战房间、双方席位、卡牌和对旧版会话表的状态投影。
 * 【上游入口与下游输出】AutoBattleRooms 与 CardSelection 经 DAO 的 runAtomic 调用；不触及货币与背包。
 * 【线程模型与不变量】同一事务连接；角色和格子各自唯一。离开与解散清除关联行，不递增通关数。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更级联或约束后重跑 ZenithSocialRegression 的并发与回滚用例。
 */

package org.jfzr.pvp.arena.autobattle;

import static org.jfzr.social.community.SocialBody.require;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import org.jfzr.social.community.CommunityIdentity;

final class RoomSql {
  private static final String ROOMS = """
      CREATE TABLE IF NOT EXISTS p14_auto_room(
        id INTEGER PRIMARY KEY AUTOINCREMENT CHECK(id BETWEEN 1 AND 2147483647),
        title TEXT NOT NULL,stage_id TEXT NOT NULL,owner_id INTEGER NOT NULL UNIQUE,
        cost INTEGER NOT NULL CHECK(cost=0))
      """;
  private static final String SEATS = """
      CREATE TABLE IF NOT EXISTS p14_auto_seat(
        character_id INTEGER PRIMARY KEY,account_id INTEGER NOT NULL,
        room_id INTEGER NOT NULL REFERENCES p14_auto_room(id) ON DELETE CASCADE,
        seat INTEGER NOT NULL CHECK(seat IN(0,1)),state TEXT NOT NULL,
        UNIQUE(room_id,seat),UNIQUE(room_id,account_id))
      """;
  private static final String CARDS = """
      CREATE TABLE IF NOT EXISTS p14_auto_card(
        character_id INTEGER NOT NULL REFERENCES p14_auto_seat(character_id) ON DELETE CASCADE,
        card_id TEXT NOT NULL, pos_x INTEGER NOT NULL, pos_y INTEGER NOT NULL,
        PRIMARY KEY(character_id,card_id),UNIQUE(character_id,pos_x,pos_y))
      """;

  interface Read<T> {
    T row(ResultSet rows) throws SQLException;
  }

  record Seat(int character, long account, String name, int level, String state, boolean owner) {}
  record Room(int number, String stage, String title, int cost, List<Seat> seats) {
    Seat member(CommunityIdentity player) {
      for (Seat seat : seats) {
        if (seat.character == player.characterId() && seat.account == player.accountId()) {
          return seat;
        }
      }
      throw new org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException("not a room member");
    }

    Seat guest() {
      require(seats.size() == 2 && !seats.getLast().owner, "no second player");
      return seats.getLast();
    }
  }

  private final Connection connection;
  private final Map<Integer, String> projection = new HashMap<>();

  Map<Integer, String> changes() {
    return Map.copyOf(projection);
  }

  RoomSql(Connection connection) throws SQLException {
    this.connection = connection;
    try (Statement statement = connection.createStatement()) {
      statement.execute(ROOMS);
      statement.execute(SEATS);
      statement.execute(CARDS);
    }
  }

  void change(String sql, Object... args) throws SQLException {
    require(update(sql, args) == 1, "unmatched room transition");
  }

  int update(String sql, Object... args) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      bind(statement, args);
      return statement.executeUpdate();
    }
  }

  <T> List<T> read(String sql, Read<T> mapper, Object... args) throws SQLException {
    List<T> values = new ArrayList<>();
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      bind(statement, args);
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          values.add(mapper.row(rows));
        }
      }
    }
    return List.copyOf(values);
  }

  private static void bind(PreparedStatement statement, Object[] args) throws SQLException {
    for (int index = 0; index < args.length; index++) {
      statement.setObject(index + 1, args[index]);
    }
  }

  int scalar(String sql, Object... args) throws SQLException {
    var values = read(sql, rows -> rows.getInt(1), args);
    require(values.size() == 1, "unexpected room count");
    return values.getFirst();
  }

  void requireFree(int character) throws SQLException {
    String sql = "SELECT count(*) FROM p14_auto_seat WHERE character_id=?";
    require(scalar(sql, character) == 0, "already seated");
  }

  Room current(CommunityIdentity player) throws SQLException {
    String sql = "SELECT room_id FROM p14_auto_seat WHERE character_id=? AND account_id=?";
    Room room = room(scalar(sql, player.characterId(), player.accountId()));
    room.member(player);
    return room;
  }

  Room room(int number) throws SQLException {
    String members = """
        SELECT s.character_id,s.account_id,ch.name,ch.level,s.state,s.seat FROM p14_auto_seat s
        JOIN game_character ch ON ch.id=s.character_id AND ch.account_id=s.account_id
        WHERE s.room_id=? AND ch.delete_at IS NULL ORDER BY s.seat
        """;
    List<Seat> seats = read(members, rows -> new Seat(rows.getInt(1), rows.getLong(2),
        rows.getString(3), rows.getInt(4), rows.getString(5), rows.getInt(6) == 0), number);
    require(!seats.isEmpty() && seats.getFirst().owner, "no live owner");
    String query = "SELECT stage_id,title,cost FROM p14_auto_room WHERE id=? AND owner_id=?";
    var rooms = read(query, rows -> new Room(number, rows.getString(1), rows.getString(2),
        rows.getInt(3), seats), number, seats.getFirst().character);
    require(rooms.size() == 1, "room identity mismatch");
    return rooms.getFirst();
  }

  void enter(CommunityIdentity player, int number, boolean owner) throws SQLException {
    String sql = """
        INSERT INTO p14_auto_seat(character_id,account_id,room_id,seat,state) VALUES(?,?,?,?,'WAITING')
        ON CONFLICT DO NOTHING
        """;
    change(sql, player.characterId(), player.accountId(), number, owner ? 0 : 1);
  }

  void state(int character, String state) throws SQLException {
    change("UPDATE p14_auto_seat SET state=? WHERE character_id=?", state, character);
  }

  void project(int character, String stage, String status) throws SQLException {
    String sql = """
        INSERT INTO p12_autobattle_session(character_id,stage_id,status,clear_count,updated_at)
        VALUES(?,?,?,COALESCE((SELECT level_value FROM p12_progression_state
          WHERE character_id=? AND state_key='autobattle_clears'),0),?)
        ON CONFLICT(character_id) DO UPDATE SET stage_id=excluded.stage_id,
          status=excluded.status,updated_at=excluded.updated_at
        """;
    change(sql, character, stage, status, character, System.currentTimeMillis());
    projection.put(character, status);
  }

  record SeatSnapshot(int characterId, int roomId, int seat, String state) {}

  record RoomMeta(String stageId, int ownerId) {}

  static SeatSnapshot findSeat(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT room_id, seat, state FROM p14_auto_seat WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new SeatSnapshot(characterId, rs.getInt(1), rs.getInt(2), rs.getString(3));
      }
    }
  }

  static RoomMeta loadRoomMeta(Connection conn, int roomId) throws SQLException {
    String sql = "SELECT stage_id, owner_id FROM p14_auto_room WHERE id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new RoomMeta(rs.getString(1), rs.getInt(2)) : null;
      }
    }
  }

  static List<SeatSnapshot> loadRoomSeats(Connection conn, int roomId) throws SQLException {
    List<SeatSnapshot> out = new ArrayList<>();
    String sql = "SELECT character_id, seat, state FROM p14_auto_seat WHERE room_id=? ORDER BY seat ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new SeatSnapshot(rs.getInt(1), roomId, rs.getInt(2), rs.getString(3)));
        }
      }
    }
    return out;
  }

  static void projectSession(Connection conn, int characterId, String stageId, String status, long now)
      throws SQLException {
    String sql = """
        INSERT INTO p12_autobattle_session(character_id,stage_id,status,clear_count,updated_at)
        VALUES(?,?,?,COALESCE((SELECT level_value FROM p12_progression_state
          WHERE character_id=? AND state_key='autobattle_clears'),0),?)
        ON CONFLICT(character_id) DO UPDATE SET stage_id=excluded.stage_id,
          status=excluded.status,updated_at=excluded.updated_at
        """;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, stageId);
      ps.setString(3, status);
      ps.setInt(4, characterId);
      ps.setLong(5, now);
      ps.executeUpdate();
    }
  }

  static void execUpdate(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      bind(ps, args);
      ps.executeUpdate();
    }
  }
}
