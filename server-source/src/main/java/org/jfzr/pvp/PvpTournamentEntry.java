// 【职责】赛程、报名、初赛及决赛入场、参与奖励的实际事务入口。
// 【上游】PvpMatchService 保留原有协议调用；PvpTournamentStore 保存赛程。
// 【不变量】先查报名状态再登记房间；复用当前事务，不自行提交。
// 【验证】重放完整报名、初赛、决赛、平局及领奖，再读 8 种推送。
package org.jfzr.pvp;

import static org.jfzr.pvp.PvpMatchService.FinalsRoomJoinResult;
import static org.jfzr.pvp.PvpMatchService.MODE_TOURN_FINALS;
import static org.jfzr.pvp.PvpMatchService.MODE_TOURN_PRELIM;
import static org.jfzr.pvp.PvpMatchService.SeasonRewardResult;
import static org.jfzr.pvp.PvpMatchService.TOURN_CANCELLED;
import static org.jfzr.pvp.PvpMatchService.TOURN_ELIMINATED;
import static org.jfzr.pvp.PvpMatchService.TOURN_NONE;
import static org.jfzr.pvp.PvpMatchService.TOURN_PRELIM_MATCHING;
import static org.jfzr.pvp.PvpMatchService.TOURN_QUALIFIED_FINALS;
import static org.jfzr.pvp.PvpMatchService.TOURN_REGISTERED;
import static org.jfzr.pvp.PvpMatchService.TOURN_WINNER;
import static org.jfzr.pvp.PvpMatchService.TournamentOpResult;
import static org.jfzr.pvp.PvpMatchService.ensureSchema;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao;

final class PvpTournamentEntry {
  private PvpTournamentEntry() {}

  static boolean configureTournamentSchedule(
      P12WaveStateDao dao, int seasonId, String phase, long regStartAt, long regEndAt,
      int qualifyWinThreshold) {
    if (dao == null || seasonId <= 0) {
      return false;
    }
    String safePhase = phase == null || phase.isBlank() ? "REGISTRATION" : phase;
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      PvpTournamentStore.upsertTournamentSchedule(
          conn, seasonId, safePhase, regStartAt, regEndAt, qualifyWinThreshold,
          System.currentTimeMillis());
      return true;
    });
  }

  static TournamentOpResult applyTournament(
      P12WaveStateDao dao, int seasonId, int characterId, String playerName) {
    if (dao == null || seasonId <= 0 || characterId <= 0) {
      return new TournamentOpResult(false, 1, TOURN_NONE, 0, "INVALID_PLAYER");
    }
    String safeName = playerName == null ? "" : playerName;
    return dao.runAtomic(true, conn -> applyTournamentAtomic(conn, seasonId, characterId, safeName));
  }

  private static TournamentOpResult applyTournamentAtomic(
      Connection conn, int seasonId, int characterId, String playerName) throws SQLException {
    ensureSchema(conn);
    long now = System.currentTimeMillis();
    PvpMatchStore.TournamentSchedule schedule = PvpTournamentStore.loadTournamentSchedule(conn, seasonId);
    if (!isRegistrationOpen(schedule, now)) {
      return new TournamentOpResult(false, 1, TOURN_NONE, 0, "REGISTRATION_CLOSED");
    }
    PvpMatchStore.TournamentEntry existing =
        PvpTournamentStore.loadTournamentEntry(conn, seasonId, characterId);
    if (existing != null && !TOURN_CANCELLED.equals(existing.state())) {
      return new TournamentOpResult(false, 1, existing.state(), existing.roomSerial(), "INVALID_STATE");
    }
    PvpTournamentStore.upsertTournamentEntry(conn, seasonId, characterId, playerName, TOURN_REGISTERED, now);
    return new TournamentOpResult(true, 0, TOURN_REGISTERED, 0, "REGISTERED");
  }

  private static boolean isRegistrationOpen(PvpMatchStore.TournamentSchedule schedule, long now) {
    if (schedule == null) {
      return true;
    }
    String phase = schedule.phase();
    if ("FINALS".equals(phase) || "ENDED".equals(phase) || "CANCELLED".equals(phase)) {
      return false;
    }
    if (schedule.regStartAt() > 0L && now < schedule.regStartAt()) {
      return false;
    }
    return schedule.regEndAt() <= 0L || now <= schedule.regEndAt();
  }

  static TournamentOpResult cancelApplyTournament(
      P12WaveStateDao dao, int seasonId, int characterId) {
    if (dao == null || seasonId <= 0 || characterId <= 0) {
      return new TournamentOpResult(false, 1, TOURN_NONE, 0, "INVALID_PLAYER");
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      long now = System.currentTimeMillis();
      boolean updated = PvpTournamentStore.updateTournamentState(
          conn, seasonId, characterId, TOURN_REGISTERED, TOURN_CANCELLED, 0, now);
      if (!updated) {
        PvpMatchStore.TournamentEntry cur = PvpTournamentStore.loadTournamentEntry(conn, seasonId, characterId);
        String state = cur == null ? TOURN_NONE : cur.state();
        return new TournamentOpResult(false, 1, state, 0, "INVALID_STATE");
      }
      return new TournamentOpResult(true, 0, TOURN_CANCELLED, 0, "CANCELLED");
    });
  }

  static TournamentOpResult joinTournamentPrelim(
      P12WaveStateDao dao, int seasonId, int characterId, String playerName) {
    if (dao == null || seasonId <= 0 || characterId <= 0) {
      return new TournamentOpResult(false, 1, TOURN_NONE, 0, "INVALID_PLAYER");
    }
    String safeName = playerName == null ? "" : playerName;
    return dao.runAtomic(true, conn -> joinPrelimAtomic(conn, seasonId, characterId, safeName));
  }

  private static TournamentOpResult joinPrelimAtomic(
      Connection conn, int seasonId, int characterId, String playerName) throws SQLException {
    ensureSchema(conn);
    PvpMatchStore.TournamentSchedule schedule = PvpTournamentStore.loadTournamentSchedule(conn, seasonId);
    if (schedule != null && ("FINALS".equals(schedule.phase())
        || "ENDED".equals(schedule.phase()) || "CANCELLED".equals(schedule.phase()))) {
      return new TournamentOpResult(false, 1, TOURN_NONE, 0, "PRELIM_CLOSED");
    }
    PvpMatchStore.TournamentEntry entry = PvpTournamentStore.loadTournamentEntry(conn, seasonId, characterId);
    if (entry == null || !TOURN_REGISTERED.equals(entry.state())) {
      String state = entry == null ? TOURN_NONE : entry.state();
      return new TournamentOpResult(false, 1, state, 0, "NOT_REGISTERED");
    }
    if (PvpRoomJoinStore.hasActiveRoomOtherThan(conn, characterId, 0)
        || PvpRoomJoinStore.isQueued(conn, characterId)) {
      return new TournamentOpResult(false, 1, entry.state(), 0, "IN_ACTIVE_MATCH");
    }
    long now = System.currentTimeMillis();
    PvpTournamentStore.updateTournamentState(
        conn, seasonId, characterId, TOURN_REGISTERED, TOURN_PRELIM_MATCHING, 0, now);
    long accountId = PvpMatchmakingStore.resolveAccountId(conn, characterId);
    PvpMatchStore.TournamentEntry opponent =
        PvpTournamentStore.findPrelimOpponent(conn, seasonId, characterId, accountId);
    if (opponent == null) {
      return new TournamentOpResult(true, 0, TOURN_PRELIM_MATCHING, 0, "PRELIM_MATCHING");
    }
    String selfName = playerName.isEmpty() ? entry.playerName() : playerName;
    int roomSerial = PvpRoomJoinStore.insertRoom(conn,
        "TournPrelim-" + opponent.characterId() + "-" + characterId,
        opponent.characterId(), MODE_TOURN_PRELIM, "1V1", "Arena01", 2, 3, false, true, now);
    PvpRoomJoinStore.upsertRoomMember(conn, roomSerial, opponent.characterId(), opponent.playerName(), 1, 0, true);
    PvpRoomJoinStore.upsertRoomMember(conn, roomSerial, characterId, selfName, 2, 0, true);
    PvpTournamentStore.setTournamentRoomSerial(conn, seasonId, opponent.characterId(), roomSerial, now);
    PvpTournamentStore.setTournamentRoomSerial(conn, seasonId, characterId, roomSerial, now);
    return new TournamentOpResult(true, 0, TOURN_PRELIM_MATCHING, roomSerial, "MATCHED");
  }

  static TournamentOpResult cancelTournamentPrelim(
      P12WaveStateDao dao, int seasonId, int characterId) {
    if (dao == null || seasonId <= 0 || characterId <= 0) {
      return new TournamentOpResult(false, 1, TOURN_NONE, 0, "INVALID_PLAYER");
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      PvpMatchStore.TournamentEntry entry = PvpTournamentStore.loadTournamentEntry(conn, seasonId, characterId);
      if (entry == null || !TOURN_PRELIM_MATCHING.equals(entry.state()) || entry.roomSerial() > 0) {
        String state = entry == null ? TOURN_NONE : entry.state();
        return new TournamentOpResult(false, 1, state, 0, "INVALID_STATE");
      }
      PvpTournamentStore.updateTournamentState(
          conn, seasonId, characterId, TOURN_PRELIM_MATCHING, TOURN_REGISTERED, 0,
          System.currentTimeMillis());
      return new TournamentOpResult(true, 0, TOURN_REGISTERED, 0, "REGISTERED");
    });
  }

  static FinalsRoomJoinResult joinTournamentFinalsRoom(
      P12WaveStateDao dao, int seasonId, int characterId, String playerName) {
    if (dao == null || seasonId <= 0 || characterId <= 0) {
      return new FinalsRoomJoinResult(false, 1, false, null, null, 0);
    }
    String safeName = playerName == null ? "" : playerName;
    return dao.runAtomic(true, conn -> joinFinalsRoomAtomic(conn, seasonId, characterId, safeName));
  }

  private static FinalsRoomJoinResult joinFinalsRoomAtomic(
      Connection conn, int seasonId, int characterId, String playerName) throws SQLException {
    ensureSchema(conn);
    PvpMatchStore.TournamentEntry entry = PvpTournamentStore.loadTournamentEntry(conn, seasonId, characterId);
    if (entry == null || !TOURN_QUALIFIED_FINALS.equals(entry.state())) {
      return new FinalsRoomJoinResult(false, 1, false, null, null, 0);
    }
    PvpMatchStore.TournamentMatch match =
        PvpTournamentStore.findActiveFinalsMatchForPlayer(conn, seasonId, characterId);
    if (match == null) {
      return new FinalsRoomJoinResult(false, 1, false, null, null, 0);
    }
    int team = match.redCharacterId() == characterId ? 1 : 2;
    String safeName = playerName.isEmpty() ? entry.playerName() : playerName;
    long now = System.currentTimeMillis();
    boolean created = false;
    int roomSerial = match.roomSerial();
    if (roomSerial <= 0) {
      if (PvpRoomJoinStore.hasActiveRoomOtherThan(conn, characterId, 0)
          || PvpRoomJoinStore.isQueued(conn, characterId)) {
        return new FinalsRoomJoinResult(false, 1, false, null, null, 0);
      }
      String roomName = "TournamentFinals-R" + match.roundNumber() + "-M" + match.matchId();
      roomSerial = PvpRoomJoinStore.insertRoom(
          conn, roomName, characterId, MODE_TOURN_FINALS, "1V1", "Arena01", 2, 3, false, false, now);
      PvpRoomJoinStore.upsertRoomMember(conn, roomSerial, characterId, safeName, team, team - 1, true);
      updateMatchRoom(conn, match.matchId(), roomSerial, now);
      PvpTournamentStore.setTournamentRoomSerial(conn, seasonId, characterId, roomSerial, now);
      created = true;
    } else if (!joinExistingFinalsRoom(conn, seasonId, roomSerial, characterId, safeName, team, now)) {
      return new FinalsRoomJoinResult(false, 1, false, null, null, 0);
    }
    PvpMatchViews.RoomSnapshot snapshot = PvpRoomCatalog.loadRoomSnapshot(conn, roomSerial);
    PvpMatchStore.TournamentMatch updatedMatch = PvpTournamentStore.findFinalsMatchByRoom(conn, roomSerial);
    return new FinalsRoomJoinResult(true, 0, created, snapshot, updatedMatch, entry.prelimWins());
  }

  private static void updateMatchRoom(Connection conn, long matchId, int roomSerial, long now)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE pvp_tournament_match SET room_serial=?, state='IN_ROOM', started_at=?, updated_at=? "
            + "WHERE match_id=?")) {
      ps.setInt(1, roomSerial);
      ps.setLong(2, now);
      ps.setLong(3, now);
      ps.setLong(4, matchId);
      ps.executeUpdate();
    }
  }

  private static boolean joinExistingFinalsRoom(
      Connection conn, int seasonId, int roomSerial, int characterId, String name, int team, long now)
      throws SQLException {
    List<PvpMatchStore.RoomMemberRow> members = PvpMatchStore.loadRoomMembers(conn, roomSerial);
    for (PvpMatchStore.RoomMemberRow member : members) {
      if (member.characterId() == characterId) {
        return true;
      }
    }
    if (PvpRoomJoinStore.hasActiveRoomOtherThan(conn, characterId, roomSerial)
        || PvpRoomJoinStore.isQueued(conn, characterId)) {
      return false;
    }
    PvpRoomJoinStore.upsertRoomMember(conn, roomSerial, characterId, name, team, team - 1, true);
    PvpTournamentStore.setTournamentRoomSerial(conn, seasonId, characterId, roomSerial, now);
    if (members.size() + 1 >= 2) {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE pvp_room SET is_playing=1, state='PLAYING', updated_at=? "
              + "WHERE room_serial=? AND state='WAITING'")) {
        ps.setLong(1, now);
        ps.setInt(2, roomSerial);
        ps.executeUpdate();
      }
    }
    return true;
  }

  static SeasonRewardResult claimTournamentParticipationReward(
      P12WaveStateDao dao, int seasonId, int characterId) {
    if (dao == null || seasonId <= 0 || characterId <= 0) {
      return new SeasonRewardResult(false, TOURN_NONE, 0L, 0L);
    }
    return dao.runAtomic(true, conn -> claimTournamentRewardAtomic(conn, seasonId, characterId));
  }

  private static SeasonRewardResult claimTournamentRewardAtomic(
      Connection conn, int seasonId, int characterId) throws SQLException {
    ensureSchema(conn);
    PvpMatchStore.TournamentEntry entry = PvpTournamentStore.loadTournamentEntry(conn, seasonId, characterId);
    if (entry == null || TOURN_CANCELLED.equals(entry.state()) || entry.rewardClaimed()) {
      String state = entry == null ? TOURN_NONE : entry.state();
      return new SeasonRewardResult(false, state, 0L, 0L);
    }
    if (!PvpMatchStore.hasCompletedTournamentMatch(conn, seasonId, characterId)) {
      return new SeasonRewardResult(false, entry.state(), 0L, 0L);
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE pvp_tournament_entry SET reward_claimed=1, updated_at=? "
            + "WHERE season_id=? AND character_id=? AND reward_claimed=0")) {
      ps.setLong(1, System.currentTimeMillis());
      ps.setInt(2, seasonId);
      ps.setInt(3, characterId);
      if (ps.executeUpdate() == 0) {
        return new SeasonRewardResult(false, entry.state(), 0L, 0L);
      }
    }
    long[] reward = tournamentRewardForState(entry.state());
    PvpMatchStore.creditWalletIfPresent(conn, characterId, reward[0], reward[1]);
    return new SeasonRewardResult(true, entry.state(), reward[0], reward[1]);
  }

  private static long[] tournamentRewardForState(String state) {
    return switch (state == null ? "" : state) {
      case TOURN_WINNER -> new long[] {20000L, 200L};
      case TOURN_QUALIFIED_FINALS, TOURN_ELIMINATED -> new long[] {10000L, 100L};
      default -> new long[] {5000L, 50L};
    };
  }
}
