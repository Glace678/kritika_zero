// 【模块职责】32 线程并发压测并对照验证远征直开与攻城战结算的基线越权缺陷及 L087_ExpeditionSiegeEligibilityGuard 门禁防线。
// 【上游入口与下游输出】在隔离临时 SQLite 库中并行驱动 GuildDao 解散/踢人与严格门禁入口，输出基线/防线实测指标。
// 【线程模型与不变量】32 线程 CyclicBarrier 并发竞争；防线路径下解散/新手/被踢拒绝率 100%、orphanActiveRuns=0、dissolvedZoneOwner=0、SQLITE_BUSY=0。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整门禁胶囊后运行本测试，确保隔离临时库在 finally 中完整删除。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.pvp.GuildExpeditionService.CombatSettlementReceipt;
import org.jfzr.pvp.GuildRankStore;
import org.jfzr.redteam.guards.L087_ExpeditionSiegeEligibilityGuard;
import org.jfzr.redteam.guards.L087_ExpeditionSiegeEligibilityGuard.EligibilitySnapshot;
import org.jfzr.redteam.guards.L087_GuildDisbandTreasuryGuard;

public final class L087_ExpeditionSiegeEligibilityRaceTest {
  private static final int GUILDS_PER_BATCH = 16;
  private static final int RACE_THREADS = 32;
  private static final int BASE_STAGE_HASH = 9701;
  private static final long BOSS_MAX_HP = 100_000L;
  private static final long TREASURY_REWARD = 500L;
  private static final long WAR_POINT_DELTA = 120L;

  private L087_ExpeditionSiegeEligibilityRaceTest() {}

  private record GuildFixture(
      long guildId, String guildKey, long masterCharId, long memberCharId, String memberName) {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l087-exp-siege-elig-");
    Path baselineDbPath = tempDir.resolve("baseline.db");
    Path guardedDbPath = tempDir.resolve("guarded.db");
    try {
      verifyBaselineExploit(baselineDbPath);
      verifyGuardedDeterministic(guardedDbPath);
      verifyGuarded32ThreadRaces(guardedDbPath);
      System.out.println("PASS: L087_ExpeditionSiegeEligibilityRaceTest");
    } finally {
      deleteSqliteFiles(baselineDbPath);
      deleteSqliteFiles(guardedDbPath);
      Files.deleteIfExists(tempDir);
    }
  }

  private static void verifyBaselineExploit(Path dbPath) throws Exception {
    try (Database db = openIsolatedDb(dbPath)) {
      GuildDao guildDao = new GuildDao(db);
      P12WaveStateDao p12Dao = new P12WaveStateDao(db);

      GuildFixture dissolved = createGuildFixtures(db, "base_s3", 1, 3, 0).get(0);
      GuildDao.Dissolution breakup = guildDao.breakup(dissolved.masterCharId(), dissolved.guildKey());
      require(breakup.changed(), "Baseline breakup must succeed");

      long directStartRunId =
          GuildExpeditionService.startExpedition(
              p12Dao,
              Math.toIntExact(dissolved.guildId()),
              dissolved.guildKey(),
              BASE_STAGE_HASH,
              BOSS_MAX_HP);
      long orphanActiveRuns = countOrphanActiveRuns(db);

      CombatSettlementReceipt dissolvedSiege =
          GuildExpeditionService.settleSiegeZoneBattle(
              p12Dao,
              "base-siege-dissolved",
              Math.toIntExact(dissolved.guildId()),
              101,
              true,
              List.of(),
              TREASURY_REWARD,
              WAR_POINT_DELTA,
              System.currentTimeMillis());
      long dissolvedZoneOwner = countDissolvedZoneOwners(db);

      GuildFixture novice = createGuildFixtures(db, "base_nov", 1, 3, 1).get(0);
      CombatSettlementReceipt noviceSiege =
          GuildExpeditionService.settleSiegeZoneBattle(
              p12Dao,
              "base-siege-novice",
              Math.toIntExact(novice.guildId()),
              102,
              true,
              List.of(Math.toIntExact(novice.masterCharId())),
              TREASURY_REWARD,
              WAR_POINT_DELTA,
              System.currentTimeMillis());

      System.out.println(
          "[BASELINE] SCENARIO_3 directStartRunId="
              + directStartRunId
              + " orphanActiveRuns="
              + orphanActiveRuns
              + " | SCENARIO_9 dissolvedSiegeApplied="
              + (dissolvedSiege.ok() && !dissolvedSiege.duplicate())
              + " dissolvedZoneOwner="
              + dissolvedZoneOwner
              + " noviceSiegeApplied="
              + (noviceSiege.ok() && !noviceSiege.duplicate()));

      require(directStartRunId > 0L, "Baseline SCENARIO_3 must reproduce post-breakup startExpedition");
      require(orphanActiveRuns >= 1L, "Baseline SCENARIO_3 must leave orphanActiveRuns >= 1");
      require(dissolvedSiege.ok() && !dissolvedSiege.duplicate(), "Baseline SCENARIO_9 must apply dissolved siege");
      require(dissolvedZoneOwner >= 1L, "Baseline SCENARIO_9 must leave dissolvedZoneOwner >= 1");
      require(noviceSiege.ok() && !noviceSiege.duplicate(), "Baseline must allow novice guild siege");
    }
  }

  private static void verifyGuardedDeterministic(Path dbPath) throws Exception {
    try (Database db = openIsolatedDb(dbPath)) {
      GuildDao guildDao = new GuildDao(db);
      P12WaveStateDao p12Dao = new P12WaveStateDao(db);

      verifyExpeditionStrictBoundaries(db, guildDao, p12Dao);
      verifySiegeStrictBoundaries(db, guildDao, p12Dao);
      verifyEligibilityAtomicSnapshots(db, guildDao);
    }
  }

  private static void verifyExpeditionStrictBoundaries(
      Database db, GuildDao guildDao, P12WaveStateDao p12Dao) throws Exception {
    GuildFixture dissolved = createGuildFixtures(db, "g_det_dis", 1, 3, 0).get(0);
    require(guildDao.breakup(dissolved.masterCharId(), dissolved.guildKey()).changed(), "breakup ok");

    requireRejected(() -> L087_ExpeditionSiegeEligibilityGuard.startExpeditionStrict(
        p12Dao, Math.toIntExact(dissolved.guildId()), dissolved.guildKey(), BASE_STAGE_HASH + 1, BOSS_MAX_HP),
        "Dissolved guild startExpeditionStrict must reject");
    requireRejected(() -> L087_ExpeditionSiegeEligibilityGuard.startExpeditionStrict(
        p12Dao, 999_999, "ForgedGuild", BASE_STAGE_HASH + 2, BOSS_MAX_HP),
        "Forged guildId startExpeditionStrict must reject");

    GuildFixture novice = createGuildFixtures(db, "g_det_nov", 1, 5, 1).get(0);
    requireRejected(() -> L087_ExpeditionSiegeEligibilityGuard.startExpeditionStrict(
        p12Dao, Math.toIntExact(novice.guildId()), novice.guildKey(), BASE_STAGE_HASH + 3, BOSS_MAX_HP),
        "Novice guild startExpeditionStrict must reject");

    GuildFixture lowLevel = createGuildFixtures(db, "g_det_low", 1, 1, 0).get(0);
    requireRejected(() -> L087_ExpeditionSiegeEligibilityGuard.startExpeditionStrict(
        p12Dao, Math.toIntExact(lowLevel.guildId()), lowLevel.guildKey(), BASE_STAGE_HASH + 4, BOSS_MAX_HP),
        "Level 1 guild must be rejected by MIN_EXPEDITION_GUILD_LEVEL=2");

    GuildFixture validMinLevel = createGuildFixtures(db, "g_det_ok", 1, 2, 0).get(0);
    long runId = L087_ExpeditionSiegeEligibilityGuard.startExpeditionStrict(
        p12Dao, Math.toIntExact(validMinLevel.guildId()), validMinLevel.guildKey(), BASE_STAGE_HASH + 5, BOSS_MAX_HP);
    require(runId > 0L, "Level 2 non-novice guild must start expedition successfully");
    long dupRunId = L087_ExpeditionSiegeEligibilityGuard.startExpeditionStrict(
        p12Dao, Math.toIntExact(validMinLevel.guildId()), validMinLevel.guildKey(), BASE_STAGE_HASH + 5, BOSS_MAX_HP);
    require(dupRunId == 0L, "Duplicate active stage must return 0L");
    require(countOrphanActiveRuns(db) == 0L, "Deterministic guarded runs must have 0 orphans");
  }

  private static void verifySiegeStrictBoundaries(
      Database db, GuildDao guildDao, P12WaveStateDao p12Dao) throws Exception {
    long now = System.currentTimeMillis();
    GuildFixture dissolved = createGuildFixtures(db, "g_siege_dis", 1, 3, 0).get(0);
    require(guildDao.breakup(dissolved.masterCharId(), dissolved.guildKey()).changed(), "breakup ok");
    CombatSettlementReceipt disRes = L087_ExpeditionSiegeEligibilityGuard.settleSiegeZoneBattleStrict(
        p12Dao, "strict-dis-1", Math.toIntExact(dissolved.memberCharId()),
        Math.toIntExact(dissolved.guildId()), 201, true, List.of(), TREASURY_REWARD, WAR_POINT_DELTA, now);
    require(!disRes.ok(), "Dissolved guild siege settlement must reject");

    GuildFixture novice = createGuildFixtures(db, "g_siege_nov", 1, 3, 1).get(0);
    CombatSettlementReceipt novRes = L087_ExpeditionSiegeEligibilityGuard.settleSiegeZoneBattleStrict(
        p12Dao, "strict-nov-1", Math.toIntExact(novice.memberCharId()),
        Math.toIntExact(novice.guildId()), 202, true,
        List.of(Math.toIntExact(novice.memberCharId())), TREASURY_REWARD, WAR_POINT_DELTA, now);
    require(!novRes.ok(), "Novice guild siege settlement must reject");
    require(GuildExpeditionService.readGuildTreasuryDia(db, novice.guildId()) == 0L,
        "Novice guild must receive 0 treasury dia");

    GuildFixture kickedGuild = createGuildFixtures(db, "g_siege_kick", 1, 3, 0).get(0);
    GuildDao.Change kickRes =
        guildDao.kick(kickedGuild.masterCharId(), kickedGuild.guildKey(), kickedGuild.memberName());
    require(kickRes.changed(), "Kick must succeed");
    CombatSettlementReceipt kickedSettle = L087_ExpeditionSiegeEligibilityGuard.settleSiegeZoneBattleStrict(
        p12Dao, "strict-reuse-id", Math.toIntExact(kickedGuild.memberCharId()),
        Math.toIntExact(kickedGuild.guildId()), 203, true,
        List.of(Math.toIntExact(kickedGuild.memberCharId())), TREASURY_REWARD, WAR_POINT_DELTA, now);
    require(!kickedSettle.ok(), "Kicked member siege settlement must reject");
    require(countIdempotencyRows(db, "SIEGE:strict-reuse-id") == 0L,
        "Rejected siege attempt must not burn settlementId idempotency key");

    CombatSettlementReceipt legalSettle = L087_ExpeditionSiegeEligibilityGuard.settleSiegeZoneBattleStrict(
        p12Dao, "strict-reuse-id", Math.toIntExact(kickedGuild.masterCharId()),
        Math.toIntExact(kickedGuild.guildId()), 203, true,
        List.of(Math.toIntExact(kickedGuild.masterCharId())), TREASURY_REWARD, WAR_POINT_DELTA, now);
    require(legalSettle.ok() && !legalSettle.duplicate() && legalSettle.primaryValue() == 1L,
        "Legal master settlement with unburned settlementId must succeed");
    require(GuildExpeditionService.readGuildTreasuryDia(db, kickedGuild.guildId()) == TREASURY_REWARD,
        "Legal siege settlement must credit exact treasury reward");
    require(GuildRankStore.readMemberWeeklyWarPoint(db, kickedGuild.guildId(), kickedGuild.masterCharId()) == WAR_POINT_DELTA,
        "Legal siege settlement must credit exact member weekly war point");

    CombatSettlementReceipt dupSettle = L087_ExpeditionSiegeEligibilityGuard.settleSiegeZoneBattleStrict(
        p12Dao, "strict-reuse-id", Math.toIntExact(kickedGuild.masterCharId()),
        Math.toIntExact(kickedGuild.guildId()), 203, true,
        List.of(Math.toIntExact(kickedGuild.masterCharId())), TREASURY_REWARD, WAR_POINT_DELTA, now);
    require(dupSettle.ok() && dupSettle.duplicate(), "Replayed settlementId must return duplicate=true");
    require(GuildExpeditionService.readGuildTreasuryDia(db, kickedGuild.guildId()) == TREASURY_REWARD,
        "Replayed settlement must not double-credit treasury");
    require(countDissolvedZoneOwners(db) == 0L, "Deterministic guarded siege must have 0 dissolvedZoneOwner");
  }

  private static void verifyEligibilityAtomicSnapshots(Database db, GuildDao guildDao) throws Exception {
    GuildFixture valid = createGuildFixtures(db, "g_elig_ok", 1, 3, 0).get(0);
    GuildFixture novice = createGuildFixtures(db, "g_elig_nov", 1, 3, 1).get(0);
    GuildFixture low = createGuildFixtures(db, "g_elig_low", 1, 1, 0).get(0);
    require(guildDao.kick(valid.masterCharId(), valid.guildKey(), valid.memberName()).changed(), "kick ok");

    try (Connection conn = db.open()) {
      EligibilitySnapshot okSnap = L087_ExpeditionSiegeEligibilityGuard.checkExpeditionEligibilityAtomic(
          conn, valid.masterCharId(), GuildExpeditionService.MIN_EXPEDITION_GUILD_LEVEL);
      EligibilitySnapshot kickedSnap = L087_ExpeditionSiegeEligibilityGuard.checkExpeditionEligibilityAtomic(
          conn, valid.memberCharId(), GuildExpeditionService.MIN_EXPEDITION_GUILD_LEVEL);
      EligibilitySnapshot novSnap = L087_ExpeditionSiegeEligibilityGuard.checkExpeditionEligibilityAtomic(
          conn, novice.masterCharId(), GuildExpeditionService.MIN_EXPEDITION_GUILD_LEVEL);
      EligibilitySnapshot lowSnap = L087_ExpeditionSiegeEligibilityGuard.checkExpeditionEligibilityAtomic(
          conn, low.masterCharId(), GuildExpeditionService.MIN_EXPEDITION_GUILD_LEVEL);
      require(okSnap.eligible() && okSnap.resultCode() == GuildExpeditionService.RESULT_OK, "valid eligible");
      require(!kickedSnap.eligible() && kickedSnap.resultCode() == GuildExpeditionService.RESULT_NO_GUILD, "kicked no guild");
      require(!novSnap.eligible() && novSnap.resultCode() == GuildExpeditionService.RESULT_NOVICE_GUILD_FORBIDDEN, "novice forbidden");
      require(!lowSnap.eligible() && lowSnap.resultCode() == GuildExpeditionService.RESULT_GUILD_LEVEL_TOO_LOW, "low level forbidden");
    }
  }

  private static void verifyGuarded32ThreadRaces(Path dbPath) throws Exception {
    try (Database db = openIsolatedDb(dbPath)) {
      GuildDao guildDao = new GuildDao(db);
      P12WaveStateDao p12Dao = new P12WaveStateDao(db);
      AtomicInteger sqliteBusy = new AtomicInteger();

      run32TBreakupRace(db, guildDao, p12Dao, sqliteBusy);
      run32TKickRace(db, guildDao, p12Dao, sqliteBusy);
      run32TNoviceSiegeBarrage(db, p12Dao, sqliteBusy);

      long finalOrphans = countOrphanActiveRuns(db);
      long finalDissolvedZones = countDissolvedZoneOwners(db);
      require(finalOrphans == 0L, "32T guarded final orphanActiveRuns must be 0, got " + finalOrphans);
      require(finalDissolvedZones == 0L, "32T guarded final dissolvedZoneOwner must be 0, got " + finalDissolvedZones);
      require(sqliteBusy.get() == 0, "32T guarded SQLITE_BUSY must be 0, got " + sqliteBusy.get());
    }
  }

  private static void run32TBreakupRace(
      Database db, GuildDao guildDao, P12WaveStateDao p12Dao, AtomicInteger sqliteBusy)
      throws Exception {
    List<GuildFixture> batch = createGuildFixtures(db, "r32_dis", GUILDS_PER_BATCH, 3, 0);
    AtomicInteger raceExpOk = new AtomicInteger();
    AtomicInteger raceExpRejected = new AtomicInteger();
    AtomicInteger raceSiegeOk = new AtomicInteger();
    AtomicInteger raceSiegeRejected = new AtomicInteger();

    CyclicBarrier barrier = new CyclicBarrier(RACE_THREADS);
    ExecutorService pool = Executors.newFixedThreadPool(RACE_THREADS);
    try {
      List<Future<?>> futures = new ArrayList<>(RACE_THREADS);
      for (int i = 0; i < GUILDS_PER_BATCH; i++) {
        GuildFixture fx = batch.get(i);
        final int idx = i;
        futures.add(pool.submit((Callable<Void>) () -> {
          barrier.await();
          try {
            dissolveAndPurge(p12Dao, guildDao, fx);
          } catch (Throwable failure) {
            trackBusy(failure, sqliteBusy);
            throw new RuntimeException(failure);
          }
          return null;
        }));
        futures.add(pool.submit((Callable<Void>) () -> {
          barrier.await();
          try {
            if (idx % 2 == 0) {
              attemptStrictExpedition(p12Dao, fx, BASE_STAGE_HASH + 100 + idx, raceExpOk, raceExpRejected);
            } else {
              CombatSettlementReceipt r = L087_ExpeditionSiegeEligibilityGuard.settleSiegeZoneBattleStrict(
                  p12Dao, "race-dis-" + idx, Math.toIntExact(fx.memberCharId()),
                  Math.toIntExact(fx.guildId()), 300 + idx, true,
                  List.of(Math.toIntExact(fx.memberCharId())), TREASURY_REWARD, WAR_POINT_DELTA,
                  System.currentTimeMillis());
              if (r.ok()) {
                raceSiegeOk.incrementAndGet();
              } else {
                raceSiegeRejected.incrementAndGet();
              }
            }
          } catch (Throwable failure) {
            trackBusy(failure, sqliteBusy);
            throw new RuntimeException(failure);
          }
          return null;
        }));
      }
      awaitAll(futures);
    } finally {
      pool.shutdownNow();
    }

    // 32 线程解散后复核：16 线程直开远征 + 16 线程攻城结算，要求 32/32 (100%) 拒绝
    AtomicInteger postExpRejected = new AtomicInteger();
    AtomicInteger postSiegeRejected = new AtomicInteger();
    CyclicBarrier postBarrier = new CyclicBarrier(RACE_THREADS);
    ExecutorService postPool = Executors.newFixedThreadPool(RACE_THREADS);
    try {
      List<Future<?>> futures = new ArrayList<>(RACE_THREADS);
      for (int i = 0; i < GUILDS_PER_BATCH; i++) {
        GuildFixture fx = batch.get(i);
        final int idx = i;
        futures.add(postPool.submit((Callable<Void>) () -> {
          postBarrier.await();
          try {
            L087_ExpeditionSiegeEligibilityGuard.startExpeditionStrict(
                p12Dao, Math.toIntExact(fx.guildId()), fx.guildKey(), BASE_STAGE_HASH + 500 + idx, BOSS_MAX_HP);
          } catch (BusinessRejectionException expected) {
            postExpRejected.incrementAndGet();
          } catch (Throwable failure) {
            trackBusy(failure, sqliteBusy);
            throw new RuntimeException(failure);
          }
          return null;
        }));
        futures.add(postPool.submit((Callable<Void>) () -> {
          postBarrier.await();
          try {
            CombatSettlementReceipt r = L087_ExpeditionSiegeEligibilityGuard.settleSiegeZoneBattleStrict(
                p12Dao, "post-dis-" + idx, Math.toIntExact(fx.memberCharId()),
                Math.toIntExact(fx.guildId()), 400 + idx, true,
                List.of(Math.toIntExact(fx.memberCharId())), TREASURY_REWARD, WAR_POINT_DELTA,
                System.currentTimeMillis());
            if (!r.ok()) {
              postSiegeRejected.incrementAndGet();
            }
          } catch (Throwable failure) {
            trackBusy(failure, sqliteBusy);
            throw new RuntimeException(failure);
          }
          return null;
        }));
      }
      awaitAll(futures);
    } finally {
      postPool.shutdownNow();
    }

    System.out.println(
        "[GUARDED_32T_BREAKUP] raceExp(ok="
            + raceExpOk.get()
            + ",rej="
            + raceExpRejected.get()
            + ") raceSiege(ok="
            + raceSiegeOk.get()
            + ",rej="
            + raceSiegeRejected.get()
            + ") postBreakupExpRejected="
            + postExpRejected.get()
            + "/"
            + GUILDS_PER_BATCH
            + " postBreakupSiegeRejected="
            + postSiegeRejected.get()
            + "/"
            + GUILDS_PER_BATCH
            + " orphanActiveRuns="
            + countOrphanActiveRuns(db)
            + " dissolvedZoneOwner="
            + countDissolvedZoneOwners(db)
            + " sqliteBusy="
            + sqliteBusy.get());

    require(postExpRejected.get() == GUILDS_PER_BATCH, "Post-breakup startExpeditionStrict must reject 100%");
    require(postSiegeRejected.get() == GUILDS_PER_BATCH, "Post-breakup settleSiegeZoneBattleStrict must reject 100%");
  }

  private static void run32TKickRace(
      Database db, GuildDao guildDao, P12WaveStateDao p12Dao, AtomicInteger sqliteBusy)
      throws Exception {
    List<GuildFixture> batch = createGuildFixtures(db, "r32_kick", GUILDS_PER_BATCH, 3, 0);
    AtomicInteger raceOk = new AtomicInteger();
    AtomicInteger raceRejected = new AtomicInteger();

    CyclicBarrier barrier = new CyclicBarrier(RACE_THREADS);
    ExecutorService pool = Executors.newFixedThreadPool(RACE_THREADS);
    try {
      List<Future<?>> futures = new ArrayList<>(RACE_THREADS);
      for (int i = 0; i < GUILDS_PER_BATCH; i++) {
        GuildFixture fx = batch.get(i);
        final int idx = i;
        futures.add(pool.submit((Callable<Void>) () -> {
          barrier.await();
          try {
            GuildDao.Change ch = guildDao.kick(fx.masterCharId(), fx.guildKey(), fx.memberName());
            require(ch.changed(), "Concurrent kick must succeed");
          } catch (Throwable failure) {
            trackBusy(failure, sqliteBusy);
            throw new RuntimeException(failure);
          }
          return null;
        }));
        futures.add(pool.submit((Callable<Void>) () -> {
          barrier.await();
          try {
            CombatSettlementReceipt r = L087_ExpeditionSiegeEligibilityGuard.settleSiegeZoneBattleStrict(
                p12Dao, "race-kick-" + idx, Math.toIntExact(fx.memberCharId()),
                Math.toIntExact(fx.guildId()), 500 + idx, true,
                List.of(Math.toIntExact(fx.memberCharId())), TREASURY_REWARD, WAR_POINT_DELTA,
                System.currentTimeMillis());
            if (r.ok()) {
              raceOk.incrementAndGet();
            } else {
              raceRejected.incrementAndGet();
            }
          } catch (Throwable failure) {
            trackBusy(failure, sqliteBusy);
            throw new RuntimeException(failure);
          }
          return null;
        }));
      }
      awaitAll(futures);
    } finally {
      pool.shutdownNow();
    }

    int postKickRejected = 0;
    for (int i = 0; i < GUILDS_PER_BATCH; i++) {
      GuildFixture fx = batch.get(i);
      CombatSettlementReceipt r = L087_ExpeditionSiegeEligibilityGuard.settleSiegeZoneBattleStrict(
          p12Dao, "post-kick-" + i, Math.toIntExact(fx.memberCharId()),
          Math.toIntExact(fx.guildId()), 600 + i, true,
          List.of(Math.toIntExact(fx.memberCharId())), TREASURY_REWARD, WAR_POINT_DELTA,
          System.currentTimeMillis());
      if (!r.ok()) {
        postKickRejected++;
      }
    }

    System.out.println(
        "[GUARDED_32T_KICK] raceSiege(ok="
            + raceOk.get()
            + ",rej="
            + raceRejected.get()
            + ") postKickSiegeRejected="
            + postKickRejected
            + "/"
            + GUILDS_PER_BATCH
            + " sqliteBusy="
            + sqliteBusy.get());

    require(raceOk.get() + raceRejected.get() == GUILDS_PER_BATCH, "Every kick race siege attempt accounted");
    require(postKickRejected == GUILDS_PER_BATCH, "Post-kick siege settlement must reject 100%");
  }

  private static void run32TNoviceSiegeBarrage(
      Database db, P12WaveStateDao p12Dao, AtomicInteger sqliteBusy) throws Exception {
    List<GuildFixture> noviceGuilds = createGuildFixtures(db, "r32_nov", GUILDS_PER_BATCH, 3, 1);
    AtomicInteger noviceRejected = new AtomicInteger();
    CyclicBarrier barrier = new CyclicBarrier(RACE_THREADS);
    ExecutorService pool = Executors.newFixedThreadPool(RACE_THREADS);
    try {
      List<Future<?>> futures = new ArrayList<>(RACE_THREADS);
      for (int i = 0; i < RACE_THREADS; i++) {
        GuildFixture fx = noviceGuilds.get(i % GUILDS_PER_BATCH);
        final int idx = i;
        futures.add(pool.submit((Callable<Void>) () -> {
          barrier.await();
          try {
            int actor = (idx % 2 == 0) ? Math.toIntExact(fx.masterCharId()) : Math.toIntExact(fx.memberCharId());
            CombatSettlementReceipt r = L087_ExpeditionSiegeEligibilityGuard.settleSiegeZoneBattleStrict(
                p12Dao, "novice-32t-" + idx, actor, Math.toIntExact(fx.guildId()), 700 + idx, true,
                List.of(actor), TREASURY_REWARD, WAR_POINT_DELTA, System.currentTimeMillis());
            if (!r.ok()) {
              noviceRejected.incrementAndGet();
            }
          } catch (Throwable failure) {
            trackBusy(failure, sqliteBusy);
            throw new RuntimeException(failure);
          }
          return null;
        }));
      }
      awaitAll(futures);
    } finally {
      pool.shutdownNow();
    }

    long noviceZones = countNoviceZoneOwners(db);
    System.out.println(
        "[GUARDED_32T_NOVICE] noviceSiegeRejected="
            + noviceRejected.get()
            + "/"
            + RACE_THREADS
            + " noviceZoneOwner="
            + noviceZones
            + " sqliteBusy="
            + sqliteBusy.get());

    require(noviceRejected.get() == RACE_THREADS, "32T novice siege must reject 100%");
    require(noviceZones == 0L, "Novice guilds must own 0 siege zones");
  }

  private static void dissolveAndPurge(P12WaveStateDao p12Dao, GuildDao guildDao, GuildFixture fx) {
    GuildDao.Dissolution breakup = guildDao.breakup(fx.masterCharId(), fx.guildKey());
    require(breakup.changed(), "Concurrent breakup must succeed");
    p12Dao.runAtomic(true, conn -> {
      GuildExpeditionService.ensureSchema(conn);
      L087_GuildDisbandTreasuryGuard.purgeOrphanedGuildDomainTables(conn, fx.guildId(), false);
      return null;
    });
  }

  private static void attemptStrictExpedition(
      P12WaveStateDao p12Dao, GuildFixture fx, int stageHash, AtomicInteger ok, AtomicInteger rejected) {
    try {
      long runId = L087_ExpeditionSiegeEligibilityGuard.startExpeditionStrict(
          p12Dao, Math.toIntExact(fx.guildId()), fx.guildKey(), stageHash, BOSS_MAX_HP);
      require(runId > 0L, "Pre-breakup strict expedition must return positive runId");
      ok.incrementAndGet();
    } catch (BusinessRejectionException expected) {
      rejected.incrementAndGet();
    }
  }

  private static Database openIsolatedDb(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    db.applySchema();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_rule("
              + "key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_guild("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, guild_id TEXT NOT NULL UNIQUE, "
              + "promotion TEXT NOT NULL DEFAULT '', master_character_id INTEGER, "
              + "level INTEGER NOT NULL DEFAULT 1, capacity INTEGER NOT NULL DEFAULT 50, "
              + "novice INTEGER NOT NULL DEFAULT 0, hidden INTEGER NOT NULL DEFAULT 0, "
              + "notice_title TEXT NOT NULL DEFAULT '', notice_content TEXT NOT NULL DEFAULT '', "
              + "notice_writer TEXT NOT NULL DEFAULT '', notice_time INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_member("
              + "character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, "
              + "grade TEXT NOT NULL, memo TEXT NOT NULL DEFAULT '', title TEXT NOT NULL DEFAULT '', "
              + "contribution INTEGER NOT NULL DEFAULT 0, coin INTEGER NOT NULL DEFAULT 0, "
              + "joined_at INTEGER NOT NULL DEFAULT 1)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_application("
              + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
              + "memo TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL DEFAULT 1, "
              + "PRIMARY KEY(guild_id, character_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_invitation("
              + "guild_id INTEGER NOT NULL, character_id INTEGER NOT NULL, "
              + "inviter_id INTEGER NOT NULL, created_at INTEGER NOT NULL DEFAULT 1, "
              + "PRIMARY KEY(guild_id, character_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_novice_guild("
              + "character_id INTEGER PRIMARY KEY, state TEXT NOT NULL, "
              + "updated_at INTEGER NOT NULL DEFAULT 1)");
      GuildExpeditionService.ensureSchema(conn);
    }
    return db;
  }

  private static List<GuildFixture> createGuildFixtures(
      Database db, String prefix, int count, int level, int novice) throws SQLException {
    AccountDao accounts = new AccountDao(db);
    CharacterDao characters = new CharacterDao(db);
    List<GuildFixture> fixtures = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      var acc = accounts.findOrCreate(prefix + "_acc_" + i, "");
      var master = characters.create(acc.id(), 0, prefix + "_M_" + i, 11);
      var member = characters.create(acc.id(), 1, prefix + "_U_" + i, 11);
      String guildKey = prefix + "_G_" + i;
      long guildId = insertGuild(db, guildKey, master.id(), level, novice);
      insertMember(db, master.id(), guildId, "MASTER");
      insertMember(db, member.id(), guildId, "NORMAL");
      fixtures.add(new GuildFixture(guildId, guildKey, master.id(), member.id(), member.name()));
    }
    return fixtures;
  }

  private static long insertGuild(
      Database db, String guildKey, long masterId, int level, int novice) throws SQLException {
    String sql =
        "INSERT INTO game_guild(guild_id, master_character_id, level, capacity, novice) "
            + "VALUES(?, ?, ?, 50, ?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setString(1, guildKey);
      ps.setLong(2, masterId);
      ps.setInt(3, level);
      ps.setInt(4, novice);
      ps.executeUpdate();
      try (ResultSet rs = ps.getGeneratedKeys()) {
        if (!rs.next()) {
          throw new IllegalStateException("Failed to insert guild " + guildKey);
        }
        return rs.getLong(1);
      }
    }
  }

  private static void insertMember(Database db, long characterId, long guildId, String grade)
      throws SQLException {
    String sql =
        "INSERT INTO guild_member(character_id, guild_id, grade, joined_at) VALUES(?, ?, ?, 1)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, guildId);
      ps.setString(3, grade);
      ps.executeUpdate();
    }
  }

  private static long countOrphanActiveRuns(Database db) throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM guild_expedition_run r "
            + "WHERE r.settled = 0 AND NOT EXISTS (SELECT 1 FROM game_guild g WHERE g.id = r.guild_id)";
    return queryCount(db, sql);
  }

  private static long countDissolvedZoneOwners(Database db) throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM guild_siege_zone z "
            + "WHERE z.state = 'OCCUPIED' AND NOT EXISTS (SELECT 1 FROM game_guild g WHERE g.id = z.owner_guild_id)";
    return queryCount(db, sql);
  }

  private static long countNoviceZoneOwners(Database db) throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM guild_siege_zone z "
            + "INNER JOIN game_guild g ON g.id = z.owner_guild_id "
            + "WHERE z.state = 'OCCUPIED' AND g.novice != 0";
    return queryCount(db, sql);
  }

  private static long countIdempotencyRows(Database db, String scopedId) throws SQLException {
    String sql = "SELECT COUNT(*) FROM guild_settlement_idempotency WHERE settlement_id = ?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, scopedId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long queryCount(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void requireRejected(Runnable action, String message) {
    boolean rejected = false;
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      rejected = true;
    }
    require(rejected, message);
  }

  private static void awaitAll(List<Future<?>> futures) throws Exception {
    for (Future<?> future : futures) {
      future.get();
    }
  }

  private static void trackBusy(Throwable failure, AtomicInteger sqliteBusy) {
    Throwable cur = failure;
    while (cur != null) {
      String msg = cur.getMessage();
      if (msg != null && (msg.contains("SQLITE_BUSY") || msg.contains("database is locked"))) {
        sqliteBusy.incrementAndGet();
        return;
      }
      cur = cur.getCause();
    }
  }

  private static void deleteSqliteFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }
}
