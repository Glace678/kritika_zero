// 【模块职责】处理成员断线或离开、转交房主及查询顺序。
// 【入口】PartyMiniGameService；以下方法供同包对应业务共享。
// 【不变量】角色序始终按数据库原升序；提交后再移出在线房间。
// 【复核】实跑双人走棋、超时和重开 SQLite 的计分与钱包核对。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

final class PartyMiniGameRoster {
  private PartyMiniGameRoster() {}

  private record DisconnectOutcome(
      long matchId, String state, String playerName, int nextActorId, boolean closedEarly) {}

  static boolean kickPlayer(P12WaveStateDao dao, long matchId, int targetCharacterId) {
    if (dao == null || targetCharacterId <= 0) {
      return false;
    }
    DisconnectOutcome outcome =
        dao.runAtomic(true, conn -> removePlayerAtomic(conn, matchId, targetCharacterId));
    if (outcome == null) {
      return false;
    }
    publishPlayerRemoved(outcome, targetCharacterId, true);
    return true;
  }

  static void onDisconnect(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return;
    }
    DisconnectOutcome outcome =
        dao.runAtomic(true, conn -> removePlayerAtomic(conn, 0L, characterId));
    publishPlayerRemoved(outcome, characterId, false);
  }

  private static DisconnectOutcome removePlayerAtomic(
      Connection conn, long requiredMatchId, int characterId) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "minigame_match")
        || !PvpMatchService.hasTable(conn, "minigame_player")) {
      return null;
    }
    long matchId = 0L;
    String state = "";
    int activeActorId = 0;
    int hostId = 0;
    String playerName = "";
    String sql = requiredMatchId > 0L
        ? "SELECT m.match_id, m.state, m.active_actor_id, m.host_id, p.player_name "
            + "FROM minigame_match m JOIN minigame_player p ON p.match_id=m.match_id "
            + "WHERE p.character_id=? AND m.match_id=? AND m.state<>'ENDED' LIMIT 1"
        : "SELECT m.match_id, m.state, m.active_actor_id, m.host_id, p.player_name "
            + "FROM minigame_match m JOIN minigame_player p ON p.match_id=m.match_id "
            + "WHERE p.character_id=? AND m.state<>'ENDED' ORDER BY m.match_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      if (requiredMatchId > 0L) {
        ps.setLong(2, requiredMatchId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        matchId = rs.getLong(1);
        state = rs.getString(2);
        activeActorId = rs.getInt(3);
        hostId = rs.getInt(4);
        playerName = rs.getString(5);
      }
    }
    try (PreparedStatement del = conn.prepareStatement(
        "DELETE FROM minigame_player WHERE match_id=? AND character_id=?")) {
      del.setLong(1, matchId);
      del.setInt(2, characterId);
      del.executeUpdate();
    }
    return finalizePlayerRemovalAtomic(
        conn, matchId, state, activeActorId, hostId, characterId, playerName);
  }

  private static DisconnectOutcome finalizePlayerRemovalAtomic(
      Connection conn, long matchId, String state, int activeActorId, int hostId,
      int characterId, String playerName) throws SQLException {
    List<Integer> remaining = loadRemainingPlayerIds(conn, matchId);
    long now = PartyMiniGameService.nowMillis();
    if ("LOBBY".equals(state)) {
      if (remaining.isEmpty()) {
        PartyMiniGameSettlement.closeWithoutRewards(conn, matchId, now);
        PartyMiniGameService.unregisterPlayerSerial(matchId, characterId, true);
        return new DisconnectOutcome(matchId, state, playerName, 0, true);
      }
      PartyMiniGameService.unregisterPlayerSerial(matchId, characterId, false);
      if (hostId == characterId) {
        transferMatchHost(conn, matchId, remaining.getFirst());
      }
      return new DisconnectOutcome(matchId, state, playerName, 0, false);
    }
    if ("PLAYING".equals(state)) {
      if (remaining.size() < 2) {
        PartyMiniGameSettlement.closeWithoutRewards(conn, matchId, now);
        PartyMiniGameService.unregisterPlayerSerial(matchId, characterId, true);
        return new DisconnectOutcome(matchId, state, playerName, 0, true);
      }
      PartyMiniGameService.unregisterPlayerSerial(matchId, characterId, false);
      if (hostId == characterId) {
        transferMatchHost(conn, matchId, remaining.getFirst());
      }
      int nextActor = activeActorId;
      if (activeActorId == characterId) {
        nextActor = selectNextActor(remaining, characterId);
        try (PreparedStatement up = conn.prepareStatement(
            "UPDATE minigame_match SET active_actor_id=?, turn_started_at=? WHERE match_id=?")) {
          up.setInt(1, nextActor);
          up.setLong(2, now);
          up.setLong(3, matchId);
          up.executeUpdate();
        }
      }
      return new DisconnectOutcome(matchId, state, playerName, nextActor, false);
    }
    return new DisconnectOutcome(matchId, state, playerName, 0, false);
  }

  private static void publishPlayerRemoved(
      DisconnectOutcome outcome, int characterId, boolean sendKick) {
    if (outcome == null) {
      return;
    }
    Session removedSession = PartyMiniGameBroadcaster.unregister(outcome.matchId(), characterId);
    if (sendKick && removedSession != null) {
      PartyMiniGameBroadcaster.sendSafe(removedSession, PartyMiniGameBroadcaster.encodeKick());
    }
    int departedSerial = PartyMiniGameBroadcaster.resolveSerialFromSession(removedSession, characterId);
    int nextActorSerial = outcome.nextActorId() > 0
        ? PartyMiniGameBroadcaster.resolveSerial(outcome.matchId(), outcome.nextActorId())
        : 0;
    Packet leavePush =
        PartyMiniGameBroadcaster.encodeLeave(outcome.playerName(), departedSerial, nextActorSerial);
    if (outcome.closedEarly()) {
      Map<Integer, Session> remaining = PartyMiniGameBroadcaster.clearRoom(outcome.matchId());
      PartyMiniGameBroadcaster.deliverToMap(remaining, 0, leavePush);
      if ("PLAYING".equals(outcome.state()) && !remaining.isEmpty()) {
        Packet endPush =
            PartyMiniGameBroadcaster.encodeEnd(PartyMiniGameBroadcaster.END_TYPE_EARLY_CLOSE);
        PartyMiniGameBroadcaster.deliverToMap(remaining, 0, endPush);
      }
      return;
    }
    PartyMiniGameBroadcaster.broadcastToAll(outcome.matchId(), leavePush);
  }

  static List<Integer> loadRemainingPlayerIds(Connection conn, long matchId) throws SQLException {
    List<Integer> ids = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT character_id FROM minigame_player WHERE match_id=? ORDER BY character_id ASC")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          ids.add(rs.getInt(1));
        }
      }
    }
    return ids;
  }

  static void transferMatchHost(Connection conn, long matchId, int newHostId)
      throws SQLException {
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE minigame_match SET host_id=? WHERE match_id=? AND state IN ('LOBBY','PLAYING')")) {
      up.setInt(1, newHostId);
      up.setLong(2, matchId);
      up.executeUpdate();
    }
  }

  private static int selectNextActor(List<Integer> remaining, int departedId) {
    for (int id : remaining) {
      if (id > departedId) {
        return id;
      }
    }
    return remaining.getFirst();
  }
}
