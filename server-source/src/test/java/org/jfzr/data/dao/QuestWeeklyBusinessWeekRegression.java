// 【模块职责】验证 WEEKLY 周常任务对齐 DailyGrants.businessWeek（周四 06:00 UTC+8）与切换当周旧周一周期键兼容防重。
// 【上游入口与下游输出】创建隔离 SQLite 合成库，直接校验 QuestEligibilityRules、QuestAvailabilityIndex 与 QuestRuntimeDao。
// 【线程模型与不变量】单线程隔离库运行，不触碰真实存档；核对周期键、历史拦截、次周四刷新与非周常类型不变性。
// 【安全修改指南（供人类与轻量 AI 阅读）】变动周常任务周期或查重逻辑时重跑本回归及 QuestClearAllSectorAndRepeatLimitRegression。
package org.jfzr.data.dao;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.feature.DailyGrants;

public final class QuestWeeklyBusinessWeekRegression {
  private static final long OWNER = 201L;
  private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
  private static final LocalDate THU_WEEK_1 = LocalDate.of(2026, 12, 24);
  private static final LocalDate SUN_WEEK_1 = LocalDate.of(2026, 12, 27);
  private static final LocalDate MON_WEEK_1 = LocalDate.of(2026, 12, 28);
  private static final LocalDate TUE_WEEK_1 = LocalDate.of(2026, 12, 29);
  private static final LocalDate WED_WEEK_1 = LocalDate.of(2026, 12, 30);
  private static final LocalDate THU_WEEK_2 = LocalDate.of(2026, 12, 31);

  private QuestWeeklyBusinessWeekRegression() {}

  public static void main(String[] args) throws Exception {
    Path file = args.length > 0
        ? Path.of(args[0]).toAbsolutePath()
        : Files.createTempDirectory("quest-weekly-business-week-").resolve("regression.db");
    if (Files.exists(file)) {
      throw new IllegalArgumentException("A fresh isolated db path is required: " + file);
    }
    try (var db = new Database(file.toString())) {
      seedSchema(db);
      verifyThursdayToMondayNoReset(db);
      verifyMondayToNextThursdayReset(db);
      verifyLegacyMondayCompatAndRelease(db);
      verifyPreviousWeekLegacyMondayNotBlockingNewWeek(db);
      verifyNonWeeklyCategoriesUnchanged(db);
      verifyShanghaiCutoverAlignment();
      verifyLiveDaoAcceptCompleteCycleKey(db);
    }
    System.out.println("PASS QuestWeeklyBusinessWeekRegression");
  }

  private static void seedSchema(Database db) throws Exception {
    db.applySchema();
    try (var conn = db.open(); var sql = conn.createStatement()) {
      for (String resource : List.of("/gameplay_defaults.sql", "/quest_runtime_defaults.sql",
          "/progression_defaults.sql")) {
        try (var in = QuestWeeklyBusinessWeekRegression.class.getResourceAsStream(resource)) {
          String schema = new String(in.readAllBytes(), StandardCharsets.UTF_8)
              .replaceAll("(?m)^\\s*--.*$", "");
          for (String statement : schema.split(";")) {
            String trimmed = statement.trim();
            if (!trimmed.isEmpty()) {
              sql.execute(trimmed);
            }
          }
        }
      }
      sql.execute("ALTER TABLE character_quest ADD COLUMN quest_type TEXT");
      sql.execute("ALTER TABLE character_quest_history ADD COLUMN quest_type TEXT");
      sql.execute("ALTER TABLE character_exp_event ADD COLUMN base_amount INTEGER");
      sql.execute("ALTER TABLE character_exp_event ADD COLUMN multiplier INTEGER NOT NULL DEFAULT 1");
      sql.execute("CREATE TABLE ClassInfo(ClassType TEXT,Id TEXT,EquipCategories TEXT)");
      sql.execute("CREATE TABLE Quest(row_id INTEGER PRIMARY KEY,Id TEXT)");
      sql.execute("CREATE TABLE quest_category_zh(category TEXT PRIMARY KEY,zh TEXT)");
      sql.execute("CREATE TABLE skill_level_growth_rule(skill_id TEXT PRIMARY KEY,enabled INTEGER,source TEXT)");
      sql.execute("CREATE TABLE Skill(Id TEXT,OwnerClassType TEXT,UsableClassTypeList TEXT,SkillType TEXT,"
          + "SkillDetailInfo_SpToLearn TEXT,SkillDetailInfo_MinLevelToLearn INTEGER,"
          + "SkillDetailInfo_LearnInterval INTEGER,SkillDetailInfo_MaxLevel INTEGER,"
          + "SkillDetailInfo_AutoLearnSkillLevel INTEGER,SkillDetailInfo_LimitedLevel INTEGER)");
      sql.execute("INSERT OR IGNORE INTO character_exp_curve VALUES(30,1000,'test'),(31,2000,'test')");
      sql.execute("INSERT OR REPLACE INTO gameplay_setting VALUES('progression.max_level','75','test')");
      sql.execute("INSERT INTO ClassInfo VALUES('1','WARRIOR','SWORD')");
      sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'weekly-test','fixture')");
      sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,gold)"
          + " VALUES(201,1,0,'WeeklyHero',30,1,0)");
      sql.execute("INSERT INTO character_progression(character_id,skill_points) VALUES(201,0)");
      sql.execute("INSERT INTO quest_category_zh VALUES('WEEKLY','周常'),('DAILY','日常'),"
          + "('LIMIT_DAILY','限日'),('REPEAT','重复'),('SIDE','支线')");
      sql.execute("INSERT OR REPLACE INTO gameplay_setting VALUES('quest.max_accepted','20','test'),"
          + "('quest.batch_main_level_gap','1','test')");
      sql.execute("INSERT OR REPLACE INTO quest_reward_by_level VALUES(10,0,0,'test')");
      insertRule(conn, "Q_WEEKLY_THU_MON", "WEEKLY");
      insertRule(conn, "Q_WEEKLY_MON_THU", "WEEKLY");
      insertRule(conn, "Q_WEEKLY_LEGACY", "WEEKLY");
      insertRule(conn, "Q_WEEKLY_PREV_LEGACY", "WEEKLY");
      insertRule(conn, "Q_WEEKLY_LIVE", "WEEKLY");
      insertRule(conn, "Q_DAILY", "DAILY");
      insertRule(conn, "Q_LIMIT_DAILY", "LIMIT_DAILY");
      insertRule(conn, "Q_REPEAT", "REPEAT");
      insertRule(conn, "Q_ONCE", "SIDE");
    }
  }

  private static void insertRule(Connection conn, String id, String category) throws Exception {
    String xml = "<Quest><Id value=\"" + id + "\"/><Category value=\"" + category
        + "\"/><Level value=\"10\"/><AcceptCondition/><CompleteCondition/></Quest>";
    try (var rule = conn.prepareStatement("INSERT INTO quest_rule_definition VALUES(?,?,10,?,'test')");
        var listed = conn.prepareStatement("INSERT INTO Quest(Id) VALUES(?)")) {
      rule.setString(1, id);
      rule.setString(2, category);
      rule.setString(3, xml);
      rule.executeUpdate();
      listed.setString(1, id);
      listed.executeUpdate();
    }
  }

  private static void recordComplete(Connection conn, String questId, String cycle) throws Exception {
    int inserted = QuestRewardGrantor.registerRewardEvent(conn, OWNER, questId, "COMPLETE", cycle, "");
    assertTrue(inserted == 1, "expected COMPLETE reward event inserted for " + questId + "/" + cycle);
  }

  private static QuestAvailabilityIndex.AcceptRule acceptRule(QuestRulesDao.Rule rule) {
    return QuestAvailabilityIndex.AcceptRule.from(rule.id(), rule.category(), rule.accept());
  }

  private static void verifyThursdayToMondayNoReset(Database db) throws Exception {
    try (var conn = db.open()) {
      var rule = QuestRulesDao.find(conn, "Q_WEEKLY_THU_MON");
      var indexed = acceptRule(rule);
      String thuCycle = QuestEligibilityRules.cycle(conn, OWNER, rule, THU_WEEK_1);
      String monCycle = QuestEligibilityRules.cycle(conn, OWNER, rule, MON_WEEK_1);
      assertEquals("2026-12-24", thuCycle, "Thursday cycle key");
      assertEquals("2026-12-24", monCycle, "Monday cycle key stays in same official week");

      assertEquals("", QuestEligibilityRules.eligibilityFailure(conn, OWNER, rule, false, THU_WEEK_1),
          "Thursday initially eligible");
      recordComplete(conn, rule.id(), thuCycle);

      assertEquals("QUEST_CYCLE_COMPLETED",
          QuestEligibilityRules.eligibilityFailure(conn, OWNER, rule, false, MON_WEEK_1),
          "Monday accept must be blocked by QUEST_CYCLE_COMPLETED");
      assertEquals("QUEST_CYCLE_COMPLETED",
          QuestEligibilityRules.completionHistoryFailure(conn, OWNER, rule, monCycle, MON_WEEK_1),
          "Monday completion must be blocked by QUEST_CYCLE_COMPLETED");
      var monState = new QuestAvailabilityIndex.AvailabilityState(conn, OWNER, MON_WEEK_1);
      assertTrue(!monState.eligible(indexed), "Monday index availability must be false");
    }
  }

  private static void verifyMondayToNextThursdayReset(Database db) throws Exception {
    try (var conn = db.open()) {
      var rule = QuestRulesDao.find(conn, "Q_WEEKLY_MON_THU");
      var indexed = acceptRule(rule);
      String monCycle = QuestEligibilityRules.cycle(conn, OWNER, rule, MON_WEEK_1);
      String nextThuCycle = QuestEligibilityRules.cycle(conn, OWNER, rule, THU_WEEK_2);
      assertEquals("2026-12-24", monCycle, "Monday writes Thursday official week key");
      assertEquals("2026-12-31", nextThuCycle, "Next Thursday advances weekly cycle key");

      recordComplete(conn, rule.id(), monCycle);
      assertEquals("QUEST_CYCLE_COMPLETED",
          QuestEligibilityRules.eligibilityFailure(conn, OWNER, rule, false, WED_WEEK_1),
          "Wednesday remains blocked in same official week");

      assertEquals("", QuestEligibilityRules.eligibilityFailure(conn, OWNER, rule, false, THU_WEEK_2),
          "Next Thursday must reset eligibility");
      assertEquals("",
          QuestEligibilityRules.completionHistoryFailure(conn, OWNER, rule, nextThuCycle, THU_WEEK_2),
          "Next Thursday completion history must allow new cycle");
      var thu2State = new QuestAvailabilityIndex.AvailabilityState(conn, OWNER, THU_WEEK_2);
      assertTrue(thu2State.eligible(indexed), "Next Thursday index availability must be true");

      recordComplete(conn, rule.id(), nextThuCycle);
      assertEquals("QUEST_CYCLE_COMPLETED",
          QuestEligibilityRules.eligibilityFailure(conn, OWNER, rule, false, THU_WEEK_2),
          "Second completion on next Thursday must be blocked");
    }
  }

  private static void verifyLegacyMondayCompatAndRelease(Database db) throws Exception {
    try (var conn = db.open()) {
      var rule = QuestRulesDao.find(conn, "Q_WEEKLY_LEGACY");
      var indexed = acceptRule(rule);
      recordComplete(conn, rule.id(), "2026-12-28");

      for (LocalDate day : List.of(MON_WEEK_1, TUE_WEEK_1, WED_WEEK_1)) {
        String cycle = QuestEligibilityRules.cycle(conn, OWNER, rule, day);
        assertEquals("2026-12-24", cycle, "New authoritative key on " + day);
        assertEquals("QUEST_CYCLE_COMPLETED",
            QuestEligibilityRules.eligibilityFailure(conn, OWNER, rule, false, day),
            "Legacy Monday record must block accept on " + day);
        assertEquals("QUEST_CYCLE_COMPLETED",
            QuestEligibilityRules.completionHistoryFailure(conn, OWNER, rule, cycle, day),
            "Legacy Monday record must block complete on " + day);
        var state = new QuestAvailabilityIndex.AvailabilityState(conn, OWNER, day);
        assertTrue(!state.eligible(indexed), "Legacy Monday record must hide quest in index on " + day);
      }

      String nextThuCycle = QuestEligibilityRules.cycle(conn, OWNER, rule, THU_WEEK_2);
      assertEquals("2026-12-31", nextThuCycle, "Next Thursday cycle key");
      assertEquals("", QuestEligibilityRules.eligibilityFailure(conn, OWNER, rule, false, THU_WEEK_2),
          "Legacy Monday record must automatically release on next Thursday");
      assertEquals("",
          QuestEligibilityRules.completionHistoryFailure(conn, OWNER, rule, nextThuCycle, THU_WEEK_2),
          "Legacy Monday record must release completion on next Thursday");
      var thu2State = new QuestAvailabilityIndex.AvailabilityState(conn, OWNER, THU_WEEK_2);
      assertTrue(thu2State.eligible(indexed), "Next Thursday index availability must be restored");
    }
  }

  private static void verifyPreviousWeekLegacyMondayNotBlockingNewWeek(Database db) throws Exception {
    try (var conn = db.open()) {
      var rule = QuestRulesDao.find(conn, "Q_WEEKLY_PREV_LEGACY");
      var indexed = acceptRule(rule);
      recordComplete(conn, rule.id(), "2026-12-21");

      for (LocalDate day : List.of(THU_WEEK_1, SUN_WEEK_1)) {
        String cycle = QuestEligibilityRules.cycle(conn, OWNER, rule, day);
        assertEquals("2026-12-24", cycle, "Official week key on " + day);
        assertEquals("", QuestEligibilityRules.eligibilityFailure(conn, OWNER, rule, false, day),
            "Previous week Monday record must not block Thu-Sun on " + day);
        var state = new QuestAvailabilityIndex.AvailabilityState(conn, OWNER, day);
        assertTrue(state.eligible(indexed), "Previous week Monday record must not hide quest on " + day);
      }
    }
  }

  private static void verifyNonWeeklyCategoriesUnchanged(Database db) throws Exception {
    try (var conn = db.open()) {
      var daily = QuestRulesDao.find(conn, "Q_DAILY");
      var limitDaily = QuestRulesDao.find(conn, "Q_LIMIT_DAILY");
      var repeat = QuestRulesDao.find(conn, "Q_REPEAT");
      var once = QuestRulesDao.find(conn, "Q_ONCE");

      assertEquals("2026-12-29", QuestEligibilityRules.cycle(conn, OWNER, daily, TUE_WEEK_1),
          "DAILY cycle key unchanged");
      assertEquals("2026-12-29", QuestEligibilityRules.cycle(conn, OWNER, limitDaily, TUE_WEEK_1),
          "LIMIT_DAILY cycle key unchanged");
      assertEquals("0", QuestEligibilityRules.cycle(conn, OWNER, repeat, TUE_WEEK_1),
          "REPEAT cycle key unchanged");
      assertEquals("once", QuestEligibilityRules.cycle(conn, OWNER, once, TUE_WEEK_1),
          "Once quest cycle key unchanged");
    }
  }

  private static void verifyShanghaiCutoverAlignment() {
    Instant beforeCut = ZonedDateTime.of(2026, 12, 31, 5, 59, 59, 0, SHANGHAI).toInstant();
    Instant atCut = ZonedDateTime.of(2026, 12, 31, 6, 0, 0, 0, SHANGHAI).toInstant();
    assertEquals("2026-12-24", QuestEligibilityRules.weeklyCycle(DailyGrants.businessDay(beforeCut)),
        "Before Thursday 06:00 Asia/Shanghai remains previous official week");
    assertEquals("2026-12-31", QuestEligibilityRules.weeklyCycle(DailyGrants.businessDay(atCut)),
        "At Thursday 06:00 Asia/Shanghai switches to new official week");
  }

  private static void verifyLiveDaoAcceptCompleteCycleKey(Database db) throws Exception {
    var dao = new QuestRuntimeDao(db);
    var accepted = dao.accept(OWNER, "Q_WEEKLY_LIVE");
    assertEquals("OK", accepted.code(), "Live WEEKLY accept should succeed");
    assertTrue(accepted.changed(), "Live WEEKLY accept should change state");
    var completed = dao.complete(OWNER, "Q_WEEKLY_LIVE", "", false);
    assertEquals("OK", completed.code(), "Live WEEKLY complete should succeed");
    assertTrue(completed.changed(), "Live WEEKLY complete should change state");
    var reaccept = dao.accept(OWNER, "Q_WEEKLY_LIVE");
    assertEquals("QUEST_CYCLE_COMPLETED", reaccept.code(),
        "Live WEEKLY re-accept in same official week must return QUEST_CYCLE_COMPLETED");

    String expectedCycle = DailyGrants.businessWeek(DailyGrants.businessDay()).toString();
    try (var conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT cycle FROM character_quest_reward_event WHERE character_id=? AND quest_id=? AND event='COMPLETE'")) {
      ps.setLong(1, OWNER);
      ps.setString(2, "Q_WEEKLY_LIVE");
      try (var rs = ps.executeQuery()) {
        assertTrue(rs.next(), "Expected persisted COMPLETE cycle row");
        assertEquals(expectedCycle, rs.getString(1), "Persisted WEEKLY cycle must match DailyGrants.businessWeek");
      }
    }
  }

  private static void assertEquals(String expected, String actual, String message) {
    if (!expected.equals(actual)) {
      throw new AssertionError(message + " expected=" + expected + " actual=" + actual);
    }
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
