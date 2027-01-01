/* 【模块职责】验证 L019 五类 S2C 协议逐字节对表、受众隔离扇出、定时预警去重与团本事件桥接。
 * 【上游入口与下游输出】独立命令行测试入口（main），依赖 build/server.jar 与 app/lib/*.jar；全部通过返回退出码 0。
 * 【线程模型与不变量】单线程确定性驱动注入 Clock 与临时 SQLite 库，测试结束自动清理临时文件与全局监听器。
 * 【安全修改指南（供人类与轻量 AI 阅读）】禁止放宽字节对表或实测 opcode 断言；新增用例须同步校验隔离性与无副作用。
 */

package org.jfzr.expansion;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.data.Database;
import org.jfzr.expansion.l019.BroadcastMetricsSnapshot;
import org.jfzr.expansion.l019.L019S2cFrameCodec_PR897;
import org.jfzr.expansion.l019.ServerPushEventBroadcaster;
import org.jfzr.expansion.l019.WorldBossAndEventPushDispatcher;
import org.jfzr.protocol.EventConfigurationCodec;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.protocol.RawLzmaCodec;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.world.zenithboss.WorldBossService;

public final class L019BossRaidEventPushTest {
  private static final ZoneId SERVER_ZONE = ZoneOffset.ofHours(8);

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void checkEquals(Object expected, Object actual, String message) {
    if (!java.util.Objects.equals(expected, actual)) {
      throw new AssertionError(
          "FAIL: " + message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }

  public static void main(String[] args) throws Exception {
    test01WorldBoss0xD479ByteTable();
    test02GuildBossSummoned0xF6CCByteTable();
    test03RaidSystemMessage0xCD99ByteTable();
    test04EventNotice0xD085And0xF6BCOpcodesAndLzmaRoundtrip();
    test05ThreeAudienceIsolationAndPayloadCopy();
    test06PeriodicWarningAndDeduplicationWithClock();
    test07RaidEventListenerBridgeAndFaultIsolation();
    test08BroadcasterUnifiedBackpressureAndAuthGate();
    System.out.println("PASS: L019BossRaidEventPushTest (all 8 deterministic test groups)");
  }

  private static void test01WorldBoss0xD479ByteTable() {
    Packet emptyActual = L019S2cFrameCodec_PR897.encodeWorldBossInfoEmpty();
    Packet emptyExpected = Phase8EconomyCodec.worldBossInfoEmpty();
    checkEquals(0xD479, emptyActual.opcode(), "0xD479 empty opcode");
    check(
        Arrays.equals(emptyExpected.body(), emptyActual.body()),
        "0xD479 empty body must match Phase8EconomyCodec.worldBossInfoEmpty() byte-for-byte");

    long startEpoch = 1_750_000_000L;
    long endEpoch = 1_750_003_600L;
    WorldBossService.BossInstance killed =
        new WorldBossService.BossInstance(
            42L,
            7,
            70,
            "Stage_WorldBoss_01",
            "Npc_WorldBoss_01",
            10_000_000L,
            0L,
            "KILLED",
            startEpoch,
            endEpoch,
            1001L,
            "FinisherHero",
            9001L,
            3,
            startEpoch + 1200L);

    Packet pkt = L019S2cFrameCodec_PR897.encodeWorldBossInfo(killed, 123_456L, 11, 22);
    checkEquals(0xD479, pkt.opcode(), "0xD479 instance opcode");

    ByteBuffer buf = ByteBuffer.wrap(pkt.body()).order(ByteOrder.LITTLE_ENDIAN);
    checkEquals(7, buf.getInt(), "Index");
    checkEquals(70, buf.getInt(), "Level");
    checkEquals(11, buf.getInt(), "Weakness");
    checkEquals(22, buf.getInt(), "Weakness2");
    checkEquals(0L, buf.getLong(), "Hp");
    checkEquals(123_456L, buf.getLong(), "DealtDamage");
    checkEquals(OpcodeHash.hash16("FinishPlayer"), buf.getShort() & 0xFFFF, "FinishPlayer tag");
    checkEquals(
        OpcodeHash.hash16("Apple::WorldBossPlayerData"),
        buf.getShort() & 0xFFFF,
        "Apple::WorldBossPlayerData typeTag");
    checkEquals(27667, OpcodeHash.hash16("Apple::WorldBossPlayerData"), "WorldBossPlayerData hash");

    int charLen = buf.getShort() & 0xFFFF;
    byte[] utf16 = new byte[charLen * 2];
    buf.get(utf16);
    String decodedName = new String(utf16, StandardCharsets.UTF_16LE);
    checkEquals("FinisherHero\u0000", decodedName, "FinishPlayer.PlayerId (NUL-terminated wstring)");

    checkEquals(9001L, buf.getLong(), "FinishPlayer.OidGuild");
    checkEquals(3, buf.getInt(), "FinishPlayer.ClassType");
    checkEquals(1, buf.get() & 0xFF, "FinishPlayer.IsOvercome");

    checkEquals(OpcodeHash.hash16("StartTime"), buf.getShort() & 0xFFFF, "StartTime tag");
    checkEquals(30425, buf.getShort() & 0xFFFF, "StartTime DATETIME_TAG");
    checkEquals(L019S2cFrameCodec_PR897.toDotNetTicks(startEpoch), buf.getLong(), "StartTime ticks");

    checkEquals(OpcodeHash.hash16("EndTime"), buf.getShort() & 0xFFFF, "EndTime tag");
    checkEquals(30425, buf.getShort() & 0xFFFF, "EndTime DATETIME_TAG");
    checkEquals(L019S2cFrameCodec_PR897.toDotNetTicks(endEpoch), buf.getLong(), "EndTime ticks");
    checkEquals(0, buf.remaining(), "0xD479 no trailing bytes");
  }

  private static void test02GuildBossSummoned0xF6CCByteTable() {
    Packet pkt = L019S2cFrameCodec_PR897.encodeNoticeGuildBossSummoned();
    Packet catalogPkt = P12BinaryWireCodec.encodeS2c(0xF6CC, Map.of());
    checkEquals(0xF6CC, pkt.opcode(), "0xF6CC opcode");
    checkEquals(63180, pkt.opcode(), "0xF6CC decimal opcode");
    checkEquals(0, pkt.bodyLength(), "0xF6CC empty body");
    check(
        Arrays.equals(catalogPkt.body(), pkt.body()),
        "0xF6CC must match P12BinaryWireCodec.encodeS2c(0xF6CC, Map.of())");
  }

  private static void test03RaidSystemMessage0xCD99ByteTable() {
    String msg = "团本第2阶段开启 Raid Phase 2";
    Packet pkt = L019S2cFrameCodec_PR897.encodeRaidSystemMessage(7, msg);
    checkEquals(0xCD99, pkt.opcode(), "0xCD99 opcode");
    checkEquals(52633, pkt.opcode(), "0xCD99 decimal opcode");

    Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(0xCD99, pkt.body());
    checkEquals(7, ((Number) decoded.get("Result")).intValue(), "0xCD99 Result roundtrip");
    checkEquals(msg, decoded.get("Message"), "0xCD99 Chinese+ASCII Message roundtrip");

    Packet nullPkt = L019S2cFrameCodec_PR897.encodeRaidSystemMessage(0, null);
    Map<String, Object> decodedNull = P12BinaryWireCodec.decodeS2c(0xCD99, nullPkt.body());
    checkEquals(0, ((Number) decodedNull.get("Result")).intValue(), "0xCD99 null Result");
    checkEquals("", decodedNull.get("Message"), "0xCD99 null Message normalized to empty string");
  }

  private static void test04EventNotice0xD085And0xF6BCOpcodesAndLzmaRoundtrip() {
    check(
        L019S2cFrameCodec_PR897.OP_SET_EVENT_NOTICE_INFOS == 0xD085
            && L019S2cFrameCodec_PR897.OP_SET_EVENT_NOTICE_INFOS != 0x4FAC,
        "0xD085 must use empirical opcode 53381, not formula hash 0x4FAC");
    check(
        L019S2cFrameCodec_PR897.OP_SET_EVENT_NOTICE_INFO_END == 0xF6BC
            && L019S2cFrameCodec_PR897.OP_SET_EVENT_NOTICE_INFO_END != 0x7750,
        "0xF6BC must use empirical opcode 63164, not formula hash 0x7750");

    List<Map<String, Object>> notices =
        List.of(
            sampleNotice("NOTICE_01", 1, "世界Boss即将开启"),
            sampleNotice("NOTICE_02", 2, "Weekend Double Drop Event"));
    LocalDateTime serverTime = LocalDateTime.of(2026, 12, 30, 12, 34, 56);

    List<Packet> batch = L019S2cFrameCodec_PR897.encodeEventNoticeBatch(notices, serverTime);
    checkEquals(2, batch.size(), "Event notice batch must contain 2 packets");
    Packet infosPkt = batch.get(0);
    Packet endPkt = batch.get(1);
    checkEquals(0xD085, infosPkt.opcode(), "Batch[0] opcode must be 0xD085");
    checkEquals(0xF6BC, endPkt.opcode(), "Batch[1] opcode must be 0xF6BC");

    verifyCompressedEventNoticePacket(infosPkt, EventConfigurationCodec.eventNoticeInfos(notices));
    verifyCompressedEventNoticePacket(
        L019S2cFrameCodec_PR897.encodeEventNoticeInfos(List.of()),
        EventConfigurationCodec.eventNoticeInfos(List.of()));

    ByteBuffer endBuf = ByteBuffer.wrap(endPkt.body()).order(ByteOrder.LITTLE_ENDIAN);
    checkEquals(OpcodeHash.hash16("ServerTime"), endBuf.getShort() & 0xFFFF, "ServerTime tag");
    checkEquals(63730, OpcodeHash.hash16("ServerTime"), "ServerTime hash16");
    checkEquals(30425, endBuf.getShort() & 0xFFFF, "ServerTime DateTime typeTag");
    checkEquals(
        LoginProtocolCodec.appleMicroseconds(serverTime),
        endBuf.getLong(),
        "ServerTime Apple microseconds");
    checkEquals(0, endBuf.remaining(), "0xF6BC no trailing bytes");
  }

  private static void verifyCompressedEventNoticePacket(Packet infosPkt, byte[] expectedRaw) {
    ByteBuffer buf = ByteBuffer.wrap(infosPkt.body()).order(ByteOrder.LITTLE_ENDIAN);
    checkEquals(
        OpcodeHash.hash16("CompressedEventNoticeInfos"),
        buf.getShort() & 0xFFFF,
        "CompressedEventNoticeInfos fieldTag");
    checkEquals(39913, buf.getShort() & 0xFFFF, "CompressedEventNoticeInfos typeTag");
    checkEquals(OpcodeHash.hash16("Buffer"), buf.getShort() & 0xFFFF, "Buffer fieldTag");
    checkEquals(14652, buf.getShort() & 0xFFFF, "Buffer array typeTag");

    int bufferLen = buf.getInt();
    byte[] compressedBytes = new byte[bufferLen];
    buf.get(compressedBytes);
    int compressSize = buf.getInt();
    int uncompressSize = buf.getInt();
    byte[] propsBytes = new byte[5];
    buf.get(propsBytes);
    checkEquals(0, buf.remaining(), "0xD085 no trailing bytes");

    checkEquals(bufferLen, compressSize, "CompressSize matches buffer length");
    checkEquals(expectedRaw.length, uncompressSize, "UncompressSize matches raw payload length");
    check(
        Arrays.equals(L019S2cFrameCodec_PR897.EVENT_NOTICE_LZMA_PROPERTIES.encode(), propsBytes),
        "Propertices0..4 must match LZMA(3,0,2,16384)");

    byte[] restored =
        RawLzmaCodec.decompressSized(
            compressedBytes, L019S2cFrameCodec_PR897.EVENT_NOTICE_LZMA_PROPERTIES, uncompressSize);
    check(
        Arrays.equals(expectedRaw, restored),
        "LZMA decompressed 0xD085 payload must equal original uncompressed bytes");
  }

  private static void test05ThreeAudienceIsolationAndPayloadCopy() throws Exception {
    SessionManager sessions = new SessionManager();
    Session s1 = newSession("s1", Stage.GAME, 101, true, false);
    Session s2 = newSession("s2", Stage.GAME, 102, true, false);
    Session s3 = newSession("s3", Stage.GAME, 201, true, false);
    Session sRevoked = newSession("sRevoked", Stage.GAME, 103, true, true);
    Session sClosed = newSession("sClosed", Stage.GAME, 104, false, false);
    Session sGateway = newSession("sGateway", Stage.GATEWAY, 105, true, false);
    for (Session s : List.of(s1, s2, s3, sRevoked, sClosed, sGateway)) {
      sessions.add(s);
    }

    Map<String, List<Packet>> received = new HashMap<>();
    Path tmpDir = Files.createTempDirectory("l019-db-");
    Database db = new Database(tmpDir.resolve("test.db").toString());
    try {
      // Empty DB (tables absent) must degrade safely without throwing or creating tables.
      WorldBossAndEventPushDispatcher emptyDbDispatcher =
          new WorldBossAndEventPushDispatcher(
              db,
              sessions,
              (s, p) -> received.computeIfAbsent(s.id(), k -> new ArrayList<>()).add(p),
              Clock.fixed(Instant.ofEpochSecond(1_750_000_000L), ZoneOffset.UTC),
              SERVER_ZONE,
              5_000L,
              new long[] {300L, 60L},
              null,
              null,
              null,
              null);
      checkEquals(0, emptyDbDispatcher.pushGuildBossSummoned(10L), "Empty DB guild push degrades");
      checkEquals(0, emptyDbDispatcher.pushRaidSystemMessage(5, 0, "hi", 0), "Empty DB raid push degrades");
      emptyDbDispatcher.pollAndDispatch(Instant.ofEpochSecond(1_750_000_000L));
      check(received.isEmpty(), "Empty DB poll sends nothing");

      // Populate guild_member and raid_member in SQLite to verify real read-only queries.
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL)");
        st.execute("INSERT INTO guild_member VALUES (101, 10), (102, 10), (103, 10), (201, 20)");
        st.execute(
            "CREATE TABLE raid_member(raid_serial INTEGER NOT NULL, character_id INTEGER NOT NULL)");
        st.execute("INSERT INTO raid_member VALUES (77, 101), (77, 201), (88, 102)");
      }

      WorldBossAndEventPushDispatcher dispatcher =
          new WorldBossAndEventPushDispatcher(
              db,
              sessions,
              (s, p) -> received.computeIfAbsent(s.id(), k -> new ArrayList<>()).add(p),
              Clock.fixed(Instant.ofEpochSecond(1_750_000_000L), ZoneOffset.UTC),
              SERVER_ZONE,
              5_000L,
              new long[] {300L, 60L},
              null,
              null,
              null,
              null);

      // 1) World Boss broadcast -> only active, non-revoked Stage.GAME sessions (s1, s2, s3)
      int wbCount = dispatcher.broadcastWorldBossSnapshot(null);
      checkEquals(3, wbCount, "World Boss delivered to 3 active GAME sessions");
      checkEquals(1, received.getOrDefault("s1", List.of()).size(), "s1 got 0xD479");
      checkEquals(1, received.getOrDefault("s2", List.of()).size(), "s2 got 0xD479");
      checkEquals(1, received.getOrDefault("s3", List.of()).size(), "s3 got 0xD479");
      check(!received.containsKey("sRevoked"), "revoked session skipped");
      check(!received.containsKey("sClosed"), "closed session skipped");
      check(!received.containsKey("sGateway"), "GATEWAY session skipped");

      // Verify independent byte[] copy per session (mutating s1 body does not mutate s2 body)
      byte[] s1Body = received.get("s1").get(0).body();
      byte[] s2Body = received.get("s2").get(0).body();
      check(s1Body != s2Body, "Each session must receive a detached byte[] copy");
      byte orig = s2Body[0];
      s1Body[0] = (byte) (orig ^ 0xFF);
      checkEquals(orig, s2Body[0], "Mutating s1 payload must not affect s2 payload");

      received.clear();

      // 2) Guild Boss 0xF6CC -> guild 10 has 101, 102, 103 (revoked), so only s1 & s2
      int guildCount = dispatcher.pushGuildBossSummoned(10L);
      checkEquals(2, guildCount, "Guild 10 push delivered to s1 & s2 only");
      checkEquals(0xF6CC, received.get("s1").get(0).opcode(), "s1 got 0xF6CC");
      checkEquals(0xF6CC, received.get("s2").get(0).opcode(), "s2 got 0xF6CC");
      check(!received.containsKey("s3"), "Guild 20 member s3 must not receive Guild 10 push");
      check(!received.containsKey("sRevoked"), "Revoked Guild 10 member skipped");

      received.clear();

      // 3) Raid 0xCD99 -> raid 77 has 101 & 201; exclude 101 -> only s3 receives
      int raidCount = dispatcher.pushRaidSystemMessage(77, 0, "Raid ready", 101);
      checkEquals(1, raidCount, "Raid 77 push excluding 101 delivered to s3 only");
      checkEquals(0xCD99, received.get("s3").get(0).opcode(), "s3 got 0xCD99");
      check(!received.containsKey("s1"), "Excluded raid member s1 skipped");
      check(!received.containsKey("s2"), "Other raid 88 member s2 must not receive raid 77 push");

      received.clear();

      // 4) Event Notice 0xD085 + 0xF6BC broadcast -> s1, s2, s3 each receive pair in order
      int evCount =
          dispatcher.broadcastEventNoticeRefresh(
              List.of(sampleNotice("N1", 1, "Live Notice")),
              LocalDateTime.of(2026, 12, 30, 10, 0, 0));
      checkEquals(3, evCount, "Event notice delivered to 3 active GAME sessions");
      for (String id : List.of("s1", "s2", "s3")) {
        List<Packet> pkts = received.get(id);
        checkEquals(2, pkts.size(), id + " received 2 event notice frames");
        checkEquals(0xD085, pkts.get(0).opcode(), id + " frame[0] is 0xD085");
        checkEquals(0xF6BC, pkts.get(1).opcode(), id + " frame[1] is 0xF6BC");
      }
      // Single-session login replay works on GATEWAY session too
      check(
          dispatcher.pushEventNoticeToSession(
              sGateway, List.of(sampleNotice("N1", 1, "Login Notice")), LocalDateTime.of(2026, 12, 30, 10, 0, 0)),
          "Single-session pushEventNoticeToSession supports active GATEWAY session");
      checkEquals(2, received.get("sGateway").size(), "sGateway received [0xD085, 0xF6BC]");
    } finally {
      deleteRecursively(tmpDir);
    }
  }

  private static void test06PeriodicWarningAndDeduplicationWithClock() {
    SessionManager sessions = new SessionManager();
    Session s1 = newSession("s1", Stage.GAME, 101, true, false);
    sessions.add(s1);

    long windowStart = 1_750_001_000L;
    long windowEnd = 1_750_004_600L;
    AtomicReference<Optional<WorldBossService.BossInstance>> bossRef =
        new AtomicReference<>(
            Optional.of(bossInstance(1L, "ACTIVE", 5_000_000L, windowStart, windowEnd)));
    AtomicReference<List<Map<String, Object>>> noticeRef =
        new AtomicReference<>(List.of(sampleNotice("EV_1", 1, "Initial Notice")));

    List<Packet> sent = new ArrayList<>();
    Clock fixedClock = Clock.fixed(Instant.ofEpochSecond(windowStart - 600L), ZoneOffset.UTC);

    WorldBossAndEventPushDispatcher dispatcher =
        new WorldBossAndEventPushDispatcher(
            null,
            sessions,
            (s, p) -> sent.add(p),
            fixedClock,
            SERVER_ZONE,
            5_000L,
            new long[] {300L, 60L},
            gid -> Set.of(),
            rs -> Set.of(),
            now -> bossRef.get(),
            noticeRef::get);

    // T-10m: outside warning window -> 0 world boss pushes, 1 initial event notice pair [0xD085, 0xF6BC]
    dispatcher.pollAndDispatch(Instant.ofEpochSecond(windowStart - 600L));
    checkEquals(2, sent.size(), "T-10m emits initial event notice pair only");
    checkEquals(0xD085, sent.get(0).opcode(), "Initial event notice 0xD085");
    checkEquals(0xF6BC, sent.get(1).opcode(), "Initial event notice 0xF6BC");
    sent.clear();

    // T-5m (remaining=300s): 1 world boss push, 0 event notice resends
    dispatcher.pollAndDispatch(Instant.ofEpochSecond(windowStart - 300L));
    checkEquals(1, sent.size(), "T-5m emits 1 world boss warning");
    checkEquals(0xD479, sent.get(0).opcode(), "T-5m opcode 0xD479");
    sent.clear();

    // Repeat T-5m (remaining=250s): deduplicated -> 0 pushes
    dispatcher.pollAndDispatch(Instant.ofEpochSecond(windowStart - 250L));
    checkEquals(0, sent.size(), "Repeated T-5m tick must not resend");

    // T-1m (remaining=60s): 1 world boss push
    dispatcher.pollAndDispatch(Instant.ofEpochSecond(windowStart - 60L));
    checkEquals(1, sent.size(), "T-1m emits 1 world boss warning");
    sent.clear();

    // ACTIVE (at windowStart): 1 world boss push
    dispatcher.pollAndDispatch(Instant.ofEpochSecond(windowStart));
    checkEquals(1, sent.size(), "ACTIVE transition emits 1 world boss push");
    sent.clear();

    // Repeat ACTIVE: 0 pushes
    dispatcher.pollAndDispatch(Instant.ofEpochSecond(windowStart + 30L));
    checkEquals(0, sent.size(), "Repeated ACTIVE tick must not resend");

    // KILLED: 1 world boss push
    bossRef.set(Optional.of(bossInstance(1L, "KILLED", 0L, windowStart, windowEnd)));
    dispatcher.pollAndDispatch(Instant.ofEpochSecond(windowStart + 60L));
    checkEquals(1, sent.size(), "KILLED transition emits 1 world boss push");
    sent.clear();

    // Repeat KILLED: 0 pushes
    dispatcher.pollAndDispatch(Instant.ofEpochSecond(windowStart + 90L));
    checkEquals(0, sent.size(), "Repeated KILLED tick must not resend");

    // New instance EXPIRED (ACTIVE past windowEnd -> effectiveStatus=EXPIRED): 1 push, repeat 0
    bossRef.set(Optional.of(bossInstance(2L, "ACTIVE", 1_000_000L, windowStart, windowEnd)));
    dispatcher.pollAndDispatch(Instant.ofEpochSecond(windowEnd + 10L));
    checkEquals(1, sent.size(), "EXPIRED transition emits 1 world boss push");
    sent.clear();
    dispatcher.pollAndDispatch(Instant.ofEpochSecond(windowEnd + 20L));
    checkEquals(0, sent.size(), "Repeated EXPIRED tick must not resend");

    // Event notice updated -> triggers [0xD085, 0xF6BC] once, repeat 0
    noticeRef.set(List.of(sampleNotice("EV_1", 1, "Updated Hotfix Notice")));
    dispatcher.pollAndDispatch(Instant.ofEpochSecond(windowEnd + 30L));
    checkEquals(2, sent.size(), "Updated event notice triggers 0xD085 + 0xF6BC");
    checkEquals(0xD085, sent.get(0).opcode(), "Updated notice 0xD085");
    checkEquals(0xF6BC, sent.get(1).opcode(), "Updated notice 0xF6BC");
    sent.clear();

    dispatcher.pollAndDispatch(Instant.ofEpochSecond(windowEnd + 40L));
    checkEquals(0, sent.size(), "Unchanged updated notice must not resend");
  }

  private static void test07RaidEventListenerBridgeAndFaultIsolation() {
    RaidInstanceService.RaidEventListener savedOriginal = RaidInstanceService.eventListener();
    AtomicInteger priorListenerCalls = new AtomicInteger();
    RaidInstanceService.setEventListener(event -> priorListenerCalls.incrementAndGet());

    SessionManager sessions = new SessionManager();
    Session sFail = newSession("sFail", Stage.GAME, 301, true, false);
    Session sOk = newSession("sOk", Stage.GAME, 302, true, false);
    Session sOther = newSession("sOther", Stage.GAME, 303, true, false);
    sessions.add(sFail);
    sessions.add(sOk);
    sessions.add(sOther);

    List<Packet> okReceived = new ArrayList<>();
    AtomicBoolean failThrown = new AtomicBoolean(false);

    WorldBossAndEventPushDispatcher dispatcher =
        new WorldBossAndEventPushDispatcher(
            null,
            sessions,
            (session, packet) -> {
              if ("sFail".equals(session.id())) {
                failThrown.set(true);
                throw new IllegalStateException("Simulated EventLoop rejection");
              }
              if ("sOk".equals(session.id())) {
                okReceived.add(packet);
              } else {
                throw new AssertionError("Unexpected recipient: " + session.id());
              }
            },
            Clock.systemUTC(),
            SERVER_ZONE,
            5_000L,
            new long[] {300L, 60L},
            gid -> Set.of(),
            raidSerial -> raidSerial == 55 ? Set.of(301, 302) : Set.of(),
            now -> Optional.empty(),
            List::of);

    try {
      dispatcher.attachRaidEventListener();
      RaidInstanceService.RaidEvent event =
          new RaidInstanceService.RaidEvent(
              RaidInstanceService.RaidEventType.STAGE_ADVANCED,
              55,
              301,
              0,
              "Phase 2",
              System.currentTimeMillis());
      RaidInstanceService.eventListener().onEvent(event);

      checkEquals(1, priorListenerCalls.get(), "Prior RaidEventListener must be chained");
      check(failThrown.get(), "Simulated failure path was exercised");
      checkEquals(1, okReceived.size(), "sOk must still receive 0xCD99 despite sFail exception");
      checkEquals(0xCD99, okReceived.get(0).opcode(), "Bridged raid event opcode is 0xCD99");
      Map<String, Object> decoded =
          P12BinaryWireCodec.decodeS2c(0xCD99, okReceived.get(0).body());
      checkEquals(0, ((Number) decoded.get("Result")).intValue(), "STAGE_ADVANCED Result=0");
      checkEquals("STAGE_ADVANCED: Phase 2", decoded.get("Message"), "Bridged message text");
    } finally {
      dispatcher.close();
      RaidInstanceService.setEventListener(savedOriginal);
    }
  }

  private static void test08BroadcasterUnifiedBackpressureAndAuthGate() {
    SessionManager sessions = new SessionManager();
    EmbeddedChannel validCh = new EmbeddedChannel();
    EmbeddedChannel slowCh = new EmbeddedChannel();
    slowCh.config().setWriteBufferWaterMark(new WriteBufferWaterMark(1, 2));
    slowCh.write(Unpooled.wrappedBuffer(new byte[16]));
    EmbeddedChannel noHsCh = new EmbeddedChannel();
    EmbeddedChannel noAccCh = new EmbeddedChannel();
    EmbeddedChannel noCharCh = new EmbeddedChannel();

    Session valid = new Session("b-valid", validCh, Stage.GAME);
    valid.handshakeDone(true);
    valid.account("acc_valid");
    valid.characterId(101);

    Session slow = new Session("b-slow", slowCh, Stage.GAME);
    slow.handshakeDone(true);
    slow.account("acc_slow");
    slow.characterId(102);

    Session noHs = new Session("b-nohs", noHsCh, Stage.GAME);
    noHs.handshakeDone(false);
    noHs.account("acc_nohs");
    noHs.characterId(103);

    Session noAcc = new Session("b-noacc", noAccCh, Stage.GAME);
    noAcc.handshakeDone(true);
    noAcc.account("");
    noAcc.characterId(104);

    Session noChar = new Session("b-nochar", noCharCh, Stage.GAME);
    noChar.handshakeDone(true);
    noChar.account("acc_nochar");

    for (Session s : List.of(valid, slow, noHs, noAcc, noChar)) {
      sessions.add(s);
    }

    ServerPushEventBroadcaster broadcaster = new ServerPushEventBroadcaster(sessions);
    WorldBossAndEventPushDispatcher dispatcher =
        new WorldBossAndEventPushDispatcher(
            null,
            sessions,
            broadcaster,
            Clock.systemUTC(),
            SERVER_ZONE,
            5_000L,
            new long[] {300L, 60L},
            gid -> gid == 10L ? Set.of(101, 102, 103, 104) : Set.of(),
            rs -> rs == 77 ? Set.of(101, 102, 103, 104) : Set.of(),
            now -> Optional.empty(),
            List::of);

    try {
      check(!slowCh.isWritable(), "slow channel must be unwritable");

      // 1) WorldBoss broadcast via ServerPushEventBroadcaster
      checkEquals(1, dispatcher.broadcastWorldBossSnapshot(null), "WorldBoss delivered only to valid");
      drainSingleFrame(validCh, "WorldBoss valid frame");

      // 2) GuildBoss push via ServerPushEventBroadcaster
      checkEquals(1, dispatcher.pushGuildBossSummoned(10L), "GuildBoss delivered only to valid");
      drainSingleFrame(validCh, "GuildBoss valid frame");

      // 3) Raid message push via ServerPushEventBroadcaster
      checkEquals(
          1,
          dispatcher.pushRaidSystemMessage(77, 0, "Raid gate check", 0),
          "Raid message delivered only to valid");
      drainSingleFrame(validCh, "Raid valid frame");

      // Ineligible sessions received 0 frames across all 3 pushes
      checkEquals(null, noHsCh.readOutbound(), "noHandshake received 0 frames");
      checkEquals(null, noAccCh.readOutbound(), "noAccount received 0 frames");
      checkEquals(null, noCharCh.readOutbound(), "noChar received 0 frames");

      // Slow session received 0 broadcast frames (only the initial 16-byte filler)
      slowCh.flush();
      ByteBuf filler = slowCh.readOutbound();
      check(filler != null && filler.readableBytes() == 16, "slow filler drained");
      filler.release();
      checkEquals(0, filler.refCnt(), "slow filler refCnt == 0");
      checkEquals(null, slowCh.readOutbound(), "slow session received 0 push frames");

      BroadcastMetricsSnapshot snap = broadcaster.metricsSnapshot();
      checkEquals(3L, snap.written(), "3 total frames written to valid");
      checkEquals(3L, snap.droppedUnwritable(), "3 total frames dropped on slow session");
      checkEquals(7L, snap.skippedIneligible(), "3 (WB) + 2 (Guild) + 2 (Raid) ineligible skips");
    } finally {
      for (EmbeddedChannel ch : List.of(validCh, slowCh, noHsCh, noAccCh, noCharCh)) {
        ch.finishAndReleaseAll();
      }
    }
  }

  private static void drainSingleFrame(EmbeddedChannel ch, String label) {
    ByteBuf buf = ch.readOutbound();
    check(buf != null && buf.readableBytes() > 0, label + " present");
    buf.release();
    checkEquals(0, buf.refCnt(), label + " refCnt == 0 after release");
    checkEquals(null, ch.readOutbound(), label + " no extra frames");
  }

  private static Session newSession(
      String id, Stage stage, int characterId, boolean activeChannel, boolean revoked) {
    EmbeddedChannel channel = new EmbeddedChannel();
    if (!activeChannel) {
      channel.close();
    }
    Session session = new Session(id, channel, stage);
    session.handshakeDone(true);
    session.account("acc_" + id);
    if (characterId > 0) {
      session.characterId(characterId);
    }
    if (revoked) {
      session.revoke();
    }
    return session;
  }

  private static WorldBossService.BossInstance bossInstance(
      long id, String status, long hp, long windowStart, long windowEnd) {
    return new WorldBossService.BossInstance(
        id, 1, 70, "Stage_WB", "Npc_WB", 5_000_000L, hp, status, windowStart, windowEnd,
        "KILLED".equals(status) ? 101L : 0L,
        "KILLED".equals(status) ? "Hero" : "",
        "KILLED".equals(status) ? 10L : 0L,
        "KILLED".equals(status) ? 2 : 0,
        "KILLED".equals(status) ? windowStart + 60L : 0L);
  }

  private static Map<String, Object> sampleNotice(String id, int level, String desc) {
    Map<String, Object> uiEffect = new LinkedHashMap<>();
    uiEffect.put("EventNoticeType", "Default");
    uiEffect.put("Id", "UI_" + id);

    Map<String, Object> startTime = Map.of("Hour", 0, "Minute", 0);
    Map<String, Object> endTime = Map.of("Hour", 23, "Minute", 59);
    Map<String, Object> repeat = new LinkedHashMap<>();
    repeat.put("DayOfTheWeek", List.of("Monday", "Sunday"));
    repeat.put("StartTime", startTime);
    repeat.put("EndTime", endTime);

    Map<String, Object> row = new LinkedHashMap<>();
    row.put("Id", id);
    row.put("EventNoticeLevel", level);
    row.put("Desc", desc);
    row.put("DurationSecond", 30);
    row.put("StartDateTime", "2026-01-01 00:00:00");
    row.put("EndDateTime", "2026-12-31 23:59:59");
    row.put("UIEffect", uiEffect);
    row.put("RepeatCondition", repeat);
    return Collections.unmodifiableMap(row);
  }

  private static void deleteRecursively(Path dir) {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort cleanup of temp test directory
        }
      });
    } catch (Exception ignored) {
      // Best-effort cleanup of temp test directory
    }
  }
}
