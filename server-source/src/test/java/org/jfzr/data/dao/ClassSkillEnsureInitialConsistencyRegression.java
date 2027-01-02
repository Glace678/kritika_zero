/* 【模块职责】定向回归验证 ClassSkillDao.ensureInitialSkills 委托 L089 守卫后的防跨职业注入与正常路径兼容。
 * 【上游入口与下游输出】在独立临时 SQLite 库中调用 ClassSkillDao.ensureInitialSkills 与 CharacterPromotionDao.grant 并校验持久化状态。
 * 【线程模型与不变量】覆盖单线程防篡改、多线程并发转职交错、新角默认槽、老角手动槽保护及缺席角色安全跳过。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 ClassSkillDao.ensureInitialSkills 或 L089_ClassSkillConsistencyGuard 后运行本测试。
 */

package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.Database;
import org.jfzr.data.SkillGrowthMigration;

public final class ClassSkillEnsureInitialConsistencyRegression {
  private static final int WARRIOR_CLASS_ID = 1;
  private static final int BERSERKER_CLASS_ID = 101;
  private static final int RACE_CHARACTER_COUNT = 12;
  private static final int WORKER_COUNT = 24;
  private static final Set<String> WARRIOR_EXCLUSIVE_SKILLS =
      Set.of("WarInit", "WarSlash", "WarPassive");

  private static void require(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError(label);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("class-skill-ensure-consistency-");
    Path dbPath = tempDir.resolve("regression.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      initSchemaAndCatalog(db);
      ClassSkillDao dao = new ClassSkillDao(db);
      verifyStaleClassBlockedAndPurged(db, dao);
      verifyConcurrentPromotionAndEnsureInitialSkills(db, dao);
      verifyFreshCharacterAndManualSlotsPreserved(db, dao);
      verifyMissingAndUnmappedCharacterSkipped(db, dao);
    } finally {
      cleanupTempDb(tempDir, "regression.sqlite");
    }
    System.out.println(
        "PASS ClassSkillEnsureInitialConsistencyRegression: stale class blocked & purged,"
            + " concurrent promotion race 0 residuals / 0 SQLITE_BUSY,"
            + " fresh init & manual quick slots preserved, missing/unmapped skipped");
  }

  private static void initSchemaAndCatalog(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement sql = conn.createStatement()) {
      for (String ddl : schemaStatements()) {
        sql.execute(ddl);
      }
      seedCatalog(sql);
    }
    SkillGrowthMigration.apply(db);
  }

  private static List<String> schemaStatements() {
    String[] raw =
        """
        CREATE TABLE game_character(id INTEGER PRIMARY KEY,class_id INTEGER,level INTEGER,exp INTEGER DEFAULT 0,updated_at TEXT);
        CREATE TABLE character_progression(character_id INTEGER PRIMARY KEY,skill_points INTEGER DEFAULT 10,updated_at TEXT);
        CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY,Id TEXT,ClassType TEXT,ActionListId TEXT,IsCreateableClass TEXT,DefaultSkills TEXT);
        CREATE TABLE Skill(row_id INTEGER PRIMARY KEY,Id TEXT,Name_cn TEXT,OwnerClassType TEXT,UsableClassTypeList TEXT,SkillType TEXT,SkillDetailInfo_SpToLearn INTEGER,SkillDetailInfo_MinLevelToLearn INTEGER,SkillDetailInfo_LearnInterval INTEGER,SkillDetailInfo_MaxLevel INTEGER,SkillDetailInfo_AutoLearnSkillLevel INTEGER,SkillDetailInfo_LimitedLevel INTEGER,IsCatalapisSkill TEXT,UseEventOptionInPvp TEXT,BeAwakenToLearn TEXT,IsAwakeningSkill TEXT,IsDeadlySkill TEXT,IsOvercome TEXT,SkillDetailInfo_AwakeningPointToLearn INTEGER,SkillDetailInfo_TierAttackPowerToLearn INTEGER);
        CREATE TABLE character_skill(character_id INTEGER,skill_id TEXT,level INTEGER,source TEXT,slot_order INTEGER,created_at TEXT,updated_at TEXT,PRIMARY KEY(character_id,skill_id));
        CREATE TABLE character_item_quick_slot(character_id INTEGER NOT NULL,skill_tab INTEGER NOT NULL DEFAULT 0,slot INTEGER NOT NULL,item_id TEXT NOT NULL,PRIMARY KEY(character_id,skill_tab,slot));
        CREATE TABLE character_quick_slot_state(character_id INTEGER PRIMARY KEY,manually_changed INTEGER NOT NULL DEFAULT 0);
        CREATE TABLE promotion_default_quick_slot(class_id TEXT NOT NULL,slot INTEGER NOT NULL,skill_id TEXT NOT NULL,source TEXT NOT NULL,PRIMARY KEY(class_id,slot));
        CREATE TABLE character_promotion_skill_backup(character_id INTEGER,quest_id TEXT,skill_id TEXT,level INTEGER,source TEXT,slot_order INTEGER);
        CREATE TABLE character_promotion_sp_backup(character_id INTEGER,quest_id TEXT,before_sp INTEGER,after_sp INTEGER);
        CREATE TABLE character_class_change(character_id INTEGER,quest_id TEXT,old_class TEXT,new_class TEXT);
        CREATE TABLE quest_rule_definition(quest_id TEXT PRIMARY KEY,category TEXT,level INTEGER,definition_xml TEXT);
        CREATE TABLE character_quest(character_id INTEGER,quest_id TEXT,state TEXT);
        CREATE TABLE SkillPointInfo(row_id INTEGER PRIMARY KEY,Id TEXT);
        CREATE TABLE SkillPointPerLevelInfo(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,LevelRange TEXT,GainSkillPoint INTEGER);
        """
            .split(";");
    var list = new ArrayList<String>();
    for (String ddl : raw) {
      if (!ddl.isBlank()) {
        list.add(ddl.trim());
      }
    }
    return list;
  }

  private static void seedCatalog(Statement sql) throws SQLException {
    sql.execute("INSERT INTO SkillPointInfo VALUES(1,'WARRIOR'),(2,'BERSERKER')");
    sql.execute(
        "INSERT INTO SkillPointPerLevelInfo VALUES"
            + "(1,'SkillPointInfo','1','(2,70)',1),"
            + "(2,'SkillPointInfo','2','(2,70)',1)");
    sql.execute(
        "INSERT INTO ClassInfo VALUES"
            + "(1,'WARRIOR','1','WARRIOR','true','WarInit|WarSlash'),"
            + "(2,'BERSERKER','101','WARRIOR','false','BskFury')");
    sql.execute(
        "INSERT INTO Skill VALUES"
            + "(1,'WarInit','战士起手','WARRIOR','','ACTIVE',1,1,1,10,0,0,'false','true','false','false','false','false',0,0),"
            + "(2,'WarSlash','战士重斩','WARRIOR','','ACTIVE',1,1,1,10,0,0,'false','true','false','false','false','false',0,0),"
            + "(3,'WarPassive','战士被动','WARRIOR','','PASSIVE',0,1,2,20,10,0,'false','true','false','false','false','false',0,0),"
            + "(4,'BskFury','狂战怒斩','BERSERKER','','ACTIVE',1,1,1,10,0,0,'false','true','false','false','false','false',0,0),"
            + "(5,'BskGrowth','狂战成长被动','BERSERKER','','PASSIVE',0,1,2,20,10,0,'false','true','false','false','false','false',0,0),"
            + "(6,'WarShared','战系共享技','WARRIOR','WARRIOR|BERSERKER','ACTIVE',1,1,1,10,0,0,'false','true','false','false','false','false',0,0),"
            + "(7,'RoleSkill_Dash','角色通用冲刺','UNKNOWN','','ACTIVE',0,1,1,1,0,0,'false','true','false','false','false','false',0,0),"
            + "(8,'BurstCharge','爆发蓄力','','','ACTIVE',0,1,1,1,0,0,'false','true','false','false','false','false',0,0)");
    sql.execute(
        "INSERT INTO promotion_default_quick_slot VALUES"
            + "('WARRIOR',1,'WarInit','test'),"
            + "('WARRIOR',2,'WarSlash','test'),"
            + "('BERSERKER',1,'BskFury','test')");
    String promoXml =
        "<item><AcceptCondition><Classes><item value=\"WARRIOR\"/></Classes></AcceptCondition>"
            + "<CompleteReward><ChangeClass value=\"BERSERKER\"/></CompleteReward></item>";
    sql.execute(
        "INSERT INTO quest_rule_definition VALUES('Q_PROMO_BSK','CLASS',15,'" + promoXml + "')");
  }

  private static void verifyStaleClassBlockedAndPurged(Database db, ClassSkillDao dao)
      throws Exception {
    long charId = 501L;
    try (Connection conn = db.open();
        Statement sql = conn.createStatement()) {
      sql.execute("INSERT INTO game_character VALUES(501,101,15,0,'')");
      sql.execute("INSERT INTO character_progression VALUES(501,15,'')");
      sql.execute(
          "INSERT INTO character_skill(character_id,skill_id,level,source,slot_order,created_at,updated_at)"
              + " VALUES"
              + "(501,'BskFury',1,'Skill.initial',1,'2026-01-01 00:00:00','2026-01-01 00:00:00'),"
              + "(501,'WarInit',1,'Skill.initial',NULL,'2026-01-01 00:00:00','2026-01-01 00:00:00'),"
              + "(501,'WarSlash',1,'Skill.initial',NULL,'2026-01-01 00:00:00','2026-01-01 00:00:00'),"
              + "(501,'WarShared',1,'Skill.initial',NULL,'2026-01-01 00:00:00','2026-01-01 00:00:00'),"
              + "(501,'RoleSkill_Dash',1,'system',NULL,'2026-01-01 00:00:00','2026-01-01 00:00:00'),"
              + "(501,'BurstCharge',1,'system',NULL,'2026-01-01 00:00:00','2026-01-01 00:00:00')");
    }

    dao.ensureInitialSkills(charId, "WARRIOR");

    Map<String, String> skills = readCharacterSkillSources(db, charId);
    require(!skills.containsKey("WarInit"), "Stale WarInit must not remain: " + skills);
    require(!skills.containsKey("WarSlash"), "Stale WarSlash must not remain: " + skills);
    require(!skills.containsKey("WarPassive"), "Stale WarPassive must not be injected: " + skills);
    require(skills.containsKey("BskFury"), "Authoritative BskFury must be preserved: " + skills);
    require(skills.containsKey("BskGrowth"), "Authoritative BskGrowth must be synced: " + skills);
    require(skills.containsKey("WarShared"), "UsableClassTypeList skill must be preserved: " + skills);
    require(skills.containsKey("RoleSkill_Dash"), "System skill RoleSkill_Dash must be preserved: " + skills);
    require(skills.containsKey("BurstCharge"), "Unowned public skill must be preserved: " + skills);
  }

  private static void verifyConcurrentPromotionAndEnsureInitialSkills(
      Database db, ClassSkillDao dao) throws Exception {
    long baseId = 1000L;
    seedWarriorBatch(db, baseId, RACE_CHARACTER_COUNT);

    ExecutorService pool = Executors.newFixedThreadPool(WORKER_COUNT);
    CountDownLatch ready = new CountDownLatch(WORKER_COUNT);
    CountDownLatch start = new CountDownLatch(1);
    ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
    List<Future<?>> futures = new ArrayList<>();
    for (int worker = 0; worker < WORKER_COUNT; worker++) {
      final int workerIdx = worker;
      futures.add(pool.submit(() -> runRaceWorker(db, dao, baseId, workerIdx, ready, start, failures)));
    }
    require(ready.await(15, TimeUnit.SECONDS), "Workers failed to reach barrier");
    start.countDown();
    for (Future<?> future : futures) {
      future.get(60, TimeUnit.SECONDS);
    }
    pool.shutdown();
    require(pool.awaitTermination(15, TimeUnit.SECONDS), "Worker pool did not terminate");
    require(failures.isEmpty(), "Concurrent promotion race threw errors: " + failures);

    assertPromotedBatchConsistent(db, baseId);
  }

  private static void runRaceWorker(
      Database db,
      ClassSkillDao dao,
      long baseId,
      int workerIdx,
      CountDownLatch ready,
      CountDownLatch start,
      ConcurrentLinkedQueue<Throwable> failures) {
    ready.countDown();
    try {
      start.await();
      if (workerIdx < RACE_CHARACTER_COUNT) {
        long charId = baseId + workerIdx;
        dao.ensureInitialSkills(charId, "WARRIOR");
        promoteWarriorToBerserker(db, charId);
        dao.ensureInitialSkills(charId, "WARRIOR");
      } else {
        for (int round = 0; round < 4; round++) {
          long charId = baseId + ((workerIdx + round) % RACE_CHARACTER_COUNT);
          String requested = (round % 2 == 0) ? "WARRIOR" : "BERSERKER";
          dao.ensureInitialSkills(charId, requested);
        }
      }
    } catch (Throwable failure) {
      failures.add(failure);
    }
  }

  private static void assertPromotedBatchConsistent(Database db, long baseId) throws SQLException {
    SkillGrowthDao growthDao = new SkillGrowthDao(db);
    for (int i = 0; i < RACE_CHARACTER_COUNT; i++) {
      long charId = baseId + i;
      int classId = readCharacterClassId(db, charId);
      require(classId == BERSERKER_CLASS_ID, "Expected BERSERKER(101) for " + charId + ", got " + classId);
      Map<String, String> skills = readCharacterSkillSources(db, charId);
      for (String forbidden : WARRIOR_EXCLUSIVE_SKILLS) {
        require(!skills.containsKey(forbidden), "Cross-class skill leaked on " + charId + ": " + skills);
      }
      require(skills.containsKey("BskFury"), "Missing BskFury on " + charId + ": " + skills);
      require(skills.containsKey("RoleSkill_Dash"), "Lost RoleSkill_Dash on " + charId + ": " + skills);
      Map<String, Integer> learned = growthDao.learned(charId);
      require(Integer.valueOf(8).equals(learned.get("BskGrowth")), "Missing BskGrowth lv8 on " + charId);
    }
  }

  private static void verifyFreshCharacterAndManualSlotsPreserved(
      Database db, ClassSkillDao dao) throws Exception {
    long freshId = 2001L;
    long manualId = 2002L;
    try (Connection conn = db.open();
        Statement sql = conn.createStatement()) {
      sql.execute("INSERT INTO game_character VALUES(2001,1,15,0,''),(2002,1,15,0,'')");
      sql.execute("INSERT INTO character_progression VALUES(2001,10,''),(2002,10,'')");
      sql.execute(
          "INSERT INTO character_skill(character_id,skill_id,level,source,slot_order,created_at,updated_at)"
              + " VALUES(2002,'WarSlash',1,'Skill.initial',7,'2026-01-01 00:00:00','2026-01-02 00:00:00')");
      sql.execute("INSERT INTO character_quick_slot_state(character_id) VALUES(2002)");
      sql.execute("INSERT INTO character_item_quick_slot VALUES(2002,0,3,'HP_POTION_SMALL')");
    }

    dao.ensureInitialSkills(freshId, "WARRIOR");
    Map<String, String> freshSkills = readCharacterSkillSources(db, freshId);
    require(
        freshSkills.containsKey("WarInit")
            && freshSkills.containsKey("WarSlash")
            && freshSkills.containsKey("WarPassive"),
        "Fresh WARRIOR missing initial or auto-growth skills: " + freshSkills);
    require(
        Integer.valueOf(1).equals(readSkillSlotOrder(db, freshId, "WarInit"))
            && Integer.valueOf(2).equals(readSkillSlotOrder(db, freshId, "WarSlash")),
        "Fresh WARRIOR missing default quick slots");

    dao.ensureInitialSkills(manualId, "WARRIOR");
    require(
        Integer.valueOf(7).equals(readSkillSlotOrder(db, manualId, "WarSlash")),
        "Manual quick slot order 7 must not be overwritten");
    require(
        hasItemQuickSlot(db, manualId, 3, "HP_POTION_SMALL"),
        "Manual item quick slot must be preserved");
  }

  private static void verifyMissingAndUnmappedCharacterSkipped(Database db, ClassSkillDao dao)
      throws Exception {
    try (Connection conn = db.open();
        Statement sql = conn.createStatement()) {
      sql.execute("INSERT INTO game_character VALUES(3001,999,1,0,'')");
    }
    dao.ensureInitialSkills(999999L, "WARRIOR");
    dao.ensureInitialSkills(3001L, "WARRIOR");
    require(readCharacterSkillSources(db, 999999L).isEmpty(), "Missing character must remain empty");
    require(readCharacterSkillSources(db, 3001L).isEmpty(), "Unmapped class character must remain empty");
  }

  private static void seedWarriorBatch(Database db, long baseId, int count) throws SQLException {
    try (Connection conn = db.open();
        Statement sql = conn.createStatement()) {
      for (int i = 0; i < count; i++) {
        long charId = baseId + i;
        sql.execute("INSERT INTO game_character VALUES(" + charId + "," + WARRIOR_CLASS_ID + ",15,0,'')");
        sql.execute("INSERT INTO character_progression VALUES(" + charId + ",15,'')");
        sql.execute(
            "INSERT INTO character_skill(character_id,skill_id,level,source,slot_order,created_at,updated_at)"
                + " VALUES(" + charId + ",'WarInit',1,'Skill.initial',1,'2026-01-01 00:00:00','2026-01-01 00:00:00'),"
                + "(" + charId + ",'RoleSkill_Dash',1,'system',NULL,'2026-01-01 00:00:00','2026-01-01 00:00:00')");
      }
    }
  }

  private static void promoteWarriorToBerserker(Database db, long characterId) throws Exception {
    try (Connection conn = db.open();
        Statement tx = conn.createStatement()) {
      tx.execute("PRAGMA busy_timeout=5000");
      tx.execute("BEGIN IMMEDIATE");
      try {
        QuestRulesDao.Rule promoRule = QuestRulesDao.find(conn, "Q_PROMO_BSK");
        CharacterPromotionDao.grant(conn, characterId, promoRule);
        tx.execute("COMMIT");
      } catch (Exception failure) {
        TransactionRollback.statement(tx, failure);
        throw failure;
      }
    }
  }

  private static Map<String, String> readCharacterSkillSources(Database db, long characterId)
      throws SQLException {
    var result = new LinkedHashMap<String, String>();
    try (Connection conn = db.open();
        PreparedStatement query =
            conn.prepareStatement(
                "SELECT skill_id, source FROM character_skill WHERE character_id = ? ORDER BY skill_id")) {
      query.setLong(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          result.put(rows.getString(1), rows.getString(2));
        }
      }
    }
    return result;
  }

  private static int readCharacterClassId(Database db, long characterId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement query =
            conn.prepareStatement("SELECT class_id FROM game_character WHERE id = ?")) {
      query.setLong(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next() ? rows.getInt(1) : -1;
      }
    }
  }

  private static Integer readSkillSlotOrder(Database db, long characterId, String skillId)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement query =
            conn.prepareStatement(
                "SELECT slot_order FROM character_skill WHERE character_id = ? AND skill_id = ?")) {
      query.setLong(1, characterId);
      query.setString(2, skillId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        int value = rows.getInt(1);
        return rows.wasNull() ? null : value;
      }
    }
  }

  private static boolean hasItemQuickSlot(
      Database db, long characterId, int slot, String itemId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement query =
            conn.prepareStatement(
                "SELECT 1 FROM character_item_quick_slot"
                    + " WHERE character_id = ? AND skill_tab = 0 AND slot = ? AND item_id = ?")) {
      query.setLong(1, characterId);
      query.setInt(2, slot);
      query.setString(3, itemId);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void cleanupTempDb(Path dir, String fileName) {
    for (String suffix : List.of("", "-wal", "-shm", "-journal")) {
      try {
        Files.deleteIfExists(dir.resolve(fileName + suffix));
      } catch (Exception failure) {
        System.err.println("WARN cleanup file failed: " + fileName + suffix + " -> " + failure);
      }
    }
    try {
      Files.deleteIfExists(dir);
    } catch (Exception failure) {
      System.err.println("WARN cleanup dir failed: " + dir + " -> " + failure);
    }
  }
}
