/* 【模块职责】验证 L004 统一门面 L004RankRouter、6+1 双哈希编解码、0xE727/0xCF54 隔离、0x08EA 推送、风控守卫与畸形包容错。
 * 【上游入口与下游输出】独立运行 main 入口，使用临时 SQLite 库驱动 L004WireCodec、L004KirenosKnightsPush 与 L004RankRouter。
 * 【线程模型与不变量】单 JVM 串行断言，测试结束后清理临时 SQLite 文件，不触碰生产库或既有配置。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 L004 路由、编解码、风控或 0x08EA 推送后必须重新运行本测试。
 */

package org.jfzr.expansion;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.expansion.l004.L004KirenosKnightsPush;
import org.jfzr.expansion.l004.L004KirenosRewardService;
import org.jfzr.expansion.l004.L004OpcodeRegistry;
import org.jfzr.expansion.l004.L004OpcodeRegistry.CollisionIsolationRule;
import org.jfzr.expansion.l004.L004OpcodeRegistry.RouteId;
import org.jfzr.expansion.l004.L004OpcodeRegistry.RouteMetadata;
import org.jfzr.expansion.l004.L004ProtocolModels.GetWorldBossResultReq;
import org.jfzr.expansion.l004.L004ProtocolModels.GuildBossGuildRankItem;
import org.jfzr.expansion.l004.L004ProtocolModels.GuildBossMemberRankItem;
import org.jfzr.expansion.l004.L004ProtocolModels.GuildBossRankListRes;
import org.jfzr.expansion.l004.L004ProtocolModels.GuildCompetitionRankItem;
import org.jfzr.expansion.l004.L004ProtocolModels.GuildCompetitionRankListRes;
import org.jfzr.expansion.l004.L004ProtocolModels.L004C2sRequest;
import org.jfzr.expansion.l004.L004ProtocolModels.L004DecodeResult;
import org.jfzr.expansion.l004.L004ProtocolModels.L004ErrorCode;
import org.jfzr.expansion.l004.L004ProtocolModels.ListWorldBossContributionReq;
import org.jfzr.expansion.l004.L004ProtocolModels.MentorRankItem;
import org.jfzr.expansion.l004.L004ProtocolModels.MentorRankListRes;
import org.jfzr.expansion.l004.L004ProtocolModels.ReceiveKirenosRewardReq;
import org.jfzr.expansion.l004.L004ProtocolModels.ReceiveKirenosRewardRes;
import org.jfzr.expansion.l004.L004ProtocolModels.RequestGuildBossRankListReq;
import org.jfzr.expansion.l004.L004ProtocolModels.RequestGuildCompetitionRankListReq;
import org.jfzr.expansion.l004.L004ProtocolModels.RequestMentorRankListReq;
import org.jfzr.expansion.l004.L004ProtocolModels.SyncKirenosKnightsInfoPayload;
import org.jfzr.expansion.l004.L004ProtocolModels.WorldBossContributionRes;
import org.jfzr.expansion.l004.L004ProtocolModels.WorldBossGuildRankItem;
import org.jfzr.expansion.l004.L004ProtocolModels.WorldBossIndivRankItem;
import org.jfzr.expansion.l004.L004ProtocolModels.WorldBossResultRes;
import org.jfzr.expansion.l004.L004RankRouter;
import org.jfzr.expansion.l004.L004RankRouter.L004DispatchOutcome;
import org.jfzr.expansion.l004.L004WireCodec;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.world.zenithboss.WorldBossService;

public final class L004ProtocolWireTest {
  private static int assertions;

  private L004ProtocolWireTest() {}

  public static void main(String[] args) throws Exception {
    verifyOpcodeHashesAgainstCsv();
    verifyCollisionIsolationMetadata();
    verifyC2sWireRoundTrips();
    verifyS2cWireRoundTrips();
    verifySyncKirenosKnightsPushWire();
    verifyMalformedPayloadTolerance();
    verifyRouterEndToEndWithDatabase();
    System.out.println("PASS: L004ProtocolWireTest assertions=" + assertions);
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L004ProtocolWireTest failed: " + message);
    }
  }

  private static void verifyOpcodeHashesAgainstCsv() throws Exception {
    L004OpcodeRegistry.verifyStartupHashes();
    Path csvPath = Path.of("server-source/src/main/resources/opcodes.csv");
    check(Files.isRegularFile(csvPath), "opcodes.csv exists at " + csvPath);
    Map<String, Integer> csvByName = new HashMap<>();
    for (String line : Files.readAllLines(csvPath, StandardCharsets.UTF_8)) {
      String trimmed = line.trim();
      if (trimmed.isEmpty() || !trimmed.startsWith("0x")) {
        continue;
      }
      String[] parts = trimmed.split(",");
      if (parts.length >= 2) {
        int opcode = Integer.parseInt(parts[0].substring(2), 16);
        csvByName.put(parts[1].trim(), opcode);
      }
    }
    check(L004OpcodeRegistry.allRoutes().size() == 6, "registry contains 6 routes");
    for (RouteMetadata route : L004OpcodeRegistry.allRoutes()) {
      Integer csvC2s = csvByName.get(route.c2sFullName());
      Integer csvS2c = csvByName.get(route.s2cFullName());
      check(csvC2s != null && csvC2s == route.canonicalC2sOpcode(), "csv C2S match " + route.routeId());
      check(csvS2c != null && csvS2c == route.canonicalS2cOpcode(), "csv S2C match " + route.routeId());
      check(OpcodeHash.of(route.c2sFullName()) == route.canonicalC2sOpcode(), "hash C2S " + route.routeId());
      check(OpcodeHash.of(route.s2cFullName()) == route.canonicalS2cOpcode(), "hash S2C " + route.routeId());
      check(L004OpcodeRegistry.isCanonicalC2s(route.canonicalC2sOpcode()), "isCanonicalC2s " + route.routeId());
      check(L004OpcodeRegistry.isLegacyAliasC2s(route.legacyC2sOpcode()), "isLegacyAliasC2s " + route.routeId());
    }
    Integer csvPush = csvByName.get(L004OpcodeRegistry.FULL_S2C_SYNC_KIRENOS_KNIGHTS_INFO);
    check(csvPush != null && csvPush == 0x08EA, "csv 0x08EA matches SyncKirenosKnightsInfo");
    check(OpcodeHash.of(L004OpcodeRegistry.FULL_S2C_SYNC_KIRENOS_KNIGHTS_INFO) == 0x08EA, "hash 0x08EA");
    Integer csvOpenPkg = csvByName.get(L004OpcodeRegistry.FULL_S2C_OPEN_ITEM_PACKAGE_RESULT);
    check(csvOpenPkg != null && csvOpenPkg == 0xE727, "csv 0xE727 OpenItemPackageResult confirmed");
  }

  private static void verifyCollisionIsolationMetadata() {
    RouteMetadata contrib = L004OpcodeRegistry.byId(RouteId.LIST_WORLD_BOSS_CONTRIBUTION);
    check(contrib != null && contrib.collisionIsolation() != null, "0xE727 collision rule present");
    CollisionIsolationRule rule = contrib.collisionIsolation();
    check(rule.sharedS2cOpcode() == 0xE727, "shared S2C opcode is 0xE727");
    check(rule.allowedCanonicalC2sOpcode() == 0x385F, "allowed canonical trigger is 0x385F");
    check(rule.legacyFallbackS2cOpcode() == 0xCF54, "legacy fallback S2C is 0xCF54");
    check(rule.conflictingFullName().contains("OpenItemPackageResult"), "documents OpenItemPackageResult");
    check(L004OpcodeRegistry.resolveReplyS2cOpcode(0x385F) == 0xE727, "0x385F -> 0xE727");
    check(L004OpcodeRegistry.resolveReplyS2cOpcode(0x8C25) == 0xCF54, "0x8C25 -> 0xCF54");
  }

  private static void verifyC2sWireRoundTrips() {
    assertC2sRoundTrip(0x2359, new ReceiveKirenosRewardReq("S2026_W1"));
    assertC2sRoundTrip(0x9914, new ReceiveKirenosRewardReq(""));
    assertC2sRoundTrip(0x1018, new GetWorldBossResultReq(0L));
    assertC2sRoundTrip(0xB010, new GetWorldBossResultReq(7L));
    assertC2sRoundTrip(0x1E48, new RequestMentorRankListReq(1L, 20L));
    assertC2sRoundTrip(0x7FA3, new RequestMentorRankListReq(0L, 0L));
    assertC2sRoundTrip(0x385F, new ListWorldBossContributionReq(1));
    assertC2sRoundTrip(0x8C25, new ListWorldBossContributionReq(2));
    assertC2sRoundTrip(0x6CDA, new RequestGuildBossRankListReq(2L, 50L));
    assertC2sRoundTrip(0xBFF5, new RequestGuildBossRankListReq(0L, 0L));
    assertC2sRoundTrip(0x73E9, new RequestGuildCompetitionRankListReq(1L, 100L));
    assertC2sRoundTrip(0x5D80, new RequestGuildCompetitionRankListReq(3L, 0L));

    byte[] structuredKirenos = L004KirenosRewardService.encodeRequest("S2026_W1", 1);
    L004DecodeResult<L004C2sRequest> decStructured =
        L004WireCodec.decodeRequest(0x2359, structuredKirenos);
    check(decStructured.ok()
        && new ReceiveKirenosRewardReq("S2026_W1").equals(decStructured.value()),
        "0x2359 structured seasonKey + classType decodes cleanly");
  }

  private static void assertC2sRoundTrip(int opcode, L004C2sRequest expected) {
    Packet pkt = L004WireCodec.encodeRequest(opcode, expected);
    check(pkt.opcode() == opcode, "encoded C2S opcode matches 0x" + Integer.toHexString(opcode));
    L004DecodeResult<L004C2sRequest> decoded = L004WireCodec.decodeRequest(pkt);
    check(decoded.ok(), "decoded C2S ok for 0x" + Integer.toHexString(opcode) + ": " + decoded.detail());
    check(expected.equals(decoded.value()), "decoded C2S equals input for 0x" + Integer.toHexString(opcode));
  }

  private static void verifyS2cWireRoundTrips() {
    ReceiveKirenosRewardRes kirenos = new ReceiveKirenosRewardRes(0);
    Packet kPkt = L004WireCodec.encodeKirenosRewardReply(kirenos);
    check(kPkt.opcode() == 0xBEA6 && kPkt.bodyLength() == 4, "0xBEA6 header & len");
    check(kirenos.equals(L004WireCodec.decodeKirenosRewardReply(kPkt.body()).value()), "0xBEA6 round-trip");

    WorldBossResultRes wbRes =
        new WorldBossResultRes(7L, 70L, 0L, "斩月剑圣", 4, true, 638000000000000000L, 1L, 5L, 30000L, 2L, 2L, 35000L);
    Packet wbPkt = L004WireCodec.encodeWorldBossResultReply(wbRes);
    check(wbPkt.opcode() == 0xA1D7, "0xA1D7 opcode");
    check(wbRes.equals(L004WireCodec.decodeWorldBossResultReply(wbPkt.body()).value()), "0xA1D7 round-trip");

    MentorRankListRes mentor =
        new MentorRankListRes(0, List.of(new MentorRankItem(1L, 301L, "师尊甲", 250L, 2L, 1L)));
    Packet mPkt = L004WireCodec.encodeMentorRankListReply(mentor);
    check(mPkt.opcode() == 0x2152, "0x2152 opcode");
    check(mentor.equals(L004WireCodec.decodeMentorRankListReply(mPkt.body()).value()), "0x2152 round-trip");

    WorldBossContributionRes contrib =
        new WorldBossContributionRes(
            0,
            List.of(new WorldBossIndivRankItem(1L, 103L, "TopHero", 2L, 30000L, 20L)),
            List.of(new WorldBossGuildRankItem(1L, 10L, "IronWing", 7L, 43000L, 3L)));
    Packet cCanon = L004WireCodec.encodeWorldBossContributionReply(0x385F, contrib);
    Packet cLegacy = L004WireCodec.encodeWorldBossContributionReply(0x8C25, contrib);
    check(cCanon.opcode() == 0xE727 && cLegacy.opcode() == 0xCF54, "contrib S2C opcode split");
    check(Arrays.equals(cCanon.body(), cLegacy.body()), "contrib wire body identical across 0xE727/0xCF54");
    check(contrib.equals(L004WireCodec.decodeWorldBossContributionReply(cCanon.body()).value()), "contrib round-trip");

    GuildBossRankListRes gbRes =
        new GuildBossRankListRes(
            0,
            List.of(new GuildBossGuildRankItem(1L, 9L, "DawnBlade", "LeaderB", 99000L, 12L)),
            List.of(new GuildBossMemberRankItem(1L, 103L, "TopHero", 45000L, 5L)));
    Packet gbPkt = L004WireCodec.encodeGuildBossRankListReply(gbRes);
    check(gbPkt.opcode() == 0xD532, "0xD532 opcode");
    check(gbRes.equals(L004WireCodec.decodeGuildBossRankListReply(gbPkt.body()).value()), "0xD532 round-trip");

    GuildCompetitionRankListRes gcRes =
        new GuildCompetitionRankListRes(
            0,
            List.of(new GuildCompetitionRankItem(1L, 7L, "IronWing", "LeaderA", 1200L, 880L)),
            1L, 1L, 7L, "IronWing", "LeaderA", 1200L, 880L);
    Packet gcPkt = L004WireCodec.encodeGuildCompetitionRankListReply(gcRes);
    check(gcPkt.opcode() == 0xEAA6, "0xEAA6 opcode");
    check(gcRes.equals(L004WireCodec.decodeGuildCompetitionRankListReply(gcPkt.body()).value()), "0xEAA6 round-trip");
  }

  private static void verifySyncKirenosKnightsPushWire() {
    byte[] body = L004KirenosKnightsPush.encodeBody(0x12345678L);
    check(Arrays.equals(body, new byte[] {0x78, 0x56, 0x34, 0x12}), "0x08EA u32 little-endian bytes");
    byte[] frame = L004KirenosKnightsPush.encodeNetStreamFrame(0xFFFF_FFFFL);
    check(frame.length == 10, "0x08EA NetStream frame length=10");
    check(FrameCodec.peekTotalLength(frame) == 10, "frame totalLen=10");
    check(FrameCodec.peekStreamHash(frame) == FrameCodec.HASH_NETSTREAM, "frame streamHash=0x55E0");
    check(FrameCodec.peekOpcode(frame) == 0x08EA, "frame opcode=0x08EA");
    L004DecodeResult<SyncKirenosKnightsInfoPayload> decoded =
        L004KirenosKnightsPush.decodeNetStreamFrame(frame);
    check(decoded.ok() && decoded.value().kirenosKnightsLevel() == 0xFFFF_FFFFL, "0x08EA max u32 round-trip");
  }

  private static void verifyMalformedPayloadTolerance() {
    check(L004WireCodec.decodeRequest(null).code() == L004ErrorCode.NULL_PAYLOAD, "null packet");
    check(L004WireCodec.decodeRequest(0xFFFF, new byte[0]).code() == L004ErrorCode.UNSUPPORTED_OPCODE, "unknown op");
    check(L004WireCodec.decodeRequest(0x385F, new byte[] {1, 2}).code() == L004ErrorCode.TRUNCATED_PAYLOAD, "truncated u32");
    check(L004WireCodec.decodeRequest(0x385F, new PacketWriter().u32(9).toByteArray()).code() == L004ErrorCode.INVALID_FIELD_VALUE, "type out of range");
    check(L004WireCodec.decodeRequest(0x2359, new byte[] {3, 0, 0x41, 0}).code() == L004ErrorCode.TRUNCATED_PAYLOAD, "truncated wstring");
    check(L004WireCodec.decodeRequest(0x2359, new byte[] {2, 0, 0x41, 0, 0x42, 0}).code() == L004ErrorCode.UNTERMINATED_STRING, "unterminated wstring");
    check(L004WireCodec.decodeRequest(0x1018, new byte[] {1, 0, 0, 0, 99}).code() == L004ErrorCode.TRAILING_BYTES, "trailing bytes");
    check(L004KirenosKnightsPush.decodeBody(new byte[] {1, 2, 3}).code() == L004ErrorCode.TRUNCATED_PAYLOAD, "0x08EA truncated body");
    check(L004KirenosKnightsPush.decodeBody(new byte[] {1, 2, 3, 4, 5}).code() == L004ErrorCode.TRAILING_BYTES, "0x08EA trailing body");
    check(L004KirenosKnightsPush.decodeNetStreamFrame(new byte[10]).code() == L004ErrorCode.HEADER_MISMATCH, "0x08EA bad header");
    check(L004WireCodec.decodeWorldBossResultReply(new byte[] {0, 0, 0, 0}).code() == L004ErrorCode.HEADER_MISMATCH, "S2C bad struct header");
  }

  private static void verifyRouterEndToEndWithDatabase() throws Exception {
    Path dir = Files.createTempDirectory("l004-wire-test-");
    Path dbPath = dir.resolve("l004.db");
    Path emptyDbPath = dir.resolve("empty.db");
    try (Database db = new Database(dbPath.toString());
        Database emptyDb = new Database(emptyDbPath.toString())) {
      seedTestDatabase(db);
      Session char103 = makeSession(103, "TopHero");
      Session char201 = makeSession(201, "KnightA");
      Session charRank101 = makeSession(202, "OutOfTop100");
      Session charBanned = makeSession(203, "BannedKnight");
      Session char301 = makeSession(301, "MasterA");
      Session unlogged = makeSession(0, "Guest");

      verifyContribRouterSplit(db, char103);
      verifyWorldBossResultRouter(db, char103);
      verifyMentorAndGuildRouters(db, char103, char301);
      verifyKirenosRewardAndSecurityGuards(db, char201, charRank101, charBanned, unlogged);
      verifyRouterMalformedTolerance(db, char103);
      verifyEmptyDatabaseSafety(emptyDb, char103);
      verifyHotToggleRollback(db, char103);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir.resolve("l004.db-wal"));
      Files.deleteIfExists(dir.resolve("l004.db-shm"));
      Files.deleteIfExists(emptyDbPath);
      Files.deleteIfExists(dir.resolve("empty.db-wal"));
      Files.deleteIfExists(dir.resolve("empty.db-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void verifyContribRouterSplit(Database db, Session session) {
    List<Packet> canonSink = new ArrayList<>();
    L004DispatchOutcome canonOut = L004RankRouter.dispatchDetailed(
        db, session, new Packet(0x385F, new PacketWriter().u32(0).toByteArray()), canonSink::add);
    check(canonOut.handled() && canonOut.replyS2cOpcode() == 0xE727 && canonSink.size() == 1, "0x385F -> 0xE727");
    check(canonSink.get(0).opcode() == 0xE727, "canonical packet opcode is 0xE727");
    L004DecodeResult<WorldBossContributionRes> decCanon =
        L004WireCodec.decodeWorldBossContributionReply(canonSink.get(0).body());
    check(decCanon.ok() && decCanon.value().playerRanks().size() == 2 && decCanon.value().guildRanks().size() == 2,
        "0xE727 payload decoded cleanly");

    List<Packet> legacySink = new ArrayList<>();
    L004DispatchOutcome legacyOut = L004RankRouter.dispatchDetailed(
        db, session, new Packet(0x8C25, new PacketWriter().u32(0).toByteArray()), legacySink::add);
    check(legacyOut.handled() && legacyOut.replyS2cOpcode() == 0xCF54 && legacySink.size() == 1, "0x8C25 -> 0xCF54");
    check(legacySink.get(0).opcode() == 0xCF54, "legacy packet opcode is 0xCF54");
    check(Arrays.equals(canonSink.get(0).body(), legacySink.get(0).body()), "0xE727 and 0xCF54 body identical");
  }

  private static void verifyWorldBossResultRouter(Database db, Session session) {
    for (int op : new int[] {0x1018, 0xB010}) {
      List<Packet> sink = new ArrayList<>();
      L004DispatchOutcome out = L004RankRouter.dispatchDetailed(db, session, new Packet(op, new byte[0]), sink::add);
      check(out.handled() && out.replyS2cOpcode() == 0xA1D7 && sink.size() == 1, "wb result op=0x" + Integer.toHexString(op));
      L004DecodeResult<WorldBossResultRes> dec = L004WireCodec.decodeWorldBossResultReply(sink.get(0).body());
      check(dec.ok() && dec.value().index() == 7L && "SlayerB".equals(dec.value().playerName())
          && dec.value().individualRank() == 1L && dec.value().guildRank() == 1L, "wb result fields");
    }
  }

  private static void verifyMentorAndGuildRouters(Database db, Session char103, Session char301) {
    for (int op : new int[] {0x1E48, 0x7FA3}) {
      List<Packet> sink = new ArrayList<>();
      L004RankRouter.dispatchDetailed(db, char301, new Packet(op, new byte[0]), sink::add);
      check(sink.size() == 1 && sink.get(0).opcode() == 0x2152, "mentor op=0x" + Integer.toHexString(op));
      L004DecodeResult<MentorRankListRes> dec = L004WireCodec.decodeMentorRankListReply(sink.get(0).body());
      check(dec.ok() && dec.value().ranks().size() == 1 && dec.value().ranks().get(0).mentorId() == 301L, "mentor decoded");
    }
    for (int op : new int[] {0x6CDA, 0xBFF5}) {
      List<Packet> sink = new ArrayList<>();
      L004RankRouter.dispatchDetailed(db, char103, new Packet(op, new byte[0]), sink::add);
      check(sink.size() == 1 && sink.get(0).opcode() == 0xD532, "guild boss op=0x" + Integer.toHexString(op));
      L004DecodeResult<GuildBossRankListRes> dec = L004WireCodec.decodeGuildBossRankListReply(sink.get(0).body());
      check(dec.ok() && dec.value().guildRanks().size() == 2, "guild boss decoded");
    }
    for (int op : new int[] {0x73E9, 0x5D80}) {
      List<Packet> sink = new ArrayList<>();
      L004RankRouter.dispatchDetailed(db, char103, new Packet(op, new byte[0]), sink::add);
      check(sink.size() == 1 && sink.get(0).opcode() == 0xEAA6, "guild comp op=0x" + Integer.toHexString(op));
      L004DecodeResult<GuildCompetitionRankListRes> dec =
          L004WireCodec.decodeGuildCompetitionRankListReply(sink.get(0).body());
      check(dec.ok() && dec.value().infos().size() == 2, "guild comp decoded");
    }
  }

  private static void verifyKirenosRewardAndSecurityGuards(
      Database db, Session char201, Session charRank101, Session charBanned, Session unlogged)
      throws Exception {
    // 1. Rank 1 active character in KIRENOS archive -> succeeds via L004KirenosRewardService, emits 0xBEA6 + 0x08EA(level=10).
    List<Packet> firstSink = new ArrayList<>();
    L004DispatchOutcome first = L004RankRouter.dispatchDetailed(
        db, char201, new Packet(0x2359, new byte[0]), firstSink::add);
    check(first.handled() && first.kirenosPushEmitted() && firstSink.size() == 2, "0x2359 emits 0xBEA6 + 0x08EA");
    check(firstSink.get(0).opcode() == 0xBEA6 && firstSink.get(1).opcode() == 0x08EA, "reply then 0x08EA push");
    L004DecodeResult<ReceiveKirenosRewardRes> replyDec =
        L004WireCodec.decodeKirenosRewardReply(firstSink.get(0).body());
    L004DecodeResult<SyncKirenosKnightsInfoPayload> pushDec =
        L004WireCodec.decodeSyncKirenosKnightsInfo(firstSink.get(1).body());
    check(replyDec.ok() && replyDec.value().result() == L004KirenosRewardService.RESULT_OK, "0x2359 Result=0");
    check(pushDec.ok() && pushDec.value().kirenosKnightsLevel() == 10L, "0x08EA Gold Knights level=10");
    check(queryCharacterGold(db, 201) == 500_000L, "L004KirenosRewardService actually credited 500,000 gold");

    // 2. Duplicate claim via legacy alias 0x9914 -> rejected with RESULT_ALREADY_CLAIMED, suppresses 0x08EA.
    List<Packet> replaySink = new ArrayList<>();
    L004DispatchOutcome replay = L004RankRouter.dispatchDetailed(
        db, char201, new Packet(0x9914, new byte[0]), replaySink::add);
    check(replay.handled() && !replay.kirenosPushEmitted() && replaySink.size() == 1, "duplicate claim suppresses 0x08EA");
    check(L004WireCodec.decodeKirenosRewardReply(replaySink.get(0).body()).value().result()
        == L004KirenosRewardService.RESULT_ALREADY_CLAIMED, "duplicate Result=RESULT_ALREADY_CLAIMED");

    // 3. Rank 101 character -> rejected with RESULT_INELIGIBLE (3), no 0x08EA.
    List<Packet> rank101Sink = new ArrayList<>();
    L004DispatchOutcome rank101Out = L004RankRouter.dispatchDetailed(
        db, charRank101, new Packet(0x2359, L004KirenosRewardService.encodeRequest("S2026_W1", 0)), rank101Sink::add);
    check(rank101Out.handled() && !rank101Out.kirenosPushEmitted() && rank101Sink.size() == 1, "rank 101 emits only 0xBEA6");
    check(L004WireCodec.decodeKirenosRewardReply(rank101Sink.get(0).body()).value().result()
        == L004KirenosRewardService.RESULT_INELIGIBLE, "rank 101 rejected as RESULT_INELIGIBLE");

    // 4. Banned account -> rejected with RESULT_ACCOUNT_RESTRICTED (5), no 0x08EA.
    List<Packet> bannedSink = new ArrayList<>();
    L004DispatchOutcome bannedOut = L004RankRouter.dispatchDetailed(
        db, charBanned, new Packet(0x2359, new byte[0]), bannedSink::add);
    check(bannedOut.handled() && !bannedOut.kirenosPushEmitted() && bannedSink.size() == 1, "banned account emits only 0xBEA6");
    check(L004WireCodec.decodeKirenosRewardReply(bannedSink.get(0).body()).value().result()
        == L004KirenosRewardService.RESULT_ACCOUNT_RESTRICTED, "banned account rejected as RESULT_ACCOUNT_RESTRICTED");

    // 5. Unlogged-in character (charId=0) -> rejected with RESULT_INVALID_REQUEST (1), no exception.
    List<Packet> unloggedSink = new ArrayList<>();
    L004DispatchOutcome unloggedOut = L004RankRouter.dispatchDetailed(
        db, unlogged, new Packet(0x2359, new byte[0]), unloggedSink::add);
    check(unloggedOut.handled() && !unloggedOut.kirenosPushEmitted() && unloggedSink.size() == 1, "unlogged char safe reply");
    check(L004WireCodec.decodeKirenosRewardReply(unloggedSink.get(0).body()).value().result()
        == L004KirenosRewardService.RESULT_INVALID_REQUEST, "unlogged char Result=RESULT_INVALID_REQUEST");
  }

  private static void verifyRouterMalformedTolerance(Database db, Session session) {
    List<Packet> sink = new ArrayList<>();
    L004DispatchOutcome bad = L004RankRouter.dispatchDetailed(
        db, session, new Packet(0x2359, new byte[] {5, 0, 0x41}), sink::add);
    check(bad.handled() && bad.decodeError() == L004ErrorCode.TRUNCATED_PAYLOAD, "router catches truncated 0x2359");
    check(!bad.kirenosPushEmitted() && sink.size() == 1 && sink.get(0).opcode() == 0xBEA6, "router returns safe error reply");
    check(L004WireCodec.decodeKirenosRewardReply(sink.get(0).body()).value().result()
        == L004ErrorCode.TRUNCATED_PAYLOAD.wireResultCode(), "error code carried in Result");
  }

  private static void verifyEmptyDatabaseSafety(Database emptyDb, Session session) {
    int[] canonicalOps = {0x2359, 0x1018, 0x1E48, 0x385F, 0x6CDA, 0x73E9};
    for (int op : canonicalOps) {
      List<Packet> sink = new ArrayList<>();
      L004DispatchOutcome out = L004RankRouter.dispatchDetailed(
          emptyDb, session, new Packet(op, new byte[0]), sink::add);
      check(out.handled() && sink.size() == 1, "empty DB handles op=0x" + Integer.toHexString(op));
    }
  }

  private static void verifyHotToggleRollback(Database db, Session session) {
    String prev = System.getProperty(L004RankRouter.ENABLED_FLAG);
    try {
      System.setProperty(L004RankRouter.ENABLED_FLAG, "false");
      check(!L004RankRouter.isEnabled(), "hot-toggle disables router");
      List<Packet> sink = new ArrayList<>();
      L004DispatchOutcome out = L004RankRouter.dispatchDetailed(
          db, session, new Packet(0x1018, new byte[0]), sink::add);
      check(!out.handled() && sink.isEmpty(), "disabled router returns unhandled with zero packets");
    } finally {
      if (prev == null) {
        System.clearProperty(L004RankRouter.ENABLED_FLAG);
      } else {
        System.setProperty(L004RankRouter.ENABLED_FLAG, prev);
      }
      check(L004RankRouter.isEnabled(), "hot-toggle restored");
    }
  }

  private static long queryCharacterGold(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void seedTestDatabase(Database db) throws Exception {
    db.applySchema();
    WorldBossService.ensureSchema(db);
    long now = Instant.now().getEpochSecond();
    try (Connection conn = db.open()) {
      P12FriendMentorService.ensureMentorSchema(conn);
      try (Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE IF NOT EXISTS game_guild("
            + "id INTEGER PRIMARY KEY, guild_id TEXT, level INTEGER, notice_writer TEXT)");
        st.execute("CREATE TABLE IF NOT EXISTS guild_member("
            + "character_id INTEGER PRIMARY KEY, guild_id INTEGER, joined_at INTEGER DEFAULT 0)");
        st.execute("CREATE TABLE IF NOT EXISTS rank_dps_record("
            + "character_id INTEGER NOT NULL, character_name TEXT NOT NULL, class_type INTEGER NOT NULL,"
            + " level INTEGER NOT NULL, stage_group_id TEXT NOT NULL, guild_name TEXT NOT NULL DEFAULT '',"
            + " dps INTEGER NOT NULL, clear_time_ms INTEGER NOT NULL, clear_count INTEGER NOT NULL DEFAULT 1,"
            + " season_key TEXT NOT NULL, updated_at INTEGER NOT NULL,"
            + " PRIMARY KEY(character_id, stage_group_id, season_key))");

        insertAccountAndChar(conn, 103, 0, 103, "TopHero", 2, 70, null);
        insertAccountAndChar(conn, 201, 0, 201, "KnightA", 1, 70, null);
        insertAccountAndChar(conn, 202, 0, 202, "OutOfTop100", 1, 70, null);
        insertAccountAndChar(conn, 203, 1, 203, "BannedKnight", 1, 70, null);
        insertAccountAndChar(conn, 301, 0, 301, "MasterA", 3, 70, null);

        st.execute("INSERT INTO game_guild VALUES(10,'IronWing',7,'LeaderA'),(20,'DawnBlade',9,'LeaderB')");
        st.execute("INSERT INTO guild_member VALUES(101,10,100),(103,20,100)");
        st.execute("INSERT INTO wb_instances(instance_id,boss_index,boss_level,stage_id,npc_id,"
            + "max_hp,current_hp,status,window_start,window_end,finish_character_id,"
            + "finish_player_name,finish_guild_id,finish_class_type,killed_at) VALUES("
            + "1,7,70,'WB_S1','NPC_1',100000,0,'KILLED'," + (now - 60) + "," + (now + 3600)
            + ",101,'SlayerB',10,4," + now + ")");
        st.execute("INSERT INTO wb_damage_log VALUES"
            + "(1,103,'TopHero',20,2,30000,5,1000),(1,101,'Alpha',10,1,20000,4,1001)");
        st.execute("INSERT INTO p12_mentor_registration(character_id,actor_name,active,updated_at) VALUES(301,'MasterA',1,100)");
        st.execute("INSERT INTO p12_mentor_binding(regist_id,mentor_id,apprentice_id,status,"
            + "milestone_points,graduation_claimed,updated_at) VALUES(1,301,401,'GRADUATED',200,1,100)");

        // KIRENOS archive S2026_W1: char201 is Rank 1 (dps=999999), 99 fillers ranks 2..100, char202 is Rank 101 (dps=100).
        st.execute("INSERT INTO rank_dps_record VALUES"
            + "(201,'KnightA',1,70,'KIRENOS','IronWing',999999,15000,1,'S2026_W1',2000)");
        st.execute("INSERT INTO rank_dps_record VALUES"
            + "(203,'BannedKnight',1,70,'KIRENOS','IronWing',950000,16000,1,'S2026_W1',2000)");
        try (PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO rank_dps_record VALUES(?,?,1,70,'KIRENOS','',?,20000,1,'S2026_W1',2000)")) {
          for (int i = 0; i < 98; i++) {
            int fillerId = 5000 + i;
            ps.setInt(1, fillerId);
            ps.setString(2, "Filler_" + fillerId);
            ps.setLong(3, 500_000L - (i * 1000L));
            ps.addBatch();
          }
          ps.executeBatch();
        }
        st.execute("INSERT INTO rank_dps_record VALUES"
            + "(202,'OutOfTop100',1,70,'KIRENOS','',100,50000,1,'S2026_W1',2000)");
      }
    }
  }

  private static void insertAccountAndChar(
      Connection conn, int accId, int banned, int charId, String name, int classId, int level, String deleteAt)
      throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT OR IGNORE INTO account(id, login, banned) VALUES(?, ?, ?)")) {
      ps.setInt(1, accId);
      ps.setString(2, "l004_login_" + accId);
      ps.setInt(3, banned);
      ps.executeUpdate();
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold, delete_at)"
            + " VALUES(?, ?, ?, ?, ?, ?, 0, ?)")) {
      ps.setInt(1, charId);
      ps.setInt(2, accId);
      ps.setInt(3, charId);
      ps.setString(4, name);
      ps.setInt(5, classId);
      ps.setInt(6, level);
      ps.setString(7, deleteAt);
      ps.executeUpdate();
    }
  }

  private static Session makeSession(int charId, String accountName) {
    Session session = new Session("l004-" + charId, null, null);
    session.characterId(charId);
    session.accountId(charId);
    session.playerSerial(charId * 10);
    session.account(accountName);
    return session;
  }
}
