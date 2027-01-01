// 【模块职责】以可控时钟端到端验证 L005 公会技能属性聚合与到期自动回退/幂等清理全链路。
// 【上游入口与下游输出】直接调用 SoloGuildProgress、L005GuildSkillBonusEngine 与 L005GuildSkillExpirySweeper，使用临时 SQLite 库。
// 【线程模型与不变量】单线程确定性时钟；验证学习→增益→到期前→到期回退→普通成员安全 0x5CBC→续期恢复→洗点清零。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动 L005 引擎或清理器后运行本测试并确保无临时文件残留。
package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.expansion.l005.L005GuildSkillBonusEngine;
import org.jfzr.expansion.l005.L005GuildSkillExpirySweeper;
import org.jfzr.feature.SoloGuildProgress;

public final class L005GuildSkillBonusAndExpiryTest {
  private static final long BASE_NOW_MS = 1_700_000_000_000L;

  private L005GuildSkillBonusAndExpiryTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l005-guild-skill-");
    try {
      verifyFullBonusAndExpiryLifecycle(dir);
      verifyPermanentSkillAndMissingTableSafety(dir);
    } finally {
      deleteTree(dir);
    }
    System.out.println(
        "PASS L005GuildSkillBonusAndExpiryTest: learn, bonus, auto-fallback, member 0x5CBC, renew, reset");
  }

  private static void verifyFullBonusAndExpiryLifecycle(Path dir) throws Exception {
    Path dbPath = dir.resolve("l005-lifecycle.db");
    try (Database db = new Database(dbPath.toString())) {
      seedGuildDatabase(db);
      long t0 = BASE_NOW_MS;

      // 1. 学习前：无技能属性加成，新手公会与无公会角色均返回空映射
      check(L005GuildSkillBonusEngine.computeActiveBonuses(db, 101L, t0).isEmpty(), "empty before learn");
      check(L005GuildSkillBonusEngine.computeActiveBonuses(db, 103L, t0).isEmpty(), "normal empty before learn");
      check(L005GuildSkillBonusEngine.computeActiveBonuses(db, 104L, t0).isEmpty(), "novice empty");
      check(L005GuildSkillBonusEngine.computeActiveBonuses(db, 999L, t0).isEmpty(), "non-member empty");

      // 2. 学习 GUILD_ATK_01 Lv1 -> Lv2，并学习第二个技能 GUILD_DEF_01 Lv1
      long atkExpMs;
      long defExpMs;
      try (Connection conn = db.open()) {
        GuildDao.ensureLifecycleSchema(conn);
        var r1 = SoloGuildProgress.learnSkill(conn, 101L, "AlphaGuild", "GUILD_ATK_01", t0);
        check(r1.result() == 0, "learn GUILD_ATK_01 lv1 succeeds");
        atkExpMs = r1.expirationTimeMs();
        check(atkExpMs == t0 + GuildDao.DEFAULT_SKILL_DURATION_MS, "atk expiration set from t0");

        Map<String, Double> lv1Bonuses = L005GuildSkillBonusEngine.computeActiveBonuses(db, 103L, t0);
        checkDouble(lv1Bonuses, "AttackPower", 100.0, "lv1 AttackPower=100");
        check(!lv1Bonuses.containsKey("IgnoredPercentStat"), "non-ADD stat must be ignored");

        var r2 = SoloGuildProgress.learnSkill(conn, 102L, "AlphaGuild", "GUILD_ATK_01", t0 + 1_000L);
        check(r2.result() == 0, "learn GUILD_ATK_01 lv2 succeeds");
        check(r2.expirationTimeMs() == atkExpMs, "lv2 preserves existing unexpired expiration");

        long tDefLearn = t0 + 3_600_000L;
        var r3 = SoloGuildProgress.learnSkill(conn, 101L, "AlphaGuild", "GUILD_DEF_01", tDefLearn);
        check(r3.result() == 0, "learn GUILD_DEF_01 lv1 succeeds");
        defExpMs = r3.expirationTimeMs();
        check(defExpMs > atkExpMs, "def expires later than atk");
      }

      // 3. 到期前 1ms 仍完全有效，且普通成员触发 0x5CBC 对未到期技能零影响
      long tBeforeAtkExp = atkExpMs - 1L;
      Map<String, Double> preExpBonuses =
          L005GuildSkillBonusEngine.computeActiveBonuses(db, 103L, tBeforeAtkExp);
      checkDouble(preExpBonuses, "AttackPower", 250.0, "lv2 AttackPower=250 before expiry");
      checkDouble(preExpBonuses, "Defence", 80.0, "lv1 Defence=80 before expiry");

      try (Connection conn = db.open()) {
        int prematureSwept = L005GuildSkillExpirySweeper.sweepExpiredSkills(conn, 10L, tBeforeAtkExp);
        check(prematureSwept == 0, "sweeper must not expire unexpired skills");

        var memberPre = L005GuildSkillExpirySweeper.expireGuildSkillsForMember(
            conn, 103L, "AlphaGuild", "GUILD_ATK_01", tBeforeAtkExp);
        check(memberPre.result() == 0, "normal member 0x5CBC returns 0");
        check(queryInt(conn, "SELECT buff_active FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'") == 1,
            "unexpired atk stays buff_active=1 after normal member 0x5CBC");

        // 跨公会成员与新手公会成员拒绝触发
        var crossGuild = L005GuildSkillExpirySweeper.expireGuildSkillsForMember(
            conn, 105L, "AlphaGuild", "GUILD_ATK_01", atkExpMs);
        check(crossGuild.result() != 0, "other guild member cannot sweep AlphaGuild");
        var noviceAttempt = L005GuildSkillExpirySweeper.expireGuildSkillsForMember(
            conn, 104L, "NoviceGuild", "GUILD_ATK_01", atkExpMs);
        check(noviceAttempt.result() != 0, "novice guild member rejected");
      }

      // 4. 到达 GUILD_ATK_01 到期时刻：无需官员上线、未落库前即自动回退 AttackPower 至 0，未到期的 Defence 仍生效
      long tAtAtkExp = atkExpMs;
      Map<String, Double> autoFallbackBonuses =
          L005GuildSkillBonusEngine.computeActiveBonuses(db, 103L, tAtAtkExp);
      check(!autoFallbackBonuses.containsKey("AttackPower"), "expired atk auto-falls back to 0");
      checkDouble(autoFallbackBonuses, "Defence", 80.0, "unexpired def remains active");

      // 5. 普通成员安全触发 0x5CBC：仅将已到期 GUILD_ATK_01 置 buff_active=0，不影响未到期 GUILD_DEF_01，且重复触发幂等
      try (Connection conn = db.open()) {
        var memberPost = L005GuildSkillExpirySweeper.expireGuildSkillsForMember(
            conn, 103L, "AlphaGuild", "", tAtAtkExp);
        check(memberPost.result() == 0, "normal member 0x5CBC sweeps expired skill");
        check(memberPost.expirationTimeMs() == defExpMs, "remaining max expiration matches def");
        check(queryInt(conn, "SELECT buff_active FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_ATK_01'") == 0,
            "expired atk swept to buff_active=0");
        check(queryInt(conn, "SELECT buff_active FROM guild_skill_state WHERE guild_id=10 AND skill_id='GUILD_DEF_01'") == 1,
            "unexpired def untouched by sweep");

        int repeatSwept = L005GuildSkillExpirySweeper.sweepExpiredSkills(conn, 10L, tAtAtkExp);
        check(repeatSwept == 0, "repeat sweep is idempotent (0 rows)");
      }

      // 6. 到达 GUILD_DEF_01 到期时刻：全部限时技能均自动回退为空，并可由定时任务全局清理
      long tAfterAllExp = defExpMs + 5_000L;
      check(L005GuildSkillBonusEngine.computeActiveBonuses(db, 103L, tAfterAllExp).isEmpty(),
          "all expired skills auto-fallback to empty");
      try (Connection conn = db.open()) {
        int allSwept = L005GuildSkillExpirySweeper.sweepAllExpiredSkills(conn, tAfterAllExp);
        check(allSwept == 1, "global sweep marks remaining expired def skill");
        check(L005GuildSkillExpirySweeper.sweepAllExpiredSkills(conn, tAfterAllExp) == 0,
            "second global sweep is idempotent");
      }

      // 7. 官员续期 0x3D31：GUILD_ATK_01 恢复 buff_active=1，属性加成即时恢复
      long tRenew = tAfterAllExp + 10_000L;
      try (Connection conn = db.open()) {
        var renew = SoloGuildProgress.extendSkillExpiration(
            conn, 101L, "AlphaGuild", "GUILD_ATK_01", tRenew);
        check(renew.result() == 0, "0x3D31 renew succeeds");
        check(renew.expirationTimeMs() == tRenew + GuildDao.DEFAULT_SKILL_DURATION_MS,
            "renewed expiration starts from tRenew");
      }
      Map<String, Double> renewedBonuses =
          L005GuildSkillBonusEngine.computeActiveBonuses(db, 103L, tRenew);
      checkDouble(renewedBonuses, "AttackPower", 250.0, "renew restores lv2 AttackPower=250");
      check(!renewedBonuses.containsKey("Defence"), "unrenewed def stays inactive");

      // 8. 官员洗点 0x78E9：清空技能状态后所有加成即时清零
      long tReset = tRenew + 10_000L;
      try (Connection conn = db.open()) {
        var reset = SoloGuildProgress.resetGuildSkills(conn, 101L, "AlphaGuild", tReset);
        check(reset.result() == 0, "0x78E9 reset succeeds");
      }
      check(L005GuildSkillBonusEngine.computeActiveBonuses(db, 101L, tReset).isEmpty(),
          "master bonuses cleared after reset");
      check(L005GuildSkillBonusEngine.computeActiveBonuses(db, 103L, tReset).isEmpty(),
          "member bonuses cleared after reset");
    }
  }

  private static void verifyPermanentSkillAndMissingTableSafety(Path dir) throws Exception {
    Path dbPath = dir.resolve("l005-permanent-and-readonly.db");
    try (Database db = new Database(dbPath.toString())) {
      seedGuildDatabase(db);
      // 未建 guild_skill_state 表时只读调用不抛异常且不建表
      check(L005GuildSkillBonusEngine.computeActiveBonuses(db, 101L, BASE_NOW_MS).isEmpty(),
          "missing guild_skill_state returns empty");
      try (Connection conn = db.open()) {
        check(L005GuildSkillExpirySweeper.sweepExpiredSkills(conn, 10L, BASE_NOW_MS) == 0,
            "missing table sweep returns 0");
        check(!GuildDao.hasTable(conn, "guild_skill_state"),
            "read-only check must not create guild_skill_state");

        // expiration_time_ms == 0 与 SoloGuildProgress.skillSnapshot 保持一致：视为未生效，不产生活跃 Buff 与属性加成
        GuildDao.ensureLifecycleSchema(conn);
        try (Statement st = conn.createStatement()) {
          st.execute("INSERT INTO guild_skill_state(guild_id,skill_id,level,sp_cost,"
              + "expiration_time_ms,buff_active,updated_at) "
              + "VALUES(10,'GUILD_ATK_01',1,1,0,1," + BASE_NOW_MS + ")");
        }
        long farFuture = BASE_NOW_MS + 365L * 86_400_000L;
        check(L005GuildSkillExpirySweeper.sweepExpiredSkills(conn, 10L, farFuture) == 0,
            "expiration_time_ms=0 row is untouched by timed sweeper");
        var snapshot = SoloGuildProgress.skillSnapshot(db, 10L, BASE_NOW_MS);
        check(snapshot.buffs().isEmpty(), "stock skillSnapshot treats expiration_time_ms=0 as inactive");
        Map<String, Double> zeroExpBonuses =
            L005GuildSkillBonusEngine.computeActiveBonuses(db, 103L, BASE_NOW_MS);
        check(zeroExpBonuses.isEmpty(),
            "expiration_time_ms=0 must match SoloGuildProgress.skillSnapshot and yield empty bonuses");

        // 软删角色被 0x5CBC 与属性计算同时拦截
        try (Statement st = conn.createStatement()) {
          st.execute("ALTER TABLE game_character ADD COLUMN delete_at TEXT");
          st.execute("INSERT INTO game_character(id,name,level,delete_at) "
              + "VALUES(106,'DeletedMember',70,'2026-12-01T00:00:00Z')");
          st.execute("INSERT INTO guild_member VALUES(106,10,'NORMAL')");
          st.execute("UPDATE guild_skill_state SET expiration_time_ms=" + (BASE_NOW_MS + 60_000L)
              + " WHERE guild_id=10 AND skill_id='GUILD_ATK_01'");
        }
        check(L005GuildSkillBonusEngine.computeActiveBonuses(db, 106L, BASE_NOW_MS).isEmpty(),
            "soft-deleted character must receive empty bonuses");
        var deletedSweep = L005GuildSkillExpirySweeper.expireGuildSkillsForMember(
            conn, 106L, "AlphaGuild", "", BASE_NOW_MS + 120_000L);
        check(deletedSweep.result() != 0, "soft-deleted character must be rejected by 0x5CBC");

        // 非法 3 段 SkillLevelRange 被严格拒绝 (bounds.length == 2)
        try (Statement st = conn.createStatement()) {
          st.execute("INSERT INTO IncreaseStatusInfo VALUES(99,'Skill','1','(1,2,3)')");
          st.execute("INSERT INTO IncreaseStatus VALUES(999,'IncreaseStatusInfo','99','BadRangeStat','ADD',500.0)");
        }
        Map<String, Double> afterBadRange =
            L005GuildSkillBonusEngine.computeActiveBonuses(db, 103L, BASE_NOW_MS);
        check(!afterBadRange.containsKey("BadRangeStat"),
            "3-part SkillLevelRange '(1,2,3)' must be rejected");
        checkDouble(afterBadRange, "AttackPower", 100.0, "valid 2-part range still applies");

        // 缺少 game_guild 表时 fail-closed 返回空，绝不绕过 novice=0 校验
        try (Statement st = conn.createStatement()) {
          st.execute("DROP TABLE game_guild");
        }
        check(L005GuildSkillBonusEngine.computeActiveBonuses(db, 103L, BASE_NOW_MS).isEmpty(),
            "missing game_guild table must fail-closed to empty bonuses");
      }
    }
  }

  private static void seedGuildDatabase(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT NOT NULL, level INTEGER NOT NULL)");
      st.execute("INSERT INTO game_character VALUES(101,'MasterChar',70),(102,'ManagerChar',70),"
          + "(103,'NormalChar',70),(104,'NoviceChar',10),(105,'BetaMaster',70)");
      st.execute("CREATE TABLE game_guild(id INTEGER PRIMARY KEY, guild_id TEXT NOT NULL UNIQUE, "
          + "master_character_id INTEGER, level INTEGER NOT NULL DEFAULT 1, novice INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO game_guild VALUES(10,'AlphaGuild',101,5,0),(20,'NoviceGuild',0,1,1),"
          + "(30,'BetaGuild',105,5,0)");
      st.execute("CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL, "
          + "grade TEXT NOT NULL)");
      st.execute("INSERT INTO guild_member VALUES(101,10,'MASTER'),(102,10,'MANAGER'),"
          + "(103,10,'NORMAL'),(104,20,'NORMAL'),(105,30,'MASTER')");
      st.execute("CREATE TABLE p3_guild_rule(id INTEGER PRIMARY KEY CHECK(id=1), fatigue INTEGER NOT NULL, "
          + "sp INTEGER NOT NULL, skill TEXT NOT NULL)");
      st.execute("INSERT INTO p3_guild_rule VALUES(1,2,1,'GUILD_ATK_01')");
      st.execute("CREATE TABLE Skill(row_id INTEGER PRIMARY KEY, src_file TEXT, Id TEXT, "
          + "SkillDetailInfo_MaxLevel INTEGER, SkillDetailInfo_SpToLearn INTEGER, "
          + "SkillDetailInfo_MinLevelToLearn INTEGER, SkillDetailInfo_LearnInterval INTEGER)");
      st.execute("INSERT INTO Skill VALUES(1,'Skill/Guild.xml','GUILD_ATK_01',2,1,2,1),"
          + "(2,'Skill/Guild.xml','GUILD_DEF_01',3,1,2,1)");
      st.execute("CREATE TABLE IncreaseStatusInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, "
          + "_parent_row_id TEXT, SkillLevelRange TEXT)");
      st.execute("INSERT INTO IncreaseStatusInfo VALUES"
          + "(10,'Skill','1','(1,1)'),(11,'Skill','1','(2,2)'),(20,'Skill','2','(1,3)')");
      st.execute("CREATE TABLE IncreaseStatus(row_id INTEGER PRIMARY KEY, _parent_table TEXT, "
          + "_parent_row_id TEXT, Id TEXT, IncreaseType TEXT, Value REAL)");
      st.execute("INSERT INTO IncreaseStatus VALUES"
          + "(100,'IncreaseStatusInfo','10','AttackPower','ADD',100.0),"
          + "(101,'IncreaseStatusInfo','10','IgnoredPercentStat','MUL',0.15),"
          + "(102,'IncreaseStatusInfo','11','AttackPower','ADD',250.0),"
          + "(200,'IncreaseStatusInfo','20','Defence','ADD',80.0)");
    }
  }

  private static int queryInt(Connection conn, String sql) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getInt(1) : -1;
    }
  }

  private static void checkDouble(Map<String, Double> map, String key, double expected, String msg) {
    Double actual = map.get(key);
    check(actual != null && Math.abs(actual - expected) < 1e-6,
        msg + " (expected=" + expected + ", actual=" + actual + ")");
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("L005GuildSkillBonusAndExpiryTest failed: " + msg);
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
