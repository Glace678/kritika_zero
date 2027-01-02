/* 【模块职责】端到端验证 PVP 房间全生命周期 12 条路由持久化、完整 S2C 载荷、0x6050 主动推送与老库迁移。
 * 【上游入口与下游输出】经 P12WaveRouter 与 PvpMatchService 生产入口写入隔离 SQLite，验证离线回调与 Netty 通道推送。
 * 【线程模型与不变量】每组测试使用独立临时库；所有权限守卫、密码校验、封槽、换队、移交房主与赛后回房均原子落库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 PvpPacketHandler/PvpMatchStore/PvpMatchViews 后运行本回归与全部既有 PVP 回归。
 */
package org.jfzr.pvp;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class PvpRoomLifecycleRegression {
  private static final byte[] EMPTY = new byte[0];

  private PvpRoomLifecycleRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("pvp-room-lifecycle-");
    try {
      testFullMultiPlayerLifecycleAndPush(dir);
      testTrialRoomAndLegacyMigration(dir);
      testReturnRoomRankedAndSiegeBlocked(dir);
      testReturnRoomBusyMemberPruneAndResidueCleanup(dir);
      testReturnRoomBlockedWhileQueued(dir);
      testHostSwitchToSpectatorTransfersHostAndAllowsStart(dir);
      testSoloHostSwitchToSpectatorRejectedAndLeaveSettles(dir);
      testDirtySpectatorHostLeaveCleanupAndTransfer(dir);
      System.out.println("PASS: PvpRoomLifecycleRegression (all 12 routes, push, guards, return-room, migration)");
    } finally {
      Files.deleteIfExists(dir);
    }
  }

  private static void testFullMultiPlayerLifecycleAndPush(Path dir) throws Exception {
    Path dbFile = dir.resolve("lifecycle.db");
    Database db = new Database(dbFile.toString());
    EmbeddedChannel nettyCh = new EmbeddedChannel();
    try {
      Session host = makeSession(8101, "HostAlpha", null);
      Session guest = makeSession(8102, "GuestBeta", null);
      Session third = makeSession(8103, "ThirdGamma", null);
      Session watcher = makeSession(8104, "WatchDelta", null);
      Session lobbyOnline = makeSession(8105, "LobbyOnline", nettyCh);

      // 1. Create password-protected 4-player TEAM room (even if ranked flag=1, forced unranked).
      byte[] createBody = new PacketWriter()
          .bytes(RoleListBuilder.wstr("SecretClanArena"))
          .bytes(RoleListBuilder.wstr("pass123"))
          .u8(1)
          .bytes(RoleListBuilder.wstr("TEAM"))
          .bytes(RoleListBuilder.wstr("ArenaMap02"))
          .u32(5)
          .u32(4)
          .u8(1)
          .toByteArray();
      Map<String, Object> created = sendRouted(db, host, PvpMatchService.OP_CREATE_ROOM, createBody);
      check("SUCCESS".equals(created.get("Result")), "create room succeeded: " + created);
      int roomSerial = ((Number) created.get("RoomSerial")).intValue();
      check(roomSerial > 0, "roomSerial > 0");
      check("SecretClanArena".equals(created.get("RoomName")), "RoomName persisted");
      check(Boolean.TRUE.equals(created.get("IsSecret")), "IsSecret=true");
      check(Boolean.FALSE.equals(created.get("IsRankGame")), "custom room forced unranked");
      check("TEAM".equals(created.get("BattleType")), "BattleType=TEAM");
      check("ArenaMap02".equals(created.get("MapId")), "MapId=ArenaMap02");
      check(((Number) created.get("FightEndScore")).longValue() == 5L, "FightEndScore=5");
      check(((Number) created.get("RoomMaxPlayerCount")).longValue() == 4L, "maxPlayers=4");
      check(((Number) created.get("JoinPlayerCount")).longValue() == 1L, "JoinPlayerCount=1");
      List<?> createPlayers = (List<?>) created.get("PlayerList");
      check(createPlayers != null && createPlayers.size() == 1, "CreateRoomResult PlayerList has host");

      // 2. Wrong password rejected.
      byte[] badPassJoin = new PacketWriter()
          .u32(roomSerial)
          .bytes(RoleListBuilder.wstr("wrong"))
          .u8(0)
          .toByteArray();
      Map<String, Object> badJoin = sendRouted(db, guest, PvpMatchService.OP_JOIN_ROOM, badPassJoin);
      check("INVALID_PASSWORD".equals(badJoin.get("Result")), "wrong password rejected: " + badJoin);

      // 3. Offline OP_ROOM_LIST (channel == null) captures 0x6050 push via callback, no NPE.
      List<Packet> offlinePushes = new ArrayList<>();
      PvpMatchService.setPushListenerForTest((s, pkt) -> offlinePushes.add(pkt));
      try {
        Map<String, Object> listReply = sendRouted(db, guest, PvpMatchService.OP_ROOM_LIST,
            new PacketWriter().u32(0).u32(10).u8(1).bytes(RoleListBuilder.wstr("TEAM")).toByteArray());
        check(listReply.isEmpty(), "RoomListResult 0x9A9E is EMPTY");
      } finally {
        PvpMatchService.setPushListenerForTest(null);
      }
      check(offlinePushes.size() == 1 && offlinePushes.getFirst().opcode() == PvpMatchService.OP_S2C_ROOM_LIST_APPENDING,
          "offline push captured RoomListAppending 0x6050");
      Map<String, Object> decodedPush = PvpMatchService.decodeS2cPush(
          PvpMatchService.OP_S2C_ROOM_LIST_APPENDING, offlinePushes.getFirst().body());
      check(Boolean.TRUE.equals(decodedPush.get("IsFirstPacket")), "IsFirstPacket=true");
      @SuppressWarnings("unchecked")
      List<Map<String, Object>> listedRooms = (List<Map<String, Object>>) decodedPush.get("RoomList");
      check(listedRooms.size() == 1 && "SecretClanArena".equals(listedRooms.getFirst().get("RoomName")),
          "RoomListAppending contains SecretClanArena: " + listedRooms);

      // 4. Online Netty EmbeddedChannel receives 0x6050 frame directly before 0x9A9E returns.
      sendRouted(db, lobbyOnline, PvpMatchService.OP_ROOM_LIST, EMPTY);
      ByteBuf outbound = nettyCh.readOutbound();
      check(outbound != null, "Netty channel received RoomListAppending frame");
      byte[] rawFrame = new byte[outbound.readableBytes()];
      outbound.readBytes(rawFrame);
      outbound.release();
      check(FrameCodec.peekOpcode(rawFrame) == PvpMatchService.OP_S2C_ROOM_LIST_APPENDING,
          "Netty outbound opcode is 0x6050");

      // 5. Correct password join returns full RoomName and 2-player PlayerList.
      byte[] okJoinBody = new PacketWriter()
          .u32(roomSerial)
          .bytes(RoleListBuilder.wstr("pass123"))
          .u8(0)
          .toByteArray();
      Map<String, Object> joined = sendRouted(db, guest, PvpMatchService.OP_JOIN_ROOM, okJoinBody);
      check("OK".equals(joined.get("Result")), "correct password join OK: " + joined);
      check("SecretClanArena".equals(joined.get("RoomName")), "JoinRoomResult RoomName populated");
      check(((Number) joined.get("JoinPlayerCount")).longValue() == 2L, "JoinPlayerCount=2");
      check(((Number) joined.get("TotalPlayerCount")).longValue() == 4L, "TotalPlayerCount=4");
      check(Boolean.FALSE.equals(joined.get("IsWatchPlayingRoom")), "IsWatchPlayingRoom=false");
      List<?> joinPlayers = (List<?>) joined.get("PlayerList");
      check(joinPlayers != null && joinPlayers.size() == 2, "JoinRoomResult PlayerList has 2 members");

      // 6. Channel list & Invite player list (no fake players, only real online non-busy sessions).
      Map<String, Object> chList = sendRouted(db, host, PvpMatchService.OP_CHANNEL_LIST, EMPTY);
      @SuppressWarnings("unchecked")
      List<Map<String, Object>> channels = (List<Map<String, Object>>) chList.get("Channels");
      check(channels.size() == 1 && ((Number) channels.getFirst().get("ActiveRooms")).longValue() == 1L
          && ((Number) channels.getFirst().get("ActivePlayers")).longValue() == 2L,
          "ChannelListResult reflects real DB counts: " + channels);

      PvpMatchService.setOnlineSessionSupplier(List::of);
      Map<String, Object> emptyInvList = sendRouted(db, host, PvpMatchService.OP_INVITE_PLAYER_LIST, EMPTY);
      check(((Number) emptyInvList.get("TotalCount")).longValue() == 0L, "no fake invite players when offline");

      PvpMatchService.setOnlineSessionSupplier(() -> List.of(host, guest, lobbyOnline));
      try {
        Map<String, Object> invList = sendRouted(db, host, PvpMatchService.OP_INVITE_PLAYER_LIST, EMPTY);
        check(((Number) invList.get("TotalCount")).longValue() == 1L, "only LobbyOnline invitable: " + invList);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> invPlayers = (List<Map<String, Object>>) invList.get("PlayerList");
        check("LobbyOnline".equals(invPlayers.getFirst().get("PlayerName")), "LobbyOnline in invite list");

        // Invite LobbyOnline -> persists in pvp_room_invite + pushes 0x4066 to Netty channel.
        Map<String, Object> invRes = sendRouted(db, host, PvpMatchService.OP_INVITE_PLAYER,
            RoleListBuilder.wstr("LobbyOnline"));
        check("HostAlpha".equals(invRes.get("InviterId")) && "SecretClanArena".equals(invRes.get("Title")),
            "InvitePlayer reply populated: " + invRes);
        check(queryInt(db, "SELECT COUNT(*) FROM pvp_room_invite WHERE room_serial=? AND target_name='LobbyOnline'",
            roomSerial) == 1, "invite persisted in pvp_room_invite");
        ByteBuf inviteBuf = nettyCh.readOutbound();
        check(inviteBuf != null, "LobbyOnline received InvitePlayer 0x4066 push");
        byte[] invFrame = new byte[inviteBuf.readableBytes()];
        inviteBuf.readBytes(invFrame);
        inviteBuf.release();
        check(FrameCodec.peekOpcode(invFrame) == PvpMatchService.OP_S2C_INVITE_PLAYER, "push opcode 0x4066");
      } finally {
        PvpMatchService.setOnlineSessionSupplier(List::of);
      }

      // 7. Change room info: non-host rejected, host succeeds.
      byte[] changeInfoBody = new PacketWriter()
          .u32(4) // PARTY
          .bytes(RoleListBuilder.wstr("ArenaMap09"))
          .u32(7)
          .bytes(RoleListBuilder.wstr("RenamedArena"))
          .toByteArray();
      Map<String, Object> nonHostChange = sendRouted(db, guest, PvpMatchService.OP_CHANGE_ROOM_INFO, changeInfoBody);
      check(((Number) nonHostChange.get("Result")).intValue() == 1, "non-host ChangeRoomInfo rejected");
      Map<String, Object> hostChange = sendRouted(db, host, PvpMatchService.OP_CHANGE_ROOM_INFO, changeInfoBody);
      check(((Number) hostChange.get("Result")).intValue() == 0
          && "RenamedArena".equals(hostChange.get("RoomName"))
          && "ArenaMap09".equals(hostChange.get("MapId"))
          && ((Number) hostChange.get("FightEndScore")).longValue() == 7L,
          "host ChangeRoomInfo persisted: " + hostChange);

      // 8. Slot close: close slots 2 and 3 -> third player gets ROOM_FULL; reopen slot 2 -> third joins!
      sendRouted(db, host, PvpMatchService.OP_SLOT_CLOSE, new PacketWriter().u32(2).u8(1).toByteArray());
      sendRouted(db, host, PvpMatchService.OP_SLOT_CLOSE, new PacketWriter().u32(3).u8(1).toByteArray());
      check(queryInt(db, "SELECT closed_slots_mask FROM pvp_room WHERE room_serial=?", roomSerial) == 0b1100,
          "slots 2 and 3 closed in DB");
      Map<String, Object> fullJoin = sendRouted(db, third, PvpMatchService.OP_JOIN_ROOM, okJoinBody);
      check("ROOM_FULL".equals(fullJoin.get("Result")), "closed slots cause ROOM_FULL: " + fullJoin);

      // Guest cannot move into closed slot 2.
      Map<String, Object> closedMove = sendRouted(db, guest, PvpMatchService.OP_CHANGE_LIST_TYPE,
          new PacketWriter().u32(0).u32(1).u32(2).toByteArray());
      check(((Number) closedMove.get("Result")).intValue() == 1, "cannot move into closed slot");

      // Reopen slot 2 -> guest switches to spectator then back to slot 2 on team 2.
      sendRouted(db, host, PvpMatchService.OP_SLOT_CLOSE, new PacketWriter().u32(2).u8(0).toByteArray());
      Map<String, Object> toSpec = sendRouted(db, guest, PvpMatchService.OP_CHANGE_LIST_TYPE,
          new PacketWriter().u32(1).u32(0).toByteArray());
      check(((Number) toSpec.get("Result")).intValue() == 0 && ((Number) toSpec.get("Type")).intValue() == 1,
          "guest switched to spectator: " + toSpec);
      Map<String, Object> backToTeam = sendRouted(db, guest, PvpMatchService.OP_CHANGE_LIST_TYPE,
          new PacketWriter().u32(0).u32(2).u32(2).toByteArray());
      check(((Number) backToTeam.get("Result")).intValue() == 0
          && ((Number) backToTeam.get("Team")).intValue() == 2
          && ((Number) backToTeam.get("Index")).longValue() == 2L,
          "guest moved to team 2 slot 2: " + backToTeam);

      // 9. Transfer host to GuestBeta -> DB host_id updated; old host cannot edit room, new host can.
      sendRouted(db, guest, PvpMatchService.OP_CHANGE_LEADER, RoleListBuilder.wstr("HostAlpha")); // non-host no-op
      check(queryInt(db, "SELECT host_id FROM pvp_room WHERE room_serial=?", roomSerial) == 8101,
          "non-host cannot transfer leader");
      sendRouted(db, host, PvpMatchService.OP_CHANGE_LEADER, RoleListBuilder.wstr("GuestBeta"));
      check(queryInt(db, "SELECT host_id FROM pvp_room WHERE room_serial=?", roomSerial) == 8102,
          "host transferred to GuestBeta");

      // 10. Ready -> Start match -> Watcher joins PLAYING room as spectator -> Forfeit settles match.
      sendRouted(db, host, PvpMatchService.OP_READY, EMPTY);
      Map<String, Object> start1 = sendRouted(db, guest, PvpMatchService.OP_START_PVP, EMPTY);
      check(((Number) start1.get("Result")).intValue() == 0, "new host started match 1");

      byte[] watchJoinBody = new PacketWriter()
          .u32(roomSerial)
          .bytes(RoleListBuilder.wstr("pass123"))
          .u8(1)
          .toByteArray();
      Map<String, Object> watched = sendRouted(db, watcher, PvpMatchService.OP_JOIN_ROOM, watchJoinBody);
      check("OK".equals(watched.get("Result")) && Boolean.TRUE.equals(watched.get("IsWatchPlayingRoom")),
          "spectator joined PLAYING room: " + watched);

      sendRouted(db, host, PvpMatchService.OP_GIVE_UP, EMPTY);
      check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", roomSerial)),
          "room SETTLED after forfeit");

      // 11. RequestReturnRoom resets SETTLED -> WAITING, clears ready/scores, and allows match 2!
      sendRouted(db, guest, PvpMatchService.OP_RETURN_ROOM, EMPTY);
      check("WAITING".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", roomSerial)),
          "room reset to WAITING after RequestReturnRoom");
      check(queryInt(db, "SELECT is_playing FROM pvp_room WHERE room_serial=?", roomSerial) == 0,
          "is_playing reset to 0");
      check(queryInt(db, "SELECT SUM(is_ready) FROM pvp_room_member WHERE room_serial=?", roomSerial) == 0,
          "all member is_ready reset to 0");

      // Start match 2 fails before ready, succeeds after ready!
      Map<String, Object> earlyStart2 = sendRouted(db, guest, PvpMatchService.OP_START_PVP, EMPTY);
      check(((Number) earlyStart2.get("Result")).intValue() == 1, "match 2 blocked until ready");
      sendRouted(db, host, PvpMatchService.OP_READY, EMPTY);
      Map<String, Object> start2 = sendRouted(db, guest, PvpMatchService.OP_START_PVP, EMPTY);
      check(((Number) start2.get("Result")).intValue() == 0, "match 2 started after RequestReturnRoom");
      check("PLAYING".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", roomSerial)),
          "room is PLAYING in match 2");
    } finally {
      nettyCh.finishAndReleaseAll();
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbFile);
    }
  }

  private static void testTrialRoomAndLegacyMigration(Path dir) throws Exception {
    Path dbFile = dir.resolve("legacy_migration.db");
    Database db = new Database(dbFile.toString());
    try {
      // Seed legacy schema without new columns.
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE pvp_room ("
            + "room_serial INTEGER PRIMARY KEY AUTOINCREMENT, room_name TEXT NOT NULL, "
            + "host_id INTEGER NOT NULL, mode TEXT NOT NULL, battle_type TEXT NOT NULL, "
            + "map_id TEXT NOT NULL, max_players INTEGER NOT NULL, fight_end_score INTEGER NOT NULL, "
            + "is_ranked INTEGER NOT NULL, is_playing INTEGER NOT NULL, "
            + "red_score INTEGER NOT NULL DEFAULT 0, blue_score INTEGER NOT NULL DEFAULT 0, "
            + "state TEXT NOT NULL, updated_at INTEGER NOT NULL)");
        st.execute("CREATE TABLE pvp_room_member ("
            + "room_serial INTEGER NOT NULL, character_id INTEGER NOT NULL, "
            + "player_name TEXT NOT NULL, team INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
            + "is_ready INTEGER NOT NULL DEFAULT 0, score INTEGER NOT NULL DEFAULT 0, "
            + "kills INTEGER NOT NULL DEFAULT 0, deaths INTEGER NOT NULL DEFAULT 0, "
            + "PRIMARY KEY (room_serial, character_id))");
        PvpMatchService.ensureSchema(conn);
        PvpMatchService.ensureSchema(conn); // idempotent second call
      }

      Session trialPlayer = makeSession(8201, "TrialHero", null);
      byte[] trialBody = new PacketWriter()
          .bytes(RoleListBuilder.wstr("TrialDojo"))
          .bytes(RoleListBuilder.wstr(""))
          .u8(0)
          .bytes(RoleListBuilder.wstr("TRIAL"))
          .bytes(RoleListBuilder.wstr("DojoMap"))
          .u32(1)
          .u32(2)
          .toByteArray();
      Map<String, Object> trialRes = sendRouted(db, trialPlayer, PvpMatchService.OP_TRIAL, trialBody);
      check(((Number) trialRes.get("Result")).intValue() == 0, "OP_TRIAL succeeded: " + trialRes);
      check("TrialDojo".equals(trialRes.get("RoomName")), "TrialDojo name persisted");
      check("DojoMap".equals(trialRes.get("MapId")), "DojoMap persisted");
      List<?> players = (List<?>) trialRes.get("PlayerList");
      check(players != null && players.size() == 1, "TrialResult PlayerList non-empty");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbFile);
    }
  }

  private static void testReturnRoomRankedAndSiegeBlocked(Path dir) throws Exception {
    Path dbFile = dir.resolve("return_ranked_siege_guard.db");
    Database db = new Database(dbFile.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session p1 = makeSession(8301, "RankAlpha", null);
      Session p2 = makeSession(8302, "RankBeta", null);

      // 用例 A：排位房结算后禁止通过 OP_RETURN_ROOM 复活
      var q1 = PvpMatchService.enqueue(dao, 8301, "RankAlpha", "RANKED_1V1");
      check(!q1.matched(), "p1 queued for ranked");
      var q2 = PvpMatchService.enqueue(dao, 8302, "RankBeta", "RANKED_1V1");
      check(q2.matched() && q2.roomSerial() > 0, "p1 and p2 matched into ranked room");
      int rankedRoom = q2.roomSerial();
      var settled = PvpMatchService.settleMatch(dao, rankedRoom, 8301, 8302, false);
      check(settled.matchId() > 0L, "ranked match settled");
      int p1RatingBefore = queryInt(db, "SELECT rating FROM pvp_player_rating WHERE character_id=?", 8301);
      int p2RatingBefore = queryInt(db, "SELECT rating FROM pvp_player_rating WHERE character_id=?", 8302);
      int historyBefore = queryInt(db, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=?", rankedRoom);

      Map<String, Object> ret1 = sendDirect(dao, p1, PvpMatchService.OP_RETURN_ROOM, EMPTY);
      Map<String, Object> ret2 = sendDirect(dao, p2, PvpMatchService.OP_RETURN_ROOM, EMPTY);
      check(((Number) ret1.get("Result")).intValue() == 1, "ranked winner OP_RETURN_ROOM rejected");
      check(((Number) ret2.get("Result")).intValue() == 1, "ranked loser OP_RETURN_ROOM rejected");
      check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", rankedRoom)),
          "ranked room remains SETTLED");
      check(queryInt(db, "SELECT rating FROM pvp_player_rating WHERE character_id=?", 8301) == p1RatingBefore
          && queryInt(db, "SELECT rating FROM pvp_player_rating WHERE character_id=?", 8302) == p2RatingBefore,
          "ranked ratings unchanged");
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=?", rankedRoom) == historyBefore,
          "ranked match history unchanged");

      // 纵深防重：即使强行改回 PLAYING，recordResult 仍依据已有历史拒绝重复入账
      try (Connection conn = db.open()) {
        try (PreparedStatement ps = conn.prepareStatement(
            "UPDATE pvp_room SET state='PLAYING', is_playing=1 WHERE room_serial=?")) {
          ps.setInt(1, rankedRoom);
          ps.executeUpdate();
        }
        var dup = PvpMatchService.recordResult(
            conn, rankedRoom, true, 8301, 8302, false, System.currentTimeMillis());
        check(dup.matchId() == 0L, "recordResult rejects duplicate ranked settlement");
      }
      check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", rankedRoom)),
          "duplicate ranked room re-settled");
      check(queryInt(db, "SELECT rating FROM pvp_player_rating WHERE character_id=?", 8301) == p1RatingBefore,
          "duplicate ranked settlement leaves rating unchanged");
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=?", rankedRoom) == historyBefore,
          "duplicate ranked settlement leaves history unchanged");

      // 公会攻城房结算后同样禁止 OP_RETURN_ROOM 复活
      Session siegePlayer = makeSession(8303, "SiegeHero", null);
      int siegeRoom;
      try (Connection conn = db.open()) {
        long now = System.currentTimeMillis();
        siegeRoom = PvpMatchStore.insertRoom(conn, "GuildSiege-1", 8303, "GUILD_SIEGE", "GUILD_SIEGE",
            "Arena01", 2, 3, false, false, now);
        PvpMatchStore.upsertRoomMember(conn, siegeRoom, 8303, "SiegeHero", 1, 0, false, 0, now);
        PvpMatchStore.markRoomSettled(conn, siegeRoom, now);
      }
      Map<String, Object> siegeRet = sendDirect(dao, siegePlayer, PvpMatchService.OP_RETURN_ROOM, EMPTY);
      check(((Number) siegeRet.get("Result")).intValue() == 1, "GUILD_SIEGE OP_RETURN_ROOM rejected");
      check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", siegeRoom)),
          "GUILD_SIEGE room remains SETTLED");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbFile);
    }
  }

  private static void testReturnRoomBusyMemberPruneAndResidueCleanup(Path dir) throws Exception {
    Path dbFile = dir.resolve("return_prune_residue.db");
    Database db = new Database(dbFile.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session host = makeSession(8401, "CustomHost", null);
      Session opp = makeSession(8402, "CustomOpp", null);

      Map<String, Object> c1 = sendRouted(db, host, PvpMatchService.OP_CREATE_ROOM, EMPTY);
      int r1 = ((Number) c1.get("RoomSerial")).intValue();
      sendRouted(db, opp, PvpMatchService.OP_JOIN_ROOM, new PacketWriter().u32(r1).toByteArray());
      sendRouted(db, opp, PvpMatchService.OP_READY, EMPTY);
      sendRouted(db, host, PvpMatchService.OP_START_PVP, EMPTY);
      sendRouted(db, opp, PvpMatchService.OP_GIVE_UP, EMPTY);
      check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", r1)),
          "R1 settled");

      // 写入三张残局状态表模拟上一局残留数据
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("INSERT INTO pvp_match_member_stats(room_serial,character_id,kills,damage_dealt) "
            + "VALUES(" + r1 + ",8401,3,12000),(" + r1 + ",8402,1,4500)");
        st.execute("INSERT OR REPLACE INTO pvp_room_round_state("
            + "room_serial,round_number,stage_hash,started_at_sec,countdown_completed,combat_started_at,updated_at) "
            + "VALUES(" + r1 + ",2,12345,100,1,200,300)");
        st.execute("INSERT INTO pvp_room_countdown(room_serial,round_number,character_id,completed_at) "
            + "VALUES(" + r1 + ",2,8401,200),(" + r1 + ",2,8402,201)");
      }

      // 用例 C：历史对手进入新房 R2，原房主发送 OP_RETURN_ROOM
      Map<String, Object> c2 = sendRouted(db, opp, PvpMatchService.OP_CREATE_ROOM, EMPTY);
      int r2 = ((Number) c2.get("RoomSerial")).intValue();
      check(r2 > 0 && r2 != r1, "opponent created new room R2");

      Map<String, Object> retR1 = sendDirect(dao, host, PvpMatchService.OP_RETURN_ROOM, EMPTY);
      check(((Number) retR1.get("Result")).intValue() == 0, "host returned to custom room R1");
      check("WAITING".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", r1)),
          "R1 reset to WAITING");
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_room_member WHERE room_serial=? AND character_id=?", r1, 8402) == 0,
          "busy opponent pruned from R1");
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_room r JOIN pvp_room_member m ON m.room_serial=r.room_serial "
          + "WHERE m.character_id=? AND r.state<>'SETTLED'", 8402) == 1,
          "opponent belongs to only one active room (R2)");
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_match_member_stats WHERE room_serial=?", r1) == 0,
          "pvp_match_member_stats cleared for R1");
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_room_round_state WHERE room_serial=?", r1) == 0,
          "pvp_room_round_state cleared for R1");
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_room_countdown WHERE room_serial=?", r1) == 0,
          "pvp_room_countdown cleared for R1");

      // 原房主离开进入新房后，由另一历史成员返房应同步移交 host_id
      Session guest2 = makeSession(8403, "CustomGuest2", null);
      sendRouted(db, guest2, PvpMatchService.OP_JOIN_ROOM, new PacketWriter().u32(r1).toByteArray());
      sendRouted(db, guest2, PvpMatchService.OP_READY, EMPTY);
      sendRouted(db, host, PvpMatchService.OP_START_PVP, EMPTY);
      sendRouted(db, guest2, PvpMatchService.OP_GIVE_UP, EMPTY);
      Map<String, Object> c3 = sendRouted(db, host, PvpMatchService.OP_CREATE_ROOM, EMPTY);
      check(((Number) c3.get("RoomSerial")).intValue() > 0, "old host entered new room R3");
      Map<String, Object> guestRet = sendDirect(dao, guest2, PvpMatchService.OP_RETURN_ROOM, EMPTY);
      check(((Number) guestRet.get("Result")).intValue() == 0, "guest2 returned to R1");
      check(queryInt(db, "SELECT host_id FROM pvp_room WHERE room_serial=?", r1) == 8403,
          "host_id transferred to guest2 when old host was pruned");
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_room_member WHERE room_serial=? AND character_id=?", r1, 8401) == 0,
          "old host pruned from R1");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbFile);
    }
  }

  private static void testReturnRoomBlockedWhileQueued(Path dir) throws Exception {
    Path dbFile = dir.resolve("return_queued_guard.db");
    Database db = new Database(dbFile.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session host = makeSession(8501, "QueueHost", null);
      Session opp = makeSession(8502, "QueueOpp", null);

      Map<String, Object> created = sendRouted(db, host, PvpMatchService.OP_CREATE_ROOM, EMPTY);
      int roomSerial = ((Number) created.get("RoomSerial")).intValue();
      sendRouted(db, opp, PvpMatchService.OP_JOIN_ROOM, new PacketWriter().u32(roomSerial).toByteArray());
      sendRouted(db, opp, PvpMatchService.OP_READY, EMPTY);
      sendRouted(db, host, PvpMatchService.OP_START_PVP, EMPTY);
      sendRouted(db, opp, PvpMatchService.OP_GIVE_UP, EMPTY);
      check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", roomSerial)),
          "custom room settled before queue test");

      // 用例 D：调用者入队后发送 OP_RETURN_ROOM 被拒绝
      var queued = PvpMatchService.enqueue(dao, 8501, "QueueHost", "RANKED_1V1");
      check(!queued.matched() && "QUEUED".equals(queued.status()), "caller entered match queue");
      Map<String, Object> ret = sendDirect(dao, host, PvpMatchService.OP_RETURN_ROOM, EMPTY);
      check(((Number) ret.get("Result")).intValue() == 1, "queued caller OP_RETURN_ROOM rejected");
      check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", roomSerial)),
          "room remains SETTLED when caller is queued");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbFile);
    }
  }

  private static void testHostSwitchToSpectatorTransfersHostAndAllowsStart(Path dir)
      throws Exception {
    Path dbFile = dir.resolve("host_switch_spectator_multi.db");
    Database db = new Database(dbFile.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session hostA = makeSession(8601, "SpecHostA", null);
      Session guestB = makeSession(8602, "SpecGuestB", null);
      Session guestC = makeSession(8603, "SpecGuestC", null);
      Session watcherD = makeSession(8604, "SpecWatchD", null);

      byte[] createBody = new PacketWriter()
          .bytes(RoleListBuilder.wstr("MultiSpecRoom"))
          .bytes(RoleListBuilder.wstr(""))
          .u8(0)
          .bytes(RoleListBuilder.wstr("TEAM"))
          .bytes(RoleListBuilder.wstr("ArenaMap01"))
          .u32(3)
          .u32(4)
          .u8(0)
          .toByteArray();
      Map<String, Object> created = sendRouted(db, hostA, PvpMatchService.OP_CREATE_ROOM, createBody);
      int roomSerial = ((Number) created.get("RoomSerial")).intValue();
      check(roomSerial > 0, "multi-player room created");
      byte[] joinBody = new PacketWriter().u32(roomSerial).bytes(RoleListBuilder.wstr("")).u8(0).toByteArray();
      byte[] watchBody = new PacketWriter().u32(roomSerial).bytes(RoleListBuilder.wstr("")).u8(1).toByteArray();
      check("OK".equals(sendRouted(db, guestB, PvpMatchService.OP_JOIN_ROOM, joinBody).get("Result")),
          "guestB joined");
      check("OK".equals(sendRouted(db, guestC, PvpMatchService.OP_JOIN_ROOM, joinBody).get("Result")),
          "guestC joined");
      check("OK".equals(sendRouted(db, watcherD, PvpMatchService.OP_JOIN_ROOM, watchBody).get("Result")),
          "watcherD joined as spectator");

      // Non-host spectator leaving WAITING room does not disturb state or host_id.
      sendDirect(dao, watcherD, PvpMatchService.OP_LEAVE_ROOM, EMPTY);
      check("WAITING".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", roomSerial)),
          "normal spectator leave keeps WAITING state");
      check(queryInt(db, "SELECT host_id FROM pvp_room WHERE room_serial=?", roomSerial) == 8601,
          "normal spectator leave keeps original host");

      // Host switches to spectator -> host transfers immediately to combatant guestB.
      Map<String, Object> toSpec = sendDirect(
          dao, hostA, PvpMatchService.OP_CHANGE_LIST_TYPE, new PacketWriter().u32(1).u32(0).toByteArray());
      check(((Number) toSpec.get("Result")).intValue() == 0
          && ((Number) toSpec.get("Type")).intValue() == 1,
          "multi-player host switch to spectator succeeded: " + toSpec);
      check(queryInt(db, "SELECT list_type FROM pvp_room_member WHERE room_serial=? AND character_id=?",
          roomSerial, 8601) == 1, "old host list_type is 1");
      check(queryInt(db, "SELECT host_id FROM pvp_room WHERE room_serial=?", roomSerial) == 8602,
          "host immediately transferred to combatant guestB");
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_room_member WHERE room_serial=? AND list_type=0 AND team=1",
          roomSerial) >= 1, "team 1 has at least one combatant after host transfer");

      // Old host leaves -> new host guestB starts match after guestC readies up.
      sendDirect(dao, hostA, PvpMatchService.OP_LEAVE_ROOM, EMPTY);
      check("WAITING".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", roomSerial)),
          "room remains WAITING after old spectator host leaves");
      sendDirect(dao, guestC, PvpMatchService.OP_READY, EMPTY);
      var started = PvpMatchService.startRoom(dao, 8602);
      check(started.started(), "new host guestB can startRoom after old host left");
      check("PLAYING".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", roomSerial)),
          "room entered PLAYING state");

      // Spectator joining and leaving a PLAYING room must not interrupt or settle the match.
      check("OK".equals(sendRouted(db, watcherD, PvpMatchService.OP_JOIN_ROOM, watchBody).get("Result")),
          "watcherD joined PLAYING room as spectator");
      sendDirect(dao, watcherD, PvpMatchService.OP_LEAVE_ROOM, EMPTY);
      check("PLAYING".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", roomSerial)),
          "PLAYING room unaffected when spectator leaves");
      check(queryInt(db, "SELECT host_id FROM pvp_room WHERE room_serial=?", roomSerial) == 8602,
          "PLAYING room host unchanged when spectator leaves");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbFile);
    }
  }

  private static void testSoloHostSwitchToSpectatorRejectedAndLeaveSettles(Path dir)
      throws Exception {
    Path dbFile = dir.resolve("solo_host_spectator_guard.db");
    Database db = new Database(dbFile.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session soloHost = makeSession(8701, "SoloHost", null);
      Session soloWatcher = makeSession(8702, "SoloWatcher", null);

      Map<String, Object> created = sendRouted(db, soloHost, PvpMatchService.OP_CREATE_ROOM, EMPTY);
      int roomSerial = ((Number) created.get("RoomSerial")).intValue();
      check(roomSerial > 0, "solo room created");

      // Solo host cannot switch to spectator.
      Map<String, Object> soloSpec = sendDirect(
          dao, soloHost, PvpMatchService.OP_CHANGE_LIST_TYPE, new PacketWriter().u32(1).u32(0).toByteArray());
      check(((Number) soloSpec.get("Result")).intValue() == 1,
          "solo host switch to spectator rejected: " + soloSpec);
      check(queryInt(db, "SELECT list_type FROM pvp_room_member WHERE room_serial=? AND character_id=?",
          roomSerial, 8701) == 0, "solo host remains combatant");

      // Even with a spectator present, host still cannot switch to spectator (no other combatant).
      byte[] watchBody = new PacketWriter().u32(roomSerial).bytes(RoleListBuilder.wstr("")).u8(1).toByteArray();
      check("OK".equals(sendRouted(db, soloWatcher, PvpMatchService.OP_JOIN_ROOM, watchBody).get("Result")),
          "watcher joined solo room");
      Map<String, Object> hostWithWatcherSpec = sendDirect(
          dao, soloHost, PvpMatchService.OP_CHANGE_LIST_TYPE, new PacketWriter().u32(1).u32(0).toByteArray());
      check(((Number) hostWithWatcherSpec.get("Result")).intValue() == 1,
          "host with only spectator cannot switch to spectator");

      // Host leaves -> room becomes SETTLED and disappears from lobby listRooms.
      sendDirect(dao, soloHost, PvpMatchService.OP_LEAVE_ROOM, EMPTY);
      check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", roomSerial)),
          "solo room settled after host leaves");
      var listed = PvpMatchViews.listRooms(dao, 0, 20, true, "");
      check(listed.isEmpty(), "listRooms returns no 0-player zombie room: " + listed);
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbFile);
    }
  }

  private static void testDirtySpectatorHostLeaveCleanupAndTransfer(Path dir) throws Exception {
    Path dbFile = dir.resolve("dirty_spectator_host_cleanup.db");
    Database db = new Database(dbFile.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // Sub-case 1: Legacy dirty solo spectator host leaves -> room SETTLED, hidden from listRooms.
      Session dirtySolo = makeSession(8801, "DirtySoloHost", null);
      int soloRoom = ((Number) sendRouted(db, dirtySolo, PvpMatchService.OP_CREATE_ROOM, EMPTY)
          .get("RoomSerial")).intValue();
      try (Connection conn = db.open();
           PreparedStatement ps = conn.prepareStatement(
               "UPDATE pvp_room_member SET list_type=1, team=0, slot_index=-1 "
                   + "WHERE room_serial=? AND character_id=?")) {
        ps.setInt(1, soloRoom);
        ps.setInt(2, 8801);
        ps.executeUpdate();
      }
      sendDirect(dao, dirtySolo, PvpMatchService.OP_LEAVE_ROOM, EMPTY);
      check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", soloRoom)),
          "dirty solo spectator host leave settles room");
      check(PvpMatchViews.listRooms(dao, 0, 20, true, "").isEmpty(),
          "dirty solo room removed from listRooms");

      // Sub-case 2: Legacy dirty spectator host with remaining combatant leaves -> host transfers.
      Session dirtyHost = makeSession(8802, "DirtyMultiHost", null);
      Session combatant = makeSession(8803, "DirtyCombatant", null);
      int multiRoom = ((Number) sendRouted(db, dirtyHost, PvpMatchService.OP_CREATE_ROOM, EMPTY)
          .get("RoomSerial")).intValue();
      byte[] joinBody = new PacketWriter().u32(multiRoom).bytes(RoleListBuilder.wstr("")).u8(0).toByteArray();
      check("OK".equals(sendRouted(db, combatant, PvpMatchService.OP_JOIN_ROOM, joinBody).get("Result")),
          "combatant joined dirty multi room");
      try (Connection conn = db.open();
           PreparedStatement ps = conn.prepareStatement(
               "UPDATE pvp_room_member SET list_type=1, team=0, slot_index=-1 "
                   + "WHERE room_serial=? AND character_id=?")) {
        ps.setInt(1, multiRoom);
        ps.setInt(2, 8802);
        ps.executeUpdate();
      }
      sendDirect(dao, dirtyHost, PvpMatchService.OP_LEAVE_ROOM, EMPTY);
      check("WAITING".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", multiRoom)),
          "dirty multi room remains WAITING after spectator host leaves");
      check(queryInt(db, "SELECT host_id FROM pvp_room WHERE room_serial=?", multiRoom) == 8803,
          "dirty spectator host leave transfers host to remaining combatant");
      check(queryInt(db, "SELECT team FROM pvp_room_member WHERE room_serial=? AND character_id=?",
          multiRoom, 8803) == 1, "new host ensured on team 1");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbFile);
    }
  }

  private static Map<String, Object> sendDirect(
      P12WaveStateDao dao, Session session, int opcode, byte[] body) {
    Map<String, Object> out = new java.util.LinkedHashMap<>();
    PvpMatchService.handlePacket(dao, session.characterId(), session, new Packet(opcode, body), out);
    return out;
  }

  private static Session makeSession(int charId, String account, EmbeddedChannel channel) {
    Session s = new Session("room-life-" + charId, channel, null);
    s.characterId(charId);
    s.playerSerial(charId + 50000);
    s.account(account);
    return s;
  }

  private static Map<String, Object> sendRouted(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> replies = new ArrayList<>();
    check(P12WaveRouter.dispatch(db, session, new Packet(opcode, body), replies::add),
        "dispatch handled 0x" + Integer.toHexString(opcode));
    P12WaveRouter.flushBatchEngine(db);
    var route = P12BinaryWireCodec.route(opcode);
    if (!route.emitsReply()) {
      return Map.of();
    }
    check(replies.size() == 1, "single reply for 0x" + Integer.toHexString(opcode));
    return PvpMatchService.decodeRoomReply(route, replies.getFirst().body());
  }

  private static int queryInt(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static String queryStr(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAIL: " + label);
    }
  }
}
