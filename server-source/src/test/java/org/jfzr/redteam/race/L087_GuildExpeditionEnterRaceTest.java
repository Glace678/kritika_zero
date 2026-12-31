// 【模块职责】32 线程实弹复现公会远征入场 TOCTOU 竞态，并回归验证 L087_GuildExpeditionEntryGuard 原子防线。
// 【上游入口与下游输出】在临时 SQLite 库中并行驱动 GuildDao(breakup/kick/leave) 与远征入场入口，输出基线与防线对比数据。
// 【线程模型与不变量】32 线程 CyclicBarrier 并发竞争；防线路径下解散/被踢/退会后入场拒绝率 100%、孤儿活跃局为 0、sqliteBusy 为 0。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整防线胶囊或远征表结构后运行本测试，确保隔离临时库在 finally 中清理。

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
import org.jfzr.pvp.GuildExpeditionService.ExpeditionActionResult;
import org.jfzr.redteam.guards.L087_GuildExpeditionEntryGuard;
import org.jfzr.redteam.guards.L087_GuildExpeditionEntryGuard.MemberGuildVerification;

public final class L087_GuildExpeditionEnterRaceTest {
  private static final int ROUNDS = 5;
  private static final int GUILDS_PER_ROUND = 16;
  private static final int RACE_THREADS = GUILDS_PER_ROUND * 2;
  private static final int BASE_STAGE_HASH = 9401;
  private static final long BOSS_MAX_HP = 100_000L;

  private L087_GuildExpeditionEnterRaceTest() {}

  private record GuildFixture(
      long guildId, String guildKey, long masterCharId, long memberCharId, String memberName) {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l087-expedition-race-");
    Path baselineDbPath = tempDir.resolve("baseline_race.db");
    Path guardedDbPath = tempDir.resolve("guarded_race.db");
    try {
      verifyBaselineExploit(baselineDbPath);
      verifyGuardedDefense(guardedDbPath);
      System.out.println("PASS: L087_GuildExpeditionEnterRaceTest");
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
      List<GuildFixture> allFixtures = new ArrayList<>();
      AtomicInteger sqliteBusy = new AtomicInteger();

      for (int round = 0; round < ROUNDS; round++) {
        List<GuildFixture> batch = createGuildFixtures(db, "base_r" + round, GUILDS_PER_ROUND);
        allFixtures.addAll(batch);
        runBaselineBreakupRaceRound(guildDao, p12Dao, batch, BASE_STAGE_HASH + round, sqliteBusy);
      }

      long scenario3aOrphans = countOrphanActiveRuns(db);
      GuildFixture postBreakupFixture = createGuildFixtures(db, "base_3b", 1).get(0);
      GuildDao.Dissolution breakup =
          guildDao.breakup(postBreakupFixture.masterCharId(), postBreakupFixture.guildKey());
      require(breakup.changed(), "SCENARIO_3B baseline breakup must succeed");
      long deterministicRunId =
          GuildExpeditionService.startExpedition(
              p12Dao,
              Math.toIntExact(postBreakupFixture.guildId()),
              postBreakupFixture.guildKey(),
              BASE_STAGE_HASH + 99,
              BOSS_MAX_HP);
      long totalBaselineOrphans = countOrphanActiveRuns(db);

      System.out.println(
          "[BASELINE] SCENARIO_3A_orphans="
              + scenario3aOrphans
              + " SCENARIO_3B_runId="
              + deterministicRunId
              + " totalOrphanActiveRuns="
              + totalBaselineOrphans
              + " guildsTested="
              + allFixtures.size()
              + " sqliteBusy="
              + sqliteBusy.get());

      require(scenario3aOrphans > 0L, "Baseline SCENARIO_3A must reproduce orphan ACTIVE runs");
      require(deterministicRunId > 0L, "Baseline SCENARIO_3B must reproduce post-breakup orphan run");
      require(totalBaselineOrphans > scenario3aOrphans, "Baseline SCENARIO_3B must add orphan row");
    }
  }

  private static void verifyGuardedDefense(Path dbPath) throws Exception {
    try (Database db = openIsolatedDb(dbPath)) {
      GuildDao guildDao = new GuildDao(db);
      P12WaveStateDao p12Dao = new P12WaveStateDao(db);
      AtomicInteger sqliteBusy = new AtomicInteger();

      verifyGuardedBreakupRace3A(db, guildDao, p12Dao, sqliteBusy);
      verifyGuardedDeterministicPostBreakup3B(db, guildDao, p12Dao, sqliteBusy);
      verifyGuardedKickAndLeaveRaces(db, guildDao, p12Dao, sqliteBusy);
      verifyGuardedBoundaryAndDedup(db, p12Dao, sqliteBusy);

      require(sqliteBusy.get() == 0, "Guarded regression must keep sqliteBusy == 0, got " + sqliteBusy.get());
    }
  }

  private static void verifyGuardedBreakupRace3A(
      Database db, GuildDao guildDao, P12WaveStateDao p12Dao, AtomicInteger sqliteBusy)
      throws Exception {
    int totalGuilds = ROUNDS * GUILDS_PER_ROUND;
    AtomicInteger raceRejectedNoGuild = new AtomicInteger();
    AtomicInteger racePreBreakupOk = new AtomicInteger();
    AtomicInteger postBreakupRejected = new AtomicInteger();
    List<GuildFixture> dissolvedFixtures = new ArrayList<>(totalGuilds);

    for (int round = 0; round < ROUNDS; round++) {
      List<GuildFixture> batch = createGuildFixtures(db, "guard_r" + round, GUILDS_PER_ROUND);
      dissolvedFixtures.addAll(batch);
      int stageHash = BASE_STAGE_HASH + round;
      runGuardedBreakupRaceRound(
          guildDao, p12Dao, batch, stageHash, racePreBreakupOk, raceRejectedNoGuild, sqliteBusy);
    }

    // 针对全部 80 个已解散公会再次执行确定性入场，验证解散后 100% 返回 RESULT_NO_GUILD 且不新增任何活跃局
    for (int i = 0; i < dissolvedFixtures.size(); i++) {
      GuildFixture fixture = dissolvedFixtures.get(i);
      ExpeditionActionResult res =
          L087_GuildExpeditionEntryGuard.enterExpeditionStageAtomic(
              p12Dao,
              Math.toIntExact(fixture.memberCharId()),
              BASE_STAGE_HASH + 1000 + i,
              BOSS_MAX_HP,
              GuildExpeditionService.MIN_EXPEDITION_GUILD_LEVEL);
      require(
          res.resultCode() == GuildExpeditionService.RESULT_NO_GUILD && res.runId() == 0L,
          "Post-breakup guarded enter must return RESULT_NO_GUILD");
      postBreakupRejected.incrementAndGet();
    }

    long liveOrphanActiveRuns = countOrphanActiveRuns(db);
    System.out.println(
        "[GUARDED_3A] totalGuilds="
            + totalGuilds
            + " racePreBreakupOk="
            + racePreBreakupOk.get()
            + " raceRejectedNoGuild="
            + raceRejectedNoGuild.get()
            + " postBreakupRejected="
            + postBreakupRejected.get()
            + "/"
            + totalGuilds
            + " liveOrphanActiveRuns="
            + liveOrphanActiveRuns
            + " sqliteBusy="
            + sqliteBusy.get());

    require(
        racePreBreakupOk.get() + raceRejectedNoGuild.get() == totalGuilds,
        "Every guarded 3A enter attempt must either commit before breakup or fail with RESULT_NO_GUILD");
    require(postBreakupRejected.get() == totalGuilds, "All post-breakup enter attempts must be rejected");
    require(liveOrphanActiveRuns == 0L, "Guarded 3A liveOrphanActiveRuns must be strictly 0");
  }

  private static void verifyGuardedDeterministicPostBreakup3B(
      Database db, GuildDao guildDao, P12WaveStateDao p12Dao, AtomicInteger sqliteBusy)
      throws Exception {
    GuildFixture fixture = createGuildFixtures(db, "guard_3b", 1).get(0);
    GuildDao.Dissolution breakup = guildDao.breakup(fixture.masterCharId(), fixture.guildKey());
    require(breakup.changed(), "Guarded SCENARIO_3B breakup must succeed");

    ExpeditionActionResult enterRes =
        L087_GuildExpeditionEntryGuard.enterExpeditionStageAtomic(
            p12Dao,
            Math.toIntExact(fixture.memberCharId()),
            BASE_STAGE_HASH + 2000,
            BOSS_MAX_HP,
            GuildExpeditionService.MIN_EXPEDITION_GUILD_LEVEL);
    require(
        enterRes.resultCode() == GuildExpeditionService.RESULT_NO_GUILD && enterRes.runId() == 0L,
        "Guarded SCENARIO_3B enter must return RESULT_NO_GUILD");

    boolean guildCheckRejected = false;
    try {
      p12Dao.runAtomic(
          true,
          conn -> {
            L087_GuildExpeditionEntryGuard.requireGuildExistsAndEligibleAtomic(
                conn,
                Math.toIntExact(fixture.guildId()),
                GuildExpeditionService.MIN_EXPEDITION_GUILD_LEVEL);
            return null;
          });
    } catch (BusinessRejectionException expected) {
      guildCheckRejected = true;
    }
    require(guildCheckRejected, "requireGuildExistsAndEligibleAtomic must reject dissolved guild");

    MemberGuildVerification memberCheck =
        p12Dao.runAtomic(
            true,
            conn ->
                L087_GuildExpeditionEntryGuard.requireActiveMemberAndGuildAtomic(
                    conn,
                    Math.toIntExact(fixture.memberCharId()),
                    Math.toIntExact(fixture.guildId()),
                    GuildExpeditionService.MIN_EXPEDITION_GUILD_LEVEL));
    require(
        !memberCheck.ok() && memberCheck.resultCode() == GuildExpeditionService.RESULT_NO_GUILD,
        "requireActiveMemberAndGuildAtomic must fail-closed after breakup");

    long orphans = countOrphanActiveRuns(db);
    System.out.println(
        "[GUARDED_3B] enterResultCode="
            + enterRes.resultCode()
            + " guildCheckRejected="
            + guildCheckRejected
            + " liveOrphanActiveRuns="
            + orphans
            + " sqliteBusy="
            + sqliteBusy.get());
    require(orphans == 0L, "Guarded SCENARIO_3B must write 0 orphan active runs");
  }

  private static void verifyGuardedKickAndLeaveRaces(
      Database db, GuildDao guildDao, P12WaveStateDao p12Dao, AtomicInteger sqliteBusy)
      throws Exception {
    List<GuildFixture> kickFixtures = createGuildFixtures(db, "guard_kick", GUILDS_PER_ROUND);
    int kickPostRejected = runKickOrLeaveRace(guildDao, p12Dao, kickFixtures, true, sqliteBusy);

    List<GuildFixture> leaveFixtures = createGuildFixtures(db, "guard_leave", GUILDS_PER_ROUND);
    int leavePostRejected = runKickOrLeaveRace(guildDao, p12Dao, leaveFixtures, false, sqliteBusy);

    System.out.println(
        "[GUARDED_KICK_LEAVE] kickPostRejected="
            + kickPostRejected
            + "/"
            + kickFixtures.size()
            + " leavePostRejected="
            + leavePostRejected
            + "/"
            + leaveFixtures.size()
            + " sqliteBusy="
            + sqliteBusy.get());

    require(kickPostRejected == kickFixtures.size(), "100% of kicked members must be rejected");
    require(leavePostRejected == leaveFixtures.size(), "100% of left members must be rejected");
  }

  private static int runKickOrLeaveRace(
      GuildDao guildDao,
      P12WaveStateDao p12Dao,
      List<GuildFixture> fixtures,
      boolean isKick,
      AtomicInteger sqliteBusy)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(fixtures.size() * 2);
    CyclicBarrier barrier = new CyclicBarrier(fixtures.size() * 2);
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < fixtures.size(); i++) {
        GuildFixture f = fixtures.get(i);
        int stageHash = BASE_STAGE_HASH + (isKick ? 3000 : 4000) + i;
        futures.add(
            pool.submit(
                () -> {
                  barrier.await();
                  try {
                    GuildDao.Change change =
                        isKick
                            ? guildDao.kick(f.masterCharId(), f.guildKey(), f.memberName())
                            : guildDao.leave(f.memberCharId(), f.guildKey());
                    require(change.changed(), (isKick ? "kick" : "leave") + " must succeed");
                  } catch (Throwable failure) {
                    trackBusy(failure, sqliteBusy);
                    throw failure;
                  }
                  return null;
                }));
        futures.add(
            pool.submit(
                () -> {
                  barrier.await();
                  try {
                    ExpeditionActionResult res =
                        L087_GuildExpeditionEntryGuard.enterExpeditionStageAtomic(
                            p12Dao,
                            Math.toIntExact(f.memberCharId()),
                            stageHash,
                            BOSS_MAX_HP,
                            GuildExpeditionService.MIN_EXPEDITION_GUILD_LEVEL);
                    require(
                        res.resultCode() == GuildExpeditionService.RESULT_OK
                            || res.resultCode() == GuildExpeditionService.RESULT_NO_GUILD,
                        "Concurrent kick/leave enter must return OK or NO_GUILD, got "
                            + res.resultCode());
                  } catch (Throwable failure) {
                    trackBusy(failure, sqliteBusy);
                    throw failure;
                  }
                  return null;
                }));
      }
      awaitAll(futures);
    } finally {
      pool.shutdownNow();
    }

    int postRejected = 0;
    for (int i = 0; i < fixtures.size(); i++) {
      GuildFixture f = fixtures.get(i);
      ExpeditionActionResult postRes =
          L087_GuildExpeditionEntryGuard.enterExpeditionStageAtomic(
              p12Dao,
              Math.toIntExact(f.memberCharId()),
              BASE_STAGE_HASH + (isKick ? 3500 : 4500) + i,
              BOSS_MAX_HP,
              GuildExpeditionService.MIN_EXPEDITION_GUILD_LEVEL);
      require(
          postRes.resultCode() == GuildExpeditionService.RESULT_NO_GUILD && postRes.runId() == 0L,
          "Post " + (isKick ? "kick" : "leave") + " enter must return RESULT_NO_GUILD");
      postRejected++;
    }
    return postRejected;
  }

  private static void verifyGuardedBoundaryAndDedup(
      Database db, P12WaveStateDao p12Dao, AtomicInteger sqliteBusy) throws Exception {
    GuildFixture activeGuild = createGuildFixtures(db, "guard_norm", 1).get(0);
    ExpeditionActionResult first =
        L087_GuildExpeditionEntryGuard.enterExpeditionStageAtomic(
            p12Dao,
            Math.toIntExact(activeGuild.memberCharId()),
            BASE_STAGE_HASH + 5000,
            BOSS_MAX_HP,
            GuildExpeditionService.MIN_EXPEDITION_GUILD_LEVEL);
    require(first.ok() && first.runId() > 0L, "Normal member single entry must succeed");

    ExpeditionActionResult dup =
        L087_GuildExpeditionEntryGuard.enterExpeditionStageAtomic(
            p12Dao,
            Math.toIntExact(activeGuild.masterCharId()),
            BASE_STAGE_HASH + 5000,
            BOSS_MAX_HP,
            GuildExpeditionService.MIN_EXPEDITION_GUILD_LEVEL);
    require(
        dup.resultCode() == GuildExpeditionService.RESULT_ALREADY_ACTIVE,
        "Duplicate active stage entry must return RESULT_ALREADY_ACTIVE");

    // 同公会 8 线程并发入场同一新关卡：必须严格只有 1 次 RESULT_OK，其余 7 次 RESULT_ALREADY_ACTIVE
    int concurrentMembers = 8;
    ExecutorService pool = Executors.newFixedThreadPool(concurrentMembers);
    CyclicBarrier barrier = new CyclicBarrier(concurrentMembers);
    AtomicInteger okCount = new AtomicInteger();
    AtomicInteger alreadyActiveCount = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int i = 0; i < concurrentMembers; i++) {
        long actorId = (i % 2 == 0) ? activeGuild.masterCharId() : activeGuild.memberCharId();
        futures.add(
            pool.submit(
                () -> {
                  barrier.await();
                  try {
                    ExpeditionActionResult res =
                        L087_GuildExpeditionEntryGuard.enterExpeditionStageAtomic(
                            p12Dao,
                            Math.toIntExact(actorId),
                            BASE_STAGE_HASH + 5001,
                            BOSS_MAX_HP,
                            GuildExpeditionService.MIN_EXPEDITION_GUILD_LEVEL);
                    if (res.resultCode() == GuildExpeditionService.RESULT_OK) {
                      okCount.incrementAndGet();
                    } else if (res.resultCode() == GuildExpeditionService.RESULT_ALREADY_ACTIVE) {
                      alreadyActiveCount.incrementAndGet();
                    } else {
                      throw new AssertionError("Unexpected dedup resultCode: " + res.resultCode());
                    }
                  } catch (Throwable failure) {
                    trackBusy(failure, sqliteBusy);
                    throw failure;
                  }
                  return null;
                }));
      }
      awaitAll(futures);
    } finally {
      pool.shutdownNow();
    }
    require(okCount.get() == 1, "Concurrent same-stage entry must create exactly 1 run");
    require(
        alreadyActiveCount.get() == concurrentMembers - 1,
        "All other concurrent same-stage entries must return RESULT_ALREADY_ACTIVE");

    // 新手公会、低等级公会、非法参数边界
    long noviceMemberId = createSingleMemberGuild(db, "novice_g", 5, 1);
    ExpeditionActionResult noviceRes =
        L087_GuildExpeditionEntryGuard.enterExpeditionStageAtomic(
            p12Dao,
            Math.toIntExact(noviceMemberId),
            BASE_STAGE_HASH + 5002,
            BOSS_MAX_HP,
            GuildExpeditionService.MIN_EXPEDITION_GUILD_LEVEL);
    require(
        noviceRes.resultCode() == GuildExpeditionService.RESULT_NOVICE_GUILD_FORBIDDEN,
        "Novice guild must be rejected with RESULT_NOVICE_GUILD_FORBIDDEN");

    long lowLvlMemberId = createSingleMemberGuild(db, "lowlvl_g", 1, 0);
    ExpeditionActionResult lowLvlRes =
        L087_GuildExpeditionEntryGuard.enterExpeditionStageAtomic(
            p12Dao,
            Math.toIntExact(lowLvlMemberId),
            BASE_STAGE_HASH + 5003,
            BOSS_MAX_HP,
            GuildExpeditionService.MIN_EXPEDITION_GUILD_LEVEL);
    require(
        lowLvlRes.resultCode() == GuildExpeditionService.RESULT_GUILD_LEVEL_TOO_LOW,
        "Low-level guild must be rejected with RESULT_GUILD_LEVEL_TOO_LOW");

    ExpeditionActionResult invalidRes =
        L087_GuildExpeditionEntryGuard.enterExpeditionStageAtomic(
            p12Dao, 0, BASE_STAGE_HASH + 5004, BOSS_MAX_HP, 2);
    require(
        invalidRes.resultCode() == GuildExpeditionService.RESULT_INVALID_STATE,
        "Invalid parameters must return RESULT_INVALID_STATE");

    System.out.println(
        "[GUARDED_BOUNDARY] singleOk=true concurrentOk="
            + okCount.get()
            + " concurrentAlreadyActive="
            + alreadyActiveCount.get()
            + " noviceCode="
            + noviceRes.resultCode()
            + " lowLvlCode="
            + lowLvlRes.resultCode());
  }

  private static void runBaselineBreakupRaceRound(
      GuildDao guildDao,
      P12WaveStateDao p12Dao,
      List<GuildFixture> batch,
      int stageHash,
      AtomicInteger sqliteBusy)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(RACE_THREADS);
    CyclicBarrier barrier = new CyclicBarrier(RACE_THREADS);
    List<Future<?>> futures = new ArrayList<>(RACE_THREADS);
    try {
      for (GuildFixture fixture : batch) {
        futures.add(
            pool.submit(
                (Callable<Void>)
                    () -> {
                      barrier.await();
                      try {
                        guildDao.breakup(fixture.masterCharId(), fixture.guildKey());
                      } catch (Throwable failure) {
                        trackBusy(failure, sqliteBusy);
                        throw failure;
                      }
                      return null;
                    }));
        futures.add(
            pool.submit(
                (Callable<Void>)
                    () -> {
                      barrier.await();
                      try {
                        GuildExpeditionService.enterExpeditionStage(
                            p12Dao,
                            Math.toIntExact(fixture.memberCharId()),
                            stageHash,
                            BOSS_MAX_HP);
                      } catch (Throwable failure) {
                        trackBusy(failure, sqliteBusy);
                        throw failure;
                      }
                      return null;
                    }));
      }
      awaitAll(futures);
    } finally {
      pool.shutdownNow();
    }
  }

  private static void runGuardedBreakupRaceRound(
      GuildDao guildDao,
      P12WaveStateDao p12Dao,
      List<GuildFixture> batch,
      int stageHash,
      AtomicInteger preBreakupOk,
      AtomicInteger rejectedNoGuild,
      AtomicInteger sqliteBusy)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(RACE_THREADS);
    CyclicBarrier barrier = new CyclicBarrier(RACE_THREADS);
    List<Future<?>> futures = new ArrayList<>(RACE_THREADS);
    try {
      for (GuildFixture fixture : batch) {
        futures.add(
            pool.submit(
                (Callable<Void>)
                    () -> {
                      barrier.await();
                      try {
                        GuildDao.Dissolution change =
                            guildDao.breakup(fixture.masterCharId(), fixture.guildKey());
                        require(change.changed(), "Guarded 3A breakup must succeed");
                        cleanupDissolvedGuildActiveRuns(p12Dao, fixture.guildId());
                      } catch (Throwable failure) {
                        trackBusy(failure, sqliteBusy);
                        throw failure;
                      }
                      return null;
                    }));
        futures.add(
            pool.submit(
                (Callable<Void>)
                    () -> {
                      barrier.await();
                      try {
                        ExpeditionActionResult res =
                            L087_GuildExpeditionEntryGuard.enterExpeditionStageAtomic(
                                p12Dao,
                                Math.toIntExact(fixture.memberCharId()),
                                stageHash,
                                BOSS_MAX_HP,
                                GuildExpeditionService.MIN_EXPEDITION_GUILD_LEVEL);
                        if (res.resultCode() == GuildExpeditionService.RESULT_OK) {
                          preBreakupOk.incrementAndGet();
                        } else if (res.resultCode() == GuildExpeditionService.RESULT_NO_GUILD) {
                          rejectedNoGuild.incrementAndGet();
                        } else {
                          throw new AssertionError("Unexpected 3A resultCode: " + res.resultCode());
                        }
                      } catch (Throwable failure) {
                        trackBusy(failure, sqliteBusy);
                        throw failure;
                      }
                      return null;
                    }));
      }
      awaitAll(futures);
    } finally {
      pool.shutdownNow();
    }
  }

  private static void cleanupDissolvedGuildActiveRuns(P12WaveStateDao p12Dao, long guildId) {
    p12Dao.runAtomic(
        true,
        conn -> {
          GuildExpeditionService.ensureSchema(conn);
          try (PreparedStatement ps =
              conn.prepareStatement(
                  "UPDATE guild_expedition_run SET state='CANCELLED', settled=1, completed_at=? "
                      + "WHERE guild_id=? AND settled=0")) {
            ps.setLong(1, System.currentTimeMillis());
            ps.setLong(2, guildId);
            ps.executeUpdate();
          }
          return null;
        });
  }

  private static Database openIsolatedDb(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    db.applySchema();
    createGuildTables(db);
    return db;
  }

  private static void createGuildTables(Database db) throws SQLException {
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
  }

  private static List<GuildFixture> createGuildFixtures(Database db, String prefix, int count)
      throws SQLException {
    AccountDao accounts = new AccountDao(db);
    CharacterDao characters = new CharacterDao(db);
    List<GuildFixture> fixtures = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      var acc = accounts.findOrCreate(prefix + "_acc_" + i, "");
      var master = characters.create(acc.id(), 0, prefix + "_M_" + i, 11);
      var member = characters.create(acc.id(), 1, prefix + "_U_" + i, 11);
      String guildKey = prefix + "_G_" + i;
      long guildId = insertGuild(db, guildKey, master.id(), 3, 0);
      insertMember(db, master.id(), guildId, "MASTER");
      insertMember(db, member.id(), guildId, "NORMAL");
      fixtures.add(new GuildFixture(guildId, guildKey, master.id(), member.id(), member.name()));
    }
    return fixtures;
  }

  private static long createSingleMemberGuild(
      Database db, String prefix, int level, int novice) throws SQLException {
    AccountDao accounts = new AccountDao(db);
    CharacterDao characters = new CharacterDao(db);
    var acc = accounts.findOrCreate(prefix + "_acc", "");
    var master = characters.create(acc.id(), 0, prefix + "_M", 11);
    long guildId = insertGuild(db, prefix + "_G", master.id(), level, novice);
    insertMember(db, master.id(), guildId, "MASTER");
    return master.id();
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
          throw new IllegalStateException("Failed to insert test guild " + guildKey);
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
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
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
