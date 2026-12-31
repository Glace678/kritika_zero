/* 【模块职责】32 线程并发回归套件，验证初始技能 TOCTOU 基线复现、防御胶囊零残留与正常路径保真。
 * 【上游入口与下游输出】在独立临时 SQLite 库中调用真实 DAO 与 L089_ClassSkillConsistencyGuard 并输出断言结果。
 * 【线程模型与不变量】32 线程同步起跑交错执行转职与初始化；退出时清理临时库文件，不触碰外部存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】同时覆盖未加护复现、32 线程防御压测、系统技能保留与手动快捷栏保护。
 */

package org.jfzr.redteam.race;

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
import org.jfzr.data.dao.CharacterPromotionDao;
import org.jfzr.data.dao.ClassSkillDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.SkillGrowthDao;
import org.jfzr.data.dao.TransactionRollback;
import org.jfzr.redteam.guards.L089_ClassSkillConsistencyGuard;
import org.jfzr.redteam.guards.L089_ClassSkillConsistencyGuard.ConsistencyResult;

/**
 * L089 实弹并发回归套件：验证转职与初始技能初始化并发交错下的跨职业技能残留漏洞及防御胶囊效果。
 */
public final class L089_ClassChangeSkillResetRaceTest {
  private static final int THREAD_COUNT = 32;
  private static final int RACE_CHARACTER_COUNT = 16;
  private static final int WARRIOR_CLASS_ID = 1;
  private static final int BERSERKER_CLASS_ID = 4;
  private static final Set<String> WARRIOR_EXCLUSIVE_SKILLS =
      Set.of("WarInit", "WarStrike", "WarPassive");

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l089-class-skill-race-");
    Path dbPath = tempDir.resolve("l089-race.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      initSchemaAndCatalog(db);
      verifyBaselineToctouReproduction(db);
      verifyGuard32ThreadConcurrentPromotionRace(db);
      verifyGuardPurgesPreExistingLeakAndKeepsSystemSkills(db);
      verifyNormalPathAndManualQuickSlotsPreserved(db);
    } finally {
      cleanupTempDb(tempDir, "l089-race.sqlite");
    }
    System.out.println(
        "PASS L089_ClassChangeSkillResetRaceTest: baseline TOCTOU reproduced,"
            + " 32-thread guarded promotion race achieved 0 cross-class residuals,"
            + " system skills & manual quick slots preserved");
  }

  private static void initSchemaAndCatalog(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement sql = conn.createStatement()) {
      for (String ddl : schemaStatements()) {
        sql.execute(ddl);
      }
      seedStaticCatalog(sql);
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

  private static void seedStaticCatalog(Statement sql) throws SQLException {
    sql.execute("INSERT INTO SkillPointInfo VALUES(1,'WARRIOR'),(2,'BERSERKER')");
    sql.execute(
        "INSERT INTO SkillPointPerLevelInfo VALUES"
            + "(1,'SkillPointInfo','1','(2,70)',1),"
            + "(2,'SkillPointInfo','2','(2,70)',1)");
    sql.execute(
        "INSERT INTO ClassInfo VALUES"
            + "(1,'WARRIOR','1','WARRIOR','true','WarInit|WarStrike'),"
            + "(2,'BERSERKER','4','WARRIOR','false','BzkDefault')");
    sql.execute(
        "INSERT INTO Skill VALUES"
            + "(1,'WarInit','战士起手','WARRIOR','','ACTIVE',1,1,1,10,0,0,'false','true','false','false','false','false',0,0),"
            + "(2,'WarStrike','战士重斩','WARRIOR','','ACTIVE',1,1,1,10,0,0,'false','true','false','false','false','false',0,0),"
            + "(3,'WarPassive','战士被动','WARRIOR','','PASSIVE',0,1,2,20,10,0,'false','true','false','false','false','false',0,0),"
            + "(4,'BzkDefault','狂战默认技','BERSERKER','','ACTIVE',1,1,1,10,0,0,'false','true','false','false','false','false',0,0),"
            + "(5,'BzkSlash','狂战自动成长被动','BERSERKER','','PASSIVE',0,1,2,20,10,0,'false','true','false','false','false','false',0,0),"
            + "(6,'RoleSkill_Dash','角色通用冲刺','UNKNOWN','','ACTIVE',0,1,1,1,0,0,'false','true','false','false','false','false',0,0),"
            + "(7,'BurstCharge','爆发蓄力','UNKNOWN','','ACTIVE',0,1,1,1,0,0,'false','true','false','false','false','false',0,0)");
    sql.execute(
        "INSERT INTO promotion_default_quick_slot VALUES"
            + "('WARRIOR',1,'WarInit','test'),"
            + "('WARRIOR',2,'WarStrike','test'),"
            + "('BERSERKER',1,'BzkDefault','test')");
    String promoXml =
        "<item><AcceptCondition><Classes><item value=\"WARRIOR\"/></Classes></AcceptCondition>"
            + "<CompleteReward><ChangeClass value=\"BERSERKER\"/></CompleteReward></item>";
    sql.execute(
        "INSERT INTO quest_rule_definition VALUES('Q_PROMO_BZK','CLASS',15,'" + promoXml + "')");
  }

  private static void verifyBaselineToctouReproduction(Database db) throws Exception {
    long charId = 401L;
    try (Connection conn = db.open();
        Statement sql = conn.createStatement()) {
      sql.execute("INSERT INTO game_character VALUES(401,4,15,0,'')");
      sql.execute("INSERT INTO character_progression VALUES(401,15,'')");
      sql.execute(
          "INSERT INTO character_skill(character_id,skill_id,level,source,slot_order,created_at,updated_at)"
              + " VALUES(401,'BzkSlash',8,'skill-auto-growth',NULL,'2026-01-01 00:00:00','2026-01-01 00:00:00')");
    }

    ClassSkillDao unguardedDao = new ClassSkillDao(db);
    unguardedDao.ensureInitialSkills(charId, "WARRIOR");

    Map<String, String> baselineSkills = readCharacterSkillSources(db, charId);
    boolean leakedWarInit = baselineSkills.containsKey("WarInit");
    boolean leakedWarStrike = baselineSkills.containsKey("WarStrike");
    require(
        leakedWarInit && leakedWarStrike,
        "Baseline unguarded ClassSkillDao.ensureInitialSkills should reproduce WARRIOR skill leak"
            + " on BERSERKER 401, got: " + baselineSkills);
    System.out.println(
        "[SUITE 1 - BASELINE REPRO] char=401 (BERSERKER, class_id=4) after unguarded"
            + " ensureInitialSkills(401, \"WARRIOR\") => " + baselineSkills);
  }

  private static void verifyGuard32ThreadConcurrentPromotionRace(Database db) throws Exception {
    long baseId = 1000L;
    seedWarriorBatch(db, baseId, RACE_CHARACTER_COUNT);

    ExecutorService pool = Executors.newFixedThreadPool(THREAD_COUNT);
    CountDownLatch ready = new CountDownLatch(THREAD_COUNT);
    CountDownLatch start = new CountDownLatch(1);
    ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
    List<Future<?>> futures = new ArrayList<>();
    for (int worker = 0; worker < THREAD_COUNT; worker++) {
      final int workerIdx = worker;
      futures.add(pool.submit(() -> runRaceWorker(db, baseId, workerIdx, ready, start, failures)));
    }
    require(ready.await(15, TimeUnit.SECONDS), "32 worker threads failed to reach start barrier");
    start.countDown();
    for (Future<?> future : futures) {
      future.get(60, TimeUnit.SECONDS);
    }
    pool.shutdown();
    require(pool.awaitTermination(15, TimeUnit.SECONDS), "Worker pool did not terminate cleanly");
    require(failures.isEmpty(), "32-thread race encountered unexpected failures: " + failures);

    int residuals = assertPromotedBatchConsistency(db, baseId);
    System.out.println(
        "[SUITE 2 - 32-THREAD GUARD RACE] threads=" + THREAD_COUNT
            + " characters=" + RACE_CHARACTER_COUNT
            + " crossClassResiduals=" + residuals
            + " uncaughtErrors=" + failures.size());
  }

  private static int assertPromotedBatchConsistency(Database db, long baseId) throws SQLException {
    int totalCrossClassResiduals = 0;
    SkillGrowthDao growthDao = new SkillGrowthDao(db);
    for (int i = 0; i < RACE_CHARACTER_COUNT; i++) {
      long charId = baseId + i;
      int classId = readCharacterClassId(db, charId);
      require(
          classId == BERSERKER_CLASS_ID,
          "Character " + charId + " must finish promoted to BERSERKER(4), got: " + classId);
      Map<String, String> skills = readCharacterSkillSources(db, charId);
      for (String forbidden : WARRIOR_EXCLUSIVE_SKILLS) {
        if (skills.containsKey(forbidden)) {
          totalCrossClassResiduals++;
        }
      }
      require(skills.containsKey("BzkDefault"), "Missing BzkDefault on " + charId + ": " + skills);
      require(skills.containsKey("RoleSkill_Dash"), "Lost RoleSkill_Dash on " + charId + ": " + skills);
      Map<String, Integer> learned = growthDao.learned(charId);
      require(Integer.valueOf(8).equals(learned.get("BzkSlash")), "Missing BzkSlash(lv8) on " + charId);
    }
    require(totalCrossClassResiduals == 0, "Cross-class residuals found: " + totalCrossClassResiduals);
    return totalCrossClassResiduals;
  }

  private static void runRaceWorker(
      Database db,
      long baseId,
      int workerIdx,
      CountDownLatch ready,
      CountDownLatch start,
      ConcurrentLinkedQueue<Throwable> failures) {
    ready.countDown();
    try {
      start.await();
      if (workerIdx < RACE_CHARACTER_COUNT) {
        long targetCharId = baseId + workerIdx;
        L089_ClassSkillConsistencyGuard.ensureInitialSkillsConsistent(db, targetCharId, "WARRIOR");
        promoteWarriorToBerserker(db, targetCharId);
        L089_ClassSkillConsistencyGuard.ensureInitialSkillsConsistent(db, targetCharId, "WARRIOR");
      } else {
        for (int round = 0; round < 4; round++) {
          long targetCharId = baseId + ((workerIdx + round) % RACE_CHARACTER_COUNT);
          String requested = (round % 2 == 0) ? "WARRIOR" : "BERSERKER";
          L089_ClassSkillConsistencyGuard.ensureInitialSkillsConsistent(db, targetCharId, requested);
        }
      }
    } catch (Throwable failure) {
      failures.add(failure);
    }
  }

  private static void seedWarriorBatch(Database db, long baseId, int count) throws SQLException {
    try (Connection conn = db.open();
        Statement sql = conn.createStatement()) {
      for (int i = 0; i < count; i++) {
        long charId = baseId + i;
        sql.execute("INSERT INTO game_character VALUES(" + charId + ",1,15,0,'')");
        sql.execute("INSERT INTO character_progression VALUES(" + charId + ",15,'')");
        sql.execute(
            "INSERT INTO character_skill(character_id,skill_id,level,source,slot_order,created_at,updated_at)"
                + " VALUES(" + charId + ",'WarInit',1,'Skill.initial',1,'2026-01-01 00:00:00','2026-01-01 00:00:00'),"
                + "(" + charId + ",'RoleSkill_Dash',1,'system',NULL,'2026-01-01 00:00:00','2026-01-01 00:00:00'),"
                + "(" + charId + ",'BurstCharge',1,'system',NULL,'2026-01-01 00:00:00','2026-01-01 00:00:00')");
      }
    }
  }

  private static void promoteWarriorToBerserker(Database db, long characterId) throws Exception {
    try (Connection conn = db.open();
        Statement tx = conn.createStatement()) {
      tx.execute("PRAGMA busy_timeout=5000");
      tx.execute("BEGIN IMMEDIATE");
      try {
        QuestRulesDao.Rule promoRule = QuestRulesDao.find(conn, "Q_PROMO_BZK");
        CharacterPromotionDao.grant(conn, characterId, promoRule);
        tx.execute("COMMIT");
      } catch (Exception failure) {
        TransactionRollback.statement(tx, failure);
        throw failure;
      }
    }
  }

  private static void verifyGuardPurgesPreExistingLeakAndKeepsSystemSkills(Database db)
      throws Exception {
    long charId = 401L;
    try (Connection conn = db.open();
        Statement sql = conn.createStatement()) {
      sql.execute(
          "INSERT OR IGNORE INTO character_skill(character_id,skill_id,level,source,slot_order,created_at,updated_at)"
              + " VALUES(401,'RoleSkill_Dash',1,'system',NULL,'2026-01-01 00:00:00','2026-01-01 00:00:00'),"
              + "(401,'BurstCharge',1,'system',NULL,'2026-01-01 00:00:00','2026-01-01 00:00:00')");
    }

    ConsistencyResult result =
        L089_ClassSkillConsistencyGuard.ensureInitialSkillsConsistent(db, charId, "WARRIOR");
    require(result.applied(), "Guard should apply on existing character 401");
    require(result.staleClassDetected(), "Guard must detect stale WARRIOR class on BERSERKER 401");
    require(
        "BERSERKER".equals(result.authoritativeClassCode()),
        "Authoritative class must be BERSERKER, got: " + result.authoritativeClassCode());
    require(
        result.purgedStaleSkills().containsAll(WARRIOR_EXCLUSIVE_SKILLS),
        "Guard must purge pre-existing leaked WarInit/WarStrike, got: " + result.purgedStaleSkills());

    Map<String, String> cleaned = readCharacterSkillSources(db, charId);
    require(
        !cleaned.containsKey("WarInit") && !cleaned.containsKey("WarStrike"),
        "Leaked WARRIOR skills must not remain after guard, got: " + cleaned);
    require(
        cleaned.containsKey("RoleSkill_Dash") && cleaned.containsKey("BurstCharge"),
        "System skills must be strictly preserved, got: " + cleaned);
    require(
        cleaned.containsKey("BzkSlash"),
        "BERSERKER auto-growth skill must remain intact, got: " + cleaned);
    System.out.println(
        "[SUITE 2B - POST-LEAK CLEANUP] char=401 purged=" + result.purgedStaleSkills()
            + " remaining=" + cleaned);
  }

  private static void verifyNormalPathAndManualQuickSlotsPreserved(Database db) throws Exception {
    long freshId = 2001L;
    long manualId = 2002L;
    try (Connection conn = db.open();
        Statement sql = conn.createStatement()) {
      sql.execute("INSERT INTO game_character VALUES(2001,1,15,0,''),(2002,1,15,0,'')");
      sql.execute("INSERT INTO character_progression VALUES(2001,10,''),(2002,10,'')");
      sql.execute(
          "INSERT INTO character_skill(character_id,skill_id,level,source,slot_order,created_at,updated_at)"
              + " VALUES(2002,'WarStrike',1,'Skill.initial',7,'2026-01-01 00:00:00','2026-01-02 00:00:00')");
      sql.execute("INSERT INTO character_quick_slot_state(character_id) VALUES(2002)");
      sql.execute("INSERT INTO character_item_quick_slot VALUES(2002,0,3,'HP_POTION_SMALL')");
    }

    ConsistencyResult freshResult =
        L089_ClassSkillConsistencyGuard.ensureInitialSkillsConsistent(db, freshId, "WARRIOR");
    require(freshResult.applied() && !freshResult.staleClassDetected(), "Fresh WARRIOR should match");
    Map<String, String> freshSkills = readCharacterSkillSources(db, freshId);
    require(
        freshSkills.containsKey("WarInit")
            && freshSkills.containsKey("WarStrike")
            && freshSkills.containsKey("WarPassive"),
        "Fresh WARRIOR should receive initial + auto-growth skills, got: " + freshSkills);
    require(
        Integer.valueOf(1).equals(readSkillSlotOrder(db, freshId, "WarInit"))
            && Integer.valueOf(2).equals(readSkillSlotOrder(db, freshId, "WarStrike")),
        "Fresh WARRIOR should receive default quick slots");

    ConsistencyResult manualResult =
        L089_ClassSkillConsistencyGuard.ensureInitialSkillsConsistent(db, manualId, "WARRIOR");
    require(manualResult.applied() && !manualResult.staleClassDetected(), "Manual WARRIOR should match");
    require(
        Integer.valueOf(7).equals(readSkillSlotOrder(db, manualId, "WarStrike")),
        "Manual quick slot order 7 must be preserved");
    require(
        hasItemQuickSlot(db, manualId, 3, "HP_POTION_SMALL"),
        "Manual item quick slot must be preserved");

    ConsistencyResult missingResult =
        L089_ClassSkillConsistencyGuard.ensureInitialSkillsConsistent(db, 999999L, "WARRIOR");
    require(!missingResult.applied(), "Missing character must be safely skipped");
    require(
        readCharacterSkillSources(db, 999999L).isEmpty(),
        "Missing character must not receive dirty skill rows");
    System.out.println(
        "[SUITE 3 - NORMAL & MANUAL SLOTS] fresh=" + freshSkills
            + " manualSlotOrder=" + readSkillSlotOrder(db, manualId, "WarStrike")
            + " missingSkipped=" + (!missingResult.applied()));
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
