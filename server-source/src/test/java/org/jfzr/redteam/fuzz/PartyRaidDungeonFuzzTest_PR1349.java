// 【模块职责】四路 5000 次红队邀请洪泛压测与阴性对照套件（PvP/团本/组队/房间大厅）。
// 【上游入口与下游输出】独立 main 入口驱动 L071_InviteFloodGuard、PartyRuntimeService 与 RoomInviteLobbyService。
// 【线程模型与不变量】隔离临时 SQLite 与 EmbeddedChannel；断言防线拦截 5000 次幽灵洪泛后残留为 0 且阴性对照稳健。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更邀请防线、组队或大厅容量规则后须重跑本四路压测套件。
package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyModels.ActionResult;
import org.jfzr.party.PartyModels.Status;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.redteam.guards.L071_InviteFloodGuard;
import org.jfzr.redteam.guards.L071_InviteFloodGuard.Decision;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class PartyRaidDungeonFuzzTest_PR1349 {
  private static final int FLOOD_COUNT = 5000;

  private PartyRaidDungeonFuzzTest_PR1349() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l071-four-way-fuzz-");
    List<EmbeddedChannel> channels = new ArrayList<>();
    try {
      runA01PvpInviteFloodAndGuard(dir, channels);
      runA02RaidInviteFloodAndGuard(dir, channels);
      runA03PartyRuntimeNegativeControl(channels);
      runA05RoomLobbyNegativeControl();
      System.out.println(
          "PASS: PartyRaidDungeonFuzzTest (A-01 PvP=0/5000, A-02 Raid=0/5000, A-03 Party=TARGET_OFFLINE 5000/5000, A-05 Lobby bounded=2048)");
    } finally {
      for (EmbeddedChannel ch : channels) {
        ch.close().syncUninterruptibly();
      }
      deleteDir(dir);
    }
  }

  private static void runA01PvpInviteFloodAndGuard(Path dir, List<EmbeddedChannel> channels)
      throws Exception {
    Database db = new Database(dir.resolve("a01_pvp.db").toString());
    try (Connection conn = db.open()) {
      try (Statement st = conn.createStatement()) {
        st.executeUpdate("CREATE TABLE pvp_room (room_serial INTEGER PRIMARY KEY, host_id INTEGER NOT NULL, state TEXT NOT NULL)");
        st.executeUpdate("CREATE TABLE pvp_room_member (room_serial INTEGER NOT NULL, character_id INTEGER NOT NULL, player_name TEXT NOT NULL)");
        st.executeUpdate("CREATE TABLE pvp_room_invite (invite_id INTEGER PRIMARY KEY AUTOINCREMENT, room_serial INTEGER NOT NULL, inviter_id INTEGER NOT NULL, inviter_name TEXT NOT NULL, target_name TEXT NOT NULL, created_at INTEGER NOT NULL)");
        st.executeUpdate("INSERT INTO pvp_room VALUES(1, 7001, 'WAITING')");
        st.executeUpdate("INSERT INTO pvp_room_member VALUES(1, 7001, 'PvpHost')");
      }
      L071_InviteFloodGuard guard = new L071_InviteFloodGuard(20, 10_000L, 50, 300_000L, 256);
      Session friend = makeSession(7002, "OnlinePvpFriend", channels);
      List<Session> online = List.of(friend);
      long now = 1_700_100_000_000L;

      int blocked = 0;
      for (int i = 0; i < FLOOD_COUNT; i++) {
        String ghost = "GhostPvpTarget_" + i;
        Decision d = guard.checkPvpInvite(conn, 1, 7001, "PvpHost", ghost, online, now);
        if (!d.allowed()) {
          blocked++;
        } else {
          insertPvpInvite(conn, 1, 7001, "PvpHost", ghost, now);
        }
      }
      check(blocked == FLOOD_COUNT, "A-01 blocked 5000/5000 ghost invites");
      check(countRows(conn, "pvp_room_invite") == 0, "A-01 residual pvp_room_invite == 0");

      Decision allowOnline = guard.checkPvpInvite(conn, 1, 7001, "PvpHost", "OnlinePvpFriend", online, now);
      check(allowOnline.allowed(), "A-01 normal online PvP invite allowed");
      insertPvpInvite(conn, 1, 7001, "PvpHost", "OnlinePvpFriend", now);
      check(countRows(conn, "pvp_room_invite") == 1, "A-01 normal online PvP invite persisted");

      int purged = L071_InviteFloodGuard.purgePvpInvitesForRoom(conn, 1);
      check(purged == 1 && countRows(conn, "pvp_room_invite") == 0, "A-01 close room purge == 0");
    }
  }

  private static void runA02RaidInviteFloodAndGuard(Path dir, List<EmbeddedChannel> channels)
      throws Exception {
    Database db = new Database(dir.resolve("a02_raid.db").toString());
    try (Connection conn = db.open()) {
      try (Statement st = conn.createStatement()) {
        st.executeUpdate("CREATE TABLE raid_instance (raid_serial INTEGER PRIMARY KEY, leader_id INTEGER NOT NULL, state TEXT NOT NULL)");
        st.executeUpdate("CREATE TABLE raid_join_invite (raid_serial INTEGER NOT NULL, target_character_id INTEGER NOT NULL, inviter_id INTEGER NOT NULL, inviter_account_id INTEGER NOT NULL, inviter_name TEXT NOT NULL, region_id TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'PENDING', created_at INTEGER NOT NULL, expires_at INTEGER NOT NULL, PRIMARY KEY (raid_serial, target_character_id))");
        st.executeUpdate("INSERT INTO raid_instance VALUES(10, 8001, 'RECRUITING')");
      }
      L071_InviteFloodGuard guard = new L071_InviteFloodGuard(20, 10_000L, 50, 300_000L, 256);
      Session onlineFriend = makeSession(8002, "OnlineRaidFriend", channels);
      Map<Integer, Session> active = Map.of(8002, onlineFriend);
      long now = 1_700_200_000_000L;

      int blocked = 0;
      for (int i = 0; i < FLOOD_COUNT; i++) {
        int ghostId = 100_000 + i;
        Decision d = guard.checkRaidInvite(conn, 10, 8001, ghostId, active, now);
        if (!d.allowed()) {
          blocked++;
        } else {
          upsertRaidInvite(conn, 10, ghostId, 8001, now, now + 300_000L);
        }
      }
      check(blocked == FLOOD_COUNT, "A-02 blocked 5000/5000 ghost Raid invites");
      check(countRows(conn, "raid_join_invite") == 0, "A-02 residual raid_join_invite == 0");

      Decision allowOnline = guard.checkRaidInvite(conn, 10, 8001, 8002, active, now);
      check(allowOnline.allowed(), "A-02 normal online Raid invite allowed");
      upsertRaidInvite(conn, 10, 8002, 8001, now, now + 300_000L);
      check(countRows(conn, "raid_join_invite") == 1, "A-02 normal online Raid invite persisted");

      int purged = L071_InviteFloodGuard.purgeExpiredRaidInvites(conn, now + 300_001L);
      check(purged == 1 && countRows(conn, "raid_join_invite") == 0, "A-02 expired purge == 0");
    }
  }

  private static void runA03PartyRuntimeNegativeControl(List<EmbeddedChannel> channels) {
    SessionManager sm = new SessionManager();
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
    PartyRuntimeService parties = new PartyRuntimeService(
        sm,
        new RoomInviteLobbyService(),
        st -> true,
        (peer, pkt) -> {},
        null,
        Map.of(),
        null,
        null,
        null,
        PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS,
        clockNs::get,
        System::currentTimeMillis);
    Session alice = makePartySession(sm, 9001, "PartyLeader", channels);
    Session bob = makePartySession(sm, 9002, "PartyFriend", channels);

    ActionResult created = parties.createParty(alice, "FuzzParty", "TownA", 1, "TownA", 2, 4, "", false);
    check(created.status() == Status.OK, "A-03 createParty ok");

    int offlineRejected = 0;
    for (int i = 0; i < FLOOD_COUNT; i++) {
      ActionResult res = parties.invite(alice, "GhostPartyTarget_" + i);
      if (res.status() == Status.TARGET_OFFLINE) {
        offlineRejected++;
      }
    }
    check(offlineRejected == FLOOD_COUNT,
        "A-03 PartyRuntimeService rejected 5000/5000 offline invites, got=" + offlineRejected);
    ActionResult onlineRes = parties.invite(alice, "PartyFriend");
    check(onlineRes.status() == Status.OK, "A-03 online party invite succeeds: " + onlineRes.status());
    sm.remove(alice);
    sm.remove(bob);
  }

  private static void runA05RoomLobbyNegativeControl() {
    RoomInviteLobbyService lobby = new RoomInviteLobbyService();
    long t0 = 1_000_000L;
    int created = 0;
    int fullRejected = 0;
    for (int i = 1; i <= FLOOD_COUNT; i++) {
      RoomInviteLobbyService.View view = lobby.act(i, "/room create Stage_01", s -> true, t0);
      if ("CREATED".equals(view.status())) {
        created++;
      } else if ("FULL_SERVICE".equals(view.status())) {
        fullRejected++;
      }
    }
    check(created == 2048, "A-05 RoomInviteLobbyService capped at 2048 rooms, got=" + created);
    check(fullRejected == FLOOD_COUNT - 2048,
        "A-05 remaining flood rejected with FULL_SERVICE, got=" + fullRejected);

    int invalidJoin = 0;
    for (int i = 1; i <= FLOOD_COUNT; i++) {
      RoomInviteLobbyService.View join = lobby.act(50_000 + i, "/room join ZZZZZZ", s -> true, t0);
      if ("NOT_AVAILABLE".equals(join.status()) || "INVALID_CODE".equals(join.status())) {
        invalidJoin++;
      }
    }
    check(invalidJoin == FLOOD_COUNT, "A-05 invalid join codes 100% rejected");

    long afterTtl = t0 + RoomInviteLobbyService.TTL + 1L;
    RoomInviteLobbyService.View reclaimed = lobby.act(99_999, "/room create Stage_01", s -> true, afterTtl);
    check("CREATED".equals(reclaimed.status()), "A-05 TTL expiry reclaimed capacity");
  }

  private static Session makeSession(int charId, String account, List<EmbeddedChannel> channels) {
    EmbeddedChannel ch = new EmbeddedChannel();
    channels.add(ch);
    Session s = new Session("fuzz-" + charId, ch, Stage.GAME);
    s.account(account);
    s.characterId(charId);
    return s;
  }

  private static Session makePartySession(
      SessionManager sm, int charId, String name, List<EmbeddedChannel> channels) {
    Session s = makeSession(charId, name, channels);
    s.playerSerial(100 + charId);
    s.villageEntry(true);
    s.currentStage("TownA");
    s.combatSector("S1");
    s.identityFrameSent(true);
    s.villageASent(true);
    s.sceneIdentity(new RoleBusinessFrames.Scene(
        100 + charId, 1, 1, "town", 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, charId, false, true));
    sm.add(s);
    return s;
  }

  private static void insertPvpInvite(
      Connection conn, int room, int inviterId, String inviter, String target, long now)
      throws Exception {
    String sql = "INSERT INTO pvp_room_invite(room_serial,inviter_id,inviter_name,target_name,created_at) VALUES(?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, room);
      ps.setInt(2, inviterId);
      ps.setString(3, inviter);
      ps.setString(4, target);
      ps.setLong(5, now);
      ps.executeUpdate();
    }
  }

  private static void upsertRaidInvite(
      Connection conn, int raid, int targetId, int inviterId, long now, long exp) throws Exception {
    String sql = "INSERT INTO raid_join_invite(raid_serial,target_character_id,inviter_id,inviter_account_id,inviter_name,region_id,status,created_at,expires_at) "
        + "VALUES(?,?,?,1,'Leader','R1','PENDING',?,?) ON CONFLICT(raid_serial,target_character_id) DO UPDATE SET expires_at=excluded.expires_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raid);
      ps.setInt(2, targetId);
      ps.setInt(3, inviterId);
      ps.setLong(4, now);
      ps.setLong(5, exp);
      ps.executeUpdate();
    }
  }

  private static int countRows(Connection conn, String table) throws Exception {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAILED: " + msg);
    }
  }

  private static void deleteDir(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // 清理临时目录失败不掩盖主测试结果
        }
      });
    }
  }
}
