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
    return PvpRankTier.forRating(rating).name();
  }

  public static int gradeForRating(int rating) {
    return PvpRankTier.forRating(rating).ordinal() + 1;
  }

  public static int softResetRating(int previousRating) {
    int clamped = Math.max(0, previousRating);
    int compressed = (int) Math.round(
        SOFT_RESET_ANCHOR + (clamped - SOFT_RESET_ANCHOR) * SOFT_RESET_KEEP_RATIO);
    int floor = PvpRankTier.forRating(clamped).resetFloor;
    return Math.max(0, Math.max(compressed, floor));
  }


  public static String dayKey(long nowMs) {
    return Instant.ofEpochMilli(nowMs).atZone(ZoneOffset.UTC).toLocalDate().toString();
  }

  public static void ensureSchema(Connection connection) throws SQLException {
    PvpSchemaStore.ensureSchema(connection);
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
    if (PvpRoomJoinStore.hasActiveRoomOtherThan(conn, characterId, 0)) {
      return new QueueMatchResult(false, 0, 0, "IN_ACTIVE_ROOM");
    }
    long accountId = PvpMatchmakingStore.resolveAccountId(conn, characterId);
    if (accountId > 0L && PvpMatchmakingStore.hasSameAccountActive(conn, characterId, accountId)) {
      return new QueueMatchResult(false, 0, 0, "SAME_ACCOUNT_ACTIVE");
    }
    long now = System.currentTimeMillis();
    int myRating = PvpSeasonStore.ensurePlayerRating(conn, characterId, playerName, now)[0];
    PvpMatchStore.QueuedOpponent opponent =
        PvpMatchmakingStore.findQueuedOpponent(conn, mode, characterId, myRating, accountId);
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
    int roomSerial = PvpRoomJoinStore.insertRoom(conn, "Match-" + oppId + "-" + characterId,
        oppId, mode, "1V1", "Arena01", 2, 3, true, true, now);
    PvpRoomJoinStore.upsertRoomMember(conn, roomSerial, oppId, oppName, 1, 0, true);
    PvpRoomJoinStore.upsertRoomMember(conn, roomSerial, characterId, playerName, 2, 0, true);
    PvpRoundStore.initRoomRoundState(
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
      if (PvpRoomJoinStore.hasActiveRoomOtherThan(conn, hostId, 0)
          || PvpRoomJoinStore.isQueued(conn, hostId)) {
        return 0;
      }
      long now = System.currentTimeMillis();
      PvpSeasonStore.ensurePlayerRating(conn, hostId, hostName, now);
      int roomSerial = PvpRoomJoinStore.insertRoom(conn, safeName, hostId, safeType, safeType,
          safeMap, cap, targetScore, isRanked, false, now);
      PvpRoomJoinStore.upsertRoomMember(conn, roomSerial, hostId, hostName == null ? "" : hostName, 1, 0, false);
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
      return PvpRoomJoinStore.joinRoomAutoBalance(conn, roomSerial, characterId, playerName);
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
      return PvpRoomJoinStore.joinRoom(conn, roomSerial, characterId, playerName, safeTeam);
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
    int room = PvpRoomJoinStore.findActiveRoom(conn, characterId);
    if (room <= 0) {
      return new StartMatchResult(false, 0, 0, 0, 0, 0);
    }
    PvpMatchStore.RoomMeta meta = PvpRoundStore.loadRoomMeta(conn, room);
    if (meta == null || !"WAITING".equals(meta.state()) || meta.hostId() != characterId) {
      return new StartMatchResult(false, room, 0, 0, 0, 0);
    }
    if (!PvpRoundStore.canStartRoom(conn, room, characterId, meta.trial())) {
      return new StartMatchResult(false, room, 0, 0, 0, 0);
    }
    long now = System.currentTimeMillis();
    if (!PvpRoundStore.markRoomPlaying(conn, room, now)) {
      return new StartMatchResult(false, room, 0, 0, 0, 0);
    }
    int stageHash = stageHashForMap(meta.mapId());
    int timeStamp = unixSeconds(now);
    int specialStageType = meta.ranked() ? 1 : 0;
    PvpRoundStore.initRoomRoundState(conn, room, stageHash, timeStamp, now);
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
    int room = PvpRoomJoinStore.findActiveRoom(conn, characterId);
    if (room <= 0) {
      return new CountdownBroadcast(new CountdownResult(false, false, 0, 0, 0), Set.of());
    }
    PvpMatchStore.RoomMeta meta = PvpRoundStore.loadRoomMeta(conn, room);
    if (meta == null || !"PLAYING".equals(meta.state())
        || !PvpRoundStore.isCombatant(conn, room, characterId)) {
      return new CountdownBroadcast(new CountdownResult(false, false, 0, 0, 0), Set.of());
    }
    long now = System.currentTimeMillis();
    PvpMatchStore.RoundState round = PvpRoundStore.ensureRoundState(
        conn, room, stageHashForMap(meta.mapId()), unixSeconds(now), now);
    boolean wasCompleted = round.countdownCompleted();
    PvpMatchStore.CountdownTally tally = PvpRoundStore.recordCountdownEnd(
        conn, room, round.roundNumber(), characterId, now);
    Set<Integer> recipients = !wasCompleted && tally.allCompleted()
        ? PvpRoundStore.listRoomRecipientIds(conn, room)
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
    int room = PvpRoomJoinStore.findActiveRoom(conn, characterId);
    if (room <= 0) {
      return rejectedRoundStart();
    }
    PvpMatchStore.RoomMeta meta = PvpRoundStore.loadRoomMeta(conn, room);
    if (meta == null || !"PLAYING".equals(meta.state())) {
      return rejectedRoundStart();
    }
    List<Integer> redMembers = PvpRoundStore.listTeamMemberIds(conn, room, 1);
    List<Integer> blueMembers = PvpRoundStore.listTeamMemberIds(conn, room, 2);
    if (redMembers.isEmpty() || blueMembers.isEmpty()) {
      return rejectedRoundStart();
    }
    long now = System.currentTimeMillis();
    PvpMatchStore.RoundState round = PvpRoundStore.ensureRoundState(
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
      PvpMatchStore.RoundState state = PvpRoundStore.loadRoundState(conn, roomSerial);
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
      int room = PvpRoomJoinStore.findActiveRoom(conn, characterId);
      if (room <= 0) {
        return 0;
      }
      PvpMatchStore.RoomMeta meta = PvpRoundStore.loadRoomMeta(conn, room);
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
        ? PvpRoundStore.listRoomRecipientIds(conn, roomSerial)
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
    List<Integer> winners = PvpRoundStore.listTeamMemberIds(conn, roomSerial, winTeam);
    List<Integer> losers = PvpRoundStore.listTeamMemberIds(conn, roomSerial, loseTeam);
    MatchSettlement settlement;
    if (winners.size() > 1 || losers.size() > 1) {
      settlement = PvpTeamSettlement.recordTeamResult(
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
    PvpMatchStore.RoomMeta meta = PvpRoundStore.loadRoomMeta(conn, roomSerial);
    if (meta == null || !"PLAYING".equals(meta.state())) {
      throw new BusinessRejectionException("Room is not in PLAYING state: " + roomSerial);
    }
    if (!PvpRoundStore.verifyOpposingMembers(conn, roomSerial, winnerId, loserId)) {
      throw new BusinessRejectionException("Participants must be opposing members of room: " + roomSerial);
    }
    if (meta.ranked() && PvpMatchmakingStore.sameAccount(conn, winnerId, loserId)) {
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
    int wRating = PvpSeasonStore.readRatingPoints(conn, seasonId, winnerId);
    int lRating = PvpSeasonStore.readRatingPoints(conn, seasonId, loserId);
    if (roomMeta == null || !"SETTLED".equals(roomMeta.state())) {
      PvpSeasonStore.markRoomSettled(conn, roomSerial, now);
    }
    return new MatchSettlement(0L, roomSerial, winnerId, loserId, draw,
        wRating, wRating, lRating, lRating, tierForRating(wRating), tierForRating(lRating));
  }

  static MatchSettlement recordResult(
      Connection conn, int roomSerial, boolean ranked, int winnerId, int loserId,
      boolean draw, long now) throws SQLException {
    int seasonId = PvpSeasonStore.activeSeasonId(conn);
    PvpMatchStore.RoomMeta roomMeta = PvpRoundStore.loadRoomMeta(conn, roomSerial);
    if (isDuplicateSettlement(conn, roomSerial, ranked, roomMeta)) {
      return rejectedSettlement(conn, seasonId, roomSerial, winnerId, loserId, draw, now, roomMeta);
    }
    boolean trialOrMissing = roomMeta == null || roomMeta.trial();
    boolean effectiveRanked = ranked && !trialOrMissing;
    boolean sameAccount = PvpMatchmakingStore.sameAccount(conn, winnerId, loserId);
    if (effectiveRanked && sameAccount) {
      return rejectedSettlement(conn, seasonId, roomSerial, winnerId, loserId, draw, now, roomMeta);
    }
    int wBefore;
    int wAfter;
    int lBefore;
    int lAfter;
    if (effectiveRanked) {
      PracticeRating wOld = PvpSeasonStore.loadPracticeRating(conn, seasonId, winnerId, now);
      PracticeRating lOld = PvpSeasonStore.loadPracticeRating(conn, seasonId, loserId, now);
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
      PvpSeasonStore.applyRatingUpdate(conn, seasonId, winnerId, wNew, wAfter, decisive, 0, tied, now);
      PvpSeasonStore.applyRatingUpdate(conn, seasonId, loserId, lNew, lAfter, 0, decisive, tied, now);
    } else {
      wBefore = Math.max(0, PvpSeasonStore.readRatingPoints(conn, seasonId, winnerId));
      wAfter = wBefore;
      lBefore = Math.max(0, PvpSeasonStore.readRatingPoints(conn, seasonId, loserId));
      lAfter = lBefore;
    }
    long matchId = PvpSeasonStore.insertMatchHistory(
        conn, roomSerial, seasonId, winnerId, loserId, draw, wBefore, wAfter, lBefore, lAfter, now);
    if (!trialOrMissing && winnerId > 0 && loserId > 0 && winnerId != loserId && !sameAccount) {
      String day = dayKey(now);
      PvpSeasonStore.recordDailyMatchProgress(conn, day, winnerId, !draw, now);
      PvpSeasonStore.recordDailyMatchProgress(conn, day, loserId, false, now);
    }
    PvpSeasonStore.markRoomSettled(conn, roomSerial, now);
    if (!trialOrMissing && MODE_TOURN_PRELIM.equals(roomMeta.mode())) {
      PvpTournamentBracket.applyPrelimSettlement(conn, seasonId, winnerId, loserId, draw, now);
    } else if (!trialOrMissing && MODE_TOURN_FINALS.equals(roomMeta.mode())) {
      PvpTournamentBracket.applyFinalsSettlement(conn, roomSerial, winnerId, loserId, draw, now);
    }
    return new MatchSettlement(matchId, roomSerial, winnerId, loserId, draw,
        wBefore, wAfter, lBefore, lAfter, tierForRating(wAfter), tierForRating(lAfter));
  }

  public static int activeSeasonId(Connection conn) throws SQLException {
    return conn == null ? DEFAULT_SEASON_ID : PvpSeasonStore.readActiveSeasonIdReadOnly(conn);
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
      return PvpSeasonStore.rotateSeason(conn, nowMs);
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
    return PvpRoomCatalog.playerChannel(dao, characterId);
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
      if (!PvpSeasonStore.isSeasonEnded(conn, seasonId) || totalMatches <= 0 || claimed != 0) {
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
      PvpRoomJoinStore.deleteQueueEntry(conn, characterId);
    }
    if (hasTable(conn, "pvp_room_watcher")) {
      PvpRoomControlStore.removeAllWatchersForCharacter(conn, characterId);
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
    int roomSerial = PvpRoomJoinStore.findActiveRoom(conn, characterId);
    if (roomSerial <= 0) {
      return Set.of();
    }
    PvpMatchStore.ActiveRoomInfo room = PvpRoomJoinStore.loadActiveRoomInfo(conn, roomSerial);
    if (room == null) {
      return Set.of();
    }
    if (PvpRoundStore.findMemberListType(conn, roomSerial, characterId) == 1) {
      PvpRoomJoinStore.removeRoomMember(conn, roomSerial, characterId);
      return Set.of();
    }
    long now = System.currentTimeMillis();
    if ("PLAYING".equals(room.state())) {
      int remainingTeams = PvpRoundStore.countRemainingTeamsExcluding(conn, roomSerial, characterId);
      if (remainingTeams >= 2) {
        PvpRoomJoinStore.removeRoomMember(conn, roomSerial, characterId);
        int nextHost = PvpRoomJoinStore.findNextHostInRoom(conn, roomSerial);
        if (room.hostId() == characterId && nextHost > 0) {
          PvpRoomJoinStore.updateRoomHost(conn, roomSerial, nextHost, now);
        }
        boolean newlyCompleted =
            PvpRoundStore.recomputeCountdownAfterMemberLeave(conn, roomSerial, characterId, now);
        return newlyCompleted ? PvpRoundStore.listRoomRecipientIds(conn, roomSerial) : Set.of();
      }
      int opponentId = PvpRoomJoinStore.findOpponentInRoom(conn, roomSerial, characterId);
      boolean settleForfeit = room.ranked()
          || MODE_TOURN_PRELIM.equals(room.mode())
          || MODE_TOURN_FINALS.equals(room.mode());
      if (settleForfeit && opponentId > 0) {
        recordResult(conn, roomSerial, room.ranked(), opponentId, characterId, false, now);
      } else {
        PvpSeasonStore.markRoomSettled(conn, roomSerial, now);
      }
      return Set.of();
    }
    if ("WAITING".equals(room.state())) {
      PvpRoomJoinStore.removeRoomMember(conn, roomSerial, characterId);
      int nextHost = PvpRoomJoinStore.findNextHostInRoom(conn, roomSerial);
      if (nextHost <= 0) {
        PvpSeasonStore.markRoomSettled(conn, roomSerial, now);
      } else if (room.hostId() == characterId) {
        PvpRoomJoinStore.updateRoomHost(conn, roomSerial, nextHost, now);
        PvpRoomJoinStore.ensureTeam1PresentForHost(conn, roomSerial, nextHost);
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
      PvpSiegeStore.upsertSiegeResult(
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
      return PvpSiegeStore.applySiegeSettlementDelta(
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
      return PvpRoomControlStore.joinWatchRoom(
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
    return PvpTournamentEntry.configureTournamentSchedule(dao, seasonId, phase, regStartAt, regEndAt, qualifyWinThreshold);
  }

  public static TournamentOpResult applyTournament(
      P12WaveStateDao dao, int seasonId, int characterId, String playerName) {
    return PvpTournamentEntry.applyTournament(dao, seasonId, characterId, playerName);
  }

  public static TournamentOpResult cancelApplyTournament(
      P12WaveStateDao dao, int seasonId, int characterId) {
    return PvpTournamentEntry.cancelApplyTournament(dao, seasonId, characterId);
  }

  public static TournamentOpResult joinTournamentPrelim(
      P12WaveStateDao dao, int seasonId, int characterId, String playerName) {
    return PvpTournamentEntry.joinTournamentPrelim(dao, seasonId, characterId, playerName);
  }

  public static TournamentOpResult cancelTournamentPrelim(
      P12WaveStateDao dao, int seasonId, int characterId) {
    return PvpTournamentEntry.cancelTournamentPrelim(dao, seasonId, characterId);
  }

  static FinalsRoomJoinResult joinTournamentFinalsRoom(
      P12WaveStateDao dao, int seasonId, int characterId, String playerName) {
    return PvpTournamentEntry.joinTournamentFinalsRoom(dao, seasonId, characterId, playerName);
  }

  public static SeasonRewardResult claimTournamentParticipationReward(
      P12WaveStateDao dao, int seasonId, int characterId) {
    return PvpTournamentEntry.claimTournamentParticipationReward(dao, seasonId, characterId);
  }

  public static Map<String, Object> decodeRoomReply(
      org.jfzr.protocol.P12BinaryWireCodec.RouteSchema route, byte[] body) {
    return PvpRoomWire.decodeTypedFields(route.fields(), body);
  }

  public static Map<String, Object> decodeS2cPush(int s2cOpcode, byte[] body) {
    var schema = org.jfzr.protocol.P12BinaryWireCodec.s2cSchema(s2cOpcode);
    if (schema == null) {
      throw new IllegalArgumentException("Unknown S2C opcode: " + s2cOpcode);
    }
    return PvpRoomWire.decodeTypedFields(schema.fields(), body);
  }
}
