/* 【职责】验证 L017 10 线程残血 CAS 抢尾刀、排位快照冻结抗漂移、0xB3CB/0xE45A 并发与跨重启幂等及满包回滚。
 * 【上下游】调用 L017AtomicFinisherArbiter、L017RankSnapshotStore、L017IdempotentRewardLedger 与 RewardInventory。
 * 【不变量】尾刀胜出=1、荣耀播报=1、双通道并发各成功 1 次、跨重启 100% 拒发、零 SQLITE_BUSY、空库只读零建表。
 * 【修改指南】每项用例使用独立临时目录并自动清理；不得放宽并发线程数或幂等断言。
 */

package org.jfzr.expansion;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.expansion.l017.L017AtomicFinisherArbiter;
import org.jfzr.expansion.l017.L017AtomicFinisherArbiter.CombatArbitrationResult;
import org.jfzr.expansion.l017.L017AtomicFinisherArbiter.FinisherClaim;
import org.jfzr.expansion.l017.L017EffectiveContributionFilter_PR901;
import org.jfzr.expansion.l017.L017IdempotentRewardLedger;
import org.jfzr.expansion.l017.L017IdempotentRewardLedger.ClaimResult;
import org.jfzr.expansion.l017.L017IdempotentRewardLedger.RewardChannel;
import org.jfzr.expansion.l017.L017RankSnapshotStore;
import org.jfzr.expansion.l017.L017RankSnapshotStore.SnapshotEntry;
import org.jfzr.util.SlotKey;
import org.jfzr.world.zenithboss.WorldBossCatalog;
import org.jfzr.world.zenithboss.WorldBossService;

public final class L017ConcurrencyAndIdempotencyTest {
  private static final int THREADS = 10;

  private L017ConcurrencyAndIdempotencyTest() {}

  public static void main(String[] args) throws Exception {
    verifyTenThreadFinisherRaceAtPointOnePercentHp();
    verifyFrozenRankSnapshotImmuneToPostFreezeWrites();
    verifyTenThreadConcurrentReplayDamageAndRankChannels();
    verifyCrossRestartReplayIdempotency();
    verifyInventoryFullRollbackAndRetryAfterFreeingSlot();
    verifyEmptyDbReadOnlyQueriesCreateZeroTables();
    verifyFinisherConflictRollsBackInstanceWithoutSplitBrain();
    verifyTryClaimFinisherRejectsActiveAndExpiredInstances();
    verifyThreeChannelGuardsAndLargeDamageShareBps();
    System.out.println("PASS L017ConcurrencyAndIdempotencyTest: all 9 cases passed");
  }

  private static void verifyTenThreadFinisherRaceAtPointOnePercentHp() throws Exception {
    Path tmpDir = Files.createTempDirectory("l017-finisher-race-");
    try (Database db = openDb(tmpDir)) {
      WorldBossCatalog catalog = loadTestCatalog(tmpDir);
      seedAuthoritativeInventorySchema(db, 32);
      seedStandardItems(db);
      for (int i = 1; i <= THREADS; i++) {
        seedCharacter(db, 1000L + i, "Slayer_" + i);
      }

      Instant t0 = Instant.parse("2026-12-26T13:45:00Z");
      WorldBossService.ensureSchema(db);
      var inst = WorldBossService.spawnInstance(
          db, 0, 1, "Stage_WB", "Npc_WB", 100_000L, t0, t0.plusSeconds(300), t0);
      // Bring boss down to exactly 0.1% HP (100 / 100,000) before the 10-thread race.
      var preHit = WorldBossService.recordDamage(
          db, inst.instanceId(), 1001L, "Slayer_1", 10L, 1, 99_900L, t0.plusSeconds(5));
      check(preHit.applied() && preHit.remainingHp() == 100L, "boss must be at 0.1% HP (100)");

      AtomicInteger broadcastCount = new AtomicInteger();
      List<FinisherClaim> broadcasts = new CopyOnWriteArrayList<>();
      L017AtomicFinisherArbiter arbiter = new L017AtomicFinisherArbiter(claim -> {
        broadcastCount.incrementAndGet();
        broadcasts.add(claim);
      });

      CountDownLatch ready = new CountDownLatch(THREADS);
      CountDownLatch start = new CountDownLatch(1);
      ExecutorService pool = Executors.newFixedThreadPool(THREADS);
      List<Future<CombatArbitrationResult>> futures = new ArrayList<>();
      for (int i = 1; i <= THREADS; i++) {
        long charId = 1000L + i;
        String name = "Slayer_" + i;
        long guildId = (i <= 5) ? 10L : 20L;
        int classType = i;
        futures.add(pool.submit(() -> {
          ready.countDown();
          start.await();
          return arbiter.recordDamageAndArbitrate(
              db, inst.instanceId(), charId, name, guildId, classType, 500L, t0.plusSeconds(10));
        }));
      }
      ready.await();
      start.countDown();

      int winnerCount = 0;
      long winnerCharId = 0L;
      for (Future<CombatArbitrationResult> f : futures) {
        CombatArbitrationResult res = f.get();
        if (res.finisherWon()) {
          winnerCount++;
          winnerCharId = res.finisherClaim().orElseThrow().characterId();
        }
      }
      pool.shutdown();

      check(winnerCount == 1, "exactly 1 finisher winner expected, got " + winnerCount);
      check(broadcastCount.get() == 1, "GloryBroadcastHook must fire exactly once, got " + broadcastCount.get());
      check(broadcasts.size() == 1 && broadcasts.get(0).characterId() == winnerCharId,
          "broadcast claim must match winner");

      var dbFinisher = L017AtomicFinisherArbiter.findFinisher(db, inst.instanceId()).orElseThrow();
      check(dbFinisher.characterId() == winnerCharId, "persisted finisher must match winner");

      // All 10 players concurrently attempt to claim FINISHER_EASTER_EGG; only the 1 winner succeeds.
      int easterEggClaimed = 0;
      for (int i = 1; i <= THREADS; i++) {
        long charId = 1000L + i;
        ClaimResult eggRes = L017IdempotentRewardLedger.claimReward(
            db, inst.instanceId(), charId, RewardChannel.FINISHER_EASTER_EGG, catalog, t0.plusSeconds(15));
        if (eggRes.claimed()) {
          easterEggClaimed++;
          check(charId == winnerCharId, "only the unique finisher may claim easter egg");
        } else {
          check("not_finisher".equals(eggRes.reason()), "non-finisher must be rejected as not_finisher");
        }
      }
      check(easterEggClaimed == 1, "finisher easter egg must be granted exactly once");
      check(inventoryTotalCount(db, winnerCharId, "Item_WB_FinisherEgg") == 1,
          "winner inventory must hold exactly 1 finisher easter egg");
      System.out.println("Case 1 (10-thread 0.1% HP CAS finisher race + 1x broadcast + 1x easter egg): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyFrozenRankSnapshotImmuneToPostFreezeWrites() throws Exception {
    Path tmpDir = Files.createTempDirectory("l017-rank-snapshot-");
    try (Database db = openDb(tmpDir)) {
      WorldBossCatalog catalog = loadTestCatalog(tmpDir);
      seedAuthoritativeInventorySchema(db, 32);
      seedStandardItems(db);
      seedCharacter(db, 2001L, "Alpha");
      seedCharacter(db, 2002L, "Beta");
      seedCharacter(db, 2003L, "LowNoise");
      seedCharacter(db, 2004L, "PostFreezeIntruder");

      Instant t0 = Instant.parse("2026-12-26T13:45:00Z");
      WorldBossService.ensureSchema(db);
      var inst = WorldBossService.spawnInstance(
          db, 0, 1, "Stage_WB", "Npc_WB", 10_000L, t0, t0.plusSeconds(300), t0);
      L017AtomicFinisherArbiter arbiter = new L017AtomicFinisherArbiter();
      arbiter.recordDamageAndArbitrate(db, inst.instanceId(), 2003L, "LowNoise", 300L, 1, 50L, t0.plusSeconds(2));
      arbiter.recordDamageAndArbitrate(db, inst.instanceId(), 2002L, "Beta", 200L, 2, 3_950L, t0.plusSeconds(3));
      var kill = arbiter.recordDamageAndArbitrate(
          db, inst.instanceId(), 2001L, "Alpha", 100L, 1, 6_000L, t0.plusSeconds(4));
      check(kill.killedNow(), "boss must be killed");

      // Freeze with filter minPlayerDamage=100, minGuildDamage=100 (excludes LowNoise=50).
      L017EffectiveContributionFilter_PR901 filter = L017EffectiveContributionFilter_PR901.withMinDamage(100L, 100L);
      var freeze1 = L017RankSnapshotStore.freezeSnapshot(db, inst.instanceId(), filter, t0.plusSeconds(5));
      check(freeze1.frozenNow() && !freeze1.alreadyFrozen(), "first freeze must succeed");
      check(freeze1.meta().orElseThrow().totalIndividual() == 2, "LowNoise must be filtered out");
      check(freeze1.meta().orElseThrow().totalGuild() == 2, "2 effective guilds expected");

      // Inject post-freeze noise directly into wb_damage_log to simulate live-table drift.
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("INSERT INTO wb_damage_log VALUES(" + inst.instanceId()
            + ", 2004, 'PostFreezeIntruder', 999, 1, 999999, 1, " + t0.plusSeconds(20).toEpochMilli() + ")");
        st.execute("UPDATE wb_damage_log SET total_damage=1 WHERE instance_id="
            + inst.instanceId() + " AND character_id=2001");
      }

      // Second freeze call must be a no-op returning alreadyFrozen=true.
      var freeze2 = L017RankSnapshotStore.freezeSnapshot(db, inst.instanceId(), filter, t0.plusSeconds(25));
      check(!freeze2.frozenNow() && freeze2.alreadyFrozen(), "second freeze must be idempotent no-op");

      List<SnapshotEntry> indivBoard = L017RankSnapshotStore.individualLeaderboard(db, inst.instanceId(), 10);
      check(indivBoard.size() == 2, "frozen individual leaderboard must remain size 2");
      check(indivBoard.get(0).entityId() == 2001L && indivBoard.get(0).rank() == 1
          && indivBoard.get(0).totalDamage() == 6_000L, "Alpha must remain rank 1 with 6000 damage");
      check(indivBoard.get(1).entityId() == 2002L && indivBoard.get(1).rank() == 2, "Beta must remain rank 2");
      check(L017RankSnapshotStore.individualRank(db, inst.instanceId(), 2004L).isEmpty(),
          "post-freeze intruder must not appear in frozen snapshot");

      List<SnapshotEntry> guildBoard = L017RankSnapshotStore.guildLeaderboard(db, inst.instanceId(), 10);
      check(guildBoard.size() == 2 && guildBoard.get(0).entityId() == 100L,
          "guild 100 must remain rank 1 in frozen snapshot");

      // Claiming 0xE45A for Alpha must use frozen rank 1 + frozen guild rank 1, while intruder is rejected.
      ClaimResult alphaRank = L017IdempotentRewardLedger.claimReward(
          db, inst.instanceId(), 2001L, RewardChannel.RANK_SETTLEMENT, catalog, filter, t0.plusSeconds(30));
      check(alphaRank.claimed() && alphaRank.rank() == 1 && alphaRank.guildRank() == 1,
          "Alpha must receive frozen rank 1 and guild rank 1 reward");
      ClaimResult intruderRank = L017IdempotentRewardLedger.claimReward(
          db, inst.instanceId(), 2004L, RewardChannel.RANK_SETTLEMENT, catalog, filter, t0.plusSeconds(31));
      check(!intruderRank.claimed() && "no_contribution".equals(intruderRank.reason()),
          "post-freeze intruder must be rejected by frozen snapshot");
      System.out.println("Case 2 (frozen rank snapshot immune to post-freeze writes): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyTenThreadConcurrentReplayDamageAndRankChannels() throws Exception {
    Path tmpDir = Files.createTempDirectory("l017-dual-channel-replay-");
    try (Database db = openDb(tmpDir)) {
      WorldBossCatalog catalog = loadTestCatalog(tmpDir);
      seedAuthoritativeInventorySchema(db, 32);
      seedStandardItems(db);
      seedCharacter(db, 3001L, "HeroDual");

      Instant t0 = Instant.parse("2026-12-26T13:45:00Z");
      WorldBossService.ensureSchema(db);
      var inst = WorldBossService.spawnInstance(
          db, 0, 1, "Stage_WB", "Npc_WB", 10_000L, t0, t0.plusSeconds(300), t0);
      L017AtomicFinisherArbiter arbiter = new L017AtomicFinisherArbiter();
      arbiter.recordDamageAndArbitrate(
          db, inst.instanceId(), 3001L, "HeroDual", 77L, 1, 10_000L, t0.plusSeconds(5));
      L017RankSnapshotStore.freezeSnapshot(
          db, inst.instanceId(), L017EffectiveContributionFilter_PR901.defaultFilter(), t0.plusSeconds(6));

      // 10 threads replay 0xB3CB (DAMAGE_TIER) concurrently.
      int[] dmgCounts = runConcurrentClaims(
          db, inst.instanceId(), 3001L, RewardChannel.DAMAGE_TIER, catalog, t0.plusSeconds(10));
      check(dmgCounts[0] == 1 && dmgCounts[1] == THREADS - 1,
          "0xB3CB DAMAGE_TIER must succeed 1x and return already_claimed 9x");
      check(inventoryTotalCount(db, 3001L, "Item_WB_Damage") == 3,
          "damage reward item count must be exactly 3");

      // 10 threads replay 0xE45A (RANK_SETTLEMENT) concurrently for the SAME character.
      int[] rankCounts = runConcurrentClaims(
          db, inst.instanceId(), 3001L, RewardChannel.RANK_SETTLEMENT, catalog, t0.plusSeconds(12));
      check(rankCounts[0] == 1 && rankCounts[1] == THREADS - 1,
          "0xE45A RANK_SETTLEMENT must succeed 1x and return already_claimed 9x");
      check(inventoryTotalCount(db, 3001L, "Item_WB_Rank") == 2,
          "rank reward item count must be exactly 2");
      check(inventoryTotalCount(db, 3001L, "Item_WB_Guild") == 4,
          "guild rank reward item count must be exactly 4");

      Set<RewardChannel> claimed =
          L017IdempotentRewardLedger.claimedChannels(db, inst.instanceId(), 3001L);
      check(claimed.equals(Set.of(RewardChannel.DAMAGE_TIER, RewardChannel.RANK_SETTLEMENT)),
          "both channels must be independently recorded in ledger");
      System.out.println("Case 3 (10-thread concurrent replay on 0xB3CB & 0xE45A): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyCrossRestartReplayIdempotency() throws Exception {
    Path tmpDir = Files.createTempDirectory("l017-restart-replay-");
    try {
      WorldBossCatalog catalog = loadTestCatalog(tmpDir);
      Instant t0 = Instant.parse("2026-12-26T13:45:00Z");
      long instanceId;

      // Boot 1: kill boss, freeze snapshot, claim all 3 channels.
      try (Database db1 = openDb(tmpDir)) {
        seedAuthoritativeInventorySchema(db1, 32);
        seedStandardItems(db1);
        seedCharacter(db1, 4001L, "RestartHero");
        WorldBossService.ensureSchema(db1);
        var inst = WorldBossService.spawnInstance(
            db1, 0, 1, "Stage_WB", "Npc_WB", 5_000L, t0, t0.plusSeconds(300), t0);
        instanceId = inst.instanceId();

        L017AtomicFinisherArbiter arbiter1 = new L017AtomicFinisherArbiter();
        var kill = arbiter1.recordDamageAndArbitrate(
            db1, instanceId, 4001L, "RestartHero", 88L, 1, 5_000L, t0.plusSeconds(5));
        check(kill.finisherWon(), "boot1 finisher must win");
        L017RankSnapshotStore.freezeSnapshot(
            db1, instanceId, L017EffectiveContributionFilter_PR901.defaultFilter(), t0.plusSeconds(6));

        check(L017IdempotentRewardLedger.claimReward(
            db1, instanceId, 4001L, RewardChannel.DAMAGE_TIER, catalog, t0.plusSeconds(10)).claimed(),
            "boot1 DAMAGE_TIER must succeed");
        check(L017IdempotentRewardLedger.claimReward(
            db1, instanceId, 4001L, RewardChannel.RANK_SETTLEMENT, catalog, t0.plusSeconds(11)).claimed(),
            "boot1 RANK_SETTLEMENT must succeed");
        check(L017IdempotentRewardLedger.claimReward(
            db1, instanceId, 4001L, RewardChannel.FINISHER_EASTER_EGG, catalog, t0.plusSeconds(12)).claimed(),
            "boot1 FINISHER_EASTER_EGG must succeed");
      }

      // Boot 2: brand new Database + brand new L017AtomicFinisherArbiter (all in-memory state gone).
      try (Database db2 = openDb(tmpDir)) {
        AtomicInteger rebootBroadcasts = new AtomicInteger();
        L017AtomicFinisherArbiter arbiter2 =
            new L017AtomicFinisherArbiter(claim -> rebootBroadcasts.incrementAndGet());
        var reFinisher = arbiter2.tryClaimFinisher(
            db2, instanceId, 4001L, "RestartHero", 88L, 1, t0.plusSeconds(20));
        check(!reFinisher.won() && "already_claimed_db".equals(reFinisher.reason()),
            "cross-restart finisher arbitration must be blocked by SQLite primary key");
        check(rebootBroadcasts.get() == 0, "GloryBroadcastHook must not re-fire after restart");

        for (RewardChannel ch : RewardChannel.values()) {
          ClaimResult replay = L017IdempotentRewardLedger.claimReward(
              db2, instanceId, 4001L, ch, catalog, t0.plusSeconds(25));
          check(!replay.claimed() && replay.alreadyClaimed() && "already_claimed".equals(replay.reason()),
              "cross-restart replay on " + ch + " must return already_claimed");
        }
        check(inventoryTotalCount(db2, 4001L, "Item_WB_Damage") == 3, "damage item unchanged after restart");
        check(inventoryTotalCount(db2, 4001L, "Item_WB_Rank") == 2, "rank item unchanged after restart");
        check(inventoryTotalCount(db2, 4001L, "Item_WB_Guild") == 4, "guild item unchanged after restart");
        check(inventoryTotalCount(db2, 4001L, "Item_WB_FinisherEgg") == 1, "easter egg unchanged after restart");
      }
      System.out.println("Case 4 (cross-restart replay 100% idempotent rejection): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyInventoryFullRollbackAndRetryAfterFreeingSlot() throws Exception {
    Path tmpDir = Files.createTempDirectory("l017-full-rollback-");
    try (Database db = openDb(tmpDir)) {
      WorldBossCatalog catalog = loadTestCatalog(tmpDir);
      seedAuthoritativeInventorySchema(db, 4);
      seedStandardItems(db);
      seedCharacter(db, 5001L, "FullBagHero");

      // Fill all 4 slots in CONSUME_TAB (tab=1).
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        for (int slot = 0; slot < 4; slot++) {
          st.execute("INSERT INTO character_inventory("
              + "character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
              + "grade,durability,stack_count,equipped,tab) VALUES(5001,"
              + SlotKey.of(slot) + "," + slot + "," + (200 + slot) + ",0,'Filler_" + slot
              + "',9100,'LOW',0,1,0,1)");
        }
      }

      Instant t0 = Instant.parse("2026-12-26T13:45:00Z");
      WorldBossService.ensureSchema(db);
      var inst = WorldBossService.spawnInstance(
          db, 0, 1, "Stage_WB", "Npc_WB", 2_000L, t0, t0.plusSeconds(300), t0);
      L017AtomicFinisherArbiter arbiter = new L017AtomicFinisherArbiter();
      arbiter.recordDamageAndArbitrate(
          db, inst.instanceId(), 5001L, "FullBagHero", 0L, 1, 2_000L, t0.plusSeconds(5));

      ClaimResult fullRes = L017IdempotentRewardLedger.claimReward(
          db, inst.instanceId(), 5001L, RewardChannel.DAMAGE_TIER, catalog, t0.plusSeconds(10));
      check(!fullRes.claimed() && !fullRes.alreadyClaimed() && "inventory_full".equals(fullRes.reason()),
          "full inventory must return inventory_full");
      check(!L017IdempotentRewardLedger.hasClaimed(db, inst.instanceId(), 5001L, RewardChannel.DAMAGE_TIER),
          "ledger receipt must roll back on inventory_full");
      check(inventoryTotalCount(db, 5001L, "Item_WB_Damage") == 0,
          "no partial reward item on inventory_full");

      // Free 1 slot and retry.
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.executeUpdate("DELETE FROM character_inventory WHERE character_id=5001 AND slot_index=3");
      }
      ClaimResult retryRes = L017IdempotentRewardLedger.claimReward(
          db, inst.instanceId(), 5001L, RewardChannel.DAMAGE_TIER, catalog, t0.plusSeconds(15));
      check(retryRes.claimed() && !retryRes.alreadyClaimed() && "claimed".equals(retryRes.reason()),
          "retry after freeing 1 slot must succeed");
      check(L017IdempotentRewardLedger.hasClaimed(db, inst.instanceId(), 5001L, RewardChannel.DAMAGE_TIER),
          "ledger receipt must persist after retry");
      check(inventoryTotalCount(db, 5001L, "Item_WB_Damage") == 3,
          "reward item must be granted after freeing 1 slot");
      System.out.println("Case 5 (inventory full rollback & retry after freeing 1 slot): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyEmptyDbReadOnlyQueriesCreateZeroTables() throws Exception {
    Path tmpDir = Files.createTempDirectory("l017-empty-ro-");
    try (Database db = openDb(tmpDir)) {
      check(L017AtomicFinisherArbiter.findFinisher(db, 1L).isEmpty(), "empty finisher lookup");
      check(!L017RankSnapshotStore.isFrozen(db, 1L), "empty isFrozen lookup");
      check(L017RankSnapshotStore.individualLeaderboard(db, 1L, 10).isEmpty(), "empty indiv board");
      check(L017RankSnapshotStore.guildLeaderboard(db, 1L, 10).isEmpty(), "empty guild board");
      check(!L017IdempotentRewardLedger.hasClaimed(db, 1L, 101L, RewardChannel.DAMAGE_TIER),
          "empty hasClaimed lookup");
      check(L017IdempotentRewardLedger.claimedChannels(db, 1L, 101L).isEmpty(),
          "empty claimedChannels lookup");

      try (Connection conn = db.open();
          Statement st = conn.createStatement();
          ResultSet rs = st.executeQuery(
              "SELECT count(*) FROM sqlite_master WHERE type='table' AND name LIKE 'l017_%'")) {
        check(rs.next() && rs.getInt(1) == 0, "read-only queries on empty DB must create 0 L017 tables");
      }
      System.out.println("Case 6 (empty DB read-only queries create 0 tables): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyFinisherConflictRollsBackInstanceWithoutSplitBrain() throws Exception {
    Path tmpDir = Files.createTempDirectory("l017-finisher-split-brain-");
    try (Database db = openDb(tmpDir)) {
      Instant t0 = Instant.parse("2026-12-26T13:45:00Z");
      WorldBossService.ensureSchema(db);
      var inst = WorldBossService.spawnInstance(
          db, 0, 1, "Stage_WB", "Npc_WB", 10_000L, t0, t0.plusSeconds(300), t0);
      // 预插脏尾刀记录 (instanceId, charA=7001)，模拟跨表尾刀主键冲突场景。
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE IF NOT EXISTS l017_wb_finisher_claims ("
            + "instance_id INTEGER PRIMARY KEY,"
            + "character_id INTEGER NOT NULL CHECK(character_id > 0),"
            + "player_name TEXT NOT NULL DEFAULT '',"
            + "guild_id INTEGER NOT NULL DEFAULT 0,"
            + "class_type INTEGER NOT NULL DEFAULT 0,"
            + "killed_at INTEGER NOT NULL)");
        st.execute("INSERT INTO l017_wb_finisher_claims VALUES("
            + inst.instanceId() + ", 7001, 'CharA', 10, 1, " + t0.plusSeconds(2).getEpochSecond() + ")");
      }

      AtomicInteger broadcastCount = new AtomicInteger();
      L017AtomicFinisherArbiter arbiter =
          new L017AtomicFinisherArbiter(claim -> broadcastCount.incrementAndGet());
      CombatArbitrationResult res = arbiter.recordDamageAndArbitrate(
          db, inst.instanceId(), 7002L, "CharB", 20L, 2, 10_000L, t0.plusSeconds(5));
      check(!res.applied() && !res.killedNow() && !res.finisherWon()
          && "already_claimed_db".equals(res.reason()),
          "conflicting fatal hit must return already_claimed_db, got " + res);
      check(broadcastCount.get() == 0, "conflicting fatal hit must not fire GloryBroadcastHook");
      check(arbiter.cachedFinisherCharacterId(inst.instanceId()) == 7001L,
          "CAS cache must sync to existing finisher charA before tx close");

      try (Connection conn = db.open()) {
        var after = WorldBossService.findById(conn, inst.instanceId()).orElseThrow();
        check("ACTIVE".equals(after.status()),
            "wb_instances.status must roll back to ACTIVE, got " + after.status());
        check(after.finishCharacterId() != 7002L && after.finishCharacterId() == 0L,
            "wb_instances.finish_character_id must not be charB, got " + after.finishCharacterId());
        check(after.currentHp() == 10_000L,
            "wb_instances.current_hp must roll back to 10000, got " + after.currentHp());
      }
      System.out.println("Case 7 (finisher PK conflict rolls back wb_instances without split-brain): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyTryClaimFinisherRejectsActiveAndExpiredInstances() throws Exception {
    Path tmpDir = Files.createTempDirectory("l017-try-claim-guard-");
    try (Database db = openDb(tmpDir)) {
      Instant t0 = Instant.parse("2026-12-26T13:45:00Z");
      WorldBossService.ensureSchema(db);
      var activeInst = WorldBossService.spawnInstance(
          db, 0, 1, "Stage_WB", "Npc_WB", 10_000L, t0, t0.plusSeconds(300), t0);
      var expiredInst = WorldBossService.spawnInstance(
          db, 0, 1, "Stage_WB", "Npc_WB", 10_000L, t0.minusSeconds(600), t0.minusSeconds(300),
          t0.minusSeconds(600));
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.executeUpdate("UPDATE wb_instances SET status='EXPIRED' WHERE instance_id="
            + expiredInst.instanceId());
      }

      AtomicInteger broadcastCount = new AtomicInteger();
      L017AtomicFinisherArbiter arbiter =
          new L017AtomicFinisherArbiter(claim -> broadcastCount.incrementAndGet());

      var activeRes = arbiter.tryClaimFinisher(
          db, activeInst.instanceId(), 8001L, "EarlyGrabber", 1L, 1, t0.plusSeconds(5));
      check(!activeRes.won() && "not_killed".equals(activeRes.reason()),
          "tryClaimFinisher on ACTIVE instance must be rejected, got " + activeRes);
      check(arbiter.cachedFinisherCharacterId(activeInst.instanceId()) == 0L,
          "rejected ACTIVE tryClaimFinisher must release CAS lock");

      var expiredRes = arbiter.tryClaimFinisher(
          db, expiredInst.instanceId(), 8002L, "ExpiredGrabber", 1L, 1, t0.plusSeconds(5));
      check(!expiredRes.won() && "not_killed".equals(expiredRes.reason()),
          "tryClaimFinisher on EXPIRED instance must be rejected, got " + expiredRes);
      check(broadcastCount.get() == 0,
          "GloryBroadcastHook must fire 0 times for ACTIVE/EXPIRED rejections");
      check(L017AtomicFinisherArbiter.findFinisher(db, activeInst.instanceId()).isEmpty(),
          "ACTIVE instance must have no finisher claim row");
      check(L017AtomicFinisherArbiter.findFinisher(db, expiredInst.instanceId()).isEmpty(),
          "EXPIRED instance must have no finisher claim row");

      // 确认 CAS 锁未污染：ACTIVE 实例随后由合法玩家击杀仍可正常仲裁。
      var legitKill = arbiter.recordDamageAndArbitrate(
          db, activeInst.instanceId(), 8003L, "LegitFinisher", 1L, 1, 10_000L, t0.plusSeconds(10));
      check(legitKill.finisherWon() && broadcastCount.get() == 1,
          "legit kill after rejected tryClaimFinisher must succeed and broadcast once");
      System.out.println("Case 8 (tryClaimFinisher rejects ACTIVE & EXPIRED with 0 broadcasts): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyThreeChannelGuardsAndLargeDamageShareBps() throws Exception {
    Path tmpDir = Files.createTempDirectory("l017-three-channel-guards-");
    try (Database db = openDb(tmpDir)) {
      WorldBossCatalog catalog = loadTestCatalog(tmpDir);
      seedAuthoritativeInventorySchema(db, 32);
      seedStandardItems(db);
      seedCharacter(db, 9001L, "OldRoundHero");
      seedCharacter(db, 9002L, "LowDamageHero");
      seedCharacter(db, 9003L, "LegacyClaimHero");
      seedCharacter(db, 9004L, "LeechFinisher");

      Instant t0 = Instant.parse("2026-12-26T13:45:00Z");
      WorldBossService.ensureSchema(db);
      L017AtomicFinisherArbiter arbiter = new L017AtomicFinisherArbiter();

      // 1) 过期被新轮次覆盖的旧实例拒领（expired_window）
      var oldInst = WorldBossService.spawnInstance(
          db, 0, 1, "Stage_WB", "Npc_WB", 10_000L, t0, t0.plusSeconds(300), t0);
      arbiter.recordDamageAndArbitrate(
          db, oldInst.instanceId(), 9001L, "OldRoundHero", 1L, 1, 10_000L, t0.plusSeconds(5));
      WorldBossService.spawnInstance(
          db, 0, 1, "Stage_WB", "Npc_WB", 10_000L, t0.plusSeconds(600), t0.plusSeconds(900),
          t0.plusSeconds(600));
      ClaimResult supersededRes = L017IdempotentRewardLedger.claimReward(
          db, oldInst.instanceId(), 9001L, RewardChannel.DAMAGE_TIER, catalog, t0.plusSeconds(610));
      check(!supersededRes.claimed() && "expired_window".equals(supersededRes.reason()),
          "superseded instance must return expired_window, got " + supersededRes);

      // 2) 逃逸（EXPIRED）实例拒领尾刀彩蛋
      var escapedInst = WorldBossService.spawnInstance(
          db, 0, 1, "Stage_WB", "Npc_WB", 10_000L, t0.plusSeconds(1200), t0.plusSeconds(1500),
          t0.plusSeconds(1200));
      arbiter.recordDamageAndArbitrate(
          db, escapedInst.instanceId(), 9002L, "LowDamageHero", 1L, 1, 500L, t0.plusSeconds(1210));
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.executeUpdate("UPDATE wb_instances SET status='EXPIRED' WHERE instance_id="
            + escapedInst.instanceId());
      }
      ClaimResult escapedEgg = L017IdempotentRewardLedger.claimReward(
          db, escapedInst.instanceId(), 9002L, RewardChannel.FINISHER_EASTER_EGG,
          catalog, t0.plusSeconds(1510));
      check(!escapedEgg.claimed() && "not_killed".equals(escapedEgg.reason()),
          "EXPIRED instance must reject FINISHER_EASTER_EGG as not_killed, got " + escapedEgg);

      // 3) 伤害低于最低档位（5% < 10% 门槛 -> 空奖励）返回 empty_reward 且不写入 l017_wb_reward_ledger
      ClaimResult emptyDmg = L017IdempotentRewardLedger.claimReward(
          db, escapedInst.instanceId(), 9002L, RewardChannel.DAMAGE_TIER,
          catalog, t0.plusSeconds(1515));
      check(!emptyDmg.claimed() && !emptyDmg.alreadyClaimed() && "empty_reward".equals(emptyDmg.reason()),
          "sub-threshold damage must return empty_reward, got " + emptyDmg);
      check(!L017IdempotentRewardLedger.hasClaimed(
          db, escapedInst.instanceId(), 9002L, RewardChannel.DAMAGE_TIER),
          "empty_reward must NOT write a receipt into l017_wb_reward_ledger");

      // 4) 新轮次击杀：验证旧表 wb_reward_claims 互斥，以及未入有效贡献快照的尾刀者拒领彩蛋
      var latestInst = WorldBossService.spawnInstance(
          db, 0, 1, "Stage_WB", "Npc_WB", 10_000L, t0.plusSeconds(1800), t0.plusSeconds(2100),
          t0.plusSeconds(1800));
      arbiter.recordDamageAndArbitrate(
          db, latestInst.instanceId(), 9003L, "LegacyClaimHero", 10L, 1, 9_950L,
          t0.plusSeconds(1810));
      var leechKill = arbiter.recordDamageAndArbitrate(
          db, latestInst.instanceId(), 9004L, "LeechFinisher", 20L, 1, 50L,
          t0.plusSeconds(1815));
      check(leechKill.finisherWon(), "LeechFinisher dealt last 50 HP");

      // 反划水过滤门槛 minPlayerDamage=100 将 9004L（仅 50 伤害）排除出冻结快照
      L017EffectiveContributionFilter_PR901 strictFilter =
          L017EffectiveContributionFilter_PR901.withMinDamage(100L, 100L);
      ClaimResult leechEgg = L017IdempotentRewardLedger.claimReward(
          db, latestInst.instanceId(), 9004L, RewardChannel.FINISHER_EASTER_EGG,
          catalog, strictFilter, t0.plusSeconds(1820));
      check(!leechEgg.claimed() && "no_contribution".equals(leechEgg.reason()),
          "finisher filtered out of effective snapshot must be rejected, got " + leechEgg);

      // 模拟旧表 wb_reward_claims 已有 9003L 领取记录 -> 新账本 DAMAGE_TIER 与 RANK_SETTLEMENT 互斥拒领
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("INSERT INTO wb_reward_claims VALUES("
            + latestInst.instanceId() + ", 9003, 1, 0, 500, 'Item_WB_Damage:3', "
            + t0.plusSeconds(1825).getEpochSecond() + ")");
      }
      ClaimResult legacyDmg = L017IdempotentRewardLedger.claimReward(
          db, latestInst.instanceId(), 9003L, RewardChannel.DAMAGE_TIER,
          catalog, strictFilter, t0.plusSeconds(1830));
      check(!legacyDmg.claimed() && legacyDmg.alreadyClaimed()
          && "already_claimed".equals(legacyDmg.reason()),
          "DAMAGE_TIER must be blocked when wb_reward_claims already has record, got " + legacyDmg);
      ClaimResult legacyRank = L017IdempotentRewardLedger.claimReward(
          db, latestInst.instanceId(), 9003L, RewardChannel.RANK_SETTLEMENT,
          catalog, strictFilter, t0.plusSeconds(1831));
      check(!legacyRank.claimed() && legacyRank.alreadyClaimed()
          && "already_claimed".equals(legacyRank.reason()),
          "RANK_SETTLEMENT must be blocked when wb_reward_claims already has record, got " + legacyRank);

      // 5) 大伤害 computeShareBps 与快照冻结无溢出验证
      long halfMax = Long.MAX_VALUE / 2L;
      int halfBps = L017RankSnapshotStore.computeShareBps(halfMax, Long.MAX_VALUE);
      check(halfBps >= 0 && halfBps <= 10_000 && halfBps == 4_999,
          "computeShareBps(Long.MAX_VALUE/2, Long.MAX_VALUE) must be 4999, got " + halfBps);
      int exactHalfBps = L017RankSnapshotStore.computeShareBps(halfMax, halfMax * 2L);
      check(exactHalfBps == 5_000, "exact half share_bps must be 5000, got " + exactHalfBps);
      int fullBps = L017RankSnapshotStore.computeShareBps(Long.MAX_VALUE, Long.MAX_VALUE);
      check(fullBps == 10_000, "full share_bps must be 10000, got " + fullBps);

      var hugeInst = WorldBossService.spawnInstance(
          db, 0, 1, "Stage_WB", "Npc_WB", Long.MAX_VALUE, t0.plusSeconds(2400),
          t0.plusSeconds(2700), t0.plusSeconds(2400));
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.executeUpdate("UPDATE wb_instances SET status='KILLED', current_hp=0 WHERE instance_id="
            + hugeInst.instanceId());
        st.execute("INSERT INTO wb_damage_log VALUES(" + hugeInst.instanceId()
            + ", 9001, 'HugeA', 1, 1, " + halfMax + ", 10, " + t0.plusSeconds(2405).toEpochMilli() + ")");
        st.execute("INSERT INTO wb_damage_log VALUES(" + hugeInst.instanceId()
            + ", 9002, 'HugeB', 2, 1, " + halfMax + ", 10, " + t0.plusSeconds(2406).toEpochMilli() + ")");
      }
      var hugeFreeze = L017RankSnapshotStore.freezeSnapshot(
          db, hugeInst.instanceId(), L017EffectiveContributionFilter_PR901.defaultFilter(),
          t0.plusSeconds(2410));
      check(hugeFreeze.frozenNow(), "huge damage snapshot freeze must succeed");
      List<SnapshotEntry> hugeBoard =
          L017RankSnapshotStore.individualLeaderboard(db, hugeInst.instanceId(), 10);
      check(hugeBoard.size() == 2, "huge damage leaderboard size must be 2");
      for (SnapshotEntry entry : hugeBoard) {
        check(entry.shareBps() == 5_000,
            "huge damage snapshot share_bps must be 5000 without overflow, got " + entry.shareBps());
      }
      System.out.println("Case 9 (three-channel guards + legacy mutex + large-damage share_bps): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static int[] runConcurrentClaims(
      Database db,
      long instanceId,
      long characterId,
      RewardChannel channel,
      WorldBossCatalog catalog,
      Instant now)
      throws Exception {
    CountDownLatch ready = new CountDownLatch(THREADS);
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    List<Future<ClaimResult>> futures = new ArrayList<>();
    for (int i = 0; i < THREADS; i++) {
      futures.add(pool.submit(() -> {
        ready.countDown();
        start.await();
        return L017IdempotentRewardLedger.claimReward(db, instanceId, characterId, channel, catalog, now);
      }));
    }
    ready.await();
    start.countDown();
    int claimed = 0;
    int already = 0;
    for (Future<ClaimResult> f : futures) {
      ClaimResult res = f.get();
      if (res.claimed()) {
        claimed++;
      } else if (res.alreadyClaimed() && "already_claimed".equals(res.reason())) {
        already++;
      } else {
        throw new AssertionError("Unexpected claim result: " + res);
      }
    }
    pool.shutdown();
    return new int[] {claimed, already};
  }

  private static Database openDb(Path tmpDir) {
    return new Database(
        tmpDir.resolve("l017.db").toString(),
        new SoloBalance(true, 0, 0, 0, 1, 150, 0));
  }

  private static void seedAuthoritativeInventorySchema(Database db, int slotSize)
      throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
          + " name TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 60)");
      st.execute("CREATE TABLE character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, " + slotSize
          + ", 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES"
          + "('CONSUME_TAB', 1, 'ROLE'), ('JEWEL_TAB', 2, 'ROLE'), ('MATERIAL_TAB', 3, 'ROLE')");
      st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
          + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT,"
          + " EquipInfo_MaxDurability REAL)");
      st.execute("CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
          + " item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
          + " item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT DEFAULT 'LOW',"
          + " durability REAL NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1,"
          + " equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0,"
          + " option_choice TEXT)");
    }
  }

  private static void seedCharacter(Database db, long characterId, String name) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO game_character VALUES(?, 1, ?, 75)")) {
      ps.setLong(1, characterId);
      ps.setString(2, name);
      ps.executeUpdate();
    }
  }

  private static void seedStandardItems(Database db) throws SQLException {
    seedItem(db, 6101L, "Item_WB_Damage", "CONSUME_TAB", 99, 0, "HIGH");
    seedItem(db, 6102L, "Item_WB_Rank", "MATERIAL_TAB", 99, 0, "RARE");
    seedItem(db, 6103L, "Item_WB_Guild", "JEWEL_TAB", 99, 0, "RARE");
    seedItem(db, 6104L, "Item_WB_FinisherEgg", "CONSUME_TAB", 99, 0, "LEGEND");
    seedItem(db, 6105L, "Item_WB_Pct", "MATERIAL_TAB", 99, 0, "HIGH");
  }

  private static void seedItem(
      Database db, long rowId, String id, String tabCode,
      int maxStack, int maxPossession, String grade) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("INSERT INTO ItemInfo VALUES(?,?,?,?,?,?,0)")) {
      ps.setLong(1, rowId);
      ps.setString(2, id);
      ps.setString(3, tabCode);
      ps.setInt(4, maxStack);
      ps.setInt(5, maxPossession);
      ps.setString(6, grade);
      ps.executeUpdate();
    }
  }

  private static int inventoryTotalCount(Database db, long characterId, String itemId)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory"
                + " WHERE character_id=? AND item_id=?")) {
      ps.setLong(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static WorldBossCatalog loadTestCatalog(Path tmpDir) throws Exception {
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
            <Name value='s'/><Cautions value='s'/><StageId value='Stage_WB'/><NpcId value='Npc_WB'/>
            <BackImagePath value=''/><BossImagePath value=''/>
          </value></item></BossList>
          <HpPerLevel><item><key value='1'/><value value='100000'/></item></HpPerLevel>
          <DamageDivideFactor value='200'/><ElementalBonusRate value='1'/><PhysicalBonusRate value='1'/>
          <UpdateInterval value='1'/>
          <RewardPerLevel><item>
            <Range value='(1,1)'/><FinishRewardId value='FinishR'/>
            <DamageRewards><item><key value='10'/><value value='DmgR'/></item></DamageRewards>
            <GuildRankRewards><item><key value='1'/><value value='GuildR'/></item></GuildRankRewards>
            <PlayerRankRewards><item><ConditionRange value='(1,10)'/><RewardId value='RankR'/></item></PlayerRankRewards>
            <PlayerRankPercentRewards><item><ConditionRange value='(0,100)'/><RewardId value='PctR'/></item></PlayerRankPercentRewards>
          </item></RewardPerLevel>
          <RewardItems>
            <item><key value='FinishR'/><value><key value='Item_WB_FinisherEgg'/><value value='1'/></value></item>
            <item><key value='DmgR'/><value><key value='Item_WB_Damage'/><value value='3'/></value></item>
            <item><key value='RankR'/><value><key value='Item_WB_Rank'/><value value='2'/></value></item>
            <item><key value='GuildR'/><value><key value='Item_WB_Guild'/><value value='4'/></value></item>
            <item><key value='PctR'/><value><key value='Item_WB_Pct'/><value value='1'/></value></item>
          </RewardItems>
        </WorldBossInfo></allm>
        """;
    Path xmlPath = tmpDir.resolve("Common/Database/WorldBossInfo_CN.xml");
    Files.createDirectories(xmlPath.getParent());
    Files.writeString(xmlPath, xml, StandardCharsets.UTF_8);
    return WorldBossCatalog.load(tmpDir).orElseThrow();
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
