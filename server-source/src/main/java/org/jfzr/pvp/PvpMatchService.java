// 【模块职责】基于 SQLite 管理 PVP 匹配队列、房间回合、Glicko-2 天梯结算与赛季奖励。
// 【上游入口与下游输出】P12SocialService 按 57 个唯一 PvpSystem opcode（62 行 wire）委派至此。
// 【线程模型与不变量】所有状态变更与双边结算走 runAtomic；拒绝自对局、重复结算和重复领奖。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更评分或奖励规则后运行 PhaseEPvpRaidRegression。
package org.jfzr.pvp;

import io.netty.channel.Channel;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.pvp.arena.PracticeRating;
import org.jfzr.protocol.ItemHash;
import org.jfzr.pvp.arena.PvpCombatLedger;
import org.jfzr.pvp.arena.PvpScoreBoardQueries;
import org.jfzr.pvp.arena.PvpWirePayloads;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class PvpMatchService {
  public static final int DEFAULT_SEASON_ID = 1;
  public static final int SOFT_RESET_ANCHOR = 1000;
  public static final double SOFT_RESET_KEEP_RATIO = 0.5;
  public static final long DAILY_PARTICIPATION_GOLD = 500L;
  public static final int DAILY_PARTICIPATION_POINTS = 50;
  public static final long DAILY_FIRST_WIN_GOLD = 1000L;
  public static final int DAILY_FIRST_WIN_POINTS = 100;
  public static final int DEFAULT_QUALIFY_WIN_THRESHOLD = 2;
  public static final String TOURN_NONE = "NONE";
  public static final String TOURN_REGISTERED = "REGISTERED";
  public static final String TOURN_CANCELLED = "CANCELLED";
  public static final String TOURN_PRELIM_MATCHING = "PRELIM_MATCHING";
  public static final String TOURN_QUALIFIED_FINALS = "QUALIFIED_FINALS";
  public static final String TOURN_ELIMINATED = "ELIMINATED";
  public static final String TOURN_WINNER = "WINNER";
  public static final String MODE_TOURN_PRELIM = "TOURNAMENT_PRELIM";
  public static final String MODE_TOURN_FINALS = "TOURNAMENT_FINALS";
  public static final int OP_S2C_ALL_COUNTDOWN_END = PvpWirePayloads.OP_S2C_ALL_COUNTDOWN_END;
  public static final String MODE_TRIAL = "TRIAL";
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
  public static final int OP_S2C_INVITE_PLAYER = 0x4066;
  public static final int OP_S2C_ROOM_LIST_APPENDING = 0x6050;

  private static final ThreadLocal<BiConsumer<Session, Packet>> TEST_PUSH_LISTENER = new ThreadLocal<>();
  private static volatile Supplier<Collection<Session>> onlineSessionSupplier = List::of;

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

  public record StartMatchResult(
      boolean started, int roomSerial, int stageHash, int timeStamp,
      int specialStageType, int roundNumber) {}

  public record CountdownResult(
      boolean accepted, boolean allCompleted, int completedCount, int activeCount,
      int roundNumber) {}

  public record RoundStartResult(
      boolean accepted, int roundNumber, int redTeamPlayerId, int blueTeamPlayerId,
      float[] redTeamPosition, float[] blueTeamPosition,
      float[] redTeamDirection, float[] blueTeamDirection) {}

  public record SeasonRotationResult(
      boolean rotated, int previousSeasonId, int newSeasonId, int carriedOverPlayers) {}

  public record SeasonRatingSnapshot(
      int seasonId, int characterId, String playerName, int rating, int peakRating,
      double deviation, double volatility, int wins, int losses, int draws,
      int streak, int maxStreak, String tier, boolean seasonRewardClaimed, long updatedAt) {}

  public record DailyPvpRewardResult(
      boolean claimed, String dayKey, int matchesPlayed, int wins,
      boolean participationClaimed, boolean firstWinClaimed,
      long grantedGold, int grantedPoints, long totalRewardGold, int totalRewardPoints) {}

  public record TournamentOpResult(
      boolean success, int resultCode, String state, int roomSerial, String detail) {}

  record FinalsRoomJoinResult(
      boolean success, int resultCode, boolean created,
      PvpMatchViews.RoomSnapshot room, PvpMatchStore.TournamentMatch match, int playerWinCount) {}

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

  public static int softResetRating(int previousRating) {
    int clamped = Math.max(0, previousRating);
    int compressed = (int) Math.round(
        SOFT_RESET_ANCHOR + (clamped - SOFT_RESET_ANCHOR) * SOFT_RESET_KEEP_RATIO);
    int floor = softResetTierFloor(clamped);
    return Math.max(0, Math.max(compressed, floor));
  }

  private static int softResetTierFloor(int rating) {
    if (rating >= 2200) {
      return 1600;
    }
    if (rating >= 2000) {
      return 1500;
    }
    if (rating >= 1800) {
      return 1400;
    }
    if (rating >= 1600) {
      return 1300;
    }
    if (rating >= 1400) {
      return 1200;
    }
    if (rating >= 1200) {
      return 1000;
    }
    return 0;
  }

  public static String dayKey(long nowMs) {
    return Instant.ofEpochMilli(nowMs).atZone(ZoneOffset.UTC).toLocalDate().toString();
  }

  public static void ensureSchema(Connection connection) throws SQLException {
    PvpMatchStore.ensureSchema(connection);
  }

  public static void setPushListenerForTest(BiConsumer<Session, Packet> listener) {
    if (listener == null) {
      TEST_PUSH_LISTENER.remove();
    } else {
      TEST_PUSH_LISTENER.set(listener);
    }
  }

  static BiConsumer<Session, Packet> pushListenerForTest() {
    return TEST_PUSH_LISTENER.get();
  }

  public static void setOnlineSessionSupplier(Supplier<Collection<Session>> supplier) {
    onlineSessionSupplier = supplier == null ? List::of : supplier;
  }

  static Collection<Session> onlineSessions() {
    Collection<Session> sessions = onlineSessionSupplier.get();
    return sessions == null ? List.of() : sessions;
  }

  static void broadcastPacketToRecipients(
      Set<Integer> recipientIds, int excludeCharacterId, Packet packet) {
    if (packet == null || recipientIds == null || recipientIds.isEmpty()) {
      return;
    }
    Set<Integer> seen = new HashSet<>();
    for (Session session : onlineSessions()) {
      if (session == null || session.isRevoked()) {
        continue;
      }
      Channel ch = session.channel();
      if (ch != null && !ch.isActive()) {
        continue;
      }
      int cid = session.characterId();
      if (cid <= 0 || cid == excludeCharacterId || !recipientIds.contains(cid) || !seen.add(cid)) {
        continue;
      }
      PvpPacketHandler.pushS2c(session, packet);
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
    PvpMatchStore.initRoomRoundState(
        conn, roomSerial, stageHashForMap("Arena01"), unixSeconds(now), now);
    try (PreparedStatement del = conn.prepareStatement("DELETE FROM pvp_match_queue WHERE character_id IN (?,?)")) {
      del.setInt(1, oppId);
      del.setInt(2, characterId);
      del.executeUpdate();
    }
    return new QueueMatchResult(true, roomSerial, oppId, "MATCHED");
  }

  static boolean isAllowedCustomRoomMode(String mode) {
    if (mode == null) {
      return false;
    }
    return switch (mode) {
      case "1V1", "DEATHMATCH", "TEAM", "PARTY" -> true;
      default -> false;
    };
  }

  static String normalizeCustomRoomMode(String requested, boolean isTrial) {
    if (isTrial) {
      return MODE_TRIAL;
    }
    if (requested == null) {
      return "1V1";
    }
    String upper = requested.trim().toUpperCase(Locale.ROOT);
    return isAllowedCustomRoomMode(upper) ? upper : "1V1";
  }

  public static int createRoom(
      P12WaveStateDao dao, int hostId, String hostName, String roomName,
      String battleType, String mapId, int maxPlayers, int fightEndScore, boolean isRanked) {
    if (dao == null || hostId <= 0) {
      return 0;
    }
    String safeName = roomName == null || roomName.isBlank() ? "ArenaRoom" : roomName;
    String safeType = normalizeCustomRoomMode(battleType, false);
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
      P12WaveStateDao dao, int roomSerial, int characterId, String playerName) {
    if (dao == null || roomSerial <= 0 || characterId <= 0) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      return PvpMatchStore.joinRoomAutoBalance(conn, roomSerial, characterId, playerName);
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

  static int stageHashForMap(String mapId) {
    String safeMap = mapId == null || mapId.isBlank() ? "Arena01" : mapId.trim();
    int hash = ItemHash.of(safeMap);
    return hash == 0 ? 1 : hash;
  }

  private static int unixSeconds(long nowMillis) {
    return (int) Math.max(1L, nowMillis / 1000L);
  }

  public static StartMatchResult startRoom(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return new StartMatchResult(false, 0, 0, 0, 0, 0);
    }
    return dao.runAtomic(true, conn -> startRoomAtomic(conn, characterId));
  }

  private static StartMatchResult startRoomAtomic(Connection conn, int characterId)
      throws SQLException {
    ensureSchema(conn);
    int room = PvpMatchStore.findActiveRoom(conn, characterId);
    if (room <= 0) {
      return new StartMatchResult(false, 0, 0, 0, 0, 0);
    }
    PvpMatchStore.RoomMeta meta = PvpMatchStore.loadRoomMeta(conn, room);
    if (meta == null || !"WAITING".equals(meta.state()) || meta.hostId() != characterId) {
      return new StartMatchResult(false, room, 0, 0, 0, 0);
    }
    if (!PvpMatchStore.canStartRoom(conn, room, characterId, meta.trial())) {
      return new StartMatchResult(false, room, 0, 0, 0, 0);
    }
    long now = System.currentTimeMillis();
    if (!PvpMatchStore.markRoomPlaying(conn, room, now)) {
      return new StartMatchResult(false, room, 0, 0, 0, 0);
    }
    int stageHash = stageHashForMap(meta.mapId());
    int timeStamp = unixSeconds(now);
    int specialStageType = meta.ranked() ? 1 : 0;
    PvpMatchStore.initRoomRoundState(conn, room, stageHash, timeStamp, now);
    return new StartMatchResult(true, room, stageHash, timeStamp, specialStageType, 1);
  }

  private record CountdownBroadcast(CountdownResult result, Set<Integer> recipientIds) {}

  public static CountdownResult completeCountdown(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return new CountdownResult(false, false, 0, 0, 0);
    }
    CountdownBroadcast outcome =
        dao.runAtomic(true, conn -> completeCountdownAtomic(conn, characterId));
    if (!outcome.recipientIds().isEmpty()) {
      broadcastPacketToRecipients(
          outcome.recipientIds(), characterId, PvpWirePayloads.encodeAllCountdownEnd());
    }
    return outcome.result();
  }

  private static CountdownBroadcast completeCountdownAtomic(Connection conn, int characterId)
      throws SQLException {
    ensureSchema(conn);
    int room = PvpMatchStore.findActiveRoom(conn, characterId);
    if (room <= 0) {
      return new CountdownBroadcast(new CountdownResult(false, false, 0, 0, 0), Set.of());
    }
    PvpMatchStore.RoomMeta meta = PvpMatchStore.loadRoomMeta(conn, room);
    if (meta == null || !"PLAYING".equals(meta.state())
        || !PvpMatchStore.isCombatant(conn, room, characterId)) {
      return new CountdownBroadcast(new CountdownResult(false, false, 0, 0, 0), Set.of());
    }
    long now = System.currentTimeMillis();
    PvpMatchStore.RoundState round = PvpMatchStore.ensureRoundState(
        conn, room, stageHashForMap(meta.mapId()), unixSeconds(now), now);
    boolean wasCompleted = round.countdownCompleted();
    PvpMatchStore.CountdownTally tally = PvpMatchStore.recordCountdownEnd(
        conn, room, round.roundNumber(), characterId, now);
    Set<Integer> recipients = !wasCompleted && tally.allCompleted()
        ? PvpMatchStore.listRoomRecipientIds(conn, room)
        : Set.of();
    CountdownResult res = new CountdownResult(
        true, tally.allCompleted(), tally.completedCount(), tally.activeCount(), tally.roundNumber());
    return new CountdownBroadcast(res, recipients);
  }

  public static RoundStartResult startTeamRound(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return rejectedRoundStart();
    }
    return dao.runAtomic(true, conn -> startTeamRoundAtomic(conn, characterId));
  }

  private static RoundStartResult startTeamRoundAtomic(Connection conn, int characterId)
      throws SQLException {
    ensureSchema(conn);
    int room = PvpMatchStore.findActiveRoom(conn, characterId);
    if (room <= 0) {
      return rejectedRoundStart();
    }
    PvpMatchStore.RoomMeta meta = PvpMatchStore.loadRoomMeta(conn, room);
    if (meta == null || !"PLAYING".equals(meta.state())) {
      return rejectedRoundStart();
    }
    List<Integer> redMembers = PvpMatchStore.listTeamMemberIds(conn, room, 1);
    List<Integer> blueMembers = PvpMatchStore.listTeamMemberIds(conn, room, 2);
    if (redMembers.isEmpty() || blueMembers.isEmpty()) {
      return rejectedRoundStart();
    }
    long now = System.currentTimeMillis();
    PvpMatchStore.RoundState round = PvpMatchStore.ensureRoundState(
        conn, room, stageHashForMap(meta.mapId()), unixSeconds(now), now);
    int roundNo = Math.max(1, round.roundNumber());
    int redId = redMembers.get((roundNo - 1) % redMembers.size());
    int blueId = blueMembers.get((roundNo - 1) % blueMembers.size());
    float[][] spawns = spawnVectorsForMap(meta.mapId());
    return new RoundStartResult(
        true, roundNo, redId, blueId, spawns[0], spawns[1], spawns[2], spawns[3]);
  }

  public static boolean isCountdownCompleted(P12WaveStateDao dao, int roomSerial) {
    if (dao == null || roomSerial <= 0) {
      return false;
    }
    return dao.runAtomic(false, conn -> {
      if (!hasTable(conn, "pvp_room_round_state")) {
        return false;
      }
      PvpMatchStore.RoundState state = PvpMatchStore.loadRoundState(conn, roomSerial);
      return state != null && state.countdownCompleted();
    });
  }

  private static RoundStartResult rejectedRoundStart() {
    float[] zero = {0.0F, 0.0F, 0.0F};
    return new RoundStartResult(false, 0, 0, 0, zero, zero, zero, zero);
  }

  private static float[][] spawnVectorsForMap(String mapId) {
    String key = mapId == null ? "" : mapId.trim();
    return switch (key) {
      case "Arena02" -> new float[][] {
        {-750.0F, 0.0F, 120.0F}, {750.0F, 0.0F, -120.0F},
        {1.0F, 0.0F, 0.0F}, {-1.0F, 0.0F, 0.0F}
      };
      case "Arena03" -> new float[][] {
        {-800.0F, 0.0F, 0.0F}, {800.0F, 0.0F, 0.0F},
        {1.0F, 0.0F, 0.0F}, {-1.0F, 0.0F, 0.0F}
      };
      default -> new float[][] {
        {-600.0F, 0.0F, 0.0F}, {600.0F, 0.0F, 0.0F},
        {1.0F, 0.0F, 0.0F}, {-1.0F, 0.0F, 0.0F}
      };
    };
  }

  private record CombatBroadcast(CombatEventResult result, Set<Integer> recipientIds) {}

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
    CombatBroadcast outcome = dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
      var mutation = PvpCombatLedger.recordKill(conn, roomSerial, killerId, victimId, assistIds, ts);
      return finalizeCombatMutation(conn, roomSerial, mutation, true, ts);
    });
    return emitCombatBroadcast(outcome);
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
    CombatBroadcast outcome = dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
      var mutation = PvpCombatLedger.recordDamage(conn, roomSerial, attackerId, defenderId, damageAmount, ts);
      return finalizeCombatMutation(conn, roomSerial, mutation, false, ts);
    });
    return emitCombatBroadcast(outcome);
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
    CombatBroadcast outcome = dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
      var mutation = PvpCombatLedger.recordSubstageWin(conn, roomSerial, winnerId, ts);
      return finalizeCombatMutation(conn, roomSerial, mutation, true, ts);
    });
    return emitCombatBroadcast(outcome);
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

  public static CombatEventResult onOnlineCombatKill(
      P12WaveStateDao dao, int killerId, int victimId, List<Integer> assistIds, long nowMs) {
    int roomSerial = findPlayingRoomForCharacter(dao, killerId);
    if (roomSerial <= 0) {
      return CombatEventResult.rejected();
    }
    CombatEventResult result = recordCombatKill(dao, roomSerial, killerId, victimId, assistIds, nowMs);
    if (result.accepted() && result.scoreChangedPacket() != null) {
      broadcastScorePacket(dao, roomSerial, result.scoreChangedPacket());
    }
    return result;
  }

  public static CombatEventResult onOnlineCombatDamage(
      P12WaveStateDao dao, int attackerId, int defenderId, long damageAmount, long nowMs) {
    int roomSerial = findPlayingRoomForCharacter(dao, attackerId);
    if (roomSerial <= 0) {
      return CombatEventResult.rejected();
    }
    return recordCombatDamage(dao, roomSerial, attackerId, defenderId, damageAmount, nowMs);
  }

  public static CombatEventResult onOnlineRoundEnd(
      P12WaveStateDao dao, int winnerCharacterId, long nowMs) {
    int roomSerial = findPlayingRoomForCharacter(dao, winnerCharacterId);
    if (roomSerial <= 0) {
      return CombatEventResult.rejected();
    }
    CombatEventResult result = recordAuthoritativeSubstageWin(dao, roomSerial, winnerCharacterId, nowMs);
    if (result.accepted() && result.scoreChangedPacket() != null) {
      broadcastScorePacket(dao, roomSerial, result.scoreChangedPacket());
    }
    return result;
  }

  private static int findPlayingRoomForCharacter(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return 0;
    }
    return dao.runAtomic(false, conn -> {
      if (!hasTable(conn, "pvp_room") || !hasTable(conn, "pvp_room_member")) {
        return 0;
      }
      int room = PvpMatchStore.findActiveRoom(conn, characterId);
      if (room <= 0) {
        return 0;
      }
      PvpMatchStore.RoomMeta meta = PvpMatchStore.loadRoomMeta(conn, room);
      return meta != null && "PLAYING".equals(meta.state()) ? room : 0;
    });
  }

  private static void broadcastScorePacket(P12WaveStateDao dao, int roomSerial, Packet packet) {
    Collection<Session> sessions = onlineSessions();
    if (dao == null || roomSerial <= 0 || packet == null || sessions.isEmpty()) {
      return;
    }
    Set<Integer> memberIds = dao.runAtomic(false, conn -> {
      if (!hasTable(conn, "pvp_room_member")) {
        return Set.of();
      }
      java.util.HashSet<Integer> ids = new java.util.HashSet<>();
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT character_id FROM pvp_room_member WHERE room_serial=?")) {
        ps.setInt(1, roomSerial);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            ids.add(rs.getInt(1));
          }
        }
      }
      return ids;
    });
    for (Session session : sessions) {
      if (session != null && !session.isRevoked() && memberIds.contains(session.characterId())) {
        PvpPacketHandler.pushS2c(session, packet);
      }
    }
  }


  private static CombatEventResult emitCombatBroadcast(CombatBroadcast outcome) {
    CombatEventResult res = outcome.result();
    if (res.accepted() && !outcome.recipientIds().isEmpty() && res.scoreChangedPacket() != null) {
      broadcastPacketToRecipients(outcome.recipientIds(), 0, res.scoreChangedPacket());
    }
    return res;
  }

  private static CombatBroadcast finalizeCombatMutation(
      Connection conn, int roomSerial, PvpCombatLedger.CombatMutation mutation,
      boolean scoreChanged, long nowMs) throws SQLException {
    if (!mutation.accepted()) {
      return new CombatBroadcast(CombatEventResult.rejected(), Set.of());
    }
    Packet scorePacket = PvpWirePayloads.encodeScoreChanged(mutation.redScore(), mutation.blueScore());
    Set<Integer> recipients = scoreChanged
        ? PvpMatchStore.listRoomRecipientIds(conn, roomSerial)
        : Set.of();
    if (!mutation.reachedEnd()) {
      return new CombatBroadcast(
          new CombatEventResult(true, mutation.redScore(), mutation.blueScore(),
              mutation.fightEndScore(), false, null, 0, scorePacket),
          recipients);
    }
    int mvpId = PvpScoreBoardQueries.resolveMvpCandidate(conn, roomSerial, mutation.winnerId(), false);
    int settlementWinner = mvpId > 0 ? mvpId : mutation.winnerId();
    int winTeam = mutation.redScore() >= mutation.fightEndScore() ? 1 : 2;
    int loseTeam = winTeam == 1 ? 2 : 1;
    List<Integer> winners = PvpMatchStore.listTeamMemberIds(conn, roomSerial, winTeam);
    List<Integer> losers = PvpMatchStore.listTeamMemberIds(conn, roomSerial, loseTeam);
    MatchSettlement settlement;
    if (winners.size() > 1 || losers.size() > 1) {
      settlement = recordTeamResult(
          conn, roomSerial, mutation.ranked(), winners, losers,
          settlementWinner, mutation.loserId(), false, nowMs);
    } else {
      settlement = recordResult(
          conn, roomSerial, mutation.ranked(), settlementWinner, mutation.loserId(), false, nowMs);
    }
    return new CombatBroadcast(
        new CombatEventResult(true, mutation.redScore(), mutation.blueScore(),
            mutation.fightEndScore(), true, settlement, settlementWinner, scorePacket),
        recipients);
  }

  private static MatchSettlement recordTeamResult(
      Connection conn, int roomSerial, boolean ranked,
      List<Integer> rawWinners, List<Integer> rawLosers,
      int primaryWinnerId, int primaryLoserId, boolean draw, long now) throws SQLException {
    List<Integer> winners = orderWithPrimaryFirst(rawWinners, primaryWinnerId);
    List<Integer> losers = orderWithPrimaryFirst(rawLosers, primaryLoserId);
    int seasonId = PvpMatchStore.activeSeasonId(conn);
    boolean sameAccount = hasCrossTeamSameAccount(conn, winners, losers);
    int leadWinner = winners.isEmpty() ? primaryWinnerId : winners.getFirst();
    int leadLoser = losers.isEmpty() ? primaryLoserId : losers.getFirst();
    if (ranked && sameAccount) {
      int wRating = PvpMatchStore.readRatingPoints(conn, seasonId, leadWinner);
      int lRating = PvpMatchStore.readRatingPoints(conn, seasonId, leadLoser);
      PvpMatchStore.markRoomSettled(conn, roomSerial, now);
      return new MatchSettlement(0L, roomSerial, leadWinner, leadLoser, draw,
          wRating, wRating, lRating, lRating, tierForRating(wRating), tierForRating(lRating));
    }
    Map<Integer, int[]> ratingChanges = settleTeamRatings(
        conn, roomSerial, seasonId, ranked, winners, losers, draw, now);
    long primaryMatchId = insertTeamMatchHistory(
        conn, roomSerial, seasonId, winners, losers, ratingChanges, draw, now);
    if (!sameAccount) {
      String day = dayKey(now);
      for (int winnerId : winners) {
        PvpMatchStore.recordDailyMatchProgress(conn, day, winnerId, !draw, now);
      }
      for (int loserId : losers) {
        PvpMatchStore.recordDailyMatchProgress(conn, day, loserId, false, now);
      }
    }
    PvpMatchStore.markRoomSettled(conn, roomSerial, now);
    int[] leadW = ratingChanges.getOrDefault(leadWinner, new int[] {PracticeRating.START, PracticeRating.START});
    int[] leadL = ratingChanges.getOrDefault(leadLoser, new int[] {PracticeRating.START, PracticeRating.START});
    return new MatchSettlement(primaryMatchId, roomSerial, leadWinner, leadLoser, draw,
        leadW[0], leadW[1], leadL[0], leadL[1], tierForRating(leadW[1]), tierForRating(leadL[1]));
  }

  private static Map<Integer, int[]> settleTeamRatings(
      Connection conn, int roomSerial, int seasonId, boolean ranked,
      List<Integer> winners, List<Integer> losers, boolean draw, long now) throws SQLException {
    Map<Integer, int[]> changes = new java.util.LinkedHashMap<>();
    if (!ranked) {
      for (int id : winners) {
        int pts = Math.max(0, PvpMatchStore.readRatingPoints(conn, seasonId, id));
        changes.put(id, new int[] {pts, pts});
      }
      for (int id : losers) {
        int pts = Math.max(0, PvpMatchStore.readRatingPoints(conn, seasonId, id));
        changes.put(id, new int[] {pts, pts});
      }
      return changes;
    }
    Map<Integer, String> names = PvpMatchStore.loadParticipantNames(conn, roomSerial);
    Map<Integer, PracticeRating> winnerOld = loadTeamRatings(conn, seasonId, winners, names, now);
    Map<Integer, PracticeRating> loserOld = loadTeamRatings(conn, seasonId, losers, names, now);
    PracticeRating avgWinner = averagePracticeRating(winnerOld.values());
    PracticeRating avgLoser = averagePracticeRating(loserOld.values());
    PracticeRating.Result wRes = draw ? PracticeRating.Result.DRAW : PracticeRating.Result.WIN;
    PracticeRating.Result lRes = draw ? PracticeRating.Result.DRAW : PracticeRating.Result.LOSS;
    int decisive = draw ? 0 : 1;
    int tied = 1 - decisive;
    for (int id : winners) {
      PracticeRating oldR = winnerOld.get(id);
      PracticeRating nextR = oldR.period(List.of(new PracticeRating.Game(avgLoser, wRes)));
      int before = Math.max(0, (int) Math.round(oldR.points()));
      int after = Math.max(0, (int) Math.round(nextR.points()));
      PvpMatchStore.applyRatingUpdate(conn, seasonId, id, nextR, after, decisive, 0, tied, now);
      changes.put(id, new int[] {before, after});
    }
    for (int id : losers) {
      PracticeRating oldR = loserOld.get(id);
      PracticeRating nextR = oldR.period(List.of(new PracticeRating.Game(avgWinner, lRes)));
      int before = Math.max(0, (int) Math.round(oldR.points()));
      int after = Math.max(0, (int) Math.round(nextR.points()));
      PvpMatchStore.applyRatingUpdate(conn, seasonId, id, nextR, after, 0, decisive, tied, now);
      changes.put(id, new int[] {before, after});
    }
    return changes;
  }

  private static Map<Integer, PracticeRating> loadTeamRatings(
      Connection conn, int seasonId, List<Integer> members, Map<Integer, String> names, long now)
      throws SQLException {
    Map<Integer, PracticeRating> out = new java.util.LinkedHashMap<>();
    for (int id : members) {
      PvpMatchStore.ensurePlayerRating(conn, seasonId, id, names.getOrDefault(id, ""), now);
      out.put(id, PvpMatchStore.loadPracticeRating(conn, seasonId, id, now));
    }
    return out;
  }

  private static PracticeRating averagePracticeRating(Collection<PracticeRating> ratings) {
    if (ratings.isEmpty()) {
      return PracticeRating.initial();
    }
    double sumPts = 0.0;
    double sumDev = 0.0;
    double sumVol = 0.0;
    for (PracticeRating r : ratings) {
      sumPts += r.points();
      sumDev += r.deviation();
      sumVol += r.volatility();
    }
    int count = ratings.size();
    return new PracticeRating(sumPts / count, sumDev / count, sumVol / count);
  }

  private static long insertTeamMatchHistory(
      Connection conn, int roomSerial, int seasonId,
      List<Integer> winners, List<Integer> losers,
      Map<Integer, int[]> ratingChanges, boolean draw, long now) throws SQLException {
    int pairs = Math.max(winners.size(), losers.size());
    long primaryMatchId = 0L;
    for (int i = 0; i < pairs; i++) {
      int wId = winners.get(i % winners.size());
      int lId = losers.get(i % losers.size());
      int[] wChange = ratingChanges.getOrDefault(wId, new int[] {PracticeRating.START, PracticeRating.START});
      int[] lChange = ratingChanges.getOrDefault(lId, new int[] {PracticeRating.START, PracticeRating.START});
      long matchId = PvpMatchStore.insertMatchHistory(
          conn, roomSerial, seasonId, wId, lId, draw,
          wChange[0], wChange[1], lChange[0], lChange[1], now);
      if (i == 0) {
        primaryMatchId = matchId;
      }
    }
    return primaryMatchId;
  }

  private static List<Integer> orderWithPrimaryFirst(List<Integer> members, int primaryId) {
    java.util.ArrayList<Integer> ordered = new java.util.ArrayList<>(members.size());
    if (primaryId > 0 && members.contains(primaryId)) {
      ordered.add(primaryId);
    }
    for (int id : members) {
      if (!ordered.contains(id)) {
        ordered.add(id);
      }
    }
    return ordered;
  }

  private static boolean hasCrossTeamSameAccount(
      Connection conn, List<Integer> winners, List<Integer> losers) throws SQLException {
    for (int wId : winners) {
      for (int lId : losers) {
        if (PvpMatchStore.sameAccount(conn, wId, lId)) {
          return true;
        }
      }
    }
    return false;
  }

  public static MatchSettlement settleMatch(
      P12WaveStateDao dao, int roomSerial, int winnerId, int loserId, boolean draw) {
    return settleMatch(dao, roomSerial, winnerId, loserId, draw, System.currentTimeMillis());
  }

  public static MatchSettlement settleMatch(
      P12WaveStateDao dao, int roomSerial, int winnerId, int loserId, boolean draw, long nowMs) {
    if (dao == null || roomSerial <= 0 || winnerId <= 0 || loserId <= 0 || winnerId == loserId) {
      throw new BusinessRejectionException("Invalid match settlement participants");
    }
    return dao.runAtomic(true,
        conn -> settleMatchAtomic(conn, roomSerial, winnerId, loserId, draw, nowMs));
  }

  private static MatchSettlement settleMatchAtomic(
      Connection conn, int roomSerial, int winnerId, int loserId, boolean draw, long nowMs)
      throws SQLException {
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
    return recordResult(conn, roomSerial, meta.ranked(), winnerId, loserId, draw, nowMs);
  }

  private static boolean isManagedSettlementRoom(PvpMatchStore.RoomMeta roomMeta) {
    if (roomMeta == null) {
      return false;
    }
    return roomMeta.ranked()
        || MODE_TOURN_PRELIM.equals(roomMeta.mode())
        || MODE_TOURN_FINALS.equals(roomMeta.mode());
  }

  private static boolean isDuplicateSettlement(
      Connection conn, int roomSerial, boolean ranked, PvpMatchStore.RoomMeta roomMeta)
      throws SQLException {
    if (roomMeta != null && "SETTLED".equals(roomMeta.state())) {
      return true;
    }
    boolean managed = ranked || isManagedSettlementRoom(roomMeta);
    return managed && PvpMatchStore.hasMatchHistoryForRoom(conn, roomSerial);
  }

  private static MatchSettlement rejectedSettlement(
      Connection conn, int seasonId, int roomSerial, int winnerId, int loserId,
      boolean draw, long now, PvpMatchStore.RoomMeta roomMeta) throws SQLException {
    int wRating = PvpMatchStore.readRatingPoints(conn, seasonId, winnerId);
    int lRating = PvpMatchStore.readRatingPoints(conn, seasonId, loserId);
    if (roomMeta == null || !"SETTLED".equals(roomMeta.state())) {
      PvpMatchStore.markRoomSettled(conn, roomSerial, now);
    }
    return new MatchSettlement(0L, roomSerial, winnerId, loserId, draw,
        wRating, wRating, lRating, lRating, tierForRating(wRating), tierForRating(lRating));
  }

  static MatchSettlement recordResult(
      Connection conn, int roomSerial, boolean ranked, int winnerId, int loserId,
      boolean draw, long now) throws SQLException {
    int seasonId = PvpMatchStore.activeSeasonId(conn);
    PvpMatchStore.RoomMeta roomMeta = PvpMatchStore.loadRoomMeta(conn, roomSerial);
    if (isDuplicateSettlement(conn, roomSerial, ranked, roomMeta)) {
      return rejectedSettlement(conn, seasonId, roomSerial, winnerId, loserId, draw, now, roomMeta);
    }
    boolean trialOrMissing = roomMeta == null || roomMeta.trial();
    boolean effectiveRanked = ranked && !trialOrMissing;
    boolean sameAccount = PvpMatchStore.sameAccount(conn, winnerId, loserId);
    if (effectiveRanked && sameAccount) {
      return rejectedSettlement(conn, seasonId, roomSerial, winnerId, loserId, draw, now, roomMeta);
    }
    int wBefore;
    int wAfter;
    int lBefore;
    int lAfter;
    if (effectiveRanked) {
      PracticeRating wOld = PvpMatchStore.loadPracticeRating(conn, seasonId, winnerId, now);
      PracticeRating lOld = PvpMatchStore.loadPracticeRating(conn, seasonId, loserId, now);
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
      PvpMatchStore.applyRatingUpdate(conn, seasonId, winnerId, wNew, wAfter, decisive, 0, tied, now);
      PvpMatchStore.applyRatingUpdate(conn, seasonId, loserId, lNew, lAfter, 0, decisive, tied, now);
    } else {
      wBefore = Math.max(0, PvpMatchStore.readRatingPoints(conn, seasonId, winnerId));
      wAfter = wBefore;
      lBefore = Math.max(0, PvpMatchStore.readRatingPoints(conn, seasonId, loserId));
      lAfter = lBefore;
    }
    long matchId = PvpMatchStore.insertMatchHistory(
        conn, roomSerial, seasonId, winnerId, loserId, draw, wBefore, wAfter, lBefore, lAfter, now);
    if (!trialOrMissing && winnerId > 0 && loserId > 0 && winnerId != loserId && !sameAccount) {
      String day = dayKey(now);
      PvpMatchStore.recordDailyMatchProgress(conn, day, winnerId, !draw, now);
      PvpMatchStore.recordDailyMatchProgress(conn, day, loserId, false, now);
    }
    PvpMatchStore.markRoomSettled(conn, roomSerial, now);
    if (!trialOrMissing && MODE_TOURN_PRELIM.equals(roomMeta.mode())) {
      applyPrelimSettlement(conn, seasonId, winnerId, loserId, draw, now);
    } else if (!trialOrMissing && MODE_TOURN_FINALS.equals(roomMeta.mode())) {
      applyFinalsSettlement(conn, roomSerial, winnerId, loserId, draw, now);
    }
    return new MatchSettlement(matchId, roomSerial, winnerId, loserId, draw,
        wBefore, wAfter, lBefore, lAfter, tierForRating(wAfter), tierForRating(lAfter));
  }

  public static int activeSeasonId(Connection conn) throws SQLException {
    return conn == null ? DEFAULT_SEASON_ID : PvpMatchStore.readActiveSeasonIdReadOnly(conn);
  }

  public static int activeSeasonId(P12WaveStateDao dao) {
    return PvpMatchViews.activeSeasonId(dao);
  }

  public static SeasonRotationResult rotateSeason(P12WaveStateDao dao) {
    return rotateSeason(dao, System.currentTimeMillis());
  }

  public static SeasonRotationResult rotateSeason(P12WaveStateDao dao, long nowMs) {
    if (dao == null) {
      return new SeasonRotationResult(false, DEFAULT_SEASON_ID, DEFAULT_SEASON_ID, 0);
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      return PvpMatchStore.rotateSeason(conn, nowMs);
    });
  }

  /**
   * 幂等领取当日 PVP 参战/首胜奖励（UTC 自然日）。
   * 跨模块接线契约：对局结算时仅累加当日场次与胜场，不提前置已领标志；
   * 上层 {@code QuestSystem::RequestDailyPvpReward (0xB46D)} 收到请求后调用本方法，
   * 在同一 SQLite 事务内原子校验未领取资格、更新已领标志并向 {@code game_character.gold} 入账，
   * 重复领取幂等返回 {@code claimed=false, grantedGold=0}。
   */
  public static DailyPvpRewardResult claimDailyPvpReward(
      P12WaveStateDao dao, int characterId, long nowMs) {
    String day = dayKey(nowMs);
    if (dao == null || characterId <= 0) {
      return new DailyPvpRewardResult(false, day, 0, 0, false, false, 0L, 0, 0L, 0);
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      return PvpMatchStore.claimDailyPvpReward(conn, day, characterId, nowMs);
    });
  }

  public static String playerChannel(P12WaveStateDao dao, int characterId) {
    return PvpMatchViews.playerChannel(dao, characterId);
  }

  public static DailyPvpRewardResult dailyPvpProgress(
      P12WaveStateDao dao, int characterId, long nowMs) {
    return PvpMatchViews.dailyPvpProgress(dao, characterId, dayKey(nowMs));
  }

  public static boolean closeSeason(P12WaveStateDao dao, int seasonId) {
    if (dao == null || seasonId <= 0) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      String sql = "INSERT INTO pvp_season_state(season_id,is_ended,ended_at,is_active,started_at) "
          + "VALUES(?,1,?,0,0) ON CONFLICT(season_id) DO UPDATE SET "
          + "is_ended=1, ended_at=excluded.ended_at";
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

  public static List<PvpRankRow> leaderboard(P12WaveStateDao dao, int seasonId, int limit) {
    return PvpMatchViews.leaderboard(dao, seasonId, limit);
  }

  public static SeasonRatingSnapshot playerSeasonRating(
      P12WaveStateDao dao, int characterId, int seasonId) {
    return PvpMatchViews.playerSeasonRating(dao, characterId, seasonId);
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
    Set<Integer> countdownRecipients = dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      return leaveActiveRoomAtomic(conn, characterId);
    });
    if (!countdownRecipients.isEmpty()) {
      broadcastPacketToRecipients(
          countdownRecipients, characterId, PvpWirePayloads.encodeAllCountdownEnd());
    }
  }

  public static void onDisconnect(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return;
    }
    Set<Integer> countdownRecipients =
        dao.runAtomic(true, conn -> onDisconnectAtomic(conn, characterId));
    if (!countdownRecipients.isEmpty()) {
      broadcastPacketToRecipients(
          countdownRecipients, characterId, PvpWirePayloads.encodeAllCountdownEnd());
    }
  }

  private static Set<Integer> onDisconnectAtomic(Connection conn, int characterId)
      throws SQLException {
    if (hasTable(conn, "pvp_match_queue")) {
      PvpMatchStore.deleteQueueEntry(conn, characterId);
    }
    if (hasTable(conn, "pvp_room_watcher")) {
      PvpMatchStore.removeAllWatchersForCharacter(conn, characterId);
    }
    if (hasTable(conn, "pvp_tournament_entry")) {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE pvp_tournament_entry SET state='REGISTERED', updated_at=? "
              + "WHERE character_id=? AND state='PRELIM_MATCHING' AND room_serial=0")) {
        ps.setLong(1, System.currentTimeMillis());
        ps.setInt(2, characterId);
        ps.executeUpdate();
      }
    }
    if (!hasTable(conn, "pvp_room") || !hasTable(conn, "pvp_room_member")) {
      return Set.of();
    }
    return leaveActiveRoomAtomic(conn, characterId);
  }

  static Set<Integer> leaveActiveRoomAtomic(Connection conn, int characterId) throws SQLException {
    int roomSerial = PvpMatchStore.findActiveRoom(conn, characterId);
    if (roomSerial <= 0) {
      return Set.of();
    }
    PvpMatchStore.ActiveRoomInfo room = PvpMatchStore.loadActiveRoomInfo(conn, roomSerial);
    if (room == null) {
      return Set.of();
    }
    if (PvpMatchStore.findMemberListType(conn, roomSerial, characterId) == 1) {
      PvpMatchStore.removeRoomMember(conn, roomSerial, characterId);
      return Set.of();
    }
    long now = System.currentTimeMillis();
    if ("PLAYING".equals(room.state())) {
      int remainingTeams = PvpMatchStore.countRemainingTeamsExcluding(conn, roomSerial, characterId);
      if (remainingTeams >= 2) {
        PvpMatchStore.removeRoomMember(conn, roomSerial, characterId);
        int nextHost = PvpMatchStore.findNextHostInRoom(conn, roomSerial);
        if (room.hostId() == characterId && nextHost > 0) {
          PvpMatchStore.updateRoomHost(conn, roomSerial, nextHost, now);
        }
        boolean newlyCompleted =
            PvpMatchStore.recomputeCountdownAfterMemberLeave(conn, roomSerial, characterId, now);
        return newlyCompleted ? PvpMatchStore.listRoomRecipientIds(conn, roomSerial) : Set.of();
      }
      int opponentId = PvpMatchStore.findOpponentInRoom(conn, roomSerial, characterId);
      boolean settleForfeit = room.ranked()
          || MODE_TOURN_PRELIM.equals(room.mode())
          || MODE_TOURN_FINALS.equals(room.mode());
      if (settleForfeit && opponentId > 0) {
        recordResult(conn, roomSerial, room.ranked(), opponentId, characterId, false, now);
      } else {
        PvpMatchStore.markRoomSettled(conn, roomSerial, now);
      }
      return Set.of();
    }
    if ("WAITING".equals(room.state())) {
      PvpMatchStore.removeRoomMember(conn, roomSerial, characterId);
      int nextHost = PvpMatchStore.findNextHostInRoom(conn, roomSerial);
      if (nextHost <= 0) {
        PvpMatchStore.markRoomSettled(conn, roomSerial, now);
      } else if (room.hostId() == characterId) {
        PvpMatchStore.updateRoomHost(conn, roomSerial, nextHost, now);
        PvpMatchStore.ensureTeam1PresentForHost(conn, roomSerial, nextHost);
      }
    }
    return Set.of();
  }

  public static boolean recordGuildSiegeResult(
      P12WaveStateDao dao, int zoneIndex, long guildId, int score, boolean winner, String state) {
    if (dao == null || zoneIndex < 0 || guildId <= 0L) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      PvpMatchStore.upsertSiegeResult(
          conn, zoneIndex, guildId, score, winner, state, 1, System.currentTimeMillis());
      return true;
    });
  }

  public static boolean advanceGuildSiegeResult(
      P12WaveStateDao dao, int zoneIndex, long guildId, int scoreDelta, int stepOverride) {
    if (dao == null || zoneIndex < 0 || guildId <= 0L) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      return PvpMatchStore.applySiegeSettlementDelta(
          conn, zoneIndex, guildId, scoreDelta, stepOverride, System.currentTimeMillis());
    });
  }

  public static boolean joinWatchRoom(
      P12WaveStateDao dao, int roomSerial, int characterId, String playerName) {
    if (dao == null || roomSerial <= 0 || characterId <= 0) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      return PvpMatchStore.joinWatchRoom(
          conn, roomSerial, characterId, playerName, System.currentTimeMillis());
    });
  }

  public static List<MatchHistoryRow> history(P12WaveStateDao dao, int characterId, int limit) {
    return PvpMatchViews.history(dao, characterId, limit);
  }

  public static void handlePacket(
      P12WaveStateDao stateDao, int characterId, Session clientSession,
      Packet packet, Map<String, Object> overrides) {
    PvpPacketHandler.handle(stateDao, characterId, clientSession, packet, overrides);
  }

  public static boolean configureTournamentSchedule(
      P12WaveStateDao dao, int seasonId, String phase, long regStartAt, long regEndAt,
      int qualifyWinThreshold) {
    if (dao == null || seasonId <= 0) {
      return false;
    }
    String safePhase = phase == null || phase.isBlank() ? "REGISTRATION" : phase;
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      long now = System.currentTimeMillis();
      PvpMatchStore.upsertTournamentSchedule(
          conn, seasonId, safePhase, regStartAt, regEndAt, qualifyWinThreshold, now);
      if ("FINALS".equals(safePhase)) {
        convergeTournamentAfterPrelimCheck(conn, seasonId, now, true);
      }
      return true;
    });
  }

  public static boolean closeTournamentPrelim(P12WaveStateDao dao, int seasonId) {
    if (dao == null || seasonId <= 0) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      long now = System.currentTimeMillis();
      PvpMatchStore.TournamentSchedule schedule = PvpMatchStore.loadTournamentSchedule(conn, seasonId);
      if (schedule != null && ("ENDED".equals(schedule.phase()) || "CANCELLED".equals(schedule.phase()))) {
        return false;
      }
      PvpMatchStore.closeTournamentPrelimPhase(conn, seasonId, now);
      convergeTournamentAfterPrelimCheck(conn, seasonId, now, true);
      return true;
    });
  }

  public static boolean configureTournamentPrelimWindow(
      P12WaveStateDao dao, int seasonId, long prelimStartAt, long prelimEndAt) {
    if (dao == null || seasonId <= 0) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      long now = System.currentTimeMillis();
      PvpMatchStore.updateTournamentPrelimWindow(conn, seasonId, prelimStartAt, prelimEndAt, now);
      if (prelimEndAt > 0L && now >= prelimEndAt) {
        convergeTournamentAfterPrelimCheck(conn, seasonId, now, true);
      }
      return true;
    });
  }

  public static TournamentOpResult applyTournament(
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
    PvpMatchStore.TournamentSchedule schedule = PvpMatchStore.loadTournamentSchedule(conn, seasonId);
    if (!isRegistrationOpen(schedule, now)) {
      return new TournamentOpResult(false, 1, TOURN_NONE, 0, "REGISTRATION_CLOSED");
    }
    PvpMatchStore.TournamentEntry existing =
        PvpMatchStore.loadTournamentEntry(conn, seasonId, characterId);
    if (existing != null && !TOURN_CANCELLED.equals(existing.state())) {
      return new TournamentOpResult(false, 1, existing.state(), existing.roomSerial(), "INVALID_STATE");
    }
    PvpMatchStore.upsertTournamentEntry(conn, seasonId, characterId, playerName, TOURN_REGISTERED, now);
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

  public static TournamentOpResult cancelApplyTournament(
      P12WaveStateDao dao, int seasonId, int characterId) {
    if (dao == null || seasonId <= 0 || characterId <= 0) {
      return new TournamentOpResult(false, 1, TOURN_NONE, 0, "INVALID_PLAYER");
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      long now = System.currentTimeMillis();
      boolean updated = PvpMatchStore.updateTournamentState(
          conn, seasonId, characterId, TOURN_REGISTERED, TOURN_CANCELLED, 0, now);
      if (!updated) {
        PvpMatchStore.TournamentEntry cur = PvpMatchStore.loadTournamentEntry(conn, seasonId, characterId);
        String state = cur == null ? TOURN_NONE : cur.state();
        return new TournamentOpResult(false, 1, state, 0, "INVALID_STATE");
      }
      convergeTournamentAfterPrelimCheck(conn, seasonId, now, false);
      return new TournamentOpResult(true, 0, TOURN_CANCELLED, 0, "CANCELLED");
    });
  }

  public static TournamentOpResult joinTournamentPrelim(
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
    long now = System.currentTimeMillis();
    PvpMatchStore.TournamentSchedule schedule = PvpMatchStore.loadTournamentSchedule(conn, seasonId);
    if (isPrelimPhaseClosed(schedule, now)) {
      return new TournamentOpResult(false, 1, TOURN_NONE, 0, "PRELIM_CLOSED");
    }
    PvpMatchStore.TournamentEntry entry = PvpMatchStore.loadTournamentEntry(conn, seasonId, characterId);
    if (entry == null || !TOURN_REGISTERED.equals(entry.state())) {
      String state = entry == null ? TOURN_NONE : entry.state();
      return new TournamentOpResult(false, 1, state, 0, "NOT_REGISTERED");
    }
    if (PvpMatchStore.hasActiveRoomOtherThan(conn, characterId, 0)
        || PvpMatchStore.isQueued(conn, characterId)) {
      return new TournamentOpResult(false, 1, entry.state(), 0, "IN_ACTIVE_MATCH");
    }
    PvpMatchStore.updateTournamentState(
        conn, seasonId, characterId, TOURN_REGISTERED, TOURN_PRELIM_MATCHING, 0, now);
    long accountId = PvpMatchStore.resolveAccountId(conn, characterId);
    PvpMatchStore.TournamentEntry opponent =
        PvpMatchStore.findPrelimOpponent(conn, seasonId, characterId, accountId);
    if (opponent == null) {
      return new TournamentOpResult(true, 0, TOURN_PRELIM_MATCHING, 0, "PRELIM_MATCHING");
    }
    String selfName = playerName.isEmpty() ? entry.playerName() : playerName;
    int roomSerial = PvpMatchStore.insertRoom(conn,
        "TournPrelim-" + opponent.characterId() + "-" + characterId,
        opponent.characterId(), MODE_TOURN_PRELIM, "1V1", "Arena01", 2, 3, false, true, now);
    PvpMatchStore.upsertRoomMember(conn, roomSerial, opponent.characterId(), opponent.playerName(), 1, 0, true);
    PvpMatchStore.upsertRoomMember(conn, roomSerial, characterId, selfName, 2, 0, true);
    PvpMatchStore.setTournamentRoomSerial(conn, seasonId, opponent.characterId(), roomSerial, now);
    PvpMatchStore.setTournamentRoomSerial(conn, seasonId, characterId, roomSerial, now);
    return new TournamentOpResult(true, 0, TOURN_PRELIM_MATCHING, roomSerial, "MATCHED");
  }

  public static TournamentOpResult cancelTournamentPrelim(
      P12WaveStateDao dao, int seasonId, int characterId) {
    if (dao == null || seasonId <= 0 || characterId <= 0) {
      return new TournamentOpResult(false, 1, TOURN_NONE, 0, "INVALID_PLAYER");
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      PvpMatchStore.TournamentEntry entry = PvpMatchStore.loadTournamentEntry(conn, seasonId, characterId);
      if (entry == null || !TOURN_PRELIM_MATCHING.equals(entry.state()) || entry.roomSerial() > 0) {
        String state = entry == null ? TOURN_NONE : entry.state();
        return new TournamentOpResult(false, 1, state, 0, "INVALID_STATE");
      }
      PvpMatchStore.updateTournamentState(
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
    PvpMatchStore.TournamentEntry entry = PvpMatchStore.loadTournamentEntry(conn, seasonId, characterId);
    if (entry == null || !TOURN_QUALIFIED_FINALS.equals(entry.state())) {
      return new FinalsRoomJoinResult(false, 1, false, null, null, 0);
    }
    PvpMatchStore.TournamentMatch match =
        PvpMatchStore.findActiveFinalsMatchForPlayer(conn, seasonId, characterId);
    if (match == null) {
      return new FinalsRoomJoinResult(false, 1, false, null, null, 0);
    }
    int team = match.redCharacterId() == characterId ? 1 : 2;
    String safeName = playerName.isEmpty() ? entry.playerName() : playerName;
    long now = System.currentTimeMillis();
    boolean created = false;
    int roomSerial = match.roomSerial();
    if (roomSerial <= 0) {
      if (PvpMatchStore.hasActiveRoomOtherThan(conn, characterId, 0)
          || PvpMatchStore.isQueued(conn, characterId)) {
        return new FinalsRoomJoinResult(false, 1, false, null, null, 0);
      }
      String roomName = "TournamentFinals-R" + match.roundNumber() + "-M" + match.matchId();
      roomSerial = PvpMatchStore.insertRoom(
          conn, roomName, characterId, MODE_TOURN_FINALS, "1V1", "Arena01", 2, 3, false, false, now);
      PvpMatchStore.upsertRoomMember(conn, roomSerial, characterId, safeName, team, team - 1, true);
      updateMatchRoom(conn, match.matchId(), roomSerial, now);
      PvpMatchStore.setTournamentRoomSerial(conn, seasonId, characterId, roomSerial, now);
      created = true;
    } else if (!joinExistingFinalsRoom(conn, seasonId, roomSerial, characterId, safeName, team, now)) {
      return new FinalsRoomJoinResult(false, 1, false, null, null, 0);
    }
    PvpMatchViews.RoomSnapshot snapshot = PvpMatchViews.loadRoomSnapshot(conn, roomSerial);
    PvpMatchStore.TournamentMatch updatedMatch = PvpMatchStore.findFinalsMatchByRoom(conn, roomSerial);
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
    if (PvpMatchStore.hasActiveRoomOtherThan(conn, characterId, roomSerial)
        || PvpMatchStore.isQueued(conn, characterId)) {
      return false;
    }
    PvpMatchStore.upsertRoomMember(conn, roomSerial, characterId, name, team, team - 1, true);
    PvpMatchStore.setTournamentRoomSerial(conn, seasonId, characterId, roomSerial, now);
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

  public static SeasonRewardResult claimTournamentParticipationReward(
      P12WaveStateDao dao, int seasonId, int characterId) {
    if (dao == null || seasonId <= 0 || characterId <= 0) {
      return new SeasonRewardResult(false, TOURN_NONE, 0L, 0L);
    }
    return dao.runAtomic(true, conn -> claimTournamentRewardAtomic(conn, seasonId, characterId));
  }

  private static SeasonRewardResult claimTournamentRewardAtomic(
      Connection conn, int seasonId, int characterId) throws SQLException {
    ensureSchema(conn);
    PvpMatchStore.TournamentEntry entry = PvpMatchStore.loadTournamentEntry(conn, seasonId, characterId);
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

  private static void applyPrelimSettlement(
      Connection conn, int seasonId, int winnerId, int loserId, boolean draw, long now)
      throws SQLException {
    PvpMatchStore.TournamentSchedule schedule = PvpMatchStore.loadTournamentSchedule(conn, seasonId);
    int threshold = schedule != null && schedule.qualifyWinThreshold() > 0
        ? schedule.qualifyWinThreshold() : DEFAULT_QUALIFY_WIN_THRESHOLD;
    updatePrelimParticipant(conn, seasonId, winnerId, draw ? 0 : 1, 0, threshold, now);
    updatePrelimParticipant(conn, seasonId, loserId, 0, draw ? 0 : 1, threshold, now);
    pairUnpairedFinalists(conn, seasonId, 1, now);
    convergeTournamentAfterPrelimCheck(conn, seasonId, now, false);
  }

  private static void updatePrelimParticipant(
      Connection conn, int seasonId, int characterId, int winDelta, int lossDelta,
      int threshold, long now) throws SQLException {
    PvpMatchStore.TournamentEntry entry = PvpMatchStore.loadTournamentEntry(conn, seasonId, characterId);
    if (entry == null) {
      return;
    }
    int nextWins = entry.prelimWins() + winDelta;
    int nextLosses = entry.prelimLosses() + lossDelta;
    boolean qualified = nextWins >= threshold;
    String nextState = qualified ? TOURN_QUALIFIED_FINALS : TOURN_REGISTERED;
    int nextRound = qualified ? Math.max(1, entry.finalsRound()) : entry.finalsRound();
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE pvp_tournament_entry SET prelim_wins=?, prelim_losses=?, state=?, "
            + "finals_round=?, room_serial=0, updated_at=? WHERE season_id=? AND character_id=?")) {
      ps.setInt(1, nextWins);
      ps.setInt(2, nextLosses);
      ps.setString(3, nextState);
      ps.setInt(4, nextRound);
      ps.setLong(5, now);
      ps.setInt(6, seasonId);
      ps.setInt(7, characterId);
      ps.executeUpdate();
    }
  }

  private static void pairUnpairedFinalists(Connection conn, int seasonId, int round, long now)
      throws SQLException {
    List<PvpMatchStore.TournamentEntry> unpaired =
        PvpMatchStore.findUnpairedFinalists(conn, seasonId, round);
    int slot = PvpMatchStore.nextTournamentSlotIndex(conn, seasonId, round);
    for (int i = 0; i + 1 < unpaired.size(); i += 2) {
      PvpMatchStore.TournamentEntry red = unpaired.get(i);
      PvpMatchStore.TournamentEntry blue = unpaired.get(i + 1);
      PvpMatchStore.insertTournamentMatch(
          conn, seasonId, round, slot++, red.characterId(), red.playerName(),
          blue.characterId(), blue.playerName(), now);
    }
    if (unpaired.size() >= 2) {
      PvpMatchStore.recordScheduleRoundAndWinner(conn, seasonId, round, 0, "", now);
    }
  }

  private static void applyFinalsSettlement(
      Connection conn, int roomSerial, int winnerId, int loserId, boolean draw, long now)
      throws SQLException {
    PvpMatchStore.TournamentMatch match = PvpMatchStore.findFinalsMatchByRoom(conn, roomSerial);
    if (match == null) {
      return;
    }
    if (draw) {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE pvp_tournament_match SET room_serial=0, state='PENDING', updated_at=? "
              + "WHERE match_id=?")) {
        ps.setLong(1, now);
        ps.setLong(2, match.matchId());
        ps.executeUpdate();
      }
      PvpMatchStore.setTournamentRoomSerial(conn, match.seasonId(), match.redCharacterId(), 0, now);
      PvpMatchStore.setTournamentRoomSerial(conn, match.seasonId(), match.blueCharacterId(), 0, now);
      return;
    }
    boolean redWon = match.redCharacterId() == winnerId;
    String winnerName = redWon ? match.redPlayerName() : match.bluePlayerName();
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE pvp_tournament_match SET winner_character_id=?, winner_player_name=?, "
            + "red_wins=red_wins+?, blue_wins=blue_wins+?, state='SETTLED', updated_at=? "
            + "WHERE match_id=?")) {
      ps.setInt(1, winnerId);
      ps.setString(2, winnerName);
      ps.setInt(3, redWon ? 1 : 0);
      ps.setInt(4, redWon ? 0 : 1);
      ps.setLong(5, now);
      ps.setLong(6, match.matchId());
      ps.executeUpdate();
    }
    int activeContenders = countQualifiedFinalists(conn, match.seasonId());
    int loserRank = Math.max(2, activeContenders);
    markEliminated(conn, match.seasonId(), loserId, loserRank, now);
    advanceOrCrownWinner(conn, match.seasonId(), match.roundNumber(), winnerId, winnerName, now);
  }

  private static int countQualifiedFinalists(Connection conn, int seasonId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT COUNT(*) FROM pvp_tournament_entry WHERE season_id=? AND state='QUALIFIED_FINALS'")) {
      ps.setInt(1, seasonId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void markEliminated(
      Connection conn, int seasonId, int loserId, int finalsRank, long now) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE pvp_tournament_entry SET state='ELIMINATED', finals_rank=?, room_serial=0, "
            + "updated_at=? WHERE season_id=? AND character_id=?")) {
      ps.setInt(1, finalsRank);
      ps.setLong(2, now);
      ps.setInt(3, seasonId);
      ps.setInt(4, loserId);
      ps.executeUpdate();
    }
  }

  private static void advanceOrCrownWinner(
      Connection conn, int seasonId, int round, int winnerId, String winnerName, long now)
      throws SQLException {
    if (canCrownChampion(conn, seasonId, now)) {
      crownTournamentWinner(conn, seasonId, round, winnerId, winnerName, now);
      return;
    }
    int nextRound = round + 1;
    PvpMatchStore.updateFinalsRound(conn, seasonId, winnerId, nextRound, now);
    pairUnpairedFinalists(conn, seasonId, nextRound, now);
    convergeTournamentAfterPrelimCheck(conn, seasonId, now, false);
  }

  private static boolean canCrownChampion(Connection conn, int seasonId, long now)
      throws SQLException {
    if (countQualifiedFinalists(conn, seasonId) > 1) {
      return false;
    }
    if (PvpMatchStore.countUnsettledFinalsMatches(conn, seasonId) > 0) {
      return false;
    }
    if (hasActivePrelimActivity(conn, seasonId)) {
      return false;
    }
    PvpMatchStore.TournamentSchedule schedule = PvpMatchStore.loadTournamentSchedule(conn, seasonId);
    return isPrelimClosedForNewQualifiers(conn, seasonId, schedule, now);
  }

  private static boolean hasActivePrelimActivity(Connection conn, int seasonId) throws SQLException {
    if (PvpMatchStore.countTournamentEntriesByState(conn, seasonId, TOURN_PRELIM_MATCHING) > 0) {
      return true;
    }
    return PvpMatchStore.countUnsettledPrelimRooms(conn, seasonId) > 0;
  }

  private static boolean isPrelimPhaseClosed(PvpMatchStore.TournamentSchedule schedule, long now) {
    if (schedule == null) {
      return false;
    }
    String phase = schedule.phase();
    if ("FINALS".equals(phase) || "ENDED".equals(phase) || "CANCELLED".equals(phase)) {
      return true;
    }
    return schedule.prelimEndAt() > 0L && now >= schedule.prelimEndAt();
  }

  private static boolean isPrelimClosedForNewQualifiers(
      Connection conn, int seasonId, PvpMatchStore.TournamentSchedule schedule, long now)
      throws SQLException {
    if (isPrelimPhaseClosed(schedule, now)) {
      return true;
    }
    return PvpMatchStore.countTournamentEntriesByState(conn, seasonId, TOURN_REGISTERED) < 2;
  }

  private static void crownTournamentWinner(
      Connection conn, int seasonId, int round, int winnerId, String winnerName, long now)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE pvp_tournament_entry SET state='WINNER', finals_rank=1, room_serial=0, "
            + "updated_at=? WHERE season_id=? AND character_id=?")) {
      ps.setLong(1, now);
      ps.setInt(2, seasonId);
      ps.setInt(3, winnerId);
      ps.executeUpdate();
    }
    PvpMatchStore.recordScheduleRoundAndWinner(conn, seasonId, round, winnerId, winnerName, now);
  }

  private static void convergeTournamentAfterPrelimCheck(
      Connection conn, int seasonId, long now, boolean allowCrownSolo) throws SQLException {
    PvpMatchStore.TournamentSchedule schedule = PvpMatchStore.loadTournamentSchedule(conn, seasonId);
    if (schedule != null && ("ENDED".equals(schedule.phase()) || "CANCELLED".equals(schedule.phase()))) {
      return;
    }
    if (hasActivePrelimActivity(conn, seasonId)
        || !isPrelimClosedForNewQualifiers(conn, seasonId, schedule, now)) {
      return;
    }
    if (PvpMatchStore.countUnsettledFinalsMatches(conn, seasonId) > 0) {
      return;
    }
    List<PvpMatchStore.TournamentEntry> finalists =
        PvpMatchStore.listQualifiedFinalists(conn, seasonId);
    if (finalists.isEmpty()) {
      return;
    }
    if (finalists.size() == 1) {
      if (allowCrownSolo) {
        PvpMatchStore.TournamentEntry solo = finalists.get(0);
        int crownRound = resolveCrownRound(schedule, solo);
        crownTournamentWinner(conn, seasonId, crownRound, solo.characterId(), solo.playerName(), now);
      }
      return;
    }
    pairCrossRoundFinalists(conn, seasonId, finalists, now);
  }

  private static int resolveCrownRound(
      PvpMatchStore.TournamentSchedule schedule, PvpMatchStore.TournamentEntry solo) {
    if (schedule != null && schedule.currentRound() > 0) {
      return schedule.currentRound();
    }
    return Math.max(1, solo.finalsRound());
  }

  private static void pairCrossRoundFinalists(
      Connection conn, int seasonId, List<PvpMatchStore.TournamentEntry> finalists, long now)
      throws SQLException {
    for (int i = 0; i + 1 < finalists.size(); i += 2) {
      PvpMatchStore.TournamentEntry red = finalists.get(i);
      PvpMatchStore.TournamentEntry blue = finalists.get(i + 1);
      int pairRound = Math.max(1, Math.max(red.finalsRound(), blue.finalsRound()));
      if (red.finalsRound() < pairRound) {
        PvpMatchStore.updateFinalsRound(conn, seasonId, red.characterId(), pairRound, now);
      }
      if (blue.finalsRound() < pairRound) {
        PvpMatchStore.updateFinalsRound(conn, seasonId, blue.characterId(), pairRound, now);
      }
      int slot = PvpMatchStore.nextTournamentSlotIndex(conn, seasonId, pairRound);
      PvpMatchStore.insertTournamentMatch(
          conn, seasonId, pairRound, slot, red.characterId(), red.playerName(),
          blue.characterId(), blue.playerName(), now);
      PvpMatchStore.recordScheduleRoundAndWinner(conn, seasonId, pairRound, 0, "", now);
    }
  }

  public static Map<String, Object> decodeRoomReply(
      org.jfzr.protocol.P12BinaryWireCodec.RouteSchema route, byte[] body) {
    return PvpMatchViews.decodeTypedFields(route.fields(), body);
  }

  public static Map<String, Object> decodeS2cPush(int s2cOpcode, byte[] body) {
    var schema = org.jfzr.protocol.P12BinaryWireCodec.s2cSchema(s2cOpcode);
    if (schema == null) {
      throw new IllegalArgumentException("Unknown S2C opcode: " + s2cOpcode);
    }
    return PvpMatchViews.decodeTypedFields(schema.fields(), body);
  }
}
