/* 【模块职责】验证世界领主公会伤害聚合分页、个人榜分页、公会排名奖励原子回滚、历史窗口跨期防重放与 32 位血量万分比编码。
 * 【上游入口与下游输出】独立命令行回归入口，使用隔离临时 SQLite 库调用 WorldBossService、WorldBossRewards 与 WorldBossQueries。
 * 【线程模型与不变量】单线程显式模拟时钟 now；空库查询零建表，发奖满包整体回滚，已取代历史窗口严格拒绝补领。
 * 【安全修改指南（供人类与轻量 AI 阅读）】全部用例使用临时库并自动清理；不得修改 RewardInventory 或放宽断言。
 */

package org.jfzr.world.zenithboss;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.RankingPersistenceService;
import org.jfzr.session.Session;
import org.jfzr.util.SlotKey;

public final class WorldBossGuildAndClaimRegression {
  private WorldBossGuildAndClaimRegression() {}

  public static void main(String[] args) throws Exception {
    verifyGuildLeaderboardAggregationAndPagination();
    verifyPersonalLeaderboardPagination();
    verifyGuildRankRewardAndAtomicRollback();
    verifyHistoricalWindowSupersededRejection();
    verifyBossHpU32NoTruncation();
    verifyCrossGuildHopAndGuildlessJoinGuard();
    verifyDisplayAndRewardAntiDriftAndCrossInstanceSwitch();
    System.out.println("PASS WorldBossGuildAndClaimRegression: all 7 cases verified");
  }

  private static void verifyGuildLeaderboardAggregationAndPagination() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-guild-board-");
    try (Database db = openDb(tmpDir)) {
      var emptyPage = WorldBossService.guildLeaderboardPage(db, 1L, 1, 10);
      check(emptyPage.items().isEmpty() && emptyPage.totalCount() == 0L && emptyPage.pageCount() == 0,
          "empty DB guild page must be empty");
      try (Connection conn = db.open()) {
        check(!WorldBossService.hasSchema(conn), "empty guildLeaderboardPage must not create schema");
      }

      Instant t0 = Instant.parse("2026-12-23T10:00:00Z");
      var inst = WorldBossService.spawnInstance(db, 0, 1, "S", "N", 10_000L, t0, t0.plusSeconds(600), t0);
      long id = inst.instanceId();
      // Guild 200: total 600 (2 members, last_updated_at = t0+20s)
      hit(db, id, 1L, "G200_A", 200L, 400L, t0.plusSeconds(10));
      hit(db, id, 2L, "G200_B", 200L, 200L, t0.plusSeconds(20));
      // Guild 100: tied at 600 (1 member, last_updated_at = t0+15s -> earlier, beats Guild 200)
      hit(db, id, 3L, "G100_A", 100L, 600L, t0.plusSeconds(15));
      // Guild 300 & 400: tied at 300 & same timestamp t0+25s -> lower guild_id 300 wins
      hit(db, id, 4L, "G400_A", 400L, 300L, t0.plusSeconds(25));
      hit(db, id, 5L, "G300_A", 300L, 300L, t0.plusSeconds(25));
      // Guild 500: total 200
      hit(db, id, 6L, "G500_A", 500L, 200L, t0.plusSeconds(30));
      // Guildless character (guild_id = 0): must be excluded from guild leaderboard
      hit(db, id, 7L, "Solo_NoGuild", 0L, 900L, t0.plusSeconds(5));

      var p1 = WorldBossService.guildLeaderboardPage(db, id, 1, 2);
      var p2 = WorldBossService.guildLeaderboardPage(db, id, 2, 2);
      var p3 = WorldBossService.guildLeaderboardPage(db, id, 3, 2);
      var oob = WorldBossService.guildLeaderboardPage(db, id, 5, 2);

      check(p1.pageIndex() == 1 && p1.pageSize() == 2 && p1.pageCount() == 3 && p1.totalCount() == 5L,
          "guild page 1 metadata");
      check(p1.items().size() == 2
          && p1.items().get(0).rank() == 1 && p1.items().get(0).guildId() == 100L
          && p1.items().get(0).totalDamage() == 600L && p1.items().get(0).memberCount() == 1
          && p1.items().get(1).rank() == 2 && p1.items().get(1).guildId() == 200L
          && p1.items().get(1).totalDamage() == 600L && p1.items().get(1).memberCount() == 2,
          "guild page 1 tie-break by last_updated_at ASC");
      check(p2.items().size() == 2
          && p2.items().get(0).rank() == 3 && p2.items().get(0).guildId() == 300L
          && p2.items().get(1).rank() == 4 && p2.items().get(1).guildId() == 400L,
          "guild page 2 tie-break by guild_id ASC");
      check(p3.items().size() == 1 && p3.items().get(0).rank() == 5 && p3.items().get(0).guildId() == 500L,
          "guild last page");
      check(oob.items().isEmpty() && oob.pageIndex() == 5 && oob.pageCount() == 3 && oob.totalCount() == 5L,
          "guild out-of-bounds page keeps totalCount and pageCount");

      double pctSum = sumGuildShares(p1.items()) + sumGuildShares(p2.items()) + sumGuildShares(p3.items());
      check(Math.abs(pctSum - 100.0) < 1e-8, "guild sharePercent sum must be 100%, got " + pctSum);

      try (Connection conn = db.open()) {
        check(WorldBossRewards.guildContributorCount(conn, id) == 5L, "guildContributorCount == 5");
        check(WorldBossRewards.guildContributionRank(conn, id, 100L) == 1, "guild 100 rank 1");
        check(WorldBossRewards.guildContributionRank(conn, id, 200L) == 2, "guild 200 rank 2");
        check(WorldBossRewards.guildContributionRank(conn, id, 300L) == 3, "guild 300 rank 3");
        check(WorldBossRewards.guildContributionRank(conn, id, 400L) == 4, "guild 400 rank 4");
        check(WorldBossRewards.guildContributionRank(conn, id, 500L) == 5, "guild 500 rank 5");
        check(WorldBossRewards.guildContributionRank(conn, id, 0L) == 0, "guild 0 rank 0");
        check(WorldBossRewards.guildContributionRank(conn, id, 999L) == 0, "absent guild rank 0");
      }
      System.out.println("Case 1 (guild leaderboard aggregation, tie-break & pagination): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyPersonalLeaderboardPagination() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-personal-page-");
    try (Database db = openDb(tmpDir)) {
      Instant t0 = Instant.parse("2026-12-23T11:00:00Z");
      var inst = WorldBossService.spawnInstance(db, 0, 1, "S", "N", 10_000L, t0, t0.plusSeconds(600), t0);
      long id = inst.instanceId();
      hit(db, id, 11L, "P1", 10L, 500L, t0.plusSeconds(10));
      hit(db, id, 12L, "P2", 10L, 400L, t0.plusSeconds(11));
      hit(db, id, 13L, "P3", 20L, 300L, t0.plusSeconds(12));
      hit(db, id, 14L, "P4", 20L, 200L, t0.plusSeconds(13));
      hit(db, id, 15L, "P5", 0L, 100L, t0.plusSeconds(14));

      var p1 = WorldBossService.leaderboardPage(db, id, 1, 2);
      var p2 = WorldBossService.leaderboardPage(db, id, 2, 2);
      var p3 = WorldBossService.leaderboardPage(db, id, 3, 2);
      var oob = WorldBossService.leaderboardPage(db, id, 4, 2);

      check(p1.totalCount() == 5L && p1.pageCount() == 3 && p1.items().size() == 2, "personal page 1");
      check(p1.items().get(0).rank() == 1 && p1.items().get(1).rank() == 2, "personal page 1 ranks");
      check(p2.totalCount() == 5L && p2.pageCount() == 3 && p2.items().size() == 2, "personal page 2");
      check(p2.items().get(0).rank() == 3 && p2.items().get(1).rank() == 4, "personal page 2 ranks");
      check(p3.totalCount() == 5L && p3.pageCount() == 3 && p3.items().size() == 1
          && p3.items().get(0).rank() == 5, "personal page 3 rank");
      check(oob.items().isEmpty() && oob.totalCount() == 5L && oob.pageCount() == 3, "personal oob page");

      double pctSum = sumPersonalShares(p1.items()) + sumPersonalShares(p2.items())
          + sumPersonalShares(p3.items());
      check(Math.abs(pctSum - 100.0) < 1e-8, "personal sharePercent sum == 100%, got " + pctSum);
      System.out.println("Case 2 (personal leaderboard pagination & snapshot parity): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyGuildRankRewardAndAtomicRollback() throws Exception {
    WorldBossCatalog catalog = guildRewardCatalog();
    Path tmpDir = Files.createTempDirectory("wb-guild-reward-");
    try (Database db = openDb(tmpDir)) {
      Instant t0 = Instant.parse("2026-12-23T12:00:00Z");
      var inst = WorldBossService.spawnInstance(db, 0, 1, "S", "N", 1000L, t0, t0.plusSeconds(300), t0);
      long id = inst.instanceId();
      // Character 101 in Guild 10 (rank 1 guild), Character 102 with guild_id = 0 (finisher)
      hit(db, id, 101L, "GuildHero", 10L, 600L, t0.plusSeconds(10));
      hit(db, id, 102L, "SoloHero", 0L, 400L, t0.plusSeconds(20));

      seedInventorySchema(db, 4);
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        // Leave only 1 free slot (slot 3) for character 101, who needs 4 distinct items (Rank/Guild/Dmg/Pct)
        for (int slot = 0; slot < 3; slot++) {
          st.execute("INSERT INTO character_inventory("
              + "character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
              + "grade,durability,stack_count,equipped,tab) VALUES(101,"
              + SlotKey.of(slot) + "," + slot + "," + (100 + slot) + ",0,'Filler_" + slot
              + "',9100,'LOW',0,1,0,1)");
        }
      }

      var fullRes = WorldBossService.claimReward(db, id, 101L, catalog, t0.plusSeconds(30));
      check(!fullRes.claimed() && !fullRes.alreadyClaimed() && "inventory_full".equals(fullRes.reason()),
          "1 free slot must fail with inventory_full");
      check(claimCount(db, id, 101L) == 0, "wb_reward_claims must have zero residue after rollback");
      check(inventoryItemCount(db, 101L, "Item_Guild1") == 0
          && inventoryItemCount(db, 101L, "Item_Rank") == 0,
          "all partial inventory grants must roll back atomically");

      // Clear fillers and retry: character 101 receives personal rewards + tier.guild().get(1)
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        st.executeUpdate("DELETE FROM character_inventory WHERE character_id=101");
      }
      var retryRes = WorldBossService.claimReward(db, id, 101L, catalog, t0.plusSeconds(35));
      check(retryRes.claimed() && hasItem(retryRes.items(), "Item_Guild1")
          && hasItem(retryRes.items(), "Item_Rank") && hasItem(retryRes.items(), "Item_Dmg")
          && hasItem(retryRes.items(), "Item_Pct"),
          "guild rank 1 member must receive guild reward + personal rewards: " + retryRes.items());
      check(claimCount(db, id, 101L) == 1 && inventoryItemCount(db, 101L, "Item_Guild1") == 1,
          "guild reward persisted atomically in inventory");

      // Character 102 has guild_id = 0: must NOT receive guild reward
      var soloRes = WorldBossService.claimReward(db, id, 102L, catalog, t0.plusSeconds(40));
      check(soloRes.claimed() && !hasItem(soloRes.items(), "Item_Guild1")
          && hasItem(soloRes.items(), "Item_Finish"),
          "guild_id=0 character must not receive guild reward: " + soloRes.items());
      check(inventoryItemCount(db, 102L, "Item_Guild1") == 0, "no guild item in solo inventory");
      System.out.println("Case 3 (guild rank reward & atomic rollback): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyHistoricalWindowSupersededRejection() throws Exception {
    WorldBossCatalog catalog = guildRewardCatalog();
    Path tmpDir = Files.createTempDirectory("wb-superseded-");
    try (Database db = openDb(tmpDir)) {
      seedInventorySchema(db, 32);
      Instant t0 = Instant.parse("2026-12-23T14:00:00Z");
      var instA = WorldBossService.spawnInstance(db, 0, 1, "SA", "NA", 1000L, t0, t0.plusSeconds(300), t0);
      hit(db, instA.instanceId(), 101L, "P1", 10L, 600L, t0.plusSeconds(10));
      hit(db, instA.instanceId(), 102L, "P2", 10L, 400L, t0.plusSeconds(20)); // kills A

      // (a) Pre-create future unstarted instance B: instance A must remain claimable
      Instant afterKillA = t0.plusSeconds(60);
      var instB = WorldBossService.spawnInstance(
          db, 0, 1, "SB", "NB", 1000L, t0.plusSeconds(600), t0.plusSeconds(900), afterKillA);
      var claimA1 = WorldBossService.claimReward(db, instA.instanceId(), 101L, catalog, afterKillA);
      check(claimA1.claimed() && "claimed".equals(claimA1.reason()),
          "future pre-created window B must not block claiming finished window A");

      // (b) Advance clock into B's active window: unclaimed P2 on A must be rejected with window_superseded
      Instant duringB = t0.plusSeconds(610);
      var blockedA2 = WorldBossService.claimReward(db, instA.instanceId(), 102L, catalog, duringB);
      check(!blockedA2.claimed() && !blockedA2.alreadyClaimed()
          && "window_superseded".equals(blockedA2.reason()),
          "started newer window B must supersede historical window A, got: " + blockedA2);
      check(claimCount(db, instA.instanceId(), 102L) == 0,
          "rejected superseded claim must not write wb_reward_claims");
      check(inventoryTotalRows(db, 102L) == 0,
          "rejected superseded claim must not grant inventory items");

      // (c) Also verify a settled (KILLED) newer instance supersedes even if now is before its window_start
      hit(db, instB.instanceId(), 101L, "P1", 10L, 1000L, duringB);
      try (Connection conn = db.open()) {
        check(WorldBossRewards.isSuperseded(conn, instA, afterKillA),
            "settled newer instance B must mark older instance A as superseded");
      }
      System.out.println("Case 4 (historical window superseded anti-replay): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyBossHpU32NoTruncation() throws Exception {
    Path tmpDir = Files.createTempDirectory("wb-hp-u32-");
    try (Database db = openDb(tmpDir)) {
      Instant t0 = Instant.parse("2026-12-23T16:00:00Z");
      long maxHp = 1_000_000_000_000_000L; // 1e15
      var inst = WorldBossService.spawnInstance(db, 0, 20, "S20", "N20", maxHp, t0, t0.plusSeconds(600), t0);

      assertDecodedBossHp(WorldBossQueries.rewardPacket(db, 101L, t0.plusSeconds(1)), 10_000L, "full 1e15 HP");

      hit(db, inst.instanceId(), 101L, "Hero", 10L, 500_000_000_000_000L, t0.plusSeconds(10));
      assertDecodedBossHp(WorldBossQueries.rewardPacket(db, 101L, t0.plusSeconds(11)), 5_000L, "50% 1e15 HP");

      hit(db, inst.instanceId(), 101L, "Hero", 10L, 499_999_999_999_999L, t0.plusSeconds(20));
      assertDecodedBossHp(WorldBossQueries.rewardPacket(db, 101L, t0.plusSeconds(21)), 1L, "1 HP remaining");

      hit(db, inst.instanceId(), 101L, "Hero", 10L, 1L, t0.plusSeconds(30));
      assertDecodedBossHp(WorldBossQueries.rewardPacket(db, 101L, t0.plusSeconds(31)), 0L, "0 HP killed");
      System.out.println("Case 5 (32-bit BossHp basis-points no truncation): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyCrossGuildHopAndGuildlessJoinGuard() throws Exception {
    WorldBossCatalog catalog = guildRewardCatalog();
    Path tmpDir = Files.createTempDirectory("wb-guild-lock-");
    try (Database db = openDb(tmpDir)) {
      seedInventorySchema(db, 16);
      Instant t0 = Instant.parse("2026-12-23T18:00:00Z");
      var inst = WorldBossService.spawnInstance(db, 0, 1, "S", "N", 1_550L, t0, t0.plusSeconds(600), t0);
      long id = inst.instanceId();

      // 跨公会跳槽防护：角色 101 在公会 10 造成 600 伤害，随后切换公会 20 补打 100 伤害
      hit(db, id, 101L, "GuildHero", 10L, 600L, t0.plusSeconds(10));
      hit(db, id, 101L, "GuildHero", 20L, 100L, t0.plusSeconds(20));
      try (Connection conn = db.open()) {
        check(WorldBossService.playerDamage(conn, id, 101L) == 700L, "char 101 total damage must be 700");
        check(WorldBossService.playerGuildId(conn, id, 101L) == 10L, "char 101 guild_id must stay locked at 10");
        check(WorldBossRewards.guildContributionRank(conn, id, 20L) == 0, "guild 20 must not exist on board");
      }

      // 无公会先输出再临时入会防护：角色 102 以 guildId=0 造成 800 伤害，随后以 guildId=20 补打 50 伤害并击杀
      hit(db, id, 102L, "SoloHero", 0L, 800L, t0.plusSeconds(30));
      hit(db, id, 102L, "SoloHero", 20L, 50L, t0.plusSeconds(40));
      try (Connection conn = db.open()) {
        check(WorldBossService.playerDamage(conn, id, 102L) == 850L, "char 102 total damage must be 850");
        check(WorldBossService.playerGuildId(conn, id, 102L) == 0L, "char 102 guild_id must stay locked at 0");
        check(WorldBossRewards.guildContributionRank(conn, id, 20L) == 0, "guild 20 must remain absent");
      }

      var board = WorldBossService.guildLeaderboardPage(db, id, 1, 10);
      check(board.totalCount() == 1L && board.items().size() == 1
          && board.items().get(0).guildId() == 10L && board.items().get(0).totalDamage() == 700L,
          "guild board must only contain guild 10 with 700 damage");

      var claim101 = WorldBossService.claimReward(db, id, 101L, catalog, t0.plusSeconds(50));
      check(claim101.claimed() && hasItem(claim101.items(), "Item_Guild1")
          && !hasItem(claim101.items(), "Item_Guild2"),
          "char 101 must claim guild 10 rank 1 reward: " + claim101.items());
      var claim102 = WorldBossService.claimReward(db, id, 102L, catalog, t0.plusSeconds(55));
      check(claim102.claimed() && !hasItem(claim102.items(), "Item_Guild1")
          && !hasItem(claim102.items(), "Item_Guild2"),
          "char 102 must not receive any guild rank reward: " + claim102.items());
      System.out.println("Case 6 (cross-guild hop & guildless-then-join lock): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyDisplayAndRewardAntiDriftAndCrossInstanceSwitch() throws Exception {
    WorldBossCatalog catalog = guildRewardCatalog();
    Path tmpDir = Files.createTempDirectory("wb-anti-drift-");
    try (Database db = openDb(tmpDir)) {
      try {
        seedInventorySchema(db, 16);
        try (Connection conn = db.open(); var st = conn.createStatement()) {
          st.execute("CREATE TABLE game_guild(id INTEGER PRIMARY KEY, guild_id TEXT, level INTEGER, notice_writer TEXT)");
          st.execute("CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER)");
          st.execute("INSERT INTO game_guild VALUES(10,'GuildTen',5,'Lead10'),(20,'GuildTwenty',8,'Lead20')");
          st.execute("INSERT INTO guild_member VALUES(101,10),(102,20)");
        }
        Instant now = Instant.now();
        var inst1 = WorldBossService.spawnInstance(
            db, 0, 1, "S1", "N1", 1_000L, now.minusSeconds(60), now.plusSeconds(600), now);
        long id1 = inst1.instanceId();
        hit(db, id1, 101L, "GuildHero", 10L, 600L, now.minusSeconds(20));
        hit(db, id1, 102L, "SoloHero", 20L, 400L, now.minusSeconds(10));

        // 战后在 guild_member 中将角色 101 切换至公会 20，验证 0x0806 / 0x8C25 / 0xB010 / 0x7C2B 全部不漂移
        try (Connection conn = db.open(); var st = conn.createStatement()) {
          st.executeUpdate("UPDATE guild_member SET guild_id=20 WHERE character_id=101");
        }
        Session char101 = makeSession(101, "GuildHero");
        assertGuildRank0806Unchanged(db, char101);
        assertContrib8C25Unchanged(db, char101);
        assertResultB010Unchanged(db, char101);

        Map<String, Object> claimOverrides = new LinkedHashMap<>();
        WorldBossQueries.handleRankSystemPacket(
            new P12WaveStateDao(db), 101, char101,
            new Packet(WorldBossQueries.OP_WB_DMG_REWARD, new byte[0]),
            claimOverrides, catalog, now);
        check(Long.valueOf(WorldBossQueries.RESULT_OK).equals(
            ((Number) claimOverrides.get("Result")).longValue()), "0x7C2B claim must succeed");
        check(inventoryItemCount(db, 101L, "Item_Guild1") == 1
            && inventoryItemCount(db, 101L, "Item_Guild2") == 0,
            "0x7C2B must grant Guild 10 rank 1 reward, not Guild 20 rank 2");

        // 跨实例正常换会：新实例 id2 中角色 101 以 guildId=20 出伤应锁定为公会 20
        Instant t2 = now.plusSeconds(1_200);
        var inst2 = WorldBossService.spawnInstance(
            db, 0, 1, "S2", "N2", 1_000L, t2, t2.plusSeconds(600), t2);
        hit(db, inst2.instanceId(), 101L, "GuildHero", 20L, 300L, t2.plusSeconds(10));
        try (Connection conn = db.open()) {
          check(WorldBossService.playerGuildId(conn, inst2.instanceId(), 101L) == 20L,
              "new instance id2 must record updated guild_id=20");
        }
        System.out.println("Case 7 (0x0806/0x8C25/0xB010/0x7C2B anti-drift & cross-instance switch): PASS");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void assertGuildRank0806Unchanged(Database db, Session actor) {
    PacketReader reader = new PacketReader(
        dispatchRaw(db, actor, RankingPersistenceService.OP_WB_GUILD_RANK, new byte[0]));
    check(reader.u32() == 0L && reader.u32() == 1L && reader.u32() == 1L && reader.u32() == 2L,
        "0x0806 pagination must still show 2 guilds");
    List<long[]> rows = readGuildRankSummaryRows(reader);
    check(reader.remaining() == 0 && rows.size() == 2
        && rows.get(0)[0] == 1L && rows.get(0)[1] == 10L && rows.get(0)[2] == 600L
        && rows.get(1)[0] == 2L && rows.get(1)[1] == 20L && rows.get(1)[2] == 400L,
        "0x0806 must keep Guild 10 (600) rank 1 and Guild 20 (400) rank 2");
  }

  private static void assertContrib8C25Unchanged(Database db, Session actor) {
    PacketReader reader = new PacketReader(dispatchRaw(
        db, actor, RankingPersistenceService.OP_WB_CONTRIB, new PacketWriter().u32(2).toByteArray()));
    check(reader.u32() == 2L, "0x8C25 type=2");
    reader.u16();
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG && reader.u32() == 0L,
        "0x8C25 type=2 player list empty");
    List<long[]> rows = readGuildRankSummaryRows(reader);
    check(reader.remaining() == 0 && rows.size() == 2
        && rows.get(0)[0] == 1L && rows.get(0)[1] == 10L && rows.get(0)[2] == 600L
        && rows.get(1)[0] == 2L && rows.get(1)[1] == 20L && rows.get(1)[2] == 400L,
        "0x8C25 must keep Guild 10 (600) rank 1 and Guild 20 (400) rank 2");
  }

  private static void assertResultB010Unchanged(Database db, Session actor) {
    byte[] body = dispatchRaw(db, actor, RankingPersistenceService.OP_WB_RESULT, new byte[0]);
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(
        P12BinaryWireCodec.route(RankingPersistenceService.OP_WB_RESULT), body);
    check(((Number) decoded.get("Rank_14")).longValue() == 1L
        && ((Number) decoded.get("TotalRank_15")).longValue() == 2L
        && ((Number) decoded.get("Contribute_16")).longValue() == 600L,
        "0xB010 must keep char 101 guild result on Guild 10 (rank 1, total 2, contrib 600)");
  }

  private static Session makeSession(int charId, String account) {
    Session session = new Session("wb-lock-" + charId, null, null);
    session.characterId(charId);
    session.accountId(charId);
    session.playerSerial(charId * 10);
    session.account(account);
    return session;
  }

  private static byte[] dispatchRaw(Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled && sink.size() == 1, "dispatch must emit single reply for 0x" + Integer.toHexString(opcode));
    return sink.get(0).body();
  }

  private static List<long[]> readGuildRankSummaryRows(PacketReader reader) {
    reader.u16();
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "guild array tag");
    int count = (int) reader.u32();
    List<long[]> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      reader.u16();
      check(reader.u16() == RankingPersistenceService.WB_GUILD_RANK_ELEM_TYPE16, "guild elem type16");
      long rank = reader.u32();
      long guildId = reader.u64();
      int nameUnits = reader.u16();
      reader.bytes(nameUnits * 2);
      reader.u32();
      long dmg = reader.u64();
      reader.u32();
      out.add(new long[] {rank, guildId, dmg});
    }
    return out;
  }

  private static void assertDecodedBossHp(Packet packet, long expected, String label) {
    check(packet.opcode() == 0x9ED3, label + " opcode must be 0x9ED3");
    long wireU32 = Integer.toUnsignedLong(
        ByteBuffer.wrap(packet.body(), 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt());
    var decoded = NativeStructuredCodec.decode(packet.opcode(), packet.body()).values();
    long codecVal = ((Number) decoded.get("BossHp")).longValue();
    check(wireU32 == expected && codecVal == expected,
        label + " expected BossHp=" + expected + " but got wire=" + wireU32 + " codec=" + codecVal);
  }

  private static void hit(
      Database db, long instanceId, long charId, String name, long guildId, long dmg, Instant now)
      throws SQLException {
    var res = WorldBossService.recordDamage(db, instanceId, charId, name, guildId, 1, dmg, now);
    check(res.applied() && res.appliedDamage() == dmg, "damage applied for " + name);
  }

  private static double sumGuildShares(List<WorldBossService.GuildDamageEntry> rows) {
    return rows.stream().mapToDouble(WorldBossService.GuildDamageEntry::sharePercent).sum();
  }

  private static double sumPersonalShares(List<WorldBossService.DamageEntry> rows) {
    return rows.stream().mapToDouble(WorldBossService.DamageEntry::sharePercent).sum();
  }

  private static boolean hasItem(List<WorldBossCatalog.Item> items, String itemId) {
    return items.stream().anyMatch(item -> itemId.equals(item.id()));
  }

  private static Database openDb(Path tmpDir) {
    return new Database(tmpDir.resolve("wb.db").toString(),
        new SoloBalance(true, 0, 0, 0, 1, 150, 0));
  }

  private static void seedInventorySchema(Database db, int slotSize) throws SQLException {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
          + " name TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 60)");
      st.execute("INSERT INTO game_character VALUES(101, 1, 'GuildHero', 60),(102, 2, 'SoloHero', 60)");
      st.execute("CREATE TABLE character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, " + slotSize + ", 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
          + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)");
      st.execute("INSERT INTO ItemInfo VALUES"
          + "(501,'Item_Finish','CONSUME_TAB',99,0,'HIGH',0),"
          + "(502,'Item_Dmg','CONSUME_TAB',99,0,'HIGH',0),"
          + "(503,'Item_Guild1','CONSUME_TAB',99,0,'HIGH',0),"
          + "(504,'Item_Guild2','CONSUME_TAB',99,0,'HIGH',0),"
          + "(505,'Item_Rank','CONSUME_TAB',99,0,'HIGH',0),"
          + "(506,'Item_Pct','CONSUME_TAB',99,0,'HIGH',0)");
      st.execute("CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
          + " item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
          + " item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT DEFAULT 'LOW',"
          + " durability REAL NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1,"
          + " equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0, option_choice TEXT)");
    }
  }

  private static int claimCount(Database db, long instanceId, long charId) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT count(*) FROM wb_reward_claims WHERE instance_id=? AND character_id=?")) {
      ps.setLong(1, instanceId);
      ps.setLong(2, charId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int inventoryItemCount(Database db, long charId, String itemId) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT count(*) FROM character_inventory WHERE character_id=? AND item_id=?")) {
      ps.setLong(1, charId);
      ps.setString(2, itemId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int inventoryTotalRows(Database db, long charId) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("SELECT count(*) FROM character_inventory WHERE character_id=?")) {
      ps.setLong(1, charId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static WorldBossCatalog guildRewardCatalog() {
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
            <Name value='s'/><Cautions value='s'/><StageId value='S'/><NpcId value='N'/>
            <BackImagePath value=''/><BossImagePath value=''/>
          </value></item></BossList>
          <HpPerLevel><item><key value='1'/><value value='1000'/></item></HpPerLevel>
          <DamageDivideFactor value='200'/><ElementalBonusRate value='1'/><PhysicalBonusRate value='1'/>
          <UpdateInterval value='1'/>
          <RewardPerLevel><item>
            <Range value='(1,1)'/><FinishRewardId value='FinishR'/>
            <DamageRewards><item><key value='0'/><value value='DmgR'/></item></DamageRewards>
            <GuildRankRewards>
              <item><key value='1'/><value value='GuildR1'/></item>
              <item><key value='2'/><value value='GuildR2'/></item>
            </GuildRankRewards>
            <PlayerRankRewards><item><ConditionRange value='(1,10)'/><RewardId value='RankR'/></item></PlayerRankRewards>
            <PlayerRankPercentRewards><item><ConditionRange value='(0,100)'/><RewardId value='PctR'/></item></PlayerRankPercentRewards>
          </item></RewardPerLevel>
          <RewardItems>
            <item><key value='FinishR'/><value><key value='Item_Finish'/><value value='1'/></value></item>
            <item><key value='DmgR'/><value><key value='Item_Dmg'/><value value='1'/></value></item>
            <item><key value='GuildR1'/><value><key value='Item_Guild1'/><value value='2'/></value></item>
            <item><key value='GuildR2'/><value><key value='Item_Guild2'/><value value='1'/></value></item>
            <item><key value='RankR'/><value><key value='Item_Rank'/><value value='1'/></value></item>
            <item><key value='PctR'/><value><key value='Item_Pct'/><value value='1'/></value></item>
          </RewardItems>
        </WorldBossInfo></allm>
        """;
    return WorldBossXml.read(xml.getBytes(StandardCharsets.UTF_8));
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
