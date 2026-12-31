/* 【模块职责】端到端回归测试：验证公会攻城踢人权限与防误踢、退赛清理、战报 Map 组装、观战同步与出场选序。
 * 【上游入口与下游输出】通过 P12WaveRouter 与 PvpMatchService 驱动临时 SQLite 库，校验原始二进制回包与落库状态。
 * 【线程模型与不变量】单线程隔离临时库执行；踢人绝不影响发起人，空战报返回空 Map，已结算/解散观战返回非零 Result。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更公会攻城、观战或出场顺序逻辑后必须运行本测试及 PhaseEPvpRaidRegression。
 */
package org.jfzr.pvp;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class PvpSiegeWatchEntryRegression {
  private static final byte[] EMPTY = new byte[0];

  private PvpSiegeWatchEntryRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("pvp-siege-watch-entry-");
    try {
      verifyEmptySiegeResultReadOnly(dir);
      verifyGuildSiegeJoinKickLeaveAndResult(dir);
      verifyEntryOrderAndWatchRoomInfo(dir);
    } finally {
      try (var stream = Files.list(dir)) {
        for (Path child : stream.toList()) {
          Files.deleteIfExists(child);
        }
      }
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: PvpSiegeWatchEntryRegression (siege kick/leave/result, entry order, watch sync)");
  }

  private static void verifyEmptySiegeResultReadOnly(Path dir) throws Exception {
    Path dbPath = dir.resolve("empty_siege.sqlite");
    Database db = new Database(dbPath.toString());
    try {
      Session s = sessionFor(300, "EmptyProbe");
      Packet raw = dispatchSingle(db, s, PvpMatchService.OP_SIEGE_RESULT, EMPTY);
      Map<String, Object> decoded =
          P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(PvpMatchService.OP_SIEGE_RESULT), raw.body());
      check(Long.valueOf(0L).equals(decoded.get("Result")), "empty siege result map count must be 0");
      try (Connection conn = db.open()) {
        check(!PvpMatchService.hasTable(conn, "pvp_guild_siege_result"),
            "read-only OP_SIEGE_RESULT must not create tables on empty db");
      }
      byte[] forgedEmptyRefresh =
          new PacketWriter().u32(2).u64(5001L).u32(1000000).u32(99).toByteArray();
      dispatchStateful(db, s, PvpMatchService.OP_REFRESH_SIEGE, forgedEmptyRefresh);
      check(handleRefreshSiegeResult(new P12WaveStateDao(db), s, forgedEmptyRefresh) == 1,
          "empty db OP_REFRESH_SIEGE must return Result=1");
      try (Connection conn = db.open()) {
        check(!PvpMatchService.hasTable(conn, "pvp_guild_siege_entry"),
            "read-only OP_REFRESH_SIEGE must not create pvp_guild_siege_entry on empty db");
        check(!PvpMatchService.hasTable(conn, "pvp_guild_siege_result"),
            "read-only OP_REFRESH_SIEGE must not create pvp_guild_siege_result on empty db");
      }
      Map<String, Object> watchEmpty = dispatchDecoded(db, s, PvpMatchService.OP_WATCH_ROOM_INFO, EMPTY);
      check(Long.valueOf(1L).equals(watchEmpty.get("Result")),
          "watch query on empty db must return non-zero Result");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
    }
  }

  private static void verifyGuildSiegeJoinKickLeaveAndResult(Path dir) throws Exception {
    Path dbPath = dir.resolve("siege_flow.sqlite");
    Database db = new Database(dbPath.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session s301 = sessionFor(301, "GuildLead301");
      Session s302 = sessionFor(302, "GuildMate302");
      Session s303 = sessionFor(303, "OtherGuild303");
      Session s304 = sessionFor(304, "OtherZone304");
      Session s305 = sessionFor(305, "SiegeWatch305");
      Session s306 = sessionFor(306, "GuildMgr306");
      Session s307 = sessionFor(307, "NoGuild307");
      Session s308 = sessionFor(308, "GuildMate308");

      // 空包/无效公会及缺少权威公会表时必须 fail-closed 拒绝，不能写入假记录
      Map<String, Object> invalidJoin = dispatchDecoded(db, s301, PvpMatchService.OP_JOIN_SIEGE_ENTRY, EMPTY);
      check(Long.valueOf(1L).equals(invalidJoin.get("Result")), "empty join siege must fail");
      Map<String, Object> missingTableJoin = dispatchDecoded(
          db, s301, PvpMatchService.OP_JOIN_SIEGE_ENTRY, siegeJoinBody(2, 5001L, 0));
      check(Long.valueOf(1L).equals(missingTableJoin.get("Result")),
          "join without guild tables must fail-closed");
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_guild_siege_entry") == 0,
          "invalid join must not write hardcoded zone=0 guild=0 row");

      // 初始化权威公会表与成员职级夹具，并验证跨公会/无公会冒充入场拒绝
      seedSiegeGuildFixtures(db);
      verifySpoofedGuildJoinRejected(db, s307, s303);

      // 301/302/306/308 加入 2 区 5001 公会，305 观战加入（状态必须为 WATCHING）
      byte[] joinZone2G5001 = siegeJoinBody(2, 5001L, 0);
      Map<String, Object> j301 = dispatchDecoded(db, s301, PvpMatchService.OP_JOIN_SIEGE_ENTRY, joinZone2G5001);
      Map<String, Object> j302 = dispatchDecoded(db, s302, PvpMatchService.OP_JOIN_SIEGE_ENTRY, joinZone2G5001);
      Map<String, Object> j306 = dispatchDecoded(db, s306, PvpMatchService.OP_JOIN_SIEGE_ENTRY, joinZone2G5001);
      Map<String, Object> j308 = dispatchDecoded(db, s308, PvpMatchService.OP_JOIN_SIEGE_ENTRY, joinZone2G5001);
      Map<String, Object> j305 = dispatchDecoded(db, s305, PvpMatchService.OP_JOIN_SIEGE_ENTRY,
          siegeJoinBody(2, 5001L, 1));
      long siegeRoom = ((Number) j301.get("RoomNumber")).longValue();
      check(Long.valueOf(0L).equals(j301.get("Result")) && siegeRoom > 0L
          && Long.valueOf(0L).equals(j301.get("IsWatch")), "301 joined siege entry: " + j301);
      check(Long.valueOf(0L).equals(j302.get("Result"))
          && ((Number) j302.get("RoomNumber")).longValue() == siegeRoom, "302 joined same siege room");
      check(Long.valueOf(0L).equals(j306.get("Result"))
          && ((Number) j306.get("RoomNumber")).longValue() == siegeRoom, "306 joined same siege room");
      check(Long.valueOf(0L).equals(j308.get("Result"))
          && ((Number) j308.get("RoomNumber")).longValue() == siegeRoom, "308 joined same siege room");
      check(Long.valueOf(0L).equals(j305.get("Result"))
          && ((Number) j305.get("RoomNumber")).longValue() == siegeRoom
          && Long.valueOf(1L).equals(j305.get("IsWatch")), "305 joined siege as watcher");
      check("WATCHING".equals(queryStr(db,
          "SELECT state FROM pvp_guild_siege_entry WHERE zone_index=2 AND character_id=305")),
          "watcher 305 state must be WATCHING");
      check(queryInt(db, "SELECT is_watch FROM pvp_guild_siege_entry WHERE zone_index=2 AND character_id=305") == 1,
          "watcher 305 is_watch must be 1");

      // 观战进入未开战战区不应初始化 pvp_guild_siege_result 行
      Map<String, Object> watchZone4 = dispatchDecoded(db, s305, PvpMatchService.OP_JOIN_SIEGE_ENTRY,
          siegeJoinBody(4, 5001L, 1));
      check(Long.valueOf(0L).equals(watchZone4.get("Result")), "305 watch zone 4 succeeds");
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_guild_siege_result WHERE zone_index=4 AND guild_id=5001") == 0,
          "watcher join must not initialize pvp_guild_siege_result row");
      check(Long.valueOf(0L).equals(dispatchDecoded(db, s305, PvpMatchService.OP_LEAVE_SIEGE_ENTRY,
          new PacketWriter().u32(4).toByteArray()).get("Result")), "305 leave watch zone 4 succeeds");

      Map<String, Object> joinStep = dispatchDecoded(db, s301, PvpMatchService.OP_JOIN_SIEGE, joinZone2G5001);
      check(Long.valueOf(0L).equals(joinStep.get("Result"))
          && Long.valueOf(1L).equals(joinStep.get("Step"))
          && ((Number) joinStep.get("ElapsedSecondsInCurrentStep")).floatValue() >= 0.0f,
          "OP_JOIN_SIEGE returns step and elapsed seconds: " + joinStep);

      // 303 加入 2 区 5002 公会；304 加入 3 区 5001 公会
      check(Long.valueOf(0L).equals(
          dispatchDecoded(db, s303, PvpMatchService.OP_JOIN_SIEGE_ENTRY, siegeJoinBody(2, 5002L, 0)).get("Result")),
          "303 joined guild 5002 zone 2");
      check(Long.valueOf(0L).equals(
          dispatchDecoded(db, s304, PvpMatchService.OP_JOIN_SIEGE_ENTRY, siegeJoinBody(3, 5001L, 0)).get("Result")),
          "304 joined guild 5001 zone 3");

      // 越权校验：普通成员、观战者、无权限管理员、管理员踢会长、自踢、跨公会踢、跨战区踢均应拒绝
      verifySiegeKickAuthorityGuards(db, s302, s305, s306);

      Map<String, Object> selfKick = dispatchDecoded(db, s301, PvpMatchService.OP_KICK_SIEGE_ENTRY,
          siegeKickBody(2, 5001L, "GuildLead301"));
      check(Long.valueOf(1L).equals(selfKick.get("Result")), "self kick rejected");
      check("JOINED".equals(queryStr(db, "SELECT state FROM pvp_guild_siege_entry WHERE zone_index=2 AND character_id=301")),
          "301 stays JOINED after self kick attempt");

      Map<String, Object> crossGuildKick = dispatchDecoded(db, s303, PvpMatchService.OP_KICK_SIEGE_ENTRY,
          siegeKickBody(2, 5001L, "GuildMate302"));
      check(Long.valueOf(1L).equals(crossGuildKick.get("Result")), "cross-guild kick rejected");

      Map<String, Object> crossZoneKick = dispatchDecoded(db, s301, PvpMatchService.OP_KICK_SIEGE_ENTRY,
          siegeKickBody(3, 5001L, "OtherZone304"));
      check(Long.valueOf(1L).equals(crossZoneKick.get("Result")), "cross-zone kick rejected");
      check("JOINED".equals(queryStr(db, "SELECT state FROM pvp_guild_siege_entry WHERE zone_index=3 AND character_id=304")),
          "304 stays JOINED after cross-zone kick attempt");

      // 正向踢人：会长 301 踢出普通成员 302；有 SIEGE 权限的管理员 306 踢出普通成员 308
      Map<String, Object> kickOk = dispatchDecoded(db, s301, PvpMatchService.OP_KICK_SIEGE_ENTRY,
          siegeKickBody(2, 5001L, "GuildMate302"));
      check(Long.valueOf(0L).equals(kickOk.get("Result")), "301 kick 302 succeeds: " + kickOk);
      check(Long.valueOf(5001L).equals(kickOk.get("OidGuild")), "kick reply OidGuild=5001");
      check("GuildMate302".equals(kickOk.get("PlayerId")), "kick reply PlayerId=GuildMate302");
      check("KICKED".equals(queryStr(db, "SELECT state FROM pvp_guild_siege_entry WHERE zone_index=2 AND character_id=302")),
          "302 state becomes KICKED");
      check("JOINED".equals(queryStr(db, "SELECT state FROM pvp_guild_siege_entry WHERE zone_index=2 AND character_id=301")),
          "301 state remains JOINED");
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_room_member WHERE room_serial=" + siegeRoom
          + " AND character_id=302") == 0, "302 removed from siege room");

      Map<String, Object> mgrKickOk = dispatchDecoded(db, s306, PvpMatchService.OP_KICK_SIEGE_ENTRY,
          siegeKickBody(2, 5001L, "GuildMate308"));
      check(Long.valueOf(0L).equals(mgrKickOk.get("Result")), "306 manager with SIEGE authority kick 308 succeeds");
      check("KICKED".equals(queryStr(db, "SELECT state FROM pvp_guild_siege_entry WHERE zone_index=2 AND character_id=308")),
          "308 state becomes KICKED");

      // 幂等重复踢已退出/被踢目标返回失败且不修改 301
      Map<String, Object> kickAgain = dispatchDecoded(db, s301, PvpMatchService.OP_KICK_SIEGE_ENTRY,
          siegeKickBody(2, 5001L, "GuildMate302"));
      check(Long.valueOf(1L).equals(kickAgain.get("Result")), "re-kick already kicked target rejected");
      check("JOINED".equals(queryStr(db, "SELECT state FROM pvp_guild_siege_entry WHERE zone_index=2 AND character_id=301")),
          "301 still JOINED after idempotent re-kick");

      // 观战者退场清理：305 退出 2 区后状态变为 LEFT 并清理 pvp_room_watcher
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_room_watcher WHERE room_serial=" + siegeRoom
          + " AND character_id=305") == 1, "305 registered in pvp_room_watcher before leave");
      Map<String, Object> leave305 = dispatchDecoded(db, s305, PvpMatchService.OP_LEAVE_SIEGE_ENTRY,
          new PacketWriter().u32(2).toByteArray());
      check(Long.valueOf(0L).equals(leave305.get("Result")), "305 watcher leave siege succeeds");
      check("LEFT".equals(queryStr(db, "SELECT state FROM pvp_guild_siege_entry WHERE zone_index=2 AND character_id=305")),
          "305 state becomes LEFT");
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_room_watcher WHERE room_serial=" + siegeRoom
          + " AND character_id=305") == 0, "305 removed from pvp_room_watcher");

      // 退赛清理：301 主动退赛清理自身状态并释放攻城房席位
      Map<String, Object> leave301 = dispatchDecoded(db, s301, PvpMatchService.OP_LEAVE_SIEGE_ENTRY,
          new PacketWriter().u32(2).toByteArray());
      check(Long.valueOf(0L).equals(leave301.get("Result")), "301 leave siege succeeds");
      check("LEFT".equals(queryStr(db, "SELECT state FROM pvp_guild_siege_entry WHERE zone_index=2 AND character_id=301")),
          "301 state becomes LEFT");
      check(queryInt(db, "SELECT COUNT(*) FROM pvp_room_member WHERE room_serial=" + siegeRoom
          + " AND character_id=301") == 0, "301 removed from siege room");

      // 304 空包退赛自动解析活跃战区 3 并结算空攻城房
      int zone3Room = queryInt(db, "SELECT room_serial FROM pvp_guild_siege_entry WHERE zone_index=3 AND character_id=304");
      Map<String, Object> leave304 = dispatchDecoded(db, s304, PvpMatchService.OP_LEAVE_SIEGE_ENTRY, EMPTY);
      check(Long.valueOf(0L).equals(leave304.get("Result")), "304 auto-zone leave succeeds");
      check("LEFT".equals(queryStr(db, "SELECT state FROM pvp_guild_siege_entry WHERE zone_index=3 AND character_id=304")),
          "304 state becomes LEFT");
      check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=" + zone3Room)),
          "empty zone3 siege room settled on leave");

      // 攻城战报持久化与 Map 编码
      Packet emptyZoneResult = dispatchSingle(db, s301, PvpMatchService.OP_SIEGE_RESULT,
          new PacketWriter().u32(99).toByteArray());
      Map<String, Object> emptyZoneDecoded = P12BinaryWireCodec.decodeReply(
          P12BinaryWireCodec.route(PvpMatchService.OP_SIEGE_RESULT), emptyZoneResult.body());
      check(Long.valueOf(0L).equals(emptyZoneDecoded.get("Result")), "zone 99 with no result returns empty map");

      check(PvpMatchService.recordGuildSiegeResult(dao, 2, 5001L, 1200, true, "VICTORY"),
          "record guild siege result");
      verifySiegeRefreshReadOnlySecurity(db, dao, s301, s303, s305, s307);
      dispatchStateful(db, s303, PvpMatchService.OP_REFRESH_SIEGE,
          new PacketWriter().u32(2).u64(5001L).u32(300).u32(2).toByteArray());
      Packet blockedPacket = dispatchSingle(db, s301, PvpMatchService.OP_SIEGE_RESULT,
          new PacketWriter().u32(2).toByteArray());
      verifySiegeResultMapWire(blockedPacket.body(), 2, 5001L, 1200, true, "VICTORY");
      check(queryInt(db, "SELECT step FROM pvp_guild_siege_result WHERE zone_index=2 AND guild_id=5001") == 1,
          "client OP_REFRESH_SIEGE must not override siege step");
      check(PvpMatchService.advanceGuildSiegeResult(dao, 2, 5001L, 300, 2),
          "server-side siege settlement delta succeeds");
      Packet resultPacket = dispatchSingle(db, s301, PvpMatchService.OP_SIEGE_RESULT,
          new PacketWriter().u32(2).toByteArray());
      verifySiegeResultMapWire(resultPacket.body(), 2, 5001L, 1500, true, "VICTORY");
      check(queryInt(db, "SELECT step FROM pvp_guild_siege_result WHERE zone_index=2 AND guild_id=5001") == 2,
          "server-side siege settlement advances step");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
    }
  }

  private static void verifySiegeRefreshReadOnlySecurity(
      Database db, P12WaveStateDao dao, Session left301, Session rival303, Session watcher305,
      Session guildless307) throws Exception {
    byte[] inflatePayload = new PacketWriter().u32(2).u64(5001L).u32(999999).u32(99).toByteArray();
    byte[] wipePayload = new PacketWriter().u32(2).u64(5001L).u32(-999999).u32(0).toByteArray();
    byte[] fakeRowPayload = new PacketWriter().u32(9).u64(9999L).u32(500).u32(3).toByteArray();

    // 1. 无公会/未参战角色篡改 5001 积分、清零积分或伪造不存在战区/公会行均须拒绝且零落库变更
    dispatchStateful(db, guildless307, PvpMatchService.OP_REFRESH_SIEGE, inflatePayload);
    dispatchStateful(db, guildless307, PvpMatchService.OP_REFRESH_SIEGE, wipePayload);
    dispatchStateful(db, guildless307, PvpMatchService.OP_REFRESH_SIEGE, fakeRowPayload);
    check(handleRefreshSiegeResult(dao, guildless307, inflatePayload) == 1,
        "guildless outsider inflate refresh must return Result=1");
    check(handleRefreshSiegeResult(dao, guildless307, wipePayload) == 1,
        "guildless outsider wipe refresh must return Result=1");
    check(handleRefreshSiegeResult(dao, guildless307, fakeRowPayload) == 1,
        "guildless outsider fake-row refresh must return Result=1");
    check(handleRefreshSiegeResult(dao, left301, inflatePayload) == 1,
        "already-left participant refresh must return Result=1");
    check(queryInt(db, "SELECT COUNT(*) FROM pvp_guild_siege_result WHERE zone_index=9 AND guild_id=9999") == 0,
        "forged refresh must not create new siege result row");

    // 2. 敌对公会参战者 s303 (guild 5002) 向 5001 发送正负分篡改必须拒绝 (Result=1) 且不得改分
    byte[] rivalTamper = new PacketWriter().u32(2).u64(5001L).u32(300).u32(2).toByteArray();
    dispatchStateful(db, rival303, PvpMatchService.OP_REFRESH_SIEGE, rivalTamper);
    check(handleRefreshSiegeResult(dao, rival303, rivalTamper) == 1,
        "rival guild member targeting 5001 must return Result=1");
    check(handleRefreshSiegeResult(dao, rival303, inflatePayload) == 1,
        "rival guild member inflate targeting 5001 must return Result=1");
    check(handleRefreshSiegeResult(dao, rival303, wipePayload) == 1,
        "rival guild member wipe targeting 5001 must return Result=1");
    byte[] rivalOwnZone = new PacketWriter().u32(2).u64(5002L).u32(777).u32(4).toByteArray();
    check(handleRefreshSiegeResult(dao, rival303, rivalOwnZone) == 0,
        "rival guild member refreshing own guild 5002 returns Result=0 without writing score/step");
    check(queryInt(db, "SELECT score FROM pvp_guild_siege_result WHERE zone_index=2 AND guild_id=5002") == 0,
        "5002 guild siege score remains 0 after own-guild refresh");
    check(queryInt(db, "SELECT step FROM pvp_guild_siege_result WHERE zone_index=2 AND guild_id=5002") == 1,
        "5002 guild siege step remains 1 after own-guild refresh");
    check(handleRefreshSiegeResult(dao, rival303, new PacketWriter().u32(3).toByteArray()) == 1,
        "mismatched zone refresh must return Result=1");

    // 3. 5001 公会活跃参战者发送非零分差/阶段覆盖仅做只读校验，返回 Result=0 且不改变积分与阶段
    Session active5001 = sessionFor(309, "GuildActive309");
    check(Long.valueOf(0L).equals(
        dispatchDecoded(db, active5001, PvpMatchService.OP_JOIN_SIEGE_ENTRY, siegeJoinBody(2, 5001L, 0))
            .get("Result")), "309 joined guild 5001 zone 2");
    byte[] memberTamper = new PacketWriter().u32(2).u64(5001L).u32(500).u32(5).toByteArray();
    dispatchStateful(db, active5001, PvpMatchService.OP_REFRESH_SIEGE, memberTamper);
    check(handleRefreshSiegeResult(dao, active5001, memberTamper) == 0,
        "5001 active participant refresh with zone=2 guild=5001 returns Result=0");
    check(handleRefreshSiegeResult(dao, active5001, wipePayload) == 0,
        "5001 active participant refresh ignores negative scoreDelta and returns Result=0");
    check(handleRefreshSiegeResult(dao, active5001, EMPTY) == 0,
        "5001 active participant unique empty-body refresh returns Result=0");

    // 4. 多战区同时参战时，空包未指定战区/公会必须拒绝（仅允许回落到唯一活跃记录），显式指定仍成功
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO pvp_guild_siege_entry("
          + "zone_index,guild_id,character_id,player_name,state,room_serial,is_watch,updated_at) "
          + "VALUES(5,5001,309,'GuildActive309','JOINED',1,0,1)");
      st.execute("INSERT INTO pvp_guild_siege_result("
          + "zone_index,guild_id,score,is_winner,state,step,step_started_at,updated_at) "
          + "VALUES(5,5001,0,0,'ACTIVE',1,1,1)");
    }
    check(handleRefreshSiegeResult(dao, active5001, EMPTY) == 1,
        "ambiguous empty-body refresh across multiple active zones must return Result=1");
    check(handleRefreshSiegeResult(dao, active5001, memberTamper) == 0,
        "explicit zone=2 guild=5001 refresh still succeeds when active in multiple zones");
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM pvp_guild_siege_entry WHERE zone_index=5 AND character_id=309");
      st.execute("DELETE FROM pvp_guild_siege_result WHERE zone_index=5 AND guild_id=5001");
    }

    // 5. 新手公会或缺少 pvp_guild_siege_result 行时必须 Fail-Closed 拒绝
    verifyNoviceAndMissingResultRefreshGuards(db, dao);

    // 6. 观战者 s305 发送刷新不被识别为参战者且无写库副作用
    dispatchStateful(db, watcher305, PvpMatchService.OP_REFRESH_SIEGE, memberTamper);
    check(handleRefreshSiegeResult(dao, watcher305, memberTamper) == 1,
        "watcher refresh with zone=2 must return Result=1");
    check(handleRefreshSiegeResult(dao, watcher305, EMPTY) == 1,
        "watcher empty-body refresh must return Result=1");

    check(queryInt(db, "SELECT score FROM pvp_guild_siege_result WHERE zone_index=2 AND guild_id=5001") == 1200,
        "5001 guild siege score must remain 1200 after all refresh attempts");
    check(queryInt(db, "SELECT step FROM pvp_guild_siege_result WHERE zone_index=2 AND guild_id=5001") == 1,
        "5001 guild siege step must remain 1 after all refresh attempts");
  }

  private static void verifyNoviceAndMissingResultRefreshGuards(
      Database db, P12WaveStateDao dao) throws Exception {
    Session novice310 = sessionFor(310, "NoviceGuild310");
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO pvp_guild_siege_entry("
          + "zone_index,guild_id,character_id,player_name,state,room_serial,is_watch,updated_at) "
          + "VALUES(6,5003,310,'NoviceGuild310','JOINED',1,0,1)");
      st.execute("INSERT INTO pvp_guild_siege_result("
          + "zone_index,guild_id,score,is_winner,state,step,step_started_at,updated_at) "
          + "VALUES(6,5003,100,0,'ACTIVE',1,1,1)");
      st.execute("INSERT INTO pvp_guild_siege_entry("
          + "zone_index,guild_id,character_id,player_name,state,room_serial,is_watch,updated_at) "
          + "VALUES(7,5001,309,'GuildActive309','JOINED',1,0,1)");
    }
    byte[] noviceReq = new PacketWriter().u32(6).u64(5003L).u32(500).u32(2).toByteArray();
    check(handleRefreshSiegeResult(dao, novice310, noviceReq) == 1,
        "novice guild member refresh must return Result=1");
    check(queryInt(db, "SELECT score FROM pvp_guild_siege_result WHERE zone_index=6 AND guild_id=5003") == 100,
        "novice guild score remains unchanged");
    Session active5001 = sessionFor(309, "GuildActive309");
    byte[] missingResultReq = new PacketWriter().u32(7).u64(5001L).u32(500).u32(2).toByteArray();
    check(handleRefreshSiegeResult(dao, active5001, missingResultReq) == 1,
        "refresh without existing pvp_guild_siege_result row must return Result=1");
    check(queryInt(db, "SELECT COUNT(*) FROM pvp_guild_siege_result WHERE zone_index=7 AND guild_id=5001") == 0,
        "refresh must not auto-create missing pvp_guild_siege_result row");
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM pvp_guild_siege_entry WHERE zone_index IN (6,7)");
      st.execute("DELETE FROM pvp_guild_siege_result WHERE zone_index=6");
    }
  }

  private static int handleRefreshSiegeResult(P12WaveStateDao dao, Session session, byte[] body) {
    Map<String, Object> overrides = new HashMap<>();
    PvpPacketHandler.handle(dao, session.characterId(), session,
        new Packet(PvpMatchService.OP_REFRESH_SIEGE, body), overrides);
    return ((Number) overrides.get("Result")).intValue();
  }

  private static void verifyEntryOrderAndWatchRoomInfo(Path dir) throws Exception {
    Path dbPath = dir.resolve("entry_watch.sqlite");
    Database db = new Database(dbPath.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session red1 = sessionFor(401, "Red401");
      Session red2 = sessionFor(402, "Red402");
      Session blue1 = sessionFor(403, "Blue403");
      Session blue2 = sessionFor(404, "Blue404");
      Session watcher = sessionFor(405, "Watcher405");
      Session outsider = sessionFor(499, "Outsider499");

      check(Long.valueOf(1L).equals(
          dispatchDecoded(db, outsider, PvpMatchService.OP_ENTRY_SHOW, EMPTY).get("Result")),
          "outsider OP_ENTRY_SHOW rejected");

      int room = PvpMatchService.createRoom(dao, 401, "Red401", "TeamArena", "TEAM", "Arena01", 4, 3, false);
      check(room > 0, "team room created");
      check(PvpMatchService.joinRoom(dao, room, 402, "Red402", 1), "402 joined red");
      check(PvpMatchService.joinRoom(dao, room, 403, "Blue403", 2), "403 joined blue");
      check(PvpMatchService.joinRoom(dao, room, 404, "Blue404", 2), "404 joined blue");

      check(Long.valueOf(0L).equals(
          dispatchDecoded(db, red1, PvpMatchService.OP_ENTRY_SHOW, EMPTY).get("Result")),
          "member OP_ENTRY_SHOW succeeds");

      // 402 选红队 1 号位；401 重复选 1 号位应拒绝；超范围 3 号位应拒绝
      Map<String, Object> sel402 = dispatchDecoded(db, red2, PvpMatchService.OP_ENTRY_SELECT,
          new PacketWriter().u32(1).toByteArray());
      check(Long.valueOf(0L).equals(sel402.get("Result"))
          && "Red402".equals(sel402.get("PlayerId"))
          && Long.valueOf(1L).equals(sel402.get("EntryNumber"))
          && Long.valueOf(1L).equals(sel402.get("Team")), "402 selected entry 1: " + sel402);

      Map<String, Object> dupSel401 = dispatchDecoded(db, red1, PvpMatchService.OP_ENTRY_SELECT,
          new PacketWriter().u32(1).toByteArray());
      check(Long.valueOf(1L).equals(dupSel401.get("Result")), "duplicate team entry order rejected");

      Map<String, Object> rangeSel401 = dispatchDecoded(db, red1, PvpMatchService.OP_ENTRY_SELECT,
          new PacketWriter().u32(3).toByteArray());
      check(Long.valueOf(1L).equals(rangeSel401.get("Result")), "out-of-range entry order rejected");

      // 蓝队 404 选 1 号位应允许（不同队伍独立顺位）
      Map<String, Object> sel404 = dispatchDecoded(db, blue2, PvpMatchService.OP_ENTRY_SELECT,
          new PacketWriter().u32(1).toByteArray());
      check(Long.valueOf(0L).equals(sel404.get("Result"))
          && "Blue404".equals(sel404.get("PlayerId"))
          && Long.valueOf(1L).equals(sel404.get("EntryNumber"))
          && Long.valueOf(2L).equals(sel404.get("Team")), "404 selected blue entry 1: " + sel404);

      // 超时自动按席位补齐未选成员：401 -> 2, 403 -> 2
      dispatchStateful(db, red1, PvpMatchService.OP_ENTRY_TIMEOUT, EMPTY);
      check(queryInt(db, "SELECT entry_order FROM pvp_room_member WHERE room_serial=" + room + " AND character_id=402") == 1,
          "402 keeps entry_order=1");
      check(queryInt(db, "SELECT entry_order FROM pvp_room_member WHERE room_serial=" + room + " AND character_id=401") == 2,
          "401 auto-filled entry_order=2");
      check(queryInt(db, "SELECT entry_order FROM pvp_room_member WHERE room_serial=" + room + " AND character_id=404") == 1,
          "404 keeps entry_order=1");
      check(queryInt(db, "SELECT entry_order FROM pvp_room_member WHERE room_serial=" + room + " AND character_id=403") == 2,
          "403 auto-filled entry_order=2");

      // 开赛并写入比分，验证观战权限与实时房间信息
      try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(
          "UPDATE pvp_room SET is_playing=1, state='PLAYING', red_score=2, blue_score=1, updated_at=? WHERE room_serial=?")) {
        ps.setLong(1, System.currentTimeMillis() - 5000L);
        ps.setInt(2, room);
        ps.executeUpdate();
      }
      byte[] roomReq = new PacketWriter().u32(room).toByteArray();
      Map<String, Object> unauthWatch = dispatchDecoded(db, outsider, PvpMatchService.OP_WATCH_ROOM_INFO, roomReq);
      check(Long.valueOf(1L).equals(unauthWatch.get("Result")), "outsider watch info rejected");

      check(PvpMatchService.joinWatchRoom(dao, room, 405, "Watcher405"), "watcher joined room");
      Map<String, Object> watchInfo = dispatchDecoded(db, watcher, PvpMatchService.OP_WATCH_ROOM_INFO, roomReq);
      check(Long.valueOf(0L).equals(watchInfo.get("Result")), "watcher gets Result=0: " + watchInfo);
      check(Long.valueOf(room).equals(watchInfo.get("RoomNumber")), "RoomNumber matches");
      check("Red402".equals(watchInfo.get("RedTeamActivePlayerId")), "Red active follows entry_order=1");
      check("Blue404".equals(watchInfo.get("BlueTeamActivePlayerId")), "Blue active follows entry_order=1");
      check(Long.valueOf(2L).equals(watchInfo.get("RedTeamScore")), "RedTeamScore=2");
      check(Long.valueOf(1L).equals(watchInfo.get("BlueTeamScore")), "BlueTeamScore=1");
      check(((Number) watchInfo.get("SectorTime")).longValue() >= 4L, "SectorTime reflects playing elapsed seconds");
      check(Long.valueOf(0L).equals(watchInfo.get("PvpNpcHpInfos")), "PvpNpcHpInfos encoded as empty array");

      // 房间成员本人亦可查询观战信息
      Map<String, Object> memberWatch = dispatchDecoded(db, red1, PvpMatchService.OP_WATCH_ROOM_INFO, EMPTY);
      check(Long.valueOf(0L).equals(memberWatch.get("Result"))
          && Long.valueOf(room).equals(memberWatch.get("RoomNumber")), "member watch info succeeds");

      // 房间结算或解散后，观战查询必须返回明确非零 Result
      PvpMatchService.settleMatch(dao, room, 402, 404, false);
      Map<String, Object> settledWatch = dispatchDecoded(db, watcher, PvpMatchService.OP_WATCH_ROOM_INFO, roomReq);
      check(Long.valueOf(1L).equals(settledWatch.get("Result")), "settled room watch returns non-zero Result");

      int disbandedRoom = PvpMatchService.createRoom(dao, 401, "Red401", "DisbandArena", "1V1", "Arena01", 2, 3, false);
      check(PvpMatchService.joinWatchRoom(dao, disbandedRoom, 405, "Watcher405"), "watcher joined room2");
      try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(
          "UPDATE pvp_room SET state='DISBANDED' WHERE room_serial=?")) {
        ps.setInt(1, disbandedRoom);
        ps.executeUpdate();
      }
      Map<String, Object> disbandedWatch = dispatchDecoded(db, watcher, PvpMatchService.OP_WATCH_ROOM_INFO,
          new PacketWriter().u32(disbandedRoom).toByteArray());
      check(Long.valueOf(1L).equals(disbandedWatch.get("Result")), "disbanded room watch returns non-zero Result");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
    }
  }

  private static void seedSiegeGuildFixtures(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_guild ("
          + "id INTEGER PRIMARY KEY, guild_id TEXT NOT NULL UNIQUE, "
          + "master_character_id INTEGER, level INTEGER NOT NULL DEFAULT 1, "
          + "capacity INTEGER NOT NULL DEFAULT 50, novice INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_member ("
          + "character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, "
          + "grade TEXT NOT NULL, joined_at INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_management_authority ("
          + "guild_id INTEGER NOT NULL, authority_key TEXT NOT NULL, "
          + "granted_mask INTEGER NOT NULL, updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY(guild_id, authority_key))");
      st.execute("INSERT INTO game_guild(id,guild_id,master_character_id,level,capacity,novice) "
          + "VALUES(5001,'SiegeAlpha',301,5,50,0),(5002,'SiegeBeta',303,5,50,0),"
          + "(5003,'SiegeNovice',310,1,50,1)");
      st.execute("INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES"
          + "(301,5001,'MASTER',1),(302,5001,'NORMAL',1),(304,5001,'NORMAL',1),"
          + "(305,5001,'NORMAL',1),(306,5001,'MANAGER',1),(308,5001,'NORMAL',1),"
          + "(309,5001,'NORMAL',1),(303,5002,'MASTER',1),(310,5003,'MASTER',1)");
      st.execute("INSERT INTO guild_management_authority(guild_id,authority_key,granted_mask,updated_at) "
          + "VALUES(5001,'SIEGE',0,1)");
    }
  }

  private static void verifySpoofedGuildJoinRejected(
      Database db, Session guildless, Session otherGuildMember) throws Exception {
    int[] ops = {PvpMatchService.OP_JOIN_SIEGE_ENTRY, PvpMatchService.OP_JOIN_SIEGE};
    for (int op : ops) {
      for (int watch = 0; watch <= 1; watch++) {
        byte[] body = siegeJoinBody(2, 5001L, watch);
        check(Long.valueOf(1L).equals(dispatchDecoded(db, guildless, op, body).get("Result")),
            "guildless spoof rejected op=" + op + " watch=" + watch);
        check(Long.valueOf(1L).equals(dispatchDecoded(db, otherGuildMember, op, body).get("Result")),
            "cross-guild spoof rejected op=" + op + " watch=" + watch);
      }
    }
    check(queryInt(db, "SELECT COUNT(*) FROM pvp_guild_siege_entry") == 0,
        "spoofed join attempts must not write pvp_guild_siege_entry rows");
  }

  private static void verifySiegeKickAuthorityGuards(
      Database db, Session normalMember, Session watcher, Session manager) throws Exception {
    byte[] kickMaster = siegeKickBody(2, 5001L, "GuildLead301");
    byte[] kickNormal = siegeKickBody(2, 5001L, "GuildMate302");

    check(Long.valueOf(1L).equals(
        dispatchDecoded(db, normalMember, PvpMatchService.OP_KICK_SIEGE_ENTRY, kickMaster).get("Result")),
        "normal member 302 cannot kick master 301");
    check(Long.valueOf(1L).equals(
        dispatchDecoded(db, watcher, PvpMatchService.OP_KICK_SIEGE_ENTRY, kickNormal).get("Result")),
        "watcher 305 cannot kick 302");
    check(Long.valueOf(1L).equals(
        dispatchDecoded(db, manager, PvpMatchService.OP_KICK_SIEGE_ENTRY, kickNormal).get("Result")),
        "manager 306 without SIEGE authority cannot kick 302");

    // 授予管理员 306 攻城权限后，仍禁止踢出会长 301（防下克上）
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(
        "UPDATE guild_management_authority SET granted_mask=? WHERE guild_id=5001 AND authority_key='SIEGE'")) {
      ps.setInt(1, GuildExpeditionService.AUTH_MASK_MANAGER);
      ps.executeUpdate();
    }
    check(Long.valueOf(1L).equals(
        dispatchDecoded(db, manager, PvpMatchService.OP_KICK_SIEGE_ENTRY, kickMaster).get("Result")),
        "manager 306 with SIEGE authority cannot kick master 301");
    check("JOINED".equals(queryStr(db,
        "SELECT state FROM pvp_guild_siege_entry WHERE zone_index=2 AND character_id=301")),
        "master 301 remains JOINED after unauthorized kick attempts");
    check("JOINED".equals(queryStr(db,
        "SELECT state FROM pvp_guild_siege_entry WHERE zone_index=2 AND character_id=302")),
        "member 302 remains JOINED after unauthorized kick attempts");
  }

  private static void verifySiegeResultMapWire(
      byte[] body, int expectedZone, long expectedGuild, int expectedScore,
      boolean expectedWinner, String expectedState) {
    PacketReader reader = new PacketReader(body);
    check(reader.u16() == 62622, "map field tag16 must be 62622");
    check(reader.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "map type16 must be 52878");
    long count = reader.u32();
    check(count >= 1L, "siege battle result map must be non-empty, got " + count);
    boolean matched = false;
    for (int i = 0; i < count; i++) {
      int zone = (int) reader.u32();
      long guild = reader.u64();
      int score = (int) reader.u32();
      boolean winner = reader.u8() != 0;
      int codeUnits = reader.u16();
      byte[] rawStr = reader.bytes(codeUnits * 2);
      String state = new String(rawStr, 0, rawStr.length - 2, java.nio.charset.StandardCharsets.UTF_16LE);
      if (zone == expectedZone && guild == expectedGuild) {
        check(score == expectedScore, "expected score=" + expectedScore + " got " + score);
        check(winner == expectedWinner, "expected winner=" + expectedWinner + " got " + winner);
        check(expectedState.equals(state), "expected state=" + expectedState + " got " + state);
        matched = true;
      }
    }
    check(reader.remaining() == 0, "no trailing bytes in siege result map");
    check(matched, "expected guild siege result entry not found in wire map");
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
    Session session = new Session("siege-test-" + id, null, null);
    session.characterId(id);
    session.playerSerial(id + 70000);
    session.account(account);
    return session;
  }

  private static Packet dispatchSingle(Database db, Session session, int opcode, byte[] body) {
    var replies = new ArrayList<Packet>();
    check(P12WaveRouter.dispatch(db, session, new Packet(opcode, body), replies::add),
        "unhandled opcode: " + opcode);
    P12WaveRouter.flushBatchEngine(db);
    check(replies.size() == 1, "expected 1 reply for opcode " + opcode + ", got " + replies.size());
    return replies.getFirst();
  }

  private static Map<String, Object> dispatchDecoded(
      Database db, Session session, int opcode, byte[] body) {
    Packet reply = dispatchSingle(db, session, opcode, body);
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), reply.body());
  }

  private static void dispatchStateful(Database db, Session session, int opcode, byte[] body) {
    var replies = new ArrayList<Packet>();
    check(P12WaveRouter.dispatch(db, session, new Packet(opcode, body), replies::add),
        "unhandled stateful opcode: " + opcode);
    P12WaveRouter.flushBatchEngine(db);
    check(replies.isEmpty(), "stateful opcode must not emit reply: " + opcode);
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
