/* 【模块职责】验证 L004 6+1 协议双哈希注册表、OpcodeHash 自检、逐字节编解码、0xE727/0xCF54 分流、0x08EA 推送与畸形载荷容错。
 * 【上游入口与下游输出】独立运行 main 入口，使用临时 SQLite 库驱动 L004WireCodec_PR984、L004KirenosKnightsPush 与 L004RankRouter_PR984。
 * 【线程模型与不变量】单 JVM 串行断言，测试结束后清理临时 SQLite 文件，不触碰生产库或既有配置。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 L004 编解码、哈希映射或 0x08EA 推送后必须重新运行本测试。
 */

package org.jfzr.expansion;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l004.L004KirenosKnightsPush;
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
import org.jfzr.expansion.l004.L004RankRouter_PR984;
import org.jfzr.expansion.l004.L004RankRouter_PR984.L004DispatchOutcome;
import org.jfzr.expansion.l004.L004WireCodec_PR984;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.RankingPersistenceService;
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
  }

  private static void assertC2sRoundTrip(int opcode, L004C2sRequest expected) {
    Packet pkt = L004WireCodec_PR984.encodeRequest(opcode, expected);
    check(pkt.opcode() == opcode, "encoded C2S opcode matches 0x" + Integer.toHexString(opcode));
    L004DecodeResult<L004C2sRequest> decoded = L004WireCodec_PR984.decodeRequest(pkt);
    check(decoded.ok(), "decoded C2S ok for 0x" + Integer.toHexString(opcode) + ": " + decoded.detail());
    check(expected.equals(decoded.value()), "decoded C2S equals input for 0x" + Integer.toHexString(opcode));
  }

  private static void verifyS2cWireRoundTrips() {
    ReceiveKirenosRewardRes kirenos = new ReceiveKirenosRewardRes(0);
    Packet kPkt = L004WireCodec_PR984.encodeKirenosRewardReply(kirenos);
    check(kPkt.opcode() == 0xBEA6 && kPkt.bodyLength() == 4, "0xBEA6 header & len");
    check(kirenos.equals(L004WireCodec_PR984.decodeKirenosRewardReply(kPkt.body()).value()), "0xBEA6 round-trip");

    WorldBossResultRes wbRes =
        new WorldBossResultRes(7L, 70L, 0L, "斩月剑圣", 4, true, 638000000000000000L, 1L, 5L, 30000L, 2L, 2L, 35000L);
    Packet wbPkt = L004WireCodec_PR984.encodeWorldBossResultReply(wbRes);
    check(wbPkt.opcode() == 0xA1D7, "0xA1D7 opcode");
    check(wbRes.equals(L004WireCodec_PR984.decodeWorldBossResultReply(wbPkt.body()).value()), "0xA1D7 round-trip");

    MentorRankListRes mentor =
        new MentorRankListRes(0, List.of(new MentorRankItem(1L, 301L, "师尊甲", 250L, 2L, 1L)));
    Packet mPkt = L004WireCodec_PR984.encodeMentorRankListReply(mentor);
    check(mPkt.opcode() == 0x2152, "0x2152 opcode");
    check(mentor.equals(L004WireCodec_PR984.decodeMentorRankListReply(mPkt.body()).value()), "0x2152 round-trip");

    WorldBossContributionRes contrib =
        new WorldBossContributionRes(
            0,
            List.of(new WorldBossIndivRankItem(1L, 103L, "TopHero", 2L, 30000L, 20L)),
            List.of(new WorldBossGuildRankItem(1L, 10L, "IronWing", 7L, 43000L, 3L)));
    Packet cCanon = L004WireCodec_PR984.encodeWorldBossContributionReply(0x385F, contrib);
    Packet cLegacy = L004WireCodec_PR984.encodeWorldBossContributionReply(0x8C25, contrib);
    check(cCanon.opcode() == 0xE727 && cLegacy.opcode() == 0xCF54, "contrib S2C opcode split");
    check(Arrays.equals(cCanon.body(), cLegacy.body()), "contrib wire body identical across 0xE727/0xCF54");
    check(contrib.equals(L004WireCodec_PR984.decodeWorldBossContributionReply(cCanon.body()).value()), "contrib round-trip");

    GuildBossRankListRes gbRes =
        new GuildBossRankListRes(
            0,
            List.of(new GuildBossGuildRankItem(1L, 9L, "DawnBlade", "LeaderB", 99000L, 12L)),
            List.of(new GuildBossMemberRankItem(1L, 103L, "TopHero", 45000L, 5L)));
    Packet gbPkt = L004WireCodec_PR984.encodeGuildBossRankListReply(gbRes);
    check(gbPkt.opcode() == 0xD532, "0xD532 opcode");
    check(gbRes.equals(L004WireCodec_PR984.decodeGuildBossRankListReply(gbPkt.body()).value()), "0xD532 round-trip");

    GuildCompetitionRankListRes gcRes =
        new GuildCompetitionRankListRes(
            0,
            List.of(new GuildCompetitionRankItem(1L, 7L, "IronWing", "LeaderA", 1200L, 880L)),
            1L, 1L, 7L, "IronWing", "LeaderA", 1200L, 880L);
    Packet gcPkt = L004WireCodec_PR984.encodeGuildCompetitionRankListReply(gcRes);
    check(gcPkt.opcode() == 0xEAA6, "0xEAA6 opcode");
    check(gcRes.equals(L004WireCodec_PR984.decodeGuildCompetitionRankListReply(gcPkt.body()).value()), "0xEAA6 round-trip");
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
    check(L004WireCodec_PR984.decodeRequest(null).code() == L004ErrorCode.NULL_PAYLOAD, "null packet");
    check(L004WireCodec_PR984.decodeRequest(0xFFFF, new byte[0]).code() == L004ErrorCode.UNSUPPORTED_OPCODE, "unknown op");
    check(L004WireCodec_PR984.decodeRequest(0x385F, new byte[] {1, 2}).code() == L004ErrorCode.TRUNCATED_PAYLOAD, "truncated u32");
    check(L004WireCodec_PR984.decodeRequest(0x385F, new PacketWriter().u32(9).toByteArray()).code() == L004ErrorCode.INVALID_FIELD_VALUE, "type out of range");
    check(L004WireCodec_PR984.decodeRequest(0x2359, new byte[] {3, 0, 0x41, 0}).code() == L004ErrorCode.TRUNCATED_PAYLOAD, "truncated wstring");
    check(L004WireCodec_PR984.decodeRequest(0x2359, new byte[] {2, 0, 0x41, 0, 0x42, 0}).code() == L004ErrorCode.UNTERMINATED_STRING, "unterminated wstring");
    check(L004WireCodec_PR984.decodeRequest(0x1018, new byte[] {1, 0, 0, 0, 99}).code() == L004ErrorCode.TRAILING_BYTES, "trailing bytes");
    check(L004KirenosKnightsPush.decodeBody(new byte[] {1, 2, 3}).code() == L004ErrorCode.TRUNCATED_PAYLOAD, "0x08EA truncated body");
    check(L004KirenosKnightsPush.decodeBody(new byte[] {1, 2, 3, 4, 5}).code() == L004ErrorCode.TRAILING_BYTES, "0x08EA trailing body");
    check(L004KirenosKnightsPush.decodeNetStreamFrame(new byte[10]).code() == L004ErrorCode.HEADER_MISMATCH, "0x08EA bad header");
    check(L004WireCodec_PR984.decodeWorldBossResultReply(new byte[] {0, 0, 0, 0}).code() == L004ErrorCode.HEADER_MISMATCH, "S2C bad struct header");
  }

  private static void verifyRouterEndToEndWithDatabase() throws Exception {
    Path dir = Files.createTempDirectory("l004-wire-test-");
    Path dbPath = dir.resolve("l004.db");
    try (Database db = new Database(dbPath.toString())) {
      seedTestDatabase(db);
      Session char103 = makeSession(103, "TopHero");
      Session char201 = makeSession(201, "KnightA");
      Session char301 = makeSession(301, "MasterA");

      verifyContribRouterSplit(db, char103);
      verifyWorldBossResultRouter(db, char103);
      verifyMentorAndGuildRouters(db, char103, char301);
      verifyKirenosRewardAndPushRouter(db, char201);
      verifyRouterMalformedTolerance(db, char103);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir.resolve("l004.db-wal"));
      Files.deleteIfExists(dir.resolve("l004.db-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void verifyContribRouterSplit(Database db, Session session) {
    List<Packet> canonSink = new ArrayList<>();
    L004DispatchOutcome canonOut = L004RankRouter_PR984.dispatchDetailed(
        db, session, new Packet(0x385F, new PacketWriter().u32(0).toByteArray()), canonSink::add);
    check(canonOut.handled() && canonOut.replyS2cOpcode() == 0xE727 && canonSink.size() == 1, "0x385F -> 0xE727");
    check(canonSink.get(0).opcode() == 0xE727, "canonical packet opcode is 0xE727");
    L004DecodeResult<WorldBossContributionRes> decCanon =
        L004WireCodec_PR984.decodeWorldBossContributionReply(canonSink.get(0).body());
    check(decCanon.ok() && decCanon.value().playerRanks().size() == 2 && decCanon.value().guildRanks().size() == 2,
        "0xE727 payload decoded cleanly");

    List<Packet> legacySink = new ArrayList<>();
    L004DispatchOutcome legacyOut = L004RankRouter_PR984.dispatchDetailed(
        db, session, new Packet(0x8C25, new PacketWriter().u32(0).toByteArray()), legacySink::add);
    check(legacyOut.handled() && legacyOut.replyS2cOpcode() == 0xCF54 && legacySink.size() == 1, "0x8C25 -> 0xCF54");
    check(legacySink.get(0).opcode() == 0xCF54, "legacy packet opcode is 0xCF54");
    check(Arrays.equals(canonSink.get(0).body(), legacySink.get(0).body()), "0xE727 and 0xCF54 body identical");
  }

  private static void verifyWorldBossResultRouter(Database db, Session session) {
    for (int op : new int[] {0x1018, 0xB010}) {
      List<Packet> sink = new ArrayList<>();
      L004DispatchOutcome out = L004RankRouter_PR984.dispatchDetailed(db, session, new Packet(op, new byte[0]), sink::add);
      check(out.handled() && out.replyS2cOpcode() == 0xA1D7 && sink.size() == 1, "wb result op=0x" + Integer.toHexString(op));
      L004DecodeResult<WorldBossResultRes> dec = L004WireCodec_PR984.decodeWorldBossResultReply(sink.get(0).body());
      check(dec.ok() && dec.value().index() == 7L && "SlayerB".equals(dec.value().playerName())
          && dec.value().individualRank() == 1L && dec.value().guildRank() == 1L, "wb result fields");
    }
  }

  private static void verifyMentorAndGuildRouters(Database db, Session char103, Session char301) {
    for (int op : new int[] {0x1E48, 0x7FA3}) {
      List<Packet> sink = new ArrayList<>();
      L004RankRouter_PR984.dispatchDetailed(db, char301, new Packet(op, new byte[0]), sink::add);
      check(sink.size() == 1 && sink.get(0).opcode() == 0x2152, "mentor op=0x" + Integer.toHexString(op));
      L004DecodeResult<MentorRankListRes> dec = L004WireCodec_PR984.decodeMentorRankListReply(sink.get(0).body());
      check(dec.ok() && dec.value().ranks().size() == 1 && dec.value().ranks().get(0).mentorId() == 301L, "mentor decoded");
    }
    for (int op : new int[] {0x6CDA, 0xBFF5}) {
      List<Packet> sink = new ArrayList<>();
      L004RankRouter_PR984.dispatchDetailed(db, char103, new Packet(op, new byte[0]), sink::add);
      check(sink.size() == 1 && sink.get(0).opcode() == 0xD532, "guild boss op=0x" + Integer.toHexString(op));
      check(L004WireCodec_PR984.decodeGuildBossRankListReply(sink.get(0).body()).ok(), "guild boss decoded");
    }
    for (int op : new int[] {0x73E9, 0x5D80}) {
      List<Packet> sink = new ArrayList<>();
      L004RankRouter_PR984.dispatchDetailed(db, char103, new Packet(op, new byte[0]), sink::add);
      check(sink.size() == 1 && sink.get(0).opcode() == 0xEAA6, "guild comp op=0x" + Integer.toHexString(op));
      check(L004WireCodec_PR984.decodeGuildCompetitionRankListReply(sink.get(0).body()).ok(), "guild comp decoded");
    }
  }

  private static void verifyKirenosRewardAndPushRouter(Database db, Session char201) {
    List<Packet> firstSink = new ArrayList<>();
    L004DispatchOutcome first = L004RankRouter_PR984.dispatchDetailed(
        db, char201, new Packet(0x2359, new byte[0]), firstSink::add);
    check(first.handled() && first.kirenosPushEmitted() && firstSink.size() == 2, "0x2359 emits 0xBEA6 + 0x08EA");
    check(firstSink.get(0).opcode() == 0xBEA6 && firstSink.get(1).opcode() == 0x08EA, "reply then 0x08EA push");
    L004DecodeResult<ReceiveKirenosRewardRes> replyDec =
        L004WireCodec_PR984.decodeKirenosRewardReply(firstSink.get(0).body());
    L004DecodeResult<SyncKirenosKnightsInfoPayload> pushDec =
        L004WireCodec_PR984.decodeSyncKirenosKnightsInfo(firstSink.get(1).body());
    check(replyDec.ok() && replyDec.value().result() == 0, "0x2359 Result=0");
    check(pushDec.ok() && pushDec.value().kirenosKnightsLevel() == 1L, "0x08EA KirenosKnightsLevel=1");

    List<Packet> replaySink = new ArrayList<>();
    L004DispatchOutcome replay = L004RankRouter_PR984.dispatchDetailed(
        db, char201, new Packet(0x9914, new byte[0]), replaySink::add);
    check(replay.handled() && !replay.kirenosPushEmitted() && replaySink.size() == 1, "duplicate claim suppresses 0x08EA");
    check(L004WireCodec_PR984.decodeKirenosRewardReply(replaySink.get(0).body()).value().result() != 0, "duplicate Result!=0");
  }

  private static void verifyRouterMalformedTolerance(Database db, Session session) {
    List<Packet> sink = new ArrayList<>();
    L004DispatchOutcome bad = L004RankRouter_PR984.dispatchDetailed(
        db, session, new Packet(0x2359, new byte[] {5, 0, 0x41}), sink::add);
    check(bad.handled() && bad.decodeError() == L004ErrorCode.TRUNCATED_PAYLOAD, "router catches truncated 0x2359");
    check(!bad.kirenosPushEmitted() && sink.size() == 1 && sink.get(0).opcode() == 0xBEA6, "router returns safe error reply");
    check(L004WireCodec_PR984.decodeKirenosRewardReply(sink.get(0).body()).value().result()
        == L004ErrorCode.TRUNCATED_PAYLOAD.wireResultCode(), "error code carried in Result");
  }

  private static void seedTestDatabase(Database db) throws Exception {
    WorldBossService.ensureSchema(db);
    P12WaveStateDao dao = new P12WaveStateDao(db);
    RankingPersistenceService.recordDps(dao, 201, "KnightA", 1, 70, "GLOBAL", "IronWing", 88000L, 25000L, true);
    long now = Instant.now().getEpochSecond();
    try (Connection conn = db.open()) {
      P12FriendMentorService.ensureMentorSchema(conn);
      try (Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE IF NOT EXISTS game_guild("
            + "id INTEGER PRIMARY KEY, guild_id TEXT, level INTEGER, notice_writer TEXT)");
        st.execute("CREATE TABLE IF NOT EXISTS guild_member("
            + "character_id INTEGER PRIMARY KEY, guild_id INTEGER)");
        st.execute("INSERT INTO game_guild VALUES(10,'IronWing',7,'LeaderA'),(20,'DawnBlade',9,'LeaderB')");
        st.execute("INSERT INTO guild_member VALUES(101,10),(103,20)");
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
        st.execute("INSERT INTO rank_dps_record VALUES"
            + "(201,'KnightA',1,70,'GLOBAL','IronWing',90000,20000,1,'S2026_W1',2000)");
      }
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
