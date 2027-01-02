// 【模块职责】32 线程并发压测公会技能续期上限与时间戳安全夹紧，复现基线回归并验证 L087 防线胶囊不变量。
// 【上游入口与下游输出】在隔离临时 SQLite 库上驱动 SoloGuildProgress 基线路径与 L087_GuildSkillExtendCapGuard 防线路径。
// 【线程模型与不变量】32 线程 CyclicBarrier 同步并发；断言最多延长至 3 周期、金币守恒误差为 0、极值时间戳不抛异常且零 SQLITE_BUSY。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整公会技能续期或时间戳夹紧逻辑后编译并独立运行本类回归验证。
package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.redteam.guards.L087_GuildSkillExtendCapGuard;

public final class L087_GuildSkillExtendCapRaceTest {
  private static final int TOTAL_THREADS = 32;
  private static final long BASE_NOW_MS = 1_767_225_600_000L; // 2026-01-01T00:00:00Z
  private static final long EXTEND_MS = GuildDao.DEFAULT_SKILL_DURATION_MS;
  private static final long UNIT_GOLD_COST = 1_000L;
  private static final long INIT_GOLD = 100_000L;
  private static final long GUILD_OID = 10L;
  private static final long CHAR_ID = 101L;

  private L087_GuildSkillExtendCapRaceTest() {}

  private record RaceCounters(
      AtomicInteger okCount, AtomicInteger capRejectedCount, AtomicInteger sqliteBusy,
      AtomicInteger unexpectedErrors) {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l087-guild-skill-extend-cap-");
    try {
      verifySegment1BaselineRegression(tempDir.resolve("seg1_baseline.db"));
      verifySegment2Guarded32ThreadCapRace(tempDir.resolve("seg2_guard_32t.db"));
      verifySegment3BatchPartialFill(tempDir.resolve("seg3_batch_partial.db"));
      verifySegment4ExtremeTimestampsAndArithmetic(tempDir.resolve("seg4_extreme.db"));
    } finally {
      deleteTree(tempDir);
    }
    System.out.println("PASS: L087_GuildSkillExtendCapRaceTest");
  }

  private static void verifySegment1BaselineRegression(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      seedGuildSchema(conn, 0L);
      var learned = SoloGuildProgress.learnSkill(conn, CHAR_ID, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS);
      check(learned.result() == 0, "baseline learnSkill succeeds");

      int freeExtendOk = 0;
      for (int i = 0; i < 10; i++) {
        var ext = SoloGuildProgress.extendSkillExpiration(
            conn, CHAR_ID, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS);
        if (ext.result() == 0) {
          freeExtendOk++;
        }
      }
      long stackedExp = queryLong(conn,
          "SELECT expiration_time_ms FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'");
      double periodsStacked = (double) (stackedExp - BASE_NOW_MS) / (double) EXTEND_MS;

      boolean baselineOverflowed = false;
      try {
        SoloGuildProgress.toAppleMicros(Long.MAX_VALUE);
      } catch (ArithmeticException expected) {
        baselineOverflowed = true;
      }

      System.out.printf(
          "[SEGMENT_1_BASELINE] freeExtendOk=%d/10 periodsStacked=%.2f baselineToAppleOverflow=%s%n",
          freeExtendOk, periodsStacked, baselineOverflowed);

      check(freeExtendOk == 10, "baseline unpatched allows 10/10 free extends");
      check(periodsStacked > 10.0, "baseline unpatched stacks >10 periods without cap");
      check(baselineOverflowed, "baseline toAppleMicros(Long.MAX_VALUE) throws ArithmeticException");
    }
  }

  private static void verifySegment2Guarded32ThreadCapRace(Path dbPath) throws Exception {
    long capMs = BASE_NOW_MS + L087_GuildSkillExtendCapGuard.MAX_EXTEND_PERIODS * EXTEND_MS;
    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open()) {
        seedGuildSchema(conn, INIT_GOLD);
        var learned = SoloGuildProgress.learnSkill(conn, CHAR_ID, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS);
        check(learned.result() == 0, "guarded 32T learnSkill succeeds");
      }

      P12WaveStateDao dao = new P12WaveStateDao(db);
      RaceCounters counters = run32ThreadExtendRace(dao);

      long finalExp;
      long finalGold;
      long updatedAtAfterRace;
      try (Connection conn = db.open()) {
        finalExp = queryLong(conn,
            "SELECT expiration_time_ms FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'");
        finalGold = queryLong(conn, "SELECT gold FROM game_character WHERE id=101");
        updatedAtAfterRace = queryLong(conn,
            "SELECT updated_at FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'");

        var postCap = executeGuardedExtendTx(conn, "GUILD_ATK_01", BASE_NOW_MS, UNIT_GOLD_COST);
        check(postCap.result() == L087_GuildSkillExtendCapGuard.RESULT_EXTEND_CAP_REACHED,
            "post-cap extend rejected");
        long updatedAtPostCap = queryLong(conn,
            "SELECT updated_at FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'");
        check(updatedAtPostCap == updatedAtAfterRace, "rejected extend does not mutate updated_at");
      }

      long expectedSpent = 2L * UNIT_GOLD_COST;
      long actualSpent = INIT_GOLD - finalGold;
      System.out.printf(
          "[SEGMENT_2_GUARD_32T_CAP] ok=%d/%d capRejected=%d/%d finalPeriods=%.2f "
              + "goldSpent=%d expectedSpent=%d sqliteBusy=%d unexpectedErrors=%d%n",
          counters.okCount().get(), TOTAL_THREADS, counters.capRejectedCount().get(), TOTAL_THREADS,
          (double) (finalExp - BASE_NOW_MS) / (double) EXTEND_MS,
          actualSpent, expectedSpent, counters.sqliteBusy().get(), counters.unexpectedErrors().get());

      check(counters.unexpectedErrors().get() == 0, "32T unexpectedErrors == 0");
      check(counters.sqliteBusy().get() == 0, "32T sqliteBusy == 0");
      check(counters.okCount().get() == 2, "32T exactly 2 extends succeed (1 -> 2 -> 3 periods)");
      check(counters.capRejectedCount().get() == TOTAL_THREADS - 2, "32T remaining 30 threads cap-rejected");
      check(finalExp == capMs, "32T final expiration locked strictly at 3 periods");
      check(actualSpent == expectedSpent, "32T gold conservation drift == 0");
    }
  }

  private static RaceCounters run32ThreadExtendRace(P12WaveStateDao dao) throws Exception {
    RaceCounters counters = new RaceCounters(
        new AtomicInteger(), new AtomicInteger(), new AtomicInteger(), new AtomicInteger());
    CyclicBarrier barrier = new CyclicBarrier(TOTAL_THREADS);
    ExecutorService pool = Executors.newFixedThreadPool(TOTAL_THREADS);
    try {
      for (int i = 0; i < TOTAL_THREADS; i++) {
        pool.submit(() -> runExtendWorker(dao, barrier, counters));
      }
      pool.shutdown();
      check(pool.awaitTermination(30, TimeUnit.SECONDS), "32T pool finishes within 30s");
    } finally {
      pool.shutdownNow();
    }
    return counters;
  }

  private static void runExtendWorker(
      P12WaveStateDao dao, CyclicBarrier barrier, RaceCounters counters) {
    try {
      barrier.await(10, TimeUnit.SECONDS);
      var res = dao.runAtomic(true,
          conn -> executeGuardedExtendTx(conn, "GUILD_ATK_01", BASE_NOW_MS, UNIT_GOLD_COST));
      if (res.result() == 0) {
        counters.okCount().incrementAndGet();
      } else if (res.result() == L087_GuildSkillExtendCapGuard.RESULT_EXTEND_CAP_REACHED) {
        counters.capRejectedCount().incrementAndGet();
      } else {
        counters.unexpectedErrors().incrementAndGet();
      }
    } catch (Throwable err) {
      if (isSqliteBusy(err)) {
        counters.sqliteBusy().incrementAndGet();
      } else {
        counters.unexpectedErrors().incrementAndGet();
      }
    }
  }

  private static void verifySegment3BatchPartialFill(Path dbPath) throws Exception {
    long halfCycle = EXTEND_MS / 2L;
    long capMs = BASE_NOW_MS + 3L * EXTEND_MS;
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      seedGuildSchema(conn, INIT_GOLD);
      check(SoloGuildProgress.learnSkill(conn, CHAR_ID, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS).result() == 0,
          "learn A");
      check(SoloGuildProgress.learnSkill(conn, CHAR_ID, "AlphaGuild", "GUILD_DEF_01", BASE_NOW_MS).result() == 0,
          "learn B");

      long expA0 = BASE_NOW_MS + 2L * EXTEND_MS + halfCycle;
      long expB0 = BASE_NOW_MS + halfCycle;
      setExpiration(conn, "GUILD_ATK_01", expA0, 1);
      setExpiration(conn, "GUILD_DEF_01", expB0, 1);

      var b1 = executeGuardedExtendTx(conn, "", BASE_NOW_MS, UNIT_GOLD_COST);
      check(b1.result() == 0 && b1.expirationTimeMs() == capMs, "batch #1 succeeds and reaches cap");
      check(queryExpiration(conn, "GUILD_ATK_01") == capMs, "batch #1 A truncated to 3.0 cycles");
      check(queryExpiration(conn, "GUILD_DEF_01") == expB0 + EXTEND_MS, "batch #1 B extended to 1.5 cycles");
      check(queryLong(conn, "SELECT gold FROM game_character WHERE id=101") == INIT_GOLD - 2L * UNIT_GOLD_COST,
          "batch #1 charged 2 skills");

      var b2 = executeGuardedExtendTx(conn, "", BASE_NOW_MS, UNIT_GOLD_COST);
      check(b2.result() == 0 && b2.expirationTimeMs() == capMs, "batch #2 succeeds for non-capped B");
      check(queryExpiration(conn, "GUILD_ATK_01") == capMs, "batch #2 A unchanged at 3.0 cycles");
      check(queryExpiration(conn, "GUILD_DEF_01") == expB0 + 2L * EXTEND_MS, "batch #2 B extended to 2.5 cycles");
      check(queryLong(conn, "SELECT gold FROM game_character WHERE id=101") == INIT_GOLD - 3L * UNIT_GOLD_COST,
          "batch #2 charged only 1 eligible skill");

      var b3 = executeGuardedExtendTx(conn, "", BASE_NOW_MS, UNIT_GOLD_COST);
      check(b3.result() == 0 && queryExpiration(conn, "GUILD_DEF_01") == capMs, "batch #3 B saturates to 3.0");

      long goldBeforeB4 = queryLong(conn, "SELECT gold FROM game_character WHERE id=101");
      var b4 = executeGuardedExtendTx(conn, "", BASE_NOW_MS, UNIT_GOLD_COST);
      check(b4.result() == L087_GuildSkillExtendCapGuard.RESULT_EXTEND_CAP_REACHED, "batch #4 rejected when all capped");
      check(queryLong(conn, "SELECT gold FROM game_character WHERE id=101") == goldBeforeB4,
          "batch #4 rejected without debiting gold");

      System.out.printf(
          "[SEGMENT_3_BATCH_PARTIAL_FILL] b1=%d b2=%d b3=%d b4=%d goldSpent=%d%n",
          b1.result(), b2.result(), b3.result(), b4.result(), INIT_GOLD - goldBeforeB4);
    }
  }

  private static void verifySegment4ExtremeTimestampsAndArithmetic(Path dbPath) throws Exception {
    long maxSafeMs = L087_GuildSkillExtendCapGuard.MAX_SAFE_APPLE_EPOCH_MS;
    long maxSafeMicros = L087_GuildSkillExtendCapGuard.toAppleMicros(maxSafeMs);
    check(maxSafeMicros > 0L, "max safe Apple micros > 0");
    check(L087_GuildSkillExtendCapGuard.toAppleMicros(0L) == 0L, "zero epoch -> 0");
    check(L087_GuildSkillExtendCapGuard.toAppleMicros(-500L) == 0L, "negative epoch -> 0");
    check(L087_GuildSkillExtendCapGuard.toAppleMicros(Long.MAX_VALUE) == maxSafeMicros,
        "Long.MAX_VALUE clamped safely");
    check(L087_GuildSkillExtendCapGuard.toAppleMicros(9_500_000_000_000_000L) == maxSafeMicros,
        "9.5e15 clamped safely");

    long learnedExtreme = L087_GuildSkillExtendCapGuard.computeSafeLearnExpirationMs(
        0L, Long.MAX_VALUE - 100L, EXTEND_MS);
    check(learnedExtreme == maxSafeMs, "learnSkill extreme nowMs clamped to MAX_SAFE_APPLE_EPOCH_MS");
    check(L087_GuildSkillExtendCapGuard.saturatingAdd(Long.MAX_VALUE, 100L) == Long.MAX_VALUE,
        "saturatingAdd long clamps");
    check(L087_GuildSkillExtendCapGuard.saturatingMultiply(Long.MAX_VALUE / 2L, 4L) == Long.MAX_VALUE,
        "saturatingMultiply long clamps");
    check(L087_GuildSkillExtendCapGuard.saturatingAddInt(Integer.MAX_VALUE, 10) == Integer.MAX_VALUE,
        "saturatingAddInt clamps");
    check(L087_GuildSkillExtendCapGuard.saturatingMultiplyInt(Integer.MAX_VALUE, 100) == Integer.MAX_VALUE,
        "saturatingMultiplyInt clamps");

    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      seedGuildSchema(conn, INIT_GOLD);
      check(SoloGuildProgress.learnSkill(conn, CHAR_ID, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS).result() == 0,
          "learn dirty skill");
      setExpiration(conn, "GUILD_ATK_01", Long.MAX_VALUE, 1);

      var dirtyExt = executeGuardedExtendTx(conn, "", BASE_NOW_MS, UNIT_GOLD_COST);
      check(dirtyExt.result() == L087_GuildSkillExtendCapGuard.RESULT_EXTEND_CAP_REACHED,
          "dirty Long.MAX_VALUE row rejected from further growth");
      check(dirtyExt.expirationTimeMs() == maxSafeMs,
          "dirty row response expiration clamped to MAX_SAFE_APPLE_EPOCH_MS");
      check(L087_GuildSkillExtendCapGuard.toAppleMicros(dirtyExt.expirationTimeMs()) == maxSafeMicros,
          "dirty row response encodes to Apple micros without throwing");

      System.out.printf(
          "[SEGMENT_4_EXTREME_TIMESTAMPS] maxSafeMicros=%d dirtyExtResult=%d dirtyExtExp=%d%n",
          maxSafeMicros, dirtyExt.result(), dirtyExt.expirationTimeMs());
    }
  }

  private static GuildDao.SkillLifecycleResult executeGuardedExtendTx(
      Connection conn, String targetSkill, long nowMs, long unitGoldCost) throws SQLException {
    List<GuildDao.SkillStateRow> targets = loadExtendTargets(conn, targetSkill);
    return L087_GuildSkillExtendCapGuard.executeGuardedExtend(
        conn, GUILD_OID, "AlphaGuild", "MasterChar", CHAR_ID, targets, nowMs, EXTEND_MS, unitGoldCost);
  }

  private static List<GuildDao.SkillStateRow> loadExtendTargets(Connection conn, String skillId)
      throws SQLException {
    boolean filter = skillId != null && !skillId.isBlank();
    String sql = filter
        ? "SELECT skill_id, level, sp_cost, expiration_time_ms, buff_active "
            + "FROM guild_skill_state WHERE guild_id=? AND skill_id=? AND level>0"
        : "SELECT skill_id, level, sp_cost, expiration_time_ms, buff_active "
            + "FROM guild_skill_state WHERE guild_id=? AND level>0 ORDER BY skill_id ASC";
    List<GuildDao.SkillStateRow> list = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, GUILD_OID);
      if (filter) {
        ps.setString(2, skillId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          list.add(new GuildDao.SkillStateRow(
              rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getLong(4), rs.getInt(5) != 0));
        }
      }
    }
    return list;
  }

  private static void seedGuildSchema(Connection conn, long initGold) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE guild_rule(key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT NOT NULL)");
      st.execute("CREATE TABLE game_character("
          + "id INTEGER PRIMARY KEY, name TEXT NOT NULL, level INTEGER NOT NULL, gold INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO game_character VALUES(101,'MasterChar',70," + initGold + ")");
      st.execute("CREATE TABLE game_guild(id INTEGER PRIMARY KEY, guild_id TEXT NOT NULL UNIQUE, "
          + "promotion TEXT NOT NULL DEFAULT '', master_character_id INTEGER, level INTEGER NOT NULL DEFAULT 1, "
          + "capacity INTEGER NOT NULL DEFAULT 30, novice INTEGER NOT NULL DEFAULT 0, hidden INTEGER NOT NULL DEFAULT 0, "
          + "notice_title TEXT NOT NULL DEFAULT '', notice_content TEXT NOT NULL DEFAULT '', "
          + "notice_writer TEXT NOT NULL DEFAULT '', notice_time INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO game_guild(id,guild_id,master_character_id,level,novice) "
          + "VALUES(10,'AlphaGuild',101,5,0)");
      st.execute("CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, "
          + "grade TEXT NOT NULL, memo TEXT NOT NULL DEFAULT '', title TEXT NOT NULL DEFAULT '', "
          + "contribution INTEGER NOT NULL DEFAULT 0, coin INTEGER NOT NULL DEFAULT 0, joined_at INTEGER NOT NULL DEFAULT 1)");
      st.execute("INSERT INTO guild_member(character_id,guild_id,grade) VALUES(101,10,'MASTER')");
      st.execute("CREATE TABLE p3_guild_rule(id INTEGER PRIMARY KEY CHECK(id=1), fatigue INTEGER NOT NULL, "
          + "sp INTEGER NOT NULL, skill TEXT NOT NULL)");
      st.execute("INSERT INTO p3_guild_rule VALUES(1,2,2,'GUILD_ATK_01')");
      st.execute("CREATE TABLE Skill(src_file TEXT, Id TEXT, SkillDetailInfo_MaxLevel INTEGER, "
          + "SkillDetailInfo_SpToLearn INTEGER, SkillDetailInfo_MinLevelToLearn INTEGER, "
          + "SkillDetailInfo_LearnInterval INTEGER)");
      st.execute("INSERT INTO Skill VALUES('Skill/Guild.xml','GUILD_ATK_01',2,1,2,1),"
          + "('Skill/Guild.xml','GUILD_DEF_01',3,1,2,1)");
      st.execute("CREATE TABLE guild_skill_state(guild_id INTEGER NOT NULL, skill_id TEXT NOT NULL, "
          + "level INTEGER NOT NULL, sp_cost INTEGER NOT NULL, expiration_time_ms INTEGER NOT NULL, "
          + "buff_active INTEGER NOT NULL, updated_at INTEGER NOT NULL, PRIMARY KEY(guild_id,skill_id))");
    }
  }

  private static void setExpiration(Connection conn, String skillId, long expMs, int buffActive)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE guild_skill_state SET expiration_time_ms=?, buff_active=? WHERE guild_id=? AND skill_id=?")) {
      ps.setLong(1, expMs);
      ps.setInt(2, buffActive);
      ps.setLong(3, GUILD_OID);
      ps.setString(4, skillId);
      ps.executeUpdate();
    }
  }

  private static long queryExpiration(Connection conn, String skillId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT expiration_time_ms FROM guild_skill_state WHERE guild_id=? AND skill_id=?")) {
      ps.setLong(1, GUILD_OID);
      ps.setString(2, skillId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "expected skill row " + skillId);
        return rs.getLong(1);
      }
    }
  }

  private static long queryLong(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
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

  private static void deleteTree(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
