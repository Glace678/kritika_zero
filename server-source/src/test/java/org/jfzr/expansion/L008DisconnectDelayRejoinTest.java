// 【模块职责】验证 L008 断线延迟保护、伤害贡献快照、0xFA8B 广播、0x555D 重连与对账器全闭环。
// 【上游入口与下游输出】独立测试入口，使用临时 SQLite 库与 Netty EmbeddedChannel，不触碰生产库。
// 【线程模型与不变量】单 JVM 串行执行；测试结束还原系统属性与 RaidEventListener，并清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 L008DisconnectDelayManager 或 L008DelayReconciler 后必须全量通过本用例。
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
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l008.L008DelayReconciler;
import org.jfzr.expansion.l008.L008DisconnectDelayManager;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L008DisconnectDelayRejoinTest {
  private static final String WEEK_KEY =
      RaidInstanceService.weekKey(Instant.parse("2026-12-28T12:00:00Z"));
  private static final long DAMAGE_FIVE_MILLION = 5_000_000L;
  private static final long DOTNET_EPOCH_OFFSET_MS = 62_135_596_800_000L;

  private L008DisconnectDelayRejoinTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l008-delay-rejoin-test-");
    Path emptyDbPath = dir.resolve("empty.db");
    Path mainDbPath = dir.resolve("main.db");
    RaidInstanceService.RaidEventListener prevListener = RaidInstanceService.eventListener();
    String prevEnabled = System.getProperty(L008DisconnectDelayManager.ENABLED_PROPERTY);
    try {
      testEmptyDbReadOnlySafe(emptyDbPath);
      try (Database db = new Database(mainDbPath.toString())) {
        seedCharacters(db);
        P12WaveStateDao dao = new P12WaveStateDao(db);
        testRecruitingAndRollbackFlag(dao);
        testInProgressDisconnectBroadcastAndRejoin(dao);
        testGraceExpiryAndSingleCriterionEviction(dao);
        testFailAndRetryReconciler(dao);
      }
    } finally {
      L008DisconnectDelayManager.clearSessions();
      RaidInstanceService.setEventListener(prevListener);
      restoreEnabledProperty(prevEnabled);
      Files.deleteIfExists(emptyDbPath);
      Files.deleteIfExists(mainDbPath);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: L008DisconnectDelayRejoinTest (all suites passed)");
  }

  private static void testEmptyDbReadOnlySafe(Path emptyDbPath) throws Exception {
    try (Database emptyDb = new Database(emptyDbPath.toString())) {
      P12WaveStateDao emptyDao = new P12WaveStateDao(emptyDb);
      long tablesBefore = scalarLong(emptyDao, "SELECT COUNT(*) FROM sqlite_master WHERE type='table'");
      boolean handled = L008DisconnectDelayManager.onDisconnect(emptyDao, 9001, "CH-00");
      check(!handled, "empty DB onDisconnect must return false");
      List<Integer> expired = L008DelayReconciler.findExpiredDelayedMemberIds(
          emptyDao, 1, 1_700_000_000_000L, L008DisconnectDelayManager.DEFAULT_GRACE_MS);
      check(expired.isEmpty(), "empty DB findExpiredDelayedMemberIds returns empty");
      long tablesAfter = scalarLong(emptyDao, "SELECT COUNT(*) FROM sqlite_master WHERE type='table'");
      check(tablesBefore == tablesAfter && tablesAfter == 0L,
          "empty DB onDisconnect and findExpiredDelayedMemberIds must not create any tables");
    }
  }

  private static void testRecruitingAndRollbackFlag(P12WaveStateDao dao) throws Exception {
    int recruitRaid = RaidInstanceService.createRaid(
        dao, 9011, 90110L, "RecruitLead", "RecruitTitle", "RgRd01", 3);
    check(recruitRaid > 0, "recruiting raid created");
    boolean handledRecruiting = L008DisconnectDelayManager.onDisconnect(dao, 9011, "CH-01");
    check(!handledRecruiting, "RECRUITING raid must return false to stock handler");
    check(scalarLong(dao,
        "SELECT is_delayed FROM raid_member WHERE raid_serial=" + recruitRaid + " AND character_id=9011")
        == 0L, "RECRUITING disconnect leaves raid_member untouched");
    boolean handledNonMember = L008DisconnectDelayManager.onDisconnect(dao, 99999, "CH-01");
    check(!handledNonMember, "non-member disconnect must return false");

    check(RaidInstanceService.joinRaid(dao, recruitRaid, 9012, 90120L, "RecruitMate", 2, WEEK_KEY),
        "recruit mate joined");
    check(RaidInstanceService.startRaid(dao, recruitRaid, 9011, WEEK_KEY), "recruit raid started");

    System.setProperty(L008DisconnectDelayManager.ENABLED_PROPERTY, "false");
    try {
      boolean handledDisabled = L008DisconnectDelayManager.onDisconnect(dao, 9012, "CH-01");
      check(!handledDisabled, "rollback flag=false must bypass L008 disconnect handler");
    } finally {
      System.setProperty(L008DisconnectDelayManager.ENABLED_PROPERTY, "true");
    }
  }

  private static void testInProgressDisconnectBroadcastAndRejoin(P12WaveStateDao dao) throws Exception {
    L008DisconnectDelayManager.clearSessions();
    int raidSerial = RaidInstanceService.createRaid(
        dao, 9101, 91010L, "Lead9101", "L008Raid", "RgRd02", 3);
    check(raidSerial > 0, "in-progress raid created");
    check(RaidInstanceService.joinRaid(dao, raidSerial, 9102, 91020L, "Dps9102", 2, WEEK_KEY),
        "dps 9102 joined");
    check(RaidInstanceService.startRaid(dao, raidSerial, 9101, WEEK_KEY), "raid started");
    check(RaidInstanceService.recordMemberDamage(dao, raidSerial, 9102, DAMAGE_FIVE_MILLION),
        "recorded 5M damage for 9102");
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE raid_member SET village_dps=888888, over_power=7777 "
              + "WHERE raid_serial=? AND character_id=9102")) {
        ps.setInt(1, raidSerial);
        ps.executeUpdate();
      }
      return null;
    });

    EmbeddedChannel leaderChannel = new EmbeddedChannel();
    Session leaderSession = createMockSession("lead-9101", leaderChannel, 9101, 91010L);
    EmbeddedChannel dpsChannel = new EmbeddedChannel();
    Session dpsSession = createMockSession("dps-9102", dpsChannel, 9102, 91020L);
    L008DisconnectDelayManager.registerSession(9101, leaderSession);
    L008DisconnectDelayManager.registerSession(9102, dpsSession);

    long dcTimeMs = 1_700_000_000_000L;
    boolean handled = L008DisconnectDelayManager.onDisconnect(
        dao, 9102, "CH-07", dcTimeMs, L008DisconnectDelayManager.DEFAULT_GRACE_MS);
    check(handled, "IN_PROGRESS disconnect must be handled by L008");

    check(scalarLong(dao,
        "SELECT is_delayed FROM raid_member WHERE raid_serial=" + raidSerial + " AND character_id=9102")
        == 1L, "raid_member.is_delayed == 1");
    check(scalarLong(dao,
        "SELECT logout_time_ms FROM raid_member WHERE raid_serial=" + raidSerial + " AND character_id=9102")
        == dcTimeMs, "raid_member.logout_time_ms == dcTimeMs");
    check(scalarLong(dao,
        "SELECT member_state FROM raid_member WHERE raid_serial=" + raidSerial + " AND character_id=9102")
        == 0L, "raid_member.member_state == 0 on disconnect");
    check(scalarLong(dao,
        "SELECT damage_dealt FROM raid_member WHERE raid_serial=" + raidSerial + " AND character_id=9102")
        == DAMAGE_FIVE_MILLION, "raid_member.damage_dealt preserved at 5_000_000");
    check(scalarLong(dao,
        "SELECT saved_damage_dealt FROM l008_raid_delay_session WHERE raid_serial=" + raidSerial
            + " AND character_id=9102") == DAMAGE_FIVE_MILLION,
        "bypass session saved_damage_dealt == 5_000_000");

    List<Packet> leaderPackets = drainOutboundPackets(leaderChannel);
    check(leaderPackets.size() == 1, "leader received exactly 1 packet on disconnect");
    Packet delayPkt = leaderPackets.get(0);
    check(delayPkt.opcode() == L008DisconnectDelayManager.S2C_NOTIFY_DELAY_RAID_MEMBER_INFO
        && delayPkt.opcode() == 0xFA8B, "teammate received opcode 0xFA8B (64139)");
    Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(0xFA8B, delayPkt.body());
    check(((Number) decoded.get("RaidSerial")).intValue() == raidSerial, "0xFA8B RaidSerial");
    check(((Number) decoded.get("OidAccount")).longValue() == 91020L, "0xFA8B OidAccount");
    check(((Number) decoded.get("OidPlayer")).longValue() == 9102L, "0xFA8B OidPlayer");
    long expectedLogoutTicks = (dcTimeMs + DOTNET_EPOCH_OFFSET_MS) * 10_000L;
    check(((Number) decoded.get("LogoutTime")).longValue() == expectedLogoutTicks,
        "0xFA8B LogoutTime must be .NET DateTime ticks");
    check("CH-07".equals(decoded.get("ChannelId")), "0xFA8B ChannelId");
    check("Dps9102".equals(decoded.get("PlayerId")), "0xFA8B PlayerId");

    EmbeddedChannel rejoinChannel = new EmbeddedChannel();
    Session rejoinSession = createMockSession("dps-9102-rejoin", rejoinChannel, 9102, 91020L);
    Map<String, Object> overrides = new LinkedHashMap<>();
    boolean rejoined = L008DisconnectDelayManager.handleAutoJoinDelay(
        dao, 9102, rejoinSession, 0, dcTimeMs + 30_000L, overrides);
    check(rejoined, "rejoin within 180s grace window must succeed");
    check(Integer.valueOf(0).equals(overrides.get("Result")), "0x555D Result == 0");
    check(Integer.valueOf(raidSerial).equals(overrides.get("RaidSerial")), "0x555D RaidSerial");
    check(Long.valueOf(9102L).equals(overrides.get("OidPlayer")), "0x555D OidPlayer");
    Packet replyWire = P12BinaryWireCodec.encodeReply(
        P12BinaryWireCodec.route(RaidInstanceService.OP_AUTO_JOIN_DELAY), overrides);
    check(replyWire.body().length > 0, "0x555D reply encodes cleanly");

    check(scalarLong(dao,
        "SELECT is_delayed FROM raid_member WHERE raid_serial=" + raidSerial + " AND character_id=9102")
        == 0L, "rejoined is_delayed == 0");
    check(scalarLong(dao,
        "SELECT logout_time_ms FROM raid_member WHERE raid_serial=" + raidSerial + " AND character_id=9102")
        == 0L, "rejoined logout_time_ms == 0");
    check(scalarLong(dao,
        "SELECT member_state FROM raid_member WHERE raid_serial=" + raidSerial + " AND character_id=9102")
        == 1L, "rejoined member_state == 1");
    check(scalarLong(dao,
        "SELECT damage_dealt FROM raid_member WHERE raid_serial=" + raidSerial + " AND character_id=9102")
        == DAMAGE_FIVE_MILLION, "rejoined damage_dealt == 5_000_000");
    check(scalarLong(dao,
        "SELECT COUNT(*) FROM l008_raid_delay_session WHERE raid_serial=" + raidSerial
            + " AND character_id=9102") == 0L, "delay session row removed after rejoin");

    List<Packet> rejoinPkts = drainOutboundPackets(rejoinChannel);
    List<Packet> leaderAfterRejoinPkts = drainOutboundPackets(leaderChannel);
    Packet rejoinSetInfo = rejoinPkts.stream()
        .filter(p -> p.opcode() == RaidInstanceService.S2C_SET_RAID_INFO)
        .findFirst().orElse(null);
    Packet leaderSetInfo = leaderAfterRejoinPkts.stream()
        .filter(p -> p.opcode() == RaidInstanceService.S2C_SET_RAID_INFO)
        .findFirst().orElse(null);
    check(rejoinSetInfo != null, "rejoining player received SetRaidInfo (0x0432)");
    check(leaderSetInfo != null, "teammate received SetRaidInfo (0x0432)");
    verifyFullSetRaidInfoPacket(rejoinSetInfo.body(), raidSerial, 2, 3, "RgRd02_WaitingVillage");
    verifyFullSetRaidInfoPacket(leaderSetInfo.body(), raidSerial, 2, 3, "RgRd02_WaitingVillage");

    leaderChannel.finishAndReleaseAll();
    dpsChannel.finishAndReleaseAll();
    rejoinChannel.finishAndReleaseAll();
  }

  private static void testGraceExpiryAndSingleCriterionEviction(P12WaveStateDao dao) throws Exception {
    int raidSerial = RaidInstanceService.createRaid(
        dao, 9151, 91510L, "Lead9151", "TimeoutRaid", "RgRd03", 3);
    check(RaidInstanceService.joinRaid(dao, raidSerial, 9152, 91520L, "Delayed9152", 2, WEEK_KEY),
        "9152 joined");
    check(RaidInstanceService.joinRaid(dao, raidSerial, 9153, 91530L, "Online9153", 3, WEEK_KEY),
        "9153 joined");
    check(RaidInstanceService.startRaid(dao, raidSerial, 9151, WEEK_KEY), "timeout raid started");

    // Simulate an online member with member_state=0 (not delayed) to verify no false eviction.
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "UPDATE raid_member SET member_state=0, is_delayed=0, logout_time_ms=0 "
                + "WHERE raid_serial=? AND character_id=9153")) {
      ps.setInt(1, raidSerial);
      ps.executeUpdate();
    }

    long t0 = 1_700_100_000_000L;
    check(L008DisconnectDelayManager.onDisconnect(
        dao, 9152, "CH-02", t0, L008DisconnectDelayManager.DEFAULT_GRACE_MS),
        "9152 marked delayed");

    long afterExpiry = t0 + L008DisconnectDelayManager.DEFAULT_GRACE_MS + 1L;
    Map<String, Object> expiredOv = new LinkedHashMap<>();
    boolean rejoinExpired = L008DisconnectDelayManager.handleAutoJoinDelay(
        dao, 9152, null, raidSerial, afterExpiry, expiredOv);
    check(!rejoinExpired && Integer.valueOf(1).equals(expiredOv.get("Result")),
        "rejoin after 180_000ms must be rejected");

    List<Integer> preview = L008DelayReconciler.findExpiredDelayedMemberIds(
        dao, raidSerial, afterExpiry, L008DisconnectDelayManager.DEFAULT_GRACE_MS);
    check(preview.equals(List.of(9152)), "expired query returns only [9152]");

    List<Integer> evicted = L008DelayReconciler.evictExpiredDelayedMembers(
        dao, raidSerial, afterExpiry, L008DisconnectDelayManager.DEFAULT_GRACE_MS);
    check(evicted.equals(List.of(9152)), "eviction removes only expired delayed member [9152]");
    check(scalarLong(dao,
        "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raidSerial + " AND character_id=9152")
        == 0L, "expired member 9152 deleted from raid_member");
    check(scalarLong(dao,
        "SELECT COUNT(*) FROM l008_raid_delay_session WHERE raid_serial=" + raidSerial
            + " AND character_id=9152") == 0L, "expired member 9152 deleted from bypass table");
    check(scalarLong(dao,
        "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raidSerial + " AND character_id=9153")
        == 1L, "online member 9153 with member_state=0 must NOT be evicted");
    check(scalarLong(dao,
        "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raidSerial + " AND character_id=9151")
        == 1L, "online leader 9151 remains intact");

    // Verify custom 300s grace window is respected by reconciler even when called with default 180s grace.
    int customRaid = RaidInstanceService.createRaid(
        dao, 9161, 91610L, "Lead9161", "CustomGraceRaid", "RgRd03", 3);
    check(RaidInstanceService.joinRaid(dao, customRaid, 9162, 91620L, "Long9162", 2, WEEK_KEY),
        "9162 joined custom grace raid");
    check(RaidInstanceService.startRaid(dao, customRaid, 9161, WEEK_KEY), "custom grace raid started");
    long customGraceMs = 300_000L;
    check(L008DisconnectDelayManager.onDisconnect(dao, 9162, "CH-05", t0, customGraceMs),
        "9162 disconnected with 300s grace");

    long at180s = t0 + 180_001L;
    check(L008DelayReconciler.findExpiredDelayedMemberIds(
            dao, customRaid, at180s, L008DisconnectDelayManager.DEFAULT_GRACE_MS).isEmpty(),
        "300s grace member must NOT appear expired at t0+180_001");
    check(L008DelayReconciler.evictExpiredDelayedMembers(
            dao, customRaid, at180s, L008DisconnectDelayManager.DEFAULT_GRACE_MS).isEmpty(),
        "300s grace member must NOT be evicted at t0+180_001");
    check(scalarLong(dao,
        "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + customRaid + " AND character_id=9162")
        == 1L, "300s grace member still in raid_member at t0+180_001");

    long at300s = t0 + customGraceMs + 1L;
    check(L008DelayReconciler.findExpiredDelayedMemberIds(
            dao, customRaid, at300s, L008DisconnectDelayManager.DEFAULT_GRACE_MS).equals(List.of(9162)),
        "300s grace member expires at t0+300_001");
    check(L008DelayReconciler.evictExpiredDelayedMembers(
            dao, customRaid, at300s, L008DisconnectDelayManager.DEFAULT_GRACE_MS).equals(List.of(9162)),
        "300s grace member evicted at t0+300_001");
    check(scalarLong(dao,
        "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + customRaid + " AND character_id=9162")
        == 0L, "300s grace member removed from raid_member");
    check(scalarLong(dao,
        "SELECT COUNT(*) FROM l008_raid_delay_session WHERE raid_serial=" + customRaid
            + " AND character_id=9162") == 0L, "300s grace member removed from delay session");
  }

  private static void testFailAndRetryReconciler(P12WaveStateDao dao) throws Exception {
    int raidSerial = RaidInstanceService.createRaid(
        dao, 9201, 92010L, "Lead9201", "FailRetryRaid", "RgRd04", 3);
    check(RaidInstanceService.joinRaid(dao, raidSerial, 9202, 92020L, "Mate9202", 2, WEEK_KEY),
        "9202 joined");
    check(RaidInstanceService.startRaid(dao, raidSerial, 9201, WEEK_KEY), "fail-retry raid started");

    long t0 = 1_700_200_000_000L;
    check(L008DisconnectDelayManager.onDisconnect(
        dao, 9202, "CH-03", t0, L008DisconnectDelayManager.DEFAULT_GRACE_MS),
        "9202 marked delayed before fail");

    L008DelayReconciler.installEventListener(dao);
    check(RaidInstanceService.failRaid(dao, raidSerial, 9201), "failRaid succeeded");
    check(scalarLong(dao,
        "SELECT COUNT(*) FROM raid_member WHERE raid_serial=" + raidSerial
            + " AND (is_delayed != 0 OR logout_time_ms != 0)") == 0L,
        "after failRaid, all is_delayed and logout_time_ms are zeroed");
    check(scalarLong(dao,
        "SELECT COUNT(*) FROM l008_raid_delay_session WHERE raid_serial=" + raidSerial) == 0L,
        "after failRaid, bypass delay session table cleared");

    // Verify retryFailedRaidAndReconcile also clears any lingering delay state on retry.
    check(RaidInstanceService.markMemberDelayed(dao, raidSerial, 9202, t0 + 1000L),
        "re-marked 9202 delayed before retry");
    check(L008DelayReconciler.retryFailedRaidAndReconcile(dao, raidSerial, 9201),
        "retryFailedRaidAndReconcile succeeded");
    check(scalarLong(dao,
        "SELECT is_delayed FROM raid_member WHERE raid_serial=" + raidSerial + " AND character_id=9202")
        == 0L, "after retry, is_delayed == 0");
    check(scalarLong(dao,
        "SELECT logout_time_ms FROM raid_member WHERE raid_serial=" + raidSerial + " AND character_id=9202")
        == 0L, "after retry, logout_time_ms == 0");
    check(scalarLong(dao,
        "SELECT member_state FROM raid_member WHERE raid_serial=" + raidSerial + " AND character_id=9202")
        == 1L, "after retry, member_state == 1");
  }

  private static Session createMockSession(
      String id, EmbeddedChannel channel, int characterId, long accountId) {
    Session session = new Session(id, channel, Stage.GAME);
    session.characterId(characterId);
    session.accountId(accountId);
    session.account("acct_" + characterId);
    return session;
  }

  private static List<Packet> drainOutboundPackets(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Packet> packets = new ArrayList<>();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          if (raw.length >= FrameCodec.HEADER_LEN) {
            int opcode = FrameCodec.peekOpcode(raw);
            byte[] body = Arrays.copyOfRange(raw, FrameCodec.HEADER_LEN, raw.length);
            packets.add(new Packet(opcode, body));
          }
        } finally {
          buf.release();
        }
      }
    }
    return packets;
  }

  private static void seedCharacters(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character("
          + "id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 70,"
          + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT OR IGNORE INTO game_character(id, level, gold, dia) VALUES"
          + "(9011,70,0,0),(9012,70,0,0),"
          + "(9101,70,0,0),(9102,70,0,0),"
          + "(9151,70,0,0),(9152,70,0,0),(9153,70,0,0),"
          + "(9161,70,0,0),(9162,70,0,0),"
          + "(9201,70,0,0),(9202,70,0,0)");
    }
  }

  private static long scalarLong(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void restoreEnabledProperty(String previous) {
    if (previous == null) {
      System.clearProperty(L008DisconnectDelayManager.ENABLED_PROPERTY);
    } else {
      System.setProperty(L008DisconnectDelayManager.ENABLED_PROPERTY, previous);
    }
  }

  private static void verifyFullSetRaidInfoPacket(
      byte[] body, int expectedSerial, int expectedMembers, int expectedStages,
      String expectedWaitingVillage) {
    check(body.length > 150, "full 0x0432 body length must exceed truncated 91B, actual=" + body.length);
    PacketReader r = new PacketReader(body);
    r.u16();
    r.u16();
    check(r.u32() == expectedSerial, "0x0432 Serial matches");
    r.u64(); // LeaderOidAccount
    r.u16();
    check(r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "0x0432 Members array tag");
    long memberCount = r.u32();
    check(memberCount == expectedMembers, "0x0432 Members count == " + expectedMembers);
    boolean sawRejoined9102 = false;
    for (int i = 0; i < memberCount; i++) {
      r.u16(); // item_N
      check(r.u16() == RaidInstanceService.RaidWire.MEMBER_ELEM_TYPE16, "MEMBER_ELEM_TYPE16");
      int elemStart = r.position();
      r.u64(); // accountId
      long cid = r.u64();
      String name = readWstr(r);
      r.u32(); // wireMemberState
      check(r.u16() == RaidInstanceService.RaidWire.LOGOUT_TIME_TAG16, "LOGOUT_TIME_TAG16");
      check(r.u16() == RaidInstanceService.RaidWire.DATETIME_TYPE_TAG16, "DATETIME_TYPE_TAG16");
      r.u64(); // logoutTime ticks
      r.u32(); // classType
      r.u32(); // level
      long villageDps = r.u64();
      r.u8();  // inWaitingVillage
      r.u8();  // isOvercome
      r.u32(); // partyIndex
      long overPower = r.u32();
      r.u8();  // isPayment
      int expectedLen = 63 + name.length() * 2;
      check(r.position() - elemStart == expectedLen,
          "member elem len expected=" + expectedLen + " actual=" + (r.position() - elemStart));
      if (cid == 9102L) {
        sawRejoined9102 = true;
        check(villageDps == 888888L, "rejoin 0x0432 preserves villageDps=888888");
        check(overPower == 7777L, "rejoin 0x0432 preserves overPower=7777");
      }
    }
    check(sawRejoined9102, "rejoin 0x0432 includes member 9102");
    readWstr(r); // Title
    r.u32();     // RaidState
    readWstr(r); // RegionId
    String waitingVillage = readWstr(r);
    check(expectedWaitingVillage.equals(waitingVillage),
        "WaitingVillageId == " + expectedWaitingVillage + ", actual=" + waitingVillage);
    r.u8();      // IsRecruit
    r.u32();     // StepNumber
    r.u16();
    r.u16();
    long clearLimitTicks = r.u64();
    check(clearLimitTicks > 0L, "rejoin 0x0432 ClearLimitTime > 0");
    r.u16();
    check(r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "0x0432 StageInfos map tag");
    long stageCount = r.u32();
    check(stageCount == expectedStages, "0x0432 StageInfos count == " + expectedStages);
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

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }
}
