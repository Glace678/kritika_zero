// 【模块职责】处理准备/回合/整局超时、定时线程及提交后的通知。
// 【入口】PartyMiniGameService；以下方法供同包对应业务共享。
// 【不变量】计时、轮换和结算使用同一业务时钟；停止时仅回收此服务的线程。
// 【复核】实跑双人走棋、超时和重开 SQLite 的计分与钱包核对。
package org.jfzr.pvp;

import org.jfzr.pvp.PartyMiniGameBoard.PlayerActionState;
import org.jfzr.pvp.PartyMiniGameService.EndStageResult;
import org.jfzr.pvp.PartyMiniGameService.TimeoutSweepResult;
import static org.jfzr.pvp.PartyMiniGameService.BOARD_TILES;
import static org.jfzr.pvp.PartyMiniGameService.DEFAULT_LOBBY_READY_TIMEOUT_SEC;
import static org.jfzr.pvp.PartyMiniGameService.DEFAULT_TURN_TIMEOUT_SEC;
import static org.jfzr.pvp.PartyMiniGameService.MATCH_PLAYER_SERIALS;
import static org.jfzr.pvp.PartyMiniGameService.TIMEOUT_SCHEDULER_FLAG;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class PartyMiniGameTimeouts {
  private PartyMiniGameTimeouts() {}

  private static final Logger log = LoggerFactory.getLogger(PartyMiniGameService.class);

  private static final Object SCHEDULER_LOCK = new Object();
  private static ScheduledExecutorService timeoutScheduler;

  static int cleanupStaleMatchesOnStartup(P12WaveStateDao dao, long nowMillis) {
    if (dao == null) {
      return 0;
    }
    List<Long> staleMatchIds = new ArrayList<>();
    int updated = dao.runAtomic(true, conn -> {
      PartyMiniGameSchema.ensure(conn);
      try (PreparedStatement clear = conn.prepareStatement(
          "UPDATE minigame_player SET pending_tile_stones=0, updated_at=? "
              + "WHERE match_id IN (SELECT match_id FROM minigame_match WHERE state IN ('LOBBY','PLAYING'))")) {
        clear.setLong(1, nowMillis);
        clear.executeUpdate();
      }
      try (PreparedStatement sel = conn.prepareStatement(
          "SELECT match_id FROM minigame_match WHERE state IN ('LOBBY','PLAYING')");
          ResultSet rs = sel.executeQuery()) {
        while (rs.next()) {
          staleMatchIds.add(rs.getLong(1));
        }
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE minigame_match SET state='ENDED', reward_granted=1, ended_at=? "
              + "WHERE state IN ('LOBBY','PLAYING')")) {
        ps.setLong(1, nowMillis);
        return ps.executeUpdate();
      }
    });
    MATCH_PLAYER_SERIALS.clear();
    for (long staleId : staleMatchIds) {
      PartyMiniGameBroadcaster.clearRoom(staleId);
    }
    return updated;
  }

  private record RemovedMember(int characterId, String playerName) {}

  private record LobbyKickEvent(
      long matchId, List<RemovedMember> removedMembers, boolean lobbyClosed) {}

  private record TurnAdvanceEvent(
      long matchId, int actorId, int turnNumber, int diceRoll, int newPos,
      int timeOverCount, int nextActorId) {}

  private record TimeoutSweepBatch(
      TimeoutSweepResult result, List<LobbyKickEvent> lobbyEvents,
      List<TurnAdvanceEvent> turnEvents, List<EndStageResult> settledMatches) {}

  private record DepartedMember(String playerName, int actorSerial) {}

  static TimeoutSweepResult processTimeouts(P12WaveStateDao dao, long nowMillis) {
    if (dao == null) {
      return new TimeoutSweepResult(0, 0, 0);
    }
    List<Long> closedLobbyIds = new ArrayList<>();
    TimeoutSweepBatch batch = dao.runAtomic(true, conn -> {
      PartyMiniGameSchema.ensure(conn);
      List<LobbyKickEvent> lobbyEvents = new ArrayList<>();
      List<TurnAdvanceEvent> turnEvents = new ArrayList<>();
      List<EndStageResult> settledMatches = new ArrayList<>();
      int lobbiesCleaned = sweepExpiredLobbies(conn, nowMillis, lobbyEvents, closedLobbyIds);
      int[] playingCounts = sweepPlayingTimeouts(conn, nowMillis, turnEvents, settledMatches);
      return new TimeoutSweepBatch(
          new TimeoutSweepResult(lobbiesCleaned, playingCounts[0], playingCounts[1]),
          lobbyEvents,
          turnEvents,
          settledMatches);
    });
    for (long closedLobbyId : closedLobbyIds) {
      PartyMiniGameService.unregisterPlayerSerial(closedLobbyId, 0, true);
      PartyMiniGameBroadcaster.clearRoom(closedLobbyId);
    }
    for (LobbyKickEvent event : batch.lobbyEvents()) {
      publishLobbyKickEvent(event);
    }
    for (TurnAdvanceEvent event : batch.turnEvents()) {
      publishTurnAdvanceEvent(event);
    }
    for (EndStageResult settled : batch.settledMatches()) {
      PartyMiniGameService.unregisterPlayerSerial(settled.matchId(), 0, true);
      PartyMiniGameBroadcaster.clearRoom(settled.matchId());
      publishTimeoutSettledMatch(dao, settled);
    }
    return batch.result();
  }

  private static int sweepExpiredLobbies(
      Connection conn, long nowMillis, List<LobbyKickEvent> lobbyEvents, List<Long> closedLobbyIds) throws SQLException {
    long cutoff = nowMillis - DEFAULT_LOBBY_READY_TIMEOUT_SEC * 1000L;
    List<long[]> expiredLobbies = loadExpiredLobbies(conn, cutoff);
    int cleaned = 0;
    for (long[] lobby : expiredLobbies) {
      long matchId = lobby[0];
      int hostId = (int) lobby[1];
      List<RemovedMember> removedMembers = loadUnreadyMembers(conn, matchId);
      try (PreparedStatement del = conn.prepareStatement(
          "DELETE FROM minigame_player WHERE match_id=? AND is_ready=0")) {
        del.setLong(1, matchId);
        del.executeUpdate();
      }
      List<Integer> remaining = PartyMiniGameRoster.loadRemainingPlayerIds(conn, matchId);
      boolean lobbyClosed = remaining.isEmpty();
      if (lobbyClosed) {
        PartyMiniGameSettlement.closeWithoutRewards(conn, matchId, nowMillis);
        closedLobbyIds.add(matchId);
      } else {
        updateRemainingLobbyHostAndTimestamp(conn, matchId, hostId, remaining, nowMillis);
      }
      lobbyEvents.add(new LobbyKickEvent(matchId, List.copyOf(removedMembers), lobbyClosed));
      cleaned++;
    }
    return cleaned;
  }

  private static List<long[]> loadExpiredLobbies(Connection conn, long cutoff) throws SQLException {
    List<long[]> expiredLobbies = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT match_id, host_id FROM minigame_match "
            + "WHERE state='LOBBY' AND created_at > 0 AND created_at <= ?")) {
      ps.setLong(1, cutoff);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          expiredLobbies.add(new long[] {rs.getLong(1), rs.getInt(2)});
        }
      }
    }
    return expiredLobbies;
  }

  private static List<RemovedMember> loadUnreadyMembers(Connection conn, long matchId)
      throws SQLException {
    List<RemovedMember> removed = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT character_id, player_name FROM minigame_player "
            + "WHERE match_id=? AND is_ready=0 ORDER BY character_id ASC")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          removed.add(new RemovedMember(rs.getInt(1), rs.getString(2)));
        }
      }
    }
    return removed;
  }

  private static void updateRemainingLobbyHostAndTimestamp(
      Connection conn, long matchId, int hostId, List<Integer> remaining, long nowMillis)
      throws SQLException {
    if (!remaining.contains(hostId)) {
      PartyMiniGameRoster.transferMatchHost(conn, matchId, remaining.getFirst());
    }
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE minigame_match SET created_at=? WHERE match_id=? AND state='LOBBY'")) {
      up.setLong(1, nowMillis);
      up.setLong(2, matchId);
      up.executeUpdate();
    }
  }

  private record PlayingMatchRow(
      long matchId, int currentTurn, int maxRounds, int activeActorId,
      long startedAt, long turnStartedAt, int limitSec) {}

  private static int[] sweepPlayingTimeouts(
      Connection conn, long nowMillis, List<TurnAdvanceEvent> turnEvents,
      List<EndStageResult> newlySettledMatches) throws SQLException {
    List<PlayingMatchRow> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT match_id, current_turn, max_rounds, active_actor_id, started_at, "
            + "turn_started_at, time_limit_sec FROM minigame_match WHERE state='PLAYING'")) {
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(new PlayingMatchRow(
              rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getInt(4),
              rs.getLong(5), rs.getLong(6), rs.getInt(7)));
        }
      }
    }
    int turnsAdvanced = 0;
    int matchesSettled = 0;
    long turnTimeoutMs = DEFAULT_TURN_TIMEOUT_SEC * 1000L;
    for (PlayingMatchRow row : rows) {
      boolean matchTimedOut = row.startedAt() > 0L
          && (nowMillis - row.startedAt()) >= row.limitSec() * 1000L;
      if (row.currentTurn() >= row.maxRounds() || matchTimedOut) {
        EndStageResult settled = PartyMiniGameSettlement.settle(conn, row.matchId(), 0, nowMillis);
        if (settled.newlySettled()) {
          newlySettledMatches.add(settled);
          matchesSettled++;
        }
        continue;
      }
      long turnAnchor = row.turnStartedAt() > 0L ? row.turnStartedAt() : row.startedAt();
      if (turnAnchor > 0L && (nowMillis - turnAnchor) >= turnTimeoutMs && row.activeActorId() > 0) {
        TurnAdvanceEvent advanced = advanceTimedOutTurn(conn, row, nowMillis);
        if (advanced != null) {
          turnEvents.add(advanced);
          turnsAdvanced++;
        }
      }
    }
    return new int[] {turnsAdvanced, matchesSettled};
  }

  private static TurnAdvanceEvent advanceTimedOutTurn(
      Connection conn, PlayingMatchRow row, long nowMillis) throws SQLException {
    int actorId = row.activeActorId();
    int nextActorId = PartyMiniGameBoard.findNextActorId(conn, row.matchId(), actorId);
    int nextTurn = row.currentTurn() + 1;
    try (PreparedStatement guard = conn.prepareStatement(
        "UPDATE minigame_match SET current_turn=?, active_actor_id=?, turn_started_at=? "
            + "WHERE match_id=? AND state='PLAYING' AND active_actor_id=? AND current_turn=?")) {
      guard.setInt(1, nextTurn);
      guard.setInt(2, nextActorId);
      guard.setLong(3, nowMillis);
      guard.setLong(4, row.matchId());
      guard.setInt(5, actorId);
      guard.setInt(6, row.currentTurn());
      if (guard.executeUpdate() != 1) {
        return null;
      }
    }
    PlayerActionState player = PartyMiniGameBoard.loadPlayerActionState(conn, row.matchId(), actorId, true);
    int dice = 1 + (int) (Math.abs((nowMillis ^ (actorId * 31L)) % 6L));
    int newPos = (player.prevPos() + dice) % BOARD_TILES;
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE minigame_player SET board_position=?, time_over_count=?, updated_at=? "
            + "WHERE match_id=? AND character_id=?")) {
      ps.setInt(1, newPos);
      ps.setInt(2, player.timeOvers());
      ps.setLong(3, nowMillis);
      ps.setLong(4, row.matchId());
      ps.setInt(5, actorId);
      ps.executeUpdate();
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO minigame_round_log(match_id,round_number,character_id,dice_roll,"
            + "prev_position,new_position,delta_score,is_auto_timeout,created_at) "
            + "VALUES(?,?,?,?,?,?,0,1,?)")) {
      ps.setLong(1, row.matchId());
      ps.setInt(2, nextTurn);
      ps.setInt(3, actorId);
      ps.setInt(4, dice);
      ps.setInt(5, player.prevPos());
      ps.setInt(6, newPos);
      ps.setLong(7, nowMillis);
      ps.executeUpdate();
    }
    return new TurnAdvanceEvent(
        row.matchId(), actorId, nextTurn, dice, newPos, player.timeOvers(), nextActorId);
  }

  private static void publishLobbyKickEvent(LobbyKickEvent event) {
    if (event == null || event.matchId() <= 0L) {
      return;
    }
    long matchId = event.matchId();
    List<DepartedMember> departed = new ArrayList<>(event.removedMembers().size());
    for (RemovedMember member : event.removedMembers()) {
      int cachedSerial = PartyMiniGameService.resolvePlayerSerial(matchId, member.characterId());
      Session removedSession = PartyMiniGameBroadcaster.unregister(matchId, member.characterId());
      int departedSerial = removedSession != null && removedSession.playerSerial() > 0
          ? removedSession.playerSerial()
          : cachedSerial;
      if (removedSession != null) {
        PartyMiniGameBroadcaster.sendSafe(removedSession, PartyMiniGameBroadcaster.encodeKick());
      }
      PartyMiniGameService.unregisterPlayerSerial(matchId, member.characterId(), false);
      departed.add(new DepartedMember(member.playerName(), departedSerial));
    }
    if (event.lobbyClosed()) {
      Map<Integer, Session> residual = PartyMiniGameBroadcaster.clearRoom(matchId);
      PartyMiniGameService.unregisterPlayerSerial(matchId, 0, true);
      for (DepartedMember item : departed) {
        Packet leavePush = PartyMiniGameBroadcaster.encodeLeave(
            item.playerName(), item.actorSerial(), 0);
        PartyMiniGameBroadcaster.deliverToMap(residual, 0, leavePush);
      }
      return;
    }
    for (DepartedMember item : departed) {
      Packet leavePush = PartyMiniGameBroadcaster.encodeLeave(
          item.playerName(), item.actorSerial(), 0);
      PartyMiniGameBroadcaster.broadcastToAll(matchId, leavePush);
    }
  }

  private static void publishTurnAdvanceEvent(TurnAdvanceEvent event) {
    if (event == null || event.matchId() <= 0L) {
      return;
    }
    long matchId = event.matchId();
    Packet actionPush = PartyMiniGameBroadcaster.encodeAction(
        PartyMiniGameService.resolvePlayerSerial(matchId, event.actorId()),
        event.turnNumber(),
        event.diceRoll(),
        event.newPos(),
        event.timeOverCount(),
        PartyMiniGameService.resolvePlayerSerial(matchId, event.nextActorId()));
    PartyMiniGameBroadcaster.broadcastToAll(matchId, actionPush);
  }

  private static void publishTimeoutSettledMatch(P12WaveStateDao dao, EndStageResult settled) {
    if (settled == null || !settled.newlySettled()) {
      return;
    }
    PartyMiniGameService.afterMatchSettled(dao, settled, 0);
    long matchId = settled.matchId();
    Map<String, Object> stageFields = new LinkedHashMap<>();
    stageFields.put("Rank", PartyMiniGamePackets.encodeRankPayload(matchId, settled.rankings()));
    stageFields.put("IsFinalSector", true);
    Packet stageReply = P12BinaryWireCodec.encodeS2c(
        PartyMiniGameBroadcaster.S2C_END_EVENT_STAGE, stageFields);
    Packet endPush = PartyMiniGameBroadcaster.encodeEnd(PartyMiniGameBroadcaster.END_TYPE_NORMAL);
    Map<Integer, Session> members = PartyMiniGameBroadcaster.clearRoom(matchId);
    PartyMiniGameService.unregisterPlayerSerial(matchId, 0, true);
    PartyMiniGameBroadcaster.deliverToMap(members, 0, stageReply);
    PartyMiniGameBroadcaster.deliverToMap(members, 0, endPush);
  }

  static void startTimeoutScheduler(P12WaveStateDao dao, long intervalMillis) {
    if (dao == null || !Boolean.parseBoolean(System.getProperty(TIMEOUT_SCHEDULER_FLAG, "true"))) {
      return;
    }
    long safeInterval = Math.max(250L, intervalMillis);
    synchronized (SCHEDULER_LOCK) {
      stopTimeoutSchedulerLocked();
      ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "minigame-timeout-scheduler");
        thread.setDaemon(true);
        return thread;
      });
      exec.scheduleWithFixedDelay(() -> {
        try {
          PartyMiniGameService.processTimeouts(dao);
        } catch (RuntimeException ex) {
          log.warn("[minigame] timeout sweep failed: {}", ex.getMessage(), ex);
        }
      }, safeInterval, safeInterval, TimeUnit.MILLISECONDS);
      timeoutScheduler = exec;
    }
  }

  static void stopTimeoutScheduler() {
    synchronized (SCHEDULER_LOCK) {
      stopTimeoutSchedulerLocked();
    }
  }

  private static void stopTimeoutSchedulerLocked() {
    if (timeoutScheduler != null) {
      timeoutScheduler.shutdownNow();
      timeoutScheduler = null;
    }
  }
}
