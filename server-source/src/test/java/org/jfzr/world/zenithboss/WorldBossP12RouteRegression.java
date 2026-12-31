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
      verifyScaledDamageAndEnsureWindowAt();
      verifyLargeGuildPoolBoundedQueries();
      verifyGuildTieBreakAndPostBattleGuildMemberMutation();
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

  private static void verifyLargeGuildPoolBoundedQueries() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-large-guild-pool-");
    try (Database db = new Database(
        tmpDir.resolve("large_guilds.db").toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      WorldBossService.ensureSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Instant t0 = Instant.parse("2026-12-27T12:00:00Z");
      int totalGuilds = 550;
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        st.execute("CREATE TABLE game_guild("
            + "id INTEGER PRIMARY KEY, guild_id TEXT NOT NULL DEFAULT '', level INTEGER NOT NULL DEFAULT 0)");
        st.execute("INSERT INTO wb_instances(instance_id,boss_index,boss_level,stage_id,npc_id,"
            + "max_hp,current_hp,status,window_start,window_end,finish_character_id,"
            + "finish_player_name,finish_guild_id,finish_class_type,killed_at) VALUES("
            + "1,0,1,'WB_S','WB_N',999999999,500000000,'ACTIVE'," + t0.getEpochSecond() + ","
            + t0.plusSeconds(600).getEpochSecond() + ",0,'',0,0,0)");
        conn.setAutoCommit(false);
        try (var psGuild = conn.prepareStatement("INSERT INTO game_guild(id,guild_id,level) VALUES(?,?,?)");
            var psLog = conn.prepareStatement(
                "INSERT INTO wb_damage_log(instance_id,character_id,player_name,guild_id,"
                    + "class_type,total_damage,hit_count,updated_at) VALUES(1,?,?,?,1,?,1,?)")) {
          for (int g = 1; g <= totalGuilds; g++) {
            long dmg = (long) (totalGuilds - g + 1) * 100L;
            psGuild.setLong(1, g);
            psGuild.setString(2, "Guild_" + g);
            psGuild.setInt(3, (g % 20) + 1);
            psGuild.addBatch();
            psLog.setLong(1, 10_000L + g);
            psLog.setString(2, "Hero_" + g);
            psLog.setLong(3, g);
            psLog.setLong(4, dmg);
            psLog.setLong(5, t0.getEpochSecond() + g);
            psLog.addBatch();
          }
          psGuild.executeBatch();
          psLog.executeBatch();
        }
        conn.commit();
        conn.setAutoCommit(true);
      }

      Instant qTime = t0.plusSeconds(30);
      byte[] guildPageWire = encodeConverged(dao, 10_001, WorldBossQueries.OP_WB_GUILD_RANK,
          new PacketWriter().u32(1).u32(10).toByteArray(), null, qTime);
      var guildPage = decodeGuildPage(guildPageWire);
      check(guildPage.result() == 0L && guildPage.pageIndex() == 1L
          && guildPage.pageCount() == 55L && guildPage.totalCount() == totalGuilds
          && guildPage.rows().size() == 10,
          "550-guild 0x0806 page=1 pageSize=10 must return exactly 10 rows");
      check(guildPage.rows().get(0).rank() == 1L && guildPage.rows().get(0).guildId() == 1L
          && "Guild_1".equals(guildPage.rows().get(0).name()) && guildPage.rows().get(0).level() == 2L,
          "550-guild 0x0806 row 0 enriched with real name & level");

      byte[] contribWire = encodeConverged(dao, 10_001, WorldBossQueries.OP_WB_CONTRIB,
          new PacketWriter().u32(2).toByteArray(), null, qTime);
      var contrib = decodeContrib(contribWire);
      check(contrib.type() == 2L && contrib.players().isEmpty() && contrib.guilds().size() == 100,
          "550-guild 0x8C25 type=2 must cap guild list at 100");
      check("Guild_1".equals(contrib.guilds().get(0).name())
          && "Guild_100".equals(contrib.guilds().get(99).name()),
          "550-guild 0x8C25 enriched with real guild names");

      int targetGuild = 321;
      long expectedDmg = (long) (totalGuilds - targetGuild + 1) * 100L;
      byte[] resWire = encodeConverged(dao, 10_000 + targetGuild, WorldBossQueries.OP_WB_RESULT,
          new byte[0], null, qTime);
      var resDec = P12BinaryWireCodec.decodeReply(
          P12BinaryWireCodec.route(WorldBossQueries.OP_WB_RESULT), resWire);
      check(Long.valueOf(targetGuild).equals(resDec.get("Rank_14"))
          && Long.valueOf(totalGuilds).equals(resDec.get("TotalRank_15"))
          && Long.valueOf(expectedDmg).equals(resDec.get("Contribute_16")),
          "550-guild 0xB010 must return exact guild rank 321/550 and damage " + expectedDmg);
      System.out.println("Case 6 (550-guild bounded 0x0806/0x8C25 & single-SQL 0xB010): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyGuildTieBreakAndPostBattleGuildMemberMutation() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-tiebreak-guild-mutation-");
    try (Database db = new Database(
        tmpDir.resolve("tiebreak_mutation.db").toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      seedInventoryCatalog(db);
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        st.execute("CREATE TABLE IF NOT EXISTS game_character("
            + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 60)");
        st.execute("INSERT OR REPLACE INTO game_character VALUES(1001,1,'MemberA1',60),(1002,2,'MemberA2',60),(2001,3,'MemberB1',60)");
        st.execute("INSERT OR REPLACE INTO ItemInfo VALUES"
            + "(7102, 'Item_Guild1', 'CONSUME_TAB', 99, 0, 'HIGH', 0),"
            + "(7103, 'Item_Guild2', 'CONSUME_TAB', 99, 0, 'HIGH', 0)");
        st.execute("CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL)");
        st.execute("INSERT OR REPLACE INTO game_guild VALUES(100,'GuildA',5),(200,'GuildB',8)");
        st.execute("INSERT OR REPLACE INTO guild_member VALUES(1001,100),(1002,100),(2001,200)");
      }
      WorldBossCatalog catalog = guildTieBreakCatalog();
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Instant t0 = Instant.parse("2026-12-27T14:00:00Z");
      var inst = WorldBossService.spawnInstance(
          db, 0, 1, "WB_S", "WB_N", 1_000L, t0, t0.plusSeconds(600), t0);
      long id = inst.instanceId();
      // Guild A (100): 300 at t=10, 200 at t=30 -> total=500, MIN=10, MAX=30
      WorldBossService.recordDamage(db, id, 1001L, "MemberA1", 100L, 1, 300L, t0.plusSeconds(10));
      // Guild B (200): 500 at t=20 -> total=500, MIN=20, MAX=20 (beats Guild A on MAX(updated_at) ASC)
      WorldBossService.recordDamage(db, id, 2001L, "MemberB1", 200L, 2, 500L, t0.plusSeconds(20));
      var kill = WorldBossService.recordDamage(db, id, 1002L, "MemberA2", 100L, 3, 200L, t0.plusSeconds(30));
      check(kill.killedNow(), "boss killed by MemberA2");

      // Mutate guild_member after battle: swap MemberA1 and MemberB1 across guilds.
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        st.execute("UPDATE guild_member SET guild_id=200 WHERE character_id=1001");
        st.execute("UPDATE guild_member SET guild_id=100 WHERE character_id=2001");
      }

      Instant qTime = t0.plusSeconds(40);
      // 1) 0x0806: Guild B (200) is #1, Guild A (100) is #2.
      var guildPage = decodeGuildPage(encodeConverged(
          dao, 1001, WorldBossQueries.OP_WB_GUILD_RANK, new PacketWriter().u32(1).toByteArray(), catalog, qTime));
      check(guildPage.rows().size() == 2
          && guildPage.rows().get(0).rank() == 1L && guildPage.rows().get(0).guildId() == 200L
          && "GuildB".equals(guildPage.rows().get(0).name()) && guildPage.rows().get(0).level() == 8L
          && guildPage.rows().get(1).rank() == 2L && guildPage.rows().get(1).guildId() == 100L
          && "GuildA".equals(guildPage.rows().get(1).name()) && guildPage.rows().get(1).level() == 5L,
          "0x0806 ranks GuildB #1 and GuildA #2 regardless of post-battle guild_member swap");

      // 2) 0x8C25 (type=2): Guild B (200) is #1, Guild A (100) is #2.
      var contrib = decodeContrib(encodeConverged(
          dao, 1001, WorldBossQueries.OP_WB_CONTRIB, new PacketWriter().u32(2).toByteArray(), catalog, qTime));
      check(contrib.guilds().size() == 2
          && contrib.guilds().get(0).guildId() == 200L && "GuildB".equals(contrib.guilds().get(0).name())
          && contrib.guilds().get(1).guildId() == 100L && "GuildA".equals(contrib.guilds().get(1).name()),
          "0x8C25 ranks GuildB #1 and GuildA #2 regardless of post-battle guild_member swap");

      // 3) 0xB010: MemberB1 (guild 200 in log) -> Rank_14=1; MemberA1 (guild 100 in log) -> Rank_14=2.
      var resB = P12BinaryWireCodec.decodeReply(
          P12BinaryWireCodec.route(WorldBossQueries.OP_WB_RESULT),
          encodeConverged(dao, 2001, WorldBossQueries.OP_WB_RESULT, new byte[0], catalog, qTime));
      var resA = P12BinaryWireCodec.decodeReply(
          P12BinaryWireCodec.route(WorldBossQueries.OP_WB_RESULT),
          encodeConverged(dao, 1001, WorldBossQueries.OP_WB_RESULT, new byte[0], catalog, qTime));
      check(Long.valueOf(1L).equals(resB.get("Rank_14")) && Long.valueOf(500L).equals(resB.get("Contribute_16"))
          && Long.valueOf(2L).equals(resA.get("Rank_14")) && Long.valueOf(500L).equals(resA.get("Contribute_16")),
          "0xB010 ranks GuildB #1 and GuildA #2 regardless of post-battle guild_member swap");

      // 4) 0x7C2B: MemberB1 receives Item_Guild1 (rank 1); MemberA1 receives Item_Guild2 (rank 2).
      var claimB = P12BinaryWireCodec.decodeReply(
          P12BinaryWireCodec.route(WorldBossQueries.OP_WB_DMG_REWARD),
          encodeConverged(dao, 2001, WorldBossQueries.OP_WB_DMG_REWARD, new byte[0], catalog, qTime));
      var claimA = P12BinaryWireCodec.decodeReply(
          P12BinaryWireCodec.route(WorldBossQueries.OP_WB_DMG_REWARD),
          encodeConverged(dao, 1001, WorldBossQueries.OP_WB_DMG_REWARD, new byte[0], catalog, qTime));
      check(Long.valueOf(0L).equals(claimB.get("Result")) && Long.valueOf(0L).equals(claimA.get("Result")),
          "0x7C2B claims succeed for MemberB1 and MemberA1");
      check(inventoryItemCount(db, 2001L, "Item_Guild1") == 1 && inventoryItemCount(db, 2001L, "Item_Guild2") == 0,
          "0x7C2B grants rank-1 guild reward (Item_Guild1) to MemberB1");
      check(inventoryItemCount(db, 1001L, "Item_Guild2") == 1 && inventoryItemCount(db, 1001L, "Item_Guild1") == 0,
          "0x7C2B grants rank-2 guild reward (Item_Guild2) to MemberA1");
      System.out.println("Case 7 (tie-break MAX(updated_at) ASC & guild_member mutation invariance across 4 paths): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static WorldBossCatalog guildTieBreakCatalog() {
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
          <HpPerLevel><item><key value='1'/><value value='1000'/></item></HpPerLevel>
          <DamageDivideFactor value='200'/><ElementalBonusRate value='1'/><PhysicalBonusRate value='1'/>
          <UpdateInterval value='1'/>
          <RewardPerLevel><item>
            <Range value='(1,1)'/><FinishRewardId value='R_Main'/>
            <DamageRewards><item><key value='0'/><value value='R_Main'/></item></DamageRewards>
            <GuildRankRewards>
              <item><key value='1'/><value value='R_G1'/></item>
              <item><key value='2'/><value value='R_G2'/></item>
            </GuildRankRewards>
            <PlayerRankRewards><item><ConditionRange value='(1,10)'/><RewardId value='R_Main'/></item></PlayerRankRewards>
            <PlayerRankPercentRewards><item><ConditionRange value='(0,100)'/><RewardId value='R_Main'/></item></PlayerRankPercentRewards>
          </item></RewardPerLevel>
          <RewardItems>
            <item><key value='R_Main'/><value><key value='Item_WB_E2E'/><value value='1'/></value></item>
            <item><key value='R_G1'/><value><key value='Item_Guild1'/><value value='1'/></value></item>
            <item><key value='R_G2'/><value><key value='Item_Guild2'/><value value='1'/></value></item>
          </RewardItems>
        </WorldBossInfo></allm>
        """;
    return WorldBossXml.read(xml.getBytes(StandardCharsets.UTF_8));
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
