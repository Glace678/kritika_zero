// 【模块职责】32 线程实弹复现公会解散孤儿金库/无主钻石黑洞，并验证 L087 防线胶囊清理、并发阻断与非零金库回滚策略。
// 【上游入口与下游输出】在隔离临时 SQLite 库中运行基线打靶路径与防线回归路径，输出结构化验收日志并在结束时清理临时目录。
// 【线程模型与不变量】32 线程 CyclicBarrier 同步触发 1 解散 + 31 入账；防线路径下解散后 11 张域表残留为 0、黑洞余额为 0、SQLITE_BUSY 为 0。
// 【安全修改指南（供人类与轻量 AI 阅读）】使用 JDK 21 直接编译运行本类即可完成 L087 实弹对照与回归验证，不依赖真实存档。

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
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.WriteTxn;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.redteam.guards.L087_GuildDisbandTreasuryGuard;

public final class L087_GuildBankDiaDonationRaceTest {
  private static final int TOTAL_THREADS = 32;
  private static final int DEPOSIT_THREADS = TOTAL_THREADS - 1;
  private static final long INITIAL_TREASURY_DIA = 10_000L;
  private static final long RACE_DEPOSIT_DIA = 100L;
  private static final long POST_DISBAND_DEPOSIT_DIA = 5_000L;
  private static final int POST_DISBAND_ATTEMPTS = 5;

  private static final List<String> ELEVEN_DOMAIN_TABLES = List.of(
      "guild_treasury_dia",
      "guild_management_authority",
      "guild_expedition_run",
      "guild_expedition_contrib",
      "guild_boss_spawn",
      "guild_boss_member_progress",
      "guild_siege_zone",
      "guild_siege_bid",
      "guild_siege_stats",
      "guild_siege_member_progress",
      "guild_siege_ban_skill");

  private static int checks = 0;

  private L087_GuildBankDiaDonationRaceTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l087-guild-disband-race-");
    try {
      verifyBaselineScenario2StaticOrphans(tempDir.resolve("baseline_s2.db"));
      verifyBaselineScenario4ConcurrentBlackHole(tempDir.resolve("baseline_s4.db"));
      verifyGuarded32ThreadRaceAndZeroOrphans(tempDir.resolve("guarded_32t.db"));
      verifyRejectNonZeroTreasuryRollbackAndZeroAllow(tempDir.resolve("reject_nonzero.db"));
      System.out.println("PASS L087_GuildBankDiaDonationRaceTest (" + checks + " checks)");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyBaselineScenario2StaticOrphans(Path dbPath) throws Exception {
    try (Database db = openInitializedDb(dbPath)) {
      long guildId = 101L;
      long masterId = 1001L;
      String guildKey = "L087_BASE_S2";
      seedGuildAndAll11Tables(db, guildId, guildKey, masterId, 1002L, INITIAL_TREASURY_DIA, 10);

      GuildDao guildDao = new GuildDao(db);
      GuildDao.Dissolution change = guildDao.breakup(masterId, guildKey);
      check(change.result() == 0, "baseline S2 breakup returns result 0");

      long guildRows = countGuildRows(db, guildId);
      long orphanDia = GuildExpeditionService.readGuildTreasuryDia(db, guildId);
      Map<String, Long> remain = countAll11Tables(db, guildId);
      System.out.println(
          "[BASELINE_SCENARIO_2] game_guild_rows=" + guildRows
              + " orphan_treasury_dia=" + orphanDia
              + " expedition_run_rows=" + remain.get("guild_expedition_run")
              + " authority_rows=" + remain.get("guild_management_authority"));

      check(guildRows == 0L, "baseline S2 game_guild_rows == 0");
      check(orphanDia == INITIAL_TREASURY_DIA, "baseline S2 reproduces 10000 dia orphan treasury");
      check(remain.get("guild_expedition_run") >= 1L, "baseline S2 reproduces orphan expedition run");
      check(remain.get("guild_management_authority") >= 2L, "baseline S2 reproduces orphan authority");
    }
  }

  private static void verifyBaselineScenario4ConcurrentBlackHole(Path dbPath) throws Exception {
    try (Database db = openInitializedDb(dbPath)) {
      long guildId = 202L;
      long masterId = 2001L;
      String guildKey = "L087_BASE_S4";
      seedGuildAndAll11Tables(db, guildId, guildKey, masterId, 2002L, 0L, 20);

      GuildDao guildDao = new GuildDao(db);
      P12WaveStateDao p12Dao = new P12WaveStateDao(db);
      RaceStats stats = run32ThreadRace(
          () -> {
            GuildDao.Dissolution c = guildDao.breakup(masterId, guildKey);
            check(c.result() == 0, "baseline S4 breakup returns result 0");
          },
          () -> GuildExpeditionService.depositGuildTreasuryDia(
              p12Dao, (int) guildId, RACE_DEPOSIT_DIA));

      long postBalance = GuildExpeditionService.depositGuildTreasuryDia(
          p12Dao, (int) guildId, POST_DISBAND_DEPOSIT_DIA);
      long guildRows = countGuildRows(db, guildId);
      long finalBalance = GuildExpeditionService.readGuildTreasuryDia(db, guildId);
      System.out.println(
          "[BASELINE_SCENARIO_4] game_guild_rows=" + guildRows
              + " depositSucceeded=" + stats.depositSucceeded.get()
              + " depositRejected=" + stats.depositRejected.get()
              + " postDisband5000Balance=" + postBalance
              + " finalBlackHoleBalance=" + finalBalance
              + " sqliteBusy=" + stats.sqliteBusy.get());

      check(guildRows == 0L, "baseline S4 game_guild_rows == 0");
      check(finalBalance >= POST_DISBAND_DEPOSIT_DIA, "baseline S4 reproduces >0 black hole balance");
      check(stats.sqliteBusy.get() == 0, "baseline S4 sqliteBusy == 0");
    }
  }

  private static void verifyGuarded32ThreadRaceAndZeroOrphans(Path dbPath) throws Exception {
    try (Database db = openInitializedDb(dbPath)) {
      long targetGuildId = 303L;
      long controlGuildId = 304L;
      seedGuildAndAll11Tables(db, targetGuildId, "L087_GUARD_T", 3001L, 3002L, INITIAL_TREASURY_DIA, 30);
      seedGuildAndAll11Tables(db, controlGuildId, "L087_GUARD_C", 3101L, 3102L, 7_777L, 31);

      P12WaveStateDao p12Dao = new P12WaveStateDao(db);
      RaceStats stats = run32ThreadRace(
          () -> executeGuardedDissolve(db, targetGuildId, false),
          () -> executeGuardedDeposit(p12Dao, (int) targetGuildId, RACE_DEPOSIT_DIA));

      int postRejected = 0;
      for (int i = 0; i < POST_DISBAND_ATTEMPTS; i++) {
        try {
          executeGuardedDeposit(p12Dao, (int) targetGuildId, POST_DISBAND_DEPOSIT_DIA);
          throw new AssertionError("Post-disband deposit should have been rejected");
        } catch (BusinessRejectionException expected) {
          check(
              L087_GuildDisbandTreasuryGuard.ERR_GUILD_NOT_FOUND_FOR_TREASURY.equals(
                  expected.getMessage()),
              "post-disband rejection message matches GUILD_NOT_FOUND_FOR_TREASURY");
          postRejected++;
        }
      }

      long guildRows = countGuildRows(db, targetGuildId);
      long finalBlackHoleBalance = GuildExpeditionService.readGuildTreasuryDia(db, targetGuildId);
      Map<String, Long> targetRemain = countAll11Tables(db, targetGuildId);
      Map<String, Long> controlRemain = countAll11Tables(db, controlGuildId);
      System.out.println(
          "[GUARDED_32T_REGRESSION] game_guild_rows=" + guildRows
              + " depositSucceeded=" + stats.depositSucceeded.get()
              + " depositRejected=" + stats.depositRejected.get()
              + " postDisbandRejected=" + postRejected + "/" + POST_DISBAND_ATTEMPTS
              + " finalBlackHoleBalance=" + finalBlackHoleBalance
              + " sqliteBusy=" + stats.sqliteBusy.get()
              + " domainTableRemain=" + targetRemain);

      check(stats.sqliteBusy.get() == 0, "guarded 32T sqliteBusy == 0");
      check(guildRows == 0L, "guarded 32T game_guild_rows == 0");
      check(finalBlackHoleBalance == 0L, "guarded 32T finalBlackHoleBalance == 0");
      check(postRejected == POST_DISBAND_ATTEMPTS, "guarded 32T post-disband 5000 dia 100% rejected");
      for (String table : ELEVEN_DOMAIN_TABLES) {
        check(targetRemain.get(table) == 0L, "guarded 32T zero remaining rows in " + table);
        check(controlRemain.get(table) >= 1L, "control guild rows preserved in " + table);
      }
      check(
          GuildExpeditionService.readGuildTreasuryDia(db, controlGuildId) == 7_777L,
          "control guild treasury balance untouched");
    }
  }

  private static void verifyRejectNonZeroTreasuryRollbackAndZeroAllow(Path dbPath) throws Exception {
    try (Database db = openInitializedDb(dbPath)) {
      long guildId = 404L;
      seedGuildAndAll11Tables(db, guildId, "L087_REJECT", 4001L, 4002L, INITIAL_TREASURY_DIA, 40);

      boolean rejected = false;
      try {
        executeGuardedDissolve(db, guildId, true);
      } catch (BusinessRejectionException expected) {
        rejected = L087_GuildDisbandTreasuryGuard.ERR_TREASURY_NON_EMPTY.equals(
            expected.getMessage());
      }
      check(rejected, "rejectNonZeroTreasury=true throws GUILD_TREASURY_NON_EMPTY");
      check(countGuildRows(db, guildId) == 1L, "rollback preserves game_guild row");
      check(
          GuildExpeditionService.readGuildTreasuryDia(db, guildId) == INITIAL_TREASURY_DIA,
          "rollback preserves guild_treasury_dia balance 10000");

      try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
        try (PreparedStatement ps = conn.prepareStatement(
            "UPDATE guild_treasury_dia SET balance=0 WHERE guild_id=?")) {
          ps.setLong(1, guildId);
          ps.executeUpdate();
        }
        tx.commit();
      }

      executeGuardedDissolve(db, guildId, true);
      Map<String, Long> remainAfterZero = countAll11Tables(db, guildId);
      System.out.println(
          "[REJECT_NONZERO_MODE] rollbackVerified=true zeroTreasuryDisbandRemain=" + remainAfterZero);
      check(countGuildRows(db, guildId) == 0L, "zero-treasury guild dissolves under reject mode");
      for (String table : ELEVEN_DOMAIN_TABLES) {
        check(remainAfterZero.get(table) == 0L, "zero-treasury dissolve clears " + table);
      }
    }
  }

  private static void executeGuardedDissolve(
      Database db, long guildId, boolean rejectNonZeroTreasury) throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      L087_GuildDisbandTreasuryGuard.purgeOrphanedGuildDomainTables(
          conn, guildId, rejectNonZeroTreasury);
      for (String baseTable : List.of("guild_member", "guild_application", "guild_invitation")) {
        deleteByColumn(conn, baseTable, "guild_id", guildId);
      }
      deleteByColumn(conn, "game_guild", "id", guildId);
      tx.commit();
    }
  }

  private static long executeGuardedDeposit(P12WaveStateDao dao, int guildId, long amount) {
    return dao.runAtomic(true, conn -> {
      GuildExpeditionService.ensureSchema(conn);
      L087_GuildDisbandTreasuryGuard.requireActiveGuildForTreasuryDeposit(conn, guildId);
      long now = System.currentTimeMillis();
      String sql = "INSERT INTO guild_treasury_dia(guild_id,balance,updated_at) VALUES(?,?,?) "
          + "ON CONFLICT(guild_id) DO UPDATE SET balance=balance+excluded.balance, "
          + "updated_at=excluded.updated_at";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, guildId);
        ps.setLong(2, amount);
        ps.setLong(3, now);
        ps.executeUpdate();
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT balance FROM guild_treasury_dia WHERE guild_id=?")) {
        ps.setInt(1, guildId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getLong(1) : 0L;
        }
      }
    });
  }

  private record RaceStats(
      AtomicInteger depositSucceeded, AtomicInteger depositRejected, AtomicInteger sqliteBusy) {}

  @FunctionalInterface
  private interface ThrowingTask {
    void run() throws Exception;
  }

  private static RaceStats run32ThreadRace(ThrowingTask disbandTask, ThrowingTask depositTask)
      throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(TOTAL_THREADS);
    ExecutorService pool = Executors.newFixedThreadPool(TOTAL_THREADS);
    AtomicInteger depositSucceeded = new AtomicInteger();
    AtomicInteger depositRejected = new AtomicInteger();
    AtomicInteger sqliteBusy = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>(TOTAL_THREADS);

    futures.add(pool.submit(() -> {
      barrier.await(10, TimeUnit.SECONDS);
      try {
        disbandTask.run();
      } catch (Throwable failure) {
        if (isSqliteBusy(failure)) {
          sqliteBusy.incrementAndGet();
        }
        throw failure;
      }
      return null;
    }));

    for (int i = 0; i < DEPOSIT_THREADS; i++) {
      futures.add(pool.submit(() -> {
        barrier.await(10, TimeUnit.SECONDS);
        try {
          depositTask.run();
          depositSucceeded.incrementAndGet();
        } catch (BusinessRejectionException rejected) {
          depositRejected.incrementAndGet();
        } catch (Throwable failure) {
          if (isSqliteBusy(failure)) {
            sqliteBusy.incrementAndGet();
          }
          throw failure;
        }
        return null;
      }));
    }

    try {
      for (Future<?> future : futures) {
        future.get(30, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }
    return new RaceStats(depositSucceeded, depositRejected, sqliteBusy);
  }

  private static Database openInitializedDb(Path dbPath) throws SQLException {
    Database db = new Database(dbPath.toString());
    db.applySchema();
    try (Connection conn = db.open()) {
      ensureGuildCoreSchema(conn);
      GuildDao.ensureLifecycleSchema(conn);
      GuildExpeditionService.ensureSchema(conn);
      GuildExpeditionService.ensureGuildBossSchema(conn);
    }
    return db;
  }

  private static void ensureGuildCoreSchema(Connection conn) throws SQLException {
    try (var st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT,guild_id"
              + " TEXT NOT NULL UNIQUE,promotion TEXT NOT NULL DEFAULT '',master_character_id"
              + " INTEGER,level INTEGER NOT NULL DEFAULT 1,capacity INTEGER NOT NULL,novice"
              + " INTEGER NOT NULL DEFAULT 0,hidden INTEGER NOT NULL DEFAULT 0,notice_title TEXT"
              + " NOT NULL DEFAULT '',notice_content TEXT NOT NULL DEFAULT '',notice_writer TEXT"
              + " NOT NULL DEFAULT '',notice_time INTEGER NOT NULL DEFAULT 0,created_at TEXT NOT"
              + " NULL DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,guild_id"
              + " INTEGER NOT NULL,grade TEXT NOT NULL,memo TEXT NOT NULL DEFAULT '',title TEXT"
              + " NOT NULL DEFAULT '',contribution INTEGER NOT NULL DEFAULT 0,coin INTEGER NOT"
              + " NULL DEFAULT 0,joined_at INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_application(guild_id INTEGER NOT NULL,character_id"
              + " INTEGER NOT NULL,memo TEXT NOT NULL DEFAULT '',created_at INTEGER NOT"
              + " NULL,PRIMARY KEY(guild_id,character_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_invitation(guild_id INTEGER NOT NULL,character_id"
              + " INTEGER NOT NULL,inviter_id INTEGER NOT NULL,created_at INTEGER NOT"
              + " NULL,PRIMARY KEY(guild_id,character_id))");
    }
  }

  private static void seedGuildAndAll11Tables(
      Database db, long guildId, String guildKey, long masterId, long memberId,
      long initialDia, int zoneId) throws SQLException {
    long now = System.currentTimeMillis();
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      insertCoreGuildRows(conn, guildId, guildKey, masterId, memberId, now);
      insertDomainRows(conn, guildId, guildKey, masterId, memberId, initialDia, zoneId, now);
      tx.commit();
    }
  }

  private static void insertCoreGuildRows(
      Connection conn, long guildId, String guildKey, long masterId, long memberId, long now)
      throws SQLException {
    execUpdate(conn,
        "INSERT INTO account(id,login,password_hash) VALUES(?,?,?)",
        masterId, "acc_" + masterId, "hash");
    execUpdate(conn,
        "INSERT INTO account(id,login,password_hash) VALUES(?,?,?)",
        memberId, "acc_" + memberId, "hash");
    execUpdate(conn,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) VALUES(?,?,?,?,?,?)",
        masterId, masterId, 0, "Master_" + guildId, 11, 60);
    execUpdate(conn,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) VALUES(?,?,?,?,?,?)",
        memberId, memberId, 0, "Member_" + guildId, 11, 60);
    execUpdate(conn,
        "INSERT INTO game_guild(id,guild_id,master_character_id,level,capacity,novice,hidden) "
            + "VALUES(?,?,?,?,?,?,?)",
        guildId, guildKey, masterId, 10, 30, 0, 0);
    execUpdate(conn,
        "INSERT INTO guild_member(guild_id,character_id,grade,joined_at) VALUES(?,?,?,?)",
        guildId, masterId, "MASTER", now);
    execUpdate(conn,
        "INSERT INTO guild_member(guild_id,character_id,grade,joined_at) VALUES(?,?,?,?)",
        guildId, memberId, "MEMBER", now);
  }

  private static void insertDomainRows(
      Connection conn, long guildId, String guildKey, long masterId, long memberId,
      long initialDia, int zoneId, long now) throws SQLException {
    if (initialDia > 0L) {
      execUpdate(conn,
          "INSERT INTO guild_treasury_dia(guild_id,balance,updated_at) VALUES(?,?,?)",
          guildId, initialDia, now);
    }
    execUpdate(conn,
        "INSERT INTO guild_management_authority(guild_id,authority_key,granted_mask,updated_at) "
            + "VALUES(?,?,?,?)",
        guildId, "KICK", 1, now);
    execUpdate(conn,
        "INSERT INTO guild_management_authority(guild_id,authority_key,granted_mask,updated_at) "
            + "VALUES(?,?,?,?)",
        guildId, "INVITE", 3, now);
    long runId = guildId * 10L + 1L;
    execUpdate(conn,
        "INSERT INTO guild_expedition_run(run_id,guild_id,guild_name,stage_hash,boss_max_hp,"
            + "boss_remaining_hp,state,started_at) VALUES(?,?,?,?,?,?,?,?)",
        runId, guildId, guildKey, 1001, 1_000_000L, 500_000L, "ACTIVE", now);
    execUpdate(conn,
        "INSERT INTO guild_expedition_contrib(run_id,character_id,player_name,damage_dealt,"
            + "updated_at) VALUES(?,?,?,?,?)",
        runId, masterId, "Master_" + guildId, 500_000L, now);
    execUpdate(conn,
        "INSERT INTO guild_boss_spawn(guild_id,stage_level,boss_id,boss_max_hp,boss_remaining_hp,"
            + "state,spawned_at) VALUES(?,?,?,?,?,?,?)",
        guildId, 1, "GuildBoss_Stage01", 1_000_000L, 800_000L, "ACTIVE", now);
    execUpdate(conn,
        "INSERT INTO guild_boss_member_progress(guild_id,character_id,boss_point,updated_at) "
            + "VALUES(?,?,?,?)",
        guildId, memberId, 250L, now);
    execUpdate(conn,
        "INSERT INTO guild_siege_zone(zone_id,owner_guild_id,occupied_at,state) VALUES(?,?,?,?)",
        zoneId, guildId, now, "OCCUPIED");
    execUpdate(conn,
        "INSERT INTO guild_siege_bid(cycle_key,zone_id,guild_id,bid_point,updated_at) "
            + "VALUES(?,?,?,?,?)",
        "2026W53", zoneId, guildId, 500L, now);
    execUpdate(conn,
        "INSERT INTO guild_siege_stats(guild_id,point,attack_win_count) VALUES(?,?,?)",
        guildId, 1200L, 3);
    execUpdate(conn,
        "INSERT INTO guild_siege_member_progress(guild_id,character_id,siege_coin) VALUES(?,?,?)",
        guildId, masterId, 80L);
    execUpdate(conn,
        "INSERT INTO guild_siege_ban_skill(guild_id,cycle_key,skill_list,updated_at) "
            + "VALUES(?,?,?,?)",
        guildId, "2026W53", "SKILL_A,SKILL_B", now);
  }

  private static Map<String, Long> countAll11Tables(Database db, long guildId) throws SQLException {
    Map<String, Long> counts = new LinkedHashMap<>();
    try (Connection conn = db.open()) {
      for (String table : ELEVEN_DOMAIN_TABLES) {
        counts.put(table, countDomainTableRows(conn, table, guildId));
      }
    }
    return counts;
  }

  private static long countDomainTableRows(Connection conn, String table, long guildId)
      throws SQLException {
    String sql;
    if ("guild_expedition_contrib".equals(table)) {
      sql = "SELECT COUNT(*) FROM guild_expedition_contrib c "
          + "WHERE c.run_id IN (SELECT r.run_id FROM guild_expedition_run r WHERE r.guild_id=?) "
          + "OR c.run_id=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, guildId);
        ps.setLong(2, guildId * 10L + 1L);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getLong(1) : 0L;
        }
      }
    }
    String column = "guild_siege_zone".equals(table) ? "owner_guild_id" : "guild_id";
    return countByColumn(conn, table, column, guildId);
  }

  private static long countGuildRows(Database db, long guildId) throws SQLException {
    try (Connection conn = db.open()) {
      return countByColumn(conn, "game_guild", "id", guildId);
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

  private static void deleteByColumn(Connection conn, String table, String column, long id)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM " + table + " WHERE " + column + "=?")) {
      ps.setLong(1, id);
      ps.executeUpdate();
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
