// 【模块职责】将全部 57 个唯一 PvpSystem 上行 opcode 分派至 PvpMatchService SQLite 状态机。
// 【上游入口与下游输出】PvpMatchService.handlePacket 调用；绝不填充假排名或假对手。
// 【线程模型与不变量】所有状态修改走 P12WaveStateDao.runAtomic，只读查询在缺表时返回空态。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增 opcode 需同步 PvpMatchService.SUPPORTED_OPCODES。
package org.jfzr.pvp;

import java.sql.PreparedStatement;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.RoleListBuilder;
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
    if (handleMatchOps(dao, characterId, name, op, overrides)) {
      return;
    }
    if (handleTournamentOps(dao, characterId, name, op, packet, overrides)) {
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
      var summary = PvpMatchViews.summary(dao, characterId);
      long battlePoint = Math.max(0L, (long) summary.rating());
      overrides.put("ListCount", (long) summary.shown());
      overrides.put("PvpGradeNumber", (long) summary.grade());
      overrides.put("BattlePoint", battlePoint);
      overrides.put("BattlePointOnline", battlePoint);
      overrides.put("Result", 0);
      return true;
    }
    if (op == PvpMatchService.OP_READY || op == PvpMatchService.OP_SET_AWAITING) {
      updateMemberReady(dao, characterId, op == PvpMatchService.OP_READY);
      overrides.put("Result", 0);
      return true;
    }
    if (op == PvpMatchService.OP_START_PVP || op == PvpMatchService.OP_TEAM_ROUND_START
        || op == PvpMatchService.OP_COUNTDOWN_END) {
      boolean started = updateRoomPlaying(dao, characterId);
      overrides.put("Result", started ? 0 : 1);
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
    if (op == PvpMatchService.OP_MVP || op == PvpMatchService.OP_SCORE_BOARD
        || op == PvpMatchService.OP_REVIVE || op == PvpMatchService.OP_RETURN_ROOM) {
      overrides.put("Result", 0);
      return true;
    }
    return false;
  }

  private static boolean handleTournamentOps(
      P12WaveStateDao dao, int characterId, String name, int op, Packet packet,
      Map<String, Object> overrides) {
    int seasonId = PvpMatchService.DEFAULT_SEASON_ID;
    if (handleTournamentWriteOps(dao, characterId, name, op, seasonId, overrides)) {
      return true;
    }
    return handleTournamentQueryOps(dao, characterId, op, packet, seasonId, overrides);
  }

  private static boolean handleTournamentWriteOps(
      P12WaveStateDao dao, int characterId, String name, int op, int seasonId,
      Map<String, Object> overrides) {
    if (op == PvpMatchService.OP_APPLY_TOURN) {
      boolean ok = PvpMatchService.applyTournament(dao, characterId, name, seasonId);
      overrides.put("Result", ok ? 0 : 1);
      return true;
    }
    if (op == PvpMatchService.OP_CANCEL_APPLY_TOURN) {
      boolean ok = PvpMatchService.cancelApplyTournament(dao, characterId, seasonId);
      overrides.put("Result", ok ? 0 : 1);
      return true;
    }
    if (op == PvpMatchService.OP_JOIN_PRELIM) {
      boolean ok = PvpMatchService.joinTournamentPrelim(dao, characterId, name, seasonId);
      overrides.put("Result", ok ? 0 : 1);
      return true;
    }
    if (op == PvpMatchService.OP_CANCEL_PRELIM) {
      boolean ok = PvpMatchService.cancelTournamentPrelim(dao, characterId, seasonId);
      overrides.put("Result", ok ? 0 : 1);
      return true;
    }
    if (op == PvpMatchService.OP_TOURN_UPDATE_CANCEL) {
      boolean ok = PvpMatchService.cancelTournamentUpdate(dao, characterId, seasonId);
      overrides.put("Result", ok ? 0 : 1);
      return true;
    }
    if (op == PvpMatchService.OP_JOIN_FINALS_ROOM) {
      fillFinalsRoomJoin(
          PvpMatchService.joinTournamentFinalsRoom(dao, characterId, name, seasonId),
          name, overrides);
      return true;
    }
    if (op == PvpMatchService.OP_TOURN_PART_REWARD) {
      boolean claimed = PvpMatchService.claimTournamentParticipationReward(dao, characterId, seasonId);
      overrides.put("Result", claimed ? 0 : 1);
      return true;
    }
    return false;
  }

  private static boolean handleTournamentQueryOps(
      P12WaveStateDao dao, int characterId, int op, Packet packet, int seasonId,
      Map<String, Object> overrides) {
    if (op == PvpMatchService.OP_TOURN_PART_INFO) {
      PvpMatchViews.fillTournamentParticipation(dao, seasonId, characterId, overrides);
      return true;
    }
    if (op == PvpMatchService.OP_TOURN_RANK_INFO) {
      PvpMatchViews.fillTournamentRankingInfo(dao, seasonId, characterId, overrides);
      return true;
    }
    if (op == PvpMatchService.OP_TOURN_RANK_LIST) {
      int listType = packet != null && packet.bodyLength() >= 4
          ? (int) new PacketReader(packet.body()).u32() : 0;
      PvpMatchViews.fillTournamentRankingList(dao, seasonId, listType, overrides);
      return true;
    }
    if (op == PvpMatchService.OP_TOURN_FINALS_INFO) {
      PvpMatchViews.fillTournamentFinalsInfo(dao, seasonId, overrides);
      return true;
    }
    if (op == PvpMatchService.OP_TOURN_MATCH_LIST) {
      PvpMatchViews.fillTournamentMatchList(dao, seasonId, overrides);
      return true;
    }
    if (op == PvpMatchService.OP_TOURN_FINALS_ROOM) {
      PvpMatchViews.fillTournamentFinalsRoomInfo(dao, seasonId, characterId, overrides);
      return true;
    }
    if (op == PvpMatchService.OP_TOURN_FINAL_IDS) {
      PvpMatchViews.fillTournamentFinalPlayerIds(dao, seasonId, overrides);
      return true;
    }
    if (op == PvpMatchService.OP_TOURN_WINNER) {
      PvpMatchViews.fillTournamentWinner(dao, seasonId, overrides);
      return true;
    }
    return false;
  }

  private static void fillFinalsRoomJoin(
      PvpMatchService.FinalsRoomJoinResult join, String name, Map<String, Object> overrides) {
    if (!join.admitted() || join.room() == null) {
      overrides.put("Result", 1);
      overrides.put("RoomSerial", 0);
      overrides.put("RoomNumber", 0L);
      overrides.put("IsCreate", false);
      return;
    }
    PvpMatchStore.RoomSnapshot room = join.room();
    overrides.put("Result", 0);
    overrides.put("RoomSerial", room.roomSerial());
    overrides.put("RoomNumber", (long) room.roomSerial());
    overrides.put("RoomName", room.roomName());
    overrides.put("IsSecret", false);
    overrides.put("IsPlaying", room.playing());
    overrides.put("RequestEntry", false);
    overrides.put("RedTeamScore", (long) room.redScore());
    overrides.put("BlueTeamScore", (long) room.blueScore());
    overrides.put("BattleType", room.battleType());
    overrides.put("FightEndScore", (long) room.fightEndScore());
    overrides.put("RoomMaxPlayerCount", (long) room.maxPlayers());
    overrides.put("RoomMaxTeamPlayerCount", (long) Math.max(1, room.maxPlayers() / 2));
    overrides.put("JoinPlayerCount", (long) room.members().size());
    overrides.put("TotalPlayerCount", (long) room.members().size());
    overrides.put("IsRankGame", room.ranked());
    overrides.put("RankLimitLow", 0L);
    overrides.put("RankLimitHigh", 0L);
    overrides.put("MapId", room.mapId());
    overrides.put("RealMapId", room.mapId());
    overrides.put("PlayerList", PvpMatchViews.encodeRoomMembers(room.members()));
    overrides.put("PlayerId", name == null ? "" : name);
    overrides.put("WinCount", (long) Math.max(join.redWins(), join.blueWins()));
    overrides.put("Type", 0);
    overrides.put("StaticEntryList", ContainerPayload.mapOf(List.of()));
    overrides.put("TimeAttackSeconds", 0L);
    overrides.put("RedTeamTournamentWinCount", (long) join.redWins());
    overrides.put("BlueTeamTournamentWinCount", (long) join.blueWins());
    overrides.put("GuildSiegeZoneIndex", 0L);
    overrides.put("GuildSiegePvpType", 0);
    overrides.put("IsCreate", join.created());
  }

  private static void handleChannelAndSiegeOps(
      P12WaveStateDao dao, int characterId, String name, int op, Packet packet,
      Map<String, Object> overrides) {
    if (op == PvpMatchService.OP_JOIN_SIEGE_ENTRY || op == PvpMatchService.OP_JOIN_SIEGE) {
      upsertSiegeEntry(dao, 0, 0, characterId, name, "JOINED");
      overrides.put("Result", 0);
      return;
    }
    if (op == PvpMatchService.OP_LEAVE_SIEGE_ENTRY || op == PvpMatchService.OP_KICK_SIEGE_ENTRY) {
      upsertSiegeEntry(dao, 0, 0, characterId, name, "LEFT");
      overrides.put("Result", 0);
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

  private static boolean updateRoomPlaying(P12WaveStateDao dao, int characterId) {
    return dao.runAtomic(true, conn -> {
      PvpMatchService.ensureSchema(conn);
      int room = PvpMatchStore.findActiveRoom(conn, characterId);
      if (room <= 0) {
        return false;
      }
      PvpMatchStore.RoomMeta meta = PvpMatchStore.loadRoomMeta(conn, room);
      if (meta == null || !"WAITING".equals(meta.state()) || meta.hostId() != characterId) {
        return false;
      }
      if (!PvpMatchStore.canStartRoom(conn, room, characterId)) {
        return false;
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE pvp_room SET is_playing=1, state='PLAYING', updated_at=? "
              + "WHERE room_serial=? AND state='WAITING'")) {
        ps.setLong(1, System.currentTimeMillis());
        ps.setInt(2, room);
        return ps.executeUpdate() > 0;
      }
    });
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

  static String tryReadWideString(byte[] body, int offset) {
    if (body == null || offset < 0 || body.length < offset + 2) {
      return "";
    }
    Object[] parsed = RoleListBuilder.readWstr(body, offset);
    String value = parsed[0] instanceof String text ? text.trim() : "";
    return value.length() > 128 ? "" : value;
  }
}