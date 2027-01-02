// 【模块职责】将全部 57 个唯一 PvpSystem 上行 opcode 分派至 PvpMatchService SQLite 状态机。
// 【上游入口与下游输出】PvpMatchService.handlePacket 调用；绝不填充假排名或假对手。
// 【线程模型与不变量】所有状态修改走 P12WaveStateDao.runAtomic，只读查询在缺表时返回空态。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增 opcode 需同步 PvpMatchService.SUPPORTED_OPCODES。
package org.jfzr.pvp;

import io.netty.channel.Channel;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.arena.PvpCombatLedger;
import org.jfzr.pvp.arena.PvpScoreBoardQueries;
import org.jfzr.pvp.arena.PvpWirePayloads;
import org.jfzr.session.Session;
import org.jfzr.util.TextSanitizer;

final class PvpPacketHandler {
  private PvpPacketHandler() {}

  static void handle(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    if (dao == null || packet == null || overrides == null) {
      return;
    }
    int op = packet.opcode();
    String name = session != null && session.account() != null ? session.account() : "";
    if (handleRoomOps(dao, characterId, name, session, op, packet, overrides)) {
      return;
    }
    if (handleRoomManageOps(dao, characterId, name, session, op, packet, overrides)) {
      return;
    }
    if (handleWatchAndEntryOps(dao, characterId, name, op, packet, overrides)) {
      return;
    }
    if (handleMatchOps(dao, characterId, name, op, overrides)) {
      return;
    }
    if (handleTournamentOps(dao, characterId, name, op, overrides)) {
      return;
    }
    handleChannelAndSiegeOps(dao, characterId, name, session, op, packet, overrides);
  }

  private static boolean handleRoomOps(
      P12WaveStateDao dao, int characterId, String name, Session session, int op, Packet packet,
      Map<String, Object> overrides) {
    if (op == PvpMatchService.OP_CREATE_ROOM || op == PvpMatchService.OP_TRIAL) {
      handleCreateRoom(dao, characterId, name, op == PvpMatchService.OP_TRIAL, packet.body(), overrides);
      return true;
    }
    if (op == PvpMatchService.OP_JOIN_ROOM) {
      handleJoinRoom(dao, characterId, name, packet.body(), overrides);
      return true;
    }
    if (op == PvpMatchService.OP_LEAVE_ROOM) {
      PvpMatchService.leaveRoom(dao, characterId);
      overrides.put("Result", 0);
      return true;
    }
    if (op == PvpMatchService.OP_KICK) {
      String target = tryReadWideString(packet.body(), 0);
      boolean ok = kickFromActiveRoom(dao, characterId, target);
      overrides.put("PlayerId", target);
      overrides.put("Result", ok ? "SUCCESS" : "FAIL");
      return true;
    }
    if (op == PvpMatchService.OP_RETURN_ROOM) {
      int room = returnToRoom(dao, characterId);
      overrides.put("Result", room > 0 ? 0 : 1);
      return true;
    }
    return false;
  }

  private static boolean handleRoomManageOps(
      P12WaveStateDao dao, int characterId, String name, Session session, int op, Packet packet,
      Map<String, Object> overrides) {
    if (op == PvpMatchService.OP_CHANGE_ROOM_INFO) {
      handleChangeRoomInfo(dao, characterId, packet.body(), overrides);
      return true;
    }
    if (op == PvpMatchService.OP_CHANGE_LEADER) {
      handleChangeLeader(dao, characterId, packet.body(), overrides);
      return true;
    }
    if (op == PvpMatchService.OP_CHANGE_LIST_TYPE) {
      handleChangeListType(dao, characterId, name, packet.body(), overrides);
      return true;
    }
    if (op == PvpMatchService.OP_SLOT_CLOSE) {
      handleSlotClose(dao, characterId, packet.body(), overrides);
      return true;
    }
    if (op == PvpMatchService.OP_INVITE_PLAYER) {
      handleInvitePlayer(dao, characterId, name, packet.body(), overrides);
      return true;
    }
    return false;
  }

  private static void handleCreateRoom(
      P12WaveStateDao dao, int characterId, String name, boolean isTrial,
      byte[] body, Map<String, Object> overrides) {
    BodyCursor c = new BodyCursor(body);
    String roomName;
    String password;
    boolean secretFlag;
    String battleType;
    String mapId;
    int fightEndScore;
    int maxPlayers;
    try {
      roomName = validateRoomText(c.nextWstr());
      password = validateRoomText(c.nextWstr());
      secretFlag = c.nextBool(false);
      battleType = c.nextWstr();
      mapId = validateRoomText(c.nextWstr());
      fightEndScore = (int) c.nextU32(3L);
      maxPlayers = (int) c.nextU32(2L);
      c.nextBool(false); // Custom/trial rooms are always forced unranked for ranked integrity.
    } catch (IllegalArgumentException rejected) {
      populateCreateRoomFailure(overrides, isTrial, "", "Arena01");
      return;
    }

    String finalName = roomName.isEmpty() ? "ArenaRoom" : roomName;
    String finalType = PvpMatchService.normalizeCustomRoomMode(battleType, isTrial);
    String finalMap = mapId.isEmpty() ? "Arena01" : mapId;
    int cap = Math.max(isTrial ? 1 : 2, Math.min(8, maxPlayers));
    int targetScore = Math.max(1, Math.min(99, fightEndScore));
    boolean secret = secretFlag || !password.isEmpty();

    PvpMatchViews.RoomSnapshot created = dao.runAtomic(true, conn -> {
      PvpMatchService.ensureSchema(conn);
      if (PvpMatchStore.hasActiveRoomOtherThan(conn, characterId, 0)
          || PvpMatchStore.isQueued(conn, characterId)) {
        return null;
      }
      long now = System.currentTimeMillis();
      PvpMatchStore.ensurePlayerRating(conn, characterId, name, now);
      String channelId = PvpMatchStore.readPlayerChannelId(conn, characterId);
      int roomSerial = PvpMatchStore.insertRoom(conn, finalName, characterId, finalType, finalType,
          finalMap, cap, targetScore, false, false, password, secret, isTrial, channelId, now);
      if (roomSerial <= 0) {
        return null;
      }
      PvpMatchStore.upsertRoomMember(conn, roomSerial, characterId, name, 1, 0, false, 0, now);
      return PvpMatchViews.loadRoomSnapshot(conn, roomSerial);
    });

    if (created == null) {
      populateCreateRoomFailure(overrides, isTrial, finalName, finalMap);
      return;
    }
    PvpMatchViews.populateRoomInfo(created, overrides);
    if (isTrial) {
      overrides.put("StageHash", PvpMatchService.stageHashForMap(finalMap));
      overrides.put("TimeStamp", (int) (System.currentTimeMillis() / 1000L));
      overrides.put("Result", 0);
    } else {
      overrides.put("Result", "SUCCESS");
    }
  }

  private static String validateRoomText(String value) {
    return TextSanitizer.validateText(
        value, PvpMatchService.MAX_ROOM_TEXT_CODE_POINTS, PvpMatchService.MAX_ROOM_TEXT_UTF8_BYTES);
  }

  private static void populateCreateRoomFailure(
      Map<String, Object> overrides, boolean isTrial, String roomName, String mapId) {
    overrides.put("RoomName", roomName);
    overrides.put("RoomSerial", 0);
    overrides.put("RoomNumber", 0L);
    overrides.put("IsRankGame", false);
    if (isTrial) {
      overrides.put("StageHash", PvpMatchService.stageHashForMap(mapId));
      overrides.put("TimeStamp", (int) (System.currentTimeMillis() / 1000L));
      overrides.put("Result", 1);
    } else {
      overrides.put("Result", "FAIL");
    }
  }

  private static void handleJoinRoom(
      P12WaveStateDao dao, int characterId, String name, byte[] body,
      Map<String, Object> overrides) {
    BodyCursor c = new BodyCursor(body);
    long roomNo = c.nextU32(0L);
    String password;
    boolean watch;
    int preferredTeam;
    try {
      password = validateRoomText(c.nextWstr());
      watch = c.nextBool(false);
      preferredTeam = c.remaining() >= 1 ? c.nextU8(0) : 0;
    } catch (IllegalArgumentException rejected) {
      overrides.put("RoomNumber", roomNo);
      overrides.put("IsWatchPlayingRoom", false);
      overrides.put("Result", 1);
      return;
    }

    record JoinView(PvpMatchStore.JoinOutcome outcome, PvpMatchViews.RoomSnapshot snapshot) {}
    JoinView view = dao.runAtomic(true, conn -> {
      PvpMatchService.ensureSchema(conn);
      PvpMatchStore.JoinOutcome outcome = PvpMatchStore.joinRoomDetailed(
          conn, (int) roomNo, characterId, name, password, watch, preferredTeam);
      PvpMatchViews.RoomSnapshot snap = outcome.joined()
          ? PvpMatchViews.loadRoomSnapshot(conn, (int) roomNo) : null;
      return new JoinView(outcome, snap);
    });

    if (view.snapshot() != null) {
      PvpMatchViews.populateRoomInfo(view.snapshot(), overrides);
    } else {
      overrides.put("RoomNumber", roomNo);
    }
    overrides.put("IsWatchPlayingRoom", view.outcome().watchPlayingRoom());
    overrides.put("Result", view.outcome().resultCode());
  }

  private static void handleChangeRoomInfo(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    BodyCursor c = new BodyCursor(body);
    int battleTypeCode = (int) c.nextU32(0L);
    String mapId;
    int fightEndScore;
    String roomName;
    String password;
    Boolean isSecret = null;
    try {
      mapId = validateRoomText(c.nextWstr());
      fightEndScore = (int) c.nextU32(0L);
      roomName = validateRoomText(c.nextWstr());
      boolean hasPass = c.remaining() >= 2;
      password = hasPass ? validateRoomText(c.nextWstr()) : null;
      if (c.remaining() >= 1) {
        isSecret = Boolean.valueOf(c.nextBool(false));
      } else if (hasPass) {
        isSecret = Boolean.valueOf(!password.isEmpty());
      }
    } catch (IllegalArgumentException rejected) {
      overrides.put("Result", 1);
      return;
    }
    final Boolean secretOpt = isSecret;
    String battleType = decodeBattleTypeCode(battleTypeCode);

    PvpMatchViews.RoomSnapshot updated = dao.runAtomic(true, conn -> {
      PvpMatchService.ensureSchema(conn);
      int room = PvpMatchStore.findActiveRoom(conn, characterId);
      if (room <= 0) {
        return null;
      }
      boolean ok = PvpMatchStore.updateRoomInfo(conn, room, characterId, battleType, mapId,
          fightEndScore, roomName, password, secretOpt, System.currentTimeMillis());
      return ok ? PvpMatchViews.loadRoomSnapshot(conn, room) : null;
    });

    if (updated == null) {
      overrides.put("Result", 1);
      return;
    }
    overrides.put("Result", 0);
    overrides.put("BattleType", encodeBattleTypeCode(updated.battleType()));
    overrides.put("MapId", updated.mapId());
    overrides.put("FightEndScore", (long) updated.fightEndScore());
    overrides.put("RoomName", updated.roomName());
  }

  private static void handleChangeLeader(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    String targetName = tryReadWideString(body, 0);
    int targetId = targetName.isEmpty() && body != null && body.length >= 4
        ? (int) new PacketReader(body).u32() : 0;
    boolean ok = dao.runAtomic(true, conn -> {
      PvpMatchService.ensureSchema(conn);
      int room = PvpMatchStore.findActiveRoom(conn, characterId);
      return room > 0 && PvpMatchStore.changeLeader(
          conn, room, characterId, targetName, targetId, System.currentTimeMillis());
    });
    overrides.put("Result", ok ? 0 : 1);
  }

  private static void handleChangeListType(
      P12WaveStateDao dao, int characterId, String name, byte[] body,
      Map<String, Object> overrides) {
    BodyCursor c = new BodyCursor(body);
    int listType = (int) c.nextU32(0L);
    int reqTeam = (int) c.nextU32(0L);
    int reqSlot = c.remaining() >= 4 ? (int) c.nextU32(-1L) : -1;
    PvpMatchStore.ListTypeOutcome outcome = dao.runAtomic(true, conn -> {
      PvpMatchService.ensureSchema(conn);
      int room = PvpMatchStore.findActiveRoom(conn, characterId);
      if (room <= 0) {
        return new PvpMatchStore.ListTypeOutcome(false, 0, 0, 0);
      }
      return PvpMatchStore.changeListType(conn, room, characterId, listType, reqTeam, reqSlot);
    });
    overrides.put("PlayerId", name);
    overrides.put("Type", outcome.listType());
    overrides.put("Team", outcome.team());
    overrides.put("Index", (long) Math.max(0, outcome.slotIndex()));
    overrides.put("Result", outcome.ok() ? 0 : 1);
  }

  private static void handleSlotClose(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    BodyCursor c = new BodyCursor(body);
    int slotIndex = c.remaining() >= 4 ? (int) c.nextU32(-1L) : -1;
    Boolean closeFlag = c.remaining() >= 1 ? c.nextBool(true) : null;
    boolean ok = dao.runAtomic(true, conn -> {
      PvpMatchService.ensureSchema(conn);
      int room = PvpMatchStore.findActiveRoom(conn, characterId);
      return room > 0 && PvpMatchStore.setSlotClosed(
          conn, room, characterId, slotIndex, closeFlag, System.currentTimeMillis());
    });
    overrides.put("Result", ok ? 0 : 1);
  }

  private static void handleInvitePlayer(
      P12WaveStateDao dao, int characterId, String name, byte[] body,
      Map<String, Object> overrides) {
    String targetName = tryReadWideString(body, 0);
    PvpMatchViews.RoomSnapshot roomSnap = dao.runAtomic(true, conn -> {
      PvpMatchService.ensureSchema(conn);
      int room = PvpMatchStore.findActiveRoom(conn, characterId);
      if (room <= 0 || !PvpMatchStore.recordInvite(
          conn, room, characterId, name, targetName, System.currentTimeMillis())) {
        return null;
      }
      return PvpMatchViews.loadRoomSnapshot(conn, room);
    });
    if (roomSnap == null) {
      overrides.put("InviterId", "");
      overrides.put("Title", "");
      overrides.put("Result", 1);
      return;
    }
    overrides.put("InviterId", name);
    overrides.put("Title", roomSnap.roomName());
    overrides.put("Result", 0);
    pushInviteToOnlineTarget(targetName, name, roomSnap);
  }

  private static void pushInviteToOnlineTarget(
      String targetName, String inviterName, PvpMatchViews.RoomSnapshot roomSnap) {
    for (Session candidate : PvpMatchService.onlineSessions()) {
      if (candidate == null || candidate.isRevoked() || !targetName.equals(candidate.account())) {
        continue;
      }
      int joinCount = roomSnap.members().size();
      int totalCount = Math.max(joinCount, roomSnap.openCapacity());
      Packet invitePush = P12BinaryWireCodec.encodeS2c(
          PvpMatchService.OP_S2C_INVITE_PLAYER,
          Map.of(
              "Result", 0,
              "RoomName", roomSnap.roomName(),
              "InviterId", inviterName,
              "JoinPlayerCount", (long) joinCount,
              "TotalPlayerCount", (long) totalCount,
              "RoomNumber", (long) roomSnap.roomSerial()));
      pushS2c(candidate, invitePush);
      return;
    }
  }

  private static int returnToRoom(P12WaveStateDao dao, int characterId) {
    return dao.runAtomic(true, conn -> {
      PvpMatchService.ensureSchema(conn);
      return PvpMatchStore.returnSettledRoom(conn, characterId, System.currentTimeMillis());
    });
  }

  private static boolean handleMatchOps(
      P12WaveStateDao dao, int characterId, String name, int op, Map<String, Object> overrides) {
    if (op == PvpMatchService.OP_RANK_LIST) {
      var snap = PvpMatchViews.rankListSnapshot(dao, characterId);
      long battlePoint = Math.max(0L, (long) snap.rating());
      overrides.put("TopRankList", PvpWirePayloads.encodeRankList(snap.topRanks()));
      overrides.put("MyRankList", PvpWirePayloads.encodeRankList(snap.myRanks()));
      overrides.put("ListCount", (long) snap.shown());
      overrides.put("PvpRecordInfos", PvpWirePayloads.encodeRecordInfos(snap.recordInfos()));
      overrides.put("PvpGradeNumber", (long) snap.grade());
      overrides.put("BattlePoint", battlePoint);
      overrides.put("BattlePointOnline", battlePoint);
      overrides.put("PvpRankUpdataTime", snap.updateTimeMs());
      overrides.put("Result", 0);
      return true;
    }
    if (op == PvpMatchService.OP_READY || op == PvpMatchService.OP_SET_AWAITING) {
      updateMemberReady(dao, characterId, op == PvpMatchService.OP_READY);
      overrides.put("Result", 0);
      return true;
    }
    if (op == PvpMatchService.OP_START_PVP) {
      handleStartPvp(dao, characterId, overrides);
      return true;
    }
    if (op == PvpMatchService.OP_COUNTDOWN_END) {
      handleCountdownEnd(dao, characterId, overrides);
      return true;
    }
    if (op == PvpMatchService.OP_TEAM_ROUND_START) {
      handleTeamRoundStart(dao, characterId, overrides);
      return true;
    }
    if (op == PvpMatchService.OP_ADD_SCORE || op == PvpMatchService.OP_WIN_SUBSTAGE) {
      overrides.put("Result", 1);
      return true;
    }
    if (op == PvpMatchService.OP_GIVE_UP) {
      boolean settled = settleForfeit(dao, characterId);
      overrides.put("Result", settled ? 0 : 1);
      return true;
    }
    if (op == PvpMatchService.OP_SCORE_BOARD) {
      List<PvpScoreBoardQueries.ScoreBoardEntry> entries = loadScoreBoardReadOnly(dao, characterId);
      overrides.put("Players", PvpWirePayloads.encodeScoreBoardPlayers(entries));
      overrides.put("Result", 0);
      return true;
    }
    if (op == PvpMatchService.OP_MVP) {
      PvpScoreBoardQueries.MvpSnapshot mvp = loadMvpReadOnly(dao, characterId);
      overrides.put("MvpId", mvp.mvpId());
      overrides.put("ClassId", mvp.classId());
      overrides.put("Result", 0);
      overrides.put("MvpComment", "");
      overrides.put("WinningStreak", mvp.winningStreak());
      overrides.put("WinCount", (long) mvp.winCount());
      overrides.put("DeltaPoint", mvp.deltaPoint());
      overrides.put("IsRankedGame", mvp.rankedGame());
      return true;
    }
    if (op == PvpMatchService.OP_REVIVE) {
      PvpCombatLedger.ReviveOutcome outcome =
          PvpMatchService.requestRevive(dao, characterId, name, System.currentTimeMillis());
      overrides.put("Result", outcome.revived() ? 0 : 1);
      overrides.put("RevivePlayerId", outcome.playerName());
      overrides.put("RevivePositionIndex", (long) outcome.positionIndex());
      return true;
    }
    return false;
  }

  private static boolean handleTournamentOps(
      P12WaveStateDao dao, int characterId, String name, int op, Map<String, Object> overrides) {
    int season = PvpMatchService.activeSeasonId(dao);
    if (op == PvpMatchService.OP_APPLY_TOURN) {
      var res = PvpMatchService.applyTournament(dao, season, characterId, name);
      overrides.put("Result", res.resultCode());
      return true;
    }
    if (op == PvpMatchService.OP_CANCEL_APPLY_TOURN || op == PvpMatchService.OP_TOURN_UPDATE_CANCEL) {
      var res = PvpMatchService.cancelApplyTournament(dao, season, characterId);
      overrides.put("Result", res.resultCode());
      if (op == PvpMatchService.OP_TOURN_UPDATE_CANCEL) {
        overrides.put("IsCancel", res.success());
      }
      return true;
    }
    if (op == PvpMatchService.OP_JOIN_PRELIM) {
      var res = PvpMatchService.joinTournamentPrelim(dao, season, characterId, name);
      overrides.put("Result", res.resultCode());
      if (res.roomSerial() > 0) {
        overrides.put("RoomSerial", res.roomSerial());
        overrides.put("RoomNumber", (long) res.roomSerial());
      }
      return true;
    }
    if (op == PvpMatchService.OP_CANCEL_PRELIM) {
      var res = PvpMatchService.cancelTournamentPrelim(dao, season, characterId);
      overrides.put("Result", res.resultCode());
      return true;
    }
    if (op == PvpMatchService.OP_JOIN_FINALS_ROOM) {
      var res = PvpMatchService.joinTournamentFinalsRoom(dao, season, characterId, name);
      PvpMatchViews.populateFinalsRoomJoinOverrides(res, name, overrides);
      return true;
    }
    if (op == PvpMatchService.OP_TOURN_PART_REWARD) {
      var res = PvpMatchService.claimTournamentParticipationReward(dao, season, characterId);
      overrides.put("Result", res.claimed() ? 0 : 1);
      return true;
    }
    return handleTournamentQueryOps(dao, season, characterId, op, overrides);
  }

  private static boolean handleTournamentQueryOps(
      P12WaveStateDao dao, int season, int characterId, int op, Map<String, Object> overrides) {
    if (op == PvpMatchService.OP_TOURN_PART_INFO) {
      PvpMatchViews.populateTournamentParticipationInfo(dao, season, characterId, overrides);
      return true;
    }
    if (op == PvpMatchService.OP_TOURN_RANK_INFO) {
      PvpMatchViews.populateTournamentRankingInfo(dao, season, characterId, overrides);
      return true;
    }
    if (op == PvpMatchService.OP_TOURN_RANK_LIST) {
      PvpMatchViews.populateTournamentRankingList(dao, season, overrides);
      return true;
    }
    if (op == PvpMatchService.OP_TOURN_FINALS_INFO) {
      PvpMatchViews.populateTournamentFinalsInfo(dao, season, overrides);
      return true;
    }
    if (op == PvpMatchService.OP_TOURN_MATCH_LIST) {
      PvpMatchViews.populateTournamentMatchList(dao, season, overrides);
      return true;
    }
    if (op == PvpMatchService.OP_TOURN_FINALS_ROOM) {
      PvpMatchViews.populateTournamentFinalsRoomInfo(dao, season, characterId, overrides);
      return true;
    }
    if (op == PvpMatchService.OP_TOURN_FINAL_IDS) {
      PvpMatchViews.populateTournamentFinalPlayerIds(dao, season, overrides);
      return true;
    }
    if (op == PvpMatchService.OP_TOURN_WINNER) {
      PvpMatchViews.populateTournamentWinner(dao, season, overrides);
      return true;
    }
    return false;
  }

  private static void handleChannelAndSiegeOps(
      P12WaveStateDao dao, int characterId, String name, Session session, int op, Packet packet,
      Map<String, Object> overrides) {
    if (op == PvpMatchService.OP_JOIN_SIEGE_ENTRY || op == PvpMatchService.OP_JOIN_SIEGE) {
      handleJoinSiege(dao, characterId, name, op, packet, overrides);
      return;
    }
    if (op == PvpMatchService.OP_KICK_SIEGE_ENTRY) {
      handleKickSiege(dao, characterId, packet, overrides);
      return;
    }
    if (op == PvpMatchService.OP_LEAVE_SIEGE_ENTRY) {
      handleLeaveSiege(dao, characterId, packet, overrides);
      return;
    }
    if (op == PvpMatchService.OP_SIEGE_RESULT) {
      handleSiegeBattleResult(dao, packet, overrides);
      return;
    }
    if (op == PvpMatchService.OP_REFRESH_SIEGE) {
      handleRefreshSiege(dao, characterId, packet, overrides);
      return;
    }
    if (op == PvpMatchService.OP_JOIN_CHANNEL || op == PvpMatchService.OP_REQ_JOIN_CHANNEL
        || op == PvpMatchService.OP_RETURN_CHANNEL || op == PvpMatchService.OP_REQ_RETURN_CHANNEL) {
      handleChannelSwitch(dao, characterId, name, session, op, packet.body(), overrides);
      return;
    }
    if (op == PvpMatchService.OP_ROOM_LIST) {
      handleRoomList(dao, session, packet.body());
      return;
    }
    if (op == PvpMatchService.OP_CHANNEL_LIST) {
      BodyCursor c = new BodyCursor(packet.body());
      boolean guildSiege = c.nextBool(false);
      List<PvpMatchViews.ChannelView> channels = PvpMatchViews.listChannels(dao);
      overrides.put("IsUseForGuildSiege", guildSiege);
      overrides.put("Channels", PvpMatchViews.encodeChannelList(channels));
      overrides.put("Result", 0);
      return;
    }
    if (op == PvpMatchService.OP_INVITE_PLAYER_LIST) {
      List<PvpMatchViews.InviteCandidate> candidates = PvpMatchViews.listInvitablePlayers(
          dao, characterId, PvpMatchService.onlineSessions());
      overrides.put("PlayerList", PvpMatchViews.encodeInvitePlayerList(candidates));
      overrides.put("TotalCount", (long) candidates.size());
      overrides.put("Result", 0);
      return;
    }
    overrides.put("Result", 0);
  }

  private static boolean handleWatchAndEntryOps(
      P12WaveStateDao dao, int characterId, String name, int op, Packet packet,
      Map<String, Object> overrides) {
    if (op == PvpMatchService.OP_WATCH_ROOM_INFO) {
      handleWatchRoomInfo(dao, characterId, packet, overrides);
      return true;
    }
    if (op == PvpMatchService.OP_ENTRY_SHOW) {
      boolean member = PvpMatchViews.hasActiveRoomMembership(dao, characterId);
      overrides.put("Result", member ? 0 : 1);
      return true;
    }
    if (op == PvpMatchService.OP_ENTRY_SELECT) {
      handleEntrySelect(dao, characterId, name, packet, overrides);
      return true;
    }
    if (op == PvpMatchService.OP_ENTRY_TIMEOUT) {
      boolean ok = dao.runAtomic(true, conn -> {
        PvpMatchService.ensureSchema(conn);
        return PvpMatchStore.fillEntryOrderTimeout(conn, characterId);
      });
      overrides.put("Result", ok ? 0 : 1);
      return true;
    }
    return false;
  }

  private record ChannelTarget(String channelId, int channelNumber) {}

  private static void handleChannelSwitch(
      P12WaveStateDao dao, int characterId, String name, Session session, int op, byte[] body,
      Map<String, Object> overrides) {
    ChannelTarget target = parseChannelRequest(body);
    PvpMatchStore.ChannelSwitchState switched;
    if (characterId > 0) {
      switched = dao.runAtomic(true, conn -> {
        PvpMatchService.ensureSchema(conn);
        return PvpMatchStore.switchPlayerChannel(
            conn, characterId, name, target.channelId(), target.channelNumber(),
            System.currentTimeMillis());
      });
    } else {
      switched = new PvpMatchStore.ChannelSwitchState("PVP_CH_1", target.channelId(), target.channelNumber());
    }
    String sessionKey = session != null && session.id() != null ? session.id() : "";
    String title = "PVP Channel " + switched.channelNumber();
    if (op == PvpMatchService.OP_REQ_RETURN_CHANNEL) {
      overrides.put("PrevChannelId", switched.prevChannelId());
      overrides.put("ChannelId", switched.channelId());
      overrides.put("AccountId", name);
      overrides.put("SessionKey", sessionKey);
      overrides.put("StageServerAddresses", ContainerPayload.arrayOf(List.of(), 0));
      overrides.put("Result", characterId > 0 ? 0 : 1);
      return;
    }
    overrides.put("Result", characterId > 0 ? 0 : 1);
    overrides.put("SelectedPlayerId", name);
    overrides.put("ChannelId", switched.channelId());
    overrides.put("ChannelNumber", (long) switched.channelNumber());
    overrides.put("IsPcCafe", false);
    overrides.put("PcCafeCrm", "");
    overrides.put("ChannelTitle", title);
    overrides.put("PasswordRandomNumber", 0L);
    if (op == PvpMatchService.OP_REQ_JOIN_CHANNEL) {
      overrides.put("PrevChannelId", switched.prevChannelId());
      overrides.put("AccountId", name);
      overrides.put("SessionKey", sessionKey);
      overrides.put("StageServerAddresses", ContainerPayload.arrayOf(List.of(), 0));
      overrides.put("BlockExpiration", 0L);
    }
  }

  private static ChannelTarget parseChannelRequest(byte[] body) {
    if (body == null || body.length == 0) {
      return new ChannelTarget("PVP_CH_1", 1);
    }
    if (isValidLeadingWstr(body)) {
      BodyCursor c = new BodyCursor(body);
      String rawId = c.nextWstr();
      int explicitNum = c.remaining() >= 4 ? (int) c.nextU32(0L) : 0;
      return normalizeChannelTarget(rawId, explicitNum);
    }
    if (body.length >= 4) {
      int num = (int) new PacketReader(body).u32();
      if (num > 0) {
        return new ChannelTarget("PVP_CH_" + num, num);
      }
    }
    return new ChannelTarget("PVP_CH_1", 1);
  }

  private static boolean isValidLeadingWstr(byte[] body) {
    if (body.length < 2) {
      return false;
    }
    int count = (body[0] & 0xFF) | ((body[1] & 0xFF) << 8);
    if (count == 0) {
      return true;
    }
    int byteLen = 2 + count * 2;
    if (byteLen > body.length) {
      return false;
    }
    return body[byteLen - 2] == 0 && body[byteLen - 1] == 0;
  }

  private static ChannelTarget normalizeChannelTarget(String rawId, int explicitNum) {
    String trimmed = rawId == null ? "" : rawId.trim();
    if (trimmed.isEmpty()) {
      int num = explicitNum > 0 ? explicitNum : 1;
      return new ChannelTarget("PVP_CH_" + num, num);
    }
    if (trimmed.chars().allMatch(Character::isDigit)) {
      int num = parsePositiveInt(trimmed, 1);
      return new ChannelTarget("PVP_CH_" + num, num);
    }
    int num = explicitNum > 0 ? explicitNum : extractTrailingChannelNumber(trimmed, 1);
    return new ChannelTarget(trimmed, num);
  }

  private static int extractTrailingChannelNumber(String channelId, int fallback) {
    int end = channelId.length();
    int start = end;
    while (start > 0 && Character.isDigit(channelId.charAt(start - 1))) {
      start--;
    }
    if (start == end) {
      return fallback;
    }
    return parsePositiveInt(channelId.substring(start, end), fallback);
  }

  private static int parsePositiveInt(String digits, int fallback) {
    try {
      int parsed = Integer.parseInt(digits);
      return parsed > 0 ? parsed : fallback;
    } catch (NumberFormatException ignored) {
      return fallback;
    }
  }

  private static void handleJoinSiege(
      P12WaveStateDao dao, int characterId, String name, int op, Packet packet,
      Map<String, Object> overrides) {
    long[] parsed = parseSiegeJoinArgs(packet.body());
    int zoneIndex = (int) parsed[0];
    long guildId = parsed[1];
    boolean isWatch = parsed[2] != 0L;
    PvpMatchStore.SiegeJoinOutcome outcome = dao.runAtomic(true, conn -> {
      PvpMatchService.ensureSchema(conn);
      return PvpMatchStore.joinSiegeEntry(
          conn, zoneIndex, guildId, characterId, name, isWatch, System.currentTimeMillis());
    });
    overrides.put("Result", outcome.ok() ? 0 : 1);
    if (op == PvpMatchService.OP_JOIN_SIEGE_ENTRY) {
      overrides.put("RoomNumber", outcome.roomSerial());
      overrides.put("IsWatch", isWatch ? 1 : 0);
    } else {
      overrides.put("Step", outcome.step());
      overrides.put("ElapsedSecondsInCurrentStep", outcome.elapsedSeconds());
    }
  }

  private static void handleKickSiege(
      P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> overrides) {
    byte[] body = packet.body();
    int zoneIndex = -1;
    long oidGuild = 0L;
    String targetPlayerId = "";
    if (body != null && body.length >= 12) {
      PacketReader reader = new PacketReader(body);
      zoneIndex = (int) reader.u32();
      oidGuild = reader.u64();
      targetPlayerId = tryReadWideString(body, 12);
    }
    int finalZone = zoneIndex;
    long finalGuild = oidGuild;
    String finalTarget = targetPlayerId;
    PvpMatchStore.SiegeKickOutcome outcome = dao.runAtomic(true, conn -> {
      PvpMatchService.ensureSchema(conn);
      return PvpMatchStore.kickSiegeEntry(
          conn, finalZone, finalGuild, characterId, finalTarget, System.currentTimeMillis());
    });
    overrides.put("Result", outcome.ok() ? 0 : 1);
    overrides.put("OidGuild", outcome.guildId());
    overrides.put("PlayerId", outcome.playerId());
  }

  private static void handleLeaveSiege(
      P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> overrides) {
    int zoneIndex = packet.bodyLength() >= 4 ? (int) new PacketReader(packet.body()).u32() : -1;
    boolean ok = dao.runAtomic(true, conn -> {
      PvpMatchService.ensureSchema(conn);
      return PvpMatchStore.leaveSiegeEntry(conn, zoneIndex, characterId, System.currentTimeMillis());
    });
    overrides.put("Result", ok ? 0 : 1);
  }

  private static void handleSiegeBattleResult(
      P12WaveStateDao dao, Packet packet, Map<String, Object> overrides) {
    int zoneIndex = packet.bodyLength() >= 4 ? (int) new PacketReader(packet.body()).u32() : -1;
    List<PvpMatchViews.SiegeResultRow> rows = PvpMatchViews.siegeBattleResults(dao, zoneIndex);
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(rows.size());
    for (PvpMatchViews.SiegeResultRow row : rows) {
      byte[] key = new PacketWriter().u32(row.zoneIndex()).u64(row.guildId()).toByteArray();
      byte[] val = new PacketWriter()
          .u32(row.score())
          .u8(row.winner() ? 1 : 0)
          .bytes(RoleListBuilder.wstr(row.state()))
          .toByteArray();
      entries.add(Map.entry(key, val));
    }
    overrides.put("Result", ContainerPayload.mapOf(entries));
  }

  private static void handleRefreshSiege(
      P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> overrides) {
    int zoneIndex = packet.bodyLength() >= 4 ? (int) new PacketReader(packet.body()).u32() : -1;
    boolean ok = false;
    if (characterId > 0) {
      try (Connection conn = dao.database().open()) {
        ok = PvpMatchStore.refreshSiegeState(conn, zoneIndex, characterId);
      } catch (SQLException failure) {
        throw new IllegalStateException("Failed to refresh guild siege state", failure);
      }
    }
    overrides.put("Result", ok ? 0 : 1);
  }

  private static void handleWatchRoomInfo(
      P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> overrides) {
    int requestedRoom = packet.bodyLength() >= 4 ? (int) new PacketReader(packet.body()).u32() : 0;
    PvpMatchViews.WatchRoomSnapshot snap =
        PvpMatchViews.watchRoomInfo(dao, characterId, requestedRoom);
    if (!snap.ok()) {
      overrides.put("Result", 1);
      overrides.put("RoomNumber", 0L);
      overrides.put("RedTeamActivePlayerId", "");
      overrides.put("BlueTeamActivePlayerId", "");
      overrides.put("RedTeamScore", 0L);
      overrides.put("BlueTeamScore", 0L);
      overrides.put("SectorTime", 0L);
      overrides.put("PvpNpcHpInfos", ContainerPayload.arrayOf(List.of(), 0));
      return;
    }
    overrides.put("Result", 0);
    overrides.put("RoomNumber", (long) snap.roomSerial());
    overrides.put("RedTeamActivePlayerId", snap.redActivePlayer());
    overrides.put("BlueTeamActivePlayerId", snap.blueActivePlayer());
    overrides.put("RedTeamScore", (long) snap.redScore());
    overrides.put("BlueTeamScore", (long) snap.blueScore());
    overrides.put("SectorTime", snap.sectorTime());
    overrides.put("PvpNpcHpInfos", ContainerPayload.arrayOf(List.of(), 0));
  }

  private static void handleEntrySelect(
      P12WaveStateDao dao, int characterId, String name, Packet packet,
      Map<String, Object> overrides) {
    int entryNumber = packet.bodyLength() >= 4 ? (int) new PacketReader(packet.body()).u32() : 0;
    PvpMatchStore.EntrySelectOutcome outcome = dao.runAtomic(true, conn -> {
      PvpMatchService.ensureSchema(conn);
      return PvpMatchStore.selectEntryOrder(conn, characterId, entryNumber);
    });
    String playerId = outcome.playerId().isEmpty() ? name : outcome.playerId();
    overrides.put("PlayerId", playerId);
    overrides.put("EntryNumber", (long) outcome.entryNumber());
    overrides.put("Team", outcome.team());
    overrides.put("Result", outcome.ok() ? 0 : 1);
  }

  private static long[] parseSiegeJoinArgs(byte[] body) {
    if (body == null || body.length < 8) {
      return new long[] {-1L, 0L, 0L};
    }
    PacketReader reader = new PacketReader(body);
    int zoneIndex = (int) reader.u32();
    if (body.length >= 16) {
      long guildId = reader.u64();
      long isWatch = reader.u32() != 0L ? 1L : 0L;
      return new long[] {zoneIndex, guildId, isWatch};
    }
    if (body.length >= 13) {
      long guildId = reader.u64();
      long isWatch = reader.u8() != 0 ? 1L : 0L;
      return new long[] {zoneIndex, guildId, isWatch};
    }
    long guildId = body.length >= 12 ? reader.u64() : reader.u32();
    return new long[] {zoneIndex, guildId, 0L};
  }

  private static void handleRoomList(P12WaveStateDao dao, Session session, byte[] body) {
    BodyCursor c = new BodyCursor(body);
    int page = (int) c.nextU32(0L);
    int pageSize = (int) c.nextU32(20L);
    boolean waitingOnly = c.nextBool(false);
    String battleType = c.nextWstr();
    List<PvpMatchViews.RoomListEntry> rooms =
        PvpMatchViews.listRooms(dao, page, pageSize, waitingOnly, battleType);
    Packet appending = PvpMatchViews.encodeRoomListAppending(rooms, page == 0);
    pushS2c(session, appending);
  }

  static void pushS2c(Session session, Packet packet) {
    if (packet == null) {
      return;
    }
    BiConsumer<Session, Packet> listener = PvpMatchService.pushListenerForTest();
    if (listener != null) {
      listener.accept(session, packet);
    }
    Channel ch = session == null ? null : session.channel();
    if (ch == null || !ch.isActive()) {
      return;
    }
    Runnable writeTask = () -> {
      if (!ch.isActive()) {
        return;
      }
      byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, packet.opcode(), packet.body());
      if (session.cryptEnabled()) {
        session.enc().encodeInPlace(frame, FrameCodec.CRYPT_OFFSET, frame.length - FrameCodec.CRYPT_OFFSET);
      }
      session.countTx(frame.length);
      session.countTxFrame();
      WriteBatchScope.write(ch, frame);
    };
    if (ch.eventLoop().inEventLoop()) {
      writeTask.run();
    } else {
      ch.eventLoop().execute(writeTask);
    }
  }

  private static boolean kickFromActiveRoom(P12WaveStateDao dao, int actorId, String targetName) {
    if (targetName == null || targetName.isEmpty()) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      PvpMatchService.ensureSchema(conn);
      int room = PvpMatchStore.findActiveRoom(conn, actorId);
      if (room <= 0) {
        return false;
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "DELETE FROM pvp_room_member WHERE room_serial=? AND player_name=? AND character_id<>? "
              + "AND EXISTS (SELECT 1 FROM pvp_room WHERE room_serial=? AND host_id=? AND state='WAITING')")) {
        ps.setInt(1, room);
        ps.setString(2, targetName);
        ps.setInt(3, actorId);
        ps.setInt(4, room);
        ps.setInt(5, actorId);
        return ps.executeUpdate() > 0;
      }
    });
  }

  private static void updateMemberReady(P12WaveStateDao dao, int characterId, boolean ready) {
    dao.runAtomic(true, conn -> {
      PvpMatchService.ensureSchema(conn);
      int room = PvpMatchStore.findActiveRoom(conn, characterId);
      if (room <= 0) {
        return null;
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE pvp_room_member SET is_ready=? WHERE room_serial=? AND character_id=?")) {
        ps.setInt(1, ready ? 1 : 0);
        ps.setInt(2, room);
        ps.setInt(3, characterId);
        ps.executeUpdate();
      }
      return null;
    });
  }

  private static void handleStartPvp(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    PvpMatchService.StartMatchResult result = PvpMatchService.startRoom(dao, characterId);
    if (!result.started()) {
      overrides.put("Result", 1);
      return;
    }
    overrides.put("StageHash", result.stageHash());
    overrides.put("TimeStamp", result.timeStamp());
    overrides.put("SpecialStageType", result.specialStageType());
    overrides.put("Result", 0);
  }

  private static void handleCountdownEnd(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    PvpMatchService.CountdownResult result = PvpMatchService.completeCountdown(dao, characterId);
    if (!result.accepted()) {
      overrides.put("Result", 1);
      overrides.put("zenith.suppressUnresolvedReply", true);
      return;
    }
    overrides.put("Result", 0);
    overrides.put("AllCountdownEnd", result.allCompleted());
    if (!result.allCompleted()) {
      overrides.put("zenith.suppressUnresolvedReply", true);
    }
  }

  private static void handleTeamRoundStart(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    PvpMatchService.RoundStartResult result = PvpMatchService.startTeamRound(dao, characterId);
    if (!result.accepted()) {
      overrides.put("Result", 1);
      overrides.put("zenith.suppressUnresolvedReply", true);
      return;
    }
    overrides.put("RedTeamPlayerId", result.redTeamPlayerId());
    overrides.put("BlueTeamPlayerId", result.blueTeamPlayerId());
    overrides.put("RedTeamPosition", result.redTeamPosition());
    overrides.put("BlueTeamPosition", result.blueTeamPosition());
    overrides.put("RedTeamDirection", result.redTeamDirection());
    overrides.put("BlueTeamDirection", result.blueTeamDirection());
    overrides.put("Result", 0);
  }

  private static boolean settleForfeit(P12WaveStateDao dao, int loserId) {
    return dao.runAtomic(true, conn -> {
      PvpMatchService.ensureSchema(conn);
      int room = PvpMatchStore.findActiveRoom(conn, loserId);
      if (room <= 0) {
        return false;
      }
      PvpMatchStore.RoomMeta meta = PvpMatchStore.loadRoomMeta(conn, room);
      if (meta == null || !"PLAYING".equals(meta.state())) {
        return false;
      }
      int winner = PvpMatchStore.findOpponentInRoom(conn, room, loserId);
      if (winner <= 0) {
        return false;
      }
      PvpMatchService.recordResult(
          conn, room, meta.ranked(), winner, loserId, false, System.currentTimeMillis());
      return true;
    });
  }

  private static List<PvpScoreBoardQueries.ScoreBoardEntry> loadScoreBoardReadOnly(
      P12WaveStateDao dao, int characterId) {
    try (Connection conn = dao.database().open()) {
      return PvpScoreBoardQueries.loadScoreBoard(conn, characterId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read PvP score board", failure);
    }
  }

  private static PvpScoreBoardQueries.MvpSnapshot loadMvpReadOnly(
      P12WaveStateDao dao, int characterId) {
    try (Connection conn = dao.database().open()) {
      return PvpScoreBoardQueries.loadMvpSnapshot(conn, characterId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read PvP MVP snapshot", failure);
    }
  }
  static String tryReadWideString(byte[] body, int offset) {
    if (body == null || offset < 0 || body.length < offset + 2) {
      return "";
    }
    Object[] parsed = RoleListBuilder.readWstr(body, offset);
    String value = parsed[0] instanceof String text ? text.trim() : "";
    return value.length() > 128 ? "" : value;
  }

  private static String decodeBattleTypeCode(int code) {
    return switch (code) {
      case 1 -> "1V1";
      case 2 -> "DEATHMATCH";
      case 3 -> "TEAM";
      case 4 -> "PARTY";
      default -> "";
    };
  }

  private static int encodeBattleTypeCode(String battleType) {
    if (battleType == null) {
      return 1;
    }
    return switch (battleType.toUpperCase(java.util.Locale.ROOT)) {
      case "DEATHMATCH", "FREE_FOR_ALL", "FFA" -> 2;
      case "TEAM", "3V3" -> 3;
      case "PARTY" -> 4;
      default -> 1;
    };
  }

  private static final class BodyCursor {
    private final byte[] bytes;
    private int pos;

    BodyCursor(byte[] body) {
      this.bytes = body == null ? new byte[0] : body;
    }

    int remaining() {
      return Math.max(0, bytes.length - pos);
    }

    String nextWstr() {
      if (remaining() < 2) {
        return "";
      }
      int count = (bytes[pos] & 0xFF) | ((bytes[pos + 1] & 0xFF) << 8);
      if (count == 0) {
        pos += 2;
        return "";
      }
      int totalBytes = 2 + count * 2;
      if (remaining() < totalBytes) {
        pos = bytes.length;
        throw new IllegalArgumentException("Truncated UTF-16LE wide string");
      }
      int dataOffset = pos + 2;
      int payloadBytes = count * 2;
      if (bytes[dataOffset + payloadBytes - 2] == 0
          && bytes[dataOffset + payloadBytes - 1] == 0) {
        payloadBytes -= 2;
      }
      pos += totalBytes;
      String decoded = TextSanitizer.decodeStrictUtf16Le(bytes, dataOffset, payloadBytes);
      String trimmed = trimAsciiSpaces(decoded);
      return TextSanitizer.truncateByCodePoints(
          trimmed,
          PvpMatchService.MAX_ROOM_TEXT_CODE_POINTS,
          PvpMatchService.MAX_ROOM_TEXT_UTF8_BYTES);
    }

    private static String trimAsciiSpaces(String value) {
      int start = 0;
      int end = value.length();
      while (start < end && value.charAt(start) == ' ') {
        start++;
      }
      while (end > start && value.charAt(end - 1) == ' ') {
        end--;
      }
      return start == 0 && end == value.length() ? value : value.substring(start, end);
    }

    long nextU32(long fallback) {
      if (remaining() < 4) {
        return fallback;
      }
      long value = (bytes[pos] & 0xFFL)
          | ((bytes[pos + 1] & 0xFFL) << 8)
          | ((bytes[pos + 2] & 0xFFL) << 16)
          | ((bytes[pos + 3] & 0xFFL) << 24);
      pos += 4;
      return value;
    }

    int nextU8(int fallback) {
      if (remaining() < 1) {
        return fallback;
      }
      return bytes[pos++] & 0xFF;
    }

    boolean nextBool(boolean fallback) {
      return remaining() >= 1 ? (bytes[pos++] != 0) : fallback;
    }
  }
}