// 【模块职责】验证 L004 6+1 协议双哈希注册、逐字节编解码、0xE727/0xCF54 分流、0x08EA 推送与畸形载荷容错。
// 【上游入口与下游输出】独立运行 main() 断言全部协议闭环，使用临时 SQLite 库测试空库与实库路由，不触碰生产库。
// 【线程模型与不变量】单 JVM 串行执行；覆盖 6 条真实 C2S、6 条历史别名与 0x08EA，畸形输入严禁抛未捕获异常。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L004 任意编解码或路由逻辑后运行本测试并复跑 WorldBossMentorKirenosRankRegression。

package org.jfzr.expansion;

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
import java.util.Optional;
import org.jfzr.data.Database;
import org.jfzr.expansion.l004.L004KirenosKnightsPush_PR991;
import org.jfzr.expansion.l004.L004OpcodeRegistry_PR991;
import org.jfzr.expansion.l004.L004OpcodeRegistry_PR991.OpcodeSource;
import org.jfzr.expansion.l004.L004OpcodeRegistry_PR991.ProtocolEntry;
import org.jfzr.expansion.l004.L004OpcodeRegistry_PR991.ProtocolId;
import org.jfzr.expansion.l004.L004OpcodeRegistry_PR991.Resolution;
import org.jfzr.expansion.l004.L004RankRouter_PR991;
import org.jfzr.expansion.l004.L004RankRouter_PR991.DispatchOutcome;
import org.jfzr.expansion.l004.L004WireCodec_PR991;
import org.jfzr.expansion.l004.L004WireTypes.C2sRequest;
import org.jfzr.expansion.l004.L004WireTypes.DecodeError;
import org.jfzr.expansion.l004.L004WireTypes.DecodeResult;
import org.jfzr.expansion.l004.L004WireTypes.GuildBossGuildEntry;
import org.jfzr.expansion.l004.L004WireTypes.GuildBossMemberEntry;
import org.jfzr.expansion.l004.L004WireTypes.GuildBossRankListResp;
import org.jfzr.expansion.l004.L004WireTypes.GuildCompetitionEntry;
import org.jfzr.expansion.l004.L004WireTypes.GuildCompetitionRankListResp;
import org.jfzr.expansion.l004.L004WireTypes.ListWorldBossContributionReq;
import org.jfzr.expansion.l004.L004WireTypes.MentorRankEntry;
import org.jfzr.expansion.l004.L004WireTypes.MentorRankListResp;
import org.jfzr.expansion.l004.L004WireTypes.ReceiveKirenosRewardReq;
import org.jfzr.expansion.l004.L004WireTypes.ReceiveKirenosRewardResp;
import org.jfzr.expansion.l004.L004WireTypes.SyncKirenosKnightsInfoPush;
import org.jfzr.expansion.l004.L004WireTypes.WbGuildContributionEntry;
import org.jfzr.expansion.l004.L004WireTypes.WbIndivContributionEntry;
import org.jfzr.expansion.l004.L004WireTypes.WorldBossContributionResp;
import org.jfzr.expansion.l004.L004WireTypes.WorldBossResultResp;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.world.zenithboss.WorldBossService;

public final class L004ProtocolWireTest_PR991 {
  private static int assertions;

  private L004ProtocolWireTest_PR991() {}

  public static void main(String[] args) throws Exception {
    verifyStartupOpcodeHashesAndMetadata();
    verifyContributionSplitAndIsolation();
    verifyKirenosKnightsPush0x08EA();
    verifyAllSixWireRoundTrips();
    verifyMalformedPayloadTolerance();
    verifyEndToEndRouterWithSqlite();
    System.out.println("PASS: L004ProtocolWireTest_PR991 assertions=" + assertions);
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L004ProtocolWireTest_PR991 failed: " + message);
    }
  }

  private static void verifyStartupOpcodeHashesAndMetadata() {
    L004OpcodeRegistry_PR991.verifyOpcodeHashes();
    check(L004OpcodeRegistry_PR991.allProtocols().size() == 6, "registry has 6 protocols");

    check(OpcodeHash.of("Apple::Protocol::ToServer::RankSystem::ReceiveKirenosReward") == 0x2359,
        "0x2359 hash");
    check(OpcodeHash.of("Apple::Protocol::ToServer::RankSystem::GetWorldBossResult") == 0x1018,
        "0x1018 hash");
    check(OpcodeHash.of("Apple::Protocol::ToServer::RankSystem::RequestMentorRankList") == 0x1E48,
        "0x1E48 hash");
    check(OpcodeHash.of("Apple::Protocol::ToServer::RankSystem::ListWorldBossContribution") == 0x385F,
        "0x385F hash");
    check(OpcodeHash.of("Apple::Protocol::ToServer::RankSystem::RequestGuildBossRankList") == 0x6CDA,
        "0x6CDA hash");
    check(OpcodeHash.of("Apple::Protocol::ToServer::RankSystem::RequestGuildCompetitionRankList") == 0x73E9,
        "0x73E9 hash");
    check(OpcodeHash.of("Apple::Protocol::FromServer::ActorSystem::SyncKirenosKnightsInfo") == 0x08EA,
        "0x08EA hash");
    check(OpcodeHash.of("Apple::Protocol::FromServer::InventorySystem::OpenItemPackageResult") == 0xE727,
        "0xE727 OpenItemPackageResult collision hash");
    check(OpcodeHash.of("Apple::Protocol::FromServer::RankSystem::ListWorldBossContribution") == 0xE727,
        "0xE727 ListWorldBossContribution S2C hash");

    int[] all12C2s = {
      0x2359, 0x1018, 0x1E48, 0x385F, 0x6CDA, 0x73E9,
      0x9914, 0xB010, 0x7FA3, 0x8C25, 0xBFF5, 0x5D80
    };
    for (int op : all12C2s) {
      check(L004OpcodeRegistry_PR991.supportsC2s(op), "supports C2S 0x" + Integer.toHexString(op));
      check(L004RankRouter_PR991.supports(op), "router supports 0x" + Integer.toHexString(op));
    }
    check(!L004OpcodeRegistry_PR991.supportsC2s(0x0001), "unknown opcode not supported");
  }

  private static void verifyContributionSplitAndIsolation() {
    ProtocolEntry entry = L004OpcodeRegistry_PR991.protocol(ProtocolId.LIST_WORLD_BOSS_CONTRIBUTION);
    check(entry.hasS2cCollision(), "ListWorldBossContribution marks 0xE727 collision");
    check(
        L004OpcodeRegistry_PR991.COLLISION_PARTNER_OPEN_ITEM_PACKAGE_RESULT.equals(
            entry.s2cCollisionPartner()),
        "collision partner is OpenItemPackageResult");
    check(
        entry.s2cIsolationRule().contains("0x385F") && entry.s2cIsolationRule().contains("0xCF54"),
        "isolation rule documents 0x385F/0xCF54 split");

    Optional<Resolution> auth = L004OpcodeRegistry_PR991.resolveC2s(0x385F);
    Optional<Resolution> legacy = L004OpcodeRegistry_PR991.resolveC2s(0x8C25);
    check(auth.isPresent() && auth.get().source() == OpcodeSource.AUTHORITATIVE
        && auth.get().targetS2c() == 0xE727, "0x385F -> 0xE727");
    check(legacy.isPresent() && legacy.get().source() == OpcodeSource.LEGACY_ALIAS
        && legacy.get().targetS2c() == 0xCF54, "0x8C25 -> 0xCF54");

    WorldBossContributionResp sample = new WorldBossContributionResp(1, List.of(), List.of());
    Packet authPkt = L004WireCodec_PR991.encodeWorldBossContributionS2c(auth.get(), sample);
    Packet legacyPkt = L004WireCodec_PR991.encodeWorldBossContributionS2c(legacy.get(), sample);
    check(authPkt.opcode() == 0xE727 && legacyPkt.opcode() == 0xCF54, "split S2C opcodes");
    check(Arrays.equals(authPkt.body(), legacyPkt.body()), "split S2C identical wire body");
  }

  private static void verifyKirenosKnightsPush0x08EA() {
    long[] levels = {0L, 1L, 70L, 0x1234_5678L, 0xFFFF_FFFFL};
    for (long level : levels) {
      Packet push = L004KirenosKnightsPush_PR991.encode(level);
      check(push.opcode() == 0x08EA, "0x08EA opcode");
      check(push.bodyLength() == 4, "0x08EA body is 4 bytes");

      Packet catalogPkt =
          P12BinaryWireCodec.encodeS2c(0x08EA, Map.of("KirenosKnightsLevel", level));
      check(Arrays.equals(push.body(), catalogPkt.body()),
          "0x08EA byte-exact match with p12_s2c_catalog for level=" + level);

      DecodeResult<SyncKirenosKnightsInfoPush> decoded = L004KirenosKnightsPush_PR991.decode(push);
      check(decoded.ok() && decoded.value().kirenosKnightsLevel() == level,
          "0x08EA decode round-trip level=" + level);
    }

    byte[] explicit = L004KirenosKnightsPush_PR991.encode(0x0403_0201L).body();
    check(explicit[0] == 1 && explicit[1] == 2 && explicit[2] == 3 && explicit[3] == 4,
        "0x08EA little-endian byte order");

    List<Packet> sink = new ArrayList<>();
    check(!L004KirenosKnightsPush_PR991.emitIfClaimed(1, 50L, sink::add) && sink.isEmpty(),
        "failed reward does not emit 0x08EA");
    check(L004KirenosKnightsPush_PR991.emitIfClaimed(0, 50L, sink::add) && sink.size() == 1
        && sink.get(0).opcode() == 0x08EA, "successful reward emits 0x08EA");
  }

  private static void verifyAllSixWireRoundTrips() {
    // 1) ReceiveKirenosReward C2S (empty + seasonKey) & S2C
    Packet kEmpty = L004WireCodec_PR991.encodeReceiveKirenosRewardC2s(0x2359, null);
    DecodeResult<C2sRequest> kEmptyDec = L004WireCodec_PR991.decodeC2s(kEmpty);
    check(kEmptyDec.ok() && ((ReceiveKirenosRewardReq) kEmptyDec.value()).seasonKey() == null,
        "0x2359 empty C2S");
    Packet kSeason = L004WireCodec_PR991.encodeReceiveKirenosRewardC2s(0x9914, "S2026_W1");
    DecodeResult<C2sRequest> kSeasonDec = L004WireCodec_PR991.decodeC2s(kSeason);
    check(kSeasonDec.ok()
        && "S2026_W1".equals(((ReceiveKirenosRewardReq) kSeasonDec.value()).seasonKey()),
        "0x9914 seasonKey C2S");
    Packet kResp = L004WireCodec_PR991.encodeReceiveKirenosRewardS2c(new ReceiveKirenosRewardResp(0));
    DecodeResult<ReceiveKirenosRewardResp> kRespDec =
        L004WireCodec_PR991.decodeReceiveKirenosRewardS2c(kResp.body());
    check(kResp.opcode() == 0xBEA6 && kRespDec.ok() && kRespDec.value().result() == 0,
        "0xBEA6 round-trip");

    // 2) GetWorldBossResult C2S & S2C
    check(L004WireCodec_PR991.decodeC2s(L004WireCodec_PR991.encodeEmptyC2s(0x1018)).ok(), "0x1018 C2S");
    WorldBossResultResp wb = new WorldBossResultResp(
        7L, 70L, 15L, "SlayerB", 4, true, 639000000000000000L, 1L, 5L, 30000L, 2L, 2L, 35000L);
    Packet wbPkt = L004WireCodec_PR991.encodeWorldBossResultS2c(wb);
    DecodeResult<WorldBossResultResp> wbDec = L004WireCodec_PR991.decodeWorldBossResultS2c(wbPkt.body());
    check(wbPkt.opcode() == 0xA1D7 && wbDec.ok() && wb.equals(wbDec.value()),
        "0xA1D7 round-trip");
    Map<String, Object> wbCatalog = P12BinaryWireCodec.decodeReply(
        P12BinaryWireCodec.route(0xB010), wbPkt.body());
    check("SlayerB".equals(wbCatalog.get("PlayerName"))
        && Long.valueOf(30000L).equals(wbCatalog.get("Contribute"))
        && Long.valueOf(35000L).equals(wbCatalog.get("Contribute_16")),
        "0xA1D7 parity with P12BinaryWireCodec");

    // 3) RequestMentorRankList C2S & S2C
    check(L004WireCodec_PR991.decodeC2s(L004WireCodec_PR991.encodeEmptyC2s(0x1E48)).ok(), "0x1E48 C2S");
    MentorRankListResp mentor = new MentorRankListResp(
        0, List.of(new MentorRankEntry(1L, 301L, "MasterA", 250L, 2L, 1L)));
    Packet mPkt = L004WireCodec_PR991.encodeMentorRankListS2c(mentor);
    DecodeResult<MentorRankListResp> mDec = L004WireCodec_PR991.decodeMentorRankListS2c(mPkt.body());
    check(mPkt.opcode() == 0x2152 && mDec.ok() && mentor.equals(mDec.value()),
        "0x2152 round-trip");

    // 4) ListWorldBossContribution C2S & S2C
    Packet cReq = L004WireCodec_PR991.encodeListWorldBossContributionC2s(0x385F, 2);
    DecodeResult<C2sRequest> cReqDec = L004WireCodec_PR991.decodeC2s(cReq);
    check(cReqDec.ok() && ((ListWorldBossContributionReq) cReqDec.value()).type() == 2,
        "0x385F C2S type=2");
    WorldBossContributionResp contrib = new WorldBossContributionResp(
        0,
        List.of(new WbIndivContributionEntry(1L, 103L, "TopHero", 2L, 30000L, 20L)),
        List.of(new WbGuildContributionEntry(1L, 10L, "IronWing", 7L, 43000L, 3L)));
    Packet cPkt = L004WireCodec_PR991.encodeWorldBossContributionS2c(0xE727, contrib);
    DecodeResult<WorldBossContributionResp> cDec =
        L004WireCodec_PR991.decodeWorldBossContributionS2c(cPkt.body());
    check(cPkt.opcode() == 0xE727 && cDec.ok() && contrib.equals(cDec.value()),
        "0xE727 round-trip");

    // 5) RequestGuildBossRankList C2S & S2C
    check(L004WireCodec_PR991.decodeC2s(L004WireCodec_PR991.encodeEmptyC2s(0x6CDA)).ok(), "0x6CDA C2S");
    GuildBossRankListResp gb = new GuildBossRankListResp(
        0,
        List.of(new GuildBossGuildEntry(1L, 9L, "DawnBlade", "LeaderB", 99000L, 12L)),
        List.of(new GuildBossMemberEntry(1L, 103L, "TopHero", 45000L, 5L)));
    Packet gbPkt = L004WireCodec_PR991.encodeGuildBossRankListS2c(gb);
    DecodeResult<GuildBossRankListResp> gbDec =
        L004WireCodec_PR991.decodeGuildBossRankListS2c(gbPkt.body());
    check(gbPkt.opcode() == 0xD532 && gbDec.ok() && gb.equals(gbDec.value()),
        "0xD532 round-trip");

    // 6) RequestGuildCompetitionRankList C2S & S2C
    check(L004WireCodec_PR991.decodeC2s(L004WireCodec_PR991.encodeEmptyC2s(0x73E9)).ok(), "0x73E9 C2S");
    GuildCompetitionEntry myGuild = new GuildCompetitionEntry(1L, 7L, "IronWing", "LeaderA", 1500L, 300L);
    GuildCompetitionRankListResp gc = new GuildCompetitionRankListResp(0, List.of(myGuild), 1L, myGuild);
    Packet gcPkt = L004WireCodec_PR991.encodeGuildCompetitionRankListS2c(gc);
    DecodeResult<GuildCompetitionRankListResp> gcDec =
        L004WireCodec_PR991.decodeGuildCompetitionRankListS2c(gcPkt.body());
    check(gcPkt.opcode() == 0xEAA6 && gcDec.ok() && gc.equals(gcDec.value()),
        "0xEAA6 round-trip");
  }

  private static void verifyMalformedPayloadTolerance() {
    // C2S null, unsupported, truncated, trailing, unterminated wstring
    check(L004WireCodec_PR991.decodeC2s(null).error() == DecodeError.NULL_PAYLOAD, "null packet");
    check(L004WireCodec_PR991.decodeC2s(0x1234, new byte[0]).error() == DecodeError.UNSUPPORTED_OPCODE,
        "unsupported opcode");
    check(L004WireCodec_PR991.decodeC2s(0x385F, new byte[] {1, 2}).error() == DecodeError.TRUNCATED_PAYLOAD,
        "0x385F truncated 2B");
    check(L004WireCodec_PR991.decodeC2s(0x385F, new byte[] {1, 0, 0, 0, 9}).error()
        == DecodeError.TRAILING_BYTES, "0x385F trailing bytes");
    check(L004WireCodec_PR991.decodeC2s(0x1018, new byte[] {0}).error() == DecodeError.TRAILING_BYTES,
        "0x1018 unexpected body");
    check(L004WireCodec_PR991.decodeC2s(0x2359, new byte[] {5}).error() == DecodeError.TRUNCATED_PAYLOAD,
        "0x2359 truncated wstring len");
    byte[] badWstr = new PacketWriter().u16(2).u16('A').u16('B').toByteArray();
    check(L004WireCodec_PR991.decodeC2s(0x2359, badWstr).error() == DecodeError.INVALID_STRING,
        "0x2359 unterminated wstring");

    // 0x08EA malformed
    check(L004KirenosKnightsPush_PR991.decodeBody(new byte[] {1, 2, 3}).error()
        == DecodeError.TRUNCATED_PAYLOAD, "0x08EA truncated 3B");
    check(L004KirenosKnightsPush_PR991.decodeBody(new byte[] {1, 2, 3, 4, 5}).error()
        == DecodeError.TRAILING_BYTES, "0x08EA trailing byte");
    check(L004KirenosKnightsPush_PR991.decode(new Packet(0x08EB, new byte[4])).error()
        == DecodeError.UNSUPPORTED_OPCODE, "0x08EA wrong opcode");

    // S2C malformed payloads
    check(L004WireCodec_PR991.decodeReceiveKirenosRewardS2c(new byte[2]).error()
        == DecodeError.TRUNCATED_PAYLOAD, "0xBEA6 truncated");
    check(L004WireCodec_PR991.decodeWorldBossResultS2c(new byte[] {0, 0, 0, 0}).error()
        == DecodeError.INVALID_HEADER, "0xA1D7 bad struct header");
    check(L004WireCodec_PR991.decodeMentorRankListS2c(new byte[3]).error()
        == DecodeError.TRUNCATED_PAYLOAD, "0x2152 truncated");
    check(L004WireCodec_PR991.decodeWorldBossContributionS2c(new byte[2]).error()
        == DecodeError.TRUNCATED_PAYLOAD, "0xE727 truncated");
    check(L004WireCodec_PR991.decodeGuildBossRankListS2c(new byte[1]).error()
        == DecodeError.TRUNCATED_PAYLOAD, "0xD532 truncated");
    check(L004WireCodec_PR991.decodeGuildCompetitionRankListS2c(new byte[0]).error()
        == DecodeError.TRUNCATED_PAYLOAD, "0xEAA6 empty");
  }

  private static void verifyEndToEndRouterWithSqlite() throws Exception {
    Path dir = Files.createTempDirectory("l004-wire-test-");
    Path dbPath = dir.resolve("l004.db");
    try (Database db = new Database(dbPath.toString())) {
      verifyEmptyDbReadOnly(db);
      seedWorldAndRankData(db);
      verifySeededDualHashDispatch(db);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir.resolve("l004.db-wal"));
      Files.deleteIfExists(dir.resolve("l004.db-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static Session makeSession(int charId, String name) {
    Session s = new Session("l004-" + charId, null, null);
    s.characterId(charId);
    s.accountId(charId);
    s.playerSerial(charId * 10);
    s.account(name);
    return s;
  }

  private static boolean tableExists(Database db, String tableName) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) > 0;
      }
    }
  }

  private static void verifyEmptyDbReadOnly(Database db) throws Exception {
    Session actor = makeSession(101, "EmptyActor");
    int[] emptyOps = {0x2359, 0x1018, 0x1E48, 0x385F, 0x6CDA, 0x73E9};
    for (int op : emptyOps) {
      DispatchOutcome out =
          L004RankRouter_PR991.dispatchWithOutcome(db, actor, new Packet(op, new byte[0]), null, null);
      check(out.ok() && out.outboundPackets().size() == 1,
          "empty DB handled op=0x" + Integer.toHexString(op));
    }
    // Malformed packet via router returns DecodeError without throwing
    DispatchOutcome malformed = L004RankRouter_PR991.dispatchWithOutcome(
        db, actor, new Packet(0x385F, new byte[] {1, 2}), null, null);
    check(malformed.handled() && malformed.decodeError() == DecodeError.TRUNCATED_PAYLOAD
        && malformed.outboundPackets().size() == 1
        && malformed.outboundPackets().get(0).opcode() == 0xE727,
        "router returns error packet on truncated 0x385F");

    check(!tableExists(db, "wb_instances"), "empty DB did not create wb_instances");
    check(!tableExists(db, "rank_kirenos_reward_claim"), "empty DB did not create kirenos claim");
  }

  private static void seedWorldAndRankData(Database db) throws Exception {
    WorldBossService.ensureSchema(db);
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
            + "1,7,70,'WB_S1','NPC_1',100000,0,'KILLED'," + (now - 120) + "," + (now + 3600)
            + ",101,'SlayerA',10,4," + now + ")");
        st.execute("INSERT INTO wb_damage_log VALUES"
            + "(1,103,'TopHero',20,2,30000,5,1000),(1,101,'SlayerA',10,4,20000,4,1001)");
        st.execute("INSERT INTO p12_mentor_registration(character_id,actor_name,active,updated_at) "
            + "VALUES(301,'MasterA',1,100)");
        st.execute("INSERT INTO p12_mentor_binding(regist_id,mentor_id,apprentice_id,status,"
            + "milestone_points,graduation_claimed,updated_at) VALUES(1,301,401,'GRADUATED',250,1,100)");
        st.execute("CREATE TABLE IF NOT EXISTS rank_dps_record("
            + "character_id INTEGER, player_name TEXT, class_type INTEGER, level INTEGER,"
            + "stage_group_id TEXT, guild_name TEXT, dps INTEGER, clear_time_ms INTEGER,"
            + "is_overcome INTEGER, season_key TEXT, updated_at INTEGER)");
        st.execute("INSERT INTO rank_dps_record VALUES"
            + "(201,'KnightA',1,75,'GLOBAL','IronWing',90000,20000,1,'S2026_W1',2000),"
            + "(202,'KnightB',2,70,'GLOBAL','DawnBlade',80000,22000,1,'S2026_W1',2000)");
      }
    }
  }

  private static void verifySeededDualHashDispatch(Database db) {
    Session char103 = makeSession(103, "TopHero");
    // 1) ListWorldBossContribution: 0x385F -> 0xE727 vs 0x8C25 -> 0xCF54
    byte[] reqType0 = new PacketWriter().u32(0).toByteArray();
    DispatchOutcome cAuth = L004RankRouter_PR991.dispatchWithOutcome(
        db, char103, new Packet(0x385F, reqType0), null, null);
    DispatchOutcome cLeg = L004RankRouter_PR991.dispatchWithOutcome(
        db, char103, new Packet(0x8C25, reqType0), null, null);
    check(cAuth.ok() && cAuth.outboundPackets().get(0).opcode() == 0xE727, "0x385F replies 0xE727");
    check(cLeg.ok() && cLeg.outboundPackets().get(0).opcode() == 0xCF54, "0x8C25 replies 0xCF54");
    check(Arrays.equals(cAuth.outboundPackets().get(0).body(), cLeg.outboundPackets().get(0).body()),
        "0x385F and 0x8C25 emit byte-identical contribution body");
    DecodeResult<WorldBossContributionResp> cDec =
        L004WireCodec_PR991.decodeWorldBossContributionS2c(cAuth.outboundPackets().get(0).body());
    check(cDec.ok() && cDec.value().playerRanks().size() == 2
        && cDec.value().guildRanks().size() == 2, "decoded 2 players and 2 guilds");

    // 2) GetWorldBossResult: 0x1018 & 0xB010 -> 0xA1D7
    DispatchOutcome wbAuth = L004RankRouter_PR991.dispatchWithOutcome(
        db, char103, new Packet(0x1018, new byte[0]), null, null);
    DecodeResult<WorldBossResultResp> wbDec =
        L004WireCodec_PR991.decodeWorldBossResultS2c(wbAuth.outboundPackets().get(0).body());
    check(wbAuth.outboundPackets().get(0).opcode() == 0xA1D7 && wbDec.ok()
        && wbDec.value().indivRank() == 1L && wbDec.value().indivContribute() == 30000L,
        "0x1018 GetWorldBossResult decoded");

    // 3) RequestMentorRankList: 0x1E48 -> 0x2152
    Session char301 = makeSession(301, "MasterA");
    DispatchOutcome mAuth = L004RankRouter_PR991.dispatchWithOutcome(
        db, char301, new Packet(0x1E48, new byte[0]), null, null);
    DecodeResult<MentorRankListResp> mDec =
        L004WireCodec_PR991.decodeMentorRankListS2c(mAuth.outboundPackets().get(0).body());
    check(mAuth.outboundPackets().get(0).opcode() == 0x2152 && mDec.ok()
        && mDec.value().ranks().size() == 1 && mDec.value().ranks().get(0).mentorId() == 301L,
        "0x1E48 MentorRankList decoded");

    // 4) RequestGuildBossRankList: 0x6CDA -> 0xD532
    DispatchOutcome gbAuth = L004RankRouter_PR991.dispatchWithOutcome(
        db, char103, new Packet(0x6CDA, new byte[0]), null, null);
    DecodeResult<GuildBossRankListResp> gbDec =
        L004WireCodec_PR991.decodeGuildBossRankListS2c(gbAuth.outboundPackets().get(0).body());
    check(gbAuth.outboundPackets().get(0).opcode() == 0xD532 && gbDec.ok()
        && gbDec.value().result() == 0, "0x6CDA GuildBossRankList decoded");

    // 5) RequestGuildCompetitionRankList: 0x73E9 -> 0xEAA6
    DispatchOutcome gcAuth = L004RankRouter_PR991.dispatchWithOutcome(
        db, char103, new Packet(0x73E9, new byte[0]), null, null);
    DecodeResult<GuildCompetitionRankListResp> gcDec =
        L004WireCodec_PR991.decodeGuildCompetitionRankListS2c(gcAuth.outboundPackets().get(0).body());
    check(gcAuth.outboundPackets().get(0).opcode() == 0xEAA6 && gcDec.ok()
        && gcDec.value().result() == 0, "0x73E9 GuildCompetitionRankList decoded");

    // 6) ReceiveKirenosReward: 0x2359 succeeds -> 0xBEA6 + 0x08EA(level=75); replay -> 0xBEA6 only
    Session char201 = makeSession(201, "KnightA");
    DispatchOutcome kFirst = L004RankRouter_PR991.dispatchWithOutcome(
        db, char201, new Packet(0x2359, new byte[0]), null, null);
    check(kFirst.ok() && kFirst.outboundPackets().size() == 2,
        "0x2359 first claim emits 0xBEA6 + 0x08EA");
    DecodeResult<ReceiveKirenosRewardResp> kFirstResp =
        L004WireCodec_PR991.decodeReceiveKirenosRewardS2c(kFirst.outboundPackets().get(0).body());
    DecodeResult<SyncKirenosKnightsInfoPush> kPush =
        L004KirenosKnightsPush_PR991.decode(kFirst.outboundPackets().get(1));
    check(kFirstResp.ok() && kFirstResp.value().result() == 0, "0x2359 Result=0");
    check(kPush.ok() && kPush.value().kirenosKnightsLevel() == 75L, "0x08EA level=75");

    DispatchOutcome kReplay = L004RankRouter_PR991.dispatchWithOutcome(
        db, char201, new Packet(0x2359, new byte[0]), null, null);
    DecodeResult<ReceiveKirenosRewardResp> kReplayResp =
        L004WireCodec_PR991.decodeReceiveKirenosRewardS2c(kReplay.outboundPackets().get(0).body());
    check(kReplay.outboundPackets().size() == 1 && kReplayResp.ok()
        && kReplayResp.value().result() != 0, "0x2359 replay rejected without 0x08EA push");

    // Legacy alias 0x9914 for char 202 emits single 0xBEA6 packet (regression parity)
    Session char202 = makeSession(202, "KnightB");
    DispatchOutcome kLegacy = L004RankRouter_PR991.dispatchWithOutcome(
        db, char202, new Packet(0x9914, new byte[0]), null, null);
    DecodeResult<ReceiveKirenosRewardResp> kLegResp =
        L004WireCodec_PR991.decodeReceiveKirenosRewardS2c(kLegacy.outboundPackets().get(0).body());
    check(kLegacy.outboundPackets().size() == 1 && kLegResp.ok() && kLegResp.value().result() == 0,
        "0x9914 legacy alias keeps single 0xBEA6 reply");
  }
}
