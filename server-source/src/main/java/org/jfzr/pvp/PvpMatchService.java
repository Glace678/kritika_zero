// 【模块职责】基于 SQLite 管理 PVP 匹配队列、房间回合、Glicko-2 天梯结算与赛季奖励。
// 【上游入口与下游输出】P12SocialService 按 57 个唯一 PvpSystem opcode（62 行 wire）委派至此。
// 【线程模型与不变量】所有状态变更与双边结算走 runAtomic；拒绝自对局、重复结算和重复领奖。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更评分或奖励规则后运行 PhaseEPvpRaidRegression。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.pvp.arena.PracticeRating;
import org.jfzr.pvp.arena.PvpCombatLedger;
import org.jfzr.pvp.arena.PvpScoreBoardQueries;
import org.jfzr.pvp.arena.PvpWirePayloads;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class PvpMatchService {
  public static final int DEFAULT_SEASON_ID = 1;
  public static final int OP_S2C_SCORE_CHANGED = PvpWirePayloads.OP_S2C_SCORE_CHANGED;
  public static final long DEFAULT_REVIVE_COOLDOWN_MS = PvpCombatLedger.DEFAULT_REVIVE_COOLDOWN_MS;
  public static final int OP_CANCEL_PRELIM = 0x035B;
  public static final int OP_ENTRY_SELECT = 0x059E;
  public static final int OP_ENTRY_TIMEOUT = 0x081C;
  public static final int OP_LEAVE_ROOM = 0x0880;
  public static final int OP_TOURN_PART_INFO = 0x0B2F;
  public static final int OP_CREATE_PVP_ITEM = 0x0B5B;
  public static final int OP_KICK = 0x1073;
  public static final int OP_TOURN_RANK_INFO = 0x10DE;
  public static final int OP_JOIN_SIEGE_ENTRY = 0x12E6;
  public static final int OP_SIEGE_RESULT = 0x147D;
  public static final int OP_CHANGE_LEADER = 0x1915;
  public static final int OP_GIVE_UP = 0x20ED;
  public static final int OP_REFRESH_SIEGE = 0x2642;
  public static final int OP_TEAM_ROUND_START = 0x26F1;
  public static final int OP_TOURN_FINAL_IDS = 0x2F1A;
  public static final int OP_KICK_SIEGE_ENTRY = 0x31F4;
  public static final int OP_JOIN_ROOM = 0x37D6;
  public static final int OP_ROOM_LIST = 0x38D2;
  public static final int OP_JOIN_CHANNEL = 0x4040;
  public static final int OP_WATCH_ROOM_INFO = 0x42AD;
  public static final int OP_INVITE_PLAYER_LIST = 0x43D7;
  public static final int OP_ENTRY_SHOW = 0x516C;
  public static final int OP_ADD_SCORE = 0x5B0F;
  public static final int OP_TOURN_FINALS_INFO = 0x5CAF;
  public static final int OP_TOURN_MATCH_LIST = 0x60C0;
  public static final int OP_TOURN_WINNER = 0x658E;
  public static final int OP_TOURN_UPDATE_CANCEL = 0x65F4;
  public static final int OP_TOURN_RANK_LIST = 0x6836;
  public static final int OP_RANK_LIST = 0x6897;
  public static final int OP_START_PVP = 0x6BC3;
  public static final int OP_SET_AWAITING = 0x6DB9;
  public static final int OP_CANCEL_APPLY_TOURN = 0x6F63;
  public static final int OP_REVIVE = 0x73F9;
  public static final int OP_READY = 0x7C79;
  public static final int OP_MVP = 0x848F;
  public static final int OP_REQ_JOIN_CHANNEL = 0x8796;
  public static final int OP_JOIN_FINALS_ROOM = 0x889B;
  public static final int OP_CHANGE_ROOM_INFO = 0x8BD7;
  public static final int OP_CHANNEL_LIST = 0x8CE2;
  public static final int OP_CHANGE_LIST_TYPE = 0x91F9;
  public static final int OP_JOIN_PRELIM = 0x94D9;
  public static final int OP_RETURN_CHANNEL = 0x9616;
  public static final int OP_RETURN_ROOM = 0xA0BE;
  public static final int OP_LEAVE_SIEGE_ENTRY = 0xA733;
  public static final int OP_SCORE_BOARD = 0xA7A5;
  public static final int OP_SLOW_DESTROY = 0xA928;
  public static final int OP_INVITE_PLAYER = 0xACB5;
  public static final int OP_REQ_RETURN_CHANNEL = 0xB539;
  public static final int OP_APPLY_TOURN = 0xC46B;
  public static final int OP_JOIN_SIEGE = 0xC781;
  public static final int OP_CREATE_ROOM = 0xD178;
  public static final int OP_TOURN_PART_REWARD = 0xDEFA;
  public static final int OP_TOURN_FINALS_ROOM = 0xE00E;
  public static final int OP_SLOT_CLOSE = 0xE8D5;
  public static final int OP_COUNTDOWN_END = 0xEBF4;
  public static final int OP_WIN_SUBSTAGE = 0xF209;
  public static final int OP_TRIAL = 0xF402;

  public static final Set<Integer> SUPPORTED_OPCODES = Set.of(
      OP_CANCEL_PRELIM, OP_ENTRY_SELECT, OP_ENTRY_TIMEOUT, OP_LEAVE_ROOM, OP_TOURN_PART_INFO,
      OP_CREATE_PVP_ITEM, OP_KICK, OP_TOURN_RANK_INFO, OP_JOIN_SIEGE_ENTRY, OP_SIEGE_RESULT,
      OP_CHANGE_LEADER, OP_GIVE_UP, OP_REFRESH_SIEGE, OP_TEAM_ROUND_START, OP_TOURN_FINAL_IDS,
      OP_KICK_SIEGE_ENTRY, OP_JOIN_ROOM, OP_ROOM_LIST, OP_JOIN_CHANNEL, OP_WATCH_ROOM_INFO,
      OP_INVITE_PLAYER_LIST, OP_ENTRY_SHOW, OP_ADD_SCORE, OP_TOURN_FINALS_INFO, OP_TOURN_MATCH_LIST,
      OP_TOURN_WINNER, OP_TOURN_UPDATE_CANCEL, OP_TOURN_RANK_LIST, OP_RANK_LIST, OP_START_PVP,
      OP_SET_AWAITING, OP_CANCEL_APPLY_TOURN, OP_REVIVE, OP_READY, OP_MVP, OP_REQ_JOIN_CHANNEL,
      OP_JOIN_FINALS_ROOM, OP_CHANGE_ROOM_INFO, OP_CHANNEL_LIST, OP_CHANGE_LIST_TYPE, OP_JOIN_PRELIM,
      OP_RETURN_CHANNEL, OP_RETURN_ROOM, OP_LEAVE_SIEGE_ENTRY, OP_SCORE_BOARD, OP_SLOW_DESTROY,
      OP_INVITE_PLAYER, OP_REQ_RETURN_CHANNEL, OP_APPLY_TOURN, OP_JOIN_SIEGE, OP_CREATE_ROOM,
      OP_TOURN_PART_REWARD, OP_TOURN_FINALS_ROOM, OP_SLOT_CLOSE, OP_COUNTDOWN_END, OP_WIN_SUBSTAGE,
      OP_TRIAL);

  private PvpMatchService() {}

  public record PvpRankRow(
      int rank, int characterId, String playerName, int rating,
      int wins, int losses, int draws, int streak, String tier, int gradeNumber) {}

  public record MatchSettlement(
      long matchId, int roomSerial, int winnerId, int loserId, boolean draw,
      int winnerBefore, int winnerAfter, int loserBefore, int loserAfter,
      String winnerTier, String loserTier) {}

  public record MatchHistoryRow(
      long matchId, int roomSerial, int seasonId, String mode, int winnerId, int loserId,
      boolean draw, int winnerBefore, int winnerAfter, int loserBefore, int loserAfter, long settledAt) {}

  public record QueueMatchResult(boolean matched, int roomSerial, int opponentId, String status) {}

  public record SeasonRewardResult(boolean claimed, String tier, long goldReward, long diaReward) {}

  public record CombatEventResult(
      boolean accepted, int redScore, int blueScore, int fightEndScore, boolean settled,
      MatchSettlement settlement, int mvpCharacterId, Packet scoreChangedPacket) {
    static CombatEventResult rejected() {
      return new CombatEventResult(false, 0, 0, 0, false, null, 0, null);
    }
  }

  public static boolean supports(int opcode) {
    return SUPPORTED_OPCODES.contains(opcode);
  }

  public static String tierForRating(int rating) {
    if (rating < 1200) {
      return "IRON";
    }
    if (rating < 1400) {
      return "BRONZE";
    }
    if (rating < 1600) {
      return "SILVER";
    }
    if (rating < 1800) {
      return "GOLD";
    }
    if (rating < 2000) {
      return "PLATINUM";
    }
    if (rating < 2200) {
      return "DIAMOND";
    }
    return "MASTER";
  }

  public static int gradeForRating(int rating) {
    if (rating < 1200) {
      return 1;
    }
    if (rating < 1400) {
      return 2;
    }
    if (rating < 1600) {
      return 3;
    }
    if (rating < 1800) {
      return 4;
    }
    if (rating < 2000) {
      return 5;
    }
    if (rating < 2200) {
      return 6;
    }
    return 7;
  }

  public static void ensureSchema(Connection connection) throws SQLException {
    try (Statement stmt = connection.createStatement()) {
      for (String ddl : PvpMatchStore.SCHEMA_DDL) {
        stmt.execute(ddl);
      }
    }
  }

  public static boolean hasTable(Connection connection, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  public static QueueMatchResult enqueue(
      P12WaveStateDao dao, int characterId, String playerName, String mode) {
    if (dao == null || characterId <= 0) {
      return new QueueMatchResult(false, 0, 0, "INVALID_PLAYER");
    }
    String safeMode = mode == null || mode.isBlank() ? "RANKED_1V1" : mode;
    String safeName = playerName == null ? "" : playerName;
    return dao.runAtomic(true, conn -> enqueueAtomic(conn, characterId, safeName, safeMode));
  }

  private static QueueMatchResult enqueueAtomic(
      Connection conn, int characterId, String playerName, String mode) throws SQLException {
    ensureSchema(conn);
    if (PvpMatchStore.hasActiveRoomOtherThan(conn, characterId, 0)) {
      return new QueueMatchResult(false, 0, 0, "IN_ACTIVE_ROOM");
    }
    long accountId = PvpMatchStore.resolveAccountId(conn, characterId);
    if (accountId > 0L && PvpMatchStore.hasSameAccountActive(conn, characterId, accountId)) {
      return new QueueMatchResult(false, 0, 0, "SAME_ACCOUNT_ACTIVE");
    }
    long now = System.currentTimeMillis();
    int myRating = PvpMatchStore.ensurePlayerRating(conn, characterId, playerName, now)[0];
    PvpMatchStore.QueuedOpponent opponent =
        PvpMatchStore.findQueuedOpponent(conn, mode, characterId, myRating, accountId);
    if (opponent == null || opponent.characterId() <= 0) {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO pvp_match_queue(character_id,player_name,mode,rating,status,queued_at) "
              + "VALUES(?,?,?,?,'WAITING',?) ON CONFLICT(character_id) DO UPDATE SET "
              + "mode=excluded.mode,rating=excluded.rating,status='WAITING',queued_at=excluded.queued_at")) {
        ps.setInt(1, characterId);
        ps.setString(2, playerName);
        ps.setString(3, mode);
        ps.setInt(4, myRating);
        ps.setLong(5, now);
        ps.executeUpdate();
      }
      return new QueueMatchResult(false, 0, 0, "QUEUED");
    }
    int oppId = opponent.characterId();
    String oppName = opponent.playerName();
    int roomSerial = PvpMatchStore.insertRoom(conn, "Match-" + oppId + "-" + characterId,
        oppId, mode, "1V1", "Arena01", 2, 3, true, true, now);
    PvpMatchStore.upsertRoomMember(conn, roomSerial, oppId, oppName, 1, 0, true);
    PvpMatchStore.upsertRoomMember(conn, roomSerial, characterId, playerName, 2, 0, true);
    try (PreparedStatement del = conn.prepareStatement("DELETE FROM pvp_match_queue WHERE character_id IN (?,?)")) {
      del.setInt(1, oppId);
      del.setInt(2, characterId);
      del.executeUpdate();
    }
    return new QueueMatchResult(true, roomSerial, oppId, "MATCHED");
  }

  public static int createRoom(
      P12WaveStateDao dao, int hostId, String hostName, String roomName,
      String battleType, String mapId, int maxPlayers, int fightEndScore, boolean isRanked) {
    if (dao == null || hostId <= 0) {
      return 0;
    }
    String safeName = roomName == null || roomName.isBlank() ? "ArenaRoom" : roomName;
    String safeType = battleType == null || battleType.isBlank() ? "1V1" : battleType;
    String safeMap = mapId == null || mapId.isBlank() ? "Arena01" : mapId;
    int cap = Math.max(2, Math.min(8, maxPlayers));
    int targetScore = Math.max(1, fightEndScore);
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      if (PvpMatchStore.hasActiveRoomOtherThan(conn, hostId, 0)
          || PvpMatchStore.isQueued(conn, hostId)) {
        return 0;
      }
      long now = System.currentTimeMillis();
      PvpMatchStore.ensurePlayerRating(conn, hostId, hostName, now);
      int roomSerial = PvpMatchStore.insertRoom(conn, safeName, hostId, safeType, safeType,
          safeMap, cap, targetScore, isRanked, false, now);
      PvpMatchStore.upsertRoomMember(conn, roomSerial, hostId, hostName == null ? "" : hostName, 1, 0, false);
      return roomSerial;
    });
  }

  public static boolean joinRoom(
      P12WaveStateDao dao, int roomSerial, int characterId, String playerName, int team) {
    if (dao == null || roomSerial <= 0 || characterId <= 0) {
      return false;
    }
    int safeTeam = team == 2 ? 2 : 1;
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      return PvpMatchStore.joinRoom(conn, roomSerial, characterId, playerName, safeTeam);
    });
  }

  public static CombatEventResult recordCombatKill(
      P12WaveStateDao dao, int roomSerial, int killerId, int victimId) {
    return recordCombatKill(dao, roomSerial, killerId, victimId, List.of(), System.currentTimeMillis());
  }

  public static CombatEventResult recordCombatKill(
      P12WaveStateDao dao, int roomSerial, int killerId, int victimId,
      List<Integer> assistIds, long nowMs) {
    if (dao == null || roomSerial <= 0 || killerId <= 0 || victimId <= 0 || killerId == victimId) {
      return CombatEventResult.rejected();
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
      var mutation = PvpCombatLedger.recordKill(conn, roomSerial, killerId, victimId, assistIds, ts);
      return finalizeCombatMutation(conn, roomSerial, mutation, ts);
    });
  }

  public static CombatEventResult recordCombatDamage(
      P12WaveStateDao dao, int roomSerial, int attackerId, int defenderId, long damageAmount) {
    return recordCombatDamage(dao, roomSerial, attackerId, defenderId, damageAmount,
        System.currentTimeMillis());
  }

  public static CombatEventResult recordCombatDamage(
      P12WaveStateDao dao, int roomSerial, int attackerId, int defenderId,
      long damageAmount, long nowMs) {
    if (dao == null || roomSerial <= 0 || attackerId <= 0 || defenderId <= 0
        || attackerId == defenderId || damageAmount <= 0L) {
      return CombatEventResult.rejected();
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
      var mutation = PvpCombatLedger.recordDamage(conn, roomSerial, attackerId, defenderId, damageAmount, ts);
      return finalizeCombatMutation(conn, roomSerial, mutation, ts);
    });
  }

  public static CombatEventResult recordAuthoritativeSubstageWin(
      P12WaveStateDao dao, int roomSerial, int winnerId) {
    return recordAuthoritativeSubstageWin(dao, roomSerial, winnerId, System.currentTimeMillis());
  }

  public static CombatEventResult recordAuthoritativeSubstageWin(
      P12WaveStateDao dao, int roomSerial, int winnerId, long nowMs) {
    if (dao == null || roomSerial <= 0 || winnerId <= 0) {
      return CombatEventResult.rejected();
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
      var mutation = PvpCombatLedger.recordSubstageWin(conn, roomSerial, winnerId, ts);
      return finalizeCombatMutation(conn, roomSerial, mutation, ts);
    });
  }

  public static PvpCombatLedger.ReviveOutcome requestRevive(
      P12WaveStateDao dao, int characterId, String fallbackName, long nowMs) {
    if (dao == null || characterId <= 0) {
      return PvpCombatLedger.ReviveOutcome.rejected();
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      return PvpCombatLedger.attemptRevive(
          conn, characterId, fallbackName, nowMs, DEFAULT_REVIVE_COOLDOWN_MS);
    });
  }

  private static CombatEventResult finalizeCombatMutation(
      Connection conn, int roomSerial, PvpCombatLedger.CombatMutation mutation, long nowMs)
      throws SQLException {
    if (!mutation.accepted()) {
      return CombatEventResult.rejected();
    }
    Packet scorePacket = PvpWirePayloads.encodeScoreChanged(mutation.redScore(), mutation.blueScore());
    if (!mutation.reachedEnd()) {
      return new CombatEventResult(true, mutation.redScore(), mutation.blueScore(),
          mutation.fightEndScore(), false, null, 0, scorePacket);
    }
    int mvpId = PvpScoreBoardQueries.resolveMvpCandidate(conn, roomSerial, mutation.winnerId(), false);
    int settlementWinner = mvpId > 0 ? mvpId : mutation.winnerId();
    MatchSettlement settlement = recordResult(
        conn, roomSerial, mutation.ranked(), settlementWinner, mutation.loserId(), false, nowMs);
    return new CombatEventResult(true, mutation.redScore(), mutation.blueScore(),
        mutation.fightEndScore(), true, settlement, settlementWinner, scorePacket);
  }

  public static MatchSettlement settleMatch(
      P12WaveStateDao dao, int roomSerial, int winnerId, int loserId, boolean draw) {
    if (dao == null || roomSerial <= 0 || winnerId <= 0 || loserId <= 0 || winnerId == loserId) {
      throw new BusinessRejectionException("Invalid match settlement participants");
    }
    return dao.runAtomic(true, conn -> settleMatchAtomic(conn, roomSerial, winnerId, loserId, draw));
  }

  private static MatchSettlement settleMatchAtomic(
      Connection conn, int roomSerial, int winnerId, int loserId, boolean draw) throws SQLException {
    ensureSchema(conn);
    PvpMatchStore.RoomMeta meta = PvpMatchStore.loadRoomMeta(conn, roomSerial);
    if (meta == null || !"PLAYING".equals(meta.state())) {
      throw new BusinessRejectionException("Room is not in PLAYING state: " + roomSerial);
    }
    if (!PvpMatchStore.verifyOpposingMembers(conn, roomSerial, winnerId, loserId)) {
      throw new BusinessRejectionException("Participants must be opposing members of room: " + roomSerial);
    }
    if (meta.ranked() && PvpMatchStore.sameAccount(conn, winnerId, loserId)) {
      throw new BusinessRejectionException("Same-account ranked settlement rejected");
    }
    return recordResult(conn, roomSerial, meta.ranked(), winnerId, loserId, draw, System.currentTimeMillis());
  }

  static MatchSettlement recordResult(
      Connection conn, int roomSerial, boolean ranked, int winnerId, int loserId,
      boolean draw, long now) throws SQLException {
    if (ranked && PvpMatchStore.sameAccount(conn, winnerId, loserId)) {
      int wRating = PvpMatchStore.readRatingPoints(conn, winnerId);
      int lRating = PvpMatchStore.readRatingPoints(conn, loserId);
      PvpMatchStore.markRoomSettled(conn, roomSerial, now);
      return new MatchSettlement(0L, roomSerial, winnerId, loserId, draw,
          wRating, wRating, lRating, lRating, tierForRating(wRating), tierForRating(lRating));
    }
    int wBefore;
    int wAfter;
    int lBefore;
    int lAfter;
    if (ranked) {
      PracticeRating wOld = PvpMatchStore.loadPracticeRating(conn, winnerId, now);
      PracticeRating lOld = PvpMatchStore.loadPracticeRating(conn, loserId, now);
      PracticeRating.Result wRes = draw ? PracticeRating.Result.DRAW : PracticeRating.Result.WIN;
      PracticeRating.Result lRes = draw ? PracticeRating.Result.DRAW : PracticeRating.Result.LOSS;
      PracticeRating wNew = wOld.period(List.of(new PracticeRating.Game(lOld, wRes)));
      PracticeRating lNew = lOld.period(List.of(new PracticeRating.Game(wOld, lRes)));
      wBefore = Math.max(0, (int) Math.round(wOld.points()));
      wAfter = Math.max(0, (int) Math.round(wNew.points()));
      lBefore = Math.max(0, (int) Math.round(lOld.points()));
      lAfter = Math.max(0, (int) Math.round(lNew.points()));
      int decisive = draw ? 0 : 1;
      int tied = 1 - decisive;
      PvpMatchStore.applyRatingUpdate(conn, winnerId, wNew, wAfter, decisive, 0, tied, now);
      PvpMatchStore.applyRatingUpdate(conn, loserId, lNew, lAfter, 0, decisive, tied, now);
    } else {
      wBefore = Math.max(0, PvpMatchStore.readRatingPoints(conn, winnerId));
      wAfter = wBefore;
      lBefore = Math.max(0, PvpMatchStore.readRatingPoints(conn, loserId));
      lAfter = lBefore;
    }
    long matchId = PvpMatchStore.insertMatchHistory(
        conn, roomSerial, winnerId, loserId, draw, wBefore, wAfter, lBefore, lAfter, now);
    PvpMatchStore.markRoomSettled(conn, roomSerial, now);
    return new MatchSettlement(matchId, roomSerial, winnerId, loserId, draw,
        wBefore, wAfter, lBefore, lAfter, tierForRating(wAfter), tierForRating(lAfter));
  }

  public static boolean closeSeason(P12WaveStateDao dao, int seasonId) {
    if (dao == null || seasonId <= 0) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      String sql = "INSERT INTO pvp_season_state(season_id,is_ended,ended_at) VALUES(?,1,?) "
          + "ON CONFLICT(season_id) DO UPDATE SET is_ended=1, ended_at=excluded.ended_at";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, seasonId);
        ps.setLong(2, System.currentTimeMillis());
        return ps.executeUpdate() > 0;
      }
    });
  }

  public static SeasonRewardResult claimSeasonReward(
      P12WaveStateDao dao, int characterId, int seasonId) {
    if (dao == null || characterId <= 0) {
      return new SeasonRewardResult(false, "UNRANKED", 0L, 0L);
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      String tier = "UNRANKED";
      int claimed = 1;
      int totalMatches = 0;
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT tier, season_reward_claimed, wins + losses + draws "
              + "FROM pvp_player_rating WHERE character_id=? AND season_id=?")) {
        ps.setInt(1, characterId);
        ps.setInt(2, seasonId);
        try (ResultSet rs = ps.executeQuery()) {
          if (!rs.next()) {
            return new SeasonRewardResult(false, "UNRANKED", 0L, 0L);
          }
          tier = rs.getString(1);
          claimed = rs.getInt(2);
          totalMatches = rs.getInt(3);
        }
      }
      if (!PvpMatchStore.isSeasonEnded(conn, seasonId) || totalMatches <= 0 || claimed != 0) {
        return new SeasonRewardResult(false, tier, 0L, 0L);
      }
      long[] reward = seasonRewardForTier(tier);
      try (PreparedStatement up = conn.prepareStatement(
          "UPDATE pvp_player_rating SET season_reward_claimed=1, updated_at=? WHERE character_id=? AND season_id=?")) {
        up.setLong(1, System.currentTimeMillis());
        up.setInt(2, characterId);
        up.setInt(3, seasonId);
        up.executeUpdate();
      }
      PvpMatchStore.creditWalletIfPresent(conn, characterId, reward[0], reward[1]);
      return new SeasonRewardResult(true, tier, reward[0], reward[1]);
    });
  }

  public static long[] seasonRewardForTier(String tier) {
    return switch (tier == null ? "" : tier) {
      case "MASTER" -> new long[] {50000L, 500L};
      case "DIAMOND" -> new long[] {30000L, 300L};
      case "PLATINUM" -> new long[] {20000L, 200L};
      case "GOLD" -> new long[] {12000L, 120L};
      case "SILVER" -> new long[] {6000L, 60L};
      case "BRONZE" -> new long[] {3000L, 30L};
      default -> new long[] {1000L, 10L};
    };
  }

  public static List<PvpRankRow> leaderboard(P12WaveStateDao dao, int limit) {
    return PvpMatchViews.leaderboard(dao, limit);
  }

  public static boolean dequeue(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      try (PreparedStatement ps = conn.prepareStatement("DELETE FROM pvp_match_queue WHERE character_id=?")) {
        ps.setInt(1, characterId);
        return ps.executeUpdate() > 0;
      }
    });
  }

  public static void leaveRoom(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return;
    }
    dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      leaveActiveRoomAtomic(conn, characterId);
      return null;
    });
  }

  public static void onDisconnect(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return;
    }
    dao.runAtomic(true, conn -> {
      onDisconnectAtomic(conn, characterId);
      return null;
    });
  }

  private static void onDisconnectAtomic(Connection conn, int characterId) throws SQLException {
    if (hasTable(conn, "pvp_match_queue")) {
      PvpMatchStore.deleteQueueEntry(conn, characterId);
    }
    if (!hasTable(conn, "pvp_room") || !hasTable(conn, "pvp_room_member")) {
      return;
    }
    leaveActiveRoomAtomic(conn, characterId);
  }

  static void leaveActiveRoomAtomic(Connection conn, int characterId) throws SQLException {
    int roomSerial = PvpMatchStore.findActiveRoom(conn, characterId);
    if (roomSerial <= 0) {
      return;
    }
    PvpMatchStore.ActiveRoomInfo room = PvpMatchStore.loadActiveRoomInfo(conn, roomSerial);
    if (room == null) {
      return;
    }
    long now = System.currentTimeMillis();
    if ("PLAYING".equals(room.state())) {
      int opponentId = PvpMatchStore.findOpponentInRoom(conn, roomSerial, characterId);
      if (room.ranked() && opponentId > 0) {
        recordResult(conn, roomSerial, true, opponentId, characterId, false, now);
      } else {
        PvpMatchStore.markRoomSettled(conn, roomSerial, now);
      }
      return;
    }
    if ("WAITING".equals(room.state())) {
      PvpMatchStore.removeRoomMember(conn, roomSerial, characterId);
      int nextHost = PvpMatchStore.findNextHostInRoom(conn, roomSerial);
      if (nextHost <= 0) {
        PvpMatchStore.markRoomSettled(conn, roomSerial, now);
      } else if (room.hostId() == characterId) {
        PvpMatchStore.updateRoomHost(conn, roomSerial, nextHost, now);
      }
    }
  }

  public static List<MatchHistoryRow> history(P12WaveStateDao dao, int characterId, int limit) {
    return PvpMatchViews.history(dao, characterId, limit);
  }

  public static void handlePacket(
      P12WaveStateDao stateDao, int characterId, Session clientSession,
      Packet packet, Map<String, Object> overrides) {
    PvpPacketHandler.handle(stateDao, characterId, clientSession, packet, overrides);
  }
}
