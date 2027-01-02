// 【模块职责】32 线程复现公会技能并发重置多扣金与空洗扣费漏洞（NEW_2_RESET_SKILLS_32T）并验证 L087_GuildSkillResetGuard 防线胶囊。
// 【上游入口与下游输出】在隔离临时 SQLite 库上分别驱动 SoloGuildProgress.resetGuildSkills 基线路径与 L087_GuildSkillResetGuard 防线路径。
// 【线程模型与不变量】CyclicBarrier(32) 并发冲锋；断言防线路径仅 1 线程返回 Result=0、总扣金严格等于 1000、空洗返回 Result=2 且金币不变、余额不足不改技能表。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L087_GuildSkillResetGuard 后编译服务端并独立运行本测试类回归验证。
package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.redteam.guards.L087_GuildSkillResetGuard;

public final class L087_GuildSkillResetRaceTest {
  private static final int THREADS = 32;
  private static final long INIT_GOLD = 50_000L;
  private static final long RESET_COST = 1_000L;
  private static final String GUILD_NAME = "L087SkillGuild";

  private L087_GuildSkillResetRaceTest() {}

  private record Fixture(Database db, P12WaveStateDao dao, long characterId, long guildOid) {}

  private record RaceCounters(
      AtomicInteger okCount,
      AtomicInteger noSkillCount,
      AtomicInteger otherNonZeroCount,
      AtomicInteger sqliteBusy,
      AtomicInteger unexpectedErrors) {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l087-guild-skill-reset-race-");
    runBaseline32ThreadReproduction(tempDir.resolve("baseline_32t.db"));
    runGuarded32ThreadRaceAndEmptyReset(tempDir.resolve("guarded_32t.db"));
    runZeroCostEmptyResetEdgeCase(tempDir.resolve("edge_zero_cost.db"));
    runInsufficientGoldEdgeCase(tempDir.resolve("edge_low_gold.db"));
    runSpCostOnlyAndUnauthorizedEdgeCases(tempDir.resolve("edge_sp_and_auth.db"));
    System.out.println("PASS: L087_GuildSkillResetRaceTest");
  }

  private static void runBaseline32ThreadReproduction(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      Fixture fx = createFixture(db, INIT_GOLD, RESET_COST, 2, 2);
      RaceCounters counters = run32ThreadRace(fx, false);
      long goldAfterRace = readGold(db, fx.characterId());
      long goldSpent = INIT_GOLD - goldAfterRace;

      GuildDao.SkillLifecycleResult emptyRes = invokeReset(fx, false);
      long goldAfterEmpty = readGold(db, fx.characterId());
      long emptyExtraSpend = goldAfterRace - goldAfterEmpty;

      System.out.printf(
          "[SEGMENT_1_BASELINE] resetOk=%d/%d goldSpent=%d expectedMaxSpend=%d "
              + "emptyResetResult=%d emptyResetExtraSpend=%d sqliteBusy=%d%n",
          counters.okCount().get(), THREADS, goldSpent, RESET_COST,
          emptyRes.result(), emptyExtraSpend, counters.sqliteBusy().get());

      check(counters.unexpectedErrors().get() == 0, "baseline unexpectedErrors == 0");
      check(counters.sqliteBusy().get() == 0, "baseline sqliteBusy == 0");
      check(counters.okCount().get() == THREADS, "baseline reproduces 32/32 ok");
      check(goldSpent == THREADS * RESET_COST, "baseline reproduces 32000 gold spent");
      check(emptyRes.result() == 0, "baseline empty reset returns Result=0");
      check(emptyExtraSpend == RESET_COST, "baseline empty reset deducts extra 1000 gold");
    }
  }

  private static void runGuarded32ThreadRaceAndEmptyReset(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      Fixture fx = createFixture(db, INIT_GOLD, RESET_COST, 2, 2);
      RaceCounters counters = run32ThreadRace(fx, true);
      long goldAfterRace = readGold(db, fx.characterId());
      long goldSpent = INIT_GOLD - goldAfterRace;
      int remainingActive = countResettableRows(db, fx.guildOid());

      GuildDao.SkillLifecycleResult emptyRes = invokeReset(fx, true);
      long goldAfterEmpty = readGold(db, fx.characterId());
      long emptyExtraSpend = goldAfterRace - goldAfterEmpty;

      System.out.printf(
          "[SEGMENT_2_GUARDED_32T] resetOk=%d/%d noSkillRejected=%d goldSpent=%d "
              + "remainingActive=%d emptyResetResult=%d emptyResetExtraSpend=%d sqliteBusy=%d%n",
          counters.okCount().get(), THREADS, counters.noSkillCount().get(), goldSpent,
          remainingActive, emptyRes.result(), emptyExtraSpend, counters.sqliteBusy().get());

      check(counters.unexpectedErrors().get() == 0, "guarded unexpectedErrors == 0");
      check(counters.sqliteBusy().get() == 0, "guarded sqliteBusy == 0");
      check(counters.okCount().get() == 1, "guarded exactly 1 thread returns Result=0");
      check(counters.noSkillCount().get() == THREADS - 1, "guarded 31 threads return Result=2");
      check(counters.otherNonZeroCount().get() == 0, "guarded no unexpected result codes");
      check(goldSpent == RESET_COST, "guarded total gold spent strictly equals 1000");
      check(remainingActive == 0, "guarded guild_skill_state cleared to 0");
      check(emptyRes.result() == L087_GuildSkillResetGuard.RESULT_NO_LEARNED_SKILLS,
          "guarded empty reset returns Result=2");
      check(emptyExtraSpend == 0L, "guarded empty reset deducts 0 gold");
    }
  }

  private static void runZeroCostEmptyResetEdgeCase(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      Fixture fx = createFixture(db, 1_000L, 0L, 1, 1);
      GuildDao.SkillLifecycleResult first = invokeReset(fx, true);
      GuildDao.SkillLifecycleResult second = invokeReset(fx, true);
      long goldAfter = readGold(db, fx.characterId());

      System.out.printf(
          "[SEGMENT_3_ZERO_COST] firstResult=%d emptyResult=%d gold=%d remainingActive=%d%n",
          first.result(), second.result(), goldAfter, countResettableRows(db, fx.guildOid()));

      check(first.result() == 0, "zero-cost reset succeeds when learned skills exist");
      check(second.result() == L087_GuildSkillResetGuard.RESULT_NO_LEARNED_SKILLS,
          "zero-cost empty reset still rejected with Result=2");
      check(goldAfter == 1_000L, "zero-cost reset keeps gold unchanged");
      check(countResettableRows(db, fx.guildOid()) == 0, "zero-cost reset clears skill state");
    }
  }

  private static void runInsufficientGoldEdgeCase(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      Fixture fx = createFixture(db, 500L, RESET_COST, 3, 4);
      GuildDao.SkillLifecycleResult res = invokeReset(fx, true);
      long goldAfter = readGold(db, fx.characterId());
      int levelAfter = queryInt(db,
          "SELECT level FROM guild_skill_state WHERE guild_id=" + fx.guildOid() + " AND skill_id='GS_ATK'");
      int spCostAfter = queryInt(db,
          "SELECT sp_cost FROM guild_skill_state WHERE guild_id=" + fx.guildOid() + " AND skill_id='GS_ATK'");
      int buffAfter = queryInt(db,
          "SELECT buff_active FROM guild_skill_state WHERE guild_id=" + fx.guildOid() + " AND skill_id='GS_ATK'");

      System.out.printf(
          "[SEGMENT_4_LOW_GOLD] result=%d gold=%d level=%d spCost=%d buffActive=%d%n",
          res.result(), goldAfter, levelAfter, spCostAfter, buffAfter);

      check(res.result() == L087_GuildSkillResetGuard.RESULT_INSUFFICIENT_GOLD,
          "insufficient gold returns Result=5");
      check(goldAfter == 500L, "insufficient gold does not change balance");
      check(levelAfter == 3 && spCostAfter == 4 && buffAfter == 1,
          "insufficient gold must not modify guild_skill_state");
    }
  }

  private static void runSpCostOnlyAndUnauthorizedEdgeCases(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      Fixture fx = createFixture(db, 5_000L, RESET_COST, 0, 2);
      GuildDao.SkillLifecycleResult unauth = fx.dao().runAtomic(true,
          conn -> L087_GuildSkillResetGuard.resetGuildSkills(conn, 999_999L, GUILD_NAME, 1_700_000_000_000L));
      check(unauth.result() == L087_GuildSkillResetGuard.RESULT_UNAUTHORIZED,
          "non-member returns Result=1");
      check(countResettableRows(db, fx.guildOid()) == 1, "unauthorized call does not alter skills");

      GuildDao.SkillLifecycleResult first = invokeReset(fx, true);
      GuildDao.SkillLifecycleResult second = invokeReset(fx, true);
      long goldAfter = readGold(db, fx.characterId());

      System.out.printf(
          "[SEGMENT_5_SP_ONLY_AND_AUTH] unauthResult=%d spOnlyFirst=%d spOnlySecond=%d gold=%d%n",
          unauth.result(), first.result(), second.result(), goldAfter);

      check(first.result() == 0, "sp_cost>0 with level=0 is resettable once");
      check(second.result() == L087_GuildSkillResetGuard.RESULT_NO_LEARNED_SKILLS,
          "second reset after clearing sp_cost returns Result=2");
      check(goldAfter == 4_000L, "sp_cost-only reset deducts 1000 once");
      check(countResettableRows(db, fx.guildOid()) == 0, "sp_cost cleared to 0");
    }
  }

  private static RaceCounters run32ThreadRace(Fixture fx, boolean guarded) throws Exception {
    RaceCounters counters = new RaceCounters(
        new AtomicInteger(), new AtomicInteger(), new AtomicInteger(),
        new AtomicInteger(), new AtomicInteger());
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    try {
      for (int i = 0; i < THREADS; i++) {
        pool.submit(() -> executeWorker(fx, guarded, barrier, counters));
      }
      pool.shutdown();
      check(pool.awaitTermination(30, TimeUnit.SECONDS), "32-thread race finished within 30s");
    } finally {
      pool.shutdownNow();
    }
    return counters;
  }

  private static void executeWorker(
      Fixture fx, boolean guarded, CyclicBarrier barrier, RaceCounters counters) {
    try {
      barrier.await(10, TimeUnit.SECONDS);
      GuildDao.SkillLifecycleResult res = invokeReset(fx, guarded);
      if (res.result() == 0) {
        counters.okCount().incrementAndGet();
      } else if (res.result() == L087_GuildSkillResetGuard.RESULT_NO_LEARNED_SKILLS) {
        counters.noSkillCount().incrementAndGet();
      } else {
        counters.otherNonZeroCount().incrementAndGet();
      }
    } catch (Throwable err) {
      if (isSqliteBusy(err)) {
        counters.sqliteBusy().incrementAndGet();
      } else {
        counters.unexpectedErrors().incrementAndGet();
      }
    }
  }

  private static GuildDao.SkillLifecycleResult invokeReset(Fixture fx, boolean guarded) {
    long nowMs = System.currentTimeMillis();
    return fx.dao().runAtomic(true, conn -> guarded
        ? L087_GuildSkillResetGuard.resetGuildSkills(conn, fx.characterId(), GUILD_NAME, nowMs)
        : SoloGuildProgress.resetGuildSkills(conn, fx.characterId(), GUILD_NAME, nowMs));
  }

  private static Fixture createFixture(
      Database db, long initGold, long resetCost, int skillLevel, int skillSpCost) throws Exception {
    db.applySchema();
    seedTables(db);
    AccountDao accounts = new AccountDao(db);
    CharacterDao characters = new CharacterDao(db);
    var acc = accounts.findOrCreate("l087_skill_reset_acc", "");
    var master = characters.create(acc.id(), 0, "L087SkillMaster", 11);
    long characterId = master.id();
    long guildOid = insertGuildAndSeedState(db, characterId, initGold, resetCost, skillLevel, skillSpCost);
    return new Fixture(db, new P12WaveStateDao(db), characterId, guildOid);
  }

  private static void seedTables(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_guild("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT,guild_id TEXT NOT NULL UNIQUE,"
          + "promotion TEXT NOT NULL DEFAULT '',master_character_id INTEGER,"
          + "level INTEGER NOT NULL DEFAULT 1,capacity INTEGER NOT NULL,"
          + "novice INTEGER NOT NULL DEFAULT 0,hidden INTEGER NOT NULL DEFAULT 0,"
          + "notice_title TEXT NOT NULL DEFAULT '',notice_content TEXT NOT NULL DEFAULT '',"
          + "notice_writer TEXT NOT NULL DEFAULT '',notice_time INTEGER NOT NULL DEFAULT 0,"
          + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_member("
          + "character_id INTEGER PRIMARY KEY,guild_id INTEGER NOT NULL,grade TEXT NOT NULL,"
          + "memo TEXT NOT NULL DEFAULT '',title TEXT NOT NULL DEFAULT '',"
          + "contribution INTEGER NOT NULL DEFAULT 0,coin INTEGER NOT NULL DEFAULT 0,joined_at INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_skill_state("
          + "guild_id INTEGER NOT NULL, skill_id TEXT NOT NULL, "
          + "level INTEGER NOT NULL CHECK(level >= 0), sp_cost INTEGER NOT NULL DEFAULT 0, "
          + "expiration_time_ms INTEGER NOT NULL DEFAULT 0, buff_active INTEGER NOT NULL DEFAULT 1, "
          + "updated_at INTEGER NOT NULL, PRIMARY KEY(guild_id, skill_id))");
      st.execute("CREATE TABLE IF NOT EXISTS guild_rule("
          + "key TEXT PRIMARY KEY, value TEXT NOT NULL)");
    }
  }

  private static long insertGuildAndSeedState(
      Database db, long characterId, long initGold, long resetCost, int skillLevel, int skillSpCost)
      throws SQLException {
    long nowMs = System.currentTimeMillis();
    long guildOid;
    try (Connection conn = db.open()) {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO game_guild(guild_id,master_character_id,level,capacity,novice) VALUES(?,?,5,50,0)",
          Statement.RETURN_GENERATED_KEYS)) {
        ps.setString(1, GUILD_NAME);
        ps.setLong(2, characterId);
        ps.executeUpdate();
        try (ResultSet keys = ps.getGeneratedKeys()) {
          check(keys.next(), "guild oid generated");
          guildOid = keys.getLong(1);
        }
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES(?,?, 'MASTER', ?)")) {
        ps.setLong(1, characterId);
        ps.setLong(2, guildOid);
        ps.setLong(3, nowMs / 1000L);
        ps.executeUpdate();
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE game_character SET gold=? WHERE id=?")) {
        ps.setLong(1, initGold);
        ps.setLong(2, characterId);
        ps.executeUpdate();
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT OR REPLACE INTO guild_rule(key,value) VALUES(?,?)")) {
        ps.setString(1, GuildDao.RULE_SKILL_RESET_GOLD_COST);
        ps.setString(2, Long.toString(resetCost));
        ps.executeUpdate();
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO guild_skill_state("
              + "guild_id,skill_id,level,sp_cost,expiration_time_ms,buff_active,updated_at) "
              + "VALUES(?,?,?,?,?,?,?)")) {
        ps.setLong(1, guildOid);
        ps.setString(2, "GS_ATK");
        ps.setInt(3, skillLevel);
        ps.setInt(4, skillSpCost);
        ps.setLong(5, nowMs + 86_400_000L);
        ps.setInt(6, 1);
        ps.setLong(7, nowMs);
        ps.executeUpdate();
      }
    }
    return guildOid;
  }

  private static long readGold(Database db, long characterId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static int countResettableRows(Database db, long guildOid) throws SQLException {
    return queryInt(db,
        "SELECT COUNT(*) FROM guild_skill_state WHERE guild_id=" + guildOid
            + " AND (level>0 OR sp_cost>0)");
  }

  private static int queryInt(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static boolean isSqliteBusy(Throwable err) {
    for (Throwable cur = err; cur != null; cur = cur.getCause()) {
      String msg = cur.getMessage();
      if (msg != null && (msg.contains("SQLITE_BUSY") || msg.contains("database is locked"))) {
        return true;
      }
    }
    return false;
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }
}
