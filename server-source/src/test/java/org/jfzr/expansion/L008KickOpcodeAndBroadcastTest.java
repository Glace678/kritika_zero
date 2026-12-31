// 【模块职责】验证 L008 双轨踢人 Opcode 路由、严格 12 字节投票解码、全员 S2C 团本广播与 0xF20B 鉴权守卫。
// 【上游入口与下游输出】使用临时 SQLite 库与 Netty EmbeddedChannel，覆盖正向闭环与红队回归用例。
// 【线程模型与不变量】单 JVM 串行执行；测试结束清理监听器、会话映射与临时文件，不污染全局状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L008 协议格式、投票规则或广播字段时同步补充此回归断言。
package org.jfzr.expansion;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l008.L008AntiKickPolicyEngine;
import org.jfzr.expansion.l008.L008KickWireAdapter;
import org.jfzr.expansion.l008.L008KickWireAdapter.KickVotePayload;
import org.jfzr.expansion.l008.L008RaidExpansionModule;
import org.jfzr.expansion.l008.L008RaidGuardStore;
import org.jfzr.expansion.l008.L008RaidS2cBroadcaster;
import org.jfzr.expansion.l008.L008SimpleInfoAuthGuard;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.pvp.RaidInstanceService.RaidEvent;
import org.jfzr.pvp.RaidInstanceService.RaidEventType;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L008KickOpcodeAndBroadcastTest {
  private L008KickOpcodeAndBroadcastTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l008-raid-test-");
    Path dbPath = dir.resolve("l008_raid.db");
    Path emptyDbPath = dir.resolve("l008_empty.db");
    try (Database db = new Database(dbPath.toString());
        Database emptyDb = new Database(emptyDbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12WaveStateDao emptyDao = new P12WaveStateDao(emptyDb);
      seedCharacters(dao);

      testDispatcherRegistration();
      testStrict12ByteDecoderAndInvalidPayloads();
      testBroadcastsOnExplicitInitBeforeAnyKick(dao);
      testDualTrackNoVoteDefenseAndMajorityKick(dao);
      testUnifiedAntiKickLocksTwoPlayerAndVoteGuardsViaWireAdapter(dao);
      testBroadcastsOnKickCancelStageAdvanceAndClear(dao);
      testSimpleInfoAndJoinListAuthGuardEmptyDbReadOnly(dao, emptyDao);

      System.out.println("PASS: L008KickOpcodeAndBroadcastTest (all 7 suites passed)");
    } finally {
      L008RaidS2cBroadcaster.detachListener();
      L008RaidS2cBroadcaster.clearSessions();
      System.clearProperty(L008KickWireAdapter.ALLOW_LEGACY_1BYTE_PROP);
      System.clearProperty(L008RaidExpansionModule.ENABLED_PROP);
      System.clearProperty(L008AntiKickPolicyEngine.FLAG_ENABLED);
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(emptyDbPath);
      Files.deleteIfExists(dir);
    }
  }

  private static void seedCharacters(P12WaveStateDao dao) throws Exception {
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character("
          + "id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 70,"
          + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT OR IGNORE INTO game_character(id, level, gold, dia) VALUES"
          + "(201,70,0,0),(202,70,0,0),(203,70,0,0),(204,70,0,0),"
          + "(301,70,0,0),(302,70,0,0),(303,70,0,0),(304,70,0,0),"
          + "(401,70,0,0),(402,70,0,0),(403,70,0,0),"
          + "(501,70,0,0),(502,70,0,0),(599,70,0,0),"
          + "(601,70,0,0),(602,70,0,0),(603,70,0,0),(604,70,0,0),"
          + "(701,70,0,0),(702,70,0,0),(703,70,0,0),(704,70,0,0),"
          + "(711,70,0,0),(712,70,0,0),(713,70,0,0),(714,70,0,0),"
          + "(721,70,0,0),(722,70,0,0),(723,70,0,0),(724,70,0,0),(725,70,0,0)");
    }
  }

  private static void testDispatcherRegistration() {
    var builder = new UnifiedOpcodeDispatcher.Builder<GameHandler>(op -> false);
    L008RaidExpansionModule.registerRoutes(builder, h -> null);
    var dispatcher = builder.freeze(
        P12BinaryWireCodec::supportsC2s,
        new UnifiedOpcodeDispatcher.Target<>(
            "binary", UnifiedOpcodeDispatcher.Preparation.SESSION, (h, s, p) -> {}),
        new UnifiedOpcodeDispatcher.Target<>(
            "unregistered", UnifiedOpcodeDispatcher.Preparation.UNREGISTERED, (h, s, p) -> {}));
    int[] kickOps = {0x7227, 0x7CF9, 0x4701, 0x97F0, 0x723E};
    for (int op : kickOps) {
      var target = dispatcher.resolve(op, false, false);
      check(target != null && "l008.raid.kick".equals(target.name()),
          "opcode 0x" + Integer.toHexString(op) + " routed to l008.raid.kick");
    }
    var simpleTarget = dispatcher.resolve(0xF20B, false, false);
    check(simpleTarget != null && "l008.raid.simpleInfo".equals(simpleTarget.name()),
        "0xF20B routed to l008.raid.simpleInfo");
    var joinListTarget = dispatcher.resolve(0x5785, false, false);
    check(joinListTarget != null && "l008.raid.joinList".equals(joinListTarget.name()),
        "0x5785 routed to l008.raid.joinList");
    var removeTimeoutTarget = dispatcher.resolve(0xD9CF, false, false);
    check(removeTimeoutTarget != null && "l008.raid.removeTimeout".equals(removeTimeoutTarget.name()),
        "0xD9CF routed to l008.raid.removeTimeout");
  }

  private static void testStrict12ByteDecoderAndInvalidPayloads() {
    System.setProperty(L008KickWireAdapter.ALLOW_LEGACY_1BYTE_PROP, "false");
    KickVotePayload noVote = L008KickWireAdapter.decodeKickVoteStrict(votePayload12(202L, 0));
    check(noVote.valid() && noVote.oidPlayer() == 202L && !noVote.approve() && noVote.voteResult() == 0,
        "12-byte NO vote decoded strictly");
    KickVotePayload yesVote = L008KickWireAdapter.decodeKickVoteStrict(votePayload12(202L, 1));
    check(yesVote.valid() && yesVote.oidPlayer() == 202L && yesVote.approve() && yesVote.voteResult() == 1,
        "12-byte YES vote decoded strictly");

    checkInvalid(new byte[0], "0-byte payload rejected");
    checkInvalid(new byte[] {1}, "1-byte payload rejected when legacy flag off");
    checkInvalid(new byte[] {1, 0, 0, 0}, "4-byte payload rejected");
    checkInvalid(new byte[8], "8-byte payload rejected");
    checkInvalid(votePayload12(202L, 2), "voteResult=2 rejected");
    checkInvalid(votePayload12(0L, 1), "oidPlayer=0 rejected");
    checkInvalid(votePayload12(1L << 33, 1), "oidPlayer > Integer.MAX_VALUE rejected");

    System.setProperty(L008KickWireAdapter.ALLOW_LEGACY_1BYTE_PROP, "true");
    KickVotePayload legacyNo = L008KickWireAdapter.decodeKickVoteStrict(new byte[] {0});
    KickVotePayload legacyYes = L008KickWireAdapter.decodeKickVoteStrict(new byte[] {1});
    check(legacyNo.valid() && !legacyNo.approve(), "1-byte NO allowed when legacy flag on");
    check(legacyYes.valid() && legacyYes.approve(), "1-byte YES allowed when legacy flag on");
    checkInvalid(new byte[] {2}, "1-byte value=2 still rejected");
    System.setProperty(L008KickWireAdapter.ALLOW_LEGACY_1BYTE_PROP, "false");
  }

  private static void checkInvalid(byte[] body, String msg) {
    KickVotePayload p = L008KickWireAdapter.decodeKickVoteStrict(body);
    check(!p.valid() && L008KickWireAdapter.ERR_INVALID_PAYLOAD.equals(p.errorCode()), msg);
  }

  private static void testDualTrackNoVoteDefenseAndMajorityKick(P12WaveStateDao dao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.parse("2026-12-22T12:00:00Z"));
    // 1) Legacy track 0x4701 / 0x97F0 in 3-member raid: 12-byte NO vote must NOT kick target 202.
    int raid3 = RaidInstanceService.createRaid(dao, 201, 201L, "Lead201", "LegacyTrackRaid", "SKY_RAID", 3);
    check(RaidInstanceService.joinRaid(dao, raid3, 202, 202L, "Target202", 1, wk), "202 joined");
    check(RaidInstanceService.joinRaid(dao, raid3, 203, 203L, "Voter203", 2, wk), "203 joined");
    check(RaidInstanceService.startRaid(dao, raid3, 201, wk), "raid3 started");

    Session s201 = mockSession(201, "Lead201");
    Session s202 = mockSession(202, "Target202");
    Session s203 = mockSession(203, "Voter203");
    L008RaidS2cBroadcaster.registerSession(s201);
    L008RaidS2cBroadcaster.registerSession(s202);
    L008RaidS2cBroadcaster.registerSession(s203);

    Packet startLegacy = L008KickWireAdapter.handlePacket(
        dao, s201, new Packet(0x4701, u64Bytes(202L)), null);
    check(startLegacy != null && startLegacy.opcode() == 0x322B, "0x4701 replies with 0x322B");
    Map<String, Object> startDec = P12BinaryWireCodec.decodeS2c(0x322B, startLegacy.body());
    check(Long.valueOf(0L).equals(startDec.get("Result")), "0x4701 Result=0");

    // Malformed payloads must fail without mutating DB.
    Packet bad4 = L008KickWireAdapter.handlePacket(dao, s203, new Packet(0x97F0, new byte[4]), null);
    check(bad4 != null && bad4.opcode() == 0x16CA, "bad 4B 0x97F0 replies 0x16CA");
    check(Long.valueOf(1L).equals(P12BinaryWireCodec.decodeS2c(0x16CA, bad4.body()).get("Result")),
        "bad 4B rejected");
    Packet badEnum = L008KickWireAdapter.handlePacket(
        dao, s203, new Packet(0x97F0, votePayload12(202L, 2)), null);
    check(Long.valueOf(1L).equals(P12BinaryWireCodec.decodeS2c(0x16CA, badEnum.body()).get("Result")),
        "voteResult=2 rejected");
    check(countMembers(dao, raid3) == 3, "invalid payloads did not mutate members");

    // Send 12-byte NO vote (oidPlayer=202 has non-zero low byte 0xCA, voteResult=0).
    Packet noLegacy = L008KickWireAdapter.handlePacket(
        dao, s203, new Packet(0x97F0, votePayload12(202L, 0)), null);
    check(noLegacy != null && noLegacy.opcode() == 0x16CA, "0x97F0 replies with 0x16CA");
    Map<String, Object> noDec = P12BinaryWireCodec.decodeS2c(0x16CA, noLegacy.body());
    check(Long.valueOf(0L).equals(noDec.get("Result"))
        && Long.valueOf(2L).equals(noDec.get("VoteResult")),
        "12-byte NO vote rejected kick (VoteResult=2)");
    check(countMembers(dao, raid3) == 3, "target 202 remains in raid (membersAfter == 3)");

    // 2) Standard track 0x7227 / 0x7CF9 in 4-member raid: NO vote persisted in no_voters, then YES kicks.
    int raid4 = RaidInstanceService.createRaid(dao, 301, 301L, "Lead301", "StdTrackRaid", "SKY_RAID", 3);
    check(RaidInstanceService.joinRaid(dao, raid4, 302, 302L, "Target302", 1, wk), "302 joined");
    check(RaidInstanceService.joinRaid(dao, raid4, 303, 303L, "Voter303", 2, wk), "303 joined");
    check(RaidInstanceService.joinRaid(dao, raid4, 304, 304L, "Voter304", 3, wk), "304 joined");
    check(RaidInstanceService.startRaid(dao, raid4, 301, wk), "raid4 started");

    Session s301 = mockSession(301, "Lead301");
    Session s302 = mockSession(302, "Target302");
    Session s303 = mockSession(303, "Voter303");
    Session s304 = mockSession(304, "Voter304");
    L008RaidS2cBroadcaster.registerSession(s301);
    L008RaidS2cBroadcaster.registerSession(s302);
    L008RaidS2cBroadcaster.registerSession(s303);
    L008RaidS2cBroadcaster.registerSession(s304);

    Packet startStd = L008KickWireAdapter.handlePacket(
        dao, s301, new Packet(0x7227, u64Bytes(302L)), null);
    check(startStd != null && startStd.opcode() == 0x609B, "0x7227 replies with 0x609B");
    PacketReader sr = new PacketReader(startStd.body());
    check(sr.u32() == 0L && sr.u64() == 302L, "0x609B body Result=0 OidPlayer=302");

    // Voter 303 sends 12-byte NO vote on 0x7CF9 -> recorded in no_voters, target stays.
    Packet noStd = L008KickWireAdapter.handlePacket(
        dao, s303, new Packet(0x7CF9, votePayload12(302L, 0)), null);
    check(noStd != null && noStd.opcode() == 0x93A4, "0x7CF9 replies with 0x93A4");
    PacketReader nr = new PacketReader(noStd.body());
    check(nr.u32() == 0L && nr.u32() == 0L && nr.u64() == 302L,
        "0x93A4 pending voteResult=0 after 1 NO in 4-member raid");
    String noVoters = queryString(dao, "SELECT no_voters FROM raid_kick_vote WHERE raid_serial=" + raid4);
    check("303".equals(noVoters), "no_voters persisted as '303'");
    check(countMembers(dao, raid4) == 4, "target 302 still in raid after NO vote");

    // Voter 304 sends 12-byte YES vote on 0x7CF9 -> majority (2/3) reached, target 302 kicked.
    drainPackets((EmbeddedChannel) s301.channel());
    drainPackets((EmbeddedChannel) s303.channel());
    drainPackets((EmbeddedChannel) s304.channel());
    Packet yesStd = L008KickWireAdapter.handlePacket(
        dao, s304, new Packet(0x7CF9, votePayload12(302L, 1)), null);
    check(yesStd != null && yesStd.opcode() == 0x93A4, "0x7CF9 YES replies 0x93A4");
    PacketReader yr = new PacketReader(yesStd.body());
    check(yr.u32() == 0L && yr.u32() == 1L && yr.u64() == 302L,
        "0x93A4 passed voteResult=1 OidPlayer=302");
    check(countMembers(dao, raid4) == 3, "target 302 kicked after majority YES");

    // Verify remaining members received 0xCD99 and full 0x0432 with Members + StageInfos.
    List<Packet> p301 = drainPackets((EmbeddedChannel) s301.channel());
    check(hasOpcode(p301, 0xCD99), "301 received 0xCD99 kick executed message");
    Packet setInfo = findOpcode(p301, 0x0432);
    check(setInfo != null, "301 received 0x0432 SetRaidInfo after kick");
    verifySetRaidInfoHasMembersAndStages(setInfo.body(), 3, 3);

    closeSessions(s201, s202, s203, s301, s302, s303, s304);
  }

  private static void testBroadcastsOnExplicitInitBeforeAnyKick(P12WaveStateDao dao)
      throws Exception {
    L008RaidS2cBroadcaster.detachListener();
    L008RaidS2cBroadcaster.clearSessions();
    L008RaidS2cBroadcaster.bindDao(null);
    L008RaidS2cBroadcaster.init(dao);

    String wk = RaidInstanceService.weekKey(Instant.parse("2026-12-21T12:00:00Z"));
    int raid = RaidInstanceService.createRaid(dao, 601, 601L, "Lead601", "ExplicitInitRaid", "SKY_RAID", 3);
    check(RaidInstanceService.joinRaid(dao, raid, 602, 602L, "Mate602", 2, wk), "602 joined");
    check(RaidInstanceService.joinRaid(dao, raid, 603, 603L, "Mate603", 3, wk), "603 joined");
    check(RaidInstanceService.startRaid(dao, raid, 601, wk), "explicit init raid started");

    Session s601 = mockSession(601, "Lead601");
    Session s602 = mockSession(602, "Mate602");
    Session s603 = mockSession(603, "Mate603");
    L008RaidS2cBroadcaster.registerSession(s601);
    L008RaidS2cBroadcaster.registerSession(s602);
    L008RaidS2cBroadcaster.registerSession(s603);

    // Without ever sending a kick packet, stage advance and clear must broadcast 0x3105/0x0474/0x0432.
    check(RaidInstanceService.recordCombatDamage(dao, raid, 601, 50000L), "601 damage recorded");
    check(RaidInstanceService.completeCurrentStage(dao, raid, "INIT_STAGE_1", 50) != null,
        "explicit init stage 1 done");
    List<Packet> adv602 = drainPackets((EmbeddedChannel) s602.channel());
    check(hasOpcode(adv602, 0x3105), "602 received 0x3105 before any kick packet");
    Packet advInfo = findOpcode(adv602, 0x0432);
    check(advInfo != null, "602 received 0x0432 on stage advance before any kick packet");
    verifySetRaidInfoHasMembersAndStages(advInfo.body(), 3, 3);

    check(RaidInstanceService.completeCurrentStage(dao, raid, "INIT_STAGE_2", 50) != null,
        "explicit init stage 2 done");
    drainPackets((EmbeddedChannel) s602.channel());
    RaidInstanceService.settleCombatClear(dao, raid, wk, 1000L, 10L, "");
    List<Packet> clr602 = drainPackets((EmbeddedChannel) s602.channel());
    check(hasOpcode(clr602, 0x0474), "602 received 0x0474 on clear before any kick packet");
    check(hasOpcode(clr602, 0x0432), "602 received 0x0432 on clear before any kick packet");

    closeSessions(s601, s602, s603);
    L008RaidS2cBroadcaster.detachListener();
    L008RaidS2cBroadcaster.clearSessions();
  }

  private static void testUnifiedAntiKickLocksTwoPlayerAndVoteGuardsViaWireAdapter(P12WaveStateDao dao)
      throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.parse("2026-12-22T15:00:00Z"));
    long now = System.currentTimeMillis();

    // 1) 2-player raid: both 0x7227 and 0x4701 must be rejected and target preserved.
    int raid2 = RaidInstanceService.createRaid(dao, 701, 701L, "Lead701", "TwoPlayerRaid", "SKY_RAID", 3);
    check(RaidInstanceService.joinRaid(dao, raid2, 702, 702L, "Mate702", 2, wk), "702 joined");
    check(RaidInstanceService.startRaid(dao, raid2, 701, wk), "raid2 started");
    L008RaidGuardStore.updateBossHpRatio(dao, raid2, 9_000, now);
    Session s701 = mockSession(701, "Lead701");
    Session s702 = mockSession(702, "Mate702");
    L008RaidS2cBroadcaster.registerSession(s701);
    L008RaidS2cBroadcaster.registerSession(s702);

    Packet std2 = L008KickWireAdapter.handlePacket(dao, s701, new Packet(0x7227, u64Bytes(702L)), null);
    check(std2 != null && new PacketReader(std2.body()).u32() == RaidInstanceService.COND_INVALID_STATE,
        "2-player 0x7227 rejected with COND_INVALID_STATE");
    Packet leg2 = L008KickWireAdapter.handlePacket(dao, s701, new Packet(0x4701, u64Bytes(702L)), null);
    check(leg2 != null
        && Long.valueOf(RaidInstanceService.COND_INVALID_STATE).equals(
            P12BinaryWireCodec.decodeS2c(0x322B, leg2.body()).get("Result")),
        "2-player 0x4701 rejected with COND_INVALID_STATE");
    check(countMembers(dao, raid2) == 2, "2-player target 702 retained");

    // 2) Boss HP <= 30%, final phase fallback, and settlement lock via handlePacket on all 4 opcodes.
    int raidLock = RaidInstanceService.createRaid(dao, 711, 711L, "Lead711", "LockRaid", "SKY_RAID", 3);
    check(RaidInstanceService.joinRaid(dao, raidLock, 712, 712L, "Mate712", 2, wk), "712 joined");
    check(RaidInstanceService.joinRaid(dao, raidLock, 713, 713L, "Mate713", 3, wk), "713 joined");
    check(RaidInstanceService.joinRaid(dao, raidLock, 714, 714L, "Carry714", 4, wk), "714 joined");
    check(RaidInstanceService.startRaid(dao, raidLock, 711, wk), "raidLock started");
    RaidInstanceService.recordMemberDamage(dao, raidLock, 714, 8_880_000L);
    L008RaidGuardStore.updateBossHpRatio(dao, raidLock, 5_000, now);

    Session s711 = mockSession(711, "Lead711");
    Session s712 = mockSession(712, "Mate712");
    Session s713 = mockSession(713, "Mate713");
    L008RaidS2cBroadcaster.registerSession(s711);
    L008RaidS2cBroadcaster.registerSession(s712);
    L008RaidS2cBroadcaster.registerSession(s713);

    // Start vote at 50% HP, then drop Boss HP to 30%.
    Packet startOk = L008KickWireAdapter.handlePacket(dao, s711, new Packet(0x7227, u64Bytes(714L)), null);
    check(startOk != null && new PacketReader(startOk.body()).u32() == 0L, "vote started at 50% HP");
    L008RaidGuardStore.updateBossHpRatio(dao, raidLock, 3_000, now + 100);
    drainPackets((EmbeddedChannel) s711.channel());
    drainPackets((EmbeddedChannel) s712.channel());
    drainPackets((EmbeddedChannel) s713.channel());

    Packet blk7227 = L008KickWireAdapter.handlePacket(dao, s711, new Packet(0x7227, u64Bytes(714L)), null);
    check(new PacketReader(blk7227.body()).u32() == RaidInstanceService.COND_INVALID_STATE,
        "0x7227 blocked at 30% HP");
    check(hasOpcode(drainPackets((EmbeddedChannel) s711.channel()), 0xCD99),
        "0xCD99 protection notice pushed on blocked 0x7227");

    Packet blk4701 = L008KickWireAdapter.handlePacket(dao, s711, new Packet(0x4701, u64Bytes(714L)), null);
    check(Long.valueOf(RaidInstanceService.COND_INVALID_STATE).equals(
        P12BinaryWireCodec.decodeS2c(0x322B, blk4701.body()).get("Result")),
        "0x4701 blocked at 30% HP");

    Packet blk7CF9 = L008KickWireAdapter.handlePacket(
        dao, s712, new Packet(0x7CF9, votePayload12(714L, 1)), null);
    check(new PacketReader(blk7CF9.body()).u32() == RaidInstanceService.COND_INVALID_STATE,
        "0x7CF9 blocked at 30% HP");
    check(hasOpcode(drainPackets((EmbeddedChannel) s712.channel()), 0xCD99),
        "0xCD99 protection notice pushed on blocked 0x7CF9");

    Packet blk97F0 = L008KickWireAdapter.handlePacket(
        dao, s713, new Packet(0x97F0, votePayload12(714L, 1)), null);
    check(Long.valueOf(RaidInstanceService.COND_INVALID_STATE).equals(
        P12BinaryWireCodec.decodeS2c(0x16CA, blk97F0.body()).get("Result")),
        "0x97F0 blocked at 30% HP");
    check(hasOpcode(drainPackets((EmbeddedChannel) s713.channel()), 0xCD99),
        "0xCD99 protection notice pushed on blocked 0x97F0");

    var escrow = L008RaidGuardStore.loadEscrow(dao, raidLock, 714);
    check(escrow != null && escrow.peakDamageDealt() == 8_880_000L,
        "target contribution escrowed in l008_raid_contrib_escrow");
    check(countMembers(dao, raidLock) == 4, "all 4 members retained under low-HP lock");

    // Settlement lock check after resetOnRaidRetry.
    L008RaidGuardStore.resetOnRaidRetry(dao, raidLock, now + 200);
    L008RaidGuardStore.engageSettlementLock(dao, raidLock, 60_000L, now + 300);
    Packet blkSettle = L008KickWireAdapter.handlePacket(
        dao, s712, new Packet(0x7CF9, votePayload12(714L, 1)), null);
    check(new PacketReader(blkSettle.body()).u32() == RaidInstanceService.COND_INVALID_STATE,
        "0x7CF9 blocked under settlement lock");

    // 3) Delayed member excluded from denominator, forged oidPlayer, overflow, same-account, KICKED event.
    int raidVote = RaidInstanceService.createRaid(dao, 721, 721L, "Lead721", "VoteGuardRaid", "SKY_RAID", 3);
    check(RaidInstanceService.joinRaid(dao, raidVote, 722, 722L, "Mate722", 2, wk), "722 joined");
    check(RaidInstanceService.joinRaid(dao, raidVote, 723, 723L, "Target723", 3, wk), "723 joined");
    check(RaidInstanceService.joinRaid(dao, raidVote, 724, 724L, "Delay724", 4, wk), "724 joined");
    check(RaidInstanceService.joinRaid(dao, raidVote, 725, 725L, "Delay725", 1, wk), "725 joined");
    check(RaidInstanceService.startRaid(dao, raidVote, 721, wk), "raidVote started");
    L008RaidGuardStore.updateBossHpRatio(dao, raidVote, 9_000, now);
    check(RaidInstanceService.markMemberDelayed(dao, raidVote, 724, now - 5_000L), "724 delayed");
    check(RaidInstanceService.markMemberDelayed(dao, raidVote, 725, now - 5_000L), "725 delayed");

    Session s721 = mockSession(721, "Lead721");
    Session s722 = mockSession(722, "Mate722");
    L008RaidS2cBroadcaster.registerSession(s721);
    L008RaidS2cBroadcaster.registerSession(s722);

    check(new PacketReader(L008KickWireAdapter.handlePacket(
        dao, s721, new Packet(0x7227, u64Bytes(723L)), null).body()).u32() == 0L,
        "vote started against 723");

    // Forged oidPlayer != 723 and u64 overflow rejected without mutating DB.
    check(new PacketReader(L008KickWireAdapter.handlePacket(
        dao, s722, new Packet(0x7CF9, votePayload12(724L, 1)), null).body()).u32() == 1L,
        "forged oidPlayer rejected via handlePacket");
    check(new PacketReader(L008KickWireAdapter.handlePacket(
        dao, s722, new Packet(0x7CF9, votePayload12(1L << 33, 1)), null).body()).u32() == 1L,
        "overflow oidPlayer rejected via handlePacket");
    check(countMembers(dao, raidVote) == 5, "forged/overflow vote did not mutate members");

    // Valid YES from 722 -> 2/2 online voters pass despite 2 delayed members, emits KICKED event.
    List<RaidEvent> kickedEvents = new ArrayList<>();
    RaidInstanceService.RaidEventListener prev = RaidInstanceService.eventListener();
    RaidInstanceService.setEventListener(ev -> {
      kickedEvents.add(ev);
      if (prev != null) {
        prev.onEvent(ev);
      }
    });
    try {
      Packet pass722 = L008KickWireAdapter.handlePacket(
          dao, s722, new Packet(0x7CF9, votePayload12(723L, 1)), null);
      PacketReader pr = new PacketReader(pass722.body());
      check(pr.u32() == 0L && pr.u32() == 1L && pr.u64() == 723L,
          "online 2/2 majority passed vote despite 2 delayed members");
      check(countMembers(dao, raidVote) == 4, "723 kicked");
      check(kickedEvents.stream().anyMatch(
          e -> e.type() == RaidEventType.KICKED && e.raidSerial() == raidVote && e.targetId() == 723),
          "RaidEventType.KICKED emitted via handlePacket");
    } finally {
      RaidInstanceService.setEventListener(prev);
    }

    closeSessions(s701, s702, s711, s712, s713, s721, s722);
  }

  private static void testBroadcastsOnKickCancelStageAdvanceAndClear(P12WaveStateDao dao)
      throws Exception {
    L008RaidS2cBroadcaster.clearSessions();
    L008RaidS2cBroadcaster.init(dao);

    String wk = RaidInstanceService.weekKey(Instant.parse("2026-12-23T12:00:00Z"));
    int raid = RaidInstanceService.createRaid(dao, 401, 401L, "Lead401", "BroadcastRaid", "SKY_RAID", 3);
    check(RaidInstanceService.joinRaid(dao, raid, 402, 402L, "Mate402", 2, wk), "402 joined");
    check(RaidInstanceService.joinRaid(dao, raid, 403, 403L, "Mate403", 3, wk), "403 joined");
    check(RaidInstanceService.startRaid(dao, raid, 401, wk), "broadcast raid started");

    Session s401 = mockSession(401, "Lead401");
    Session s402 = mockSession(402, "Mate402");
    Session s403 = mockSession(403, "Mate403");
    L008RaidS2cBroadcaster.registerSession(s401);
    L008RaidS2cBroadcaster.registerSession(s402);
    L008RaidS2cBroadcaster.registerSession(s403);

    // Kick start + cancel broadcasts 0xCD99 to all members.
    L008KickWireAdapter.handlePacket(dao, s401, new Packet(0x7227, u64Bytes(402L)), null);
    List<Packet> startPkts = drainPackets((EmbeddedChannel) s403.channel());
    check(hasOpcode(startPkts, 0xCD99), "403 received 0xCD99 on kick vote start");

    Packet cancelReply = L008KickWireAdapter.handlePacket(dao, s401, new Packet(0x723E, new byte[0]), null);
    check(cancelReply != null && cancelReply.opcode() == 0x538C, "0x723E replies 0x538C");
    check(hasOpcode(drainPackets((EmbeddedChannel) s403.channel()), 0xCD99),
        "403 received 0xCD99 on kick cancel");

    // Revoked session must not receive broadcasts.
    s403.revoke();
    drainPackets((EmbeddedChannel) s401.channel());
    drainPackets((EmbeddedChannel) s402.channel());
    drainPackets((EmbeddedChannel) s403.channel());

    // Stage advance triggers 0x3105 + full 0x0432 via attached RaidEventListener.
    check(RaidInstanceService.recordCombatDamage(dao, raid, 401, 50000L), "damage recorded");
    check(RaidInstanceService.completeCurrentStage(dao, raid, "STAGE_1", 50) != null, "stage 1 done");
    List<Packet> adv402 = drainPackets((EmbeddedChannel) s402.channel());
    check(hasOpcode(adv402, 0x3105), "402 received 0x3105 UpdateRaidStageState");
    Packet advInfo = findOpcode(adv402, 0x0432);
    check(advInfo != null, "402 received 0x0432 on stage advance");
    verifySetRaidInfoHasMembersAndStages(advInfo.body(), 3, 3);
    check(drainPackets((EmbeddedChannel) s403.channel()).isEmpty(), "revoked 403 received no broadcast");

    // At phase 2 of 3 with no Boss HP reported, final-phase fallback lock blocks 0x7227 via handlePacket.
    drainPackets((EmbeddedChannel) s401.channel());
    Packet finalPhaseBlk = L008KickWireAdapter.handlePacket(dao, s401, new Packet(0x7227, u64Bytes(402L)), null);
    check(new PacketReader(finalPhaseBlk.body()).u32() == RaidInstanceService.COND_INVALID_STATE,
        "final-phase fallback blocks 0x7227 via handlePacket");
    check(hasOpcode(drainPackets((EmbeddedChannel) s401.channel()), 0xCD99),
        "final-phase fallback pushes 0xCD99 notice via handlePacket");

    // Complete stage 2 (phase 2 -> 3) and settle clear -> triggers 0x0474 RaidStageClear + 0x0432.
    check(RaidInstanceService.completeCurrentStage(dao, raid, "STAGE_2", 50) != null, "stage 2 done");
    drainPackets((EmbeddedChannel) s402.channel());
    RaidInstanceService.settleCombatClear(dao, raid, wk, 1000L, 10L, "");
    List<Packet> clr402 = drainPackets((EmbeddedChannel) s402.channel());
    check(hasOpcode(clr402, 0x0474), "402 received 0x0474 RaidStageClear on CLEARED");
    check(hasOpcode(clr402, 0x0432), "402 received 0x0432 SetRaidInfo on CLEARED");

    closeSessions(s401, s402, s403);
    L008RaidS2cBroadcaster.detachListener();
  }

  private static void testSimpleInfoAndJoinListAuthGuardEmptyDbReadOnly(
      P12WaveStateDao dao, P12WaveStateDao emptyDao) throws Exception {
    String wk = RaidInstanceService.weekKey(Instant.parse("2026-12-24T12:00:00Z"));
    int recruitingRaid =
        RaidInstanceService.createRaid(dao, 501, 501L, "Lead501", "PublicRecruit", "SKY_RAID", 2);
    int inProgressRaid =
        RaidInstanceService.createRaid(dao, 502, 502L, "Lead502", "SecretActive", "SKY_RAID", 2);
    check(RaidInstanceService.startRaid(dao, inProgressRaid, 502, wk), "secret raid started");

    Session outsider = mockSession(599, "Outsider599");
    Session member = mockSession(502, "Lead502");

    // Non-member querying IN_PROGRESS raid -> denied, no title/members leaked.
    Packet denied = L008SimpleInfoAuthGuard.handleSimpleInfo(
        dao, outsider, new Packet(0xF20B, u32Bytes(inProgressRaid)), null);
    check(denied != null && denied.opcode() == L008SimpleInfoAuthGuard.S2C_REQ_SIMPLE_INFO,
        "denied reply has S2C_REQ_SIMPLE_INFO opcode");
    Map<String, Object> deniedDec = P12BinaryWireCodec.decodeS2c(
        L008SimpleInfoAuthGuard.S2C_REQ_SIMPLE_INFO, denied.body());
    check(Long.valueOf(1L).equals(deniedDec.get("Result")), "outsider IN_PROGRESS denied Result=1");
    check("".equals(deniedDec.get("Title")), "outsider denied leaks empty Title");

    // Member querying IN_PROGRESS raid -> allowed.
    Packet memberOk = L008SimpleInfoAuthGuard.handleSimpleInfo(
        dao, member, new Packet(0xF20B, u32Bytes(inProgressRaid)), null);
    check(readLeadingResult(memberOk.body()) == 0L, "member IN_PROGRESS allowed Result=0");

    // Non-member querying public RECRUITING raid -> allowed.
    Packet publicOk = L008SimpleInfoAuthGuard.handleSimpleInfo(
        dao, outsider, new Packet(0xF20B, u32Bytes(recruitingRaid)), null);
    check(readLeadingResult(publicOk.body()) == 0L, "outsider RECRUITING allowed Result=0");

    // Empty DB query must not create raid_instance table.
    Packet emptyReply = L008SimpleInfoAuthGuard.handleSimpleInfo(
        emptyDao, outsider, new Packet(0xF20B, u32Bytes(1)), null);
    check(readLeadingResult(emptyReply.body()) == 1L, "empty DB returns Result=1");

    // 0x5785 (OP_REQ_JOIN_LIST): outsider querying another raid's join list denied.
    Packet joinDenied = L008SimpleInfoAuthGuard.handleJoinRequesterList(
        dao, outsider, new Packet(0x5785, u32Bytes(recruitingRaid)), null);
    check(joinDenied != null && joinDenied.opcode() == L008SimpleInfoAuthGuard.S2C_REQ_JOIN_LIST,
        "0x5785 denied replies with S2C_REQ_JOIN_LIST (1334)");
    check(readLeadingResult(joinDenied.body()) == 1L, "outsider 0x5785 denied Result=1");

    // 0x5785: leader/member querying own raid allowed.
    Session leader501 = mockSession(501, "Lead501");
    Packet joinAllowed = L008SimpleInfoAuthGuard.handleJoinRequesterList(
        dao, leader501, new Packet(0x5785, u32Bytes(recruitingRaid)), null);
    check(joinAllowed != null && joinAllowed.opcode() == L008SimpleInfoAuthGuard.S2C_REQ_JOIN_LIST,
        "0x5785 allowed replies with S2C_REQ_JOIN_LIST (1334)");
    check(readLeadingResult(joinAllowed.body()) == 0L, "leader 0x5785 allowed Result=0");

    // 0x5785 on empty DB denied and creates zero raid tables.
    Packet emptyJoin = L008SimpleInfoAuthGuard.handleJoinRequesterList(
        emptyDao, outsider, new Packet(0x5785, u32Bytes(1)), null);
    check(readLeadingResult(emptyJoin.body()) == 1L, "empty DB 0x5785 returns Result=1");
    try (Connection conn = emptyDao.database().open()) {
      check(!RaidInstanceService.hasRaidTable(conn), "empty DB created zero raid tables");
    }

    closeSessions(outsider, member, leader501);
  }

  private static void verifySetRaidInfoHasMembersAndStages(
      byte[] body, int expectedMembers, int expectedStages) {
    PacketReader r = new PacketReader(body);
    r.u16(); // struct tag
    r.u16(); // struct type
    r.u32(); // Serial
    r.u64(); // LeaderOidAccount
    // Members array header: tag16 + arrayType(14652) + count(u32)
    r.u16();
    int arrType = r.u16();
    long memberCount = r.u32();
    check(arrType == P12BinaryWireCodec.ARRAY_TYPE_TAG, "SetRaidInfo Members array tag");
    check(memberCount == expectedMembers,
        "SetRaidInfo Members count expected=" + expectedMembers + " actual=" + memberCount);
    for (int i = 0; i < memberCount; i++) {
      r.u16(); // item_N
      r.u16(); // MEMBER_ELEM_TYPE16
      r.u64(); // accountId
      r.u64(); // characterId
      int chars = r.u16();
      r.bytes(chars * 2); // playerName wstr
      r.u32(); // memberState
      r.u64(); // logoutTime
      r.u32(); // classType
      r.u32(); // level
      r.u64(); // villageDps
      r.u8();  // inWaitingVillage
      r.u8();  // isOvercome
      r.u32(); // partyIndex
      r.u32(); // overPower
      r.u8();  // isPayment
    }
    skipWstr(r); // Title
    r.u32();     // RaidState
    skipWstr(r); // RegionId
    skipWstr(r); // WaitingVillageId
    r.u8();      // IsRecruit
    r.u32();     // StepNumber
    r.u16();
    r.u16();
    r.u64();     // ClearLimitTime date_time
    // StageInfos map header: tag16 + mapType(52878) + count(u32)
    r.u16();
    int mapType = r.u16();
    long stageCount = r.u32();
    check(mapType == P12BinaryWireCodec.MAP_TYPE_TAG, "SetRaidInfo StageInfos map tag");
    check(stageCount == expectedStages,
        "SetRaidInfo StageInfos count expected=" + expectedStages + " actual=" + stageCount);
  }

  private static void skipWstr(PacketReader r) {
    int codeUnits = r.u16();
    r.bytes(codeUnits * 2);
  }

  private static long readLeadingResult(byte[] body) {
    return new PacketReader(body).u32();
  }

  private static Session mockSession(int characterId, String account) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session("l008-" + characterId, channel, Stage.GAME);
    session.characterId(characterId);
    session.accountId(characterId);
    session.account(account);
    return session;
  }

  private static void closeSessions(Session... sessions) {
    for (Session s : sessions) {
      if (s != null && s.channel() instanceof EmbeddedChannel ch) {
        ch.finishAndReleaseAll();
      }
    }
  }

  private static List<Packet> drainPackets(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Packet> packets = new ArrayList<>();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          int pos = 0;
          while (pos + FrameCodec.HEADER_LEN <= raw.length) {
            int len = (raw[pos] & 0xFF) | ((raw[pos + 1] & 0xFF) << 8);
            int op = (raw[pos + 4] & 0xFF) | ((raw[pos + 5] & 0xFF) << 8);
            byte[] body = new byte[Math.max(0, len - FrameCodec.HEADER_LEN)];
            System.arraycopy(raw, pos + FrameCodec.HEADER_LEN, body, 0, body.length);
            packets.add(new Packet(op, body));
            pos += len;
          }
        } finally {
          buf.release();
        }
      }
    }
    return packets;
  }

  private static boolean hasOpcode(List<Packet> packets, int opcode) {
    return findOpcode(packets, opcode) != null;
  }

  private static Packet findOpcode(List<Packet> packets, int opcode) {
    for (Packet p : packets) {
      if (p.opcode() == opcode) {
        return p;
      }
    }
    return null;
  }

  private static byte[] u32Bytes(int value) {
    return new PacketWriter().u32(value).toByteArray();
  }

  private static byte[] u64Bytes(long value) {
    return new PacketWriter().u64(value).toByteArray();
  }

  private static byte[] votePayload12(long oidPlayer, int voteResult) {
    return new PacketWriter().u64(oidPlayer).u32(voteResult).toByteArray();
  }

  private static int countMembers(P12WaveStateDao dao, int raidSerial) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM raid_member WHERE raid_serial=?")) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static String queryString(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("ASSERTION FAILED: " + msg);
    }
  }
}
