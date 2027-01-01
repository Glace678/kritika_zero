// 【模块职责】验证公会技能续期上限饱和截断、批量部分补满与极端时间戳安全微秒夹紧。
// 【上游入口与下游输出】直接调用 SoloGuildProgress 技能生命周期与快照接口，操作独占临时 SQLite 库。
// 【线程模型与不变量】单线程隔离测试，每次使用独立临时库并在 finally 中清理。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 SoloGuildProgress 续期或时间戳逻辑后运行本测试及 GuildSkillAndRenameRegression。
package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.feature.SoloGuildProgress;

public final class L146GuildSkillExtendTest {
  private static final long BASE_NOW_MS = 1_767_225_600_000L; // 2026-01-01T00:00:00Z
  private static final long EXPECTED_MAX_EPOCH_MS = 253_402_300_799_999L;

  private L146GuildSkillExtendTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l146-guild-skill-extend-");
    try {
      verifyScenario1CapAndSaturation(dir);
      verifyScenario2BatchPartialFill(dir);
      verifyScenario3DirtyDbExtremeTimestamps(dir);
      verifyLearnSkillExtremeNowProtection(dir);
      verifyScenario5PreFilteredGoldDebit(dir);
    } finally {
      deleteTree(dir);
    }
    System.out.println("PASS L146GuildSkillExtendTest");
  }

  private static void verifyScenario1CapAndSaturation(Path dir) throws Exception {
    Path dbPath = dir.resolve("scenario1-cap.db");
    long extendMs = GuildDao.DEFAULT_SKILL_DURATION_MS;
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      seedGuildDb(conn);
      var learned = SoloGuildProgress.learnSkill(conn, 101L, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS);
      check(learned.result() == 0, "learnSkill should succeed");
      check(learned.expirationTimeMs() == BASE_NOW_MS + extendMs, "initial learn sets 1 cycle");

      // Call 1: 1 cycle -> 2 cycles
      var ext1 = SoloGuildProgress.extendSkillExpiration(conn, 101L, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS);
      check(ext1.result() == 0, "extend #1 should succeed");
      check(ext1.expirationTimeMs() == BASE_NOW_MS + 2L * extendMs, "extend #1 reaches 2 cycles");
      check(queryExpiration(conn, 10L, "GUILD_ATK_01") == BASE_NOW_MS + 2L * extendMs, "DB after extend #1");

      // Call 2: 2 cycles -> 3 cycles (cap)
      long capMs = BASE_NOW_MS + 3L * extendMs;
      var ext2 = SoloGuildProgress.extendSkillExpiration(conn, 101L, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS);
      check(ext2.result() == 0, "extend #2 should succeed and saturate to 3 cycles");
      check(ext2.expirationTimeMs() == capMs, "extend #2 reaches 3-cycle cap");
      check(queryExpiration(conn, 10L, "GUILD_ATK_01") == capMs, "DB after extend #2");

      // Calls 3..10: already at cap, must return non-zero error and not mutate DB
      long updatedAtBefore = queryUpdatedAt(conn, 10L, "GUILD_ATK_01");
      for (int i = 3; i <= 10; i++) {
        var ext = SoloGuildProgress.extendSkillExpiration(conn, 101L, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS);
        check(ext.result() != 0, "extend #" + i + " must fail with non-zero result");
        check(ext.expirationTimeMs() == capMs, "extend #" + i + " returns current cap expiration");
        check(queryExpiration(conn, 10L, "GUILD_ATK_01") == capMs, "DB expiration unchanged on extend #" + i);
        check(queryUpdatedAt(conn, 10L, "GUILD_ATK_01") == updatedAtBefore,
            "DB updated_at unchanged on rejected extend #" + i);
      }
    }
  }

  private static void verifyScenario2BatchPartialFill(Path dir) throws Exception {
    Path dbPath = dir.resolve("scenario2-batch.db");
    long extendMs = GuildDao.DEFAULT_SKILL_DURATION_MS;
    long halfCycle = extendMs / 2L;
    long capMs = BASE_NOW_MS + 3L * extendMs;
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      seedGuildDb(conn);
      check(SoloGuildProgress.learnSkill(conn, 101L, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS).result() == 0,
          "learn skill A");
      check(SoloGuildProgress.learnSkill(conn, 101L, "AlphaGuild", "GUILD_DEF_01", BASE_NOW_MS).result() == 0,
          "learn skill B");

      // Skill A: 2.5 cycles remaining; Skill B: 0.5 cycles remaining
      long expA0 = BASE_NOW_MS + 2L * extendMs + halfCycle;
      long expB0 = BASE_NOW_MS + halfCycle;
      setExpiration(conn, 10L, "GUILD_ATK_01", expA0, 1);
      setExpiration(conn, 10L, "GUILD_DEF_01", expB0, 1);

      // Batch extend #1: A saturates to 3 cycles, B grows to 1.5 cycles
      var batch1 = SoloGuildProgress.extendSkillExpiration(conn, 101L, "AlphaGuild", "", BASE_NOW_MS);
      check(batch1.result() == 0, "batch extend #1 succeeds");
      check(queryExpiration(conn, 10L, "GUILD_ATK_01") == capMs, "skill A saturated to 3 cycles");
      check(queryExpiration(conn, 10L, "GUILD_DEF_01") == expB0 + extendMs, "skill B extended to 1.5 cycles");
      check(batch1.expirationTimeMs() == capMs, "batch #1 returns max effective expiration");

      // Batch extend #2: A stays at 3 cycles, B grows to 2.5 cycles
      var batch2 = SoloGuildProgress.extendSkillExpiration(conn, 101L, "AlphaGuild", "", BASE_NOW_MS);
      check(batch2.result() == 0, "batch extend #2 succeeds for non-capped skill B");
      check(queryExpiration(conn, 10L, "GUILD_ATK_01") == capMs, "skill A stays at 3 cycles");
      check(queryExpiration(conn, 10L, "GUILD_DEF_01") == expB0 + 2L * extendMs, "skill B extended to 2.5 cycles");
    }
  }

  private static void verifyScenario3DirtyDbExtremeTimestamps(Path dir) throws Exception {
    Path dbPath = dir.resolve("scenario3-dirty-db.db");
    long expectedMaxMicros = SoloGuildProgress.toAppleMicros(EXPECTED_MAX_EPOCH_MS);
    check(expectedMaxMicros > 0L, "max safe Apple micros must be positive");
    check(SoloGuildProgress.toAppleMicros(0L) == 0L, "zero epoch returns 0");
    check(SoloGuildProgress.toAppleMicros(-100L) == 0L, "negative epoch returns 0");
    check(SoloGuildProgress.toAppleMicros(Long.MAX_VALUE) == expectedMaxMicros,
        "toAppleMicros(Long.MAX_VALUE) clamped");
    check(SoloGuildProgress.toAppleMicros(9_500_000_000_000_000L) == expectedMaxMicros,
        "toAppleMicros(9.5e15) clamped");

    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open()) {
        seedGuildDb(conn);
        check(SoloGuildProgress.learnSkill(conn, 101L, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS).result() == 0,
            "learn skill A");
        check(SoloGuildProgress.learnSkill(conn, 101L, "AlphaGuild", "GUILD_DEF_01", BASE_NOW_MS).result() == 0,
            "learn skill B");
        setExpiration(conn, 10L, "GUILD_ATK_01", Long.MAX_VALUE, 1);
        setExpiration(conn, 10L, "GUILD_DEF_01", 9_500_000_000_000_000L, 1);
      }

      // Read path: skillSnapshot must not throw and must return clamped positive micros
      var snap = SoloGuildProgress.skillSnapshot(db, 10L, BASE_NOW_MS);
      check(snap.buffs().size() == 2, "snapshot contains both active buffs");
      check(SoloGuildProgress.toAppleMicros(snap.skillExpirationTimeMs()) == expectedMaxMicros,
          "snapshot max expiration converts to clamped Apple micros");
      for (Map<String, Object> buff : snap.buffs()) {
        @SuppressWarnings("unchecked")
        Map<String, Object> value = (Map<String, Object>) buff.get("Value");
        long expMicros = ((Number) value.get("ExpirationDate")).longValue();
        check(expMicros == expectedMaxMicros, "buff ExpirationDate clamped to max safe Apple micros");
      }

      // Write path: extendSkillExpiration on dirty DB rows must not throw and must reject further growth
      try (Connection conn = db.open()) {
        var ext = SoloGuildProgress.extendSkillExpiration(conn, 101L, "AlphaGuild", "", BASE_NOW_MS);
        check(ext.result() != 0, "extending already-overflowed active skills returns non-zero");
        long extMicros = SoloGuildProgress.toAppleMicros(ext.expirationTimeMs());
        check(extMicros == expectedMaxMicros, "extend result ExpirationTime clamped to max safe Apple micros");
      }
    }
  }

  private static void verifyLearnSkillExtremeNowProtection(Path dir) throws Exception {
    Path dbPath = dir.resolve("scenario4-learn-overflow.db");
    long expectedMaxMicros = SoloGuildProgress.toAppleMicros(EXPECTED_MAX_EPOCH_MS);
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      seedGuildDb(conn);
      var learned = SoloGuildProgress.learnSkill(conn, 101L, "AlphaGuild", "GUILD_ATK_01", Long.MAX_VALUE - 100L);
      check(learned.result() == 0, "learnSkill with extreme nowMs succeeds without overflow");
      check(learned.expirationTimeMs() == EXPECTED_MAX_EPOCH_MS,
          "learnSkill clamps extreme nowMs expiration to MAX_SAFE_APPLE_EPOCH_MS");
      check(SoloGuildProgress.toAppleMicros(learned.expirationTimeMs()) == expectedMaxMicros,
          "learned extreme expiration encodes safely");
    }
  }

  private static void verifyScenario5PreFilteredGoldDebit(Path dir) throws Exception {
    Path dbPath = dir.resolve("scenario5-prefilter-debit.db");
    long extendMs = GuildDao.DEFAULT_SKILL_DURATION_MS;
    long capMs = BASE_NOW_MS + 3L * extendMs;
    long unitCost = 500L;
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      seedGuildDb(conn);
      try (Statement st = conn.createStatement()) {
        st.execute("ALTER TABLE game_character ADD COLUMN gold INTEGER NOT NULL DEFAULT 0");
        st.execute("INSERT INTO guild_rule(key,value,source) VALUES('"
            + GuildDao.RULE_SKILL_EXTEND_GOLD_COST + "','" + unitCost + "','test')");
      }
      setCharacterGold(conn, 101L, 1200L);
      check(SoloGuildProgress.learnSkill(conn, 101L, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS).result() == 0,
          "learn skill A for debit test");
      check(SoloGuildProgress.learnSkill(conn, 101L, "AlphaGuild", "GUILD_DEF_01", BASE_NOW_MS).result() == 0,
          "learn skill B for debit test");

      // Skill A is already at 3-cycle cap; Skill B is at 1 cycle (extendable)
      setExpiration(conn, 10L, "GUILD_ATK_01", capMs, 1);
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE guild_skill_state SET updated_at=? WHERE guild_id=?")) {
        ps.setLong(1, BASE_NOW_MS - 1000L);
        ps.setLong(2, 10L);
        ps.executeUpdate();
      }
      long atkUpdatedBefore = queryUpdatedAt(conn, 10L, "GUILD_ATK_01");

      // Mixed batch: 1 capped + 1 extendable -> debits exactly 1 unit (500), leaves A untouched, extends B
      var mixed = SoloGuildProgress.extendSkillExpiration(conn, 101L, "AlphaGuild", "", BASE_NOW_MS);
      check(mixed.result() == 0, "mixed batch extend succeeds");
      check(queryCharacterGold(conn, 101L) == 700L, "mixed batch debits only 1 unit cost (1200 -> 700)");
      check(queryExpiration(conn, 10L, "GUILD_ATK_01") == capMs, "capped skill A expiration unchanged");
      check(queryUpdatedAt(conn, 10L, "GUILD_ATK_01") == atkUpdatedBefore, "capped skill A updated_at unchanged");
      check(queryExpiration(conn, 10L, "GUILD_DEF_01") == BASE_NOW_MS + 2L * extendMs,
          "extendable skill B extended by 1 cycle");

      // Insufficient gold: B still extendable, gold=499 < 500 -> returns code 5 and does not mutate DB
      setCharacterGold(conn, 101L, 499L);
      long defExpBefore = queryExpiration(conn, 10L, "GUILD_DEF_01");
      long defUpdatedBefore = queryUpdatedAt(conn, 10L, "GUILD_DEF_01");
      var poor = SoloGuildProgress.extendSkillExpiration(conn, 101L, "AlphaGuild", "", BASE_NOW_MS);
      check(poor.result() == 5, "insufficient gold returns result code 5");
      check(queryCharacterGold(conn, 101L) == 499L, "insufficient gold leaves character gold unchanged");
      check(queryExpiration(conn, 10L, "GUILD_DEF_01") == defExpBefore,
          "insufficient gold leaves skill expiration unchanged");
      check(queryUpdatedAt(conn, 10L, "GUILD_DEF_01") == defUpdatedBefore,
          "insufficient gold leaves skill updated_at unchanged");

      // All skills at cap: zero gold debited, non-zero non-5 error code, DB unchanged
      setCharacterGold(conn, 101L, 1000L);
      setExpiration(conn, 10L, "GUILD_DEF_01", capMs, 1);
      long defCapUpdatedBefore = queryUpdatedAt(conn, 10L, "GUILD_DEF_01");
      var allCapped = SoloGuildProgress.extendSkillExpiration(conn, 101L, "AlphaGuild", "", BASE_NOW_MS);
      check(allCapped.result() != 0 && allCapped.result() != 5,
          "all-capped batch returns non-zero cap failure code distinct from insufficient gold (5)");
      check(allCapped.expirationTimeMs() == capMs, "all-capped batch returns current cap expiration");
      check(queryCharacterGold(conn, 101L) == 1000L, "all-capped batch debits 0 gold");
      check(queryExpiration(conn, 10L, "GUILD_ATK_01") == capMs, "all-capped keeps skill A at cap");
      check(queryExpiration(conn, 10L, "GUILD_DEF_01") == capMs, "all-capped keeps skill B at cap");
      check(queryUpdatedAt(conn, 10L, "GUILD_DEF_01") == defCapUpdatedBefore,
          "all-capped leaves skill B updated_at unchanged");
    }
  }

  private static void seedGuildDb(Connection conn) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE guild_rule(key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT NOT NULL)");
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT NOT NULL, level INTEGER NOT NULL)");
      st.execute("INSERT INTO game_character VALUES(101,'MasterChar',70)");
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

  private static void setExpiration(
      Connection conn, long guildId, String skillId, long expMs, int buffActive) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE guild_skill_state SET expiration_time_ms=?, buff_active=? WHERE guild_id=? AND skill_id=?")) {
      ps.setLong(1, expMs);
      ps.setInt(2, buffActive);
      ps.setLong(3, guildId);
      ps.setString(4, skillId);
      ps.executeUpdate();
    }
  }

  private static long queryExpiration(Connection conn, long guildId, String skillId) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT expiration_time_ms FROM guild_skill_state WHERE guild_id=? AND skill_id=?")) {
      ps.setLong(1, guildId);
      ps.setString(2, skillId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "expected skill row " + skillId);
        return rs.getLong(1);
      }
    }
  }

  private static long queryUpdatedAt(Connection conn, long guildId, String skillId) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT updated_at FROM guild_skill_state WHERE guild_id=? AND skill_id=?")) {
      ps.setLong(1, guildId);
      ps.setString(2, skillId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "expected skill row " + skillId);
        return rs.getLong(1);
      }
    }
  }

  private static void setCharacterGold(Connection conn, long characterId, long gold) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement("UPDATE game_character SET gold=? WHERE id=?")) {
      ps.setLong(1, gold);
      ps.setLong(2, characterId);
      ps.executeUpdate();
    }
  }

  private static long queryCharacterGold(Connection conn, long characterId) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "expected character row " + characterId);
        return rs.getLong(1);
      }
    }
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("L146GuildSkillExtendTest failed: " + msg);
    }
  }

  private static void deleteTree(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
