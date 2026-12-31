// 【模块职责】Loop L087 32 线程跨会跳槽领奖与攻城跨周期占领校验实弹回归测试。
// 【上游入口与下游输出】使用 java.io.tmpdir 隔离 SQLite 库，验证基线漏洞 SCENARIO_7A 与防线胶囊 L087_GuildRewardCycleLockGuard。
// 【线程模型与不变量】32 线程 CyclicBarrier 同步压测下，同一周期每人每阶 Boss 奖励与攻城奖励实领次数严格 <= 1，全程 sqliteBusy=0。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅测试独立防线胶囊与现网基线行为，不修改任何存量业务源码或存档库。
package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.redteam.guards.L087_GuildRewardCycleLockGuard;

public final class L087_GuildBossAndSiegeRewardRaceTest {
  private static final int CONCURRENCY = 32;
  private static final long STAGE1_REWARD_GOLD = 20_000L;
  private static final long SIEGE_REWARD_COINS = GuildExpeditionService.SIEGE_REWARD_COINS;

  private L087_GuildBossAndSiegeRewardRaceTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l087-guild-reward-race-");
    Path dbPath = tempDir.resolve("l087_race.db");
    try (Database db = new Database(dbPath.toString())) {
      seedBaseTables(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      runBaselineScenario7A(dao);
      runGuardedBossSequentialAndConcurrent32T(dao);
      runGuardedSiegeOccupationAndCrossCycle32T(dao);

      System.out.println("PASS: L087_GuildBossAndSiegeRewardRaceTest (all baseline + guarded 32T suites passed)");
    } finally {
      deleteRecursive(tempDir);
    }
  }

  /**
   * Section 1: Reproduce baseline SCENARIO_7A against stock GuildExpeditionService.
   * Character claims Stage 1 Boss reward in Guild A (gold=20000), hops to Guild B,
   * defeats Stage 1 Boss again, and claims a second time in the same week (gold=40000, rewardedProgressRows=2).
   */
  private static void runBaselineScenario7A(P12WaveStateDao dao) throws Exception {
    final int guildA = 101;
    final int guildB = 102;
    final int masterA = 9001;
    final int masterB = 9002;
    final int hopperChar = 1001;

    seedGuild(dao.database(), guildA, "GuildA", 5, 0);
    seedGuild(dao.database(), guildB, "GuildB", 5, 0);
    seedCharacter(dao.database(), masterA, "MasterA", 1_000_000L);
    seedCharacter(dao.database(), masterB, "MasterB", 1_000_000L);
    seedCharacter(dao.database(), hopperChar, "Hopper7A", 0L);

    setGuildMembership(dao.database(), guildA, masterA, "MASTER");
    setGuildMembership(dao.database(), guildB, masterB, "MASTER");
    setGuildMembership(dao.database(), guildA, hopperChar, "NORMAL");

    long nowMs = System.currentTimeMillis();

    // Summon & defeat Stage 1 Boss in Guild A
    Map<String, Object> summonA = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, masterA, null,
        new Packet(GuildExpeditionService.OP_SUMMON_GUILD_BOSS, encodeU32(1)), summonA);
    check(Integer.valueOf(0).equals(summonA.get("Result")), "summon boss in Guild A failed: " + summonA);

    var battleA = GuildExpeditionService.recordGuildBossBattleResult(dao, guildA, hopperChar, 1_000_000L, nowMs);
    check(battleA.defeated(), "Guild A boss should be defeated");

    // Claim Stage 1 reward in Guild A
    Map<String, Object> claimA = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, hopperChar, null,
        new Packet(GuildExpeditionService.OP_REWARD_GUILD_BOSS, encodeU32(1)), claimA);
    check(Integer.valueOf(0).equals(claimA.get("Result")), "claim in Guild A should succeed: " + claimA);
    long goldAfterA = readCharacterGold(dao.database(), hopperChar);
    check(goldAfterA == STAGE1_REWARD_GOLD, "expected goldAfterA=20000, got " + goldAfterA);

    // Character leaves Guild A and joins Guild B in the same week
    moveCharacterToGuild(dao.database(), hopperChar, guildB, "NORMAL");

    // Summon & defeat Stage 1 Boss in Guild B
    Map<String, Object> summonB = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, masterB, null,
        new Packet(GuildExpeditionService.OP_SUMMON_GUILD_BOSS, encodeU32(1)), summonB);
    check(Integer.valueOf(0).equals(summonB.get("Result")), "summon boss in Guild B failed: " + summonB);

    var battleB = GuildExpeditionService.recordGuildBossBattleResult(dao, guildB, hopperChar, 1_000_000L, nowMs + 1000L);
    check(battleB.defeated(), "Guild B boss should be defeated");

    // Claim Stage 1 reward again in Guild B (baseline exploit succeeds!)
    Map<String, Object> claimB = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, hopperChar, null,
        new Packet(GuildExpeditionService.OP_REWARD_GUILD_BOSS, encodeU32(1)), claimB);
    check(Integer.valueOf(0).equals(claimB.get("Result")), "baseline claim in Guild B should succeed: " + claimB);

    long goldAfterB = readCharacterGold(dao.database(), hopperChar);
    int rewardedProgressRows = countRewardedProgressRows(dao.database(), hopperChar);
    check(goldAfterB == STAGE1_REWARD_GOLD * 2,
        "baseline SCENARIO_7A expected goldAfterB=40000, got " + goldAfterB);
    check(rewardedProgressRows == 2,
        "baseline SCENARIO_7A expected rewardedProgressRows=2, got " + rewardedProgressRows);

    System.out.printf(
        "[BASELINE SCENARIO_7A] Reproduced cross-guild double claim: goldAfterA=%d goldAfterB=%d rewardedProgressRows=%d%n",
        goldAfterA, goldAfterB, rewardedProgressRows);
  }

  /**
   * Section 2: Verify L087_GuildRewardCycleLockGuard.acquireCrossGuildBossRewardLock under:
   *  (2a) Sequential cross-guild hop in same weekKey (2nd claim rejected 100%, gold=20000)
   *  (2b) 32-thread CyclicBarrier concurrent replay & cross-guild hop (1 success, 31 rejected, sqliteBusy=0, gold=20000)
   *  (2c) Next weekKey (+7 days) rollover (claim allowed again, gold=40000)
   */
  private static void runGuardedBossSequentialAndConcurrent32T(P12WaveStateDao dao) throws Exception {
    final int guildA = 201;
    final int guildB = 202;
    final int seqChar = 2001;
    final int raceChar = 2002;
    final long week1NowMs = Instant.parse("2026-12-30T14:26:39Z").toEpochMilli();
    final long week2NowMs = week1NowMs + 7L * 24L * 60L * 60L * 1000L;
    final String weekKey1 = L087_GuildRewardCycleLockGuard.cycleKey(week1NowMs);
    final String weekKey2 = L087_GuildRewardCycleLockGuard.cycleKey(week2NowMs);
    check(weekKey1.equals(RaidInstanceService.weekKey(Instant.ofEpochMilli(week1NowMs))),
        "weekKey1 must match RaidInstanceService.weekKey");
    check(!weekKey1.equals(weekKey2), "weekKey2 must differ from weekKey1");

    seedGuild(dao.database(), guildA, "GuardedGuildA", 5, 0);
    seedGuild(dao.database(), guildB, "GuardedGuildB", 5, 0);
    seedCharacter(dao.database(), seqChar, "GuardedSeqHopper", 0L);
    seedCharacter(dao.database(), raceChar, "GuardedRace32T", 0L);

    // Pre-seed cleared Stage 1 progress in both Guild A and Guild B for seqChar & raceChar
    seedBossMemberProgress(dao.database(), guildA, seqChar, 1, 0, week1NowMs);
    seedBossMemberProgress(dao.database(), guildB, seqChar, 1, 0, week1NowMs);
    seedBossMemberProgress(dao.database(), guildA, raceChar, 1, 0, week1NowMs);
    seedBossMemberProgress(dao.database(), guildB, raceChar, 1, 0, week1NowMs);

    // 2a. Sequential guild hop A -> B in same weekKey1
    boolean firstClaim = claimBossRewardWithGuard(dao, guildA, seqChar, 1, weekKey1, week1NowMs);
    boolean secondHopClaim = claimBossRewardWithGuard(dao, guildB, seqChar, 1, weekKey1, week1NowMs + 5000L);
    long seqGold = readCharacterGold(dao.database(), seqChar);
    check(firstClaim, "guarded sequential first claim in Guild A must succeed");
    check(!secondHopClaim, "guarded sequential second claim after hopping to Guild B must be rejected");
    check(seqGold == STAGE1_REWARD_GOLD, "expected seqGold=20000, got " + seqGold);

    // Verify Guild B progress row was NOT partially mutated when lock failed
    int guildBRewardedLevel = readBossRewardedLevel(dao.database(), guildB, seqChar);
    check(guildBRewardedLevel == 0,
        "Guild B rewarded_level must remain 0 when cross-guild lock rejects before UPDATE");

    // 2b. 32-thread CyclicBarrier concurrent replay/hop across Guild A and Guild B in weekKey1
    // Ensure guard schema exists before barrier so all 32 threads race strictly on row lock
    dao.runAtomic(true, conn -> {
      L087_GuildRewardCycleLockGuard.ensureSchema(conn);
      return null;
    });

    CyclicBarrier barrier = new CyclicBarrier(CONCURRENCY);
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY);
    AtomicInteger successes = new AtomicInteger();
    AtomicInteger rejections = new AtomicInteger();
    AtomicInteger sqliteBusy = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>(CONCURRENCY);

    try {
      for (int i = 0; i < CONCURRENCY; i++) {
        final int targetGuild = (i % 2 == 0) ? guildA : guildB;
        futures.add(pool.submit(() -> {
          try {
            barrier.await();
            boolean ok = claimBossRewardWithGuard(dao, targetGuild, raceChar, 1, weekKey1, week1NowMs);
            if (ok) {
              successes.incrementAndGet();
            } else {
              rejections.incrementAndGet();
            }
          } catch (Throwable t) {
            if (isSqliteBusy(t)) {
              sqliteBusy.incrementAndGet();
            } else {
              throw new RuntimeException(t);
            }
          }
        }));
      }
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }

    long raceGoldWeek1 = readCharacterGold(dao.database(), raceChar);
    int lockRowsWeek1 = countBossLockRows(dao.database(), raceChar, 1, weekKey1);
    check(sqliteBusy.get() == 0, "expected sqliteBusy=0 in 32T boss race, got " + sqliteBusy.get());
    check(successes.get() == 1, "expected exactly 1 success in 32T boss race, got " + successes.get());
    check(rejections.get() == CONCURRENCY - 1,
        "expected 31 rejections in 32T boss race, got " + rejections.get());
    check(raceGoldWeek1 == STAGE1_REWARD_GOLD,
        "expected raceGoldWeek1=20000, got " + raceGoldWeek1);
    check(lockRowsWeek1 == 1, "expected 1 lock row in weekKey1, got " + lockRowsWeek1);

    // 2c. Next weekKey2 rollover: reset progress for new week and verify claim succeeds
    seedBossMemberProgress(dao.database(), guildA, seqChar, 1, 0, week2NowMs);
    boolean nextWeekClaim = claimBossRewardWithGuard(dao, guildA, seqChar, 1, weekKey2, week2NowMs);
    long seqGoldAfterWeek2 = readCharacterGold(dao.database(), seqChar);
    check(nextWeekClaim, "claim in next weekKey2 (" + weekKey2 + ") must succeed");
    check(seqGoldAfterWeek2 == STAGE1_REWARD_GOLD * 2,
        "expected seqGoldAfterWeek2=40000 after next week rollover, got " + seqGoldAfterWeek2);

    System.out.printf(
        "[GUARDED BOSS LOCK] seqHopRejected=true seqGold=%d | 32T(%s): success=%d rejected=%d sqliteBusy=%d gold=%d | nextWeek(%s): success=%b gold=%d%n",
        seqGold, weekKey1, successes.get(), rejections.get(), sqliteBusy.get(), raceGoldWeek1,
        weekKey2, nextWeekClaim, seqGoldAfterWeek2);
  }

  /**
   * Section 3: Verify L087_GuildRewardCycleLockGuard siege occupation & cycle attendance guard:
   *  (3a) Illegal 1: Zone not OCCUPIED (WITHDRAWN) -> 100% rejected
   *  (3b) Illegal 2: Zone OCCUPIED by another guild -> 100% rejected
   *  (3c) Illegal 3: Attended in previous cycleKey (stale legacy attended_zones) but NOT current cycleKey -> 100% rejected
   *  (3d) Legal: Own guild OCCUPIED + attended in current cycleKey under 32-thread CyclicBarrier -> 1 success, 31 ALREADY_CLAIMED, sqliteBusy=0
   */
  private static void runGuardedSiegeOccupationAndCrossCycle32T(P12WaveStateDao dao) throws Exception {
    final int guildA = 301;
    final int guildB = 302;
    final int charIllegal1 = 3001;
    final int charIllegal2 = 3002;
    final int charIllegal3 = 3003;
    final int charLegal32T = 3004;
    final int zoneUnoccupied = 11;
    final int zoneOtherGuild = 12;
    final int zoneStaleCycle = 13;
    final int zoneLegal = 14;

    final long currentNowMs = Instant.parse("2026-12-30T14:26:39Z").toEpochMilli();
    final long prevNowMs = currentNowMs - 7L * 24L * 60L * 60L * 1000L;
    final long currentNowSec = currentNowMs / 1000L;
    final long prevNowSec = prevNowMs / 1000L;
    final String cycleKeyCurrent = L087_GuildRewardCycleLockGuard.cycleKey(currentNowMs);
    final String cycleKeyPrev = L087_GuildRewardCycleLockGuard.cycleKey(prevNowMs);
    check(!cycleKeyCurrent.equals(cycleKeyPrev), "cycleKeyCurrent must differ from cycleKeyPrev");

    seedGuild(dao.database(), guildA, "SiegeGuildA", 5, 0);
    seedGuild(dao.database(), guildB, "SiegeGuildB", 5, 0);
    seedCharacter(dao.database(), charIllegal1, "SiegeIll1", 0L);
    seedCharacter(dao.database(), charIllegal2, "SiegeIll2", 0L);
    seedCharacter(dao.database(), charIllegal3, "SiegeIll3", 0L);
    seedCharacter(dao.database(), charLegal32T, "SiegeLegal32T", 0L);
    setGuildMembership(dao.database(), guildA, charIllegal1, "NORMAL");
    setGuildMembership(dao.database(), guildA, charIllegal2, "NORMAL");
    setGuildMembership(dao.database(), guildA, charIllegal3, "NORMAL");
    setGuildMembership(dao.database(), guildA, charLegal32T, "NORMAL");

    // Initialize siege schema via stock GuildExpeditionService + guard schema
    GuildExpeditionService.occupySiegeZone(dao, guildA, zoneUnoccupied, true);
    GuildExpeditionService.occupySiegeZone(dao, guildB, zoneOtherGuild, true);
    GuildExpeditionService.occupySiegeZone(dao, guildA, zoneStaleCycle, true);
    GuildExpeditionService.occupySiegeZone(dao, guildA, zoneLegal, true);

    // Mark zoneUnoccupied as WITHDRAWN (not OCCUPIED)
    dao.runAtomic(true, conn -> {
      L087_GuildRewardCycleLockGuard.ensureSchema(conn);
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE guild_siege_zone SET state='WITHDRAWN' WHERE zone_id=?")) {
        ps.setInt(1, zoneUnoccupied);
        ps.executeUpdate();
      }
      return null;
    });

    // Legacy attendance rows (simulating attended_zones present for all 4 characters)
    GuildExpeditionService.recordSiegeAttendance(dao, guildA, charIllegal1, zoneUnoccupied);
    GuildExpeditionService.recordSiegeAttendance(dao, guildA, charIllegal2, zoneOtherGuild);
    GuildExpeditionService.recordSiegeAttendance(dao, guildA, charIllegal3, zoneStaleCycle);
    GuildExpeditionService.recordSiegeAttendance(dao, guildA, charLegal32T, zoneLegal);

    // Cycle-scoped attendance records:
    // - charIllegal1: attended zoneUnoccupied in current cycle (but zone is WITHDRAWN)
    // - charIllegal2: attended zoneOtherGuild in current cycle (but zone belongs to guildB)
    // - charIllegal3: attended zoneStaleCycle ONLY in cycleKeyPrev (NOT in cycleKeyCurrent!)
    // - charLegal32T: attended zoneLegal in cycleKeyCurrent (and zone is OCCUPIED by guildA)
    dao.runAtomic(true, conn -> {
      L087_GuildRewardCycleLockGuard.recordSiegeCycleAttendance(
          conn, cycleKeyCurrent, guildA, charIllegal1, zoneUnoccupied, currentNowSec);
      L087_GuildRewardCycleLockGuard.recordSiegeCycleAttendance(
          conn, cycleKeyCurrent, guildA, charIllegal2, zoneOtherGuild, currentNowSec);
      L087_GuildRewardCycleLockGuard.recordSiegeCycleAttendance(
          conn, cycleKeyPrev, guildA, charIllegal3, zoneStaleCycle, prevNowSec);
      L087_GuildRewardCycleLockGuard.recordSiegeCycleAttendance(
          conn, cycleKeyCurrent, guildA, charLegal32T, zoneLegal, currentNowSec);
      return null;
    });

    // 3a. Illegal 1: Unoccupied zone (WITHDRAWN)
    String reject1 = claimSiegeRewardExpectReject(dao, guildA, charIllegal1, zoneUnoccupied, cycleKeyCurrent, currentNowSec);
    check(L087_GuildRewardCycleLockGuard.REJECT_ZONE_NOT_OCCUPIED_OR_NOT_ATTENDED.equals(reject1),
        "illegal1 expected ZONE_NOT_OCCUPIED_OR_NOT_ATTENDED_IN_CYCLE, got " + reject1);
    check(readSiegeCoin(dao.database(), guildA, charIllegal1) == 0L, "illegal1 siege_coin must remain 0");

    // 3b. Illegal 2: Zone occupied by another guild
    String reject2 = claimSiegeRewardExpectReject(dao, guildA, charIllegal2, zoneOtherGuild, cycleKeyCurrent, currentNowSec);
    check(L087_GuildRewardCycleLockGuard.REJECT_ZONE_NOT_OCCUPIED_OR_NOT_ATTENDED.equals(reject2),
        "illegal2 expected ZONE_NOT_OCCUPIED_OR_NOT_ATTENDED_IN_CYCLE, got " + reject2);
    check(readSiegeCoin(dao.database(), guildA, charIllegal2) == 0L, "illegal2 siege_coin must remain 0");

    // 3c. Illegal 3: Stale attended_zones from previous cycleKeyPrev, NOT attended in cycleKeyCurrent
    String reject3 = claimSiegeRewardExpectReject(dao, guildA, charIllegal3, zoneStaleCycle, cycleKeyCurrent, currentNowSec);
    check(L087_GuildRewardCycleLockGuard.REJECT_ZONE_NOT_OCCUPIED_OR_NOT_ATTENDED.equals(reject3),
        "illegal3 expected ZONE_NOT_OCCUPIED_OR_NOT_ATTENDED_IN_CYCLE, got " + reject3);
    check(readSiegeCoin(dao.database(), guildA, charIllegal3) == 0L, "illegal3 siege_coin must remain 0");

    // 3d. Legal: Occupied by guildA + attended in cycleKeyCurrent under 32-thread CyclicBarrier
    CyclicBarrier barrier = new CyclicBarrier(CONCURRENCY);
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY);
    AtomicInteger successes = new AtomicInteger();
    AtomicInteger alreadyClaimed = new AtomicInteger();
    AtomicInteger sqliteBusy = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>(CONCURRENCY);

    try {
      for (int i = 0; i < CONCURRENCY; i++) {
        futures.add(pool.submit(() -> {
          try {
            barrier.await();
            claimSiegeRewardWithGuard(dao, guildA, charLegal32T, zoneLegal, cycleKeyCurrent, currentNowSec);
            successes.incrementAndGet();
          } catch (BusinessRejectionException rejected) {
            if ("ALREADY_CLAIMED".equals(rejected.getMessage())) {
              alreadyClaimed.incrementAndGet();
            } else {
              throw rejected;
            }
          } catch (Throwable t) {
            if (isSqliteBusy(t)) {
              sqliteBusy.incrementAndGet();
            } else {
              throw new RuntimeException(t);
            }
          }
        }));
      }
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }

    long legalSiegeCoin = readSiegeCoin(dao.database(), guildA, charLegal32T);
    int claimRows = countSiegeClaimRows(dao.database(), charLegal32T, cycleKeyCurrent, zoneLegal);
    check(sqliteBusy.get() == 0, "expected sqliteBusy=0 in 32T siege race, got " + sqliteBusy.get());
    check(successes.get() == 1, "expected 1 success in 32T siege race, got " + successes.get());
    check(alreadyClaimed.get() == CONCURRENCY - 1,
        "expected 31 ALREADY_CLAIMED in 32T siege race, got " + alreadyClaimed.get());
    check(legalSiegeCoin == SIEGE_REWARD_COINS,
        "expected legalSiegeCoin=" + SIEGE_REWARD_COINS + ", got " + legalSiegeCoin);
    check(claimRows == 1, "expected 1 siege claim row, got " + claimRows);

    System.out.printf(
        "[GUARDED SIEGE LOCK] illegalRejected=3/3 (unoccupied,otherGuild,staleCycle %s->%s) | 32T legal: success=%d alreadyClaimed=%d sqliteBusy=%d siegeCoin=%d%n",
        cycleKeyPrev, cycleKeyCurrent, successes.get(), alreadyClaimed.get(), sqliteBusy.get(), legalSiegeCoin);
  }

  /**
   * Simulates the next-day wired handleRewardGuildBoss transaction where
   * acquireCrossGuildBossRewardLock is placed BEFORE UPDATE guild_boss_member_progress.
   */
  private static boolean claimBossRewardWithGuard(
      P12WaveStateDao dao, int guildId, int characterId, int stageLevel, String weekKey, long nowMs) {
    return dao.runAtomic(true, conn -> {
      int rewarded;
      int highestCleared;
      String readSql = "SELECT rewarded_level, highest_cleared_stage_level "
          + "FROM guild_boss_member_progress WHERE guild_id=? AND character_id=?";
      try (PreparedStatement ps = conn.prepareStatement(readSql)) {
        ps.setInt(1, guildId);
        ps.setInt(2, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (!rs.next()) {
            return false;
          }
          rewarded = rs.getInt(1);
          highestCleared = rs.getInt(2);
        }
      }
      int nextLevel = rewarded + 1;
      if (nextLevel != stageLevel || nextLevel > highestCleared) {
        return false;
      }
      // Single-line wiring point 1: BEFORE UPDATE guild_boss_member_progress
      if (!L087_GuildRewardCycleLockGuard.acquireCrossGuildBossRewardLock(
          conn, characterId, nextLevel, weekKey, guildId, nowMs)) {
        return false;
      }
      String updateSql = "UPDATE guild_boss_member_progress "
          + "SET rewarded_level=?, last_reward_reacquisitionable=0, updated_at=? "
          + "WHERE guild_id=? AND character_id=? AND rewarded_level=? "
          + "AND highest_cleared_stage_level>=?";
      try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
        ps.setInt(1, nextLevel);
        ps.setLong(2, nowMs);
        ps.setInt(3, guildId);
        ps.setInt(4, characterId);
        ps.setInt(5, rewarded);
        ps.setInt(6, nextLevel);
        if (ps.executeUpdate() != 1) {
          return false;
        }
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE game_character SET gold=gold+? WHERE id=?")) {
        ps.setLong(1, STAGE1_REWARD_GOLD);
        ps.setInt(2, characterId);
        ps.executeUpdate();
      }
      return true;
    });
  }

  /**
   * Simulates the next-day wired handleReceiveSiegeReward transaction where
   * requireSiegeZoneOccupiedAndCycleAttended is placed BEFORE INSERT OR IGNORE INTO guild_siege_reward_claim.
   */
  private static void claimSiegeRewardWithGuard(
      P12WaveStateDao dao, int guildId, int characterId, int zoneId, String cycleKey, long nowSec) {
    dao.runAtomic(true, conn -> {
      // Single-line wiring point 2: BEFORE INSERT OR IGNORE INTO guild_siege_reward_claim
      L087_GuildRewardCycleLockGuard.requireSiegeZoneOccupiedAndCycleAttended(
          conn, guildId, characterId, zoneId, cycleKey);
      String lockSql = "INSERT OR IGNORE INTO guild_siege_reward_claim("
          + "character_id,cycle_key,zone_id,guild_id,claimed_at) VALUES(?,?,?,?,?)";
      try (PreparedStatement ps = conn.prepareStatement(lockSql)) {
        ps.setInt(1, characterId);
        ps.setString(2, cycleKey);
        ps.setInt(3, zoneId);
        ps.setInt(4, guildId);
        ps.setLong(5, nowSec);
        if (ps.executeUpdate() == 0) {
          throw new BusinessRejectionException("ALREADY_CLAIMED");
        }
      }
      String creditSql = "UPDATE guild_siege_member_progress "
          + "SET siege_coin=siege_coin+? WHERE guild_id=? AND character_id=?";
      try (PreparedStatement ps = conn.prepareStatement(creditSql)) {
        ps.setLong(1, SIEGE_REWARD_COINS);
        ps.setInt(2, guildId);
        ps.setInt(3, characterId);
        if (ps.executeUpdate() != 1) {
          throw new BusinessRejectionException("NOT_ATTENDED");
        }
      }
      return null;
    });
  }

  private static String claimSiegeRewardExpectReject(
      P12WaveStateDao dao, int guildId, int characterId, int zoneId, String cycleKey, long nowSec) {
    try {
      claimSiegeRewardWithGuard(dao, guildId, characterId, zoneId, cycleKey, nowSec);
      throw new AssertionError("Expected BusinessRejectionException for zoneId=" + zoneId);
    } catch (BusinessRejectionException rejected) {
      return rejected.getMessage();
    }
  }

  private static void seedBaseTables(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character ("
          + "id INTEGER PRIMARY KEY, name TEXT NOT NULL DEFAULT '', "
          + "level INTEGER NOT NULL DEFAULT 70, gold INTEGER NOT NULL DEFAULT 0, "
          + "dia INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS game_guild ("
          + "id INTEGER PRIMARY KEY, name TEXT NOT NULL DEFAULT '', "
          + "level INTEGER NOT NULL DEFAULT 5, novice INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_member ("
          + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
          + "grade TEXT NOT NULL DEFAULT 'NORMAL', PRIMARY KEY (guild_id, character_id))");
    }
  }

  private static void seedGuild(Database db, int guildId, String name, int level, int novice)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT OR REPLACE INTO game_guild(id, name, level, novice) VALUES(?, ?, ?, ?)")) {
      ps.setInt(1, guildId);
      ps.setString(2, name);
      ps.setInt(3, level);
      ps.setInt(4, novice);
      ps.executeUpdate();
    }
  }

  private static void seedCharacter(Database db, int charId, String name, long gold)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT OR REPLACE INTO game_character(id, name, level, gold, dia) VALUES(?, ?, 70, ?, 0)")) {
      ps.setInt(1, charId);
      ps.setString(2, name);
      ps.setLong(3, gold);
      ps.executeUpdate();
    }
  }

  private static void setGuildMembership(Database db, int guildId, int charId, String grade)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT OR REPLACE INTO guild_member(guild_id, character_id, grade) VALUES(?, ?, ?)")) {
      ps.setInt(1, guildId);
      ps.setInt(2, charId);
      ps.setString(3, grade);
      ps.executeUpdate();
    }
  }

  private static void moveCharacterToGuild(Database db, int charId, int newGuildId, String grade)
      throws SQLException {
    try (Connection conn = db.open()) {
      try (PreparedStatement del = conn.prepareStatement("DELETE FROM guild_member WHERE character_id=?")) {
        del.setInt(1, charId);
        del.executeUpdate();
      }
      try (PreparedStatement ins = conn.prepareStatement(
          "INSERT INTO guild_member(guild_id, character_id, grade) VALUES(?, ?, ?)")) {
        ins.setInt(1, newGuildId);
        ins.setInt(2, charId);
        ins.setString(3, grade);
        ins.executeUpdate();
      }
    }
  }

  private static void seedBossMemberProgress(
      Database db, int guildId, int charId, int highestCleared, int rewardedLevel, long nowMs)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT OR REPLACE INTO guild_boss_member_progress("
                + "guild_id, character_id, boss_point, rewarded_level, highest_cleared_stage_level, "
                + "last_reward_reacquisitionable, updated_at) VALUES(?, ?, 100, ?, ?, 0, ?)")) {
      ps.setInt(1, guildId);
      ps.setInt(2, charId);
      ps.setInt(3, rewardedLevel);
      ps.setInt(4, highestCleared);
      ps.setLong(5, nowMs);
      ps.executeUpdate();
    }
  }

  private static long readCharacterGold(Database db, int charId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "character not found: " + charId);
        return rs.getLong(1);
      }
    }
  }

  private static int countRewardedProgressRows(Database db, int charId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM guild_boss_member_progress WHERE character_id=? AND rewarded_level>=1")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int readBossRewardedLevel(Database db, int guildId, int charId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT rewarded_level FROM guild_boss_member_progress WHERE guild_id=? AND character_id=?")) {
      ps.setInt(1, guildId);
      ps.setInt(2, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countBossLockRows(Database db, int charId, int stageLevel, String weekKey)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM guild_boss_reward_claim_lock "
                + "WHERE character_id=? AND stage_level=? AND week_key=?")) {
      ps.setInt(1, charId);
      ps.setInt(2, stageLevel);
      ps.setString(3, weekKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long readSiegeCoin(Database db, int guildId, int charId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT siege_coin FROM guild_siege_member_progress WHERE guild_id=? AND character_id=?")) {
      ps.setInt(1, guildId);
      ps.setInt(2, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static int countSiegeClaimRows(Database db, int charId, String cycleKey, int zoneId)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM guild_siege_reward_claim "
                + "WHERE character_id=? AND cycle_key=? AND zone_id=?")) {
      ps.setInt(1, charId);
      ps.setString(2, cycleKey);
      ps.setInt(3, zoneId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static boolean isSqliteBusy(Throwable t) {
    Throwable cur = t;
    while (cur != null) {
      String msg = cur.getMessage();
      if (msg != null && (msg.contains("SQLITE_BUSY") || msg.contains("database is locked"))) {
        return true;
      }
      cur = cur.getCause();
    }
    return false;
  }

  private static byte[] encodeU32(int value) {
    return new PacketWriter().u32(Integer.toUnsignedLong(value)).toByteArray();
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }

  private static void deleteRecursive(Path dir) {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
        }
      });
    } catch (Exception ignored) {
    }
  }
}
