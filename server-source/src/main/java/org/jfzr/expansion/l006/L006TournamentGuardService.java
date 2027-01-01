// 【模块职责】提供 L006 原子赛程锁死服务：0x65F4 赛中禁取消、决赛 WAITING/PLAYING 弃权自动晋级与单赛季唯一冠军守卫。
// 【上游入口与下游输出】由锦标赛封包/退房/结算路由调用，经 P12WaveStateDao.runAtomic 串行落盘并编码 S2C 0x2BB2 回包。
// 【线程模型与不变量】全操作走 SQLite BEGIN IMMEDIATE 单写事务；严格保持单赛季至多一冠、零空冠军、零赛中洗白、零卡死。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整取消守卫、弃权推进或唯一冠军逻辑后必须运行 L006TournamentAntiCheatTest。
package org.jfzr.expansion.l006;

import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l006.L006TournamentStore.EntryRow;
import org.jfzr.expansion.l006.L006TournamentStore.MatchRow;
import org.jfzr.expansion.l006.L006TournamentStore.RoomRow;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.PvpMatchService;

public final class L006TournamentGuardService {
  public static final int OP_C2S_TOURN_WINNER = PvpMatchService.OP_TOURN_WINNER;
  public static final int OP_C2S_TOURN_UPDATE_CANCEL = PvpMatchService.OP_TOURN_UPDATE_CANCEL;
  public static final int OP_S2C_UPDATE_TOURN_CANCEL = 0x2BB2;

  private static final String PHASE_REGISTRATION = "REGISTRATION";
  private static final String PHASE_FINALS = "FINALS";
  private static final String STATE_WAITING = "WAITING";
  private static final String STATE_PLAYING = "PLAYING";
  private static final String STATE_SETTLED = "SETTLED";

  public record UpdateCancelResult(
      boolean cancelled, int resultCode, String state, String reason, Packet s2cPacket) {}

  public record ForfeitAdvanceResult(
      boolean settled, int seasonId, int roomSerial,
      int winnerId, String winnerName, int loserId,
      int nextRound, boolean crowned, String reason) {}

  public record CrownResult(
      boolean crowned, boolean alreadyCrowned, int seasonId,
      int winnerOid, String winnerName, String reason) {}

  public record CrownLockRow(int seasonId, int winnerOid, String winnerName, long crownedAt) {}

  private L006TournamentGuardService() {}

  public static Packet encodeUpdateCancelS2c(boolean isCancel) {
    byte[] body = new PacketWriter().u8(isCancel ? 1 : 0).toByteArray();
    return new Packet(OP_S2C_UPDATE_TOURN_CANCEL, body);
  }

  public static boolean decodeUpdateCancelS2c(byte[] body) {
    if (body == null || body.length != 1) {
      throw new IllegalArgumentException("Invalid 0x2BB2 body length");
    }
    PacketReader reader = new PacketReader(body);
    return reader.u8() != 0;
  }

  public static UpdateCancelResult handleUpdateCancel(
      P12WaveStateDao dao, int seasonId, int characterId, long nowMs) {
    if (dao == null || seasonId <= 0 || characterId <= 0) {
      return rejectCancel(PvpMatchService.TOURN_NONE, "INVALID_ARGUMENT");
    }
    long ts = normalizeNow(nowMs);
    return dao.runAtomic(true, conn -> handleUpdateCancelInTxn(conn, seasonId, characterId, ts));
  }

  public static ForfeitAdvanceResult handleFinalsForfeitAndAdvance(
      P12WaveStateDao dao, int seasonId, int roomSerial, int leaverCharacterId, long nowMs) {
    if (dao == null || roomSerial <= 0 || leaverCharacterId <= 0) {
      return rejectForfeit(seasonId, roomSerial, leaverCharacterId, "INVALID_ARGUMENT");
    }
    long ts = normalizeNow(nowMs);
    try {
      return dao.runAtomic(
          true, conn -> handleFinalsForfeitInTxn(conn, seasonId, roomSerial, leaverCharacterId, ts));
    } catch (P12WaveStateDao.BusinessRejectionException rejected) {
      return rejectForfeit(seasonId, roomSerial, leaverCharacterId, rejected.getMessage());
    }
  }

  public static CrownResult crownWinnerAtomic(
      P12WaveStateDao dao, int seasonId, int roundNumber,
      int winnerId, String winnerName, long nowMs) {
    if (dao == null || seasonId <= 0 || winnerId <= 0 || isBlank(winnerName)) {
      return new CrownResult(false, false, seasonId, 0, "", "INVALID_WINNER");
    }
    long ts = normalizeNow(nowMs);
    String cleanName = winnerName.trim();
    return dao.runAtomic(
        true, conn -> crownWinnerInTxn(conn, seasonId, roundNumber, winnerId, cleanName, ts));
  }

  public static CrownLockRow loadCrownedWinner(P12WaveStateDao dao, int seasonId) {
    if (dao == null || seasonId <= 0) {
      return null;
    }
    return dao.runRead(conn -> loadCrownedWinnerInTxn(conn, seasonId));
  }

  public static CrownLockRow loadCrownedWinnerInTxn(Connection conn, int seasonId)
      throws SQLException {
    if (conn == null || seasonId <= 0) {
      return null;
    }
    return L006TournamentStore.loadCrownLock(conn, seasonId);
  }

  public static UpdateCancelResult handleUpdateCancelInTxn(
      Connection conn, int seasonId, int characterId, long nowMs) throws SQLException {
    if (conn == null || seasonId <= 0 || characterId <= 0) {
      return rejectCancel(PvpMatchService.TOURN_NONE, "INVALID_ARGUMENT");
    }
    long ts = normalizeNow(nowMs);
    L006TournamentStore.ensureCrownLockTable(conn);
    if (L006TournamentStore.loadCrownLock(conn, seasonId) != null) {
      return rejectCancel(PvpMatchService.TOURN_NONE, "SEASON_CROWNED");
    }
    String phase = L006TournamentStore.loadSchedulePhase(conn, seasonId);
    if (!PHASE_REGISTRATION.equals(phase)) {
      EntryRow cur = L006TournamentStore.loadEntry(conn, seasonId, characterId);
      String state = cur == null ? PvpMatchService.TOURN_NONE : cur.state();
      return rejectCancel(state, "PHASE_LOCKED");
    }
    EntryRow entry = L006TournamentStore.loadEntry(conn, seasonId, characterId);
    if (entry == null || !PvpMatchService.TOURN_REGISTERED.equals(entry.state())) {
      String state = entry == null ? PvpMatchService.TOURN_NONE : entry.state();
      return rejectCancel(state, "ENTRY_STATE_LOCKED");
    }
    if (entry.roomSerial() != 0) {
      return rejectCancel(entry.state(), "IN_ACTIVE_ROOM");
    }
    if (L006TournamentStore.hasActiveTournamentMatch(conn, seasonId, characterId)
        || L006TournamentStore.hasActiveTournamentRoom(conn, characterId)) {
      return rejectCancel(entry.state(), "ACTIVE_MATCH_LOCKED");
    }
    boolean updated = L006TournamentStore.cancelRegisteredEntry(conn, seasonId, characterId, ts);
    if (!updated) {
      return rejectCancel(entry.state(), "CANCEL_CONFLICT");
    }
    return new UpdateCancelResult(
        true, 0, PvpMatchService.TOURN_CANCELLED, "CANCELLED", encodeUpdateCancelS2c(true));
  }

  public static ForfeitAdvanceResult handleFinalsForfeitInTxn(
      Connection conn, int seasonId, int roomSerial, int leaverId, long nowMs) throws SQLException {
    if (conn == null || roomSerial <= 0 || leaverId <= 0) {
      return rejectForfeit(seasonId, roomSerial, leaverId, "INVALID_ARGUMENT");
    }
    long ts = normalizeNow(nowMs);
    L006TournamentStore.ensureCrownLockTable(conn);
    RoomRow room = L006TournamentStore.loadRoom(conn, roomSerial);
    if (room == null || !PvpMatchService.MODE_TOURN_FINALS.equals(room.mode())) {
      return rejectForfeit(seasonId, roomSerial, leaverId, "NOT_FINALS_ROOM");
    }
    if (!STATE_WAITING.equals(room.state()) && !STATE_PLAYING.equals(room.state())) {
      return rejectForfeit(seasonId, roomSerial, leaverId, "ROOM_ALREADY_SETTLED");
    }
    if (!L006TournamentStore.isRoomMember(conn, roomSerial, leaverId)) {
      return rejectForfeit(seasonId, roomSerial, leaverId, "NOT_ROOM_MEMBER");
    }
    MatchRow match = L006TournamentStore.loadFinalsMatchByRoom(conn, roomSerial);
    if (match == null || STATE_SETTLED.equals(match.state())) {
      return rejectForfeit(seasonId, roomSerial, leaverId, "MATCH_NOT_ACTIVE");
    }
    if (seasonId > 0 && match.seasonId() != seasonId) {
      return rejectForfeit(seasonId, roomSerial, leaverId, "SEASON_MISMATCH");
    }
    return settleForfeitMatch(conn, match, roomSerial, leaverId, ts);
  }

  private static ForfeitAdvanceResult settleForfeitMatch(
      Connection conn, MatchRow match, int roomSerial, int leaverId, long nowMs)
      throws SQLException {
    boolean leaverIsRed = match.redCharacterId() == leaverId;
    boolean leaverIsBlue = match.blueCharacterId() == leaverId;
    if (!leaverIsRed && !leaverIsBlue) {
      return rejectForfeit(match.seasonId(), roomSerial, leaverId, "NOT_MATCH_PARTICIPANT");
    }
    int winnerId = leaverIsRed ? match.blueCharacterId() : match.redCharacterId();
    String winnerName = resolveWinnerName(conn, match, winnerId, leaverIsRed);
    if (winnerId <= 0 || isBlank(winnerName)) {
      return rejectForfeit(match.seasonId(), roomSerial, leaverId, "INVALID_OPPONENT");
    }
    boolean settled = L006TournamentStore.settleFinalsMatch(
        conn, match.matchId(), winnerId, winnerName, !leaverIsRed, nowMs);
    if (!settled) {
      return rejectForfeit(match.seasonId(), roomSerial, leaverId, "MATCH_ALREADY_SETTLED");
    }
    int activeBefore = L006TournamentStore.countQualifiedFinalists(conn, match.seasonId());
    requireUpdated(
        L006TournamentStore.markEliminated(
            conn, match.seasonId(), leaverId, Math.max(2, activeBefore), nowMs),
        "FORFEIT_LOSER_UPDATE_FAILED");
    requireUpdated(
        L006TournamentStore.clearEntryRoomSerial(conn, match.seasonId(), winnerId, nowMs),
        "FORFEIT_WINNER_UPDATE_FAILED");
    requireUpdated(
        L006TournamentStore.removeRoomMember(conn, roomSerial, leaverId),
        "FORFEIT_ROOM_MEMBER_DELETE_FAILED");
    requireUpdated(
        L006TournamentStore.markRoomSettled(conn, roomSerial, nowMs),
        "FORFEIT_ROOM_SETTLE_FAILED");
    return advanceOrCrownAfterForfeit(conn, match, roomSerial, winnerId, winnerName, leaverId, nowMs);
  }

  private static ForfeitAdvanceResult advanceOrCrownAfterForfeit(
      Connection conn, MatchRow match, int roomSerial,
      int winnerId, String winnerName, int leaverId, long nowMs) throws SQLException {
    String phase = L006TournamentStore.loadSchedulePhase(conn, match.seasonId());
    int activePrelimOrReg = L006TournamentStore.countActivePrelimOrRegistered(conn, match.seasonId());
    int remaining = L006TournamentStore.countQualifiedFinalists(conn, match.seasonId());
    int unsettled = L006TournamentStore.countUnsettledMatches(conn, match.seasonId());
    if (PHASE_FINALS.equals(phase) && activePrelimOrReg == 0 && remaining == 1 && unsettled == 0) {
      CrownResult crown = crownWinnerInTxn(
          conn, match.seasonId(), match.roundNumber(), winnerId, winnerName, nowMs);
      return new ForfeitAdvanceResult(
          true, match.seasonId(), roomSerial, winnerId, winnerName, leaverId,
          match.roundNumber(), crown.crowned(), crown.crowned() ? "FORFEIT_CROWNED" : crown.reason());
    }
    int nextRound = match.roundNumber() + 1;
    L006TournamentStore.advanceWinnerRound(conn, match.seasonId(), winnerId, nextRound, nowMs);
    L006TournamentStore.pairNextRoundFinalists(conn, match.seasonId(), nextRound, nowMs);
    return new ForfeitAdvanceResult(
        true, match.seasonId(), roomSerial, winnerId, winnerName, leaverId,
        nextRound, false, "FORFEIT_ADVANCED");
  }

  public static CrownResult crownWinnerInTxn(
      Connection conn, int seasonId, int roundNumber,
      int winnerId, String winnerName, long nowMs) throws SQLException {
    if (conn == null || seasonId <= 0 || winnerId <= 0 || isBlank(winnerName)) {
      return new CrownResult(false, false, seasonId, 0, "", "INVALID_WINNER");
    }
    long ts = normalizeNow(nowMs);
    String cleanName = winnerName.trim();
    L006TournamentStore.ensureCrownLockTable(conn);
    CrownLockRow existing = L006TournamentStore.loadCrownLock(conn, seasonId);
    if (existing != null) {
      return new CrownResult(
          false, true, seasonId, existing.winnerOid(), existing.winnerName(), "ALREADY_CROWNED");
    }
    if (L006TournamentStore.countUnsettledMatches(conn, seasonId) > 0) {
      return new CrownResult(false, false, seasonId, 0, "", "UNSETTLED_MATCHES_REMAIN");
    }
    if (!PHASE_FINALS.equals(L006TournamentStore.loadSchedulePhase(conn, seasonId))) {
      return new CrownResult(false, false, seasonId, 0, "", "PHASE_NOT_FINALS");
    }
    if (L006TournamentStore.countActivePrelimOrRegistered(conn, seasonId) > 0) {
      return new CrownResult(false, false, seasonId, 0, "", "PRELIM_OR_REGISTERED_REMAIN");
    }
    EntryRow entry = L006TournamentStore.loadEntry(conn, seasonId, winnerId);
    if (entry == null || !isCrownEligibleState(entry.state())) {
      return new CrownResult(false, false, seasonId, 0, "", "WINNER_NOT_ELIGIBLE");
    }
    int remaining = L006TournamentStore.countQualifiedFinalists(conn, seasonId);
    if (remaining != 1) {
      String reason = remaining > 1 ? "MULTIPLE_CONTENDERS_REMAIN" : "NO_CONTENDERS_REMAIN";
      return new CrownResult(false, false, seasonId, 0, "", reason);
    }
    boolean claimed = L006TournamentStore.tryInsertCrownLock(conn, seasonId, winnerId, cleanName, ts);
    if (!claimed) {
      CrownLockRow raced = L006TournamentStore.loadCrownLock(conn, seasonId);
      int oid = raced == null ? 0 : raced.winnerOid();
      String name = raced == null ? "" : raced.winnerName();
      return new CrownResult(false, true, seasonId, oid, name, "ALREADY_CROWNED");
    }
    L006TournamentStore.markEntryWinner(conn, seasonId, winnerId, ts);
    L006TournamentStore.recordScheduleWinnerEnded(
        conn, seasonId, roundNumber, winnerId, cleanName, ts);
    return new CrownResult(true, false, seasonId, winnerId, cleanName, "CROWNED");
  }

  private static void requireUpdated(boolean updated, String reason) {
    if (!updated) {
      throw new P12WaveStateDao.BusinessRejectionException(reason);
    }
  }

  private static String resolveWinnerName(
      Connection conn, MatchRow match, int winnerId, boolean leaverIsRed) throws SQLException {
    String name = leaverIsRed ? match.bluePlayerName() : match.redPlayerName();
    if (!isBlank(name)) {
      return name.trim();
    }
    EntryRow entry = L006TournamentStore.loadEntry(conn, match.seasonId(), winnerId);
    if (entry == null || isBlank(entry.playerName())) {
      return "";
    }
    return entry.playerName().trim();
  }

  private static boolean isCrownEligibleState(String state) {
    return PvpMatchService.TOURN_QUALIFIED_FINALS.equals(state)
        || PvpMatchService.TOURN_WINNER.equals(state);
  }

  private static UpdateCancelResult rejectCancel(String state, String reason) {
    return new UpdateCancelResult(false, 1, state, reason, encodeUpdateCancelS2c(false));
  }

  private static ForfeitAdvanceResult rejectForfeit(
      int seasonId, int roomSerial, int leaverId, String reason) {
    return new ForfeitAdvanceResult(false, seasonId, roomSerial, 0, "", leaverId, 0, false, reason);
  }

  private static long normalizeNow(long nowMs) {
    return nowMs > 0L ? nowMs : System.currentTimeMillis();
  }

  private static boolean isBlank(String text) {
    return text == null || text.isBlank();
  }
}
