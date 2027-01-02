// 【模块职责】复现 L087 NEW_6_NOVICE_BONUSES 基线漏洞，并验证 L087_GuildSkillBonusGateGuard 正式公会校验与严格过期口径防线。
// 【上游入口与下游输出】独立 main 入口，使用隔离临时 SQLite 库驱动 SoloGuildProgress 与 L087_GuildSkillBonusGateGuard，输出可机器解析的 PASS 断言。
// 【线程模型与不变量】单线程确定性时钟运行，绝不触碰真实存档或存量业务代码；覆盖新手公会、expiration_time_ms=0、正式公会有效期内、已解散孤儿公会与缺表降级。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L087_GuildSkillBonusGateGuard 或次日接线 SoloGuildProgress.bonuses 后必须复跑本测试。
package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Comparator;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.redteam.guards.L087_GuildSkillBonusGateGuard;

public final class L087_GuildSkillBonusGateTest {
  private static final long NOW_MS = 1_700_000_000_000L;
  private static final long VALID_EXP_MS = NOW_MS + 3_600_000L;
  private static final long LATER_EXP_MS = NOW_MS + 7_200_000L;

  private static final long FORMAL_GUILD_ID = 10L;
  private static final long NOVICE_GUILD_ID = 20L;
  private static final long ZERO_EXP_GUILD_ID = 30L;
  private static final long ORPHAN_GUILD_ID = 40L;

  private static final long FORMAL_CHAR_ID = 101L;
  private static final long NOVICE_CHAR_ID = 102L;
  private static final long ZERO_EXP_CHAR_ID = 103L;
  private static final long ORPHAN_CHAR_ID = 104L;

  private L087_GuildSkillBonusGateTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l087-guild-skill-bonus-gate-");
    try {
      verifyBaselineAndGuardSuite(dir);
      verifyMissingTablesAndInvalidInputs(dir);
      System.out.println(
          "PASS: L087_GuildSkillBonusGateTest (novice, zero-exp, formal-valid, orphan, fail-closed)");
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyBaselineAndGuardSuite(Path dir) throws Exception {
    Path dbPath = dir.resolve("l087-skill-bonus-gate.db");
    try (Database db = new Database(dbPath.toString())) {
      seedFixture(db);
      verifyBaselineNew6Split(db);
      verifyNoviceGuildBlocked(db);
      verifyZeroExpirationAndInactiveBlocked(db);
      verifyFormalGuildValidBonusesAndBoundary(db);
      verifyDissolvedOrphanGuildBlocked(db);
    }
  }

  private static void verifyBaselineNew6Split(Database db) {
    Map<String, Double> noviceBaseline = SoloGuildProgress.bonuses(db, NOVICE_CHAR_ID, NOW_MS);
    SoloGuildProgress.SkillSnapshot noviceSnapshot =
        SoloGuildProgress.skillSnapshot(db, NOVICE_GUILD_ID, NOW_MS);
    requireDouble(noviceBaseline, "ATTACK_POWER", 250.0,
        "baseline NEW_6_NOVICE_BONUSES must reproduce novice guild bonus leak");
    require(noviceSnapshot.buffs().isEmpty(),
        "baseline novice guild expiration_time_ms=0 must have empty snapshot buffs");

    Map<String, Double> zeroExpBaseline = SoloGuildProgress.bonuses(db, ZERO_EXP_CHAR_ID, NOW_MS);
    SoloGuildProgress.SkillSnapshot zeroExpSnapshot =
        SoloGuildProgress.skillSnapshot(db, ZERO_EXP_GUILD_ID, NOW_MS);
    requireDouble(zeroExpBaseline, "ATTACK_POWER", 250.0,
        "baseline must reproduce expiration_time_ms=0 permanent bonus leak");
    require(zeroExpSnapshot.buffs().isEmpty(),
        "baseline buildSkillSnapshot must keep buffs empty for expiration_time_ms=0");

    System.out.println("[BASELINE NEW_6_NOVICE_BONUSES] noviceGuildBonuses="
        + noviceBaseline + " snapshotBuffs=" + noviceSnapshot.buffs()
        + " zeroExpBonuses=" + zeroExpBaseline);
  }

  private static void verifyNoviceGuildBlocked(Database db) {
    Map<String, Double> noviceZeroExp =
        L087_GuildSkillBonusGateGuard.computeBonuses(db, NOVICE_CHAR_ID, NOW_MS);
    require(noviceZeroExp.isEmpty(),
        "guard must return empty bonuses for novice guild (expiration_time_ms=0)");

    exec(db, "UPDATE guild_skill_state SET expiration_time_ms=" + VALID_EXP_MS
        + " WHERE guild_id=" + NOVICE_GUILD_ID);
    Map<String, Double> noviceFutureExp =
        L087_GuildSkillBonusGateGuard.computeBonuses(db, NOVICE_CHAR_ID, NOW_MS);
    require(noviceFutureExp.isEmpty(),
        "guard must return empty bonuses for novice guild even with unexpired skill");

    System.out.println("[GUARD CASE 1: NOVICE] noviceZeroExp=" + noviceZeroExp
        + " noviceFutureExp=" + noviceFutureExp);
  }

  private static void verifyZeroExpirationAndInactiveBlocked(Database db) {
    Map<String, Double> zeroExp =
        L087_GuildSkillBonusGateGuard.computeBonuses(db, ZERO_EXP_CHAR_ID, NOW_MS);
    require(zeroExp.isEmpty(),
        "guard must return empty bonuses when expiration_time_ms=0");

    Map<String, Double> negativeClock =
        L087_GuildSkillBonusGateGuard.computeBonuses(db, ZERO_EXP_CHAR_ID, -1L);
    require(negativeClock.isEmpty(),
        "guard must reject expiration_time_ms=0 even with negative nowMs");

    exec(db, "INSERT INTO guild_skill_state(guild_id,skill_id,level,sp_cost,"
        + "expiration_time_ms,buff_active,updated_at) VALUES"
        + "(" + ZERO_EXP_GUILD_ID + ",'GUILD_DEF_01',1,1," + NOW_MS + ",1," + NOW_MS + "),"
        + "(" + ZERO_EXP_GUILD_ID + ",'GUILD_HP_01',1,1," + VALID_EXP_MS + ",0," + NOW_MS + "),"
        + "(" + ZERO_EXP_GUILD_ID + ",'GUILD_MP_01',0,0," + VALID_EXP_MS + ",1," + NOW_MS + ")");

    Map<String, Double> inactiveMix =
        L087_GuildSkillBonusGateGuard.computeBonuses(db, ZERO_EXP_CHAR_ID, NOW_MS);
    require(inactiveMix.isEmpty(),
        "guard must ignore expiration_time_ms==nowMs, buff_active=0, and level=0");

    System.out.println("[GUARD CASE 2: ZERO_EXP_AND_INACTIVE] zeroExp=" + zeroExp
        + " inactiveMix=" + inactiveMix);
  }

  private static void verifyFormalGuildValidBonusesAndBoundary(Database db) {
    Map<String, Double> active =
        L087_GuildSkillBonusGateGuard.computeBonuses(db, FORMAL_CHAR_ID, NOW_MS);
    require(active.size() == 2,
        "formal guild must return exactly 2 ADD stats (ignoring MUL and zero-exp), got " + active);
    requireDouble(active, "ATTACK_POWER", 250.0, "formal guild lv2 ATTACK_POWER=250.0");
    requireDouble(active, "DEFENCE", 80.0, "formal guild lv1 DEFENCE=80.0");
    require(!active.containsKey("IGNORED_MUL"), "non-ADD stat must be ignored");

    SoloGuildProgress.SkillSnapshot snapshot =
        SoloGuildProgress.skillSnapshot(db, FORMAL_GUILD_ID, NOW_MS);
    require(snapshot.buffs().size() == 2,
        "formal guild snapshot buffs must align with 2 active skills");

    Map<String, Double> atFirstExpiry =
        L087_GuildSkillBonusGateGuard.computeBonuses(db, FORMAL_CHAR_ID, VALID_EXP_MS);
    require(atFirstExpiry.size() == 1 && !atFirstExpiry.containsKey("ATTACK_POWER"),
        "expired GUILD_ATK_01 must drop at exact expiration_time_ms==nowMs, got " + atFirstExpiry);
    requireDouble(atFirstExpiry, "DEFENCE", 80.0, "unexpired GUILD_DEF_01 must remain active");

    Map<String, Double> afterAllExpired =
        L087_GuildSkillBonusGateGuard.computeBonuses(db, FORMAL_CHAR_ID, LATER_EXP_MS);
    require(afterAllExpired.isEmpty(),
        "all expired skills must yield empty bonuses, got " + afterAllExpired);

    System.out.println("[GUARD CASE 3: FORMAL_VALID] active=" + active
        + " atFirstExpiry=" + atFirstExpiry + " afterAllExpired=" + afterAllExpired);
  }

  private static void verifyDissolvedOrphanGuildBlocked(Database db) {
    Map<String, Double> beforeDisband =
        L087_GuildSkillBonusGateGuard.computeBonuses(db, ORPHAN_CHAR_ID, NOW_MS);
    requireDouble(beforeDisband, "ATTACK_POWER", 250.0,
        "formal guild before disband must receive ATTACK_POWER=250.0");

    exec(db, "DELETE FROM game_guild WHERE id=" + ORPHAN_GUILD_ID);
    Map<String, Double> afterDisband =
        L087_GuildSkillBonusGateGuard.computeBonuses(db, ORPHAN_CHAR_ID, NOW_MS);
    require(afterDisband.isEmpty(),
        "dissolved guild orphan member must receive empty bonuses, got " + afterDisband);

    System.out.println("[GUARD CASE 4: ORPHAN_DISSOLVED] before=" + beforeDisband
        + " after=" + afterDisband);
  }

  private static void verifyMissingTablesAndInvalidInputs(Path dir) throws Exception {
    Path emptyPath = dir.resolve("l087-empty.db");
    try (Database emptyDb = new Database(emptyPath.toString())) {
      require(L087_GuildSkillBonusGateGuard.computeBonuses((Database) null, FORMAL_CHAR_ID, NOW_MS)
          .isEmpty(), "null database must return empty");
      require(L087_GuildSkillBonusGateGuard.computeBonuses(emptyDb, 0L, NOW_MS).isEmpty(),
          "non-positive characterId must return empty");
      require(L087_GuildSkillBonusGateGuard.computeBonuses(emptyDb, FORMAL_CHAR_ID, NOW_MS)
          .isEmpty(), "missing tables must fail-closed to empty");
      try (Connection conn = emptyDb.open()) {
        require(!GuildDao.hasTable(conn, "guild_skill_state"),
            "read-only gate must not create guild_skill_state");
      }
    }
  }

  private static void seedFixture(Database db) throws Exception {
    exec(db, "CREATE TABLE game_guild(id INTEGER PRIMARY KEY, guild_id TEXT NOT NULL UNIQUE,"
        + " master_character_id INTEGER NOT NULL DEFAULT 0, level INTEGER NOT NULL DEFAULT 1,"
        + " novice INTEGER NOT NULL DEFAULT 0)");
    exec(db, "INSERT INTO game_guild VALUES"
        + "(" + FORMAL_GUILD_ID + ",'FormalGuild'," + FORMAL_CHAR_ID + ",5,0),"
        + "(" + NOVICE_GUILD_ID + ",'NoviceGuild',0,1,1),"
        + "(" + ZERO_EXP_GUILD_ID + ",'ZeroExpGuild'," + ZERO_EXP_CHAR_ID + ",5,0),"
        + "(" + ORPHAN_GUILD_ID + ",'OrphanGuild'," + ORPHAN_CHAR_ID + ",5,0)");

    exec(db, "CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY,"
        + " guild_id INTEGER NOT NULL, grade TEXT NOT NULL)");
    exec(db, "INSERT INTO guild_member VALUES"
        + "(" + FORMAL_CHAR_ID + "," + FORMAL_GUILD_ID + ",'MASTER'),"
        + "(" + NOVICE_CHAR_ID + "," + NOVICE_GUILD_ID + ",'NORMAL'),"
        + "(" + ZERO_EXP_CHAR_ID + "," + ZERO_EXP_GUILD_ID + ",'MASTER'),"
        + "(" + ORPHAN_CHAR_ID + "," + ORPHAN_GUILD_ID + ",'MASTER')");

    try (Connection conn = db.open()) {
      GuildDao.ensureLifecycleSchema(conn);
    }
    exec(db, "INSERT INTO guild_skill_state(guild_id,skill_id,level,sp_cost,"
        + "expiration_time_ms,buff_active,updated_at) VALUES"
        + "(" + FORMAL_GUILD_ID + ",'GUILD_ATK_01',2,2," + VALID_EXP_MS + ",1," + NOW_MS + "),"
        + "(" + FORMAL_GUILD_ID + ",'GUILD_DEF_01',1,1," + LATER_EXP_MS + ",1," + NOW_MS + "),"
        + "(" + FORMAL_GUILD_ID + ",'GUILD_HP_01',1,1,0,1," + NOW_MS + "),"
        + "(" + NOVICE_GUILD_ID + ",'GUILD_ATK_01',2,2,0,1," + NOW_MS + "),"
        + "(" + ZERO_EXP_GUILD_ID + ",'GUILD_ATK_01',2,2,0,1," + NOW_MS + "),"
        + "(" + ORPHAN_GUILD_ID + ",'GUILD_ATK_01',2,2," + VALID_EXP_MS + ",1," + NOW_MS + ")");

    exec(db, "CREATE TABLE Skill(row_id INTEGER PRIMARY KEY, src_file TEXT, Id TEXT)");
    exec(db, "INSERT INTO Skill VALUES"
        + "(1,'Skill/Guild.xml','GUILD_ATK_01'),"
        + "(2,'Skill/Guild.xml','GUILD_DEF_01'),"
        + "(3,'Skill/Guild.xml','GUILD_HP_01'),"
        + "(4,'Skill/Guild.xml','GUILD_MP_01')");

    exec(db, "CREATE TABLE IncreaseStatusInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
        + " _parent_row_id TEXT, SkillLevelRange TEXT)");
    exec(db, "INSERT INTO IncreaseStatusInfo VALUES"
        + "(10,'Skill','1','(1,1)'),(11,'Skill','1','(2,2)'),"
        + "(20,'Skill','2','(1,3)'),(30,'Skill','3','(1,3)'),(40,'Skill','4','(1,3)')");

    exec(db, "CREATE TABLE IncreaseStatus(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
        + " _parent_row_id TEXT, Id TEXT, IncreaseType TEXT, Value REAL)");
    exec(db, "INSERT INTO IncreaseStatus VALUES"
        + "(100,'IncreaseStatusInfo','10','ATTACK_POWER','ADD',100.0),"
        + "(101,'IncreaseStatusInfo','11','ATTACK_POWER','ADD',250.0),"
        + "(102,'IncreaseStatusInfo','11','IGNORED_MUL','MUL',0.15),"
        + "(200,'IncreaseStatusInfo','20','DEFENCE','ADD',80.0),"
        + "(300,'IncreaseStatusInfo','30','MAX_HP','ADD',500.0),"
        + "(400,'IncreaseStatusInfo','40','MAX_MP','ADD',300.0)");
  }

  private static void exec(Database db, String sql) {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    } catch (Exception ex) {
      throw new IllegalStateException("SQL failed: " + sql, ex);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("ASSERTION FAILED: " + message);
    }
  }

  private static void requireDouble(
      Map<String, Double> map, String key, double expected, String message) {
    Double actual = map.get(key);
    if (actual == null || Math.abs(actual - expected) > 1e-9) {
      throw new AssertionError(
          "ASSERTION FAILED: " + message + " expected=" + expected + " actual=" + actual);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
