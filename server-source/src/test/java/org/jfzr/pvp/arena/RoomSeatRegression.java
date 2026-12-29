/* 【模块职责】使用普通组房、入/退房、准备和结算的生产路径验证座位所有权。
 * 【上下游】PhaseEPvpRaidRegression 的隔离 SQLite；用独立 SQL 检查团队、座位、准备和人数。
 * 【不变量】重复入房不改已有座位；离队留下的座位可复用；已结算房间不接纳新成员。
 * 【修改指南】增加新案例时保持其他用例的排行和空库口径不受影响。
 */
package org.jfzr.pvp.arena;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.session.Session;

public final class RoomSeatRegression {
  private RoomSeatRegression() {}

  private record Seat(int team, int slot, boolean ready) {}

  private static Object send(P12WaveStateDao dao, int id, int op, byte[] fields) {
    var actor = new Session("seats-" + id, null, null);
    actor.characterId(id);
    actor.account("Seated" + id);
    var output = new HashMap<String, Object>();
    PvpMatchService.handlePacket(dao, id, actor, new Packet(op, fields), output);
    return output.get("Result");
  }

  private static boolean join(P12WaveStateDao dao, int room, int owner) {
    var roomNumber = new PacketWriter().u32(room).toByteArray();
    return "OK".equals(send(dao, owner, PvpMatchService.OP_JOIN_ROOM, roomNumber));
  }

  private static Seat seat(P12WaveStateDao dao, int room, int id) throws Exception {
    String sql = "SELECT team,slot_index,is_ready FROM pvp_room_member WHERE room_serial=? AND character_id=?";
    try (var conn = dao.database().open(); var query = conn.prepareStatement(sql)) {
      query.setInt(1, room);
      query.setInt(2, id);
      try (var row = query.executeQuery()) {
        return row.next() ? new Seat(row.getInt(1), row.getInt(2), row.getBoolean(3)) : null;
      }
    }
  }

  private static void expect(List<String> failures, boolean ok, String label) {
    if (!ok) {
      failures.add(label);
    }
  }

  private static int awardedWinner(P12WaveStateDao dao, int room) throws Exception {
    String sql = "SELECT winner_id FROM pvp_match_history WHERE room_serial=?";
    try (var conn = dao.database().open(); var query = conn.prepareStatement(sql)) {
      query.setInt(1, room);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return 0;
        }
        int winner = rows.getInt(1);
        if (rows.next()) {
          throw new AssertionError("one forfeit recorded twice");
        }
        return winner;
      }
    }
  }

  private static void teamForfeit(P12WaveStateDao dao) throws Exception {
    int host = 7301, teammate = 7299, opponent = 7304;
    int room = PvpMatchService.createRoom(dao, host, "Host", "Teams", "PARTY", "Arena01", 4, 3, false);
    boolean sameSide = PvpMatchService.joinRoom(dao, room, teammate, "Teammate", 1);
    boolean otherSide = PvpMatchService.joinRoom(dao, room, opponent, "Opponent", 2);
    if (!sameSide || !otherSide) {
      throw new AssertionError("failed to form both teams");
    }
    send(dao, teammate, PvpMatchService.OP_READY, new byte[0]);
    send(dao, opponent, PvpMatchService.OP_READY, new byte[0]);
    if (!Integer.valueOf(0).equals(send(dao, host, PvpMatchService.OP_START_PVP, new byte[0]))) {
      throw new AssertionError("host failed to start ready team room");
    }
    if (!Integer.valueOf(0).equals(send(dao, host, PvpMatchService.OP_GIVE_UP, new byte[0]))) {
      throw new AssertionError("first forfeit in PLAYING room failed");
    }
    if (!Integer.valueOf(1).equals(send(dao, host, PvpMatchService.OP_GIVE_UP, new byte[0]))) {
      throw new AssertionError("repeat forfeit after SETTLED did not fail");
    }
    if (awardedWinner(dao, room) != opponent) {
      throw new AssertionError("team forfeit awarded the same side instead of its opponent");
    }
  }

  public static void run(P12WaveStateDao dao) throws Exception {
    int host = 7111, first = 7112, second = 7113, third = 7114, last = 7115;
    int room = PvpMatchService.createRoom(dao, host, "Host", "Seats", "PARTY", "Arena01", 4, 3, false);
    var problems = new ArrayList<String>();
    expect(problems, join(dao, room, first) && join(dao, room, second), "two ordinary joins");
    send(dao, first, PvpMatchService.OP_READY, new byte[0]);
    Seat initial = seat(dao, room, first);
    expect(problems, initial.ready() && initial.slot() == 1, "original ready chair");
    expect(problems, join(dao, room, first) && initial.equals(seat(dao, room, first)),
        "repeat moved a ready member");
    expect(problems, join(dao, room, third), "open last chair");
    expect(problems, !join(dao, room, last), "full room accepted an extra member");
    expect(problems, join(dao, room, first) && initial.equals(seat(dao, room, first)),
        "full room refused or moved an existing member");
    send(dao, second, PvpMatchService.OP_LEAVE_ROOM, new byte[0]);
    expect(problems, seat(dao, room, second) == null && join(dao, room, last), "leave and join");
    Seat replacement = seat(dao, room, last);
    expect(problems, replacement.slot() == 2 && replacement.slot() != seat(dao, room, third).slot(),
        "replacement collided instead of reusing the middle chair");
    send(dao, last, PvpMatchService.OP_LEAVE_ROOM, new byte[0]);
    send(dao, third, PvpMatchService.OP_READY, new byte[0]);
    expect(problems, Integer.valueOf(0).equals(send(dao, host, PvpMatchService.OP_START_PVP, new byte[0])),
        "host failed to start ready four-seat room");
    expect(problems, !join(dao, room, last) && seat(dao, room, last) == null,
        "a PLAYING room accepted a new member");
    PvpMatchService.settleMatch(dao, room, host, first, true);
    expect(problems, !join(dao, room, last) && seat(dao, room, last) == null,
        "a settled room accepted a new member");
    if (!problems.isEmpty()) {
      throw new AssertionError(String.join("; ", problems));
    }
    teamForfeit(dao);
    System.out.println("team forfeit chooses a real opponent; repeat creates no extra result");
    System.out.println("ordinary four-seat room, ready replay, middle vacancy and settled room verified");
  }
}
