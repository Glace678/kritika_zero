/* 【模块职责】端到端验证全部 7 条世界领主 P12 路由经 P12WaveRouter.tryHandle 的真实线协议与原子发奖。
 * 【上游入口与下游输出】构造隔离 SQLite 库、临时 WorldBossInfo_CN.xml、GameContext 与 EmbeddedChannel，逐条解包断言。
 * 【线程模型与不变量】单 JVM 临时目录运行并自动清理；空库零建表，0x7C2B 仅在真实发奖成功时返回 Result=0。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改世界领主路由、字段映射或发奖错误码后运行本回归。
 */

package org.jfzr.world.zenithboss;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.pvp.RankingPersistenceService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.SlotKey;

public final class WorldBossP12RouteRegression {
  private static final int RANKS_FIELD_TAG = 59689;
  private static final int PLAYER_RANK_FIELD_TAG = 36591;
  private static final int GUILD_RANK_FIELD_TAG = 41314;

  private record DecodedIndivRow(
      long rank, long charId, String name, long classType, long damage, long guildId) {}

  private record DecodedGuildRow(
      long rank, long guildId, String name, long level, long damage, long members) {}

  private record DecodedRankPage<T>(
      long result, long pageIndex, long pageCount, long totalCount, List<T> rows) {}

  private record DecodedContrib(
      long type, List<DecodedIndivRow> players, List<DecodedGuildRow> guilds) {}

  private WorldBossP12RouteRegression() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-p12-routes-");
    String prevDb = System.getProperty("jfzr.db.path");
    String prevResRoot = System.getProperty("jfzr.resource.root");
    String prevLegacyRoot = System.getProperty("jfzr.resourceRoot");
    try {
      Path resDir = tmpDir.resolve("res");
      writeCatalogXml(resDir);
      Path dbFile = tmpDir.resolve("wb_p12.db");
      System.setProperty("jfzr.db.path", dbFile.toString());
      System.setProperty("jfzr.resource.root", resDir.toString());
      System.setProperty("jfzr.resourceRoot", resDir.toString());
      ServerConfig config = ServerConfig.load();
      try (Database db = new Database(dbFile.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        db.applySchema();
        seedInventoryCatalog(db);
        var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
        ctor.setAccessible(true);
        try (GameContext context = ctor.newInstance(config, db)) {
          try {
            runAllScenarios(context, db);
          } finally {
            P12WaveRouter.shutdownBatchEngine(db);
          }
        }
      }
      System.out.println("PASS WorldBossP12RouteRegression: all 7 P12 routes verified end-to-end");
    } finally {
      restoreProperty("jfzr.db.path", prevDb);
      restoreProperty("jfzr.resource.root", prevResRoot);
      restoreProperty("jfzr.resourceRoot", prevLegacyRoot);
      deleteTree(tmpDir);
    }
  }

  private static void runAllScenarios(GameContext context, Database db) throws Exception {
    EmbeddedChannel chA = new EmbeddedChannel();
    EmbeddedChannel chB = new EmbeddedChannel();
    EmbeddedChannel chD = new EmbeddedChannel();
    try {
      Session sA = createPlayerSession(context, chA, "wb_a", "HeroA");
      Session sB = createPlayerSession(context, chB, "wb_b", "HeroB");
      Session sD = createPlayerSession(context, chD, "wb_d", "HeroD");

      verifyEmptyDbScenario(context, db, sA);
      Instant now = Instant.now();
      WorldBossService.BossInstance inst = WorldBossService.spawnInstance(
          db, 0, 1, "WB_S", "WB_N", 2000L, now.minusSeconds(60), now.plusSeconds(600), now);
      WorldBossService.recordDamage(db, inst.instanceId(), sA.characterId(), "HeroA", 10L, 1, 400L, now);
      WorldBossService.recordDamage(db, inst.instanceId(), sB.characterId(), "HeroB", 20L, 2, 600L, now);
      WorldBossService.recordDamage(db, inst.instanceId(), 9001L, "HeroC", 10L, 3, 500L, now);

      verifyActiveWindowScenario(context, sA, sB);

      var kill = WorldBossService.recordDamage(
          db, inst.instanceId(), sB.characterId(), "HeroB", 20L, 2, 500L, now.plusSeconds(5));
      check(kill.applied() && kill.killedNow(), "boss killed by HeroB");

      verifySettlementAndClaimScenario(context, db, inst.instanceId(), sA, sB, sD);
      verifyConvergedRoutesAndGuildTieBreakWithoutGameGuild();
      verifyDirectClaimSupersededAndMissingTier();
      verifyScaledDamageAndEnsureWindowAt();
    } finally {
      chA.finishAndReleaseAll();
      chB.finishAndReleaseAll();
      chD.finishAndReleaseAll();
    }
  }

  private static void verifyEmptyDbScenario(GameContext context, Database db, Session sA) throws Exception {
    List<Packet> refresh = sendAndDrain(context, sA, RaidInstanceService.OP_REFRESH_WORLD_BOSS, new byte[0]);
    check(refresh.size() == 2 && refresh.get(0).opcode() == 0xD479 && refresh.get(1).opcode() == 0x9ED3,
        "empty 0x1ABF must push 0xD479 and 0x9ED3");
    check(Arrays.equals(refresh.get(0).body(), Phase8EconomyCodec.worldBossInfoEmpty().body()),
        "empty 0x1ABF info body mismatch");
    check(Arrays.equals(refresh.get(1).body(), Phase8EconomyCodec.worldBossRewardEmpty().body()),
        "empty 0x1ABF reward body mismatch");

    DecodedRankPage<DecodedIndivRow> indiv = sendAndDecodeIndivPage(
        context, sA, RankingPersistenceService.OP_WB_INDIV_RANK, new byte[0]);
    check(indiv.totalCount() == 0L && indiv.rows().isEmpty(), "empty 0x0547 TotalCount=0");
    DecodedRankPage<DecodedGuildRow> guild = sendAndDecodeGuildPage(
        context, sA, RankingPersistenceService.OP_WB_GUILD_RANK, new byte[0]);
    check(guild.totalCount() == 0L && guild.rows().isEmpty(), "empty 0x0806 TotalCount=0");
    DecodedRankPage<DecodedIndivRow> myRank = sendAndDecodeIndivPage(
        context, sA, RankingPersistenceService.OP_WB_INDIV_MY, new byte[0]);
    check(myRank.totalCount() == 0L && myRank.rows().isEmpty(), "empty 0x1032 TotalCount=0");
    DecodedContrib contrib = sendAndDecodeContrib(
        context, sA, RankingPersistenceService.OP_WB_CONTRIB, new byte[0]);
    check(contrib.type() == 0L && contrib.players().isEmpty() && contrib.guilds().isEmpty(),
        "empty 0x8C25 Type=0");
    Map<String, Object> result = sendAndDecode(context, sA, RankingPersistenceService.OP_WB_RESULT, new byte[0]);
    check(Long.valueOf(0L).equals(result.get("Rank")) && Long.valueOf(0L).equals(result.get("Rank_14")),
        "empty 0xB010 ranks=0");
    Map<String, Object> claim = sendAndDecode(context, sA, RankingPersistenceService.OP_WB_DMG_REWARD, new byte[0]);
    check(!Long.valueOf(0L).equals(claim.get("Result")), "empty 0x7C2B must return non-zero Result");

    try (Connection conn = db.open()) {
      check(!WorldBossService.hasSchema(conn), "empty routes must not create wb_instances");
    }
    System.out.println("Case 1 (empty DB zero-table & non-zero 0x7C2B): PASS");
  }

  private static void verifyActiveWindowScenario(GameContext context, Session sA, Session sB) {
    List<Packet> refresh = sendAndDrain(context, sA, RaidInstanceService.OP_REFRESH_WORLD_BOSS, new byte[0]);
    check(refresh.size() == 2 && refresh.get(0).opcode() == 0xD479 && refresh.get(1).opcode() == 0x9ED3,
        "active 0x1ABF pushes 0xD479 and 0x9ED3");
    check(readLeLong(refresh.get(0).body(), 16) == 500L && readLeLong(refresh.get(0).body(), 24) == 400L,
        "active 0xD479 reports remainingHp=500 and playerDamage=400");
    check(refresh.get(1).body()[16] == 0 && refresh.get(1).body()[17] == 0,
        "active 0x9ED3 not receivable yet");

    DecodedRankPage<DecodedIndivRow> indiv = sendAndDecodeIndivPage(
        context, sA, RankingPersistenceService.OP_WB_INDIV_RANK, new byte[0]);
    check(indiv.result() == 0L && indiv.totalCount() == 3L && indiv.pageIndex() == 1L
        && indiv.rows().size() == 3,
        "active 0x0547 TotalCount=3 PageIndex=1 rows=3");
    check(indiv.rows().get(0).rank() == 1L && "HeroB".equals(indiv.rows().get(0).name())
        && indiv.rows().get(0).damage() == 600L, "active 0x0547 #1 HeroB 600");
    check(indiv.rows().get(1).rank() == 2L && "HeroC".equals(indiv.rows().get(1).name())
        && indiv.rows().get(1).damage() == 500L, "active 0x0547 #2 HeroC 500");
    check(indiv.rows().get(2).rank() == 3L && "HeroA".equals(indiv.rows().get(2).name())
        && indiv.rows().get(2).damage() == 400L, "active 0x0547 #3 HeroA 400");

    DecodedRankPage<DecodedGuildRow> guild = sendAndDecodeGuildPage(
        context, sA, RankingPersistenceService.OP_WB_GUILD_RANK, new byte[0]);
    check(guild.result() == 0L && guild.totalCount() == 2L && guild.pageCount() == 1L
        && guild.rows().size() == 2,
        "active 0x0806 TotalCount=2 PageCount=1 rows=2");
    check(guild.rows().get(0).rank() == 1L && guild.rows().get(0).guildId() == 10L
        && guild.rows().get(0).damage() == 900L && guild.rows().get(0).members() == 2L,
        "active 0x0806 #1 guild=10 dmg=900");
    check(guild.rows().get(1).rank() == 2L && guild.rows().get(1).guildId() == 20L
        && guild.rows().get(1).damage() == 600L && guild.rows().get(1).members() == 1L,
        "active 0x0806 #2 guild=20 dmg=600");

    DecodedRankPage<DecodedIndivRow> myRank = sendAndDecodeIndivPage(
        context, sA, RankingPersistenceService.OP_WB_INDIV_MY, new byte[0]);
    check(myRank.result() == 0L && myRank.totalCount() == 3L && myRank.pageIndex() == 1L
        && myRank.rows().size() == 3 && myRank.rows().get(2).charId() == sA.characterId(),
        "active 0x1032 TotalCount=3 PageIndex=1 contains HeroA at #3");

    DecodedContrib contrib = sendAndDecodeContrib(
        context, sA, RankingPersistenceService.OP_WB_CONTRIB,
        new PacketWriter().u32(2).toByteArray());
    check(contrib.type() == 2L && contrib.players().isEmpty() && contrib.guilds().size() == 2
        && contrib.guilds().get(0).guildId() == 10L && contrib.guilds().get(0).damage() == 900L,
        "active 0x8C25 Type=2 guild payload verified");

    Map<String, Object> resA = sendAndDecode(context, sA, RankingPersistenceService.OP_WB_RESULT, new byte[0]);
    check(Long.valueOf(0L).equals(resA.get("Index")) && Long.valueOf(25L).equals(resA.get("HpPercent")),
        "active 0xB010 Index=0 HpPercent=25");
    check(Boolean.FALSE.equals(resA.get("IsOvercome")), "active 0xB010 IsOvercome=false");
    check(Long.valueOf(3L).equals(resA.get("Rank"))
        && Long.valueOf(3L).equals(resA.get("TotalRank"))
        && Long.valueOf(400L).equals(resA.get("Contribute")),
        "active 0xB010 HeroA Individual rank=3/3 dmg=400");
    check(Long.valueOf(1L).equals(resA.get("Rank_14"))
        && Long.valueOf(2L).equals(resA.get("TotalRank_15"))
        && Long.valueOf(900L).equals(resA.get("Contribute_16")),
        "active 0xB010 HeroA Guild rank=1/2 dmg=900");

    Map<String, Object> resB = sendAndDecode(context, sB, RankingPersistenceService.OP_WB_RESULT, new byte[0]);
    check(Long.valueOf(1L).equals(resB.get("Rank")) && Long.valueOf(600L).equals(resB.get("Contribute")),
        "active 0xB010 HeroB Individual rank=1 dmg=600");
    check(Long.valueOf(2L).equals(resB.get("Rank_14")) && Long.valueOf(600L).equals(resB.get("Contribute_16")),
        "active 0xB010 HeroB Guild rank=2 dmg=600");

    Map<String, Object> earlyClaim = sendAndDecode(context, sA, RankingPersistenceService.OP_WB_DMG_REWARD, new byte[0]);
    check(Long.valueOf(3L).equals(earlyClaim.get("Result")) && Long.valueOf(2500L).equals(earlyClaim.get("Hp")),
        "active 0x7C2B rejected with Result=3 and basis-point Hp=2500");
    System.out.println("Case 2 (active window ranks, Individual vs Guild 0xB010, early 0x7C2B reject): PASS");
  }

  private static void verifySettlementAndClaimScenario(
      GameContext context, Database db, long instanceId, Session sA, Session sB, Session sD)
      throws Exception {
    Map<String, Object> settledB = sendAndDecode(context, sB, RankingPersistenceService.OP_WB_RESULT, new byte[0]);
    check(Boolean.TRUE.equals(settledB.get("IsOvercome")) && Long.valueOf(0L).equals(settledB.get("HpPercent")),
        "killed 0xB010 IsOvercome=true HpPercent=0");
    check("HeroB".equals(settledB.get("PlayerName")) && Long.valueOf(2L).equals(settledB.get("ClassType")),
        "killed 0xB010 finisher HeroB class=2");
    check(Long.valueOf(1L).equals(settledB.get("Rank")) && Long.valueOf(1100L).equals(settledB.get("Contribute")),
        "killed 0xB010 HeroB Individual rank=1 dmg=1100");
    check(Long.valueOf(1L).equals(settledB.get("Rank_14")) && Long.valueOf(1100L).equals(settledB.get("Contribute_16")),
        "killed 0xB010 HeroB Guild rank=1 dmg=1100");

    Map<String, Object> nonParticipant = sendAndDecode(context, sD, RankingPersistenceService.OP_WB_DMG_REWARD, new byte[0]);
    check(Long.valueOf(WorldBossQueries.ERR_NO_CONTRIBUTION).equals(nonParticipant.get("Result")),
        "non-participant 0x7C2B Result=4");

    fillInventorySlots(db, sA.characterId(), 4);
    Map<String, Object> fullClaim = sendAndDecode(context, sA, RankingPersistenceService.OP_WB_DMG_REWARD, new byte[0]);
    check(Long.valueOf(WorldBossQueries.ERR_INVENTORY_FULL).equals(fullClaim.get("Result")),
        "full-inventory 0x7C2B Result=6");
    check(claimCount(db, instanceId, sA.characterId()) == 0, "full-inventory rolled back wb_reward_claims");
    check(inventoryItemCount(db, sA.characterId(), "Item_WB_E2E") == 0, "full-inventory granted 0 items");

    freeInventorySlot(db, sA.characterId(), 3);
    Map<String, Object> okClaim = sendAndDecode(context, sA, RankingPersistenceService.OP_WB_DMG_REWARD, new byte[0]);
    check(Long.valueOf(WorldBossQueries.RESULT_OK).equals(okClaim.get("Result")), "valid 0x7C2B returns Result=0");
    check(claimCount(db, instanceId, sA.characterId()) == 1, "wb_reward_claims written once");
    check(inventoryItemCount(db, sA.characterId(), "Item_WB_E2E") == 1, "RewardInventory granted item");

    List<Packet> postRefresh = sendAndDrain(context, sA, RaidInstanceService.OP_REFRESH_WORLD_BOSS, new byte[0]);
    check(postRefresh.size() == 2 && postRefresh.get(1).opcode() == 0x9ED3, "post-claim 0x1ABF pushes 0x9ED3");
    check(postRefresh.get(1).body()[16] == 0 && postRefresh.get(1).body()[17] == 1,
        "post-claim 0x9ED3 IsReceivable=0 IsRankRewardReceived=1");

    Map<String, Object> dupClaim = sendAndDecode(context, sA, RankingPersistenceService.OP_WB_DMG_REWARD, new byte[0]);
    check(Long.valueOf(WorldBossQueries.ERR_ALREADY_CLAIMED).equals(dupClaim.get("Result")),
        "duplicate 0x7C2B returns Result=5");
    check(inventoryItemCount(db, sA.characterId(), "Item_WB_E2E") == 1, "duplicate 0x7C2B grants no extra item");

    // HeroB did not claim inst; spawn next window and verify 0x7C2B returns ERR_WINDOW_SUPERSEDED (7).
    Instant nextStart = Instant.now().minusSeconds(10);
    WorldBossService.spawnInstance(
        db, 0, 1, "WB_S", "WB_N", 2000L, nextStart, nextStart.plusSeconds(600), Instant.now());
    Map<String, Object> supersededClaim = sendAndDecode(
        context, sB, RankingPersistenceService.OP_WB_DMG_REWARD, new byte[0]);
    check(Long.valueOf(WorldBossQueries.ERR_WINDOW_SUPERSEDED).equals(supersededClaim.get("Result")),
        "superseded 0x7C2B returns Result=7");
    System.out.println("Case 3 (killed settlement, non-participant, full rollback, real claim, duplicate & superseded): PASS");
  }

  private static void verifyConvergedRoutesAndGuildTieBreakWithoutGameGuild() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-converged-tie-");
    try (Database db = new Database(
        tmpDir.resolve("minimal.db").toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Instant t0 = Instant.parse("2026-12-23T12:00:00Z");
      var inst = WorldBossService.spawnInstance(
          db, 0, 1, "WB_S", "WB_N", 5_000L, t0, t0.plusSeconds(600), t0);
      long id = inst.instanceId();
      // Guild 200: 300 + 300 = 600, MAX(updated_at) = t0+20s (MIN = t0+10s).
      WorldBossService.recordDamage(db, id, 201L, "G200_A", 200L, 1, 300L, t0.plusSeconds(10));
      WorldBossService.recordDamage(db, id, 202L, "G200_B", 200L, 2, 300L, t0.plusSeconds(20));
      // Guild 100: 600, MAX(updated_at) = t0+15s -> earlier MAX(updated_at) beats Guild 200!
      WorldBossService.recordDamage(db, id, 101L, "G100_A", 100L, 3, 600L, t0.plusSeconds(15));

      try (Connection conn = db.open()) {
        var list = WorldBossService.guildLeaderboard(conn, id, 10);
        var page = WorldBossService.guildLeaderboardPage(conn, id, 1, 10);
        var rank100 = WorldBossService.guildRankFor(conn, id, 100L);
        var rank200 = WorldBossService.guildRankFor(conn, id, 200L);
        check(list.size() == 2 && list.get(0).guildId() == 100L && list.get(1).guildId() == 200L,
            "guildLeaderboard tie-break uses MAX(updated_at) ASC");
        check(page.items().get(0).guildId() == 100L && page.items().get(1).guildId() == 200L,
            "guildLeaderboardPage matches guildLeaderboard");
        check(rank100 != null && rank100.rank() == 1 && rank200 != null && rank200.rank() == 2,
            "guildRankFor matches MAX(updated_at) ASC");
        check(WorldBossRewards.guildContributionRank(conn, id, 100L) == 1
            && WorldBossRewards.guildContributionRank(conn, id, 200L) == 2,
            "WorldBossRewards.guildContributionRank matches MAX(updated_at) ASC");
      }

      // Exercise converged WorldBossQueries.handleRankSystemPacket for all 6 opcodes without game_guild.
      Instant qTime = t0.plusSeconds(30);
      byte[] indivWire = encodeConverged(dao, 101, WorldBossQueries.OP_WB_INDIV_RANK,
          new PacketWriter().u32(1).toByteArray(), null, qTime);
      var indivPage = decodeIndivPage(indivWire);
      check(indivPage.totalCount() == 3L && indivPage.rows().size() == 3
          && indivPage.rows().get(0).charId() == 101L && indivPage.rows().get(0).damage() == 600L,
          "converged 0x0547 non-empty wire verified");

      byte[] guildWire = encodeConverged(dao, 101, WorldBossQueries.OP_WB_GUILD_RANK,
          new PacketWriter().u32(1).toByteArray(), null, qTime);
      var guildPage = decodeGuildPage(guildWire);
      check(guildPage.totalCount() == 2L && guildPage.rows().size() == 2
          && guildPage.rows().get(0).guildId() == 100L && guildPage.rows().get(0).rank() == 1L
          && guildPage.rows().get(1).guildId() == 200L && guildPage.rows().get(1).rank() == 2L,
          "converged 0x0806 tie-break without game_guild verified");

      byte[] myWire = encodeConverged(dao, 202, WorldBossQueries.OP_WB_INDIV_MY,
          new byte[0], null, qTime);
      var myPage = decodeIndivPage(myWire);
      check(myPage.pageIndex() == 1L && myPage.rows().size() == 3,
          "converged 0x1032 non-empty wire verified");

      byte[] contribWire = encodeConverged(dao, 101, WorldBossQueries.OP_WB_CONTRIB,
          new PacketWriter().u32(0).toByteArray(), null, qTime);
      var contrib = decodeContrib(contribWire);
      check(contrib.players().size() == 3 && contrib.guilds().size() == 2
          && contrib.guilds().get(0).guildId() == 100L && contrib.guilds().get(1).guildId() == 200L,
          "converged 0x8C25 tie-break without game_guild verified");

      byte[] resWire = encodeConverged(dao, 101, WorldBossQueries.OP_WB_RESULT,
          new byte[0], null, qTime);
      var resDec = P12BinaryWireCodec.decodeReply(
          P12BinaryWireCodec.route(WorldBossQueries.OP_WB_RESULT), resWire);
      check(Long.valueOf(1L).equals(resDec.get("Rank_14"))
          && Long.valueOf(600L).equals(resDec.get("Contribute_16")),
          "converged 0xB010 Guild 100 rank=1 without game_guild");

      byte[] claimWire = encodeConverged(dao, 101, WorldBossQueries.OP_WB_DMG_REWARD,
          new byte[0], null, qTime);
      var claimDec = P12BinaryWireCodec.decodeReply(
          P12BinaryWireCodec.route(WorldBossQueries.OP_WB_DMG_REWARD), claimWire);
      check(Long.valueOf(WorldBossQueries.ERR_CATALOG_UNAVAILABLE).equals(claimDec.get("Result")),
          "converged 0x7C2B null catalog -> Result=8");
      System.out.println("Case 4 (converged 6 opcodes & guild tie-break without game_guild): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyDirectClaimSupersededAndMissingTier() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-direct-claim-codes-");
    try (Database db = new Database(
        tmpDir.resolve("direct_claim.db").toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      WorldBossCatalog level1Catalog = buildDirectClaimCatalog();
      Instant t0 = Instant.parse("2026-12-24T12:00:00Z");

      var boss1 = WorldBossService.spawnInstance(
          db, 0, 1, "WB_S", "WB_N", 2000L, t0, t0.plusSeconds(300), t0);
      var kill1 = WorldBossService.recordDamage(
          db, boss1.instanceId(), 301L, "Hero301", 30L, 1, 2000L, t0.plusSeconds(10));
      check(kill1.applied() && kill1.killedNow(), "direct claim boss1 killed");

      var boss2 = WorldBossService.spawnInstance(
          db, 0, 1, "WB_S", "WB_N", 2000L, t0.plusSeconds(60), t0.plusSeconds(660), t0.plusSeconds(60));
      Map<String, Object> supersededDec = decodeDirectClaim(
          dao, 301, level1Catalog, t0.plusSeconds(120));
      check(Long.valueOf(WorldBossQueries.ERR_WINDOW_SUPERSEDED).equals(supersededDec.get("Result")),
          "direct 0x7C2B active boss2 with unclaimed boss1 -> Result=7, got " + supersededDec);
      check(claimCount(db, boss1.instanceId(), 301L) == 0 && claimCount(db, boss2.instanceId(), 301L) == 0,
          "direct 0x7C2B superseded must not write wb_reward_claims");

      WorldBossService.recordDamage(
          db, boss2.instanceId(), 301L, "Hero301", 30L, 1, 100L, t0.plusSeconds(125));
      Map<String, Object> activeParticipantDec = decodeDirectClaim(
          dao, 301, level1Catalog, t0.plusSeconds(130));
      check(Long.valueOf(WorldBossQueries.ERR_NOT_FINISHED).equals(activeParticipantDec.get("Result")),
          "direct 0x7C2B active boss2 with latest damage -> Result=3, got " + activeParticipantDec);
      check(claimCount(db, boss2.instanceId(), 301L) == 0,
          "direct 0x7C2B not_finished must not write wb_reward_claims");

      var kill2 = WorldBossService.recordDamage(
          db, boss2.instanceId(), 301L, "Hero301", 30L, 1, 1900L, t0.plusSeconds(135));
      check(kill2.applied() && kill2.killedNow(), "direct claim boss2 killed");
      var boss3 = WorldBossService.spawnInstance(
          db, 0, 2, "WB_S", "WB_N", 2000L, t0.plusSeconds(140), t0.plusSeconds(740), t0.plusSeconds(140));
      var kill3 = WorldBossService.recordDamage(
          db, boss3.instanceId(), 301L, "Hero301", 30L, 1, 2000L, t0.plusSeconds(145));
      check(kill3.applied() && kill3.killedNow(), "direct claim boss3 (level 2) killed");
      Map<String, Object> missingTierDec = decodeDirectClaim(
          dao, 301, level1Catalog, t0.plusSeconds(150));
      check(Long.valueOf(WorldBossQueries.ERR_CATALOG_UNAVAILABLE).equals(missingTierDec.get("Result")),
          "direct 0x7C2B missing bossLevel tier -> Result=8, got " + missingTierDec);
      check(claimCount(db, boss3.instanceId(), 301L) == 0,
          "direct 0x7C2B catalog_unavailable must not write wb_reward_claims");
      System.out.println("Case 4b (direct 0x7C2B active superseded, participant not_finished & missing tier): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static Map<String, Object> decodeDirectClaim(
      P12WaveStateDao dao, int characterId, WorldBossCatalog catalog, Instant now) {
    byte[] wire = encodeConverged(
        dao, characterId, WorldBossQueries.OP_WB_DMG_REWARD, new byte[0], catalog, now);
    return P12BinaryWireCodec.decodeReply(
        P12BinaryWireCodec.route(WorldBossQueries.OP_WB_DMG_REWARD), wire);
  }

  private static WorldBossCatalog buildDirectClaimCatalog() throws Exception {
    String xml = """
        <allm><WorldBossInfo>
          <Enable value='true'/>
          <Schedules>
            <item><key value='Monday'/><value/></item><item><key value='Tuesday'/><value/></item>
            <item><key value='Wednesday'/><value/></item><item><key value='Thursday'/><value/></item>
            <item><key value='Friday'/><value/></item><item><key value='Sunday'/><value/></item>
            <item><key value='Saturday'/><value><item><StartHourMinute value='(21,45)'/>
              <PlayTime value='300'/><NeedMembers value='1'/></item></value></item>
          </Schedules>
          <BossList><item><key value='0'/><value>
            <Name value='s'/><Cautions value='s'/><StageId value='WB_S'/><NpcId value='WB_N'/>
            <BackImagePath value=''/><BossImagePath value=''/>
          </value></item></BossList>
          <HpPerLevel><item><key value='1'/><value value='2000'/></item></HpPerLevel>
          <DamageDivideFactor value='200'/><ElementalBonusRate value='1'/><PhysicalBonusRate value='1'/>
          <UpdateInterval value='1'/>
          <RewardPerLevel><item>
            <Range value='(1,1)'/><FinishRewardId value='R_Main'/>
            <DamageRewards><item><key value='0'/><value value='R_Main'/></item></DamageRewards>
            <GuildRankRewards><item><key value='1'/><value value='R_Main'/></item></GuildRankRewards>
            <PlayerRankRewards><item><ConditionRange value='(1,10)'/><RewardId value='R_Main'/></item></PlayerRankRewards>
            <PlayerRankPercentRewards><item><ConditionRange value='(0,100)'/><RewardId value='R_Main'/></item></PlayerRankPercentRewards>
          </item></RewardPerLevel>
          <RewardItems>
            <item><key value='R_Main'/><value><key value='Item_WB_E2E'/><value value='1'/></value></item>
          </RewardItems>
        </WorldBossInfo></allm>
        """;
    return WorldBossXml.read(xml.getBytes(StandardCharsets.UTF_8));
  }

  private static void verifyScaledDamageAndEnsureWindowAt() throws Exception {
    String xml = """
        <allm><WorldBossInfo>
          <Enable value='true'/>
          <Schedules>
            <item><key value='Monday'/><value/></item><item><key value='Tuesday'/><value/></item>
            <item><key value='Wednesday'/><value/></item><item><key value='Thursday'/><value/></item>
            <item><key value='Friday'/><value/></item><item><key value='Sunday'/><value/></item>
            <item><key value='Saturday'/><value><item><StartHourMinute value='(21,45)'/>
              <PlayTime value='300'/><NeedMembers value='1'/></item></value></item>
          </Schedules>
          <BossList><item><key value='0'/><value>
            <Name value='s'/><Cautions value='s'/><StageId value='WB_S'/><NpcId value='WB_N'/>
            <BackImagePath value=''/><BossImagePath value=''/>
          </value></item></BossList>
          <HpPerLevel><item><key value='1'/><value value='2000'/></item></HpPerLevel>
          <DamageDivideFactor value='200'/><ElementalBonusRate value='1.5'/><PhysicalBonusRate value='0.5'/>
          <UpdateInterval value='1'/>
          <RewardPerLevel><item>
            <Range value='(1,1)'/><FinishRewardId value='R_Main'/>
            <DamageRewards><item><key value='0'/><value value='R_Main'/></item></DamageRewards>
            <GuildRankRewards><item><key value='1'/><value value='R_Main'/></item></GuildRankRewards>
            <PlayerRankRewards><item><ConditionRange value='(1,10)'/><RewardId value='R_Main'/></item></PlayerRankRewards>
            <PlayerRankPercentRewards><item><ConditionRange value='(0,100)'/><RewardId value='R_Main'/></item></PlayerRankPercentRewards>
          </item></RewardPerLevel>
          <RewardItems>
            <item><key value='R_Main'/><value><key value='Item_WB_E2E'/><value value='1'/></value></item>
          </RewardItems>
        </WorldBossInfo></allm>
        """;
    WorldBossCatalog catalog = WorldBossXml.read(xml.getBytes(StandardCharsets.UTF_8));
    check(WorldBossService.computeScaledDamage(catalog, 2000L, true) == 15L,
        "elemental scaled damage 2000 * 1.5 / 200 == 15");
    check(WorldBossService.computeScaledDamage(catalog, 2000L, false) == 5L,
        "physical scaled damage 2000 * 0.5 / 200 == 5");
    check(WorldBossService.computeScaledDamage(catalog, 0L, true) == 0L
        && WorldBossService.computeScaledDamage(catalog, -500L, false) == 0L,
        "zero and negative rawDamage return 0");
    check(WorldBossService.computeScaledDamage(catalog, Long.MAX_VALUE, true) > 0L,
        "large rawDamage safely bounded");

    Path tmpDir = Files.createTempDirectory("wb-scaled-window-");
    try (Database db = new Database(
        tmpDir.resolve("scaled.db").toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0));
        Connection conn = db.open()) {
      // Saturday 2026-12-26 21:46:00+08:00 == 2026-12-26T13:46:00Z (inside 21:45..21:50+08).
      Instant outside = Instant.parse("2026-12-26T13:40:00Z");
      Instant inside = Instant.parse("2026-12-26T13:46:00Z");
      check(WorldBossService.ensureWindowAt(conn, catalog, outside).isEmpty(),
          "ensureWindowAt outside schedule returns empty");
      check(!WorldBossService.hasSchema(conn), "outside ensureWindowAt creates no tables");

      var created = WorldBossService.ensureWindowAt(conn, catalog, inside).orElseThrow();
      var idempotent = WorldBossService.ensureWindowAt(conn, catalog, inside.plusSeconds(10)).orElseThrow();
      check(created.instanceId() == idempotent.instanceId(), "ensureWindowAt is idempotent");

      var rejectedZero = WorldBossService.recordScaledDamage(
          conn, catalog, created.instanceId(), "501", "77", 0L, true, inside);
      var rejectedNeg = WorldBossService.recordScaledDamage(
          conn, catalog, created.instanceId(), "501", "77", -100L, false, inside);
      check(!rejectedZero.applied() && !rejectedNeg.applied(), "zero/negative scaled damage rejected");

      var applied = WorldBossService.recordScaledDamage(
          conn, catalog, created.instanceId(), "501", "77", 2000L, true, inside);
      check(applied.applied() && applied.appliedDamage() == 15L && applied.remainingHp() == 1985L,
          "recordScaledDamage applies scaled damage 15");
      System.out.println("Case 5 (computeScaledDamage, recordScaledDamage & ensureWindowAt): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static byte[] encodeConverged(
      P12WaveStateDao dao, int characterId, int opcode, byte[] reqBody,
      WorldBossCatalog catalog, Instant now) {
    Map<String, Object> ov = new java.util.LinkedHashMap<>();
    WorldBossQueries.handleRankSystemPacket(
        dao, characterId, null, new Packet(opcode, reqBody), ov, catalog, now);
    var schema = P12BinaryWireCodec.route(opcode);
    check(schema != null && schema.emitsReply(), "schema exists for 0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.encodeReply(schema, ov).body();
  }

  private static Session createPlayerSession(
      GameContext context, EmbeddedChannel channel, String login, String charName) throws Exception {
    Session session = new Session("p12-" + login, channel, Stage.GAME);
    long acctId = context.accounts().findOrCreate(login, "").id();
    session.account(login);
    session.accountId(acctId);
    context.sessions().claimAccountOwnership(session);
    var role = context.characters().create(acctId, 0, charName, 1);
    session.selectCharacter(role);
    session.playerSerial(Math.toIntExact(role.id()));
    return session;
  }

  private static List<Packet> sendAndDrain(
      GameContext context, Session session, int opcode, byte[] body) {
    boolean handled = P12WaveRouter.tryHandle(context, session, new Packet(opcode, body));
    check(handled, "P12WaveRouter.tryHandle must handle 0x" + Integer.toHexString(opcode));
    List<Packet> out = new ArrayList<>();
    EmbeddedChannel channel = (EmbeddedChannel) session.channel();
    for (ByteBuf buf = channel.readOutbound(); buf != null; buf = channel.readOutbound()) {
      try {
        int len = buf.readUnsignedShortLE();
        buf.readUnsignedShortLE();
        int op = buf.readUnsignedShortLE();
        byte[] payload = new byte[len - FrameCodec.HEADER_LEN];
        buf.readBytes(payload);
        out.add(new Packet(op, payload));
      } finally {
        buf.release();
      }
    }
    return out;
  }

  private static Map<String, Object> sendAndDecode(
      GameContext context, Session session, int opcode, byte[] body) {
    Packet reply = sendSingleReply(context, session, opcode, body);
    var schema = P12BinaryWireCodec.route(opcode);
    return P12BinaryWireCodec.decodeReply(schema, reply.body());
  }

  private static Packet sendSingleReply(
      GameContext context, Session session, int opcode, byte[] body) {
    List<Packet> replies = sendAndDrain(context, session, opcode, body);
    check(replies.size() == 1, "expected 1 S2C reply for 0x" + Integer.toHexString(opcode)
        + ", got " + replies.size());
    var schema = P12BinaryWireCodec.route(opcode);
    check(replies.get(0).opcode() == schema.s2cOpcode(),
        "S2C opcode mismatch for 0x" + Integer.toHexString(opcode));
    return replies.get(0);
  }

  private static DecodedRankPage<DecodedIndivRow> sendAndDecodeIndivPage(
      GameContext context, Session session, int opcode, byte[] body) {
    return decodeIndivPage(sendSingleReply(context, session, opcode, body).body());
  }

  private static DecodedRankPage<DecodedGuildRow> sendAndDecodeGuildPage(
      GameContext context, Session session, int opcode, byte[] body) {
    return decodeGuildPage(sendSingleReply(context, session, opcode, body).body());
  }

  private static DecodedContrib sendAndDecodeContrib(
      GameContext context, Session session, int opcode, byte[] body) {
    return decodeContrib(sendSingleReply(context, session, opcode, body).body());
  }

  private static DecodedRankPage<DecodedIndivRow> decodeIndivPage(byte[] wire) {
    PacketReader reader = new PacketReader(wire);
    long result = reader.u32();
    long pageIndex = reader.u32();
    long pageCount = reader.u32();
    long totalCount = reader.u32();
    List<DecodedIndivRow> rows = readIndivArray(reader, RANKS_FIELD_TAG);
    check(reader.remaining() == 0, "indiv page trailing bytes: " + reader.remaining());
    return new DecodedRankPage<>(result, pageIndex, pageCount, totalCount, rows);
  }

  private static DecodedRankPage<DecodedGuildRow> decodeGuildPage(byte[] wire) {
    PacketReader reader = new PacketReader(wire);
    long result = reader.u32();
    long pageIndex = reader.u32();
    long pageCount = reader.u32();
    long totalCount = reader.u32();
    List<DecodedGuildRow> rows = readGuildArray(reader, RANKS_FIELD_TAG);
    check(reader.remaining() == 0, "guild page trailing bytes: " + reader.remaining());
    return new DecodedRankPage<>(result, pageIndex, pageCount, totalCount, rows);
  }

  private static DecodedContrib decodeContrib(byte[] wire) {
    PacketReader reader = new PacketReader(wire);
    long type = reader.u32();
    List<DecodedIndivRow> players = readIndivArray(reader, PLAYER_RANK_FIELD_TAG);
    List<DecodedGuildRow> guilds = readGuildArray(reader, GUILD_RANK_FIELD_TAG);
    check(reader.remaining() == 0, "contrib trailing bytes: " + reader.remaining());
    return new DecodedContrib(type, players, guilds);
  }

  private static List<DecodedIndivRow> readIndivArray(PacketReader reader, int expectedTag) {
    check(reader.u16() == expectedTag, "indiv array field tag mismatch");
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "indiv array type tag mismatch");
    int count = (int) reader.u32();
    List<DecodedIndivRow> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      reader.u16();
      check(reader.u16() == WorldBossRankRoutes.INDIV_RANK_ELEM_TYPE16, "indiv elem type16");
      long rank = reader.u32();
      long charId = reader.u64();
      String name = readWstr(reader);
      long classType = reader.u32();
      long damage = reader.u64();
      long guildId = reader.u64();
      out.add(new DecodedIndivRow(rank, charId, name, classType, damage, guildId));
    }
    return out;
  }

  private static List<DecodedGuildRow> readGuildArray(PacketReader reader, int expectedTag) {
    check(reader.u16() == expectedTag, "guild array field tag mismatch");
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "guild array type tag mismatch");
    int count = (int) reader.u32();
    List<DecodedGuildRow> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      reader.u16();
      check(reader.u16() == WorldBossRankRoutes.GUILD_RANK_ELEM_TYPE16, "guild elem type16");
      long rank = reader.u32();
      long guildId = reader.u64();
      String name = readWstr(reader);
      long level = reader.u32();
      long damage = reader.u64();
      long members = reader.u32();
      out.add(new DecodedGuildRow(rank, guildId, name, level, damage, members));
    }
    return out;
  }

  private static String readWstr(PacketReader reader) {
    int units = reader.u16();
    byte[] raw = reader.bytes(units * 2);
    return new String(raw, 0, Math.max(0, raw.length - 2), StandardCharsets.UTF_16LE);
  }

  private static void seedInventoryCatalog(Database db) throws SQLException {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
          + " item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
          + " item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT DEFAULT 'LOW',"
          + " durability REAL NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1,"
          + " equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0,"
          + " option_choice TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("DELETE FROM InventoryExtendLevelInfo");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 4, 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("DELETE FROM inventory_tab_map");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
          + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)");
      st.execute("INSERT OR REPLACE INTO ItemInfo VALUES(7101, 'Item_WB_E2E', 'CONSUME_TAB', 99, 0, 'HIGH', 0)");
      st.execute("CREATE TABLE IF NOT EXISTS game_guild("
          + "id INTEGER PRIMARY KEY, guild_id TEXT NOT NULL DEFAULT '', level INTEGER NOT NULL DEFAULT 0)");
    }
  }

  private static void fillInventorySlots(Database db, long charId, int count) throws SQLException {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.executeUpdate("DELETE FROM character_inventory WHERE character_id=" + charId + " AND tab=1");
      for (int slot = 0; slot < count; slot++) {
        st.execute("INSERT INTO character_inventory("
            + "character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
            + "grade,durability,stack_count,equipped,tab) VALUES(" + charId + ","
            + SlotKey.of(slot) + "," + slot + "," + (500 + slot) + ",0,'Filler_" + slot
            + "',9000,'LOW',0,1,0,1)");
      }
    }
  }

  private static void freeInventorySlot(Database db, long charId, int slot) throws SQLException {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.executeUpdate("DELETE FROM character_inventory WHERE character_id=" + charId
          + " AND tab=1 AND slot_index=" + slot);
    }
  }

  private static int claimCount(Database db, long instanceId, long charId) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("SELECT count(*) FROM wb_reward_claims WHERE instance_id=? AND character_id=?")) {
      ps.setLong(1, instanceId);
      ps.setLong(2, charId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int inventoryItemCount(Database db, long charId, String itemId) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("SELECT count(*) FROM character_inventory WHERE character_id=? AND item_id=?")) {
      ps.setLong(1, charId);
      ps.setString(2, itemId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void writeCatalogXml(Path resDir) throws Exception {
    Path xmlPath = resDir.resolve("Common/Database/WorldBossInfo_CN.xml");
    Files.createDirectories(xmlPath.getParent());
    String xml = """
        <allm><WorldBossInfo>
          <Enable value='true'/>
          <Schedules>
            <item><key value='Monday'/><value/></item><item><key value='Tuesday'/><value/></item>
            <item><key value='Wednesday'/><value/></item><item><key value='Thursday'/><value/></item>
            <item><key value='Friday'/><value/></item><item><key value='Sunday'/><value/></item>
            <item><key value='Saturday'/><value><item><StartHourMinute value='(21,45)'/>
              <PlayTime value='300'/><NeedMembers value='1'/></item></value></item>
          </Schedules>
          <BossList><item><key value='0'/><value>
            <Name value='s'/><Cautions value='s'/><StageId value='WB_S'/><NpcId value='WB_N'/>
            <BackImagePath value=''/><BossImagePath value=''/>
          </value></item></BossList>
          <HpPerLevel><item><key value='1'/><value value='2000'/></item></HpPerLevel>
          <DamageDivideFactor value='200'/><ElementalBonusRate value='1'/><PhysicalBonusRate value='1'/>
          <UpdateInterval value='1'/>
          <RewardPerLevel><item>
            <Range value='(1,1)'/><FinishRewardId value='R_Main'/>
            <DamageRewards><item><key value='0'/><value value='R_Main'/></item></DamageRewards>
            <GuildRankRewards><item><key value='1'/><value value='R_Main'/></item></GuildRankRewards>
            <PlayerRankRewards><item><ConditionRange value='(1,10)'/><RewardId value='R_Main'/></item></PlayerRankRewards>
            <PlayerRankPercentRewards><item><ConditionRange value='(0,100)'/><RewardId value='R_Main'/></item></PlayerRankPercentRewards>
          </item></RewardPerLevel>
          <RewardItems>
            <item><key value='R_Main'/><value><key value='Item_WB_E2E'/><value value='1'/></value></item>
          </RewardItems>
        </WorldBossInfo></allm>
        """;
    Files.writeString(xmlPath, xml, StandardCharsets.UTF_8);
  }

  private static long readLeLong(byte[] buf, int off) {
    return ByteBuffer.wrap(buf, off, 8).order(ByteOrder.LITTLE_ENDIAN).getLong();
  }

  private static void restoreProperty(String key, String prev) {
    if (prev == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prev);
    }
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    }
  }
}
