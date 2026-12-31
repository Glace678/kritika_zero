// 【模块职责】单元测试 L071_InviteFloodGuard 胶囊的权限、在线校验、5000 次幽灵拦截、容量上限、清理与有界频控。
// 【上游入口与下游输出】独立 main 入口驱动 L071_InviteFloodGuard 与隔离 SQLite；断言拦截率 100% 且残留 0 行。
// 【线程模型与不变量】每次运行使用独立临时库并关闭 EmbeddedChannel；不修改任何生产表迁移或存量文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L071_InviteFloodGuard 逻辑后须先通过本单测再运行四路压测。
package org.jfzr.redteam.guards;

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
import org.jfzr.data.Database;
import org.jfzr.redteam.guards.L071_InviteFloodGuard.Decision;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L071_InviteFloodGuardTest {
  private static final int FLOOD_COUNT = 5000;

  private L071_InviteFloodGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l071-guard-test-");
    List<EmbeddedChannel> channels = new ArrayList<>();
    try {
      testPvpGhostFloodAndLifecycle(dir, channels);
      testRaidGhostFloodAndLifecycle(dir, channels);
      testRateLimiterAndMemoryBound();
      System.out.println(
          "PASS: L071_InviteFloodGuardTest (5000x PvP/Raid ghost blocked=100%, residual=0, cap/ttl/bound verified)");
    } finally {
      for (EmbeddedChannel ch : channels) {
        ch.close().syncUninterruptibly();
      }
      deleteDir(dir);
    }
  }

  private static void testPvpGhostFloodAndLifecycle(Path dir, List<EmbeddedChannel> channels)
      throws Exception {
    Database db = new Database(dir.resolve("pvp_guard.db").toString());
    try (Connection conn = db.open()) {
      initPvpSchema(conn);
      seedPvpRoom(conn, 101, 1001, "WAITING");
      seedPvpMember(conn, 101, 1001, "HostA");
      seedPvpMember(conn, 101, 1002, "MemberB");

      L071_InviteFloodGuard guard = new L071_InviteFloodGuard(20, 10_000L, 100, 300_000L, 128);
      long t0 = 1_700_000_000_000L;
      List<Session> online = new ArrayList<>();
      for (int i = 0; i < 25; i++) {
        online.add(makeSession(2000 + i, "OnlineFriend_" + i, channels));
      }
      online.add(makeSession(1002, "MemberB", channels));

      // 1) 非房主邀请必须拦截
      Decision nonHost = guard.checkPvpInvite(conn, 101, 1002, "MemberB", "OnlineFriend_0", online, t0);
      check(!nonHost.allowed() && "NOT_HOST".equals(nonHost.reason()), "non-host denied: " + nonHost);

      // 2) 房内已有成员不可重复邀请
      Decision inRoom = guard.checkPvpInvite(conn, 101, 1001, "HostA", "MemberB", online, t0);
      check(!inRoom.allowed() && "TARGET_ALREADY_IN_ROOM".equals(inRoom.reason()),
          "member already in room denied: " + inRoom);

      // 3) 5000 次离线/虚构目标幽灵邀请 -> 100% 拦截、0 行落库
      int blocked = 0;
      for (int i = 0; i < FLOOD_COUNT; i++) {
        Decision d = guard.checkPvpInvite(conn, 101, 1001, "HostA", "GhostPvp_" + i, online, t0);
        if (!d.allowed() && "TARGET_OFFLINE".equals(d.reason())) {
          blocked++;
        } else {
          insertPvpInvite(conn, 101, 1001, "HostA", "GhostPvp_" + i, t0);
        }
      }
      check(blocked == FLOOD_COUNT, "all 5000 PvP ghost invites blocked, got=" + blocked);
      check(countRows(conn, "pvp_room_invite") == 0, "pvp_room_invite residual must be 0");

      // 4) 正常在线邀请放行 + 重复拦截 + 20 条上限拦截
      for (int i = 0; i < 20; i++) {
        String target = "OnlineFriend_" + i;
        Decision ok = guard.checkPvpInvite(conn, 101, 1001, "HostA", target, online, t0);
        check(ok.allowed(), "online PvP invite #" + i + " allowed: " + ok);
        insertPvpInvite(conn, 101, 1001, "HostA", target, t0);
      }
      Decision dup = guard.checkPvpInvite(conn, 101, 1001, "HostA", "OnlineFriend_0", online, t0);
      check(!dup.allowed() && "DUPLICATE_INVITE".equals(dup.reason()), "duplicate denied: " + dup);

      Decision overCap = guard.checkPvpInvite(conn, 101, 1001, "HostA", "OnlineFriend_20", online, t0);
      check(!overCap.allowed() && "ROOM_INVITE_CAP_EXCEEDED".equals(overCap.reason()),
          "21st invite capped: " + overCap);
      check(countRows(conn, "pvp_room_invite") == 20, "pvp_room_invite capped at 20");

      // 5) TTL 过期自动清理 100% 移除旧行并恢复放行
      long expiredNow = t0 + 300_001L;
      Decision afterTtl = guard.checkPvpInvite(
          conn, 101, 1001, "HostA", "OnlineFriend_20", online, expiredNow);
      check(afterTtl.allowed(), "allowed after TTL expiry: " + afterTtl);
      check(countRows(conn, "pvp_room_invite") == 0, "expired PvP invites purged to 0");

      // 6) 关房清理 100% 移除旧行
      insertPvpInvite(conn, 101, 1001, "HostA", "OnlineFriend_20", expiredNow);
      try (Statement st = conn.createStatement()) {
        st.executeUpdate("UPDATE pvp_room SET state='SETTLED' WHERE room_serial=101");
      }
      int closedRemoved = L071_InviteFloodGuard.purgeClosedPvpRoomInvites(conn);
      check(closedRemoved == 1 && countRows(conn, "pvp_room_invite") == 0,
          "closed room invites purged to 0");
    }
  }

  private static void testRaidGhostFloodAndLifecycle(Path dir, List<EmbeddedChannel> channels)
      throws Exception {
    Database db = new Database(dir.resolve("raid_guard.db").toString());
    try (Connection conn = db.open()) {
      initRaidSchema(conn);
      seedRaid(conn, 501, 3001, "RECRUITING");

      L071_InviteFloodGuard guard = new L071_InviteFloodGuard(20, 10_000L, 100, 300_000L, 128);
      long t0 = 1_700_000_000_000L;
      Map<Integer, Session> active = new HashMap<>();
      for (int i = 0; i < 25; i++) {
        int cid = 4000 + i;
        active.put(cid, makeSession(cid, "RaidOnline_" + i, channels));
      }

      // 1) 非团长拦截
      Decision nonLeader = guard.checkRaidInvite(conn, 501, 3002, 4000, active, t0);
      check(!nonLeader.allowed() && "NOT_LEADER".equals(nonLeader.reason()),
          "non-leader denied: " + nonLeader);

      // 2) 5000 次离线/虚构目标幽灵邀请 -> 100% 拦截、0 行落库
      int blocked = 0;
      for (int i = 0; i < FLOOD_COUNT; i++) {
        int ghostId = 90_000 + i;
        Decision d = guard.checkRaidInvite(conn, 501, 3001, ghostId, active, t0);
        if (!d.allowed() && "TARGET_OFFLINE".equals(d.reason())) {
          blocked++;
        } else {
          upsertRaidInvite(conn, 501, ghostId, 3001, t0, t0 + 300_000L);
        }
      }
      check(blocked == FLOOD_COUNT, "all 5000 Raid ghost invites blocked, got=" + blocked);
      check(countRows(conn, "raid_join_invite") == 0, "raid_join_invite residual must be 0");

      // 3) 20 条在线上限与 21 条拦截
      for (int i = 0; i < 20; i++) {
        int cid = 4000 + i;
        Decision ok = guard.checkRaidInvite(conn, 501, 3001, cid, active, t0);
        check(ok.allowed(), "online Raid invite #" + i + " allowed: " + ok);
        upsertRaidInvite(conn, 501, cid, 3001, t0, t0 + 300_000L);
      }
      Decision overCap = guard.checkRaidInvite(conn, 501, 3001, 4020, active, t0);
      check(!overCap.allowed() && "RAID_INVITE_CAP_EXCEEDED".equals(overCap.reason()),
          "21st Raid invite capped: " + overCap);

      // 4) 过期与解散清理 100% 移除旧行
      int expired = L071_InviteFloodGuard.purgeExpiredRaidInvites(conn, t0 + 300_001L);
      check(expired == 20 && countRows(conn, "raid_join_invite") == 0,
          "expired Raid invites purged to 0");

      upsertRaidInvite(conn, 501, 4020, 3001, t0, t0 + 600_000L);
      try (Statement st = conn.createStatement()) {
        st.executeUpdate("UPDATE raid_instance SET state='DISBANDED' WHERE raid_serial=501");
      }
      int disbandedRemoved = L071_InviteFloodGuard.purgeClosedRaidInvites(conn);
      check(disbandedRemoved == 1 && countRows(conn, "raid_join_invite") == 0,
          "disbanded Raid invites purged to 0");
    }
  }

  private static void testRateLimiterAndMemoryBound() {
    L071_InviteFloodGuard guard = new L071_InviteFloodGuard(20, 5_000L, 3, 300_000L, 64);
    long t0 = 1_000_000L;
    check(guard.tryAcquireRateSlot(77, t0), "slot 1 allowed");
    check(guard.tryAcquireRateSlot(77, t0 + 100), "slot 2 allowed");
    check(guard.tryAcquireRateSlot(77, t0 + 200), "slot 3 allowed");
    check(!guard.tryAcquireRateSlot(77, t0 + 300), "slot 4 rate limited");
    check(guard.tryAcquireRateSlot(77, t0 + 5_001), "slot recovered after window");

    for (int sender = 1; sender <= 6000; sender++) {
      guard.tryAcquireRateSlot(sender, t0 + 10_000L);
    }
    check(guard.trackedSenderCount() <= 64,
        "rate limiter map bounded <= 64, got=" + guard.trackedSenderCount());
  }

  private static Session makeSession(int charId, String account, List<EmbeddedChannel> channels) {
    EmbeddedChannel ch = new EmbeddedChannel();
    channels.add(ch);
    Session s = new Session("l071-" + charId, ch, Stage.GAME);
    s.account(account);
    s.characterId(charId);
    return s;
  }

  private static void initPvpSchema(Connection conn) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.executeUpdate("CREATE TABLE pvp_room (room_serial INTEGER PRIMARY KEY, host_id INTEGER NOT NULL, state TEXT NOT NULL)");
      st.executeUpdate("CREATE TABLE pvp_room_member (room_serial INTEGER NOT NULL, character_id INTEGER NOT NULL, player_name TEXT NOT NULL)");
      st.executeUpdate("CREATE TABLE pvp_room_invite (invite_id INTEGER PRIMARY KEY AUTOINCREMENT, room_serial INTEGER NOT NULL, inviter_id INTEGER NOT NULL, inviter_name TEXT NOT NULL, target_name TEXT NOT NULL, created_at INTEGER NOT NULL)");
    }
  }

  private static void initRaidSchema(Connection conn) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.executeUpdate("CREATE TABLE raid_instance (raid_serial INTEGER PRIMARY KEY, leader_id INTEGER NOT NULL, state TEXT NOT NULL)");
      st.executeUpdate("CREATE TABLE raid_join_invite (raid_serial INTEGER NOT NULL, target_character_id INTEGER NOT NULL, inviter_id INTEGER NOT NULL, inviter_account_id INTEGER NOT NULL, inviter_name TEXT NOT NULL, region_id TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'PENDING', created_at INTEGER NOT NULL, expires_at INTEGER NOT NULL, PRIMARY KEY (raid_serial, target_character_id))");
    }
  }

  private static void seedPvpRoom(Connection conn, int room, int hostId, String state) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement("INSERT INTO pvp_room VALUES(?,?,?)")) {
      ps.setInt(1, room);
      ps.setInt(2, hostId);
      ps.setString(3, state);
      ps.executeUpdate();
    }
  }

  private static void seedPvpMember(Connection conn, int room, int charId, String name) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement("INSERT INTO pvp_room_member VALUES(?,?,?)")) {
      ps.setInt(1, room);
      ps.setInt(2, charId);
      ps.setString(3, name);
      ps.executeUpdate();
    }
  }

  private static void seedRaid(Connection conn, int raid, int leaderId, String state) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement("INSERT INTO raid_instance VALUES(?,?,?)")) {
      ps.setInt(1, raid);
      ps.setInt(2, leaderId);
      ps.setString(3, state);
      ps.executeUpdate();
    }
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
