// 【模块职责】对抗回归公会技能续期封顶与防溢出、全会技能重置会长收口、权限矩阵联动与可选金币扣费。
// 【上游入口与下游输出】直接驱动 SoloGuildProgress 与 GuildDao，操作独占临时 SQLite 数据库并验证落盘状态。
// 【线程模型与不变量】单线程隔离临时库运行，不触碰真实存档；每组用例独立建库并在 finally 中清理。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改公会技能续期、重置权限或扣费规则后必须复跑本回归与既有公会回归。
package org.jfzr.game;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.feature.SoloGuildProgress;

public final class GuildSkillLifecycleAdversarialRegression {
  private static final long BASE_NOW_MS = 1_767_225_600_000L; // 2026-01-01T00:00:00Z

  private GuildSkillLifecycleAdversarialRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("guild-skill-lifecycle-adv-");
    try {
      verifyExtendCapAndOverflowProtection(dir);
      verifyResetDefaultMasterOnly(dir);
      verifyAuthorityMatrixRevocationAndGrant(dir);
      verifyOptionalExtendGoldCost(dir);
    } finally {
      deleteTree(dir);
    }
    System.out.println("PASS GuildSkillLifecycleAdversarialRegression: cap, overflow, reset auth, matrix & gold cost");
  }

  private static void verifyExtendCapAndOverflowProtection(Path dir) throws Exception {
    Path dbPath = dir.resolve("cap-and-overflow.db");
    long extendMs = GuildDao.DEFAULT_SKILL_DURATION_MS;
    long expectedCapMs = BASE_NOW_MS + 3L * extendMs;
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      seedDb(conn, true);
      var learned = SoloGuildProgress.learnSkill(conn, 102L, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS);
      check(learned.result() == 0, "manager can learn skill by default");
      check(learned.expirationTimeMs() == BASE_NOW_MS + extendMs, "initial expiration is 30 days");

      int successes = 0;
      int capRejects = 0;
      for (int i = 0; i < 100; i++) {
        var res = SoloGuildProgress.extendSkillExpiration(conn, 102L, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS);
        if (res.result() == 0) {
          successes++;
        } else {
          check(res.result() == 3, "cap rejection must return result=3, got " + res.result());
          check(res.expirationTimeMs() == expectedCapMs, "cap rejection returns current max expiration");
          capRejects++;
        }
        long currentExp = queryLong(conn,
            "SELECT expiration_time_ms FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'");
        check(currentExp > 0L && currentExp <= expectedCapMs,
            "expiration must stay bounded <= 90 days without overflow, got " + currentExp);
      }
      check(successes == 2 && capRejects == 98,
          "100 consecutive extends should succeed twice (30->60->90d) and reject 98 times");

      // Dirty DB extreme timestamp must be rejected safely without DateTimeException
      exec(conn, "UPDATE guild_skill_state SET expiration_time_ms=" + Long.MAX_VALUE
          + ", buff_active=1 WHERE guild_id=10 AND skill_id='GUILD_ATK_01'");
      var overflowRes = SoloGuildProgress.extendSkillExpiration(
          conn, 102L, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS);
      check(overflowRes.result() == 3, "dirty MAX_VALUE expiration rejected with result=3");
      long micros = SoloGuildProgress.toAppleMicros(overflowRes.expirationTimeMs());
      check(micros == SoloGuildProgress.toAppleMicros(SoloGuildProgress.MAX_SAFE_APPLE_EPOCH_MS),
          "dirty MAX_VALUE expiration clamps cleanly in toAppleMicros");

      // Custom GuildSkillMaxExpirationDays lower-bound clamped to >= 2 * skillDurationMs
      exec(conn, "INSERT OR REPLACE INTO guild_rule VALUES('GuildSkillMaxExpirationDays','10','test')");
      check(GuildDao.maxSkillDurationMs(conn) == 2L * extendMs,
          "GuildSkillMaxExpirationDays below 2x single duration clamps to 2x");
    }
  }

  private static void verifyResetDefaultMasterOnly(Path dir) throws Exception {
    Path dbPath = dir.resolve("reset-master-only.db");
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      seedDb(conn, false);
      check(SoloGuildProgress.learnSkill(conn, 101L, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS).result() == 0,
          "master learns Lv1");
      check(SoloGuildProgress.learnSkill(conn, 102L, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS).result() == 0,
          "manager learns Lv2");
      long expBefore = queryLong(conn,
          "SELECT expiration_time_ms FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'");

      // Manager reset denied by default
      var mgrReset = SoloGuildProgress.resetGuildSkills(conn, 102L, "AlphaGuild", BASE_NOW_MS + 1000L);
      check(mgrReset.result() == 1, "manager reset denied by default with result=1");
      check("AlphaGuild".equals(mgrReset.guildId()) && "ManagerChar".equals(mgrReset.playerId()),
          "denied reset preserves GuildId and PlayerId");
      check(queryInt(conn, "SELECT level FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'") == 2,
          "skill level unchanged after manager reset denial");
      check(queryLong(conn,
          "SELECT expiration_time_ms FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'") == expBefore,
          "skill expiration unchanged after manager reset denial");

      // Master reset succeeds
      var masterReset = SoloGuildProgress.resetGuildSkills(conn, 101L, "AlphaGuild", BASE_NOW_MS + 2000L);
      check(masterReset.result() == 0, "master reset succeeds");
      check(queryInt(conn, "SELECT level FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'") == 0,
          "master reset clears skill level to 0");
      check(queryLong(conn,
          "SELECT expiration_time_ms FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'") == 0L,
          "master reset clears expiration to 0");
    }
  }

  private static void verifyAuthorityMatrixRevocationAndGrant(Path dir) throws Exception {
    Path dbPath = dir.resolve("authority-matrix.db");
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      seedDb(conn, true);
      exec(conn, "CREATE TABLE guild_management_authority("
          + "guild_id INTEGER NOT NULL, authority_key TEXT NOT NULL, "
          + "granted_mask INTEGER NOT NULL, updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY(guild_id, authority_key))");
      // Revoke SKILL from MANAGER (only MASTER bit=1)
      exec(conn, "INSERT INTO guild_management_authority VALUES(10,'SKILL',1,100)");

      var mgrLearnDenied = SoloGuildProgress.learnSkill(conn, 102L, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS);
      check(mgrLearnDenied.result() == 1, "manager learnSkill denied when SKILL authority revoked");

      var masterLearn = SoloGuildProgress.learnSkill(conn, 101L, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS);
      check(masterLearn.result() == 0, "master learnSkill still succeeds");

      var mgrExtendDenied = SoloGuildProgress.extendSkillExpiration(
          conn, 102L, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS);
      check(mgrExtendDenied.result() == 1, "manager extendSkillExpiration denied when SKILL authority revoked");

      var masterExtend = SoloGuildProgress.extendSkillExpiration(
          conn, 101L, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS);
      check(masterExtend.result() == 0, "master extendSkillExpiration still succeeds");

      // Explicitly grant SKILL_RESET to MANAGER (MASTER|MANAGER = 3)
      exec(conn, "INSERT INTO guild_management_authority VALUES(10,'SKILL_RESET',3,100)");
      var mgrResetGranted = SoloGuildProgress.resetGuildSkills(conn, 102L, "AlphaGuild", BASE_NOW_MS + 1000L);
      check(mgrResetGranted.result() == 0, "manager reset succeeds when SKILL_RESET explicitly granted");
      check(queryInt(conn, "SELECT level FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'") == 0,
          "granted manager reset clears skill level");
    }
  }

  private static void verifyOptionalExtendGoldCost(Path dir) throws Exception {
    Path dbPath = dir.resolve("extend-gold-cost.db");
    long extendMs = GuildDao.DEFAULT_SKILL_DURATION_MS;
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      seedDb(conn, true);
      exec(conn, "INSERT INTO guild_rule VALUES('GuildSkillExtendGoldCost','10000','test')");
      check(SoloGuildProgress.learnSkill(conn, 101L, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS).result() == 0,
          "learn skill before cost test");
      long expAfterLearn = queryLong(conn,
          "SELECT expiration_time_ms FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'");

      // Insufficient gold -> result=4, gold & skill state unchanged
      exec(conn, "UPDATE game_character SET gold=5000 WHERE id=102");
      var failGold = SoloGuildProgress.extendSkillExpiration(conn, 102L, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS);
      check(failGold.result() == 4, "insufficient gold returns result=4, got " + failGold.result());
      check(queryLong(conn, "SELECT gold FROM game_character WHERE id=102") == 5000L,
          "gold unchanged on insufficient balance");
      check(queryLong(conn,
          "SELECT expiration_time_ms FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'")
          == expAfterLearn, "expiration unchanged on insufficient balance");

      // Sufficient gold -> atomic debit & extend (30d -> 60d -> 90d)
      exec(conn, "UPDATE game_character SET gold=25000 WHERE id=102");
      var ok1 = SoloGuildProgress.extendSkillExpiration(conn, 102L, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS);
      check(ok1.result() == 0, "extend #1 succeeds with sufficient gold");
      check(queryLong(conn, "SELECT gold FROM game_character WHERE id=102") == 15000L,
          "extend #1 atomically debits 10000 gold");
      check(ok1.expirationTimeMs() == BASE_NOW_MS + 2L * extendMs, "extend #1 reaches 60d");

      var ok2 = SoloGuildProgress.extendSkillExpiration(conn, 102L, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS);
      check(ok2.result() == 0, "extend #2 succeeds to 90d cap");
      check(queryLong(conn, "SELECT gold FROM game_character WHERE id=102") == 5000L,
          "extend #2 atomically debits 10000 gold");

      // Already at cap -> result=3 without debiting gold
      exec(conn, "UPDATE game_character SET gold=50000 WHERE id=102");
      var capped = SoloGuildProgress.extendSkillExpiration(conn, 102L, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS);
      check(capped.result() == 3, "capped extend returns result=3 before charging gold");
      check(queryLong(conn, "SELECT gold FROM game_character WHERE id=102") == 50000L,
          "capped extend must not debit gold");
    }

    // Minimal DB without game_character.gold column still works even if rule is configured
    Path minimalPath = dir.resolve("extend-minimal-no-gold.db");
    try (Database db = new Database(minimalPath.toString());
        Connection conn = db.open()) {
      seedDb(conn, false);
      exec(conn, "INSERT INTO guild_rule VALUES('GuildSkillExtendGoldCost','10000','test')");
      check(SoloGuildProgress.learnSkill(conn, 101L, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS).result() == 0,
          "minimal DB learn succeeds");
      var ext = SoloGuildProgress.extendSkillExpiration(conn, 102L, "AlphaGuild", "GUILD_ATK_01", BASE_NOW_MS);
      check(ext.result() == 0, "minimal DB without gold column skips optional gold debit");
    }
  }

  private static void seedDb(Connection conn, boolean withGoldColumn) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE guild_rule(key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT NOT NULL)");
      if (withGoldColumn) {
        st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT NOT NULL, "
            + "level INTEGER NOT NULL, gold INTEGER NOT NULL DEFAULT 0)");
        st.execute("INSERT INTO game_character VALUES(101,'MasterChar',70,100000),(102,'ManagerChar',70,100000),"
            + "(103,'NormalChar',70,100000)");
      } else {
        st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT NOT NULL, level INTEGER NOT NULL)");
        st.execute("INSERT INTO game_character VALUES(101,'MasterChar',70),(102,'ManagerChar',70),"
            + "(103,'NormalChar',70)");
      }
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
      st.execute("INSERT INTO guild_member(character_id,guild_id,grade) "
          + "VALUES(101,10,'MASTER'),(102,10,'MANAGER'),(103,10,'NORMAL')");
      st.execute("CREATE TABLE p3_guild_rule(id INTEGER PRIMARY KEY CHECK(id=1), fatigue INTEGER NOT NULL, "
          + "sp INTEGER NOT NULL, skill TEXT NOT NULL)");
      st.execute("INSERT INTO p3_guild_rule VALUES(1,2,2,'GUILD_ATK_01')");
      st.execute("CREATE TABLE Skill(src_file TEXT, Id TEXT, SkillDetailInfo_MaxLevel INTEGER, "
          + "SkillDetailInfo_SpToLearn INTEGER, SkillDetailInfo_MinLevelToLearn INTEGER, "
          + "SkillDetailInfo_LearnInterval INTEGER)");
      st.execute("INSERT INTO Skill VALUES('Skill/Guild.xml','GUILD_ATK_01',2,1,2,1),"
          + "('Skill/Guild.xml','GUILD_DEF_01',3,1,2,1)");
      GuildDao.ensureLifecycleSchema(conn);
    }
  }

  private static void exec(Connection conn, String sql) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static int queryInt(Connection conn, String sql) throws Exception {
    return (int) queryLong(conn, sql);
  }

  private static long queryLong(Connection conn, String sql) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      check(rs.next(), "expected query row: " + sql);
      return rs.getLong(1);
    }
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("GuildSkillLifecycleAdversarialRegression failed: " + msg);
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
