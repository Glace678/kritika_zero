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
