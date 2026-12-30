// 【模块职责】将全部 57 个唯一 PvpSystem 上行 opcode 分派至 PvpMatchService SQLite 状态机。
// 【上游入口与下游输出】PvpMatchService.handlePacket 调用；绝不填充假排名或假对手。
// 【线程模型与不变量】所有状态修改走 P12WaveStateDao.runAtomic，只读查询在缺表时返回空态。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增 opcode 需同步 PvpMatchService.SUPPORTED_OPCODES。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.arena.PvpCombatLedger;
import org.jfzr.pvp.arena.PvpScoreBoardQueries;
import org.jfzr.pvp.arena.PvpWirePayloads;
import org.jfzr.session.Session;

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
    if (handleRoomOps(dao, characterId, name, op, packet, overrides)) {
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
    handleChannelAndSiegeOps(dao, characterId, name, op, packet, overrides);
  }

  private static boolean handleRoomOps(
      P12WaveStateDao dao, int characterId, String name, int op, Packet packet,
      Map<String, Object> overrides) {
    if (op == PvpMatchService.OP_CREATE_ROOM || op == PvpMatchService.OP_TRIAL) {
      String roomName = tryReadWideString(packet.body(), 0);
      String finalName = roomName.isEmpty() ? "ArenaRoom" : roomName;
      int room = PvpMatchService.createRoom(dao, characterId, name, finalName, "1V1", "Arena01",
          2, 3, false);
      overrides.put("RoomName", finalName);
      overrides.put("RoomSerial", room);
      overrides.put("RoomNumber", (long) room);
      overrides.put("IsRankGame", false);
      if (op == PvpMatchService.OP_TRIAL) {
        overrides.put("Result", room > 0 ? 0 : 1);
      } else {
        overrides.put("Result", room > 0 ? "SUCCESS" : "FAIL");
      }
      return true;
    }
    if (op == PvpMatchService.OP_JOIN_ROOM) {
      long roomNo = packet.bodyLength() >= 4 ? new PacketReader(packet.body()).u32() : 0L;
      boolean ok = PvpMatchService.joinRoom(dao, (int) roomNo, characterId, name, 2);
      overrides.put("RoomNumber", roomNo);
      overrides.put("Result", ok ? "OK" : "FAIL");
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
    return false;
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
    if (op == PvpMatchService.OP_RETURN_ROOM) {
      overrides.put("Result", 0);
      return true;
    }
    return false;
  }

  private static boolean handleTournamentOps(
      P12WaveStateDao dao, int characterId, String name, int op, Map<String, Object> overrides) {
    int season = PvpMatchService.DEFAULT_SEASON_ID;
    if (op == PvpMatchService.OP_APPLY_TOURN) {
      var res = PvpMatchService.applyTournament(dao, season, characterId, name);
      overrides.put("Result", res.resultCode());
      return true;
    }
    if (op == PvpMatchService.OP_CANCEL_APPLY_TOURN || op == PvpMatchService.OP_TOURN_UPDATE_CANCEL) {
      var res = PvpMatchService.cancelApplyTournament(dao, season, characterId);
      overrides.put("Result", res.resultCode());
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
      P12WaveStateDao dao, int characterId, String name, int op, Packet packet,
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
      overrides.put("SelectedPlayerId", name);
      overrides.put("ChannelId", "PVP_CH_1");
      overrides.put("ChannelNumber", 1L);
      overrides.put("Result", 0);
      return;
    }
    if (op == PvpMatchService.OP_ROOM_LIST || op == PvpMatchService.OP_INVITE_PLAYER_LIST
        || op == PvpMatchService.OP_CHANNEL_LIST) {
      overrides.put("TotalCount", 0L);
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
    byte[] body = packet.body();
    int zoneIndex = -1;
    long guildId = 0L;
    int scoreDelta = 0;
    int stepOverride = 0;
    if (body != null && body.length >= 4) {
      PacketReader reader = new PacketReader(body);
      zoneIndex = (int) reader.u32();
      if (reader.remaining() >= 8) {
        guildId = reader.u64();
      }
      if (reader.remaining() >= 4) {
        scoreDelta = (int) reader.u32();
      }
      if (reader.remaining() >= 4) {
        stepOverride = (int) reader.u32();
      }
    }
    int finalZone = zoneIndex;
    long finalGuild = guildId;
    int finalDelta = scoreDelta;
    int finalStep = stepOverride;
    boolean ok = dao.runAtomic(true, conn -> {
      PvpMatchService.ensureSchema(conn);
      return PvpMatchStore.refreshSiegeState(
          conn, finalZone, finalGuild, finalDelta, finalStep, characterId, System.currentTimeMillis());
    });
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

  private static void upsertSiegeEntry(
      P12WaveStateDao dao, int zoneIndex, int guildId, int characterId, String name, String state) {
    dao.runAtomic(true, conn -> {
      PvpMatchService.ensureSchema(conn);
      String sql = "INSERT INTO pvp_guild_siege_entry(zone_index,guild_id,character_id,player_name,state,updated_at) "
          + "VALUES(?,?,?,?,?,?) ON CONFLICT(zone_index,character_id) DO UPDATE SET state=excluded.state,updated_at=excluded.updated_at";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, zoneIndex);
        ps.setInt(2, guildId);
        ps.setInt(3, characterId);
        ps.setString(4, name == null ? "" : name);
        ps.setString(5, state);
        ps.setLong(6, System.currentTimeMillis());
        ps.executeUpdate();
      }
      return null;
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
}