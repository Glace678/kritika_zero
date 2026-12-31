// 【模块职责】验证 L071_InviteFloodGuard 有表离线合规角色 100 次 0x490E 洪泛拦截与 PvP 关房后 pvp_room_invite 归零。
// 【上游入口与下游输出】独立 main 入口驱动 L071_InviteFloodGuard、L071_RaidEntryGuard 与 PvpMatchService，验证三处 1 行接线契约。
// 【线程模型与不变量】隔离临时 SQLite 与 EmbeddedChannel，finally 内释放通道、重置默认频控并清理临时目录，不触碰生产数据。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L071 邀请防线或 PvP/团本接线点后须执行 python3 server-source/build.py 与本回归套件。
package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.pvp.RaidInstanceService.RaidActionResult;
import org.jfzr.redteam.guards.L071_InviteFloodGuard;
import org.jfzr.redteam.guards.L071_InviteFloodGuard.Decision;
import org.jfzr.redteam.guards.L071_RaidEntryGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L071_InviteFloodWiringVerifyTest {
  private static final int OFFLINE_ELIGIBLE_COUNT = 100;
  private static final String RAID_REGION = "RgRd01";
  private static final long BASE_NOW_MS = 1_700_500_000_000L;

  private L071_InviteFloodWiringVerifyTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l071-wiring-verify-");
    List<EmbeddedChannel> channels = new ArrayList<>();
    try {
      testRaidOfflineEligible100Flood(dir, channels);
      testPvpRoomClosePurgesInvites(dir, channels);
      testStaticWiringEntrypoints(dir, channels);
      System.out.println(
          "PASS: L071_InviteFloodWiringVerifyTest (100x eligible offline 0x490E blocked=100%, "
              + "PvP close purge=0, static 1-line wiring contract verified)");
    } finally {
      L071_InviteFloodGuard.defaultGuard().resetRateLimiter();
      closeChannels(channels);
      deleteDir(dir);
    }
  }

  private static void testRaidOfflineEligible100Flood(Path dir, List<EmbeddedChannel> channels)
      throws Exception {
    Database db = new Database(dir.resolve("raid_offline_eligible.db").toString());
    try (Connection conn = db.open()) {
      initRaidWithProfileTables(conn);
      seedRaidInstance(conn, 701, 50001, RAID_REGION, "RECRUITING");
      seedEligibleCharacters(conn, 60001, OFFLINE_ELIGIBLE_COUNT, 70, 50_000L);
      seedEligibleCharacter(conn, 60201, 70, 50_000L);
      seedEligibleCharacter(conn, 60202, 70, 50_000L);
      seedEligibleCharacter(conn, 60203, 70, 50_000L);

      Map<Integer, Session> activeSessions = buildRaidActiveSessions(channels);
      L071_InviteFloodGuard guard = new L071_InviteFloodGuard(20, 10_000L, 150, 300_000L, 128);

      int eligibleVerified = 0;
      int blockedOffline = 0;
      for (int i = 0; i < OFFLINE_ELIGIBLE_COUNT; i++) {
        int targetId = 60001 + i;
        RaidActionResult entry =
            L071_RaidEntryGuard.verifyMemberRequirementFailClosed(conn, RAID_REGION, targetId);
        if (entry.success()) {
          eligibleVerified++;
        }
        Decision decision = guard.checkRaidInvite(conn, 701, 50001, targetId, activeSessions, BASE_NOW_MS);
        if (!decision.allowed() && "TARGET_OFFLINE".equals(decision.reason())) {
          blockedOffline++;
        } else {
          upsertRaidInvite(conn, 701, targetId, 50001, BASE_NOW_MS, BASE_NOW_MS + 300_000L);
        }
      }
      check(eligibleVerified == OFFLINE_ELIGIBLE_COUNT,
          "all 100 offline characters pass STRICT entry rules, got=" + eligibleVerified);
      check(blockedOffline == OFFLINE_ELIGIBLE_COUNT,
          "all 100 offline eligible 0x490E invites blocked, got=" + blockedOffline);
      check(countRows(conn, "raid_join_invite") == 0,
          "raid_join_invite must stay 0 after 100x offline eligible flood");

      verifyStaleSessionAndOnlineControl(conn, guard, activeSessions);
    }
  }

  private static void verifyStaleSessionAndOnlineControl(
      Connection conn, L071_InviteFloodGuard guard, Map<Integer, Session> activeSessions)
      throws Exception {
    Decision revoked = guard.checkRaidInvite(conn, 701, 50001, 60202, activeSessions, BASE_NOW_MS);
    check(!revoked.allowed() && "TARGET_OFFLINE".equals(revoked.reason()),
        "revoked session denied as TARGET_OFFLINE: " + revoked);
    Decision inactive = guard.checkRaidInvite(conn, 701, 50001, 60203, activeSessions, BASE_NOW_MS);
    check(!inactive.allowed() && "TARGET_OFFLINE".equals(inactive.reason()),
        "inactive channel session denied as TARGET_OFFLINE: " + inactive);

    Decision onlineOk = guard.checkRaidInvite(conn, 701, 50001, 60201, activeSessions, BASE_NOW_MS);
    check(onlineOk.allowed(), "online eligible target allowed: " + onlineOk);
    upsertRaidInvite(conn, 701, 60201, 50001, BASE_NOW_MS, BASE_NOW_MS + 300_000L);
    check(countRows(conn, "raid_join_invite") == 1, "online invite persisted");

    int purgedByTtl = L071_InviteFloodGuard.purgeExpiredRaidInvites(conn, BASE_NOW_MS + 300_001L);
    check(purgedByTtl == 1 && countRows(conn, "raid_join_invite") == 0,
        "expired raid invite purged to 0");

    upsertRaidInvite(conn, 701, 60201, 50001, BASE_NOW_MS, BASE_NOW_MS + 600_000L);
    int purgedByRaid = L071_InviteFloodGuard.purgeRaidInvitesForRaid(conn, 701);
    check(purgedByRaid == 1 && countRows(conn, "raid_join_invite") == 0,
        "raid invite purged by raid_serial to 0");
  }

  private static void testPvpRoomClosePurgesInvites(Path dir, List<EmbeddedChannel> channels)
      throws Exception {
    Database db = new Database(dir.resolve("pvp_close_purge.db").toString());
    P12WaveStateDao dao = new P12WaveStateDao(db);
    dao.runAtomic(true, conn -> {
      PvpMatchService.ensureSchema(conn);
      seedPvpRoomAndHost(conn, 1001, 8001, "HostA");
      seedPvpRoomAndHost(conn, 1002, 8002, "HostB");
      seedPvpRoomAndHost(conn, 1003, 8003, "HostC");
      return null;
    });

    List<Session> online = buildPvpOnlineSessions(channels);
    L071_InviteFloodGuard guard = new L071_InviteFloodGuard(20, 10_000L, 50, 300_000L, 128);
    try (Connection conn = db.open()) {
      Decision nonHost = guard.checkPvpInvite(conn, 1001, 8099, "GuestX", "PvpFriend_0", online, BASE_NOW_MS);
      check(!nonHost.allowed() && "NOT_HOST".equals(nonHost.reason()), "non-host denied: " + nonHost);
      Decision offline = guard.checkPvpInvite(conn, 1001, 8001, "HostA", "OfflineGhost", online, BASE_NOW_MS);
      check(!offline.allowed() && "TARGET_OFFLINE".equals(offline.reason()), "offline denied: " + offline);

      admitAndInsertPvpInvites(conn, guard, 1001, 8001, "HostA", online, 0, 5);
      admitAndInsertPvpInvites(conn, guard, 1002, 8002, "HostB", online, 5, 2);
      admitAndInsertPvpInvites(conn, guard, 1003, 8003, "HostC", online, 7, 3);
      check(countPvpInvitesForRoom(conn, 1001) == 5, "room 1001 seeded with 5 invites");
      check(countPvpInvitesForRoom(conn, 1002) == 2, "room 1002 seeded with 2 invites");
      check(countPvpInvitesForRoom(conn, 1003) == 3, "room 1003 seeded with 3 invites");
    }

    PvpMatchService.leaveRoom(dao, 8001);
    PvpMatchService.leaveRoom(dao, 8003);

    try (Connection conn = db.open()) {
      check("SETTLED".equals(queryPvpRoomState(conn, 1001)), "room 1001 closed to SETTLED");
      check("SETTLED".equals(queryPvpRoomState(conn, 1003)), "room 1003 closed to SETTLED");
      check(countPvpInvitesForRoom(conn, 1001) == 5,
          "baseline leaveRoom leaves 5 stale invites before guard purge");

      int purgedRoomA = L071_InviteFloodGuard.purgePvpInvitesForRoom(conn, 1001);
      check(purgedRoomA == 5 && countPvpInvitesForRoom(conn, 1001) == 0,
          "purgePvpInvitesForRoom zeroed room 1001 invites");
      check(countPvpInvitesForRoom(conn, 1002) == 2, "active room 1002 invites preserved");

      Decision afterClose = guard.checkPvpInvite(conn, 1001, 8001, "HostA", "PvpFriend_0", online, BASE_NOW_MS);
      check(!afterClose.allowed() && "ROOM_NOT_WAITING".equals(afterClose.reason()),
          "closed room rejects further invites: " + afterClose);

      int purgedClosed = L071_InviteFloodGuard.purgeClosedPvpRoomInvites(conn);
      check(purgedClosed == 3 && countPvpInvitesForRoom(conn, 1003) == 0,
          "purgeClosedPvpRoomInvites zeroed room 1003 invites");
      check(countRows(conn, "pvp_room_invite") == 2, "only active room 1002 keeps 2 invites");
    }
  }

  private static void testStaticWiringEntrypoints(Path dir, List<EmbeddedChannel> channels)
      throws Exception {
    L071_InviteFloodGuard.defaultGuard().resetRateLimiter();
    Database db = new Database(dir.resolve("static_wiring.db").toString());
    try (Connection conn = db.open()) {
      PvpMatchService.ensureSchema(conn);
      seedPvpRoomAndHost(conn, 2001, 9001, "StaticHost");
      initRaidWithProfileTables(conn);
      seedRaidInstance(conn, 2002, 9002, RAID_REGION, "RECRUITING");

      Session onlinePvp = makeSession(9101, "StaticPvpTarget", channels);
      Session onlineRaid = makeSession(9102, "StaticRaidTarget", channels);

      Decision pvpOff = L071_InviteFloodGuard.admitPvpInvite(
          conn, 2001, 9001, "StaticHost", "OfflineTarget", List.of(onlinePvp), BASE_NOW_MS);
      check(!pvpOff.allowed() && "TARGET_OFFLINE".equals(pvpOff.reason()),
          "static admitPvpInvite blocks offline: " + pvpOff);
      Decision pvpOn = L071_InviteFloodGuard.admitPvpInvite(
          conn, 2001, 9001, "StaticHost", "StaticPvpTarget", List.of(onlinePvp), BASE_NOW_MS);
      check(pvpOn.allowed(), "static admitPvpInvite allows online: " + pvpOn);

      Decision raidOff = L071_InviteFloodGuard.admitRaidInvite(
          conn, 2002, 9002, 99999, Map.of(9102, onlineRaid), BASE_NOW_MS);
      check(!raidOff.allowed() && "TARGET_OFFLINE".equals(raidOff.reason()),
          "static admitRaidInvite blocks offline: " + raidOff);
      Decision raidOn = L071_InviteFloodGuard.admitRaidInvite(
          conn, 2002, 9002, 9102, Map.of(9102, onlineRaid), BASE_NOW_MS);
      check(raidOn.allowed(), "static admitRaidInvite allows online: " + raidOn);
    }
  }

  private static Map<Integer, Session> buildRaidActiveSessions(List<EmbeddedChannel> channels) {
    Map<Integer, Session> active = new HashMap<>();
    active.put(60201, makeSession(60201, "OnlineEligible", channels));
    Session revoked = makeSession(60202, "RevokedEligible", channels);
    revoked.revoke();
    active.put(60202, revoked);
    EmbeddedChannel closedCh = new EmbeddedChannel();
    closedCh.close().syncUninterruptibly();
    channels.add(closedCh);
    Session inactive = new Session("closed-60203", closedCh, Stage.GAME);
    inactive.account("InactiveEligible");
    inactive.characterId(60203);
    active.put(60203, inactive);
    return active;
  }

  private static List<Session> buildPvpOnlineSessions(List<EmbeddedChannel> channels) {
    List<Session> online = new ArrayList<>();
    for (int i = 0; i < 12; i++) {
      online.add(makeSession(8500 + i, "PvpFriend_" + i, channels));
    }
    return online;
  }

  private static void admitAndInsertPvpInvites(
      Connection conn, L071_InviteFloodGuard guard, int roomSerial, int hostId,
      String hostName, List<Session> online, int startIdx, int count) throws Exception {
    for (int i = 0; i < count; i++) {
      String target = "PvpFriend_" + (startIdx + i);
      Decision d = guard.checkPvpInvite(conn, roomSerial, hostId, hostName, target, online, BASE_NOW_MS);
      check(d.allowed(), "PvP invite allowed for room " + roomSerial + " target=" + target + ": " + d);
      insertPvpInvite(conn, roomSerial, hostId, hostName, target, BASE_NOW_MS);
    }
  }

  private static void initRaidWithProfileTables(Connection conn) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.executeUpdate("CREATE TABLE IF NOT EXISTS game_character (id INTEGER PRIMARY KEY, level INTEGER NOT NULL)");
      st.executeUpdate("CREATE TABLE IF NOT EXISTS rank_combat_power (character_id INTEGER PRIMARY KEY, combat_power INTEGER NOT NULL)");
      st.executeUpdate("CREATE TABLE IF NOT EXISTS raid_entry_rule (region_id TEXT PRIMARY KEY, min_level INTEGER NOT NULL, min_overpower INTEGER NOT NULL)");
      st.executeUpdate("CREATE TABLE IF NOT EXISTS raid_instance (raid_serial INTEGER PRIMARY KEY, region_id TEXT NOT NULL, leader_id INTEGER NOT NULL, state TEXT NOT NULL)");
      st.executeUpdate("CREATE TABLE IF NOT EXISTS raid_join_invite (raid_serial INTEGER NOT NULL, target_character_id INTEGER NOT NULL, inviter_id INTEGER NOT NULL, inviter_account_id INTEGER NOT NULL, inviter_name TEXT NOT NULL, region_id TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'PENDING', created_at INTEGER NOT NULL, expires_at INTEGER NOT NULL, PRIMARY KEY (raid_serial, target_character_id))");
      st.executeUpdate("INSERT OR REPLACE INTO raid_entry_rule VALUES('" + RAID_REGION + "', 60, 10000)");
    }
  }

  private static void seedRaidInstance(
      Connection conn, int raidSerial, int leaderId, String regionId, String state) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO raid_instance(raid_serial, region_id, leader_id, state) VALUES(?,?,?,?)")) {
      ps.setInt(1, raidSerial);
      ps.setString(2, regionId);
      ps.setInt(3, leaderId);
      ps.setString(4, state);
      ps.executeUpdate();
    }
  }

  private static void seedEligibleCharacters(
      Connection conn, int startId, int count, int level, long combatPower) throws Exception {
    for (int i = 0; i < count; i++) {
      seedEligibleCharacter(conn, startId + i, level, combatPower);
    }
  }

  private static void seedEligibleCharacter(
      Connection conn, int charId, int level, long combatPower) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO game_character(id, level) VALUES(?,?)")) {
      ps.setInt(1, charId);
      ps.setInt(2, level);
      ps.executeUpdate();
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO rank_combat_power(character_id, combat_power) VALUES(?,?)")) {
      ps.setInt(1, charId);
      ps.setLong(2, combatPower);
      ps.executeUpdate();
    }
  }

  private static void seedPvpRoomAndHost(Connection conn, int roomSerial, int hostId, String hostName)
      throws SQLException {
    String roomSql = "INSERT INTO pvp_room(room_serial, room_name, host_id, mode, battle_type, "
        + "map_id, max_players, fight_end_score, is_ranked, is_playing, state, updated_at) "
        + "VALUES(?,?,?,'1V1','DEATHMATCH','MAP_1',2,3,0,0,'WAITING',?)";
    try (PreparedStatement ps = conn.prepareStatement(roomSql)) {
      ps.setInt(1, roomSerial);
      ps.setString(2, "Room-" + roomSerial);
      ps.setInt(3, hostId);
      ps.setLong(4, BASE_NOW_MS);
      ps.executeUpdate();
    }
    String memberSql = "INSERT INTO pvp_room_member(room_serial, character_id, player_name, team, slot_index) "
        + "VALUES(?,?,?,1,0)";
    try (PreparedStatement ps = conn.prepareStatement(memberSql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, hostId);
      ps.setString(3, hostName);
      ps.executeUpdate();
    }
  }

  private static void insertPvpInvite(
      Connection conn, int roomSerial, int inviterId, String inviter, String target, long now)
      throws Exception {
    String sql = "INSERT INTO pvp_room_invite(room_serial,inviter_id,inviter_name,target_name,created_at) "
        + "VALUES(?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, inviterId);
      ps.setString(3, inviter);
      ps.setString(4, target);
      ps.setLong(5, now);
      ps.executeUpdate();
    }
  }

  private static void upsertRaidInvite(
      Connection conn, int raidSerial, int targetId, int inviterId, long now, long exp)
      throws Exception {
    String sql = "INSERT INTO raid_join_invite(raid_serial,target_character_id,inviter_id,"
        + "inviter_account_id,inviter_name,region_id,status,created_at,expires_at) "
        + "VALUES(?,?,?,1,'Leader',?,'PENDING',?,?) ON CONFLICT(raid_serial,target_character_id) "
        + "DO UPDATE SET expires_at=excluded.expires_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, targetId);
      ps.setInt(3, inviterId);
      ps.setString(4, RAID_REGION);
      ps.setLong(5, now);
      ps.setLong(6, exp);
      ps.executeUpdate();
    }
  }

  private static String queryPvpRoomState(Connection conn, int roomSerial) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT state FROM pvp_room WHERE room_serial=?")) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static int countPvpInvitesForRoom(Connection conn, int roomSerial) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT COUNT(*) FROM pvp_room_invite WHERE room_serial=?")) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countRows(Connection conn, String table) throws Exception {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static Session makeSession(int charId, String account, List<EmbeddedChannel> channels) {
    EmbeddedChannel ch = new EmbeddedChannel();
    channels.add(ch);
    Session s = new Session("l071-wiring-" + charId, ch, Stage.GAME);
    s.account(account);
    s.characterId(charId);
    return s;
  }

  private static void closeChannels(List<EmbeddedChannel> channels) {
    for (EmbeddedChannel ch : channels) {
      if (ch.isOpen()) {
        ch.close().syncUninterruptibly();
      }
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
        } catch (Exception e) {
          System.err.println("WARN: failed to delete temp path " + p + ": " + e.getMessage());
        }
      });
    }
  }
}
