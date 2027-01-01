// 【模块职责】32 线程实弹复现解散 25 表遗漏/幽灵据点/黑洞钻石，并验证 L087_GuildDisbandCascadeV2Guard 全量防线。
// 【上游入口与下游输出】在隔离临时 SQLite 库中运行基线复现段与防线验证段，输出结构化验收日志并自动清理临时目录。
// 【线程模型与不变量】32 线程 CyclicBarrier 并发压测；防线路径 25 表残留为 0、守恒误差为 0、拒绝率 100%、SQLITE_BUSY 为 0。
// 【安全修改指南（供人类与轻量 AI 阅读）】用 JDK 21 直接编译运行本类即可完成基线复现与 V2 防线回归，不依赖真实存档。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.WriteTxn;
import org.jfzr.pvp.GuildCompetitionStore;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.redteam.guards.L087_GuildDisbandCascadeV2Guard;

public final class L087_GuildDisbandTreasuryV2RaceTest {
  private static final int TOTAL_THREADS = 32;
  private static final long INITIAL_TREASURY_DIA = 10_000L;
  private static final long INITIAL_MEMBER_WALLET_DIA = 50_000L;
  private static final long RACE_DEPOSIT_DIA = 100L;
  private static final long POST_DISBAND_DIA = 5_000L;
  private static final int POST_ATTEMPTS = 5;

  private static int checks = 0;

  private L087_GuildDisbandTreasuryV2RaceTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l087-v2-disband-race-");
    try {
      verifyBaselineScenario2StaticOrphans(tempDir.resolve("baseline_s2.db"));
      verifyBaselineScenario4ConcurrentBlackHole(tempDir.resolve("baseline_s4.db"));
      verifyBaselineScenario9IdempotentAndGhostZone(tempDir.resolve("baseline_s9.db"));
      verifyGuarded32ThreadRaceAndAll25Tables(tempDir.resolve("guarded_32t_v2.db"));
      verifyRejectNonZeroAndMinimalDbDegradation(tempDir.resolve("edge_cases.db"));
      System.out.println("PASS L087_GuildDisbandTreasuryV2RaceTest (" + checks + " checks)");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyBaselineScenario2StaticOrphans(Path dbPath) throws Exception {
    try (Database db = openInitializedDb(dbPath)) {
      long guildId = 9001L;
      seedGuildAndAll25Tables(db, guildId, "L087_V2_S2", 1001L, 1002L, INITIAL_TREASURY_DIA, 10);
      GuildDao.Dissolution result = new GuildDao(db).breakup(1001L, "L087_V2_S2");
      check(result.result() == 0, "baseline S2 breakup returns 0");

      long orphanDia = GuildExpeditionService.readGuildTreasuryDia(db, guildId);
      Map<String, Long> remain = countAll25Tables(db, guildId);
      int nonZeroMissed = countNonZeroDomainTables(remain);
      System.out.println("[BASELINE_SCENARIO_2] game_guild=" + remain.get("game_guild")
          + " orphan_treasury_dia=" + orphanDia + " nonZeroMissedDomainTables=" + nonZeroMissed);
      check(remain.get("game_guild") == 0L, "baseline S2 game_guild == 0");
      check(orphanDia == INITIAL_TREASURY_DIA, "baseline S2 orphan_treasury_dia == 10000");
      check(nonZeroMissed == 19, "baseline S2 leaves all 19 missed domain tables orphaned");
    }
  }

  private static void verifyBaselineScenario4ConcurrentBlackHole(Path dbPath) throws Exception {
    try (Database db = openInitializedDb(dbPath)) {
      long guildId = 9002L;
      seedGuildAndAll25Tables(db, guildId, "L087_V2_S4", 2001L, 2002L, 0L, 20);
      GuildDao guildDao = new GuildDao(db);
      P12WaveStateDao p12Dao = new P12WaveStateDao(db);
      RaceCounters counters = run32Threads(
          () -> check(guildDao.breakup(2001L, "L087_V2_S4").result() == 0, "S4 breakup ok"),
          idx -> GuildExpeditionService.depositGuildTreasuryDia(p12Dao, (int) guildId, RACE_DEPOSIT_DIA));

      GuildExpeditionService.depositGuildTreasuryDia(p12Dao, (int) guildId, POST_DISBAND_DIA);
      long blackHoleDia = GuildExpeditionService.readGuildTreasuryDia(db, guildId);
      System.out.println("[BASELINE_SCENARIO_4] succeeded=" + counters.succeeded.get()
          + " blackHoleDia=" + blackHoleDia + " sqliteBusy=" + counters.sqliteBusy.get());
      check(blackHoleDia > 0L && blackHoleDia >= POST_DISBAND_DIA, "baseline S4 blackHoleDia > 0");
      check(counters.sqliteBusy.get() == 0, "baseline S4 sqliteBusy == 0");
    }
  }

  private static void verifyBaselineScenario9IdempotentAndGhostZone(Path dbPath) throws Exception {
    try (Database db = openInitializedDb(dbPath)) {
      int guildId = 9001;
      seedGuildAndAll25Tables(db, guildId, "L087_V2_S9", 3001L, 3002L, 0L, 30);
      check(new GuildDao(db).breakup(3001L, "L087_V2_S9").result() == 0, "S9 breakup ok");

      P12WaveStateDao p12Dao = new P12WaveStateDao(db);
      long now = System.currentTimeMillis();
      GuildExpeditionService.depositTreasuryDiaIdempotent(p12Dao, "s9-idemp", guildId, 777L, now);
      GuildExpeditionService.settleSiegeZoneBattle(
          p12Dao, "s9-siege", guildId, 99, true, List.of(), 777L, 0L, now);

      long blackHoleDia = GuildExpeditionService.readGuildTreasuryDia(db, guildId);
      long dissolvedZoneOwner = readSiegeZoneOwner(db, 99);
      System.out.println("[BASELINE_SCENARIO_9] blackHoleDia=" + blackHoleDia
          + " dissolvedZoneOwner=" + dissolvedZoneOwner);
      check(blackHoleDia >= 777L, "baseline S9 reproduces blackHoleDia > 0");
      check(dissolvedZoneOwner == 9001L, "baseline S9 reproduces dissolvedZoneOwner=9001");
    }
  }

  private static void verifyGuarded32ThreadRaceAndAll25Tables(Path dbPath) throws Exception {
    try (Database db = openInitializedDb(dbPath)) {
      int targetId = 9101;
      int controlId = 9102;
      long memberId = 4002L;
      seedGuildAndAll25Tables(db, targetId, "L087_GUARD_T", 4001L, memberId, INITIAL_TREASURY_DIA, 41);
      seedGuildAndAll25Tables(db, controlId, "L087_GUARD_C", 4101L, 4102L, 7_777L, 42);
      setWalletDia(db, memberId, INITIAL_MEMBER_WALLET_DIA);

      P12WaveStateDao p12Dao = new P12WaveStateDao(db);
      verifyLiveGuildGuardedHappyPaths(p12Dao, db, controlId, 4102);

      AtomicLong disbandSnapshotDia = new AtomicLong();
      AtomicInteger directOk = new AtomicInteger();
      AtomicInteger rewardOk = new AtomicInteger();
      RaceCounters counters = run32Threads(
          () -> disbandSnapshotDia.set(executeGuardedDisbandAll25(db, targetId, false)),
          idx -> runGuardedWorker(p12Dao, targetId, memberId, idx, directOk, rewardOk));

      int postDirectRej = runPostDisbandBarrage(
          () -> L087_GuildDisbandCascadeV2Guard.depositGuildTreasuryDiaGuarded(
              p12Dao, targetId, POST_DISBAND_DIA, System.currentTimeMillis()));
      int postIdempRej = runPostDisbandBarrage(
          () -> L087_GuildDisbandCascadeV2Guard.depositTreasuryDiaIdempotentGuarded(
              p12Dao, "post-idemp-" + System.nanoTime(), targetId, 777L, System.currentTimeMillis()));
      int postSiegeRej = runPostDisbandBarrage(
          () -> L087_GuildDisbandCascadeV2Guard.settleSiegeZoneBattleGuarded(
              p12Dao, "post-siege-" + System.nanoTime(), targetId, 88, true,
              List.of(), 777L, 0L, System.currentTimeMillis()));
      int postPointRej = runPostDisbandBarrage(
          () -> L087_GuildDisbandCascadeV2Guard.creditGuildSiegePointGuarded(p12Dao, targetId, 50L));
      check(postDirectRej == POST_ATTEMPTS, "post-disband direct deposit 100% rejected");

      assertGuardedResults(
          db, targetId, controlId, memberId, disbandSnapshotDia.get(),
          directOk.get(), rewardOk.get(), counters, postIdempRej, postSiegeRej, postPointRej);
    }
  }

  private static void verifyLiveGuildGuardedHappyPaths(
      P12WaveStateDao p12Dao, Database db, int guildId, int attendeeId) throws SQLException {
    long now = System.currentTimeMillis();
    long bal1 = L087_GuildDisbandCascadeV2Guard.depositGuildTreasuryDiaGuarded(p12Dao, guildId, 23L, now);
    check(bal1 == 7_800L, "live guild guarded direct deposit updates balance");
    var idemp1 = L087_GuildDisbandCascadeV2Guard.depositTreasuryDiaIdempotentGuarded(
        p12Dao, "live-idemp-1", guildId, 200L, now);
    var idempDup = L087_GuildDisbandCascadeV2Guard.depositTreasuryDiaIdempotentGuarded(
        p12Dao, "live-idemp-1", guildId, 200L, now);
    check(idemp1.ok() && !idemp1.duplicate() && idemp1.primaryValue() == 8_000L, "live idemp deposit ok");
    check(idempDup.ok() && idempDup.duplicate() && idempDup.primaryValue() == 8_000L, "live idemp dup ok");
    var siege1 = L087_GuildDisbandCascadeV2Guard.settleSiegeZoneBattleGuarded(
        p12Dao, "live-siege-1", guildId, 42, true, List.of(attendeeId), 500L, 10L, now);
    var siegeDup = L087_GuildDisbandCascadeV2Guard.settleSiegeZoneBattleGuarded(
        p12Dao, "live-siege-1", guildId, 42, true, List.of(attendeeId), 500L, 10L, now);
    check(siege1.ok() && !siege1.duplicate() && siege1.primaryValue() == 1L, "live siege settle ok");
    check(siegeDup.ok() && siegeDup.duplicate(), "live siege dup ok");
    L087_GuildDisbandCascadeV2Guard.creditGuildSiegePointGuarded(p12Dao, guildId, 300L);
    check(GuildExpeditionService.readGuildTreasuryDia(db, guildId) == 8_500L, "live guild final treasury 8500");
  }

  private static void runGuardedWorker(
      P12WaveStateDao p12Dao, int guildId, long memberId, int idx,
      AtomicInteger directOk, AtomicInteger rewardOk) {
    long now = System.currentTimeMillis();
    if (idx < 15) {
      p12Dao.runAtomic(true, conn -> {
        debitWalletDia(conn, memberId, RACE_DEPOSIT_DIA);
        L087_GuildDisbandCascadeV2Guard.depositGuildTreasuryDiaGuarded(conn, guildId, RACE_DEPOSIT_DIA, now);
        return null;
      });
      directOk.incrementAndGet();
    } else if (idx < 23) {
      L087_GuildDisbandCascadeV2Guard.depositTreasuryDiaIdempotentGuarded(
          p12Dao, "race-idemp-" + idx, guildId, RACE_DEPOSIT_DIA, now);
      rewardOk.incrementAndGet();
    } else if (idx < 27) {
      L087_GuildDisbandCascadeV2Guard.settleSiegeZoneBattleGuarded(
          p12Dao, "race-siege-" + idx, guildId, 51, true, List.of(), RACE_DEPOSIT_DIA, 0L, now);
      rewardOk.incrementAndGet();
    } else {
      L087_GuildDisbandCascadeV2Guard.creditGuildSiegePointGuarded(p12Dao, guildId, 50L);
    }
  }

  private static void assertGuardedResults(
      Database db, int targetId, int controlId, long memberId, long snapshotDia,
      int directOk, int rewardOk, RaceCounters counters,
      int postIdempRej, int postSiegeRej, int postPointRej) throws SQLException {
    long finalWallet = readWalletDia(db, memberId);
    long memberWalletDelta = finalWallet - INITIAL_MEMBER_WALLET_DIA;
    long guildFundsDelta = snapshotDia - INITIAL_TREASURY_DIA - (rewardOk * RACE_DEPOSIT_DIA);
    long conservationError = guildFundsDelta + memberWalletDelta;
    long blackHoleDia = GuildExpeditionService.readGuildTreasuryDia(db, targetId);
    Map<String, Long> targetRemain = countAll25Tables(db, targetId);
    Map<String, Long> controlRemain = countAll25Tables(db, controlId);

    System.out.println("[GUARDED_32T_V2] snapshotDia=" + snapshotDia + " directOk=" + directOk
        + " rewardOk=" + rewardOk + " rejected=" + counters.rejected.get()
        + " conservationError=" + conservationError + " blackHoleDia=" + blackHoleDia
        + " postIdempRej=" + postIdempRej + "/" + POST_ATTEMPTS
        + " postSiegeRej=" + postSiegeRej + "/" + POST_ATTEMPTS
        + " postPointRej=" + postPointRej + "/" + POST_ATTEMPTS
        + " sqliteBusy=" + counters.sqliteBusy.get() + " unexpected=" + counters.unexpected.get());

    check(counters.sqliteBusy.get() == 0, "guarded 32T sqliteBusy == 0");
    check(counters.unexpected.get() == 0, "guarded 32T unexpected errors == 0");
    check(conservationError == 0L, "guarded 32T conservation error == 0");
    check(blackHoleDia == 0L, "guarded 32T blackHoleDia == 0");
    check(postIdempRej == POST_ATTEMPTS, "post-disband idempotent deposit 100% rejected");
    check(postSiegeRej == POST_ATTEMPTS, "post-disband siege battle 100% rejected");
    check(postPointRej == POST_ATTEMPTS, "post-disband siege point credit 100% rejected");
    check(readSiegeZoneOwner(db, 88) == 0L, "no ghost siege zone occupation after disband");
    for (String table : L087_GuildDisbandCascadeV2Guard.ALL_25_GUILD_TABLES) {
      check(targetRemain.get(table) == 0L, "zero remaining rows in " + table);
      check(controlRemain.get(table) >= 1L, "control guild preserved in " + table);
    }
  }

  private static void verifyRejectNonZeroAndMinimalDbDegradation(Path dbPath) throws Exception {
    try (Database db = openInitializedDb(dbPath)) {
      long guildId = 9201L;
      seedGuildAndAll25Tables(db, guildId, "L087_REJ", 5001L, 5002L, INITIAL_TREASURY_DIA, 50);
      boolean rejected = false;
      try {
        executeGuardedDisbandAll25(db, guildId, true);
      } catch (BusinessRejectionException expected) {
        rejected = L087_GuildDisbandCascadeV2Guard.ERR_TREASURY_NON_EMPTY.equals(expected.getMessage());
      }
      check(rejected, "rejectNonZeroTreasury=true throws GUILD_TREASURY_NON_EMPTY");
      check(countAll25Tables(db, guildId).get("game_guild") == 1L, "rollback keeps game_guild");
      execSingleWrite(db, "UPDATE guild_treasury_dia SET balance=0 WHERE guild_id=?", guildId);
      executeGuardedDisbandAll25(db, guildId, true);
      check(countAll25Tables(db, guildId).get("game_guild") == 0L, "zero balance disband succeeds");
    }

    Path minDbPath = dbPath.getParent().resolve("minimal.db");
    try (Database minDb = new Database(minDbPath.toString())) {
      try (Connection conn = minDb.open(); WriteTxn tx = new WriteTxn(conn)) {
        ensureGuildCoreSchema(conn);
        execUpdate(conn,
            "INSERT INTO game_guild(id,guild_id,master_character_id,level,capacity,novice,hidden) "
                + "VALUES(1,'MIN',1,1,10,0,0)");
        L087_GuildDisbandCascadeV2Guard.dissolveGuildCascadeAll25(conn, 1L, true);
        tx.commit();
      }
      try (Connection conn = minDb.open()) {
        check(countByColumn(conn, "game_guild", "id", 1L) == 0L, "minimal DB dissolves cleanly");
      }
    }
  }

  private static int runPostDisbandBarrage(ThrowingTask task) throws Exception {
    int rejected = 0;
    for (int i = 0; i < POST_ATTEMPTS; i++) {
      try {
        task.run();
        throw new AssertionError("Expected GUILD_DISSOLVED rejection");
      } catch (BusinessRejectionException expected) {
        check(
            L087_GuildDisbandCascadeV2Guard.ERR_GUILD_DISSOLVED.equals(expected.getMessage()),
            "rejection code is GUILD_DISSOLVED");
        rejected++;
      }
    }
    return rejected;
  }

  private static long executeGuardedDisbandAll25(
      Database db, long guildId, boolean rejectNonZero) throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      long snapshot = L087_GuildDisbandCascadeV2Guard.dissolveGuildCascadeAll25(
          conn, guildId, rejectNonZero);
      tx.commit();
      return snapshot;
    }
  }

  private record RaceCounters(
      AtomicInteger succeeded, AtomicInteger rejected,
      AtomicInteger sqliteBusy, AtomicInteger unexpected) {}

  @FunctionalInterface
  private interface ThrowingTask {
    void run() throws Exception;
  }

  @FunctionalInterface
  private interface IndexedWorker {
    void run(int workerIndex) throws Exception;
  }

  private static RaceCounters run32Threads(ThrowingTask disbandTask, IndexedWorker worker)
      throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(TOTAL_THREADS);
    ExecutorService pool = Executors.newFixedThreadPool(TOTAL_THREADS);
    RaceCounters counters = new RaceCounters(
        new AtomicInteger(), new AtomicInteger(), new AtomicInteger(), new AtomicInteger());
    List<Future<?>> futures = new ArrayList<>(TOTAL_THREADS);
    futures.add(pool.submit(() -> runThreadTask(barrier, disbandTask, counters, false)));
    for (int i = 0; i < TOTAL_THREADS - 1; i++) {
      int workerIdx = i;
      futures.add(pool.submit(() -> runThreadTask(barrier, () -> worker.run(workerIdx), counters, true)));
    }
    try {
      for (Future<?> future : futures) {
        future.get(30, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }
    return counters;
  }

  private static Void runThreadTask(
      CyclicBarrier barrier, ThrowingTask task, RaceCounters counters, boolean countOutcome)
      throws Exception {
    barrier.await(10, TimeUnit.SECONDS);
    try {
      task.run();
      if (countOutcome) {
        counters.succeeded.incrementAndGet();
      }
    } catch (BusinessRejectionException expected) {
      counters.rejected.incrementAndGet();
    } catch (Throwable failure) {
      if (isSqliteBusy(failure)) {
        counters.sqliteBusy.incrementAndGet();
      } else {
        counters.unexpected.incrementAndGet();
      }
      throw new RuntimeException(failure);
    }
    return null;
  }

  private static Database openInitializedDb(Path dbPath) throws SQLException {
    Database db = new Database(dbPath.toString());
    db.applySchema();
    try (Connection conn = db.open()) {
      ensureGuildCoreSchema(conn);
      GuildDao.ensureLifecycleSchema(conn);
      GuildExpeditionService.ensureSchema(conn);
      GuildExpeditionService.ensureGuildBossSchema(conn);
      GuildCompetitionStore.ensureSchema(conn);
      ensurePvpGuildSiegeSchema(conn);
    }
    return db;
  }

  private static void ensureGuildCoreSchema(Connection conn) throws SQLException {
    try (var st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "guild_id TEXT NOT NULL UNIQUE,promotion TEXT NOT NULL DEFAULT '',"
          + "master_character_id INTEGER,level INTEGER NOT NULL DEFAULT 1,capacity INTEGER NOT NULL,"
          + "novice INTEGER NOT NULL DEFAULT 0,hidden INTEGER NOT NULL DEFAULT 0,"
          + "notice_title TEXT NOT NULL DEFAULT '',notice_content TEXT NOT NULL DEFAULT '',"
          + "notice_writer TEXT NOT NULL DEFAULT '',notice_time INTEGER NOT NULL DEFAULT 0,"
          + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,"
          + "guild_id INTEGER NOT NULL,grade TEXT NOT NULL,memo TEXT NOT NULL DEFAULT '',"
          + "title TEXT NOT NULL DEFAULT '',contribution INTEGER NOT NULL DEFAULT 0,"
          + "coin INTEGER NOT NULL DEFAULT 0,joined_at INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_application(guild_id INTEGER NOT NULL,"
          + "character_id INTEGER NOT NULL,memo TEXT NOT NULL DEFAULT '',"
          + "created_at INTEGER NOT NULL,PRIMARY KEY(guild_id,character_id))");
      st.execute("CREATE TABLE IF NOT EXISTS guild_invitation(guild_id INTEGER NOT NULL,"
          + "character_id INTEGER NOT NULL,inviter_id INTEGER NOT NULL,"
          + "created_at INTEGER NOT NULL,PRIMARY KEY(guild_id,character_id))");
    }
  }

  private static void ensurePvpGuildSiegeSchema(Connection conn) throws SQLException {
    try (var st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS pvp_guild_siege_entry(zone_index INTEGER NOT NULL,"
          + "guild_id INTEGER NOT NULL,character_id INTEGER NOT NULL,player_name TEXT NOT NULL,"
          + "state TEXT NOT NULL,room_serial INTEGER NOT NULL DEFAULT 0,"
          + "is_watch INTEGER NOT NULL DEFAULT 0,updated_at INTEGER NOT NULL,"
          + "PRIMARY KEY (zone_index, character_id))");
      st.execute("CREATE TABLE IF NOT EXISTS pvp_guild_siege_result(zone_index INTEGER NOT NULL,"
          + "guild_id INTEGER NOT NULL,score INTEGER NOT NULL DEFAULT 0,"
          + "is_winner INTEGER NOT NULL DEFAULT 0,state TEXT NOT NULL DEFAULT 'ACTIVE',"
          + "step INTEGER NOT NULL DEFAULT 1,step_started_at INTEGER NOT NULL DEFAULT 0,"
          + "updated_at INTEGER NOT NULL,PRIMARY KEY (zone_index, guild_id))");
    }
  }

  private static void seedGuildAndAll25Tables(
      Database db, long guildId, String key, long masterId, long memberId,
      long initialDia, int zoneId) throws SQLException {
    long now = System.currentTimeMillis();
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      seedBase6Tables(conn, guildId, key, masterId, memberId, now);
      seedExpeditionAndSiegeTables(conn, guildId, key, masterId, memberId, initialDia, zoneId, now);
      seedCompetitionAndPvpTables(conn, guildId, masterId, memberId, zoneId, now);
      tx.commit();
    }
  }

  private static void seedBase6Tables(
      Connection conn, long guildId, String key, long masterId, long memberId, long now)
      throws SQLException {
    execUpdate(conn, "INSERT INTO account(id,login,password_hash) VALUES(?,?,?)",
        masterId, "acc_" + masterId, "hash");
    execUpdate(conn, "INSERT INTO account(id,login,password_hash) VALUES(?,?,?)",
        memberId, "acc_" + memberId, "hash");
    execUpdate(conn, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) "
        + "VALUES(?,?,?,?,?,?)", masterId, masterId, 0, "Master_" + guildId, 11, 60);
    execUpdate(conn, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) "
        + "VALUES(?,?,?,?,?,?)", memberId, memberId, 0, "Member_" + guildId, 11, 60);
    execUpdate(conn, "INSERT INTO game_guild(id,guild_id,master_character_id,level,capacity,"
        + "novice,hidden) VALUES(?,?,?,?,?,?,?)", guildId, key, masterId, 10, 30, 0, 0);
    execUpdate(conn, "INSERT INTO guild_member(guild_id,character_id,grade,joined_at) VALUES(?,?,?,?)",
        guildId, masterId, "MASTER", now);
    execUpdate(conn, "INSERT INTO guild_member(guild_id,character_id,grade,joined_at) VALUES(?,?,?,?)",
        guildId, memberId, "MEMBER", now);
    execUpdate(conn, "INSERT INTO guild_application(guild_id,character_id,memo,created_at) VALUES(?,?,?,?)",
        guildId, memberId + 50_000L, "apply", now);
    execUpdate(conn, "INSERT INTO guild_invitation(guild_id,character_id,inviter_id,created_at) VALUES(?,?,?,?)",
        guildId, memberId + 60_000L, masterId, now);
    execUpdate(conn, "INSERT INTO guild_skill_state(guild_id,skill_id,level,updated_at) VALUES(?,?,?,?)",
        guildId, "SKILL_ATK", 1, now);
    execUpdate(conn, "INSERT INTO guild_rename_cooldown(guild_id,last_renamed_at,block_expiration_ms) "
        + "VALUES(?,?,?)", guildId, now, now + 86_400_000L);
  }

  private static void seedExpeditionAndSiegeTables(
      Connection conn, long guildId, String key, long masterId, long memberId,
      long initialDia, int zoneId, long now) throws SQLException {
    if (initialDia > 0L) {
      execUpdate(conn, "INSERT INTO guild_treasury_dia(guild_id,balance,updated_at) VALUES(?,?,?)",
          guildId, initialDia, now);
    }
    execUpdate(conn, "INSERT INTO guild_dia_distribution(request_key,guild_id,actor_character_id,"
        + "target_character_id,amount,created_at) VALUES(?,?,?,?,?,?)",
        "dist-" + guildId, guildId, masterId, memberId, 100L, now);
    long runId = guildId * 10L + 1L;
    execUpdate(conn, "INSERT INTO guild_expedition_run(run_id,guild_id,guild_name,stage_hash,"
        + "boss_max_hp,boss_remaining_hp,state,started_at) VALUES(?,?,?,?,?,?,?,?)",
        runId, guildId, key, 1001, 1_000_000L, 500_000L, "ACTIVE", now);
    execUpdate(conn, "INSERT INTO guild_expedition_contrib(run_id,character_id,player_name,"
        + "damage_dealt,updated_at) VALUES(?,?,?,?,?)",
        runId, masterId, "Master_" + guildId, 500_000L, now);
    execUpdate(conn, "INSERT INTO guild_management_authority(guild_id,authority_key,granted_mask,"
        + "updated_at) VALUES(?,?,?,?)", guildId, "KICK", 1, now);
    execUpdate(conn, "INSERT INTO guild_siege_zone(zone_id,owner_guild_id,occupied_at,state) "
        + "VALUES(?,?,?,?)", zoneId, guildId, now, "OCCUPIED");
    execUpdate(conn, "INSERT INTO guild_siege_bid(cycle_key,zone_id,guild_id,bid_point,updated_at) "
        + "VALUES(?,?,?,?,?)", "2026W53", zoneId, guildId, 500L, now);
    execUpdate(conn, "INSERT INTO guild_siege_stats(guild_id,point,attack_win_count) VALUES(?,?,?)",
        guildId, 1200L, 3);
    execUpdate(conn, "INSERT INTO guild_siege_member_progress(guild_id,character_id,siege_coin) "
        + "VALUES(?,?,?)", guildId, masterId, 80L);
    execUpdate(conn, "INSERT INTO guild_siege_ban_skill(guild_id,cycle_key,skill_list,updated_at) "
        + "VALUES(?,?,?,?)", guildId, "2026W53", "SKILL_A", now);
    execUpdate(conn, "INSERT INTO guild_boss_spawn(guild_id,stage_level,boss_id,boss_max_hp,"
        + "boss_remaining_hp,state,spawned_at) VALUES(?,?,?,?,?,?,?)",
        guildId, 1, "GuildBoss_Stage01", 1_000_000L, 800_000L, "ACTIVE", now);
    execUpdate(conn, "INSERT INTO guild_boss_member_progress(guild_id,character_id,boss_point,"
        + "updated_at) VALUES(?,?,?,?)", guildId, memberId, 250L, now);
  }

  private static void seedCompetitionAndPvpTables(
      Connection conn, long guildId, long masterId, long memberId, int zoneId, long now)
      throws SQLException {
    execUpdate(conn, "INSERT INTO guild_comp_entry(season_key,guild_id,applied,updated_at) "
        + "VALUES(?,?,?,?)", "S2026", guildId, 1, now);
    execUpdate(conn, "INSERT INTO guild_comp_round(season_key,guild_id,round_no,stage_id,updated_at) "
        + "VALUES(?,?,?,?,?)", "S2026", guildId, 1, "STAGE_1", now);
    execUpdate(conn, "INSERT INTO guild_stage_clear_record(guild_id,stage_hash,stage_id,"
        + "best_duration_ms,achieved_at) VALUES(?,?,?,?,?)", guildId, 1001, "STAGE_1", 12_000L, now);
    execUpdate(conn, "INSERT INTO guild_member_weekly_war(week_key,guild_id,character_id,"
        + "weekly_contribution_war_point,updated_at) VALUES(?,?,?,?,?)",
        "2026-W53", guildId, memberId, 50L, now);
    execUpdate(conn, "INSERT INTO guild_settlement_idempotency(settlement_id,settlement_type,"
        + "guild_id,character_id,result_json,created_at) VALUES(?,?,?,?,?,?)",
        "seed-idemp-" + guildId, "GUILD_TREASURY", guildId, 0, "OK", now);
    execUpdate(conn, "INSERT INTO pvp_guild_siege_entry(zone_index,guild_id,character_id,"
        + "player_name,state,updated_at) VALUES(?,?,?,?,?,?)",
        zoneId, guildId, masterId, "Master_" + guildId, "JOINED", now);
    execUpdate(conn, "INSERT INTO pvp_guild_siege_result(zone_index,guild_id,score,updated_at) "
        + "VALUES(?,?,?,?)", zoneId, guildId, 100, now);
  }

  private static Map<String, Long> countAll25Tables(Database db, long guildId) throws SQLException {
    Map<String, Long> counts = new LinkedHashMap<>();
    try (Connection conn = db.open()) {
      for (String table : L087_GuildDisbandCascadeV2Guard.ALL_25_GUILD_TABLES) {
        counts.put(table, countTableForGuild(conn, table, guildId));
      }
    }
    return counts;
  }

  private static long countTableForGuild(Connection conn, String table, long guildId)
      throws SQLException {
    if ("guild_expedition_contrib".equals(table)) {
      return countByColumn(conn, table, "run_id", guildId * 10L + 1L);
    }
    String col = "guild_id";
    if ("game_guild".equals(table)) {
      col = "id";
    } else if ("guild_siege_zone".equals(table)) {
      col = "owner_guild_id";
    }
    return countByColumn(conn, table, col, guildId);
  }

  private static int countNonZeroDomainTables(Map<String, Long> remain) {
    int count = 0;
    for (Map.Entry<String, Long> entry : remain.entrySet()) {
      String table = entry.getKey();
      boolean isBase = "game_guild".equals(table)
          || L087_GuildDisbandCascadeV2Guard.BASE_GUILD_ID_TABLES.contains(table);
      if (!isBase && entry.getValue() > 0L) {
        count++;
      }
    }
    return count;
  }

  private static void setWalletDia(Database db, long characterId, long dia) throws SQLException {
    execSingleWrite(db,
        "INSERT INTO guild_expedition_wallet(character_id,diamonds,updated_at) VALUES(?,?,?) "
            + "ON CONFLICT(character_id) DO UPDATE SET diamonds=excluded.diamonds",
        characterId, dia, System.currentTimeMillis());
  }

  private static void debitWalletDia(Connection conn, long characterId, long amount)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE guild_expedition_wallet SET diamonds=diamonds-? WHERE character_id=? AND diamonds>=?")) {
      ps.setLong(1, amount);
      ps.setLong(2, characterId);
      ps.setLong(3, amount);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("INSUFFICIENT_WALLET_DIA");
      }
    }
  }

  private static long readWalletDia(Database db, long characterId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT diamonds FROM guild_expedition_wallet WHERE character_id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long readSiegeZoneOwner(Database db, int zoneId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT owner_guild_id FROM guild_siege_zone WHERE zone_id=?")) {
      ps.setInt(1, zoneId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long countByColumn(Connection conn, String table, String column, long id)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT COUNT(*) FROM " + table + " WHERE " + column + "=?")) {
      ps.setLong(1, id);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void execSingleWrite(Database db, String sql, Object... params) throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      execUpdate(conn, sql, params);
      tx.commit();
    }
  }

  private static void execUpdate(Connection conn, String sql, Object... params) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      ps.executeUpdate();
    }
  }

  private static boolean isSqliteBusy(Throwable failure) {
    Throwable cur = failure;
    while (cur != null) {
      String msg = cur.getMessage();
      if (msg != null && (msg.contains("SQLITE_BUSY") || msg.contains("database is locked"))) {
        return true;
      }
      cur = cur.getCause();
    }
    return false;
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path p : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    checks++;
  }
}
