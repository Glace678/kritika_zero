// 【模块职责】验证 L005 远征查询 0x7C2A/0xD84B 逐字节编解码、解散公会排除与 0xAA6D 结算推送契约。
// 【上游入口与下游输出】在隔离临时 SQLite 上驱动 L005ExpeditionRouter、L005ExpeditionQueryHandler 与 L005ExpeditionClearPush。
// 【线程模型与不变量】单线程临时库，严禁污染 p12_guild_competition；使用真实 CRC16 三字节包尾校验。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L005 编解码或准入规则后重新编译并执行本测试。
package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l005.L005ExpeditionClearPush;
import org.jfzr.expansion.l005.L005ExpeditionQueryHandler;
import org.jfzr.expansion.l005.L005ExpeditionRouter;
import org.jfzr.expansion.l005.L005ExpeditionWireCodec;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.GuildExpeditionService;

public final class L005ExpeditionQueryAndPushTest {
  private static final int STAGE_ALPHA = 9501;
  private static final int STAGE_BETA = 9502;
  private static final int STAGE_UNSETTLED = 9509;
  private static final int[] CRC_TABLE = buildCrcTable();

  private L005ExpeditionQueryAndPushTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l005-expedition-test-");
    Path dbPath = dir.resolve("l005.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      createGuildTables(db);
      verifyEmptyDatabaseQueries(db);
      verifyInvalidInputsRejected(db);
      verifyClearPointPacketRoundtrip();
      verifySoloAndMultiGuildScenario(db);
      verifyCrossWeekIsolationAndMinimalGuildTable(dir);
      System.out.println("PASS: L005ExpeditionQueryAndPushTest");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
  }

  private static void verifyEmptyDatabaseQueries(Database db) {
    Packet clearScope0 = withTrailer(L005ExpeditionQueryHandler.OP_CLEAR_INFO_REQ, new byte[] {0});
    Packet clearScope1 = withTrailer(L005ExpeditionQueryHandler.OP_CLEAR_INFO_REQ, new byte[] {1});
    Packet topReq = withTrailer(L005ExpeditionQueryHandler.OP_TOP_RANK_LIST_REQ, new byte[0]);

    Packet res0 = L005ExpeditionQueryHandler.handle(db, 1L, clearScope0);
    require(res0.opcode() == L005ExpeditionQueryHandler.OP_CLEAR_INFO_RES, "empty 0x7C2A -> 0xC2CC");
    var decoded0 = L005ExpeditionQueryHandler.decodeClearInfo(res0.body());
    require(decoded0.result() == 0L && decoded0.clearStageIds().isEmpty()
        && decoded0.clearPlayers().isEmpty() && decoded0.updateTimeMicros() == 0L
        && !decoded0.guildClearInfo(), "empty scope=0 snapshot");
    var native0 = NativeStructuredCodec.decode(0xC2CC, res0.body());
    require(Long.valueOf(0L).equals(native0.values().get("IsGuildClearInfo")), "native decode scope=0");

    Packet res1 = L005ExpeditionQueryHandler.handle(db, 1L, clearScope1);
    var decoded1 = L005ExpeditionQueryHandler.decodeClearInfo(res1.body());
    require(decoded1.guildClearInfo() && decoded1.clearStageIds().isEmpty(), "empty scope=1 snapshot");
    var native1 = NativeStructuredCodec.decode(0xC2CC, res1.body());
    require(Long.valueOf(1L).equals(native1.values().get("IsGuildClearInfo")), "native decode scope=1");

    Packet topRes = L005ExpeditionQueryHandler.handle(db, 1L, topReq);
    require(topRes.opcode() == L005ExpeditionQueryHandler.OP_TOP_RANK_LIST_RES, "empty 0xD84B -> 0xC6F4");
    var decodedTop = L005ExpeditionQueryHandler.decodeTopRankList(topRes.body());
    require(decodedTop.result() == 0L && decodedTop.topRankList().isEmpty()
        && decodedTop.lastUpdatedTimeMicros() == 0L, "empty top rank list");
    var nativeTop = NativeStructuredCodec.decode(0xC6F4, topRes.body());
    require(Long.valueOf(0L).equals(nativeTop.values().get("LastUpdatedTime")), "native decode 0xC6F4");
  }

  private static void verifyInvalidInputsRejected(Database db) {
    Packet scope2 = withTrailer(L005ExpeditionQueryHandler.OP_CLEAR_INFO_REQ, new byte[] {2});
    requireThrows(() -> L005ExpeditionQueryHandler.handle(db, 1L, scope2), "guildScope=2 rejected");

    Packet badTrailer7c2a = new Packet(L005ExpeditionQueryHandler.OP_CLEAR_INFO_REQ, new byte[] {1, 0, 0, 0});
    requireThrows(() -> L005ExpeditionQueryHandler.handle(db, 1L, badTrailer7c2a), "0x7C2A bad trailer");

    Packet badTrailerD84b = new Packet(L005ExpeditionQueryHandler.OP_TOP_RANK_LIST_REQ, new byte[] {0, 0, 0});
    requireThrows(() -> L005ExpeditionQueryHandler.handle(db, 1L, badTrailerD84b), "0xD84B bad trailer");

    Packet unrelated = new Packet(0x1234, new byte[0]);
    List<Packet> emitted = new ArrayList<>();
    require(!L005ExpeditionRouter.tryHandle(db, 1L, unrelated, emitted::add), "unrelated opcode ignored");
    require(emitted.isEmpty(), "unrelated opcode emits nothing");
  }

  private static void verifyClearPointPacketRoundtrip() {
    Packet okPkt = L005ExpeditionClearPush.encodeClearPointResult(0, 3450L);
    require(okPkt.opcode() == L005ExpeditionClearPush.OP_CLEAR_POINT_PUSH, "0xAA6D opcode");
    require(okPkt.body().length == 8, "0xAA6D exact 8-byte payload");
    var decoded = L005ExpeditionClearPush.decodeClearPointResult(okPkt.body());
    require(decoded.result() == 0 && decoded.clearTimePoint() == 3450L, "0xAA6D local decode");

    Map<String, Object> catalogDecoded = P12BinaryWireCodec.decodeS2c(0xAA6D, okPkt.body());
    require(Long.valueOf(0L).equals(catalogDecoded.get("Result")), "p12 catalog Result=0");
    require(Long.valueOf(3450L).equals(catalogDecoded.get("ClearTimePoint")), "p12 catalog ClearTimePoint");

    Packet errPkt = L005ExpeditionClearPush.encodeClearPointResult(
        GuildExpeditionService.RESULT_GUILD_LEVEL_TOO_LOW, 0L);
    var decodedErr = L005ExpeditionClearPush.decodeClearPointResult(errPkt.body());
    require(decodedErr.result() == GuildExpeditionService.RESULT_GUILD_LEVEL_TOO_LOW
        && decodedErr.clearTimePoint() == 0L, "0xAA6D error decode");
  }

  private static void verifySoloAndMultiGuildScenario(Database db) throws Exception {
    var accounts = new AccountDao(db);
    var characters = new CharacterDao(db);
    var acc = accounts.findOrCreate("l005_acc", "");
    var soloMaster = characters.create(acc.id(), 0, "SoloLv2Master", 11);
    var soloMate = characters.create(acc.id(), 1, "SoloLv2Mate", 11);
    var lowMaster = characters.create(acc.id(), 2, "LowLv1Master", 11);
    var noviceMaster = characters.create(acc.id(), 3, "NoviceMaster", 11);
    var guildBMaster = characters.create(acc.id(), 4, "ApexGuildMaster", 11);
    var disbandedMaster = characters.create(acc.id(), 5, "GhostMaster", 11);

    long soloGuildId = insertGuild(db, "DawnSoloGuild", soloMaster.id(), 2, 0);
    long lowGuildId = insertGuild(db, "LevelOneHall", lowMaster.id(), 1, 0);
    long noviceGuildId = insertGuild(db, "NoviceCamp", noviceMaster.id(), 5, 1);
    long guildBId = insertGuild(db, "ApexVanguard", guildBMaster.id(), 4, 0);
    long disbandedGuildId = insertGuild(db, "DisbandedLegend", disbandedMaster.id(), 6, 0);

    insertMember(db, soloMaster.id(), soloGuildId, "MASTER");
    insertMember(db, soloMate.id(), soloGuildId, "NORMAL");
    insertMember(db, lowMaster.id(), lowGuildId, "MASTER");
    insertMember(db, noviceMaster.id(), noviceGuildId, "MASTER");
    insertMember(db, guildBMaster.id(), guildBId, "MASTER");
    insertMember(db, disbandedMaster.id(), disbandedGuildId, "MASTER");

    verifySoloPushBridge(db, soloMaster, lowMaster, noviceMaster);
    seedMultiMemberAndOtherGuilds(db, soloMaster, soloMate, guildBMaster, disbandedMaster, disbandedGuildId);
    verifyPopulatedClearInfoAndTopRank(db, soloMaster, soloMate, soloGuildId, guildBId, disbandedGuildId);

    long compRows = queryLong(db, "SELECT COUNT(*) FROM p12_guild_competition");
    require(compRows == 0L, "read-only queries must never touch p12_guild_competition");
  }

  private static void verifySoloPushBridge(
      Database db,
      CharacterDao.Character soloMaster,
      CharacterDao.Character lowMaster,
      CharacterDao.Character noviceMaster) {
    List<Packet> pushes = new ArrayList<>();
    var lowOut = L005ExpeditionClearPush.settleSoloOrSmallGuildAndPush(
        db, lowMaster.id(), lowMaster.name(), STAGE_ALPHA, 1000L, 1000L, 100L, pushes::add);
    require(lowOut.resultCode() == GuildExpeditionService.RESULT_GUILD_LEVEL_TOO_LOW, "lv1 rejected");

    var novOut = L005ExpeditionClearPush.settleSoloOrSmallGuildAndPush(
        db, noviceMaster.id(), noviceMaster.name(), STAGE_ALPHA, 1000L, 1000L, 100L, pushes::add);
    require(novOut.resultCode() == GuildExpeditionService.RESULT_NOVICE_GUILD_FORBIDDEN, "novice rejected");

    pushes.clear();
    var okOut = L005ExpeditionClearPush.settleSoloOrSmallGuildAndPush(
        db, soloMaster.id(), soloMaster.name(), STAGE_ALPHA, 1000L, 1000L, 100L, pushes::add);
    require(okOut.ok() && okOut.clearTimePoint() > 0L && pushes.size() == 1, "lv2 solo push ok");
    var decodedPush = L005ExpeditionClearPush.decodeClearPointResult(pushes.get(0).body());
    require(decodedPush.result() == 0 && decodedPush.clearTimePoint() == okOut.clearTimePoint(),
        "0xAA6D push payload matches outcome");

    var dupOut = L005ExpeditionClearPush.settleSoloOrSmallGuildAndPush(
        db, soloMaster.id(), soloMaster.name(), STAGE_ALPHA, 1000L, 1000L, 100L, pushes::add);
    require(!dupOut.ok() && dupOut.clearTimePoint() == 0L, "weekly claim lock enforces idempotency");
  }

  private static void seedMultiMemberAndOtherGuilds(
      Database db,
      CharacterDao.Character soloMaster,
      CharacterDao.Character soloMate,
      CharacterDao.Character guildBMaster,
      CharacterDao.Character disbandedMaster,
      long disbandedGuildId) throws Exception {
    P12WaveStateDao p12Dao = new P12WaveStateDao(db);

    // DawnSoloGuild: second settled stage with both master and mate participating
    var runBeta = GuildExpeditionService.enterExpeditionStage(
        p12Dao, Math.toIntExact(soloMaster.id()), STAGE_BETA, 1000L);
    require(runBeta.ok(), "start STAGE_BETA");
    require(GuildExpeditionService.reportExpeditionDamage(
        p12Dao, runBeta.runId(), Math.toIntExact(soloMaster.id()), soloMaster.name(), 600L).ok(), "hit1");
    require(GuildExpeditionService.reportExpeditionDamage(
        p12Dao, runBeta.runId(), Math.toIntExact(soloMate.id()), soloMate.name(), 400L).ok(), "hit2");
    require(GuildExpeditionService.settleExpeditionByOfficer(
        p12Dao, runBeta.runId(), 80L, Math.toIntExact(soloMaster.id())).ok(), "settle STAGE_BETA");

    // DawnSoloGuild: unsettled active run must NOT appear in 0x7C2A or 0xD84B
    var unsettled = GuildExpeditionService.enterExpeditionStage(
        p12Dao, Math.toIntExact(soloMaster.id()), STAGE_UNSETTLED, 5000L);
    require(unsettled.ok(), "start unsettled stage");
    require(GuildExpeditionService.reportExpeditionDamage(
        p12Dao, unsettled.runId(), Math.toIntExact(soloMaster.id()), soloMaster.name(), 2000L).ok(),
        "partial damage");

    // ApexVanguard: higher points (5000 dmg -> 50 clear_points) -> should rank #1
    var apexOut = L005ExpeditionClearPush.settleSoloOrSmallGuildAndPush(
        db, guildBMaster.id(), guildBMaster.name(), STAGE_ALPHA, 5000L, 5000L, 200L, pkt -> {});
    require(apexOut.ok(), "ApexVanguard settled");

    // DisbandedLegend: highest points (9000 dmg -> 90 clear_points), then disbanded
    var ghostOut = L005ExpeditionClearPush.settleSoloOrSmallGuildAndPush(
        db, disbandedMaster.id(), disbandedMaster.name(), STAGE_ALPHA, 9000L, 9000L, 300L, pkt -> {});
    require(ghostOut.ok(), "DisbandedLegend settled");
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("DELETE FROM game_guild WHERE id = ?")) {
      ps.setLong(1, disbandedGuildId);
      require(ps.executeUpdate() == 1, "disband guild deleted");
    }
  }

  private static void verifyPopulatedClearInfoAndTopRank(
      Database db,
      CharacterDao.Character soloMaster,
      CharacterDao.Character soloMate,
      long soloGuildId,
      long guildBId,
      long disbandedGuildId) {
    // 0x7C2A guildScope=0 for soloMate -> only STAGE_BETA (not STAGE_ALPHA, not STAGE_UNSETTLED)
    // Default safe mode: ClearPlayers is empty on wire (passes NativeStructuredCodec), verified top-level fields intact
    List<Packet> mateReplies = new ArrayList<>();
    Packet reqScope0 = withTrailer(L005ExpeditionQueryHandler.OP_CLEAR_INFO_REQ, new byte[] {0});
    require(L005ExpeditionRouter.tryHandle(db, soloMate.id(), reqScope0, mateReplies::add), "route 0x7C2A");
    require(mateReplies.size() == 1 && mateReplies.get(0).opcode() == 0xC2CC, "0xC2CC reply");
    var mateWireSafe = L005ExpeditionQueryHandler.decodeClearInfo(mateReplies.get(0).body());
    require(!mateWireSafe.guildClearInfo(), "scope=0 flag");
    require(mateWireSafe.clearStageIds().equals(List.of(L005ExpeditionQueryHandler.formatStageId(STAGE_BETA))),
        "personal scope only lists stages cleared by soloMate with explicit prefix");
    require(mateWireSafe.clearPlayers().isEmpty(),
        "default safe wire mode must emit empty ClearPlayers to avoid client crash on 017cb2d0");
    require(mateWireSafe.updateTimeMicros() > 0L, "personal updateTime > 0");
    var nativeMateSafe = NativeStructuredCodec.decode(0xC2CC, mateReplies.get(0).body());
    require(Long.valueOf(0L).equals(nativeMateSafe.values().get("IsGuildClearInfo")),
        "default safe 0xC2CC must pass NativeStructuredCodec.decode");

    // Snapshot & explicit experimental mode roundtrip for personal clear info
    var mateSnapshot = L005ExpeditionQueryHandler.queryClearInfo(db, soloMate.id(), false);
    require(mateSnapshot.clearPlayers().size() == 1
        && mateSnapshot.clearPlayers().get(0).characterId() == soloMate.id(), "personal snapshot clearPlayers");
    Packet mateExpPkt = L005ExpeditionWireCodec.encodeClearInfo(mateSnapshot, true);
    var mateExpDecoded = L005ExpeditionQueryHandler.decodeClearInfo(mateExpPkt.body());
    require(mateExpDecoded.clearPlayers().size() == 1
        && mateExpDecoded.clearPlayers().get(0).characterId() == soloMate.id(),
        "experimental 0xC2CC roundtrip preserves clearPlayers");

    // 0x7C2A guildScope=1 for soloMate -> both STAGE_ALPHA and STAGE_BETA, both master and mate
    List<Packet> guildReplies = new ArrayList<>();
    Packet reqScope1 = withTrailer(L005ExpeditionQueryHandler.OP_CLEAR_INFO_REQ, new byte[] {1});
    require(L005ExpeditionRouter.tryHandle(db, soloMate.id(), reqScope1, guildReplies::add), "route guild 0x7C2A");
    var guildWireSafe = L005ExpeditionQueryHandler.decodeClearInfo(guildReplies.get(0).body());
    require(guildWireSafe.guildClearInfo(), "scope=1 flag");
    require(guildWireSafe.clearStageIds().equals(List.of(
        L005ExpeditionQueryHandler.formatStageId(STAGE_ALPHA),
        L005ExpeditionQueryHandler.formatStageId(STAGE_BETA))),
        "guild scope lists both settled stages and excludes unsettled");
    require(guildWireSafe.clearPlayers().isEmpty(), "default safe guild 0xC2CC emits empty ClearPlayers");
    require(guildWireSafe.updateTimeMicros() > 0L, "guild updateTime > 0");
    var guildSnapshot = L005ExpeditionQueryHandler.queryClearInfo(db, soloMate.id(), true);
    require(guildSnapshot.clearPlayers().size() == 2, "guild snapshot lists both contributors");
    require(guildSnapshot.clearPlayers().get(0).characterId() == soloMaster.id(), "master top contributor");

    // Known stage hash maps to known stage string ID
    require("GuildExpedition_Stage01".equals(L005ExpeditionQueryHandler.formatStageId(9401)),
        "known stage hash 9401 maps to GuildExpedition_Stage01");
    require("stage_hash:9501".equals(L005ExpeditionQueryHandler.formatStageId(9501)),
        "unknown stage hash uses explicit stage_hash: prefix");

    // 0xD84B -> default safe wire mode emits empty TopRankList with real LastUpdatedTime
    List<Packet> rankReplies = new ArrayList<>();
    Packet reqTop = withTrailer(L005ExpeditionQueryHandler.OP_TOP_RANK_LIST_REQ, new byte[0]);
    require(L005ExpeditionRouter.tryHandle(db, soloMaster.id(), reqTop, rankReplies::add), "route 0xD84B");
    require(rankReplies.size() == 1 && rankReplies.get(0).opcode() == 0xC6F4, "0xC6F4 reply");
    var topWireSafe = L005ExpeditionQueryHandler.decodeTopRankList(rankReplies.get(0).body());
    require(topWireSafe.result() == 0L && topWireSafe.lastUpdatedTimeMicros() > 0L, "0xC6F4 header/timestamp");
    require(topWireSafe.topRankList().isEmpty(),
        "default safe wire mode must emit empty TopRankList to avoid client crash on 01824600");
    var nativeTopSafe = NativeStructuredCodec.decode(0xC6F4, rankReplies.get(0).body());
    require(Long.valueOf(topWireSafe.lastUpdatedTimeMicros()).equals(nativeTopSafe.values().get("LastUpdatedTime")),
        "default safe 0xC6F4 must pass NativeStructuredCodec.decode");

    // Snapshot & explicit experimental mode roundtrip for top rank list
    var topSnapshot = L005ExpeditionQueryHandler.queryTopRankList(db);
    Packet topExpPkt = L005ExpeditionWireCodec.encodeTopRankList(topSnapshot, true);
    var topBoard = L005ExpeditionQueryHandler.decodeTopRankList(topExpPkt.body());
    require(topBoard.result() == 0L && topBoard.lastUpdatedTimeMicros() > 0L, "exp 0xC6F4 header/timestamp");
    require(topBoard.topRankList().size() == 2, "disbanded guild excluded, 2 active guilds ranked");
    var first = topBoard.topRankList().get(0);
    var second = topBoard.topRankList().get(1);
    require(first.rankNumber() == 1L && first.oidGuild() == guildBId
        && "ApexVanguard".equals(first.guildId()) && first.clearPoint() == 50L, "rank #1 ApexVanguard");
    require(second.rankNumber() == 2L && second.oidGuild() == soloGuildId
        && "DawnSoloGuild".equals(second.guildId()) && second.joinMemberCount() == 2L
        && second.clearPoint() == 20L, "rank #2 DawnSoloGuild");
    require(topBoard.topRankList().stream().noneMatch(r -> r.oidGuild() == disbandedGuildId),
        "disbanded guild absent");
  }

  private static void verifyCrossWeekIsolationAndMinimalGuildTable(Path dir) throws Exception {
    Path minimalDbPath = dir.resolve("l005_minimal.db");
    try (Database minDb = new Database(minimalDbPath.toString())) {
      try (Connection conn = minDb.open(); Statement st = conn.createStatement()) {
        // Minimal game_guild WITHOUT level column
        st.execute("CREATE TABLE game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT, "
            + "guild_id TEXT NOT NULL UNIQUE, master_character_id INTEGER, novice INTEGER NOT NULL DEFAULT 0)");
        st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT NOT NULL, delete_at TEXT)");
        st.execute("CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL)");
        GuildExpeditionService.ensureSchema(conn);

        st.execute("INSERT INTO game_character(id, name, delete_at) VALUES(10, 'ActiveHero', NULL)");
        st.execute("INSERT INTO game_character(id, name, delete_at) VALUES(11, 'DeletedHero', '2026-12-01T00:00:00Z')");
        st.execute("INSERT INTO game_guild(id, guild_id, master_character_id, novice) VALUES(1, 'CurrentWeekGuild', 10, 0)");
        st.execute("INSERT INTO game_guild(id, guild_id, master_character_id, novice) VALUES(2, 'OldWeekOnlyGuild', 10, 0)");
        st.execute("INSERT INTO guild_member(character_id, guild_id) VALUES(10, 1)");
        st.execute("INSERT INTO guild_member(character_id, guild_id) VALUES(11, 1)");

        // Current week run (2026-W52) with known stage 9401
        st.execute("INSERT INTO guild_expedition_run("
            + "run_id,guild_id,guild_name,stage_hash,week_key,boss_max_hp,boss_remaining_hp,"
            + "state,clear_time_sec,diamond_pool,settled,started_at,completed_at) "
            + "VALUES(1,1,'CurrentWeekGuild',9401,'2026-W52',2000,0,'CLEARED',30,0,1,1700000000000,1700000030000)");
        st.execute("INSERT INTO guild_expedition_contrib("
            + "run_id,character_id,player_name,damage_dealt,clear_points,diamonds_awarded,updated_at) "
            + "VALUES(1,10,'ActiveHero',2000,20,0,1700000030000)");
        st.execute("INSERT INTO guild_expedition_contrib("
            + "run_id,character_id,player_name,damage_dealt,clear_points,diamonds_awarded,updated_at) "
            + "VALUES(1,11,'DeletedHero',5000,50,0,1700000030000)");

        // Historical week run (2026-W51) with huge points -> must NOT appear in 2026-W52
        st.execute("INSERT INTO guild_expedition_run("
            + "run_id,guild_id,guild_name,stage_hash,week_key,boss_max_hp,boss_remaining_hp,"
            + "state,clear_time_sec,diamond_pool,settled,started_at,completed_at) "
            + "VALUES(2,2,'OldWeekOnlyGuild',9402,'2026-W51',90000,0,'CLEARED',10,0,1,1699000000000,1699000010000)");
        st.execute("INSERT INTO guild_expedition_contrib("
            + "run_id,character_id,player_name,damage_dealt,clear_points,diamonds_awarded,updated_at) "
            + "VALUES(2,10,'ActiveHero',90000,900,0,1699000010000)");
      }

      // Minimal table without game_guild.level must NOT throw SQLException, and isolates historical week
      var topCurrent = L005ExpeditionQueryHandler.queryTopRankList(minDb, "2026-W52");
      require(topCurrent.topRankList().size() == 1
          && topCurrent.topRankList().get(0).oidGuild() == 1L
          && topCurrent.topRankList().get(0).guildLevel() == 0L,
          "current week top rank must exclude 2026-W51 and handle missing game_guild.level");

      var topPrev = L005ExpeditionQueryHandler.queryTopRankList(minDb, "2026-W51");
      require(topPrev.topRankList().size() == 1
          && topPrev.topRankList().get(0).oidGuild() == 2L,
          "previous week query returns only 2026-W51 guild");

      // Guild clear info filters out soft-deleted character 11 and maps known stage 9401
      var guildClear = L005ExpeditionQueryHandler.queryClearInfo(minDb, 10L, true, "2026-W52");
      require(guildClear.clearStageIds().equals(List.of("GuildExpedition_Stage01")),
          "known stage 9401 mapped to GuildExpedition_Stage01");
      require(guildClear.clearPlayers().size() == 1
          && guildClear.clearPlayers().get(0).characterId() == 10L,
          "soft-deleted character excluded from guild clearPlayers");

      // Soft-deleted character 11 gets empty clear info for both scopes
      var deletedGuildClear = L005ExpeditionQueryHandler.queryClearInfo(minDb, 11L, true, "2026-W52");
      var deletedPersonalClear = L005ExpeditionQueryHandler.queryClearInfo(minDb, 11L, false, "2026-W52");
      require(deletedGuildClear.clearStageIds().isEmpty() && deletedPersonalClear.clearStageIds().isEmpty(),
          "soft-deleted character receives empty clear info");
    } finally {
      Files.deleteIfExists(minimalDbPath);
    }
  }

  private static Packet withTrailer(int opcode, byte[] payload) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    body[payload.length] = 1;
    int crc = computeNativeChecksum(opcode, body);
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static int computeNativeChecksum(int opcode, byte[] body) {
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int value = stepCrc(stepCrc(stepCrc(stepCrc(stepCrc(stepCrc(0, total), total >>> 8),
        stream), stream >>> 8), opcode), opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      value = stepCrc(value, body[i]);
    }
    return value;
  }

  private static int stepCrc(int value, int input) {
    return ((value << 8) & 0xFFFF) ^ CRC_TABLE[(value >>> 8) ^ (input & 0xFF)];
  }

  private static int[] buildCrcTable() {
    int[] table = new int[256];
    for (int i = 0; i < table.length; i++) {
      int value = i << 8;
      for (int bit = 0; bit < 8; bit++) {
        value = ((value << 1) ^ ((value & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      table[i] = value;
    }
    return table;
  }

  private static void createGuildTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_guild("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, guild_id TEXT NOT NULL UNIQUE, "
          + "promotion TEXT NOT NULL DEFAULT '', master_character_id INTEGER, "
          + "level INTEGER NOT NULL DEFAULT 1, capacity INTEGER NOT NULL DEFAULT 50, "
          + "novice INTEGER NOT NULL DEFAULT 0, hidden INTEGER NOT NULL DEFAULT 0, "
          + "notice_title TEXT NOT NULL DEFAULT '', notice_content TEXT NOT NULL DEFAULT '', "
          + "notice_writer TEXT NOT NULL DEFAULT '', notice_time INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_member("
          + "character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, "
          + "grade TEXT NOT NULL, memo TEXT NOT NULL DEFAULT '', title TEXT NOT NULL DEFAULT '', "
          + "contribution INTEGER NOT NULL DEFAULT 0, coin INTEGER NOT NULL DEFAULT 0, "
          + "joined_at INTEGER NOT NULL DEFAULT 1)");
    }
  }

  private static long insertGuild(
      Database db, String name, long masterCharId, int level, int novice) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO game_guild(guild_id, master_character_id, level, capacity, novice) VALUES(?,?,?,50,?)",
            Statement.RETURN_GENERATED_KEYS)) {
      ps.setString(1, name);
      ps.setLong(2, masterCharId);
      ps.setInt(3, level);
      ps.setInt(4, novice);
      ps.executeUpdate();
      try (ResultSet rs = ps.getGeneratedKeys()) {
        require(rs.next(), "guild generated key");
        return rs.getLong(1);
      }
    }
  }

  private static void insertMember(Database db, long charId, long guildId, String grade)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO guild_member(character_id, guild_id, grade, joined_at) VALUES(?,?,?,1)")) {
      ps.setLong(1, charId);
      ps.setLong(2, guildId);
      ps.setString(3, grade);
      ps.executeUpdate();
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void requireThrows(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for: " + label);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }
}
