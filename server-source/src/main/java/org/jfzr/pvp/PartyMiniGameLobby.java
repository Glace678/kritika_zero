// 【模块职责】管理匹配、大厅、准备状态与开场。
// 【入口】PartyMiniGameService；以下方法供同包对应业务共享。
// 【不变量】匹配读原真实在线快照，不跨事务缓存房间或成员。
// 【复核】实跑双人走棋、超时和重开 SQLite 的计分与钱包核对。
package org.jfzr.pvp;

import org.jfzr.pvp.PartyMiniGameService.StartMatchResult;
import static org.jfzr.pvp.PartyMiniGameService.DEFAULT_TIME_LIMIT_SEC;
import static org.jfzr.pvp.PartyMiniGameService.MAX_PLAYERS;
import static org.jfzr.pvp.PartyMiniGameService.MIN_PLAYERS;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntPredicate;
import org.jfzr.data.dao.P12WaveStateDao;

final class PartyMiniGameLobby {
  private PartyMiniGameLobby() {}

  static long autoMatch(
      P12WaveStateDao dao, int characterId, String playerName, int modeType) {
    if (dao == null || characterId <= 0) {
      return 0L;
    }
    return dao.runAtomic(true, conn -> {
      PartyMiniGameSchema.ensure(conn);
      long activeMatch = findActiveMatchIdInConn(conn, characterId);
      if (activeMatch > 0L) {
        return activeMatch;
      }
      long now = PartyMiniGameService.nowMillis();
      long accountId = PvpMatchmakingStore.resolveAccountId(conn, characterId);
      if (accountId > 0L && hasSameAccountActiveMatch(conn, characterId, accountId)) {
        return 0L;
      }
      long matchId = findOpenLobby(conn, modeType, accountId);
      if (matchId <= 0L) {
        matchId = createLobby(conn, characterId, modeType, now);
      }
      upsertPlayer(conn, matchId, characterId, playerName, now);
      return matchId;
    });
  }

  private static boolean hasSameAccountActiveMatch(
      Connection conn, int characterId, long accountId) throws SQLException {
    String sql = "SELECT 1 FROM minigame_match m "
        + "JOIN minigame_player p ON p.match_id=m.match_id "
        + "JOIN game_character gc ON gc.id=p.character_id "
        + "WHERE m.state<>'ENDED' AND p.character_id<>? AND gc.account_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setLong(2, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long findOpenLobby(Connection conn, int modeType, long accountId)
      throws SQLException {
    IntPredicate checker = PartyMiniGameService.onlineCheckerSnapshot();
    String sql = accountId > 0L
        ? "SELECT m.match_id FROM minigame_match m WHERE m.state='LOBBY' AND m.mode_type=? "
            + "AND (SELECT COUNT(*) FROM minigame_player p WHERE p.match_id=m.match_id) < ? "
            + "AND NOT EXISTS (SELECT 1 FROM minigame_player p "
            + "JOIN game_character gc ON gc.id=p.character_id "
            + "WHERE p.match_id=m.match_id AND gc.account_id=?) "
            + "ORDER BY m.match_id ASC"
        : "SELECT m.match_id FROM minigame_match m WHERE m.state='LOBBY' AND m.mode_type=? "
            + "AND (SELECT COUNT(*) FROM minigame_player p WHERE p.match_id=m.match_id) < ? "
            + "ORDER BY m.match_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, modeType);
      ps.setInt(2, MAX_PLAYERS);
      if (accountId > 0L) {
        ps.setLong(3, accountId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          long candidateId = rs.getLong(1);
          if (checker == null || hasOnlineMember(conn, candidateId, checker)) {
            return candidateId;
          }
        }
        return 0L;
      }
    }
  }

  private static boolean hasOnlineMember(
      Connection conn, long matchId, IntPredicate checker) throws SQLException {
    for (int memberId : PartyMiniGameRoster.loadRemainingPlayerIds(conn, matchId)) {
      if (checker.test(memberId)) {
        return true;
      }
    }
    return false;
  }

  private static long createLobby(
      Connection conn, int hostId, int modeType, long now) throws SQLException {
    String sql = "INSERT INTO minigame_match(party_id,mode_type,board_index,state,host_id,"
        + "created_at,time_limit_sec) VALUES(?,?,1,'LOBBY',?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setString(1, "mg-" + hostId);
      ps.setInt(2, modeType);
      ps.setInt(3, hostId);
      ps.setLong(4, now);
      ps.setInt(5, DEFAULT_TIME_LIMIT_SEC);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        return keys.next() ? keys.getLong(1) : 0L;
      }
    }
  }

  static boolean selectMode(P12WaveStateDao dao, long matchId, int actorId, int modeType) {
    if (dao == null || matchId <= 0L || actorId <= 0) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      PartyMiniGameSchema.ensure(conn);
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE minigame_match SET mode_type=? WHERE match_id=? AND state='LOBBY' AND host_id=?")) {
        ps.setInt(1, modeType);
        ps.setLong(2, matchId);
        ps.setInt(3, actorId);
        return ps.executeUpdate() == 1;
      }
    });
  }

  static boolean setReady(P12WaveStateDao dao, long matchId, int characterId, boolean ready) {
    if (dao == null || matchId <= 0L || characterId <= 0) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      PartyMiniGameSchema.ensure(conn);
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE minigame_player SET is_ready=?, updated_at=? WHERE match_id=? AND character_id=? "
              + "AND EXISTS (SELECT 1 FROM minigame_match WHERE match_id=? AND state='LOBBY')")) {
        ps.setInt(1, ready ? 1 : 0);
        ps.setLong(2, PartyMiniGameService.nowMillis());
        ps.setLong(3, matchId);
        ps.setInt(4, characterId);
        ps.setLong(5, matchId);
        return ps.executeUpdate() == 1;
      }
    });
  }

  static StartMatchResult startMatchAtomic(
      Connection conn, long matchId, int actorId, long nowMillis) throws SQLException {
    PartyMiniGameSchema.ensure(conn);
    int boardIndex = 1;
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT state, host_id, board_index FROM minigame_match WHERE match_id=?")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next() || !"LOBBY".equals(rs.getString(1)) || rs.getInt(2) != actorId) {
          return new StartMatchResult(false, matchId, 0, 0, 0);
        }
        boardIndex = rs.getInt(3);
      }
    }
    List<Integer> orderedIds = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT character_id, is_ready FROM minigame_player WHERE match_id=? ORDER BY character_id ASC")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          if (rs.getInt(2) == 0) {
            return new StartMatchResult(false, matchId, 0, 0, 0);
          }
          orderedIds.add(rs.getInt(1));
        }
      }
    }
    if (orderedIds.size() < MIN_PLAYERS) {
      return new StartMatchResult(false, matchId, 0, 0, 0);
    }
    int firstActorId = orderedIds.getFirst();
    int firstPlayerIndex = orderedIds.indexOf(firstActorId);
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE minigame_match SET state='PLAYING', active_actor_id=?, started_at=?, "
            + "turn_started_at=?, current_turn=0 WHERE match_id=? AND state='LOBBY'")) {
      ps.setInt(1, firstActorId);
      ps.setLong(2, nowMillis);
      ps.setLong(3, nowMillis);
      ps.setLong(4, matchId);
      if (ps.executeUpdate() != 1) {
        return new StartMatchResult(false, matchId, 0, 0, 0);
      }
      return new StartMatchResult(true, matchId, firstActorId, firstPlayerIndex, boardIndex);
    }
  }

  static long findActiveMatchId(P12WaveStateDao dao, int characterId) {
    if (characterId <= 0) {
      return 0L;
    }
    return dao.runAtomic(true, conn -> {
      PartyMiniGameSchema.ensure(conn);
      return findActiveMatchIdInConn(conn, characterId);
    });
  }

  static long findActiveMatchIdInConn(Connection conn, int characterId)
      throws SQLException {
    String sql = "SELECT m.match_id FROM minigame_match m JOIN minigame_player p "
        + "ON p.match_id=m.match_id WHERE p.character_id=? AND m.state<>'ENDED' "
        + "ORDER BY m.match_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void upsertPlayer(
      Connection conn, long matchId, int characterId, String name, long now) throws SQLException {
    String sql = "INSERT OR IGNORE INTO minigame_player(match_id,character_id,player_name,updated_at) "
        + "VALUES(?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, matchId);
      ps.setInt(2, characterId);
      ps.setString(3, name == null ? "" : name);
      ps.setLong(4, now);
      ps.executeUpdate();
    }
  }
}
