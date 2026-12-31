// 【模块职责】回归验证 LevelUpProgressLedger 首次建行继承历史升级点数且不与同事务事件重复叠加。
// 【上游入口与下游输出】直接调用 LevelUpProgressLedger 与 CharacterProgressionDao.grant，校验 SQLite 账本点数。
// 【线程模型与不变量】临时 SQLite 库单线程执行，每次升级后账本点数严格等于历史基数与本次增量之和。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 LevelUpProgressLedger 后运行本回归测试与 Phase19ProgressionProof。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDate;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterProgressionDao;

public final class LevelUpProgressLedgerRegression {
  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void initProgressionSchema(Connection conn) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,class_id,level,exp,updated_at)");
      st.execute("CREATE TABLE character_progression(character_id INTEGER PRIMARY KEY,skill_points,updated_at)");
      st.execute(
          "CREATE TABLE character_exp_event("
              + "character_id INTEGER NOT NULL,event_key TEXT NOT NULL,amount INTEGER NOT NULL,"
              + "source TEXT NOT NULL,old_level INTEGER NOT NULL,new_level INTEGER NOT NULL,"
              + "old_exp INTEGER NOT NULL,new_exp INTEGER NOT NULL,old_sp INTEGER NOT NULL,"
              + "new_sp INTEGER NOT NULL,base_amount INTEGER,multiplier INTEGER NOT NULL DEFAULT 1,"
              + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,"
              + "PRIMARY KEY(character_id,event_key))");
      st.execute("CREATE TABLE gameplay_setting(key PRIMARY KEY,value)");
      st.execute("CREATE TABLE character_exp_curve(level PRIMARY KEY,required_exp)");
      st.execute("CREATE TABLE skill_level_growth_rule(skill_id,enabled)");
      st.execute(
          "CREATE TABLE Skill(Id,OwnerClassType,UsableClassTypeList,SkillType,"
              + "SkillDetailInfo_MinLevelToLearn,SkillDetailInfo_LearnInterval,"
              + "SkillDetailInfo_MaxLevel,SkillDetailInfo_AutoLearnSkillLevel,"
              + "SkillDetailInfo_LimitedLevel,SkillDetailInfo_SpToLearn)");
      st.execute("CREATE TABLE ClassInfo(Id,ClassType)");
      st.execute("CREATE TABLE SkillPointInfo(row_id,Id)");
      st.execute("CREATE TABLE SkillPointPerLevelInfo(row_id,LevelRange,GainSkillPoint,_parent_table,_parent_row_id)");
      st.execute("INSERT INTO gameplay_setting VALUES('progression.max_level','20'),('progression.experience_multiplier','1')");
      for (int lv = 1; lv <= 20; lv++) {
        st.execute("INSERT INTO character_exp_curve VALUES(" + lv + ",100)");
      }
      st.execute("INSERT INTO ClassInfo VALUES('Fixture',1)");
      st.execute("INSERT INTO SkillPointInfo VALUES(1,'Fixture')");
      st.execute("INSERT INTO SkillPointPerLevelInfo VALUES(1,'(2,20)',2,'SkillPointInfo','1')");
    }
  }

  private static void verifyLegacyCharacterSameTransactionGrant(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO game_character VALUES(101,1,5,0,NULL)");
      st.execute(
          "INSERT INTO character_exp_event("
              + "character_id,event_key,amount,source,old_level,new_level,"
              + "old_exp,new_exp,old_sp,new_sp,base_amount,multiplier,created_at) "
              + "VALUES(101,'legacy-1-to-5',400,'quest',1,5,0,0,0,8,400,1,'2026-12-01 00:00:00')");
      check(
          LevelUpProgressLedger.readLevelUpPoints(conn, 101) == 40,
          "legacy character starts with 40 fallback points before ledger row exists");
    }

    var progression = new CharacterProgressionDao(db);
    var firstGrant = progression.grant(101, "current-5-to-6", 100, "quest");
    check(firstGrant.applied() && firstGrant.after().level() == 6, "legacy character leveled 5->6");

    try (Connection conn = db.open()) {
      int afterFirst = LevelUpProgressLedger.readLevelUpPoints(conn, 101);
      check(
          afterFirst == 50,
          "expected exact 50 points (40 legacy + 10 current, no loss and no double-count), got "
              + afterFirst);
    }

    var secondGrant = progression.grant(101, "current-6-to-7", 100, "quest");
    check(secondGrant.applied() && secondGrant.after().level() == 7, "legacy character leveled 6->7");

    try (Connection conn = db.open()) {
      int afterSecond = LevelUpProgressLedger.readLevelUpPoints(conn, 101);
      check(
          afterSecond == 60,
          "subsequent level-up after ledger creation must add exact +10 -> 60, got " + afterSecond);
    }
  }

  private static void verifyNewCharacterThreeConsecutiveLevelUps(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO game_character VALUES(201,1,1,0,NULL)");
      st.execute("INSERT INTO game_character VALUES(202,1,1,0,NULL)");
    }

    // (b1) Via CharacterProgressionDao.grant (with character_exp_event rows)
    var progression = new CharacterProgressionDao(db);
    progression.grant(201, "new-1-to-2", 100, "quest");
    progression.grant(201, "new-2-to-3", 100, "quest");
    progression.grant(201, "new-3-to-4", 100, "quest");
    try (Connection conn = db.open()) {
      int points = LevelUpProgressLedger.readLevelUpPoints(conn, 201);
      check(points == 30, "new character via grant 3 level-ups must be exact 30, got " + points);
    }

    // (b2) Direct recordLevelUp calls with no character_exp_event rows
    LocalDate day = LocalDate.of(2026, 12, 29);
    try (Connection conn = db.open()) {
      LevelUpProgressLedger.recordLevelUp(conn, 202, 1, day);
      check(LevelUpProgressLedger.readLevelUpPoints(conn, 202) == 10, "direct 1st level-up == 10");
      LevelUpProgressLedger.recordLevelUp(conn, 202, 1, day);
      check(LevelUpProgressLedger.readLevelUpPoints(conn, 202) == 20, "direct 2nd level-up == 20");
      LevelUpProgressLedger.recordLevelUp(conn, 202, 1, day);
      check(LevelUpProgressLedger.readLevelUpPoints(conn, 202) == 30, "direct 3rd level-up == 30");
    }
  }

  private static void verifyDirectRecordLevelUpOnLegacyCharacter(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO game_character VALUES(301,1,5,0,NULL)");
      st.execute(
          "INSERT INTO character_exp_event("
              + "character_id,event_key,amount,source,old_level,new_level,"
              + "old_exp,new_exp,old_sp,new_sp,base_amount,multiplier,created_at) "
              + "VALUES(301,'legacy-past-1',100,'quest',1,2,0,0,0,2,100,1,'2026-12-01 00:00:00')");
      st.execute(
          "INSERT INTO character_exp_event("
              + "character_id,event_key,amount,source,old_level,new_level,"
              + "old_exp,new_exp,old_sp,new_sp,base_amount,multiplier,created_at) "
              + "VALUES(301,'legacy-past-2',300,'quest',2,5,0,0,2,8,300,1,'2026-12-02 00:00:00')");
      LevelUpProgressLedger.recordLevelUp(conn, 301, 1, LocalDate.of(2026, 12, 29));
      int points = LevelUpProgressLedger.readLevelUpPoints(conn, 301);
      check(
          points == 50,
          "direct recordLevelUp on legacy character without new exp event must be 50, got "
              + points);
    }
  }

  private static void assertCross0600Case(
      Connection conn,
      long charId,
      String eventKey,
      String createdAt,
      LocalDate businessDay,
      int expectedPoints,
      String label)
      throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute("INSERT INTO game_character VALUES(" + charId + ",1,50,0,NULL)");
      st.execute(
          "INSERT INTO character_exp_event("
              + "character_id,event_key,amount,source,old_level,new_level,"
              + "old_exp,new_exp,old_sp,new_sp,base_amount,multiplier,created_at) "
              + "VALUES("
              + charId
              + ",'"
              + eventKey
              + "',100,'quest',49,50,0,0,0,2,100,1,'"
              + createdAt
              + "')");
    }
    LevelUpProgressLedger.recordLevelUp(conn, charId, 1, businessDay);
    int actual = LevelUpProgressLedger.readLevelUpPoints(conn, charId);
    check(actual == expectedPoints, label + ": expected " + expectedPoints + ", got " + actual);
  }

  private static void verifyCross0600BoundaryFirstLedgerDedup(Database db) throws Exception {
    LocalDate nextBusinessDay = LocalDate.of(2026, 12, 25);
    try (Connection conn = db.open()) {
      // Positive boundary: 2026-12-24 21:59:59 UTC == 2026-12-25 05:59:59 CST (1s before 06:00)
      assertCross0600Case(
          conn, 401, "cross-0600-1s", "2026-12-24 21:59:59", nextBusinessDay, 10, "cross-06:00 1s");
      // Positive exact 60s boundary: 2026-12-24 21:59:00 UTC == 2026-12-25 05:59:00 CST
      assertCross0600Case(
          conn,
          403,
          "cross-0600-60s",
          "2026-12-24 21:59:00",
          nextBusinessDay,
          10,
          "cross-06:00 60s");
      // Negative control: 2026-12-24 20:00:00 UTC (2h before 06:00 CST) must NOT be deduped
      assertCross0600Case(
          conn,
          402,
          "prior-day-history",
          "2026-12-24 20:00:00",
          nextBusinessDay,
          20,
          "prior-day history (>60s)");
      // Negative boundary: 61s before 06:00 CST (2026-12-24 21:58:59 UTC) must NOT be deduped
      assertCross0600Case(
          conn,
          404,
          "cross-0600-61s",
          "2026-12-24 21:58:59",
          nextBusinessDay,
          20,
          "cross-06:00 61s");
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("levelup-ledger-reg-");
    Path dbFile = dir.resolve("ledger.db");
    try (Database db = new Database(dbFile.toString())) {
      try (Connection conn = db.open()) {
        initProgressionSchema(conn);
      }
      verifyLegacyCharacterSameTransactionGrant(db);
      verifyNewCharacterThreeConsecutiveLevelUps(db);
      verifyDirectRecordLevelUpOnLegacyCharacter(db);
      verifyCross0600BoundaryFirstLedgerDedup(db);
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS LevelUpProgressLedgerRegression");
  }
}
