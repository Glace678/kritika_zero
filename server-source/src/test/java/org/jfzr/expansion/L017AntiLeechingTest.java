/* 【职责】验证 L017 世界领主反划水门控：50 小号红队混战拒发、有效参战分母清洗、单人达标/一击豁免及边界值。
 * 【上下游】使用隔离临时 SQLite 库与 WorldBossCatalog.load，端到端调用 WorldBossService 与 L017 三组件。
 * 【不变量】划水小号 100% 拒发且 wb_reward_claims 零残留，有效分母不受稀释，空库只读零建表。
 * 【修改指南】每项用例使用独立临时目录并自动清理；不得放宽断言或改动原版 WorldBossCatalog。
 */

package org.jfzr.expansion;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.expansion.l017.L017AntiLeechEligibilityGate;
import org.jfzr.expansion.l017.L017EffectiveContributionFilter;
import org.jfzr.expansion.l017.L017GatedRewardClaimService;
import org.jfzr.world.zenithboss.WorldBossCatalog;
import org.jfzr.world.zenithboss.WorldBossQueries;
import org.jfzr.world.zenithboss.WorldBossService;

public final class L017AntiLeechingTest {
  private L017AntiLeechingTest() {}

  public static void main(String[] args) throws Exception {
    verifyRedTeamFiftyAltsAndFiveNormalPlayers();
    verifySoloNormalAndOneShotKillExemption();
    verifyBoundaryValuesAndClamping();
    verifyEmptyDatabaseReadOnlyInvariant();
    verifyConcurrentGatedClaimWithBusyWait();
    System.out.println("PASS L017AntiLeechingTest: all 5 suites verified");
  }

  private static void verifyRedTeamFiftyAltsAndFiveNormalPlayers() throws Exception {
    Path tmpDir = Files.createTempDirectory("l017-redteam-");
    try (Database db = openDb(tmpDir)) {
      WorldBossCatalog catalog = loadCatalog(tmpDir);
      seedInventorySchema(db, 1060, 32);
      Instant t0 = Instant.parse("2026-12-28T12:00:00Z");
      long maxHp = 10_000_000L;
      var inst = WorldBossService.spawnInstance(
          db, 0, 1, "S_WB", "N_WB", maxHp, t0, t0.plusSeconds(600), t0);
      long instanceId = inst.instanceId();

      // 50 leecher alts each deal 1 damage (guild 999 for first 25, guild 0 for rest).
      for (int i = 1; i <= 50; i++) {
        long altId = 1000L + i;
        long guildId = i <= 25 ? 999L : 0L;
        hit(db, instanceId, altId, "Alt_" + i, guildId, 1L, t0.plusSeconds(i));
      }

      // 5 normal players each land 4 valid hits; total normal damage = 9,999,950 -> boss killed.
      long[] normalDamages = {4_000_000L, 3_000_000L, 1_500_000L, 1_000_000L, 499_950L};
      long[] normalGuilds = {10L, 10L, 20L, 20L, 20L};
      for (int idx = 0; idx < normalDamages.length; idx++) {
        long charId = idx + 1L;
        hitMulti(db, instanceId, charId, "Hero_" + charId, normalGuilds[idx],
            normalDamages[idx], 4, t0.plusSeconds(60 + idx * 10L));
      }

      var snap = L017EffectiveContributionFilter.snapshot(db, instanceId).orElseThrow();
      check(snap.rawContributorCount() == 55L,
          "rawContributorCount must be 55, got " + snap.rawContributorCount());
      check(snap.effectiveContributorCount() == 5L,
          "effectiveContributorCount must be 5 (not 55), got " + snap.effectiveContributorCount());
      check(snap.filteredOutCount() == 50L,
          "filteredOutCount must be 50, got " + snap.filteredOutCount());
      check(snap.effectiveGuildRankOf(999L) == 0,
          "leech-only guild 999 must be excluded from effective guild ranks");
      check(snap.effectiveGuildRankOf(10L) == 1 && snap.effectiveGuildRankOf(20L) == 2,
          "effective guild ranks must be guild 10 (#1) and guild 20 (#2)");

      // Verify clean percentiles: 1, 21, 41, 61, 81 (NOT diluted to 1, 2, 4, 6, 8).
      int[] expectedPct = {1, 21, 41, 61, 81};
      for (int idx = 0; idx < 5; idx++) {
        long charId = idx + 1L;
        check(snap.effectiveRankOf(charId) == idx + 1, "rank for Hero_" + charId);
        check(snap.effectivePercentileOf(charId) == expectedPct[idx],
            "percentile for Hero_" + charId + " expected " + expectedPct[idx]
                + " got " + snap.effectivePercentileOf(charId));
      }

      // All 50 leecher alts must be rejected with ERR_INSUFFICIENT_CONTRIBUTION and zero receipts.
      Instant claimTime = t0.plusSeconds(200);
      for (int i = 1; i <= 50; i++) {
        long altId = 1000L + i;
        var res = L017GatedRewardClaimService.claimReward(db, instanceId, altId, catalog, claimTime);
        check(!res.claimed() && !res.alreadyClaimed(), "alt " + altId + " must not claim");
        check(L017AntiLeechEligibilityGate.REASON_INSUFFICIENT_CONTRIBUTION.equals(res.reason()),
            "alt " + altId + " must return insufficient_contribution, got " + res.reason());
        check(L017AntiLeechEligibilityGate.mapClaimErrorCode(res.reason())
            == L017AntiLeechEligibilityGate.ERR_INSUFFICIENT_CONTRIBUTION,
            "alt error code must map to ERR_INSUFFICIENT_CONTRIBUTION");
        check(res.items().isEmpty() && res.rewardPoints() == 0, "alt must get zero items/points");
        check(claimCount(db, instanceId, altId) == 0, "alt must not leave wb_reward_claims row");
        check(inventoryTotalRows(db, altId) == 0, "alt must receive zero inventory items");
      }

      // All 5 normal players claim full catalog rewards with clean percentile bands.
      var p1 = L017GatedRewardClaimService.claimReward(db, instanceId, 1L, catalog, claimTime);
      var p2 = L017GatedRewardClaimService.claimReward(db, instanceId, 2L, catalog, claimTime);
      var p5 = L017GatedRewardClaimService.claimReward(db, instanceId, 5L, catalog, claimTime);
      check(p1.claimed() && p1.rank() == 1 && hasItem(p1.items(), "Item_PctTop20")
          && hasItem(p1.items(), "Item_Rank1") && hasItem(p1.items(), "Item_Guild1")
          && hasItem(p1.items(), "Item_Dmg20"), "Hero_1 must get top-20% + rank1 + guild1 + dmg20");
      check(p2.claimed() && p2.rank() == 2 && hasItem(p2.items(), "Item_PctMid50")
          && !hasItem(p2.items(), "Item_PctTop20"),
          "Hero_2 (21%) must get Mid50 percentile band instead of diluted Top20: " + p2.items());
      check(p5.claimed() && p5.rank() == 5 && hasItem(p5.items(), "Item_Finish")
          && hasItem(p5.items(), "Item_PctLow100") && hasItem(p5.items(), "Item_Guild2"),
          "Hero_5 (81%, finisher) must get Finish + Low100 + Guild2: " + p5.items());
      for (long charId = 3L; charId <= 4L; charId++) {
        var mid = L017GatedRewardClaimService.claimReward(db, instanceId, charId, catalog, claimTime);
        check(mid.claimed(), "Hero_" + charId + " must claim successfully");
      }
      check(totalClaimsForInstance(db, instanceId) == 5,
          "only 5 normal players should have wb_reward_claims rows");
      System.out.println("Suite 1 (50 alts vs 5 normal players + clean denominator): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifySoloNormalAndOneShotKillExemption() throws Exception {
    Path tmpDir = Files.createTempDirectory("l017-solo-");
    try (Database db = openDb(tmpDir)) {
      WorldBossCatalog catalog = loadCatalog(tmpDir);
      seedInventorySchema(db, 10, 32);
      Instant t0 = Instant.parse("2026-12-28T14:00:00Z");

      // (a) Solo player multi-hit kill
      var instA = WorldBossService.spawnInstance(
          db, 0, 1, "S1", "N1", 100_000L, t0, t0.plusSeconds(300), t0);
      hitMulti(db, instA.instanceId(), 1L, "SoloMulti", 10L, 100_000L, 4, t0.plusSeconds(10));
      var resA = L017GatedRewardClaimService.claimReward(
          db, instA.instanceId(), 1L, catalog, t0.plusSeconds(40));
      check(resA.claimed() && resA.rank() == 1 && hasItem(resA.items(), "Item_Finish")
          && hasItem(resA.items(), "Item_Dmg20") && hasItem(resA.items(), "Item_PctTop20"),
          "solo multi-hit player must receive full rewards: " + resA.items());
      var dupA = L017GatedRewardClaimService.claimReward(
          db, instA.instanceId(), 1L, catalog, t0.plusSeconds(45));
      check(!dupA.claimed() && dupA.alreadyClaimed() && "already_claimed".equals(dupA.reason()),
          "duplicate solo claim must return already_claimed");

      // (b) Solo one-shot kill (1 hit = 100% maxHp) exempted from minValidHits=3
      Instant t1 = t0.plusSeconds(400);
      var instB = WorldBossService.spawnInstance(
          db, 0, 1, "S2", "N2", 100_000L, t1, t1.plusSeconds(300), t1);
      hit(db, instB.instanceId(), 2L, "SoloOneShot", 0L, 100_000L, t1.plusSeconds(5));
      try (Connection conn = db.open()) {
        var dec = L017EffectiveContributionFilter.evaluateCharacter(
            conn, instB.instanceId(), 2L, L017AntiLeechEligibilityGate.DEFAULT);
        check(dec.eligible() && dec.soloFinishExempt(),
            "solo one-shot kill must pass with soloFinishExempt=true");
      }
      var resB = L017GatedRewardClaimService.claimReward(
          db, instB.instanceId(), 2L, catalog, t1.plusSeconds(20));
      check(resB.claimed() && hasItem(resB.items(), "Item_Finish")
          && hasItem(resB.items(), "Item_Dmg20"), "solo one-shot must claim full rewards");

      // (c) Leecher steals 1-HP finishing blow: MUST still be rejected because damage < requiredDamage
      Instant t2 = t1.plusSeconds(400);
      var instC = WorldBossService.spawnInstance(
          db, 0, 1, "S3", "N3", 100_000L, t2, t2.plusSeconds(300), t2);
      hitMulti(db, instC.instanceId(), 3L, "RealCarry", 0L, 99_999L, 3, t2.plusSeconds(5));
      hit(db, instC.instanceId(), 4L, "LastHitLeech", 0L, 1L, t2.plusSeconds(10));
      var leechClaim = L017GatedRewardClaimService.claimReward(
          db, instC.instanceId(), 4L, catalog, t2.plusSeconds(20));
      check(!leechClaim.claimed()
          && L017AntiLeechEligibilityGate.REASON_INSUFFICIENT_CONTRIBUTION.equals(leechClaim.reason()),
          "1-HP finisher leecher must still be rejected");
      check(claimCount(db, instC.instanceId(), 4L) == 0, "1-HP finisher must not write claim row");
      var carryClaim = L017GatedRewardClaimService.claimReward(
          db, instC.instanceId(), 3L, catalog, t2.plusSeconds(25));
      check(carryClaim.claimed() && carryClaim.rank() == 1, "RealCarry must claim rank 1");
      System.out.println("Suite 2 (solo normal, one-shot exemption & 1-HP finisher rejection): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyBoundaryValuesAndClamping() throws Exception {
    L017AntiLeechEligibilityGate gate = L017AntiLeechEligibilityGate.DEFAULT;

    // 10_000_000 maxHp -> requiredDamage = max(1000, 10_000) = 10_000
    long bigHp = 10_000_000L;
    check(gate.requiredDamage(bigHp) == 10_000L, "requiredDamage for 10M HP must be 10000");
    check(!gate.evaluate(bigHp, 9_999L, 3, false).eligible(), "9999 dmg (< 10000) must fail");
    check(gate.evaluate(bigHp, 10_000L, 3, false).eligible(), "10000 dmg + 3 hits must pass");
    check(!gate.evaluate(bigHp, 10_000L, 2, false).eligible(), "10000 dmg + 2 hits (!finisher) must fail");
    check(gate.evaluate(bigHp, 10_000L, 2, true).eligible(), "10000 dmg + 2 hits (finisher) must pass");
    check(gate.evaluate(bigHp, 0L, 0, false).errorCode() == WorldBossQueries.ERR_NO_CONTRIBUTION,
        "0 damage must map to ERR_NO_CONTRIBUTION");

    // Small maxHp clamping: Math.min(1000, Math.max(2, maxHp / 100))
    check(gate.requiredDamage(100L) == 2L, "maxHp=100 must clamp requiredDamage to 2");
    check(!gate.evaluate(100L, 1L, 3, false).eligible(), "1 dmg on 100 HP boss must fail");
    check(gate.evaluate(100L, 2L, 3, false).eligible(), "2 dmg + 3 hits on 100 HP boss must pass");
    check(gate.requiredDamage(1_000L) == 10L, "maxHp=1000 must clamp requiredDamage to 10");
    check(!gate.evaluate(1_000L, 9L, 3, false).eligible(), "9 dmg on 1000 HP boss must fail");
    check(gate.evaluate(1_000L, 10L, 3, false).eligible(), "10 dmg + 3 hits on 1000 HP boss must pass");

    // Huge maxHp = 1e15: no long overflow (0.1% = 1e12)
    long hugeHp = 1_000_000_000_000_000L;
    check(gate.requiredDamage(hugeHp) == 1_000_000_000_000L,
        "maxHp=1e15 must yield 1e12 without overflow");
    check(!gate.evaluate(hugeHp, 999_999_999_999L, 5, false).eligible(), "1e12 - 1 must fail");
    check(gate.evaluate(hugeHp, 1_000_000_000_000L, 3, false).eligible(), "1e12 + 3 hits must pass");

    // End-to-end DB boundary claim: exact threshold vs threshold - 1
    Path tmpDir = Files.createTempDirectory("l017-boundary-");
    try (Database db = openDb(tmpDir)) {
      WorldBossCatalog catalog = loadCatalog(tmpDir);
      seedInventorySchema(db, 10, 32);
      Instant t0 = Instant.parse("2026-12-28T16:00:00Z");
      var inst = WorldBossService.spawnInstance(
          db, 0, 1, "SB", "NB", 10_000_000L, t0, t0.plusSeconds(300), t0);
      long id = inst.instanceId();
      hitMulti(db, id, 1L, "BelowDmg", 0L, 9_999L, 3, t0.plusSeconds(5));
      hitMulti(db, id, 2L, "ExactDmg", 0L, 10_000L, 3, t0.plusSeconds(10));
      hitMulti(db, id, 3L, "BelowHits", 0L, 50_000L, 2, t0.plusSeconds(15));
      hitMulti(db, id, 4L, "Finisher", 0L, 9_930_001L, 3, t0.plusSeconds(20));

      var snap = L017EffectiveContributionFilter.snapshot(db, id).orElseThrow();
      check(snap.effectiveContributorCount() == 2L,
          "only ExactDmg and Finisher should qualify, got " + snap.effectiveContributorCount());
      Instant claimAt = t0.plusSeconds(40);
      check(!L017GatedRewardClaimService.claimReward(db, id, 1L, catalog, claimAt).claimed(),
          "BelowDmg must be rejected");
      check(!L017GatedRewardClaimService.claimReward(db, id, 3L, catalog, claimAt).claimed(),
          "BelowHits must be rejected");
      check(L017GatedRewardClaimService.claimReward(db, id, 2L, catalog, claimAt).claimed(),
          "ExactDmg must be accepted");
      check(L017GatedRewardClaimService.claimReward(db, id, 4L, catalog, claimAt).claimed(),
          "Finisher must be accepted");
      System.out.println("Suite 3 (boundary values, small/huge HP clamp & DB parity): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyEmptyDatabaseReadOnlyInvariant() throws Exception {
    Path tmpDir = Files.createTempDirectory("l017-empty-");
    try (Database db = openDb(tmpDir)) {
      var snap = L017EffectiveContributionFilter.snapshot(db, 1L);
      check(snap.isEmpty(), "empty DB snapshot must be empty");
      try (Connection conn = db.open();
          var ps = conn.prepareStatement(
              "SELECT count(*) FROM sqlite_master WHERE type='table' AND name LIKE 'wb_%'");
          var rs = ps.executeQuery()) {
        check(rs.next() && rs.getInt(1) == 0, "read-only snapshot must not create wb_* tables");
      }
      System.out.println("Suite 4 (empty DB zero-write invariant): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyConcurrentGatedClaimWithBusyWait() throws Exception {
    Path tmpDir = Files.createTempDirectory("l017-gated-concurrent-");
    try (Database db = openDb(tmpDir)) {
      WorldBossCatalog catalog = loadCatalog(tmpDir);
      seedInventorySchema(db, 10, 32);
      Instant t0 = Instant.parse("2026-12-28T18:00:00Z");
      var inst = WorldBossService.spawnInstance(
          db, 0, 1, "S_WB", "N_WB", 10_000_000L, t0, t0.plusSeconds(600), t0);
      long instanceId = inst.instanceId();
      long[] damages = {4_000_000L, 3_000_000L, 1_500_000L, 1_000_000L, 500_000L};
      for (int i = 0; i < damages.length; i++) {
        hitMulti(db, instanceId, i + 1L, "Hero_" + (i + 1), 10L, damages[i], 4, t0.plusSeconds(10 + i));
      }
      int threads = 10;
      CountDownLatch ready = new CountDownLatch(threads);
      CountDownLatch start = new CountDownLatch(1);
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      List<Future<WorldBossService.RewardClaimResult>> futures = new ArrayList<>();
      Instant claimAt = t0.plusSeconds(60);
      for (int t = 0; t < threads; t++) {
        long charId = 1L + (t % 5);
        futures.add(pool.submit(() -> {
          ready.countDown();
          start.await();
          return L017GatedRewardClaimService.claimReward(db, instanceId, charId, catalog, claimAt);
        }));
      }
      ready.await();
      start.countDown();
      int claimed = 0;
      int already = 0;
      for (var f : futures) {
        var res = f.get();
        if (res.claimed()) {
          claimed++;
        } else if (res.alreadyClaimed() && "already_claimed".equals(res.reason())) {
          already++;
        } else {
          throw new AssertionError("Unexpected gated claim result: " + res);
        }
      }
      pool.shutdown();
      check(claimed == 5 && already == 5, "10-thread gated claim must yield 5 claimed + 5 already_claimed");
      check(totalClaimsForInstance(db, instanceId) == 5, "wb_reward_claims must contain exactly 5 rows");
      System.out.println("Suite 5 (10-thread concurrent gated claim with 5s busy-wait): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void hit(
      Database db, long instanceId, long charId, String name, long guildId, long dmg, Instant now)
      throws SQLException {
    var res = WorldBossService.recordDamage(db, instanceId, charId, name, guildId, 1, dmg, now);
    check(res.applied() && res.appliedDamage() == dmg, "damage applied for " + name);
  }

  private static void hitMulti(
      Database db, long instanceId, long charId, String name, long guildId,
      long totalDmg, int hits, Instant start) throws SQLException {
    long perHit = totalDmg / hits;
    long remainder = totalDmg - perHit * hits;
    for (int i = 0; i < hits; i++) {
      long dmg = i == hits - 1 ? perHit + remainder : perHit;
      hit(db, instanceId, charId, name, guildId, dmg, start.plusMillis(i * 100L));
    }
  }

  private static Database openDb(Path tmpDir) {
    return new Database(tmpDir.resolve("l017.db").toString(),
        new SoloBalance(true, 0, 0, 0, 1, 150, 0));
  }

  private static WorldBossCatalog loadCatalog(Path tmpDir) throws Exception {
    Path xmlPath = tmpDir.resolve("Common/Database/WorldBossInfo_CN.xml");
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
            <Name value='s'/><Cautions value='s'/><StageId value='S_WB'/><NpcId value='N_WB'/>
            <BackImagePath value=''/><BossImagePath value=''/>
          </value></item></BossList>
          <HpPerLevel><item><key value='1'/><value value='10000000'/></item></HpPerLevel>
          <DamageDivideFactor value='200'/><ElementalBonusRate value='1'/><PhysicalBonusRate value='1'/>
          <UpdateInterval value='1'/>
          <RewardPerLevel><item>
            <Range value='(1,1)'/><FinishRewardId value='FinishR'/>
            <DamageRewards>
              <item><key value='0'/><value value='Dmg0R'/></item>
              <item><key value='20'/><value value='Dmg20R'/></item>
            </DamageRewards>
            <GuildRankRewards>
              <item><key value='1'/><value value='Guild1R'/></item>
              <item><key value='2'/><value value='Guild2R'/></item>
            </GuildRankRewards>
            <PlayerRankRewards>
              <item><ConditionRange value='(1,1)'/><RewardId value='Rank1R'/></item>
              <item><ConditionRange value='(2,10)'/><RewardId value='Rank5R'/></item>
            </PlayerRankRewards>
            <PlayerRankPercentRewards>
              <item><ConditionRange value='(0,20)'/><RewardId value='PctTop20R'/></item>
              <item><ConditionRange value='(21,50)'/><RewardId value='PctMid50R'/></item>
              <item><ConditionRange value='(51,100)'/><RewardId value='PctLow100R'/></item>
            </PlayerRankPercentRewards>
          </item></RewardPerLevel>
          <RewardItems>
            <item><key value='FinishR'/><value><key value='Item_Finish'/><value value='1'/></value></item>
            <item><key value='Dmg0R'/><value><key value='Item_Dmg0'/><value value='1'/></value></item>
            <item><key value='Dmg20R'/><value><key value='Item_Dmg20'/><value value='2'/></value></item>
            <item><key value='Guild1R'/><value><key value='Item_Guild1'/><value value='2'/></value></item>
            <item><key value='Guild2R'/><value><key value='Item_Guild2'/><value value='1'/></value></item>
            <item><key value='Rank1R'/><value><key value='Item_Rank1'/><value value='3'/></value></item>
            <item><key value='Rank5R'/><value><key value='Item_RankTop5'/><value value='1'/></value></item>
            <item><key value='PctTop20R'/><value><key value='Item_PctTop20'/><value value='2'/></value></item>
            <item><key value='PctMid50R'/><value><key value='Item_PctMid50'/><value value='1'/></value></item>
            <item><key value='PctLow100R'/><value><key value='Item_PctLow100'/><value value='1'/></value></item>
          </RewardItems>
        </WorldBossInfo></allm>
        """;
    Files.writeString(xmlPath, xml, StandardCharsets.UTF_8);
    return WorldBossCatalog.load(tmpDir).orElseThrow();
  }

  private static void seedInventorySchema(Database db, int maxCharId, int slotSize)
      throws SQLException {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
          + " name TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 60)");
      st.execute("CREATE TABLE character_inventory_expansion("
          + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE InventoryExtendLevelInfo("
          + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, " + slotSize
          + ", 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
          + " MaxStackCount INTEGER, MaxPossessionLimit INTEGER, Grade TEXT,"
          + " EquipInfo_MaxDurability REAL)");
      st.execute("INSERT INTO ItemInfo VALUES"
          + "(601,'Item_Finish','CONSUME_TAB',99,0,'HIGH',0),"
          + "(602,'Item_Dmg0','CONSUME_TAB',99,0,'HIGH',0),"
          + "(603,'Item_Dmg20','CONSUME_TAB',99,0,'HIGH',0),"
          + "(604,'Item_Guild1','CONSUME_TAB',99,0,'HIGH',0),"
          + "(605,'Item_Guild2','CONSUME_TAB',99,0,'HIGH',0),"
          + "(606,'Item_Rank1','CONSUME_TAB',99,0,'HIGH',0),"
          + "(607,'Item_RankTop5','CONSUME_TAB',99,0,'HIGH',0),"
          + "(608,'Item_PctTop20','CONSUME_TAB',99,0,'HIGH',0),"
          + "(609,'Item_PctMid50','CONSUME_TAB',99,0,'HIGH',0),"
          + "(610,'Item_PctLow100','CONSUME_TAB',99,0,'HIGH',0)");
      st.execute("CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
          + " item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
          + " item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT DEFAULT 'LOW',"
          + " durability REAL NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL DEFAULT 1,"
          + " equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0,"
          + " option_choice TEXT)");
      try (var ps = conn.prepareStatement("INSERT INTO game_character VALUES(?,?,?,60)")) {
        for (int id = 1; id <= maxCharId; id++) {
          if (id <= 10 || id >= 1001) {
            ps.setLong(1, id);
            ps.setLong(2, id);
            ps.setString(3, "Char_" + id);
            ps.addBatch();
          }
        }
        ps.executeBatch();
      }
    }
  }

  private static boolean hasItem(List<WorldBossCatalog.Item> items, String itemId) {
    return items.stream().anyMatch(item -> itemId.equals(item.id()));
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

  private static int totalClaimsForInstance(Database db, long instanceId) throws SQLException {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT count(*) FROM wb_reward_claims WHERE instance_id=?")) {
      ps.setLong(1, instanceId);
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
