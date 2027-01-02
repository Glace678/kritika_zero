// 【模块职责】处理骰子、棋盘、圈速、真实物品与终局事务。
// 【入口】PartyMiniGameService；以下方法供同包对应业务共享。
// 【不变量】棋盘写入与奖励记录在同一事务，提交后才通知房间。
// 【复核】实跑双人走棋、超时和重开 SQLite 的计分与钱包核对。
package org.jfzr.pvp;

import org.jfzr.pvp.PartyMiniGameService.ActionResult;
import org.jfzr.pvp.PartyMiniGameService.EndStageResult;
import org.jfzr.pvp.PartyMiniGameService.TileRewardGrant;
import static org.jfzr.pvp.PartyMiniGameService.BOARD_TILES;
import static org.jfzr.pvp.PartyMiniGameService.DEFAULT_TIME_LIMIT_SEC;
import static org.jfzr.pvp.PartyMiniGameService.MAX_TILE_STONES_PER_MATCH;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

final class PartyMiniGameBoard {
  private PartyMiniGameBoard() {}

  private record TileRewardSpec(String itemId, int count) {}

  private static final Map<Integer, TileRewardSpec> TILE_REWARD_TABLE = Map.of(
      0, new TileRewardSpec("Event_Bind_EnhanceStone", 1),
      6, new TileRewardSpec("Event_Bind_EnhanceStone", 1),
      12, new TileRewardSpec("Event_Bind_EnhanceStone", 1),
      18, new TileRewardSpec("Event_Bind_EnhanceStone", 1));

  record PlayerActionState(int prevPos, int prevScore, int timeOvers) {}

  static ActionResult actionAtomic(
      Connection conn, long matchId, int characterId, int dice, long nowMillis) throws SQLException {
    PartyMiniGameSchema.ensure(conn);
    long startedAt = 0L;
    int limitSec = DEFAULT_TIME_LIMIT_SEC;
    int turn = 0;
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT state, current_turn, max_rounds, active_actor_id, started_at, time_limit_sec "
            + "FROM minigame_match WHERE match_id=?")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next() || !"PLAYING".equals(rs.getString(1))) {
          throw new BusinessRejectionException("MiniGame match not PLAYING: " + matchId);
        }
        int currentTurn = rs.getInt(2);
        int maxRounds = rs.getInt(3);
        if (rs.getInt(4) != characterId) {
          throw new BusinessRejectionException("Not active minigame actor: " + characterId);
        }
        if (currentTurn >= maxRounds) {
          throw new BusinessRejectionException("MiniGame max rounds reached: " + matchId);
        }
        turn = currentTurn + 1;
        startedAt = rs.getLong(5);
        limitSec = rs.getInt(6);
      }
    }
    boolean timedOut = startedAt > 0L && (nowMillis - startedAt) > limitSec * 1000L;
    PlayerActionState player = loadPlayerActionState(conn, matchId, characterId, timedOut);
    int rawNext = player.prevPos() + dice;
    boolean passedLap = rawNext >= BOARD_TILES;
    int newPos = rawNext % BOARD_TILES;
    int deltaScore = timedOut ? 0 : computeTileScore(dice, passedLap, newPos);
    int totalScore = Math.addExact(player.prevScore(), deltaScore);
    int nextActorId = findNextActorId(conn, matchId, characterId);
    recordActionRows(conn, matchId, turn, characterId, nextActorId, dice,
        player.prevPos(), newPos, passedLap, deltaScore, totalScore, player.timeOvers(), nowMillis);
    TileRewardGrant grant = timedOut
        ? null
        : tryStageTileReward(conn, matchId, characterId, newPos, nowMillis);
    return new ActionResult(
        matchId, turn, dice, player.prevPos(), newPos, deltaScore, totalScore,
        player.timeOvers(), nextActorId, grant, List.of());
  }

  private static TileRewardGrant tryStageTileReward(
      Connection conn, long matchId, int characterId, int tilePosition, long nowMillis)
      throws SQLException {
    TileRewardSpec spec = TILE_REWARD_TABLE.get(tilePosition);
    if (spec == null || !PartyMiniGameSettlement.usableTileReward(conn, spec.itemId())) {
      return null;
    }
    int currentPending = queryPendingTileStones(conn, matchId, characterId);
    int remainingCap = Math.max(0, MAX_TILE_STONES_PER_MATCH - currentPending);
    int allowedDelta = Math.min(spec.count(), remainingCap);
    if (allowedDelta <= 0) {
      return null;
    }
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE minigame_player SET pending_tile_stones=pending_tile_stones+?, updated_at=? "
            + "WHERE match_id=? AND character_id=?")) {
      up.setInt(1, allowedDelta);
      up.setLong(2, nowMillis);
      up.setLong(3, matchId);
      up.setInt(4, characterId);
      if (up.executeUpdate() != 1) {
        return null;
      }
    }
    return new TileRewardGrant(characterId, spec.itemId(), allowedDelta, tilePosition);
  }

  private static int queryPendingTileStones(Connection conn, long matchId, int characterId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT pending_tile_stones FROM minigame_player WHERE match_id=? AND character_id=?")) {
      ps.setLong(1, matchId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.max(0, rs.getInt(1)) : 0;
      }
    }
  }

  static PlayerActionState loadPlayerActionState(
      Connection conn, long matchId, int characterId, boolean timedOut) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT board_position, score, time_over_count FROM minigame_player WHERE match_id=? AND character_id=?")) {
      ps.setLong(1, matchId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Player not in minigame: " + characterId);
        }
        int timeOvers = rs.getInt(3) + (timedOut ? 1 : 0);
        return new PlayerActionState(rs.getInt(1), rs.getInt(2), timeOvers);
      }
    }
  }

  static int findNextActorId(Connection conn, long matchId, int currentActorId)
      throws SQLException {
    List<Integer> players = PartyMiniGameRoster.loadRemainingPlayerIds(conn, matchId);
    int idx = players.indexOf(currentActorId);
    return players.get((idx + 1) % players.size());
  }

  private static int computeTileScore(int dice, boolean passedLap, int tile) {
    int tileBonus = 5;
    if (tile % 6 == 0) {
      tileBonus = 45;
    } else if (tile % 3 == 0) {
      tileBonus = 20;
    }
    int lapBonus = passedLap ? 120 : 0;
    return dice * 10 + tileBonus + lapBonus;
  }

  static long goalEventStageAtomic(
      Connection conn, long matchId, int characterId, long nowMillis) throws SQLException {
    PartyMiniGameSchema.ensure(conn);
    long startedAt = 0L;
    int limitSec = DEFAULT_TIME_LIMIT_SEC;
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT started_at, time_limit_sec FROM minigame_match WHERE match_id=? AND state='PLAYING'")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("MiniGame match not PLAYING: " + matchId);
        }
        startedAt = rs.getLong(1);
        limitSec = rs.getInt(2);
      }
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT laps_completed, lap_time_ms FROM minigame_player WHERE match_id=? AND character_id=?")) {
      ps.setLong(1, matchId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Player not in minigame: " + characterId);
        }
        if (rs.getInt(1) < 1) {
          throw new BusinessRejectionException("Player has not completed a lap: " + characterId);
        }
        if (rs.getLong(2) != 0L) {
          throw new BusinessRejectionException("Player goal already recorded: " + characterId);
        }
      }
    }
    long lapMs = Math.max(1L, nowMillis - startedAt);
    long limitMs = Math.max(1000L, limitSec * 1000L);
    int speedBonus = lapMs < limitMs ? (int) ((limitMs - lapMs) / 1000L) : 0;
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE minigame_player SET lap_time_ms=?, score=score+?, updated_at=? "
            + "WHERE match_id=? AND character_id=? AND lap_time_ms=0")) {
      up.setLong(1, lapMs);
      up.setInt(2, speedBonus);
      up.setLong(3, nowMillis);
      up.setLong(4, matchId);
      up.setInt(5, characterId);
      if (up.executeUpdate() != 1) {
        throw new BusinessRejectionException("Player goal already recorded: " + characterId);
      }
    }
    return lapMs;
  }

  static EndStageResult endActiveEventStage(
      P12WaveStateDao dao, int actorId, long nowMillis) {
    if (dao == null || actorId <= 0) {
      throw new BusinessRejectionException("Invalid minigame end request");
    }
    EndStageResult result = dao.runAtomic(true, conn -> {
      PartyMiniGameSchema.ensure(conn);
      long matchId = PartyMiniGameLobby.findActiveMatchIdInConn(conn, actorId);
      if (matchId <= 0L) {
        return null;
      }
      return PartyMiniGameSettlement.settle(conn, matchId, actorId, nowMillis);
    });
    if (result == null) {
      throw new BusinessRejectionException("No active minigame match: " + actorId);
    }
    PartyMiniGameService.afterMatchSettled(dao, result, actorId);
    return result;
  }

  private static void recordActionRows(
      Connection conn, long matchId, int turn, int characterId, int nextActorId, int dice,
      int prevPos, int newPos, boolean passedLap, int deltaScore, int totalScore, int timeOvers,
      long now) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE minigame_player SET board_position=?, score=?, time_over_count=?, "
            + "laps_completed=laps_completed+?, updated_at=? WHERE match_id=? AND character_id=?")) {
      ps.setInt(1, newPos);
      ps.setInt(2, totalScore);
      ps.setInt(3, timeOvers);
      ps.setInt(4, passedLap ? 1 : 0);
      ps.setLong(5, now);
      ps.setLong(6, matchId);
      ps.setInt(7, characterId);
      ps.executeUpdate();
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE minigame_match SET current_turn=?, active_actor_id=?, turn_started_at=? WHERE match_id=?")) {
      ps.setInt(1, turn);
      ps.setInt(2, nextActorId);
      ps.setLong(3, now);
      ps.setLong(4, matchId);
      ps.executeUpdate();
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO minigame_round_log(match_id,round_number,character_id,dice_roll,"
            + "prev_position,new_position,delta_score,is_auto_timeout,created_at) "
            + "VALUES(?,?,?,?,?,?,?,0,?)")) {
      ps.setLong(1, matchId);
      ps.setInt(2, turn);
      ps.setInt(3, characterId);
      ps.setInt(4, dice);
      ps.setInt(5, prevPos);
      ps.setInt(6, newPos);
      ps.setInt(7, deltaScore);
      ps.setLong(8, now);
      ps.executeUpdate();
    }
  }
}
