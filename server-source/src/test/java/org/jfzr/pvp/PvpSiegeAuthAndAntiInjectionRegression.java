/* 【模块职责】回归测试：验证攻城公会成员归属、职级踢人鉴权、OP_REFRESH_SIEGE 防刷分注入与服务端权威结算。
 * 【上游入口与下游输出】通过 P12WaveRouter 与 PvpMatchService 驱动临时 SQLite 库，校验回包结果码与落库状态。
 * 【线程模型与不变量】单线程隔离临时库执行；客户端绝不能伪造攻城积分/阶段，非本公会成员不得报名，非管理员不得踢人。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 PvpPacketHandler/PvpMatchStore 攻城逻辑后必须同时运行本测试与 PvpSiegeWatchEntryRegression。
 */
package org.jfzr.pvp;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class PvpSiegeAuthAndAntiInjectionRegression {
  private PvpSiegeAuthAndAntiInjectionRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("pvp-siege-auth-");
    try {
      verifyGuildMemberAuthAndAntiInjection(dir);
      verifyFailClosedWithoutGuildTables(dir);
    } finally {
      try (var stream = Files.list(dir)) {
        for (Path child : stream.toList()) {
          Files.deleteIfExists(child);
        }
      }
      Files.deleteIfExists(dir);
    }
    System.out.println(
        "PASS: PvpSiegeAuthAndAntiInjectionRegression (guild membership, officer kick, anti-injection, server settlement)");
  }

  private static void verifyGuildMemberAuthAndAntiInjection(Path dir) throws Exception {
    Database db = new Database(dir.resolve("siege_auth.sqlite").toString());
    try {
      seedGuildMembers(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session master = sessionFor(901, "GuildMaster");
      Session manager = sessionFor(902, "GuildManager");
      Session member = sessionFor(903, "GuildMember");
      Session otherMaster = sessionFor(904, "OtherGuildMaster");
      Session outsider = sessionFor(905, "Outsider");

      verifyJoinMembershipChecks(db, master, manager, member, otherMaster, outsider);
      verifyOfficerKickChecks(db, master, manager, member, otherMaster, outsider);
      verifyRefreshAntiInjectionAndSettlement(db, dao, master, otherMaster, outsider);
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
    }
  }

  private static void seedGuildMembers(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_guild ("
          + "id INTEGER PRIMARY KEY, guild_id TEXT NOT NULL UNIQUE, "
          + "master_character_id INTEGER, level INTEGER NOT NULL DEFAULT 1, "
          + "capacity INTEGER NOT NULL DEFAULT 50, novice INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE guild_member ("
          + "character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, "
          + "grade TEXT NOT NULL, joined_at INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO game_guild(id,guild_id,master_character_id,level,capacity,novice) VALUES"
          + "(9001,'GuildAlpha',901,5,50,0),(9002,'GuildBeta',904,5,50,0)");
      st.execute("INSERT INTO guild_member(character_id,guild_id,grade) VALUES"
          + "(901,9001,'MASTER'),(902,9001,'MANAGER'),(903,9001,'NORMAL'),(904,9002,'MASTER')");
    }
  }

  private static void verifyJoinMembershipChecks(
      Database db, Session master, Session manager, Session member,
      Session otherMaster, Session outsider) throws Exception {
    Map<String, Object> outsiderJoin = dispatchDecoded(
        db, outsider, PvpMatchService.OP_JOIN_SIEGE_ENTRY, siegeJoinBody(2, 9001L, 0));
    check(Long.valueOf(1L).equals(outsiderJoin.get("Result")), "outsider join must fail");

    Map<String, Object> outsiderWatch = dispatchDecoded(
        db, outsider, PvpMatchService.OP_JOIN_SIEGE_ENTRY, siegeJoinBody(2, 9001L, 1));
    check(Long.valueOf(1L).equals(outsiderWatch.get("Result")), "outsider watch join must fail");

    Map<String, Object> crossGuildJoin = dispatchDecoded(
        db, otherMaster, PvpMatchService.OP_JOIN_SIEGE_ENTRY, siegeJoinBody(2, 9001L, 0));
    check(Long.valueOf(1L).equals(crossGuildJoin.get("Result")), "cross-guild join must fail");

    check(queryInt(db, "SELECT COUNT(*) FROM pvp_guild_siege_entry") == 0,
        "rejected joins must not create siege entry rows");
    check(queryInt(db, "SELECT COUNT(*) FROM pvp_guild_siege_result") == 0,
        "rejected joins must not create siege result rows");

    check(Long.valueOf(0L).equals(dispatchDecoded(
        db, master, PvpMatchService.OP_JOIN_SIEGE_ENTRY, siegeJoinBody(2, 9001L, 0)).get("Result")),
        "master joins guild 9001");
    check(Long.valueOf(0L).equals(dispatchDecoded(
        db, manager, PvpMatchService.OP_JOIN_SIEGE_ENTRY, siegeJoinBody(2, 9001L, 0)).get("Result")),
        "manager joins guild 9001");
    check(Long.valueOf(0L).equals(dispatchDecoded(
        db, member, PvpMatchService.OP_JOIN_SIEGE_ENTRY, siegeJoinBody(2, 9001L, 0)).get("Result")),
        "member joins guild 9001");
    check(Long.valueOf(0L).equals(dispatchDecoded(
        db, otherMaster, PvpMatchService.OP_JOIN_SIEGE_ENTRY, siegeJoinBody(2, 9002L, 0)).get("Result")),
        "otherMaster joins guild 9002");
  }

  private static void verifyOfficerKickChecks(
      Database db, Session master, Session manager, Session member,
      Session otherMaster, Session outsider) throws Exception {
    check(Long.valueOf(1L).equals(dispatchDecoded(
        db, outsider, PvpMatchService.OP_KICK_SIEGE_ENTRY,
        siegeKickBody(2, 9001L, "GuildMember")).get("Result")), "outsider kick rejected");
    check(Long.valueOf(1L).equals(dispatchDecoded(
        db, otherMaster, PvpMatchService.OP_KICK_SIEGE_ENTRY,
        siegeKickBody(2, 9001L, "GuildMember")).get("Result")), "other guild kick rejected");
    check(Long.valueOf(1L).equals(dispatchDecoded(
        db, member, PvpMatchService.OP_KICK_SIEGE_ENTRY,
        siegeKickBody(2, 9001L, "GuildManager")).get("Result")), "normal member kick rejected");
    check("JOINED".equals(queryStr(
        db, "SELECT state FROM pvp_guild_siege_entry WHERE zone_index=2 AND character_id=902")),
        "manager remains JOINED after normal member kick attempt");

    check(Long.valueOf(0L).equals(dispatchDecoded(
        db, manager, PvpMatchService.OP_KICK_SIEGE_ENTRY,
        siegeKickBody(2, 9001L, "GuildMember")).get("Result")), "manager kick succeeds");
    check("KICKED".equals(queryStr(
        db, "SELECT state FROM pvp_guild_siege_entry WHERE zone_index=2 AND character_id=903")),
        "member marked KICKED by manager");

    check(Long.valueOf(0L).equals(dispatchDecoded(
        db, member, PvpMatchService.OP_JOIN_SIEGE_ENTRY, siegeJoinBody(2, 9001L, 0)).get("Result")),
        "member rejoins guild 9001");
    check(Long.valueOf(0L).equals(dispatchDecoded(
        db, master, PvpMatchService.OP_KICK_SIEGE_ENTRY,
        siegeKickBody(2, 9001L, "GuildMember")).get("Result")), "master kick succeeds");
    check("KICKED".equals(queryStr(
        db, "SELECT state FROM pvp_guild_siege_entry WHERE zone_index=2 AND character_id=903")),
        "member marked KICKED by master");

    check(Long.valueOf(0L).equals(dispatchDecoded(
        db, member, PvpMatchService.OP_JOIN_SIEGE_ENTRY, siegeJoinBody(2, 9001L, 0)).get("Result")),
        "member rejoins again for self-leave check");
    check(Long.valueOf(0L).equals(dispatchDecoded(
        db, member, PvpMatchService.OP_LEAVE_SIEGE_ENTRY,
        new PacketWriter().u32(2).toByteArray()).get("Result")), "member self-leave succeeds");
    check("LEFT".equals(queryStr(
        db, "SELECT state FROM pvp_guild_siege_entry WHERE zone_index=2 AND character_id=903")),
        "member state becomes LEFT");
  }

  private static void verifyRefreshAntiInjectionAndSettlement(
      Database db, P12WaveStateDao dao, Session master, Session otherMaster, Session outsider)
      throws Exception {
    byte[] forgePayload = new PacketWriter().u32(2).u64(9001L).u32(999999).u32(5).toByteArray();
    byte[] wipePayload = new PacketWriter().u32(2).u64(9001L).u32(-999999).u32(3).toByteArray();
    check(invokeRefreshResult(dao, outsider, forgePayload) == 1,
        "outsider forged OP_REFRESH_SIEGE must return Result=1");
    check(invokeRefreshResult(dao, otherMaster, forgePayload) == 1,
        "rival guild member forged OP_REFRESH_SIEGE for guild 9001 must return Result=1");
    check(invokeRefreshResult(dao, master, forgePayload) == 0,
        "active master OP_REFRESH_SIEGE returns Result=0 as read-only refresh");
    check(invokeRefreshResult(dao, master, wipePayload) == 0,
        "active master negative-delta OP_REFRESH_SIEGE returns Result=0 as read-only refresh");

    byte[] outsiderSyncUnknown = new PacketWriter().u32(2).u64(9999L).u32(0).u32(0).toByteArray();
    check(invokeRefreshResult(dao, outsider, outsiderSyncUnknown) == 1,
        "outsider read-sync for unregistered guild must fail");
    check(queryInt(db, "SELECT COUNT(*) FROM pvp_guild_siege_result WHERE guild_id=9999") == 0,
        "OP_REFRESH_SIEGE must not create rows for arbitrary guild");

    byte[] validSync = new PacketWriter().u32(2).u64(9001L).u32(0).u32(0).toByteArray();
    check(invokeRefreshResult(dao, master, validSync) == 0,
        "verified joined master read-sync succeeds");
    check(queryInt(db, "SELECT score FROM pvp_guild_siege_result WHERE zone_index=2 AND guild_id=9001") == 0,
        "score remains 0 after read-only refresh attempts");
    check(queryInt(db, "SELECT step FROM pvp_guild_siege_result WHERE zone_index=2 AND guild_id=9001") == 1,
        "step remains 1 after read-only refresh attempts");

    check(PvpMatchService.recordGuildSiegeResult(dao, 2, 9001L, 1200, false, "ACTIVE"),
        "server recordGuildSiegeResult succeeds");
    check(PvpMatchService.advanceGuildSiegeResult(dao, 2, 9001L, 350, 2),
        "server advanceGuildSiegeResult succeeds");
    check(queryInt(db, "SELECT score FROM pvp_guild_siege_result WHERE zone_index=2 AND guild_id=9001") == 1550,
        "server settlement accumulates score to 1550");
    check(queryInt(db, "SELECT step FROM pvp_guild_siege_result WHERE zone_index=2 AND guild_id=9001") == 2,
        "server settlement advances step to 2");
  }

  private static void verifyFailClosedWithoutGuildTables(Path dir) throws Exception {
    Database db = new Database(dir.resolve("siege_no_guild_table.sqlite").toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session p1 = sessionFor(951, "SoloUnitTest");
      check(Long.valueOf(1L).equals(dispatchDecoded(
          db, p1, PvpMatchService.OP_JOIN_SIEGE_ENTRY, siegeJoinBody(2, 5001L, 0)).get("Result")),
          "join must fail-closed without guild tables");
      check(Long.valueOf(1L).equals(dispatchDecoded(
          db, p1, PvpMatchService.OP_JOIN_SIEGE, siegeJoinBody(2, 5001L, 1)).get("Result")),
          "watch join must fail-closed without guild tables");
      check(Long.valueOf(1L).equals(dispatchDecoded(
          db, p1, PvpMatchService.OP_KICK_SIEGE_ENTRY, siegeKickBody(2, 5001L, "SoloUnitTest")).get("Result")),
          "kick must fail-closed without guild tables");
      byte[] forge = new PacketWriter().u32(2).u64(5001L).u32(88888).u32(4).toByteArray();
      check(invokeRefreshResult(dao, p1, forge) == 1,
          "refresh must fail-closed when guild tables are absent");
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_guild_siege_entry") == 0,
          "fail-closed join writes 0 siege entry rows");
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_guild_siege_result") == 0,
          "fail-closed join/refresh writes 0 siege result rows");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
    }
  }

  private static int invokeRefreshResult(P12WaveStateDao dao, Session session, byte[] body) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    PvpMatchService.handlePacket(
        dao, session.characterId(), session, new Packet(PvpMatchService.OP_REFRESH_SIEGE, body), overrides);
    return ((Number) overrides.getOrDefault("Result", -1)).intValue();
  }

  private static byte[] siegeJoinBody(int zoneIndex, long guildId, int isWatch) {
    return new PacketWriter().u32(zoneIndex).u64(guildId).u32(isWatch).toByteArray();
  }

  private static byte[] siegeKickBody(int zoneIndex, long guildId, String targetPlayerId) {
    return new PacketWriter()
        .u32(zoneIndex)
        .u64(guildId)
        .bytes(RoleListBuilder.wstr(targetPlayerId))
        .toByteArray();
  }

  private static Session sessionFor(int id, String account) {
    Session session = new Session("siege-auth-test-" + id, null, null);
    session.characterId(id);
    session.playerSerial(id + 80000);
    session.account(account);
    return session;
  }

  private static Map<String, Object> dispatchDecoded(
      Database db, Session session, int opcode, byte[] body) {
    var replies = new ArrayList<Packet>();
    check(P12WaveRouter.dispatch(db, session, new Packet(opcode, body), replies::add),
        "unhandled opcode: " + opcode);
    P12WaveRouter.flushBatchEngine(db);
    check(replies.size() == 1, "expected 1 reply for opcode " + opcode + ", got " + replies.size());
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), replies.getFirst().body());
  }

  private static int queryInt(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getInt(1) : -1;
    }
  }

  private static String queryStr(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getString(1) : "";
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
