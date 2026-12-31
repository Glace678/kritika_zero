/* 【模块职责】回归验证 ClassSkillSlots、SkillLearningDao、VipEffectsDao 与 CharacterProgressDao 的直接调用不变量守卫。
 * 【上游入口与下游输出】在独立临时 SQLite 库中直接调用 4 个 DAO，验证非法输入、部分迁移库与首次写入一致性。
 * 【线程模型与不变量】单线程隔离临时库运行并在退出时清理；不读取或修改真实存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建后执行 L130DaoInvariantsTest 及既有技能/转职 DAO 回归。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AwakeningProgressionDao;
import org.jfzr.data.dao.CharacterProgressDao;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.ClassSkillDao;
import org.jfzr.data.dao.SkillInstanceDao;
import org.jfzr.data.dao.SkillLearningDao;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.feature.SpecialAttackStateService;
import org.jfzr.protocol.SkillActionCodec;

public final class L130DaoInvariantsTest {
  private L130DaoInvariantsTest() {}

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l130-dao-invariants-");
    Path dbPath = dir.resolve("invariants.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      verifyClassSkillSlotsGuard(db);
      verifySkillLearningDuplicateTargetGuard(db);
      verifyVipEffectsMissingTableGuard(db);
      verifyCharacterProgressUpsertTimestamp(db);
    } finally {
      for (String suffix : List.of("", "-wal", "-shm", "-journal")) {
        Files.deleteIfExists(dir.resolve("invariants.sqlite" + suffix));
      }
      Files.deleteIfExists(dir);
    }
    System.out.println(
        "PASS L130DaoInvariantsTest: ClassSkillSlots, SkillLearningDao, VipEffectsDao,"
            + " and CharacterProgressDao direct-call invariants verified");
  }

  private static void verifyClassSkillSlotsGuard(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement sql = conn.createStatement()) {
      sql.execute(
          "CREATE TABLE character_skill(character_id INTEGER, skill_id TEXT, level INTEGER,"
              + " source TEXT, slot_order INTEGER, created_at TEXT, updated_at TEXT,"
              + " PRIMARY KEY(character_id, skill_id))");
      sql.execute(
          "INSERT INTO character_skill(character_id, skill_id, level, source, slot_order) VALUES"
              + " (101, 'SkillA', 1, 'init', 1),"
              + " (101, 'SkillB', 1, 'init', 2),"
              + " (101, 'SkillZero', 0, 'init', NULL)");
    }

    ClassSkillDao dao = new ClassSkillDao(db);
    dao.setSlotOrder(101L, "MissingSkill", 1);
    require(
        Map.of(1, "SkillA", 2, "SkillB").equals(dao.slotOrderMap(101L)),
        "nonexistent skill must not evict existing slot occupant");

    dao.setSlotOrder(101L, "SkillZero", 1);
    require(
        Map.of(1, "SkillA", 2, "SkillB").equals(dao.slotOrderMap(101L)),
        "level=0 skill must not evict existing slot occupant");

    dao.setSlotOrder(101L, "MissingSkill", 0);
    dao.setSlotOrder(101L, "SkillZero", 0);
    require(
        Map.of(1, "SkillA", 2, "SkillB").equals(dao.slotOrderMap(101L)),
        "clearing slot for nonexistent or level=0 skill must be a no-op");

    dao.setSlotOrder(101L, "SkillB", 1);
    require(
        Map.of(1, "SkillB", 2, "SkillA").equals(dao.slotOrderMap(101L)),
        "learned skill swap must still succeed");

    dao.setSlotOrder(101L, "SkillB", 0);
    require(
        Map.of(2, "SkillA").equals(dao.slotOrderMap(101L)),
        "clearing learned skill slot must still succeed");
  }

  private static void verifySkillLearningDuplicateTargetGuard(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement sql = conn.createStatement()) {
      seedSkillLearningSchema(sql);
      sql.execute("INSERT INTO game_character VALUES(101, 1001, 1, 70, 0)");
      sql.execute("INSERT INTO character_progression VALUES(101, 10, CURRENT_TIMESTAMP)");
      sql.execute("INSERT INTO ClassInfo VALUES(1, 'WARRIOR', '1')");
      sql.execute(
          "INSERT INTO Skill VALUES(1, 'AwakenSlash', 'WARRIOR', '', 5, 1, 1, 0, 3, '',"
              + " 'false', 'true', 'true', 'true', 'false', 'false', 2, 0)");
      sql.execute(
          "INSERT INTO p12_progression_state VALUES"
              + " (101, '" + SpecialAttackStateService.AWAKENING_STATE_KEY + "', 'AWAKENED', 1, 1),"
              + " (101, '" + SpecialAttackStateService.AWAKENING_POINTS_STATE_KEY + "', '5', 5, 1)");
    }

    int hash = SkillInstanceDao.hash("AwakenSlash");
    SkillLearningDao dao = new SkillLearningDao(db);
    SkillActionCodec.Request duplicateRequest =
        new SkillActionCodec.Request(
            0,
            List.of(
                new SkillActionCodec.Target(hash, 1, 0),
                new SkillActionCodec.Target(hash, 2, 0)));

    boolean rejected = false;
    try {
      dao.learn(101L, duplicateRequest);
    } catch (SkillLearningDao.Rejected ex) {
      rejected = ex.result == 4;
    }
    require(rejected, "duplicate skillHash must throw Rejected with code 4");
    require(
        new CharacterProgressionDao(db).state(101L).skillPoints() == 10,
        "SP must remain unchanged after duplicate target rejection");
    require(
        AwakeningProgressionDao.read(db, 101L).awakeningPoints() == 5,
        "awakening points must remain unchanged after duplicate target rejection");

    SkillActionCodec.Request validRequest =
        new SkillActionCodec.Request(0, List.of(new SkillActionCodec.Target(hash, 1, 0)));
    SkillLearningDao.Change change = dao.learn(101L, validRequest);
    require(change.newSp() == 7, "valid skill learn must deduct SP once");
    require(
        AwakeningProgressionDao.read(db, 101L).awakeningPoints() == 3,
        "valid skill learn must deduct awakening points once");
  }

  private static void seedSkillLearningSchema(Statement sql) throws Exception {
    String ddl =
        """
        CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, class_id INTEGER,
          level INTEGER, exp INTEGER);
        CREATE TABLE character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER,
          updated_at TEXT);
        CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT);
        CREATE TABLE Skill(row_id INTEGER PRIMARY KEY, Id TEXT, OwnerClassType TEXT,
          UsableClassTypeList TEXT, SkillDetailInfo_MaxLevel INTEGER,
          SkillDetailInfo_MinLevelToLearn INTEGER, SkillDetailInfo_LearnInterval INTEGER,
          SkillDetailInfo_LimitedLevel INTEGER, SkillDetailInfo_SpToLearn INTEGER,
          IncompatibleSkills TEXT, IsCatalapisSkill TEXT, UseEventOptionInPvp TEXT,
          BeAwakenToLearn TEXT, IsAwakeningSkill TEXT,
          IsDeadlySkill TEXT, IsOvercome TEXT, SkillDetailInfo_AwakeningPointToLearn INTEGER,
          SkillDetailInfo_TierAttackPowerToLearn INTEGER);
        CREATE TABLE EventOptionInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT,
          _parent_row_id TEXT, SkillLevelRange TEXT, EventOptionIds TEXT, Id TEXT);
        CREATE TABLE OverrideSkillInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT,
          _parent_row_id TEXT, SkillLevelRange TEXT, SpToLearn INTEGER);
        CREATE TABLE PrecedingSkill(row_id INTEGER PRIMARY KEY, _parent_table TEXT,
          _parent_row_id TEXT, SkillId TEXT, Level INTEGER);
        CREATE TABLE character_skill_spending(id INTEGER PRIMARY KEY AUTOINCREMENT,
          character_id INTEGER, skill_id TEXT, old_level INTEGER, new_level INTEGER,
          sp_cost INTEGER);
        CREATE TABLE character_protocol_skill(oid INTEGER PRIMARY KEY AUTOINCREMENT,
          character_id INTEGER NOT NULL, skill_id TEXT NOT NULL,
          bonus_point INTEGER NOT NULL DEFAULT 0, bonus_cooldown REAL NOT NULL DEFAULT 0,
          catalapis_consume_count INTEGER NOT NULL DEFAULT 0,
          overclock_point INTEGER NOT NULL DEFAULT 0, UNIQUE(character_id, skill_id));
        CREATE TABLE character_skill_event(serial INTEGER PRIMARY KEY AUTOINCREMENT,
          character_id INTEGER NOT NULL, skill_id TEXT NOT NULL, event_id TEXT NOT NULL,
          UNIQUE(character_id, skill_id, event_id));
        CREATE TABLE p12_progression_state(character_id INTEGER NOT NULL, state_key TEXT NOT NULL,
          state_value TEXT NOT NULL DEFAULT '', level_value INTEGER NOT NULL DEFAULT 0,
          updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, state_key))
        """;
    for (String stmt : ddl.split(";")) {
      if (!stmt.isBlank()) {
        sql.execute(stmt);
      }
    }
  }

  private static void verifyVipEffectsMissingTableGuard(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement sql = conn.createStatement()) {
      sql.execute(
          "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY, membership_expire TEXT,"
              + " vip_point INTEGER)");
      sql.execute(
          "CREATE TABLE vip_level_rule(level INTEGER PRIMARY KEY, min_point INTEGER, tier TEXT,"
              + " sub INTEGER)");
      sql.execute("INSERT INTO account_vip VALUES(1001, '2099-12-31 23:59:59', 100)");
      sql.execute("INSERT INTO vip_level_rule VALUES(2, 50, 'SILVER', 1)");
    }

    VipEffectsDao dao = new VipEffectsDao(db);
    require(
        dao.allStatusKeys().isEmpty(),
        "allStatusKeys must return empty set when vip_effect_status table is missing");

    VipEffectsDao.Active activeWithoutTable = dao.activeForCharacter(101L);
    require(activeWithoutTable.membership(), "membership must remain active without status table");
    require(activeWithoutTable.level() == 2, "VIP level must match vip_level_rule");
    require("SILVER".equals(activeWithoutTable.step()), "VIP step must match vip_level_rule");
    require(
        activeWithoutTable.statuses().isEmpty(),
        "statuses must degrade to empty map when vip_effect_status table is missing");

    try (Connection conn = db.open();
        Statement sql = conn.createStatement()) {
      sql.execute(
          "CREATE TABLE vip_effect_status(vip_step TEXT, step_level INTEGER, status_key TEXT,"
              + " status_value REAL)");
      sql.execute("INSERT INTO vip_effect_status VALUES('SILVER', 1, 'AttackPower', 15.0)");
    }
    require(
        Set.of("AttackPower").equals(dao.allStatusKeys()),
        "allStatusKeys must return configured keys when vip_effect_status exists");
    VipEffectsDao.Active activeWithTable = dao.activeForCharacter(101L);
    require(
        Double.valueOf(15.0).equals(activeWithTable.statuses().get("AttackPower")),
        "activeForCharacter must load VIP effects when vip_effect_status exists");
  }

  private static void verifyCharacterProgressUpsertTimestamp(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement sql = conn.createStatement()) {
      sql.execute(
          "CREATE TABLE character_progress(character_id INTEGER PRIMARY KEY,"
              + " enter_count INTEGER DEFAULT 0, first_enter_at TEXT, tutorial_done INTEGER"
              + " DEFAULT 0, tutorial_stage TEXT, current_village TEXT, pending_guides TEXT,"
              + " last_enter_at TEXT, tutorial_end_at TEXT)");
    }

    CharacterProgressDao dao = new CharacterProgressDao(db);
    dao.upsert(201L, "Ep01Village01", "done", true);
    CharacterProgressDao.Progress doneFirst = dao.find(201L);
    require(doneFirst != null && doneFirst.tutorialDone(), "upsert(true) must set tutorial_done");
    require(
        doneFirst.tutorialEndAt() != null && !doneFirst.tutorialEndAt().isBlank(),
        "first insert with enabled=true must populate tutorial_end_at");

    dao.upsert(202L, "Ep01Village01", "step1", false);
    CharacterProgressDao.Progress pendingFirst = dao.find(202L);
    require(pendingFirst != null && !pendingFirst.tutorialDone(), "upsert(false) keeps undone");
    require(
        pendingFirst.tutorialEndAt() == null,
        "first insert with enabled=false must keep tutorial_end_at NULL");

    try (Connection conn = db.open();
        Statement sql = conn.createStatement()) {
      sql.execute(
          "UPDATE character_progress SET tutorial_end_at='2025-01-01 00:00:00'"
              + " WHERE character_id=201");
    }
    dao.upsert(201L, "Ep01Village02", "done2", true);
    CharacterProgressDao.Progress preserved = dao.find(201L);
    require(
        "2025-01-01 00:00:00".equals(preserved.tutorialEndAt()),
        "subsequent upsert(true) must preserve existing tutorial_end_at");
  }
}
