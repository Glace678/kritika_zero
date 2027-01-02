// 【模块职责】验证 L008 双轨踢人 Opcode 路由、严格 12 字节投票解码、全员 S2C 团本广播与 0xF20B 鉴权守卫。
// 【上游入口与下游输出】使用临时 SQLite 库与 Netty EmbeddedChannel，覆盖正向闭环与红队回归用例。
// 【线程模型与不变量】单 JVM 串行执行；测试结束清理监听器、会话映射与临时文件，不污染全局状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L008 协议格式、投票规则或广播字段时同步补充此回归断言。
package org.jfzr.expansion;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l008.L008KickWireAdapter;
import org.jfzr.expansion.l008.L008KickWireAdapter.KickVotePayload;
import org.jfzr.expansion.l008.L008RaidExpansionModule;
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
      testDualTrackNoVoteDefenseAndMajorityKick(dao);
      testBroadcastsOnKickCancelStageAdvanceAndClear(dao);
      testSetRaidInfo77ByteWireAlignmentAndFullFields(dao);
      testSimpleInfoAuthGuardAndEmptyDbReadOnly(dao, emptyDao);

      System.out.println("PASS: L008KickOpcodeAndBroadcastTest (all 6 suites passed)");
    } finally {
      L008RaidS2cBroadcaster.detachListener();
      L008RaidS2cBroadcaster.clearSessions();
      System.clearProperty(L008KickWireAdapter.ALLOW_LEGACY_1BYTE_PROP);
      System.clearProperty(L008RaidExpansionModule.ENABLED_PROP);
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
          + "(451,70,0,0),(452,70,0,0),"
          + "(501,70,0,0),(502,70,0,0),(599,70,0,0)");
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

  private static void testBroadcastsOnKickCancelStageAdvanceAndClear(P12WaveStateDao dao)
      throws Exception {
    L008RaidS2cBroadcaster.clearSessions();
    L008RaidS2cBroadcaster.bindDao(dao);
    L008RaidS2cBroadcaster.attachListener();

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

    // Complete stage 2 and settle clear -> triggers 0x0474 RaidStageClear + 0x0432.
    check(RaidInstanceService.completeCurrentStage(dao, raid, "STAGE_2", 50) != null, "stage 2 done");
    drainPackets((EmbeddedChannel) s402.channel());
    RaidInstanceService.settleCombatClear(dao, raid, wk, 1000L, 10L, "");
    List<Packet> clr402 = drainPackets((EmbeddedChannel) s402.channel());
    check(hasOpcode(clr402, 0x0474), "402 received 0x0474 RaidStageClear on CLEARED");
    check(hasOpcode(clr402, 0x0432), "402 received 0x0432 SetRaidInfo on CLEARED");

    closeSessions(s401, s402, s403);
    L008RaidS2cBroadcaster.detachListener();
  }

  private static void testSetRaidInfo77ByteWireAlignmentAndFullFields(P12WaveStateDao dao)
      throws Exception {
    L008RaidS2cBroadcaster.clearSessions();
    L008RaidS2cBroadcaster.bindDao(dao);
    L008RaidS2cBroadcaster.attachListener();

    String wk = RaidInstanceService.weekKey(Instant.parse("2026-12-23T15:00:00Z"));
    int raid = RaidInstanceService.createRaid(dao, 451, 4510L, "Lead451", "WireAlign", "RgRd01", 2);
    check(RaidInstanceService.joinRaid(dao, raid, 452, 4520L, "Mate452", 2, wk), "452 joined");
    check(RaidInstanceService.startRaid(dao, raid, 451, wk), "wire align raid started");

    long logoutMs = 1_700_000_000_000L;
    long expectedTicks = (logoutMs + 62_135_596_800_000L) * 10_000L;
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE raid_member SET village_dps=?, over_power=?, is_delayed=1, "
              + "logout_time_ms=?, member_state=0 WHERE raid_serial=? AND character_id=?")) {
        ps.setLong(1, 123456L);
        ps.setInt(2, 9876);
        ps.setLong(3, logoutMs);
        ps.setInt(4, raid);
        ps.setInt(5, 452);
        ps.executeUpdate();
      }
      return null;
    });

    Session s451 = mockSession(451, "Lead4510");
    L008RaidS2cBroadcaster.registerSession(s451);
    check(RaidInstanceService.recordCombatDamage(dao, raid, 451, 10000L), "451 damage");
    check(RaidInstanceService.completeCurrentStage(dao, raid, "STAGE_1", 50) != null, "stage 1 done");

    List<Packet> pkts = drainPackets((EmbeddedChannel) s451.channel());
    Packet setInfo = findOpcode(pkts, 0x0432);
    check(setInfo != null, "451 received 0x0432 for wire alignment check");
    verifySetRaidInfoHasMembersAndStages(setInfo.body(), 2, 2);

    // Parse full 0x0432 and verify 77-byte member element, DateTime header, DPS, OverPower, WaitingVillageId, ClearLimitTime.
    PacketReader r = new PacketReader(setInfo.body());
    r.u16();
    r.u16();
    check(r.u32() == raid, "0x0432 Serial matches raid");
    r.u64(); // LeaderOidAccount
    r.u16();
    check(r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "Members array tag");
    long count = r.u32();
    check(count == 2L, "Members count == 2");
    List<byte[]> l008MemberElems = new ArrayList<>();
    boolean verifiedDelayedMember = false;
    for (int i = 0; i < count; i++) {
      r.u16(); // item_N
      check(r.u16() == RaidInstanceService.RaidWire.MEMBER_ELEM_TYPE16, "MEMBER_ELEM_TYPE16");
      int elemStart = r.position();
      r.u64(); // accountId
      long cid = r.u64();
      int chars = r.u16();
      r.bytes(chars * 2); // playerName (8 chars)
      long memberState = r.u32();
      int dtTag = r.u16();
      int dtType = r.u16();
      long logoutTicks = r.u64();
      r.u32(); // classType
      r.u32(); // level
      long villageDps = r.u64();
      r.u8();  // inWaitingVillage
      r.u8();  // isOvercome
      r.u32(); // partyIndex
      long overPower = r.u32();
      r.u8();  // isPayment
      int elemLen = r.position() - elemStart;
      check(elemLen == 77, "7-char member element length must be 77 bytes, actual=" + elemLen);
      check(dtTag == RaidInstanceService.RaidWire.LOGOUT_TIME_TAG16, "LOGOUT_TIME_TAG16=9145");
      check(dtType == RaidInstanceService.RaidWire.DATETIME_TYPE_TAG16, "DATETIME_TYPE_TAG16=30425");
      l008MemberElems.add(Arrays.copyOfRange(setInfo.body(), elemStart, r.position()));
      if (cid == 452L) {
        verifiedDelayedMember = true;
        check(memberState == 0L, "is_delayed=1 member wireMemberState == 0");
        check(logoutTicks == expectedTicks, "delayed member logoutTicks matches .NET DateTime ticks");
        check(villageDps == 123456L, "delayed member villageDps == 123456");
        check(overPower == 9876L, "delayed member overPower == 9876");
      }
    }
    check(verifiedDelayedMember, "verified delayed member 452 in 0x0432");
    skipWstr(r); // Title
    r.u32();     // RaidState
    String regionId = readWstr(r);
    String waitingVillageId = readWstr(r);
    check("RgRd01".equals(regionId), "RegionId == RgRd01");
    check("RgRd01_WaitingVillage".equals(waitingVillageId),
        "WaitingVillageId resolved to RgRd01_WaitingVillage, actual=" + waitingVillageId);
    r.u8();      // IsRecruit
    r.u32();     // StepNumber
    r.u16();
    r.u16();
    long clearLimitTicks = r.u64();
    check(clearLimitTicks > 0L, "ClearLimitTime must be non-zero .NET ticks");

    // Byte-for-byte comparison with authoritative RaidInstanceService.RaidWire.encodeMembers.
    compareMembersByteForByteWithRaidWire(dao, raid, l008MemberElems);

    closeSessions(s451);
    L008RaidS2cBroadcaster.detachListener();
  }

  private static void compareMembersByteForByteWithRaidWire(
      P12WaveStateDao dao, int raidSerial, List<byte[]> l008Elems) throws Exception {
    Class<?> storeClass = Class.forName("org.jfzr.pvp.RaidInstanceStore");
    Method loadSnapshot = storeClass.getDeclaredMethod("loadRaidSnapshot", Connection.class, int.class);
    loadSnapshot.setAccessible(true);
    Object raidSnapshot;
    try (Connection conn = dao.database().open()) {
      raidSnapshot = loadSnapshot.invoke(null, conn, raidSerial);
    }
    Method membersMethod = raidSnapshot.getClass().getDeclaredMethod("members");
    membersMethod.setAccessible(true);
    Object memberRows = membersMethod.invoke(raidSnapshot);
    Method wireEncode = RaidInstanceService.RaidWire.class.getDeclaredMethod(
        "encodeMembers", List.class);
    wireEncode.setAccessible(true);
    P12BinaryWireCodec.ContainerPayload authoritative =
        (P12BinaryWireCodec.ContainerPayload) wireEncode.invoke(null, memberRows);
    check(authoritative.arrayItems().size() == l008Elems.size(),
        "authoritative and L008 member count match");
    for (int i = 0; i < l008Elems.size(); i++) {
      check(Arrays.equals(authoritative.arrayItems().get(i), l008Elems.get(i)),
          "member[" + i + "] bytes must match RaidInstanceService.RaidWire.encodeMembers byte-for-byte");
    }
  }

  private static void testSimpleInfoAuthGuardAndEmptyDbReadOnly(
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
    try (Connection conn = emptyDao.database().open()) {
      check(!RaidInstanceService.hasRaidTable(conn), "empty DB created zero raid tables");
    }

    closeSessions(outsider, member);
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
      int logoutTag = r.u16();
      int dtType = r.u16();
      check(logoutTag == RaidInstanceService.RaidWire.LOGOUT_TIME_TAG16, "LOGOUT_TIME_TAG16");
      check(dtType == RaidInstanceService.RaidWire.DATETIME_TYPE_TAG16, "DATETIME_TYPE_TAG16");
      r.u64(); // logoutTime (.NET DateTime ticks)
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

  private static String readWstr(PacketReader r) {
    int codeUnits = r.u16();
    byte[] raw = r.bytes(codeUnits * 2);
    int len = codeUnits;
    while (len > 0 && raw[(len - 1) * 2] == 0 && raw[(len - 1) * 2 + 1] == 0) {
      len--;
    }
    char[] chars = new char[len];
    for (int i = 0; i < len; i++) {
      chars[i] = (char) ((raw[i * 2] & 0xFF) | ((raw[i * 2 + 1] & 0xFF) << 8));
    }
    return new String(chars);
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
